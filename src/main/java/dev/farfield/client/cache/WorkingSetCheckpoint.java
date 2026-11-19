package dev.farfield.client.cache;

import dev.farfield.client.render.RenderTile;
import dev.farfield.lod.hierarchy.LodNodeKey;
import dev.farfield.lod.selection.StreamingWindow;
import java.io.*;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.zip.CRC32C;

/** Bounded, resource-scoped directory of versioned admission hints and cached geometry. Never a complete world index. */
public final class WorkingSetCheckpoint {
    private static final int MAGIC=0x46465753,VERSION=2,MAX_BYTES=6*1024*1024;
    public static final int MAX_NODES=32_768;
    public record Entry(LodNodeKey key,RenderTile.CacheStamp stamp,boolean admitted) {
        public Entry(LodNodeKey key,RenderTile.CacheStamp stamp){this(key,stamp,false);}
    }
    /** Metadata only: retaining a snapshot must never pin a mesh or GPU upload buffer. */
    public record Source(RenderTile.CacheStamp stamp,List<String> materials) {
        public Source { materials=List.copyOf(materials); }
        public static Source of(RenderTile tile){return new Source(tile.cacheStamp(),tile.cacheStamp()==null?List.of():Arrays.asList(tile.mesh().materialKeys()));}
        public long retainedBytes(){long bytes=160L+materials.size()*8L;for(var s:materials)bytes+=64L+s.length()*2L;return bytes;}
    }
    public record Data(StreamingWindow window,List<Entry> entries,Set<String> materials){
        public Data{
            entries=List.copyOf(entries);materials=Set.copyOf(materials);
            if(entries.size()>MAX_NODES||materials.size()>65536)throw new IllegalArgumentException("Checkpoint count exceeds limit");
            var keys=new HashSet<LodNodeKey>();long bytes=64L+entries.size()*128L;
            for(var entry:entries)if(entry.stamp==null||!keys.add(entry.key))throw new IllegalArgumentException("Invalid checkpoint node");
            for(var material:materials){if(material.length()>4096)throw new IllegalArgumentException("Checkpoint material too long");bytes+=64L+material.length()*4L;}
            if(bytes>MAX_BYTES)throw new IllegalArgumentException("Checkpoint metadata exceeds budget");
        }
        public long retainedBytes(){long bytes=128L+entries.size()*128L;for(var material:materials)bytes+=64L+material.length()*4L;return bytes;}
    }
    private WorkingSetCheckpoint(){}
    public static Path path(Path directory){return directory.resolve("working-set-v1.bin");}
    public static Data capture(StreamingWindow window,Map<LodNodeKey,RenderTile> resident,Set<LodNodeKey> recent){
        var metadata=new HashMap<LodNodeKey,Source>();resident.forEach((key,tile)->metadata.put(key,Source.of(tile)));
        return captureMetadata(window,metadata,recent);
    }
    /** Sorting, coverage construction and material discovery belong on a bounded worker. */
    public static Data captureMetadata(StreamingWindow window,Map<LodNodeKey,Source> resident,Set<LodNodeKey> recent){
        return captureMetadata(window,resident,recent,Set.of());
    }
    public static Data captureMetadata(StreamingWindow window,Map<LodNodeKey,Source> resident,Set<LodNodeKey> recent,Set<LodNodeKey> admitted){
        // Restore admitted geometry first, then coarse backups, recent complete groups and other detail.
        var ordered=new ArrayList<LodNodeKey>(resident.keySet());
        ordered.sort(window.priority());
        var keys=new LinkedHashSet<LodNodeKey>();
        // Keep the admitted cut before optional cached backups. A late coarse
        // ancestor may be cached even though its sparse children are the bases
        // actually in use; reopening must not silently replace those bases.
        for(var key:ordered)if(admitted.contains(key))keys.add(key);
        var view=new dev.farfield.lod.selection.HierarchySelector.View(window.x(),window.y(),window.z(),0,window.distanceChunks(),window.maxLevel());
        keys.addAll(dev.farfield.lod.selection.HierarchySelector.coarsestCover(resident.keySet(),view));
        for(var key:recent)if(key.level()<window.maxLevel()){
            var siblings=key.parent().children();if(resident.keySet().containsAll(siblings))keys.addAll(siblings);
        }
        keys.addAll(ordered);
        var entries=new ArrayList<Entry>();var materials=new HashSet<String>();long bytes=128;
        for(var key:keys){
            var tile=resident.get(key);if(tile==null||tile.stamp()==null)continue;
            long cost=128;var extra=new HashSet<String>();
            for(var material:tile.materials())if(!material.isEmpty()&&!materials.contains(material)&&extra.add(material))cost+=64L+material.length()*4L;
            if(entries.size()==MAX_NODES||bytes+cost>MAX_BYTES-128)break;
            entries.add(new Entry(key,tile.stamp(),admitted.contains(key)));materials.addAll(extra);bytes+=cost;
        }
        return new Data(window,entries,materials);
    }
    /** Filters an already-validated checkpoint to a moved window with compatible vertical bounds. */
    public static Data filterWindow(Data data,StreamingWindow target){
        if(data==null||target==null)return null;
        if(data.window().minY()!=target.minY()||data.window().height()!=target.height()||data.window().maxLevel()!=target.maxLevel())
            return null;
        if(data.window().equals(target))return data;
        var filtered=new ArrayList<Entry>(data.entries().size());
        for(var entry:data.entries())if(target.includes(entry.key()))filtered.add(entry);
        return new Data(target,filtered,data.materials());
    }
    @FunctionalInterface public interface ValidAdmission {boolean test(Entry entry)throws IOException;}
    /** Owner-thread validation; this is an admission hint, never a GPU readiness or air proof. */
    public static Set<LodNodeKey> validatedAdmission(Data data,ValidAdmission valid)throws IOException{
        var result=new HashSet<LodNodeKey>();
        for(var entry:data.entries())if(entry.admitted()&&valid.test(entry))result.add(entry.key());
        return Set.copyOf(result);
    }
    public static void write(Path directory,Data data)throws IOException{
        var bytes=new ByteArrayOutputStream();
        try(var out=new DataOutputStream(bytes)){
            out.writeInt(MAGIC);out.writeInt(VERSION);var w=data.window;
            for(int value:new int[]{w.centerChunkX(),w.centerSectionY(),w.centerChunkZ(),w.nearChunks(),w.distanceChunks(),w.minY(),w.height(),w.maxLevel()})out.writeInt(value);
            out.writeInt(data.entries.size());out.writeInt(data.materials.size());
            for(var entry:data.entries){var key=entry.key;out.writeInt(key.level());out.writeInt(key.x());out.writeInt(key.y());out.writeInt(key.z());out.writeLong(entry.stamp.source());out.writeLong(entry.stamp.derived());out.writeBoolean(entry.admitted());}
            for(var material:new TreeSet<>(data.materials)){byte[] encoded=material.getBytes(StandardCharsets.UTF_8);out.writeInt(encoded.length);out.write(encoded);}
        }
        byte[] payload=bytes.toByteArray();if(payload.length>MAX_BYTES-4)throw new IOException("Checkpoint exceeds byte limit");
        var crc=new CRC32C();crc.update(payload);
        Files.createDirectories(directory);Path target=path(directory),temporary=Files.createTempFile(directory,".working-set-",".tmp");
        try{
            try(var out=new DataOutputStream(Files.newOutputStream(temporary))){out.write(payload);out.writeInt((int)crc.getValue());}
            try(var channel=FileChannel.open(temporary,StandardOpenOption.WRITE)){channel.force(true);}
            Files.move(temporary,target,StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING);
        }finally{Files.deleteIfExists(temporary);}
    }
    public static Data read(Path directory,StreamingWindow requested)throws IOException{
        Path file=path(directory);if(!Files.isRegularFile(file))return null;
        long size=Files.size(file);if(size<52||size>MAX_BYTES)throw new IOException("Invalid checkpoint size");
        byte[] bytes=Files.readAllBytes(file);var crc=new CRC32C();crc.update(bytes,0,bytes.length-4);
        if((int)crc.getValue()!=ByteBuffer.wrap(bytes,bytes.length-4,4).getInt())throw new IOException("Checkpoint checksum mismatch");
        try(var in=new DataInputStream(new ByteArrayInputStream(bytes,0,bytes.length-4))){
            if(in.readInt()!=MAGIC)throw new IOException("Unsupported checkpoint schema");
            int version=in.readInt();if(version<1||version>VERSION)throw new IOException("Unsupported checkpoint schema");
            var w=new StreamingWindow(in.readInt(),in.readInt(),in.readInt(),in.readInt(),in.readInt(),in.readInt(),in.readInt(),in.readInt());
            if(w.minY()!=requested.minY()||w.height()!=requested.height()||w.maxLevel()!=requested.maxLevel())return null;
            int count=in.readInt(),materialCount=in.readInt();
            if(count<0||count>MAX_NODES||materialCount<0||materialCount>65536||count*(version==1?32L:33L)>in.available())throw new IOException("Invalid checkpoint counts");
            var entries=new ArrayList<Entry>();
            for(int i=0;i<count;i++){
                var key=new LodNodeKey(in.readInt(),in.readInt(),in.readInt(),in.readInt());var stamp=new RenderTile.CacheStamp(in.readLong(),in.readLong());
                int flag=version==1?0:in.readUnsignedByte();if(flag>1)throw new IOException("Invalid checkpoint admission flag");
                var entry=new Entry(key,stamp,flag!=0);
                if(requested.includes(entry.key))entries.add(entry);
            }
            var materials=new HashSet<String>();
            for(int i=0;i<materialCount;i++){
                int length=in.readInt();if(length<0||length>16384||length>in.available())throw new IOException("Invalid checkpoint string");
                byte[] encoded=in.readNBytes(length);String material=new String(encoded,StandardCharsets.UTF_8);
                if(!Arrays.equals(encoded,material.getBytes(StandardCharsets.UTF_8))||!materials.add(material))throw new IOException("Invalid checkpoint material");
            }
            if(in.available()!=0)throw new IOException("Trailing checkpoint data");
            // The current view reorders demand; saved order is only a startup hint.
            entries.sort(Comparator.comparing(Entry::key,requested.priority()));
            return new Data(requested,entries,materials);
        }catch(IllegalArgumentException invalid){throw new IOException("Invalid checkpoint",invalid);}
    }
}
