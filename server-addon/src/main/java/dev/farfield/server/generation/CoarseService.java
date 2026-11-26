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
    record Key(ServerLevel level,CoarseOrder.Key node,boolean estimate,boolean passive){}
    private record Region(ServerLevel level,int x,int z){}
    private record Column(ServerLevel level,int x,int z){}
    private record InMemoryKey(String namespace,int x,int z,String stamp){}
    private final MinecraftServer server;private final GenerationService generation;
    private final Map<Key,Job> jobs=new LinkedHashMap<>();
    private final SharedRequests<Key,CoarseBuild.Result> requests=new SharedRequests<>(this::abandon);
    private final ConcurrentLinkedQueue<Runnable> completions=new ConcurrentLinkedQueue<>();
    private final Map<Region,Long> changes=new ConcurrentHashMap<>();
    private final Map<Region,AtomicLongArray> columnChanges=new ConcurrentHashMap<>();
    private final Map<Region,BitSet> knownColumns=new ConcurrentHashMap<>();
    private final Map<Region,Path> regionPaths=new ConcurrentHashMap<>();
    private final Map<ServerLevel,Set<Long>> existingRegions=new ConcurrentHashMap<>();
    private final Set<Region> sessionCreatedRegions=ConcurrentHashMap.newKeySet();
    private final Map<InMemoryKey,VersionedColumn> inMemoryEncoded=Collections.synchronizedMap(new LinkedHashMap<InMemoryKey,VersionedColumn>(1024,.75f,true){
        @Override protected boolean removeEldestEntry(Map.Entry<InMemoryKey,VersionedColumn> eldest){return size()>2048;}
    });
    private final Map<InMemoryKey,CoarseColumn> inMemoryDecoded=Collections.synchronizedMap(new LinkedHashMap<InMemoryKey,CoarseColumn>(512,.75f,true){
        @Override protected boolean removeEldestEntry(Map.Entry<InMemoryKey,CoarseColumn> eldest){return size()>1024;}
    });
    private final Map<Column,Long> dirty=new ConcurrentHashMap<>();
    private final AtomicLong epoch=new AtomicLong();
    private final ThreadPoolExecutor worker=new ThreadPoolExecutor(1,1,0,TimeUnit.SECONDS,new ArrayBlockingQueue<>(256),r->{var t=new Thread(r,"FarField-saved-hierarchy");t.setDaemon(true);return t;},new ThreadPoolExecutor.AbortPolicy());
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
        requireOwner();var key=new Key(level,node,estimate,passive);
        if(closed)return SharedRequests.Subscription.failed(new CancellationException());
        if(requests.containsKey(key))return requests.subscribe(key);
        if(jobs.size()>=128)return SharedRequests.Subscription.failed(new RejectedExecutionException("Far hierarchy queue full"));
        var subscription=requests.subscribe(key);var job=new Job(key,estimate,passive);jobs.put(key,job);
        try{worker.execute(()->step(job));}catch(RejectedExecutionException busy){jobs.remove(key);requests.finish(key,null,busy);}
        return subscription;
    }
    private void abandon(Key key){requireOwner();var job=jobs.remove(key);if(job!=null){job.cancelled=true;job.source.cancelEstimates();cancelled++;}}
    public void changed(ServerLevel level,int x,int z){
        requireOwner();
        if(dirty.size()>=65536)dirty.clear();
        dirty.merge(new Column(level,x,z),1L,Long::sum);
    }
    public void saved(ServerLevel level,int x,int z){
        requireOwner();
        if(changes.size()>=2048){
            epoch.incrementAndGet();changes.clear();columnChanges.clear();
            knownColumns.clear();regionPaths.clear();sessionCreatedRegions.clear();inMemoryEncoded.clear();inMemoryDecoded.clear();
        }
        dirty.remove(new Column(level,x,z));
        sourceChanged(level,x,z);
    }
    private Path regionPath(Region region){
        return regionPaths.computeIfAbsent(region,r->
                DimensionType.getStorageFolder(r.level.dimension(),server.getWorldPath(LevelResource.ROOT))
                        .resolve("region/r."+r.x+"."+r.z+".mca"));
    }
    private Set<Long> existingRegions(ServerLevel level){
        return existingRegions.computeIfAbsent(level,lvl->{
            var set=ConcurrentHashMap.<Long>newKeySet();
            Path dir=DimensionType.getStorageFolder(lvl.dimension(),server.getWorldPath(LevelResource.ROOT)).resolve("region");
            if(Files.isDirectory(dir)){
                try(var stream=Files.list(dir)){
                    stream.forEach(p->{
                        String name=p.getFileName().toString();
                        if(!name.startsWith("r.")||!name.endsWith(".mca"))return;
                        String[] parts=name.split("\\.");
                        if(parts.length==4){
                            try{
                                if(Files.isRegularFile(p)&&Files.size(p)>=8192){
                                    set.add(ChunkPos.pack(Integer.parseInt(parts[1]),Integer.parseInt(parts[2])));
                                }
                            }catch(NumberFormatException|IOException ignored){}
                        }
                    });
                }catch(IOException ignored){}
            }
            return set;
        });
    }
    public int activeChunkRadius(ServerLevel level,int centerX,int centerZ,int maxRadius){
        int minR=Math.min(64,maxRadius),upper=Math.min(256,maxRadius);
        if(upper<=minR)return minR;
        int best=minR;
        for(long packed:existingRegions(level)){
            int rx=ChunkPos.getX(packed),rz=ChunkPos.getZ(packed);
            int minCX=rx*32,maxCX=minCX+31,minCZ=rz*32,maxCZ=minCZ+31;
            int farthest=Math.max(
                    Math.max(Math.abs(minCX-centerX),Math.abs(maxCX-centerX)),
                    Math.max(Math.abs(minCZ-centerZ),Math.abs(maxCZ-centerZ)));
            if(farthest>best)best=farthest;
            if(best>=upper)return upper;
        }
        return Math.min(best,upper);
    }
    private boolean anyKnownInMemory(ServerLevel level,int rx,int rz,int minLX,int maxLX,int minLZ,int maxLZ){
        var known=knownColumns.get(new Region(level,rx,rz));
        if(known==null)return false;
        synchronized(known){
            if(known.isEmpty())return false;
            for(int lz=minLZ;lz<maxLZ;lz++){
                int row=lz*32;
                int next=known.nextSetBit(row+minLX);
                if(next>=0&&next<row+maxLX)return true;
            }
        }
        return false;
    }
    public boolean isColumnPresent(ServerLevel level,int x,int z){
        int rx=x>>5,rz=z>>5;
        if(anyKnownInMemory(level,rx,rz,x-rx*32,x-rx*32+1,z-rz*32,z-rz*32+1))return true;
        if(generation.recentColumn(level,x,z)!=null)return true;
        var live=level.getChunkSource().getChunkNow(x,z);
        if(live!=null&&live.isLightCorrect())return true;
        if(!existingRegions(level).contains(ChunkPos.pack(rx,rz)))return false;
        var region=new Region(level,rx,rz);
        if(sessionCreatedRegions.contains(region))return false;
        Path path=regionPath(region);
        synchronized(presence){
            try{
                return presence.any(path,x-rx*32,x-rx*32+1,z-rz*32,z-rz*32+1,epoch.get(),changes.getOrDefault(region,0L));
            }catch(IOException ignored){return true;}
        }
    }
    public boolean anySaved(ServerLevel level,CoarseOrder.Key key){
        int span=1<<key.level(),x=key.x()*span,z=key.z()*span;
        long currentEpoch=epoch.get();
        for(int rz=z>>5;rz<=((z+span-1)>>5);rz++)for(int rx=x>>5;rx<=((x+span-1)>>5);rx++){
            int minLX=Math.max(x,rx*32)-rx*32,maxLX=Math.min(x+span,rx*32+32)-rx*32;
            int minLZ=Math.max(z,rz*32)-rz*32,maxLZ=Math.min(z+span,rz*32+32)-rz*32;
            if(anyKnownInMemory(level,rx,rz,minLX,maxLX,minLZ,maxLZ))return true;
            var region=new Region(level,rx,rz);
            if(sessionCreatedRegions.contains(region))continue;
            Path path=regionPath(region);
            synchronized(presence){
                try{
                    if(presence.any(path,minLX,maxLX,minLZ,maxLZ,currentEpoch,changes.getOrDefault(region,0L)))return true;
                }catch(IOException ignored){return true;}
            }
        }
        return false;
    }
    private void sourceChanged(ServerLevel level,int x,int z){
        int rx=x>>5,rz=z>>5;
        existingRegions(level).add(ChunkPos.pack(rx,rz));
        var region=new Region(level,rx,rz);
        var known=knownColumns.computeIfAbsent(region,r->{
            if(!Files.exists(regionPath(r)))sessionCreatedRegions.add(r);
            return new BitSet(1024);
        });
        int slot=(x&31)+(z&31)*32;
        synchronized(known){known.set(slot);}
        columnChanges.computeIfAbsent(region,ignored->new AtomicLongArray(1024)).incrementAndGet(slot);
        changes.merge(region,1L,Long::sum);
    }
    public void invalidateAll(){
        requireOwner();epoch.incrementAndGet();changes.clear();columnChanges.clear();dirty.clear();
        knownColumns.clear();regionPaths.clear();sessionCreatedRegions.clear();inMemoryEncoded.clear();inMemoryDecoded.clear();
    }
    public void tick(){requireOwner();for(int i=0;i<512;i++){var next=completions.poll();if(next==null)break;next.run();}}
    private void step(Job job){
        if(closed||job.cancelled)return;
        try{
            if(cache==null)cache=new ColumnFiles(cacheRoot,cacheQuota);
            if(job.build==null){
                if(!job.source.prepare()){worker.execute(()->step(job));return;}
                job.build=new CoarseBuild(new CoarseBuild.Node(job.key.node.level(),job.key.node.x(),job.key.node.z()),job.source,true);
            }
            long beforeReads=job.build.nativeReads(),beforeReductions=job.build.reductions();
            boolean done=job.build.step(64,10_000_000);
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
            job.cancelled=true;job.source.cancelEstimates();requests.finish(job.key,value,error);
        });
    }
    private final class Job {
        final Key key;final boolean estimate,passive;final SavedSource source;volatile boolean cancelled;CoarseBuild build;
        Job(Key key,boolean estimate,boolean passive){this.key=key;this.estimate=estimate;this.passive=passive;source=new SavedSource(this);}
    }
    static String namespace(String dimension,int level,boolean estimate){return dimension+(estimate?"/coarse-fast-v1/":"/coarse-v1/")+level;}
    private final class SavedSource implements CoarseBuild.Source {
        final Job job;final ServerLevel level;final String dimension;final Path regions;final int minY,height;final boolean sky;
        final net.minecraft.server.level.ChunkMap chunks;
        ColumnFiles.Write writing;CoarseBuild.Node writeKey;
        final SourcePreparation preparation=new SourcePreparation();
        final Map<CoarseBuild.Node,String> jobStamps=new HashMap<>();
        final Map<CoarseBuild.Node,CoarseColumn> jobLeaves=new HashMap<>();
        SavedSource(Job job){
            this.job=job;level=job.key.level;dimension=level.dimension().identifier().toString();
            regions=DimensionType.getStorageFolder(level.dimension(),server.getWorldPath(LevelResource.ROOT)).resolve("region");
            minY=level.getMinY();height=level.getHeight();sky=level.dimensionType().hasSkyLight();chunks=level.getChunkSource().chunkMap;
        }
        private void check()throws IOException{if(closed||job.cancelled)throw new InterruptedIOException("Coarse request cancelled");}
        boolean prepare()throws IOException{
            check();
            if(preparation.pending()){preparation.await();return false;}
            for(var entry:dirty.entrySet())if(entry.getKey().level==level&&job.key.node.contains(entry.getKey().x,entry.getKey().z)){
                if(savedColumn(entry.getKey().x,entry.getKey().z))dirty.remove(entry.getKey(),entry.getValue());
            }
            return true;
        }
        private String namespace(CoarseBuild.Node node){return CoarseService.namespace(dimension,node.level(),job.estimate);}
        public String stamp(CoarseBuild.Node key)throws IOException{
            check();
            String memo=jobStamps.get(key);if(memo!=null)return memo;
            int span=1<<key.level(),x=key.x()*span,z=key.z()*span;
            var stamp=new StringBuilder().append(epoch.get()).append(':').append(minY).append(':').append(height).append(':').append(sky);
            // Estimated leaves are not saved terrain: their reductions never satisfy a saved-only request.
            if(job.estimate)stamp.append(":estimate");
            for(int rz=z>>5;rz<=((z+span-1)>>5);rz++)for(int rx=x>>5;rx<=((x+span-1)>>5);rx++){
                int minLX=Math.max(x,rx*32)-rx*32,maxLX=Math.min(x+span,rx*32+32)-rx*32;
                int minLZ=Math.max(z,rz*32)-rz*32,maxLZ=Math.min(z+span,rz*32+32)-rz*32;
                var region=new Region(level,rx,rz);var versions=columnChanges.get(region);
                long versionHash=0L;int knownCount=0;
                if(versions!=null){
                    for(int lz=minLZ;lz<maxLZ;lz++){
                        int row=lz*32;
                        for(int lx=minLX;lx<maxLX;lx++){
                            long v=versions.get(row+lx);
                            if(v!=0L){
                                versionHash=versionHash*31L+((row+lx+1L)*0x9E3779B97F4A7C15L^v);
                                knownCount++;
                            }
                        }
                    }
                }
                stamp.append('|').append(rx).append(',').append(rz).append(':').append(knownCount).append(':').append(Long.toHexString(versionHash)).append(':');
                int area=(maxLX-minLX)*(maxLZ-minLZ);
                if(sessionCreatedRegions.contains(region)||knownCount==area){
                    stamp.append("mem");
                }else{
                    Path path=regions.resolve("r."+rx+"."+rz+".mca");
                    for(int attempt=0;;attempt++){
                        try{
                            stamp.append(content.stamp(path,minLX,minLZ,Math.min(span,32),
                                    epoch.get(),0L,slot->0L));
                            break;
                        }catch(RegionContentIndex.ChangedException changed){
                            if(knownCount>0){stamp.append("changing");break;}
                            if(attempt>=2)throw new CoarseBuild.RetryException(changed.getMessage());
                        }
                    }
                }
            }
            String result=ColumnCodec.hash(stamp.toString().getBytes(StandardCharsets.UTF_8));
            jobStamps.put(key,result);
            return result;
        }
        public boolean anySaved(CoarseBuild.Node key)throws IOException{
            check();int span=1<<key.level(),x=key.x()*span,z=key.z()*span;
            if(job.estimate)return true;
            for(int rz=z>>5;rz<=((z+span-1)>>5);rz++)for(int rx=x>>5;rx<=((x+span-1)>>5);rx++){
                int minLX=Math.max(x,rx*32)-rx*32,maxLX=Math.min(x+span,rx*32+32)-rx*32;
                int minLZ=Math.max(z,rz*32)-rz*32,maxLZ=Math.min(z+span,rz*32+32)-rz*32;
                if(anyKnownInMemory(level,rx,rz,minLX,maxLX,minLZ,maxLZ))return true;
                var region=new Region(level,rx,rz);
                if(sessionCreatedRegions.contains(region))continue;
                Path path=regions.resolve("r."+rx+"."+rz+".mca");
                synchronized(presence){
                    if(presence.any(path,minLX,maxLX,minLZ,maxLZ,epoch.get(),changes.getOrDefault(region,0L)))return true;
                }
            }
            return false;
        }
        public NativeColumn read(int x,int z)throws IOException{
            check();
            NativeColumn recent=generation.recentColumn(level,x,z);
            if(recent!=null)return recent;
            try{
                if(job.estimate&&!savedColumn(x,z))return estimated(x,z);
                var tag=chunks.read(new ChunkPos(x,z)).get(10,TimeUnit.SECONDS);check();
                if(tag.isEmpty()||!SavedColumnDecoder.currentSaved(tag.get(),x,z,net.minecraft.SharedConstants.getCurrentVersion().dataVersion().version(),true)){
                    int rx=x>>5,rz=z>>5;
                    if(anyKnownInMemory(level,rx,rz,x-rx*32,x-rx*32+1,z-rz*32,z-rz*32+1)){
                        NativeColumn live=generation.captureLoadedColumn(level,x,z);
                        if(live!=null)return live;
                    }
                    return job.estimate?estimated(x,z):null;
                }
                var value=SavedColumnDecoder.decode(tag.get(),minY,height,sky,true);
                if(value.x!=x||value.z!=z)throw new IOException("Saved column coordinate mismatch");return value;
            }catch(InterruptedException e){Thread.currentThread().interrupt();throw new InterruptedIOException();}
            catch(ExecutionException|TimeoutException e){throw new IOException("Saved column read failed",e);}
        }
        public CoarseColumn emptyColumn(CoarseBuild.Node key){
            return CoarseColumn.empty(key.level(),key.x(),key.z(),minY,height,sky);
        }
        @Override public boolean directLeaves(){return true;}
        @Override public void rememberDecoded(CoarseBuild.Node key,String stamp,CoarseColumn column){
            if(key.level()==0)jobLeaves.put(key,column);
            else inMemoryDecoded.put(new InMemoryKey(namespace(key),key.x(),key.z(),stamp),column);
        }
        public VersionedColumn cached(CoarseBuild.Node key,String stamp)throws IOException{
            check();
            if(key.level()==0)return null;
            var memKey=new InMemoryKey(namespace(key),key.x(),key.z(),stamp);
            var mem=inMemoryEncoded.get(memKey);
            if(mem!=null){hits++;return mem;}
            VersionedColumn stored;
            try{stored=cache.read(namespace(key),key.x(),key.z());if(stored==null)return null;
                var old=StampedColumn.decode(stored);if(!stamp.equals(old.stamp()))return null;
                var value=decoded.get(old.column().data());
                if(value.level()!=key.level()||value.x()!=key.x()||value.z()!=key.z()||value.worldMinY()!=minY||value.worldHeight()!=height||value.sky()!=sky)throw new IOException("Invalid cached coarse identity");
                inMemoryEncoded.put(memKey,old.column());
                inMemoryDecoded.put(memKey,value);
                hits++;return old.column();
            }catch(IOException|IllegalArgumentException corrupt){cache.discard(namespace(key),key.x(),key.z());return null;}
        }
        public CoarseColumn decoded(CoarseBuild.Node key,String stamp)throws IOException{
            if(key.level()==0){
                var leaf=jobLeaves.remove(key);
                if(leaf!=null)return leaf;
            }
            var memKey=new InMemoryKey(namespace(key),key.x(),key.z(),stamp);
            var mem=inMemoryDecoded.get(memKey);
            if(mem!=null){hits++;return mem;}
            var saved=cached(key,stamp);return saved==null?null:decoded.get(saved.data());
        }
        public boolean save(CoarseBuild.Node key,String stamp,VersionedColumn column)throws IOException{
            check();
            if(writing==null){writing=cache.beginWrite(namespace(key),key.x(),key.z(),new StampedColumn(stamp,column).encode());writeKey=key;}
            if(!key.equals(writeKey))throw new IOException("Concurrent coarse write in one job");
            if(!writing.step())return false;writing=null;writeKey=null;
            if(key.level()>0)inMemoryEncoded.put(new InMemoryKey(namespace(key),key.x(),key.z(),stamp),column);
            return true;
        }
        public long revision()throws IOException{return generation.revisionClock().next();}
        /** Hierarchy worker only: estimates requested for this job's columns. */
        private final Map<Long,CompletableFuture<NativeColumn>> estimates=new java.util.concurrent.ConcurrentHashMap<>();
        void cancelEstimates(){preparation.cancel();jobLeaves.clear();estimates.values().forEach(f->f.cancel(false));estimates.clear();}
        private boolean savedColumn(int x,int z)throws IOException{
            if(generation.recentColumn(level,x,z)!=null)return true;
            int rx=x>>5,rz=z>>5;
            if(anyKnownInMemory(level,rx,rz,x-rx*32,x-rx*32+1,z-rz*32,z-rz*32+1))return true;
            var region=new Region(level,rx,rz);
            if(sessionCreatedRegions.contains(region))return false;
            Path path=regions.resolve("r."+rx+"."+rz+".mca");
            synchronized(presence){
                return presence.any(path,x-rx*32,x-rx*32+1,z-rz*32,z-rz*32+1,epoch.get(),changes.getOrDefault(region,0L));
            }
        }
        private NativeColumn estimated(int x,int z)throws IOException{
            long column=ChunkPos.pack(x,z);
            var future=estimates.computeIfAbsent(column,k->generation.estimate(level,x,z,1,()->closed||job.cancelled));
            if(!future.isDone())throw new CoarseBuild.NotReadyException(future);
            try{var result=future.join();estimates.remove(column);return result;}
            catch(CompletionException|CancellationException failed){estimates.remove(column);throw new IOException("Fast terrain estimate failed",failed);}
        }
    }
    public Map<String,Object> status(){var result=new LinkedHashMap<String,Object>(Map.of("pending",jobs.size(),"completed",completed,"failed",failed,"missing",missing,
        "cancelled",cancelled,"nativeReads",reads,"reductions",reductions,"cacheHits",hits,"cacheBytes",cache==null?0:cache.stats().get("nativeCacheBytes"),"lastError",lastError));result.put("retries",retries);result.put("passiveDeferred",passiveDeferred);result.put("preflightForcedSaves",preflightForcedSaves);result.put("fingerprintedColumns",content.payloadReads());result.put("fingerprintedRegions",content.size());return result;}
    private void requireOwner(){if(!server.isSameThread())throw new IllegalStateException("Coarse owner is the server thread");}
    @Override public void close(){requireOwner();closed=true;jobs.values().forEach(j->{j.cancelled=true;j.source.cancelEstimates();});jobs.clear();requests.cancelAll();worker.shutdownNow();completions.clear();}
}
