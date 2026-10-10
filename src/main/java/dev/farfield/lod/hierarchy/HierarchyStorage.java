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
    public static final int DEFAULT_MAX_LEVEL=5;
    public static final String NAMESPACE="world-db-v1";
    private static final long CACHE_BYTES=64L*1024*1024;
    private final int maxLevel;
    private final Integer dimensionMinY,dimensionHeight;
    private final RocksDerivedStorage records;
    private record Cached(VoxelTile tile,long stamp,long bytes) {}
    private final LinkedHashMap<LodNodeKey,Cached> decoded=new LinkedHashMap<>(256,.75f,true);
    private final Set<LodNodeKey> invalidatedKeys=new LinkedHashSet<>(),blockedKeys=new HashSet<>();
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
    public long revision()throws IOException{return records.revision();}
    private boolean isKnown(LodNodeKey key)throws IOException{
        if(blockedKeys.contains(key))return false;
        Cached cached=decoded.get(key);
        if(cached!=null){
            if(cached.stamp==records.nodeStamp(key))return true;
            uncache(key);invalidatedKeys.add(key);
        }
        try{return records.contains(key);}
        catch(RocksDerivedStorage.CorruptRecordException corrupt){discardCorrupt(key,corrupt);return false;}
    }
    public boolean contains(LodNodeKey key)throws IOException{checkLevel(key);return isKnown(key);}
    /** Facts already committed their stamps. Retire dependants without changing any database resource. */
    public void invalidateSourceChanges(Collection<LodNodeKey> leaves){
        var affected=new HashSet<LodNodeKey>();
        for(var leaf:leaves){if(leaf.level()!=0)throw new IllegalArgumentException("Expected source leaf");affected.add(leaf);addAncestors(leaf,affected);}
        for(var key:affected){uncache(key);invalidatedKeys.add(key);}
    }
    public void discardSourceLeaves(Collection<LodNodeKey> leaves)throws IOException{
        var removed=new HashSet<LodNodeKey>();
        for(var leaf:leaves){if(leaf.level()!=0)throw new IllegalArgumentException("Expected source leaf");removed.add(leaf);addAncestors(leaf,removed);}
        for(var key:removed){uncache(key);invalidatedKeys.add(key);blockedKeys.add(key);}
        records.commit(Map.of(),removed);blockedKeys.removeAll(removed);
    }
    public void clearResource()throws IOException{
        records.clearResource();decoded.clear();cacheBytes=0;invalidatedKeys.clear();blockedKeys.clear();
    }
    public Set<LodNodeKey> listKnownKeys()throws IOException{
        var keys=records.listKeys();keys.removeIf(k->k.level()>maxLevel||blockedKeys.contains(k));return Set.copyOf(keys);
    }
    public WindowScan scanWindow(StreamingWindow window){return new WindowScan(window);}
    public boolean containsColumn(int x,int z,int minY,int height)throws IOException{
        for(int y=minY>>4;y<(minY+height)>>4;y++)if(!isKnown(new LodNodeKey(0,x,y,z)))return false;return true;
    }
    public Optional<VoxelTile> load(LodNodeKey key)throws IOException{
        checkLevel(key);if(blockedKeys.contains(key))return Optional.empty();
        Cached cached=decoded.get(key);
        if(cached!=null){
            if(cached.stamp==records.nodeStamp(key))return Optional.of(cached.tile);
            uncache(key);invalidatedKeys.add(key);
        }
        try{var tile=records.load(key);if(tile.isPresent())cache(key,tile.get());return tile;}
        catch(RocksDerivedStorage.CorruptRecordException corrupt){discardCorrupt(key,corrupt);return Optional.empty();}
    }
    private void discardCorrupt(LodNodeKey key,IOException cause)throws IOException{
        var removed=new HashSet<LodNodeKey>();removed.add(key);addAncestors(key,removed);
        for(var invalid:removed){uncache(invalid);invalidatedKeys.add(invalid);blockedKeys.add(invalid);}
        try{records.commit(Map.of(),removed);blockedKeys.removeAll(removed);}
        catch(IOException failure){failure.addSuppressed(cause);throw failure;}
    }
    public void save(LodNodeKey key,VoxelTile tile)throws IOException{
        checkLevel(key);RegionPyramid.validate(key,tile);
        if(key.level()==0){updateLeaves(Map.of(key,tile),false);return;}
        var removed=new HashSet<LodNodeKey>();addAncestors(key,removed);
        records.commit(Map.of(key,tile),removed);publish(Map.of(key,tile),removed);
    }
    public Map<LodNodeKey,VoxelTile> splitColumn(VoxelTile column){
        if(column.width()!=16||column.depth()!=16||column.cellSize()!=1||column.minY()%16!=0||column.height()%16!=0)
            throw new IllegalArgumentException("Expected section-aligned unit-voxel column");
        int start=column.minY(),end=Math.addExact(start,column.height());
        if(dimensionMinY!=null){
            if(start!=dimensionMinY||column.height()!=dimensionHeight)throw new IllegalArgumentException("Column dimension mismatch");
            int alignment=16<<maxLevel;start=Math.floorDiv(start,alignment)*alignment;end=Math.toIntExact(-Math.floorDiv(-(long)end,alignment)*alignment);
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
            leaves.put(key,brick);addExteriorAir(leaves,brick.chunkX(),brick.chunkZ());
        }
        return updateLeaves(leaves,false);
    }
    private void addExteriorAir(Map<LodNodeKey,VoxelTile> leaves,int x,int z)throws IOException{
        if(dimensionMinY==null)return;
        int alignment=16<<maxLevel,start=Math.floorDiv(dimensionMinY,alignment)*alignment;
        int end=Math.toIntExact(-Math.floorDiv(-(long)dimensionMinY-dimensionHeight,alignment)*alignment);
        for(int y=start;y<end;y+=16){
            if(y>=dimensionMinY&&y<dimensionMinY+dimensionHeight)continue;
            var key=new LodNodeKey(0,x,y>>4,z);if(!isKnown(key))leaves.putIfAbsent(key,new VoxelTile(x,z,y,16,16,16,1,new int[4096]));
        }
    }
    public Map<LodNodeKey,VoxelTile> importMissing(VoxelTile column)throws IOException{return updateLeaves(new LinkedHashMap<>(splitColumn(column)),true);}
    private Map<LodNodeKey,VoxelTile> updateLeaves(Map<LodNodeKey,VoxelTile> leaves,boolean missingOnly)throws IOException{
        var changed=new LinkedHashMap<LodNodeKey,VoxelTile>();var deletions=new HashSet<LodNodeKey>();
        var affected=new LinkedHashMap<LodNodeKey,Map<LodNodeKey,VoxelTile>>();
        for(var entry:leaves.entrySet()){
            var key=entry.getKey();var tile=entry.getValue();var old=load(key);
            boolean same=old.isPresent()&&(missingOnly||same(old.get(),tile));
            if(!same)changed.put(key,tile);
            if(maxLevel>0&&(!same||needsRepair(key)))affected.computeIfAbsent(key.parent(),ignored->new LinkedHashMap<>()).put(key,same?old.orElseThrow():tile);
        }
        for(int level=1;level<=maxLevel&&!affected.isEmpty();level++){
            var next=new LinkedHashMap<LodNodeKey,Map<LodNodeKey,VoxelTile>>();
            for(var entry:affected.entrySet()){
                var key=entry.getKey();boolean complete=true;
                for(var child:key.children())if(deletions.contains(child)||!changed.containsKey(child)&&!isKnown(child)){complete=false;break;}
                if(!complete){deletions.add(key);addAncestors(key,deletions);continue;}
                var previous=load(key);VoxelTile parent;
                if(previous.isPresent()){
                    parent=RegionPyramid.patch(key,previous.get(),entry.getValue());patchedOctants+=entry.getValue().size();
                }else{
                    var children=new ArrayList<VoxelTile>(8);
                    for(var child:key.children())children.add(changed.containsKey(child)?changed.get(child):load(child).orElseThrow(()->new IOException("Missing known child "+child)));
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
        // Absent or stamp-stale ancestors cannot render; avoid rewriting their tombstones on unchanged captures.
        for(var iterator=deletions.iterator();iterator.hasNext();)if(!records.contains(iterator.next()))iterator.remove();
        records.commit(changed,deletions);publish(changed,deletions);
        return Collections.unmodifiableMap(changed);
    }
    private void publish(Map<LodNodeKey,VoxelTile> updates,Set<LodNodeKey> deletions)throws IOException{
        for(var key:deletions){uncache(key);invalidatedKeys.add(key);blockedKeys.remove(key);}
        for(var entry:updates.entrySet()){cache(entry.getKey(),entry.getValue());invalidatedKeys.remove(entry.getKey());blockedKeys.remove(entry.getKey());}
    }
    private boolean needsRepair(LodNodeKey leaf)throws IOException{
        for(var key=leaf;key.level()<maxLevel;){key=key.parent();if(!isKnown(key))return true;}return false;
    }
    private void addAncestors(LodNodeKey child,Set<LodNodeKey> target){
        for(var key=child;key.level()<maxLevel;){key=key.parent();target.add(key);}
    }
    public Set<LodNodeKey> drainInvalidatedKeys(){var copy=Set.copyOf(invalidatedKeys);invalidatedKeys.clear();return copy;}
    public Set<LodNodeKey> drainRepairedKeys(){return Set.of();}
    public int pendingRepairCount(){return 0;}
    /** RocksDB compacts in the background; facts scanning schedules stale leaves for rebaking. */
    public void maintenance()throws IOException{records.flush();}
    public void flush()throws IOException{records.flush();}
    @Override public void close()throws IOException{try{flush();}finally{records.close();decoded.clear();cacheBytes=0;}}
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
            minY=coordinate((double)window.minY()-(16<<maxLevel),span);maxY=coordinate((double)window.minY()+window.height()+(16<<maxLevel),span);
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
                        if(!isKnown(key))continue;
                        boolean covered=false;
                        if(!window.detailIncludes(key))for(var ancestor=key;ancestor.level()<maxLevel;){ancestor=ancestor.parent();if(isKnown(ancestor)){covered=true;break;}}
                        if(covered)continue;
                        keys.add(key);batch.add(key);
                        if(keys.size()>StreamingWindow.MAX_KNOWN_NODES){var removed=keys.pollLast();batch.remove(removed);omitted++;}
                    }catch(IOException bad){failures++;lastError=bad.toString();}
                }
                if(!jumped&&page.complete())nextLevel();
            }
            return done;
        }
        public void forget(Set<LodNodeKey> removed){keys.removeAll(removed);batch.removeAll(removed);}
        private Set<LodNodeKey> current(Collection<LodNodeKey> source)throws IOException{
            var result=new HashSet<LodNodeKey>();for(var key:source)if(isKnown(key))result.add(key);return Set.copyOf(result);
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
