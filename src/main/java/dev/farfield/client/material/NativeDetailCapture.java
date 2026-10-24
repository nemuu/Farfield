package dev.farfield.client.material;

import com.mojang.blaze3d.vertex.QuadInstance;
import com.mojang.blaze3d.vertex.VertexConsumer;
import dev.farfield.FarField;
import dev.farfield.lod.QuadMesh;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;
import java.util.concurrent.atomic.LongAdder;
import net.minecraft.client.Minecraft;
import net.minecraft.client.model.geom.builders.UVPair;
import net.minecraft.client.renderer.block.BlockAndTintGetter;
import net.minecraft.client.renderer.block.FluidModel;
import net.minecraft.client.renderer.block.FluidRenderer;
import net.minecraft.client.renderer.block.ModelBlockRenderer;
import net.minecraft.client.renderer.block.dispatch.BlockStateModel;
import net.minecraft.client.renderer.chunk.ChunkSectionLayer;
import net.minecraft.client.renderer.texture.TextureAtlas;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.client.resources.model.geometry.BakedQuad;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.block.Block;
import net.minecraft.util.ARGB;
import net.minecraft.util.LightCoordsUtil;
import net.minecraft.world.level.block.RenderShape;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.FluidState;

/** Client-thread native tessellation of selected L0 cells; an entire cell commits or falls back. */
public final class NativeDetailCapture {
    private static final int MAX_CELL_QUADS = 256;
    private static final int MAX_TILE_QUADS = 65_536;
    private static final int MAX_PALETTE_BYTES = 3 * 1024 * 1024;
    // NeoForge enhanced lighting needs one block; its vanilla fallback also tests blocks two away.
    private static final int LIGHTING_HALO = 2;
    private static final int KNOWN_EXTENT = 16 + LIGHTING_HALO * 2;
    private static final LongAdder capturedCells = new LongAdder(), capturedQuads = new LongAdder(),
            missingHaloFallbacks = new LongAdder(), entityProxyFallbacks = new LongAdder(),
            unsupportedFallbacks = new LongAdder(), capacityFallbacks = new LongAdder();

    public record Statistics(long capturedCells, long capturedQuads, long missingHaloFallbacks,
                             long entityProxyFallbacks, long unsupportedFallbacks, long capacityFallbacks) {}
    public static Statistics statistics() {
        return new Statistics(capturedCells.sum(), capturedQuads.sum(), missingHaloFallbacks.sum(),
                entityProxyFallbacks.sum(), unsupportedFallbacks.sum(), capacityFallbacks.sum());
    }

    private record Surface(float[] positions, String material, int light, int face, int layer, int color, CornerLighting corners) {}
    public interface ModelAccess {
        String key(BlockState state);
        BlockStateModel blockModel(BlockState state, BlockPos pos);
        FluidModel fluidModel(FluidState state);
    }
    private final ModelAccess access;
    private final BlockAndTintGetter world;
    private final Predicate<BlockPos> known;
    // This capture reads one stable snapshot. Allocate only the Y planes touched by its detail cells.
    private final byte[][] knownLayers;
    /** Per cell row (y relative to the tile): 1 when the whole lighting-halo band is known, 2 when not, 0 unchecked. */
    private final byte[] haloRows;
    private final BlockPos.MutableBlockPos knownPosition = new BlockPos.MutableBlockPos();
    private final int[] quadValidation = new int[8];
    private final int cellSize;
    private final int originX, originZ, minY;
    private final ModelBlockRenderer blocks;
    private final FluidRenderer fluids;
    private final List<Surface> surfaces = new ArrayList<>();
    private final List<Integer> cells = new ArrayList<>();
    private final Map<String, Integer> palette = new HashMap<>();
    private int paletteBytes;
    private final NativeGeometryReuse reuse;
    private final List<Surface> pending = new ArrayList<>();
    private final Map<String,Integer> additions = new HashMap<>();

    public NativeDetailCapture(BlockAndTintGetter world, Predicate<BlockPos> known, int chunkX, int chunkZ, int minY, int cellSize) {
        this(world, known, chunkX, chunkZ, minY, cellSize, liveBlocks(),
                new FluidRenderer(Minecraft.getInstance().getModelManager().getFluidStateModelSet()), new ModelAccess() {
                    public String key(BlockState state) { return MaterialResolver.key(state); }
                    public BlockStateModel blockModel(BlockState state, BlockPos pos) {
                        return Minecraft.getInstance().getModelManager().getBlockStateModelSet().get(state);
                    }
                    public FluidModel fluidModel(FluidState state) {
                        return Minecraft.getInstance().getModelManager().getFluidStateModelSet().get(state);
                    }
                });
    }
    private static ModelBlockRenderer liveBlocks() {
        if (!Minecraft.getInstance().isSameThread()) throw new IllegalStateException("Live native capture requires client thread");
        return new ModelBlockRenderer(Minecraft.getInstance().options.ambientOcclusion().get(), false, Minecraft.getInstance().getBlockColors());
    }
    /** Worker path: renderers are exclusive to this task and access only frozen model inputs. */
    public NativeDetailCapture(BlockAndTintGetter world, Predicate<BlockPos> known, int chunkX, int chunkZ, int minY, int cellSize,
                               ModelBlockRenderer blocks, FluidRenderer fluids, ModelAccess access) {
        this(world,known,chunkX,chunkZ,minY,cellSize,blocks,fluids,access,NativeGeometryReuse.ENABLED);
    }
    /** Explicit reference mode is used by the in-game byte-equivalence check. */
    public NativeDetailCapture(BlockAndTintGetter world, Predicate<BlockPos> known, int chunkX, int chunkZ, int minY, int cellSize,
                               ModelBlockRenderer blocks, FluidRenderer fluids, ModelAccess access, boolean reuseStatic) {
        reuse = reuseStatic ? new NativeGeometryReuse() : null;
        if (cellSize != 1) throw new IllegalArgumentException("Native detail cells must be one block wide");
        this.cellSize = cellSize;
        this.world = world; this.known = known; this.originX = chunkX * 16; this.originZ = chunkZ * 16; this.minY = minY;
        knownLayers = new byte[world.getHeight()][];
        haloRows = new byte[world.getHeight() + 1];
        // AO preference is part of the derived-cache resource identity.
        // Retain boundary faces: the neighboring displayed coarse proxy may differ from its source blocks.
        this.blocks = java.util.Objects.requireNonNull(blocks);
        this.fluids = java.util.Objects.requireNonNull(fluids);
        this.access = java.util.Objects.requireNonNull(access);
        palette.put("", 0);
    }

    /** Local x/z/y are block coordinates, with y relative to tile.minY. */
    public void captureCell(int x, int y, int z, int cellIndex) {
        var base = new BlockPos(originX + x, minY + y, originZ + z);
        boolean selected = false;
        for (int dy = 0; dy < cellSize; dy++) for (int dz = 0; dz < cellSize; dz++) for (int dx = 0; dx < cellSize; dx++) {
            BlockPos pos = base.offset(dx, dy, dz);
            BlockState state = world.getBlockState(pos);
            if (!state.isAir() && (!state.getFluidState().isEmpty()
                    || state.getRenderShape() == RenderShape.MODEL)) selected = true;
        }
        if (!selected) return;
        // A fully known halo band proves every cell halo in that row; otherwise check this cell exactly.
        if (!haloRowKnown(y)) for (int dy = -LIGHTING_HALO; dy < cellSize + LIGHTING_HALO; dy++)
            for (int dz = -LIGHTING_HALO; dz < cellSize + LIGHTING_HALO; dz++)
                for (int dx = -LIGHTING_HALO; dx < cellSize + LIGHTING_HALO; dx++) {
            if (!known(x + dx, y + dy, z + dz)) {
                missingHaloFallbacks.increment();
                return;
            }
        }
        pending.clear();
        try {
            for (int dy = 0; dy < cellSize; dy++) for (int dz = 0; dz < cellSize; dz++) for (int dx = 0; dx < cellSize; dx++) {
                BlockPos pos = base.offset(dx, dy, dz);
                BlockState state = world.getBlockState(pos);
                if (state.isAir()) continue;
                String source = access.key(state);
                // A MODEL block entity can contribute ordinary static block-state quads.
                // Its BER is not captured; an invisible or empty static model must keep
                // the complete coarse proxy instead of silently deleting the cell.
                if (state.hasBlockEntity() && state.getRenderShape() != RenderShape.MODEL)
                    throw new EntityProxyFallback();
                if (!state.getFluidState().isEmpty()) {
                    FluidModel model = access.fluidModel(state.getFluidState());
                    // A custom renderer can use arbitrary sprites/formats. Keep a visible proxy until supported.
                    if (model.customRenderer() != null) throw new UnsupportedOperationException("Custom fluid renderer: " + source);
                    FluidConsumer consumer = new FluidConsumer(pending, source, model, (pos.getY() & ~15) - minY);
                    fluids.tesselate(world, pos, layer -> consumer, state, state.getFluidState());
                    if (consumer.vertex != 0) throw new IllegalArgumentException("Incomplete native fluid quad");
                }
                if (state.getRenderShape() == RenderShape.MODEL) {
                    var model = access.blockModel(state, pos);
                    if (model == null && state.hasBlockEntity()) throw new EntityProxyFallback();
                    if (model == null) throw new UnsupportedOperationException("Missing native model: " + source);
                    if (state.hasBlockEntity()) {
                        String modelType = model.getClass().getName();
                        if (!modelType.startsWith("net.minecraft.client.resources.model.")
                                && !modelType.startsWith("net.minecraft.client.renderer.block.dispatch.")
                                && !modelType.startsWith("dev.farfield.client.material.FrozenNativeModels$"))
                            throw new EntityProxyFallback();
                    }
                    int beforeModel = pending.size();
                    // Cull resource-declared boundary faces before native AO work. Keep section
                    // seams because an adjacent displayed coarse proxy may have a different shape.
                    model = visibleModel(model, world, pos, state);
                    blocks.tesselateBlock((ox, oy, oz, quad, instance) -> blockQuad(pending, source, ox, oy, oz, quad, instance),
                            x + dx, y + dy, z + dz, world, pos, state, model, state.getSeed(pos));
                    if (state.hasBlockEntity() && pending.size() == beforeModel) throw new EntityProxyFallback();
                }
            }
            if (surfaces.size() + pending.size() > MAX_TILE_QUADS) throw new CapacityException();
            additions.clear();
            int extraBytes = 0;
            for (Surface surface : pending) {
                for (int vertex = 0; vertex < 4; vertex++) {
                    float px = surface.positions[vertex * 3], py = surface.positions[vertex * 3 + 1], pz = surface.positions[vertex * 3 + 2];
                    if (px < -1.5f || px > 17.5f || pz < -1.5f || pz > 17.5f || py < -1.5f || py > world.getHeight() + 1.5f)
                        throw new IllegalArgumentException("Native model exceeds tile overhang allowance");
                }
                // Validate packed coordinates before the cell can replace its coarse proxy.
                QuadMesh.writeQuad(quadValidation, 0, surface.positions, 1, surface.light, surface.face,
                        surface.layer, surface.color, true);
                if (!palette.containsKey(surface.material) && !additions.containsKey(surface.material)) {
                    int bytes = surface.material.getBytes(StandardCharsets.UTF_8).length;
                    if (bytes > 4096) throw new CapacityException();
                    additions.put(surface.material, bytes); extraBytes += bytes;
                }
            }
            if (palette.size() + additions.size() > 65_536 || paletteBytes + extraBytes > MAX_PALETTE_BYTES) throw new CapacityException();
            for (Surface surface : pending) palette.computeIfAbsent(surface.material, ignored -> palette.size());
            paletteBytes += extraBytes;
            surfaces.addAll(pending); cells.add(cellIndex);
            capturedCells.increment(); capturedQuads.add(pending.size());
        } catch (CapacityException exception) {
            capacityFallbacks.increment();
            if (capacityFallbacks.sum() == 1) FarField.LOGGER.warn("FarField detail capacity reached; affected cells retain coarse geometry");
        } catch (EntityProxyFallback exception) {
            entityProxyFallbacks.increment();
        } catch (RuntimeException exception) {
            unsupportedFallbacks.increment();
            if (unsupportedFallbacks.sum() <= 4) FarField.LOGGER.warn("FarField cannot capture detail at {}; retaining complete cell proxy", base, exception);
        }
    }

    private net.minecraft.client.renderer.block.dispatch.BlockStateModel visibleModel(
            net.minecraft.client.renderer.block.dispatch.BlockStateModel source, BlockAndTintGetter world,
            BlockPos pos, BlockState state) {
        int visible = 0;
        for (Direction direction : Direction.values()) {
            int coordinate = direction.getAxis() == Direction.Axis.X ? pos.getX()
                    : direction.getAxis() == Direction.Axis.Y ? pos.getY() : pos.getZ();
            boolean seam = (coordinate & 15) == (direction.getAxisDirection() == Direction.AxisDirection.POSITIVE ? 15 : 0);
            if (seam || Block.shouldRenderFace(world, pos, state, world.getBlockState(pos.relative(direction)), direction))
                visible |= 1 << direction.ordinal();
        }
        if(reuse!=null){var cached=reuse.visibleModel(source,visible);if(cached!=null)return cached;}
        return new VisibleModel(source, visible);
    }

    private record VisibleModel(net.minecraft.client.renderer.block.dispatch.BlockStateModel source, int visible)
            implements net.minecraft.client.renderer.block.dispatch.BlockStateModel {
        @Override public void collectParts(net.minecraft.util.RandomSource random,
                List<net.minecraft.client.renderer.block.dispatch.BlockStateModelPart> output) {
            var parts = new ArrayList<net.minecraft.client.renderer.block.dispatch.BlockStateModelPart>();
            source.collectParts(random, parts); append(parts, output);
        }
        @Override public void collectParts(BlockAndTintGetter world, BlockPos pos, BlockState state,
                net.minecraft.util.RandomSource random, List<net.minecraft.client.renderer.block.dispatch.BlockStateModelPart> output) {
            var parts = new ArrayList<net.minecraft.client.renderer.block.dispatch.BlockStateModelPart>();
            source.collectParts(world, pos, state, random, parts); append(parts, output);
        }
        private void append(List<net.minecraft.client.renderer.block.dispatch.BlockStateModelPart> parts,
                List<net.minecraft.client.renderer.block.dispatch.BlockStateModelPart> output) {
            for (var part : parts) output.add(new VisiblePart(part, visible));
        }
        @Override public net.minecraft.client.resources.model.sprite.Material.Baked particleMaterial() { return source.particleMaterial(); }
        @Override public int materialFlags() { return source.materialFlags(); }
    }
    private record VisiblePart(net.minecraft.client.renderer.block.dispatch.BlockStateModelPart source, int visible)
            implements net.minecraft.client.renderer.block.dispatch.BlockStateModelPart {
        @Override public List<BakedQuad> getQuads(Direction direction) {
            return direction == null || (visible & (1 << direction.ordinal())) != 0 ? source.getQuads(direction) : List.of();
        }
        @Override public boolean useAmbientOcclusion() { return source.useAmbientOcclusion(); }
        @Override public net.minecraft.util.TriState ambientOcclusion() { return source.ambientOcclusion(); }
        @Override public net.minecraft.client.resources.model.sprite.Material.Baked particleMaterial() { return source.particleMaterial(); }
        @Override public int materialFlags() { return source.materialFlags(); }
    }

    private boolean haloRowKnown(int y) {
        if (y < 0 || y >= haloRows.length) return false;
        if (haloRows[y] == 0) {
            boolean complete = true;
            for (int dy = -LIGHTING_HALO; complete && dy <= LIGHTING_HALO; dy++)
                for (int dz = -LIGHTING_HALO; complete && dz < 16 + LIGHTING_HALO; dz++)
                    for (int dx = -LIGHTING_HALO; dx < 16 + LIGHTING_HALO; dx++)
                        if (!known(dx, y + dy, dz)) { complete = false; break; }
            haloRows[y] = (byte) (complete ? 1 : 2);
        }
        return haloRows[y] == 1;
    }

    private boolean known(int x, int y, int z) {
        int worldY = minY + y, layerY = worldY - world.getMinY();
        // Dimension padding has always been accepted without querying the source predicate.
        if (layerY < 0 || layerY >= knownLayers.length) return true;
        int cacheX = x + LIGHTING_HALO, cacheZ = z + LIGHTING_HALO;
        if (cacheX < 0 || cacheX >= KNOWN_EXTENT || cacheZ < 0 || cacheZ >= KNOWN_EXTENT)
            return known.test(knownPosition.set(originX + x, worldY, originZ + z));
        byte[] layer = knownLayers[layerY];
        if (layer == null) knownLayers[layerY] = layer = new byte[KNOWN_EXTENT * KNOWN_EXTENT];
        int index = cacheX + cacheZ * KNOWN_EXTENT;
        if (layer[index] == 0)
            layer[index] = (byte) (known.test(knownPosition.set(originX + x, worldY, originZ + z)) ? 1 : 2);
        return layer[index] == 1;
    }

    public int[] detailCells() { return cells.stream().mapToInt(Integer::intValue).sorted().toArray(); }
    public QuadMesh mesh() {
        int[] words = new int[surfaces.size() * 8];
        int[] attributes = new int[surfaces.size() * QuadMesh.CORNER_WORDS];
        for (int i = 0; i < surfaces.size(); i++) {
            Surface surface = surfaces.get(i);
            QuadMesh.writeQuad(words, i, surface.positions, palette.get(surface.material), surface.light,
                    surface.face, surface.layer, surface.color, true);
            int[] colors = surface.corners.colors(), lights = surface.corners.lights();
            for (int corner = 0; corner < 4; corner++) {
                attributes[i * QuadMesh.CORNER_WORDS + corner] = colors[corner];
                attributes[i * QuadMesh.CORNER_WORDS + 4] |= lights[corner] << (corner * 8);
            }
        }
        String[] keys = new String[palette.size()];
        palette.forEach((key, id) -> keys[id] = key);
        return new QuadMesh(words, surfaces.size(), keys, attributes);
    }

    private void blockQuad(List<Surface> result, String source, float x, float y, float z,
                                  BakedQuad quad, QuadInstance instance) {
        float[] positions = new float[12], uv = reuse==null?new float[8]:null;
        int[] colors = new int[4], light = new int[4];
        for (int vertex = 0; vertex < 4; vertex++) {
            var position = quad.position(vertex);
            positions[vertex * 3] = x + position.x(); positions[vertex * 3 + 1] = y + position.y(); positions[vertex * 3 + 2] = z + position.z();
            if(uv!=null){uv[vertex * 2] = UVPair.unpackU(quad.packedUV(vertex)); uv[vertex * 2 + 1] = UVPair.unpackV(quad.packedUV(vertex));}
            colors[vertex] = ARGB.multiply(instance.getColor(vertex), quad.bakedColors().color(vertex));
            light[vertex] = instance.getLightCoordsWithEmission(vertex, quad.materialInfo().lightEmission());
        }
        if(reuse==null)add(result, source, quad.materialInfo().sprite(), layer(quad.materialInfo().layer()), positions, uv, colors, light);
        else {var material=reuse.material(source,quad);append(result,material.key(),material.layer(),positions,colors,light);}
    }

    private static void add(List<Surface> result, String source, TextureAtlasSprite sprite, int layer,
                            float[] positions, float[] uv, int[] colors, int[] light) {
        if (result.size() >= MAX_CELL_QUADS) throw new CapacityException();
        if (!sprite.atlasLocation().equals(TextureAtlas.LOCATION_BLOCKS)) throw new IllegalArgumentException("Non-block atlas detail sprite");
        float[] local = new float[8];
        for (int i = 0; i < 4; i++) {
            // Quantization removes atlas floating-point placement noise while retaining native flow rotation.
            local[i * 2] = Math.round((uv[i * 2] - sprite.getU0()) / (sprite.getU1() - sprite.getU0()) * 65536f) / 65536f;
            local[i * 2 + 1] = Math.round((uv[i * 2 + 1] - sprite.getV0()) / (sprite.getV1() - sprite.getV0()) * 65536f) / 65536f;
        }
        String key = DetailMaterialKey.encode(source, DetailMaterialKey.spriteName(sprite.contents().name()), layer, local);
        append(result,key,layer,positions,colors,light);
    }
    private static void append(List<Surface> result,String key,int layer,float[] positions,int[] colors,int[] light) {
        if(result.size()>=MAX_CELL_QUADS)throw new CapacityException();
        int a = 0, r = 0, g = 0, b = 0, block = 0, sky = 0;
        int[] cornerLights = new int[4];
        for (int i = 0; i < 4; i++) {
            a += colors[i] >>> 24; r += colors[i] >>> 16 & 255; g += colors[i] >>> 8 & 255; b += colors[i] & 255;
            block = Math.max(block, LightCoordsUtil.block(light[i])); sky = Math.max(sky, LightCoordsUtil.sky(light[i]));
            cornerLights[i] = LightCoordsUtil.block(light[i]) | LightCoordsUtil.sky(light[i]) << 4;
        }
        result.add(new Surface(positions, key, block | sky << 4, face(positions), layer,
                a / 4 << 24 | r / 4 << 16 | g / 4 << 8 | b / 4, new CornerLighting(colors, cornerLights)));
    }

    private static int face(float[] p) {
        float ax = p[3] - p[0], ay = p[4] - p[1], az = p[5] - p[2];
        float bx = p[6] - p[0], by = p[7] - p[1], bz = p[8] - p[2];
        float nx = ay * bz - az * by, ny = az * bx - ax * bz, nz = ax * by - ay * bx;
        if (Math.abs(ny) >= Math.abs(nx) && Math.abs(ny) >= Math.abs(nz)) return ny < 0 ? 2 : 3;
        if (Math.abs(nx) >= Math.abs(nz)) return nx < 0 ? 0 : 1;
        return nz < 0 ? 4 : 5;
    }
    private static int layer(ChunkSectionLayer layer) { return switch (layer) { case SOLID -> 0; case CUTOUT -> 1; case TRANSLUCENT -> 2; }; }
    private static final class CapacityException extends RuntimeException {}
    private static final class EntityProxyFallback extends RuntimeException {
        private EntityProxyFallback() { super(null, null, false, false); }
    }

    /** FluidRenderer invokes the full vertex overload; custom fluid formats are explicitly rejected above. */
    private static final class FluidConsumer implements VertexConsumer {
        private final List<Surface> result;
        private final String source;
        private final FluidModel model;
        private final int offsetY;
        private int vertex;
        private float[] positions = new float[12], uv = new float[8];
        private int[] colors = new int[4], light = new int[4];
        private FluidConsumer(List<Surface> result, String source, FluidModel model, int offsetY) {
            this.result = result; this.source = source; this.model = model; this.offsetY = offsetY;
        }
        @Override public void addVertex(float x, float y, float z, int color, float u, float v, int overlay, int packedLight, float nx, float ny, float nz) {
            positions[vertex * 3] = x; positions[vertex * 3 + 1] = y + offsetY; positions[vertex * 3 + 2] = z;
            uv[vertex * 2] = u; uv[vertex * 2 + 1] = v; colors[vertex] = color; light[vertex] = packedLight;
            if (++vertex == 4) {
                TextureAtlasSprite sprite = null;
                var candidates = new TextureAtlasSprite[]{model.stillMaterial().sprite(), model.flowingMaterial().sprite(),
                        model.overlayMaterial() == null ? null : model.overlayMaterial().sprite()};
                for (var candidate : candidates) if (candidate != null && contains(candidate, uv)) { sprite = candidate; break; }
                if (sprite == null) throw new IllegalArgumentException("Unrecognized native fluid sprite");
                add(result, source, sprite, layer(model.layer()), positions, uv, colors, light);
                positions = new float[12]; uv = new float[8]; colors = new int[4]; light = new int[4]; vertex = 0;
            }
        }
        private static boolean contains(TextureAtlasSprite sprite, float[] uv) {
            float epsilon = 0.0000001f;
            for (int i = 0; i < 4; i++) if (uv[i * 2] < sprite.getU0() - epsilon || uv[i * 2] > sprite.getU1() + epsilon
                    || uv[i * 2 + 1] < sprite.getV0() - epsilon || uv[i * 2 + 1] > sprite.getV1() + epsilon) return false;
            return true;
        }
        @Override public VertexConsumer addVertex(float x, float y, float z) { throw new UnsupportedOperationException("Unexpected native vertex format"); }
        @Override public VertexConsumer setColor(int r, int g, int b, int a) { return this; }
        @Override public VertexConsumer setColor(int color) { return this; }
        @Override public VertexConsumer setUv(float u, float v) { return this; }
        @Override public VertexConsumer setUv1(int u, int v) { return this; }
        @Override public VertexConsumer setUv2(int u, int v) { return this; }
        @Override public VertexConsumer setUv3(float u, float v) { return this; }
        @Override public VertexConsumer setNormal(float x, float y, float z) { return this; }
        @Override public VertexConsumer setLineWidth(float width) { return this; }
    }
}
