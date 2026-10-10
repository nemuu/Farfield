package dev.farfield.client;

import dev.farfield.FarField;
import dev.farfield.client.render.LodRenderer;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.neoforge.client.event.RenderFrameEvent;

/** One-shot timings from the installed client, with no per-frame diagnostics after reporting. */
final class TargetTelemetry {
    private static final long SECOND = 1_000_000_000L;
    private final TerrainCache terrain;
    private final LodRenderer renderer;
    private ClientLevel level;
    private long firstWorldCandidate, firstPlayable, firstComplete, steadyStart, secondStart, lastFrame;
    private long totalFrames, secondFrames, maximumGap, secondPrepare, secondDraw;
    private double minimumSecondFps = Double.POSITIVE_INFINITY, minimumFocusedFps = Double.POSITIVE_INFINITY;
    private final double[] oneSecondFps = new double[60];
    private final double[] oneSecondPrepareMs = new double[60], oneSecondDrawMs = new double[60];
    private int fullSeconds, secondsBelow1200, focusedSecondsBelow1200, last30SecondsBelow1200,
            unfocusedSeconds, throttledSeconds;
    private double startX, startY, startZ, startYaw, startPitch;
    private String firstFingerprint, steadyFingerprint, firstGeometryFingerprint, steadyGeometryFingerprint;
    private boolean reported, modeEnabled;

    TargetTelemetry(TerrainCache terrain, LodRenderer renderer) {
        this.terrain = terrain;
        this.renderer = renderer;
    }

    void register(IEventBus bus) {
        bus.addListener(this::frameStart);
        bus.addListener(this::frameEnd);
    }

    private void reset(ClientLevel next) {
        level = next;
        firstWorldCandidate = firstPlayable = firstComplete = steadyStart = secondStart = lastFrame = 0;
        totalFrames = secondFrames = maximumGap = secondPrepare = secondDraw = 0;
        minimumSecondFps = minimumFocusedFps = Double.POSITIVE_INFINITY;
        fullSeconds = secondsBelow1200 = focusedSecondsBelow1200 = last30SecondsBelow1200 =
                unfocusedSeconds = throttledSeconds = 0;
        firstFingerprint = steadyFingerprint = firstGeometryFingerprint = steadyGeometryFingerprint = null;
        reported = modeEnabled = false;
    }

    private void frameStart(RenderFrameEvent.Pre ignored) {
        var mc = Minecraft.getInstance();
        if (mc.level != level) reset(mc.level);
        if (reported || firstPlayable != 0 || mc.level == null || mc.player == null
                || mc.gui.overlay() != null) return;
        if (firstWorldCandidate == 0) firstWorldCandidate = System.nanoTime();
        if (mc.gui.screen() != null) return;
        firstPlayable = System.nanoTime();
        modeEnabled = terrain.enabledForTelemetry();
    }

    private void frameEnd(RenderFrameEvent.Post ignored) {
        if (reported || firstPlayable == 0) return;
        var mc = Minecraft.getInstance();
        if (mc.level != level || mc.player == null) return;
        if (terrain.enabledForTelemetry() != modeEnabled) { reported = true; return; }
        long now = System.nanoTime();
        if (firstComplete == 0) {
            if (modeEnabled && !terrain.fullViewReadyForTelemetry()) return;
            firstComplete = now;
            firstFingerprint = renderer.debugFrameFingerprint();
            firstGeometryFingerprint = renderer.debugActiveFingerprint();
            FarField.LOGGER.info("FARFIELD_TARGET_LOAD mode={} firstCompleteMs={} worldCandidateToPlayableMs={} prepareMs={} drawMs={} desiredNodes={} renderedTiles={} residentQuads={} geometry={} frame={} oitStages={} ssao={}",
                    modeEnabled ? "on" : "off", (firstComplete - firstPlayable) / 1e6,
                    (firstPlayable - firstWorldCandidate) / 1e6,
                    renderer.prepareNanosLastFrame() / 1e6, renderer.drawNanosLastFrame() / 1e6,
                    terrain.desiredNodeCountForTelemetry(),
                    renderer.renderedTileCount(), renderer.residentQuads(), firstGeometryFingerprint,
                    firstFingerprint, renderer.oitStageMask(), renderer.debugSsao().get("active"));
            return;
        }
        if (now - firstComplete < 3 * SECOND) return;
        if (steadyStart == 0) {
            steadyStart = secondStart = lastFrame = System.nanoTime();
            startX = mc.player.getX(); startY = mc.player.getY(); startZ = mc.player.getZ();
            startYaw = mc.player.getYRot(); startPitch = mc.player.getXRot();
            steadyFingerprint = renderer.debugFrameFingerprint();
            steadyGeometryFingerprint = renderer.debugActiveFingerprint();
            return;
        }
        maximumGap = Math.max(maximumGap, now - lastFrame);
        lastFrame = now;
        totalFrames++;
        secondFrames++;
        secondPrepare += renderer.prepareNanosLastFrame();
        secondDraw += renderer.drawNanosLastFrame();
        if (now - secondStart >= SECOND) {
            double fps = secondFrames * (double) SECOND / (now - secondStart);
            if (fullSeconds < oneSecondFps.length) {
                oneSecondFps[fullSeconds] = fps;
                oneSecondPrepareMs[fullSeconds] = secondPrepare / 1e6 / secondFrames;
                oneSecondDrawMs[fullSeconds] = secondDraw / 1e6 / secondFrames;
            }
            minimumSecondFps = Math.min(minimumSecondFps, fps);
            if (fps < 1200) secondsBelow1200++;
            boolean focused = mc.getWindow().isFocused();
            boolean unthrottled = mc.getFramerateLimitTracker().getThrottleReason()
                    == com.mojang.blaze3d.platform.FramerateLimitTracker.FramerateThrottleReason.NONE;
            if (!focused) unfocusedSeconds++;
            if (!unthrottled) throttledSeconds++;
            if (focused && unthrottled) {
                minimumFocusedFps = Math.min(minimumFocusedFps, fps);
                if (fps < 1200) focusedSecondsBelow1200++;
                if (fps < 1200 && fullSeconds >= 30) last30SecondsBelow1200++;
            }
            fullSeconds++;
            secondFrames = secondPrepare = secondDraw = 0;
            secondStart = now;
        }
        if (now - steadyStart < 60 * SECOND) return;
        reported = true;
        String endFingerprint = renderer.debugFrameFingerprint();
        String endGeometryFingerprint = renderer.debugActiveFingerprint();
        boolean stationary = Math.abs(mc.player.getX() - startX) < 0.05
                && Math.abs(mc.player.getY() - startY) < 0.05
                && Math.abs(mc.player.getZ() - startZ) < 0.05
                && Math.abs(mc.player.getYRot() - startYaw) < 0.5
                && Math.abs(mc.player.getXRot() - startPitch) < 0.5;
        StringBuilder fpsSeries = new StringBuilder(), prepareSeries = new StringBuilder(), drawSeries = new StringBuilder();
        for (int i = 0; i < Math.min(fullSeconds, oneSecondFps.length); i++) {
            if (i != 0) { fpsSeries.append(','); prepareSeries.append(','); drawSeries.append(','); }
            fpsSeries.append(Math.round(oneSecondFps[i]));
            prepareSeries.append(Math.round(oneSecondPrepareMs[i] * 1000) / 1000.0);
            drawSeries.append(Math.round(oneSecondDrawMs[i] * 1000) / 1000.0);
        }
        FarField.LOGGER.info("FARFIELD_TARGET_STATIC mode={} seconds={} frames={} meanFps={} minOneSecondFps={} minFocusedFps={} secondsBelow1200={} focusedSecondsBelow1200={} last30SecondsBelow1200={} maxFrameMs={} stationary={} stableGeometry={} stableNativeMasks={} sameGeometryAsFirstComplete={} focusedSeconds={} unthrottledSeconds={} geometry={} frame={} fps1s={} prepareMs1s={} drawMs1s={} gpu={}",
                modeEnabled ? "on" : "off", (now - steadyStart) / 1e9, totalFrames,
                totalFrames * (double) SECOND / (now - steadyStart),
                minimumSecondFps, minimumFocusedFps, secondsBelow1200, focusedSecondsBelow1200,
                last30SecondsBelow1200, maximumGap / 1e6, stationary,
                steadyGeometryFingerprint.equals(endGeometryFingerprint), steadyFingerprint.equals(endFingerprint),
                firstGeometryFingerprint.equals(endGeometryFingerprint), fullSeconds - unfocusedSeconds,
                fullSeconds - throttledSeconds, endGeometryFingerprint, endFingerprint,
                fpsSeries, prepareSeries, drawSeries,
                Boolean.getBoolean("farfield.gpuTimestamps") ? renderer.debugGpuCulling() : "disabled");
    }
}
