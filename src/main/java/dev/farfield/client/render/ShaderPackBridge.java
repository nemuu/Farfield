package dev.farfield.client.render;

import dev.farfield.FarField;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.pipeline.CompiledRenderPipeline;
import com.mojang.renderpearl.api.pipeline.RenderPipeline;
import java.util.Objects;
import java.util.function.Consumer;
import java.util.function.BooleanSupplier;
import net.minecraft.client.renderer.state.level.LevelRenderState;
import com.mojang.blaze3d.pipeline.RenderTarget;
import net.minecraft.resources.Identifier;
import net.minecraft.world.phys.AABB;

/**
 * Optional Vulkan shader-loader handshake. A loader shades distant geometry with the active pack's own terrain
 * programs: FarField supplies the geometry bindings and two GLSL libraries, the loader maps their neutral values onto
 * its terrain vertex ABI. All frame methods run on the render thread.
 *
 * <p>Vertex library ({@link #vertexLibrary}): defines {@code FarfieldVertex farfieldVertex()}, which also writes
 * FarField's own varyings at {@code base..base+VARYINGS-1}. Fragment library ({@link #fragmentLibrary}): reads those
 * varyings and defines {@code bool farfieldDiscards()} and {@code vec4 farfieldAlbedo()} (unlit, may discard).
 */
public final class ShaderPackBridge {
    public static final int API_VERSION = 5;
    /** Interface locations FarField's varyings occupy after the caller's base location. */
    public static final int VARYINGS = 10;
    private static volatile BooleanSupplier orderedTransparencyOwner = () -> false;
    private static boolean nativeWorldFrame;
    private static volatile String status = "shader loader unavailable";
    private static boolean reportedDraw;
    private static boolean reportedTranslucent;
    private static boolean reportedShadow;
    private static boolean reportedUnsupported;
    private static LodRenderer renderer;

    private ShaderPackBridge() {}

    public static int apiVersion() { return API_VERSION; }

    /**
     * A pack program over FarField geometry. {@code depth}, when present, writes the opaque depth first with the
     * same vertex program, so the shading pass runs once per visible pixel. {@code indexed}/{@code indexedDepth} are
     * the same programs compiled with {@link #indexedDefine}; frames with indexed commands draw four vertices per quad
     * and skip back-facing face groups, others fall back to the plain pipelines. {@code equal}/{@code indexedEqual}
     * (API 5) shade with depth EQUAL and no depth write after a complete depth pass: pack programs that discard
     * never get early depth tests, so without them a depth pass saves no shading.
     */
    public record Program(CompiledRenderPipeline pipeline, CompiledRenderPipeline depth,
                          CompiledRenderPipeline indexed, CompiledRenderPipeline indexedDepth,
                          CompiledRenderPipeline equal, CompiledRenderPipeline indexedEqual, Consumer<RenderPass> bind) {
        public Program { Objects.requireNonNull(pipeline); Objects.requireNonNull(bind); }
        public Program(CompiledRenderPipeline pipeline, CompiledRenderPipeline depth,
                       CompiledRenderPipeline indexed, CompiledRenderPipeline indexedDepth, Consumer<RenderPass> bind) {
            this(pipeline, depth, indexed, indexedDepth, null, null, bind);
        }
        public Program(CompiledRenderPipeline pipeline, Consumer<RenderPass> bind) { this(pipeline, null, null, null, bind); }
        Program depthOnly() { return depth == null ? null : new Program(depth, null, indexedDepth, null, bind); }
        /** The shading program for a pass whose depth is already complete, or null when the pack has none. */
        Program equalShading() {
            return equal == null || "false".equals(System.getProperty("farfield.packEqualShading")) ? null
                    : new Program(equal, null, indexedEqual, null, bind);
        }
    }

    /** False when FarField's geometry encoding cannot feed the libraries (farfield.geometry=expanded). */
    public static boolean supported() { return LodRenderer.compactGeometry(); }
    public static RenderPipeline.Builder pipelineBuilder(Identifier location) {
        return LodRenderer.distantPipelineBuilder(location);
    }
    /** Pipeline define for the shadow variants of both libraries. */
    public static String shadowDefine() { return "LOD_PACK_SHADOW"; }
    /** Pipeline define for the indexed variants of opaque programs, or null when FarField has no indexed quads. */
    public static String indexedDefine() { return LodRenderer.indexedQuadsAvailable() ? "LOD_INDEXED_QUADS" : null; }
    /** Pipeline define for programs that draw the translucent layer. */
    public static String translucentDefine() { return "LOD_TRANSLUCENT"; }
    public static String vertexLibrary(int base) { return library(base, "lod_compact_vertex.glsl"); }
    public static String fragmentLibrary(int base) { return library(base, "lod_surface.glsl"); }
    /** A complete fragment program for the depth pass that pairs with an adapted vertex program. */
    public static String depthFragmentSource(int base) {
        return "#version 450\n" + locations(base) + "#define LOD_DEPTH_ONLY\n#include <farfield:lod_surface.glsl>\n";
    }
    private static String library(int base, String file) {
        return "#define FARFIELD_ABI_LIBRARY\n" + locations(base) + "#include <farfield:" + file + ">\n";
    }
    private static String locations(int base) {
        if (base < 0) throw new IllegalArgumentException("Negative varying base");
        var text = new StringBuilder();
        for (int i = 0; i < VARYINGS; i++) text.append("#define LOD_LOC_").append(i).append(' ').append(base + i).append('\n');
        return text.toString();
    }

    public static void attach(LodRenderer value) { renderer = value; }

    /** Called once by a compatible shader loader, before it chooses the world transparency path. */
    public static void registerTransparencyOwner(BooleanSupplier owner) {
        orderedTransparencyOwner = owner == null ? () -> false : owner;
    }

    public static boolean shaderOwnsTransparency() { return orderedTransparencyOwner.getAsBoolean(); }

    /** Current distant coverage in blocks, or zero while no distant scene is ready. */
    public static int terrainRangeBlocks() {
        LodRenderer current = renderer;
        return current == null ? 0 : current.shaderPackTerrainRangeBlocks();
    }

    /**
     * Brackets LevelRenderer.render. {@code replacesWorld}: the loader draws the world itself, so FarField's own
     * passes stay idle; {@code supported}: the active pack has programs for distant geometry.
     */
    public static void beginFrame(boolean replacesWorld, boolean supported) {
        nativeWorldFrame = replacesWorld;
        status = !replacesWorld ? "standalone" : supported ? "native scene awaiting distant pass" : "native pack without terrain programs";
        if (replacesWorld && !supported && !reportedUnsupported) {
            reportedUnsupported = true;
            FarField.LOGGER.warn("Active shader pack has no terrain programs FarField can use; distant geometry is unavailable");
        }
    }
    public static void endFrame() { nativeWorldFrame = false; }
    public static boolean nativeWorldFrame() { return nativeWorldFrame; }
    public static String status() { return status; }

    /** The caller owns target lifetime and must have closed its own terrain render pass. */
    public static boolean renderOpaque(LevelRenderState state, RenderTarget target, Program program) {
        if (!nativeWorldFrame || renderer == null || program == null) return false;
        boolean drawn = renderer.drawShaderPackOpaque(state, target, program);
        status = drawn ? "native opaque drawn" : "native pass invoked; no distant draw yet";
        if (drawn && !reportedDraw) {
            reportedDraw = true;
            FarField.LOGGER.info("FarField distant geometry drawn with the shader pack's terrain program: {}x{}",
                    target.width, target.height);
        }
        return drawn;
    }

    public static boolean renderTranslucent(LevelRenderState state, RenderTarget target, Program program) {
        if (!nativeWorldFrame || renderer == null || program == null) return false;
        boolean drawn = renderer.drawShaderPackTranslucent(state, target, program);
        if (drawn) status = "native opaque and translucent drawn";
        if (drawn && !reportedTranslucent) {
            reportedTranslucent = true;
            FarField.LOGGER.info("FarField translucent geometry drawn with the shader pack's program");
        }
        return drawn;
    }

    /**
     * Light-view casters inside {@code bounds} (world blocks). Positions reach the program relative to the integer
     * light origin, the frame the loader's own terrain casters use.
     */
    public static boolean renderShadow(LevelRenderState state, RenderTarget target, AABB bounds,
                                       double originX, double originY, double originZ, Program program) {
        if (!nativeWorldFrame || renderer == null || program == null) return false;
        boolean drawn = renderer.drawShaderPackShadow(state, target, bounds, originX, originY, originZ, program);
        if (drawn && !reportedShadow) {
            reportedShadow = true;
            FarField.LOGGER.info("FarField distant geometry drawn into the shader pack's shadow map");
        }
        return drawn;
    }
}
