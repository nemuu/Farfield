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
    /** Residency after a snapshot; a distinct type so the generation ticket check below still sees only its own. */
    private final TicketType linger = new TicketType(0, TicketType.FLAG_LOADING);
    private final GenerationQueue<Key> queue;
    private final Map<Key, Job> jobs = new HashMap<>();
    private final SharedRequests<Key,VersionedColumn> requests = new SharedRequests<>(this::abandon);
    private final LinkedHashMap<Key,VersionedColumn> verified=new LinkedHashMap<>(16,.75f,true);
    private final Map<Key,NativeColumn> recentColumns=Collections.synchronizedMap(new LinkedHashMap<Key,NativeColumn>(256,.75f,true){
        @Override protected boolean removeEldestEntry(Map.Entry<Key,NativeColumn> eldest){return size()>512;}
    });
    private final VerifiedSources<Key> verifiedSources=new VerifiedSources<>(32768,4096);
    private long verifiedDiskHits,verifiedDiskMisses,savedReadHits,savedReadFallbacks;
    private long verifiedBytes;
    private final ConcurrentLinkedQueue<Runnable> completions = new ConcurrentLinkedQueue<>();
    private final ColumnWriteback cacheWrites=new ColumnWriteback(error->FarFieldServer.LOGGER.warn("Native cache maintenance failed",error));
    // Fast mode runs up to 32 generation jobs; each may queue a cache read and a snapshot encode here.
    private final ThreadPoolExecutor io = new ColumnIoExecutor("FarField-server-cache",dev.farfield.server.FastDefaults.supply()?72:4,cacheWrites,()->GenerationService.this.closed);
    /**
     * Column encodes are pure CPU (saved NBT to the wire format) and ran on the serial cache owner above, together with
     * its fsync'd writes and the stream's cache reads. With 64 ahead jobs its 72-slot queue overflowed: 7.6% of jobs
     * failed with RejectedExecutionException and lost their column. They now run here; only file work stays serial.
     */
    private static final boolean LOCAL_FAST_STREAM = dev.farfield.server.FastDefaults.enabled("farfield.server.localFastStream");
    private final ThreadPoolExecutor encoders=encodeExecutor();
    private static ThreadPoolExecutor encodeExecutor(){
        int defaultWorkers=LOCAL_FAST_STREAM&&LocalColumnBridge.ENABLED
                ?Math.max(2,Runtime.getRuntime().availableProcessors()/2)
                :Math.max(1,Runtime.getRuntime().availableProcessors()/4);
        int workers=Math.clamp(Integer.getInteger("farfield.server.encodeWorkers",defaultWorkers),1,12);
        var pool=new ThreadPoolExecutor(workers,workers,30,TimeUnit.SECONDS,new LinkedBlockingQueue<>(),r->{var t=new Thread(r,"FarField-server-encode");t.setDaemon(true);t.setPriority(Thread.NORM_PRIORITY-1);return t;});
        pool.allowCoreThreadTimeOut(true);return pool;
    }
    /** Cache-owner work that found its queue full; resubmitted from the owner thread instead of failing the job. */
    private final java.util.concurrent.ConcurrentLinkedDeque<Runnable> deferredIo=new java.util.concurrent.ConcurrentLinkedDeque<>();
    private final java.util.concurrent.atomic.LongAdder ioDeferrals=new java.util.concurrent.atomic.LongAdder();
    /**
     * farfield.server.fastTerrain (default off: real generation; true opts in to estimates): a column with no complete saved chunk is estimated from the world's
     * generator in a temporary chunk (see FastTerrain) instead of generating, lighting and saving a real one.
     * Manual pregeneration still generates real chunks.
     */
    public static final boolean FAST_TERRAIN=dev.farfield.server.FastDefaults.terrain();
    /**
     * farfield.server.autoGenerate (default off): passive streaming reads only already-saved or currently-loaded
     * chunks up to the configured display limit; it never forces background chunk generation unless a manual
     * pregeneration task is running or -Dfarfield.server.autoGenerate=true is explicitly set.
     */
    public static final boolean AUTO_GENERATE=Boolean.getBoolean("farfield.server.autoGenerate");
    public static final class UnsavedColumnException extends IOException {
        public UnsavedColumnException(){super("Column is not saved on disk");}
        @Override public synchronized Throwable fillInStackTrace(){return this;}
    }
    /** With fast terrain, native columns go only this far (farfield.server.fastNativeRadius); coarse nodes cover the rest. */
    public static final int FAST_NATIVE_RADIUS=Math.clamp(Integer.getInteger("farfield.server.fastNativeRadius",32),8,64);
    private static final java.util.concurrent.atomic.AtomicLong FAST_SEQUENCE=new java.util.concurrent.atomic.AtomicLong();
    /**
     * farfield.server.aheadInFlight (default 0 unless autoGenerate is enabled): real chunks queued ahead of each player's
     * stream in its own neighbourhood order, without waiting for client acknowledgements. Online requests used to be the
     * only demand, and the stream refills them only as the client acknowledges transfers, so generation averaged 5-10
     * jobs in flight and used under one core. Ahead work fills its own slots on top of the base concurrency, so online
     * and manual work always keep theirs; the client still pulls at its own pace and then finds verified sources.
     */
    public static final int AHEAD_IN_FLIGHT=Math.clamp(Integer.getInteger("farfield.server.aheadInFlight",
            !AUTO_GENERATE?0:(LOCAL_FAST_STREAM&&LocalColumnBridge.ENABLED?256:(dev.farfield.server.FastDefaults.supply()?64:0))),0,512);
    /**
     * farfield.server.drainSaves (default on): once a chunk is serialized and its ticket released, its job waits only for
     * the save copy and the encode, so it gives its generation slot back (up to this many jobs).
     */
    private static final int DRAIN_LIMIT=dev.farfield.server.FastDefaults.enabled("farfield.server.drainSaves")?128:0;
    /**
     * farfield.server.settleTicks (default 200 with fast supply, 0: off) and farfield.server.settleLimit (384): an ahead
     * column nobody waits for yet is snapshotted once its eight neighbours are lit (see SettleHold); the stream holds
     * new columns back the same way (ServerStreams.STREAM_SETTLE_TICKS), so the request finds a column that stays valid.
     * farfield.server.settleRequestedTicks (default 0): how long a column a subscriber already waits for may wait too.
     */
    private static final SettleHold SETTLE=new SettleHold(Math.clamp(Integer.getInteger("farfield.server.settleTicks",dev.farfield.server.FastDefaults.supply()?200:0),0,6000),
            Math.clamp(Integer.getInteger("farfield.server.settleRequestedTicks",0),0,6000),Math.clamp(Integer.getInteger("farfield.server.settleLimit",384),0,4096));
    private int parked;
    private long settledLit,settleTimeouts,settleWaitTicks;
    /**
     * farfield.server.lingerTicks (default 200 with fast supply, 0: off) and farfield.server.lingerLimit (1024): a
     * snapshotted chunk keeps a loading ticket this long. Releasing it at once unloaded it, and the neighbours generating
     * next needed it (and its lower-status neighbours) again: 21% of world-generation CPU went to parsing those saves.
     */
    private static final int LINGER_TICKS=Math.clamp(Integer.getInteger("farfield.server.lingerTicks",dev.farfield.server.FastDefaults.supply()?200:0),0,6000);
    private final LingerSet<Key> lingering=new LingerSet<>(LINGER_TICKS,Math.clamp(Integer.getInteger("farfield.server.lingerLimit",1024),1,16384));
    private long lingerEvictions;
    /** Keys queued by ahead(); they survive abandoned subscriptions and keep online-sized source receipts. */
    private final Set<Key> ahead=new HashSet<>();
    private int aheadDraining;
    private long aheadQueued,aheadGenerated,drained,writeFailures,changedWhileRunning,requeued,staleUnverified;
    /** Native columns (priority 0) run before coarse estimates; equal priorities run oldest first. */
    private record FastTask(int priority,long sequence,Runnable work) implements Runnable,Comparable<FastTask>{
        FastTask(int priority,Runnable work){this(priority,FAST_SEQUENCE.getAndIncrement(),work);}
        @Override public void run(){work.run();}
        @Override public int compareTo(FastTask other){return FastWorkOrder.compare(priority,sequence,other.priority,other.sequence);}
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
    private static final boolean DIRECT_SNAPSHOT=dev.farfield.server.FastDefaults.enabled("farfield.server.directSnapshot");
    private final dev.farfield.server.protocol.DirectColumnCapture directCapture=new dev.farfield.server.protocol.DirectColumnCapture();
    private long directSnapshots;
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
        // Settling columns wait in the drained state, so they add to the drain bound and the shared capacity.
        int settling=SETTLE.enabled()?SETTLE.limit():0;
        int concurrencyBase=LOCAL_FAST_STREAM&&LocalColumnBridge.ENABLED
                ?Math.clamp(Integer.getInteger("farfield.server.localGenerationConcurrency",512),8,1024)
                :Math.clamp(Integer.getInteger("farfield.server.generationConcurrency",8),1,32);
        queue=new GenerationQueue<>(Math.max(1024,concurrencyBase*2)+settling,(dev.farfield.server.FastDefaults.supply()
                ?Math.max(settings.concurrent(),concurrencyBase):settings.concurrent())+AHEAD_IN_FLIGHT,DRAIN_LIMIT+settling);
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
        if(manual.contains(key.level,key.x,key.z)||ahead.contains(key))return;
        var job=jobs.remove(key);
        if(job!=null){job.cancelled=true;unpark(job);releaseTicket(job);}
        queue.remove(key);cancelled++;
    }
    public void changed(ServerLevel level,int x,int z){
        requireOwner();var key=new Key(level,x,z);var old=verified.remove(key);if(old!=null){verifiedBytes-=old.data().wireBytes();LocalColumnBridge.release(old.data().hash());}
        recentColumns.remove(key);
        ((TrackedChunkSave)level.getChunkSource().chunkMap).farfield$clearDirectSnapshot(ChunkPos.pack(x,z));
        verifiedSources.remove(key);
        var job=jobs.get(key);if(job!=null&&(job.saving||job.readingSaved)){job.changed=true;changedWhileRunning++;}
    }
    public void invalidateAll(){for(var v:verified.values())LocalColumnBridge.release(v.data().hash());verified.clear();recentColumns.clear();verifiedSources.clear();verifiedBytes=0;for(var job:jobs.values())if(job.saving||job.readingSaved)job.changed=true;}
    private void rememberColumn(Key key,NativeColumn column){if(column!=null)recentColumns.put(key,column);}
    /** Any thread: returns a recently captured or decoded column if still in memory. */
    public NativeColumn recentColumn(ServerLevel level,int x,int z){return recentColumns.get(new Key(level,x,z));}
    /** Any thread: drops a recently captured column from the short-lived handoff cache once delivered. */
    public void releaseRecentColumn(ServerLevel level,int x,int z){recentColumns.remove(new Key(level,x,z));}
    /** Any thread: captures a currently loaded, lit chunk on the server thread if available. */
    public NativeColumn captureLoadedColumn(ServerLevel level,int x,int z){
        var key=new Key(level,x,z);
        var recent=recentColumns.get(key);if(recent!=null)return recent;
        if(closed)return null;
        try{
            return server.submit(()->{
                if(closed)return null;
                var live=level.getChunkSource().getChunkNow(x,z);
                if(live==null||!live.isLightCorrect())return null;
                var captured=directCapture.capture(level,live);
                rememberColumn(key,captured);
                return captured;
            }).get(2,TimeUnit.SECONDS);
        }catch(Exception ignored){return null;}
    }

    public enum Ahead{
        /** Already verified, queued or running: nothing to do. */ COVERED,
        /** Newly queued. */ QUEUED,
        /** No ahead room (or the service is closed): stop offering for now. */ FULL
    }
    @FunctionalInterface public interface ColumnFilter{boolean test(ServerLevel level,int x,int z);}
    /** Owner thread. Queue one real column ahead of the stream; nothing subscribes to it until the stream asks. */
    public Ahead ahead(ServerLevel level,int x,int z){
        requireOwner();
        if(closed||AHEAD_IN_FLIGHT==0)return Ahead.FULL;
        var key=new Key(level,x,z);
        if(verified.containsKey(key)||verifiedSources.contains(key)||jobs.containsKey(key)||queue.contains(key))return Ahead.COVERED;
        // Draining ahead jobs no longer hold generation slots; the drain bound limits them separately.
        if(ahead.size()-aheadDraining>=AHEAD_IN_FLIGHT)return Ahead.FULL;
        try{validateArea(level,new GenerationArea(x,z,0));}catch(IllegalArgumentException outsideWorld){return Ahead.COVERED;}
        if(!queue.offer(List.of(key)))return Ahead.FULL;
        ahead.add(key);aheadQueued++;return Ahead.QUEUED;
    }
    /** Owner thread. Forget queued ahead work that has not started and that no player window still wants. */
    public void retainAhead(ColumnFilter wanted){
        requireOwner();
        for(var it=ahead.iterator();it.hasNext();){
            var key=it.next();
            if(jobs.containsKey(key)||wanted.test(key.level,key.x,key.z))continue;
            it.remove();
            if(!requests.containsKey(key)&&!manual.contains(key.level,key.x,key.z))queue.remove(key);
        }
    }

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

    private static final long TICK_BUDGET_NANOS = Math.clamp(Long.getLong("farfield.server.tickBudgetMs", 8L), 1L, 50L) * 1_000_000L;

    public void tick() {
        requireOwner(); if (closed) return; ticks++;
        long tickStart = System.nanoTime();
        if(ticks%400==0&&Boolean.getBoolean("farfield.server.trace"))FarFieldServer.LOGGER.info("FarField server status {}",status());
        if(ticks%100==1)try{io.execute(()->{
            try{diskPaused=java.nio.file.Files.getFileStore(worldRoot).getUsableSpace()<256L*1024*1024;}
            catch(IOException unavailable){diskPaused=true;}
        });}catch(RejectedExecutionException busy){/* Keep the last observation; generation workers have priority. */}
        int completed = 0;
        for (Runnable completion; (completion = completions.poll()) != null;) {
            completion.run();
            if (++completed >= 256 && System.nanoTime() - tickStart >= TICK_BUDGET_NANOS) break;
        }
        for(var key:lingering.expire(ticks))releaseLinger(key);
        for(Runnable task;io.getQueue().remainingCapacity()>8&&(task=deferredIo.pollFirst())!=null;)
            try{io.execute(task);}catch(RejectedExecutionException full){deferredIo.addFirst(task);break;}
        if(ticks%20==0&&!manualRecoveryBlocked&&manual.revision()!=manualScheduledRevision)checkpointManual(false);
        int snapshots = 0;
        for (Job job : List.copyOf(jobs.values())) {
            if (ticks - job.started > 6000) finish(job, new TimeoutException("Chunk generation/save exceeded 6000 ticks"));
            else if (job.loaded && !job.saving) {
                boolean requested=requests.containsKey(job.key);
                if(litNow(job.key.level,job.key.x,job.key.z)&&!SETTLE.ready(job.task!=null||!requested&&!ahead.contains(job.key),requested,job.parked,parked,
                        job.parked?ticks-job.parkedTick:0,()->neighboursLit(job.key)))park(job);
                else if (snapshots == 0 || System.nanoTime() - tickStart < TICK_BUDGET_NANOS) {
                    snapshots++;
                    snapshot(job);
                }
            }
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
            int started = 0;
            for (;;) {
                if (started >= 1 && System.nanoTime() - tickStart >= TICK_BUDGET_NANOS) break;
                // Online requests get three admissions, then background generation gets one.
                java.util.function.Predicate<Key> eligible=k->!manual.paused()||!manual.contains(k.level,k.x,k.z)||requests.containsKey(k);
                var next=queue.poll(foregroundStarts>=3?k->manual.contains(k.level,k.x,k.z):requests::containsKey,
                        k->eligible.test(k)&&(!ahead.contains(k)||requests.containsKey(k)||manual.contains(k.level,k.x,k.z)));
                // Ahead work only takes slots that online and manual work leave free.
                if(next.isEmpty())next=queue.poll(k->false,eligible);
                if(next.isEmpty())break;
                var key=next.get();
                foregroundStarts=manual.contains(key.level,key.x,key.z)?0:Math.min(3,foregroundStarts+1);
                start(key);
                started++;
            }
        }
    }

    private void start(Key key) {
        var job = new Job(key, ticks);if(manual.contains(key.level,key.x,key.z))job.task=manual.id();jobs.put(key, job);
        var stamp=verifiedSources.get(key);
        if(stamp!=null&&!LocalColumnBridge.isLocalToken(stamp.hash())){
            try{io.execute(()->{
                VersionedColumn cached=null;
                try{var value=columns.read(key.level.dimension().identifier().toString(),key.x,key.z);
                    if(value!=null&&value.revision()==stamp.revision()&&value.data().hash().equals(stamp.hash())){
                        // Hash-checked bytes this cache wrote after encoding validated sections; streams send them as they are.
                        var header=ColumnCodec.verify(value.data());if(header.x()==key.x&&header.z()==key.z)cached=value;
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
        if(!Boolean.getBoolean("farfield.server.forceChunkValidation")&&!AUTO_GENERATE&&job.task==null){
            var live=key.level.getChunkSource().getChunkNow(key.x,key.z);
            if(live!=null&&live.isLightCorrect()){job.loaded=true;job.loadedAt=System.nanoTime();snapshot(job);return;}
            NativeColumn recent=recentColumns.get(key);
            if(recent!=null&&LocalColumnBridge.canBypassEncode()){
                try{
                    job.reused=true;job.fromSaved=true;job.loadedAt=job.saveStartedAt=job.persistedAt=System.nanoTime();
                    job.result=new VersionedColumn(clock.next(),encodeOrLocal(recent));
                    finish(job,null);return;
                }catch(IOException ignored){job.reused=false;job.fromSaved=false;}
            }
        }else if(Boolean.getBoolean("farfield.server.forceChunkValidation")||key.level.getChunkSource().getChunkNow(key.x,key.z)!=null){load(job);return;}
        validateArea(key.level,new GenerationArea(key.x,key.z,0));job.readingSaved=true;
        int version=net.minecraft.SharedConstants.getCurrentVersion().dataVersion().version();
        key.level.getChunkSource().chunkMap.read(new ChunkPos(key.x,key.z)).copy().orTimeout(10,TimeUnit.SECONDS).whenComplete((saved,error)->complete(job,()->{
            job.readingSaved=false;
            boolean allowUnlit=!AUTO_GENERATE&&job.task==null;
            // Recheck live ownership and every mutation seen while I/O was pending.
            if(error!=null||saved.isEmpty()||job.changed||key.level.getChunkSource().getChunkNow(key.x,key.z)!=null
                    ||!SavedColumnDecoder.currentSaved(saved.get(),key.x,key.z,version,allowUnlit)){
                savedReadFallbacks++;
                // Only a column that has never been completed is estimated; an outdated or unlit save is real terrain.
                boolean absent=error==null&&(saved.isEmpty()||!saved.get().getStringOr("Status","").equals("minecraft:full"));
                if(FAST_TERRAIN&&absent&&job.task==null&&!job.changed&&key.level.getChunkSource().getChunkNow(key.x,key.z)==null
                        &&FastTerrain.supported(key.level))fast(job);
                else if(!AUTO_GENERATE&&job.task==null){
                    var live=key.level.getChunkSource().getChunkNow(key.x,key.z);
                    if(live!=null&&live.isLightCorrect()){job.loaded=true;job.loadedAt=System.nanoTime();snapshot(job);}
                    else finish(job,new UnsavedColumnException());
                }
                else load(job);
                return;
            }
            job.saving=true;job.fromSaved=true;job.loadedAt=job.saveStartedAt=System.nanoTime();
            String dimension=key.level.dimension().identifier().toString();
            int minY=key.level.getMinY(),height=key.level.getHeight();boolean sky=key.level.dimensionType().hasSkyLight();
            CompletableFuture.completedFuture(saved.get()).thenComposeAsync(tag->cacheSnapshot(job,tag,dimension,minY,height,sky),encodeOn())
                    .whenComplete((result,failure)->completeColumn(job,result,()->{job.result=result;finish(job,failure);}));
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
                value=new VersionedColumn(clock.next(),encodeOrLocal(column));
            }catch(Throwable error){failure=error;}
            var result=value;var error=failure;long nanos=System.nanoTime()-started;
            completeColumn(job,result,()->{fastNanos+=nanos;if(error==null)fastColumns++;else fastFailures++;job.result=result;finish(job,error);});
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

    /** Owner thread: the column is lit now, or a snapshot (taken only once it was lit) is verified. */
    public boolean lit(ServerLevel level,int x,int z){
        requireOwner();var key=new Key(level,x,z);
        return verified.containsKey(key)||verifiedSources.contains(key)||litNow(level,x,z);
    }
    private static boolean litNow(ServerLevel level,int x,int z){
        var holder=level.getChunkSource().chunkMap.getVisibleChunkIfPresent(ChunkPos.pack(x,z));var chunk=holder==null?null:holder.getLatestChunk();
        return chunk!=null&&chunk.getPersistedStatus().isOrAfter(net.minecraft.world.level.chunk.status.ChunkStatus.LIGHT)&&chunk.isLightCorrect();
    }
    private boolean neighboursLit(Key key){return SettleHold.neighboursLit(key.x,key.z,(x,z)->lit(key.level,x,z));}
    /** A lit column waiting for its neighbours keeps its ticket but gives its generation slot back. */
    private void park(Job job){
        if(job.parked)return;
        job.parked=true;job.parkedTick=ticks;parked++;
        if(!job.drained&&queue.drain(job.key)){job.drained=true;drained++;if(ahead.contains(job.key))aheadDraining++;}
    }
    private void unpark(Job job){if(job.parked){job.parked=false;parked--;}}

    private void snapshot(Job job) {
        var key = job.key;
        var chunk = key.level.getChunkSource().getChunkNow(key.x, key.z);
        if (chunk == null || !chunk.isLightCorrect()) return;
        if(job.parked){
            settleWaitTicks+=ticks-job.parkedTick;
            if(neighboursLit(key))settledLit++;else settleTimeouts++;
            unpark(job);
        }
        job.saving = true;
        job.saveStartedAt=System.nanoTime();
        job.changed=false;
        String dimension=key.level.dimension().identifier().toString();
        int minY=key.level.getMinY(),height=key.level.getHeight();boolean sky=key.level.dimensionType().hasSkyLight();
        if(DIRECT_SNAPSHOT&&LocalColumnBridge.canBypassEncode()&&!Boolean.getBoolean("farfield.server.snapshotProbe")){
            try{
                var column=directCapture.capture(key.level,chunk);
                rememberColumn(key,column);
                ((TrackedChunkSave)key.level.getChunkSource().chunkMap).farfield$markDirectSnapshot(ChunkPos.pack(key.x,key.z));
                job.persistedAt=System.nanoTime();
                var data=LocalColumnBridge.park(column);
                var result=new VersionedColumn(clock.next(),data);
                lingerThenRelease(job);
                if(!job.drained&&queue.drain(key)){job.drained=true;drained++;if(ahead.contains(key))aheadDraining++;}
                directSnapshots++;
                job.result=result;
                finish(job,null);
                return;
            }catch(Throwable failure){finish(job,failure);return;}
        }
        try {
            var save=((TrackedChunkSave) key.level.getChunkSource().chunkMap).farfield$saveSnapshot(chunk);
            save.tag().whenComplete((ignored,error)->job.persistedAt=System.nanoTime());
            // Publish from the exact copy the region writer accepted (its pending write already answers reads of this
            // chunk) instead of after the disk write: the writer runs writes only once no load is queued, so with many
            // chunks generating the receipt trailed by seconds and held every stream slot waiting on it.
            save.tag().thenApplyAsync(tag->encode(job,tag,minY,height,sky),encodeOn())
                    .thenCompose(data->publishOrLocal(job,data,dimension))
                    .whenComplete((result, error) -> completeColumn(job, result, () -> {job.result=result;finish(job, error);}));
            // A failed write must not leave a published column for terrain that is not on disk.
            save.written().whenComplete((ignored,error)->{if(error!=null)completions.add(()->{
                writeFailures++;FarFieldServer.LOGGER.warn("FarField: region write failed at {}; cached column invalidated",key,error);
                if(!closed){changed(key.level,key.x,key.z);FarFieldServer.changed(key.level,key.x,key.z);}
            });});
            // The vanilla serializer has already copied the chunk. No world reads occur on the cache worker.
            lingerThenRelease(job);
            if(!job.drained&&queue.drain(key)){job.drained=true;drained++;if(ahead.contains(key))aheadDraining++;}
        } catch (RuntimeException failure) { finish(job, failure); }
    }

    /** Immutable saved NBT only. Both source paths use the same decoder, clock and durable cache. */
    private CompletableFuture<VersionedColumn> cacheSnapshot(Job job,net.minecraft.nbt.CompoundTag tag,String dimension,int minY,int height,boolean sky){
        job.persistedAt=System.nanoTime();
        var data=encode(job,tag,minY,height,sky);
        return publishOrLocal(job,data,dimension);
    }
    private CompletableFuture<VersionedColumn> publishOrLocal(Job job,ColumnCodec.Encoded data,String dimension){
        if(LocalColumnBridge.isLocalToken(data.hash())){
            if(job.cancelled||closed){LocalColumnBridge.release(data.hash());return CompletableFuture.failedFuture(new CancellationException());}
            try{return CompletableFuture.completedFuture(new VersionedColumn(clock.next(),data));}
            catch(IOException failure){LocalColumnBridge.release(data.hash());return CompletableFuture.failedFuture(failure);}
        }
        return onIo(()->publish(job,data,dimension));
    }
    private static ColumnCodec.Encoded encodeOrLocal(NativeColumn column)throws IOException{
        return LocalColumnBridge.canBypassEncode()?LocalColumnBridge.park(column):ColumnCodec.encode(column);
    }
    /** The snapshot probe writes source files, which only the serial cache owner may do. */
    private java.util.concurrent.Executor encodeOn(){return Boolean.getBoolean("farfield.server.snapshotProbe")?io:encoders;}
    /** Run file work on the serial cache owner; a full queue defers it to the owner thread rather than failing. */
    private <T> CompletableFuture<T> onIo(java.util.function.Supplier<CompletableFuture<T>> work){
        var result=new CompletableFuture<T>();
        Runnable task=()->{
            try{work.get().whenComplete((value,error)->{if(error!=null)result.completeExceptionally(error);else result.complete(value);});}
            catch(Throwable error){result.completeExceptionally(error);}
        };
        try{io.execute(task);}catch(RejectedExecutionException full){
            if(closed||io.isShutdown())result.completeExceptionally(full);else{ioDeferrals.increment();deferredIo.addLast(task);}
        }
        return result;
    }
    /** Cache worker: the column exactly as saved. */
    private ColumnCodec.Encoded encode(Job job,net.minecraft.nbt.CompoundTag tag,int minY,int height,boolean sky){
        if(job.cancelled||closed)throw new CancellationException();
        try{
            if(Boolean.getBoolean("farfield.server.snapshotProbe"))store.write(job.key.level.dimension().identifier().toString(),job.key.x,job.key.z,tag);
            var column=SavedColumnDecoder.decode(tag,minY,height,sky,!AUTO_GENERATE&&job.task==null);
            rememberColumn(job.key,column);
            return encodeOrLocal(column);
        }catch(IOException failure){throw new CompletionException(failure);}
    }
    /** Cache worker, after the region writer's receipt: assign the revision and persist the cached column. */
    private CompletableFuture<VersionedColumn> publish(Job job,ColumnCodec.Encoded data,String dimension){
        if(job.cancelled||closed)throw new CancellationException();
        try{
            var key=job.key;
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
    private void completeColumn(Job job, VersionedColumn result, Runnable completion) {
        if (closed || job.cancelled) {
            if (result != null) LocalColumnBridge.release(result.data().hash());
            return;
        }
        completions.add(() -> {
            if (!closed && jobs.get(job.key) == job) completion.run();
            else if (result != null) LocalColumnBridge.release(result.data().hash());
        });
    }
    private void finish(Job job, Throwable error) {
        if (jobs.remove(job.key, job)) {
            unpark(job);releaseTicket(job); queue.finish(job.key); job.cancelled = true;
            if(job.drained&&ahead.contains(job.key))aheadDraining--;
            boolean stale=error==null&&job.changed;
            // A column that changed while it was saved (mostly light spilling in from neighbours still generating) is
            // snapshotted again at once only when someone waits for it. Ahead work records no receipt instead; the
            // stream's own later request then reads the settled chunk once.
            if(stale&&(requests.containsKey(job.key)||job.task!=null)){if(job.result!=null)LocalColumnBridge.release(job.result.data().hash());requeued++;queue.offer(List.of(job.key));return;}
            boolean wasAhead=ahead.remove(job.key);
            manual.finish(job.task,job.key.level,job.key.x,job.key.z,error==null);
            if (error == null) {
                if(!job.reused&&!job.fast)saved++;
                if(job.fromSaved)savedReadHits++;
                if(wasAhead&&!job.reused&&!job.fromSaved)aheadGenerated++;
                if(stale)staleUnverified++;
                else{
                    // An estimate is never a verified source: a later request checks for real terrain first.
                    if(!job.fast)verifiedSources.put(job.key,job.result,requests.containsKey(job.key)||wasAhead);
                    var old=verified.put(job.key,job.result);if(old!=null){verifiedBytes-=old.data().wireBytes();LocalColumnBridge.release(old.data().hash());}
                    LocalColumnBridge.retain(job.result.data().hash());
                    verifiedBytes+=job.result.data().wireBytes();
                    int verifiedLimit=LocalColumnBridge.isLocalToken(job.result.data().hash())?(LOCAL_FAST_STREAM?2048:1024):256;
                    while(verified.size()>verifiedLimit||verifiedBytes>32L*1024*1024){var entry=verified.pollFirstEntry();verifiedBytes-=entry.getValue().data().wireBytes();LocalColumnBridge.release(entry.getValue().data().hash());}
                }
                if(Boolean.getBoolean("farfield.server.trace")&&!job.reused)FarFieldServer.LOGGER.info("FarField server ready dimension={} x={} z={} revision={} loadMicros={} lightWaitMicros={} saveMicros={} encodeCacheMicros={}",
                        job.key.level.dimension().identifier(),job.key.x,job.key.z,job.result.revision(),
                        (job.loadedAt-job.startedAt)/1000,(job.saveStartedAt-job.loadedAt)/1000,(job.persistedAt-job.saveStartedAt)/1000,(System.nanoTime()-job.persistedAt)/1000);
                requests.finish(job.key,job.result,null);
                LocalColumnBridge.release(job.result.data().hash());
                if(!job.reused&&!job.fromSaved&&!job.fast)FarFieldServer.saved(job.key.level,job.key.x,job.key.z);
            } else if (error instanceof UnsavedColumnException) {
                if(job.result!=null)LocalColumnBridge.release(job.result.data().hash());
                requests.finish(job.key,null,error);
            } else { if(job.result!=null)LocalColumnBridge.release(job.result.data().hash());failed++;requests.finish(job.key,null,error);FarFieldServer.LOGGER.warn("FarField generation failed at {}", job.key, error); }
        }
    }
    /** Keep the snapshotted chunk resident a while (see LINGER_TICKS), then drop the generation ticket. */
    private void lingerThenRelease(Job job){
        if(job.ticket&&lingering.enabled()&&!closed){
            job.key.level.getChunkSource().addTicketWithRadius(linger,new ChunkPos(job.key.x,job.key.z),0);
            for(var evicted:lingering.add(job.key,ticks)){releaseLinger(evicted);lingerEvictions++;}
        }
        releaseTicket(job);
    }
    private void releaseLinger(Key key){key.level.getChunkSource().removeTicketWithRadius(linger,new ChunkPos(key.x,key.z),0);}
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
        for (Job job : jobs.values()) {
            job.cancelled = true;
            if (job.result != null) {
                LocalColumnBridge.release(job.result.data().hash());
                job.result = null;
            }
            releaseTicket(job);
        }
        jobs.clear();
        for (Runnable c; (c = completions.poll()) != null;) c.run();
        ahead.clear(); aheadDraining=0; parked=0;
        for(var key:lingering.clear())releaseLinger(key);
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
        result.put("savedReadHits",savedReadHits);result.put("savedReadFallbacks",savedReadFallbacks);result.put("directSnapshots",directSnapshots);
        result.put("ahead",ahead.size());result.put("aheadQueued",aheadQueued);result.put("aheadGenerated",aheadGenerated);
        result.put("draining",queue.draining());result.put("drained",drained);result.put("writeFailures",writeFailures);
        result.put("changedWhileRunning",changedWhileRunning);result.put("requeued",requeued);result.put("staleUnverified",staleUnverified);
        result.put("ioDeferrals",ioDeferrals.sum());result.put("ioDeferred",deferredIo.size());
        result.put("changeSources",FarFieldServer.CHANGES.toString());
        result.put("lingering",lingering.size());result.put("lingerEvictions",lingerEvictions);
        result.put("surface",dev.farfield.server.worldgen.SurfacePruning.status());
        result.put("features",dev.farfield.server.worldgen.FeatureFastPaths.status());
        if(dev.farfield.server.worldgen.FeatureTiming.ENABLED)result.put("featureCpuMicrosPerChunk",dev.farfield.server.worldgen.FeatureTiming.microsPerChunk());
        if(dev.farfield.server.worldgen.WorldgenBusy.ENABLED)result.put("worldgenBusy",dev.farfield.server.worldgen.WorldgenBusy.status());
        result.put("parked",parked);result.put("settledLit",settledLit);result.put("settleTimeouts",settleTimeouts);
        result.put("settleMeanTicks",settledLit+settleTimeouts==0?0:settleWaitTicks/(settledLit+settleTimeouts));
        int loaded=0;for(var level:server.getAllLevels())loaded+=level.getChunkSource().getLoadedChunksCount();result.put("loadedChunks",loaded);
        var runtime=Runtime.getRuntime();result.put("heapUsedMiB",(runtime.totalMemory()-runtime.freeMemory())>>20);
        result.putAll(columns.stats());
        return result;
    }
    @Override public void close() {
        requireOwner(); if (closed) return;
        if(!manualRecoveryBlocked)try{checkpointManual(true);}catch(IllegalArgumentException failure){FarFieldServer.LOGGER.error("Preserving previous manual checkpoint on shutdown",failure);}
        closed = true; directCapture.clear(); recentColumns.clear(); for(var v:verified.values())LocalColumnBridge.release(v.data().hash());verified.clear();cancelLive(); io.shutdown();try{io.awaitTermination(2,TimeUnit.SECONDS);}catch(InterruptedException e){Thread.currentThread().interrupt();}encoders.shutdownNow();deferredIo.clear();if(fastWorkers!=null)fastWorkers.shutdownNow();
        FarFieldServer.LOGGER.info("FarField server stopped: {}", status());
    }
    private void requireOwner() { if (!server.isSameThread()) throw new IllegalStateException("Server thread required"); }
    private record Key(ServerLevel level, int x, int z) {
        @Override
        public int hashCode() {
            int h = x * 0x9E3779B9 + z * 0x85EBCA6B;
            h ^= h >>> 16;
            return System.identityHashCode(level) ^ h;
        }
    }
    private static final class Job {
        final Key key; final long started;
        final long startedAt=System.nanoTime();long loadedAt,saveStartedAt;volatile long persistedAt;
        boolean loaded, saving, ticket, changed,reused,readingSaved,fromSaved,fast,drained,parked;
        long parkedTick;
        UUID task;
        VersionedColumn result;
        volatile boolean cancelled;
        Job(Key key, long started) { this.key = key; this.started = started; }
    }
}
