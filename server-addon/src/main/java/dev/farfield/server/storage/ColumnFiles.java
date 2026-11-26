package dev.farfield.server.storage;

import dev.farfield.server.protocol.*;
import java.io.*;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.util.*;

/** Used by a single worker. A separate file namespace never touches FarField's live RocksDB. */
public final class ColumnFiles {
    /**
     * farfield.server.cacheFsync (default off): force each replacement to disk before its atomic rename. The files are
     * caches: the rename keeps them whole across a process crash, and after a power loss a damaged file fails the
     * size/schema/decode checks and is discarded or revalidated. Forcing every column on the serial cache owner capped
     * the client's intake at ~26 columns/s (the server's and client's owners both block on it); off, 52-58/s.
     */
    private static final boolean FSYNC=Boolean.getBoolean("farfield.server.cacheFsync");
    private static final int BATCH=64,MAX_FILES=262_144;
    private record Entry(Path path,long bytes,long order,long contentStamp) {}
    private final Path root;
    private final long quota,lowWater;
    private final Map<Path,Entry> index=new HashMap<>();
    private final NavigableSet<Entry> oldest=new TreeSet<>(Comparator.comparingLong(Entry::order).thenComparing(e->e.path.toString()));
    private volatile long diskBytes,evictions,maintenanceBatches,reads,readBytes;
    private volatile int fileCount;
    private long sequence,contentSequence;
    private boolean cleaning;
    public ColumnFiles(Path root,long quota)throws IOException{
        if(quota<1)throw new IllegalArgumentException("Positive cache quota required");
        this.root=root.toAbsolutePath().normalize();this.quota=quota;lowWater=quota-Math.min(quota/16,4L*1024*1024);
        Files.createDirectories(this.root);
        // Rebuild once on open. Normal reads, writes and reclamation never enumerate the directory.
        try(var paths=Files.walk(this.root)){
            var iterator=paths.iterator();
            while(iterator.hasNext()){
                Path file=iterator.next();
                if(file.toString().endsWith(".ffc.tmp")&&Files.isRegularFile(file)){
                    try{Files.deleteIfExists(file);}catch(IOException ignored){}
                    continue;
                }
                if(!file.toString().endsWith(".ffc")||!Files.isRegularFile(file))continue;
                long modified=Files.getLastModifiedTime(file).toMillis();sequence=Math.max(sequence,modified);
                remember(new Entry(file,Files.size(file),modified,++contentSequence));
                if(index.size()>MAX_FILES)evict(oldest.first());
            }
        }
        cleaning=diskBytes>quota;
    }
    public VersionedColumn read(String dimension,int x,int z)throws IOException {
        reads++;
        Path file=path(dimension,x,z);
        // One open and one bulk read: the header fields used to be separate unbuffered reads on the serial cache owner.
        byte[] bytes;long size;
        try(var channel=FileChannel.open(file,StandardOpenOption.READ)){
            size=channel.size();if(size<90||size>ColumnCodec.MAX_BYTES+128)throw new IOException("Invalid cache file size");
            var buffer=java.nio.ByteBuffer.allocate((int)size);
            while(buffer.hasRemaining())if(channel.read(buffer)<0)break;
            bytes=Arrays.copyOf(buffer.array(),buffer.position());
        }catch(NoSuchFileException|AccessDeniedException absent){
            if(Files.isRegularFile(file))throw absent;
            forget(file);return null;
        }
        try(var in=new DataInputStream(new ByteArrayInputStream(bytes))){
            if(in.readInt()!=0x46464431)throw new IOException("Invalid cache schema");
            long revision=in.readLong();String hash=in.readUTF();int raw=in.readInt(),length=in.readInt();
            if(length<1||length>ColumnCodec.MAX_BYTES||raw<1||raw>ColumnCodec.MAX_BYTES)throw new IOException("Invalid cache sizes");
            byte[] data=in.readNBytes(length);if(data.length!=length||in.read()!=-1)throw new IOException("Truncated/trailing cache");
            var result=new VersionedColumn(revision,new ColumnCodec.Encoded(hash,raw,data));
            // A 3x3 neighborhood read refreshes all dependencies before assembly owns their bytes.
            readBytes+=size;Entry existing=index.get(file);long stamp=existing!=null?existing.contentStamp:++contentSequence;remember(new Entry(file,size,++sequence,stamp));return result;
        }catch(IllegalArgumentException bad){throw new IOException("Invalid cached column",bad);}
    }
    /** Offline convenience. Runtime callers use beginWrite and yield between steps. */
    public void write(String dimension,int x,int z,VersionedColumn column)throws IOException {
        Write write=beginWrite(dimension,x,z,column);while(!write.step()){}
    }
    public Write beginWrite(String dimension,int x,int z,VersionedColumn column){return new Write(path(dimension,x,z),column);}
    public final class Write {
        private final Path file;private final VersionedColumn column;private final long bytes;
        private boolean done;
        private Write(Path file,VersionedColumn column){this.file=file;this.column=column;bytes=86L+column.data().wireBytes();}
        /** At most 64 removals, followed by at most one atomic replacement. */
        public boolean step()throws IOException{
            if(done)return true;
            if(bytes>quota)throw new IOException("Column exceeds cache quota");
            Entry old=index.get(file);long oldBytes=old==null?0:old.bytes;
            long allowed=quota-bytes+oldBytes;int allowedFiles=MAX_FILES-(old==null?1:0);
            if(diskBytes>allowed||index.size()>allowedFiles){
                cleaning=true;reclaim(allowed,allowedFiles,file);
                if(diskBytes>allowed||index.size()>allowedFiles)return false;
            }
            persist(file,column);
            remember(new Entry(file,bytes,++sequence,++contentSequence));done=true;return true;
        }
    }
    /*
     * Each column costs one temporary-file write and one atomic rename on the serial cache owner (about 2-2.6 ms per column
     * on Windows/NTFS before this change, which queued finished jobs for up to 0.75 s at ~230 columns/s). The format, the
     * rename and the free-space guard are unchanged; the per-write overhead around them is removed:
     * - the file is assembled in memory and written with one call (the header fields were separate unbuffered writes);
     * - the temporary name is derived from the target (this class has a single writer), instead of a random
     *   createTempFile probe, and it is deleted only when the rename did not happen;
     * - directories already created in this session are not re-created;
     * - free space is re-read at most once a second or every 16 MiB written, and on every write once it is below 256 MiB.
     */
    private static final long MIN_FREE=64L*1024*1024,RECHECK_FREE=256L*1024*1024,RECHECK_BYTES=16L*1024*1024,RECHECK_NANOS=1_000_000_000L;
    private final Set<Path> directories=new HashSet<>();
    private long usableSpace=-1,spaceCheckedAt,writtenSinceCheck;
    private void requireSpace(long bytes)throws IOException{
        long now=System.nanoTime();
        if(usableSpace<RECHECK_FREE||writtenSinceCheck+bytes>RECHECK_BYTES||now-spaceCheckedAt>RECHECK_NANOS){
            usableSpace=Files.getFileStore(root).getUsableSpace();spaceCheckedAt=now;writtenSinceCheck=0;
        }
        if(usableSpace-writtenSinceCheck<MIN_FREE)throw new IOException("Native cache paused: less than 64 MiB disk space remains");
        writtenSinceCheck+=bytes;
    }
    private static byte[] encodeFile(VersionedColumn column)throws IOException{
        var bytes=new ByteArrayOutputStream(64+column.data().compressed().length);
        try(var out=new DataOutputStream(bytes)){
            out.writeInt(0x46464431);out.writeLong(column.revision());out.writeUTF(column.data().hash());
            out.writeInt(column.data().rawBytes());out.writeInt(column.data().wireBytes());out.write(column.data().compressed());
        }
        return bytes.toByteArray();
    }
    private void writeTemporary(Path tmp,byte[] content)throws IOException{
        Path parent=tmp.getParent();
        if(!directories.contains(parent)){Files.createDirectories(parent);directories.add(parent);}
        try{Files.write(tmp,content,StandardOpenOption.CREATE,StandardOpenOption.TRUNCATE_EXISTING,StandardOpenOption.WRITE);}
        catch(NoSuchFileException removed){
            // The directory was removed behind this session's back: recreate it once.
            directories.remove(parent);Files.createDirectories(parent);directories.add(parent);
            Files.write(tmp,content,StandardOpenOption.CREATE,StandardOpenOption.TRUNCATE_EXISTING,StandardOpenOption.WRITE);
        }
    }
    private void persist(Path file,VersionedColumn column)throws IOException {
        byte[] content=encodeFile(column);
        requireSpace(content.length);
        Path tmp=file.resolveSibling(file.getFileName()+".tmp");boolean moved=false;
        try{
            writeTemporary(tmp,content);
            if(FSYNC)try(var channel=FileChannel.open(tmp,StandardOpenOption.WRITE)){channel.force(true);}
            try{Files.move(tmp,file,StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING);}
            catch(AtomicMoveNotSupportedException fallback){Files.move(tmp,file,StandardCopyOption.REPLACE_EXISTING);}
            moved=true;
        }finally{if(!moved)Files.deleteIfExists(tmp);}
    }
    public void discard(String dimension,int x,int z)throws IOException{Path file=path(dimension,x,z);Files.deleteIfExists(file);forget(file);}
    /** One maintenance slice. The I/O owner schedules a continuation when needed. */
    public void prune()throws IOException{
        if(diskBytes>quota||index.size()>MAX_FILES)cleaning=true;
        if(!cleaning)return;
        reclaim(lowWater,MAX_FILES,null);cleaning=diskBytes>lowWater||index.size()>MAX_FILES;
    }
    private void reclaim(long allowed,int allowedFiles,Path protectedFile)throws IOException{
        maintenanceBatches++;int count=0;
        var iterator=oldest.iterator();
        while((diskBytes>allowed||index.size()>allowedFiles)&&iterator.hasNext()&&count<BATCH){
            Entry victim=iterator.next();if(victim.path.equals(protectedFile))continue;
            Files.deleteIfExists(victim.path);iterator.remove();index.remove(victim.path);diskBytes-=victim.bytes;evictions++;count++;
        }
        fileCount=index.size();
    }
    private void evict(Entry entry)throws IOException{Files.deleteIfExists(entry.path);forget(entry.path);evictions++;}
    private void forget(Path file){Entry old=index.remove(file);if(old!=null){oldest.remove(old);diskBytes-=old.bytes;}fileCount=index.size();}
    private void remember(Entry entry){forget(entry.path);index.put(entry.path,entry);oldest.add(entry);diskBytes+=entry.bytes;fileCount=index.size();}
    public boolean maintenanceNeeded(){return cleaning||diskBytes>quota||fileCount>MAX_FILES;}
    /** Session-local identity of the current file, not proof of valid contents or durable receipt. */
    public long contentStamp(String dimension,int x,int z){var entry=index.get(path(dimension,x,z));return entry==null?0:entry.contentStamp;}
    /** A live snapshot keeps its disk dependency warm without opening the file again. */
    public void touch(String dimension,int x,int z){var entry=index.get(path(dimension,x,z));if(entry!=null)remember(new Entry(entry.path,entry.bytes,++sequence,entry.contentStamp));}
    public record HintPage(long[] columns,int next,boolean done){}
    /** At most 1024 index lookups in the bounded current window; no file or directory reads. */
    public HintPage hints(String dimension,int x,int z,int radius,int offset){
        if(radius<1||radius>dev.farfield.server.StreamRadius.MAX+1||offset<0)throw new IllegalArgumentException("Invalid hint window");
        int width=radius*2+1,total=width*width;if(offset>total)throw new IllegalArgumentException("Invalid hint cursor");
        Path namespace=root.resolve(ColumnCodec.hash(dimension.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        long[] keys=new long[256];int count=0,scans=0;
        while(offset<total&&count<keys.length&&scans++<1024){int cx=x-radius+offset%width,cz=z-radius+offset/width;offset++;
            if(index.containsKey(namespace.resolve(cx+"."+cz+".ffc")))keys[count++]=((long)cz<<32)|(cx&0xffffffffL);}
        return new HintPage(Arrays.copyOf(keys,count),offset,offset==total);
    }
    public Map<String,Long> stats(){
        return Map.of("nativeCacheBytes",diskBytes,"nativeCacheFiles",(long)fileCount,"nativeCacheDirectoryScans",1L,
                "nativeCacheEvictions",evictions,"nativeCacheMaintenanceBatches",maintenanceBatches,"nativeCacheReads",reads,"nativeCacheReadBytes",readBytes);
    }
    private Path path(String dimension,int x,int z){
        return root.resolve(ColumnCodec.hash(dimension.getBytes(java.nio.charset.StandardCharsets.UTF_8))).resolve(x+"."+z+".ffc");
    }
}
