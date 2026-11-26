package dev.farfield.lod.hierarchy;

import dev.farfield.api.remote.*;
import dev.farfield.lod.VoxelTile;
import java.io.IOException;
import java.util.*;

/** Disposable derived namespace. Preview cells never enter real records, facts or parent reduction. */
final class PreviewOverlay implements AutoCloseable {
    /**
     * farfield.previewKeepAncestors (default off): an estimate stays until real terrain covers its whole node, so a
     * partially generated area keeps its estimate instead of opening a hole; the renderer only splits a node once
     * every child region is ready.
     */
    static final boolean KEEP_ANCESTORS=Boolean.getBoolean("farfield.previewKeepAncestors");
    private static final boolean TRACE=Boolean.getBoolean("farfield.traceDiskKeys");
    private static final int MAX_NODES=32768;
    private static final long MAX_BYTES=2L*1024*1024*1024;
    private final RocksDerivedStorage records;
    private final Map<LodNodeKey,Set<LodNodeKey>> descendants=new HashMap<>();
    private final Set<LodNodeKey> keys=new HashSet<>();
    private final Map<LodNodeKey,Long> costs=new HashMap<>();private final long limit;private long bytes;
    PreviewOverlay(RocksDerivedStorage owner)throws IOException{this(owner,MAX_BYTES);}
    PreviewOverlay(RocksDerivedStorage owner,long limit)throws IOException{this.limit=limit;records=owner.previewStore();records.clearResource();}
    Set<LodNodeKey> keys(){return Set.copyOf(keys);}
    /** Ancestors are kept only under KEEP_ANCESTORS; otherwise real terrain below already removed them. */
    boolean holds(LodNodeKey key){return KEEP_ANCESTORS&&keys.contains(key);}
    /**
     * farfield.heldPreviews: a kept estimate is read without the facts stamp. Stamped like real derived records, it went
     * stale on the first native column or capture inside its node, so it loaded as missing and the area stayed blank.
     */
    private static final boolean UNSTAMPED=KEEP_ANCESTORS&&Boolean.getBoolean("farfield.heldPreviews");
    boolean contains(LodNodeKey key)throws IOException{return keys.contains(key)&&(UNSTAMPED?records.containsUnstamped(key):records.contains(key));}
    Optional<VoxelTile> load(LodNodeKey key)throws IOException{return keys.contains(key)?UNSTAMPED?records.loadUnstamped(key):records.load(key):Optional.empty();}
    long version(LodNodeKey key)throws IOException{return Math.addExact(1L<<62,records.contentVersion(key));}
    int size(){return keys.size();}
    long bytes(){return bytes;}
    Map<LodNodeKey,RemoteCommitResult.SectionStatus> put(String source,RemoteCoarseBatch batch,RocksDerivedStorage real)throws IOException{
        var statuses=new LinkedHashMap<LodNodeKey,RemoteCommitResult.SectionStatus>();var updates=new LinkedHashMap<LodNodeKey,VoxelTile>();long projected=bytes;
        for(var entry:batch.tiles().entrySet()){
            var key=entry.getKey();var old=records.remoteReceipt(key);var status=RemoteCommitResult.SectionStatus.STORED;
            long cost=512+dev.farfield.lod.VoxelMemory.estimatedBytes(entry.getValue()),delta=cost-costs.getOrDefault(key,0L);
            if((KEEP_ANCESTORS?real.realCovers(key):real.realClaimed(key))||projected+delta>limit||!keys.contains(key)&&keys.size()+updates.size()>=MAX_NODES){
                status=RemoteCommitResult.SectionStatus.STALE;
                if(TRACE&&key.level()>=3)dev.farfield.FarField.LOGGER.info("FarField preview refused {} covered={} bytes={} nodes={}",key,
                        KEEP_ANCESTORS?real.realCovers(key):real.realClaimed(key),projected+delta>limit,keys.size()+updates.size()>=MAX_NODES);
            }
            else if(keys.contains(key)&&old!=null&&old.source().equals(source)&&old.revision()>=batch.revision()){
                if(old.revision()==batch.revision()&&!old.hash().equals(batch.sourceHash()))throw new IOException("Preview revision changed contents");
                status=old.revision()==batch.revision()?RemoteCommitResult.SectionStatus.DUPLICATE:RemoteCommitResult.SectionStatus.STALE;
            }else{updates.put(key,entry.getValue());projected+=delta;}
            statuses.put(key,status);
        }
        records.commit(updates,Set.of(),new RocksDerivedStorage.RemoteReceipt(source,batch.revision(),batch.sourceHash()));
        bytes=projected;updates.forEach((key,tile)->costs.put(key,512+dev.farfield.lod.VoxelMemory.estimatedBytes(tile)));
        for(var key:updates.keySet())if(keys.add(key))for(var parent=key;;parent=parent.parent()){
            descendants.computeIfAbsent(parent,k->new HashSet<>()).add(key);if(parent.level()==HierarchyStorage.DEFAULT_MAX_LEVEL)break;
        }
        return Map.copyOf(statuses);
    }
    Set<LodNodeKey> forgetOverlapping(Collection<LodNodeKey> real){
        var removed=new HashSet<LodNodeKey>();
        for(var key:real){var below=descendants.get(key);if(below!=null)removed.addAll(below);
            if(KEEP_ANCESTORS){if(keys.contains(key))removed.add(key);continue;} // coarser estimates stay until covered
            for(var parent=key;;parent=parent.parent()){if(keys.contains(parent))removed.add(parent);if(parent.level()==HierarchyStorage.DEFAULT_MAX_LEVEL)break;}}
        if(TRACE)for(var key:removed)if(key.level()>=3)dev.farfield.FarField.LOGGER.info("FarField preview forgotten {}",key);
        for(var key:removed){keys.remove(key);for(var parent=key;;parent=parent.parent()){
            var below=descendants.get(parent);if(below!=null){below.remove(key);if(below.isEmpty())descendants.remove(parent);}if(parent.level()==HierarchyStorage.DEFAULT_MAX_LEVEL)break;}}
        return removed;
    }
    Set<LodNodeKey> forgetCovered(Collection<LodNodeKey> covered){
        var removed=new HashSet<LodNodeKey>();
        for(var key:covered){
            var below=descendants.get(key);if(below!=null)removed.addAll(below);
            if(keys.contains(key))removed.add(key);
        }
        if(removed.isEmpty())return Set.of();
        for(var key:removed){keys.remove(key);for(var parent=key;;parent=parent.parent()){
            var below=descendants.get(parent);if(below!=null){below.remove(key);if(below.isEmpty())descendants.remove(parent);}if(parent.level()==HierarchyStorage.DEFAULT_MAX_LEVEL)break;}}
        return removed;
    }
    void retire(Set<LodNodeKey> removed)throws IOException{records.commit(Map.of(),removed);for(var key:removed){var cost=costs.remove(key);if(cost!=null)bytes-=cost;}}
    @Override public void close()throws IOException{try{records.clearResource();}finally{records.close();keys.clear();descendants.clear();costs.clear();bytes=0;}}
}
