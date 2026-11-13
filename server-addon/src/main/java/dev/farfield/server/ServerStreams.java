package dev.farfield.server;

import dev.farfield.server.generation.GenerationService;
import dev.farfield.server.generation.SharedRequests;
import dev.farfield.server.protocol.*;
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
    private static final int NATIVE_LIMIT=GenerationService.FAST_TERRAIN?GenerationService.FAST_NATIVE_RADIUS:64;
    private static final int NATIVE_SLOTS=CoarseStream.FAST?TransferBudget.MAX_SLOTS:TransferBudget.SLOTS,FRAGMENTS_PER_TICK=CoarseStream.FAST?16:4;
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
    private long detailStarts,detailReadFailures,detailOffers,detailReceipts,detailByteDeferrals,detailOuterStarts,detailOuterReceipts;
    private int cursor;
    public ServerStreams(MinecraftServer server,GenerationService generation){this.server=server;this.generation=generation;coarse=new dev.farfield.server.generation.CoarseService(server,generation);preview=new dev.farfield.server.generation.SeedPreviewService(server,generation);global=new ByteBudget(generation.settings().globalBytes(),System.nanoTime());}
    public void changed(ServerLevel level,int x,int z){
        if(dirty.size()<8192)dirty.add(new Change(level,x,z));else overflow.set(true);
    }
    /** A completed save can turn a previously unknown far column into available terrain. */
    public void saved(ServerLevel level,int x,int z){
        coarse.saved(level,x,z);
        for(var session:sessions.values())if(session.level==level&&session.coarse!=null)session.coarse.saved(x,z);
    }
    /** Invalidate the disk fingerprint before an owned save, without cancelling its own coarse preflight. */
    public void trackedSave(ServerLevel level,int x,int z){coarse.saved(level,x,z);}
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
        var session=new Session(player,Math.clamp(radius,2,generation.settings().radius()),tick,sendRate(player),v2,wirePool);
        session.local=player.connection.getConnection().isMemoryConnection();
        if(player.connection.hasChannel(Packets.CoarseOffer.TYPE)&&player.connection.hasChannel(Packets.CoarseFragment.TYPE))
            // Fast mode gives coarse transfers their own slots instead of sharing the native column window.
            session.coarse=new CoarseStream(player,session.nonce,session.radius,coarse,preview,session.budget,global,
                    CoarseStream.FAST?new TransferBudget(wirePool,8,TransferBudget.PLAYER_BYTES):session.window,session.v2);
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
    private static final int LOCAL_FRAGMENTS_PER_TICK=Math.clamp(Integer.getInteger("farfield.server.localFragmentsPerTick",128),1,1024);
    private static final int LOCAL_BYTES=Math.clamp(Integer.getInteger("farfield.server.localKiB",65536),64,1<<20)*1024;
    private void sendWorld(Session s){
        var identity=generation.identity();
        var world=new Packets.World(s.nonce,identity.server(),identity.world(),identity.epoch(),s.level.dimension().identifier().toString(),
                BiomeManager.obfuscateSeed(s.level.getSeed()),s.level.getMinY(),s.level.getHeight(),s.level.dimensionType().hasSkyLight(),s.radius);
        send(s,s.v2?new Packets.WorldV2(world,NATIVE_SLOTS,TransferBudget.PLAYER_BYTES):world);
        if(s.player.connection.hasChannel(Packets.PreviewInfo.TYPE))send(s,new Packets.PreviewInfo(s.nonce,s.radius<=64?dev.farfield.server.generation.SeedPreviewService.RADIUS_TOO_SMALL:preview.availability(s.level)));
        FarFieldServer.LOGGER.info("FarField stream opened player={} dimension={} radius={} nonce={}",s.player.getUUID(),s.level.dimension().identifier(),s.radius,s.nonce);
    }
    public void hints(ServerPlayer player,Packets.CacheHints hints){
        var s=sessions.get(player.getUUID());if(s==null||!s.nonce.equals(hints.nonce()))return;
        var pos=player.chunkPosition();int radius=Math.min(64,s.radius)+1;
        if(Math.abs((long)hints.x()-pos.x())>radius||Math.abs((long)hints.z()-pos.z())>radius)return;
        if(hints.first()){s.known.clear();s.hintsX=hints.x();s.hintsZ=hints.z();s.hintsEnabled=true;s.hintsComplete=false;}
        if(!s.hintsEnabled||s.hintsX!=hints.x()||s.hintsZ!=hints.z())return;
        for(long key:hints.columns())if(s.known.size()<17161&&Math.abs((long)ChunkPos.getX(key)-pos.x())<=radius&&Math.abs((long)ChunkPos.getZ(key)-pos.z())<=radius)s.known.add(key);
        s.hintsComplete=hints.done();
    }
    public void demand(ServerPlayer player,Packets.ViewDemand packet){
        var s=sessions.get(player.getUUID());if(s!=null&&s.nonce.equals(packet.nonce())&&s.coarse!=null)s.coarse.demand(packet.demand());
    }
    public void detailSources(ServerPlayer player,Packets.DetailSources packet){
        var s=sessions.get(player.getUUID());if(s==null||s.level!=player.level()||!s.nonce.equals(packet.nonce()))return;
        var pos=player.chunkPosition();int radius=Math.min(64,s.radius)+1;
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
            if(t.invalidated)s.refresh.add(t.key);else s.refresh.remove(t.key);received++;if(!t.requested)cacheHits++;
            if(t.detail){detailReceipts++;if(outside(s,t.key))detailOuterReceipts++;s.detailSources.completed(t.key);}
            if(Boolean.getBoolean("farfield.server.trace"))FarFieldServer.LOGGER.info("FarField stream ack nonce={} x={} z={} revision={} cached={} transferTicks={}",
                    s.nonce,ChunkPos.getX(t.key),ChunkPos.getZ(t.key),t.column.revision(),!t.requested,tick-t.created);
        }else {s.retry.put(t.key,tick+100);if(s.sent.containsKey(t.key))s.refresh.add(t.key);if(s.v2)send(s,new Packets.Retire(s.nonce,t.id,false));}
        s.active.remove(t.id);t.lease.close();
    }
    public void coarseReceipt(ServerPlayer player,Packets.CoarseReceipt receipt){var s=sessions.get(player.getUUID());if(s!=null&&s.coarse!=null)s.coarse.receipt(receipt);}
    public void tick(){
        tick++;
        coarse.tick();preview.tick();
        if(overflow.getAndSet(false)){
            generation.invalidateAll();
            coarse.invalidateAll();sessions.values().forEach(s->{if(s.coarse!=null)s.coarse.invalidateAll();});
            sessions.values().forEach(s->{s.sent.clear();s.sentOrdinary=0;s.pending.values().forEach(p->p.invalidated=true);s.active.values().forEach(t->t.invalidated=true);});
            deferred.clear();
        }
        int count=0;
        for(var it=dirty.iterator();it.hasNext()&&count++<1024;){var change=it.next();it.remove();generation.changed(change.level,change.x,change.z);
            coarse.changed(change.level,change.x,change.z);
            deferred.compute(change,(key,previous)->previous==null?ChangeDeadline.start(tick):previous.changed(tick));
            long key=ChunkPos.pack(change.x,change.z);
            for(var s:sessions.values())if(s.level==change.level){
                if(s.coarse!=null)s.coarse.changed(change.x,change.z);
                for(var t:s.active.values())if(t.key==key)t.invalidated=true;
                var pending=s.pending.get(key);if(pending!=null)pending.invalidated=true;
            }
        }
        if(deferred.size()>8192){deferred.clear();sessions.values().forEach(s->{s.sent.clear();s.sentOrdinary=0;});}
        for(var it=deferred.entrySet().iterator();it.hasNext();){var entry=it.next();if(entry.getValue().due()>tick)continue;
            Change c=entry.getKey();long key=ChunkPos.pack(c.x,c.z);for(var s:sessions.values())if(s.level==c.level){if(s.sent.containsKey(key))s.refresh.add(key);s.retry.remove(key);}changes++;it.remove();}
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
    }
    private void advance(Session s){
        int px=s.player.chunkPosition().x(),pz=s.player.chunkPosition().z();
        int direction=ColumnOrder.direction(s.player.getYRot());
        int nativeRadius=Math.max(2,Math.min(server.getPlayerList().getViewDistance(),s.player.requestedViewDistance()));
        if(s.x!=px||s.z!=pz||s.direction!=direction||s.nativeRadius!=nativeRadius){
            s.x=px;s.z=pz;s.direction=direction;s.nativeRadius=nativeRadius;
            s.order=ColumnOrder.around(px,pz,Math.min(NATIVE_LIMIT,s.radius)+1,nativeRadius,s.player.getYRot());
            s.sent.keySet().removeIf(k->outside(s,k,true));s.retry.keySet().removeIf(k->outside(s,k,true));s.refresh.removeIf(k->outside(s,k,true));s.known.removeIf(k->outside(s,k));
            s.sentOrdinary=(int)s.sent.keySet().stream().filter(k->!outside(s,k)).count();
        }
        // The callback only publishes into its own slot. It can complete inline on a verified cache hit.
        for(var it=s.pending.values().iterator();it.hasNext();){var p=it.next();
            boolean outside=outside(s,p.key,p.detail);
            if(outside||p.done&&(p.error!=null||p.invalidated)){
                it.remove();p.subscription.close();if(p.lease!=null)p.lease.close();if(p.refresh&&!outside)s.refresh.add(p.key);
                if(p.error!=null&&!outside)s.retry.put(p.key,tick+200);
            }
        }
        if(generation.paused())return;
        fillRequests(s);
        int fragments=0;
        var sending=new ArrayList<>(s.active.values());
        for(int index=0;index<sending.size();index++){
            var t=sending.get(Math.floorMod(index+s.sendCursor,sending.size()));
            if(tick-t.started>1200||outside(s,t.key,t.detail)){
                s.retry.put(t.key,tick+100);if(s.sent.containsKey(t.key))s.refresh.add(t.key);s.active.remove(t.id);t.lease.close();
                if(s.v2)send(s,new Packets.Retire(s.nonce,t.id,false));
            }else if(t.requested)for(int fragment=0;fragment<(s.v2?1:4)&&fragments<(s.local?LOCAL_FRAGMENTS_PER_TICK:FRAGMENTS_PER_TICK)&&t.offset<t.column.data().wireBytes();fragment++){
                int length=Math.min(ColumnCodec.FRAGMENT_BYTES,t.column.data().wireBytes()-t.offset);long now=System.nanoTime();
                if(!s.budget.available(length+128,now)||!global.available(length+128,now))break;
                byte[] part=Arrays.copyOfRange(t.column.data().compressed(),t.offset,t.offset+length);
                send(s,new Packets.Fragment(s.nonce,t.id,t.offset,part));t.offset+=length;t.started=tick;bytes+=length;fragments++;s.budget.take(length+128);global.take(length+128);
            }
        }
        s.sendCursor++;
        if(s.active.size()<(s.v2?NATIVE_SLOTS:1))for(var it=s.pending.values().iterator();it.hasNext();){
            var p=it.next();if(!p.done||p.error!=null||p.invalidated)continue;
            it.remove();var column=p.column;
            if(!p.detail&&s.sent.getOrDefault(p.key,0L)==column.revision()){s.refresh.remove(p.key);p.lease.close();unchangedRefreshes++;continue;}
            var transfer=new Transfer(++transfers,p.key,column,tick,p.lease);s.active.put(transfer.id,transfer);
            transfer.detail=p.detail;if(p.detail)detailOffers++;
            send(s,new Packets.Offer(s.nonce,transfer.id,ChunkPos.getX(p.key),ChunkPos.getZ(p.key),column.revision(),column.data().hash(),column.data().rawBytes(),column.data().wireBytes()));
            if(Boolean.getBoolean("farfield.server.trace"))FarFieldServer.LOGGER.info("FarField stream offer nonce={} x={} z={} revision={} requestTicks={} readyTicks={}",
                    s.nonce,ChunkPos.getX(p.key),ChunkPos.getZ(p.key),column.revision(),tick-p.started,tick-p.ready);
            if(s.active.size()>=(s.v2?NATIVE_SLOTS:1))break;
        }
        fillRequests(s);
    }
    private void fillRequests(Session s){
        if(s.sentOrdinary>=s.order.size()&&s.refresh.isEmpty()&&s.detailSources.size()==0)return;
        int limit=CoarseStream.FAST&&s.v2?NATIVE_SLOTS:s.v2?(s.coarse!=null&&s.coarse.waitingForSlot()?3:4):2,sources=CoarseStream.FAST&&s.v2?NATIVE_SLOTS:s.v2?4:2;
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
            boolean refresh=s.sent.containsKey(key);s.refresh.remove(key);s.admissions++;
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
                    pending.column=column;
                }
                if(error!=null&&pending.detail)detailReadFailures++;pending.error=error;pending.done=true;pending.ready=tick;
            });
        }
    }
    private Long next(Session s,int lane){
        boolean refresh=lane==1;
        for(long key:refresh?s.refresh:s.order){
            if(outside(s,key))continue;
            if(!refresh&&s.known.contains(key)!=(lane==2))continue;
            if(s.sent.containsKey(key)!=refresh||!eligible(s,key))continue;
            return key;
        }
        return null;
    }
    private boolean eligible(Session s,long key){return !s.pending.containsKey(key)&&!transferring(s,key)
            &&s.retry.getOrDefault(key,0L)<=tick&&!deferred.containsKey(new Change(s.level,ChunkPos.getX(key),ChunkPos.getZ(key)));}
    private static boolean transferring(Session s,long key){for(var t:s.active.values())if(t.key==key)return true;return false;}
    private static boolean outside(Session s,long key){return outside(s,key,false);}
    private static boolean outside(Session s,long key,boolean detail){return SourceWindow.outside(ChunkPos.getX(key),ChunkPos.getZ(key),s.x,s.z,s.radius,NATIVE_LIMIT,detail);}
    private static void send(Session s,net.minecraft.network.protocol.common.custom.CustomPacketPayload payload){PacketDistributor.sendToPlayer(s.player,payload);}
    public Map<String,Object> status(){
        long[] samples=Arrays.stream(server.getTickTimesNanos()).filter(n->n>0).sorted().toArray();
        var result=new LinkedHashMap<String,Object>(Map.of("clients",sessions.size(),"transfers",transfers,"nativeCacheAcks",received,"cacheHits",cacheHits,"wireBytes",bytes,"changes",changes,
                "msptMeanMicros",server.getAverageTickTimeNanos()/1000,"msptP95Micros",quantile(samples,.95),"msptP99Micros",quantile(samples,.99),
                "coarse",Map.of("preview",preview.status(),"service",coarse.status(),"players",sessions.values().stream().filter(s->s.coarse!=null).map(s->s.coarse.status()).toList())));
        result.put("unchangedRefreshes",unchangedRefreshes);result.put("hintedColumns",sessions.values().stream().mapToInt(s->s.known.size()).sum());
        result.put("detailSourceHints",sessions.values().stream().mapToInt(s->s.detailSources.size()).sum());
        result.put("detailSourceProgress",Map.of("starts",detailStarts,"outerStarts",detailOuterStarts,"outerReceipts",detailOuterReceipts,"readFailures",detailReadFailures,"offers",detailOffers,"receipts",detailReceipts,
                "byteDeferrals",detailByteDeferrals,"requests",sessions.values().stream().map(s->s.detailSources.status()).toList()));
        result.put("wireInFlightBytes",wirePool.used());result.put("wirePeakBytes",wirePool.peak());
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
        var c=s.coarse;return new dev.farfield.monitor.Pregeneration.Supply(s.nonce,s.level.dimension().identifier().toString(),s.radius,s.sent.size(),c==null?0:c.sentNodes(),
                s.pending.size()+(c==null?0:c.pendingSources()),s.active.size()+(c==null?0:c.activeTransfers()),s.window.bytes()+(c!=null&&CoarseStream.FAST?c.wireBytes():0),c==null?0:c.unknownProbes(),c==null?0:c.unknownNodes(),generation.paused());
    }
    private static void retire(Session session){if(session!=null){if(session.coarse!=null)session.coarse.close();for(var pending:session.pending.values()){pending.subscription.close();if(pending.lease!=null)pending.lease.close();}session.pending.clear();session.active.values().forEach(t->t.lease.close());session.active.clear();}}
    public void close(){sessions.values().forEach(ServerStreams::retire);sessions.clear();coarse.close();preview.close();dirty.clear();deferred.clear();}
    private record Change(ServerLevel level,int x,int z){}
    private static final class Session {
        final ServerPlayer player;final ServerLevel level;final UUID nonce=UUID.randomUUID();final int radius;final long started;final ByteBudget budget;
        /** In-memory (singleplayer) connection: sendRate's local budget and LOCAL_FRAGMENTS_PER_TICK apply. */
        boolean local;
        final Map<Long,Long> sent=new HashMap<>(),retry=new HashMap<>();final Set<Long> refresh=new LinkedHashSet<>();long admissions;
        final Set<Long> known=new HashSet<>();int hintsX,hintsZ;boolean hintsEnabled,hintsComplete;
        final DetailSourceRequests detailSources=new DetailSourceRequests();
        final LinkedHashMap<Long,Pending> pending=new LinkedHashMap<>();
        final LinkedHashMap<Long,Transfer> active=new LinkedHashMap<>();final TransferBudget window;final boolean v2;
        int x=Integer.MIN_VALUE,z=Integer.MIN_VALUE,direction=-1,nativeRadius=-1,sendCursor,sentOrdinary;List<Long> order=List.of();CoarseStream coarse;
        Session(ServerPlayer p,int radius,long tick,int rate,boolean v2,TransferBudget.Pool pool){player=p;level=p.level();this.radius=radius;started=tick;budget=new ByteBudget(rate,System.nanoTime());this.v2=v2;window=new TransferBudget(pool,v2?NATIVE_SLOTS:3,TransferBudget.PLAYER_BYTES);}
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
