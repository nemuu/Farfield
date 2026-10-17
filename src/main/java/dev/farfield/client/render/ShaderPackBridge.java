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

/** Optional Vulkan shader-pack handshake. All frame methods run on the render thread. */
public final class ShaderPackBridge {
    public static final int API_VERSION = 3;
    private static volatile BooleanSupplier orderedTransparencyOwner = () -> false;
    private static boolean nativeWorldFrame;
    private static float jitterPixelsX, jitterPixelsY;
    private static volatile String status = "shader loader unavailable";
    private static boolean reportedDraw;
    private static boolean reportedTranslucent;
    private static boolean reportedShadow;
    private static boolean reportedUnsupported;
    private static LodRenderer renderer;

    private ShaderPackBridge() {}

    public static int apiVersion() { return API_VERSION; }

    /** Geometry ABI stays in FarField; each package owns its shading pipeline and bindings. */
    public record Program(CompiledRenderPipeline pipeline, Consumer<RenderPass> bind) {
        public Program { Objects.requireNonNull(pipeline); Objects.requireNonNull(bind); }
    }

    public static boolean compactGeometry() { return LodRenderer.compactGeometry(); }
    public static RenderPipeline.Builder pipelineBuilder(Identifier location) {
        return LodRenderer.distantPipelineBuilder(location);
    }
    public static String vertexSource() { return LodRenderer.distantVertexSource(); }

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

    /** Brackets LevelRenderer.render, including its ordinary NeoForge stage callbacks. */
    public static void beginFrame(boolean replacesWorld, boolean supported, float pixelOffsetX, float pixelOffsetY) {
        nativeWorldFrame = replacesWorld;
        if (!Float.isFinite(pixelOffsetX) || !Float.isFinite(pixelOffsetY))
            throw new IllegalArgumentException("Non-finite distant terrain jitter");
        jitterPixelsX = pixelOffsetX;
        jitterPixelsY = pixelOffsetY;
        status = !replacesWorld ? "standalone" : supported ? "native scene awaiting distant pass" : "native pack lacks distantTerrain-v1";
        if (replacesWorld && !supported && !reportedUnsupported) {
            reportedUnsupported = true;
            FarField.LOGGER.warn("Active native shader pack does not declare distantTerrain=farfield-v1; distant geometry is unavailable");
        }
    }
    public static void endFrame() { nativeWorldFrame = false; }
    public static boolean nativeWorldFrame() { return nativeWorldFrame; }
    public static String status() { return status; }

    /** The caller owns target lifetime and must have closed its own terrain render pass. */
    public static boolean renderOpaque(LevelRenderState state, RenderTarget target, Program program) {
        if (!nativeWorldFrame || renderer == null || program == null) return false;
        boolean drawn = renderer.drawShaderPackOpaque(state, target, jitterPixelsX, jitterPixelsY, program);
        status = drawn ? "native opaque drawn" : "native pass invoked; no distant draw yet";
        if (drawn && !reportedDraw) {
            reportedDraw = true;
            FarField.LOGGER.info("FarField distant geometry submitted into shader-pack HDR scene: {}x{}",
                    target.width, target.height);
        }
        return drawn;
    }

    public static boolean renderTranslucent(LevelRenderState state, RenderTarget target, Program program) {
        if (!nativeWorldFrame || renderer == null || program == null) return false;
        boolean drawn = renderer.drawShaderPackTranslucent(state, target, jitterPixelsX, jitterPixelsY, program);
        if (drawn) status = "native opaque and translucent drawn";
        if (drawn && !reportedTranslucent) {
            reportedTranslucent = true;
            FarField.LOGGER.info("FarField translucent geometry submitted into shader-pack scene");
        }
        return drawn;
    }

    /** A package-owned light target; the program decides projection, alpha and caster policy. */
    public static boolean renderShadow(LevelRenderState state, RenderTarget target, AABB bounds, Program program) {
        if (!nativeWorldFrame || renderer == null || program == null) return false;
        boolean drawn = renderer.drawShaderPackShadow(state, target, bounds, program);
        if (drawn && !reportedShadow) {
            reportedShadow = true;
            FarField.LOGGER.info("FarField distant geometry submitted into shader-pack shadow target");
        }
        return drawn;
    }
}
