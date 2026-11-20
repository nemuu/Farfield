package dev.farfield.client;

import dev.farfield.lod.hierarchy.LodNodeKey;
import dev.farfield.lod.selection.*;
import java.util.*;
import java.util.concurrent.*;

/** Owns only detached metadata. No world, database, mesh or renderer access from this worker. */
final class PreloadService implements AutoCloseable {
    record Resident(int code,long bytes,boolean refresh) {}
    record Plan(long revision,HierarchySelector.View view,ScreenSpaceView screen,Set<LodNodeKey> desired,
                Set<LodNodeKey> streaming,Set<LodNodeKey> bootstrap,List<LodNodeKey> candidates,long nanos) {}
    private final int maxLevel;
    private final ExecutorService worker=Executors.newSingleThreadExecutor(task->{
        var thread=new Thread(task,"FarField preload planning");thread.setDaemon(true);thread.setPriority(Thread.NORM_PRIORITY-1);return thread;
    });
    private Map<LodNodeKey,Boolean> diskChanges=new HashMap<>();
    private Map<LodNodeKey,Resident> residentChanges=new HashMap<>();
    private HierarchySelector.View view;
    private ScreenSpaceView screen;
    private Set<LodNodeKey> selected=Set.of();
    private Map<Long,Integer> surfaceHints=Map.of();
    private static final NativeCoverage NO_NATIVE=NativeCoverage.empty();
    private NativeCoverage nativeCoverage=NO_NATIVE;
    private long epoch,requested,completed,revision;
    private boolean running,closed;
    private volatile Plan latest;
    private volatile Throwable failure;

    PreloadService(int maxLevel){this.maxLevel=maxLevel;}
    static final int COARSE_FIRST_LEVEL=2;
    static final double COARSE_FIRST_BLOCKS=1024;
    /** farfield.coarseFirst=false restores visible-L0-first ordering. Read per call so a diagnostic can switch it before a load. */
    static boolean coarseFirst(){return !"false".equalsIgnoreCase(System.getProperty("farfield.coarseFirst"));}
    /** Shared by planning and actual admission; a later batch must not undo visible refinement priority. */
    static int readTier(LodNodeKey key,HierarchySelector.View view,ScreenSpaceView camera,boolean bootstrap,NativeCoverage nativeReady){
        if(nativeReady.ready(key))return 4;
        // Beyond COARSE_FIRST_BLOCKS, L2+ nodes are what stays on screen; loading them before visible L0 detail
        // covered the distance ~20 s sooner. Nearer L2 nodes are soon replaced by finer ones, and putting them
        // first delayed mid-range L1 by 5-9 s, so they keep their ordinary tier.
        if(coarseFirst()&&key.level()>=COARSE_FIRST_LEVEL
                &&key.distanceSquaredTo(view.x(),view.z())>=COARSE_FIRST_BLOCKS*COARSE_FIRST_BLOCKS)return 0;
        double nearRadius=Math.max(16,view.nearChunks()+4)*16.0;
        if(bootstrap&&key.level()>0&&key.distanceSquaredTo(view.x(),view.y(),view.z())<=nearRadius*nearRadius)return 0;
        if(camera!=null&&key.level()==0&&camera.visible(key)&&camera.refine(key.parent()))return 1;
        return bootstrap?2:3;
    }
    synchronized void disk(LodNodeKey key,boolean present){if(!closed)diskChanges.put(key,present);}
    synchronized void resident(LodNodeKey key,int code,long bytes){if(!closed)residentChanges.put(key,new Resident(code,bytes,false));}
    synchronized void refresh(LodNodeKey key){if(!closed)residentChanges.put(key,new Resident(0,0,true));}
    synchronized void missing(LodNodeKey key){if(!closed)residentChanges.put(key,null);}
    synchronized void request(HierarchySelector.View next,ScreenSpaceView camera,Set<LodNodeKey> cut){
        request(next,camera,cut,Map.of(),NO_NATIVE);
    }
    synchronized void request(HierarchySelector.View next,ScreenSpaceView camera,Set<LodNodeKey> cut,
                              Map<Long,Integer> surfaces,NativeCoverage nativeReady){
        if(closed)return;
        if(next.equals(view)&&Objects.equals(camera,screen)&&selected==cut&&surfaceHints==surfaces&&nativeCoverage==nativeReady&&diskChanges.isEmpty()&&residentChanges.isEmpty())return;
        view=next;screen=camera;selected=cut;surfaceHints=surfaces;nativeCoverage=nativeReady;requested++;
        schedule();
    }
    /** Keep detached metadata current during capture-only use without planning a view. */
    synchronized void maintain(){if(!closed&&view==null&&(!diskChanges.isEmpty()||!residentChanges.isEmpty())){requested++;schedule();}}
    synchronized void pause(){
        if(closed)return;
        if(idleUnstarted()){return;}
        view=null;screen=null;selected=Set.of();latest=null;requested++;schedule();
    }
    private void schedule(){if(!running){running=true;worker.execute(this::drain);}}
    private void drain(){
        long ownerEpoch=-1;
        var known=new HashSet<LodNodeKey>();var residents=new HashMap<LodNodeKey,Resident>();
        // These variables survive successive batches within this worker invocation. The
        // owner fields below preserve them when an idle worker is scheduled again.
        try{
            for(;;){
                Map<LodNodeKey,Boolean> disk;Map<LodNodeKey,Resident> changes;
                HierarchySelector.View current;ScreenSpaceView camera;Set<LodNodeKey> cut;Map<Long,Integer> surfaces;NativeCoverage nativeReady;long workEpoch,version;
                synchronized(this){
                    if(closed||completed==requested){running=false;notifyAll();return;}
                    workEpoch=epoch;version=requested;current=view;camera=screen;cut=selected;surfaces=surfaceHints;nativeReady=nativeCoverage;
                    disk=diskChanges;diskChanges=new HashMap<>();changes=residentChanges;residentChanges=new HashMap<>();
                }
                if(ownerEpoch!=workEpoch){
                    if(metadataEpoch!=workEpoch){knownMetadata.clear();residentMetadata.clear();refreshMetadata.clear();metadataCandidates.clear();bootstrapMetadata.clear();candidatesReset=true;cutCoverage.clear();coverageCut=Set.of();coarseMetadata=previousBootstrap=Set.of();index=new HierarchySelector.Index(Set.of(),maxLevel);metadataEpoch=workEpoch;previousDesired=previousStreaming=Set.of();}
                    known=knownMetadata;residents=residentMetadata;ownerEpoch=workEpoch;
                }
                long started=System.nanoTime();
                for(var e:disk.entrySet()){
                    boolean changed=e.getValue()?known.add(e.getKey()):known.remove(e.getKey());
                    if(!changed)continue;
                    if(e.getValue())index.add(e.getKey());else index.remove(e.getKey());
                }
                for(var e:changes.entrySet()){
                    var old=residents.get(e.getKey());var next=e.getValue();
                    if((old==null?0:old.code())!=(next==null?0:next.code()))index.invalidateSelection(e.getKey());
                    if(next==null)residents.remove(e.getKey());else residents.put(e.getKey(),next);
                    if(next!=null&&next.refresh())refreshMetadata.add(e.getKey());else refreshMetadata.remove(e.getKey());
                }
                if(current==null){candidatesReset=true;synchronized(this){if(epoch==workEpoch&&!closed)completed=version;}continue;}
                Map<LodNodeKey,Resident> content=residents;
                var cuts=index.selectIncremental(current,camera,key->{var value=content.get(key);return value==null?0:value.code();});
                var desired=cuts.desired();var streaming=cuts.streaming();var coarse=cuts.coarse();
                if(desired!=previousDesired||streaming!=previousStreaming||coarse!=coarseMetadata)selectionBuilds++;
                var coverageChanged=new HashSet<LodNodeKey>();
                // One diff of the cut, replayed in emission order by both consumers below (it was computed twice, after
                // a separate equals over the whole cut).
                var oldCut=coverageCut;var cutDelta=new ArrayList<LodNodeKey>();var cutPresent=new java.util.BitSet();
                if(cut!=oldCut)HierarchySelector.changes(oldCut,cut,(node,present)->{if(present)cutPresent.set(cutDelta.size());cutDelta.add(node);});
                boolean cutChanged=!cutDelta.isEmpty();
                if(cutChanged){
                    for(int i=0;i<cutDelta.size();i++){
                        var node=cutDelta.get(i);long amount=node.volumeSections()*(cutPresent.get(i)?1:-1);
                        for(var ancestor=node;ancestor.level()<maxLevel;){ancestor=ancestor.parent();long value=cutCoverage.addTo(ancestor,amount)+amount;
                            if(value==0)cutCoverage.removeLong(ancestor);coverageChanged.add(ancestor);}
                    }
                    coverageCut=Set.copyOf(cut);
                }
                var bootstrapChanged=new HashSet<LodNodeKey>();
                HierarchySelector.changes(coarseMetadata,coarse,(key,present)->updateBootstrap(key,coarse,cut,bootstrapChanged));
                for(var key:coverageChanged)if(coarse.contains(key))updateBootstrap(key,coarse,cut,bootstrapChanged);
                // A direct cut ancestor can cover a coarse node without changing its descendant-volume counter.
                if(cutChanged){
                    for(var key:cutDelta){
                        if(coarse.contains(key))updateBootstrap(key,coarse,cut,bootstrapChanged);
                        // Coarse roots below a retained cut ancestor are uncommon, but must all be discharged.
                        if(key.level()>0)HierarchySelector.forEachUnder(coarse,key,node->updateBootstrap(node,coarse,cut,bootstrapChanged));
                    }
                }
                Set<LodNodeKey> bootstrap=bootstrapChanged.isEmpty()?previousBootstrap:Set.copyOf(bootstrapMetadata);
                if(candidatesReset){
                    metadataCandidates.clear();metadataCandidates.addAll(streaming);metadataCandidates.addAll(bootstrap);
                    metadataCandidates.removeIf(key->{var value=content.get(key);return value!=null&&!value.refresh();});
                    for(var key:refreshMetadata)if(known.contains(key))metadataCandidates.add(key);
                    candidatesReset=false;
                }else{
                    HierarchySelector.changes(previousStreaming,streaming,(key,present)->reconcileCandidate(key,streaming,bootstrap));
                    var changedKeys=new HashSet<>(changes.keySet());changedKeys.addAll(disk.keySet());changedKeys.addAll(bootstrapChanged);
                    for(var key:changedKeys)reconcileCandidate(key,streaming,bootstrap);
                }
                previousDesired=desired;previousStreaming=streaming;coarseMetadata=coarse;previousBootstrap=bootstrap;
                // An intact old mesh may be outside the current desired cut while
                // its replacement is baking. Keep that refresh alive once saved.
                var candidates=metadataCandidates;
                var ranks=new HashMap<LodNodeKey,Double>();
                // Complete nearby coverage rings before spending reads on distant detail.
                var ordered=LoadCandidates.select(candidates,candidates.size(),maxLevel,
                        key->readTier(key,current,camera,bootstrap.contains(key),nativeReady),key->{
                    if(camera!=null&&key.level()==0&&camera.visible(key)&&!nativeReady.ready(key)
                            &&SourceSurfaceHints.preferred(surfaces,key,(int)Math.floor(current.y()/16)))return -3e8+camera.sourcePriority(key);
                    var parent=key.level()<maxLevel?key.parent():key;
                    return ranks.computeIfAbsent(parent,p->{
                        long bytes=0;for(var child:p.children()){var hint=content.get(child);bytes+=hint==null?65536:hint.bytes();}
                        var hint=content.get(p);return camera==null?p.distanceSquaredTo(current.x(),current.y(),current.z()):camera.streamingPriority(p,hint==null?0:hint.code(),bytes);
                    });
                });
                // Freeze large collections before taking the producer lock. A client
                // metadata update must never wait for a whole-world set conversion.
                Set<LodNodeKey> frozenBootstrap=bootstrap;
                long nanos=System.nanoTime()-started;
                synchronized(this){if(epoch==workEpoch&&!closed){if(view!=null)latest=new Plan(++revision,current,camera,desired,streaming,frozenBootstrap,ordered,nanos);completed=version;}}
            }
        }catch(Throwable error){failure=error;synchronized(this){running=false;notifyAll();}}
    }
    // Worker-owned metadata; clear() only advances the epoch and never races these maps.
    private long metadataEpoch=-1;
    private final HashSet<LodNodeKey> knownMetadata=new HashSet<>();
    private final HashMap<LodNodeKey,Resident> residentMetadata=new HashMap<>();
    private final HashSet<LodNodeKey> refreshMetadata=new HashSet<>(),metadataCandidates=new HashSet<>(),bootstrapMetadata=new HashSet<>();
    private Set<LodNodeKey> coverageCut=Set.of(),coarseMetadata=Set.of(),previousBootstrap=Set.of();
    private boolean candidatesReset=true;
    private long selectionBuilds;
    long selectionBuilds(){return selectionBuilds;}
    private void updateBootstrap(LodNodeKey key,Set<LodNodeKey> coarse,Set<LodNodeKey> cut,Set<LodNodeKey> changed){
        boolean needed=coarse.contains(key)&&!index.coveredByAncestor(key,cut)&&cutCoverage.getLong(key)<key.volumeSections();
        if(needed?bootstrapMetadata.add(key):bootstrapMetadata.remove(key))changed.add(key);
    }
    private void reconcileCandidate(LodNodeKey key,Set<LodNodeKey> streaming,Set<LodNodeKey> bootstrap){
        var value=residentMetadata.get(key);boolean wanted=knownMetadata.contains(key)&&(value!=null&&value.refresh()||value==null&&(streaming.contains(key)||bootstrap.contains(key)));
        if(wanted)metadataCandidates.add(key);else metadataCandidates.remove(key);
    }
    private final it.unimi.dsi.fastutil.objects.Object2LongOpenHashMap<LodNodeKey> cutCoverage=new it.unimi.dsi.fastutil.objects.Object2LongOpenHashMap<>();
    private HierarchySelector.Index index;
    private Set<LodNodeKey> previousDesired=Set.of(),previousStreaming=Set.of();
    Plan latest(){return latest;}
    Throwable failure(){return failure;}
    private boolean idleUnstarted(){return !running&&metadataEpoch<0&&requested==0&&diskChanges.isEmpty()&&residentChanges.isEmpty()&&view==null&&latest==null;}
    synchronized void clear(){
        if(closed)return;
        if(idleUnstarted()){epoch++;failure=null;return;}
        epoch++;requested=1;completed=0;diskChanges.clear();residentChanges.clear();view=null;screen=null;selected=Set.of();surfaceHints=Map.of();nativeCoverage=NO_NATIVE;latest=null;failure=null;
        schedule(); // Release the previous world's metadata even if the user stays at the menu.
    }
    synchronized void awaitIdle(long millis)throws InterruptedException{
        long deadline=System.nanoTime()+millis*1_000_000L;while(running&&System.nanoTime()<deadline)wait(Math.max(1,(deadline-System.nanoTime())/1_000_000L));
    }
    @Override public synchronized void close(){closed=true;epoch++;diskChanges.clear();residentChanges.clear();latest=null;worker.shutdownNow();}
}
