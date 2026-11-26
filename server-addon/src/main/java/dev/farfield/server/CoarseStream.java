package dev.farfield.server;

import dev.farfield.server.generation.*;
import dev.farfield.server.protocol.*;
import java.util.*;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.neoforged.neoforge.network.PacketDistributor;

/**
 * Fast supply defaults on, preserving fastload11's separate coarse/native windows.
 * Explicit farfield.server.fastPreview=false uses three shared coarse transfers,
 * leaving one native-source slot. All paths retain byte and memory budgets.
 */
final class CoarseStream implements AutoCloseable {
    static final boolean FAST=dev.farfield.server.FastDefaults.supply();
    private static final int MAX_TRANSFERS=FAST?32:3,MAX_PENDING=FAST?32:2,READY_CAPACITY=FAST?64:8;
    /** Without fastPreview, estimates fill only beyond the radius where real terrain is generated automatically. */
    private static final int PREVIEW_MIN_RADIUS=FAST?0:64;
    /** Fast mode estimates a missing fine node through its ancestor at this level: one sample set covers 16 or 64 fine nodes. */
    private static final int PREVIEW_MIN_LEVEL=FAST?Math.clamp(Integer.getInteger("farfield.server.previewLevel",3),1,CoarseColumn.MAX_LEVEL):1;
    /**
     * farfield.server.previewChain (default on): a preview target also gets every coarser unsent preview above it. The
     * client splits a node only once each child has arrived, so a skipped level kept the top-level estimate on screen.
     */
    private static final boolean PREVIEW_CHAIN=FAST&&dev.farfield.server.FastDefaults.enabled("farfield.server.previewChain");
    /**
     * farfield.server.previewViewFirst (default on): admissions prefer nodes inside the camera's view cone in every
     * lane; one admission in four keeps the plain order, so the surroundings still fill for a turning player. Coverage
     * was omnidirectional and took half the admissions: most of the first minute of estimates went to level-7 nodes
     * outside the view while the visible area waited at 128-block cells.
     */
    private static final boolean VIEW_FIRST=FAST&&dev.farfield.server.FastDefaults.enabled("farfield.server.previewViewFirst");
    /** The square, in chunks around the player, that native columns cover; as in ServerStreams. */
    private static final int NATIVE_LIMIT=GenerationService.FAST_TERRAIN?GenerationService.FAST_NATIVE_RADIUS:StreamRadius.MAX;
    /**
     * Fast mode first estimates the ancestor at this coarser level (0: off), so an area is covered within a few
     * estimates and then refined at PREVIEW_MIN_LEVEL; the client keeps the coarse estimate until its subtree is ready.
     */
    private static final int PREVIEW_COARSE_LEVEL=FAST?Math.clamp(Integer.getInteger("farfield.server.previewCoarseLevel",5),0,CoarseColumn.MAX_LEVEL):0;
    /**
     * With fast terrain, nodes up to this level beyond the native ring and within farfield.server.fastCoarseRadius
     * chunks (default 0: off) are built from fast-terrain columns as real coarse terrain instead of waiting for saved
     * chunks. Measured at 128 chunks: neutral for coverage and frames, but few of the built nodes replace the seed
     * estimates on screen within three minutes, since an estimate stays until real terrain covers its whole subtree.
     */
    private static final boolean NEAR_COARSE=FAST&&GenerationService.FAST_TERRAIN&&dev.farfield.server.FastDefaults.enabled("farfield.server.nearCoarse");
    private static final int FAST_COARSE_LEVEL=Math.clamp(Integer.getInteger("farfield.server.fastCoarseLevel",3),0,CoarseColumn.MAX_LEVEL),
            FAST_COARSE_RADIUS=Math.clamp(Integer.getInteger("farfield.server.fastCoarseRadius",FAST?2048:0),0,2048),
            // L1 FastTerrain coverage bridges vanilla visibility and the raw-column ring; explicit minimum levels still win.
            FAST_COARSE_MIN_LEVEL=Math.clamp(Integer.getInteger("farfield.server.fastCoarseMinLevel",NEAR_COARSE?1:2),1,CoarseColumn.MAX_LEVEL),
            // Estimate builds wait on fast-terrain workers; their own slots keep saved builds and seed previews flowing.
            MAX_ESTIMATES=2;
    /** Ancestor estimates requested for missing demanded nodes; demanded on their own behalf. */
    private final Set<CoarseOrder.Key> previewTargets=new HashSet<>();
    private final ServerPlayer player;private final UUID nonce;private final int radius;
    private final CoarseService service;private final SeedPreviewService previews;private final ByteBudget budget,global;
    private final TransferBudget window;private final boolean v2;
    private final CoarseReadyQueue ready=new CoarseReadyQueue(READY_CAPACITY);
    private final CoarseReadyQueue previewReady=new CoarseReadyQueue(READY_CAPACITY);
    private final CoarseProbeBudget probeBudget=new CoarseProbeBudget();
    private final Set<CoarseOrder.Key> sent=new HashSet<>(),previewSent=new HashSet<>();
    private final LinkedHashSet<CoarseOrder.Key> refresh=new LinkedHashSet<>();
    private record Retry(long due,boolean unknown){static final Retry NONE=new Retry(0,false);}
    private final Map<CoarseOrder.Key,Retry> retry=new HashMap<>();
    private final LinkedHashSet<CoarseOrder.Key> order=new LinkedHashSet<>();
    private final LinkedHashSet<CoarseOrder.Key> coverage=new LinkedHashSet<>();
    private final LinkedHashSet<CoarseOrder.Key> fastDelivered=new LinkedHashSet<>();
    private long nextFastPlanTick;private int fastPlanDistance;
    private final LinkedHashSet<CoarseOrder.Key> fastCoverage=new LinkedHashSet<>();
    private final LinkedHashSet<CoarseOrder.Key> bootstrap=new LinkedHashSet<>();
    private final LinkedHashSet<CoarseOrder.Key> partial=new LinkedHashSet<>();
    /** View-first subsets of order and coverage in their own ranking, rebuilt with them. */
    private final LinkedHashSet<CoarseOrder.Key> orderFacing=new LinkedHashSet<>(),coverageFacing=new LinkedHashSet<>();
    private SourceDemand.Projection view;
    private int x=Integer.MIN_VALUE,z=Integer.MIN_VALUE,direction=-1,nativeRadius=-1;private long tick,ids,bytes,acks,unknown,errors,admissions,retries,deferred;
    private final Map<CoarseOrder.Key,Pending> pending=new LinkedHashMap<>();
    /** Seed estimates for nodes whose fast-terrain build is pending under the same key. */
    private final Map<CoarseOrder.Key,Pending> building=new LinkedHashMap<>();
    /** Fast-terrain builds, outside the MAX_PENDING slots. */
    private final Map<CoarseOrder.Key,Pending> estimating=new LinkedHashMap<>();
    private boolean busy(CoarseOrder.Key key){return pending.containsKey(key)||estimating.containsKey(key);}
    private final LinkedHashMap<Long,Transfer> transfers=new LinkedHashMap<>();private boolean closed;
    private SourceDemand demand;private boolean demandChanged;private long lastDemandTick=-100;
    CoarseStream(ServerPlayer player,UUID nonce,int radius,CoarseService service,SeedPreviewService previews,ByteBudget budget,ByteBudget global,TransferBudget window,boolean v2){
        this.player=player;this.nonce=nonce;this.radius=radius;this.service=service;this.previews=previews;this.budget=budget;this.global=global;
        this.window=window;this.v2=v2;
    }
    void changed(int cx,int cz){changed(cx,cz,false);}
    void saved(int cx,int cz){changed(cx,cz,true);}
    private void changed(int cx,int cz,boolean saved){
        previewReady.removeIf(k->k.contains(cx,cz));
        // A column can affect only one aligned node at each level. Scanning the
        // entire 2048-radius demand for every arriving column stalls the shared
        // integrated server and competes with client reconstruction.
        for(var key:CoarseOrder.containing(cx,cz)){
            // Lighting/block changes do not create saved source. Preserve a
            // negative result until a completed save, then wake within one second.
            previewSent.remove(key);var previous=retry.getOrDefault(key,Retry.NONE);
            if(previous.unknown)retry.put(key,new Retry(CoarseProbeBudget.changedRetry(tick,previous.due,saved),true));
            else if(saved&&sent.contains(key)){
                if(refresh.add(key)||previous.due<=tick){
                    retry.put(key,new Retry(tick+40,false));
                }
            }
        }
        if(saved)for(var t:transfers.values())if(t.key.contains(cx,cz))t.invalidated=true;
    }
    void invalidateAll(){sent.clear();fastDelivered.clear();fastCoverage.clear();fastPlanDistance=0;nextFastPlanTick=tick;previewSent.clear();previewTargets.clear();refresh.clear();retry.clear();ready.clear();previewReady.clear();cancelPending(k->true);for(var t:transfers.values())t.invalidated=true;}
    void demand(SourceDemand next){
        if(!next.equals(demand)){
            if(demand==null||demand.preview()!=next.preview()){
                previewSent.clear();previewReady.clear();retry.entrySet().removeIf(e->e.getValue().unknown);
                if(!next.preview()){
                    for(var queue:List.of(pending,building,estimating))for(var it=queue.values().iterator();it.hasNext();){var p=it.next();if(p.preview!=null){it.remove();p.close();}}
                    retireTransfers(t->t.preview);
                }
            }
            // Retain the latest stable zoom even when client/server tick rates differ.
            // Rate-limit rebuilding, never drop the final demand packet.
            demand=next;demandChanged=true;}
    }
    private void retireTransfers(java.util.function.Predicate<Transfer> retire){
        for(var it=transfers.values().iterator();it.hasNext();){
            var t=it.next();if(!retire.test(t))continue;
            if(v2)send(new Packets.Retire(nonce,t.id,true));t.lease.close();it.remove();
        }
    }
    void tick(long tick,boolean paused){
        this.tick=tick;if(closed)return;
        if(radius<=NATIVE_LIMIT&&!previewEnabled())return;
        var pos=player.chunkPosition();
        int heading=ColumnOrder.direction(player.getYRot());
        int near=Math.clamp(Math.min(player.level().getServer().getPlayerList().getViewDistance(),player.requestedViewDistance())-2,0,64);
        int orderNear=!NEAR_COARSE&&radius>NATIVE_LIMIT?Math.min(NATIVE_LIMIT,radius):near;
        if(x!=pos.x()||z!=pos.z()||direction!=heading||nativeRadius!=near||demandChanged&&tick-lastDemandTick>=4){
            if(x!=pos.x()||z!=pos.z()||nativeRadius!=near)fastPlanDistance=0;
            x=pos.x();z=pos.z();direction=heading;nativeRadius=near;demandChanged=false;lastDemandTick=tick;
            fastCoverage.clear();if(GenerationService.FAST_TERRAIN&&FAST_COARSE_LEVEL>=1&&FAST_COARSE_MIN_LEVEL<=2)fastCoverage.addAll(fastPlan(fastPlanDistance));fastCoverage.removeIf(k->!estimated(k));
            bootstrap.clear();bootstrap.addAll(CoarseOrder.bootstrap(x,z,radius,orderNear,player.getYRot()));
            var effectiveDemand=demand==null?null:new SourceDemand(
                    demand.visibleRadius(),
                    Math.max(demand.focalPixels(),demand.lodPixels()*24f),
                    demand.aspect(),demand.viewportHeight(),demand.lodPixels(),demand.yaw(),demand.preview());
            var targetOrder=new LinkedHashSet<CoarseOrder.Key>(CoarseOrder.around(x,z,radius,orderNear,player.getYRot(),effectiveDemand));
            if(radius>orderNear)targetOrder.addAll(CoarseOrder.around(x,z,Math.min(radius,256),orderNear,player.getYRot(),null));
            var chain=expandRefinementChain(targetOrder,bootstrap,x,z,radius,orderNear,player.getYRot());
            order.clear();order.addAll(chain);
            coverage.clear();
            for(var k:chain)if(k.level()>=2)coverage.add(k);
            for(var k:CoarseOrder.coverage(x,z,radius,orderNear,player.getYRot()))if(!bootstrap.contains(k)&&coverage.size()<CoarseOrder.MAX_NODES)coverage.add(k);
            orderFacing.clear();coverageFacing.clear();view=VIEW_FIRST&&effectiveDemand!=null?effectiveDemand.project(1):null;
            if(view!=null){
                for(var k:order)if(view.facing(k.level()<CoarseColumn.MAX_LEVEL?k.parent():k,x,z))orderFacing.add(k);
                for(var k:coverage)if(view.facing(k.level()<CoarseColumn.MAX_LEVEL?k.parent():k,x,z))coverageFacing.add(k);
            }
            cancelPending(k->!demanded(k));
            previewTargets.removeIf(k->k.outside(x,z,radius));
            partial.removeIf(k->k.outside(x,z,radius)||!demanded(k));previewSent.removeIf(k->k.outside(x,z,radius));
            // Zoom/rotation must not retain every historical resolution inside a huge radius.
            sent.removeIf(k->!retained(k));previewSent.removeIf(k->!retained(k));
            refresh.removeIf(k->!retained(k));retry.keySet().removeIf(k->!retained(k));
            ready.removeIf(k->k.outside(x,z,radius)||!demanded(k));
            previewReady.removeIf(k->k.outside(x,z,radius)||!demanded(k));
        }
        cancelPending(k->k.outside(x,z,radius));
        retireTransfers(t->t.key.outside(x,z,radius)||t.preview&&!demanded(t.key)||tick-t.started>1200);
        if(paused)return;
        if(GenerationService.FAST_TERRAIN&&FAST_COARSE_LEVEL>=1&&FAST_COARSE_MIN_LEVEL<=2&&tick>=nextFastPlanTick&&fastCoverage.stream().allMatch(sent::contains)){
            // Retire fully acknowledged inner rings. A bounded delivered history
            // must not make a large view restart at the player after 32768 tiles.
            for(var key:fastCoverage)fastPlanDistance=Math.max(fastPlanDistance,(int)nearest(key));
            fastDelivered.removeIf(k->k.outside(x,z,radius));fastCoverage.clear();fastCoverage.addAll(fastPlan(fastPlanDistance));fastCoverage.removeIf(k->!estimated(k));
            nextFastPlanTick=tick+(fastCoverage.isEmpty()?100:1);
        }
        for(var t:transfers.values()){
            if(!t.requested)continue;
            for(int i=0;i<(FAST?16:8)&&t.offset<t.column.data().wireBytes();i++){
                int n=Math.min(ColumnCodec.FRAGMENT_BYTES,t.column.data().wireBytes()-t.offset);long now=System.nanoTime();
                if(!budget.available(n+128,now)||!global.available(n+128,now))break;
                send(new Packets.CoarseFragment(nonce,t.id,t.offset,Arrays.copyOfRange(t.column.data().compressed(),t.offset,t.offset+n)));
                t.offset+=n;t.started=tick;bytes+=n;budget.take(n+128);global.take(n+128);
            }
        }
        // Source preparation can overlap an acknowledged/fragmenting transfer.
        // The ready queue and shared byte/slot leases bound every retained payload.
        // A slow root must not block a second, ready subtree. Synchronous cache hits
        // still consume this tick's admission limit, rather than draining an entire cut.
        while(previewEnabled()&&transfers.size()<MAX_TRANSFERS&&pending.size()<MAX_PENDING){
            var pKey=previewReady.poll(k->!busy(k)&&!inTransfer(k)&&retry.getOrDefault(k,Retry.NONE).due<=tick);
            if(pKey==null)break;
            startPreview(pKey);
        }
        int admitLimit=probeBudget.limit(tick,FAST);
        if(FAST&&player.connection.getConnection().isMemoryConnection())admitLimit=Math.max(admitLimit,32);
        for(int i=0;i<admitLimit&&pending.size()<MAX_PENDING;i++){
            var key=next();if(key==null)break;probeBudget.admitted(tick,FAST);start(key);
        }
    }
    private void start(CoarseOrder.Key key){
        boolean estimate=estimated(key)&&estimating.size()<MAX_ESTIMATES;var into=estimate?estimating:pending;
        var p=new Pending(key);into.put(key,p);p.subscription=service.subscribe(player.level(),key,estimate,!estimate&&CoarseOrder.bootstrapOnly(key,bootstrap,order,coverage,partial));
        // A seed estimate fills this node while its fast-terrain build runs, so a coarse ancestor can split around it.
        if(estimate&&previewEnabled()){
            var target=key;while(target.level()<PREVIEW_MIN_LEVEL)target=target.parent();
            if(!previewSent.contains(target)&&!building.containsKey(target)&&!inTransfer(target)&&previewTargets.size()<CoarseOrder.MAX_NODES){
                if(target!=key)previewTargets.add(target);startPreview(target,building);
            }
        }
        p.subscription.future().whenComplete((result,error)->{
            if(closed||into.get(key)!=p)return;into.remove(key);
            if(error instanceof CoarseService.SourceDeferredException){deferred++;retry.put(key,new Retry(this.tick+100,true));return;}
            if(error!=null){if(error instanceof CoarseBuild.RetryException)retries++;else errors++;retry.put(key,new Retry(this.tick+100,false));return;}
            if(key.outside(x,z,radius)||!demanded(key))return;
            if(!result.complete()){
                unknown++;retry.put(key,new Retry(this.tick+100,true));send(new Packets.CoarseUnknown(nonce,key.level(),key.x(),key.z(),result.knownChildren()));
                if(key.level()>1)for(int i=0;i<4;i++){
                    var child=new CoarseOrder.Key(key.level()-1,key.x()*2+(i&1),key.z()*2+(i>>1));
                    if((result.knownChildren()&(1<<i))!=0){
                        if(!sent.contains(child)&&partial.size()<CoarseOrder.MAX_NODES)partial.add(child);
                    }else{
                        retry.put(child,new Retry(this.tick+100,true));
                        if(result.knownChildren()!=0&&previewEnabled()&&!child.outside(x,z,radius)&&child.outside(x,z,PREVIEW_MIN_RADIUS)){
                            if(!previewSent.contains(child)&&!busy(child)&&!inTransfer(child)&&previewTargets.size()<CoarseOrder.MAX_NODES){
                                previewTargets.add(child);startPreview(child);
                            }
                        }
                    }
                }
                if(result.knownChildren()==0&&key.outside(x,z,PREVIEW_MIN_RADIUS)&&previewEnabled()){
                    var target=key;while(target.level()<PREVIEW_MIN_LEVEL&&nearest(target.parent())>NATIVE_LIMIT)target=target.parent();
                    if(PREVIEW_CHAIN){
                        // An ancestor reaching into the native square stays incomplete as real terrain: vanilla owns its
                        // centre, so the client would keep that coarse estimate on screen next to the player.
                        for(var coarse=target;coarse.level()<CoarseColumn.MAX_LEVEL;){
                            coarse=coarse.parent();
                            if(nearest(coarse)<=NATIVE_LIMIT)break;
                            if(!previewSent.contains(coarse)&&!busy(coarse)&&!inTransfer(coarse)&&previewTargets.size()<CoarseOrder.MAX_NODES){
                                previewTargets.add(coarse);startPreview(coarse);
                            }
                        }
                    }else if(PREVIEW_COARSE_LEVEL>target.level()){
                        var coarse=target;while(coarse.level()<PREVIEW_COARSE_LEVEL)coarse=coarse.parent();
                        if(!previewSent.contains(coarse)&&!busy(coarse)&&!inTransfer(coarse)&&previewTargets.size()<CoarseOrder.MAX_NODES){
                            previewTargets.add(coarse);startPreview(coarse);
                        }
                    }
                    if(target!=key){if(previewTargets.size()>=CoarseOrder.MAX_NODES)return;previewTargets.add(target);}
                    if(!previewSent.contains(target)&&!busy(target)&&!inTransfer(target))startPreview(target);
                }
            }else{
                offer(key,result.column(),false);
            }
        });
    }
    /** Chebyshev chunk distance from the player to the nearest column of the node. */
    private long nearest(CoarseOrder.Key key){
        long span=1L<<key.level(),minX=key.x()*span,minZ=key.z()*span;
        long dx=Math.max(0,Math.max(minX-x,x-(minX+span-1))),dz=Math.max(0,Math.max(minZ-z,z-(minZ+span-1)));
        return Math.max(dx,dz);
    }
    private List<CoarseOrder.Key> fastPlan(int minimumDistance){
        int requested=Math.min(radius,FAST_COARSE_RADIUS);
        return NEAR_COARSE&&FAST_COARSE_MIN_LEVEL<=1
                ?CoarseSupplyPlan.withNear(x,z,requested,Math.min(64,nativeRadius+2),NATIVE_LIMIT,player.getYRot(),fastDelivered,minimumDistance)
                :CoarseSupplyPlan.around(x,z,requested,NATIVE_LIMIT,player.getYRot(),fastDelivered,minimumDistance);
    }
    private boolean estimated(CoarseOrder.Key key){
        if(!GenerationService.FAST_TERRAIN||key.level()>FAST_COARSE_LEVEL||key.level()<FAST_COARSE_MIN_LEVEL)return false;
        int covered=key.level()==1&&NEAR_COARSE?Math.min(64,nativeRadius+2):GenerationService.FAST_NATIVE_RADIUS;
        return CoarseSupplyPlan.eligible(key,x,z,covered,Math.min(radius,FAST_COARSE_RADIUS));
    }
    private boolean previewEnabled(){return demand!=null&&demand.preview()&&player.connection.hasChannel(Packets.PreviewOffer.TYPE)&&previews.availability(player.level())==SeedPreviewService.READY;}
    private void startPreview(CoarseOrder.Key key){startPreview(key,pending);}
    /** into: the pending map, or the separate map of estimates shown while a node's fast-terrain build runs. */
    private void startPreview(CoarseOrder.Key key,Map<CoarseOrder.Key,Pending> into){
        var p=new Pending(key);into.put(key,p);p.preview=previews.subscribe(player.level(),key);
        p.preview.future().whenComplete((column,error)->{
            if(closed||into.get(key)!=p)return;into.remove(key);
            if(error!=null){retry.put(key,new Retry(this.tick+100,true));return;}
            if(previewEnabled()&&demanded(key)&&!key.outside(x,z,radius))offer(key,column,true);
        });
    }
    private void offer(CoarseOrder.Key key,VersionedColumn column,boolean preview){
        // The completed source is already cached. Do not retain an unbudgeted second
        // payload or exceed the transfer slots; retry from cache after a receipt.
        var targetQueue=preview?previewReady:ready;
        if(transfers.size()>=MAX_TRANSFERS){targetQueue.offer(key,column.data().wireBytes());retry.put(key,new Retry(this.tick+2,preview));return;}
        var lease=window.acquire(column.data().wireBytes());
        if(lease==null){targetQueue.offer(key,column.data().wireBytes());retry.put(key,new Retry(this.tick+2,preview));return;}
        if(!preview)retry.remove(key);var transfer=new Transfer(++ids,key,column,this.tick,lease,preview);transfers.put(transfer.id,transfer);
        var packet=new Packets.CoarseOffer(nonce,transfer.id,key.level(),key.x(),key.z(),column.revision(),column.data().hash(),column.data().rawBytes(),column.data().wireBytes());
        send(preview?new Packets.PreviewOffer(packet):packet);
        if(Boolean.getBoolean("farfield.server.trace"))FarFieldServer.LOGGER.info("FarField coarse offer preview={} nonce={} level={} x={} z={} revision={} bytes={}",preview,nonce,key.level(),key.x(),key.z(),column.revision(),column.data().wireBytes());
    }
    private record ChainRanked(CoarseOrder.Key key,long band,long parentDistance,double priority){}
    private static boolean insideNear(CoarseOrder.Key key,int x,int z,int near){
        return key.minX()>=x-(long)near&&key.minX()+key.span()-1<=x+(long)near
                &&key.minZ()>=z-(long)near&&key.minZ()+key.span()-1<=z+(long)near;
    }
    private static double chainPriority(CoarseOrder.Key key,int x,int z,double fx,double fz){
        double distance=CoarseSupplyPlan.nearest(key,x,z);if(!Double.isFinite(fx))return distance;
        double dx=key.minX()+key.span()*.5-x,dz=key.minZ()+key.span()*.5-z,length=Math.hypot(dx,dz);
        double facing=length==0?1:Math.max(0,(fx*dx+fz*dz)/length);
        return distance/(.25+.75*facing*facing);
    }
    /**
     * Populates every intermediate octree level and all four sibling quadrants between the bootstrap floor and the
     * target detail leaves in top-down order, so GPU traversal never stalls on an absent intermediate level.
     */
    private static List<CoarseOrder.Key> expandRefinementChain(
            Collection<CoarseOrder.Key> targets,Collection<CoarseOrder.Key> bootstrapFloor,
            int x,int z,int radius,int near,float yaw){
        var bootstrapAndAbove=new HashSet<CoarseOrder.Key>(bootstrapFloor.size()*2);
        for(var b:bootstrapFloor){
            for(var curr=b;;curr=curr.parent()){
                if(!bootstrapAndAbove.add(curr)||curr.level()==CoarseColumn.MAX_LEVEL)break;
            }
        }
        var expanded=new HashSet<CoarseOrder.Key>(Math.min(CoarseOrder.MAX_NODES,targets.size()*2));
        for(var k:targets){
            if(bootstrapAndAbove.contains(k))continue;
            if(expanded.size()<CoarseOrder.MAX_NODES)expanded.add(k);
            for(var curr=k;curr.level()<CoarseColumn.MAX_LEVEL&&!bootstrapAndAbove.contains(curr);){
                var parent=curr.parent();
                for(int dz=0;dz<2;dz++)for(int dx=0;dx<2;dx++){
                    var sibling=new CoarseOrder.Key(parent.level()-1,parent.x()*2+dx,parent.z()*2+dz);
                    if(!sibling.outside(x,z,radius)&&!insideNear(sibling,x,z,near)&&!bootstrapAndAbove.contains(sibling)){
                        if(expanded.size()<CoarseOrder.MAX_NODES)expanded.add(sibling);
                    }
                }
                curr=parent;
            }
        }
        double angle=Math.toRadians(yaw),fx=-Math.sin(angle),fz=Math.cos(angle);
        var ordered=new ArrayList<ChainRanked>(expanded.size());
        for(var key:expanded){
            var group=key.level()<CoarseColumn.MAX_LEVEL?key.parent():key;
            long parentDist=CoarseSupplyPlan.nearest(group,x,z);
            ordered.add(new ChainRanked(key,parentDist>>6,parentDist,chainPriority(group,x,z,fx,fz)));
        }
        ordered.sort(Comparator.comparingInt((ChainRanked r)->r.key.level()).reversed()
                .thenComparingDouble(ChainRanked::priority)
                .thenComparingLong(ChainRanked::parentDistance)
                .thenComparingInt(r->r.key.x())
                .thenComparingInt(r->r.key.z()));
        var result=new ArrayList<CoarseOrder.Key>(ordered.size());
        for(var r:ordered)result.add(r.key);
        return result;
    }
    private CoarseOrder.Key next(){
        var completed=ready.poll(k->!busy(k)&&retry.getOrDefault(k,Retry.NONE).due<=tick);
        if(completed!=null)return completed;
        if(!ready.canStart(pending.size()+estimating.size()))return null;
        if((admissions&3)<2){var fast=CoarseOrder.next(fastCoverage,k->admissible(k,false));if(fast!=null){admissions++;return fast;}}
        // Reserve most cold-start admissions for coverage. Details and edits keep
        // explicit turns even when a distant saved-source search is still incomplete.
        var queues=switch(CoarseOrder.lane(admissions)){
            case 0 -> List.of(bootstrap,coverage,partial,refresh,order);
            case 1 -> List.of(order,refresh,partial,coverage);
            case 2 -> List.of(partial,bootstrap,coverage,refresh,order);
            default -> List.of(refresh,coverage,partial,order);
        };
        if(view!=null&&(admissions&7)!=7)for(var queue:queues){
            boolean isRefresh=queue==refresh;
            var facing=queue==order?orderFacing:queue==coverage?coverageFacing:queue;
            var key=CoarseOrder.next(facing,k->admissible(k,isRefresh)&&(facing!=queue||view.facing(k.level()<CoarseColumn.MAX_LEVEL?k.parent():k,x,z)));
            if(key!=null){admissions++;return key;}
        }
        for(var queue:queues){
            boolean isRefresh=queue==refresh;
            var key=CoarseOrder.next(queue,k->admissible(k,isRefresh));
            if(key!=null){admissions++;return key;}
        }
        return null;
    }
    private boolean admissible(CoarseOrder.Key k,boolean isRefresh){
        if((estimated(k)&&estimating.size()>=MAX_ESTIMATES)||busy(k)||inTransfer(k)||k.outside(x,z,radius))return false;
        if(isRefresh?!refresh.contains(k):sent.contains(k))return false;
        if(retry.getOrDefault(k,Retry.NONE).due>tick)return false;
        if(!previewEnabled()&&!estimated(k)){
            for(var p=k;p.level()<CoarseColumn.MAX_LEVEL;){
                p=p.parent();var r=retry.get(p);
                if(r!=null&&r.unknown&&r.due>tick)return false;
            }
            if(!service.anySaved(player.level(),k)){
                retry.put(k,new Retry(tick+40,true));
                return false;
            }
        }
        return true;
    }
    private boolean inTransfer(CoarseOrder.Key key){for(var t:transfers.values())if(t.key.equals(key))return true;return false;}
    private boolean demanded(CoarseOrder.Key key){
        if(previewTargets.contains(key)||fastCoverage.contains(key)||fastDelivered.contains(key))return true;
        for(var next=key;;next=next.parent()){if(order.contains(next)||coverage.contains(next)||bootstrap.contains(next))return true;if(next.level()==CoarseColumn.MAX_LEVEL)return false;}
    }
    private boolean retained(CoarseOrder.Key key){return fastDelivered.contains(key)||fastCoverage.contains(key)||order.contains(key)||coverage.contains(key)||bootstrap.contains(key)||partial.contains(key)||previewTargets.contains(key);}
    private void cancelPending(java.util.function.Predicate<CoarseOrder.Key> predicate){
        var cancelled=new ArrayList<Pending>();
        for(var map:List.of(pending,building,estimating))
            for(var it=map.entrySet().iterator();it.hasNext();){var entry=it.next();if(predicate.test(entry.getKey())){cancelled.add(entry.getValue());it.remove();}}
        cancelled.forEach(Pending::close);
    }
    void receipt(Packets.CoarseReceipt receipt){
        if(closed||!nonce.equals(receipt.nonce()))return;
        var t=transfers.get(receipt.transfer());if(t==null)return;
        if(receipt.result()==0){t.requested=true;t.started=tick;return;}
        if(receipt.result()==1){
            if(t.requested&&t.offset!=t.column.data().wireBytes())return;
            if(t.preview){if(!t.invalidated)previewSent.add(t.key);retry.put(t.key,new Retry(t.invalidated?tick:tick+1200,true));}
            else{sent.add(t.key);partial.remove(t.key);if(estimated(t.key)){fastDelivered.add(t.key);while(fastDelivered.size()>CoarseOrder.MAX_NODES)fastDelivered.removeFirst();}acks++;if(t.invalidated){refresh.add(t.key);retry.put(t.key,new Retry(tick+40,false));}else refresh.remove(t.key);}
        }else retry.put(t.key,new Retry(tick+100,false));
        t.lease.close();transfers.remove(t.id);
    }
    private void send(CustomPacketPayload value){PacketDistributor.sendToPlayer(player,value);}
    Map<String,Object> status(){
        var result=new LinkedHashMap<String,Object>(Map.of("previewSent",previewSent.size(),"sent",sent.size(),"bytes",bytes,"acks",acks,"unknown",unknown,"errors",errors,"pending",pending.size(),"transfer",!transfers.isEmpty(),"retries",retries));
        result.put("transfers",transfers.size());result.put("estimating",estimating.size());result.put("deferred",deferred);
        result.put("coverageDemand",coverage.size());result.put("detailDemand",order.size());
        result.put("nearCoarse",NEAR_COARSE&&FAST_COARSE_MIN_LEVEL<=1);result.put("fastCoverageDemand",fastCoverage.size());result.put("fastCoarseRadius",FAST_COARSE_RADIUS);result.put("bootstrapDemand",bootstrap.size());result.put("bootstrapAcknowledged",sent.stream().filter(bootstrap::contains).count());
        var levels=new TreeMap<Integer,Integer>();int covered=0;
        for(var key:sent){levels.merge(key.level(),1,Integer::sum);if(coverage.contains(key))covered++;}
        result.put("sentByLevel",levels);result.put("coverageAcknowledged",covered);return result;
    }
    boolean waitingForSlot(){return ready.waitingBytes()>0;}
    int waitingBytes(){return ready.waitingBytes();}
    int sentNodes(){return sent.size();}
    int pendingSources(){return pending.size();}
    int activeTransfers(){return transfers.size();}
    long wireBytes(){return window.bytes();}
    long unknownProbes(){return unknown;}
    int unknownNodes(){int count=0;for(var entry:retry.values())if(entry.unknown)count++;return count;}
    public void close(){closed=true;ready.clear();previewReady.clear();cancelPending(k->true);for(var t:transfers.values())t.lease.close();transfers.clear();}
    private static final class Pending {final CoarseOrder.Key key;SharedRequests.Subscription<CoarseBuild.Result> subscription;SharedRequests.Subscription<VersionedColumn> preview;Pending(CoarseOrder.Key key){this.key=key;}void close(){if(subscription!=null)subscription.close();if(preview!=null)preview.close();}}
    private static final class Transfer {
        final long id;final CoarseOrder.Key key;final VersionedColumn column;final TransferBudget.Lease lease;long started;int offset;boolean requested,invalidated;final boolean preview;
        Transfer(long id,CoarseOrder.Key key,VersionedColumn column,long tick,TransferBudget.Lease lease,boolean preview){this.preview=preview;this.id=id;this.key=key;this.column=column;started=tick;this.lease=lease;}
    }
}
