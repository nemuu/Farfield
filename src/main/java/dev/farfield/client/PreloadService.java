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
    private long epoch,requested,completed,revision;
    private boolean running,closed;
    private volatile Plan latest;
    private volatile Throwable failure;

    PreloadService(int maxLevel){this.maxLevel=maxLevel;}
    synchronized void disk(LodNodeKey key,boolean present){if(!closed)diskChanges.put(key,present);}
    synchronized void resident(LodNodeKey key,int code,long bytes){if(!closed)residentChanges.put(key,new Resident(code,bytes,false));}
    synchronized void refresh(LodNodeKey key){if(!closed)residentChanges.put(key,new Resident(0,0,true));}
    synchronized void missing(LodNodeKey key){if(!closed)residentChanges.put(key,null);}
    synchronized void request(HierarchySelector.View next,ScreenSpaceView camera,Set<LodNodeKey> cut){
        if(closed)return;
        if(next.equals(view)&&Objects.equals(camera,screen)&&selected==cut&&diskChanges.isEmpty()&&residentChanges.isEmpty())return;
        view=next;screen=camera;selected=cut;requested++;
        schedule();
    }
    /** Keep detached metadata current during capture-only use without planning a view. */
    synchronized void maintain(){if(!closed&&view==null&&(!diskChanges.isEmpty()||!residentChanges.isEmpty())){requested++;schedule();}}
    synchronized void pause(){if(closed)return;view=null;screen=null;selected=Set.of();latest=null;requested++;schedule();}
    private void schedule(){if(!running){running=true;worker.execute(this::drain);}}
    private void drain(){
        long ownerEpoch=-1;
        var known=new HashSet<LodNodeKey>();var residents=new HashMap<LodNodeKey,Resident>();
        // These variables survive successive batches within this worker invocation. The
        // owner fields below preserve them when an idle worker is scheduled again.
        try{
            for(;;){
                Map<LodNodeKey,Boolean> disk;Map<LodNodeKey,Resident> changes;
                HierarchySelector.View current;ScreenSpaceView camera;Set<LodNodeKey> cut;long workEpoch,version;
                synchronized(this){
                    if(closed||completed==requested){running=false;notifyAll();return;}
                    workEpoch=epoch;version=requested;current=view;camera=screen;cut=selected;
                    disk=diskChanges;diskChanges=new HashMap<>();changes=residentChanges;residentChanges=new HashMap<>();
                }
                if(ownerEpoch!=workEpoch){
                    if(metadataEpoch!=workEpoch){knownMetadata.clear();residentMetadata.clear();cutCoverage.clear();index=new HierarchySelector.Index(Set.of(),maxLevel);metadataEpoch=workEpoch;previousDesired=previousStreaming=Set.of();}
                    known=knownMetadata;residents=residentMetadata;ownerEpoch=workEpoch;
                }
                long started=System.nanoTime();
                for(var e:disk.entrySet())if(e.getValue()){if(known.add(e.getKey()))index.add(e.getKey());}
                    else if(known.remove(e.getKey()))index.remove(e.getKey());
                for(var e:changes.entrySet())if(e.getValue()==null)residents.remove(e.getKey());else residents.put(e.getKey(),e.getValue());
                if(current==null){synchronized(this){if(epoch==workEpoch&&!closed)completed=version;}continue;}
                Map<LodNodeKey,Resident> content=residents;
                var desired=camera==null?HierarchySelector.selectSet(index,current):HierarchySelector.selectSet(index,current,
                        key->{var value=content.get(key);return camera.refine(key,value==null?0:value.code());});
                if(desired.equals(previousDesired))desired=previousDesired;
                var stream=new HashSet<>(desired);index.addAvailableAncestors(desired,stream);
                Set<LodNodeKey> streaming=stream.equals(previousStreaming)?previousStreaming:Set.copyOf(stream);
                previousDesired=desired;previousStreaming=streaming;
                cutCoverage.clear();java.util.function.ObjLongConsumer<LodNodeKey> addCoverage=cutCoverage::addTo;
                for(var node:cut)index.forEachAncestor(node,node.volumeSections(),addCoverage);
                var bootstrap=new HashSet<LodNodeKey>();
                for(var coarse:HierarchySelector.coarsestCoverSet(index,current)){
                    if(!index.coveredByAncestor(coarse,cut)&&cutCoverage.getLong(coarse)<coarse.volumeSections())bootstrap.add(coarse);
                }
                var candidates=new HashSet<>(streaming);candidates.addAll(bootstrap);
                // An intact old mesh may be outside the current desired cut while
                // its replacement is baking. Keep that refresh alive once saved.
                for(var entry:residents.entrySet())if(entry.getValue().refresh()){
                    if(known.contains(entry.getKey()))candidates.add(entry.getKey());
                }else candidates.remove(entry.getKey());
                var ranks=new HashMap<LodNodeKey,Double>();
                // On-screen nodes (and, by the conservative bounds test, their ancestors) precede off-screen work.
                var ordered=LoadCandidates.select(candidates,candidates.size(),maxLevel,key->bootstrap.contains(key)?0:camera!=null&&camera.visible(key)?1:2,key->{
                    var parent=key.level()<maxLevel?key.parent():key;
                    return ranks.computeIfAbsent(parent,p->{
                        long bytes=0;for(var child:p.children()){var hint=content.get(child);bytes+=hint==null?65536:hint.bytes();}
                        var hint=content.get(p);return camera==null?p.distanceSquaredTo(current.x(),current.y(),current.z()):camera.workPriority(p,hint==null?0:hint.code(),bytes);
                    });
                });
                // Freeze large collections before taking the producer lock. A client
                // metadata update must never wait for a whole-world set conversion.
                Set<LodNodeKey> frozenBootstrap=Set.copyOf(bootstrap);
                long nanos=System.nanoTime()-started;
                synchronized(this){if(epoch==workEpoch&&!closed){if(view!=null)latest=new Plan(++revision,current,camera,desired,streaming,frozenBootstrap,ordered,nanos);completed=version;}}
            }
        }catch(Throwable error){failure=error;synchronized(this){running=false;notifyAll();}}
    }
    // Worker-owned metadata; clear() only advances the epoch and never races these maps.
    private long metadataEpoch=-1;
    private final HashSet<LodNodeKey> knownMetadata=new HashSet<>();
    private final HashMap<LodNodeKey,Resident> residentMetadata=new HashMap<>();
    private final it.unimi.dsi.fastutil.objects.Object2LongOpenHashMap<LodNodeKey> cutCoverage=new it.unimi.dsi.fastutil.objects.Object2LongOpenHashMap<>();
    private HierarchySelector.Index index;
    private Set<LodNodeKey> previousDesired=Set.of(),previousStreaming=Set.of();
    Plan latest(){return latest;}
    Throwable failure(){return failure;}
    synchronized void clear(){
        if(closed)return;
        epoch++;requested=1;completed=0;diskChanges.clear();residentChanges.clear();view=null;screen=null;selected=Set.of();latest=null;failure=null;
        schedule(); // Release the previous world's metadata even if the user stays at the menu.
    }
    synchronized void awaitIdle(long millis)throws InterruptedException{
        long deadline=System.nanoTime()+millis*1_000_000L;while(running&&System.nanoTime()<deadline)wait(Math.max(1,(deadline-System.nanoTime())/1_000_000L));
    }
    @Override public synchronized void close(){closed=true;epoch++;diskChanges.clear();residentChanges.clear();latest=null;worker.shutdownNow();}
}
