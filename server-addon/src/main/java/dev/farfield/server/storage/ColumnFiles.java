package dev.farfield.server.storage;

import dev.farfield.server.protocol.*;
import java.io.*;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.util.*;

/** Used by a single worker. A separate file namespace never touches FarField's live RocksDB. */
public final class ColumnFiles {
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
                Path file=iterator.next();if(!file.toString().endsWith(".ffc")||!Files.isRegularFile(file))continue;
                long modified=Files.getLastModifiedTime(file).toMillis();sequence=Math.max(sequence,modified);
                remember(new Entry(file,Files.size(file),modified,++contentSequence));
                if(index.size()>MAX_FILES)evict(oldest.first());
            }
        }
        cleaning=diskBytes>quota;
    }
    public VersionedColumn read(String dimension,int x,int z)throws IOException {
        reads++;
        Path file=path(dimension,x,z);if(!Files.isRegularFile(file)){forget(file);return null;}
        long size=Files.size(file);if(size<90||size>ColumnCodec.MAX_BYTES+128)throw new IOException("Invalid cache file size");
        try(var in=new DataInputStream(Files.newInputStream(file))){
            if(in.readInt()!=0x46464431)throw new IOException("Invalid cache schema");
            long revision=in.readLong();String hash=in.readUTF();int raw=in.readInt(),length=in.readInt();
            if(length<1||length>ColumnCodec.MAX_BYTES||raw<1||raw>ColumnCodec.MAX_BYTES)throw new IOException("Invalid cache sizes");
            byte[] data=in.readNBytes(length);if(data.length!=length||in.read()!=-1)throw new IOException("Truncated/trailing cache");
            var result=new VersionedColumn(revision,new ColumnCodec.Encoded(hash,raw,data));
            // A 3x3 neighborhood read refreshes all dependencies before assembly owns their bytes.
            readBytes+=size;remember(new Entry(file,size,++sequence,++contentSequence));return result;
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
    private void persist(Path file,VersionedColumn column)throws IOException {
        if(Files.getFileStore(root).getUsableSpace()<64L*1024*1024)throw new IOException("Native cache paused: less than 64 MiB disk space remains");
        Files.createDirectories(file.getParent());Path tmp=Files.createTempFile(file.getParent(),"column-",".tmp");
        try{
            try(var out=new DataOutputStream(Files.newOutputStream(tmp))){
                out.writeInt(0x46464431);out.writeLong(column.revision());out.writeUTF(column.data().hash());
                out.writeInt(column.data().rawBytes());out.writeInt(column.data().wireBytes());out.write(column.data().compressed());
            }
            try(var channel=FileChannel.open(tmp,StandardOpenOption.WRITE)){channel.force(true);}
            Files.move(tmp,file,StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING);
        }finally{Files.deleteIfExists(tmp);}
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
        if(radius<1||radius>65||offset<0)throw new IllegalArgumentException("Invalid hint window");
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
