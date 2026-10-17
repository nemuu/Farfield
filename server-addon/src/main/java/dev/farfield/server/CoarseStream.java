package dev.farfield.server;

import dev.farfield.server.generation.*;
import dev.farfield.server.protocol.*;
import java.util.*;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.neoforged.neoforge.network.PacketDistributor;

/** Two bounded saved-source slots and one transfer, sharing the native stream's byte budgets. */
final class CoarseStream implements AutoCloseable {
    private final ServerPlayer player;private final UUID nonce;private final int radius;
    private final CoarseService service;private final SeedPreviewService previews;private final ByteBudget budget,global;
    private final TransferBudget window;private final boolean v2;
    private final CoarseReadyQueue ready=new CoarseReadyQueue();
    private final Set<CoarseOrder.Key> sent=new HashSet<>(),previewSent=new HashSet<>();
    private final LinkedHashSet<CoarseOrder.Key> refresh=new LinkedHashSet<>();
    private record Retry(long due,boolean unknown){static final Retry NONE=new Retry(0,false);}
    private final Map<CoarseOrder.Key,Retry> retry=new HashMap<>();
    private final LinkedHashSet<CoarseOrder.Key> order=new LinkedHashSet<>();
    private final LinkedHashSet<CoarseOrder.Key> coverage=new LinkedHashSet<>();
    private final LinkedHashSet<CoarseOrder.Key> partial=new LinkedHashSet<>();
    private int x=Integer.MIN_VALUE,z=Integer.MIN_VALUE,direction=-1,nativeRadius=-1;private long tick,ids,bytes,acks,unknown,errors,admissions,retries;
    private final Map<CoarseOrder.Key,Pending> pending=new LinkedHashMap<>();private Transfer transfer;private boolean closed;
    private SourceDemand demand;private boolean demandChanged;private long lastDemandTick=-100;
    CoarseStream(ServerPlayer player,UUID nonce,int radius,CoarseService service,SeedPreviewService previews,ByteBudget budget,ByteBudget global,TransferBudget window,boolean v2){
        this.player=player;this.nonce=nonce;this.radius=radius;this.service=service;this.previews=previews;this.budget=budget;this.global=global;
        this.window=window;this.v2=v2;
    }
    void changed(int cx,int cz){
        ready.removeIf(k->k.contains(cx,cz));
        // A column can affect only one aligned node at each level. Scanning the
        // entire 2048-radius demand for every arriving column stalls the shared
        // integrated server and competes with client reconstruction.
        for(var key:CoarseOrder.containing(cx,cz)){
            previewSent.remove(key);retry.remove(key);
            if(sent.contains(key)||order.contains(key)||coverage.contains(key))refresh.add(key);
        }
        cancelPending(k->k.contains(cx,cz));
        if(transfer!=null&&transfer.key.contains(cx,cz))transfer.invalidated=true;
    }
    void invalidateAll(){sent.clear();previewSent.clear();refresh.clear();retry.clear();ready.clear();cancelPending(k->true);if(transfer!=null)transfer.invalidated=true;}
    void demand(SourceDemand next){
        if(!next.equals(demand)){
            if(demand==null||demand.preview()!=next.preview()){
                previewSent.clear();retry.entrySet().removeIf(e->e.getValue().unknown);
                if(!next.preview()){
                    cancelPending(k->pending.get(k).preview!=null);
                    if(transfer!=null&&transfer.preview){if(v2)send(new Packets.Retire(nonce,transfer.id,true));transfer.lease.close();transfer=null;}
                }
            }
            // Retain the latest stable zoom even when client/server tick rates differ.
            // Rate-limit rebuilding, never drop the final demand packet.
            demand=next;demandChanged=true;}
    }
    void tick(long tick,boolean paused){
        this.tick=tick;if(closed)return;
        var pos=player.chunkPosition();
        int heading=ColumnOrder.direction(player.getYRot());
        int near=Math.clamp(Math.min(player.level().getServer().getPlayerList().getViewDistance(),player.requestedViewDistance())-2,0,64);
        if(x!=pos.x()||z!=pos.z()||direction!=heading||nativeRadius!=near||demandChanged&&tick-lastDemandTick>=4){
            x=pos.x();z=pos.z();direction=heading;nativeRadius=near;demandChanged=false;lastDemandTick=tick;
            order.clear();order.addAll(CoarseOrder.around(x,z,radius,near,player.getYRot(),demand));
            coverage.clear();coverage.addAll(CoarseOrder.coverage(x,z,radius,near,player.getYRot()));
            cancelPending(k->!demanded(k));
            partial.removeIf(k->k.outside(x,z,radius)||!demanded(k));previewSent.removeIf(k->k.outside(x,z,radius));
            // Zoom/rotation must not retain every historical resolution inside a huge radius.
            sent.removeIf(k->!retained(k));previewSent.removeIf(k->!retained(k));
            refresh.removeIf(k->!retained(k));retry.keySet().removeIf(k->!retained(k));
            ready.removeIf(k->k.outside(x,z,radius)||!demanded(k));
        }
        cancelPending(k->k.outside(x,z,radius));
        if(transfer!=null&&(transfer.key.outside(x,z,radius)||transfer.preview&&!demanded(transfer.key)||tick-transfer.started>1200)){
            if(v2)send(new Packets.Retire(nonce,transfer.id,true));transfer.lease.close();transfer=null;
        }
        if(paused)return;
        if(transfer!=null&&transfer.requested){
            var t=transfer;
            for(int i=0;i<2&&t.offset<t.column.data().wireBytes();i++){
                int n=Math.min(ColumnCodec.FRAGMENT_BYTES,t.column.data().wireBytes()-t.offset);long now=System.nanoTime();
                if(!budget.available(n+128,now)||!global.available(n+128,now))break;
                send(new Packets.CoarseFragment(nonce,t.id,t.offset,Arrays.copyOfRange(t.column.data().compressed(),t.offset,t.offset+n)));
                t.offset+=n;t.started=tick;bytes+=n;budget.take(n+128);global.take(n+128);
            }
        }
        if(transfer!=null)return;
        // A slow root must not block a second, ready subtree. Synchronous cache hits
        // still consume this tick's admission limit, rather than draining an entire cut.
        for(int i=0;i<2&&pending.size()<2&&transfer==null;i++){
            var key=next();if(key==null)break;start(key);
        }
    }
    private void start(CoarseOrder.Key key){
        var p=new Pending(key);pending.put(key,p);p.subscription=service.subscribe(player.level(),key);
        p.subscription.future().whenComplete((result,error)->{
            if(closed||pending.get(key)!=p)return;pending.remove(key);
            if(error!=null){if(error instanceof CoarseBuild.RetryException)retries++;else errors++;retry.put(key,new Retry(this.tick+100,false));return;}
            if(key.outside(x,z,radius)||!demanded(key))return;
            if(!result.complete()){
                unknown++;retry.put(key,new Retry(this.tick+1200,true));send(new Packets.CoarseUnknown(nonce,key.level(),key.x(),key.z(),result.knownChildren()));
                if(key.level()>1)for(int i=0;i<4;i++)if((result.knownChildren()&(1<<i))!=0&&partial.size()<CoarseOrder.MAX_NODES)
                    partial.add(new CoarseOrder.Key(key.level()-1,key.x()*2+(i&1),key.z()*2+(i>>1)));
                if(result.knownChildren()==0&&key.outside(x,z,64)&&previewEnabled()&&!previewSent.contains(key))startPreview(key);
            }else{
                offer(key,result.column(),false);
            }
        });
    }
    private boolean previewEnabled(){return demand!=null&&demand.preview()&&player.connection.hasChannel(Packets.PreviewOffer.TYPE)&&previews.availability(player.level())==SeedPreviewService.READY;}
    private void startPreview(CoarseOrder.Key key){
        var p=new Pending(key);pending.put(key,p);p.preview=previews.subscribe(player.level(),key);
        p.preview.future().whenComplete((column,error)->{
            if(closed||pending.get(key)!=p)return;pending.remove(key);
            if(error!=null){retry.put(key,new Retry(this.tick+100,true));return;}
            if(previewEnabled()&&demanded(key)&&!key.outside(x,z,radius))offer(key,column,true);
        });
    }
    private void offer(CoarseOrder.Key key,VersionedColumn column,boolean preview){
        // The completed source is already cached. Do not retain an unbudgeted second
        // payload or overwrite the active transfer; retry from cache after its receipt.
        if(transfer!=null){ready.offer(key,column.data().wireBytes());retry.put(key,new Retry(this.tick+2,preview));return;}
        var lease=window.acquire(column.data().wireBytes());
        if(lease==null){ready.offer(key,column.data().wireBytes());retry.put(key,new Retry(this.tick+2,preview));return;}
        if(!preview)retry.remove(key);transfer=new Transfer(++ids,key,column,this.tick,lease,preview);
        var packet=new Packets.CoarseOffer(nonce,transfer.id,key.level(),key.x(),key.z(),column.revision(),column.data().hash(),column.data().rawBytes(),column.data().wireBytes());
        send(preview?new Packets.PreviewOffer(packet):packet);
        if(Boolean.getBoolean("farfield.server.trace"))FarFieldServer.LOGGER.info("FarField coarse offer preview={} nonce={} level={} x={} z={} revision={} bytes={}",preview,nonce,key.level(),key.x(),key.z(),column.revision(),column.data().wireBytes());
    }
    private CoarseOrder.Key next(){
        var completed=ready.poll(k->!pending.containsKey(k)&&retry.getOrDefault(k,Retry.NONE).due<=tick);
        if(completed!=null)return completed;
        if(!ready.canStart(pending.size()))return null;
        // Reserve most cold-start admissions for coverage. Details and edits keep
        // explicit turns even when a distant saved-source search is still incomplete.
        var queues=switch(CoarseOrder.lane(admissions)){
            case 0 -> List.of(coverage,partial,refresh,order);
            case 1 -> List.of(order,refresh,partial,coverage);
            case 2 -> List.of(partial,coverage,refresh,order);
            default -> List.of(refresh,coverage,partial,order);
        };
        for(var queue:queues){
            var key=CoarseOrder.next(queue,k->!pending.containsKey(k)&&!k.outside(x,z,radius)&&(!sent.contains(k)||refresh.contains(k))&&retry.getOrDefault(k,Retry.NONE).due<=tick);
            if(key!=null){admissions++;return key;}
        }
        return null;
    }
    private boolean demanded(CoarseOrder.Key key){
        for(var next=key;;next=next.parent()){if(order.contains(next)||coverage.contains(next))return true;if(next.level()==CoarseColumn.MAX_LEVEL)return false;}
    }
    private boolean retained(CoarseOrder.Key key){return order.contains(key)||coverage.contains(key)||partial.contains(key);}
    private void cancelPending(java.util.function.Predicate<CoarseOrder.Key> predicate){
        var cancelled=new ArrayList<Pending>();
        for(var it=pending.entrySet().iterator();it.hasNext();){var entry=it.next();if(predicate.test(entry.getKey())){cancelled.add(entry.getValue());it.remove();}}
        cancelled.forEach(Pending::close);
    }
    void receipt(Packets.CoarseReceipt receipt){
        var t=transfer;if(closed||!nonce.equals(receipt.nonce())||t==null||t.id!=receipt.transfer())return;
        if(receipt.result()==0){t.requested=true;t.started=tick;return;}
        if(receipt.result()==1){
            if(t.requested&&t.offset!=t.column.data().wireBytes())return;
            if(t.preview){if(!t.invalidated)previewSent.add(t.key);retry.put(t.key,new Retry(t.invalidated?tick:tick+1200,true));}
            else{sent.add(t.key);acks++;if(t.invalidated)refresh.add(t.key);else refresh.remove(t.key);}
        }else retry.put(t.key,new Retry(tick+100,false));
        t.lease.close();transfer=null;
    }
    private void send(CustomPacketPayload value){PacketDistributor.sendToPlayer(player,value);}
    Map<String,Object> status(){
        var result=new LinkedHashMap<String,Object>(Map.of("previewSent",previewSent.size(),"sent",sent.size(),"bytes",bytes,"acks",acks,"unknown",unknown,"errors",errors,"pending",pending.size(),"transfer",transfer!=null,"retries",retries));
        result.put("coverageDemand",coverage.size());result.put("detailDemand",order.size());
        var levels=new TreeMap<Integer,Integer>();int covered=0;
        for(var key:sent){levels.merge(key.level(),1,Integer::sum);if(coverage.contains(key))covered++;}
        result.put("sentByLevel",levels);result.put("coverageAcknowledged",covered);return result;
    }
    boolean waitingForSlot(){return ready.waitingBytes()>0;}
    int waitingBytes(){return ready.waitingBytes();}
    int sentNodes(){return sent.size();}
    int pendingSources(){return pending.size();}
    int activeTransfers(){return transfer==null?0:1;}
    long unknownProbes(){return unknown;}
    int unknownNodes(){int count=0;for(var entry:retry.values())if(entry.unknown)count++;return count;}
    public void close(){closed=true;ready.clear();cancelPending(k->true);if(transfer!=null)transfer.lease.close();transfer=null;}
    private static final class Pending {final CoarseOrder.Key key;SharedRequests.Subscription<CoarseBuild.Result> subscription;SharedRequests.Subscription<VersionedColumn> preview;Pending(CoarseOrder.Key key){this.key=key;}void close(){if(subscription!=null)subscription.close();if(preview!=null)preview.close();}}
    private static final class Transfer {
        final long id;final CoarseOrder.Key key;final VersionedColumn column;final TransferBudget.Lease lease;long started;int offset;boolean requested,invalidated;final boolean preview;
        Transfer(long id,CoarseOrder.Key key,VersionedColumn column,long tick,TransferBudget.Lease lease,boolean preview){this.preview=preview;this.id=id;this.key=key;this.column=column;started=tick;this.lease=lease;}
    }
}
