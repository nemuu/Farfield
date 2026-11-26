package dev.farfield.server.client;

import dev.farfield.api.remote.*;
import dev.farfield.client.facts.FactsAssembler;
import dev.farfield.lod.hierarchy.LodNodeKey;
import dev.farfield.server.FarFieldServer;
import dev.farfield.server.protocol.*;
import dev.farfield.server.storage.ColumnFiles;
import dev.farfield.server.storage.ColumnIoExecutor;
import dev.farfield.server.storage.ColumnWriteback;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.world.level.ChunkPos;
import net.neoforged.neoforge.client.network.ClientPacketDistributor;

/** Main-thread session/transport owner plus one bounded worker for native files, decompression and facts. */
public final class ClientReceiver {
    private static final dev.farfield.diagnostics.PerformanceMetrics.Stage CALLBACK_STAGE=callbackStage();
    private static dev.farfield.diagnostics.PerformanceMetrics.Stage callbackStage(){
        try{return dev.farfield.diagnostics.PerformanceMetrics.Stage.valueOf("REMOTE_CALLBACK_WAIT");}
        catch(IllegalArgumentException olderCore){return null;}
    }
    private static final java.lang.reflect.Method CACHED_COLUMN_STATE=cachedColumnStateMethod();
    private static final java.lang.reflect.Method MISSING_SECTIONS=optionalMethod("missingColumnSections",RemoteSession.class,int.class,int.class);
    private static final java.lang.reflect.Method DETAIL_MISSING_SECTIONS=optionalMethod("missingDetailColumnSections",RemoteSession.class,int.class,int.class);
    private static final java.lang.reflect.Method OFFER_MISSING=optionalMethod("offerMissing",RemoteSession.class,RemoteFactsBatch.class);
    private static final java.lang.reflect.Method DETAIL_SECTIONS=optionalMethod("detailSourceSections",RemoteSession.class);
    private static final java.lang.reflect.Method OUTSTANDING=optionalMethod("outstandingWork",RemoteSession.class);
    /** Unfinished work for on-screen sections (newer FarField); preferred over the global outstanding work. */
    private static final java.lang.reflect.Method VIEW_WORK=optionalMethod("viewWork",RemoteSession.class);
    /**
     * Unfinished LOD work at or below this counts as finished (farfield.server.viewReadyWork). With the on-screen gauge
     * (viewWork) the default is 256: after the view is complete about 30-170 on-screen views keep cycling through the live
     * debounce (near-player terrain keeps changing), while the backlog just before is several thousand.
     */
    private static final long READY_WORK=Math.max(0,Long.getLong("farfield.server.viewReadyWork",VIEW_WORK!=null?256L:64L));
    private static final int READY_QUEUED=8;
    /**
     * farfield.server.viewReadySeconds (default 10): how long intake and LOD work must stay idle before the client reports
     * the view finished. At 2 s the report came while a few on-screen builds were still settling, and once the gate
     * opened they waited behind the rest of the window for about a minute.
     */
    private static final int READY_TICKS=Math.clamp(Integer.getInteger("farfield.server.viewReadySeconds",10),1,120)*20;
    private static final boolean VIEW_GATE_OVERLAP=dev.farfield.server.FastDefaults.enabled("farfield.server.viewGateOverlap");
    private static final int OVERLAP_READY_TICKS=Math.clamp(Integer.getInteger("farfield.server.viewReadyOverlapTicks",10),1,200);
    private static final boolean LOCAL_FAST_STREAM=dev.farfield.server.FastDefaults.enabled("farfield.server.localFastStream");
    private static final boolean VIEW_READY_TRACE=Boolean.getBoolean("farfield.server.viewReadyTrace");
    private static final java.lang.reflect.Method OFFER_CORES=optionalMethod("offerCores",RemoteSession.class,int.class,int.class,List.class);
    private static final java.lang.reflect.Method CORE_INTAKE_READY=optionalMethod("coreIntakeReady",RemoteSession.class);
    /**
     * Received columns enter the client's native intake as section cores (farfield.server.coreIntake, default on when the
     * core API exists). Assembling halo fact pages cost ~1.8 ms per section on three threads plus a serial commit, and a
     * column waited for all eight neighbours; cores need no halo and cost tens of microseconds per section.
     */
    static final boolean CORE_INTAKE=OFFER_CORES!=null&&!"false".equalsIgnoreCase(System.getProperty("farfield.server.coreIntake"));
    private static final int CORE_IN_FLIGHT=Math.max(1,Integer.getInteger("farfield.server.coreInFlight",32)),
            CORE_PER_TICK=Math.max(1,Integer.getInteger("farfield.server.corePerTick",24)),
            LOCAL_CORE_IN_FLIGHT=Math.max(CORE_IN_FLIGHT,Integer.getInteger("farfield.server.localCoreInFlight",1024)),
            LOCAL_CORE_PER_TICK=Math.max(CORE_PER_TICK,Integer.getInteger("farfield.server.localCorePerTick",1024)),
            LOCAL_COMPLETIONS_PER_DRAIN=Math.max(32,Integer.getInteger("farfield.server.localCompletionsPerDrain",1024));
    private static java.lang.reflect.Method optionalMethod(String name,Class<?>... parameters){
        try{return FarFieldRemoteAccess.class.getMethod(name,parameters);}catch(NoSuchMethodException olderApi){return null;}
    }
    private static final java.lang.reflect.Method COLUMN_EPOCH=columnEpochMethod();
    private static java.lang.reflect.Method columnEpochMethod(){
        try{return FarFieldRemoteAccess.class.getMethod("columnEpoch",RemoteSession.class,int.class,int.class);}
        catch(NoSuchMethodException olderApi){return null;}
    }
    private static long columnEpoch(State s,long key){
        if(COLUMN_EPOCH==null)return 0;
        try{return (Long)COLUMN_EPOCH.invoke(null,s.token,ChunkPos.getX(key),ChunkPos.getZ(key));}
        catch(ReflectiveOperationException error){throw new IllegalStateException("Remote column guard API failed",error);}
    }
    private static boolean currentEpoch(State s,long key,long epoch){return COLUMN_EPOCH==null||epoch>0&&epoch==columnEpoch(s,key);}
    private static java.lang.reflect.Method cachedColumnStateMethod(){
        try{return FarFieldRemoteAccess.class.getMethod("cachedColumnState",RemoteSession.class,int.class,int.class);}
        catch(NoSuchMethodException olderApi){return null;}
    }
    private final ColumnWriteback cacheWrites=new ColumnWriteback(error->FarFieldServer.LOGGER.warn("Remote cache maintenance failed",error));
    private final ThreadPoolExecutor worker=new ColumnIoExecutor("FarField-remote-decode",dev.farfield.server.FastDefaults.supply()?160:8,cacheWrites,()->false);
    /**
     * Fast supply: section assembly (fact pages, content hashes) runs on these threads, while the one I/O worker keeps
     * cache reads, decoding and writes. A work's slices still run one at a time; its sources are confined to them.
     */
    private final ThreadPoolExecutor assembler=AssemblyBudget.THREADS==0?null:new ThreadPoolExecutor(AssemblyBudget.THREADS,AssemblyBudget.THREADS,
            30,java.util.concurrent.TimeUnit.SECONDS,new java.util.concurrent.LinkedBlockingQueue<>(),r->{var t=new Thread(r,"FarField-remote-assembly");t.setDaemon(true);
                // Same priority as the bake workers: at normal priority three of them doubled the frames over 33 ms.
                t.setPriority(Boolean.getBoolean("farfield.lowWorkerPriority")?Thread.MIN_PRIORITY:Thread.NORM_PRIORITY-1);return t;});
    private final TransferBudget.Pool receivePool=new TransferBudget.Pool(TransferBudget.PLAYER_BYTES);
    private final ConcurrentLinkedQueue<Runnable> completions=new ConcurrentLinkedQueue<>();
    private State state;
    private ClientLevel helloLevel;
    private int requestedRadius=-1;
    private int assemblyAllowance;
    private long tick,lastHello,nativeColumns,cacheHits,committedSections,localDeferrals,cacheRepairs,errors;
    private volatile long verifiedOnly;
    /**
     * farfield.server.heldReceivedMiB (default 64, 0 disables): received columns stay in the read
     * cache, up to this budget, until intake reads them (~30 s later), instead of being read back from the client cache
     * file. With the verify-only receipt: transfer threads 0.90 -> 0.66 cores, view complete ~135 -> ~120 s.
     */
    private static final long HELD_BYTES=Math.max(0,Long.getLong("farfield.server.heldReceivedMiB",64L))*1024*1024;
    private static final boolean HELD_RECEIVED=HELD_BYTES>0;
    private static final long HELD_TTL_NANOS=180_000_000_000L;
    public static volatile String diagnostics="inactive";

    public void tick(){
        tick++;if(state!=null){state.budget.beginTick();assemblyAllowance=state.budget.remaining();}var mc=Minecraft.getInstance();
        // Disconnect/dimension change must invalidate queued worker callbacks before acknowledgements run.
        if(state!=null&&(state.level!=mc.level||state.connection!=mc.getConnection()))close();
        drainCompletions();
        if(mc.level==null||mc.player==null||mc.getConnection()==null){helloLevel=null;requestedRadius=-1;return;}
        var config=dev.farfield.client.FarFieldClient.currentConfig();
        int desired=dev.farfield.server.StreamRadius.request(config.enabled()||config.captureEnabled(),config.effectiveDistanceChunks(mc.options.getEffectiveRenderDistance()));
        if(requestedRadius!=desired&&state!=null)close();
        boolean replay=state!=null&&state.coarse!=null&&state.coarse.needsReplay()&&tick-lastHello>=120;
        if((helloLevel!=mc.level||requestedRadius!=desired||state==null&&desired>0&&tick-lastHello>200||replay)&&mc.getConnection().hasChannel(Packets.Hello.TYPE)){
            helloLevel=mc.level;requestedRadius=desired;lastHello=tick;
            ClientPacketDistributor.sendToServer(mc.getConnection().hasChannel(Packets.HelloV2.TYPE)&&mc.getConnection().hasChannel(Packets.WorldV2.TYPE)
                    ?new Packets.HelloV2(desired):new Packets.Hello(desired));
        }
        if(desired==0)return;
        var s=state;if(s==null||s.files==null)return;
        hints(s);
        demand(s);
        viewReady(s);
        restoreCached(s);
        detailRecovery(s);
        advance(mc,s);
        if(s.coarse!=null)s.coarse.frame();
        if(tick%100==0){diagnostics="nativeColumns="+nativeColumns+", cacheHits="+cacheHits+", committedSections="+committedSections+", pending="+(s.pending.size()+s.frontier.size()+s.refresh.size()+s.edits.size())+", frontier="+s.frontier.size()+", continuations="+s.resumes.size()+", localDeferrals="+localDeferrals+", cacheRepairs="+cacheRepairs+", errors="+errors+", wireInFlight="+receivePool.used()+", wirePeak="+receivePool.peak();
            diagnostics+=", "+s.budget.status()+", eligibleEdits="+s.editReadiness.lastReady();
            if(s.reads!=null)diagnostics+=", snapshotHits="+s.reads.hits()+", snapshotMisses="+s.reads.misses()+", snapshotBytes="+s.reads.bytes()+", heldReceived="+s.reads.remembered()+", verifiedOnly="+verifiedOnly;
            diagnostics+=", refreshMerged="+s.refreshWindow.merged()+", unchangedHalos="+s.unchangedHalos+", resumedUnchangedHalos="+s.resumedUnchangedHalos+", fusedPrepareBatches="+s.fusedPrepareBatches;
            diagnostics+=", sharedPageHits="+s.pages.hits()+", sharedPageMisses="+s.pages.misses()+", sharedPageBytes="+s.pages.bytes();
            diagnostics+=", recoveryColumns="+s.recoveryColumns+", recoverySections="+s.recoverySectionsDone;
            diagnostics+=", detailDemandColumns="+s.detailSections.size();
            if(CORE_INTAKE)diagnostics+=", coreInFlight="+s.coreInFlight.size()+", coreColumns="+s.coreColumns+", coreRetries="+s.coreRetries;
            if(s.coarse!=null)diagnostics+=", "+s.coarse.status();
            if(Boolean.getBoolean("farfield.server.diagnostics"))FarFieldServer.LOGGER.info("FarField remote: {}",diagnostics);}
        if(TRACE&&tick%1200==0)logReceiveTrace();
    }
    /**
     * Every 10 ticks: once intake has nothing queued or in flight and the LOD side is nearly idle for READY_TICKS, tell the
     * server how many columns this client has accepted and finished, so a view gate can open (Packets.ViewReady).
     */
    private void viewReady(State s){
        var gauge=VIEW_WORK!=null?VIEW_WORK:OUTSTANDING;
        if((!VIEW_GATE_OVERLAP&&gauge==null)||tick%10!=0||!s.connection.hasChannel(Packets.ViewReady.TYPE))return;
        long work=0;
        if(!VIEW_GATE_OVERLAP){
            try{work=(Long)gauge.invoke(null,s.token);}catch(ReflectiveOperationException|ClassCastException failure){return;}
        }
        // Queued keys count only for columns accepted in this session: the rest (beyond a view gate's edge) wait for data.
        // The frontier lane keeps columns it cannot start yet (their halo is missing); it only counts while it moves.
        int queued=receivedQueued(s,s.pending)+receivedQueued(s,s.refresh)+receivedQueued(s,s.edits);
        boolean frontierStill=s.frontier.size()==s.lastFrontier;s.lastFrontier=s.frontier.size();
        long accepted=s.received+s.validatedCache;
        boolean localReady=s.localColumns.isEmpty()||!hasUnloadedLocalColumns(s);
        boolean idle=viewReadyIdle(VIEW_GATE_OVERLAP,work,READY_WORK,queued,frontierStill,s.incoming.isEmpty(),s.resumes.isEmpty(),
                s.coreInFlight.isEmpty(),localReady,accepted>0||s.hintsDone);
        if(VIEW_READY_TRACE&&tick%200==0)FarFieldServer.LOGGER.info("FarField view readiness work={} queuedReceived={} pending={} frontier={} refresh={} edits={} incoming={} resumes={} coreInFlight={} localReady={} accepted={} sent={}",
                work,queued,s.pending.size(),s.frontier.size(),s.refresh.size(),s.edits.size(),s.incoming.size(),s.resumes.size(),s.coreInFlight.size(),localReady,accepted,s.readySent);
        if(!idle){s.idleSince=-1;return;}
        if(s.idleSince<0)s.idleSince=tick;
        int settleTicks=VIEW_GATE_OVERLAP?OVERLAP_READY_TICKS:READY_TICKS;
        if(tick-s.idleSince<settleTicks||accepted==s.readySent&&tick-s.readyTick<100)return;
        s.readySent=accepted;s.readyTick=tick;
        ClientPacketDistributor.sendToServer(new Packets.ViewReady(s.world.nonce(),accepted));
    }
    private static boolean hasUnloadedLocalColumns(State s){
        var source=s.level.getChunkSource();
        for(long key:s.localColumns.keySet())if(!outsideCenter(s,key)&&!source.hasChunk(ChunkPos.getX(key),ChunkPos.getZ(key)))return true;
        return false;
    }
    static boolean viewReadyIdle(boolean overlap,long work,long readyWork,int queued,boolean frontierStill,boolean incomingEmpty,
                                 boolean resumesEmpty,boolean coreInFlightEmpty,boolean localColumnsEmpty,boolean readyProgress){
        if(queued>READY_QUEUED||!frontierStill||!incomingEmpty||!resumesEmpty||!coreInFlightEmpty)return false;
        if(overlap)return readyProgress&&localColumnsEmpty;
        return work>=0&&work<=readyWork;
    }
    private static int receivedQueued(State s,Set<Long> keys){
        int count=0;var source=s.level.getChunkSource();
        for(long key:keys)if(s.acceptedKeys.contains(key)&&!source.hasChunk(ChunkPos.getX(key),ChunkPos.getZ(key)))count++;
        return count;
    }
    private void demand(State s){
        if(tick-s.lastDemandTick<5||!s.connection.hasChannel(Packets.ViewDemand.TYPE))return;
        var renderer=dev.farfield.client.FarFieldClient.debugRenderer();var view=renderer==null?null:renderer.residencyView();
        var mc=Minecraft.getInstance();if(view==null||mc.player==null)return;var config=dev.farfield.client.FarFieldClient.currentConfig();
        float yaw=Math.round(net.minecraft.util.Mth.wrapDegrees(mc.player.getYRot()));
        var demand=new dev.farfield.server.SourceDemand(config.effectiveVisibleDistanceChunks(mc.options.getEffectiveRenderDistance()),
                Math.clamp(Math.round(view.focalPixels()/16)*16,16,32768),Math.clamp(Math.round(view.aspect()*64)/64f,.25f,8),Math.clamp(view.viewportHeight(),1,16384),config.lodPixels(),yaw,config.seedPreview());
        s.lastDemandTick=tick;if(demand.equals(s.lastDemand))return;s.lastDemand=demand;
        ClientPacketDistributor.sendToServer(new Packets.ViewDemand(s.world.nonce(),demand));
    }
    private static int cachedColumnState(State s,int x,int z){
        if(CACHED_COLUMN_STATE==null)return 1;
        try{return (Integer)CACHED_COLUMN_STATE.invoke(null,s.token,x,z);}
        catch(ReflectiveOperationException error){throw new IllegalStateException("Cached column recovery API failed",error);}
    }
    private void hints(State s){
        if(!s.connection.hasChannel(Packets.CacheHints.TYPE)||s.hintsBusy)return;
        var player=Minecraft.getInstance().player;if(player==null)return;int x=player.chunkPosition().x(),z=player.chunkPosition().z();
        if(!s.hintsStarted||Math.max(Math.abs((long)x-s.hintsX),Math.abs((long)z-s.hintsZ))>=8){s.hintsStarted=true;s.hintsX=x;s.hintsZ=z;s.hintsOffset=0;s.hintsDone=false;}
        if(s.hintsDone)return;
        int hx=s.hintsX,hz=s.hintsZ,offset=s.hintsOffset;
        boolean localHints=LocalColumnBridge.isLocalSession(s.world.nonce())&&CACHED_COLUMN_STATE!=null;
        if(localHints&&offset==0&&cachedColumnState(s,hx,hz)==-1)return;
        s.hintsBusy=true;
        submit(s,()->{var page=s.files.hints(s.world.dimension(),hx,hz,Math.min(128,s.world.radius())+1,offset);complete(s,()->{
            s.hintsBusy=false;s.hintsOffset=page.next();s.hintsDone=page.done();
            // Raw cache presence is not proof that facts were ever committed. Check
            // only this bounded window, without trusting it over existing local facts.
            if(CACHED_COLUMN_STATE!=null){
                for(long key:page.columns())if(!outside(s,key)){s.cachedRestore.add(key);s.cachedNative.add(key);}
                if(page.done()){
                    var ordered=new ArrayList<>(s.cachedRestore);
                    ordered.sort(Comparator.comparingLong(key->{long dx=(long)ChunkPos.getX(key)-hx,dz=(long)ChunkPos.getZ(key)-hz;return dx*dx+dz*dz;}));
                    s.cachedRestore.clear();s.cachedRestore.addAll(ordered);
                }
            }
            if(page.done()&&localHints&&!s.localHintsDone){
                s.localHintsDone=true;
                int r=Math.min(64,s.world.radius())+1;
                var extra=new ArrayList<Long>();
                for(int cz=hz-r;cz<=hz+r;cz++)for(int cx=hx-r;cx<=hx+r;cx++){
                    long key=ChunkPos.pack(cx,cz);
                    if(!s.cachedNative.contains(key)&&cachedColumnState(s,cx,cz)==0){s.cachedNative.add(key);extra.add(key);}
                }
                if(!extra.isEmpty()){
                    if(page.columns().length>0||offset==0)
                        ClientPacketDistributor.sendToServer(new Packets.CacheHints(s.world.nonce(),hx,hz,offset==0,false,page.columns()));
                    for(int i=0;i<extra.size();i+=256){
                        int end=Math.min(extra.size(),i+256);
                        long[] slice=new long[end-i];for(int k=i;k<end;k++)slice[k-i]=extra.get(k);
                        ClientPacketDistributor.sendToServer(new Packets.CacheHints(s.world.nonce(),hx,hz,offset==0&&page.columns().length==0&&i==0,end==extra.size(),slice));
                    }
                    return;
                }
            }
            ClientPacketDistributor.sendToServer(new Packets.CacheHints(s.world.nonce(),hx,hz,offset==0,page.done(),page.columns()));
        });},()->s.hintsBusy=false);
    }
    private void restoreCached(State s){
        if(!s.hintsDone)return; // Sort the complete bounded window before admitting distant rows.
        int inspected=0;
        for(var it=s.cachedRestore.iterator();it.hasNext()&&inspected++<64;){
            long key=it.next();if(outsideCenter(s,key)){it.remove();continue;}
            if(MISSING_SECTIONS!=null&&OFFER_MISSING!=null){
                int[] missing;
                try{missing=(int[])MISSING_SECTIONS.invoke(null,s.token,ChunkPos.getX(key),ChunkPos.getZ(key));}
                catch(ReflectiveOperationException error){throw new IllegalStateException("Partial column recovery API failed",error);}
                if(missing==null)break;
                it.remove();
                if(missing.length>0&&!s.edits.contains(key)&&!processing(s,key)){
                    s.recoverySections.put(key,missing);s.refresh.remove(key);s.refreshWindow.remove(key);
                    if(missing.length==s.world.height()/16){s.pending.remove(key);s.frontier.add(key);}
                    else if(!s.frontier.contains(key))s.pending.add(key);
                }
                continue;
            }
            int status;
            try{status=(Integer)CACHED_COLUMN_STATE.invoke(null,s.token,ChunkPos.getX(key),ChunkPos.getZ(key));}
            catch(ReflectiveOperationException error){throw new IllegalStateException("Cached column recovery API failed",error);}
            if(status<0)break; // Facts index is still opening; preserve candidates for the next tick.
            it.remove();
            if(status==1&&!s.edits.contains(key)){
                // Missing facts are first coverage even when the raw payload is already cached.
                s.pending.remove(key);s.refresh.remove(key);s.frontier.add(key);
                s.refreshWindow.remove(key);
            }
        }
    }
    @SuppressWarnings("unchecked") private void detailRecovery(State s){
        if(DETAIL_SECTIONS==null||MISSING_SECTIONS==null||OFFER_MISSING==null||tick-s.lastDetailTick<10)return;
        s.lastDetailTick=tick;s.detailSections.clear();
        try{
            var demand=(List<LodNodeKey>)DETAIL_SECTIONS.invoke(null,s.token);
            for(var section:demand){
                long key=ChunkPos.pack(section.x(),section.z());if(outsideCenter(s,key))continue;
                s.detailSections.computeIfAbsent(key,k->new LinkedHashSet<>()).add(section.y());
            }
            if(s.connection.hasChannel(Packets.DetailSources.TYPE)){
                s.sourceRepairs.discover(new ArrayList<>(s.detailSections.keySet()),1024,
                        key->!outside(s,key),s.cachedNative::contains);
                var missing=s.sourceRepairs.requests(tick,64,key->!outside(s,key));
                if(!missing.isEmpty()){s.detailRequestsSent+=missing.size();ClientPacketDistributor.sendToServer(new Packets.DetailSources(s.world.nonce(),missing.stream().mapToLong(Long::longValue).toArray()));}
            }
            for(var entry:s.detailSections.entrySet()){
                long key=entry.getKey();if(processing(s,key)||s.frontier.contains(key)||s.pending.contains(key)||s.edits.contains(key)||s.refresh.contains(key))continue;
                int x=ChunkPos.getX(key),z=ChunkPos.getZ(key);boolean ready=true;
                for(int dz=-1;dz<=1&&ready;dz++)for(int dx=-1;dx<=1;dx++)if(!s.cachedNative.contains(ChunkPos.pack(x+dx,z+dz))){ready=false;break;}
                if(!ready)continue;
                var method=DETAIL_MISSING_SECTIONS==null?MISSING_SECTIONS:DETAIL_MISSING_SECTIONS;
                int[] missing=(int[])method.invoke(null,s.token,x,z);
                if(missing!=null&&missing.length>0){s.recoverySections.put(key,missing);s.pending.add(key);}
            }
        }catch(ReflectiveOperationException error){throw new IllegalStateException("Detail recovery API failed",error);}
    }
    /** Finish ready I/O on the client owner without waiting for another 50 ms tick. */
    public void frame(){
        var mc=Minecraft.getInstance();
        if(state!=null&&(state.level!=mc.level||state.connection!=mc.getConnection()))close();
        var config=dev.farfield.client.FarFieldClient.currentConfig();
        int desired=dev.farfield.server.StreamRadius.request(config.enabled()||config.captureEnabled(),config.effectiveDistanceChunks(mc.options.getEffectiveRenderDistance()));
        if(state!=null&&requestedRadius!=desired)close();
        boolean completed=drainCompletions();
        var s=state;
        if(completed&&s!=null&&s.files!=null&&desired>0&&mc.player!=null)advance(mc,s);
        if(s!=null&&s.coarse!=null)s.coarse.frame();
    }
    private boolean drainCompletions(){
        boolean completed=false;
        var current=state;
        int limit=LOCAL_FAST_STREAM&&current!=null&&LocalColumnBridge.isLocalSession(current.world.nonce())?LOCAL_COMPLETIONS_PER_DRAIN:32;
        // One bounded worker and two facts commits normally publish at most a few callbacks.
        // Bound stale-session cleanup too, so reconnect storms cannot monopolize a frame.
        for(int i=0;i<limit;i++){var next=completions.poll();if(next==null)break;next.run();completed=true;}
        return completed;
    }
    private void advance(Minecraft mc,State s){
        int px=mc.player.chunkPosition().x(),pz=mc.player.chunkPosition().z();
        if(s.x!=px||s.z!=pz){
            s.editReadiness.invalidate();
            s.x=px;s.z=pz;s.pending.removeIf(k->outsideCenter(s,k));s.frontier.removeIf(k->outsideCenter(s,k));s.refresh.removeIf(k->outsideCenter(s,k));s.edits.removeIf(k->outsideCenter(s,k));
            s.applied.keySet().removeIf(k->outside(s,k));s.retry.keySet().removeIf(k->outside(s,k));s.priorities.keySet().removeIf(k->outside(s,k));
            s.reuse.removeIf(k->outside(s,k));
            s.resumes.keySet().removeIf(k->outside(s,k));
            s.recoverySections.keySet().removeIf(k->outside(s,k));
            s.cachedNative.removeIf(k->outside(s,k));s.acceptedKeys.removeIf(k->outside(s,k));s.detailSections.keySet().removeIf(k->outside(s,k));
            s.pruneLocalColumns(k->outside(s,k));
            s.sourceRepairs.removeIf(k->outside(s,k));
            s.cachedRestore.removeIf(k->outside(s,k));
            s.refreshWindow.removeIf(k->outside(s,k));
            for(var in:List.copyOf(s.incoming.values()))if(outside(s,ChunkPos.pack(in.offer.x(),in.offer.z())))reject(s,in);
        }
        if(CORE_INTAKE){admitCores(mc,s);return;}
        for(var track:s.tracks)if(track.work!=null){var work=track.work;for(var batch:work.window.batches()){
            if(track.offers>=AssemblyWindow.CAPACITY)break;
            if(!batch.offered&&!batch.done&&tick>=batch.retryAt)commit(s,track,work,batch);
            if(track.work!=work)break;
        }}
        // Each idle track admits one column; the first that finds nothing to start ends the pass.
        for(var track:s.tracks)if(!track.assembling&&track.work==null&&track.ready==null&&!admit(mc,s,track))break;
        for(var track:s.tracks)if(track.work!=null&&!track.assembling&&track.work.window.room()&&track.work.window.prepared()<track.work.order.length&&assemblyAllowance>0
                &&!(track.work.preview&&!track.work.urgent&&track.work.cursor<4&&track.work.window.prepared()>=4))assemble(s,track);
    }
    /** Owner thread: start the best admissible column on an idle track; false when nothing can start now. */
    private boolean admit(Minecraft mc,State s,Track track){
        {
            // Three actual edit admissions, then one initial/continued column. Lighting stays behind terrain.
            var queues=new ArrayList<LinkedHashSet<Long>>(4);if(s.urgentAdmissions<3)queues.add(s.edits);
            for(var lane:ColumnAdmission.order(s.ordinaryAdmissions))queues.add(switch(lane){
                case FRONTIER -> s.frontier;case CONTINUATION -> s.pending;case LIGHTING -> s.refresh;
            });
            if(s.urgentAdmissions>=3)queues.add(s.edits);
            var projection=s.lastDemand==null?null:s.lastDemand.project(1);
            for(var queue:queues)for(long key:ColumnAdmission.candidates(queue,s.laneAdmissions.getOrDefault(queue,0L),k->{
                long dx=(long)ChunkPos.getX(k)-s.x,dz=(long)ChunkPos.getZ(k)-s.z;double distance=Math.hypot(dx,dz);
                if(projection==null||queue==s.edits||Boolean.getBoolean("farfield.disableColumnPriority"))return 0;
                double detail=projection.columnFactor(ChunkPos.getX(k),ChunkPos.getZ(k),s.x,s.z,distance);
                var resume=s.resumes.get(k);double completion=resume==null?1:Math.max(.25,(double)(resume.order.length-resume.cursor)/resume.order.length);
                return (1+distance)*completion/detail;
            },s.detailSections.keySet())){
                if(outside(s,key)){queue.remove(key);continue;}
                if(processing(s,key)){ColumnAdmission.rotate(queue,key);continue;}
                if(s.retry.getOrDefault(key,0L)>tick){ColumnAdmission.rotate(queue,key);continue;}
                if(queue==s.refresh&&!s.refreshWindow.ready(key,tick)){ColumnAdmission.rotate(queue,key);continue;}
                int x=ChunkPos.getX(key),z=ChunkPos.getZ(key);
                if(mc.level.getChunkSource().hasChunk(x,z)){s.retry.put(key,tick+100);ColumnAdmission.rotate(queue,key);continue;}
                long epoch=columnEpoch(s,key);
                if(COLUMN_EPOCH!=null&&epoch==0){s.retry.put(key,tick+5);ColumnAdmission.rotate(queue,key);continue;}
                queue.remove(key);s.laneAdmissions.merge(queue,1L,Long::sum);boolean urgent=queue==s.edits;
                s.refreshWindow.remove(key);
                if(urgent)s.editReadiness.invalidate();
                if(urgent)s.urgentAdmissions++;else {s.urgentAdmissions=0;s.ordinaryAdmissions++;}
                Set<Integer> editsPriority=s.priorities.getOrDefault(key,Set.of());
                var combined=new HashSet<>(editsPriority);combined.addAll(s.detailSections.getOrDefault(key,Set.of()));
                Set<Integer> priority=Set.copyOf(combined);
                long applied=s.applied.getOrDefault(key,0L);
                var appliedProof=s.reuse.completed(key);
                track.assembling=true;track.processingKey=key;
                boolean frontier=queue==s.frontier;
                var resume=s.resumes.get(key);var ticket=prepareTicket(s,resume==null&&!urgent?4:AssemblyBudget.BATCH_SECTIONS);
                int[] recovery=s.recoverySections.get(key);
                Runnable failed=()->{
                    finishTicket(s,ticket,null);track.assembling=false;track.processingKey=null;s.retry.put(key,tick+200);
                    (urgent?s.edits:frontier?s.frontier:s.pending).add(key);
                };
                Runnable discarded=()->{if(ticket!=null)ticket.lease.close();};
                submit(s,()->{
                    // With an assembly pool the I/O worker only reads and decodes; the first slice moves to the pool.
                    var prepared=prepare(s,key,urgent,priority,applied,appliedProof,epoch,resume,assembler==null?ticket:null,recovery);
                    if(assembler!=null&&ticket!=null&&prepared.work()!=null)submitCpu(s,()->{
                        var first=assembleRange(s,prepared.work(),prepared.work().cursor,ticket.reserved(),ticket.lease());
                        var assembled=new Prepared(prepared.work(),prepared.proof(),prepared.unchanged(),prepared.repaired(),prepared.resumed(),first,prepared.missing());
                        complete(s,()->acceptPrepared(s,track,key,editsPriority,applied,appliedProof,epoch,assembled,ticket),discarded);
                    },failed,discarded);
                    else complete(s,()->acceptPrepared(s,track,key,editsPriority,applied,appliedProof,epoch,prepared,ticket),discarded);
                },failed,discarded);return true;
            }
        }
        return false;
    }
    public void world(Packets.World world){
        world(world,1,false);
    }
    public void world(Packets.WorldV2 world){world(world.world(),world.slots(),true);}
    private void world(Packets.World world,int slots,boolean v2){
        var config=dev.farfield.client.FarFieldClient.currentConfig();if(!config.enabled()&&!config.captureEnabled())return;
        var mc=Minecraft.getInstance();if(mc.level==null||!world.dimension().equals(mc.level.dimension().identifier().toString()))return;
        if(world.radius()<2||world.radius()>2048||world.sky()!=mc.level.dimensionType().hasSkyLight())return;
        try{
            var identity=new RemoteWorldIdentity(world.server(),world.world(),world.epoch(),world.dimension(),world.zoomSeed(),world.minY(),world.height());
            if(state!=null&&state.world.nonce().equals(world.nonce()))return;
            close();var token=FarFieldRemoteAccess.open(identity);
            boolean localSession=mc.hasSingleplayerServer()||LocalColumnBridge.isLocalSession(world.nonce());
            int effectiveSlots=v2?dev.farfield.server.ServerStreams.effectiveNativeSlots(
                    localSession,true,LOCAL_FAST_STREAM,LocalColumnBridge.ENABLED):slots;
            var s=new State(mc.level,world,token,effectiveSlots,v2,receivePool);state=s;assemblyAllowance=s.budget.remaining();
            var cache=mc.gameDirectory.toPath().resolve("farfield-server-cache").resolve(ColumnCodec.hash((identity.sourceKey()+":"+world.dimension()+":"+world.zoomSeed()+":"+world.minY()+":"+world.height()).getBytes(StandardCharsets.UTF_8)));
            if(world.radius()>64)s.coarse=new CoarseReceiver(world,token,cache,
                    dev.farfield.server.FastDefaults.supply()?new TransferBudget(new TransferBudget.Pool(TransferBudget.PLAYER_BYTES),32,TransferBudget.PLAYER_BYTES):s.window);
            submit(s,()->{var files=new ColumnFiles(cache,256L*1024*1024);cacheWrites.watch(files);complete(s,()->{
                s.files=files;s.reads=HELD_RECEIVED?new ColumnReadCache(files,HELD_BYTES,32768):new ColumnReadCache(files,8L*1024*1024,512);FarFieldServer.LOGGER.info("FarField remote world ready {}",world.dimension());
                var waiting=List.copyOf(s.earlyOffers);s.earlyOffers.clear();for(var offer:waiting)receiveOffer(s,offer);
            });},()->close());
        }catch(RuntimeException error){errors++;FarFieldServer.LOGGER.warn("Cannot open remote world",error);}
    }
    public void offer(Packets.Offer offer){
        var s=state;if(s==null||!s.world.nonce().equals(offer.nonce()))return;
        // Metadata arrives in channel order. Completions and fragments use independent IDs.
        if(offer.transfer()<=s.newestOffer)return;
        s.newestOffer=offer.transfer();
        if(s.slots==1){for(var in:List.copyOf(s.incoming.values()))reject(s,in);s.earlyOffers.clear();}
        receiveOffer(s,offer);
    }
    public void retire(Packets.Retire retire){
        var s=state;if(s==null||!s.world.nonce().equals(retire.nonce()))return;
        if(retire.coarse()){if(s.coarse!=null)s.coarse.retire(retire.transfer());return;}
        s.earlyOffers.removeIf(o->o.transfer()==retire.transfer());
        var in=s.incoming.get(retire.transfer());if(in!=null)reject(s,in);
    }
    public void previewOffer(Packets.PreviewOffer offer){var s=state;if(s!=null&&s.coarse!=null)s.coarse.offer(offer.offer(),true);}
    public void previewInfo(Packets.PreviewInfo info){var s=state;if(s==null||!s.world.nonce().equals(info.nonce()))return;
        dev.farfield.client.monitor.SeedPreviewStatus.publish(switch(info.state()){
            case 0 -> dev.farfield.client.monitor.SeedPreviewStatus.State.READY;
            case 1 -> dev.farfield.client.monitor.SeedPreviewStatus.State.SERVER_DISABLED;
            case 2 -> dev.farfield.client.monitor.SeedPreviewStatus.State.UNSUPPORTED;
            default -> dev.farfield.client.monitor.SeedPreviewStatus.State.RADIUS_TOO_SMALL;
        });
    }
    public void coarseOffer(Packets.CoarseOffer offer){var s=state;if(s!=null&&s.coarse!=null)s.coarse.offer(offer);}
    public void coarseFragment(Packets.CoarseFragment fragment){var s=state;if(s!=null&&s.coarse!=null)s.coarse.fragment(fragment);}
    public void coarseUnknown(Packets.CoarseUnknown unknown){var s=state;if(s!=null&&s.coarse!=null)s.coarse.unknown(unknown);}
    private void receiveOffer(State s,Packets.Offer offer){
        long key=ChunkPos.pack(offer.x(),offer.z());if(outside(s,key)){receipt(s,offer,2);return;}
        // Startup retains bounded metadata only; actual buffers require a shared lease first.
        if(s.files==null){if(s.earlyOffers.size()<s.slots)s.earlyOffers.add(offer);else receipt(s,offer,2);return;}
        if(s.incoming.size()>=s.slots){receipt(s,offer,2);return;}
        for(var old:s.incoming.values())if(old.offer.x()==offer.x()&&old.offer.z()==offer.z()){receipt(s,offer,2);return;}
        NativeColumn localDirect=CORE_INTAKE&&LocalColumnBridge.isLocalSession(s.world.nonce())?LocalColumnBridge.get(offer.hash()):null;
        if(localDirect!=null){
            if(localDirect.x!=offer.x()||localDirect.z!=offer.z()||localDirect.minY!=s.world.minY()||localDirect.height!=s.world.height()||localDirect.sky!=s.world.sky()){
                errors++;receipt(s,offer,2);return;
            }
            if(!outsideCenter(s,key)&&(s.localColumns.size()>=12288||s.localColumnBytes>=LOCAL_COLUMNS_MAX_BYTES*3/4)){
                receipt(s,offer,2);return;
            }
            boolean existed=s.applied.containsKey(key)||s.cachedNative.contains(key);
            if(!outsideCenter(s,key))s.putLocalColumn(key,new LocalNative(offer.revision(),localDirect));
            receipt(s,offer,1);
            markAccepted(s,offer,false,!existed,existed,false,Set.of());
            return;
        }
        var lease=s.window.acquire(offer.wireBytes());if(lease==null){receipt(s,offer,2);return;}
        var incoming=new Incoming(offer,lease);s.incoming.put(offer.transfer(),incoming);
        submit(s,incoming,()->{
            VersionedColumn old=null;
            try{old=s.files.read(s.world.dimension(),offer.x(),offer.z());if(old!=null){var decoded=s.decoded.decode(old.data());validate(s,offer,decoded);}}
            catch(IOException|IllegalArgumentException corrupt){s.files.discard(s.world.dimension(),offer.x(),offer.z());old=null;}
            if(old!=null&&old.revision()>offer.revision())throw new IOException("Server revision regressed; reset source identity after restoring installation state");
            if(old!=null&&old.revision()==offer.revision()&&!old.data().hash().equals(offer.hash()))throw new IOException("Same revision has different contents");
            if(old!=null&&old.data().hash().equals(offer.hash())){
                incoming.cacheHit=true;
                if(old.revision()!=offer.revision())persist(s,incoming,new VersionedColumn(offer.revision(),old.data()),()->cacheHits++);
                else complete(s,()->{if(current(s,incoming)){cacheHits++;accepted(s,incoming);}});
            }else {
                incoming.refresh=old!=null;incoming.newCoverage=old==null;
                complete(s,()->{if(!current(s,incoming))return;incoming.bytes=new byte[offer.wireBytes()];receipt(s,offer,0);});
            }
        },()->reject(s,incoming));
    }
    public void fragment(Packets.Fragment fragment){
        var s=state;if(s==null||!s.world.nonce().equals(fragment.nonce()))return;var in=s.incoming.get(fragment.transfer());
        if(in==null||in.offer.transfer()!=fragment.transfer()||in.bytes==null)return;
        if(fragment.offset()!=in.offset||fragment.bytes().length>in.bytes.length-in.offset){reject(s,in);return;}
        System.arraycopy(fragment.bytes(),0,in.bytes,in.offset,fragment.bytes().length);in.offset+=fragment.bytes().length;
        if(in.offset!=in.bytes.length)return;
        byte[] data=in.bytes;in.bytes=null;
        submit(s,in,()->{
            var encoded=new ColumnCodec.Encoded(in.offer.hash(),in.offer.rawBytes(),data);
            if(s.files.contentStamp(s.world.dimension(),in.offer.x(),in.offer.z())==0){
                // No cached predecessor (the file index is authoritative): nothing to compare, so only the bytes and
                // header are checked here; intake decodes the sections in full before using them.
                var header=ColumnCodec.verify(encoded);
                if(header.x()!=in.offer.x()||header.z()!=in.offer.z()||header.minY()!=s.world.minY()||header.height()!=s.world.height()||header.sky()!=s.world.sky())
                    throw new IOException("Column belongs to a different world/coordinate");
                verifiedOnly++;in.changedSections=Set.of();in.terrainChanged=false;
                persist(s,in,new VersionedColumn(in.offer.revision(),encoded),()->nativeColumns++);
                return;
            }
            var decoded=s.decoded.decode(encoded);validate(s,in.offer,decoded);
            var previous=s.files.read(s.world.dimension(),decoded.x,decoded.z);
            if(previous!=null&&(previous.revision()>in.offer.revision()||previous.revision()==in.offer.revision()&&!previous.data().hash().equals(encoded.hash())))throw new IOException("Non-monotonic native cache");
            in.changedSections=previous==null?Set.of():decoded.changedSections(s.decoded.decode(previous.data()));
            in.terrainChanged=!in.changedSections.isEmpty();
            persist(s,in,new VersionedColumn(in.offer.revision(),encoded),()->nativeColumns++);
        },()->reject(s,in));
    }
    private void persist(State s,Incoming in,VersionedColumn column,Runnable acceptedCount){
        var held=in.lease.retain();
        cacheWrites.enqueue(s.files,s.world.dimension(),in.offer.x(),in.offer.z(),column,()->!s.closed&&!in.cancelled)
                .whenComplete((ignored,error)->{try{
                    // On the I/O owner right after the write: intake reads this column again ~30 s later.
                    if(error==null&&HELD_RECEIVED&&!s.closed)s.reads.remember(s.world.dimension(),in.offer.x(),in.offer.z(),column,HELD_TTL_NANOS);
                    complete(s,()->{
                    if(!current(s,in))return;
                    if(error!=null){errors++;FarFieldServer.LOGGER.warn("Remote cache write failed",error);reject(s,in);}
                    else{acceptedCount.run();accepted(s,in);}
                });}finally{held.close();}});
    }
    private void accepted(State s,Incoming in){
        if(!current(s,in))return;s.incoming.remove(in.offer.transfer());in.lease.close();receipt(s,in.offer,1);
        markAccepted(s,in.offer,in.cacheHit,in.newCoverage,in.refresh,in.terrainChanged,in.changedSections);
    }
    private void markAccepted(State s,Packets.Offer offer,boolean cacheHit,boolean newCoverage,boolean refresh,boolean terrainChanged,Set<Integer> changedSections){
        if(TRACE&&CORE_INTAKE){if(s.receivedAt.size()>65536)s.receivedAt.clear();s.receivedAt.put(ChunkPos.pack(offer.x(),offer.z()),System.nanoTime());}
        s.cachedNative.add(ChunkPos.pack(offer.x(),offer.z()));s.acceptedKeys.add(ChunkPos.pack(offer.x(),offer.z()));
        s.sourceRepairs.received(ChunkPos.pack(offer.x(),offer.z()));
        if(cacheHit)s.validatedCache++;else s.received++;
        if(Boolean.getBoolean("farfield.server.trace"))FarFieldServer.LOGGER.info("FarField remote native nonce={} x={} z={} revision={} terrainChanged={}",
                s.world.nonce(),offer.x(),offer.z(),offer.revision(),terrainChanged);
        if(terrainChanged)s.editReadiness.invalidate();
        // The edited center is first; the eight neighboring fact halos remain required updates.
        // Cores need only the column itself; fact pages also rebuild the eight neighbours' halos.
        for(int index=0;index<(CORE_INTAKE?1:9);index++){
            int slot=index==0?4:index<=4?index-1:index;
            int dx=slot%3-1,dz=slot/3-1;long key=ChunkPos.pack(offer.x()+dx,offer.z()+dz);if(!outsideCenter(s,key)){
            // A current source offer is ordinary validation/update work, not a stale-cache recovery hint.
            s.recoverySections.remove(key);
            // A column deferred for a missing halo neighbour is due again once new data arrives here.
            if(newCoverage||terrainChanged)s.retry.remove(key);
            if(terrainChanged){
                s.refreshWindow.remove(key);
                s.pending.remove(key);s.frontier.remove(key);s.refresh.remove(key);s.edits.add(key);
                s.priorities.merge(key,changedSections,(a,b)->{var merged=new HashSet<>(a);merged.addAll(b);return Set.copyOf(merged);});
            }
            else if(!s.edits.contains(key)){
                if(newCoverage){s.pending.remove(key);s.refresh.remove(key);s.refreshWindow.remove(key);s.frontier.add(key);}
                else if(!s.frontier.contains(key)){if(refresh){s.pending.remove(key);s.refresh.add(key);s.refreshWindow.changed(key,tick);}else if(!s.refresh.contains(key))s.pending.add(key);}
            }
        }}
    }
    private static void validate(State s,Packets.Offer offer,NativeColumn c)throws IOException{
        if(c.x!=offer.x()||c.z!=offer.z()||c.minY!=s.world.minY()||c.height!=s.world.height()||c.sky!=s.world.sky())throw new IOException("Column belongs to a different world/coordinate");
    }
    private record AssemblyTicket(int reserved,long tick,dev.farfield.lod.selection.SnapshotLease lease){}
    private record ReadyAssembly(RemoteFactsBatch facts,int end,long nanos){}
    private record Prepared(Work work,AssemblyReuse.Proof proof,boolean unchanged,boolean repaired,boolean resumed,ReadyAssembly first,Long missing){
        Prepared(Work work,AssemblyReuse.Proof proof,boolean unchanged,boolean repaired,boolean resumed,ReadyAssembly first){this(work,proof,unchanged,repaired,resumed,first,null);}
        static Prepared missing(int x,int z,boolean corrupt){return new Prepared(null,null,false,corrupt,false,null,ChunkPos.pack(x,z));}
    }
    private AssemblyTicket prepareTicket(State s,int requested){
        if(Boolean.getBoolean("farfield.disableRemotePrepareBatch")||s.budget.remaining()==0)return null;
        var lease=dev.farfield.lod.selection.SnapshotLease.tryAcquire(s.assemblyBytes,RemoteFactsBatch.MAX_BYTES+1024*1024);
        if(lease==null)return null;var ticket=new AssemblyTicket(s.budget.claim(requested),tick,lease);
        assemblyAllowance=s.budget.remaining();return ticket;
    }
    private void finishTicket(State s,AssemblyTicket ticket,ReadyAssembly ready){
        if(ticket==null)return;
        if(ready==null){s.budget.unused(ticket.reserved,tick==ticket.tick);ticket.lease.close();}
        else s.budget.sample(ticket.reserved,ready.facts.sections().size(),ready.nanos,tick==ticket.tick);
        assemblyAllowance=s.budget.remaining();
    }
    /** Everything here reads detached/cache-owned input. The owner checks the epoch again before offer. */
    private Prepared prepare(State s,long key,boolean urgent,Set<Integer> priority,long applied,AssemblyReuse.Proof appliedProof,long epoch,
                             Resume resume,AssemblyTicket ticket,int[] recovery)throws IOException{
        var columns=new ArrayList<NativeColumn>();var storedColumns=new VersionedColumn[9];
        long[] versions=new long[9];int n=0,x=ChunkPos.getX(key),z=ChunkPos.getZ(key);long retained=0;
        // Check all dependencies before doing expensive decompression. Warm neighbors need no new offer.
        for(int dz=-1;dz<=1;dz++)for(int dx=-1;dx<=1;dx++){
            VersionedColumn stored;
            final int cx=x+dx,cz=z+dz;
            try{stored=s.reads.read(s.world.dimension(),cx,cz,value->{
                var decoded=s.decoded.decode(value.data());
                if(decoded.x!=cx||decoded.z!=cz||decoded.minY!=s.world.minY()||decoded.height!=s.world.height()||decoded.sky!=s.world.sky())throw new IOException("Invalid cached halo");
            });}
            catch(IOException|IllegalArgumentException corrupt){s.files.discard(s.world.dimension(),x+dx,z+dz);return Prepared.missing(x+dx,z+dz,true);}
            if(stored==null)return Prepared.missing(x+dx,z+dz,false);
            retained+=stored.data().wireBytes();if(retained>64L*1024*1024)throw new IOException("Remote halo exceeds memory budget");
            versions[n]=stored.revision();storedColumns[n++]=stored;
        }
        long version=Neighborhood.revision(versions);
        String content=NeighborhoodContent.fingerprint(storedColumns);
        var proof=new AssemblyReuse.Proof(version,content,epoch);
        boolean unchanged=appliedProof!=null&&appliedProof.matches(proof);
        if(recovery==null&&(COLUMN_EPOCH==null&&version<=applied||unchanged)){
            // Revision reservations advance on server revalidation even for identical payloads.
            // Only reuse a full commit proved in this session; never infer completion from raw files.
            return new Prepared(null,proof,unchanged,false,false,null);
        }
        var pages=Boolean.getBoolean("farfield.disableRemotePageCache")?new FactsAssembler.PageBatch():s.pages.batch(x,z,storedColumns);
        n=0;
        for(int dz=-1;dz<=1;dz++)for(int dx=-1;dx<=1;dx++){
            var stored=storedColumns[n];storedColumns[n]=null;
            NativeColumn c;
            try{
                c=s.decoded.decode(stored.data());
                if(c.x!=x+dx||c.z!=z+dz||c.minY!=s.world.minY()||c.height!=s.world.height()||c.sky!=s.world.sky())throw new IOException("Invalid cached halo");
            }catch(IOException|IllegalArgumentException corrupt){s.files.discard(s.world.dimension(),x+dx,z+dz);return Prepared.missing(x+dx,z+dz,true);}
            retained+=c.bytes()-stored.data().wireBytes();if(retained>64L*1024*1024)throw new IOException("Remote halo exceeds memory budget");
            columns.add(c);n++;
        }
        var neighborhood=new Neighborhood(x,z,columns);
        int[] order=SectionOrder.create(s.world.minY(),s.world.height(),columns.get(4).highestOccupiedSection(),priority);
        boolean continuing=resume!=null&&(COLUMN_EPOCH==null?resume.version==version:resume.proof.matches(proof));
        boolean missingOnly=continuing?resume.missingOnly:recovery!=null;
        if(!continuing&&missingOnly)order=SectionOrder.recovery(order,recovery);
        var work=new Work(key,continuing?proof.withExact(resume.proof.exact()):proof,neighborhood,pages,continuing?SectionOrder.prioritizeRemaining(resume.order,resume.cursor,priority):order,continuing?resume.cursor:0,
                urgent,!continuing&&!missingOnly,applied>0&&!urgent,missingOnly);
        // One pre-authorized slice avoids a prepare -> owner -> worker round trip.
        var first=ticket==null?null:assembleRange(s,work,work.cursor,ticket.reserved,ticket.lease);
        return new Prepared(work,proof,false,false,continuing&&resume.version!=version,first);
    }
    /** Owner thread: start reading received columns as cores, edits first, then by distance and view priority. */
    private void admitCores(Minecraft mc,State s){
        if(s.coreTick!=tick){s.coreTick=tick;s.coreStarted=0;}
        boolean localFast=LOCAL_FAST_STREAM&&LocalColumnBridge.isLocalSession(s.world.nonce());
        int maxInFlight=localFast?LOCAL_CORE_IN_FLIGHT:CORE_IN_FLIGHT;
        int maxPerTick=localFast?LOCAL_CORE_PER_TICK:CORE_PER_TICK;
        if(s.coreInFlight.size()>=maxInFlight||s.coreStarted>=maxPerTick)return;
        // Received columns stay in the raw cache while the client's build backlog drains.
        if(CORE_INTAKE_READY!=null)try{if(!(Boolean)CORE_INTAKE_READY.invoke(null,s.token))return;}
        catch(ReflectiveOperationException error){throw new IllegalStateException("Remote core intake API failed",error);}
        var projection=s.lastDemand==null?null:s.lastDemand.project(1);
        java.util.function.LongToDoubleFunction score=k->{
            long dx=(long)ChunkPos.getX(k)-s.x,dz=(long)ChunkPos.getZ(k)-s.z;double distance=Math.hypot(dx,dz);
            if(projection==null||Boolean.getBoolean("farfield.disableColumnPriority"))return distance;
            return (1+distance)/projection.columnFactor(ChunkPos.getX(k),ChunkPos.getZ(k),s.x,s.z,distance);
        };
        for(var queue:List.of(s.edits,s.frontier,s.pending,s.refresh)){
            if(queue.isEmpty())continue;
            for(long key:ColumnAdmission.candidates(queue,s.laneAdmissions.getOrDefault(queue,0L),queue==s.edits?k->0:score,s.detailSections.keySet())){
                if(s.coreInFlight.size()>=maxInFlight||s.coreStarted>=maxPerTick)return;
                if(outside(s,key)){queue.remove(key);continue;}
                if(s.coreInFlight.contains(key)||s.retry.getOrDefault(key,0L)>tick
                        ||queue==s.refresh&&!s.refreshWindow.ready(key,tick)){ColumnAdmission.rotate(queue,key);continue;}
                int x=ChunkPos.getX(key),z=ChunkPos.getZ(key);
                if(mc.level.getChunkSource().hasChunk(x,z)){s.retry.put(key,tick+100);ColumnAdmission.rotate(queue,key);continue;}
                long epoch=columnEpoch(s,key);
                if(COLUMN_EPOCH!=null&&epoch==0){s.retry.put(key,tick+5);ColumnAdmission.rotate(queue,key);continue;}
                startCore(s,queue,key,epoch);s.coreStarted++;
            }
        }
    }
    /** Read the cached column (I/O worker), convert it to cores (assembly pool), offer on the owner thread. */
    private void startCore(State s,LinkedHashSet<Long> origin,long key,long epoch){
        origin.remove(key);s.laneAdmissions.merge(origin,1L,Long::sum);
        if(origin==s.edits)s.editReadiness.invalidate();
        s.refreshWindow.remove(key);s.priorities.remove(key);s.coreInFlight.add(key);
        if(TRACE){if(s.startedAt.size()>65536)s.startedAt.clear();s.startedAt.put(key,System.nanoTime());}
        int x=ChunkPos.getX(key),z=ChunkPos.getZ(key);
        Runnable failed=()->{s.coreInFlight.remove(key);if(!outside(s,key)){s.retry.put(key,tick+20);origin.add(key);}};
        LocalNative local=s.localColumns.get(key);
        if(local!=null){
            submitCpu(s,()->{
                var cores=CoreColumns.snapshots(local.column(),s.world.zoomSeed());
                complete(s,()->offerCores(s,origin,key,epoch,local.revision(),cores));
            },failed,()->{});
            return;
        }
        submit(s,()->{
            VersionedColumn stored;
            try{stored=s.reads.read(s.world.dimension(),x,z,value->{
                var decoded=s.decoded.decode(value.data());
                if(decoded.x!=x||decoded.z!=z||decoded.minY!=s.world.minY()||decoded.height!=s.world.height()||decoded.sky!=s.world.sky())throw new IOException("Invalid cached column");
            });}
            catch(IOException|IllegalArgumentException corrupt){s.files.discard(s.world.dimension(),x,z);stored=null;}
            if(stored==null){complete(s,()->missingCore(s,key));return;}
            var column=s.decoded.decode(stored.data());long revision=stored.revision();
            submitCpu(s,()->{
                var cores=CoreColumns.snapshots(column,s.world.zoomSeed());
                complete(s,()->offerCores(s,origin,key,epoch,revision,cores));
            },failed,()->{});
        },failed);
    }
    private void missingCore(State s,long key){
        s.coreInFlight.remove(key);s.cachedNative.remove(key);
        if(!outside(s,key)&&!s.sourceRepairs.missing(key)){s.pending.add(key);s.retry.put(key,tick+200);}
    }
    private void offerCores(State s,LinkedHashSet<Long> origin,long key,long epoch,long revision,List<dev.farfield.client.facts.NativeSectionSnapshot> cores){
        s.coreInFlight.remove(key);
        if(outside(s,key)){s.removeLocalColumn(key);return;}
        if(!currentEpoch(s,key,epoch)){origin.add(key);s.retry.put(key,tick+5);return;}
        RemoteCommitResult.Status status;
        try{status=(RemoteCommitResult.Status)OFFER_CORES.invoke(null,s.token,ChunkPos.getX(key),ChunkPos.getZ(key),cores);}
        catch(ReflectiveOperationException error){throw new IllegalStateException("Remote core intake API failed",error);}
        switch(status){
            case COMMITTED -> {
                s.removeLocalColumn(key);
                committedSections+=cores.size();s.finishedSections+=cores.size();s.finishedColumns++;s.coreColumns++;
                if(TRACE){
                    long now=System.nanoTime();Long received=s.receivedAt.remove(key),started=s.startedAt.remove(key);
                    if(started!=null){RECEIVE_TRACE[1].add(now-started);if(received!=null&&received<=started)RECEIVE_TRACE[0].add(started-received);}
                }
                s.applied.put(key,revision);s.recoverySections.remove(key);s.reuse.started(key);
                if(Boolean.getBoolean("farfield.server.trace"))FarFieldServer.LOGGER.info("FarField remote committed nonce={} x={} z={} revision={} sections={}",
                        s.world.nonce(),ChunkPos.getX(key),ChunkPos.getZ(key),revision,cores.size());
            }
            case LOCAL_PRIORITY -> {localDeferrals++;s.retry.put(key,tick+100);origin.add(key);}
            case RETRY -> {s.coreRetries++;s.retry.put(key,tick+2);origin.add(key);}
            case STALE_SESSION -> close();
            default -> {s.retry.put(key,tick+20);origin.add(key);}
        }
    }
    private void acceptPrepared(State s,Track track,long key,Set<Integer> priority,long applied,AssemblyReuse.Proof appliedProof,long epoch,Prepared prepared,AssemblyTicket ticket){
        track.assembling=false;finishTicket(s,ticket,prepared.first);
        boolean retained=false;
        try{
            if(prepared.repaired)cacheRepairs++;
            if(prepared.missing!=null){
                s.reuse.started(key);
                s.cachedNative.remove(prepared.missing);
                if(!outside(s,prepared.missing)&&!s.sourceRepairs.missing(prepared.missing)){
                    s.pending.add(key);s.retry.put(key,tick+200);
                }
            }
            if(prepared.proof==null){track.processingKey=null;return;}
            s.priorities.remove(key,priority);s.resumes.remove(key);
            if(!currentEpoch(s,key,epoch)){invalidateWork(s,track,key);return;}
            if(outside(s,key)){track.processingKey=null;return;}
            if(prepared.work==null){
                track.processingKey=null;
                if(prepared.unchanged){s.applied.put(key,prepared.proof.version());s.reuse.completed(key,prepared.proof.withExact(appliedProof.exact()));if(prepared.proof.version()>applied)s.unchangedHalos++;}
                return;
            }
            if(prepared.resumed)s.resumedUnchangedHalos++;
            s.reuse.started(key);track.work=prepared.work;
            if(prepared.first!=null){
                track.work.window.add(prepared.first.facts,prepared.first.end,ticket.lease);track.ready=track.work.window.head();retained=true;s.fusedPrepareBatches++;
            }
        }finally{if(ticket!=null&&!retained)ticket.lease.close();}
    }
    private void invalidateWork(State s,Track track,long key){
        if(track.work!=null)track.work.window.close();
        s.reuse.started(key);s.applied.remove(key);s.resumes.remove(key);track.work=null;track.ready=null;track.processingKey=null;
        if(!outside(s,key)){s.pending.add(key);s.retry.put(key,tick+5);}
    }
    private ReadyAssembly assembleRange(State s,Work work,int from,int reserved,dev.farfield.lod.selection.SnapshotLease lease){
        int limit=Math.min(work.order.length,from+reserved);
        if(work.preview&&!work.urgent&&from<4)limit=Math.min(limit,4);
        long started=System.nanoTime();var batch=new ArrayList<RemoteFactsBatch.Section>();int end=from;
        for(int index=from;index<limit;index++){
            int sy=work.order[index];var key=new LodNodeKey(0,ChunkPos.getX(work.key),sy,ChunkPos.getZ(work.key));
            var facts=FactsAssembler.assemblePages(key,s.world.minY(),s.world.height(),s.world.sky(),work.neighborhood.sources(sy,s.world.zoomSeed()),work.pages);
            // The immutable content hash is pure CPU work. Compute it inside the measured
            // assembly slice so the serial database owner need not encode it before commit.
            facts.contentHash();batch.add(new RemoteFactsBatch.Section(work.version,facts));
            end=index+1;if(System.nanoTime()-started>=AssemblyBudget.BATCH_NANOS)break;
        }
        var ready=new RemoteFactsBatch(batch,work.refresh);
        if(!lease.resize(ready.estimatedBytes()))throw new IllegalStateException("Assembled facts exceed reservation");
        return new ReadyAssembly(ready,end,System.nanoTime()-started);
    }
    private void assemble(State s,Track track){
        var work=track.work;
        if(!currentEpoch(s,work.key,work.proof.epoch())){invalidateWork(s,track,work.key);return;}
        var lease=dev.farfield.lod.selection.SnapshotLease.tryAcquire(s.assemblyBytes,RemoteFactsBatch.MAX_BYTES+1024*1024);
        if(lease==null)return;
        track.assembling=true;int from=work.window.prepared(),remaining=work.order.length-from;
        if(work.preview&&!work.urgent&&from<4)remaining=Math.min(remaining,4-from);
        int reserved=s.budget.claim(remaining);long admittedTick=tick;
        // A batch stays small. Frames consume the same adaptive tick quota, never replenish it.
        assemblyAllowance=s.budget.remaining();
        submitCpu(s,()->{
            var ready=assembleRange(s,work,from,reserved,lease);
            complete(s,()->{
                track.assembling=false;s.budget.sample(reserved,ready.facts.sections().size(),ready.nanos,tick==admittedTick);assemblyAllowance=s.budget.remaining();
                if(track.work==work){work.window.add(ready.facts,ready.end,lease);track.ready=work.window.head();}else lease.close();
            },lease::close);
        },()->{lease.close();track.assembling=false;invalidateWork(s,track,work.key);s.retry.put(work.key,tick+200);},lease::close);
    }
    private void commit(State s,Track track,Work work,AssemblyWindow.Batch entry){
        var batch=entry.facts;
        if(!currentEpoch(s,work.key,work.proof.epoch())){invalidateWork(s,track,work.key);return;}
        entry.offered=true;track.offers++;track.offering=true;
        CompletableFuture<RemoteCommitResult> future;
        try{future=offer(s,work,batch);}catch(RuntimeException error){future=CompletableFuture.failedFuture(error);}
        future.whenComplete((result,error)->{long completed=dev.farfield.diagnostics.PerformanceMetrics.start();complete(s,()->{
            if(CALLBACK_STAGE!=null)dev.farfield.diagnostics.PerformanceMetrics.end(CALLBACK_STAGE,completed);
            entry.offered=false;track.offering=--track.offers>0;
            if(track.work!=work){entry.release();return;}
            if(error!=null){errors++;entry.retryAt=tick+100;FarFieldServer.LOGGER.warn("Remote facts commit failed",error);return;}
            switch(result.status()){
                case COMMITTED -> {
                    committedSections+=batch.sections().size();s.finishedSections+=batch.sections().size();
                    work.window.confirmed(entry);work.cursor=work.window.confirmed();track.ready=work.window.head();
                    if(!currentEpoch(s,work.key,work.proof.epoch())){invalidateWork(s,track,work.key);return;}
                    // DUPLICATE can preserve a newer native observation, and STALE can preserve a
                    // newer remote revision. Neither proves our incoming content was actually stored.
                    if(batch.sections().stream().anyMatch(section->result.sections().get(section.facts().key())!=RemoteCommitResult.SectionStatus.STORED))
                        work.proof=work.proof.withExact(false);
                    if(Boolean.getBoolean("farfield.server.trace"))FarFieldServer.LOGGER.info("FarField remote committed nonce={} x={} z={} revision={} sections={}",
                            s.world.nonce(),ChunkPos.getX(work.key),ChunkPos.getZ(work.key),work.version,batch.sections().stream().map(section->section.facts().key().y()).toList());
                    if(work.missingOnly)s.recoverySectionsDone+=batch.sections().size();
                    if(work.cursor>=work.order.length){
                        s.applied.put(work.key,work.version);
                        // Filling holes did not compare the preserved sections to this raw payload.
                        if(work.missingOnly){s.recoveryColumns++;s.reuse.started(work.key);s.recoverySections.remove(work.key);}
                        else s.reuse.completed(work.key,work.proof);
                        s.finishedColumns++;track.work=null;track.processingKey=null;
                    }
                    else if(work.window.empty()&&!track.assembling&&!work.urgent&&s.resumes.size()<4096&&(s.editReadiness.any(tick,s.edits,s.retry,s.editEligible)||work.preview&&work.cursor>=4&&(!s.frontier.isEmpty()||!s.pending.isEmpty()||!s.refresh.isEmpty()))){
                        // Surface-first coverage retains only a cursor. Ordinary turns finish the lower
                        // sections; returning to a changed halo starts over at the new revision.
                        s.resumes.put(work.key,new Resume(work.key,work.version,work.proof,work.order,work.cursor,work.missingOnly));s.pending.add(work.key);track.work=null;track.processingKey=null;
                    }
                }
                case LOCAL_PRIORITY -> {localDeferrals++;invalidateWork(s,track,work.key);s.retry.put(work.key,tick+100);}
                case STALE_SESSION -> close();
                case RETRY -> entry.retryAt=tick+1;
                default -> entry.retryAt=tick+20;
            }
        },entry::release);});
    }
    @SuppressWarnings("unchecked") private static CompletableFuture<RemoteCommitResult> offer(State s,Work work,RemoteFactsBatch batch){
        if(!work.missingOnly)return FarFieldRemoteAccess.offer(s.token,batch);
        try{return (CompletableFuture<RemoteCommitResult>)OFFER_MISSING.invoke(null,s.token,batch);}
        catch(ReflectiveOperationException error){return CompletableFuture.failedFuture(error);}
    }
    private static boolean current(State s,Incoming in){return s.incoming.get(in.offer.transfer())==in;}
    /** Called by the visible monitor's one-second reply, never by a permanent sampling loop. */
    public dev.farfield.monitor.Pregeneration.Reception reception(dev.farfield.monitor.Pregeneration.Supply supply){
        var s=state;if(s==null||supply==null||!s.world.nonce().equals(supply.nonce()))return null;
        var detail=AssemblyProgress.snapshot(s.frontier,s.pending,s.refresh,s.edits,s.resumes.keySet(),s.applied.keySet(),busy(s).processingKey,busy(s).work!=null&&busy(s).work.cursor>0,s.finishedColumns,s.finishedSections);
        return new dev.farfield.monitor.Pregeneration.Reception(s.received,s.validatedCache,detail.total(),Math.min(17161,s.applied.size()),s.coarse==null?0:s.coarse.appliedNodes(),Math.min(8L*1024*1024,receivePool.used()),detail,
                new dev.farfield.monitor.Pregeneration.Recovery(Math.min(64,s.world.radius()),Math.min(1024,s.detailSections.size()),Math.min(1024,s.sourceRepairs.size()),s.detailRequestsSent,s.sourceRepairs.repaired(),s.sourceRepairs.overflow()));
    }
    private void reject(State s,Incoming in){in.cancelled=true;if(current(s,in)){s.incoming.remove(in.offer.transfer());in.bytes=null;in.lease.close();receipt(s,in.offer,2);}}
    private static void receipt(State s,Packets.Offer offer,int result){
        var mc=Minecraft.getInstance();
        if(!s.closed&&s.level==mc.level&&s.connection==mc.getConnection()&&s.connection!=null)
            ClientPacketDistributor.sendToServer(new Packets.Receipt(s.world.nonce(),offer.transfer(),result));
    }
    private static boolean outside(State s,long key){return !dev.farfield.server.NativeSourceWindow.includes(s.x,s.z,s.world.radius(),s.world.radius(),ChunkPos.getX(key),ChunkPos.getZ(key),true);}
    private static boolean outsideCenter(State s,long key){return !dev.farfield.server.NativeSourceWindow.includes(s.x,s.z,s.world.radius(),s.world.radius(),ChunkPos.getX(key),ChunkPos.getZ(key),false);}
    /**
     * -Dfarfield.displayTrace=true: per received column, the wait from arrival in the client cache until core intake
     * starts it (queues and intake bounds), and from that start to its cores entering the client pipeline (cache read,
     * decode, conversion, owner hand-off). Logged every minute and when the session closes.
     */
    private static final boolean TRACE=Boolean.getBoolean("farfield.displayTrace");
    private static final TraceGap[] RECEIVE_TRACE={new TraceGap(),new TraceGap()};
    private static void logReceiveTrace(){
        FarFieldServer.LOGGER.info("FarField display trace (receiver): received>intakeStart {} | intakeStart>offered {}",RECEIVE_TRACE[0].summary(),RECEIVE_TRACE[1].summary());
    }
    private static final class TraceGap {
        private final long[] ring=new long[4096];private int next;private long count,sum;
        synchronized void add(long nanos){ring[next]=nanos;next=(next+1)%ring.length;count++;sum+=nanos;}
        synchronized String summary(){
            int n=(int)Math.min(count,ring.length);var values=Arrays.copyOf(ring,n);Arrays.sort(values);
            return n==0?"n=0":String.format(java.util.Locale.ROOT,"n=%d mean=%.0fms p50=%.0fms p90=%.0fms p99=%.0fms",count,sum/1e6/count,values[n/2]/1e6,values[Math.min(n-1,n*9/10)]/1e6,values[Math.min(n-1,n*99/100)]/1e6);
        }
    }
    private static final long LOCAL_COLUMNS_MAX_BYTES=128L<<20;
    private void close(){if(TRACE)logReceiveTrace();dev.farfield.client.monitor.SeedPreviewStatus.publish(dev.farfield.client.monitor.SeedPreviewStatus.State.UNAVAILABLE);var old=state;state=null;if(old!=null){old.closed=true;old.pages.close();for(var track:old.tracks)if(track.work!=null)track.work.window.close();for(var in:List.copyOf(old.incoming.values()))reject(old,in);old.earlyOffers.clear();old.clearLocalColumns();if(old.files!=null)try{worker.execute(()->cacheWrites.unwatch(old.files));}catch(RejectedExecutionException ignored){}if(old.coarse!=null)old.coarse.close();FarFieldRemoteAccess.close(old.token);}diagnostics="inactive";}
    public void shutdown(){close();worker.shutdown();if(assembler!=null)assembler.shutdownNow();completions.clear();}
    private void complete(State s,Runnable r){complete(s,r,()->{});}
    private void complete(State s,Runnable r,Runnable discarded){completions.add(()->{var mc=Minecraft.getInstance();if(state==s&&!s.closed&&s.level==mc.level&&s.connection==mc.getConnection())r.run();else discarded.run();});}
    private void submit(State s,IoAction work,Runnable failure){
        submit(s,null,work,failure);
    }
    private void submit(State s,Incoming in,IoAction work,Runnable failure){
        submit(s,in,work,failure,()->{});
    }
    private void submit(State s,IoAction work,Runnable failure,Runnable discarded){submit(s,null,work,failure,discarded);}
    private void submit(State s,Incoming in,IoAction work,Runnable failure,Runnable discarded){
        var held=in==null?null:in.lease.retain();
        try{worker.execute(()->{try{if(s.closed||in!=null&&in.cancelled){discarded.run();return;}work.run();}
            catch(Exception error){complete(s,()->{errors++;FarFieldServer.LOGGER.warn("FarField remote transfer/assembly failed",error);failure.run();},discarded);}
            finally{if(held!=null)held.close();}});}
        catch(RejectedExecutionException full){if(held!=null)held.close();failure.run();}
    }
    /** CPU-only work: the assembly pool when there is one, else the I/O worker. */
    private void submitCpu(State s,IoAction work,Runnable failure,Runnable discarded){
        if(assembler==null){submit(s,work,failure,discarded);return;}
        try{assembler.execute(()->{try{if(s.closed){discarded.run();return;}work.run();}
            catch(Exception error){complete(s,()->{errors++;FarFieldServer.LOGGER.warn("FarField remote assembly failed",error);failure.run();},discarded);}});}
        // Callers may be the I/O worker: owner state changes only on the client thread.
        catch(RejectedExecutionException full){complete(s,failure,discarded);}
    }
    private interface IoAction{void run()throws Exception;}
    /**
     * One column in progress with its own prepare, assembly and commit turns. Fast supply runs several at once
     * (farfield.server.receiverTracks, default 4): one serial column left the decode worker and commit queue idle
     * between round trips while thousands of received columns waited.
     */
    private static final class Track {
        static final int COUNT=Math.clamp(Integer.getInteger("farfield.server.receiverTracks",dev.farfield.server.FastDefaults.supply()?4:1),1,16);
        Work work;RemoteFactsBatch ready;boolean assembling,offering;Long processingKey;int offers;
        static Track[] create(){var tracks=new Track[COUNT];for(int i=0;i<COUNT;i++)tracks[i]=new Track();return tracks;}
    }
    private static boolean processing(State s,long key){if(s.coreInFlight.contains(key))return true;for(var track:s.tracks)if(Objects.equals(track.processingKey,key))return true;return false;}
    private static Track busy(State s){for(var track:s.tracks)if(track.processingKey!=null)return track;return s.tracks[0];}
    private static final class State {
        final ClientLevel level;final net.minecraft.client.multiplayer.ClientPacketListener connection;final Packets.World world;final RemoteSession token;
        final LinkedHashSet<Long> pending=new LinkedHashSet<>(),frontier=new LinkedHashSet<>(),refresh=new LinkedHashSet<>(),edits=new LinkedHashSet<>();final Map<Long,Long> retry=new HashMap<>(),applied=new HashMap<>();
        final Map<LinkedHashSet<Long>,Long> laneAdmissions=new IdentityHashMap<>();
        final AssemblyReuse reuse=new AssemblyReuse();
        final LinkedHashSet<Long> cachedRestore=new LinkedHashSet<>();
        final Map<Long,Resume> resumes=new LinkedHashMap<>();
        final Map<Long,int[]> recoverySections=new HashMap<>();
        final Set<Long> cachedNative=new HashSet<>();
        final SourceRepairQueue sourceRepairs=new SourceRepairQueue();long detailRequestsSent;
        final Map<Long,Set<Integer>> detailSections=new LinkedHashMap<>();long lastDetailTick=-100;
        final Map<Long,Set<Integer>> priorities=new HashMap<>();int urgentAdmissions;long ordinaryAdmissions;
        boolean hintsStarted,hintsBusy,hintsDone,localHintsDone;int hintsX,hintsZ,hintsOffset;
        long received,validatedCache,finishedColumns,finishedSections,unchangedHalos,resumedUnchangedHalos,fusedPrepareBatches;
        long idleSince=-1,readySent=-1,readyTick=-1000;final Set<Long> acceptedKeys=new HashSet<>();int lastFrontier=-1;
        long recoveryColumns,recoverySectionsDone;
        long lastDemandTick=-100;dev.farfield.server.SourceDemand lastDemand;
        final Track[] tracks=Track.create();
        final Set<Long> coreInFlight=new HashSet<>();final HashMap<Long,Long> receivedAt=new HashMap<>(),startedAt=new HashMap<>();long coreColumns,coreRetries,coreTick=-1;int coreStarted;
        final Map<Long,LocalNative> localColumns=new LinkedHashMap<>(1024,0.75f,true);
        long localColumnBytes;
        void putLocalColumn(long key,LocalNative entry){
            LocalNative prev=localColumns.put(key,entry);
            if(prev!=null)localColumnBytes-=prev.bytes();
            localColumnBytes+=entry.bytes();
            if(localColumns.size()>16384||localColumnBytes>LOCAL_COLUMNS_MAX_BYTES){
                var it=localColumns.entrySet().iterator();
                while(it.hasNext()&&(localColumns.size()>16384||localColumnBytes>LOCAL_COLUMNS_MAX_BYTES)){
                    var eldest=it.next();
                    localColumnBytes-=eldest.getValue().bytes();
                    it.remove();
                }
            }
        }
        void removeLocalColumn(long key){
            LocalNative prev=localColumns.remove(key);
            if(prev!=null)localColumnBytes-=prev.bytes();
        }
        void pruneLocalColumns(java.util.function.LongPredicate outside){
            var it=localColumns.entrySet().iterator();
            while(it.hasNext()){
                var e=it.next();
                if(outside.test(e.getKey())){localColumnBytes-=e.getValue().bytes();it.remove();}
            }
        }
        void clearLocalColumns(){localColumns.clear();localColumnBytes=0;}
        final DecodedColumns decoded=new DecodedColumns(32L*1024*1024,512);
        final RemotePageCache pages=new RemotePageCache(dev.farfield.client.TerrainWorkExecutor.memoryBudget());
        final AssemblyBudget budget=new AssemblyBudget();
        final dev.farfield.lod.selection.SnapshotBudget assemblyBytes=new dev.farfield.lod.selection.SnapshotBudget(40L*1024*1024,dev.farfield.client.TerrainWorkExecutor.memoryBudget());
        final dev.farfield.lod.selection.RefreshWindow<Long> refreshWindow=new dev.farfield.lod.selection.RefreshWindow<>(32768,2,10);
        final EditReadiness editReadiness=new EditReadiness();
        final java.util.function.LongPredicate editEligible;
        final Map<Long,Incoming> incoming=new LinkedHashMap<>();final List<Packets.Offer> earlyOffers=new ArrayList<>();final TransferBudget window;final int slots;
        volatile boolean closed;ColumnFiles files;ColumnReadCache reads;CoarseReceiver coarse;int x,z;long newestOffer;
        State(ClientLevel level,Packets.World world,RemoteSession token,int slots,boolean v2,TransferBudget.Pool pool){this.level=level;this.connection=Minecraft.getInstance().getConnection();this.world=world;this.token=token;this.slots=slots;window=new TransferBudget(pool,v2?slots:2,TransferBudget.PLAYER_BYTES);editEligible=key->!outside(this,key)&&!level.getChunkSource().hasChunk(ChunkPos.getX(key),ChunkPos.getZ(key));var p=Minecraft.getInstance().player;if(p!=null){x=p.chunkPosition().x();z=p.chunkPosition().z();}}
    }
    private record LocalNative(long revision,NativeColumn column,long bytes){LocalNative(long revision,NativeColumn column){this(revision,column,column.estimatedBytes());}}
    private static final class Incoming {final Packets.Offer offer;final TransferBudget.Lease lease;byte[] bytes;int offset;volatile boolean cancelled;boolean refresh,terrainChanged,cacheHit,newCoverage;Set<Integer> changedSections=Set.of();Incoming(Packets.Offer offer,TransferBudget.Lease lease){this.offer=offer;this.lease=lease;}}
    private record Resume(long key,long version,AssemblyReuse.Proof proof,int[] order,int cursor,boolean missingOnly){}
    private static final class Work {
        final long key,version;AssemblyReuse.Proof proof;final Neighborhood neighborhood;final FactsAssembler.PageBatch pages;final int[] order;final boolean urgent,preview,refresh,missingOnly;final AssemblyWindow window;int cursor;
        Work(long key,AssemblyReuse.Proof proof,Neighborhood neighborhood,FactsAssembler.PageBatch pages,int[] order,int cursor,boolean urgent,boolean preview,boolean refresh,boolean missingOnly){this.key=key;this.version=proof.version();this.proof=proof;this.neighborhood=neighborhood;this.pages=pages;this.order=order;this.cursor=cursor;this.window=new AssemblyWindow(cursor);this.urgent=urgent;this.preview=preview;this.refresh=refresh;this.missingOnly=missingOnly;}
    }
}
