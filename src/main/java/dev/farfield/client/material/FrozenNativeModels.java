package dev.farfield.client.material;

import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import net.minecraft.client.renderer.block.BlockAndTintGetter;
import net.minecraft.client.renderer.block.dispatch.BlockStateModel;
import net.minecraft.client.renderer.block.dispatch.BlockStateModelPart;
import net.minecraft.client.resources.model.geometry.BakedQuad;
import net.minecraft.client.resources.model.sprite.Material;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.util.RandomSource;
import net.minecraft.util.TriState;
import net.minecraft.world.level.block.state.BlockState;
import org.joml.Vector3f;

/** Client-owned snapshot builder. Workers see copied geometry and immutable sprite metadata only. */
public final class FrozenNativeModels {
    private static final int MAX_QUADS = 32768;
    private static final Direction[] DIRECTIONS=Direction.values();
    private static final IdentityHashMap<BlockStateModelPart,FrozenPart> SHARED=new IdentityHashMap<>();
    private static final IdentityHashMap<FrozenPart,FrozenModel> SHARED_MODELS=new IdentityHashMap<>();
    private static long sharedBytes,sharedHits;
    private static int sharedQuads;
    private final IdentityHashMap<BlockStateModelPart, FrozenPart> parts = new IdentityHashMap<>();
    private final ArrayList<BlockStateModelPart> selected=new ArrayList<>();
    private final RandomSource random=RandomSource.create(0);
    private int quads;

    /** Resource owner only. Active jobs retain their separately charged immutable snapshots. */
    public static synchronized void clearShared() {
        SHARED.clear();SHARED_MODELS.clear();sharedQuads=0;
        if(sharedBytes>0)dev.farfield.client.TerrainWorkExecutor.memoryBudget().release(sharedBytes);
        sharedBytes=0;
    }
    // The shared caches are read by client-thread and bake-worker scans (farfield.offthreadPrepare).
    public static synchronized long sharedBytes(){return sharedBytes;}
    public static synchronized long sharedHits(){return sharedHits;}

    public long estimatedBytes() { return 256L * quads + 256L * parts.size(); }

    /** Resolve the actual position-seeded variant before leaving the client resource owner. */
    public BlockStateModel capture(BlockStateModel source, BlockAndTintGetter world, BlockPos pos, BlockState state) {
        selected.clear();
        random.setSeed(state.getSeed(pos));
        source.collectParts(world, pos, state, random, selected);
        if(selected.size()==1&&staticPart(selected.getFirst())) {
            var part=(FrozenPart)snapshotPart(selected.getFirst(),true);
            synchronized(FrozenNativeModels.class){
                var model=SHARED_MODELS.get(part);
                if(model==null){model=new FrozenModel(List.of(part),part.quadCount(),part.materialFlags());if(SHARED.get(selected.getFirst())==part)SHARED_MODELS.put(part,model);}
                return model;
            }
        }
        var copied = new ArrayList<BlockStateModelPart>(selected.size());
        int count=0,flags=0;
        for (var part : selected) {
            // Custom parts may reuse an identity while changing their quad data by position.
            var frozen=(FrozenPart)snapshotPart(part,staticPart(part));
            copied.add(frozen);count+=frozen.quadCount();flags|=frozen.materialFlags();
        }
        return new FrozenModel(List.copyOf(copied),count,flags);
    }

    private static boolean staticPart(BlockStateModelPart part){return part.getClass().getName().startsWith("net.minecraft.client.resources.model.");}
    BlockStateModelPart snapshotPart(BlockStateModelPart part,boolean knownStatic) {
        return knownStatic?parts.computeIfAbsent(part,this::copyShared):copy(part);
    }
    private FrozenPart copyShared(BlockStateModelPart part) {
        FrozenPart cached;
        synchronized(FrozenNativeModels.class){cached=SHARED.get(part);if(cached!=null)sharedHits++;}
        if(cached!=null){
            if((long)quads+cached.quadCount()>MAX_QUADS)throw new CapacityException();
            quads+=cached.quadCount();return cached;
        }
        var frozen=copy(part);long bytes=384L+256L*frozen.quadCount();
        synchronized(FrozenNativeModels.class){
            var raced=SHARED.get(part);if(raced!=null)return raced; // another scan published it; keep identity sharing
            if(SHARED.size()<4096&&sharedQuads+frozen.quadCount()<=MAX_QUADS
                    &&dev.farfield.client.TerrainWorkExecutor.memoryBudget().tryAcquire(bytes)){
                SHARED.put(part,frozen);sharedQuads+=frozen.quadCount();sharedBytes+=bytes;
            }
        }
        return frozen;
    }

    public static int quadCount(BlockStateModel model) {
        return ((FrozenModel)model).quadCount();
    }
    static int partCount(BlockStateModel model) { return model instanceof FrozenModel frozen ? frozen.parts().size() : -1; }
    static BlockStateModel visibleModel(BlockStateModel model,int visible) {
        var frozen=(FrozenModel)model;
        return visibleParts(frozen.parts(),frozen.materialFlags(),visible);
    }
    /** Keep every part's order and AO policy whenever any quad remains: the renderer may use the first part's AO. */
    static BlockStateModel visibleParts(List<BlockStateModelPart> parts,int flags,int visible) {
        int count=0;
        for(var part:parts) {
            count+=part.getQuads(null).size();
            for(var face:DIRECTIONS)if((visible&(1<<face.ordinal()))!=0)count+=part.getQuads(face).size();
        }
        if(count==0)return new FrozenModel(List.of(),0,flags);
        var views=new ArrayList<BlockStateModelPart>(parts.size());
        for(var part:parts)views.add(new VisiblePart(part,visible));
        return new FrozenModel(List.copyOf(views),count,flags);
    }
    private record VisiblePart(BlockStateModelPart source,int visible) implements BlockStateModelPart {
        @Override public List<BakedQuad> getQuads(Direction direction) {
            return direction==null||(visible&(1<<direction.ordinal()))!=0?source.getQuads(direction):List.of();
        }
        @Override public boolean useAmbientOcclusion(){return source.useAmbientOcclusion();}
        @Override public TriState ambientOcclusion(){return source.ambientOcclusion();}
        @Override public Material.Baked particleMaterial(){return source.particleMaterial();}
        @Override public int materialFlags(){return source.materialFlags();}
    }

    private FrozenPart copy(BlockStateModelPart part) {
        var faces = new ArrayList<List<BakedQuad>>(7);
        int count=0;
        for (int face=0;face<7;face++) {
            var input=part.getQuads(face==6?null:DIRECTIONS[face]);
            if ((long)quads+input.size()>MAX_QUADS) throw new CapacityException();
            var output=new ArrayList<BakedQuad>(input.size());
            for(var quad:input) {
                // BakedQuad vectors are interfaces and can refer to mutable Vector3f objects.
                output.add(new BakedQuad(new Vector3f(quad.position0()),new Vector3f(quad.position1()),
                        new Vector3f(quad.position2()),new Vector3f(quad.position3()),
                        quad.packedUV0(),quad.packedUV1(),quad.packedUV2(),quad.packedUV3(),quad.direction(),
                        quad.materialInfo(),quad.bakedNormals(),quad.bakedColors()));
            }
            quads+=input.size();count+=input.size();faces.add(List.copyOf(output));
        }
        // Sprite image memory is never dereferenced by the worker's native detail path.
        // Retaining this metadata does not retain access to a borrowed NativeImage.
        return new FrozenPart(List.copyOf(faces),part.ambientOcclusion(),part.particleMaterial(),part.materialFlags(),count);
    }

    public static final class CapacityException extends RuntimeException {
        public CapacityException() { super("Native model snapshot limit reached",null,false,false); }
    }
    private record FrozenPart(List<List<BakedQuad>> faces, TriState ambientOcclusion,
                              Material.Baked particleMaterial, int materialFlags,int quadCount) implements BlockStateModelPart {
        @Override public List<BakedQuad> getQuads(Direction direction) { return faces.get(direction==null?6:direction.ordinal()); }
        @Override public boolean useAmbientOcclusion() { return ambientOcclusion!=TriState.FALSE; }
    }
    private record FrozenModel(List<BlockStateModelPart> parts,int quadCount,int materialFlags) implements BlockStateModel {
        @Override public void collectParts(RandomSource random,List<BlockStateModelPart> output) { output.addAll(parts); }
        @Override public Material.Baked particleMaterial() { return parts.isEmpty()?null:parts.getFirst().particleMaterial(); }
    }
}
