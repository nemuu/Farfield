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
    private final IdentityHashMap<BlockStateModelPart, FrozenPart> parts = new IdentityHashMap<>();
    private int quads;

    public long estimatedBytes() { return 256L * quads + 256L * parts.size(); }

    /** Resolve the actual position-seeded variant before leaving the client resource owner. */
    public BlockStateModel capture(BlockStateModel source, BlockAndTintGetter world, BlockPos pos, BlockState state) {
        var selected = new ArrayList<BlockStateModelPart>();
        source.collectParts(world, pos, state, RandomSource.create(state.getSeed(pos)), selected);
        var copied = new ArrayList<BlockStateModelPart>(selected.size());
        for (var part : selected) {
            // Custom parts may reuse an identity while changing their quad data by position.
            boolean staticPart=part.getClass().getName().startsWith("net.minecraft.client.resources.model.");
            copied.add(staticPart?parts.computeIfAbsent(part,this::copy):copy(part));
        }
        return new FrozenModel(List.copyOf(copied));
    }

    public static int quadCount(BlockStateModel model) {
        int count=0;
        for(var part:((FrozenModel)model).parts())for(int face=0;face<7;face++)count+=part.getQuads(face==6?null:Direction.values()[face]).size();
        return count;
    }
    private FrozenPart copy(BlockStateModelPart part) {
        var faces = new ArrayList<List<BakedQuad>>(7);
        for (int face=0;face<7;face++) {
            var input=part.getQuads(face==6?null:Direction.values()[face]);
            if ((long)quads+input.size()>MAX_QUADS) throw new CapacityException();
            var output=new ArrayList<BakedQuad>(input.size());
            for(var quad:input) {
                // BakedQuad vectors are interfaces and can refer to mutable Vector3f objects.
                output.add(new BakedQuad(new Vector3f(quad.position0()),new Vector3f(quad.position1()),
                        new Vector3f(quad.position2()),new Vector3f(quad.position3()),
                        quad.packedUV0(),quad.packedUV1(),quad.packedUV2(),quad.packedUV3(),quad.direction(),
                        quad.materialInfo(),quad.bakedNormals(),quad.bakedColors()));
            }
            quads+=input.size(); faces.add(List.copyOf(output));
        }
        // Sprite image memory is never dereferenced by the worker's native detail path.
        // Retaining this metadata does not retain access to a borrowed NativeImage.
        return new FrozenPart(List.copyOf(faces),part.ambientOcclusion(),part.particleMaterial(),part.materialFlags());
    }

    public static final class CapacityException extends RuntimeException {
        public CapacityException() { super("Native model snapshot limit reached",null,false,false); }
    }
    private record FrozenPart(List<List<BakedQuad>> faces, TriState ambientOcclusion,
                              Material.Baked particleMaterial, int materialFlags) implements BlockStateModelPart {
        @Override public List<BakedQuad> getQuads(Direction direction) { return faces.get(direction==null?6:direction.ordinal()); }
        @Override public boolean useAmbientOcclusion() { return ambientOcclusion!=TriState.FALSE; }
    }
    private record FrozenModel(List<BlockStateModelPart> parts) implements BlockStateModel {
        @Override public void collectParts(RandomSource random,List<BlockStateModelPart> output) { output.addAll(parts); }
        @Override public Material.Baked particleMaterial() { return parts.isEmpty()?null:parts.getFirst().particleMaterial(); }
        @Override public int materialFlags() { int flags=0;for(var part:parts)flags|=part.materialFlags();return flags; }
    }
}
