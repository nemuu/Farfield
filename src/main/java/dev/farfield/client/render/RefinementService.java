package dev.farfield.client.render;

import dev.farfield.lod.hierarchy.LodNodeKey;
import dev.farfield.lod.selection.*;
import java.util.*;
import java.util.concurrent.*;

/** Coalesced, bounded ownership of the budget tree; planning never runs on the render thread. */
final class RefinementService implements AutoCloseable {
    record Result(long revision, long budget, RefinementPlanner.Plan plan, GeometryCachePlan.Retention residency, List<LodNodeKey> uploadOrder, List<LodNodeKey> retirementOrder, Set<LodNodeKey> ready,
                  ScreenSpaceView view, long nanos) {}
    private final ExecutorService worker=Executors.newSingleThreadExecutor(task->{var t=new Thread(task,"FarField refinement planning");t.setDaemon(true);t.setPriority(Thread.NORM_PRIORITY-1);return t;});
    private final RefinementPlanner planner=new RefinementPlanner(GpuHierarchy.ROOT_LEVEL);
    private Map<LodNodeKey,Long> changes=new HashMap<>();
    private Map<LodNodeKey,Integer> errorChanges=new HashMap<>();
    private Map<LodNodeKey,Boolean> availabilityChanges=new HashMap<>();
    private final Set<LodNodeKey> unavailable=new HashSet<>(); // worker-owned negative read results
    private boolean resetAvailability;
    private final Map<LodNodeKey,Integer> errors=new HashMap<>(); // worker-owned
    private final Map<LodNodeKey,Long> costs=new HashMap<>(); // worker-owned upload ranking
    private Set<LodNodeKey> restoring=Set.of(); // worker-owned compatible admission hints
    private ScreenSpaceView restoringView;
    private long restoringBudget;
    private ScreenSpaceView view;
    private Set<LodNodeKey> recent=Set.of();
    private Set<LodNodeKey> uploadReady=Set.of();
    private Set<LodNodeKey> directlyDrawn=Set.of();
    private final SubtreeCoverage readyCoverage;

    RefinementService() {
        this(GpuHierarchy.OWNER_ONLY_L0);
    }

    RefinementService(boolean ownerOnlyL0) {
        this.readyCoverage = new SubtreeCoverage(GpuHierarchy.ROOT_LEVEL, StreamingWindow.MAX_KNOWN_NODES, ownerOnlyL0);
    }
    private final GeometryUseHistory geometryUse=new GeometryUseHistory();
    private final ReadyGeometryLedger readyGeometry=new ReadyGeometryLedger();
    private boolean retirementRequested;
    private RefinementPlanner.Plan corePlan;
    private ScreenSpaceView coreView;
    private Set<LodNodeKey> coreRecent=Set.of(),coreDrawn=Set.of();
    private long coreBudget,coreEstimateRevision,planBuilds,planReuses;
    private final java.util.concurrent.atomic.AtomicLong estimateRevision=new java.util.concurrent.atomic.AtomicLong();
    private final Map<LodNodeKey,ScreenSpaceView.Demand> demandCache=new HashMap<>();
    private ScreenSpaceView demandView;
    private long selectionEpoch;
    private Set<LodNodeKey> selectionDrawn=Set.of();
    private ScreenSpaceView.Demand demand(LodNodeKey key,ScreenSpaceView current){
        var value=demandCache.get(key);if(value==null){value=current.classify(key,errors.getOrDefault(key,0));demandCache.put(key,value);}return value;
    }
    private Set<LodNodeKey> observedReady=Set.of();
    private Set<LodNodeKey> uploadTargets=Set.of();
    private SceneSet<LodNodeKey> uploadObservedReady=SceneSet.empty(),pendingUploads=SceneSet.empty();
    private static final boolean COMPACT_FALLBACKS=!"false".equals(System.getProperty("farfield.compactFallbacks"));
    private Set<LodNodeKey> restoredTargets;
    private long budget,epoch,requested,completed,revision;
    private long plannerEpoch=-1;
    private boolean running,closed;
    private volatile Result latest;
    private volatile Throwable failure;

    synchronized void update(LodNodeKey key,long bytes){update(key,bytes,0);}
    synchronized void update(LodNodeKey key,long bytes,int code){if(!closed){changes.put(key,bytes);errorChanges.put(key,code);}}
    /** farfield.estimateBase (default off): seed estimates stay base coverage until their subtree can replace them. */
    static final boolean ESTIMATE_BASE=Boolean.getBoolean("farfield.estimateBase");
    /**
     * farfield.estimateUnderlay (default off, needs estimateBase): real nodes already present below an incomplete
     * estimate are admitted and drawn, the estimate masked where they draw. At the vanilla edge an estimate otherwise
     * hid captured terrain for a minute, until natives completed its far octants.
     */
    static final boolean ESTIMATE_UNDERLAY=ESTIMATE_BASE&&Boolean.getBoolean("farfield.estimateUnderlay");
    /** Ready descendants may replace part of a retained coarse tile across missing intermediate levels. */
    static final boolean PROGRESSIVE=!"false".equals(System.getProperty("farfield.progressiveRefinement"));
    static final int UNDERLAY_MAX_LEVEL=GpuHierarchy.ROOT_LEVEL;
    static boolean underlay(LodNodeKey key,boolean estimate){return underlay(key.level(),estimate);}
    public static boolean underlay(int level,boolean estimate){return level>0&&(PROGRESSIVE||ESTIMATE_UNDERLAY&&estimate&&level<=3);}
    private final Set<LodNodeKey> estimates=java.util.concurrent.ConcurrentHashMap.newKeySet();
    void estimate(LodNodeKey key,boolean estimate){
        boolean changed=estimate?estimates.add(key):estimates.remove(key);if(!changed)return;estimateRevision.incrementAndGet();
        synchronized(this){if(!closed&&view!=null){requested++;if(!running){running=true;worker.execute(this::drain);}}}
    }
    long plansBuilt(){return planBuilds;}
    long plansReused(){return planReuses;}
    long incrementalPlans(){return planner.incrementalPlans();}
    long globalPlans(){return planner.globalPlans();}
    long selectionNodes(){return planner.visitedNodes();}
    long sourceCompetitionPlans(){return planner.sourceCompetitionPlans();}
    long incrementalSourcePlans(){return planner.incrementalSourcePlans();}
    long sourceTraversalNodes(){return planner.sourceTraversalNodes();}
    long sourceResultReuses(){return planner.sourceResultReuses();}
    private boolean hiddenAdmission(LodNodeKey key,ScreenSpaceView current){
        if(corePlan==null||corePlan.targets().contains(key))return false;
        for(var parent=key;parent.level()<GpuHierarchy.ROOT_LEVEL;){parent=parent.parent();
            if(corePlan.targets().contains(parent)&&!demand(parent,current).refine())return true;
        }
        return false;
    }
    synchronized void sourceAvailable(Collection<LodNodeKey> keys,boolean available){
        if(!closed)for(var key:keys)availabilityChanges.put(key,available);
    }
    synchronized void resetSourceAvailability(){if(!closed){availabilityChanges.clear();resetAvailability=true;}}
    synchronized void request(ScreenSpaceView view,long budget){
        request(view,budget,Set.of());
    }
    synchronized void request(ScreenSpaceView view,long budget,Set<LodNodeKey> recent){
        request(view,budget,recent,Set.of());
    }
    /** uploadReady is an immutable owner-thread snapshot for the current source meshes. */
    synchronized void request(ScreenSpaceView view,long budget,Set<LodNodeKey> recent,Set<LodNodeKey> uploadReady){
        request(view,budget,recent,uploadReady,Set.of());
    }
    synchronized void request(ScreenSpaceView view,long budget,Set<LodNodeKey> recent,Set<LodNodeKey> uploadReady,Set<LodNodeKey> directlyDrawn){
        if(closed)return;
        if(this.view==view&&this.budget==budget&&this.recent==recent&&this.uploadReady==uploadReady&&this.directlyDrawn==directlyDrawn&&changes.isEmpty()&&availabilityChanges.isEmpty()&&!resetAvailability&&restoredTargets==null)return;
        this.view=view;this.budget=budget;this.recent=recent;this.uploadReady=uploadReady;this.directlyDrawn=directlyDrawn;requested++;
        if(!running){running=true;worker.execute(this::drain);}
    }
    /** Seed only a verified compatible resource transition; exact new costs still enforce the cap. */
    synchronized void restoreTargets(Set<LodNodeKey> targets){if(!closed)restoredTargets=Set.copyOf(targets);}
    /** Actual allocation pressure requests an order; ample capacity needs no cold-node sort. */
    synchronized void requestRetirement(){
        if(closed||view==null||retirementRequested)return;retirementRequested=true;requested++;
        if(!running){running=true;worker.execute(this::drain);}
    }
    private void drain(){
        var previous=latest;Set<LodNodeKey> retained=previous==null?Set.of():previous.plan().targets();
        try {
            for(;;){
                Map<LodNodeKey,Long> batch;Map<LodNodeKey,Integer> errorBatch;Map<LodNodeKey,Boolean> availableBatch;boolean resetSources,needRetirement;ScreenSpaceView current;long cap,version,workEpoch;Set<LodNodeKey> used,restored,ready,drawn;
                synchronized(this){
                    if(closed||completed==requested){running=false;notifyAll();return;}
                    workEpoch=epoch;version=requested;cap=budget;current=view;used=recent;batch=changes;changes=new HashMap<>();
                    ready=uploadReady;drawn=directlyDrawn;
                    errorBatch=errorChanges;errorChanges=new HashMap<>();
                    availableBatch=availabilityChanges;availabilityChanges=new HashMap<>();
                    resetSources=resetAvailability;resetAvailability=false;
                    restored=restoredTargets;restoredTargets=null;
                    needRetirement=retirementRequested;retirementRequested=false;
                }
                // Clear only on a world/resource epoch, never on ordinary worker rescheduling.
                if(plannerEpoch!=workEpoch){planner.clear();errors.clear();costs.clear();unavailable.clear();plannerEpoch=workEpoch;retained=Set.of();restoring=Set.of();restoringView=null;
                    readyCoverage.clear();observedReady=Set.of();geometryUse.clear();readyGeometry.clear();corePlan=null;coreView=null;demandCache.clear();demandView=null;selectionDrawn=Set.of();uploadTargets=Set.of();uploadObservedReady=pendingUploads=lastOrderPending=SceneSet.empty();lastOrder=List.of();}
                if(demandView!=current){demandCache.clear();demandView=current;selectionEpoch++;}
                long estimateVersion=estimateRevision.get();
                if(estimateVersion!=coreEstimateRevision||resetSources)selectionEpoch++;
                boolean coreDirty=corePlan==null||coreView!=current||coreBudget!=cap||!coreRecent.equals(used)||!coreDrawn.equals(drawn)
                        ||coreEstimateRevision!=estimateVersion||restored!=null||!restoring.isEmpty()||resetSources;
                if(!coreDirty){
                    var changedKeys=new HashSet<>(batch.keySet());changedKeys.addAll(errorBatch.keySet());changedKeys.addAll(availableBatch.keySet());
                    for(var key:changedKeys)if(!hiddenAdmission(key,current)){coreDirty=true;break;}
                }
                if(resetSources)unavailable.clear();
                availableBatch.forEach((key,available)->{if(available)unavailable.remove(key);else unavailable.add(key);});
                for(var key:availableBatch.keySet())planner.invalidate(key);
                if(drawn!=selectionDrawn){
                    java.util.function.BiConsumer<LodNodeKey,Boolean> changed=(key,present)->{if(key.level()>0)planner.invalidate(key);};
                    if(drawn instanceof SceneSet<LodNodeKey> snapshot)snapshot.changesFrom(SceneSet.copyOf(selectionDrawn),changed);
                    else {
                        for(var key:selectionDrawn)if(!drawn.contains(key))changed.accept(key,false);
                        for(var key:drawn)if(!selectionDrawn.contains(key))changed.accept(key,true);
                    }
                    selectionDrawn=drawn;
                }
                if(restored!=null){restoring=restored;restoringView=restored.isEmpty()?null:current;restoringBudget=cap;}
                else if(!restoring.isEmpty()&&(cap!=restoringBudget||!current.similar(restoringView))){restoring=Set.of();restoringView=null;}
                // A hot checkpoint may name a record already absent from storage.
                // Waiting for that cost forever would keep progressive admission disabled.
                boolean missingRestoration=restored!=null?restoring.stream().anyMatch(unavailable::contains)
                        :availableBatch.entrySet().stream().anyMatch(e->!e.getValue()&&restoring.contains(e.getKey()));
                if(missingRestoration){restoring=Set.of();restoringView=null;}
                // A source removal cancels the old working-set hint. It must not make
                // newly arriving data bypass fresh admission after an edit or eviction.
                if(!restoring.isEmpty())for(var e:batch.entrySet())if(e.getValue()<0&&restoring.contains(e.getKey())){restoring=Set.of();restoringView=null;break;}
                for(var e:errorBatch.entrySet())if(errors.getOrDefault(e.getKey(),0).intValue()!=e.getValue()){demandCache.remove(e.getKey());planner.invalidate(e.getKey());}
                errors.putAll(errorBatch);
                for(var e:batch.entrySet())if(e.getValue()<0){planner.remove(e.getKey());errors.remove(e.getKey());costs.remove(e.getKey());demandCache.remove(e.getKey());}
                    else {planner.put(e.getKey(),e.getValue());costs.put(e.getKey(),e.getValue());
                        // Costs can arrive after the immutable ready snapshot was
                        // observed. Reconcile new/recreated nodes even without a set diff.
                        planner.ready(e.getKey(),ready.contains(e.getKey()));}
                // Scene publication may deliver costs over several plans, including
                // separate worker runs. A partial plan cannot consume the saved hint:
                // the missing siblings would otherwise become new groups and lose the
                // growth reserve they were already admitted to use before the reload.
                // Interim groups admitted before all roots arrive cannot acquire the
                // old set's growth allowance and then crowd its delayed members out.
                if(!restoring.isEmpty())retained=restoring;
                boolean restorationReady=!restoring.isEmpty()&&errors.keySet().containsAll(restoring);
                if(ready!=observedReady){
                    var changedReady=new HashSet<LodNodeKey>();
                    if(ready instanceof SceneSet<LodNodeKey> snapshot)snapshot.changesFrom(SceneSet.copyOf(observedReady),(key,present)->{
                        readyCoverage.set(key,present);planner.ready(key,present);planner.invalidate(key);changedReady.add(key);
                    });
                    else {
                        for(var key:observedReady)if(!ready.contains(key)){planner.ready(key,false);planner.invalidate(key);changedReady.add(key);}
                        for(var key:ready)if(!observedReady.contains(key)){planner.ready(key,true);planner.invalidate(key);changedReady.add(key);}
                        readyCoverage.replace(ready);
                    }
                    if(!coreDirty)for(var key:changedReady)if(!hiddenAdmission(key,current)){coreDirty=true;break;}
                    observedReady=ready;
                }
                long start=System.nanoTime();var plan=corePlan;
                if(coreDirty){plan=planner.planIncremental(selectionEpoch,ResidencyAdmission.fillLimit(cap),cap,retained,
                        key->demand(key,current).sourcePriority(),
                        key->demand(key,current).refine(),
                        (key,cost)->RecentDraws.retain(demand(key,current).streamingPriority(cost),used.contains(key)),
                        key->!unavailable.contains(key),
                        key->COMPACT_FALLBACKS&&!drawn.contains(key)&&readyCoverage.descendantsCover(key),
                        key->(PROGRESSIVE||ESTIMATE_BASE)&&estimates.contains(key),key->underlay(key,estimates.contains(key)));
                // Visibility governs new work; real current-source GPU residency
                // can occupy remaining capacity without an offscreen expiry timer.
                var requests=new LinkedHashSet<LodNodeKey>();
                for(var key:plan.sourceRequests())if(demand(key.parent(),current).visible())requests.add(key);
                if(requests.size()!=plan.sourceRequests().size())plan=new RefinementPlanner.Plan(plan.targets(),plan.bytes(),plan.completeGroups(),plan.deferredGroups(),Set.copyOf(requests),plan.coverageBytes(),plan.sourceGaps(),plan.status());
                corePlan=plan;coreView=current;coreBudget=cap;coreRecent=used;coreDrawn=drawn;coreEstimateRevision=estimateVersion;planBuilds++;
                }else planReuses++;
                var codeChanges=new HashSet<>(errorBatch.keySet());codeChanges.addAll(batch.keySet());
                readyGeometry.update(ready,costs,errors,batch.keySet(),codeChanges);
                var residency=readyGeometry.retain(plan.targets(),cap);
                if(residency==null)residency=GeometryCachePlan.retain(plan,cap,ready,costs,errors,readyCoverage,current,used);
                geometryUse.observe(ready,drawn);
                var activeTargets=plan.targets();
                var cold=needRetirement||readyGeometry.needsSpace(plan,cap)?geometryUse.coldOrder(ready,activeTargets,current,key->{
                    if(readyCoverage.descendantsCover(key))return true;
                    for(var parent=key;parent.level()<GpuHierarchy.ROOT_LEVEL;){parent=parent.parent();if(activeTargets.contains(parent)&&ready.contains(parent))return true;}
                    return false;
                },512):List.<LodNodeKey>of();
                // Rank only immutable keys/costs here. Scene meshes and GPU ownership stay on the render thread.
                var order=uploadOrder(plan.targets(),current,used,ready);
                var published=latest;
                List<LodNodeKey> uploads=published!=null&&published.uploadOrder().equals(order)?published.uploadOrder():List.copyOf(order);
                List<LodNodeKey> retirement=published!=null&&published.retirementOrder().equals(cold)?published.retirementOrder():cold;
                long nanos=System.nanoTime()-start;
                synchronized(this){
                    if(workEpoch==epoch&&!closed){latest=new Result(++revision,cap,plan,residency,uploads,retirement,ready,current,nanos);retained=plan.targets();completed=version;
                        if(restorationReady){restoring=Set.of();restoringView=null;}}
                }
            }
        }catch(Throwable error){failure=error;synchronized(this){running=false;notifyAll();}}
    }
    private List<LodNodeKey> uploadOrder(Set<LodNodeKey> targets,ScreenSpaceView current,Set<LodNodeKey> used,Set<LodNodeKey> ready){
        if(targets!=uploadTargets){
            java.util.function.BiConsumer<LodNodeKey,Boolean> change=(key,present)->{
                if(present&&!ready.contains(key))pendingUploads=pendingUploads.with(key);else if(!present)pendingUploads=pendingUploads.without(key);
            };
            if(targets instanceof IncrementalSet<LodNodeKey> snapshot)snapshot.changesFrom(uploadTargets,change);
            else{
                for(var key:uploadTargets)if(!targets.contains(key))change.accept(key,false);
                for(var key:targets)if(!uploadTargets.contains(key))change.accept(key,true);
            }
            uploadTargets=targets;
        }
        var nextReady=SceneSet.copyOf(ready);
        nextReady.changesFrom(uploadObservedReady,(key,present)->{
            if(present)pendingUploads=pendingUploads.without(key);else if(targets.contains(key))pendingUploads=pendingUploads.with(key);
        });
        uploadObservedReady=nextReady;
        var ranks=new HashMap<LodNodeKey,Double>();
        java.util.function.ToDoubleFunction<LodNodeKey> rank=key->ranks.computeIfAbsent(key.level()<GpuHierarchy.ROOT_LEVEL?key.parent():key,parent->{
            long bytes=0;
            if(readyCoverage.ownerOnlyL0()&&parent.level()==1){
                bytes=costs.getOrDefault(new LodNodeKey(0,parent.x()<<1,parent.y()<<1,parent.z()<<1),65536L);
            }else{
                for(var child:parent.children())bytes+=costs.getOrDefault(child,65536L);
            }
            return RecentDraws.retain(current.workPriority(parent,errors.getOrDefault(parent,0),bytes),used.contains(parent));
        });
        // The order is total (it ends in the key's level and coordinates), so the sorted result does not depend on the
        // input order. Starting from the previous order plus the added keys lets the (adaptive) sort run over long
        // presorted runs while the camera is still. The parent rank only breaks ties of source priority and level, so it
        // is computed when such a tie is compared. Both leave the order unchanged.
        var removed=new HashSet<LodNodeKey>();var added=new ArrayList<LodNodeKey>();
        pendingUploads.changesFrom(lastOrderPending,(key,present)->{if(present)added.add(key);else removed.add(key);});
        var entries=new ArrayList<UploadEntry>(pendingUploads.size());
        for(var key:lastOrder)if(!removed.contains(key))entries.add(new UploadEntry(key,current.sourcePriority(key)));
        for(var key:added)entries.add(new UploadEntry(key,current.sourcePriority(key)));
        if(entries.size()!=pendingUploads.size()){entries.clear();for(var key:pendingUploads)entries.add(new UploadEntry(key,current.sourcePriority(key)));}
        entries.sort((a,b)->{
            int c=Double.compare(a.source(),b.source());if(c!=0)return c;
            c=Integer.compare(b.key().level(),a.key().level());if(c!=0)return c;
            c=Double.compare(rank.applyAsDouble(a.key()),rank.applyAsDouble(b.key()));if(c!=0)return c;
            return UPLOAD_TIE.compare(a.key(),b.key());
        });
        var order=new ArrayList<LodNodeKey>(entries.size());
        for(var entry:entries)order.add(entry.key());
        lastOrder=order;lastOrderPending=pendingUploads;
        return order;
    }
    private List<LodNodeKey> lastOrder=List.of();private SceneSet<LodNodeKey> lastOrderPending=SceneSet.empty();
    private record UploadEntry(LodNodeKey key,double source){}
    private static final Comparator<LodNodeKey> UPLOAD_TIE=Comparator.<LodNodeKey>comparingInt(key->key.x()>>1).thenComparingInt(key->key.y()>>1).thenComparingInt(key->key.z()>>1)
            .thenComparingInt(LodNodeKey::x).thenComparingInt(LodNodeKey::y).thenComparingInt(LodNodeKey::z);
    Result latest(){return latest;}
    Throwable failure(){return failure;}
    synchronized void clear(){epoch++;changes.clear();errorChanges.clear();availabilityChanges.clear();resetAvailability=retirementRequested=false;view=null;recent=uploadReady=directlyDrawn=Set.of();estimates.clear();estimateRevision.incrementAndGet();restoredTargets=null;latest=null;failure=null;requested=completed=0;}
    synchronized boolean idle(){return !running;}
    synchronized void awaitIdle(long millis)throws InterruptedException{
        long end=System.nanoTime()+millis*1_000_000L;while(running&&System.nanoTime()<end)wait(Math.max(1,(end-System.nanoTime())/1_000_000L));
    }
    @Override public synchronized void close(){closed=true;epoch++;changes.clear();latest=null;worker.shutdownNow();}
}
