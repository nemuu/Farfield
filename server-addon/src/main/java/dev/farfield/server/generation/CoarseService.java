package dev.farfield.server.generation;

import dev.farfield.server.FarFieldServer;
import dev.farfield.server.CoarseOrder;
import dev.farfield.server.protocol.*;
import dev.farfield.server.storage.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicLongArray;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.dimension.DimensionType;
import net.minecraft.world.level.storage.LevelResource;

/** Saved-only far supply. One bounded I/O/aggregation owner, shared cancellable root demands. */
public final class CoarseService implements AutoCloseable {
    /** A passive startup floor may use stable saved terrain, never force its production. */
    public static final class SourceDeferredException extends IOException {
        public SourceDeferredException(){super("Startup source is incomplete or still changing");}
        @Override public synchronized Throwable fillInStackTrace(){return this;}
    }
    private record Key(ServerLevel level,CoarseOrder.Key node){}
    private record Region(ServerLevel level,int x,int z){}
    private record Column(ServerLevel level,int x,int z){}
    private final MinecraftServer server;private final GenerationService generation;
    private final Map<Key,Job> jobs=new LinkedHashMap<>();
    private final SharedRequests<Key,CoarseBuild.Result> requests=new SharedRequests<>(this::abandon);
    private final ConcurrentLinkedQueue<Runnable> completions=new ConcurrentLinkedQueue<>();
    private final Map<Region,Long> changes=new ConcurrentHashMap<>();
    private final Map<Region,AtomicLongArray> columnChanges=new ConcurrentHashMap<>();
    private final Map<Column,Long> dirty=new ConcurrentHashMap<>();
    private final AtomicLong epoch=new AtomicLong();
    private final ThreadPoolExecutor worker=new ThreadPoolExecutor(1,1,0,TimeUnit.SECONDS,new ArrayBlockingQueue<>(64),r->{var t=new Thread(r,"FarField-saved-hierarchy");t.setDaemon(true);return t;},new ThreadPoolExecutor.AbortPolicy());
    private final Path cacheRoot;private final long cacheQuota;
    private ColumnFiles cache;private volatile boolean closed;
    private final RegionPresence presence=new RegionPresence(2048);
    private final RegionContentIndex content=new RegionContentIndex(128);
    private final DecodedCoarseCache decoded=new DecodedCoarseCache(8L*1024*1024);
    private volatile long reads,reductions,hits,missing,completed,failed,cancelled,retries,passiveDeferred,preflightForcedSaves;
    private volatile String lastError="";
    public CoarseService(MinecraftServer server,GenerationService generation){
        this.server=server;this.generation=generation;var identity=generation.identity();
        cacheRoot=server.getWorldPath(LevelResource.ROOT).resolve("farfield-server/hierarchy-v1/"+identity.world()+"/"+identity.epoch());
        cacheQuota=Math.max(64L*1024*1024,generation.settings().cacheBytes()/4);
    }
    public SharedRequests.Subscription<CoarseBuild.Result> subscribe(ServerLevel level,CoarseOrder.Key node){return subscribe(level,node,false);}
    /** estimate: columns with no complete saved chunk are estimated by fast terrain, so the node completes. */
    public SharedRequests.Subscription<CoarseBuild.Result> subscribe(ServerLevel level,CoarseOrder.Key node,boolean estimate){return subscribe(level,node,estimate,false);}
    public SharedRequests.Subscription<CoarseBuild.Result> subscribe(ServerLevel level,CoarseOrder.Key node,boolean estimate,boolean passive){
        requireOwner();var key=new Key(level,node);
        if(closed)return SharedRequests.Subscription.failed(new CancellationException());
        if(requests.containsKey(key))return requests.subscribe(key);
        if(jobs.size()>=32)return SharedRequests.Subscription.failed(new RejectedExecutionException("Far hierarchy queue full"));
        var subscription=requests.subscribe(key);var job=new Job(key,estimate,passive);jobs.put(key,job);
        try{worker.execute(()->step(job));}catch(RejectedExecutionException busy){jobs.remove(key);requests.finish(key,null,busy);}
        return subscription;
    }
    private void abandon(Key key){requireOwner();var job=jobs.remove(key);if(job!=null){job.cancelled=true;cancelled++;}}
    public void changed(ServerLevel level,int x,int z){
        requireOwner();
        if(changes.size()>=2048||dirty.size()>=8192){epoch.incrementAndGet();changes.clear();columnChanges.clear();dirty.clear();}
        sourceChanged(level,x,z);dirty.merge(new Column(level,x,z),1L,Long::sum);
    }
    public void saved(ServerLevel level,int x,int z){
        requireOwner();if(changes.size()>=2048){epoch.incrementAndGet();changes.clear();columnChanges.clear();}
        sourceChanged(level,x,z);
    }
    private void sourceChanged(ServerLevel level,int x,int z){
        var region=new Region(level,x>>5,z>>5);
        columnChanges.computeIfAbsent(region,ignored->new AtomicLongArray(1024)).incrementAndGet((x&31)+(z&31)*32);
        changes.merge(region,1L,Long::sum);
    }
    public void invalidateAll(){requireOwner();epoch.incrementAndGet();changes.clear();columnChanges.clear();dirty.clear();}
    public void tick(){requireOwner();for(int i=0;i<128;i++){var next=completions.poll();if(next==null)break;next.run();}}
    private void step(Job job){
        if(closed||job.cancelled)return;
        try{
            if(cache==null)cache=new ColumnFiles(cacheRoot,cacheQuota);
            if(job.build==null){
                // Complete our own forced saves before freezing region dependencies. Saving
                // each leaf during reduction made its siblings invalidate one another forever.
                if(!job.source.prepare()){worker.execute(()->step(job));return;}
                job.build=new CoarseBuild(new CoarseBuild.Node(job.key.node.level(),job.key.node.x(),job.key.node.z()),job.source);
            }
            long beforeReads=job.build.nativeReads(),beforeReductions=job.build.reductions();
            boolean done=job.build.step(16,4_000_000);
            reads+=job.build.nativeReads()-beforeReads;reductions+=job.build.reductions()-beforeReductions;
            if(closed||job.cancelled)return;
            if(done){
                var result=job.build.result();if(!result.complete())missing++;
                // A single completed transfer may hold at most 2 MiB; 32 slots are bounded at 64 MiB.
                if(result.complete()&&result.column().data().wireBytes()>2*1024*1024)throw new IOException("Coarse transfer exceeds its memory slot");
                if(result.complete()&&result.column().revision()<generation.revisionClock().bootFloor())
                    result=new CoarseBuild.Result(true,15,new VersionedColumn(generation.revisionClock().next(),result.column().data()));
                finish(job,result,null);
            }else worker.execute(()->step(job));
        }catch(CoarseBuild.NotReadyException waiting){
            // Resume when the estimate lands instead of holding the single hierarchy worker.
            waiting.pending.whenComplete((value,failure)->{
                if(closed||job.cancelled)return;
                try{worker.execute(()->step(job));}catch(RejectedExecutionException busy){finish(job,null,busy);}
            });
        }catch(Throwable error){finish(job,null,error);}
    }
    private void finish(Job job,CoarseBuild.Result value,Throwable error){
        completions.add(()->{
            if(jobs.get(job.key)!=job||job.cancelled||closed)return;
            jobs.remove(job.key);if(error==null)completed++;else if(error instanceof CoarseBuild.RetryException)retries++;
            else if(error instanceof SourceDeferredException)passiveDeferred++;
            else{failed++;lastError=job.key.node+": "+error;}
            requests.finish(job.key,value,error);
        });
    }
    private final class Job {
        final Key key;final boolean estimate,passive;final SavedSource source;volatile boolean cancelled;CoarseBuild build;
        Job(Key key,boolean estimate,boolean passive){this.key=key;this.estimate=estimate;this.passive=passive;source=new SavedSource(this);}
    }
    private final class SavedSource implements CoarseBuild.Source {
        final Job job;final ServerLevel level;final String dimension;final Path regions;final int minY,height;final boolean sky;
        final net.minecraft.server.level.ChunkMap chunks;
        ColumnFiles.Write writing;CoarseBuild.Node writeKey;
        SavedSource(Job job){
            this.job=job;level=job.key.level;dimension=level.dimension().identifier().toString();
            regions=DimensionType.getStorageFolder(level.dimension(),server.getWorldPath(LevelResource.ROOT)).resolve("region");
            minY=level.getMinY();height=level.getHeight();sky=level.dimensionType().hasSkyLight();chunks=level.getChunkSource().chunkMap;
        }
        private void check()throws IOException{if(closed||job.cancelled)throw new InterruptedIOException("Coarse request cancelled");}
        boolean prepare()throws IOException{
            check();
            if(job.passive){
                // A 16x16 startup floor must not serialize/save hundreds of
                // live chunks or fingerprint partially written new regions.
                for(var column:dirty.keySet())if(column.level==level&&job.key.node.contains(column.x,column.z))throw new SourceDeferredException();
                int span=job.key.node.span(),x=(int)job.key.node.minX(),z=(int)job.key.node.minZ();
                for(int rz=z>>5;rz<=((z+span-1)>>5);rz++)for(int rx=x>>5;rx<=((x+span-1)>>5);rx++){
                    var region=new Region(level,rx,rz);Path path=regions.resolve("r."+rx+"."+rz+".mca");
                    if(!presence.all(path,Math.max(x,rx*32)-rx*32,Math.min(x+span,rx*32+32)-rx*32,
                            Math.max(z,rz*32)-rz*32,Math.min(z+span,rz*32+32)-rz*32,epoch.get(),changes.getOrDefault(region,0L)))throw new SourceDeferredException();
                }
                return true;
            }
            var selected=new LinkedHashMap<Column,Long>();
            for(var entry:dirty.entrySet())if(entry.getKey().level==level&&job.key.node.contains(entry.getKey().x,entry.getKey().z)){
                selected.put(entry.getKey(),entry.getValue());if(selected.size()==2)break;
            }
            if(selected.isEmpty())return true;
            try{
                server.submit(()->{
                    var receipts=new ArrayList<CompletableFuture<?>>();
                    for(var entry:selected.entrySet()){
                        if(closed||job.cancelled)throw new CancellationException();
                        var key=entry.getKey();var loaded=level.getChunkSource().getChunkNow(key.x,key.z);
                        if(loaded==null){dirty.remove(key,entry.getValue());continue;}
                        if(!loaded.isLightCorrect())return CompletableFuture.failedFuture(new CoarseBuild.RetryException("Live source is still lighting"));
                        preflightForcedSaves++;receipts.add(((TrackedChunkSave)chunks).farfield$saveSnapshot(loaded).thenRun(()->dirty.remove(key,entry.getValue())));
                    }
                    return CompletableFuture.allOf(receipts.toArray(CompletableFuture[]::new));
                }).thenCompose(value->value).get(10,TimeUnit.SECONDS);
                return false;
            }catch(InterruptedException e){Thread.currentThread().interrupt();throw new InterruptedIOException();}
            catch(ExecutionException e){if(e.getCause() instanceof CoarseBuild.RetryException retry)throw retry;throw new IOException("Live coarse source save failed",e.getCause());}
            catch(TimeoutException e){throw new IOException("Live coarse source save timed out",e);}
        }
        private String namespace(CoarseBuild.Node node){return dimension+"/coarse-v1/"+node.level();}
        public String stamp(CoarseBuild.Node key)throws IOException{
            check();int span=1<<key.level(),x=key.x()*span,z=key.z()*span;
            var stamp=new StringBuilder().append(epoch.get()).append(':').append(minY).append(':').append(height).append(':').append(sky);
            // Estimated leaves are not saved terrain: their reductions never satisfy a saved-only request.
            if(job.estimate)stamp.append(":estimate");
            for(int rz=z>>5;rz<=((z+span-1)>>5);rz++)for(int rx=x>>5;rx<=((x+span-1)>>5);rx++){
                Path path=regions.resolve("r."+rx+"."+rz+".mca");var region=new Region(level,rx,rz);var versions=columnChanges.get(region);
                stamp.append('|').append(rx).append(',').append(rz).append(':');
                try{stamp.append(content.stamp(path,Math.max(x,rx*32)-rx*32,Math.max(z,rz*32)-rz*32,Math.min(span,32),
                        epoch.get(),changes.getOrDefault(region,0L),slot->versions==null?0:versions.get(slot)));}
                catch(RegionContentIndex.ChangedException changed){throw new CoarseBuild.RetryException(changed.getMessage());}
            }
            return ColumnCodec.hash(stamp.toString().getBytes(StandardCharsets.UTF_8));
        }
        public boolean anySaved(CoarseBuild.Node key)throws IOException{
            check();int span=1<<key.level(),x=key.x()*span,z=key.z()*span;
            if(job.estimate){prefetch(key);return true;}
            for(int rz=z>>5;rz<=((z+span-1)>>5);rz++)for(int rx=x>>5;rx<=((x+span-1)>>5);rx++){
                Path path=regions.resolve("r."+rx+"."+rz+".mca");
                if(presence.any(path,Math.max(x,rx*32)-rx*32,Math.min(x+span,rx*32+32)-rx*32,
                        Math.max(z,rz*32)-rz*32,Math.min(z+span,rz*32+32)-rz*32,epoch.get(),changes.getOrDefault(new Region(level,rx,rz),0L)))return true;
            }
            return false;
        }
        public NativeColumn read(int x,int z)throws IOException{
            check();
            try{
                var dirtyKey=new Column(level,x,z);Long changed=dirty.get(dirtyKey);
                if(changed!=null)throw new CoarseBuild.RetryException("Source changed after coarse preflight");
                if(job.estimate&&!savedColumn(x,z))return estimated(x,z);
                var tag=chunks.read(new ChunkPos(x,z)).get(10,TimeUnit.SECONDS);check();
                if(tag.isEmpty()||!tag.get().getStringOr("Status","").equals("minecraft:full")||!tag.get().getBooleanOr("isLightOn",false))return job.estimate?estimated(x,z):null;
                var value=SavedColumnDecoder.decode(tag.get(),minY,height,sky);
                if(value.x!=x||value.z!=z)throw new IOException("Saved column coordinate mismatch");return value;
            }catch(InterruptedException e){Thread.currentThread().interrupt();throw new InterruptedIOException();}
            catch(ExecutionException|TimeoutException e){throw new IOException("Saved column read failed",e);}
        }
        public VersionedColumn cached(CoarseBuild.Node key,String stamp)throws IOException{
            check();VersionedColumn stored;
            try{stored=cache.read(namespace(key),key.x(),key.z());if(stored==null)return null;
                var old=StampedColumn.decode(stored);if(!stamp.equals(old.stamp()))return null;
                var value=decoded.get(old.column().data());
                if(value.level()!=key.level()||value.x()!=key.x()||value.z()!=key.z()||value.worldMinY()!=minY||value.worldHeight()!=height||value.sky()!=sky)throw new IOException("Invalid cached coarse identity");
                hits++;return old.column();
            }catch(IOException|IllegalArgumentException corrupt){cache.discard(namespace(key),key.x(),key.z());return null;}
        }
        public CoarseColumn decoded(CoarseBuild.Node key,String stamp)throws IOException{
            var saved=cached(key,stamp);return saved==null?null:decoded.get(saved.data());
        }
        public boolean save(CoarseBuild.Node key,String stamp,VersionedColumn column)throws IOException{
            check();
            if(writing==null){writing=cache.beginWrite(namespace(key),key.x(),key.z(),new StampedColumn(stamp,column).encode());writeKey=key;}
            if(!key.equals(writeKey))throw new IOException("Concurrent coarse write in one job");
            if(!writing.step())return false;writing=null;writeKey=null;return true;
        }
        public long revision()throws IOException{return generation.revisionClock().next();}
        /** Hierarchy worker only: estimates requested for this job's columns. */
        private final Map<Long,CompletableFuture<NativeColumn>> estimates=new HashMap<>();
        private boolean savedColumn(int x,int z)throws IOException{
            int rx=x>>5,rz=z>>5;Path path=regions.resolve("r."+rx+"."+rz+".mca");
            return presence.any(path,x-rx*32,x-rx*32+1,z-rz*32,z-rz*32+1,epoch.get(),changes.getOrDefault(new Region(level,rx,rz),0L));
        }
        /** Every unsaved column of the node goes to the fast-terrain workers at once; reads then collect them. */
        private void prefetch(CoarseBuild.Node key)throws IOException{
            int span=1<<key.level();
            for(int dz=0;dz<span;dz++)for(int dx=0;dx<span;dx++){
                int x=key.x()*span+dx,z=key.z()*span+dz;long column=ChunkPos.pack(x,z);
                if(!estimates.containsKey(column)&&!savedColumn(x,z))estimates.put(column,generation.estimate(level,x,z,1+key.level(),()->closed||job.cancelled));
            }
        }
        private NativeColumn estimated(int x,int z)throws IOException{
            long column=ChunkPos.pack(x,z);
            var future=estimates.computeIfAbsent(column,k->generation.estimate(level,x,z,1,()->closed||job.cancelled));
            if(!future.isDone())throw new CoarseBuild.NotReadyException(future);
            try{return future.join();}
            catch(CompletionException|CancellationException failed){estimates.remove(column);throw new IOException("Fast terrain estimate failed",failed);}
        }
    }
    public Map<String,Object> status(){var result=new LinkedHashMap<String,Object>(Map.of("pending",jobs.size(),"completed",completed,"failed",failed,"missing",missing,
        "cancelled",cancelled,"nativeReads",reads,"reductions",reductions,"cacheHits",hits,"cacheBytes",cache==null?0:cache.stats().get("nativeCacheBytes"),"lastError",lastError));result.put("retries",retries);result.put("passiveDeferred",passiveDeferred);result.put("preflightForcedSaves",preflightForcedSaves);result.put("fingerprintedColumns",content.payloadReads());result.put("fingerprintedRegions",content.size());return result;}
    private void requireOwner(){if(!server.isSameThread())throw new IllegalStateException("Coarse owner is the server thread");}
    @Override public void close(){requireOwner();closed=true;jobs.values().forEach(j->j.cancelled=true);jobs.clear();requests.cancelAll();worker.shutdownNow();completions.clear();}
}
