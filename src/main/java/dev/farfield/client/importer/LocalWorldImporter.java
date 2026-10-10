package dev.farfield.client.importer;

import dev.farfield.lod.VoxelTile;
import dev.farfield.client.material.MaterialResolver;
import dev.farfield.client.facts.CapturedTerrain;
import java.io.IOException;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import net.minecraft.SharedConstants;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;

/** Bounded source reader plus client-thread material capture; the caller remains the only cache writer. */
public final class LocalWorldImporter implements AutoCloseable {
    public enum SinkResult { ACCEPTED, RETRY, SKIPPED }
    public enum State { RUNNING, COMPLETED, CANCELLED, FAILED }
    @FunctionalInterface public interface Sink {
        /** ACCEPTED must eventually call completion once, with null on durable success. RETRY/SKIPPED must not call it. */
        SinkResult submit(CapturedTerrain terrain, Consumer<Throwable> completion);
    }
    public record Progress(State state, int totalRegions, int scannedRegions, int discoveredChunks,
                           int importedChunks, int skippedChunks, int failedChunks, int inFlightChunks, String lastError) {}

    private final ClientLevel level;
    private final Sink sink;
    private final ImportedChunkCapture capture;
    private record Neighborhood(RawChunkData center, Map<Long, RawChunkData> chunks) {}
    private final ArrayBlockingQueue<Neighborhood> ready = new ArrayBlockingQueue<>(2);
    private final ConcurrentLinkedQueue<Acknowledgement> acknowledgements = new ConcurrentLinkedQueue<>();
    private final AtomicBoolean cancelled = new AtomicBoolean();
    private final AtomicInteger discovered = new AtomicInteger(), readFailures = new AtomicInteger();
    private final Thread reader;
    private volatile int totalRegions, scannedRegions;
    private volatile boolean readerDone;
    private volatile String sourceError = "";
    private volatile boolean fatalSourceError;
    private State state = State.RUNNING;
    private int imported, skipped, writeFailures, inFlight;
    private String completionError = "";
    private CapturedTerrain pending;
    private Neighborhood preparing;

    private record Acknowledgement(Throwable failure) {}

    private LocalWorldImporter(ImportSource source, ClientLevel level, Sink sink) {
        this.level = level; this.sink = sink; this.capture = new ImportedChunkCapture(level);
        int minY = level.getMinY(), height = level.getHeight();
        boolean sky = level.dimensionType().hasSkyLight();
        int version = SharedConstants.getCurrentVersion().dataVersion().version();
        reader = new Thread(() -> read(source, minY, height, sky, version), "FarField world importer");
        reader.setDaemon(true);
        reader.start();
    }

    /** Source should already be resolved with ImportPaths, which rejects destination-cache paths. */
    public static LocalWorldImporter start(Path regionDirectory, ClientLevel level, Sink sink) throws IOException {
        return start(ImportSource.directory(regionDirectory),level,sink);
    }

    public static LocalWorldImporter start(ImportSource source, ClientLevel level, Sink sink) throws IOException {
        requireClientThread();
        if (level == null || Minecraft.getInstance().level != level) throw new IOException("Import requires the active client world");
        if (level.getMinY() % 16 != 0 || level.getHeight() % 16 != 0 || level.getHeight() < 16
                || level.getHeight() > VoxelTile.MAX_DIMENSION || (long) level.getHeight() * 256 > VoxelTile.MAX_CELLS) {
            throw new IOException("Unsupported target dimension height");
        }
        return new LocalWorldImporter(java.util.Objects.requireNonNull(source), level, java.util.Objects.requireNonNull(sink));
    }

    /** At most one decoded chunk is materialized per tick; at most two cache writes can be in flight. */
    public void tick() {
        requireClientThread();
        Acknowledgement acknowledgement;
        while ((acknowledgement = acknowledgements.poll()) != null) {
            inFlight--;
            if (acknowledgement.failure() == null) imported++;
            else { writeFailures++; completionError = describe(acknowledgement.failure()); }
        }
        if (state != State.RUNNING) return;
        if (Minecraft.getInstance().level != level) { cancel(); return; }
        if (inFlight < 2) {
            if (pending == null) {
                if(preparing==null)preparing=ready.poll();
                if (preparing != null) {
                    try { pending=capture.capture(preparing.center(),preparing.chunks());preparing=null; }
                    catch(MaterialResolver.PendingModelException waiting) { /* Retain the decoded neighborhood and facts. */ }
                    catch (RuntimeException error) { writeFailures++; completionError=describe(error);preparing=null;capture.cancel(); }
                }
            }
            if (pending != null) {
                AtomicBoolean acknowledged = new AtomicBoolean();
                SinkResult result;
                try {
                    result = sink.submit(pending, failure -> {
                        if (acknowledged.compareAndSet(false, true)) acknowledgements.add(new Acknowledgement(failure));
                    });
                } catch (RuntimeException error) {
                    writeFailures++; completionError = describe(error); pending = null;
                    result = SinkResult.RETRY;
                }
                if (result == SinkResult.ACCEPTED) { inFlight++; pending = null; }
                else if (result == SinkResult.SKIPPED) { skipped++; pending = null; }
            }
        }
        if (readerDone && ready.isEmpty() && preparing == null && pending == null && inFlight == 0) {
            state = fatalSourceError || imported == 0 && skipped == 0 && readFailures.get() + writeFailures > 0
                    ? State.FAILED : State.COMPLETED;
        }
    }

    public Progress progress() {
        requireClientThread();
        return new Progress(state, totalRegions, scannedRegions, discovered.get(), imported, skipped,
                readFailures.get() + writeFailures, inFlight, completionError.isEmpty() ? sourceError : completionError);
    }

    /** Stops future work; already accepted durable writes may finish in the caller's serialized worker. */
    public void cancel() {
        requireClientThread();
        if (state != State.RUNNING) return;
        state = State.CANCELLED;
        cancelled.set(true);
        reader.interrupt();
        ready.clear(); pending = null;preparing=null;capture.cancel();
    }

    @Override public void close() { cancel(); }

    private void read(ImportSource descriptor, int minY, int height, boolean sky, int version) {
        try (var source=descriptor.open(cancelled::get)) {
            var regions = source.regions();
            totalRegions = regions.size();
            if (regions.isEmpty()) throw new IOException("No Anvil region files found in source");
            // Bounded decoded halo, owned exclusively by this reader. Missing neighbors remain unknown.
            var halo = new LinkedHashMap<Long, Optional<RawChunkData>>(32, 0.75f, true) {
                @Override protected boolean removeEldestEntry(Map.Entry<Long, Optional<RawChunkData>> eldest) {
                    return size() > 32;
                }
            };
            for (String name : regions) {
                if (cancelled.get()) return;
                try (var access = source.openRegion(name)) {
                    if(access==null)throw new IOException("Source region disappeared");
                    var region=access.reader();
                    for (int slot = 0; slot < 1024; slot++) {
                        if (cancelled.get()) return;
                        if (!region.present(slot)) continue;
                        discovered.incrementAndGet();
                        RawChunkData decoded;
                        try { decoded = ChunkNbtDecoder.decode(region.read(slot), minY, height, sky, version); }
                        catch (Exception error) { if(cancelled.get())return;readFailures.incrementAndGet(); sourceError = name + ": " + describe(error); continue; }
                        halo.put(chunkKey(decoded.x, decoded.z), Optional.of(decoded));
                        var neighborhood = new HashMap<Long, RawChunkData>();
                        for (int dz = -1; dz <= 1; dz++) for (int dx = -1; dx <= 1; dx++) {
                            if (cancelled.get()) return;
                            int x = Math.addExact(decoded.x, dx), z = Math.addExact(decoded.z, dz);
                            long key = chunkKey(x, z);
                            Optional<RawChunkData> neighbor = halo.get(key);
                            if (neighbor == null) {
                                neighbor = readNeighbor(source, x, z, minY, height, sky, version);
                                halo.put(key, neighbor);
                            }
                            neighbor.ifPresent(value -> neighborhood.put(key, value));
                        }
                        var capture = new Neighborhood(decoded, Map.copyOf(neighborhood));
                        while (!cancelled.get() && !ready.offer(capture, 100, TimeUnit.MILLISECONDS)) { /* bounded backpressure */ }
                    }
                } catch (IOException error) { if(cancelled.get())return;readFailures.incrementAndGet(); sourceError = name + ": " + describe(error); }
                scannedRegions++;
            }
        } catch (InterruptedException interrupted) {
            if (!cancelled.get()) { fatalSourceError = true; sourceError = "Source reader interrupted"; }
            Thread.currentThread().interrupt();
        } catch (Exception failure) {
            if(!cancelled.get()){fatalSourceError = true;sourceError = describe(failure);}
        } finally { if(cancelled.get())ready.clear();readerDone = true; }
    }

    private static long chunkKey(int x, int z) { return (long) x << 32 | z & 0xffffffffL; }

    private static Optional<RawChunkData> readNeighbor(ImportSource.Opened source, int x, int z,
                                                      int minY, int height, boolean sky, int version) {
        String name="r." + Math.floorDiv(x, 32) + "." + Math.floorDiv(z, 32) + ".mca";
        try (var access = source.openRegion(name)) {
            if(access==null)return Optional.empty();
            var region=access.reader();
            int slot = Math.floorMod(x, 32) + Math.floorMod(z, 32) * 32;
            return region.present(slot)
                    ? Optional.of(ChunkNbtDecoder.decode(region.read(slot), minY, height, sky, version)) : Optional.empty();
        } catch (IOException | RuntimeException unavailable) {
            // This chunk gets its own ordinary import failure when visited. Until then its halo is unknown,
            // so the client adapter retains boundary proxies instead of inventing fluid corner geometry.
            return Optional.empty();
        }
    }

    private static String describe(Throwable failure) {
        String message = failure.getMessage();
        return failure.getClass().getSimpleName() + (message == null ? "" : ": " + message);
    }

    private static void requireClientThread() {
        if (!Minecraft.getInstance().isSameThread()) throw new IllegalStateException("Import lifecycle requires the client thread");
    }
}
