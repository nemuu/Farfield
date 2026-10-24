package dev.farfield.server.generation;

import dev.farfield.server.FarFieldServer;
import dev.farfield.server.storage.ServerSourceStore;
import dev.farfield.server.storage.SourceIdentity;
import dev.farfield.server.storage.ColumnFiles;
import dev.farfield.server.storage.ColumnIoExecutor;
import dev.farfield.server.storage.ColumnWriteback;
import dev.farfield.server.storage.RevisionClock;
import dev.farfield.server.storage.ManualTaskStore;
import dev.farfield.server.protocol.*;
import dev.farfield.server.ServerSettings;
import java.io.IOException;
import java.util.*;
import java.util.concurrent.*;
import net.minecraft.core.BlockPos;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.TicketType;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.TicketStorage;
import net.minecraft.world.level.storage.LevelResource;
import net.neoforged.fml.loading.FMLPaths;

/** Shared asynchronous generation/save service. World reads and ticket ownership stay on the server thread. */
public final class GenerationService implements AutoCloseable {
    public static final int MAX_RADIUS = GenerationArea.MAX_RADIUS;
    public static final int MAX_MANUAL_AREAS = 1;
    private final ManualGenerationTask<ServerLevel> manual = new ManualGenerationTask<>();
    // Ephemeral tickets need no registry entry or client registry synchronization. TicketStorage compares type identity.
    private final TicketType ticket = new TicketType(0, TicketType.FLAG_LOADING);
    private final GenerationQueue<Key> queue;
    private final Map<Key, Job> jobs = new HashMap<>();
    private final SharedRequests<Key,VersionedColumn> requests = new SharedRequests<>(this::abandon);
    private final LinkedHashMap<Key,VersionedColumn> verified=new LinkedHashMap<>(16,.75f,true);
    private final VerifiedSources<Key> verifiedSources=new VerifiedSources<>(32768,4096);
    private long verifiedDiskHits,verifiedDiskMisses,savedReadHits,savedReadFallbacks;
    private long verifiedBytes;
    private final ConcurrentLinkedQueue<Runnable> completions = new ConcurrentLinkedQueue<>();
    private final ColumnWriteback cacheWrites=new ColumnWriteback(error->FarFieldServer.LOGGER.warn("Native cache maintenance failed",error));
    // Fast mode runs up to 32 generation jobs; each may queue a cache read and a snapshot encode here.
    private final ThreadPoolExecutor io = new ColumnIoExecutor("FarField-server-cache",dev.farfield.server.FastDefaults.supply()?72:4,cacheWrites,()->GenerationService.this.closed);
    /**
     * farfield.server.fastTerrain (default on; false restores real generation): a column with no complete saved chunk is estimated from the world's
     * generator in a temporary chunk (see FastTerrain) instead of generating, lighting and saving a real one.
     * Manual pregeneration still generates real chunks.
     */
    public static final boolean FAST_TERRAIN=dev.farfield.server.FastDefaults.terrain();
    /** With fast terrain, native columns go only this far (farfield.server.fastNativeRadius); coarse nodes cover the rest. */
    public static final int FAST_NATIVE_RADIUS=Math.clamp(Integer.getInteger("farfield.server.fastNativeRadius",32),8,64);
    private static final java.util.concurrent.atomic.AtomicLong FAST_SEQUENCE=new java.util.concurrent.atomic.AtomicLong();
    /** Native columns (priority 0) run before coarse estimates; equal priorities run oldest first. */
    private record FastTask(int priority,long sequence,Runnable work) implements Runnable,Comparable<FastTask>{
        FastTask(int priority,Runnable work){this(priority,FAST_SEQUENCE.getAndIncrement(),work);}
        @Override public void run(){work.run();}
        @Override public int compareTo(FastTask other){return priority!=other.priority?Integer.compare(priority,other.priority):Long.compare(sequence,other.sequence);}
    }
    private final java.util.concurrent.atomic.AtomicLong estimates=new java.util.concurrent.atomic.AtomicLong();
    /** Look-alike trees within this many chunks of the nearest player; bare terrain farther out. */
    private static final int FAST_TREE_CHUNKS=Integer.getInteger("farfield.server.fastTreeChunks",512);
    private final ThreadPoolExecutor fastWorkers=FAST_TERRAIN?fastExecutor():null;
    private long fastColumns,fastFailures,fastNanos;
    private static ThreadPoolExecutor fastExecutor(){
        int workers=Math.clamp(Integer.getInteger("farfield.server.fastTerrainWorkers",Math.max(2,Runtime.getRuntime().availableProcessors()/3)),1,32);
        return new ThreadPoolExecutor(workers,workers,30,TimeUnit.SECONDS,new PriorityBlockingQueue<>(),r->{var t=new Thread(r,"FarField-fast-terrain");t.setDaemon(true);return t;});
    }
    private final MinecraftServer server;
    private final java.nio.file.Path worldRoot;
    private final ServerSourceStore store;
    private final SourceIdentity identity;
    private final ColumnFiles columns;
    private final RevisionClock clock;
    private final ServerSettings settings;
    private final ManualTaskStore manualStore;
    private long manualSequence,manualScheduledRevision=-1;
    private volatile boolean manualCheckpointPending;
    private volatile String manualCheckpointError="";
    private boolean manualRecoveryBlocked;
    private long ticks, saved, failed, cancelled, verifiedReleases;
    private volatile boolean closed;
    private volatile boolean diskPaused;
    private boolean overloaded;
    private int foregroundStarts;

    public GenerationService(MinecraftServer server) throws IOException {
        this.server = server;
        var root = server.getWorldPath(LevelResource.ROOT);
        worldRoot=root;
        diskPaused=java.nio.file.Files.getFileStore(root).getUsableSpace()<256L*1024*1024;
        settings=ServerSettings.load(FMLPaths.CONFIGDIR.get());
        // A job mostly waits on server ticks (ticket, lighting, save); fast mode runs more of them at once.
        queue=new GenerationQueue<>(512,dev.farfield.server.FastDefaults.supply()
                ?Math.max(settings.concurrent(),Math.clamp(Integer.getInteger("farfield.server.generationConcurrency",8),1,32)):settings.concurrent());
        identity = SourceIdentity.open(FMLPaths.CONFIGDIR.get(), root);
        store = new ServerSourceStore(root, identity, UUID.randomUUID().toString());
        columns=new ColumnFiles(root.resolve("farfield-server/columns/"+identity.world()+"/"+identity.epoch()),settings.cacheBytes());
        cacheWrites.watch(columns);
        clock=new RevisionClock(FMLPaths.CONFIGDIR.get(),identity);
        manualStore=new ManualTaskStore(root.resolve("farfield-server/manual-plans-v2.bin"),root.resolve("farfield-server/manual-plans-v1.bin"),identity);
        try{
            var saved=manualStore.load();
            if(saved.isPresent()){
                var state=saved.get();manual.restore(state.task().map(this::resolveLevel));
                queue.pause(state.paused());manualSequence=state.sequence();manualScheduledRevision=manual.revision();
                FarFieldServer.LOGGER.info("Restored manual generation plans: remaining={} inFlight={} paused={}",manual.remaining(),manual.inFlight(),queue.paused());
            }
        }catch(IOException|IllegalArgumentException failure){
            manualRecoveryBlocked=true;manualCheckpointError=failure.toString();
            FarFieldServer.LOGGER.error("Manual generation recovery stopped; original checkpoint preserved",failure);
        }
    }
    private ServerLevel resolveLevel(String dimension){
        for(var level:server.getAllLevels())if(level.dimension().identifier().toString().equals(dimension))return level;
        throw new IllegalArgumentException("Saved manual dimension unavailable: "+dimension);
    }

    public ServerSettings settings(){return settings;}
    /** The two I/O owners share one durable reservation clock. */
    public RevisionClock revisionClock(){return clock;}
    public boolean paused(){return queue.paused();}
    public CompletableFuture<VersionedColumn> request(ServerLevel level,int x,int z){
        return subscribe(level,x,z).future();
    }
    public SharedRequests.Subscription<VersionedColumn> subscribe(ServerLevel level,int x,int z){
        requireOwner();var key=new Key(level,x,z);var cached=verified.get(key);
        if(closed)return SharedRequests.Subscription.failed(new RejectedExecutionException("Generation service closed"));
        if(cached!=null){verifiedSources.get(key);return SharedRequests.Subscription.completed(cached);}
        if(requests.containsKey(key))return requests.subscribe(key);
        try{
            validateArea(level,new GenerationArea(x,z,0));
            if(!queue.offer(List.of(key)))return SharedRequests.Subscription.failed(new RejectedExecutionException("Generation queue full"));
            return requests.subscribe(key);
        }catch(RuntimeException bad){return SharedRequests.Subscription.failed(bad);}
    }
    private void abandon(Key key){
        requireOwner();
        if(manual.contains(key.level,key.x,key.z))return;
        var job=jobs.remove(key);
        if(job!=null){job.cancelled=true;releaseTicket(job);}
        queue.remove(key);cancelled++;
    }
    public void changed(ServerLevel level,int x,int z){
        requireOwner();var key=new Key(level,x,z);var old=verified.remove(key);if(old!=null)verifiedBytes-=old.data().wireBytes();
        verifiedSources.remove(key);
        var job=jobs.get(key);if(job!=null&&(job.saving||job.readingSaved))job.changed=true;
    }
    public void invalidateAll(){verified.clear();verifiedSources.clear();verifiedBytes=0;for(var job:jobs.values())if(job.saving||job.readingSaved)job.changed=true;}

    /** Validate the entire square in constant time and retain only its streaming cursor. */
    public boolean offer(ServerLevel level, int x, int z, int radius) {
        requireOwner();
        if (closed) throw new IllegalArgumentException("Generation service is closed");
        var area = new GenerationArea(x,z,radius);
        validateArea(level,area);
        if(manualRecoveryBlocked)throw new IllegalArgumentException("Manual plan recovery failed; see server log before cancelling/replacing the saved plan");
        var before=manual.snapshot();if(!manual.offer(level,area))return false;
        try{checkpointManual(true);return true;}
        catch(IllegalArgumentException failure){manual.restore(before);throw failure;}
    }

    private static void validateArea(ServerLevel level, GenerationArea area) {
        // The world border is an axis-aligned rectangle; both extreme corners cover the full square.
        if (!level.getWorldBorder().isWithinBounds(new BlockPos(area.minX()*16,0,area.minZ()*16))
                || !level.getWorldBorder().isWithinBounds(new BlockPos(area.maxX()*16+15,0,area.maxZ()*16+15)))
            throw new IllegalArgumentException("Area crosses the world border");
    }
    private boolean manualAreaValid(ServerLevel level, GenerationArea area) {
        try { validateArea(level,area); return true; }
        catch (IllegalArgumentException changed) {
            FarFieldServer.LOGGER.warn("Cancelling unsubmitted manual area after world border change: {} {}",level.dimension().identifier(),area);
            return false;
        }
    }

    public void tick() {
        requireOwner(); if (closed) return; ticks++;
        if(ticks%100==1)try{io.execute(()->{
            try{diskPaused=java.nio.file.Files.getFileStore(worldRoot).getUsableSpace()<256L*1024*1024;}
            catch(IOException unavailable){diskPaused=true;}
        });}catch(RejectedExecutionException busy){/* Keep the last observation; generation workers have priority. */}
        for (Runnable completion; (completion = completions.poll()) != null;) completion.run();
        if(ticks%20==0&&!manualRecoveryBlocked&&manual.revision()!=manualScheduledRevision)checkpointManual(false);
        for (Job job : List.copyOf(jobs.values())) {
            if (ticks - job.started > 6000) finish(job, new TimeoutException("Chunk generation/save exceeded 6000 ticks"));
            else if (job.loaded && !job.saving) snapshot(job);
        }
        long mspt = server.getAverageTickTimeNanos();
        if (mspt > 45_000_000) overloaded = true;
        else if (mspt < 35_000_000) overloaded = false;
        if (!overloaded&&!diskPaused&&!queue.paused()) {
            if(!manualRecoveryBlocked&&manualCheckpointError.isEmpty())
                manual.pump(this::manualAreaValid,column->{
                    var key=new Key(column.level(),column.x(),column.z());
                    if(!queue.offer(List.of(key)))return false;
                    var existing=jobs.get(key);if(existing!=null)existing.task=manual.id();
                    return true;
                });
            for (;;) {
                // Online requests get three admissions, then background generation gets one.
                var next=queue.poll(foregroundStarts>=3?k->manual.contains(k.level,k.x,k.z):requests::containsKey,
                        k->!manual.paused()||!manual.contains(k.level,k.x,k.z)||requests.containsKey(k));
                if(next.isEmpty())break;
                var key=next.get();
                foregroundStarts=manual.contains(key.level,key.x,key.z)?0:Math.min(3,foregroundStarts+1);
                start(key);
            }
        }
    }

    private void start(Key key) {
        var job = new Job(key, ticks);if(manual.contains(key.level,key.x,key.z))job.task=manual.id();jobs.put(key, job);
        var stamp=verifiedSources.get(key);
        if(stamp!=null){
            try{io.execute(()->{
                VersionedColumn cached=null;
                try{var value=columns.read(key.level.dimension().identifier().toString(),key.x,key.z);
                    if(value!=null&&value.revision()==stamp.revision()&&value.data().hash().equals(stamp.hash())){
                        var decoded=ColumnCodec.decode(value.data());if(decoded.x==key.x&&decoded.z==key.z)cached=value;
                    }
                }catch(IOException|IllegalArgumentException invalid){/* Revalidate from the authoritative source. */}
                var result=cached;complete(job,()->{
                    if(result!=null&&verifiedSources.current(key,stamp)){verifiedDiskHits++;job.reused=true;job.result=result;finish(job,null);}
                    else{verifiedDiskMisses++;verifiedSources.remove(key);savedOrLoad(job);}
                });
            });return;}catch(RejectedExecutionException busy){/* Real source path remains bounded by the generation queue. */}
        }
        savedOrLoad(job);
    }
    /** Already generated terrain does not need tickets, lighting or another vanilla save. */
    private void savedOrLoad(Job job){
        var key=job.key;requireOwner();
        try{
        if(Boolean.getBoolean("farfield.server.forceChunkValidation")||key.level.getChunkSource().getChunkNow(key.x,key.z)!=null){load(job);return;}
        validateArea(key.level,new GenerationArea(key.x,key.z,0));job.readingSaved=true;
        int version=net.minecraft.SharedConstants.getCurrentVersion().dataVersion().version();
        key.level.getChunkSource().chunkMap.read(new ChunkPos(key.x,key.z)).copy().orTimeout(10,TimeUnit.SECONDS).whenComplete((saved,error)->complete(job,()->{
            job.readingSaved=false;
            // Recheck live ownership and every mutation seen while I/O was pending.
            if(error!=null||saved.isEmpty()||job.changed||key.level.getChunkSource().getChunkNow(key.x,key.z)!=null
                    ||!SavedColumnDecoder.currentSaved(saved.get(),key.x,key.z,version)){
                savedReadFallbacks++;
                // Only a column that has never been completed is estimated; an outdated or unlit save is real terrain.
                boolean absent=error==null&&(saved.isEmpty()||!saved.get().getStringOr("Status","").equals("minecraft:full"));
                if(FAST_TERRAIN&&absent&&job.task==null&&!job.changed&&key.level.getChunkSource().getChunkNow(key.x,key.z)==null
                        &&FastTerrain.supported(key.level))fast(job);else load(job);
                return;
            }
            job.saving=true;job.fromSaved=true;job.loadedAt=job.saveStartedAt=System.nanoTime();
            String dimension=key.level.dimension().identifier().toString();
            int minY=key.level.getMinY(),height=key.level.getHeight();boolean sky=key.level.dimensionType().hasSkyLight();
            CompletableFuture.completedFuture(saved.get()).thenComposeAsync(tag->cacheSnapshot(job,tag,dimension,minY,height,sky),io)
                    .whenComplete((result,failure)->complete(job,()->{job.result=result;finish(job,failure);}));
        }));
        }catch(RuntimeException failure){finish(job,failure);}
    }
    /** Owner thread: hand the column to a fast-terrain worker; its completion returns here like a saved read. */
    private void fast(Job job){
        var key=job.key;job.fast=true;job.saving=true;job.loadedAt=job.saveStartedAt=System.nanoTime();
        boolean trees=nearestPlayerChunks(key)<=FAST_TREE_CHUNKS;
        try{fastWorkers.execute(new FastTask(0,()->{
            VersionedColumn value=null;Throwable failure=null;long started=System.nanoTime();
            try{
                if(job.cancelled||closed)throw new CancellationException();
                var column=FastTerrain.generate(key.level,key.x,key.z,trees);job.persistedAt=System.nanoTime();
                value=new VersionedColumn(clock.next(),ColumnCodec.encode(column));
            }catch(Throwable error){failure=error;}
            var result=value;var error=failure;long nanos=System.nanoTime()-started;
            complete(job,()->{fastNanos+=nanos;if(error==null)fastColumns++;else fastFailures++;job.result=result;finish(job,error);});
        }));}catch(RejectedExecutionException busy){job.fast=false;job.saving=false;load(job);}
    }
    /** Any thread: a fast-terrain estimate of one column, queued behind native columns; skipped once cancelled. */
    public CompletableFuture<NativeColumn> estimate(ServerLevel level,int x,int z,int priority,java.util.function.BooleanSupplier cancelled){
        var future=new CompletableFuture<NativeColumn>();
        if(fastWorkers==null||!FastTerrain.supported(level)){future.completeExceptionally(new IOException("Fast terrain unavailable"));return future;}
        try{fastWorkers.execute(new FastTask(priority,()->{
            if(closed||cancelled.getAsBoolean()){future.completeExceptionally(new CancellationException());return;}
            try{future.complete(FastTerrain.generate(level,x,z,true));estimates.incrementAndGet();}catch(Throwable error){future.completeExceptionally(error);}
        }));}catch(RejectedExecutionException busy){future.completeExceptionally(busy);}
        return future;
    }
    private static long nearestPlayerChunks(Key key){
        long best=Long.MAX_VALUE;
        for(var player:key.level.players()){var pos=player.chunkPosition();best=Math.min(best,Math.max(Math.abs((long)pos.x()-key.x),Math.abs((long)pos.z()-key.z)));}
        return best;
    }
    private void load(Job job){
        var key=job.key;
        try {
            validateArea(key.level,new GenerationArea(key.x,key.z,0));
            job.ticket = true;
            key.level.getChunkSource().addTicketAndLoadWithRadius(ticket, new ChunkPos(key.x, key.z), 0)
                    .whenComplete((ignored, error) -> complete(job, () -> {
                        if (error != null) finish(job, error); else {job.loaded = true;job.loadedAt=System.nanoTime();}
                    }));
        } catch (RuntimeException failure) { finish(job, failure); }
    }

    private void snapshot(Job job) {
        var key = job.key;
        var chunk = key.level.getChunkSource().getChunkNow(key.x, key.z);
        if (chunk == null || !chunk.isLightCorrect()) return;
        job.saving = true;
        job.saveStartedAt=System.nanoTime();
        job.changed=false;
        String dimension=key.level.dimension().identifier().toString();
        int minY=key.level.getMinY(),height=key.level.getHeight();boolean sky=key.level.dimensionType().hasSkyLight();
        try {
            ((TrackedChunkSave) key.level.getChunkSource().chunkMap).farfield$saveSnapshot(chunk)
                    .thenComposeAsync(tag -> cacheSnapshot(job,tag,dimension,minY,height,sky), io)
                    .whenComplete((result, error) -> complete(job, () -> {job.result=result;finish(job, error);}));
            // The vanilla serializer has already copied the chunk. No world reads occur on the cache worker.
            releaseTicket(job);
        } catch (RuntimeException failure) { finish(job, failure); }
    }

    /** Immutable saved NBT only. Both source paths use the same decoder, clock and durable cache. */
    private CompletableFuture<VersionedColumn> cacheSnapshot(Job job,net.minecraft.nbt.CompoundTag tag,String dimension,int minY,int height,boolean sky){
        job.persistedAt=System.nanoTime();if(job.cancelled||closed)throw new CancellationException();
        try{
            var key=job.key;
            if(Boolean.getBoolean("farfield.server.snapshotProbe"))store.write(dimension,key.x,key.z,tag);
            var data=ColumnCodec.encode(SavedColumnDecoder.decode(tag,minY,height,sky));
            VersionedColumn previous;try{previous=columns.read(dimension,key.x,key.z);}catch(IOException corrupt){previous=null;}
            // Fresh process validation always crosses the durable boot floor, including rollback/reconnect.
            long revision=previous!=null&&previous.revision()>=clock.bootFloor()&&previous.data().hash().equals(data.hash())?previous.revision():clock.next();
            var result=new VersionedColumn(revision,data);
            return cacheWrites.enqueue(columns,dimension,key.x,key.z,result,()->!job.cancelled&&!closed).thenApply(ignored->result);
        }catch(IOException failure){throw new CompletionException(failure);}
    }

    private void complete(Job job, Runnable completion) {
        if (!closed && !job.cancelled) completions.add(() -> {
            if (!closed && jobs.get(job.key) == job) completion.run();
        });
    }
    private void finish(Job job, Throwable error) {
        if (jobs.remove(job.key, job)) {
            releaseTicket(job); queue.finish(job.key); job.cancelled = true;
            if(error==null&&job.changed){queue.offer(List.of(job.key));return;}
            manual.finish(job.task,job.key.level,job.key.x,job.key.z,error==null);
            if (error == null) {
                if(!job.reused&&!job.fast)saved++;
                if(job.fromSaved)savedReadHits++;
                // An estimate is never a verified source: a later request checks for real terrain first.
                if(!job.fast)verifiedSources.put(job.key,job.result,requests.containsKey(job.key));
                var old=verified.put(job.key,job.result);if(old!=null)verifiedBytes-=old.data().wireBytes();
                verifiedBytes+=job.result.data().wireBytes();
                while(verified.size()>256||verifiedBytes>32L*1024*1024){var entry=verified.pollFirstEntry();verifiedBytes-=entry.getValue().data().wireBytes();}
                if(Boolean.getBoolean("farfield.server.trace")&&!job.reused)FarFieldServer.LOGGER.info("FarField server ready dimension={} x={} z={} revision={} loadMicros={} lightWaitMicros={} saveMicros={} encodeCacheMicros={}",
                        job.key.level.dimension().identifier(),job.key.x,job.key.z,job.result.revision(),
                        (job.loadedAt-job.startedAt)/1000,(job.saveStartedAt-job.loadedAt)/1000,(job.persistedAt-job.saveStartedAt)/1000,(System.nanoTime()-job.persistedAt)/1000);
                requests.finish(job.key,job.result,null);
                if(!job.reused&&!job.fromSaved&&!job.fast)FarFieldServer.saved(job.key.level,job.key.x,job.key.z);
            } else { failed++;requests.finish(job.key,null,error);FarFieldServer.LOGGER.warn("FarField generation failed at {}", job.key, error); }
        }
    }
    private void releaseTicket(Job job) {
        if (!job.ticket) return;
        job.key.level.getChunkSource().removeTicketWithRadius(ticket, new ChunkPos(job.key.x, job.key.z), 0);
        var storage = job.key.level.getDataStorage().computeIfAbsent(TicketStorage.TYPE);
        if (storage.getTickets(ChunkPos.pack(job.key.x, job.key.z)).stream().anyMatch(value -> value.getType() == ticket))
            throw new IllegalStateException("FarField generation ticket was not removed");
        verifiedReleases++;
        job.ticket = false;
    }
    public void pause(boolean value) {
        requireOwner();boolean previous=queue.paused();queue.pause(value);
        try{if(!manualRecoveryBlocked)checkpointManual(true);}catch(IllegalArgumentException failure){queue.pause(previous);throw failure;}
    }
    public void cancel() {
        requireOwner();var before=manual.snapshot();manual.cancel();
        try{checkpointManual(true);}catch(IllegalArgumentException failure){manual.restore(before);throw failure;}
        manualRecoveryBlocked=false;cancelLive();
    }
    public void taskPause(boolean value){
        requireOwner();if(manualRecoveryBlocked)throw new IllegalArgumentException("Task recovery is blocked; inspect the saved checkpoint before task cancel");
        var before=manual.snapshot();manual.pause(value);
        try{checkpointManual(true);}catch(IllegalArgumentException failure){manual.restore(before);throw failure;}
    }
    public void taskCancel(){
        requireOwner();var before=manual.snapshot();manual.cancel();
        try{checkpointManual(true);}catch(IllegalArgumentException failure){manual.restore(before);throw failure;}
        manualRecoveryBlocked=false;
        for(var column:before.queue().outstanding()){
            var key=new Key(column.level(),column.x(),column.z());
            if(!requests.containsKey(key))abandon(key);
        }
    }
    public String taskDescription(){
        var info=manual.info();return info==null?"none":info.id()+" dimension="+info.level().dimension().identifier()+" centerChunk=["+info.area().x()+", "+info.area().z()+"] radius="+info.area().radius()+" remaining="+manual.remaining()+" taskPaused="+manual.paused()+" verifying="+manual.verifying();
    }
    private void cancelLive(){
        requireOwner(); cancelled += queue.cancel().size();
        foregroundStarts=0;
        for (Job job : jobs.values()) { job.cancelled = true; releaseTicket(job); }
        jobs.clear(); completions.clear();
        requests.cancelAll();
    }
    private void checkpointManual(boolean immediate){
        if(!immediate&&manualCheckpointPending)return;
        var state=new ManualTaskStore.Saved(manual.snapshot().map(level->level.dimension().identifier().toString()),queue.paused(),++manualSequence);
        if(immediate){
            try{if(manualRecoveryBlocked)manualStore.archiveRecoveryFailure();manualStore.save(state);manualScheduledRevision=state.task().queue().revision();manualCheckpointError="";}
            catch(IOException failure){manualCheckpointError=failure.toString();throw new IllegalArgumentException("Cannot persist manual generation plan",failure);}
            return;
        }
        manualCheckpointPending=true;
        try{io.execute(()->{
            try{manualStore.save(state);manualCheckpointError="";completions.add(()->manualScheduledRevision=state.task().queue().revision());}
            catch(IOException failure){manualCheckpointError=failure.toString();FarFieldServer.LOGGER.error("Manual plan checkpoint failed; manual admissions paused",failure);}
            finally{manualCheckpointPending=false;}
        });}catch(RejectedExecutionException busy){manualCheckpointPending=false;}
    }
    public SourceIdentity identity() { return identity; }
    public dev.farfield.monitor.Pregeneration.Manual manualDetails(){
        requireOwner();var info=manual.info();if(info==null)return null;
        var reason=manualRecoveryBlocked||!manualCheckpointError.isEmpty()?dev.farfield.monitor.Pregeneration.Wait.RECOVERY:
                manual.active()&&(queue.paused()||manual.paused())?dev.farfield.monitor.Pregeneration.Wait.PAUSED:
                manual.active()&&diskPaused?dev.farfield.monitor.Pregeneration.Wait.DISK:
                manual.active()&&overloaded?dev.farfield.monitor.Pregeneration.Wait.SERVER_LOAD:
                manual.active()&&manual.verifying()?dev.farfield.monitor.Pregeneration.Wait.VERIFYING:dev.farfield.monitor.Pregeneration.Wait.NONE;
        return new dev.farfield.monitor.Pregeneration.Manual(info.id(),info.area().x(),info.area().z(),info.area().radius(),reason);
    }
    /** Constant-time manual-plan counters; call only on the server thread. */
    public dev.farfield.monitor.Pregeneration.Task pregeneration() {
        requireOwner();
        var state=dev.farfield.monitor.Pregeneration.State.IDLE;
        if(manualRecoveryBlocked||!manualCheckpointError.isEmpty())state=dev.farfield.monitor.Pregeneration.State.UNAVAILABLE;
        else if(manual.total()>0) {
            if(manual.remaining()==0)state=manual.failed()>0?dev.farfield.monitor.Pregeneration.State.FAILED:
                    manual.cancelled()>0?dev.farfield.monitor.Pregeneration.State.CANCELLED:dev.farfield.monitor.Pregeneration.State.COMPLETE;
            else state=queue.paused()||manual.paused()?dev.farfield.monitor.Pregeneration.State.PAUSED:
                    overloaded||diskPaused?dev.farfield.monitor.Pregeneration.State.WAITING:dev.farfield.monitor.Pregeneration.State.RUNNING;
        }
        return new dev.farfield.monitor.Pregeneration.Task("farfield",manual.info()==null?"":manual.info().level().dimension().identifier().toString(),state,manual.completed(),manual.total(),manual.failed(),manual.cancelled(),manual.inFlight());
    }
    public Map<String, Object> status() {
        requireOwner();
        var result = new LinkedHashMap<String,Object>(Map.of("queued", queue.pending(), "active", queue.active(), "tickets", jobs.values().stream().filter(j -> j.ticket).count(),
                "savedAndCached", saved, "failed", failed, "cancelled", cancelled, "paused", queue.paused(), "loadPaused", overloaded,
                "verifiedReleases", verifiedReleases,"diskPaused",diskPaused));
        result.put("manualAreas",manual.areas()); result.put("manualInFlight",manual.inFlight());
        result.put("manualTotal",manual.total()); result.put("manualCompleted",manual.completed());
        result.put("manualFailed",manual.failed()); result.put("manualCancelled",manual.cancelled());
        result.put("manualRemaining",manual.remaining());
        if(FAST_TERRAIN){result.put("fastColumns",fastColumns);result.put("fastFailures",fastFailures);result.put("fastMeanMicros",fastColumns==0?0:fastNanos/fastColumns/1000);result.put("fastBandFallbacks",FastTerrain.BAND_FALLBACKS.get());result.put("coarseEstimates",estimates.get());}
        result.put("manualCheckpointPending",manualCheckpointPending);result.put("manualCheckpointError",manualCheckpointError);
        result.put("manualRecoveryBlocked",manualRecoveryBlocked);result.put("manualRecentFailures",manual.snapshot().queue().failures().size());
        result.put("manualTask",taskDescription());
        result.put("verifiedSourceReceipts",verifiedSources.size());result.put("verifiedDiskHits",verifiedDiskHits);result.put("verifiedDiskMisses",verifiedDiskMisses);
        result.put("savedReadHits",savedReadHits);result.put("savedReadFallbacks",savedReadFallbacks);
        result.putAll(columns.stats());
        return result;
    }
    @Override public void close() {
        requireOwner(); if (closed) return;
        if(!manualRecoveryBlocked)try{checkpointManual(true);}catch(IllegalArgumentException failure){FarFieldServer.LOGGER.error("Preserving previous manual checkpoint on shutdown",failure);}
        closed = true; cancelLive(); io.shutdown();if(fastWorkers!=null)fastWorkers.shutdownNow();
        FarFieldServer.LOGGER.info("FarField server stopped: {}", status());
    }
    private void requireOwner() { if (!server.isSameThread()) throw new IllegalStateException("Server thread required"); }
    private record Key(ServerLevel level, int x, int z) {}
    private static final class Job {
        final Key key; final long started;
        final long startedAt=System.nanoTime();long loadedAt,saveStartedAt;volatile long persistedAt;
        boolean loaded, saving, ticket, changed,reused,readingSaved,fromSaved,fast;
        UUID task;
        VersionedColumn result;
        volatile boolean cancelled;
        Job(Key key, long started) { this.key = key; this.started = started; }
    }
}
