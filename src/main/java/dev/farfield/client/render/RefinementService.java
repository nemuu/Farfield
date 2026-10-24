package dev.farfield.client.render;

import dev.farfield.lod.hierarchy.LodNodeKey;
import dev.farfield.lod.selection.*;
import java.util.*;
import java.util.concurrent.*;

/** Coalesced, bounded ownership of the budget tree; planning never runs on the render thread. */
final class RefinementService implements AutoCloseable {
    record Result(long revision, long budget, RefinementPlanner.Plan plan, GeometryCachePlan.Retention residency, List<LodNodeKey> uploadOrder,
                  ScreenSpaceView view, long nanos) {}
    private final ExecutorService worker=Executors.newSingleThreadExecutor(task->{var t=new Thread(task,"FarField refinement planning");t.setDaemon(true);return t;});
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
    private final SubtreeCoverage readyCoverage=new SubtreeCoverage(GpuHierarchy.ROOT_LEVEL);
    private Set<LodNodeKey> observedReady=Set.of();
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
    static boolean underlay(LodNodeKey key,boolean estimate){return key.level()>0&&(PROGRESSIVE||ESTIMATE_UNDERLAY&&estimate&&key.level()<=3);}
    private final Set<LodNodeKey> estimates=java.util.concurrent.ConcurrentHashMap.newKeySet();
    void estimate(LodNodeKey key,boolean estimate){if(estimate)estimates.add(key);else estimates.remove(key);}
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
    private void drain(){
        var previous=latest;Set<LodNodeKey> retained=previous==null?Set.of():previous.plan().targets();
        try {
            for(;;){
                Map<LodNodeKey,Long> batch;Map<LodNodeKey,Integer> errorBatch;Map<LodNodeKey,Boolean> availableBatch;boolean resetSources;ScreenSpaceView current;long cap,version,workEpoch;Set<LodNodeKey> used,restored,ready,drawn;
                synchronized(this){
                    if(closed||completed==requested){running=false;notifyAll();return;}
                    workEpoch=epoch;version=requested;cap=budget;current=view;used=recent;batch=changes;changes=new HashMap<>();
                    ready=uploadReady;drawn=directlyDrawn;
                    errorBatch=errorChanges;errorChanges=new HashMap<>();
                    availableBatch=availabilityChanges;availabilityChanges=new HashMap<>();
                    resetSources=resetAvailability;resetAvailability=false;
                    restored=restoredTargets;restoredTargets=null;
                }
                // Clear only on a world/resource epoch, never on ordinary worker rescheduling.
                if(plannerEpoch!=workEpoch){planner.clear();errors.clear();costs.clear();unavailable.clear();plannerEpoch=workEpoch;retained=Set.of();restoring=Set.of();restoringView=null;
                    readyCoverage.clear();observedReady=Set.of();}
                if(resetSources)unavailable.clear();
                availableBatch.forEach((key,available)->{if(available)unavailable.remove(key);else unavailable.add(key);});
                if(restored!=null){restoring=restored;restoringView=restored.isEmpty()?null:current;restoringBudget=cap;}
                else if(!restoring.isEmpty()&&(cap!=restoringBudget||!current.similar(restoringView))){restoring=Set.of();restoringView=null;}
                // A source removal cancels the old working-set hint. It must not make
                // newly arriving data bypass fresh admission after an edit or eviction.
                if(!restoring.isEmpty())for(var e:batch.entrySet())if(e.getValue()<0&&restoring.contains(e.getKey())){restoring=Set.of();restoringView=null;break;}
                errors.putAll(errorBatch);
                for(var e:batch.entrySet())if(e.getValue()<0){planner.remove(e.getKey());errors.remove(e.getKey());costs.remove(e.getKey());}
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
                    if(ready instanceof SceneSet<LodNodeKey> snapshot)snapshot.changesFrom(SceneSet.copyOf(observedReady),(key,present)->{
                        readyCoverage.set(key,present);planner.ready(key,present);
                    });
                    else {
                        for(var key:observedReady)if(!ready.contains(key))planner.ready(key,false);
                        for(var key:ready)if(!observedReady.contains(key))planner.ready(key,true);
                        readyCoverage.replace(ready);
                    }
                    observedReady=ready;
                }
                long start=System.nanoTime();var plan=planner.plan(ResidencyAdmission.fillLimit(cap),cap,retained,
                        key->RecentDraws.priority(current,key,errors.getOrDefault(key,0),used),
                        key->current.refine(key,errors.getOrDefault(key,0)),
                        (key,cost)->RecentDraws.retain(current.streamingPriority(key,errors.getOrDefault(key,0),cost),used.contains(key)),
                        key->!unavailable.contains(key),
                        key->COMPACT_FALLBACKS&&!drawn.contains(key)&&readyCoverage.descendantsCover(key),
                        key->(PROGRESSIVE||ESTIMATE_BASE)&&estimates.contains(key),key->restoring.isEmpty()&&underlay(key,estimates.contains(key)));
                // Visibility governs new work; real current-source GPU residency
                // can occupy remaining capacity without an offscreen expiry timer.
                var requests=new LinkedHashSet<LodNodeKey>();
                for(var key:plan.sourceRequests())if(current.visible(key.parent()))requests.add(key);
                if(requests.size()!=plan.sourceRequests().size())plan=new RefinementPlanner.Plan(plan.targets(),plan.bytes(),plan.completeGroups(),plan.deferredGroups(),Set.copyOf(requests),plan.coverageBytes(),plan.sourceGaps(),plan.status());
                var residency=GeometryCachePlan.retain(plan,cap,ready,costs,errors,readyCoverage,current,used);
                // Rank only immutable keys/costs here. Scene meshes and GPU ownership stay on the render thread.
                var order=uploadOrder(plan.targets(),current,used,ready);
                var published=latest;
                List<LodNodeKey> uploads=published!=null&&published.uploadOrder().equals(order)?published.uploadOrder():List.copyOf(order);
                long nanos=System.nanoTime()-start;
                synchronized(this){
                    if(workEpoch==epoch&&!closed){latest=new Result(++revision,cap,plan,residency,uploads,current,nanos);retained=plan.targets();completed=version;
                        if(restorationReady){restoring=Set.of();restoringView=null;}}
                }
            }
        }catch(Throwable error){failure=error;synchronized(this){running=false;notifyAll();}}
    }
    private List<LodNodeKey> uploadOrder(Set<LodNodeKey> targets,ScreenSpaceView current,Set<LodNodeKey> used,Set<LodNodeKey> ready){
        var ranks=new HashMap<LodNodeKey,Double>();
        var order=new ArrayList<LodNodeKey>();
        for(var key:targets){
            if(ready.contains(key))continue;
            order.add(key);
            var group=key.level()<GpuHierarchy.ROOT_LEVEL?key.parent():key;
            ranks.computeIfAbsent(group,parent->{
                long bytes=0;for(var child:parent.children())bytes+=costs.getOrDefault(child,65536L);
                return RecentDraws.retain(current.workPriority(parent,errors.getOrDefault(parent,0),bytes),used.contains(parent));
            });
        }
        order.sort(Comparator.comparingInt(LodNodeKey::level).reversed()
                .thenComparingDouble(key->ranks.get(key.level()<GpuHierarchy.ROOT_LEVEL?key.parent():key))
                .thenComparingInt(key->key.x()>>1).thenComparingInt(key->key.y()>>1).thenComparingInt(key->key.z()>>1)
                .thenComparingInt(LodNodeKey::x).thenComparingInt(LodNodeKey::y).thenComparingInt(LodNodeKey::z));
        return order;
    }
    Result latest(){return latest;}
    Throwable failure(){return failure;}
    synchronized void clear(){epoch++;changes.clear();errorChanges.clear();availabilityChanges.clear();resetAvailability=false;view=null;recent=uploadReady=directlyDrawn=Set.of();restoredTargets=null;latest=null;failure=null;requested=completed=0;}
    synchronized boolean idle(){return !running;}
    synchronized void awaitIdle(long millis)throws InterruptedException{
        long end=System.nanoTime()+millis*1_000_000L;while(running&&System.nanoTime()<end)wait(Math.max(1,(end-System.nanoTime())/1_000_000L));
    }
    @Override public synchronized void close(){closed=true;epoch++;changes.clear();latest=null;worker.shutdownNow();}
}
