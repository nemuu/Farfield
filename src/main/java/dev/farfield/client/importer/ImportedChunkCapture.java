package dev.farfield.client.importer;

import dev.farfield.client.facts.CapturedTerrain;
import dev.farfield.client.TerrainWorkExecutor;
import dev.farfield.client.material.MaterialResolver;
import java.util.List;
import dev.farfield.client.facts.TerrainFactsCapture;
import dev.farfield.client.facts.TerrainRebaker;
import dev.farfield.lod.facts.WorldSectionFacts;
import dev.farfield.lod.hierarchy.LodNodeKey;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Map;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.Identifier;

/** Copies original Anvil facts and uses the same resource rebaker as live capture. */
final class ImportedChunkCapture {
    private final ClientLevel environment;
    private final TerrainRebaker rebaker;
    private PendingImport pending;
    private static final class PendingImport {
        final RawChunkData raw; TerrainFactsCapture.Source source;
        final ArrayList<WorldSectionFacts> facts=new ArrayList<>();
        int nextY; TerrainRebaker.PreparedBake prepared;
        boolean submitted; volatile boolean done; volatile CapturedTerrain result; volatile Throwable failure;
        PendingImport(RawChunkData raw,TerrainFactsCapture.Source source) {this.raw=raw;this.source=source;nextY=raw.minY;}
    }
    void cancel() { pending=null;rebaker.cancelPreparation(); }


    ImportedChunkCapture(ClientLevel environment) {
        this.environment = environment;
        rebaker = new TerrainRebaker(environment);
    }

    CapturedTerrain capture(RawChunkData raw) { return capture(raw, Map.of(chunkKey(raw.x, raw.z), raw)); }

    CapturedTerrain capture(RawChunkData raw, Map<Long, RawChunkData> neighbors) {
        if(pending==null || pending.raw!=raw)pending=new PendingImport(raw,source(raw,neighbors));
        var task=pending;
        // Keep converted facts across model waits. Never discard an import just because a model is queued.
        if(task.nextY<raw.minY+raw.height) {
            int y=task.nextY;
            task.facts.add(TerrainFactsCapture.capture(new LodNodeKey(0,raw.x,y>>4,raw.z),raw.minY,raw.height,raw.hasSky,task.source));
            task.nextY+=16;
            if(task.nextY<raw.minY+raw.height)throw new MaterialResolver.PendingModelException();
            task.source=null; // Do not retain the client/import neighborhood adapter in the CPU closure.
        }
        if(task.prepared==null) {
            long deadline=System.nanoTime()+2_000_000;
            do { task.prepared=rebaker.prepareColumn(task.facts); }
            while(task.prepared==null && !rebaker.preparationWaitingForModels() && System.nanoTime()<deadline);
            if(task.prepared==null)throw new MaterialResolver.PendingModelException();
        }
        if(!task.submitted) {
            Runnable bake=()->{
                try {task.result=new CapturedTerrain(List.copyOf(task.facts),task.prepared.bake());}
                catch(Throwable error){task.failure=error;}
                finally {task.done=true;}
            };
            if(task.prepared.backgroundSafe())task.submitted=TerrainWorkExecutor.tryExecute(bake);
            else {task.submitted=true;bake.run();}
        }
        if(!task.done)throw new MaterialResolver.PendingModelException();
        pending=null;
        if(task.failure!=null)throw task.failure instanceof RuntimeException error?error:new IllegalStateException("Import terrain bake failed",task.failure);
        return task.result;
    }
    private TerrainFactsCapture.Source source(RawChunkData raw,Map<Long,RawChunkData> neighbors) {
        var available = new HashMap<>(neighbors);
        available.put(chunkKey(raw.x, raw.z), raw);
        var registry = environment.registryAccess().lookupOrThrow(Registries.BIOME);
        var fallback = registry.get(Identifier.withDefaultNamespace("plains")).orElseThrow();
        String[] selectedBiome = {null};
        // The existing world provides only its identity's biome zoom seed. Every
        // noise biome query goes to the read-only imported Anvil neighborhood.
        var biomeManager = environment.getBiomeManager().withDifferentSource((qx, qy, qz) -> {
            int x = qx * 4, y = Math.clamp(qy * 4, raw.minY, raw.minY + raw.height - 1), z = qz * 4;
            var source = available.get(chunkKey(x >> 4, z >> 4));
            selectedBiome[0] = source == null ? null : source.biome(x & 15, y, z & 15);
            // BiomeManager selects its quart position before this callback. Keep
            // the original identifier even when today's registry lacks that biome.
            return fallback;
        });
        return new TerrainFactsCapture.Source() {
            private RawChunkData chunk(int x, int z) { return available.get(chunkKey(x >> 4, z >> 4)); }
            @Override public String blockState(int x, int y, int z) {
                var chunk = chunk(x, z);
                return chunk == null ? null : chunk.block(x & 15, y, z & 15);
            }
            @Override public String biome(int x, int y, int z) {
                selectedBiome[0] = null;
                biomeManager.getBiome(x, y, z);
                return selectedBiome[0];
            }
            @Override public int light(int x, int y, int z, boolean sky) {
                var chunk = chunk(x, z);
                return chunk == null ? -1 : chunk.light(x & 15, y, z & 15, sky);
            }
        };
    }

    private static long chunkKey(int x, int z) { return (long) x << 32 | z & 0xffffffffL; }
}
