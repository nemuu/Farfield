package dev.farfield.client;

import dev.farfield.FarField;
import dev.farfield.client.render.LodRenderer;
import dev.farfield.client.material.MaterialResolver;
import dev.farfield.lod.hierarchy.LodNodeKey;
import java.io.IOException;
import java.util.Set;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.fml.common.Mod;
import net.neoforged.fml.ModContainer;
import net.neoforged.neoforge.client.gui.IConfigScreenFactory;
import net.neoforged.neoforge.client.event.ModelEvent;
import net.neoforged.neoforge.common.NeoForge;

@Mod(value = FarField.MOD_ID, dist = Dist.CLIENT)
public final class FarFieldClient {
    private static LodRenderer activeRenderer;
    private static TerrainCache activeTerrain;
    private static FarFieldConfig startupConfig = FarFieldConfig.defaults();
    private static volatile boolean qualityTransparencyRequested = startupConfig.enabled() && startupConfig.preferOit();

    public static FarFieldConfig currentConfig() { return activeTerrain == null ? startupConfig : activeTerrain.config(); }
    public static boolean qualityTransparencyRequested() { return qualityTransparencyRequested; }

    /** Invoked by the client settings screen; writing must succeed before applying. */
    public static void applyConfig(FarFieldConfig config) throws IOException {
        config.save(FarFieldConfig.path());
        startupConfig = config;
        qualityTransparencyRequested = config.enabled() && config.preferOit();
        if (activeTerrain != null) activeTerrain.applyConfig(config);
    }

    public static boolean canResetCache() { return activeTerrain != null && activeTerrain.canResetCache(); }

    /** Invalidate the current dimension's cache across all resource signatures. */
    public static void resetCache() throws IOException {
        if (activeTerrain == null) throw new IOException("FarField terrain cache is not initialized");
        activeTerrain.resetCache();
    }

    /** Current-world snapshot for the import progress screen and local HUD. */
    public static dev.farfield.client.importer.LocalWorldImporter.Progress importProgress() {
        return activeTerrain == null ? null : activeTerrain.importProgress();
    }

    public static void cancelImport() { if (activeTerrain != null) activeTerrain.cancelImport(); }

    public static void blockChanged(ClientLevel level, BlockPos pos) {
        var stable = pos.immutable();
        Minecraft.getInstance().execute(() -> { if (activeTerrain != null) activeTerrain.blockChanged(level, stable); });
    }

    public static void chunkChanged(ClientLevel level, int x, int z) {
        Minecraft.getInstance().execute(() -> { if (activeTerrain != null) activeTerrain.chunkChanged(level, x, z); });
    }
    public static void sectionChanged(ClientLevel level, int x, int y, int z) {
        Minecraft.getInstance().execute(() -> { if (activeTerrain != null) activeTerrain.sectionChanged(level, x, y, z); });
    }
    public static void sectionRangeChanged(ClientLevel level, int minX, int minY, int minZ, int maxX, int maxY, int maxZ) {
        Minecraft.getInstance().execute(() -> {
            if (activeTerrain == null) return;
            int lowY = Math.max(minY, Math.floorDiv(level.getMinY(), 16));
            int highY = Math.min(maxY, Math.floorDiv(level.getMaxY(), 16));
            for (int x = minX; x <= maxX; x++) for (int y = lowY; y <= highY; y++) for (int z = minZ; z <= maxZ; z++)
                activeTerrain.sectionChanged(level, x, y, z);
        });
    }
    public static void chunkRangeChanged(ClientLevel level, int minX, int minZ, int maxX, int maxZ) {
        Minecraft.getInstance().execute(() -> {
            if (activeTerrain != null) activeTerrain.chunkRangeChanged(level, minX, minZ, maxX, maxZ);
        });
    }

    public static long debugCompletedCaptures() { return activeTerrain == null ? 0 : activeTerrain.debugCompletedCaptures(); }
    public static dev.farfield.client.importer.LocalWorldImporter.Progress debugImportProgress() {
        return activeTerrain == null ? null : activeTerrain.debugImportProgress();
    }
    public static int debugDirtyChunks() { return activeTerrain == null ? 0 : activeTerrain.debugDirtyChunks(); }
    public static Set<String> debugNodeMaterialKeys(LodNodeKey key) {
        return activeTerrain == null ? Set.of() : activeTerrain.debugNodeMaterialKeys(key);
    }
    public static long debugTileRevision(int x, int z) {
        return activeTerrain == null ? 0 : activeTerrain.debugTileRevision(x, z);
    }

    public static LodRenderer debugRenderer() {
        return activeRenderer;
    }

    public static java.util.Map<String, Object> debugPipelineStats() {
        return activeTerrain == null ? java.util.Map.of() : activeTerrain.debugPipelineStats();
    }

    public static long debugNodeRevision(LodNodeKey key) {
        return activeTerrain == null ? 0 : activeTerrain.debugNodeRevision(key);
    }

    public static boolean debugEvictCpuNode(LodNodeKey key) {
        return activeTerrain != null && activeTerrain.debugEvictCpuNode(key);
    }

    /** Current resource-specific storage namespace, shared with isolated development probes. */
    public static java.nio.file.Path debugCacheDirectory() {
        return activeTerrain == null ? null : activeTerrain.cacheDirectory();
    }
    public static java.nio.file.Path debugFactsDirectory() {
        return activeTerrain == null ? null : activeTerrain.factsDirectory();
    }
    public static java.util.concurrent.CompletableFuture<java.util.Optional<dev.farfield.lod.VoxelTile>> debugLoadTile(LodNodeKey key){
        return activeTerrain==null?java.util.concurrent.CompletableFuture.failedFuture(new IOException("No active terrain cache")):activeTerrain.debugLoadTile(key);
    }
    public static java.util.concurrent.CompletableFuture<java.util.Map<LodNodeKey,dev.farfield.lod.VoxelTile>> debugLoadTiles(java.util.Collection<LodNodeKey> keys){
        return activeTerrain==null?java.util.concurrent.CompletableFuture.failedFuture(new IOException("No active terrain cache")):activeTerrain.debugLoadTiles(keys);
    }
    public static java.util.concurrent.CompletableFuture<Void> debugSeedTiles(java.util.Map<LodNodeKey,dev.farfield.lod.VoxelTile> tiles){
        return activeTerrain==null?java.util.concurrent.CompletableFuture.failedFuture(new IOException("No active terrain cache")):activeTerrain.debugSeedTiles(tiles);
    }
    public static java.util.concurrent.CompletableFuture<String> debugFactsRevision(){
        return activeTerrain==null?java.util.concurrent.CompletableFuture.failedFuture(new IOException("No active terrain cache")):activeTerrain.debugFactsRevision();
    }
    public static void debugFreezeTerrain(){
        if(activeTerrain==null)throw new IllegalStateException("No active terrain cache");
        activeTerrain.debugFreezeTerrain();
    }
    public static java.util.concurrent.CompletableFuture<Void> debugClearDerived(){
        return activeTerrain==null?java.util.concurrent.CompletableFuture.failedFuture(new IOException("No active terrain cache")):activeTerrain.debugClearDerived();
    }

    /** Client-thread diagnostic snapshot of indexed persisted nodes. */
    public static Set<LodNodeKey> debugDiskNodes() {
        return activeTerrain == null ? Set.of() : activeTerrain.debugDiskNodes();
    }

    /** Client-thread diagnostic snapshot of the latest CPU target cut. */
    public static Set<LodNodeKey> debugSelectedNodes() {
        return activeTerrain == null ? Set.of() : activeTerrain.debugSelectedNodes();
    }

    /** True only once client completions and the terrain worker are both idle. */
    public static boolean debugTerrainIdle() {
        return activeTerrain != null && activeTerrain.debugTerrainIdle();
    }

    public FarFieldClient(IEventBus modBus, ModContainer container) {
        container.registerExtensionPoint(IConfigScreenFactory.class, (ignored, parent) -> new FarFieldSettingsScreen(parent));
        modBus.addListener((ModelEvent.BakingCompleted event) -> {
            MaterialResolver.clear();
            ResourceCacheIdentity.resourcesReloaded();
        });
        var renderer = new LodRenderer();
        activeRenderer = renderer;
        renderer.register(NeoForge.EVENT_BUS);
        modBus.addListener(LodRenderer::registerPipelines);
        startupConfig = FarFieldConfig.load();
        qualityTransparencyRequested = startupConfig.enabled() && startupConfig.preferOit();
        var terrain = new TerrainCache(startupConfig, renderer);
        activeTerrain = terrain;
        terrain.register(NeoForge.EVENT_BUS);
        new TargetTelemetry(terrain, renderer).register(NeoForge.EVENT_BUS);
        ImportProgressUi.register(NeoForge.EVENT_BUS);
        SodiumSettingsIntegration.registerFeedback(NeoForge.EVENT_BUS);
        FarField.LOGGER.info("FarField client ready: native RenderPearl renderer with Sodium integration");
    }
}
