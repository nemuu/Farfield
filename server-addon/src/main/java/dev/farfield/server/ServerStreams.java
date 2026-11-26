package dev.farfield.server;

import dev.farfield.server.generation.GenerationService;
import dev.farfield.server.generation.SharedRequests;
import dev.farfield.server.protocol.*;
import it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.*;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.biome.BiomeManager;
import net.neoforged.neoforge.network.PacketDistributor;

/** Owner-thread scheduling with negotiated, jointly bounded native/coarse transfers. */
public final class ServerStreams {
    /**
     * Fast mode (farfield.server.fastPreview) widens the native pipeline: each generation job waits several server
     * ticks (ticket, lighting, save), so throughput is concurrency over latency, not CPU.
     */
    /**
     * With fast terrain, native columns go only this far (farfield.server.fastNativeRadius, default 32): farther away
     * the client draws coarse nodes, so full-resolution columns there only queue up behind the near ones.
     */
    private static final int NATIVE_LIMIT=GenerationService.FAST_TERRAIN?GenerationService.FAST_NATIVE_RADIUS:StreamRadius.MAX;
    private static final boolean DISABLE_COARSE=dev.farfield.server.FastDefaults.enabled("farfield.server.disableCoarse");
    private static final boolean LOCAL_FAST_STREAM=dev.farfield.server.FastDefaults.enabled("farfield.server.localFastStream");
    private static final int NATIVE_SLOTS=CoarseStream.FAST?TransferBudget.MAX_SLOTS:TransferBudget.SLOTS,FRAGMENTS_PER_TICK=CoarseStream.FAST?16:4;
    private static final int LOCAL_NATIVE_SLOTS=Math.clamp(Integer.getInteger("farfield.server.localSlots",1024),TransferBudget.MAX_SLOTS,2048);
    public static int effectiveNativeSlots(boolean local,boolean v2,boolean localFastStream,boolean localDirect){
        return !v2?1:(local&&localFastStream&&localDirect?LOCAL_NATIVE_SLOTS:NATIVE_SLOTS);
    }
    /**
     * farfield.server.streamSettleTicks (default 100 with ahead generation, 0: off): a new column streams once its eight
     * neighbours are lit (or sent, cached by the client, or outside the window), waiting at most this long. The ahead
     * feed generates the neighbours meanwhile; see StreamSettle.
     */
    private static final int STREAM_SETTLE_TICKS=GenerationService.AHEAD_IN_FLIGHT==0?0:Math.clamp(Integer.getInteger("farfield.server.streamSettleTicks",300),0,1200);
    /** farfield.server.streamSettleLookahead (512): how many unsettled columns a scan passes before it waits for them. */
    private static final int STREAM_SETTLE_LOOKAHEAD=Math.clamp(Integer.getInteger("farfield.server.streamSettleLookahead",512),1,17161);
    /**
     * farfield.server.holdNearRefresh (default on): a sent column inside the player's own view distance is drawn from
     * vanilla chunks (and captured by the client itself), yet its ticking blocks changed it every few seconds and each
     * change was re-sent: 625 such columns took 72% of all repeat transfers. Its refresh now waits until it leaves the
     * view distance.
     */
    private static final boolean HOLD_NEAR_REFRESH=dev.farfield.server.FastDefaults.enabled("farfield.server.holdNearRefresh");
    private final MinecraftServer server;
    private final GenerationService generation;
    private final dev.farfield.server.generation.CoarseService coarse;
    private final dev.farfield.server.generation.SeedPreviewService preview;
    private final Map<UUID,Session> sessions=new LinkedHashMap<>();
    private final Set<Change> dirty=ConcurrentHashMap.newKeySet();
    private final AtomicBoolean overflow=new AtomicBoolean();
    private final Map<Change,ChangeDeadline> deferred=new HashMap<>();
    private final ByteBudget global;
    private final TransferBudget.Pool wirePool=new TransferBudget.Pool(TransferBudget.GLOBAL_BYTES);
    private long tick,transfers,bytes,cacheHits,received,changes,unchangedRefreshes;
    /**
     * farfield.server.viewGate (default on, false disables): after a stream opens, only
     * columns within farfield.server.viewGateDegrees of the player's facing (or within farfield.server.viewGateNear
     * chunks) are offered, so the client works on the current view alone. The gate ends once every such column was
     * accepted and the client reports all of its accepted columns finished (Packets.ViewReady), or after
     * farfield.server.viewGateTimeoutSeconds. Clients without the readiness channel are never gated.
     */
    private static final boolean VIEW_GATE=dev.farfield.server.FastDefaults.enabled("farfield.server.viewGate");
    private static final int VIEW_GATE_TIMEOUT_TICKS=Math.clamp(Integer.getInteger("farfield.server.viewGateTimeoutSeconds",120),5,3600)*20;
    private long viewGatesEnded,viewGatesTimedOut;
    private static final boolean VIEW_GATE_TRACE=Boolean.getBoolean("farfield.server.viewReadyTrace");
    private static final double VIEW_GATE_HALF_ANGLE=Math.clamp(Integer.getInteger("farfield.server.viewGateDegrees",65),10,180);
    private static final int VIEW_GATE_NEAR=Math.clamp(Integer.getInteger("farfield.server.viewGateNear",12),0,64);
    private static final int VIEW_GATE_MAX_RADIUS=Math.clamp(Integer.getInteger("farfield.server.viewGateMaxRadius",64),16,2048);
    private long detailStarts,detailReadFailures,detailOffers,detailReceipts,detailByteDeferrals,detailOuterStarts,detailOuterReceipts;
    private int cursor;
    private boolean pruneAhead;
    public ServerStreams(MinecraftServer server,GenerationService generation){this.server=server;this.generation=generation;coarse=new dev.farfield.server.generation.CoarseService(server,generation);preview=new dev.farfield.server.generation.SeedPreviewService(server,generation);global=new ByteBudget(generation.settings().globalBytes(),System.nanoTime());}
    public void changed(ServerLevel level,int x,int z){
        if(dirty.size()<65536)dirty.add(new Change(level,x,z));else overflow.set(true);
    }
    /** A completed save can turn a previously unknown far column into available terrain. */
    public void saved(ServerLevel level,int x,int z){
        dirty.remove(new Change(level,x,z));
        coarse.saved(level,x,z);
        long key=ChunkPos.pack(x,z);
        for(var session:sessions.values())if(session.level==level){
            session.retry.remove(key);
            session.absent.remove(key);
            if(!outside(session,key)&&!session.sent.containsKey(key))session.newlySaved.add(key);
            if(session.coarse!=null)session.coarse.saved(x,z);
        }
    }
    /** Invalidate the disk fingerprint before an owned save, without cancelling its own coarse preflight. */
    public void trackedSave(ServerLevel level,int x,int z){dirty.remove(new Change(level,x,z));coarse.saved(level,x,z);}
    public void hello(ServerPlayer player,Packets.Hello hello){
        hello(player,hello.radius(),false);
    }
    public void hello(ServerPlayer player,Packets.HelloV2 hello){hello(player,hello.radius(),true);}
    private void hello(ServerPlayer player,int radius,boolean v2){
        if(radius==0){retire(sessions.remove(player.getUUID()));return;}
        if(!generation.settings().enabled()||radius<2)return;
        if(!player.connection.hasChannel(Packets.World.TYPE)||!player.connection.hasChannel(Packets.Fragment.TYPE))return;
        v2&=player.connection.hasChannel(Packets.WorldV2.TYPE)&&player.connection.hasChannel(Packets.Retire.TYPE);
        var old=sessions.get(player.getUUID());
        if(old!=null&&old.level==player.level()&&tick-old.started<100)return;
        if(old==null&&sessions.size()>=generation.settings().maxClients())return;
        boolean local=player.connection.getConnection().isMemoryConnection();
        int serverCap=local?Math.max(radius,generation.settings().radius()):generation.settings().radius();
        var session=new Session(player,StreamRadius.grant(radius,serverCap),radius,tick,sendRate(player),v2,local,
                effectiveNativeSlots(local,v2,LOCAL_FAST_STREAM,LocalColumnBridge.ENABLED),wirePool);
        session.gateable=player.connection.hasChannel(Packets.ViewReady.TYPE);
        LocalColumnBridge.registerSession(session.nonce,session.local);
        if(!DISABLE_COARSE&&session.radius>64&&player.connection.hasChannel(Packets.CoarseOffer.TYPE)&&player.connection.hasChannel(Packets.CoarseFragment.TYPE))
            // Fast mode gives coarse transfers their own slots instead of sharing the native column window.
            session.coarse=new CoarseStream(player,session.nonce,session.radius,coarse,preview,session.budget,global,
                    CoarseStream.FAST?new TransferBudget(wirePool,32,TransferBudget.PLAYER_BYTES):session.window,session.v2);
        sessions.put(player.getUUID(),session);retire(old);sendWorld(session);
    }
    /**
     * Bytes per second a player's stream may send. perPlayerKiB protects a real network link; a singleplayer client
     * shares the server's process through an in-memory connection with no link to protect, and at 1 MiB/s that budget
     * paced its whole LOD intake (~200 columns/s). Such a connection gets farfield.server.localKiB (default 65536)
     * instead, never less than perPlayerKiB. Remote players, including LAN guests, keep perPlayerKiB.
     */
    private int sendRate(ServerPlayer player){
        int perPlayer=generation.settings().perPlayerBytes();
        return player.connection.getConnection().isMemoryConnection()?Math.max(perPlayer,LOCAL_BYTES):perPlayer;
    }
    /** Fragments a local session may send per tick (a column usually fits one); FRAGMENTS_PER_TICK held it to 320 columns/s. */
    private static final int LOCAL_FRAGMENTS_PER_TICK=Math.clamp(Integer.getInteger("farfield.server.localFragmentsPerTick",512),1,1024);
    private static final int LOCAL_BYTES=Math.clamp(Integer.getInteger("farfield.server.localKiB",65536),64,1<<20)*1024;
    private void sendWorld(Session s){
        var identity=generation.identity();
        var world=new Packets.World(s.nonce,identity.server(),identity.world(),identity.epoch(),s.level.dimension().identifier().toString(),
                BiomeManager.obfuscateSeed(s.level.getSeed()),s.level.getMinY(),s.level.getHeight(),s.level.dimensionType().hasSkyLight(),s.radius);
        send(s,s.v2?new Packets.WorldV2(world,NATIVE_SLOTS,TransferBudget.PLAYER_BYTES):world);
        if(s.player.connection.hasChannel(Packets.PreviewInfo.TYPE))send(s,new Packets.PreviewInfo(s.nonce,s.radius<=64?dev.farfield.server.generation.SeedPreviewService.RADIUS_TOO_SMALL:preview.availability(s.level)));
        FarFieldServer.LOGGER.info("FarField stream opened player={} dimension={} radius={} requested={} serverCap={} nonce={}",s.player.getUUID(),s.level.dimension().identifier(),s.radius,s.requested,generation.settings().radius(),s.nonce);
    }
    public void hints(ServerPlayer player,Packets.CacheHints hints){
        var s=sessions.get(player.getUUID());if(s==null||!s.nonce.equals(hints.nonce()))return;
        var pos=player.chunkPosition();int radius=Math.min(NATIVE_LIMIT,s.radius)+1;
        if(Math.abs((long)hints.x()-pos.x())>radius||Math.abs((long)hints.z()-pos.z())>radius)return;
        if(hints.first()){s.known.clear();s.hintsX=hints.x();s.hintsZ=hints.z();s.hintsEnabled=true;s.hintsComplete=false;s.resetScans();}
        if(!s.hintsEnabled||s.hintsX!=hints.x()||s.hintsZ!=hints.z())return;
        long maxKnown=(2L*radius+1L)*(2L*radius+1L);
        for(long key:hints.columns())if(s.known.size()<maxKnown&&Math.abs((long)ChunkPos.getX(key)-pos.x())<=radius&&Math.abs((long)ChunkPos.getZ(key)-pos.z())<=radius)s.known.add(key);
        // Hinted columns move from the missing lane to the cached-validation lane.
        s.resetScans();
        s.hintsComplete=hints.done();
    }
    public void viewReady(ServerPlayer player,Packets.ViewReady packet){
        var s=sessions.get(player.getUUID());if(s!=null&&s.nonce.equals(packet.nonce()))s.readyAccepted=Math.max(s.readyAccepted,packet.accepted());
    }
    /** Every column of the gated order is accepted, nothing is in flight, and the client finished all it accepted. */
    private boolean viewFinished(Session s){
        if(s.readyAccepted<s.accepted||!s.active.isEmpty()||!s.pending.isEmpty()||!s.newlySaved.isEmpty())return false;
        for(long key:s.order)if(!s.sent.containsKey(key)&&!s.retry.containsKey(key)&&!s.known.contains(key)&&!outside(s,key)&&presentForStream(s,key))return false;
        return true;
    }
    public void demand(ServerPlayer player,Packets.ViewDemand packet){
        var s=sessions.get(player.getUUID());if(s!=null&&s.nonce.equals(packet.nonce())&&s.coarse!=null)s.coarse.demand(packet.demand());
    }
    public void detailSources(ServerPlayer player,Packets.DetailSources packet){
        var s=sessions.get(player.getUUID());if(s==null||s.level!=player.level()||!s.nonce.equals(packet.nonce()))return;
        var pos=player.chunkPosition();int radius=Math.min(NATIVE_LIMIT,s.radius)+1;
        s.detailSources.receive(packet.columns(),tick,key->Math.abs((long)ChunkPos.getX(key)-pos.x())<=radius&&Math.abs((long)ChunkPos.getZ(key)-pos.z())<=radius,
                key->eligible(s,key));
    }
    public void receipt(ServerPlayer player,Packets.Receipt receipt){
        var s=sessions.get(player.getUUID());if(s==null||!s.nonce.equals(receipt.nonce()))return;
        var t=s.active.get(receipt.transfer());if(t==null)return;
        if(receipt.result()==0){if(!t.requested){t.requested=true;t.started=tick;}return;}
        if(receipt.result()==1){
            if(t.requested&&t.offset<t.column.data().wireBytes())return;
            if(s.sent.put(t.key,t.column.revision())==null&&!outside(s,t.key))s.sentOrdinary++;
            s.accepted++;
            if(t.invalidated)s.refresh.add(t.key);else s.refresh.remove(t.key);received++;if(!t.requested)cacheHits++;
            if(t.detail){detailReceipts++;if(outside(s,t.key))detailOuterReceipts++;s.detailSources.completed(t.key);}
            if(Boolean.getBoolean("farfield.server.trace"))FarFieldServer.LOGGER.info("FarField stream ack nonce={} x={} z={} revision={} cached={} transferTicks={}",
                    s.nonce,ChunkPos.getX(t.key),ChunkPos.getZ(t.key),t.column.revision(),!t.requested,tick-t.created);
            if(s.radius<=NATIVE_LIMIT)generation.releaseRecentColumn(s.level,ChunkPos.getX(t.key),ChunkPos.getZ(t.key));
        }else {s.retry.put(t.key,tick+(s.local?10:100));if(s.sent.containsKey(t.key))s.refresh.add(t.key);if(s.v2)send(s,new Packets.Retire(s.nonce,t.id,false));}
        s.active.remove(t.id);s.activeByKey.remove(t.key,t);t.lease.close();
        LocalColumnBridge.release(t.column.data().hash());
    }
    public void coarseReceipt(ServerPlayer player,Packets.CoarseReceipt receipt){var s=sessions.get(player.getUUID());if(s!=null&&s.coarse!=null)s.coarse.receipt(receipt);}
    public void tick(){
        tick++;
        if(tick%400==200&&Boolean.getBoolean("farfield.server.trace")){var s=status();s.remove("coarse");FarFieldServer.LOGGER.info("FarField streams status {}",s);}
        coarse.tick();preview.tick();
        if(overflow.getAndSet(false)){
            generation.invalidateAll();
            coarse.invalidateAll();sessions.values().forEach(s->{if(s.coarse!=null)s.coarse.invalidateAll();});
            sessions.values().forEach(s->{s.sent.clear();s.sentOrdinary=0;s.heldNear.clear();s.absent.clear();s.resetScans();s.pending.values().forEach(p->p.invalidated=true);s.active.values().forEach(t->t.invalidated=true);});
            deferred.clear();
        }
        int count=0;
        for(var it=dirty.iterator();it.hasNext()&&count++<8192;){var change=it.next();it.remove();generation.changed(change.level,change.x,change.z);
            coarse.changed(change.level,change.x,change.z);
            deferred.compute(change,(key,previous)->previous==null?ChangeDeadline.start(tick):previous.changed(tick));
            long key=ChunkPos.pack(change.x,change.z);
            for(var s:sessions.values())if(s.level==change.level){
                if(s.coarse!=null)s.coarse.changed(change.x,change.z);
                var t=s.activeByKey.get(key);if(t!=null)t.invalidated=true;
                var pending=s.pending.get(key);if(pending!=null)pending.invalidated=true;
            }
        }
        if(deferred.size()>8192){deferred.clear();sessions.values().forEach(s->{s.sent.clear();s.sentOrdinary=0;s.heldNear.clear();s.resetScans();});}
        for(var it=deferred.entrySet().iterator();it.hasNext();){var entry=it.next();if(entry.getValue().due()>tick)continue;
            Change c=entry.getKey();long key=ChunkPos.pack(c.x,c.z);
            for(var s:sessions.values())if(s.level==c.level){if(s.sent.containsKey(key)){if(HOLD_NEAR_REFRESH&&near(s,key))s.heldNear.hold(key);else s.refresh.add(key);}s.retry.remove(key);}
            changes++;it.remove();}
        sessions.values().removeIf(s->{boolean gone=server.getPlayerList().getPlayer(s.player.getUUID())!=s.player||s.player.level()!=s.level;if(gone)retire(s);return gone;});
        var current=new ArrayList<>(sessions.values());
        if(current.isEmpty())return;
        for(int i=0;i<current.size();i++){
            var s=current.get((cursor+i)%current.size());
            // Rotate which channel consumes the shared token bucket first.
            if(s.coarse!=null&&(tick&1)==0)s.coarse.tick(tick,generation.paused());
            advance(s);
            if(s.coarse!=null&&(tick&1)!=0)s.coarse.tick(tick,generation.paused());
        }
        cursor=(cursor+1)%current.size();
        if(pruneAhead){pruneAhead=false;generation.retainAhead(this::wantedAhead);}
    }
    private void advance(Session s){
        int px=s.player.chunkPosition().x(),pz=s.player.chunkPosition().z();
        int direction=ColumnOrder.direction(s.player.getYRot());
        int nativeRadius=Math.max(2,Math.min(server.getPlayerList().getViewDistance(),s.player.requestedViewDistance()));
        if(VIEW_GATE&&s.gateable&&!s.gateDone&&s.gated&&(tick-s.started>=VIEW_GATE_TIMEOUT_TICKS||viewFinished(s))){
            s.gateDone=true;boolean timedOut=tick-s.started>=VIEW_GATE_TIMEOUT_TICKS;viewGatesEnded++;if(timedOut)viewGatesTimedOut++;
            FarFieldServer.LOGGER.info("FarField view gate ended player={} afterTicks={} timedOut={} accepted={}",s.player.getUUID(),tick-s.started,timedOut,s.accepted);
        }
        boolean gated=VIEW_GATE&&s.gateable&&!s.gateDone;
        if(VIEW_GATE_TRACE&&gated&&s.gated&&(tick-s.started)%200==0){
            int unsent=0;for(long key:s.order)if(!s.sent.containsKey(key)&&!outside(s,key))unsent++;
            FarFieldServer.LOGGER.info("FarField view gate waiting ticks={} accepted={} readyAccepted={} unsent={} order={} active={} pending={}",
                    tick-s.started,s.accepted,s.readyAccepted,unsent,s.order.size(),s.active.size(),s.pending.size());
        }
        if(s.x!=px||s.z!=pz||(gated&&s.direction!=direction)||s.nativeRadius!=nativeRadius||s.gated!=gated){
            if(s.x!=px||s.z!=pz)pruneAhead=true;
            s.x=px;s.z=pz;s.direction=direction;s.nativeRadius=nativeRadius;s.gated=gated;
            int orderRadius=GenerationService.AUTO_GENERATE||GenerationService.FAST_TERRAIN?Math.min(256,s.radius):coarse.activeChunkRadius(s.level,px,pz,s.radius);
            if(gated){
                int gateRadius=Math.max(nativeRadius,Math.min(orderRadius,VIEW_GATE_MAX_RADIUS));
                s.order=ColumnOrder.inView(ColumnOrder.around(px,pz,gateRadius+1,nativeRadius,s.player.getYRot()),px,pz,s.player.getYRot(),VIEW_GATE_HALF_ANGLE,VIEW_GATE_NEAR);
                s.orderSet.clear();s.orderSet.addAll(s.order);
            }else{
                s.order=ColumnOrder.around(px,pz,orderRadius+1,nativeRadius,s.player.getYRot());
                s.orderSet.clear();
            }
            s.ahead.reset();
            s.sent.keySet().removeIf(k->outside(s,k,true));s.retry.keySet().removeIf(k->outside(s,k,true));s.refresh.removeIf(k->outside(s,k,true));s.known.removeIf(k->outside(s,k));s.newlySaved.removeIf(k->outside(s,k,true));s.absent.removeIf(k->outside(s,k,true));
            s.sentOrdinary=(int)s.sent.keySet().stream().filter(k->!outside(s,k)).count();
            s.resetScans();s.settle.reset();
            // Held changes that left the view distance are refreshed now; ones that left the window are dropped.
            s.refresh.addAll(s.heldNear.release(key->near(s,key),key->!outside(s,key,true)&&s.sent.containsKey(key)));
        }
        // The callback only publishes into its own slot. It can complete inline on a verified cache hit.
        for(var it=s.pending.values().iterator();it.hasNext();){var p=it.next();
            boolean outside=outside(s,p.key,p.detail);
            if(outside||p.done&&(p.error!=null||p.invalidated)){
                it.remove();p.subscription.close();if(p.lease!=null)p.lease.close();
                if(p.column!=null)LocalColumnBridge.release(p.column.data().hash());
                if(p.refresh&&!outside)s.refresh.add(p.key);
                if(p.error!=null&&!outside)s.retry.put(p.key,tick+(p.error instanceof GenerationService.UnsavedColumnException?1200:200));
            }
        }
        if(generation.paused())return;
        fillRequests(s);
        int fragments=0;
        var sending=new ArrayList<>(s.active.values());
        for(int index=0;index<sending.size();index++){
            var t=sending.get(Math.floorMod(index+s.sendCursor,sending.size()));
            if(tick-t.started>1200||outside(s,t.key,t.detail)){
                s.retry.put(t.key,tick+100);if(s.sent.containsKey(t.key))s.refresh.add(t.key);s.active.remove(t.id);s.activeByKey.remove(t.key,t);t.lease.close();
                LocalColumnBridge.release(t.column.data().hash());
                if(s.v2)send(s,new Packets.Retire(s.nonce,t.id,false));
            }else if(t.requested)for(int fragment=0;fragment<(s.v2?1:4)&&fragments<(s.local?LOCAL_FRAGMENTS_PER_TICK:FRAGMENTS_PER_TICK)&&t.offset<t.column.data().wireBytes();fragment++){
                int length=Math.min(ColumnCodec.FRAGMENT_BYTES,t.column.data().wireBytes()-t.offset);long now=System.nanoTime();
                if(!s.budget.available(length+128,now)||!global.available(length+128,now))break;
                byte[] part=Arrays.copyOfRange(t.column.data().compressed(),t.offset,t.offset+length);
                send(s,new Packets.Fragment(s.nonce,t.id,t.offset,part));t.offset+=length;t.started=tick;bytes+=length;fragments++;s.budget.take(length+128);global.take(length+128);
            }
        }
        s.sendCursor++;
        int nativeSlots=s.v2?effectiveNativeSlots(s.local,true,LOCAL_FAST_STREAM,LocalColumnBridge.ENABLED):1;
        if(s.active.size()<nativeSlots){
            int wireActive=0;
            if(nativeSlots>NATIVE_SLOTS){
                for(var active:s.active.values())if(!LocalColumnBridge.isLocalToken(active.column.data().hash()))wireActive++;
            }
            for(var it=s.pending.values().iterator();it.hasNext();){
                var p=it.next();if(!p.done||p.error!=null||p.invalidated)continue;
                boolean isLocalToken=LocalColumnBridge.isLocalToken(p.column.data().hash());
                if(!isLocalToken&&nativeSlots>NATIVE_SLOTS&&wireActive>=NATIVE_SLOTS)continue;
                it.remove();var column=p.column;
                if(!p.detail&&s.sent.getOrDefault(p.key,0L)==column.revision()){s.refresh.remove(p.key);p.lease.close();LocalColumnBridge.release(column.data().hash());unchangedRefreshes++;continue;}
                if(!s.local&&isLocalToken){
                    NativeColumn raw=LocalColumnBridge.get(column.data().hash());
                    VersionedColumn encodedColumn=null;
                    if(raw!=null)try{
                        var encoded=ColumnCodec.encode(raw);
                        var nextLease=s.window.acquire(encoded.wireBytes());
                        if(nextLease==null){p.lease.close();LocalColumnBridge.release(column.data().hash());s.retry.put(p.key,tick+2);if(p.refresh)s.refresh.add(p.key);continue;}
                        p.lease.close();p.lease=nextLease;encodedColumn=new VersionedColumn(column.revision(),encoded);
                    }catch(java.io.IOException ignored){}
                    LocalColumnBridge.release(column.data().hash());
                    if(encodedColumn==null){p.lease.close();s.retry.put(p.key,tick+20);if(p.refresh)s.refresh.add(p.key);continue;}
                    column=encodedColumn;
                    isLocalToken=false;
                }
                if(!isLocalToken)wireActive++;
                var transfer=new Transfer(++transfers,p.key,column,tick,p.lease);s.active.put(transfer.id,transfer);s.activeByKey.put(p.key,transfer);
                transfer.detail=p.detail;if(p.detail)detailOffers++;
                send(s,new Packets.Offer(s.nonce,transfer.id,ChunkPos.getX(p.key),ChunkPos.getZ(p.key),column.revision(),column.data().hash(),column.data().rawBytes(),column.data().wireBytes()));
                if(Boolean.getBoolean("farfield.server.trace"))FarFieldServer.LOGGER.info("FarField stream offer nonce={} x={} z={} revision={} requestTicks={} readyTicks={}",
                        s.nonce,ChunkPos.getX(p.key),ChunkPos.getZ(p.key),column.revision(),tick-p.started,tick-p.ready);
                if(s.active.size()>=nativeSlots)break;
            }
        }
        fillRequests(s);
        feedAhead(s);
    }
    /**
     * Real generation ahead of the stream, in the stream's own neighbourhood order, independent of the client's
     * acknowledgements (GenerationService.AHEAD_IN_FLIGHT). The stream later subscribes and finds verified sources.
     */
    private void feedAhead(Session s){
        if(GenerationService.AHEAD_IN_FLIGHT==0||s.ahead.done(s.order))return;
        int share=Math.max(8,GenerationService.AHEAD_IN_FLIGHT/Math.max(1,sessions.size()));
        s.ahead.feed(s.order,key->outside(s,key)||s.known.contains(key)||s.sent.containsKey(key)||s.pending.containsKey(key),
                key->switch(generation.ahead(s.level,ChunkPos.getX(key),ChunkPos.getZ(key))){
                    case COVERED->AheadFeed.Result.COVERED;case QUEUED->AheadFeed.Result.QUEUED;case FULL->AheadFeed.Result.FULL;},
                share,2048);
    }
    private boolean wantedAhead(ServerLevel level,int x,int z){
        long key=ChunkPos.pack(x,z);
        for(var s:sessions.values())if(s.level==level&&!outside(s,key))return true;
        return false;
    }
    private void fillRequests(Session s){
        if(s.sentOrdinary>=s.order.size()&&s.refresh.isEmpty()&&s.newlySaved.isEmpty()&&s.detailSources.size()==0)return;
        int nativeSlots=effectiveNativeSlots(s.local,s.v2,LOCAL_FAST_STREAM,LocalColumnBridge.ENABLED);
        int limit=s.v2?(nativeSlots>NATIVE_SLOTS?nativeSlots:(CoarseStream.FAST?NATIVE_SLOTS:(s.coarse!=null&&s.coarse.waitingForSlot()?3:4))):2;
        int sources=s.v2?(nativeSlots>NATIVE_SLOTS?nativeSlots:(CoarseStream.FAST?NATIVE_SLOTS:4)):2;
        // An inline verified hit may fail byte admission and remove its pending slot immediately.
        // Bound attempts as well as retained slots so a large blocked column cannot spin this tick.
        for(int attempts=0;attempts<sources&&s.pending.size()<sources&&s.window.count()<limit;attempts++){
            // Missing coverage gets two turns, updates one, and old-cache validation one.
            int turn=(int)(s.admissions%4),preferred=s.hintsEnabled?(turn<2?0:turn==2?1:2):(turn==3?0:1);
            // One of four starts can finish a visible group's missing source halo.
            // The other starts retain coverage, edits and old-cache validation fairness.
            Long key=turn==0?s.detailSources.next(tick,k->!outside(s,k,true)&&eligible(s,k)):null;boolean detail=key!=null;
            if(key==null)key=next(s,preferred);if(key==null)key=next(s,0);if(key==null)key=next(s,1);if(key==null)key=next(s,2);
            // With no ordinary work left, a non-hint lane must not pin the
            // admission counter forever and strand a later cache repair.
            if(key==null){key=s.detailSources.next(tick,k->!outside(s,k,true)&&eligible(s,k));detail=key!=null;}
            if(key==null)return;
            boolean refresh=s.sent.containsKey(key);s.refresh.remove(key);s.newlySaved.remove(key);s.admissions++;
            var pending=new Pending(key,refresh,tick);s.pending.put(key,pending);
            pending.detail=detail;if(detail){detailStarts++;if(outside(s,key))detailOuterStarts++;}
            pending.subscription=generation.subscribe(s.level,ChunkPos.getX(key),ChunkPos.getZ(key));
            pending.subscription.future().whenComplete((column,error)->{
                if(sessions.get(s.player.getUUID())!=s||s.pending.get(pending.key)!=pending)return;
                if(error==null){
                    boolean reserved=!CoarseStream.FAST&&s.coarse!=null&&s.coarse.waitingForSlot()&&(s.window.count()>=(s.v2?3:2)
                            ||s.window.bytes()+column.data().wireBytes()+s.coarse.waitingBytes()>TransferBudget.PLAYER_BYTES);
                    pending.lease=reserved?null:s.window.acquire(column.data().wireBytes());
                    if(pending.lease==null){if(pending.detail)detailByteDeferrals++;s.pending.remove(pending.key);s.retry.put(pending.key,tick+2);if(pending.refresh)s.refresh.add(pending.key);return;}
                    pending.column=column;LocalColumnBridge.retain(column.data().hash());
                }
                if(error!=null&&pending.detail)detailReadFailures++;pending.error=error;pending.done=true;pending.ready=tick;
            });
        }
    }
    private boolean presentForStream(Session s,long key){
        if(GenerationService.AUTO_GENERATE||GenerationService.FAST_TERRAIN)return true;
        if(s.absent.contains(key))return false;
        if(coarse.isColumnPresent(s.level,ChunkPos.getX(key),ChunkPos.getZ(key)))return true;
        if(s.absent.size()>524288)s.absent.clear();
        s.absent.add(key);
        return false;
    }
    private Long next(Session s,int lane){
        if(lane==1){
            for(long key:s.refresh)if(!outside(s,key)&&s.sent.containsKey(key)&&eligible(s,key))return key;
            return null;
        }
        // Lane 0: missing columns the client has no cache for; lane 2: hinted columns to validate.
        boolean hinted=lane==2;
        if(!hinted&&!s.newlySaved.isEmpty()){
            for(var it=s.newlySaved.iterator();it.hasNext();){
                long key=it.next();
                if(outside(s,key)||s.sent.containsKey(key)){it.remove();continue;}
                if((!s.gated||s.orderSet.contains(key))&&eligible(s,key)&&settled(s,key)){it.remove();return key;}
            }
        }
        return (hinted?s.hintedScan:s.missingScan).next(s.order,tick,
                key->outside(s,key)||s.sent.containsKey(key)||s.known.contains(key)!=hinted||(!hinted&&!presentForStream(s,key)),
                key->eligible(s,key),key->settled(s,key),STREAM_SETTLE_LOOKAHEAD);
    }
    /** Owner thread. See STREAM_SETTLE_TICKS. */
    private boolean settled(Session s,long key){
        if(STREAM_SETTLE_TICKS==0)return true;
        int x=ChunkPos.getX(key),z=ChunkPos.getZ(key);
        return s.settle.ready(key,tick,()->{
            for(int dz=-1;dz<=1;dz++)for(int dx=-1;dx<=1;dx++){
                if(dx==0&&dz==0)continue;
                long neighbour=ChunkPos.pack(x+dx,z+dz);
                if(!outside(s,neighbour)&&!gatedNeighborExcluded(s.gated,s.orderSet,neighbour)
                        &&!s.sent.containsKey(neighbour)&&!s.known.contains(neighbour)&&!generation.lit(s.level,x+dx,z+dz))return false;
            }
            return true;
        });
    }
    public static boolean gatedNeighborExcluded(boolean gated,Set<Long> orderSet,long neighbour){return gated&&!orderSet.contains(neighbour);}
    private boolean eligible(Session s,long key){return !s.pending.containsKey(key)&&!transferring(s,key)
            &&s.retry.getOrDefault(key,0L)<=tick&&!deferred.containsKey(new Change(s.level,ChunkPos.getX(key),ChunkPos.getZ(key)));}
    private static boolean transferring(Session s,long key){return s.activeByKey.containsKey(key);}
    private static boolean outside(Session s,long key){return outside(s,key,false);}
    /** Inside the player's own (vanilla) view distance, where the client draws real chunks. */
    private static boolean near(Session s,long key){return Math.abs((long)ChunkPos.getX(key)-s.x)<=s.nativeRadius&&Math.abs((long)ChunkPos.getZ(key)-s.z)<=s.nativeRadius;}
    private static boolean outside(Session s,long key,boolean detail){return SourceWindow.outside(ChunkPos.getX(key),ChunkPos.getZ(key),s.x,s.z,s.radius,NATIVE_LIMIT,detail);}
    private static void send(Session s,net.minecraft.network.protocol.common.custom.CustomPacketPayload payload){PacketDistributor.sendToPlayer(s.player,payload);}
    public Map<String,Object> status(){
        long[] samples=Arrays.stream(server.getTickTimesNanos()).filter(n->n>0).sorted().toArray();
        var result=new LinkedHashMap<String,Object>(Map.of("clients",sessions.size(),"transfers",transfers,"nativeCacheAcks",received,"cacheHits",cacheHits,"wireBytes",bytes,"changes",changes,
                "msptMeanMicros",server.getAverageTickTimeNanos()/1000,"msptP95Micros",quantile(samples,.95),"msptP99Micros",quantile(samples,.99),
                "coarse",Map.of("preview",preview.status(),"service",coarse.status(),"players",sessions.values().stream().filter(s->s.coarse!=null).map(s->s.coarse.status()).toList())));
        result.put("unchangedRefreshes",unchangedRefreshes);
        result.put("heldNearRefreshes",sessions.values().stream().mapToInt(s->s.heldNear.size()).sum());
        result.put("settleWaiting",sessions.values().stream().mapToInt(s->s.settle.waiting()).sum());
        result.put("settleWaits",sessions.values().stream().mapToLong(s->s.settle.waits()).sum());
        result.put("settleWaitedTicks",sessions.values().stream().mapToLong(s->s.settle.waitedTicks()).sum());
        result.put("settleTimeouts",sessions.values().stream().mapToLong(s->s.settle.timeouts()).sum());result.put("hintedColumns",sessions.values().stream().mapToInt(s->s.known.size()).sum());
        result.put("detailSourceHints",sessions.values().stream().mapToInt(s->s.detailSources.size()).sum());
        result.put("detailSourceProgress",Map.of("starts",detailStarts,"outerStarts",detailOuterStarts,"outerReceipts",detailOuterReceipts,"readFailures",detailReadFailures,"offers",detailOffers,"receipts",detailReceipts,
                "byteDeferrals",detailByteDeferrals,"requests",sessions.values().stream().map(s->s.detailSources.status()).toList()));
        result.put("wireInFlightBytes",wirePool.used());result.put("wirePeakBytes",wirePool.peak());
        result.put("viewGatesEnded",viewGatesEnded);result.put("viewGatesTimedOut",viewGatesTimedOut);
        result.put("windowSlots",sessions.values().stream().mapToInt(s->s.window.count()).sum());result.put("windowPeakSlots",sessions.values().stream().mapToInt(s->s.window.peakCount()).max().orElse(0));return result;
    }
    private static long quantile(long[] samples,double q){return samples.length==0?0:samples[(int)Math.ceil(q*samples.length)-1]/1000;}
    public Map<ServerPlayer,Integer> subscribers(){
        var result=new LinkedHashMap<ServerPlayer,Integer>();
        for(var session:sessions.values())result.put(session.player,session.radius);
        return Collections.unmodifiableMap(result);
    }
    public dev.farfield.monitor.Pregeneration.Supply supply(ServerPlayer player){
        var s=sessions.get(player.getUUID());if(s==null||s.level!=player.level())return null;
        // The monitor record has fixed display bounds; wider windows and long sessions report them saturated, never invalid.
        var c=s.coarse;return new dev.farfield.monitor.Pregeneration.Supply(s.nonce,s.level.dimension().identifier().toString(),s.radius,
                Math.min(17161,s.sent.size()),Math.min(65536,c==null?0:c.sentNodes()),
                Math.min(32,s.pending.size()+(c==null?0:c.pendingSources())),Math.min(24,s.active.size()+(c==null?0:c.activeTransfers())),
                Math.min(16L*1024*1024,s.window.bytes()+(c!=null&&CoarseStream.FAST?c.wireBytes():0)),c==null?0:Math.max(0,c.unknownProbes()),
                Math.min(65536,c==null?0:c.unknownNodes()),generation.paused());
    }
    private static void retire(Session session){if(session!=null){if(session.coarse!=null)session.coarse.close();for(var pending:session.pending.values()){pending.subscription.close();if(pending.lease!=null)pending.lease.close();if(pending.column!=null)LocalColumnBridge.release(pending.column.data().hash());}session.pending.clear();session.active.values().forEach(t->{t.lease.close();LocalColumnBridge.release(t.column.data().hash());});session.active.clear();session.activeByKey.clear();LocalColumnBridge.unregisterSession(session.nonce);}}
    public void close(){sessions.values().forEach(ServerStreams::retire);sessions.clear();coarse.close();preview.close();dirty.clear();deferred.clear();}
    private record Change(ServerLevel level,int x,int z){
        @Override
        public int hashCode() {
            int h = x * 0x9E3779B9 + z * 0x85EBCA6B;
            h ^= h >>> 16;
            return System.identityHashCode(level) ^ h;
        }
    }
    private static final class Session {
        final ServerPlayer player;final ServerLevel level;final UUID nonce=UUID.randomUUID();final int radius,requested;final long started;final ByteBudget budget;
        /** In-memory (singleplayer) connection: sendRate's local budget and LOCAL_FRAGMENTS_PER_TICK apply. */
        boolean local;
        final Map<Long,Long> sent=new Long2LongOpenHashMap(),retry=new Long2LongOpenHashMap();final Set<Long> refresh=new LinkedHashSet<>(),newlySaved=new LinkedHashSet<>();long admissions;
        /** Changed sent columns inside the view distance, refreshed once they leave it (HOLD_NEAR_REFRESH). */
        final HeldRefreshes heldNear=new HeldRefreshes();
        final Set<Long> known=new LongOpenHashSet();final LongOpenHashSet absent=new LongOpenHashSet();int hintsX,hintsZ;boolean hintsEnabled,hintsComplete;
        final DetailSourceRequests detailSources=new DetailSourceRequests();
        final LinkedHashMap<Long,Pending> pending=new LinkedHashMap<>();
        final LinkedHashMap<Long,Transfer> active=new LinkedHashMap<>();final TransferBudget window;final boolean v2;
        /** The same transfers by column; at most one per column, since a transferring column is never eligible. */
        final Map<Long,Transfer> activeByKey=new Long2ObjectOpenHashMap<>();
        final AheadFeed ahead=new AheadFeed();
        final OrderScan missingScan=new OrderScan(),hintedScan=new OrderScan();
        final StreamSettle settle=new StreamSettle(STREAM_SETTLE_TICKS);
        void resetScans(){missingScan.reset();hintedScan.reset();}
        int x=Integer.MIN_VALUE,z=Integer.MIN_VALUE,direction=-1,nativeRadius=-1,sendCursor,sentOrdinary;List<Long> order=List.of();final Set<Long> orderSet=new LongOpenHashSet();CoarseStream coarse;boolean gated,gateable,gateDone;long accepted,readyAccepted=-1;
        Session(ServerPlayer p,int radius,int requested,long tick,int rate,boolean v2,boolean local,int slots,TransferBudget.Pool pool){player=p;level=p.level();this.radius=radius;this.requested=requested;started=tick;budget=new ByteBudget(rate,System.nanoTime());this.v2=v2;this.local=local;window=new TransferBudget(pool,v2?slots:3,TransferBudget.PLAYER_BYTES);}
    }
    private static final class Pending {
        final long key,started;final boolean refresh;VersionedColumn column;Throwable error;boolean done,invalidated,detail;long ready;
        SharedRequests.Subscription<VersionedColumn> subscription;
        TransferBudget.Lease lease;
        Pending(long key,boolean refresh,long tick){this.key=key;this.refresh=refresh;started=tick;}
    }
    private static final class Transfer {
        final long id,key,created;final VersionedColumn column;final TransferBudget.Lease lease;long started;int offset;boolean requested,invalidated,detail;
        Transfer(long id,long key,VersionedColumn column,long started,TransferBudget.Lease lease){this.id=id;this.key=key;this.column=column;this.started=started;created=started;this.lease=lease;}
    }
}
