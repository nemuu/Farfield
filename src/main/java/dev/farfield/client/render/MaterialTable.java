package dev.farfield.client.render;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import dev.farfield.FarField;
import dev.farfield.client.material.MaterialResolver;
import dev.farfield.client.material.ProjectedModel;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.lwjgl.system.MemoryUtil;

/** Static UV/model metadata. Rare additional live layers use a separate bounded texel table. */
final class MaterialTable implements AutoCloseable {
    static final int TEXELS_PER_FACE = 7;
    static final int BYTES_PER_FACE = TEXELS_PER_FACE * 16;
    static final int MAX_FACES = 65536 / TEXELS_PER_FACE;
    static final int MAX_EXTRA_TEXELS = 65536;
    private static final int ATLAS_SIZE = 2048, MAX_BAKED_FACES = 8192;
    private record StateFace(String state, int face) {}
    private record DescriptorKey(MaterialResolver.FaceMaterial face, int stateId) {}
    private final Map<StateFace, Integer> keys = new HashMap<>();
    static final int MAX_KEY_CACHE = MAX_FACES * 6;
    private final Map<DescriptorKey, Integer> descriptors = new HashMap<>();
    private final List<MaterialResolver.FaceMaterial> entries = new ArrayList<>();
    private final List<Integer> stateIds = new ArrayList<>();
    private final List<Integer> extraStarts = new ArrayList<>();
    private final List<MaterialResolver.AdditionalLayer> extraLayers = new ArrayList<>();
    private GpuBuffer buffer;
    private GpuBuffer extraBuffer;
    private GpuTexture atlas;
    private GpuTextureView atlasView;
    private final Map<ProjectedModel.Face,Integer> bakedIds = new HashMap<>();
    private final List<ProjectedModel.Face> baked = new ArrayList<>();
    private final List<Integer> faceBakes = new ArrayList<>();
    private int uploadedBakes;
    private int uploaded;
    private int uploadedExtraLayers;
    private long overflowFaces;
    private long missingFaces;

    int resolve(String state, int face) {
        if (state.isEmpty()) return 0;
        initialize();
        StateFace key = new StateFace(state, face);
        Integer known = keys.get(key);
        if (known != null) return known;
        var descriptor = MaterialResolver.resolve(state, face);
        if (descriptor.missing()) missingFaces++;
        int stateId = MaterialResolver.registryStateId(state);
        var descriptorKey = new DescriptorKey(descriptor, stateId);
        Integer existing = descriptors.get(descriptorKey);
        int id;
        if (existing != null) id = existing;
        else if (entries.size() >= MAX_FACES || (long)(extraLayers.size()+descriptor.extraLayers().size())*3 > MAX_EXTRA_TEXELS) {
            overflowFaces++;
            if (overflowFaces == 1) FarField.LOGGER.error("FarField material table reached {} descriptors / {} texels; new faces use the missing texture", MAX_FACES, MAX_FACES * TEXELS_PER_FACE);
            id = 1;
        } else {
            id = entries.size();
            entries.add(descriptor);
            stateIds.add(stateId);
            extraStarts.add(extraLayers.size()*3);
            extraLayers.addAll(descriptor.extraLayers());
            faceBakes.add(registerBake(descriptor.projection()));
            descriptors.put(descriptorKey, id);
        }
        // Descriptor identity remains stable; overflow/many equivalent keys cannot grow the CPU cache forever.
        if (keys.size() < MAX_KEY_CACHE) keys.put(key, id);
        return id;
    }

    int layer(int id) { return id == 0 ? 0 : entries.get(id).layer(); }

    /** Changes only the runtime material/layer fields; detail precision and lighting stay intact. */
    static int remapMetadata(int metadata, int material, int layer) {
        if (material < 0 || material > 65535 || layer < 0 || layer > 2) {
            throw new IllegalArgumentException("Invalid runtime quad material or layer");
        }
        return (metadata & ~(65535 | (3 << 27))) | material | (layer << 27);
    }
    int size() { return entries.size(); }
    long overflowFaces() { return overflowFaces; }
    long missingFaces() { return missingFaces; }
    long allocatedBytes() { return (buffer == null ? 0 : (long) MAX_FACES * BYTES_PER_FACE)
            + (extraBuffer == null ? 0 : (long)MAX_EXTRA_TEXELS*16)
            + (atlas == null ? 0 : atlasBytes()); }
    private static long atlasBytes() {
        long bytes = 0;
        for (int mip = 0; mip < dev.farfield.client.material.ProjectedMipmaps.LEVELS; mip++) {
            long size = ATLAS_SIZE >> mip;
            bytes += size * size * 4;
        }
        return bytes;
    }
    GpuBuffer extraBuffer() { return extraBuffer; }
    GpuTextureView bakedTexture() { return atlasView; }
    int bakedFaceCount() { return baked.size(); }
    private int registerBake(ProjectedModel.Face face) {
        if(face==null)return 0;
        Integer previous=bakedIds.get(face);if(previous!=null)return previous;
        if(baked.size()>=MAX_BAKED_FACES){overflowFaces++;return 0;}
        int id=baked.size()+1;baked.add(face);bakedIds.put(face,id);return id;
    }

    private void initialize() {
        if (!entries.isEmpty()) return;
        entries.add(null); // Zero preserves legacy shaded ARGB without texture/lightmap sampling.
        stateIds.add(0);
        extraStarts.add(0);
        faceBakes.add(0);
        var missing = MaterialResolver.missingFace(3);
        entries.add(missing);
        stateIds.add(0);
        extraStarts.add(0);
        faceBakes.add(0);
        descriptors.put(new DescriptorKey(missing, 0), 1);
    }

    GpuBuffer uploadPending() {
        initialize();
        MaterialResolver.markAnimatedSpritesActive();
        uploadBakes();
        uploadExtraLayers();
        if (buffer == null) buffer = RenderSystem.getDevice().createBuffer(() -> "FarField material face descriptors",
                GpuBuffer.USAGE_UNIFORM_TEXEL_BUFFER | GpuBuffer.USAGE_COPY_DST, (long) MAX_FACES * BYTES_PER_FACE);
        if (uploaded == entries.size()) return buffer;
        int bytes = (entries.size() - uploaded) * BYTES_PER_FACE;
        ByteBuffer data = MemoryUtil.memAlloc(bytes).order(ByteOrder.nativeOrder());
        try {
            for (int i = uploaded; i < entries.size(); i++)
                put(data, entries.get(i), faceBakes.get(i), extraStarts.get(i), stateIds.get(i));
            data.flip();
            RenderSystem.getDevice().createCommandEncoder().writeToBuffer(buffer.slice((long) uploaded * BYTES_PER_FACE, bytes), data);
            uploaded = entries.size();
        } finally { MemoryUtil.memFree(data); }
        return buffer;
    }

    static void put(ByteBuffer out, MaterialResolver.FaceMaterial material) {
        put(out,material,0,0,0);
    }
    /** Shader-pack material flags: 1 water, 2 lava, light emission in bits 4..7. */
    static int stateFlags(int stateId) {
        if (stateId == 0) return 0;
        var state = net.minecraft.world.level.block.Block.stateById(stateId);
        int flags = state.getLightEmission() << 4;
        if (state.getBlock() instanceof net.minecraft.world.level.block.LiquidBlock) {
            var fluid = state.getFluidState();
            if (fluid.is(net.minecraft.tags.FluidTags.WATER)) flags |= 1;
            else if (fluid.is(net.minecraft.tags.FluidTags.LAVA)) flags |= 2;
        }
        return flags;
    }
    private static void put(ByteBuffer out, MaterialResolver.FaceMaterial material,int bakeId,int extraStart,int stateId) {
        if (material == null) {
            for (int i = 0; i < BYTES_PER_FACE / 4; i++) out.putInt(0);
            return;
        }
        putLayer(out, material.base());
        putLayer(out, material.overlay());
        int flags = (material.base().tinted() ? 1 : 0) | (material.overlay() != null ? 2 : 0)
                | (material.overlay() != null && material.overlay().tinted() ? 4 : 0)
                | (material.missing() ? 8 : 0) | (material.explicitTint() ? 128 : 0)
                | (material.layer() << 8);
        int packed=bakeId;
        float depth=0;
        if(bakeId!=0) {
            var projection=material.projection();int bounds=projection.bounds();
            flags|=projection.geometryOnly()?32:16;
            if(projection.empty())flags|=64;
            else packed|=(bounds&31)<<14 | ((bounds>>>5)&31)<<18
                    | (((bounds>>>10)&31)-1)<<22 | (((bounds>>>15)&31)-1)<<26;
            depth=projection.depth();
        }
        out.putInt(flags).putFloat(material.shade()).putInt(packed).putFloat(depth);
        out.putInt(material.explicitTint() ? material.baseTint() : 0)
                .putInt(material.explicitTint() ? material.overlayTint() : 0).putInt(stateId).putInt(stateFlags(stateId));
        out.putInt(extraStart).putInt(material.extraLayers().size()).putInt(0).putInt(0);
    }

    private void uploadExtraLayers() {
        if(extraBuffer==null)extraBuffer=RenderSystem.getDevice().createBuffer(() -> "FarField additional live layers",
                GpuBuffer.USAGE_UNIFORM_TEXEL_BUFFER|GpuBuffer.USAGE_COPY_DST,(long)MAX_EXTRA_TEXELS*16);
        if(uploadedExtraLayers==extraLayers.size())return;
        int bytes=(extraLayers.size()-uploadedExtraLayers)*3*16;
        ByteBuffer data=MemoryUtil.memAlloc(bytes).order(ByteOrder.nativeOrder());
        try {
            for(int index=uploadedExtraLayers;index<extraLayers.size();index++) {
                var extra=extraLayers.get(index);
                putLayer(data,extra.texture());
                data.putInt(extra.tint()).putInt(extra.texture().tinted()?1:0).putInt(0).putInt(0);
            }
            data.flip();
            RenderSystem.getDevice().createCommandEncoder().writeToBuffer(
                    extraBuffer.slice((long)uploadedExtraLayers*3*16,bytes),data);
            uploadedExtraLayers=extraLayers.size();
        } finally {MemoryUtil.memFree(data);}
    }

    private void uploadBakes() {
        var device=RenderSystem.getDevice();
        if(atlas==null) {
            atlas=device.createTexture("FarField shared projected models",GpuTexture.USAGE_TEXTURE_BINDING|GpuTexture.USAGE_COPY_DST,
                    GpuFormat.RGBA8_UNORM,ATLAS_SIZE,ATLAS_SIZE,1,dev.farfield.client.material.ProjectedMipmaps.LEVELS);
            atlasView=device.createTextureView(atlas);
        }
        if(uploadedBakes==baked.size())return;
        ByteBuffer data=MemoryUtil.memAlloc(32*16*4);
        try {
            for(int i=uploadedBakes;i<baked.size();i++) {
                var levels=dev.farfield.client.material.ProjectedMipmaps.create(baked.get(i).base(),baked.get(i).tint());
                for(int mip=0;mip<levels.length;mip++) {
                    var level=levels[mip];int size=level.size();data.clear();
                    for(int y=0;y<size;y++)for(int x=0;x<size*2;x++) {
                        int color=x<size?level.base()[x+y*size]:level.tint()[x-size+y*size];
                        data.put((byte)(color>>>16)).put((byte)(color>>>8)).put((byte)color).put((byte)(color>>>24));
                    }
                    data.flip();
                    device.createCommandEncoder().writeToTexture(atlas,data,mip,0,(i%64)*size*2,(i/64)*size,size*2,size);
                }
            }
            uploadedBakes=baked.size();
        } finally {MemoryUtil.memFree(data);}
    }

    private static void putLayer(ByteBuffer out, MaterialResolver.TextureLayer layer) {
        if (layer == null) { for (int i = 0; i < 8; i++) out.putInt(0); return; }
        out.putFloat(layer.u00()).putFloat(layer.v00()).putFloat(layer.u10()).putFloat(layer.v10())
                .putFloat(layer.u11()).putFloat(layer.v11()).putFloat(layer.u01()).putFloat(layer.v01());
    }

    @Override public void close() {
        if (buffer != null) buffer.close();
        if (extraBuffer != null) extraBuffer.close();
        if(atlasView!=null)atlasView.close();
        if(atlas!=null)atlas.close();
        atlasView=null;atlas=null;uploadedBakes=0;baked.clear();bakedIds.clear();faceBakes.clear();
        buffer = null;
        extraBuffer = null;
        uploaded = 0;
        uploadedExtraLayers = 0;
        entries.clear();
        stateIds.clear();
        extraStarts.clear();
        extraLayers.clear();
        descriptors.clear();
        keys.clear();
        overflowFaces = missingFaces = 0;
    }
}
