package dev.farfield.client.render;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import dev.farfield.FarField;
import dev.farfield.client.material.MaterialResolver;
import dev.farfield.client.material.ProjectedMipmaps;
import dev.farfield.client.material.ProjectedModel;
import it.unimi.dsi.fastutil.ints.IntArrayList;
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
    /** Lower 14 bits index MaterialFaces (0..9361); bit 14 tags models with non-zero inward depth. */
    static final int ID_MASK = 16383;
    static final int INWARD_ID_FLAG = 1 << 14;
    private static final int FULL_BOUNDS_VALUE = (16 << 10) | (16 << 15);
    static final int MAX_EXTRA_TEXELS = 65536;
    private static final int ATLAS_SIZE = 2048, MAX_BAKED_FACES = 8192;
    static final int ATLAS_COLS = 64, MAX_BAKE_BAND_ROWS = 16;
    record BakeBand(int startFace, int endFace, int col, int row, int cols, int rows) {}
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
    private final List<ProjectedMipmaps.Level[]> bakedMips = new ArrayList<>();
    private final IntArrayList bakedFlags = new IntArrayList();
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
            int index = entries.size();
            int bakeId = registerBake(descriptor.projection());
            entries.add(descriptor);
            stateIds.add(stateId);
            extraStarts.add(extraLayers.size()*3);
            extraLayers.addAll(descriptor.extraLayers());
            faceBakes.add(bakeId);
            boolean hasInward = bakeId != 0 && descriptor.projection() != null && descriptor.projection().depth() != 0f;
            id = hasInward ? (index | INWARD_ID_FLAG) : index;
            descriptors.put(descriptorKey, id);
        }
        // The shader discards every fragment of a baked, empty projection: meshes may leave the face out.
        int index = id & ID_MASK;
        var resolved=entries.get(index);
        if(resolved!=null&&faceBakes.get(index)!=0&&resolved.projection()!=null&&resolved.projection().empty())EMPTY_FACES.merge(state,1<<face,(x,y)->x|y);
        // Descriptor identity remains stable; overflow/many equivalent keys cannot grow the CPU cache forever.
        if (keys.size() < MAX_KEY_CACHE) keys.put(key, id);
        return id;
    }

    int layer(int id) {
        int index = id & ID_MASK;
        return index == 0 ? 0 : entries.get(index).layer();
    }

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
        int id=baked.size()+1;
        var mips=ProjectedMipmaps.create(face.base(),face.tint());
        baked.add(face);
        bakedMips.add(mips);
        bakedFlags.add(computeBakeFlags(face,mips));
        bakedIds.put(face,id);
        return id;
    }

    static int computeBakeFlags(ProjectedModel.Face projection,ProjectedMipmaps.Level[] mips){
        if(projection==null)return 0;
        int flags=0;
        boolean isUntinted=untinted(mips);
        if(isUntinted)flags|=UNTINTED;
        if(opaqueAlpha(projection))flags|=ALPHA_ONE;
        if(!projection.geometryOnly()&&!isUntinted&&tintOnly(mips))flags|=TINT_ONLY;
        return flags;
    }

    static boolean isDiscardFreeSolidFace(int layer, int bakeId, ProjectedModel.Face proj, int bakeFlags) {
        if (layer == 2) return false;
        if (bakeId == 0) return layer == 0;
        if (proj == null || proj.empty() || proj.geometryOnly() || proj.bounds() != FULL_BOUNDS_VALUE) return false;
        return (bakeFlags & ALPHA_ONE) != 0;
    }

    /** True if a resolved solid face can never discard a fragment (opaque full-square or plain/untinted block texture). */
    boolean isDiscardFreeSolid(int id) {
        int index = id & ID_MASK;
        if (index == 0) return true;
        var mat = entries.get(index);
        if (mat == null) return false;
        int bakeId = faceBakes.get(index);
        int bakeFlags = bakeId == 0 ? 0 : bakedFlags.getInt(bakeId - 1);
        return isDiscardFreeSolidFace(mat.layer(), bakeId, mat.projection(), bakeFlags);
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
            for (int i = uploaded; i < entries.size(); i++) {
                int bId = faceBakes.get(i);
                int bFlags = bId != 0 ? bakedFlags.getInt(bId - 1) : 0;
                put(data, entries.get(i), bId, extraStarts.get(i), stateIds.get(i), bFlags);
            }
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
    static void put(ByteBuffer out, MaterialResolver.FaceMaterial material, int bakeId, int extraStart, int stateId) {
        put(out, material, bakeId, extraStart, stateId, -1);
    }
    private static void put(ByteBuffer out, MaterialResolver.FaceMaterial material, int bakeId, int extraStart, int stateId, int precomputedBakeFlags) {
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
        int sf=stateFlags(stateId);
        int[] fast=bakeId==0?fastRectangle(material):null;
        if(bakeId!=0) {
            var projection=material.projection();int bounds=projection.bounds();
            flags|=projection.geometryOnly()?32:16;
            if(projection.empty())flags|=64;
            else {
                packed|=(bounds&31)<<14 | ((bounds>>>5)&31)<<18
                        | (((bounds>>>10)&31)-1)<<22 | (((bounds>>>15)&31)-1)<<26;
                if(bounds==FULL_BOUNDS_VALUE)flags|=FULL_BOUNDS;
            }
            depth=projection.depth();
            if(depth!=0f) {
                flags|=HAS_INWARD_DEPTH;
                if((sf&3)!=0)flags|=INWARD_UNIT_SCALE;
            }
            flags|=precomputedBakeFlags>=0
                    ?precomputedBakeFlags
                    :computeBakeFlags(projection,ProjectedMipmaps.create(projection.base(),projection.tint()));
        }
        if(fast!=null)out.putInt(flags|FAST|fast[0]<<11|fast[1]<<16).putFloat(material.shade()).putInt(fast[2]).putInt(fast[3]);
        else out.putInt(flags).putFloat(material.shade()).putInt(packed).putFloat(depth);
        out.putInt(material.explicitTint() ? material.baseTint() : 0)
                .putInt(material.explicitTint() ? material.overlayTint() : 0).putInt(stateId).putInt(sf);
        out.putInt(extraStart).putInt(material.extraLayers().size()).putInt(0).putInt(0);
    }

    /**
     * Descriptor flag 1024: a plain material (one axis-aligned base layer, no overlay, extra layers, explicit tint or
     * projected model) whose texel 4 holds its texture rectangle in place of the unused model slot and depth, so the
     * fragment shader reads one texel instead of four. Bits 11..15 and 16..20 hold k for U and V: every corner
     * coordinate times 2^k is an integer below 65536, stored as 16-bit halves of texel 4's z (u00,v00) and w (u11,v11);
     * dividing by 2^k gives back the exact float.
     */
    static final int FAST = 1024;
    /**
     * State key to the faces whose descriptor is a baked, empty projection (TileMesher.EmptyFaces). Only grows: a
     * descriptor once empty stays empty for these resources; cleared with the table (resource reload).
     */
    static final java.util.concurrent.ConcurrentHashMap<String,Integer> EMPTY_FACES=new java.util.concurrent.ConcurrentHashMap<>();
    static{dev.farfield.lod.TileMesher.emptyFaces(key->{Integer mask=EMPTY_FACES.get(key);return mask==null?0:mask;});}
    static int emptyFaceMask(String stateKey){if(stateKey==null||stateKey.isEmpty())return 0;Integer mask=EMPTY_FACES.get(stateKey);return mask==null?0:mask;}
    /**
     * Descriptor flag 1<<21 on a projected model: its tint coefficients are zero at every mip level, so the fragment
     * shader's base + tint * colour equals base exactly and the tint sample is skipped (seagrass, kelp, flowers).
     */
    static final int UNTINTED = 1 << 21;
    /**
     * Descriptor flag 1<<22 on a projected model: every level-0 texel has alpha 255, so the fragment shader's level-0
     * alpha sample (nearest) is exactly 1.0 wherever it lands and is skipped. Full cubes (stone, deepslate) qualify. That
     * sample reads level 0 even far away, where it scatters across the atlas.
     */
    static final int ALPHA_ONE = 1 << 22;
    /** Descriptor flag 1<<23 on an opaque projected model: base.rgb is zero at every mip level (grass top, solidified leaves). */
    static final int TINT_ONLY = 1 << 23;
    /** Descriptor flag 1<<24 on a non-empty projected model: covers full [0,16] x [0,16] bounds. */
    static final int FULL_BOUNDS = 1 << 24;
    /** Descriptor flag 1<<25 on a projected model: non-zero inward depth shift. */
    static final int HAS_INWARD_DEPTH = 1 << 25;
    /** Descriptor flag 1<<26 on an inward-shifted model: fluid unit scale (stateFlags & 3) != 0. */
    static final int INWARD_UNIT_SCALE = 1 << 26;
    static boolean opaqueAlpha(ProjectedModel.Face face){
        for(int value:face.base())if((value>>>24)!=255)return false;
        return true;
    }
    static boolean untinted(ProjectedModel.Face face){
        return untinted(dev.farfield.client.material.ProjectedMipmaps.create(face.base(),face.tint()));
    }
    private static boolean untinted(dev.farfield.client.material.ProjectedMipmaps.Level[] levels){
        for(var level:levels)
            for(int value:level.tint())if((value&0xffffff)!=0)return false;
        return true;
    }
    static boolean tintOnly(ProjectedModel.Face face){
        return tintOnly(dev.farfield.client.material.ProjectedMipmaps.create(face.base(),face.tint()));
    }
    private static boolean tintOnly(dev.farfield.client.material.ProjectedMipmaps.Level[] levels){
        for(var level:levels)
            for(int value:level.base())if((value&0xffffff)!=0)return false;
        return true;
    }
    /** {kU, kV, z, w} for a fast descriptor, or null when the material needs the full layout. */
    static int[] fastRectangle(MaterialResolver.FaceMaterial material){
        var base=material.base();
        if(base==null||material.overlay()!=null||!material.extraLayers().isEmpty()||material.explicitTint())return null;
        if(base.v10()!=base.v00()||base.u01()!=base.u00()||base.u11()!=base.u10()||base.v01()!=base.v11())return null;
        int ku=Math.max(exponent(base.u00()),exponent(base.u10())),kv=Math.max(exponent(base.v00()),exponent(base.v11()));
        if(ku<0||kv<0||exponent(base.u00())<0||exponent(base.u10())<0||exponent(base.v00())<0||exponent(base.v11())<0)return null;
        int u0=fixed(base.u00(),ku),u1=fixed(base.u10(),ku),v0=fixed(base.v00(),kv),v1=fixed(base.v11(),kv);
        if(u0<0||u1<0||v0<0||v1<0)return null;
        return new int[]{ku,kv,u0|v0<<16,u1|v1<<16};
    }
    /** Smallest k in 0..16 with value * 2^k an integer, or -1. */
    private static int exponent(float value){
        if(!(value>=0)||value>1)return -1;
        for(int k=0;k<=16;k++){float scaled=value*(1<<k);if(scaled==(float)Math.rint(scaled))return k;}
        return -1;
    }
    /** value * 2^k as an integer below 65536 that converts back exactly, or -1. */
    private static int fixed(float value,int k){
        float scaled=value*(1<<k);int whole=(int)scaled;
        if(whole!=scaled||whole>65535||(float)whole/(float)(1<<k)!=value)return -1;
        return whole;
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

    private static int packBakeTintTexel(int baseArgb, int tintArgb) {
        return (tintArgb & 0xffffff) | (baseArgb & 0xff000000);
    }

    /** Packs base alpha into tint's alpha byte so TINT_ONLY fragments read alpha and tint in one fetch. */
    static int packBakeTintTexelForTest(int baseArgb, int tintArgb) {
        return packBakeTintTexel(baseArgb, tintArgb);
    }

    static List<BakeBand> planBakeBands(int start, int end) {
        if (start >= end) return List.of();
        var bands = new ArrayList<BakeBand>();
        int cur = start;
        while (cur < end) {
            int row = cur / ATLAS_COLS, col = cur % ATLAS_COLS;
            if (col != 0) {
                int next = Math.min(end, (row + 1) * ATLAS_COLS);
                bands.add(new BakeBand(cur, next, col, row, next - cur, 1));
                cur = next;
            } else if (end - cur >= ATLAS_COLS) {
                int fullRows = Math.min(MAX_BAKE_BAND_ROWS, (end - cur) / ATLAS_COLS);
                int next = cur + fullRows * ATLAS_COLS;
                bands.add(new BakeBand(cur, next, 0, row, ATLAS_COLS, fullRows));
                cur = next;
            } else {
                bands.add(new BakeBand(cur, end, 0, row, end - cur, 1));
                cur = end;
            }
        }
        return bands;
    }

    static int packBakeBand(List<ProjectedMipmaps.Level[]> mips, List<ProjectedModel.Face> faces,
                            BakeBand band, int mip, ByteBuffer out) {
        int size = 16 >> mip;
        int bandW = band.cols() * size * 2;
        int bandH = band.rows() * size;
        int totalBytes = bandW * bandH * 4;
        out.clear();
        for (int i = band.startFace(); i < band.endFace(); i++) {
            int rel = i - band.startFace();
            int lr = band.rows() == 1 ? 0 : rel / ATLAS_COLS;
            int lc = band.rows() == 1 ? rel : rel % ATLAS_COLS;
            var levels = mips.get(i);
            if (levels == null) {
                levels = ProjectedMipmaps.create(faces.get(i).base(), faces.get(i).tint());
                mips.set(i, levels);
            }
            var level = levels[mip];
            int[] base = level.base(), tint = level.tint();
            int dstX0 = lc * size * 2, dstY0 = lr * size;
            for (int y = 0; y < size; y++) {
                int rowByteOff = ((dstY0 + y) * bandW + dstX0) * 4;
                int srcRow = y * size;
                for (int x = 0; x < size; x++) {
                    int color = base[srcRow + x];
                    int off = rowByteOff + x * 4;
                    out.put(off, (byte) (color >>> 16));
                    out.put(off + 1, (byte) (color >>> 8));
                    out.put(off + 2, (byte) color);
                    out.put(off + 3, (byte) (color >>> 24));
                }
                for (int x = 0; x < size; x++) {
                    int idx = srcRow + x;
                    int color = packBakeTintTexel(base[idx], tint[idx]);
                    int off = rowByteOff + (size + x) * 4;
                    out.put(off, (byte) (color >>> 16));
                    out.put(off + 1, (byte) (color >>> 8));
                    out.put(off + 2, (byte) color);
                    out.put(off + 3, (byte) (color >>> 24));
                }
            }
        }
        out.position(0).limit(totalBytes);
        return totalBytes;
    }

    private void uploadBakes() {
        var device=RenderSystem.getDevice();
        if(atlas==null) {
            atlas=device.createTexture("FarField shared projected models",GpuTexture.USAGE_TEXTURE_BINDING|GpuTexture.USAGE_COPY_DST,
                    GpuFormat.RGBA8_UNORM,ATLAS_SIZE,ATLAS_SIZE,1,dev.farfield.client.material.ProjectedMipmaps.LEVELS);
            atlasView=device.createTextureView(atlas);
        }
        if(uploadedBakes==baked.size())return;
        List<BakeBand> bands=planBakeBands(uploadedBakes,baked.size());
        int maxBandBytes=0;
        for(var band:bands)maxBandBytes=Math.max(maxBandBytes,band.cols()*32*band.rows()*16*4);
        ByteBuffer data=MemoryUtil.memAlloc(maxBandBytes);
        try {
            var encoder=device.createCommandEncoder();
            for(var band:bands) {
                for(int mip=0;mip<ProjectedMipmaps.LEVELS;mip++) {
                    int size=16>>mip;
                    packBakeBand(bakedMips,baked,band,mip,data);
                    encoder.writeToTexture(atlas,data,mip,0,band.col()*size*2,band.row()*size,band.cols()*size*2,band.rows()*size);
                }
                for(int i=band.startFace();i<band.endFace();i++)bakedMips.set(i,null);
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
        atlasView=null;atlas=null;uploadedBakes=0;baked.clear();bakedMips.clear();bakedFlags.clear();bakedIds.clear();faceBakes.clear();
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
        EMPTY_FACES.clear();
        overflowFaces = missingFaces = 0;
    }
}
