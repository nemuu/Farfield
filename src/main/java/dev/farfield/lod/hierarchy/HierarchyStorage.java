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
    private long cacheBytes,patchedOctants,epoch;
    private Set<LodNodeKey> dependencyReads;
    private void dependency(LodNodeKey key){if(dependencyReads!=null)dependencyReads.add(key);}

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
    /**
     * Direct coarse path (farfield.idCoarseDirect): levels above 0 come only from {@link #commitCoarse} (built from the
     * ID pyramid), so leaf commits no longer patch, combine, delete or repair ancestors. Without this a leaf group that is
     * incomplete because its siblings are outside the L0 radius would delete the coarse nodes above it.
     */
    private volatile boolean coarseFromIds;
    public void coarseFromIds(boolean owned){coarseFromIds=owned;}
    /** When true, level 0 resides only in IdSectionStore + GeometryPageStore, never in RocksDerivedStorage. */
    private volatile boolean directL0;
    public void directL0(boolean enabled){directL0=enabled;}
    /**
     * Background parent repair (missing parents with eight known children) stays on with the ID path: a stamp-stale or
     * missing ancestor is rebuilt when needed. Only skipping leaves outside the L0 radius (farfield.idLeafSkip) turns it
     * off, since those groups never become complete.
     */
    private volatile boolean repairsOff;
    public void repairsOff(boolean off){repairsOff=off;if(off)upperRepairs.clear();}
    public boolean coarseFromIds(){return coarseFromIds;}
    /**
     * farfield.coalescedMerges: leaf commits store leaves only and mark their parents dirty. {@link #mergeDirty} later
     * rebuilds each dirty parent once from its eight current children (RegionPyramid.combine, equal to patching every
     * changed octant), lowest level first, after its children have been quiet; a changed parent marks its own parent.
     * Many leaf commits under one ancestor then cost one rebuild instead of a decode, patch and commit each.
     */
    static final boolean COALESCED_MERGES=Boolean.getBoolean("farfield.coalescedMerges");
    private boolean coalesced=COALESCED_MERGES;
    public void coalescedMerges(boolean enabled){coalesced=enabled;}
    /** Dirty parents this predicate accepts are left to another builder (the ID path, for complete ID nodes). */
    private java.util.function.Predicate<LodNodeKey> builtElsewhere=key->false;
    public void coalescedSkip(java.util.function.Predicate<LodNodeKey> skip){builtElsewhere=skip==null?key->false:skip;}
    /**
     * Where a missing parent the other builder owns ({@link #coalescedSkip}) is sent instead of being merged here by
     * {@link #repairUpper}: the owner thread then neither merges it nor rebuilds it twice. Owner thread.
     */
    private java.util.function.Consumer<LodNodeKey> elsewhereRequest=null;
    public void repairElsewhere(java.util.function.Consumer<LodNodeKey> request){elsewhereRequest=request;}
    private long repairsHandedOff;
    private long coalescedSkipped;
    /** Leaf commits leave ancestors to another builder (ID coarse or coalesced merges). */
    private boolean deferAncestors(){return coarseFromIds||coalesced;}
    /** Owner only: dirty ancestors by the time they last became dirty, oldest first. */
    private final LinkedHashMap<LodNodeKey,long[]> dirtyParents=new LinkedHashMap<>();
    /** A parent whose children keep changing is rebuilt at most this long after it was first marked. */
    static final long MERGE_MAX_DELAY_NANOS=Long.getLong("farfield.mergeMaxDelayMillis",10_000L)*1_000_000L;
    private long coalescedRebuilds,coalescedUnchanged,coalescedDeleted,coalescedDeferred;
    private void markLeavesDirty(java.util.Collection<LodNodeKey> leaves){
        if(!coalesced||maxLevel==0)return;
        long now=System.nanoTime();
        for(var leaf:leaves)if(leaf.level()==0)markDirty(leaf.parent(),now);
    }
    /** First-mark order; a further mark only moves the last-change time. */
    private void markDirty(LodNodeKey key,long now){var times=dirtyParents.get(key);if(times==null)dirtyParents.put(key,new long[]{now,now});else times[1]=now;}
    public int dirtyParentCount(){return dirtyParents.size();}
    /** Queue a parent for an immediate coalesced rebuild (a node the renderer wants but storage lacks). */
    public void requestRebuild(LodNodeKey key){
        if(!coalesced||key.level()==0||directL0&&key.level()==1||dirtyParents.containsKey(key))return;
        long now=System.nanoTime();dirtyParents.put(key,new long[]{now-MERGE_MAX_DELAY_NANOS,now-MERGE_MAX_DELAY_NANOS});
    }
    public Map<String,Long> coalescedStats(){
        return Map.of("coalescedRebuilds",coalescedRebuilds,"coalescedUnchanged",coalescedUnchanged,"coalescedDeleted",coalescedDeleted,
                "coalescedDeferred",coalescedDeferred,"coalescedSkipped",coalescedSkipped,"coalescedDirty",(long)dirtyParents.size(),
                "repairsHandedOff",repairsHandedOff);
    }
    /**
     * Rebuilds dirty parents quiet for at least {@code quietNanos}, oldest first, until {@code budgetNanos} is spent.
     * A parent whose children are still dirty waits for them. Returns the number rebuilt or deleted.
     */
    public int mergeDirty(long quietNanos,long budgetNanos)throws IOException{
        if(dirtyParents.isEmpty())return 0;
        long started=System.nanoTime();int done=0;var waiting=new ArrayList<LodNodeKey>();
        // Oldest first; rebuilding a parent re-marks its own parent, so the quiet prefix is copied before any work.
        var batch=new ArrayList<LodNodeKey>();
        for(var entry:dirtyParents.entrySet()){
            long[] times=entry.getValue();if(started-times[0]<quietNanos||batch.size()>=4096)break;
            if(started-times[1]<quietNanos&&started-times[0]<MERGE_MAX_DELAY_NANOS)continue;
            batch.add(entry.getKey());
        }
        for(var key:batch){
            long now=System.nanoTime();if(now-started>budgetNanos)break;
            if(!dirtyParents.containsKey(key))continue;
            boolean childDirty=false;if(key.level()>1)for(var child:key.children())if(dirtyParents.containsKey(child)){childDirty=true;break;}
            dirtyParents.remove(key);
            if(childDirty){waiting.add(key);coalescedDeferred++;continue;}
            mergeOne(key);done++;
        }
        long now=System.nanoTime();for(var key:waiting)markDirty(key,now);
        return done;
    }
    private void mergeOne(LodNodeKey key)throws IOException{
        // A remote parent is replaced once all its children are local, as a leaf commit's planLeaves does.
        if(exterior(key))return;
        if(directL0&&key.level()==1||builtElsewhere.test(key)){coalescedSkipped++;return;}
        var previous=locallyKnown(key)?loadReal(key):Optional.<VoxelTile>empty();
        var children=knownChildren(key,Map.of());
        if(children==null){
            // As a leaf commit did: an incomplete group cannot keep a parent built from children that changed.
            if(previous.isEmpty())return;
            var deletions=new HashSet<LodNodeKey>();deletions.add(key);addAncestors(key,deletions);
            retainRemoteCoverage(deletions);deletions.removeIf(k->{try{return !records.contains(k);}catch(IOException e){return false;}});
            if(deletions.isEmpty())return;
            records.commit(Map.of(),deletions);publish(Map.of(),deletions);coalescedDeleted++;return;
        }
        var parent=RegionPyramid.combine(key,children);patchedOctants+=8;
        if(previous.isPresent()&&same(previous.get(),parent)){coalescedUnchanged++;return;}
        records.commit(Map.of(key,parent),Set.of());publish(Map.of(key,parent),Set.of());
        upperRepairs.remove(key);repairedKeys.add(key);coalescedRebuilds++;
        if(key.level()<maxLevel)markDirty(key.parent(),System.nanoTime());
    }
    /**
     * Stores coarse nodes built outside the hierarchy (direct path) and publishes them like merged parents
     * ({@link #drainRepairedKeys}). Level 0, exterior nodes and nodes holding remote coverage are skipped. Returns the
     * keys stored.
     */
    public Set<LodNodeKey> commitCoarse(Map<LodNodeKey,VoxelTile> tiles)throws IOException{
        var updates=new LinkedHashMap<LodNodeKey,VoxelTile>();
        for(var entry:tiles.entrySet()){
            var key=entry.getKey();checkLevel(key);
            // Built from a complete ID node: like a leaf commit's merge, it replaces a remote parent.
            if(key.level()==0||exterior(key))continue;
            RegionPyramid.validate(key,entry.getValue());updates.put(key,entry.getValue());
        }
        if(updates.isEmpty())return Set.of();
        if(previews!=null){records.claimReal(updates.keySet());removeOverlappingPreviews(updates.keySet());}
        records.commit(updates,Set.of());publish(updates,Set.of());
        repairedKeys.addAll(updates.keySet());
        // A parent the ID path cannot build yet (incomplete ID node) is rebuilt from its children by the coalesced queue.
        if(coalesced){long now=System.nanoTime();for(var key:updates.keySet())if(key.level()<maxLevel)markDirty(key.parent(),now);}
        return Set.copyOf(updates.keySet());
    }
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
    /** Read-only content version (-1 when neither a stored derived record nor a preview exists). */
    public long existingContentVersion(LodNodeKey key)throws IOException{
        if(exterior(key))return 0;
        return previews!=null&&knownPreview(key)&&!isKnown(key)?previews.version(key):records.existingVersion(key);
    }
    public long revision()throws IOException{return records.revision();}
    /** One batched read for the metadata that contains() and contentVersion() of these nodes will probe. */
    public void prefetchStamps(java.util.Collection<LodNodeKey> nodes)throws IOException{records.prefetchStamps(nodes,maxLevel);}
    private boolean isKnown(LodNodeKey key)throws IOException{
        dependency(key);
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
        epoch++;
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
    public void retireCoveredPreviews(Collection<LodNodeKey> covered)throws IOException{
        if(previews==null||covered.isEmpty())return;
        var removed=previews.forgetCovered(covered);
        if(removed.isEmpty())return;
        invalidatedKeys.addAll(removed);discardedKeys.addAll(removed);
        previews.retire(removed);
    }
    /** Only vertical space outside the dimension is provably empty; horizontal gaps remain unknown. */
    public static boolean exterior(LodNodeKey key,int minY,int height) {
        return (long)key.originBlockY()+key.spanBlocks()<=minY||key.originBlockY()>=(long)minY+height;
    }
    public boolean exterior(LodNodeKey key){return dimensionMinY!=null&&exterior(key,dimensionMinY,dimensionHeight);}
    public boolean exteriorL0Y(int sectionY) {
        if (dimensionMinY == null) return false;
        long y = (long) sectionY << 4;
        return y + 16L <= dimensionMinY || y >= (long) dimensionMinY + dimensionHeight;
    }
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
    /** Source-leaf invalidation only (when coarse LODs are served directly on demand without derived storage). */
    public void invalidateSourceLeaves(Collection<LodNodeKey> leaves)throws IOException{
        retireCoveredPreviews(leaves);
        for(var leaf:leaves){
            if(leaf.level()!=0)throw new IllegalArgumentException("Expected source leaf");
            if(remoteCoverage.contains(leaf)){refreshCoverage.add(leaf);continue;}
            uncache(leaf);invalidatedKeys.add(leaf);
        }
    }
    public void discardSourceLeaves(Collection<LodNodeKey> leaves)throws IOException{
        var removed=new HashSet<LodNodeKey>();
        for(var leaf:leaves){if(leaf.level()!=0)throw new IllegalArgumentException("Expected source leaf");removed.add(leaf);addAncestors(leaf,removed);}
        for(var key:removed){remoteCoverage.remove(key);refreshCoverage.remove(key);uncache(key);invalidatedKeys.add(key);discardedKeys.add(key);blockedKeys.add(key);}
        records.commit(Map.of(),removed);blockedKeys.removeAll(removed);
    }
    public void clearResource()throws IOException{
        epoch++;
        clearPreviews();
        records.clearResource();decoded.clear();cacheBytes=0;invalidatedKeys.clear();discardedKeys.clear();blockedKeys.clear();upperRepairs.clear();repairedKeys.clear();remoteCoverage.clear();refreshCoverage.clear();
    }
    public Set<LodNodeKey> listKnownKeys()throws IOException{
        var keys=records.listKeys();keys.addAll(remoteCoverage);if(previews!=null)keys.addAll(previews.keys());keys.removeIf(k->k.level()>maxLevel||blockedKeys.contains(k)||exterior(k));return Set.copyOf(withExteriorChildren(keys));
    }
    public WindowScan scanWindow(StreamingWindow window){return new WindowScan(window);}
    /** One batched metadata read for the stamp checks the following node loads repeat per key. */
    public void prefetchLoads(Collection<LodNodeKey> keys)throws IOException{if(WorldDatabase.METADATA_PREFETCH)records.prefetchLoads(keys);}
    public boolean containsColumn(int x,int z,int minY,int height)throws IOException{
        for(int y=minY>>4;y<(minY+height)>>4;y++)if(!isKnown(new LodNodeKey(0,x,y,z)))return false;return true;
    }
    public Optional<VoxelTile> load(LodNodeKey key)throws IOException{
        var real=loadReal(key);if(real.isPresent()||previews==null)return real;
        try{return previews.load(key);}catch(RocksDerivedStorage.CorruptRecordException corrupt){removeOverlappingPreviews(List.of(key));return Optional.empty();}
    }
    private Optional<VoxelTile> loadReal(LodNodeKey key)throws IOException{
        dependency(key);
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
    /**
     * The results and effects of loadReal for each key in order, with the payloads decoded on helper threads
     * (OwnerHelpers). Every read, stamp check and cache or coverage change stays on the owner in key order. A record
     * that is corrupt or fails to decode ends the batch: it and every later key take loadReal one by one, so discarding
     * it and its ancestors happens exactly where the serial loop would, before any later key is answered.
     */
    private List<Optional<VoxelTile>> loadRealAll(List<LodNodeKey> keys)throws IOException{
        var results=new ArrayList<Optional<VoxelTile>>(keys.size());
        if(!dev.farfield.lod.OwnerHelpers.ENABLED||keys.size()<2){for(var key:keys)results.add(loadReal(key));return results;}
        var pending=new ArrayList<Integer>();var payloads=new ArrayList<byte[]>();
        int serialFrom=keys.size();
        for(int i=0;i<keys.size();i++){
            var key=keys.get(i);
            dependency(key);
            if(exterior(key)){checkLevel(key);results.add(Optional.of(VoxelTile.emptyBrick(key.originChunkX(),key.originChunkZ(),key.originBlockY(),1<<key.level())));continue;}
            checkLevel(key);if(blockedKeys.contains(key)){results.add(Optional.empty());continue;}
            Cached cached=decoded.get(key);
            if(cached!=null){
                if(cached.stamp==records.nodeStamp(key)||remoteCoverage.contains(key)){results.add(Optional.of(cached.tile));continue;}
                uncache(key);invalidatedKeys.add(key);
            }
            byte[] record;
            try{record=remoteCoverage.contains(key)?records.readRetainedCoverageRecord(key):records.readRecord(key,false);}
            catch(RocksDerivedStorage.CorruptRecordException corrupt){serialFrom=i;break;}
            results.add(record==null?Optional.empty():null);
            if(record!=null){pending.add(i);payloads.add(record);}
        }
        var decodedTiles=dev.farfield.lod.OwnerHelpers.map(pending.size(),n->RocksDerivedStorage.decodeRecord(keys.get(pending.get(n)),payloads.get(n)));
        for(int n=0;n<pending.size();n++){
            int i=pending.get(n);if(i>=serialFrom)break;
            var outcome=decodedTiles.get(n);
            if(outcome.failure()!=null){serialFrom=i;break;}
            var key=keys.get(i);var tile=outcome.value();
            if(key.level()>0&&records.remoteReceipt(key)!=null)remoteCoverage.add(key);
            cache(key,tile);results.set(i,Optional.of(tile));
        }
        while(results.size()>serialFrom)results.removeLast();
        for(int i=serialFrom;i<keys.size();i++)results.add(loadReal(keys.get(i)));
        return results;
    }
    /**
     * Cache warm-up for keys loadReal will read soon: what loadReal would cache for them, with the payloads decoded
     * together. Keys already cached are skipped, and a record that is corrupt or fails to decode is skipped too, so
     * loadReal itself still finds and discards it at its own turn.
     */
    /** Well inside the 1024-entry decoded cache, so a warm-up never evicts its own tiles. */
    private static final int PRELOAD_LIMIT=256;
    private void preloadReal(Collection<LodNodeKey> keys)throws IOException{
        if(!dev.farfield.lod.OwnerHelpers.ENABLED||keys.size()<2)return;
        var wanted=new ArrayList<LodNodeKey>();var payloads=new ArrayList<byte[]>();
        for(var key:keys){
            if(key.level()<0||key.level()>maxLevel||exterior(key)||blockedKeys.contains(key)||decoded.containsKey(key))continue;
            byte[] record;
            try{record=remoteCoverage.contains(key)?records.readRetainedCoverageRecord(key):records.readRecord(key,false);}
            catch(RocksDerivedStorage.CorruptRecordException corrupt){continue;}
            if(record!=null){wanted.add(key);payloads.add(record);}
        }
        var tiles=dev.farfield.lod.OwnerHelpers.map(wanted.size(),n->RocksDerivedStorage.decodeRecord(wanted.get(n),payloads.get(n)));
        for(int n=0;n<wanted.size();n++){
            var outcome=tiles.get(n);if(outcome.failure()!=null)continue;
            var key=wanted.get(n);
            if(key.level()>0&&records.remoteReceipt(key)!=null)remoteCoverage.add(key);
            cache(key,outcome.value());
        }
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
    /** Empty groups propagate by certificates; mixed or unknown groups retain bounded background synthesis. */
    public Map<LodNodeKey,VoxelTile> updateEmptyBricks(Collection<VoxelTile> bricks)throws IOException{
        var changed=new LinkedHashMap<LodNodeKey,VoxelTile>();
        for(var tile:bricks){
            var key=new LodNodeKey(0,tile.chunkX(),Math.floorDiv(tile.minY(),16),tile.chunkZ());RegionPyramid.validate(key,tile);
            if(!tile.isKnownEmpty()||dimensionMinY!=null&&(tile.minY()<dimensionMinY||tile.minY()+16>dimensionMinY+dimensionHeight))
                throw new IllegalArgumentException("Invalid empty source certificate");
            var old=loadReal(key);if(old.isEmpty()||!old.get().isKnownEmpty())changed.put(key,tile);
        }
        var parents=new HashSet<LodNodeKey>();var mixed=new LinkedHashMap<LodNodeKey,Map<LodNodeKey,VoxelTile>>();
        for(var tile:bricks)if(maxLevel>0&&!coarseFromIds)parents.add(new LodNodeKey(0,tile.chunkX(),tile.minY()>>4,tile.chunkZ()).parent());
        for(int level=1;level<=maxLevel&&!parents.isEmpty();level++){
            var next=new HashSet<LodNodeKey>();
            for(var parent:parents){
                boolean empty=true,known=true;
                for(var child:parent.children()){
                    var pending=changed.get(child);
                    if(pending!=null){if(!pending.isKnownEmpty())empty=false;}
                    else if(!locallyKnown(child)){empty=false;known=false;break;}
                    else if(!isKnownEmpty(child))empty=false;
                }
                // A complete mixed group (the terrain surface) merges right after this commit, not in the bounded
                // background pass, which falls far behind while new coverage keeps the owner busy.
                if(!empty){
                    if(!known||!MERGE_MIXED_NOW){upperRepairs.add(parent);continue;}
                    var updates=new LinkedHashMap<LodNodeKey,VoxelTile>();
                    for(var child:parent.children()){var tile=changed.get(child);if(tile!=null)updates.put(child,tile);}
                    // An unchanged group whose parent already exists needs no work.
                    if(!updates.isEmpty()||!locallyKnown(parent))mixed.put(parent,updates);
                    continue;
                }
                upperRepairs.remove(parent);
                if(!locallyKnown(parent)||!isKnownEmpty(parent))changed.put(parent,VoxelTile.emptyBrick(parent.originChunkX(),parent.originChunkZ(),parent.originBlockY(),1<<parent.level()));
                if(level<maxLevel)next.add(parent.parent());
            }
            parents=next;
        }
        if(!changed.isEmpty()){
            if(previews!=null){records.claimReal(changed.keySet());removeOverlappingPreviews(changed.keySet());}
            records.commit(changed,Set.of());publish(changed,Set.of());
        }
        // Merged parents publish like background repairs (drainRepairedKeys), whichever caller wrote these bricks.
        if(!mixed.isEmpty()){
            if(coalesced){long now=System.nanoTime();for(var parent:mixed.keySet())markDirty(parent,now);}
            else mergeComplete(mixed);
        }
        return changed.isEmpty()?Map.of():Collections.unmodifiableMap(changed);
    }
    private static final boolean MERGE_MIXED_NOW=!"false".equalsIgnoreCase(System.getProperty("farfield.mergeMixedParents"));
    /**
     * Merges parents whose eight children are all locally known, then continues upward. An existing parent is patched
     * from its changed children alone, as on the leaf path; an absent one is combined from all eight. Parents still
     * incomplete are queued for the background pass as before.
     */
    private void mergeComplete(Map<LodNodeKey,Map<LodNodeKey,VoxelTile>> start)throws IOException{
        var pending=new LinkedHashMap<LodNodeKey,Map<LodNodeKey,VoxelTile>>();
        for(var entry:start.entrySet())pending.put(entry.getKey(),new LinkedHashMap<>(entry.getValue()));
        var warmed=new HashSet<LodNodeKey>();
        while(!pending.isEmpty()){
            if(!warmed.contains(pending.firstEntry().getKey())){
                // Decode the existing parents still queued together; each is read again below through the cache.
                var parents=new ArrayList<LodNodeKey>();
                for(var queued:pending.keySet()){
                    if(parents.size()>=PRELOAD_LIMIT)break;
                    if(warmed.add(queued)&&!exterior(queued)&&records.remoteReceipt(queued)==null&&locallyKnown(queued))parents.add(queued);
                }
                preloadReal(parents);
            }
            var iterator=pending.entrySet().iterator();var entry=iterator.next();iterator.remove();
            var key=entry.getKey();var updates=entry.getValue();
            if(exterior(key)||records.remoteReceipt(key)!=null)continue;
            var previous=locallyKnown(key)?loadReal(key):Optional.<VoxelTile>empty();
            VoxelTile parent;
            if(previous.isPresent()){
                if(updates.isEmpty())continue;
                parent=RegionPyramid.patch(key,previous.get(),updates);patchedOctants+=updates.size();
            }else{
                var children=knownChildren(key,updates);
                if(children==null){upperRepairs.add(key);continue;}
                parent=RegionPyramid.combine(key,children);patchedOctants+=8;
            }
            if(previous.isPresent()&&same(previous.get(),parent))continue;
            records.commit(Map.of(key,parent),Set.of());publish(Map.of(key,parent),Set.of());
            upperRepairs.remove(key);repairedKeys.add(key);
            if(key.level()<maxLevel)pending.computeIfAbsent(key.parent(),ignored->new LinkedHashMap<>()).put(key,parent);
        }
    }
    /**
     * All eight children of key, each from updates or else loaded (decoded together), or null if any is not locally
     * known or has no current tile. Child order is key.children().
     */
    private List<VoxelTile> knownChildren(LodNodeKey key,Map<LodNodeKey,VoxelTile> updates)throws IOException{
        var stored=new ArrayList<LodNodeKey>(8);
        for(var child:key.children())if(!updates.containsKey(child)){if(!locallyKnown(child))return null;stored.add(child);}
        var loaded=loadRealAll(stored);
        var children=new ArrayList<VoxelTile>(8);int next=0;
        for(var child:key.children()){
            var tile=updates.containsKey(child)?Optional.of(updates.get(child)):loaded.get(next++);
            if(tile.isEmpty())return null;children.add(tile.get());
        }
        return children;
    }
    public Map<LodNodeKey,VoxelTile> importMissing(VoxelTile column)throws IOException{return updateLeaves(new LinkedHashMap<>(splitColumn(column)),true);}
    private Map<LodNodeKey,VoxelTile> updateLeaves(Map<LodNodeKey,VoxelTile> leaves,boolean missingOnly)throws IOException{
        long started=dev.farfield.diagnostics.PerformanceMetrics.start();
        try{return updateLeavesMeasured(leaves,missingOnly);}
        finally{dev.farfield.diagnostics.PerformanceMetrics.end(dev.farfield.diagnostics.PerformanceMetrics.Stage.HIERARCHY_UPDATE,started);}
    }
    private Map<LodNodeKey,VoxelTile> updateLeavesMeasured(Map<LodNodeKey,VoxelTile> leaves,boolean missingOnly)throws IOException{
        if(previews!=null){records.claimReal(leaves.keySet());removeOverlappingPreviews(leaves.keySet());}
        var plan=planLeaves(leaves,missingOnly);
        records.commit(plan.changed,plan.deletions);refreshCoverage.addAll(plan.refresh);publish(plan.changed,plan.deletions);
        patchedOctants+=plan.patches;markLeavesDirty(plan.changed.keySet());markLeavesDirty(plan.deletions);
        return Collections.unmodifiableMap(plan.changed);
    }
    private record LeafChanges(Map<LodNodeKey,VoxelTile> changed,Set<LodNodeKey> deletions,Set<LodNodeKey> refresh,long patches) {}
    private interface LeafView {
        Optional<VoxelTile> load(LodNodeKey key)throws IOException;
        boolean known(LodNodeKey key)throws IOException;
        boolean repair(LodNodeKey key)throws IOException;
        boolean remote(LodNodeKey key)throws IOException;
        boolean stored(LodNodeKey key)throws IOException;
        boolean retained(LodNodeKey key)throws IOException;
    }
    private final LeafView ownerView=new LeafView(){
        public Optional<VoxelTile> load(LodNodeKey key)throws IOException{return loadReal(key);}
        public boolean known(LodNodeKey key)throws IOException{return locallyKnown(key);}
        public boolean repair(LodNodeKey key)throws IOException{return needsRepair(key);}
        public boolean remote(LodNodeKey key)throws IOException{return records.remoteReceipt(key)!=null;}
        public boolean stored(LodNodeKey key)throws IOException{dependency(key);return records.contains(key);}
        public boolean retained(LodNodeKey key){return remoteCoverage.contains(key);}
    };
    private LeafChanges planLeaves(Map<LodNodeKey,VoxelTile> leaves,boolean missingOnly)throws IOException{
        return planLeaves(leaves,missingOnly,ownerView);
    }
    /** Pure when supplied a detached view. No database, decoded-cache or published state is accessed. */
    private LeafChanges planLeaves(Map<LodNodeKey,VoxelTile> leaves,boolean missingOnly,LeafView view)throws IOException{
        long patches=0;
        var changed=new LinkedHashMap<LodNodeKey,VoxelTile>();var deletions=new HashSet<LodNodeKey>();
        var affected=new LinkedHashMap<LodNodeKey,Map<LodNodeKey,VoxelTile>>();
        for(var entry:leaves.entrySet()){
            var key=entry.getKey();var tile=entry.getValue();var old=view.load(key);
            boolean same=old.isPresent()&&(missingOnly||same(old.get(),tile));
            if(!same)changed.put(key,tile);
            if(maxLevel>0&&!deferAncestors()&&(!same||view.repair(key)))affected.computeIfAbsent(key.parent(),ignored->new LinkedHashMap<>()).put(key,same?old.orElseThrow():tile);
        }
        for(int level=1;level<=maxLevel&&!affected.isEmpty();level++){
            var next=new LinkedHashMap<LodNodeKey,Map<LodNodeKey,VoxelTile>>();
            for(var entry:affected.entrySet()){
                var key=entry.getKey();boolean complete=true;
                for(var child:key.children())if(deletions.contains(child)||!changed.containsKey(child)&&!view.known(child)){complete=false;break;}
                if(!complete){deletions.add(key);addAncestors(key,deletions);continue;}
                var previous=!view.remote(key)?view.load(key):Optional.<VoxelTile>empty();VoxelTile parent;
                if(previous.isPresent()){
                    parent=RegionPyramid.patch(key,previous.get(),entry.getValue());patches+=entry.getValue().size();
                }else{
                    var children=new ArrayList<VoxelTile>(8);
                    for(var child:key.children())children.add(changed.containsKey(child)?changed.get(child):view.load(child).orElseThrow(()->new IOException("Missing known child "+child)));
                    parent=RegionPyramid.combine(key,children);patches+=8;
                }
                deletions.remove(key);
                if(previous.isEmpty()||!same(previous.get(),parent)){
                    changed.put(key,parent);
                    if(level<maxLevel)next.computeIfAbsent(key.parent(),ignored->new LinkedHashMap<>()).put(key,parent);
                }else if(level<maxLevel&&view.repair(key))next.computeIfAbsent(key.parent(),ignored->new LinkedHashMap<>()).put(key,parent);
            }
            affected=next;
        }
        deletions.removeAll(changed.keySet());
        // A partial local tree cannot revoke independently verified remote coverage.
        // It remains a fallback (never a complete local child) until a current replacement exists.
        var refresh=new HashSet<LodNodeKey>();for(var key:List.copyOf(deletions))if(view.retained(key)){refresh.add(key);deletions.remove(key);}
        // Absent or stamp-stale ancestors cannot render; avoid rewriting their tombstones on unchanged captures.
        for(var iterator=deletions.iterator();iterator.hasNext();){var key=iterator.next();if(!view.stored(key))iterator.remove();}
        return new LeafChanges(changed,deletions,refresh,patches);
    }
    /** Overlay imports use the existing synchronous transaction until their claims can be planned together. */
    public boolean supportsPreparedUpdates(){return previews==null;}
    public static final class PreparedUpdate {
        private final HierarchyStorage owner;
        private final long epoch;
        private final Map<LodNodeKey,VoxelTile> leaves;
        private final Map<LodNodeKey,SnapshotNode> input;
        private final Map<LodNodeKey,Dependency> stamps;
        private PreparedUpdate(HierarchyStorage owner,Map<LodNodeKey,VoxelTile> leaves,Map<LodNodeKey,SnapshotNode> input,Map<LodNodeKey,Dependency> stamps){
            this.owner=owner;this.epoch=owner.epoch;this.leaves=Map.copyOf(leaves);this.input=Map.copyOf(input);this.stamps=Map.copyOf(stamps);
        }
        /** Reduction, equality checks and encoding operate only on this immutable input. */
        public EncodedUpdate encode()throws IOException{
            var view=new SnapshotView(input,owner.maxLevel);var changes=owner.planLeaves(leaves,false,view);
            var dependencies=new HashMap<LodNodeKey,Dependency>();var keys=new HashSet<>(view.used);
            keys.addAll(leaves.keySet());keys.addAll(changes.changed.keySet());keys.addAll(changes.deletions);keys.addAll(changes.refresh);
            for(var key:keys){var proof=stamps.get(key);if(proof==null)throw new IOException("Uncaptured hierarchy dependency: "+key);
                dependencies.put(key,new Dependency(proof.content,proof.source,proof.checkSource||leaves.containsKey(key)||changes.changed.containsKey(key),proof.blocked));}
            return new EncodedUpdate(this,RocksDerivedStorage.encodeUpdate(changes.changed),changes,Map.copyOf(dependencies));
        }
        public long retainedBytes(){long bytes=512L*input.size();for(var tile:leaves.values())bytes+=dev.farfield.lod.VoxelMemory.estimatedBytes(tile);
            for(var node:input.values())if(node.tile!=null)bytes+=dev.farfield.lod.VoxelMemory.estimatedBytes(node.tile);return bytes;}
    }
    private record SnapshotNode(VoxelTile tile,boolean known,boolean remote,boolean stored,boolean retained,boolean loaded) {}
    private static final class SnapshotView implements LeafView {
        private final Map<LodNodeKey,SnapshotNode> nodes;private final Set<LodNodeKey> used=new HashSet<>();private final int maxLevel;
        SnapshotView(Map<LodNodeKey,SnapshotNode> nodes,int maxLevel){this.nodes=nodes;this.maxLevel=maxLevel;}
        private SnapshotNode node(LodNodeKey key)throws IOException{used.add(key);var value=nodes.get(key);if(value==null)throw new IOException("Missing hierarchy snapshot: "+key);return value;}
        public Optional<VoxelTile> load(LodNodeKey key)throws IOException{var value=node(key);if(!value.loaded)throw new IOException("Missing captured hierarchy payload: "+key);return Optional.ofNullable(value.tile);}
        public boolean known(LodNodeKey key)throws IOException{return node(key).known;}
        public boolean remote(LodNodeKey key)throws IOException{return node(key).remote;}
        public boolean stored(LodNodeKey key)throws IOException{return node(key).stored;}
        public boolean retained(LodNodeKey key)throws IOException{return node(key).retained;}
        public boolean repair(LodNodeKey key)throws IOException{
            while(key.level()<maxLevel){key=key.parent();if(!known(key))return true;}return false;
        }
    }
    private record Dependency(long content,long source,boolean checkSource,boolean blocked) {}
    /** Serial reads only. Payloads are immutable; all reduction stays in PreparedUpdate.encode(). */
    private final class SnapshotCapture {
        final Map<LodNodeKey,SnapshotNode> input=new HashMap<>();
        final Map<LodNodeKey,Dependency> stamps=new HashMap<>();
        final java.util.function.LongPredicate reserve;long retained;
        SnapshotCapture(long retained,java.util.function.LongPredicate reserve)throws SnapshotPressure{this.retained=retained;this.reserve=reserve;charge(0);}
        void charge(long added)throws SnapshotPressure{retained=Math.addExact(retained,added);if(!reserve.test(retained))throw new SnapshotPressure();}
        SnapshotNode metadata(LodNodeKey key)throws IOException{
            var previous=input.get(key);if(previous!=null)return previous;
            charge(512);
            long content=records.existingVersion(key);
            stamps.put(key,new Dependency(content,records.nodeStamp(key),content>=0,blockedKeys.contains(key)));
            var value=new SnapshotNode(null,locallyKnown(key),records.remoteReceipt(key)!=null,records.contains(key),remoteCoverage.contains(key),false);
            input.put(key,value);return value;
        }
        void load(LodNodeKey key)throws IOException{
            var value=metadata(key);if(value.loaded)return;
            var tile=loadReal(key).orElse(null);
            if(tile!=null)charge(dev.farfield.lod.VoxelMemory.estimatedBytes(tile));
            input.put(key,new SnapshotNode(tile,value.known,value.remote,value.stored,value.retained,true));
        }
        /** load() for each key in order, the payloads decoded together. */
        void loadAll(Collection<LodNodeKey> keys)throws IOException{
            var wanted=new ArrayList<LodNodeKey>(keys.size());var seen=new HashSet<LodNodeKey>();
            for(var key:keys)if(!metadata(key).loaded&&seen.add(key))wanted.add(key);
            var tiles=loadRealAll(wanted);
            for(int i=0;i<wanted.size();i++){
                var key=wanted.get(i);var value=input.get(key);var tile=tiles.get(i).orElse(null);
                if(tile!=null)charge(dev.farfield.lod.VoxelMemory.estimatedBytes(tile));
                input.put(key,new SnapshotNode(tile,value.known,value.remote,value.stored,value.retained,true));
            }
        }
        void ancestors(LodNodeKey key)throws IOException{while(key.level()<maxLevel){key=key.parent();metadata(key);}}
    }
    private static final class SnapshotPressure extends IOException {}
    public static final class EncodedUpdate {
        private final PreparedUpdate prepared;
        private final RocksDerivedStorage.EncodedUpdate encoded;
        private final LeafChanges changes;private final Map<LodNodeKey,Dependency> stamps;
        private EncodedUpdate(PreparedUpdate prepared,RocksDerivedStorage.EncodedUpdate encoded,LeafChanges changes,Map<LodNodeKey,Dependency> stamps){this.prepared=prepared;this.encoded=encoded;this.changes=changes;this.stamps=stamps;}
        public long bytes(){return encoded.bytes();}
    }
    /** Serial owner captures all conflict proofs. No new tree state is published by preparation. */
    public PreparedUpdate prepareBricks(Collection<VoxelTile> bricks)throws IOException{
        return captureBricks(bricks,bytes->true);
    }
    public Optional<PreparedUpdate> tryPrepareBricks(Collection<VoxelTile> bricks,java.util.function.LongPredicate reserve)throws IOException{
        try{return Optional.of(captureBricks(bricks,reserve));}catch(SnapshotPressure pressure){return Optional.empty();}
    }
    private PreparedUpdate captureBricks(Collection<VoxelTile> bricks,java.util.function.LongPredicate reserve)throws IOException{
        if(!supportsPreparedUpdates())throw new IllegalStateException("Preview claims require synchronous update");
        long started=dev.farfield.diagnostics.PerformanceMetrics.start();
        try{
            var leaves=new LinkedHashMap<LodNodeKey,VoxelTile>();
            for(var tile:bricks){var key=new LodNodeKey(0,tile.chunkX(),Math.floorDiv(tile.minY(),16),tile.chunkZ());RegionPyramid.validate(key,tile);
                if(dimensionMinY!=null&&(tile.minY()<dimensionMinY||tile.minY()+16>dimensionMinY+dimensionHeight))throw new IllegalArgumentException("Captured section outside dimension");
                leaves.put(key,tile);}
            long retained=0;for(var tile:leaves.values())retained=Math.addExact(retained,dev.farfield.lod.VoxelMemory.estimatedBytes(tile));
            var capture=new SnapshotCapture(retained,reserve);
            capture.loadAll(leaves.keySet());
            for(var key:leaves.keySet())capture.ancestors(key);
            // Deferred ancestors: planLeaves reads leaves only, so no ancestor or sibling is captured.
            Set<LodNodeKey> potential=deferAncestors()?Set.of():leaves.keySet();
            for(int level=1;level<=maxLevel&&!potential.isEmpty();level++){
                var parents=new HashSet<LodNodeKey>();for(var key:potential)parents.add(key.parent());
                var next=new HashSet<LodNodeKey>();
                // Metadata first, then each level's loads as two batches (parents, then the siblings an absent or remote
                // parent needs), so their payloads decode together. Reads are memoized and nothing is written meanwhile.
                var complete=new ArrayList<LodNodeKey>();var localParents=new ArrayList<LodNodeKey>();
                for(var parent:parents){
                    capture.metadata(parent);boolean known=true;
                    for(var child:parent.children())if(!capture.metadata(child).known&&!potential.contains(child))known=false;
                    if(!known){capture.ancestors(parent);continue;}
                    complete.add(parent);if(!capture.metadata(parent).remote)localParents.add(parent);
                }
                capture.loadAll(localParents);
                // An existing local parent is patched from the changed octants alone (planLeaves); only an absent
                // or remote parent is combined from all eight children, so only then are the siblings decoded.
                var siblings=new ArrayList<LodNodeKey>();
                for(var parent:complete)if(capture.metadata(parent).remote||capture.input.get(parent).tile==null)
                    for(var child:parent.children())if(!potential.contains(child))siblings.add(child);
                capture.loadAll(siblings);
                for(var parent:complete){capture.ancestors(parent);next.add(parent);}
                potential=next;
            }
            return new PreparedUpdate(this,leaves,capture.input,capture.stamps);
        }finally{dev.farfield.diagnostics.PerformanceMetrics.end(dev.farfield.diagnostics.PerformanceMetrics.Stage.DERIVED_PREPARE,started);}
    }
    /** False leaves both storage and published coverage unchanged; the caller may replan current inputs. */
    public Optional<Map<LodNodeKey,VoxelTile>> commitPrepared(EncodedUpdate encoded)throws IOException{
        long started=dev.farfield.diagnostics.PerformanceMetrics.start();
        try{
            var plan=encoded.prepared;if(plan.owner!=this)throw new IllegalArgumentException("Wrong storage owner");
            if(epoch!=plan.epoch||!supportsPreparedUpdates())return Optional.empty();
            for(var entry:encoded.stamps.entrySet()){
                var key=entry.getKey();var expected=entry.getValue();
                if(records.existingVersion(key)!=expected.content||blockedKeys.contains(key)!=expected.blocked
                        ||expected.checkSource&&records.nodeStamp(key)!=expected.source)return Optional.empty();
            }
            var changes=encoded.changes;
            records.commitEncoded(encoded.encoded,changes.deletions,null);refreshCoverage.addAll(changes.refresh);publish(changes.changed,changes.deletions);patchedOctants+=changes.patches;
            markLeavesDirty(changes.changed.keySet());markLeavesDirty(changes.deletions);
            return Optional.of(Map.copyOf(changes.changed));
        }finally{dev.farfield.diagnostics.PerformanceMetrics.end(dev.farfield.diagnostics.PerformanceMetrics.Stage.DERIVED_COMMIT,started);}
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
        if(repairsOff)return;
        if(key.level()<maxLevel&&!exterior(key)&&records.remoteReceipt(key)==null&&!locallyKnown(key.parent()))upperRepairs.add(key.parent());
    }
    /** Resume missing local parents at any level; every merge still requires eight current known children. */
    public void repairUpper(int count)throws IOException {
        if(repairsOff)return;
        for(int n=0;n<count&&!upperRepairs.isEmpty();n++) {
            var key=upperRepairs.iterator().next();upperRepairs.remove(key);
            if(directL0&&key.level()==1)continue;
            if(locallyKnown(key)){
                if(key.level()<maxLevel&&!locallyKnown(key.parent()))upperRepairs.add(key.parent());
                continue;
            }
            if(elsewhereRequest!=null&&builtElsewhere.test(key)){elsewhereRequest.accept(key);repairsHandedOff++;continue;}
            var children=knownChildren(key,Map.of());
            if(children==null)continue;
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
                ||!Arrays.equals(a.occlusionMasks(),b.occlusionMasks())||!Arrays.equals(a.detailCells(),b.detailCells())
                // A neighbour change alters only the boundary cover; keeping the old one would hide now-exposed faces.
                ||!Arrays.equals(a.boundaryCoverWords(),b.boundaryCoverWords()))return false;
        if(a.hasDetails()&&(a.detailMesh().contentHash()!=b.detailMesh().contentHash()||!Arrays.equals(a.detailMesh().words(),b.detailMesh().words())||!Arrays.equals(a.detailMesh().materialKeys(),b.detailMesh().materialKeys())))return false;
        return a.hasFluid()==b.hasFluid()&&(!a.hasFluid()||same(a.fluid(),b.fluid()));
    }
    private void checkLevel(LodNodeKey key){if(Objects.requireNonNull(key).level()>maxLevel)throw new IllegalArgumentException("Node above configured level");}

    /** Bounded key-only pages and coordinate seeks; no payload reads outside the requested window. */
    public final class WindowScan implements AutoCloseable {
        private final StreamingWindow window;
        // Unordered until it first exceeds MAX_KNOWN_NODES; only trimming needs the priority order.
        private Set<LodNodeKey> keys=new HashSet<>();
        private final Set<LodNodeKey> batch=new HashSet<>();
        private final Iterator<LodNodeKey> previewScan=previewKeys().iterator();
        private int level,scanned,minX,maxX,minY,maxY,minZ,maxZ;
        private long omitted,failures;
        private String lastError="";
        private byte[] after;
        private boolean done;
        private WindowScan(StreamingWindow window){this.window=Objects.requireNonNull(window);level=Math.min(maxLevel,window.maxLevel());startLevel();}
        /** Keeps the MAX_KNOWN_NODES nearest keys by window priority, dropping the rest from this batch. */
        private void trim(){
            if(keys.size()<=StreamingWindow.MAX_KNOWN_NODES)return;
            if(!(keys instanceof TreeSet<LodNodeKey>)){var ordered=new TreeSet<>(window.priority());ordered.addAll(keys);keys=ordered;}
            var ordered=(TreeSet<LodNodeKey>)keys;
            while(ordered.size()>StreamingWindow.MAX_KNOWN_NODES){var removed=ordered.pollLast();batch.remove(removed);omitted++;}
        }
        /** The in-window nodes (and parents) this page's loop will probe, up to its first coordinate jump. */
        private void prefetch(List<byte[]> page)throws IOException{
            var probes=new LinkedHashSet<LodNodeKey>();
            for(byte[] encoded:page){
                LodNodeKey key;
                try{key=records.node(encoded);}catch(IOException|IllegalArgumentException bad){continue;}
                if(key.x()>maxX||key.y()<minY||key.y()>maxY||key.z()<minZ||key.z()>maxZ)break;
                if(!window.includes(key)||exterior(key))continue;
                probes.add(key);if(key.level()<maxLevel)probes.add(key.parent());
            }
            records.prefetchProbes(probes);
        }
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
                if(WorldDatabase.METADATA_PREFETCH)prefetch(page.keys());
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
            trim();
            return enumerationComplete()&&upperRepairs.isEmpty();
        }
        /** Existing keys are indexed even while live updates keep adding parent repairs. */
        public boolean enumerationComplete(){return done&&!previewScan.hasNext();}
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
