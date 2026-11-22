package dev.farfield.client;

import dev.farfield.FarField;
import dev.farfield.client.render.LodRenderer;
import dev.farfield.client.render.ShaderPackBridge;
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
    static { dev.farfield.PipelineOptions.apply(); }
    private static volatile LodRenderer activeRenderer;
    private static volatile TerrainCache activeTerrain;
    private static FarFieldConfig startupConfig = FarFieldConfig.defaults();
    private static volatile boolean qualityTransparencyRequested = startupConfig.enabled() && startupConfig.preferOit();

    public static FarFieldConfig currentConfig() { return activeTerrain == null ? startupConfig : activeTerrain.config(); }
    public static dev.farfield.client.monitor.MonitorSnapshot monitorSnapshot() {
        var config=currentConfig();
        var terrain=activeTerrain==null?new dev.farfield.client.monitor.MonitorSnapshot.Terrain(false,config.enabled(),false,0,
                config.maxCpuMemoryMiB()*1048576L,0,config.residentNodeLimit(),0,0,0,0,0,0,0,0,0):activeTerrain.monitorSnapshot();
        var geometry=activeRenderer==null?new dev.farfield.client.monitor.MonitorSnapshot.Geometry(0,0,0,0,
                config.gpuBudgetMiB()*1048576L,0,0,0,0):activeRenderer.monitorSnapshot();
        return new dev.farfield.client.monitor.MonitorSnapshot(System.nanoTime(),activeTerrain==null?0:activeTerrain.monitorEpoch(),terrain,geometry,
                activeTerrain==null?dev.farfield.client.monitor.MonitorSnapshot.Memory.UNKNOWN:activeTerrain.memorySnapshot(),
                activeTerrain==null?dev.farfield.client.render.ResidentPayloadStats.Snapshot.EMPTY:activeTerrain.payloadSnapshot(),
                activeTerrain==null?dev.farfield.client.monitor.MonitorSnapshot.Work.UNKNOWN:activeTerrain.monitorWork(),
                activeTerrain==null?dev.farfield.client.monitor.MonitorSnapshot.NativeIntake.UNKNOWN:activeTerrain.monitorNative());
    }
    public static dev.farfield.client.monitor.RequestObservation.Result monitorRequests(
            dev.farfield.client.monitor.RequestObservation<LodNodeKey> observer) {
        return activeTerrain==null?observer.sample(Set.of(),Set.of(),key->false,key->dev.farfield.client.monitor.RequestObservation.Stage.READY,System::nanoTime)
                :activeTerrain.monitorRequests(observer);
    }
    public static boolean qualityTransparencyRequested() { return qualityTransparencyRequested; }

    /** Invoked by the client settings screen; writing must succeed before applying. */
    public static void applyConfig(FarFieldConfig config) throws IOException {
        config.save(FarFieldConfig.path());
        startupConfig = config;
        qualityTransparencyRequested = config.enabled() && config.preferOit();
        if (activeTerrain != null) activeTerrain.applyConfig(config);
    }

    public static boolean canResetCache() { return activeTerrain != null && activeTerrain.canResetCache(); }

    /** Internal bridge for the public client-only remote API. */
    public static dev.farfield.api.remote.RemoteSession openRemote(dev.farfield.api.remote.RemoteWorldIdentity identity) {
        if(activeTerrain==null)throw new IllegalStateException("FarField terrain cache is not initialized");
        return activeTerrain.openRemote(identity);
    }
    public static void closeRemote(dev.farfield.api.remote.RemoteSession session) {
        if(activeTerrain!=null)activeTerrain.closeRemote(session);
    }
    public static int cachedRemoteColumnState(dev.farfield.api.remote.RemoteSession session,int x,int z){
        return activeTerrain==null?-1:activeTerrain.cachedRemoteColumnState(session,x,z);
    }
    public static int[] missingRemoteColumnSections(dev.farfield.api.remote.RemoteSession session,int x,int z){
        return activeTerrain==null?null:activeTerrain.missingRemoteColumnSections(session,x,z);
    }
    public static int[] missingRemoteDetailColumnSections(dev.farfield.api.remote.RemoteSession session,int x,int z){
        return activeTerrain==null?null:activeTerrain.missingRemoteDetailColumnSections(session,x,z);
    }
    public static java.util.List<dev.farfield.lod.hierarchy.LodNodeKey> remoteDetailSections(dev.farfield.api.remote.RemoteSession session){
        return activeTerrain==null?java.util.List.of():activeTerrain.remoteDetailSections(session);
    }
    public static java.util.concurrent.CompletableFuture<dev.farfield.api.remote.RemoteCommitResult> offerMissingRemote(
            dev.farfield.api.remote.RemoteSession session,dev.farfield.api.remote.RemoteFactsBatch batch){
        return activeTerrain==null?java.util.concurrent.CompletableFuture.completedFuture(dev.farfield.api.remote.RemoteCommitResult.of(
                dev.farfield.api.remote.RemoteCommitResult.Status.UNAVAILABLE)):activeTerrain.offerRemote(session,batch,true);
    }
    public static dev.farfield.api.remote.RemoteCommitResult.Status offerRemoteCores(dev.farfield.api.remote.RemoteSession session,int x,int z,
            java.util.List<dev.farfield.client.facts.NativeSectionSnapshot> cores){
        return activeTerrain==null?dev.farfield.api.remote.RemoteCommitResult.Status.UNAVAILABLE:activeTerrain.offerRemoteCores(session,x,z,cores);
    }
    public static long remoteViewWork(dev.farfield.api.remote.RemoteSession session){
        return activeTerrain==null?-1:activeTerrain.remoteViewWork(session);
    }
    public static long remoteOutstandingWork(dev.farfield.api.remote.RemoteSession session){
        return activeTerrain==null?-1:activeTerrain.remoteOutstandingWork(session);
    }
    public static boolean remoteCoreIntakeReady(dev.farfield.api.remote.RemoteSession session){
        return activeTerrain!=null&&activeTerrain.remoteCoreIntakeReady(session);
    }
    public static long remoteColumnEpoch(dev.farfield.api.remote.RemoteSession session,int x,int z){
        return activeTerrain==null?0:activeTerrain.remoteColumnEpoch(session,x,z);
    }
    public static java.util.concurrent.CompletableFuture<dev.farfield.api.remote.RemoteCommitResult> offerRemote(
            dev.farfield.api.remote.RemoteSession session,dev.farfield.api.remote.RemoteFactsBatch batch) {
        return activeTerrain==null?java.util.concurrent.CompletableFuture.completedFuture(dev.farfield.api.remote.RemoteCommitResult.of(
                dev.farfield.api.remote.RemoteCommitResult.Status.UNAVAILABLE)):activeTerrain.offerRemote(session,batch);
    }

    public static java.util.concurrent.CompletableFuture<dev.farfield.api.remote.RemoteCommitResult> offerRemoteCoarse(
            dev.farfield.api.remote.RemoteSession session,dev.farfield.api.remote.RemoteCoarseBatch batch){
        return activeTerrain==null?java.util.concurrent.CompletableFuture.completedFuture(dev.farfield.api.remote.RemoteCommitResult.of(
                dev.farfield.api.remote.RemoteCommitResult.Status.UNAVAILABLE)):activeTerrain.offerRemoteCoarse(session,batch);
    }
    /** Optional disposable seed estimate. */
    public static java.util.concurrent.CompletableFuture<dev.farfield.api.remote.RemoteCommitResult> offerRemotePreview(
            dev.farfield.api.remote.RemoteSession session,dev.farfield.api.remote.RemoteCoarseBatch batch){
        return activeTerrain==null?java.util.concurrent.CompletableFuture.completedFuture(dev.farfield.api.remote.RemoteCommitResult.of(
                dev.farfield.api.remote.RemoteCommitResult.Status.UNAVAILABLE)):activeTerrain.offerRemotePreview(session,batch);
    }
    public static int seedPreviewNodes(){return activeTerrain==null?0:activeTerrain.seedPreviewNodes();}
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
        Minecraft mc = Minecraft.getInstance();
        if (mc.isSameThread()) {
            if (activeTerrain != null) activeTerrain.blockChanged(level, pos);
            return;
        }
        var stable = pos.immutable();
        mc.execute(() -> { if (activeTerrain != null) activeTerrain.blockChanged(level, stable); });
    }

    public static void chunkChanged(ClientLevel level, int x, int z) {
        Minecraft mc = Minecraft.getInstance();
        if (mc.isSameThread()) {
            if (activeTerrain != null) activeTerrain.chunkChanged(level, x, z);
            return;
        }
        mc.execute(() -> { if (activeTerrain != null) activeTerrain.chunkChanged(level, x, z); });
    }
    /** These synchronous hooks must execute while vanilla still owns its source storage. */
    public static void beforeNativeUnload(ClientLevel level,int x,int z){
        if(activeTerrain!=null&&Minecraft.getInstance().isSameThread())activeTerrain.beforeNativeUnload(level,x,z);
    }
    public static void beforeNativeDistance(ClientLevel level,int radius){
        if(activeTerrain!=null&&Minecraft.getInstance().isSameThread())activeTerrain.beforeNativeDistance(level,radius);
    }
    public static void sectionChanged(ClientLevel level, int x, int y, int z) {
        Minecraft mc = Minecraft.getInstance();
        if (mc.isSameThread()) {
            if (activeTerrain != null) activeTerrain.sectionChanged(level, x, y, z);
            return;
        }
        mc.execute(() -> { if (activeTerrain != null) activeTerrain.sectionChanged(level, x, y, z); });
    }
    public static void sectionRangeChanged(ClientLevel level, int minX, int minY, int minZ, int maxX, int maxY, int maxZ) {
        Minecraft mc = Minecraft.getInstance();
        if (mc.isSameThread()) {
            if (activeTerrain == null) return;
            int lowY = Math.max(minY, Math.floorDiv(level.getMinY(), 16));
            int highY = Math.min(maxY, Math.floorDiv(level.getMaxY(), 16));
            activeTerrain.sectionRangeChanged(level, minX, lowY, minZ, maxX, highY, maxZ);
            return;
        }
        mc.execute(() -> {
            if (activeTerrain == null) return;
            int lowY = Math.max(minY, Math.floorDiv(level.getMinY(), 16));
            int highY = Math.min(maxY, Math.floorDiv(level.getMaxY(), 16));
            activeTerrain.sectionRangeChanged(level,minX,lowY,minZ,maxX,highY,maxZ);
        });
    }
    public static void chunkRangeChanged(ClientLevel level, int minX, int minZ, int maxX, int maxZ) {
        Minecraft mc = Minecraft.getInstance();
        if (mc.isSameThread()) {
            if (activeTerrain != null) activeTerrain.chunkRangeChanged(level, minX, minZ, maxX, maxZ);
            return;
        }
        mc.execute(() -> {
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

    /** Opt-in cumulative render-thread event timings for the isolated performance probe. */
    public static java.util.Map<String,Long> debugFrameEventTimings() {
        return activeTerrain == null ? java.util.Map.of() : activeTerrain.debugFrameEventTimings();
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
        ShaderPackBridge.attach(renderer);
        renderer.register(NeoForge.EVENT_BUS);
        modBus.addListener(LodRenderer::registerPipelines);
        startupConfig = FarFieldConfig.load();
        qualityTransparencyRequested = startupConfig.enabled() && startupConfig.preferOit();
        var terrain = new TerrainCache(startupConfig, renderer);
        activeTerrain = terrain;
        terrain.register(NeoForge.EVENT_BUS);
        // Full-scene fingerprints are diagnostics and can themselves stall a loaded frame.
        if(Boolean.getBoolean("farfield.targetTelemetry"))new TargetTelemetry(terrain, renderer).register(NeoForge.EVENT_BUS);
        ImportProgressUi.register(NeoForge.EVENT_BUS);
        dev.farfield.client.monitor.MonitorUi.register(modBus,NeoForge.EVENT_BUS);
        SodiumSettingsIntegration.registerFeedback(NeoForge.EVENT_BUS);
        FarField.LOGGER.info("FarField client ready: native RenderPearl renderer with Sodium integration");
    }
}
