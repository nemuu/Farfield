package dev.farfield.lod.facts;

import com.github.luben.zstd.Zstd;
import dev.farfield.lod.hierarchy.LodNodeKey;
import dev.farfield.lod.hierarchy.HierarchyStorage;
import dev.farfield.lod.selection.StreamingWindow;
import dev.farfield.lod.storage.WorldDatabase;
import dev.farfield.lod.storage.WorldDatabase.Family;
import java.io.*;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.*;
import java.util.zip.CRC32C;

/** Durable resource-independent source data. This owner also closes the shared generation database. */
public final class WorldFactsStorage implements AutoCloseable {
    public static final String NAMESPACE=WorldDatabase.NAMESPACE;
    public static final int MAX_PAYLOAD_BYTES=8*1024*1024,MAX_BATCH_SECTIONS=256;
    private static final long MAX_BATCH_BYTES=32L*1024*1024;
    private static final int MAGIC=0x46464642,VERSION=1,HEADER_BYTES=28;
    private static final byte[] DIMENSION=ascii("facts.dimension"),EPOCH=ascii("facts.epoch"),NEXT_MAPPING=ascii("mappings.next");
    private final WorldDatabase database;
    private final int minY,height;
    private long epoch,savedSections,skippedUnchanged,committedBatches,encodedBytes;
    private boolean closed;
    private final Set<WindowScan> scans=Collections.newSetFromMap(new IdentityHashMap<>());
    private final LinkedHashSet<LodNodeKey> rejectedKeys=new LinkedHashSet<>();
    private record SourceMeta(long revision,String hash) {}

    public WorldFactsStorage(Path generationRoot,int minY,int height)throws IOException {
        WorldSectionFacts.validateDimension(minY,height);this.minY=minY;this.height=height;
        database=new WorldDatabase(generationRoot);
        try{
            byte[] dimension=database.get(Family.META,DIMENSION);
            byte[] expected=ByteBuffer.allocate(8).putInt(minY).putInt(height).array();
            if(dimension==null){try(var batch=database.newBatch()){batch.put(Family.META,DIMENSION,expected).commit(true);}}
            else if(!Arrays.equals(dimension,expected))throw new IOException("World facts dimension mismatch");
            epoch=WorldDatabase.decodeCounter(database.get(Family.META,EPOCH),"facts epoch");
        }catch(IOException|RuntimeException error){try{database.close();}catch(IOException cleanup){error.addSuppressed(cleanup);}throw error;}
    }
    public Path directory(){return database.directory();}
    public WorldDatabase database(){ensureOpen();return database;}
    /** Diagnostic global commit sequence only. Derived validity uses per-node stamps, never this value. */
    public String revision(){ensureOpen();return Long.toString(epoch);}
    public long revisionOf(LodNodeKey key)throws IOException{
        ensureOpen();validateKey(key);try{var meta=metadata(key);return meta==null?0:meta.revision;}
        catch(IOException failure){reject(key);throw failure;}
    }
    public boolean contains(LodNodeKey key)throws IOException{return revisionOf(key)!=0;}
    /** I/O-owner preflight. Current resource-derived validity must be checked separately. */
    public boolean matches(WorldSectionFacts facts)throws IOException{
        ensureOpen();validateKey(facts.key());
        if(facts.dimensionMinY()!=minY||facts.dimensionHeight()!=height||rejectedKeys.contains(facts.key()))return false;
        try{var previous=metadata(facts.key());return previous!=null&&previous.hash.equals(facts.contentHash());}
        catch(IOException failure){reject(facts.key());throw failure;}
    }
    public Optional<WorldSectionFacts> load(LodNodeKey key)throws IOException {
        ensureOpen();validateKey(key);try{return readFacts(key);}catch(IOException failure){reject(key);throw failure;}
    }
    private Optional<WorldSectionFacts> readFacts(LodNodeKey key)throws IOException {
        SourceMeta meta=metadata(key);byte[] file=database.get(Family.FACTS,sectionKey(key));
        if(file==null&&meta==null)return Optional.empty();
        if(file==null||meta==null)throw new IOException("Incomplete facts record: "+key);
        if(file.length<HEADER_BYTES||file.length>HEADER_BYTES+(long)MAX_PAYLOAD_BYTES)throw new IOException("Invalid facts payload size");
        var header=ByteBuffer.wrap(file);int magic=header.getInt(),version=header.getInt(),rawLength=header.getInt(),compressedLength=header.getInt(),crc=header.getInt();long revision=header.getLong();
        if(magic!=MAGIC||version!=VERSION||revision!=meta.revision)throw new IOException("Unsupported/inconsistent facts record");
        if(rawLength<1||rawLength>MAX_PAYLOAD_BYTES||compressedLength<1||compressedLength>MAX_PAYLOAD_BYTES
                ||HEADER_BYTES+(long)compressedLength!=file.length)throw new IOException("Invalid facts payload bounds");
        byte[] body;
        try{body=Zstd.decompress(Arrays.copyOfRange(file,HEADER_BYTES,file.length),rawLength);}
        catch(RuntimeException|LinkageError failure){throw new IOException("Invalid Zstd facts payload",failure);}
        if(body.length!=rawLength||checksum(body)!=crc)throw new IOException("Facts checksum/size mismatch");
        try(var input=new DataInputStream(new ByteArrayInputStream(body))){
            var facts=WorldSectionFacts.readMapped(input,this::mapping);
            if(input.read()!=-1)throw new IOException("Trailing facts data");
            if(!key.equals(facts.key())||facts.dimensionMinY()!=minY||facts.dimensionHeight()!=height||!facts.contentHash().equals(meta.hash))
                throw new IOException("Facts identity/content mismatch");
            return Optional.of(facts);
        }catch(IllegalArgumentException invalid){throw new IOException("Invalid facts data",invalid);}
    }
    /** All changed facts, newly allocated IDs, revisions and ancestor invalidations commit together. */
    public Set<LodNodeKey> saveBatch(Collection<WorldSectionFacts> facts)throws IOException {
        ensureOpen();Objects.requireNonNull(facts);if(facts.size()>MAX_BATCH_SECTIONS)throw new IllegalArgumentException("Facts batch exceeds section limit");
        var requested=new LinkedHashMap<LodNodeKey,WorldSectionFacts>();
        for(var fact:facts){validateKey(fact.key());if(fact.dimensionMinY()!=minY||fact.dimensionHeight()!=height)throw new IllegalArgumentException("Facts dimension mismatch");
            if(requested.putIfAbsent(fact.key(),fact)!=null)throw new IllegalArgumentException("Duplicate facts section in batch");}
        var changed=new LinkedHashMap<LodNodeKey,WorldSectionFacts>();long skipped=0;
        for(var fact:requested.values()){
            var previous=rejectedKeys.contains(fact.key())?null:metadata(fact.key());
            if(previous!=null&&previous.hash.equals(fact.contentHash()))skipped++;else changed.put(fact.key(),fact);
        }
        if(changed.isEmpty()){skippedUnchanged+=skipped;return Set.of();}
        if(epoch==Long.MAX_VALUE)throw new IOException("Facts revision exhausted");long nextEpoch=epoch+1,totalBytes=0;
        try(var batch=database.newBatch()){
            var mappings=new MappingBatch(batch);var stamps=new LinkedHashSet<LodNodeKey>();
            for(var fact:changed.values()){
                mappings.reservedFactsBytes=totalBytes;
                var bytes=new ByteArrayOutputStream(64*1024);
                try(var output=new DataOutputStream(bytes)){fact.writeMapped(output,mappings::id);}byte[] body=bytes.toByteArray();
                if(body.length>MAX_PAYLOAD_BYTES)throw new IOException("Facts payload exceeds byte limit");
                byte[] compressed;
                try{compressed=Zstd.compress(body,1);}catch(RuntimeException|LinkageError failure){throw new IOException("Cannot compress facts",failure);}
                if(compressed.length<1||compressed.length>MAX_PAYLOAD_BYTES)throw new IOException("Compressed facts exceed byte limit");
                byte[] record=ByteBuffer.allocate(HEADER_BYTES+compressed.length).putInt(MAGIC).putInt(VERSION).putInt(body.length)
                        .putInt(compressed.length).putInt(checksum(body)).putLong(nextEpoch).put(compressed).array();
                totalBytes+=record.length;if(totalBytes+mappings.stagedBytes>MAX_BATCH_BYTES)throw new IOException("Facts and mappings batch exceeds encoded byte budget");
                batch.put(Family.FACTS,sectionKey(fact.key()),record);
                batch.put(Family.META,revisionKey(fact.key()),ByteBuffer.allocate(40).putLong(nextEpoch).put(HexFormat.of().parseHex(fact.contentHash())).array());
                for(LodNodeKey node=fact.key();;node=node.parent()){
                    stamps.add(node);
                    if(node.level()==HierarchyStorage.DEFAULT_MAX_LEVEL)break;
                }
            }
            byte[] revision=counter(nextEpoch);for(var node:stamps)batch.put(Family.META,WorldDatabase.nodeStampKey(node),revision);
            batch.put(Family.META,EPOCH,revision);mappings.finish();batch.commit(true);
        }
        epoch=nextEpoch;savedSections+=changed.size();skippedUnchanged+=skipped;committedBatches++;encodedBytes+=totalBytes;
        rejectedKeys.removeAll(changed.keySet());
        return Collections.unmodifiableSet(new LinkedHashSet<>(changed.keySet()));
    }
    private void reject(LodNodeKey key){
        rejectedKeys.remove(key);rejectedKeys.add(key);
        if(rejectedKeys.size()>4096)rejectedKeys.removeFirst();
    }
    private SourceMeta metadata(LodNodeKey key)throws IOException {
        byte[] bytes=database.get(Family.META,revisionKey(key));if(bytes==null)return null;
        if(bytes.length!=40)throw new IOException("Invalid source revision metadata");var data=ByteBuffer.wrap(bytes);long revision=data.getLong();
        if(revision<1)throw new IOException("Invalid source revision");byte[] hash=new byte[32];data.get(hash);return new SourceMeta(revision,HexFormat.of().formatHex(hash));
    }
    private final class MappingBatch {
        private final WorldDatabase.Batch batch;
        private final Map<String,Integer> assigned=new HashMap<>();
        private final long previous;
        private long next,stagedBytes,reservedFactsBytes;
        private MappingBatch(WorldDatabase.Batch batch)throws IOException{this.batch=batch;previous=next=WorldDatabase.decodeCounter(database.get(Family.META,NEXT_MAPPING),"mapping counter");}
        int id(boolean biome,String value)throws IOException {
            String cacheKey=(biome?"b":"s")+value;Integer cached=assigned.get(cacheKey);if(cached!=null)return cached;
            byte[] forward=forwardKey(biome,value),saved=database.get(Family.MAPPINGS,forward),text=value.getBytes(StandardCharsets.UTF_8);int id=0;
            if(saved!=null){
                if(saved.length!=4||(id=ByteBuffer.wrap(saved).getInt())<1||id>previous)throw new IOException("Invalid global mapping ID");
                // A damaged reverse record must never be reinterpreted for existing facts. New capture
                // gets a fresh ID; other records using the old ID still fail their content hash check.
                if(!Arrays.equals(text,database.get(Family.MAPPINGS,reverseKey(biome,id))))id=0;
            }
            if(id==0){
                if(next>=Integer.MAX_VALUE)throw new IOException("Global mapping IDs exhausted");
                long addedBytes=forward.length+4L+6+text.length+(next==previous?NEXT_MAPPING.length+8L:0);
                if(reservedFactsBytes+stagedBytes+addedBytes>MAX_BATCH_BYTES)throw new IOException("Facts and mappings batch exceeds encoded byte budget");
                stagedBytes+=addedBytes;id=(int)++next;
                batch.put(Family.MAPPINGS,forward,ByteBuffer.allocate(4).putInt(id).array());
                batch.put(Family.MAPPINGS,reverseKey(biome,id),text);
            }
            assigned.put(cacheKey,id);return id;
        }
        void finish()throws IOException{if(next!=previous)batch.put(Family.META,NEXT_MAPPING,counter(next));}
    }
    private String mapping(boolean biome,int id)throws IOException {
        byte[] value=database.get(Family.MAPPINGS,reverseKey(biome,id));
        if(value==null||value.length<1||value.length>WorldSectionFacts.MAX_STRING_BYTES)throw new IOException("Missing/invalid global mapping: "+id);
        try{return StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(value)).toString();}
        catch(CharacterCodingException invalid){throw new IOException("Invalid global mapping UTF-8",invalid);}
    }
    private static byte[] forwardKey(boolean biome,String value){byte[] text=value.getBytes(StandardCharsets.UTF_8);return ByteBuffer.allocate(2+text.length).put((byte)0).put((byte)(biome?1:0)).put(text).array();}
    private static byte[] reverseKey(boolean biome,int id){return ByteBuffer.allocate(6).put((byte)1).put((byte)(biome?1:0)).putInt(id).array();}
    static byte[] revisionKey(LodNodeKey key){byte[] node=WorldDatabase.nodeKey(key);return ByteBuffer.allocate(1+node.length).put((byte)'r').put(node).array();}
    /** Spatial groups make a moving-window scan seek only nearby 16-section groups. */
    public static byte[] sectionKey(LodNodeKey key){
        if(key.level()!=0)throw new IllegalArgumentException("Facts key must be L0");
        int local=Math.floorMod(key.x(),16)|(Math.floorMod(key.z(),16)<<4)|(Math.floorMod(key.y(),16)<<8);
        return ByteBuffer.allocate(14).put(groupPrefix(Math.floorDiv(key.x(),16),Math.floorDiv(key.y(),16),Math.floorDiv(key.z(),16))).putShort((short)local).array();
    }
    private static byte[] groupPrefix(int x,int y,int z){return ByteBuffer.allocate(12).putInt(x^Integer.MIN_VALUE).putInt(z^Integer.MIN_VALUE).putInt(y^Integer.MIN_VALUE).array();}
    private static LodNodeKey fromSectionKey(byte[] key)throws IOException {
        if(key.length!=14)throw new IOException("Invalid facts index key");var data=ByteBuffer.wrap(key);int x=data.getInt()^Integer.MIN_VALUE,z=data.getInt()^Integer.MIN_VALUE,y=data.getInt()^Integer.MIN_VALUE,local=Short.toUnsignedInt(data.getShort());
        if(local>=4096)throw new IOException("Invalid facts local coordinates");
        try{return new LodNodeKey(0,Math.addExact(Math.multiplyExact(x,16),local&15),Math.addExact(Math.multiplyExact(y,16),local>>>8),Math.addExact(Math.multiplyExact(z,16),(local>>>4)&15));}
        catch(IllegalArgumentException|ArithmeticException invalid){throw new IOException("Invalid facts coordinates",invalid);}
    }
    public Map<String,Long> storageStats(){return Map.of("savedSections",savedSections,"skippedUnchanged",skippedUnchanged,"committedBatches",committedBatches,"encodedBytes",encodedBytes);}
    public void flush()throws IOException{ensureOpen();database.flush();}
    @Override public void close()throws IOException{if(closed)return;for(var scan:List.copyOf(scans))scan.close();closed=true;database.close();}
    private void validateKey(LodNodeKey key){Objects.requireNonNull(key);if(key.level()!=0||key.originBlockY()<minY||(long)key.originBlockY()+16>(long)minY+height)throw new IllegalArgumentException("Facts key outside dimension");}
    private void ensureOpen(){if(closed)throw new IllegalStateException("Facts storage is closed");}
    private static byte[] ascii(String value){return value.getBytes(StandardCharsets.US_ASCII);}
    private static byte[] counter(long value){return ByteBuffer.allocate(8).putLong(value).array();}
    private static int checksum(byte[] value){var crc=new CRC32C();crc.update(value,0,value.length);return(int)crc.getValue();}
    public WindowScan openWindowScan(StreamingWindow window){ensureOpen();var scan=new WindowScan(window);scans.add(scan);return scan;}
    public WindowScan scanWindow(StreamingWindow window){return openWindowScan(window);}

    public final class WindowScan implements AutoCloseable {
        private final StreamingWindow window;
        private final int minX,maxX,minZ,maxZ,minGroupY,maxGroupY;
        private int x,y,z;private boolean exhausted,done;
        private byte[] prefix,after;
        private final Set<LodNodeKey> batch=new LinkedHashSet<>();
        private final TreeSet<LodNodeKey> keys;
        private long scanned,omitted;
        private WindowScan(StreamingWindow window){
            this.window=Objects.requireNonNull(window);if(window.minY()!=minY||window.height()!=height||window.distanceChunks()<1||window.distanceChunks()>2048)
                throw new IllegalArgumentException("Facts scan window dimension/radius mismatch");
            double radius=(window.distanceChunks()+16)*16.0;
            minX=groupCoordinate(window.x()-radius);maxX=groupCoordinate(window.x()+radius);minZ=groupCoordinate(window.z()-radius);maxZ=groupCoordinate(window.z()+radius);
            minGroupY=Math.floorDiv(minY,256);maxGroupY=(int)Math.floorDiv((long)minY+height-1,256);
            x=minX;z=minZ;y=minGroupY;keys=new TreeSet<>(window.priority());
        }
        private int groupCoordinate(double block){return (int)Math.max(-8388608,Math.min(8388607,Math.floor(block/256)));}
        public boolean advance(int budget)throws IOException {
            ensureOpen();if(budget<1||budget>4096)throw new IllegalArgumentException("Invalid facts scan budget");batch.clear();if(done)return true;
            int spent=0;
            while(spent<budget&&!done){
                if(prefix==null){
                    if(exhausted){done=true;break;}spent++;
                    var bounds=new LodNodeKey(4,x,y,z);byte[] nextPrefix=groupPrefix(x,y,z);advanceGroup();
                    if(!window.includes(bounds))continue;prefix=nextPrefix;after=null;
                }else{
                    var page=database.scanKeys(Family.FACTS,prefix,after,budget-spent);spent+=Math.max(1,page.keys().size());
                    for(byte[] value:page.keys()){
                        scanned++;LodNodeKey key=fromSectionKey(value);validateKey(key);if(!window.includes(key))continue;
                        keys.add(key);batch.add(key);if(keys.size()>StreamingWindow.MAX_KNOWN_NODES){keys.pollLast();omitted++;}
                    }
                    after=page.nextAfter();if(page.complete())prefix=null;
                }
            }
            return done;
        }
        private void advanceGroup(){if(x<maxX)x++;else{x=minX;if(z<maxZ)z++;else{z=minZ;if(y<maxGroupY)y++;else exhausted=true;}}}
        public Set<LodNodeKey> batchKeys(){return Set.copyOf(batch);}
        public Set<LodNodeKey> keys(){return Set.copyOf(keys);}
        public long scannedFiles(){return scanned;}
        public long omittedNodes(){return omitted;}
        public boolean complete(){return done;}
        @Override public void close(){done=true;scans.remove(this);}
    }
}
