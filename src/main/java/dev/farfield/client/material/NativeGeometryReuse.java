package dev.farfield.client.material;

import java.util.IdentityHashMap;
import java.util.concurrent.atomic.LongAdder;
import net.minecraft.client.model.geom.builders.UVPair;
import net.minecraft.client.renderer.block.dispatch.BlockStateModel;
import net.minecraft.client.renderer.chunk.ChunkSectionLayer;
import net.minecraft.client.renderer.texture.TextureAtlas;
import net.minecraft.client.resources.model.geometry.BakedQuad;

/** Task-owned static metadata only. Lighting, tint, offsets and fluids remain position dependent. */
public final class NativeGeometryReuse {
    public static final boolean ENABLED = dev.farfield.client.ExecutionDefaults.enabled("farfield.nativeGeometryReuse");
    /** Covers bounded quad entries, model-view arrays and at most 2048 retained part wrappers. */
    public static final long WORK_BYTES = 512L * 1024;
    private static final boolean METRICS = dev.farfield.diagnostics.PerformanceMetrics.enabled();
    private static final LongAdder quadHits = new LongAdder(), quadMisses = new LongAdder(),
            viewHits = new LongAdder(), emptyViews = new LongAdder();
    private static final int MAX_QUADS = 1024, MAX_VIEW_PARTS = 2048;
    private final IdentityHashMap<BakedQuad, Material> quads = new IdentityHashMap<>();
    private final IdentityHashMap<BlockStateModel, BlockStateModel[]> models = new IdentityHashMap<>();
    private int viewParts;
    public record Material(String source, String key, int layer) {}
    public record Statistics(long quadHits, long quadMisses, long viewHits, long emptyViews) {}
    public static Statistics statistics() { return new Statistics(quadHits.sum(),quadMisses.sum(),viewHits.sum(),emptyViews.sum()); }

    Material material(String source, BakedQuad quad) {
        var cached = quads.get(quad);
        if (cached != null && cached.source().equals(source)) {
            if (METRICS) quadHits.increment();
            return cached;
        }
        if (METRICS) quadMisses.increment();
        var sprite = quad.materialInfo().sprite();
        if (!sprite.atlasLocation().equals(TextureAtlas.LOCATION_BLOCKS)) throw new IllegalArgumentException("Non-block atlas detail sprite");
        float[] uv = new float[8];
        for (int i=0;i<4;i++) {
            uv[i*2] = Math.round((UVPair.unpackU(quad.packedUV(i))-sprite.getU0())/(sprite.getU1()-sprite.getU0())*65536f)/65536f;
            uv[i*2+1] = Math.round((UVPair.unpackV(quad.packedUV(i))-sprite.getV0())/(sprite.getV1()-sprite.getV0())*65536f)/65536f;
        }
        int layer = switch (quad.materialInfo().layer()) { case SOLID -> 0; case CUTOUT -> 1; case TRANSLUCENT -> 2; };
        var result = new Material(source,DetailMaterialKey.encode(source,DetailMaterialKey.spriteName(sprite.contents().name()),layer,uv),layer);
        if (cached != null || quads.size()<MAX_QUADS) quads.put(quad,result);
        return result;
    }

    BlockStateModel visibleModel(BlockStateModel source, int visible) {
        int parts = FrozenNativeModels.partCount(source);
        if (parts < 0) return null; // Live/custom model callbacks keep their original invocation path.
        var variants = models.get(source);
        if (variants != null && variants[visible] != null) {
            if (METRICS) viewHits.increment();
            return variants[visible];
        }
        var result = FrozenNativeModels.visibleModel(source,visible);
        if (METRICS && FrozenNativeModels.quadCount(result)==0) emptyViews.increment();
        int charge = Math.max(1,parts) + (variants==null?16:0);
        if (viewParts+charge<=MAX_VIEW_PARTS) {
            if (variants==null) { variants=new BlockStateModel[64];models.put(source,variants); }
            variants[visible]=result;viewParts+=charge;
        }
        return result;
    }
}
