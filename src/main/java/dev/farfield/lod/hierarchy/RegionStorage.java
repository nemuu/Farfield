package dev.farfield.lod.hierarchy;

import dev.farfield.lod.TileStorage;
import dev.farfield.lod.VoxelTile;
import dev.farfield.lod.selection.StreamingWindow;
import java.io.*;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.ThreadLocalRandom;
import java.util.zip.CRC32C;
import static java.nio.file.StandardOpenOption.*;

/** Single-I/O-worker region log. Only commit-terminated batches become visible. */
public final class RegionStorage implements AutoCloseable {
    private static final int MAGIC=0x46465247, INDEX_MAGIC=0x46464958, RECORD_MAGIC=0x46524652, VERSION=1;
    private static final int HEADER=40, RECORD=32, PUT=1, DELETE=2, COMMIT=3;
    public static final int MAX_RECORD_BYTES=32*1024*1024;
    private static final long COMPACT_SLACK=8L*1024*1024;
    private static final int CHECKPOINT_COMMITS=32, MAX_INDEXES=64, MAINTENANCE_BYTES=1024*1024;
    private static final long CHECKPOINT_BYTES=1024*1024, CHECKPOINT_NANOS=5_000_000_000L;
    private final Path root;
    private final long compactSlack;
    private final LinkedHashMap<RegionKey,Index> indexes=new LinkedHashMap<>(64,.75f,true);
    private final Map<RegionKey,CorruptDataException> pendingQuarantine=new HashMap<>();
    private final LinkedHashSet<RegionKey> compactionQueue=new LinkedHashSet<>();
    private final Set<WindowScan> scans=Collections.newSetFromMap(new WeakHashMap<>());
    private Compaction compaction;
    private CorruptionListener corruptionListener=keys->{};
    private long recoveredTailBytes, checkpointFailures, committedBatches, payloadLoads, checkpointWrites,
            compactionFailures, compactedRegions, quarantinedRegions;
    private String maintenanceError="";
    @FunctionalInterface public interface CorruptionListener {
        /** Persist dependent-node invalidation before the corrupt file can be moved. Must not call this storage. */
        void detected(Set<LodNodeKey> regionKeys)throws IOException;
    }
    public static final class CorruptRegionException extends IOException {
        private CorruptRegionException(String message,Throwable cause){super(message,cause);}
    }
    private static final class CorruptDataException extends IOException {
        CorruptDataException(String message){super(message);}
        CorruptDataException(String message,Throwable cause){super(message,cause);}
    }
    private record RegionKey(int level,int x,int y,int z) {
        static RegionKey of(LodNodeKey key){return new RegionKey(key.level(),Math.floorDiv(key.x(),8),Math.floorDiv(key.y(),8),Math.floorDiv(key.z(),8));}
        LodNodeKey node(int slot){return new LodNodeKey(level,x*8+(slot&7),y*8+(slot>>>6),z*8+((slot>>>3)&7));}
    }
    private record Entry(long offset,int length,int crc) {}
    private static final class Index {
        final long generation;long end=HEADER,sequence,checkpointEnd=HEADER,dirtySince;int dirtyCommits;
        final Map<Integer,Entry> entries=new HashMap<>();
        Index(long generation){this.generation=generation;}
        long liveBytes(){return entries.values().stream().mapToLong(e->RECORD+(long)e.length).sum();}
    }
    public RegionStorage(Path root){this(root,COMPACT_SLACK);}
    RegionStorage(Path root,long compactSlack){if(compactSlack<0)throw new IllegalArgumentException("Negative compaction slack");this.root=root.toAbsolutePath().normalize();this.compactSlack=compactSlack;}
    private static int slot(LodNodeKey key){return Math.floorMod(key.x(),8)|(Math.floorMod(key.z(),8)<<3)|(Math.floorMod(key.y(),8)<<6);}
    private Path path(RegionKey key){return root.resolve("l"+key.level).resolve(key.x+"_"+key.y+"_"+key.z+".ffrg");}
    public Path regionPath(LodNodeKey key){return path(RegionKey.of(key));}
    private Path checkpoint(RegionKey key){return path(key).resolveSibling(path(key).getFileName()+".idx");}
    public long recoveredTailBytes(){return recoveredTailBytes;}
    public long checkpointFailures(){return checkpointFailures;}
    public long committedBatches(){return committedBatches;}
    public long payloadLoads(){return payloadLoads;}
    public long checkpointWrites(){return checkpointWrites;}
    public long compactionFailures(){return compactionFailures;}
    public long compactedRegions(){return compactedRegions;}
    public long quarantinedRegions(){return quarantinedRegions;}
    public String maintenanceError(){return maintenanceError;}
    public Map<String,Long> storageStats(){return Map.of("checkpointWrites",checkpointWrites,"checkpointFailures",checkpointFailures,
            "compactionFailures",compactionFailures,"compactedRegions",compactedRegions,"quarantinedRegions",quarantinedRegions,
            "compactionQueued",(long)compactionQueue.size()+(compaction==null?0:1),"regionCommits",committedBatches,"storageReads",payloadLoads);}
    public void setCorruptionListener(CorruptionListener listener){corruptionListener=Objects.requireNonNull(listener);}
    /** Payloads are already durable after commit; flush only persists rebuildable metadata. */
    public void flush()throws IOException {
        IOException failure=null;
        for(var entry:List.copyOf(indexes.entrySet()))if(entry.getValue().dirtyCommits!=0){
            try{saveCheckpoint(entry.getKey(),entry.getValue());}
            catch(IOException error){checkpointFailures++;if(failure==null)failure=error;else failure.addSuppressed(error);}
        }
        if(failure!=null)throw failure;
    }
    /** One bounded copy slice, separate from successful writes. A failed maintenance job is retried later. */
    public void maintenance()throws IOException {
        for(var entry:List.copyOf(indexes.entrySet()))if(checkpointDue(entry.getValue())){
            saveCheckpointBestEffort(entry.getKey(),entry.getValue());break;
        }
        if(compaction==null&&!compactionQueue.isEmpty()){
            RegionKey key=compactionQueue.iterator().next();compactionQueue.remove(key);
            // An evicted index is rediscovered by normal access. Maintenance must not replay an unbounded cold log.
            Index index=indexes.get(key);
            if(index!=null&&needsCompaction(index))try{compaction=new Compaction(key,index);}
            catch(IOException failure){compactionFailed(key,failure);throw failure;}
        }
        if(compaction==null)return;
        RegionKey key=compaction.key;
        try{if(compaction.advance(MAINTENANCE_BYTES)){compaction=null;compactedRegions++;maintenanceError="";}}
        catch(IOException failure){
            try{abortCompaction();}catch(IOException cleanup){failure.addSuppressed(cleanup);}
            compactionFailed(key,failure);
            if(failure instanceof CorruptDataException corrupt)throw quarantine(key,corrupt);
            throw failure;
        }
    }
    @Override public void close()throws IOException {
        IOException failure=null;try{flush();}catch(IOException error){failure=error;}
        try{abortCompaction();}catch(IOException error){if(failure==null)failure=error;else failure.addSuppressed(error);}
        if(failure!=null)throw failure;
    }
    public Set<LodNodeKey> listKeys() throws IOException {
        var keys=new HashSet<LodNodeKey>();
        if(!Files.exists(root))return Set.of();
        try(var levels=Files.newDirectoryStream(root,"l*")){
            for(Path level:levels){if(!Files.isDirectory(level,LinkOption.NOFOLLOW_LINKS))continue;
                int l;try{l=Integer.parseInt(level.getFileName().toString().substring(1));}catch(NumberFormatException ignored){continue;}
                if(l<0||l>RegionPyramid.MAX_STORED_LEVEL)continue;
                try(var files=Files.newDirectoryStream(level,"*.ffrg")){
                    for(Path file:files){if(!Files.isRegularFile(file,LinkOption.NOFOLLOW_LINKS))continue;
                        String[] xyz=file.getFileName().toString().replace(".ffrg","").split("_");if(xyz.length!=3)continue;
                        RegionKey region;try{region=new RegionKey(l,Integer.parseInt(xyz[0]),Integer.parseInt(xyz[1]),Integer.parseInt(xyz[2]));}
                        catch(NumberFormatException ignored){continue;}
                        if(!path(region).getFileName().equals(file.getFileName()))continue;
                        try{Index index=index(region,false);if(index!=null)for(int slot:index.entries.keySet())keys.add(region.node(slot));}
                        catch(CorruptRegionException quarantined){/* Unrelated valid regions remain discoverable. */}
                    }
                }
            }
        }
        return Set.copyOf(keys);
    }
    public boolean contains(LodNodeKey key)throws IOException {
        Index index=index(RegionKey.of(key),false);return index!=null&&index.entries.containsKey(slot(key));
    }
    /** Sparse file enumeration retains distant incomplete coverage without probing millions of absent coordinates. */
    public WindowScan scan(StreamingWindow window){return scan(window,key->true);}
    WindowScan scan(StreamingWindow window,java.util.function.Predicate<LodNodeKey> allowed){return new WindowScan(window,allowed);}
    public final class WindowScan implements AutoCloseable {
        private final StreamingWindow window;
        private final java.util.function.Predicate<LodNodeKey> allowed;
        private final TreeSet<LodNodeKey> keys;
        private final Set<LodNodeKey> batch=new HashSet<>();
        private DirectoryStream<Path> directory;private Iterator<Path> files;
        private int level,scanned;private long omitted,failedRegions;private String lastError="";private boolean done;
        private WindowScan(StreamingWindow window,java.util.function.Predicate<LodNodeKey> allowed){this.window=window;this.allowed=allowed;keys=new TreeSet<>(window.priority());level=window.maxLevel();scans.add(this);}
        public boolean advance(int fileBudget)throws IOException{
            if(fileBudget<1||fileBudget>256)throw new IllegalArgumentException("Invalid index batch budget");
            batch.clear();if(done)return true;
            try{
                int processed=0;
                while(level>=0&&processed<fileBudget){
                    if(directory==null){
                        try{directory=Files.newDirectoryStream(root.resolve("l"+level),"*.ffrg");files=directory.iterator();}
                        catch(NoSuchFileException missing){level--;continue;}
                    }
                    if(!files.hasNext()){closeDirectory();level--;continue;}
                    Path path=files.next();processed++;scanned++;
                    String[] xyz=path.getFileName().toString().replace(".ffrg","").split("_");if(xyz.length!=3)continue;
                    RegionKey region;try{region=new RegionKey(level,Integer.parseInt(xyz[0]),Integer.parseInt(xyz[1]),Integer.parseInt(xyz[2]));}
                    catch(NumberFormatException invalid){continue;}
                    if(!path(region).getFileName().equals(path.getFileName()))continue;
                    LodNodeKey bounds;try{bounds=new LodNodeKey(level+3,region.x,region.y,region.z);}catch(IllegalArgumentException invalid){continue;}
                    double radius=(window.distanceChunks()+16)*16.0;
                    if(bounds.distanceSquaredTo(window.x(),window.y(),window.z())>radius*radius)continue;
                    if((long)bounds.originBlockY()+bounds.spanBlocks()<window.minY()-(16<<window.maxLevel())
                            ||bounds.originBlockY()>(long)window.minY()+window.height()+(16<<window.maxLevel()))continue;
                    if(!Files.isRegularFile(path,LinkOption.NOFOLLOW_LINKS))continue;
                    Index index;
                    try{index=index(region,false);}catch(IOException corrupt){failedRegions++;lastError=path.getFileName()+": "+corrupt.getMessage();continue;}
                    if(index==null)continue;
                    for(int slot:index.entries.keySet()){
                        var key=region.node(slot);if(!window.includes(key)||!allowed.test(key))continue;
                        // Fine far nodes are dispensable only when a real stored ancestor supplies coverage.
                        boolean covered=false;
                        if(!window.detailIncludes(key))for(var ancestor=key;ancestor.level()<window.maxLevel();){
                            ancestor=ancestor.parent();
                            try{if(allowed.test(ancestor)&&contains(ancestor)){covered=true;break;}}catch(IOException invalidAncestor){lastError="Unreadable ancestor "+ancestor;break;}
                        }
                        if(covered)continue;
                        keys.add(key);batch.add(key);
                        if(keys.size()>StreamingWindow.MAX_KNOWN_NODES){var removed=keys.pollLast();batch.remove(removed);omitted++;}
                    }
                }
                done=level<0;return done;
            }catch(DirectoryIteratorException failure){close();throw failure.getCause();}
            catch(IOException|RuntimeException failure){close();throw failure;}
        }
        public void forget(Set<LodNodeKey> removed){keys.removeAll(removed);batch.removeAll(removed);}
        // A later region in the same batch may invalidate an ancestor that was visited earlier.
        public Set<LodNodeKey> keys(){return keys.stream().filter(allowed).collect(java.util.stream.Collectors.toUnmodifiableSet());}
        public Set<LodNodeKey> batchKeys(){return batch.stream().filter(allowed).collect(java.util.stream.Collectors.toUnmodifiableSet());}
        public int scannedRegions(){return scanned;}
        /** Directory streams do not enumerate the whole world's file count in advance. */
        public int totalRegions(){return done?scanned:-1;}
        public long omittedNodes(){return omitted;}
        public long failedRegions(){return failedRegions;}
        public String lastError(){return lastError.length()>512?lastError.substring(0,512):lastError;}
        private void closeDirectory()throws IOException{if(directory!=null){directory.close();directory=null;files=null;}}
        @Override public void close()throws IOException{try{closeDirectory();}finally{done=true;scans.remove(this);}}
    }
    public Optional<VoxelTile> load(LodNodeKey key)throws IOException{
        RegionKey region=RegionKey.of(key);Index index=index(region,false);if(index==null)return Optional.empty();
        Entry entry=index.entries.get(slot(key));if(entry==null)return Optional.empty();
        byte[] bytes;
        try{
            try(var file=FileChannel.open(path(region),READ)){bytes=payload(file,entry);}
            payloadLoads++;
            VoxelTile tile;
            try{tile=TileStorage.decode(bytes,key.originChunkX(),key.originChunkZ());RegionPyramid.validate(key,tile);}
            catch(IOException|IllegalArgumentException invalid){throw new CorruptDataException("Invalid region node payload: "+key,invalid);}
            return Optional.of(tile);
        }catch(CorruptDataException corrupt){throw quarantine(region,corrupt);}
    }
    public void commit(Map<LodNodeKey,VoxelTile> updates,Set<LodNodeKey> deletions)throws IOException{
        var grouped=new LinkedHashMap<RegionKey,Map<Integer,VoxelTile>>();
        for(var entry:updates.entrySet()){
            RegionPyramid.validate(entry.getKey(),entry.getValue());
            grouped.computeIfAbsent(RegionKey.of(entry.getKey()),ignored->new TreeMap<>()).put(slot(entry.getKey()),entry.getValue());
        }
        for(var key:deletions) {
            RegionKey region=RegionKey.of(key); Index existing;
            try{existing=index(region,false);}catch(CorruptRegionException quarantined){existing=null;}
            if(existing!=null && existing.entries.containsKey(slot(key)))
                grouped.computeIfAbsent(region,ignored->new TreeMap<>()).put(slot(key),null);
            else if(grouped.containsKey(region)) grouped.get(region).remove(slot(key));
        }
        grouped.values().removeIf(Map::isEmpty);
        for(var group:grouped.entrySet())append(group.getKey(),group.getValue());
    }
    private void append(RegionKey key,Map<Integer,VoxelTile> changes)throws IOException{
        if(compaction!=null&&compaction.key.equals(key)){abortCompaction();scheduleCompaction(key);}
        Index index;
        try{index=index(key,true);}catch(CorruptRegionException quarantined){index=index(key,true);}
        Path path=path(key);long start=index.end;long sequence=index.sequence+1;
        var staged=new HashMap<Integer,Entry>();var digest=new CRC32C();int count=0;
        try(var file=FileChannel.open(path,READ,WRITE)){
            file.truncate(start);file.position(start);
            for(var change:changes.entrySet()){
                byte[] bytes=change.getValue()==null?new byte[0]:TileStorage.encode(change.getValue());
                if(bytes.length>MAX_RECORD_BYTES)throw new IOException("Encoded brick exceeds bounded region record size");
                int kind=change.getValue()==null?DELETE:PUT,crc=crc(bytes,0,bytes.length);
                byte[] header=record(kind,sequence,change.getKey(),bytes.length,crc);
                long offset=file.position()+RECORD;write(file,header);write(file,bytes);digest.update(header,0,header.length);count++;
                staged.put(change.getKey(),kind==DELETE?null:new Entry(offset,bytes.length,crc));
            }
            // Commit marker is checksummed and durable with all preceding payloads.
            write(file,record(COMMIT,sequence,count,0,(int)digest.getValue()));file.force(false);
            index.end=file.position();index.sequence=sequence;
        }catch(IOException|RuntimeException failure){
            // Never publish a partial transaction; reopening also ignores this suffix.
            indexes.remove(key);throw failure;
        }
        for(var entry:staged.entrySet()){if(entry.getValue()==null)index.entries.remove(entry.getKey());else index.entries.put(entry.getKey(),entry.getValue());}
        committedBatches++;markDirty(index);
        if(checkpointDue(index))saveCheckpointBestEffort(key,index);
        if(needsCompaction(index))scheduleCompaction(key);
    }
    private Index index(RegionKey key,boolean create)throws IOException{
        CorruptDataException pending=pendingQuarantine.get(key);if(pending!=null)throw quarantine(key,pending);
        Index cached=indexes.get(key);if(cached!=null)return cached;
        Path path=path(key);
        try(var file=FileChannel.open(path,READ)){
            byte[] header;
            try{header=read(file,0,HEADER);}catch(EOFException truncated){throw new CorruptDataException("Truncated region header",truncated);}
            ByteBuffer h=ByteBuffer.wrap(header);
            if(h.getInt()!=MAGIC||h.getInt()!=VERSION||h.getInt()!=key.level||h.getInt()!=key.x||h.getInt()!=key.y||h.getInt()!=key.z)
                throw new CorruptDataException("Invalid current region header: "+path);
            long generation=h.getLong();h.getInt();if(h.getInt()!=crc(header,0,HEADER-4))throw new CorruptDataException("Region header checksum mismatch: "+path);
            Index index=loadCheckpoint(key,generation,file.size());if(index==null)index=new Index(generation);
            scan(file,index);
            cacheIndex(key,index);if(needsCompaction(index))scheduleCompaction(key);return index;
        }catch(NoSuchFileException missing){
            if(!create)return null;
            Files.createDirectories(path.getParent());Index index=new Index(ThreadLocalRandom.current().nextLong());
            try(var file=FileChannel.open(path,CREATE_NEW,WRITE)){write(file,fileHeader(key,index.generation));file.force(true);}
            cacheIndex(key,index);return index;
        }catch(CorruptDataException corrupt){throw quarantine(key,corrupt);}
    }
    private void cacheIndex(RegionKey key,Index index){
        indexes.put(key,index);
        while(indexes.size()>MAX_INDEXES){
            var eldest=indexes.entrySet().iterator().next();
            if(eldest.getValue().dirtyCommits!=0)saveCheckpointBestEffort(eldest.getKey(),eldest.getValue());
            indexes.remove(eldest.getKey());
        }
    }
    private void scan(FileChannel file,Index index)throws IOException{
        long position=index.end,size=file.size(),sequence=-1;int count=0;var staged=new HashMap<Integer,Entry>();var digest=new CRC32C();
        CorruptDataException corruptPayload=null;boolean malformed=false;
        while(position+RECORD<=size){
            byte[] header=read(file,position,RECORD);ByteBuffer h=ByteBuffer.wrap(header);
            if(h.getInt()!=RECORD_MAGIC){malformed=true;break;}
            int kind=h.getInt();long tx=h.getLong();int slot=h.getInt(),length=h.getInt(),payloadCrc=h.getInt(),headerCrc=h.getInt();
            if(headerCrc!=crc(header,0,RECORD-4)||length<0||length>MAX_RECORD_BYTES||position+RECORD+length>size){
                if(kind==COMMIT)throw new CorruptDataException("Damaged region commit marker");
                malformed=true;break;
            }
            if(sequence==-1){if(tx<=index.sequence){malformed=true;break;}sequence=tx;}
            if(tx!=sequence){malformed=true;break;}
            if(kind==COMMIT){
                if(length!=0||slot!=count||payloadCrc!=(int)digest.getValue())throw new CorruptDataException("Committed region batch has invalid record count or digest");
                if(corruptPayload!=null)throw corruptPayload;
                staged.forEach((id,entry)->{if(entry==null)index.entries.remove(id);else index.entries.put(id,entry);});
                index.end=position+RECORD;index.sequence=tx;sequence=-1;count=0;staged.clear();digest.reset();
                markDirty(index);
            }else{
                if((kind!=PUT&&kind!=DELETE)||slot<0||slot>=512||kind==DELETE&&length!=0||staged.containsKey(slot)){malformed=true;break;}
                Entry entry=new Entry(position+RECORD,length,payloadCrc);
                if(kind==PUT){try{payload(file,entry);}catch(CorruptDataException checksumFailure){corruptPayload=checksumFailure;}}
                staged.put(slot,kind==DELETE?null:entry);digest.update(header,0,header.length);count++;
            }
            position+=RECORD+length;
        }
        // A damaged middle header must never turn later durable transactions into an apparently torn tail.
        if(malformed&&hasCommitAfter(file,position,size,index.sequence))throw new CorruptDataException("Damaged region record precedes a committed transaction");
        recoveredTailBytes+=size-index.end;
    }
    private static boolean hasCommitAfter(FileChannel file,long start,long size,long committedSequence)throws IOException {
        long remaining=size-start;
        // With an already malformed header, an oversized ambiguous suffix is quarantined rather than truncated.
        if(remaining>8L*1024*1024)return true;
        final int chunk=64*1024;long at=start;
        while(at+RECORD<=size){
            int length=(int)Math.min(chunk+RECORD-1,size-at);byte[] bytes=read(file,at,length);ByteBuffer b=ByteBuffer.wrap(bytes);
            for(int i=0;i+RECORD<=length&&i<chunk;i++){
                if(bytes[i]!=(byte)(RECORD_MAGIC>>>24)||b.getInt(i)!=RECORD_MAGIC||b.getInt(i+4)!=COMMIT)continue;
                int count=b.getInt(i+16);
                if(b.getLong(i+8)>committedSequence&&count>=0&&count<=512&&b.getInt(i+20)==0
                        &&b.getInt(i+28)==crc(bytes,i,RECORD-4))return true;
            }
            at+=chunk;
        }
        return false;
    }
    private Index loadCheckpoint(RegionKey key,long generation,long size){
        Path path=checkpoint(key);
        try{
            long length=Files.size(path);if(length<40||length>40+512L*20)return null;
            byte[] bytes=Files.readAllBytes(path);if(ByteBuffer.wrap(bytes,bytes.length-4,4).getInt()!=crc(bytes,0,bytes.length-4))return null;
            ByteBuffer b=ByteBuffer.wrap(bytes);if(b.getInt()!=INDEX_MAGIC||b.getInt()!=VERSION||b.getLong()!=generation)return null;
            Index index=new Index(generation);index.end=b.getLong();index.sequence=b.getLong();int count=b.getInt();
            if(index.end<HEADER||index.end>size||count<0||count>512||bytes.length!=40+count*20)return null;
            for(int i=0;i<count;i++){
                int slot=b.getInt();Entry entry=new Entry(b.getLong(),b.getInt(),b.getInt());
                if(slot<0||slot>=512||entry.offset<HEADER+RECORD||entry.length<0||entry.length>MAX_RECORD_BYTES||entry.offset+entry.length>index.end||index.entries.put(slot,entry)!=null)return null;
            }
            index.checkpointEnd=index.end;return index;
        }catch(IOException|RuntimeException invalid){return null;}
    }
    private void saveCheckpointBestEffort(RegionKey key,Index index){
        try{saveCheckpoint(key,index);}catch(IOException failure){checkpointFailures++;maintenanceError=boundedMessage(failure);}
    }
    private void saveCheckpoint(RegionKey key,Index index)throws IOException {
        Path destination=checkpoint(key),temporary=null;
        try{
            ByteBuffer data=ByteBuffer.allocate(40+index.entries.size()*20);
            data.putInt(INDEX_MAGIC).putInt(VERSION).putLong(index.generation).putLong(index.end).putLong(index.sequence).putInt(index.entries.size());
            for(var entry:new TreeMap<>(index.entries).entrySet())data.putInt(entry.getKey()).putLong(entry.getValue().offset).putInt(entry.getValue().length).putInt(entry.getValue().crc);
            data.putInt(crc(data.array(),0,data.position()));temporary=Files.createTempFile(destination.getParent(),"index-",".tmp");
            try(var file=FileChannel.open(temporary,WRITE)){write(file,data.array());file.force(false);}replace(temporary,destination);
            index.checkpointEnd=index.end;index.dirtyCommits=0;index.dirtySince=0;checkpointWrites++;
        }
        finally{if(temporary!=null)try{Files.deleteIfExists(temporary);}catch(IOException ignored){}}
    }
    private static void markDirty(Index index){if(index.dirtyCommits++==0)index.dirtySince=System.nanoTime();}
    private static boolean checkpointDue(Index index){return index.dirtyCommits!=0&&(index.dirtyCommits>=CHECKPOINT_COMMITS
            ||index.end-index.checkpointEnd>=CHECKPOINT_BYTES||System.nanoTime()-index.dirtySince>=CHECKPOINT_NANOS);}
    private boolean needsCompaction(Index index){return index.end>compactSlack+index.liveBytes()*3;}
    private void scheduleCompaction(RegionKey key){
        if(compaction!=null&&compaction.key.equals(key))return;
        compactionQueue.add(key);
        while(compactionQueue.size()>MAX_INDEXES)compactionQueue.remove(compactionQueue.iterator().next());
    }
    private void compactionFailed(RegionKey key,IOException failure){compactionFailures++;maintenanceError=boundedMessage(failure);scheduleCompaction(key);}
    private static String boundedMessage(Throwable failure){String message=String.valueOf(failure.getMessage());return message.length()>512?message.substring(0,512):message;}
    private void abortCompaction()throws IOException {if(compaction!=null){var old=compaction;compaction=null;old.close();}}
    private CorruptRegionException quarantine(RegionKey key,CorruptDataException reason)throws IOException {
        pendingQuarantine.put(key,reason);
        indexes.remove(key);compactionQueue.remove(key);
        if(compaction!=null&&compaction.key.equals(key))abortCompaction();
        var affected=new LinkedHashSet<LodNodeKey>();for(int i=0;i<512;i++)affected.add(key.node(i));
        // Dependency invalidation must become durable before any old bytes or index disappear.
        corruptionListener.detected(Set.copyOf(affected));
        for(var scan:List.copyOf(scans))scan.forget(affected);
        String suffix=".corrupt-"+UUID.randomUUID();Path original=path(key);
        Files.move(original,original.resolveSibling(original.getFileName()+suffix),StandardCopyOption.ATOMIC_MOVE);
        Path idx=checkpoint(key);
        if(Files.isRegularFile(idx,LinkOption.NOFOLLOW_LINKS))try{Files.move(idx,idx.resolveSibling(idx.getFileName()+suffix),StandardCopyOption.ATOMIC_MOVE);}
        catch(IOException ignored){/* Generation checks reject the stale index when the data file is recreated. */}
        pendingQuarantine.remove(key);quarantinedRegions++;return new CorruptRegionException("Quarantined corrupt cache region "+original.getFileName()+": "+reason.getMessage(),reason);
    }
    /** A private copy is built in <=1 MiB slices; writers abort it before changing its source region. */
    private final class Compaction implements AutoCloseable {
        final RegionKey key;final Path temporary;final Index next=new Index(ThreadLocalRandom.current().nextLong());
        final Iterator<Map.Entry<Integer,Entry>> entries;final CRC32C digest=new CRC32C(),payloadDigest=new CRC32C();
        final byte[] buffer=new byte[64*1024];FileChannel input,output;Map.Entry<Integer,Entry> current;
        long copied,currentOffset;int count;boolean installed;
        Compaction(RegionKey key,Index old)throws IOException {
            this.key=key;entries=new TreeMap<>(old.entries).entrySet().iterator();next.sequence=1;
            temporary=Files.createTempFile(path(key).getParent(),"compact-",".tmp");
            try{input=FileChannel.open(path(key),READ);output=FileChannel.open(temporary,WRITE);write(output,fileHeader(key,next.generation));}
            catch(IOException failure){try{close();}catch(IOException cleanup){failure.addSuppressed(cleanup);}throw failure;}
        }
        boolean advance(int budget)throws IOException {
            int remaining=budget;
            while(remaining>0){
                if(current==null){
                    if(!entries.hasNext()){
                        write(output,record(COMMIT,1,count,0,(int)digest.getValue()));output.force(true);next.end=output.position();
                        input.close();output.close();input=null;output=null;
                        replace(temporary,path(key));installed=true;markDirty(next);cacheIndex(key,next);
                        saveCheckpointBestEffort(key,next);return true;
                    }
                    current=entries.next();copied=0;payloadDigest.reset();
                    var entry=current.getValue();byte[] header=record(PUT,1,current.getKey(),entry.length,entry.crc);
                    currentOffset=output.position()+RECORD;write(output,header);digest.update(header,0,header.length);remaining-=RECORD;
                }
                var entry=current.getValue();
                int length=(int)Math.min(Math.min(entry.length-copied,buffer.length),Math.max(0,remaining));
                if(length>0){
                    ByteBuffer bytes=ByteBuffer.wrap(buffer,0,length);
                    while(bytes.hasRemaining()){
                        int n=input.read(bytes,entry.offset+copied+bytes.position());
                        if(n<0)throw new CorruptDataException("Truncated payload while compacting");
                        if(n==0)throw new IOException("Region compaction read made no progress");
                    }
                    payloadDigest.update(buffer,0,length);bytes.flip();
                    while(bytes.hasRemaining())if(output.write(bytes)<=0)throw new IOException("Region compaction write made no progress");
                    copied+=length;remaining-=length;
                }
                if(copied==entry.length){
                    if((int)payloadDigest.getValue()!=entry.crc)throw new CorruptDataException("Region payload checksum mismatch during compaction");
                    next.entries.put(current.getKey(),new Entry(currentOffset,entry.length,entry.crc));current=null;count++;
                }
            }
            return false;
        }
        @Override public void close()throws IOException {
            IOException failure=null;
            if(input!=null)try{input.close();}catch(IOException error){failure=error;}
            if(output!=null)try{output.close();}catch(IOException error){if(failure==null)failure=error;else failure.addSuppressed(error);}
            if(!installed)try{Files.deleteIfExists(temporary);}catch(IOException error){if(failure==null)failure=error;else failure.addSuppressed(error);}
            if(failure!=null)throw failure;
        }
    }
    private static byte[] fileHeader(RegionKey key,long generation){ByteBuffer b=ByteBuffer.allocate(HEADER);b.putInt(MAGIC).putInt(VERSION).putInt(key.level).putInt(key.x).putInt(key.y).putInt(key.z).putLong(generation).putInt(0);b.putInt(crc(b.array(),0,HEADER-4));return b.array();}
    private static byte[] record(int kind,long tx,int slot,int length,int payloadCrc){ByteBuffer b=ByteBuffer.allocate(RECORD);b.putInt(RECORD_MAGIC).putInt(kind).putLong(tx).putInt(slot).putInt(length).putInt(payloadCrc);b.putInt(crc(b.array(),0,RECORD-4));return b.array();}
    private static byte[] payload(FileChannel file,Entry entry)throws IOException{
        byte[] bytes;try{bytes=read(file,entry.offset,entry.length);}catch(EOFException truncated){throw new CorruptDataException("Truncated region payload",truncated);}
        if(crc(bytes,0,bytes.length)!=entry.crc)throw new CorruptDataException("Region payload checksum mismatch");return bytes;
    }
    private static byte[] read(FileChannel file,long offset,int count)throws IOException{ByteBuffer b=ByteBuffer.allocate(count);while(b.hasRemaining()){int n=file.read(b,offset+b.position());if(n<0)throw new EOFException("Truncated region data");if(n==0)throw new IOException("Region read made no progress");}return b.array();}
    private static void write(FileChannel file,byte[] bytes)throws IOException{ByteBuffer b=ByteBuffer.wrap(bytes);while(b.hasRemaining())if(file.write(b)<=0)throw new IOException("Region write made no progress");}
    private static int crc(byte[] bytes,int offset,int count){var crc=new CRC32C();crc.update(bytes,offset,count);return(int)crc.getValue();}
    private static void replace(Path from,Path to)throws IOException{try{Files.move(from,to,StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING);}catch(AtomicMoveNotSupportedException unsupported){throw new IOException("Cache requires atomic region replacement",unsupported);}}
}
