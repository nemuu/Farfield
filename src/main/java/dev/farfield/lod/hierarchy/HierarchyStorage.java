package dev.farfield.lod.hierarchy;

import dev.farfield.lod.VoxelTile;
import dev.farfield.lod.VoxelMemory;
import dev.farfield.lod.selection.StreamingWindow;
import dev.farfield.lod.storage.WorldDatabase;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.util.*;

/** One I/O owner; resource records and their ancestors commit together in the shared world database. */
public final class HierarchyStorage implements AutoCloseable {
    public static final int DEFAULT_MAX_LEVEL=7;
    public static final String NAMESPACE=WorldDatabase.NAMESPACE;
    private static final long CACHE_BYTES=56L*1024*1024;
    private final int maxLevel;
    private final Integer dimensionMinY,dimensionHeight;
    private final RocksDerivedStorage records;
    private PreviewOverlay previews;
    private record Cached(VoxelTile tile,long stamp,long bytes) {}
    private final LinkedHashMap<LodNodeKey,Cached> decoded=new LinkedHashMap<>(256,.75f,true);
    private final Set<LodNodeKey> invalidatedKeys=new LinkedHashSet<>(),discardedKeys=new HashSet<>(),blockedKeys=new HashSet<>();
    private final Set<LodNodeKey> upperRepairs=new LinkedHashSet<>(),repairedKeys=new LinkedHashSet<>();
    // Display coverage is distinct from current facts. Only fallbacks validated in this
    // session may survive later local fact arrivals; stale disk entries never activate themselves.
    private final Set<LodNodeKey> remoteCoverage=new HashSet<>(),refreshCoverage=new HashSet<>();
    private long cacheBytes,patchedOctants;

    /** Standalone fixtures own their database and must close before reopening its path. */
    public HierarchyStorage(Path root){this(new RocksDerivedStorage(root),DEFAULT_MAX_LEVEL,null,null);}
    public HierarchyStorage(Path root,int maxLevel){this(new RocksDerivedStorage(root),maxLevel,null,null);}
    public HierarchyStorage(Path root,int minY,int height){this(new RocksDerivedStorage(root),DEFAULT_MAX_LEVEL,minY,height);}
    public HierarchyStorage(WorldDatabase database,String resource,int minY,int height){
        this(new RocksDerivedStorage(database,resource),DEFAULT_MAX_LEVEL,minY,height);
    }
    private HierarchyStorage(RocksDerivedStorage records,int maxLevel,Integer minY,Integer height){
        if(maxLevel<0||maxLevel>RegionPyramid.MAX_STORED_LEVEL)throw new IllegalArgumentException("Unsupported maximum level");
        if(minY!=null&&(height<=0||minY%16!=0||height%16!=0))throw new IllegalArgumentException("Dimension must be section aligned");
        this.records=records;this.maxLevel=maxLevel;dimensionMinY=minY;dimensionHeight=height;
    }
    public int maxLevel(){return maxLevel;}
    /** The physical database directory, never a fabricated per-node or region file. */
    public Path storageFile(LodNodeKey key){checkLevel(key);return records.directory();}
    public long decodedCacheBytes(){return cacheBytes;}
    public long payloadLoads(){return records.payloadLoads();}
    public long patchedOctants(){return patchedOctants;}
    public long recoveredTailBytes(){return 0;}
    public long committedBatches(){return records.committedBatches();}
    public long contentVersion(LodNodeKey key)throws IOException{
        if(exterior(key))return 0;
        // Ordinary geometry stamps keep the direct path while the optional overlay is absent.
        return previews!=null&&knownPreview(key)&&!isKnown(key)?previews.version(key):records.contentVersion(key);
    }
    public long revision()throws IOException{return records.revision();}
    private boolean isKnown(LodNodeKey key)throws IOException{
        if(exterior(key))return true;
        if(blockedKeys.contains(key))return false;
        Cached cached=decoded.get(key);
        if(cached!=null){
            if(cached.stamp==records.nodeStamp(key)||remoteCoverage.contains(key))return true;
            uncache(key);invalidatedKeys.add(key);
        }
        try{
            if(remoteCoverage.contains(key))return true;
            boolean known=records.contains(key);
            if(known&&key.level()>0&&records.remoteReceipt(key)!=null)remoteCoverage.add(key);
            return known;
        }
        catch(RocksDerivedStorage.CorruptRecordException corrupt){discardCorrupt(key,corrupt);return false;}
    }
    public boolean contains(LodNodeKey key)throws IOException{
        checkLevel(key);if(isKnown(key)){scheduleUpper(key);return true;}return knownPreview(key);
    }
    public boolean isKnownEmpty(LodNodeKey key)throws IOException{
        checkLevel(key);if(exterior(key))return true;if(blockedKeys.contains(key))return false;
        var cached=decoded.get(key);
        boolean empty=cached!=null&&cached.stamp==records.nodeStamp(key)?cached.tile.isKnownEmpty():records.isKnownEmpty(key);
        if(empty)scheduleUpper(key);return empty;
    }
    private boolean locallyKnown(LodNodeKey key)throws IOException{
        return exterior(key)||isKnown(key)&&records.remoteReceipt(key)==null;
    }
    public int remoteCoverageNodes(){return remoteCoverage.size();}
    public int refreshingCoverageNodes(){return refreshCoverage.size();}
    private boolean knownPreview(LodNodeKey key)throws IOException{
        if(previews==null)return false;
        try{return previews.contains(key);}catch(RocksDerivedStorage.CorruptRecordException corrupt){removeOverlappingPreviews(List.of(key));return false;}
    }
    public int previewNodes(){return previews==null?0:previews.size();}
    public long previewBytes(){return previews==null?0:previews.bytes();}
    public Set<LodNodeKey> previewKeys(){return previews==null?Set.of():previews.keys();}
    public void clearPreviews()throws IOException{
        if(previews==null)return;var old=previews;previews=null;
        invalidatedKeys.addAll(old.keys());discardedKeys.addAll(old.keys());old.close();
    }
    public Map<LodNodeKey,dev.farfield.api.remote.RemoteCommitResult.SectionStatus> importPreview(String source,dev.farfield.api.remote.RemoteCoarseBatch batch)throws IOException{
        for(var key:batch.tiles().keySet()){checkLevel(key);if(exterior(key))throw new IllegalArgumentException("Preview outside dimension");}
        if(previews==null)previews=new PreviewOverlay(records);return previews.put(source,batch,records);
    }
    private void removeOverlappingPreviews(Collection<LodNodeKey> real)throws IOException{
        if(previews==null)return;var removed=previews.forgetOverlapping(real);invalidatedKeys.addAll(removed);discardedKeys.addAll(removed);
        previews.retire(removed);
    }
    /** Only vertical space outside the dimension is provably empty; horizontal gaps remain unknown. */
    public static boolean exterior(LodNodeKey key,int minY,int height) {
        return (long)key.originBlockY()+key.spanBlocks()<=minY||key.originBlockY()>=(long)minY+height;
    }
    public boolean exterior(LodNodeKey key){return dimensionMinY!=null&&exterior(key,dimensionMinY,dimensionHeight);}
    public Set<LodNodeKey> withExteriorChildren(Collection<LodNodeKey> source) {
        var result=new HashSet<>(source);
        if(dimensionMinY!=null)for(var key:source)if(key.level()>0&&!exterior(key))
            for(var child:key.children())if(exterior(child))result.add(child);
        return result;
    }
    /** Facts invalidate disk stamps immediately; a renderer may retain its last valid mesh until replacement. */
    public void invalidateSourceChanges(Collection<LodNodeKey> leaves)throws IOException{
        removeOverlappingPreviews(leaves);
        var affected=new HashSet<LodNodeKey>();
        for(var leaf:leaves){if(leaf.level()!=0)throw new IllegalArgumentException("Expected source leaf");affected.add(leaf);addAncestors(leaf,affected);}
        for(var key:affected){
            if(remoteCoverage.contains(key)){refreshCoverage.add(key);continue;}
            uncache(key);invalidatedKeys.add(key);
        }
    }
    public void discardSourceLeaves(Collection<LodNodeKey> leaves)throws IOException{
        var removed=new HashSet<LodNodeKey>();
        for(var leaf:leaves){if(leaf.level()!=0)throw new IllegalArgumentException("Expected source leaf");removed.add(leaf);addAncestors(leaf,removed);}
        for(var key:removed){remoteCoverage.remove(key);refreshCoverage.remove(key);uncache(key);invalidatedKeys.add(key);discardedKeys.add(key);blockedKeys.add(key);}
        records.commit(Map.of(),removed);blockedKeys.removeAll(removed);
    }
    public void clearResource()throws IOException{
        clearPreviews();
        records.clearResource();decoded.clear();cacheBytes=0;invalidatedKeys.clear();discardedKeys.clear();blockedKeys.clear();upperRepairs.clear();repairedKeys.clear();remoteCoverage.clear();refreshCoverage.clear();
    }
    public Set<LodNodeKey> listKnownKeys()throws IOException{
        var keys=records.listKeys();keys.addAll(remoteCoverage);if(previews!=null)keys.addAll(previews.keys());keys.removeIf(k->k.level()>maxLevel||blockedKeys.contains(k)||exterior(k));return Set.copyOf(withExteriorChildren(keys));
    }
    public WindowScan scanWindow(StreamingWindow window){return new WindowScan(window);}
    public boolean containsColumn(int x,int z,int minY,int height)throws IOException{
        for(int y=minY>>4;y<(minY+height)>>4;y++)if(!isKnown(new LodNodeKey(0,x,y,z)))return false;return true;
    }
    public Optional<VoxelTile> load(LodNodeKey key)throws IOException{
        var real=loadReal(key);if(real.isPresent()||previews==null)return real;
        try{return previews.load(key);}catch(RocksDerivedStorage.CorruptRecordException corrupt){removeOverlappingPreviews(List.of(key));return Optional.empty();}
    }
    private Optional<VoxelTile> loadReal(LodNodeKey key)throws IOException{
        if(exterior(key)){checkLevel(key);return Optional.of(VoxelTile.emptyBrick(key.originChunkX(),key.originChunkZ(),key.originBlockY(),1<<key.level()));}
        checkLevel(key);if(blockedKeys.contains(key))return Optional.empty();
        Cached cached=decoded.get(key);
        if(cached!=null){
            if(cached.stamp==records.nodeStamp(key)||remoteCoverage.contains(key))return Optional.of(cached.tile);
            uncache(key);invalidatedKeys.add(key);
        }
        try{
            var tile=remoteCoverage.contains(key)?records.loadRetainedCoverage(key):records.load(key);
            if(tile.isPresent()){
                if(key.level()>0&&records.remoteReceipt(key)!=null)remoteCoverage.add(key);
                cache(key,tile.get());
            }
            return tile;
        }
        catch(RocksDerivedStorage.CorruptRecordException corrupt){discardCorrupt(key,corrupt);return Optional.empty();}
    }
    private void discardCorrupt(LodNodeKey key,IOException cause)throws IOException{
        var removed=new HashSet<LodNodeKey>();removed.add(key);addAncestors(key,removed);
        for(var invalid:removed){remoteCoverage.remove(invalid);refreshCoverage.remove(invalid);uncache(invalid);invalidatedKeys.add(invalid);discardedKeys.add(invalid);blockedKeys.add(invalid);}
        try{records.commit(Map.of(),removed);blockedKeys.removeAll(removed);}
        catch(IOException failure){failure.addSuppressed(cause);throw failure;}
    }
    public void save(LodNodeKey key,VoxelTile tile)throws IOException{
        checkLevel(key);RegionPyramid.validate(key,tile);
        if(key.level()==0){updateLeaves(Map.of(key,tile),false);return;}
        records.claimReal(List.of(key));
        var removed=new HashSet<LodNodeKey>();addAncestors(key,removed);
        retainRemoteCoverage(removed);
        records.commit(Map.of(key,tile),removed);removeOverlappingPreviews(List.of(key));discardedKeys.remove(key);publish(Map.of(key,tile),removed);
    }
    /** Atomically stamp coarse fallback without replacing a locally reconstructed node or any native fact. */
    public Map<LodNodeKey,dev.farfield.api.remote.RemoteCommitResult.SectionStatus> importRemote(
            String source,dev.farfield.api.remote.RemoteCoarseBatch batch)throws IOException{
        var updates=new LinkedHashMap<LodNodeKey,VoxelTile>();
        var result=new LinkedHashMap<LodNodeKey,dev.farfield.api.remote.RemoteCommitResult.SectionStatus>();
        for(var entry:batch.tiles().entrySet()){
            var key=entry.getKey();checkLevel(key);var receipt=records.remoteReceipt(key);boolean known=records.contains(key);
            var status=dev.farfield.api.remote.RemoteCommitResult.SectionStatus.STORED;
            if(receipt!=null&&receipt.source().equals(source)&&receipt.revision()==batch.revision()&&!receipt.hash().equals(batch.sourceHash()))
                throw new IOException("Remote coarse revision changed contents");
            if(known&&receipt==null||receipt!=null&&receipt.source().equals(source)&&receipt.revision()>batch.revision())
                status=dev.farfield.api.remote.RemoteCommitResult.SectionStatus.STALE;
            else if(known&&receipt!=null&&receipt.source().equals(source)&&receipt.revision()==batch.revision())
                status=dev.farfield.api.remote.RemoteCommitResult.SectionStatus.DUPLICATE;
            else updates.put(key,entry.getValue());
            result.put(key,status);
        }
        // Parent fallbacks remain until the renderer can atomically replace their whole covered group.
        records.claimReal(batch.tiles().keySet());
        records.commit(updates,Set.of(),new RocksDerivedStorage.RemoteReceipt(source,batch.revision(),batch.sourceHash()));
        for(var entry:result.entrySet())if(entry.getValue()!=dev.farfield.api.remote.RemoteCommitResult.SectionStatus.STALE){
            remoteCoverage.add(entry.getKey());refreshCoverage.remove(entry.getKey());
        }
        removeOverlappingPreviews(batch.tiles().keySet());discardedKeys.removeAll(batch.tiles().keySet());
        publish(updates,Set.of());return Map.copyOf(result);
    }
    public Map<LodNodeKey,VoxelTile> splitColumn(VoxelTile column){
        if(column.width()!=16||column.depth()!=16||column.cellSize()!=1||column.minY()%16!=0||column.height()%16!=0)
            throw new IllegalArgumentException("Expected section-aligned unit-voxel column");
        int start=column.minY(),end=Math.addExact(start,column.height());
        if(dimensionMinY!=null){
            if(start!=dimensionMinY||column.height()!=dimensionHeight)throw new IllegalArgumentException("Column dimension mismatch");
        }
        var bricks=new LinkedHashMap<LodNodeKey,VoxelTile>();
        for(int y=start;y<end;y+=16)bricks.put(new LodNodeKey(0,column.chunkX(),y>>4,column.chunkZ()),column.sliceY(y-column.minY(),16));
        return Collections.unmodifiableMap(bricks);
    }
    public Map<LodNodeKey,VoxelTile> update(VoxelTile column)throws IOException{return updateBatch(List.of(column));}
    public Map<LodNodeKey,VoxelTile> updateBatch(Collection<VoxelTile> columns)throws IOException{
        var leaves=new LinkedHashMap<LodNodeKey,VoxelTile>();for(var column:columns)leaves.putAll(splitColumn(column));return updateLeaves(leaves,false);
    }
    public Map<LodNodeKey,VoxelTile> updateBricks(Collection<VoxelTile> bricks)throws IOException{
        var leaves=new LinkedHashMap<LodNodeKey,VoxelTile>();
        for(var brick:bricks){
            var key=new LodNodeKey(0,brick.chunkX(),Math.floorDiv(brick.minY(),16),brick.chunkZ());RegionPyramid.validate(key,brick);
            if(dimensionMinY!=null&&(brick.minY()<dimensionMinY||brick.minY()+16>dimensionMinY+dimensionHeight))throw new IllegalArgumentException("Captured section outside dimension");
            leaves.put(key,brick);
        }
        return updateLeaves(leaves,false);
    }
    /** Publish certified empty leaves first; ancestor synthesis is bounded background maintenance. */
    public Map<LodNodeKey,VoxelTile> updateEmptyBricks(Collection<VoxelTile> bricks)throws IOException{
        var changed=new LinkedHashMap<LodNodeKey,VoxelTile>();
        for(var tile:bricks){
            var key=new LodNodeKey(0,tile.chunkX(),Math.floorDiv(tile.minY(),16),tile.chunkZ());RegionPyramid.validate(key,tile);
            if(!tile.isKnownEmpty()||dimensionMinY!=null&&(tile.minY()<dimensionMinY||tile.minY()+16>dimensionMinY+dimensionHeight))
                throw new IllegalArgumentException("Invalid empty source certificate");
            var old=loadReal(key);if(old.isEmpty()||!old.get().isKnownEmpty())changed.put(key,tile);
        }
        if(changed.isEmpty()){
            for(var tile:bricks){var key=new LodNodeKey(0,tile.chunkX(),tile.minY()>>4,tile.chunkZ());
                if(key.level()<maxLevel&&!locallyKnown(key.parent()))upperRepairs.add(key.parent());}
            return Map.of();
        }
        if(previews!=null){records.claimReal(changed.keySet());removeOverlappingPreviews(changed.keySet());}
        records.commit(changed,Set.of());publish(changed,Set.of());
        for(var key:changed.keySet())if(key.level()<maxLevel)upperRepairs.add(key.parent());
        return Collections.unmodifiableMap(changed);
    }
    public Map<LodNodeKey,VoxelTile> importMissing(VoxelTile column)throws IOException{return updateLeaves(new LinkedHashMap<>(splitColumn(column)),true);}
    private Map<LodNodeKey,VoxelTile> updateLeaves(Map<LodNodeKey,VoxelTile> leaves,boolean missingOnly)throws IOException{
        long started=dev.farfield.diagnostics.PerformanceMetrics.start();
        try{return updateLeavesMeasured(leaves,missingOnly);}
        finally{dev.farfield.diagnostics.PerformanceMetrics.end(dev.farfield.diagnostics.PerformanceMetrics.Stage.HIERARCHY_UPDATE,started);}
    }
    private Map<LodNodeKey,VoxelTile> updateLeavesMeasured(Map<LodNodeKey,VoxelTile> leaves,boolean missingOnly)throws IOException{
        if(previews!=null){records.claimReal(leaves.keySet());removeOverlappingPreviews(leaves.keySet());}
        var changed=new LinkedHashMap<LodNodeKey,VoxelTile>();var deletions=new HashSet<LodNodeKey>();
        var affected=new LinkedHashMap<LodNodeKey,Map<LodNodeKey,VoxelTile>>();
        for(var entry:leaves.entrySet()){
            var key=entry.getKey();var tile=entry.getValue();var old=loadReal(key);
            boolean same=old.isPresent()&&(missingOnly||same(old.get(),tile));
            if(!same)changed.put(key,tile);
            if(maxLevel>0&&(!same||needsRepair(key)))affected.computeIfAbsent(key.parent(),ignored->new LinkedHashMap<>()).put(key,same?old.orElseThrow():tile);
        }
        for(int level=1;level<=maxLevel&&!affected.isEmpty();level++){
            var next=new LinkedHashMap<LodNodeKey,Map<LodNodeKey,VoxelTile>>();
            for(var entry:affected.entrySet()){
                var key=entry.getKey();boolean complete=true;
                for(var child:key.children())if(deletions.contains(child)||!changed.containsKey(child)&&!locallyKnown(child)){complete=false;break;}
                if(!complete){deletions.add(key);addAncestors(key,deletions);continue;}
                var previous=records.remoteReceipt(key)==null?loadReal(key):Optional.<VoxelTile>empty();VoxelTile parent;
                if(previous.isPresent()){
                    parent=RegionPyramid.patch(key,previous.get(),entry.getValue());patchedOctants+=entry.getValue().size();
                }else{
                    var children=new ArrayList<VoxelTile>(8);
                    for(var child:key.children())children.add(changed.containsKey(child)?changed.get(child):loadReal(child).orElseThrow(()->new IOException("Missing known child "+child)));
                    parent=RegionPyramid.combine(key,children);patchedOctants+=8;
                }
                deletions.remove(key);
                if(previous.isEmpty()||!same(previous.get(),parent)){
                    changed.put(key,parent);
                    if(level<maxLevel)next.computeIfAbsent(key.parent(),ignored->new LinkedHashMap<>()).put(key,parent);
                }else if(level<maxLevel&&needsRepair(key))next.computeIfAbsent(key.parent(),ignored->new LinkedHashMap<>()).put(key,parent);
            }
            affected=next;
        }
        deletions.removeAll(changed.keySet());
        // A partial local tree cannot revoke independently verified remote coverage.
        // It remains a fallback (never a complete local child) until a current replacement exists.
        retainRemoteCoverage(deletions);
        // Absent or stamp-stale ancestors cannot render; avoid rewriting their tombstones on unchanged captures.
        for(var iterator=deletions.iterator();iterator.hasNext();)if(!records.contains(iterator.next()))iterator.remove();
        records.commit(changed,deletions);publish(changed,deletions);
        return Collections.unmodifiableMap(changed);
    }
    private void retainRemoteCoverage(Set<LodNodeKey> removed){
        for(var key:removed)if(remoteCoverage.contains(key))refreshCoverage.add(key);
        removed.removeAll(remoteCoverage);
    }
    private void publish(Map<LodNodeKey,VoxelTile> updates,Set<LodNodeKey> deletions)throws IOException{
        for(var key:deletions){remoteCoverage.remove(key);refreshCoverage.remove(key);uncache(key);invalidatedKeys.add(key);blockedKeys.remove(key);}
        for(var entry:updates.entrySet()){
            if(records.remoteReceipt(entry.getKey())==null){remoteCoverage.remove(entry.getKey());refreshCoverage.remove(entry.getKey());}
            cache(entry.getKey(),entry.getValue());invalidatedKeys.remove(entry.getKey());discardedKeys.remove(entry.getKey());blockedKeys.remove(entry.getKey());
        }
    }
    private boolean needsRepair(LodNodeKey leaf)throws IOException{
        for(var key=leaf;key.level()<maxLevel;){key=key.parent();if(!locallyKnown(key))return true;}return false;
    }
    private void addAncestors(LodNodeKey child,Set<LodNodeKey> target){
        for(var key=child;key.level()<maxLevel;){key=key.parent();target.add(key);}
    }
    /**
     * Disk-invalid nodes, with destructive failures distinguished from ordinary refreshes. Previews are invalidated
     * nodes whose estimate the overlay still holds: they change content but remain loadable.
     */
    public record Invalidations(Set<LodNodeKey> keys,Set<LodNodeKey> discarded,Set<LodNodeKey> previews) {
        public Invalidations {
            keys=Set.copyOf(keys);discarded=Set.copyOf(discarded);previews=Set.copyOf(previews);
            if(!keys.containsAll(discarded)||!keys.containsAll(previews))throw new IllegalArgumentException("Discarded and held nodes must be invalidated");
        }
        public Invalidations(Set<LodNodeKey> keys,Set<LodNodeKey> discarded){this(keys,discarded,Set.of());}
        public boolean isEmpty(){return keys.isEmpty();}
        /** A replacement became loadable; retain its old GPU fallback until the replacement uploads. */
        public Invalidations withRefreshed(Set<LodNodeKey> refreshed){
            if(refreshed.isEmpty())return this;
            var all=new HashSet<>(keys);all.addAll(refreshed);return new Invalidations(all,discarded,previews);
        }
        public Invalidations withDiscarded(Set<LodNodeKey> failures){
            if(failures.isEmpty())return this;
            var all=new HashSet<>(keys);all.addAll(failures);
            var hard=new HashSet<>(discarded);hard.addAll(failures);
            var held=new HashSet<>(previews);held.removeAll(failures);
            return new Invalidations(all,hard,held);
        }
    }
    /**
     * farfield.heldPreviews (default off): with previewKeepAncestors an estimate outlives the real changes below it,
     * so its key is reported as held. Without this the client forgot the key on the first real fact inside the node
     * and drew nothing there until every leaf had been rebuilt.
     */
    private static final boolean HELD_PREVIEWS=Boolean.getBoolean("farfield.heldPreviews");
    public Invalidations drainInvalidations(){
        var held=new HashSet<LodNodeKey>();
        if(HELD_PREVIEWS&&previews!=null)for(var key:invalidatedKeys)if(!discardedKeys.contains(key)&&previews.holds(key))held.add(key);
        var changes=new Invalidations(invalidatedKeys,discardedKeys,held);
        invalidatedKeys.clear();discardedKeys.clear();return changes;
    }
    public Set<LodNodeKey> drainRepairedKeys(){var result=Set.copyOf(repairedKeys);repairedKeys.clear();return result;}
    public int pendingRepairCount(){return upperRepairs.size();}
    private void scheduleUpper(LodNodeKey key)throws IOException {
        if(key.level()<maxLevel&&!exterior(key)&&records.remoteReceipt(key)==null&&!locallyKnown(key.parent()))upperRepairs.add(key.parent());
    }
    /** Resume missing local parents at any level; every merge still requires eight current known children. */
    public void repairUpper(int count)throws IOException {
        for(int n=0;n<count&&!upperRepairs.isEmpty();n++) {
            var key=upperRepairs.iterator().next();upperRepairs.remove(key);
            if(locallyKnown(key)){
                if(key.level()<maxLevel&&!locallyKnown(key.parent()))upperRepairs.add(key.parent());
                continue;
            }
            var children=new ArrayList<VoxelTile>(8);boolean complete=true;
            for(var child:key.children())if(!locallyKnown(child)){complete=false;break;}
            if(!complete)continue;
            for(var child:key.children()) {
                var tile=loadReal(child);if(tile.isEmpty()){complete=false;break;}children.add(tile.get());
            }
            if(!complete)continue;
            var parent=RegionPyramid.combine(key,children);
            records.commit(Map.of(key,parent),Set.of());publish(Map.of(key,parent),Set.of());
            repairedKeys.add(key);
            if(key.level()<maxLevel)upperRepairs.add(key.parent());
        }
    }
    /** RocksDB compacts in the background; facts scanning schedules stale leaves for rebaking. */
    public void maintenance()throws IOException{repairUpper(32);records.flush();}
    public void flush()throws IOException{records.flush();}
    @Override public void close()throws IOException{try{clearPreviews();flush();}finally{records.close();decoded.clear();remoteCoverage.clear();refreshCoverage.clear();cacheBytes=0;}}
    public Map<String,Long> storageStats(){return Collections.unmodifiableMap(records.stats());}
    private void cache(LodNodeKey key,VoxelTile tile)throws IOException{
        uncache(key);long weight=VoxelMemory.estimatedBytes(tile);
        if(weight>CACHE_BYTES)return;decoded.put(key,new Cached(tile,records.nodeStamp(key),weight));cacheBytes+=weight;
        while(cacheBytes>CACHE_BYTES||decoded.size()>1024)uncache(decoded.keySet().iterator().next());
    }
    private void uncache(LodNodeKey key){var old=decoded.remove(key);if(old!=null)cacheBytes-=old.bytes;}
    private static boolean same(VoxelTile a,VoxelTile b){
        if(!Arrays.equals(a.colors(),b.colors())||!Arrays.equals(a.materialKeys(),b.materialKeys())||!Arrays.equals(a.materialIds(),b.materialIds())
                ||!Arrays.equals(a.tints(),b.tints())||!Arrays.equals(a.lights(),b.lights())||!Arrays.equals(a.layers(),b.layers())
                ||!Arrays.equals(a.occlusionMasks(),b.occlusionMasks())||!Arrays.equals(a.detailCells(),b.detailCells()))return false;
        if(a.hasDetails()&&(a.detailMesh().contentHash()!=b.detailMesh().contentHash()||!Arrays.equals(a.detailMesh().words(),b.detailMesh().words())||!Arrays.equals(a.detailMesh().materialKeys(),b.detailMesh().materialKeys())))return false;
        return a.hasFluid()==b.hasFluid()&&(!a.hasFluid()||same(a.fluid(),b.fluid()));
    }
    private void checkLevel(LodNodeKey key){if(Objects.requireNonNull(key).level()>maxLevel)throw new IllegalArgumentException("Node above configured level");}

    /** Bounded key-only pages and coordinate seeks; no payload reads outside the requested window. */
    public final class WindowScan implements AutoCloseable {
        private final StreamingWindow window;
        private final TreeSet<LodNodeKey> keys;
        private final Set<LodNodeKey> batch=new HashSet<>();
        private final Iterator<LodNodeKey> previewScan=previewKeys().iterator();
        private int level,scanned,minX,maxX,minY,maxY,minZ,maxZ;
        private long omitted,failures;
        private String lastError="";
        private byte[] after;
        private boolean done;
        private WindowScan(StreamingWindow window){this.window=Objects.requireNonNull(window);keys=new TreeSet<>(window.priority());level=Math.min(maxLevel,window.maxLevel());startLevel();}
        private int coordinate(double block,int span){return (int)Math.max(Integer.MIN_VALUE/span,Math.min(Integer.MAX_VALUE/span,Math.floor(block/span)));}
        private void startLevel(){
            if(level<0){done=true;return;}
            int span=16<<level;double radius=(window.distanceChunks()+16)*16.0;
            minX=coordinate(window.x()-radius-span,span);maxX=coordinate(window.x()+radius,span);
            minZ=coordinate(window.z()-radius-span,span);maxZ=coordinate(window.z()+radius,span);
            minY=coordinate(window.minY(),span);maxY=coordinate((double)window.minY()+window.height()-1,span);
            after=before(minX,minY,minZ);
        }
        private byte[] before(int x,int y,int z){
            byte[] p=records.levelPrefix(level);
            return ByteBuffer.allocate(p.length+12).put(p).putInt(x^Integer.MIN_VALUE).putInt(y^Integer.MIN_VALUE).putInt((z-1)^Integer.MIN_VALUE).array();
        }
        private void nextLevel(){level--;startLevel();}
        public boolean advance(int budget)throws IOException{
            if(budget<1||budget>4096)throw new IllegalArgumentException("Invalid derived scan budget");batch.clear();
            int spent=0;
            while(!done&&spent<budget){
                var page=records.scanKeys(records.levelPrefix(level),after,Math.min(128,budget-spent));
                if(page.keys().isEmpty()){spent++;nextLevel();continue;}
                boolean jumped=false;
                for(byte[] encoded:page.keys()){
                    spent++;scanned++;after=encoded;
                    LodNodeKey key;
                    try{key=records.node(encoded);}catch(IOException|IllegalArgumentException bad){failures++;lastError=bad.toString();continue;}
                    if(key.x()>maxX){nextLevel();jumped=true;break;}
                    if(key.y()<minY){after=before(key.x(),minY,minZ);jumped=true;break;}
                    if(key.y()>maxY){after=before(key.x()+1,minY,minZ);jumped=true;break;}
                    if(key.z()<minZ){after=before(key.x(),key.y(),minZ);jumped=true;break;}
                    if(key.z()>maxZ){after=before(key.x(),key.y()+1,minZ);jumped=true;break;}
                    if(!window.includes(key))continue;
                    try{
                        if(exterior(key)||!isKnown(key))continue;
                        scheduleUpper(key);
                        boolean covered=false;
                        if(!window.detailIncludes(key))for(var ancestor=key;ancestor.level()<maxLevel;){ancestor=ancestor.parent();if(isKnown(ancestor)){covered=true;break;}}
                        if(covered)continue;
                        keys.add(key);batch.add(key);
                        for(var empty:withExteriorChildren(List.of(key)))if(!empty.equals(key)){keys.add(empty);batch.add(empty);}
                        if(keys.size()>StreamingWindow.MAX_KNOWN_NODES){var removed=keys.pollLast();batch.remove(removed);omitted++;}
                    }catch(IOException bad){failures++;lastError=bad.toString();}
                }
                if(!jumped&&page.complete())nextLevel();
            }
            repairUpper(8);
            while(done&&spent<budget&&previewScan.hasNext()){
                var key=previewScan.next();spent++;
                if(window.includes(key)&&contains(key)){var added=withExteriorChildren(List.of(key));keys.addAll(added);batch.addAll(added);}
            }
            for(var repaired:withExteriorChildren(repairedKeys))if(window.includes(repaired)){keys.add(repaired);batch.add(repaired);}
            while(keys.size()>StreamingWindow.MAX_KNOWN_NODES){var removed=keys.pollLast();batch.remove(removed);omitted++;}
            return done&&upperRepairs.isEmpty()&&!previewScan.hasNext();
        }
        public void forget(Set<LodNodeKey> removed){keys.removeAll(removed);batch.removeAll(removed);}
        private Set<LodNodeKey> current(Collection<LodNodeKey> source)throws IOException{
            var result=new HashSet<LodNodeKey>();for(var key:source)if(contains(key))result.add(key);return Set.copyOf(result);
        }
        public Set<LodNodeKey> keys()throws IOException{return current(keys);}
        // advance() already validates each key on the serial I/O owner. Its
        // caller consumes this batch before another database job can mutate it.
        public Set<LodNodeKey> batchKeys(){return Set.copyOf(batch);}
        public int scannedRegions(){return scanned;}
        public int totalRegions(){return done?scanned:-1;}
        public long omittedNodes(){return omitted;}
        public long failedRegions(){return failures;}
        public String lastError(){return lastError.length()>512?lastError.substring(0,512):lastError;}
        @Override public void close()throws IOException{done=true;}
    }
}
