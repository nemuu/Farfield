package dev.farfield.client.cache;

import com.github.luben.zstd.Zstd;
import dev.farfield.client.render.*;
import dev.farfield.lod.QuadMesh;
import dev.farfield.lod.hierarchy.LodNodeKey;
import dev.farfield.lod.selection.SnapshotBudget;
import dev.farfield.lod.selection.SnapshotLease;
import dev.farfield.lod.storage.WorldDatabase;
import java.io.*;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.zip.CRC32C;

/** Disposable, resource-scoped node/part cache. All database calls belong to the serial I/O owner. */
public final class GeometryPageStore {
    // VERSION 7: meshes no longer keep fluid walls on tile sides and floors (farfield.fluidSeams default on).
    // VERSION 8: level 1-2 meshes leave out coarse surface patches; farfield.coarsePatches keeps them and the v7 cache.
    private static final int MAGIC=0x46464750,VERSION=dev.farfield.lod.TileMesher.COARSE_PATCHES?7:8,ABI=7,HEADER=40,MAX_BYTES=32*1024*1024;
    private static final long LIMIT=Math.clamp(Long.getLong("farfield.geometryCacheMiB",512),0L,4096L)*1024*1024;
    private final WorldDatabase db;
    private final long byteLimit;
    private final byte[] prefix,totalKey;
    private long hits,misses,stale,corrupt,writes,skipped,evictions,bytesRead;
    private final Set<LodNodeKey> recent=new LinkedHashSet<>();
    private Set<LodNodeKey> workingSet=Set.of();
    private final LinkedHashMap<LodNodeKey,Integer> protectedNodes=new LinkedHashMap<>();
    private final Map<LodNodeKey,byte[]> prefetchedDerived=new HashMap<>();
    private long protectedBytes;
    private byte[] evictionAfter;
    public record Encoded(byte[] bytes,int rawBytes,int sourceBytes) {}
    public enum SaveResult { SAVED, RETRY, SKIPPED }
    public record Loaded(RenderTile tile,SnapshotLease lease) implements AutoCloseable {public void close(){lease.close();}}
    /** Immutable, budgeted input. Decoding it never accesses the database or owner state. */
    public static final class Read implements AutoCloseable {
        private final LodNodeKey node;
        private final byte[] compressed;
        private final int rawBytes,sourceBytes,crc;
        private final long source,derived,generation,version,submitted;
        private final SnapshotLease lease;
        private Read(LodNodeKey node,byte[] compressed,int rawBytes,int sourceBytes,int crc,long source,long derived,
                     long generation,long version,long submitted,SnapshotLease lease){
            this.node=node;this.compressed=compressed;this.rawBytes=rawBytes;this.sourceBytes=sourceBytes;this.crc=crc;
            this.source=source;this.derived=derived;this.generation=generation;this.version=version;this.submitted=submitted;this.lease=lease;
        }
        public Loaded decode()throws IOException{
            long started=dev.farfield.diagnostics.PerformanceMetrics.start();
            try{
                byte[] bytes=Zstd.decompress(compressed,rawBytes);
                if(checksum(bytes)!=crc)throw new IOException("Geometry checksum mismatch");
                return new Loaded(GeometryPageStore.decode(node,bytes,sourceBytes,generation,version,submitted).withCacheStamp(source,derived),lease);
            }catch(IllegalArgumentException error){throw new IOException("Invalid geometry cache payload",error);}
            finally{dev.farfield.diagnostics.PerformanceMetrics.end(dev.farfield.diagnostics.PerformanceMetrics.Stage.GEOMETRY_CACHE_DECODE,started);}
        }
        public void close(){lease.close();}
    }
    @FunctionalInterface public interface VersionLookup {long get()throws IOException;}
    public GeometryPageStore(WorldDatabase db,String resource){
        this(db,resource,LIMIT);
    }
    GeometryPageStore(WorldDatabase db,String resource,long byteLimit){
        if(byteLimit<0||byteLimit>4096L*1024*1024)throw new IllegalArgumentException("Invalid geometry byte limit");
        this.byteLimit=byteLimit;
        this.db=Objects.requireNonNull(db);byte[] name=resource.getBytes(StandardCharsets.UTF_8);
        if(name.length<1||name.length>4096)throw new IllegalArgumentException("Invalid geometry resource");
        prefix=ByteBuffer.allocate(12+name.length).putInt(MAGIC).putInt(VERSION).putInt(name.length).put(name).array();
        totalKey=ByteBuffer.allocate(prefix.length+1).put((byte)'g').put(prefix).array();
    }
    public static boolean enabled(){return LIMIT>0&&PackedGeometry.backgroundEnabled()&&!Boolean.getBoolean("farfield.disableGeometryCache");}
    /** The I/O owner receives a bounded snapshot of actual recent draws, without reading pages. */
    public void workingSet(Set<LodNodeKey> nodes){
        if(Boolean.getBoolean("farfield.disableGeometryWorkingSet"))return;
        var bounded=new HashSet<LodNodeKey>();for(var key:nodes){bounded.add(key);if(bounded.size()==8192)break;}
        workingSet=Set.copyOf(bounded);
        for(var it=protectedNodes.entrySet().iterator();it.hasNext();){var entry=it.next();if(!workingSet.contains(entry.getKey())){protectedBytes-=entry.getValue();it.remove();}}
    }
    private void trimProtection(long limit){
        for(var it=protectedNodes.entrySet().iterator();protectedBytes>limit&&it.hasNext();){protectedBytes-=it.next().getValue();it.remove();}
    }
    private boolean protect(LodNodeKey key,int size,long limit){
        Integer previous=protectedNodes.get(key);
        if(previous!=null){protectedBytes-=previous;protectedNodes.remove(key);}
        if(workingSet.contains(key)&&size>0&&protectedNodes.size()<8192&&size<=limit-protectedBytes){
            protectedNodes.put(key,size);protectedBytes+=size;return true;
        }
        return false;
    }
    private byte[] key(LodNodeKey node){return ByteBuffer.allocate(prefix.length+13).put(prefix).put(WorldDatabase.nodeKey(node)).array();}
    private byte[] manifestKey(LodNodeKey node){return ByteBuffer.allocate(prefix.length+14).put((byte)'g').put(key(node)).array();}
    /** Warms both manifest META records and compressed DERIVED payloads with batched MultiGet reads. */
    public void prefetch(Collection<LodNodeKey> nodes)throws IOException{
        if(!enabled()||!WorldDatabase.METADATA_PREFETCH||nodes.isEmpty())return;
        var keys=new ArrayList<byte[]>(nodes.size());for(var node:nodes)keys.add(manifestKey(node));
        db.prefetchMetadata(keys);
        if(prefetchedDerived.size()>2048)prefetchedDerived.clear();
        var derivedNodes=new ArrayList<LodNodeKey>(nodes.size());
        var derivedKeys=new ArrayList<byte[]>(nodes.size());
        for(var node:nodes){
            if(prefetchedDerived.containsKey(node))continue;
            byte[] metadata=db.get(WorldDatabase.Family.META,manifestKey(node));
            if(metadata==null||metadata.length!=HEADER)continue;
            var header=ByteBuffer.wrap(metadata);
            int magic=header.getInt(0),abi=header.getInt(4);
            int rawBytes=header.getInt(24),encodedBytes=header.getInt(28),sourceBytes=header.getInt(36);
            if(magic!=MAGIC||!supportedAbi(abi)||rawBytes<1||rawBytes>MAX_BYTES||encodedBytes<1||encodedBytes>MAX_BYTES||sourceBytes<0||sourceBytes>MAX_BYTES)continue;
            derivedNodes.add(node);derivedKeys.add(key(node));
        }
        if(derivedKeys.isEmpty())return;
        var payloads=db.multiGet(WorldDatabase.Family.DERIVED,derivedKeys);
        for(int i=0;i<derivedNodes.size();i++){
            byte[] payload=payloads.get(i);
            if(payload!=null)prefetchedDerived.put(derivedNodes.get(i),payload);
        }
    }
    public boolean contains(LodNodeKey node,RenderTile.CacheStamp stamp)throws IOException{
        byte[] metadata=db.get(WorldDatabase.Family.META,manifestKey(node));if(metadata==null||metadata.length!=HEADER)return false;
        var header=ByteBuffer.wrap(metadata);
        return header.getInt()==MAGIC&&supportedAbi(header.getInt())&&header.getLong()==stamp.source()&&header.getLong()==stamp.derived()
                &&header.getInt()>0&&size(metadata)>0;
    }
    public Loaded load(LodNodeKey node,long stamp,long revision,long generation,long version,long submitted,SnapshotBudget budget)throws IOException {
        return load(node,()->stamp,()->revision,generation,version,submitted,budget);
    }
    /** A cold miss needs only the manifest lookup, without reading or creating derived version metadata. */
    public Loaded load(LodNodeKey node,VersionLookup stamp,VersionLookup revision,long generation,long version,long submitted,SnapshotBudget budget)throws IOException {
        var read=read(node,stamp,revision,generation,version,submitted,budget);if(read==null)return null;
        try{var loaded=read.decode();decoded(read,true);return loaded;}
        catch(IOException|RuntimeException error){decoded(read,false);read.close();return null;}
    }
    /** Serial owner reads bytes and provenance only; ownership transfers to the caller. */
    public Read read(LodNodeKey node,VersionLookup stamp,VersionLookup revision,long generation,long version,long submitted,SnapshotBudget budget)throws IOException {
        byte[] prefetched=prefetchedDerived.remove(node);
        if(!enabled())return null;byte[] metadata=db.get(WorldDatabase.Family.META,manifestKey(node));
        if(metadata==null){misses++;return null;}
        if(metadata.length!=HEADER){corrupt++;return null;}
        var header=ByteBuffer.wrap(metadata);
        int magic=header.getInt(),abi=header.getInt();long source=header.getLong(),derived=header.getLong();
        int rawBytes=header.getInt(),encodedBytes=header.getInt(),crc=header.getInt(),sourceBytes=header.getInt();
        if(magic!=MAGIC||!supportedAbi(abi)||rawBytes<1||rawBytes>MAX_BYTES||encodedBytes<1||encodedBytes>MAX_BYTES||sourceBytes<0||sourceBytes>MAX_BYTES){corrupt++;return null;}
        if(source!=stamp.get()||derived!=revision.get()){stale++;return null;}
        var lease=SnapshotLease.tryAcquire(budget,rawBytes*3L+sourceBytes*2L+encodedBytes+65536);if(lease==null){skipped++;return null;}
        boolean success=false;
        try{
            byte[] compressed=prefetched!=null?prefetched:db.get(WorldDatabase.Family.DERIVED,key(node));
            if(compressed==null||compressed.length!=encodedBytes){corrupt++;return null;}
            success=true;return new Read(node,compressed,rawBytes,sourceBytes,crc,source,derived,generation,version,submitted,lease);
        }finally{if(!success)lease.close();}
    }
    /** Only the serial owner records completion; workers hold no mutable store state. */
    public void decoded(Read read,boolean valid){
        if(!valid){corrupt++;return;}
        recent.remove(read.node);recent.add(read.node);if(recent.size()>4096)recent.remove(recent.iterator().next());
        hits++;bytesRead+=read.compressed.length;
    }
    /** Called on the CPU worker while its input/output reservation is still owned. */
    public static Encoded encode(RenderTile tile)throws IOException{
        var mesh=tile.mesh();var packed=tile.artifact()==null?PackedGeometry.pack(mesh):tile.artifact().geometry();
        long estimate=160L+(mesh.hasCompactRecords()?mesh.residentSourceBytes():mesh.quadCount()*52L)+packed.bytes()+packed.parts().size()*40L;
        if(estimate>MAX_BYTES)throw new IOException("Geometry node exceeds disposable cache record budget");
        int cornerCount=mesh.hasCornerAttributes()?mesh.quadCount()*QuadMesh.CORNER_WORDS:0;
        int sourceBytes=mesh.hasCompactRecords()?Math.toIntExact(mesh.residentSourceBytes()+32):mesh.byteSize();
        if(sourceBytes>MAX_BYTES)throw new IOException("Source mesh exceeds cache record budget");
        int sourceKind=mesh.hasCompactRecords()?1:0;
        byte[] compressedSource=sourceKind==1?mesh.compactRecordEncoding():mesh.compactEncoding();
        if(compressedSource==null){
            var source=ByteBuffer.allocate(sourceBytes);for(int word:mesh.words())source.putInt(word);for(int corner:mesh.cornerAttributes())source.putInt(corner);
            compressedSource=Zstd.compress(source.array(),1);
        }
        var cached=ENCODE_SCRATCH.get();var bytes=cached.inUse?new EncodeBuffer():cached;
        bytes.inUse=true;bytes.reset();
        try{
        try(var out=new DataOutputStream(bytes)){
            out.writeInt(tile.minY());out.writeFloat(tile.lodError());out.writeInt(mesh.quadCount());String[] materials=mesh.materialKeys();out.writeInt(materials.length);
            for(String material:materials){byte[] name=material.getBytes(StandardCharsets.UTF_8);if(name.length>4096||bytes.size()>MAX_BYTES-name.length-4)throw new IOException("Geometry material too long");out.writeInt(name.length);out.write(name);}
            out.writeInt(sourceKind);out.writeInt(cornerCount);out.writeInt(compressedSource.length);out.write(compressedSource);
            var b=mesh.bounds();out.writeFloat(b.minX());out.writeFloat(b.minY());out.writeFloat(b.minZ());out.writeFloat(b.maxX());out.writeFloat(b.maxY());out.writeFloat(b.maxZ());out.writeLong(mesh.contentHash());
            out.writeInt(packed.texturedQuads());out.writeInt(packed.detailQuads());out.writeInt(packed.cutoutQuads());out.writeInt(packed.translucentQuads());
            out.writeInt(packed.usedMaterials().size());for(var material:packed.usedMaterials()){out.writeInt(material.token());out.writeInt(material.layer());}
            out.writeInt(packed.parts().size());for(var part:packed.parts()){
                out.writeInt(part.quadCount());out.writeInt(part.format());out.writeInt(part.layerMask());out.writeFloat(part.centerX());out.writeFloat(part.centerY());out.writeFloat(part.centerZ());
                if(bytes.size()>MAX_BYTES-part.bytes()-4)throw new IOException("Geometry parts exceed cache limit");out.writeInt(part.bytes());bytes.append(part);
            }
        }
        if(bytes.size()>MAX_BYTES)throw new IOException("Geometry payload exceeds cache limit");
        byte[] output=new byte[Math.toIntExact(Zstd.compressBound(bytes.size()))+4];
        long written=Zstd.compressByteArray(output,4,output.length-4,bytes.buffer(),0,bytes.size(),1);
        if(Zstd.isError(written))throw new IOException(Zstd.getErrorName(written));
        var crc=new java.util.zip.CRC32C();crc.update(bytes.buffer(),0,bytes.size());ByteBuffer.wrap(output).putInt((int)crc.getValue());
        return new Encoded(Arrays.copyOf(output,Math.toIntExact(written)+4),bytes.size(),sourceBytes);
        }finally{bytes.inUse=false;if(bytes==cached&&bytes.capacity()>65536)ENCODE_SCRATCH.remove();}
    }
    private static final ThreadLocal<EncodeBuffer> ENCODE_SCRATCH=ThreadLocal.withInitial(EncodeBuffer::new);
    private static final class EncodeBuffer extends ByteArrayOutputStream {
        boolean inUse;
        EncodeBuffer(){super(8192);}
        byte[] buffer(){return buf;}int capacity(){return buf.length;}
        void append(PackedGeometry.Part part){
            int needed=count+part.bytes();if(needed>buf.length)buf=Arrays.copyOf(buf,Math.min(MAX_BYTES,Math.max(needed,buf.length*2)));
            part.serializeTo(ByteBuffer.wrap(buf,count,part.bytes()));count=needed;
        }
    }
    public boolean save(LodNodeKey node,long stamp,long revision,Encoded encoded)throws IOException{
        return saveStep(node,stamp,revision,encoded)==SaveResult.SAVED;
    }
    /** One bounded maintenance step. RETRY retains no payload; the caller owns any continuation. */
    public SaveResult saveStep(LodNodeKey node,long stamp,long revision,Encoded encoded)throws IOException{
        long started=dev.farfield.diagnostics.PerformanceMetrics.start();
        try{return saveStepMeasured(node,stamp,revision,encoded);}
        finally{dev.farfield.diagnostics.PerformanceMetrics.end(dev.farfield.diagnostics.PerformanceMetrics.Stage.GEOMETRY_CACHE_WRITE,started);}
    }
    private SaveResult saveStepMeasured(LodNodeKey node,long stamp,long revision,Encoded encoded)throws IOException{
        if(!enabled()||encoded.bytes.length-4L>byteLimit){skipped++;return SaveResult.SKIPPED;}
        long total=WorldDatabase.decodeCounter(db.get(WorldDatabase.Family.META,totalKey),"geometry bytes");
        byte[] previous=db.get(WorldDatabase.Family.META,manifestKey(node));int oldSize=size(previous),size=encoded.bytes.length-4;
        long protectionLimit=Math.min(byteLimit/2,byteLimit-size);trimProtection(protectionLimit);
        var removals=new ArrayList<LodNodeKey>();
        if(total-oldSize+size>byteLimit){
            boolean fromBeginning=evictionAfter==null;
            // Manifests and payloads are committed/deleted in the same batch.
            // Scanning their tiny metadata records avoids pulling compressed
            // geometry blocks through RocksDB just to choose eviction keys.
            // The counter shares this prefix; start exclusively after it.
            var candidates=db.scanKeys(WorldDatabase.Family.META,totalKey,evictionAfter==null?totalKey:evictionAfter,64);
            evictionAfter=candidates.complete()?null:candidates.nextAfter();
            if(fromBeginning&&candidates.complete()&&candidates.keys().stream().allMatch(candidate->Arrays.equals(candidate,manifestKey(node)))){
                // A corrupt byte counter must not pin optional writeback forever.
                // There is no reclaimable payload even though the counter says otherwise.
                corrupt++;skipped++;return SaveResult.SKIPPED;
            }
            for(byte[] key:candidates.keys()){
                var victim=WorldDatabase.nodeFromKey(Arrays.copyOfRange(key,totalKey.length,key.length));
                if(victim.equals(node))continue;
                int victimSize=size(db.get(WorldDatabase.Family.META,manifestKey(victim)));
                if(protect(victim,victimSize,protectionLimit))continue;
                // One bounded second chance, not a permanent pin when the cache has fewer than 4096 records.
                if(recent.remove(victim))continue;
                total-=victimSize;removals.add(victim);
                if(total-oldSize+size<=byteLimit)break;
            }
        }
        if(total-oldSize+size>byteLimit){
            // Reclaim independently of admission. Discarding this batch would make
            // a large record requiring more than 64 victims impossible to cache.
            if(!removals.isEmpty())try(var batch=db.newBatch()){
                for(var victim:removals){prefetchedDerived.remove(victim);batch.delete(WorldDatabase.Family.DERIVED,key(victim));batch.delete(WorldDatabase.Family.META,manifestKey(victim));}
                batch.put(WorldDatabase.Family.META,totalKey,ByteBuffer.allocate(8).putLong(Math.max(0,total)).array());batch.commit(false);
                evictions+=removals.size();
            }
            skipped++;return SaveResult.RETRY;
        }
        byte[] payload=Arrays.copyOfRange(encoded.bytes,4,encoded.bytes.length);
        byte[] metadata=ByteBuffer.allocate(HEADER).putInt(MAGIC).putInt(ABI).putLong(stamp).putLong(revision)
                .putInt(encoded.rawBytes).putInt(size).putInt(ByteBuffer.wrap(encoded.bytes).getInt()).putInt(encoded.sourceBytes).array();
        prefetchedDerived.remove(node);
        try(var batch=db.newBatch()){
            for(var victim:removals){prefetchedDerived.remove(victim);batch.delete(WorldDatabase.Family.DERIVED,key(victim));batch.delete(WorldDatabase.Family.META,manifestKey(victim));}
            batch.put(WorldDatabase.Family.DERIVED,key(node),payload);batch.put(WorldDatabase.Family.META,manifestKey(node),metadata);
            batch.put(WorldDatabase.Family.META,totalKey,ByteBuffer.allocate(8).putLong(Math.max(0,total-oldSize+size)).array());batch.commit(false);
        }
        protect(node,size,byteLimit/2);writes++;evictions+=removals.size();return SaveResult.SAVED;
    }
    private static int size(byte[] metadata){
        if(metadata==null||metadata.length!=HEADER)return 0;var header=ByteBuffer.wrap(metadata);int bytes=header.getInt(28);
        return header.getInt(0)==MAGIC&&supportedAbi(header.getInt(4))&&bytes>0&&bytes<=MAX_BYTES?bytes:0;
    }
    private static boolean supportedAbi(int abi){return abi==ABI;}
    private static RenderTile decode(LodNodeKey key,byte[] bytes,int sourceBytes,long generation,long version,long submitted)throws IOException{
        var in=ByteBuffer.wrap(bytes);try{
            int minY=in.getInt();float error=in.getFloat();int quads=count(in,QuadMesh.MAX_QUADS),materialCount=count(in,65536);if(materialCount==0)throw new IOException("Empty geometry palette");
            String[] materials=new String[materialCount];for(int i=0;i<materialCount;i++){int length=count(in,4096);byte[] name=new byte[length];in.get(name);
                materials[i]=StandardCharsets.UTF_8.newDecoder().onMalformedInput(java.nio.charset.CodingErrorAction.REPORT).decode(ByteBuffer.wrap(name)).toString();}
            int sourceKind=count(in,1),cornerCount=count(in,quads*5);
            if(cornerCount!=0&&cornerCount!=quads*5||sourceKind==0&&sourceBytes!=quads*32L+cornerCount*4L)throw new IOException("Invalid source payload");
            int sourceLength=count(in,MAX_BYTES);if(sourceLength>in.remaining())throw new IOException("Truncated source payload");
            byte[] compressedSource=new byte[sourceLength];in.get(compressedSource);
            var bounds=new QuadMesh.Bounds(in.getFloat(),in.getFloat(),in.getFloat(),in.getFloat(),in.getFloat(),in.getFloat());long hash=in.getLong();
            QuadMesh mesh;
            if(sourceKind==1){
                if(sourceBytes!=compressedSource.length)throw new IOException("Invalid compact source size");
                mesh=QuadMesh.fromCompactRecordEncoding(compressedSource,materials);
                if(mesh.quadCount()!=quads||mesh.hasCornerAttributes()!=(cornerCount!=0)||!mesh.bounds().equals(bounds)||mesh.contentHash()!=hash)
                    throw new IOException("Compact source identity mismatch");
            }else mesh=QuadMesh.fromVerifiedCompactSnapshot(quads,materials,cornerCount,bounds,hash,compressedSource);
            int textured=count(in,quads),detail=count(in,quads),cutout=count(in,quads),translucent=count(in,quads);
            int usedCount=count(in,Math.min(quads,65536*6));var used=new ArrayList<PackedGeometry.Material>(usedCount);for(int i=0;i<usedCount;i++)used.add(new PackedGeometry.Material(in.getInt(),in.getInt()));
            int parts=count(in,65536);if(parts*28L>in.remaining())throw new IOException("Invalid part count");var packedParts=new ArrayList<PackedGeometry.Part>(parts);
            for(int i=0;i<parts;i++){int n=count(in,quads),format=in.getInt(),layers=in.getInt();float x=in.getFloat(),y=in.getFloat(),z=in.getFloat();int length=count(in,MAX_BYTES);
                if(length>in.remaining())throw new IOException("Truncated part");byte[] data=new byte[length];in.get(data);
                packedParts.add(new PackedGeometry.Part(n,length,(format&3)==1||(format&3)==2,(format&3)==3||(format&12)!=0,layers,x,y,z,data,format));}
            if(in.hasRemaining())throw new IOException("Trailing geometry bytes");
            var packed=new PackedGeometry(packedParts,used,quads,textured,detail,cutout,translucent).forActiveCodec(mesh).prepareWithResidentCopy();
            return new RenderTile(key,minY,mesh,new BuildArtifact(mesh,packed,generation,version,submitted),error);
        }catch(java.nio.BufferUnderflowException|IndexOutOfBoundsException error){throw new IOException("Truncated geometry record",error);}
    }
    private static int count(ByteBuffer in,int max)throws IOException{int value=in.getInt();if(value<0||value>max)throw new IOException("Invalid geometry count");return value;}
    private static int checksum(byte[] bytes){var crc=new CRC32C();crc.update(bytes,0,bytes.length);return (int)crc.getValue();}
    public Map<String,Long> stats(){return Map.ofEntries(Map.entry("geometryCacheHits",hits),Map.entry("geometryCacheMisses",misses),Map.entry("geometryCacheStale",stale),Map.entry("geometryCacheCorrupt",corrupt),
            Map.entry("geometryCacheWrites",writes),Map.entry("geometryCacheDeferred",skipped),Map.entry("geometryCacheEvictions",evictions),Map.entry("geometryCacheReadBytes",bytesRead),
            Map.entry("geometryCacheByteLimit",byteLimit),Map.entry("geometryCacheProtectedBytes",protectedBytes),Map.entry("geometryCacheProtectedNodes",(long)protectedNodes.size()));}
}
