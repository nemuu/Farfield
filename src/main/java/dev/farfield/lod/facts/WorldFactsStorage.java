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
    private static final int MAGIC=0x46464642,VERSION=2,HEADER_BYTES=28;
    private static final byte[] DIMENSION=ascii("facts.dimension"),EPOCH=ascii("facts.epoch"),NEXT_MAPPING=ascii("mappings.next");
    private static final byte[] CORE_SECTIONS=ascii("cores.sections"),CORE_COLUMNS=ascii("cores.completeColumns");
    private final WorldDatabase database;
    private final boolean legacyWrite;
    private final LinkedHashMap<String,FactPage> pageCache=new LinkedHashMap<>(128,.75f,true);
    private long pageCacheVersion=-1;
    private long pageCacheBytes,pagesWritten,pagesReused,pageReadHits;
    private static final long PAGE_CACHE_BYTES=8L*1024*1024;
    /**
     * Decoded cores kept for rebuild neighbourhoods (farfield.coreCacheMiB). Each rebuild reads its 27 neighbouring
     * cores and adjacent rebuilds share most of them; 4 MiB (~50 columns) missed almost every time while new coverage
     * streamed in, and decoding them was the largest part of the serial owner's storage-path rebuilds.
     */
    private static final long CORE_CACHE_BYTES=Math.max(4,Long.getLong("farfield.coreCacheMiB",64L))*1024*1024;
    private final int minY,height;
    private final long initialDiskEpoch;
    private volatile long epoch,savedSections,skippedUnchanged,committedBatches,encodedBytes;
    private volatile boolean closed;
    private final Set<WindowScan> scans=Collections.newSetFromMap(new IdentityHashMap<>());
    private final LinkedHashSet<LodNodeKey> rejectedKeys=new LinkedHashSet<>();
    private record SourceMeta(long revision,String hash,boolean core) {}
    private record StoredSource(long revision,CoreSectionSource core,WorldSectionFacts facts) {}
    private static final class LongBitSetMap {
        private long[] keys=new long[256];
        private BitSet[] values=new BitSet[256];
        private int size,mask=255;
        private static int mix(long key){
            long h=key*0x9E3779B97F4A7C15L;
            h=(h^(h>>>30))*0xBF58476D1CE4E5B9L;
            return (int)(h^(h>>>31));
        }
        BitSet get(long key){
            for(int i=mix(key)&mask;;i=(i+1)&mask){
                BitSet v=values[i];
                if(v==null)return null;
                if(keys[i]==key)return v;
            }
        }
        void put(long key,BitSet value){
            for(int i=mix(key)&mask;;i=(i+1)&mask){
                BitSet v=values[i];
                if(v==null){
                    if((size+1)*4>keys.length*3){grow();put(key,value);return;}
                    keys[i]=key;values[i]=value;size++;return;
                }
                if(keys[i]==key){values[i]=value;return;}
            }
        }
        void clear(){if(size>0){Arrays.fill(values,null);size=0;}}
        private void grow(){
            long[] ok=keys;BitSet[] ov=values;
            int cap=ok.length*2;keys=new long[cap];values=new BitSet[cap];mask=cap-1;
            for(int i=0;i<ok.length;i++){
                BitSet v=ov[i];
                if(v!=null){int s=mix(ok[i])&mask;while(values[s]!=null)s=(s+1)&mask;keys[s]=ok[i];values[s]=v;}
            }
        }
    }
    private final LinkedHashMap<LodNodeKey,StoredSource> coreCache=new LinkedHashMap<>(128,.75f,true);
    private final LongBitSetMap coreColumnBits=new LongBitSetMap();
    public static boolean idOnlyStorage(){return dev.farfield.PipelineOptions.enabledByDefault("farfield.idOnlyStorage");}
    private static boolean idSourceEnabled(){return dev.farfield.lod.ids.IdSource.ENABLED||dev.farfield.PipelineOptions.enabledByDefault("farfield.idDirectL0")||Boolean.getBoolean("farfield.idSource");}
    /**
     * farfield.factsHashMemo (default off): a paged record is immutable for its revision and its pages are verified by
     * their own hashes, so a (key, revision) that already matched its stored content hash is not re-serialized and
     * re-hashed on every neighbourhood read. That SHA-256 pass was a sixth of the storage owner's time.
     */
    private static final boolean HASH_MEMO=dev.farfield.client.ExecutionDefaults.enabled("farfield.factsHashMemo");
    private final LinkedHashMap<LodNodeKey,Long> verifiedRevisions=new LinkedHashMap<>(1024,.75f,true){
        @Override protected boolean removeEldestEntry(Map.Entry<LodNodeKey,Long> eldest){return size()>65536;}
    };
    private long coreCacheBytes,coresWritten,coresReused,coreReadHits,prefetchedCores;
    private long coreSections,coreCompleteColumns;


    public WorldFactsStorage(Path generationRoot,int minY,int height)throws IOException {this(generationRoot,minY,height,false);}
    private WorldFactsStorage(Path generationRoot,int minY,int height,boolean legacyWrite)throws IOException {
        WorldSectionFacts.validateDimension(minY,height);this.minY=minY;this.height=height;this.legacyWrite=legacyWrite;
        database=legacyWrite?WorldDatabase.legacyExport(generationRoot):new WorldDatabase(generationRoot);
        database.watchMetadata(knownWatcher);
        try{
            byte[] dimension=database.get(Family.META,DIMENSION);
            byte[] expected=ByteBuffer.allocate(8).putInt(minY).putInt(height).array();
            if(dimension==null){try(var batch=database.newBatch()){batch.put(Family.META,DIMENSION,expected).commitDurable();}}
            else if(!Arrays.equals(dimension,expected))throw new IOException("World facts dimension mismatch");
            epoch=WorldDatabase.decodeCounter(database.get(Family.META,EPOCH),"facts epoch");
            initialDiskEpoch=epoch;
            coreSections=WorldDatabase.decodeCounter(database.get(Family.META,CORE_SECTIONS),"core sections");
            coreCompleteColumns=WorldDatabase.decodeCounter(database.get(Family.META,CORE_COLUMNS),"complete core columns");
            coldAbsentKnown=epoch==0&&!legacyWrite;
        }catch(IOException|RuntimeException error){try{database.close();}catch(IOException cleanup){error.addSuppressed(cleanup);}throw error;}
    }
    public Path directory(){return database.directory();}
    public WorldDatabase database(){ensureOpen();return database;}
    /** Diagnostic global commit sequence only. Derived validity uses per-node stamps, never this value. */
    public String revision(){ensureOpen();return Long.toString(epoch);}
    public long revisionOf(LodNodeKey key)throws IOException{
        ensureOpen();validateKey(key);try{return storedRevision(key);}
        catch(IOException failure){reject(key);throw failure;}
    }
    /**
     * The revision of {@link #metadata} (0 when absent) with the same validation, read in place: the hash is neither
     * copied nor formatted, which revision checks (live decisions, air proofs) never use.
     */
    private long storedRevision(LodNodeKey key)throws IOException{
        long packed=key.packed();
        if(packed!=LodNodeKey.UNPACKED){
            long known;synchronized(knownRevisions){known=knownRevisions.get(packed);}
            if(known>=0)return known;
            if(coldAbsentKnown)return 0;
        }
        long revision=database.peek(Family.META,revisionKey(key),bytes->{
            if(bytes==null)return 0;
            if(bytes.length!=40&&(bytes.length!=41||bytes[40]!=CoreSourceCodec.VERSION))return -1;
            long value=0;for(int i=0;i<8;i++)value=value<<8|(bytes[i]&255L);
            return value<1?-2:value;
        });
        if(revision==-1)throw new IOException("Invalid source revision metadata");
        if(revision<0)throw new IOException("Invalid source revision");
        if(packed!=LodNodeKey.UNPACKED)remember(knownRevisions,packed,revision);
        return revision;
    }
    /** Batched META prefetch for revision, nodeStamp and L0 airProof keys missing from in-memory warm maps. */
    public void prefetchMetadataFor(Collection<LodNodeKey> keys)throws IOException{
        ensureOpen();
        if(!WorldDatabase.METADATA_PREFETCH||coldAbsentKnown||keys.isEmpty())return;
        var metaKeys=new ArrayList<byte[]>(keys.size()*3);
        for(var key:keys){
            long packed=key.packed();
            if(packed==LodNodeKey.UNPACKED){
                metaKeys.add(revisionKey(key));
                metaKeys.add(WorldDatabase.nodeStampKey(key));
                if(key.level()==0)metaKeys.add(airProofKey(key));
                continue;
            }
            long rev,stamp,air=0;
            synchronized(knownRevisions){rev=knownRevisions.get(packed);}
            synchronized(knownNodeStamps){stamp=knownNodeStamps.get(packed);}
            if(key.level()==0)synchronized(knownAirProofs){air=knownAirProofs.get(packed);}
            if(rev<0)metaKeys.add(revisionKey(key));
            if(stamp<0)metaKeys.add(WorldDatabase.nodeStampKey(key));
            if(key.level()==0&&air<0&&!(rev>0&&idOnlyStorage()&&idSourceEnabled()))metaKeys.add(airProofKey(key));
        }
        if(!metaKeys.isEmpty())database.prefetchMetadata(metaKeys);
    }
    /** Returns the per-node stamp (0 when absent), using the in-memory stamp table before hitting RocksDB. */
    public long nodeStamp(LodNodeKey key)throws IOException{
        ensureOpen();
        long packed=key.packed();
        if(packed!=LodNodeKey.UNPACKED){
            long known;synchronized(knownNodeStamps){known=knownNodeStamps.get(packed);}
            if(known>=0)return known;
            if(coldAbsentKnown)return 0;
        }
        long stamp=database.nodeStamp(key);
        if(packed!=LodNodeKey.UNPACKED)remember(knownNodeStamps,packed,stamp);
        return stamp;
    }
    /**
     * Revision records ('r' + node), air proofs, and per-node stamps ('s' + node), as read or written by this storage
     * (the only writer of them: saveCores, saveBatch, bumpNodeStamps and the air-proof refresh in loadNeighborhood).
     * -1 is unknown; 0 is a known absence. Cleared past KNOWN_LIMIT entries.
     */
    private final dev.farfield.lod.LongLongMap knownRevisions=new dev.farfield.lod.LongLongMap(),
            knownAirProofs=new dev.farfield.lod.LongLongMap(),knownNodeStamps=new dev.farfield.lod.LongLongMap(),knownCoreHashes=new dev.farfield.lod.LongLongMap();
    private volatile boolean coldAbsentKnown;
    private static final int DEFAULT_KNOWN_LIMIT = Runtime.getRuntime().maxMemory() >= (8L << 30)
            ? 16_000_000
            : (Runtime.getRuntime().maxMemory() >= (4L << 30) ? 8_000_000 : 2_000_000);
    private static final int KNOWN_LIMIT = Math.clamp(Integer.getInteger("farfield.factsKnownLimit", DEFAULT_KNOWN_LIMIT), 65_536, 32_000_000);
    private void remember(dev.farfield.lod.LongLongMap map,long packed,long value){
        synchronized(map){if(map.size()>=KNOWN_LIMIT){coldAbsentKnown=false;map.clear();}map.put(packed,value);}
    }
    private static void forget(dev.farfield.lod.LongLongMap map,long packed){synchronized(map){map.remove(packed);}}
    private void rememberStamps(Collection<LodNodeKey> keys,long stamp){
        if(keys.isEmpty())return;
        synchronized(knownNodeStamps){
            for(var key:keys){
                long packed=key.packed();
                if(packed==LodNodeKey.UNPACKED)continue;
                if(knownNodeStamps.size()>=KNOWN_LIMIT){coldAbsentKnown=false;knownNodeStamps.clear();}
                knownNodeStamps.put(packed,stamp);
            }
        }
    }
    /** Any committed write of a revision record, air proof or node stamp (including one not made here) drops the remembered value. */
    private final WorldDatabase.MetadataWatcher knownWatcher=new WorldDatabase.MetadataWatcher(){
        private final byte[] airPrefix=ascii("facts.air.v1/");
        @Override public boolean watches(byte[] key){return key.length==14&&(key[0]=='r'||key[0]=='s')||key.length==airPrefix.length+13&&startsWith(key,airPrefix);}
        @Override public void changed(byte[] key){
            if(ownCommit)return; // this storage records its own writes right after the commit
            coldAbsentKnown=false;
            forgetAffected();
            try{
                if(key.length==14&&key[0]=='r'){long packed=WorldDatabase.nodeFromKey(Arrays.copyOfRange(key,1,14)).packed();if(packed!=LodNodeKey.UNPACKED)forget(knownRevisions,packed);}
                else if(key.length==14&&key[0]=='s'){long packed=WorldDatabase.nodeFromKey(Arrays.copyOfRange(key,1,14)).packed();if(packed!=LodNodeKey.UNPACKED)forget(knownNodeStamps,packed);}
                else{long packed=WorldDatabase.nodeFromKey(Arrays.copyOfRange(key,airPrefix.length,key.length)).packed();if(packed!=LodNodeKey.UNPACKED)forget(knownAirProofs,packed);}
            }catch(IOException|RuntimeException invalid){cleared();}
        }
        @Override public void cleared(){coldAbsentKnown=false;forgetAffected();synchronized(knownRevisions){knownRevisions.clear();}synchronized(knownAirProofs){knownAirProofs.clear();}synchronized(knownNodeStamps){knownNodeStamps.clear();}synchronized(knownCoreHashes){knownCoreHashes.clear();}coreColumnBits.clear();}
    };
    /** Owner: set while this storage commits a batch whose watched keys it records itself afterwards. */
    private boolean ownCommit;
    private static boolean startsWith(byte[] key,byte[] prefix){for(int i=0;i<prefix.length;i++)if(key[i]!=prefix[i])return false;return true;}
    private void rememberWritten(Collection<LodNodeKey> keys,long revision,java.util.function.Predicate<LodNodeKey> air){
        if(keys.isEmpty())return;
        synchronized(knownRevisions){
            for(var key:keys){
                long packed=key.packed();
                if(packed==LodNodeKey.UNPACKED)continue;
                if(knownRevisions.size()>=KNOWN_LIMIT){coldAbsentKnown=false;knownRevisions.clear();}
                knownRevisions.put(packed,revision);
            }
        }
        boolean sparseAir=idOnlyStorage()&&idSourceEnabled();
        synchronized(knownAirProofs){
            for(var key:keys){
                long packed=key.packed();
                if(packed==LodNodeKey.UNPACKED)continue;
                if(air.test(key)){
                    if(knownAirProofs.size()>=KNOWN_LIMIT){coldAbsentKnown=false;knownAirProofs.clear();}
                    knownAirProofs.put(packed,revision);
                }else if(sparseAir){
                    knownAirProofs.remove(packed);
                }else{
                    if(knownAirProofs.size()>=KNOWN_LIMIT){coldAbsentKnown=false;knownAirProofs.clear();}
                    knownAirProofs.put(packed,0L);
                }
            }
        }
    }
    public boolean contains(LodNodeKey key)throws IOException{return revisionOf(key)!=0;}
    private static byte[] airProofKey(LodNodeKey key){
        byte[] prefix=ascii("facts.air.v1/");return ByteBuffer.allocate(prefix.length+13).put(prefix).put(WorldDatabase.nodeKey(key)).array();
    }
    /** Source revision, not neighborhood revision: a neighbor edit cannot revoke an unchanged air core. */
    public boolean hasKnownAirProof(LodNodeKey key)throws IOException{
        ensureOpen();validateKey(key);if(rejectedKeys.contains(key))return false;
        long packed=key.packed(),proof=-1;
        if(packed!=LodNodeKey.UNPACKED)synchronized(knownAirProofs){proof=knownAirProofs.get(packed);}
        if(proof<0){
            if(coldAbsentKnown)return false;
            boolean sparseAir=idOnlyStorage()&&idSourceEnabled();
            if(packed!=LodNodeKey.UNPACKED&&sparseAir){
                long knownRev;synchronized(knownRevisions){knownRev=knownRevisions.get(packed);}
                if(knownRev>0)return false;
            }
            byte[] bytes=database.get(Family.META,airProofKey(key));
            proof=bytes==null||bytes.length!=8?0:ByteBuffer.wrap(bytes).getLong();
            if(packed!=LodNodeKey.UNPACKED&&proof>=0&&!(proof==0&&sparseAir))remember(knownAirProofs,packed,proof);
        }
        if(proof<=0)return false;
        long revision=storedRevision(key);return revision!=0&&proof==revision;
    }
    private void airProof(WorldDatabase.Batch batch,LodNodeKey key,long revision,boolean air)throws IOException{
        if(air)batch.put(Family.META,airProofKey(key),counter(revision));else batch.delete(Family.META,airProofKey(key));
    }

    /** I/O-owner preflight. Current resource-derived validity must be checked separately. */
    public boolean matches(WorldSectionFacts facts)throws IOException{
        ensureOpen();validateKey(facts.key());
        if(facts.dimensionMinY()!=minY||facts.dimensionHeight()!=height||rejectedKeys.contains(facts.key()))return false;
        try{var previous=metadata(facts.key());return previous!=null&&!previous.core&&previous.hash.equals(facts.contentHash());}
        catch(IOException failure){reject(facts.key());throw failure;}
    }
    /** Compatibility view for tools and remote readers. Client rebuilding uses loadNeighborhood off-thread expansion. */
    public Optional<WorldSectionFacts> load(LodNodeKey key)throws IOException {
        var snapshot=loadNeighborhood(key);return snapshot.isEmpty()?Optional.empty():Optional.of(snapshot.get().assemble());
    }
    public long neighborhoodRevisionOf(LodNodeKey key)throws IOException {
        return revisionOf(key)==0?0:nodeStamp(key);
    }
    public Optional<CoreSectionSource> loadCore(LodNodeKey key)throws IOException {
        ensureOpen();validateKey(key);var stored=readSource(key);return Optional.ofNullable(stored==null?null:stored.core);
    }
    /** Called by the serial I/O owner. No writes can interleave this bounded neighborhood read. */
    public Optional<SourceNeighborhood> loadNeighborhood(LodNodeKey key)throws IOException {return loadNeighborhood(key,false);}
    /** Rebuild-only snapshot: a proven empty center needs no halo. Never use it to export source facts. */
    public Optional<SourceNeighborhood> loadRebuildNeighborhood(LodNodeKey key)throws IOException {return loadNeighborhood(key,true);}
    private record HashCheck(LodNodeKey key,long revision,String hash,WorldSectionFacts facts) {}
    private record VerifiedSource(LodNodeKey key,long revision,String hash) {}
    public static final class ValidationReceipt {
        private final List<VerifiedSource> sources;
        private ValidationReceipt(List<VerifiedSource> sources){this.sources=List.copyOf(sources);}
    }
    public static final class ValidationFailure extends IOException {
        private final LodNodeKey key;private final long revision;
        private ValidationFailure(HashCheck check){super("Facts content mismatch: "+check.key);key=check.key;revision=check.revision;}
    }
    /** Detached input: CRC, bounds and identity were checked by the owner. Canonical hashing is pure worker work. */
    public static final class RebuildRead {
        private final SourceNeighborhood source;private final List<HashCheck> checks;
        private volatile boolean verified;
        private RebuildRead(SourceNeighborhood source,List<HashCheck> checks){this.source=source;this.checks=List.copyOf(checks);verified=checks.isEmpty();}
        public long revision(){return source.revision();}
        public long estimatedBytes(){return source.estimatedBytes()+128L*checks.size();}
        public boolean verified(){return verified;}
        public SourceNeighborhood source(){if(!verified)throw new IllegalStateException("Source content has not been verified");return source;}
        public ValidationReceipt receipt(){
            if(!verified)throw new IllegalStateException("Source content has not been verified");
            return new ValidationReceipt(checks.stream().map(check->new VerifiedSource(check.key,check.revision,check.hash)).toList());
        }
        public SourceNeighborhood verify()throws IOException{
            for(var check:checks)if(!check.facts.contentHash().equals(check.hash))throw new ValidationFailure(check);
            verified=true;return source;
        }
    }
    public Optional<RebuildRead> snapshotRebuildNeighborhood(LodNodeKey key)throws IOException{
        var checks=new ArrayList<HashCheck>();return loadNeighborhood(key,true,checks).map(source->new RebuildRead(source,checks));
    }
    /** Owner only: a worker cannot certify a later source revision. */
    public void acceptVerified(RebuildRead read)throws IOException{
        ensureOpen();if(!read.verified())throw new IllegalArgumentException("Unverified read");
        acceptVerified(read.receipt());
    }
    public void acceptVerified(ValidationReceipt receipt)throws IOException{
        ensureOpen();if(HASH_MEMO)for(var check:receipt.sources){var now=metadata(check.key);
            if(now!=null&&now.revision==check.revision&&now.hash.equals(check.hash))verifiedRevisions.put(check.key,check.revision);}
    }
    public void rejectValidation(ValidationFailure failure)throws IOException{
        ensureOpen();var now=metadata(failure.key);if(now!=null&&now.revision==failure.revision)reject(failure.key);
    }
    private Optional<SourceNeighborhood> loadNeighborhood(LodNodeKey key,boolean emptyShortcut)throws IOException {
        return loadNeighborhood(key,emptyShortcut,null);
    }
    private Optional<SourceNeighborhood> loadNeighborhood(LodNodeKey key,boolean emptyShortcut,List<HashCheck> checks)throws IOException {
        ensureOpen();validateKey(key);
        var center=readSource(key,checks);if(center==null)return Optional.empty();
        var cores=new LinkedHashMap<LodNodeKey,CoreSectionSource>();var old=new LinkedHashMap<LodNodeKey,WorldSectionFacts>();
        if(center.core!=null)cores.put(key,center.core);else old.put(key,center.facts);
        if(emptyShortcut&&(center.core!=null?center.core.hasKnownAirCore():center.facts.hasKnownAirCore())){
            if(!hasKnownAirProof(key)){
                try(var batch=database.newBatch()){airProof(batch,key,center.revision,true);ownCommit=true;try{batch.commit(false);}finally{ownCommit=false;}}
                long packed=key.packed();if(packed!=LodNodeKey.UNPACKED)remember(knownAirProofs,packed,center.revision);
            }
            return Optional.of(new SourceNeighborhood(key,database.nodeStamp(key),cores,old));
        }
        if(database.coreRecordsEnabled()){
            long owned=center.core!=null?center.core.estimatedBytes():center.facts.estimatedBytes();
            var legacyKeys=new ArrayList<LodNodeKey>();
            for(int y=-1;y<=1;y++)for(int z=-1;z<=1;z++)for(int x=-1;x<=1;x++){
                if(x==0&&y==0&&z==0)continue;
                var at=new LodNodeKey(0,key.x()+x,key.y()+y,key.z()+z);
                if(at.originBlockY()<minY||(long)at.originBlockY()+16>(long)minY+height)continue;
                var meta=metadata(at);if(meta==null)continue;
                if(!meta.core){legacyKeys.add(at);continue;}
                var item=readSource(at,checks);if(item==null)continue;
                owned=Math.addExact(owned,item.core!=null?item.core.estimatedBytes():item.facts.estimatedBytes());
                if(owned>32L*1024*1024)throw new IOException("Source neighborhood exceeds work bound");
                if(item.core!=null)cores.put(at,item.core);else old.put(at,item.facts);
            }
            if(!cores.isEmpty())for(var at:legacyKeys){
                var item=readSource(at,checks);if(item==null)continue;
                owned=Math.addExact(owned,item.facts.estimatedBytes());
                if(owned>32L*1024*1024)throw new IOException("Source neighborhood exceeds work bound");
                old.put(at,item.facts);
            }
        }
        return Optional.of(new SourceNeighborhood(key,database.nodeStamp(key),cores,old));
    }
    private StoredSource readSource(LodNodeKey key)throws IOException {
        return readSource(key,null);
    }
    private StoredSource readSource(LodNodeKey key,List<HashCheck> checks)throws IOException {
        try{return readSourceRecord(key,checks);}catch(IOException failure){reject(key);throw failure;}
    }
    private StoredSource readSourceRecord(LodNodeKey key,List<HashCheck> checks)throws IOException {
        SourceMeta meta=metadata(key);
        if(meta!=null&&meta.core&&!rejectedKeys.contains(key)){
            var cached=coreCache.get(key);if(cached!=null&&cached.revision==meta.revision){coreReadHits++;return cached;}
        }
        byte[] file=database.get(Family.FACTS,sectionKey(key));
        // An ID-source marker holds no content: the section reads as absent here (its content is in the ID store).
        if(dev.farfield.lod.ids.IdSource.marker(file))return null;
        if(file==null&&meta==null)return null;
        if(file==null||meta==null)throw new IOException("Incomplete facts record: "+key);
        if(meta.core){var stored=new StoredSource(meta.revision,decodeCore(key,meta,file),null);cacheCore(key,stored);return stored;}
        byte[] body=payload(meta,file);
        int version=ByteBuffer.wrap(file).getInt(4);
        try(var input=new DataInputStream(new dev.farfield.lod.UnsyncByteInput(body))){
            var facts=version==1?WorldSectionFacts.readMapped(input,this::mapping):WorldSectionFacts.readPageManifest(input,this::mapping,this::readPage);
            if(input.read()!=-1)throw new IOException("Trailing facts data");
            boolean verified=HASH_MEMO&&Objects.equals(verifiedRevisions.get(key),meta.revision);
            if(verified)facts.assumeContentHash(meta.hash);
            if(!key.equals(facts.key())||facts.dimensionMinY()!=minY||facts.dimensionHeight()!=height)
                throw new IOException("Facts identity/content mismatch");
            if(!verified){
                if(checks!=null)checks.add(new HashCheck(key,meta.revision,meta.hash,facts));
                else if(!facts.contentHash().equals(meta.hash))throw new IOException("Facts identity/content mismatch");
            }
            if(HASH_MEMO&&(verified||checks==null))verifiedRevisions.put(key,meta.revision);
            return new StoredSource(meta.revision,null,facts);
        }catch(IllegalArgumentException invalid){throw new IOException("Invalid facts data",invalid);}
    }
    /** Any thread: a record's checked, decompressed payload. Touches no storage state. */
    private static byte[] payload(SourceMeta meta,byte[] file)throws IOException{
        if(file.length<HEADER_BYTES||file.length>HEADER_BYTES+(long)MAX_PAYLOAD_BYTES)throw new IOException("Invalid facts payload size");
        var header=ByteBuffer.wrap(file);int magic=header.getInt(),version=header.getInt(),rawLength=header.getInt(),compressedLength=header.getInt(),crc=header.getInt();long revision=header.getLong();
        if(magic!=MAGIC||(version!=1&&version!=VERSION&&version!=CoreSourceCodec.VERSION)||revision!=meta.revision
                ||meta.core!=(version==CoreSourceCodec.VERSION))throw new IOException("Unsupported/inconsistent facts record");
        int limit=meta.core?CoreSourceCodec.MAX_BYTES:MAX_PAYLOAD_BYTES;
        if(rawLength<1||rawLength>limit||compressedLength<1||compressedLength>limit
                ||HEADER_BYTES+(long)compressedLength!=file.length)throw new IOException("Invalid facts payload bounds");
        byte[] body;
        try{body=Zstd.decompress(Arrays.copyOfRange(file,HEADER_BYTES,file.length),rawLength);}
        catch(RuntimeException|LinkageError failure){throw new IOException("Invalid Zstd facts payload",failure);}
        if(body.length!=rawLength||checksum(body)!=crc)throw new IOException("Facts checksum/size mismatch");
        return body;
    }
    /** Any thread: the core a core record holds, checked against its key and this dimension. */
    private CoreSectionSource decodeCore(LodNodeKey key,SourceMeta meta,byte[] file)throws IOException{
        var core=CoreSourceCodec.decode(payload(meta,file),meta.hash);
        if(!core.key().equals(key)||core.minY()!=minY||core.height()!=height)throw new IOException("Core identity mismatch");
        return core;
    }
    /**
     * Owner: cache warm-up for the rebuild neighbourhoods of these centres. Records are read here; their payloads are
     * decompressed, hashed and parsed on decode helpers (OwnerHelpers). Every later read still checks the record's
     * revision, and a record that fails here is left for that read to reject. A centre whose core is known air takes
     * the empty shortcut, so its neighbours are not read.
     */
    public void prefetchRebuildNeighborhoods(Collection<LodNodeKey> centers)throws IOException{
        ensureOpen();
        if(!dev.farfield.lod.OwnerHelpers.ENABLED||!database.coreRecordsEnabled()||centers.isEmpty())return;
        var inside=new ArrayList<LodNodeKey>();for(var key:centers)if(inside(key))inside.add(key);
        prefetchCores(inside);
        var around=new LinkedHashSet<LodNodeKey>();
        for(var key:inside){
            var meta=metadata(key);if(meta==null)continue;
            if(meta.core){var cached=coreCache.get(key);if(cached==null||cached.revision!=meta.revision||cached.core.hasKnownAirCore())continue;}
            for(int y=-1;y<=1;y++)for(int z=-1;z<=1;z++)for(int x=-1;x<=1;x++){
                if(x==0&&y==0&&z==0)continue;
                var at=new LodNodeKey(0,key.x()+x,key.y()+y,key.z()+z);if(inside(at))around.add(at);
            }
        }
        prefetchCores(around);
    }
    private boolean inside(LodNodeKey key){return key.level()==0&&key.originBlockY()>=minY&&(long)key.originBlockY()+16<=(long)minY+height;}
    private void prefetchCores(Collection<LodNodeKey> keys)throws IOException{
        var wanted=new ArrayList<LodNodeKey>();var metas=new ArrayList<SourceMeta>();var files=new ArrayList<byte[]>();
        for(var key:keys){
            if(rejectedKeys.contains(key))continue;
            var meta=metadata(key);if(meta==null||!meta.core)continue;
            var cached=coreCache.get(key);if(cached!=null&&cached.revision==meta.revision)continue;
            byte[] file=database.get(Family.FACTS,sectionKey(key));if(file==null||dev.farfield.lod.ids.IdSource.marker(file))continue;
            wanted.add(key);metas.add(meta);files.add(file);
        }
        if(wanted.size()<2)return; // a single record gains nothing from helpers; its own read decodes it
        var cores=dev.farfield.lod.OwnerHelpers.map(wanted.size(),n->decodeCore(wanted.get(n),metas.get(n),files.get(n)));
        for(int n=0;n<wanted.size();n++){
            var outcome=cores.get(n);if(outcome.failure()!=null)continue;
            cacheCore(wanted.get(n),new StoredSource(metas.get(n).revision,outcome.value(),null));prefetchedCores++;
        }
    }
    private void cacheCore(LodNodeKey key,StoredSource stored){
        var previous=coreCache.put(key,stored);if(previous!=null)coreCacheBytes-=previous.core.estimatedBytes();
        coreCacheBytes+=stored.core.estimatedBytes();
        while(!coreCache.isEmpty()&&coreCacheBytes>CORE_CACHE_BYTES)
            coreCacheBytes-=coreCache.pollFirstEntry().getValue().core.estimatedBytes();
    }
    private void evictCore(LodNodeKey key){var previous=coreCache.remove(key);if(previous!=null)coreCacheBytes-=previous.core.estimatedBytes();}
    /** Native cores are authoritative only for their own cells; affected views have distinct stamps. */
    /**
     * farfield.narrowViews (default on): a re-captured core that changed only in some blocks (kelp growing, a player
     * edit) invalidates the centres whose [-8,24) observation holds a changed block or light value
     * (FactDependencies.block), not its whole 3x3x3 neighbourhood. Changed noise biomes, or more than
     * {@link #NARROW_LIMIT} changed cells, keep the full neighbourhood.
     */
    static final boolean NARROW_VIEWS=!"false".equalsIgnoreCase(System.getProperty("farfield.narrowViews"));
    static final int NARROW_LIMIT=512;
    private final Map<LodNodeKey,Set<LodNodeKey>> narrowedViews=new HashMap<>();
    private long narrowedCores,narrowedFallbacks;
    /**
     * The stored core a save replaces, from the caller's memory (owner thread; null when not held), for narrowed views.
     * Without it a save reads the stored record; under farfield.idSource there is none, so an unknown previous core
     * widens to the full halo.
     */
    public void previousCores(java.util.function.Function<LodNodeKey,CoreSectionSource> source){previousCores=source;}
    private java.util.function.Function<LodNodeKey,CoreSectionSource> previousCores;
    /**
     * Changed cells of a core about to replace the stored one, as indices x + z*16 + y*256, from the caller (owner
     * thread); null when unknown or when its noise biomes changed. farfield.idSource has no stored core to compare with:
     * the session diffs against the ID store instead.
     */
    public interface ChangedCells{int[] changed(CoreSectionSource next);}
    public void changedCells(ChangedCells source){changedCells=source;}
    private ChangedCells changedCells;
    private void narrowViews(CoreSourceCodec.Encoded core)throws IOException{
        narrowedViews.remove(core.key());
        if(changedCells!=null){
            int[] changed=changedCells.changed(core.source());
            if(changed==null||changed.length>NARROW_LIMIT){narrowedFallbacks++;return;}
            var key=core.key();var views=new HashSet<LodNodeKey>();
            for(int index:changed)FactDependencies.block(key.x()*16+(index&15),key.y()*16+(index>>>8),key.z()*16+((index>>>4)&15),views::add);
            views.add(key);narrowedViews.put(key,views);narrowedCores++;return;
        }
        var before=previousCores!=null?previousCores.apply(core.key()):dev.farfield.lod.ids.IdSource.ENABLED?null:loadCore(core.key()).orElse(null);var after=core.source();
        if(before==null){narrowedFallbacks++;return;}
        for(int i=0;i<64;i++)if(!Objects.equals(before.noiseBiome(i&3,i>>4,(i>>2)&3),after.noiseBiome(i&3,i>>4,(i>>2)&3))){narrowedFallbacks++;return;}
        var key=core.key();var views=new HashSet<LodNodeKey>();int cells=0;
        for(int y=0;y<16;y++)for(int z=0;z<16;z++)for(int x=0;x<16;x++){
            if(Objects.equals(before.blockState(x,y,z),after.blockState(x,y,z))&&before.light(x,y,z,false)==after.light(x,y,z,false)
                    &&before.light(x,y,z,true)==after.light(x,y,z,true))continue;
            if(++cells>NARROW_LIMIT){narrowedFallbacks++;return;}
            FactDependencies.block(key.x()*16+x,key.y()*16+y,key.z()*16+z,views::add);
        }
        views.add(key);narrowedViews.put(key,views);narrowedCores++;
    }
    public Map<String,Long> narrowStats(){return Map.of("narrowedCores",narrowedCores,"narrowedFallbacks",narrowedFallbacks);}
    /**
     * The views saveCores computed for its own stamps, kept for the caller's immediate repeat with the returned set
     * (identity): nothing it depends on (narrowed views, air proofs of non-centers) changes in between. Any other
     * write or an outside metadata change drops it.
     */
    private Set<LodNodeKey> lastSaved,lastAffected;
    private long affectedMemoHits;
    public long affectedMemoHits(){return affectedMemoHits;}
    private void forgetAffected(){lastSaved=null;lastAffected=null;}
    public Set<LodNodeKey> affectedSourceKeys(Collection<LodNodeKey> changed)throws IOException{
        if(changed==lastSaved&&lastAffected!=null){affectedMemoHits++;return lastAffected;}
        if(!database.coreRecordsEnabled())return Set.copyOf(changed);
        var targets=new LinkedHashSet<LodNodeKey>();
        for(var key:changed){
            var narrow=narrowedViews.get(key);
            java.util.function.Consumer<LodNodeKey> accept=at->{if(at.originBlockY()>=minY&&(long)at.originBlockY()+16<=(long)minY+height)targets.add(at);};
            if(narrow!=null)narrow.forEach(accept);else FactDependencies.section(key.x(),key.y(),key.z(),accept);
        }
        // A proven air center has no geometry whose faces/light depend on its halo.
        // Keep its derived stamp stable until that center itself changes. Unknown
        // or rejected proofs still take the conservative neighborhood path.
        var centers=new HashSet<>(changed);
        for(var it=targets.iterator();it.hasNext();){var key=it.next();
            if(!centers.contains(key)&&hasKnownAirProof(key))it.remove();
        }
        return targets;
    }
    private void addAncestorStamps(Collection<LodNodeKey> leaves,Set<LodNodeKey> stamps){
        for(var leaf:leaves)for(var node=leaf;;node=node.parent()){
            stamps.add(node);if(node.level()==HierarchyStorage.DEFAULT_MAX_LEVEL)break;
        }
    }
    private record CoreCounts(long sections,long columns) {}
    /** Persist (or maintain in memory when {@code batch == null}) per-column membership; known air is also a section. */
    private CoreCounts updateCoreCounts(WorldDatabase.Batch batch,Collection<LodNodeKey> keys,boolean present)throws IOException{
        int maxCols=keys.size();
        long[] touchedCols=batch!=null?new long[maxCols]:null;
        BitSet[] touchedBits=batch!=null?new BitSet[maxCols]:null;
        int touchedCount=0;
        int sectionCount=height/16;
        long sections=coreSections,complete=coreCompleteColumns;
        long lastCol=0L;BitSet lastBits=null;
        for(var key:keys){
            long column=(long)key.x()<<32|key.z()&0xffffffffL;
            BitSet bits;
            if(lastBits!=null&&column==lastCol){
                bits=lastBits;
            }else{
                bits=coreColumnBits.get(column);
                if(bits==null){
                    byte[] old=(coldAbsentKnown||(batch==null&&!database.coreRecordsEnabled()))?null:database.get(Family.META,coreColumnKey(column));
                    if(old!=null&&old.length>(sectionCount+7)/8)throw new IOException("Invalid core column bitmap");
                    bits=old==null?new BitSet(sectionCount):BitSet.valueOf(old);
                    if(bits.length()>sectionCount)throw new IOException("Core bitmap outside dimension");
                    coreColumnBits.put(column,bits);
                }
                lastCol=column;lastBits=bits;
                if(batch!=null){
                    boolean seen=false;
                    for(int i=0;i<touchedCount;i++)if(touchedCols[i]==column){seen=true;break;}
                    if(!seen){touchedCols[touchedCount]=column;touchedBits[touchedCount]=bits;touchedCount++;}
                }
            }
            int section=key.y()-(minY>>4);boolean previous=bits.get(section);
            if(previous==present)continue;
            boolean wasComplete=bits.cardinality()==sectionCount;
            bits.set(section,present);sections+=present?1:-1;
            boolean nowComplete=bits.cardinality()==sectionCount;
            if(wasComplete!=nowComplete)complete+=nowComplete?1:-1;
        }
        if(sections<0||complete<0)throw new IOException("Invalid core source counts");
        if(batch!=null){
            for(int i=0;i<touchedCount;i++){
                byte[] key=coreColumnKey(touchedCols[i]);
                BitSet b=touchedBits[i];
                if(b.isEmpty())batch.delete(Family.META,key);else batch.put(Family.META,key,b.toByteArray());
            }
            batch.put(Family.META,CORE_SECTIONS,counter(sections));batch.put(Family.META,CORE_COLUMNS,counter(complete));
        }
        return new CoreCounts(sections,complete);
    }
    private static byte[] coreColumnKey(long packed){return ByteBuffer.allocate(10).put((byte)'c').put((byte)'c').putLong(packed).array();}
    /** Encoded off-thread, then atomically commit core, source revision and neighborhood/ancestor validity. */
    public Set<LodNodeKey> saveCores(Collection<CoreSourceCodec.Encoded> input)throws IOException {return saveCores(input,true);}
    /**
     * As {@link #saveCores(Collection)}; with {@code ancestorStamps == false} ({@code idFactsLite}), brand-new
     * sections skip L1..L7 {@code nodeStamp} propagation while existing modified sections still stamp full ancestors.
     */
    public Set<LodNodeKey> saveCores(Collection<CoreSourceCodec.Encoded> input,boolean ancestorStamps)throws IOException {
        ensureOpen();if(legacyWrite||input.size()>MAX_BATCH_SECTIONS)throw new IllegalArgumentException("Invalid core batch");
        var changed=new LinkedHashMap<LodNodeKey,CoreSourceCodec.Encoded>();var seen=new HashSet<LodNodeKey>();
        var prevMeta=new HashMap<LodNodeKey,SourceMeta>(input.size());long bytes=0,skipped=0;
        narrowedViews.clear(); // only this batch's changes; affectedSourceKeys falls back to the full halo otherwise
        forgetAffected();
        boolean useCoreHashes=idOnlyStorage()&&idSourceEnabled();
        for(var core:input){
            validateKey(core.key());if(core.minY()!=minY||core.height()!=height||!seen.add(core.key()))throw new IllegalArgumentException("Core identity/duplicate");
            bytes=Math.addExact(bytes,core.estimatedBytes());if(bytes>MAX_BATCH_BYTES)throw new IOException("Encoded core batch exceeds byte bound");
            boolean rejected=rejectedKeys.contains(core.key());
            long packed=core.key().packed();
            if(!rejected&&useCoreHashes&&packed!=LodNodeKey.UNPACKED){
                long rev,prevHash;
                synchronized(knownRevisions){rev=knownRevisions.get(packed);}
                if(rev>0){
                    synchronized(knownCoreHashes){prevHash=knownCoreHashes.get(packed);}
                    long hash=core.fastHash63();if(hash==0L)hash=coreHash63(core.hash());
                    if(prevHash>0&&prevHash==hash){skipped++;continue;}
                }
            }
            var previous=rejected?null:metadata(core.key());
            if(previous!=null&&previous.core&&previous.hash.equals(core.hash()))skipped++;
            else{
                changed.put(core.key(),core);
                if(previous!=null)prevMeta.put(core.key(),previous);
                // Before the stored core is replaced: the centres that actually observe the changed blocks.
                if(NARROW_VIEWS&&previous!=null&&previous.core)narrowViews(core);
            }
        }
        if(changed.isEmpty()){coresReused+=skipped;return Set.of();}
        if(epoch==Long.MAX_VALUE)throw new IOException("Facts revision exhausted");long nextEpoch=epoch+1;
        boolean skipDualWrite=idOnlyStorage()&&idSourceEnabled()&&!ancestorStamps&&prevMeta.isEmpty();
        if(skipDualWrite)for(var key:changed.keySet())if(key.packed()==LodNodeKey.UNPACKED){skipDualWrite=false;break;}
        CoreCounts counts;Set<LodNodeKey> affected;Set<LodNodeKey> writtenStamps;
        if(skipDualWrite){
            affected=affectedSourceKeys(changed.keySet());
            var stamps=new LinkedHashSet<LodNodeKey>();
            for(var key:affected)if(key.level()!=0||changed.containsKey(key)||storedRevision(key)>0)stamps.add(key);
            counts=updateCoreCounts(null,changed.keySet(),true);
            writtenStamps=stamps;
        }else{
            database.enableCoreRecords();
            try(var batch=database.newBatch()){
                var pageDeltas=new LinkedHashMap<String,Long>();var stamps=new LinkedHashSet<LodNodeKey>();
                for(var core:changed.values()){
                    var prev=prevMeta.get(core.key());
                    if(!dev.farfield.lod.ids.IdSource.ENABLED||prev!=null&&!prev.core)
                        for(var hash:previousPageHashes(core.key()))pageDeltas.merge(hash,-1L,Long::sum);
                    // farfield.idSource: content lives in the ID store; a marker keeps the key discoverable by window scans.
                    batch.put(Family.FACTS,sectionKey(core.key()),dev.farfield.lod.ids.IdSource.ENABLED?dev.farfield.lod.ids.IdSource.MARKER:core.record(nextEpoch));
                    boolean air=core.source().hasKnownAirCore();
                    if(air||prev!=null)airProof(batch,core.key(),nextEpoch,air);
                    batch.put(Family.META,revisionKey(core.key()),ByteBuffer.allocate(41).putLong(nextEpoch)
                            .put(HexFormat.of().parseHex(core.hash())).put((byte)CoreSourceCodec.VERSION).array());
                }
                for(var entry:pageDeltas.entrySet()){
                    String hash=entry.getKey();long count=Math.addExact(WorldDatabase.decodeCounter(database.get(Family.META,pageRefKey(hash)),"page references"),entry.getValue());
                    if(count<0)throw new IOException("Inconsistent fact page references");
                    if(count==0){batch.delete(Family.MAPPINGS,pageKey(hash));batch.delete(Family.META,pageRefKey(hash));}
                    else batch.put(Family.META,pageRefKey(hash),counter(count));
                }
                affected=affectedSourceKeys(changed.keySet());
                if(ancestorStamps)addAncestorStamps(affected,stamps);
                else{
                    for(var key:affected)if(key.level()!=0||changed.containsKey(key)||storedRevision(key)>0)stamps.add(key);
                    if(!prevMeta.isEmpty()){
                        var editedTargets=new LinkedHashSet<LodNodeKey>();
                        for(var key:changed.keySet())if(prevMeta.containsKey(key))FactDependencies.section(key.x(),key.y(),key.z(),
                                at->{if(at.originBlockY()>=minY&&(long)at.originBlockY()+16<=(long)minY+height)editedTargets.add(at);});
                        if(!editedTargets.isEmpty())addAncestorStamps(editedTargets,stamps);
                    }
                }
                counts=updateCoreCounts(batch,changed.keySet(),true);
                byte[] revision=counter(nextEpoch);for(var key:stamps)batch.put(Family.META,WorldDatabase.nodeStampKey(key),revision);
                batch.put(Family.META,EPOCH,revision);ownCommit=true;try{batch.commit(true);}finally{ownCommit=false;}
                writtenStamps=stamps;
            }
        }
        epoch=nextEpoch;coresWritten+=changed.size();coresReused+=skipped;savedSections+=changed.size();committedBatches++;
        {var cores=changed;rememberWritten(cores.keySet(),nextEpoch,key->cores.get(key).source().hasKnownAirCore());}
        if(useCoreHashes){
            synchronized(knownCoreHashes){
                for(var core:changed.values()){
                    long packed=core.key().packed();
                    if(packed==LodNodeKey.UNPACKED)continue;
                    long h=core.fastHash63(),hash=h>0L?h:coreHash63(core.hash());
                    if(hash>0){
                        if(knownCoreHashes.size()>=KNOWN_LIMIT){coldAbsentKnown=false;knownCoreHashes.clear();}
                        knownCoreHashes.put(packed,hash);
                    }
                }
            }
        }
        rememberStamps(writtenStamps,nextEpoch);
        if(!dev.farfield.lod.ids.IdSource.ENABLED)for(var core:changed.values())encodedBytes+=core.storedBytes();
        coreSections=counts.sections;coreCompleteColumns=counts.columns;
        changed.keySet().forEach(this::evictCore);rejectedKeys.removeAll(changed.keySet());
        var saved=Set.copyOf(changed.keySet());lastSaved=saved;lastAffected=Collections.unmodifiableSet(affected);return saved;
    }
    /** Advances per-node stamps (used by {@code idFactsLite} when an on-demand coarse node changes). */
    public void bumpNodeStamps(Collection<LodNodeKey> keys)throws IOException{
        ensureOpen();if(keys.isEmpty())return;
        if(epoch==Long.MAX_VALUE)throw new IOException("Facts revision exhausted");
        long nextEpoch=epoch+1;byte[] revision=counter(nextEpoch);
        if(!idOnlyStorage()||!idSourceEnabled()){
            try(var batch=database.newBatch()){
                for(var key:keys)batch.put(Family.META,WorldDatabase.nodeStampKey(key),revision);
                batch.put(Family.META,EPOCH,revision);ownCommit=true;try{batch.commit(false);}finally{ownCommit=false;}
            }
        }
        epoch=nextEpoch;
        rememberStamps(keys,nextEpoch);
    }
    /** All changed facts, newly allocated IDs, revisions and ancestor invalidations commit together. */
    public Set<LodNodeKey> saveBatch(Collection<WorldSectionFacts> facts)throws IOException {
        forgetAffected();
        return saveBatch(facts,null);
    }
    @FunctionalInterface interface CommitMetadata { void write(WorldDatabase.Batch batch)throws IOException; }
    /** Package-local extension: source receipts share the facts WAL transaction, including unchanged content. */
    Set<LodNodeKey> saveBatch(Collection<WorldSectionFacts> facts,CommitMetadata metadata)throws IOException {
        long encodeStarted=dev.farfield.diagnostics.PerformanceMetrics.start();
        ensureOpen();checkPageCache();Objects.requireNonNull(facts);if(facts.size()>MAX_BATCH_SECTIONS)throw new IllegalArgumentException("Facts batch exceeds section limit");
        var requested=new LinkedHashMap<LodNodeKey,WorldSectionFacts>();
        for(var fact:facts){validateKey(fact.key());if(fact.dimensionMinY()!=minY||fact.dimensionHeight()!=height)throw new IllegalArgumentException("Facts dimension mismatch");
            if(requested.putIfAbsent(fact.key(),fact)!=null)throw new IllegalArgumentException("Duplicate facts section in batch");}
        var changed=new LinkedHashMap<LodNodeKey,WorldSectionFacts>();long skipped=0;
        for(var fact:requested.values()){
            var previous=rejectedKeys.contains(fact.key())?null:metadata(fact.key());
            if(previous!=null&&!previous.core&&previous.hash.equals(fact.contentHash()))skipped++;else changed.put(fact.key(),fact);
        }
        if(changed.isEmpty()){
            if(metadata!=null)try(var batch=database.newBatch()){metadata.write(batch);dev.farfield.diagnostics.PerformanceMetrics.end(dev.farfield.diagnostics.PerformanceMetrics.Stage.FACTS_ENCODE,encodeStarted);batch.commit(true);}
            skippedUnchanged+=skipped;return Set.of();
        }
        if(epoch==Long.MAX_VALUE)throw new IOException("Facts revision exhausted");long nextEpoch=epoch+1,totalBytes=0;
        CoreCounts counts=null;Set<LodNodeKey> writtenStamps;
        try(var batch=database.newBatch()){
            var mappings=new MappingBatch(batch);var stamps=new LinkedHashSet<LodNodeKey>();writtenStamps=stamps;
            var pageDeltas=new LinkedHashMap<String,Long>();var stagedPages=new LinkedHashMap<String,FactPage>();
            for(var original:changed.values()){
                var fact=legacyWrite?original:original.asPaged();
                if(!legacyWrite){
                    for(String hash:previousPageHashes(fact.key()))pageDeltas.merge(hash,-1L,Long::sum);
                    for(var page:fact.pages()){
                        String hash=page.contentHash();pageDeltas.merge(hash,1L,Long::sum);
                        if(stagedPages.containsKey(hash)||!rejectedKeys.contains(fact.key())&&(pageCache.containsKey(hash)||database.get(Family.MAPPINGS,pageKey(hash))!=null)){pagesReused++;continue;}
                        var pageBytes=new ByteArrayOutputStream();mappings.reservedFactsBytes=totalBytes;
                        try(var out=new DataOutputStream(pageBytes)){page.write(out,mappings::id);}
                        byte[] raw=pageBytes.toByteArray(),compressed=Zstd.compress(raw,1);
                        byte[] encoded=ByteBuffer.allocate(12+compressed.length).putInt(raw.length).putInt(checksum(raw)).putInt(compressed.length).put(compressed).array();
                        totalBytes+=encoded.length+33;if(totalBytes+mappings.stagedBytes>MAX_BATCH_BYTES)throw new IOException("Facts page batch exceeds byte budget");
                        batch.put(Family.MAPPINGS,pageKey(hash),encoded);stagedPages.put(hash,page);pagesWritten++;
                    }
                }
                mappings.reservedFactsBytes=totalBytes;
                var bytes=new ByteArrayOutputStream(64*1024);
                try(var output=new DataOutputStream(bytes)){if(legacyWrite)fact.writeMapped(output,mappings::id);else fact.writePageManifest(output,mappings::id);}byte[] body=bytes.toByteArray();
                if(body.length>MAX_PAYLOAD_BYTES)throw new IOException("Facts payload exceeds byte limit");
                byte[] compressed;
                try{compressed=Zstd.compress(body,1);}catch(RuntimeException|LinkageError failure){throw new IOException("Cannot compress facts",failure);}
                if(compressed.length<1||compressed.length>MAX_PAYLOAD_BYTES)throw new IOException("Compressed facts exceed byte limit");
                byte[] record=ByteBuffer.allocate(HEADER_BYTES+compressed.length).putInt(MAGIC).putInt(legacyWrite?1:VERSION).putInt(body.length)
                        .putInt(compressed.length).putInt(checksum(body)).putLong(nextEpoch).put(compressed).array();
                totalBytes+=record.length;if(totalBytes+mappings.stagedBytes>MAX_BATCH_BYTES)throw new IOException("Facts and mappings batch exceeds encoded byte budget");
                batch.put(Family.FACTS,sectionKey(fact.key()),record);
                airProof(batch,fact.key(),nextEpoch,fact.hasKnownAirCore());
                batch.put(Family.META,revisionKey(fact.key()),ByteBuffer.allocate(40).putLong(nextEpoch).put(HexFormat.of().parseHex(fact.contentHash())).array());

            }
            addAncestorStamps(affectedSourceKeys(changed.keySet()),stamps);
            for(var entry:pageDeltas.entrySet()){
                String hash=entry.getKey();long count=Math.addExact(WorldDatabase.decodeCounter(database.get(Family.META,pageRefKey(hash)),"page references"),entry.getValue());
                if(count<0)throw new IOException("Inconsistent fact page references");
                if(count==0){batch.delete(Family.MAPPINGS,pageKey(hash));batch.delete(Family.META,pageRefKey(hash));stagedPages.remove(hash);var removed=pageCache.remove(hash);if(removed!=null)pageCacheBytes-=removed.estimatedBytes();}
                else batch.put(Family.META,pageRefKey(hash),counter(count));
                totalBytes+=80;if(totalBytes+mappings.stagedBytes>MAX_BATCH_BYTES)throw new IOException("Facts reference batch exceeds byte budget");
            }
            byte[] revision=counter(nextEpoch);for(var node:stamps)batch.put(Family.META,WorldDatabase.nodeStampKey(node),revision);
            if(database.coreRecordsEnabled())counts=updateCoreCounts(batch,changed.keySet(),false);
            batch.put(Family.META,EPOCH,revision);mappings.finish();if(metadata!=null)metadata.write(batch);
            dev.farfield.diagnostics.PerformanceMetrics.end(dev.farfield.diagnostics.PerformanceMetrics.Stage.FACTS_ENCODE,encodeStarted);
            ownCommit=true;try{batch.commit(true);}finally{ownCommit=false;}stagedPages.forEach(this::cachePage);
        }
        epoch=nextEpoch;savedSections+=changed.size();skippedUnchanged+=skipped;committedBatches++;encodedBytes+=totalBytes;
        {var written=changed;rememberWritten(written.keySet(),nextEpoch,key->written.get(key).hasKnownAirCore());}
        for(var key:changed.keySet()){long p=key.packed();if(p!=LodNodeKey.UNPACKED)remember(knownCoreHashes,p,0L);}
        rememberStamps(writtenStamps,nextEpoch);
        if(counts!=null){coreSections=counts.sections;coreCompleteColumns=counts.columns;}
        rejectedKeys.removeAll(changed.keySet());changed.keySet().forEach(this::evictCore);
        return Collections.unmodifiableSet(new LinkedHashSet<>(changed.keySet()));
    }

    private static byte[] pageKey(String hash){return ByteBuffer.allocate(33).put((byte)'p').put(HexFormat.of().parseHex(hash)).array();}
    private static byte[] pageRefKey(String hash){return ByteBuffer.allocate(33).put((byte)'p').put(HexFormat.of().parseHex(hash)).array();}
    private void checkPageCache(){if(pageCacheVersion!=database.mappingVersion()){pageCache.clear();pageCacheBytes=0;pageCacheVersion=database.mappingVersion();}}
    private void cachePage(String hash,FactPage page){
        checkPageCache();
        var previous=pageCache.put(hash,page);if(previous!=null)pageCacheBytes-=previous.estimatedBytes();pageCacheBytes+=page.estimatedBytes();
        while(pageCacheBytes>PAGE_CACHE_BYTES&&!pageCache.isEmpty())pageCacheBytes-=pageCache.pollFirstEntry().getValue().estimatedBytes();
    }
    private FactPage readPage(String hash)throws IOException{
        checkPageCache();
        var cached=pageCache.get(hash);if(cached!=null){pageReadHits++;return cached;}
        byte[] record=database.get(Family.MAPPINGS,pageKey(hash));
        if(record==null||record.length<13||record.length>MAX_PAYLOAD_BYTES)throw new IOException("Missing or invalid shared fact page");
        var header=ByteBuffer.wrap(record);int length=header.getInt(),crc=header.getInt(),size=header.getInt();
        if(length<1||length>MAX_PAYLOAD_BYTES||size!=record.length-12)throw new IOException("Invalid fact page bounds");
        try{
            byte[] raw=Zstd.decompress(Arrays.copyOfRange(record,12,record.length),length);
            if(checksum(raw)!=crc)throw new IOException("Fact page checksum mismatch");
            try(var in=new DataInputStream(new dev.farfield.lod.UnsyncByteInput(raw))){var page=FactPage.read(in,this::mapping);
                if(in.read()!=-1||!page.contentHash().equals(hash))throw new IOException("Fact page content mismatch");cachePage(hash,page);return page;}
        }catch(IllegalArgumentException|LinkageError error){throw new IOException("Invalid fact page",error);}
    }
    private List<String> previousPageHashes(LodNodeKey key)throws IOException{
        byte[] record=database.get(Family.FACTS,sectionKey(key));if(record==null||dev.farfield.lod.ids.IdSource.marker(record))return List.of();
        // A damaged manifest cannot authorize deletion of any old page. Leave such pages orphaned for offline repair.
        if(rejectedKeys.contains(key))return List.of();
        if(record.length<HEADER_BYTES||ByteBuffer.wrap(record).getInt()!=MAGIC)throw new IOException("Invalid previous facts header");
        var header=ByteBuffer.wrap(record);header.getInt();int version=header.getInt();if(version==1||version==CoreSourceCodec.VERSION)return List.of();
        int length=header.getInt(),size=header.getInt(),crc=header.getInt();
        if(version!=VERSION||length<256||length>MAX_PAYLOAD_BYTES||size!=record.length-HEADER_BYTES)throw new IOException("Invalid previous manifest bounds");
        byte[] raw=Zstd.decompress(Arrays.copyOfRange(record,HEADER_BYTES,record.length),length);
        if(checksum(raw)!=crc)throw new IOException("Invalid previous manifest checksum");
        var result=new ArrayList<String>(8);for(int i=raw.length-256;i<raw.length;i+=32)result.add(HexFormat.of().formatHex(raw,i,i+32));return result;
    }
    /** Verified v1 export to a new destination. The active v2 and retained legacy checkpoint remain untouched. */
    public long exportLegacy(Path destination)throws IOException{
        ensureOpen();if(java.nio.file.Files.exists(destination))throw new IOException("Legacy export requires a new destination");
        long count=0;try(var target=new WorldFactsStorage(destination,minY,height,true)){
            byte[] after=null;
            do{var keys=database.scanKeys(Family.FACTS,new byte[0],after,64);
                var facts=new ArrayList<WorldSectionFacts>();for(byte[] encoded:keys.keys())facts.add(load(fromSectionKey(encoded)).orElseThrow());
                target.saveBatch(facts);for(var fact:facts){if(!target.load(fact.key()).orElseThrow().contentHash().equals(fact.contentHash()))throw new IOException("Legacy export verification failed");count++;}
                if(keys.complete())break;after=keys.nextAfter();
            }while(true);
        }
        java.nio.file.Files.writeString(destination.resolve("facts-export.complete"),Long.toString(count));return count;
    }

    private void reject(LodNodeKey key){
        verifiedRevisions.remove(key);rejectedKeys.remove(key);rejectedKeys.add(key);
        long p=key.packed();if(p!=LodNodeKey.UNPACKED)remember(knownCoreHashes,p,0L);
        if(rejectedKeys.size()>4096)rejectedKeys.removeFirst();
    }
    private SourceMeta metadata(LodNodeKey key)throws IOException {
        long packed=key.packed();
        if(packed!=LodNodeKey.UNPACKED){
            long known;synchronized(knownRevisions){known=knownRevisions.get(packed);}
            if(known==0||known<0&&coldAbsentKnown)return null;
        }
        byte[] bytes=database.get(Family.META,revisionKey(key));if(bytes==null)return null;
        if(bytes.length!=40&&(bytes.length!=41||bytes[40]!=CoreSourceCodec.VERSION))throw new IOException("Invalid source revision metadata");var data=ByteBuffer.wrap(bytes);long revision=data.getLong();
        if(revision<1)throw new IOException("Invalid source revision");byte[] hash=new byte[32];data.get(hash);return new SourceMeta(revision,HexFormat.of().formatHex(hash),bytes.length==41);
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
    public long initialDiskEpoch(){return initialDiskEpoch;}
    /** Snapshot of in-memory L0/coarse stamps and air proofs (for instant warm reload when idOnlyStorage skips disk writes). */
    private static long coreHash63(String hex){
        if(hex==null||hex.length()<16)return 0L;
        return ((Long.parseUnsignedLong(hex,0,16,16)>>>1)|1L);
    }
    public record WarmState(long epoch,long initialDiskEpoch,long coreSections,long coreCompleteColumns,long[] revisions,long[] airProofs,long[] nodeStamps,long[] coreHashes){
        public WarmState(long epoch,long initialDiskEpoch,long coreSections,long coreCompleteColumns,long[] revisions,long[] airProofs,long[] nodeStamps){
            this(epoch,initialDiskEpoch,coreSections,coreCompleteColumns,revisions,airProofs,nodeStamps,new long[0]);
        }
    }
    public WarmState exportWarmState(){return exportWarmState(null);}
    public WarmState exportWarmState(java.util.function.LongPredicate includeHash){
        ensureOpen();
        long[] rev,air,stamps,allHashes;long ep,cs,cc;
        synchronized(knownRevisions){rev=knownRevisions.exportPairs();ep=epoch;cs=coreSections;cc=coreCompleteColumns;}
        synchronized(knownAirProofs){air=knownAirProofs.exportPairs();}
        synchronized(knownNodeStamps){stamps=knownNodeStamps.exportPairs();}
        synchronized(knownCoreHashes){allHashes=knownCoreHashes.exportPairs();}
        long[] hashes;
        if(includeHash==null)hashes=allHashes;
        else{
            hashes=new long[allHashes.length];int out=0;
            for(int i=0;i<allHashes.length;i+=2)if(includeHash.test(allHashes[i])){hashes[out++]=allHashes[i];hashes[out++]=allHashes[i+1];}
            if(out<hashes.length)hashes=Arrays.copyOf(hashes,out);
        }
        return new WarmState(ep,initialDiskEpoch,cs,cc,rev,air,stamps,hashes);
    }
    public void importWarmState(WarmState state){
        ensureOpen();
        if(state==null)return;
        long totalLen=state.revisions().length+(long)state.airProofs().length+state.nodeStamps().length
                +(state.coreHashes()==null?0L:state.coreHashes().length);
        Runnable loadRev=()->{
            synchronized(knownRevisions){
                knownRevisions.importPairs(state.revisions(),false);
                if(state.epoch()>epoch)epoch=state.epoch();
                if(state.coreSections()>coreSections)coreSections=state.coreSections();
                if(state.coreCompleteColumns()>coreCompleteColumns)coreCompleteColumns=state.coreCompleteColumns();
            }
        };
        Runnable loadAir=()->{synchronized(knownAirProofs){knownAirProofs.importPairs(state.airProofs(),false);}};
        Runnable loadStamps=()->{synchronized(knownNodeStamps){knownNodeStamps.importPairs(state.nodeStamps(),false);}};
        Runnable loadHashes=()->{
            if(state.coreHashes()!=null&&state.coreHashes().length>0){
                synchronized(knownCoreHashes){knownCoreHashes.importPairs(state.coreHashes(),false);}
            }
        };
        if(totalLen>=262_144L){
            var fAir=java.util.concurrent.CompletableFuture.runAsync(loadAir);
            var fStamps=java.util.concurrent.CompletableFuture.runAsync(loadStamps);
            var fHashes=java.util.concurrent.CompletableFuture.runAsync(loadHashes);
            try{
                loadRev.run();
                fAir.join();
                fStamps.join();
                fHashes.join();
            }finally{
                fAir.handle((v,e)->null).join();
                fStamps.handle((v,e)->null).join();
                fHashes.handle((v,e)->null).join();
            }
            return;
        }
        loadRev.run();
        loadAir.run();
        loadStamps.run();
        loadHashes.run();
    }
    /** Fast in-memory check without RocksDB fallback. */
    public boolean hasInMemoryKnownAirProof(LodNodeKey key){
        return hasInMemoryKnownAirProof(key.packed());
    }
    /** Fast in-memory check by packed L0 key without allocating {@link LodNodeKey}. */
    public boolean hasInMemoryKnownAirProof(long packed){
        if(packed==LodNodeKey.UNPACKED)return false;
        synchronized(knownAirProofs){return knownAirProofs.get(packed)>0;}
    }
    /** 8-bit in-memory known-air mask across the 2x2x2 L0 group starting at {@code (ox, oy, oz)}. */
    public int inMemoryKnownAirMask(int ox,int oy,int oz){
        int mask=0;
        synchronized(knownAirProofs){
            for(int o=0;o<8;o++){
                long packed=LodNodeKey.pack(0,ox+(o&1),oy+((o>>>1)&1),oz+((o>>>2)&1));
                if(packed!=LodNodeKey.UNPACKED&&knownAirProofs.get(packed)>0)mask|=1<<o;
            }
        }
        return mask;
    }
    /** 24-bit in-memory known-air mask for the 24 outer face-adjacent L0 neighbours around group {@code (ox, oy, oz)}. */
    public int inMemoryKnownAirFaceNeighboursMask(int ox,int oy,int oz){
        int mask=0;
        synchronized(knownAirProofs){
            for(int f=0;f<6;f++){
                for(int b=0;b<2;b++){
                    for(int a=0;a<2;a++){
                        int nx=f==0?ox-1:f==1?ox+2:ox+a;
                        int ny=f==2?oy-1:f==3?oy+2:oy+(f<2?a:b);
                        int nz=f==4?oz-1:f==5?oz+2:oz+b;
                        long packed=LodNodeKey.pack(0,nx,ny,nz);
                        if(packed!=LodNodeKey.UNPACKED&&knownAirProofs.get(packed)>0){
                            mask|=1<<dev.farfield.lod.ids.IdSectionStore.faceNeighbourBit(f,a,b);
                        }
                    }
                }
            }
        }
        return mask;
    }
    /** Batch in-memory known-air check under a single {@code knownAirProofs} lock acquisition. */
    public boolean[] inMemoryKnownAirFlags(List<LodNodeKey> keys){
        boolean[] flags=new boolean[keys.size()];
        synchronized(knownAirProofs){
            for(int i=0;i<flags.length;i++){
                long packed=keys.get(i).packed();
                flags[i]=packed!=LodNodeKey.UNPACKED&&knownAirProofs.get(packed)>0;
            }
        }
        return flags;
    }
    public Map<String,Long> storageStats(){var stats=new LinkedHashMap<String,Long>(Map.of("savedSections",savedSections,"skippedUnchanged",skippedUnchanged,"committedBatches",committedBatches,"encodedBytes",encodedBytes,"factPagesWritten",pagesWritten,"factPagesReused",pagesReused,"factPageReadHits",pageReadHits,"factPageCacheBytes",pageCacheBytes));stats.put("coresWritten",coresWritten);stats.put("coresReused",coresReused);stats.put("coreReadHits",coreReadHits);stats.put("corePrefetches",prefetchedCores);stats.put("coreCacheBytes",coreCacheBytes);stats.put("coreStoredSections",coreSections);stats.put("coreCompleteColumns",coreCompleteColumns);return stats;}
    public void flush()throws IOException{ensureOpen();database.flush();}
    @Override public void close()throws IOException{if(closed)return;for(var scan:List.copyOf(scans))scan.close();closed=true;pageCache.clear();pageCacheBytes=0;coreCache.clear();coreCacheBytes=0;verifiedRevisions.clear();coreColumnBits.clear();database.close();}
    private void validateKey(LodNodeKey key){Objects.requireNonNull(key);if(key.level()!=0||key.originBlockY()<minY||(long)key.originBlockY()+16>(long)minY+height)throw new IllegalArgumentException("Facts key outside dimension");}
    private void ensureOpen(){if(closed)throw new IllegalStateException("Facts storage is closed");}
    private static byte[] ascii(String value){return value.getBytes(StandardCharsets.US_ASCII);}
    private static byte[] counter(long value){return ByteBuffer.allocate(8).putLong(value).array();}
    private static int checksum(byte[] value){var crc=new CRC32C();crc.update(value,0,value.length);return(int)crc.getValue();}
    public WindowScan openWindowScan(StreamingWindow window){return openWindowScan(window,true);}
    /**
     * With {@code retainKeys} false the scan only reports each page ({@link WindowScan#batchKeys}); it keeps no
     * window-priority set of every key seen (inserting into it was most of a page's cost) and {@link WindowScan#keys}
     * is unavailable.
     */
    public WindowScan openWindowScan(StreamingWindow window,boolean retainKeys){ensureOpen();var scan=new WindowScan(window,retainKeys);scans.add(scan);return scan;}
    public WindowScan scanWindow(StreamingWindow window){return openWindowScan(window);}

    public final class WindowScan implements AutoCloseable {
        private final StreamingWindow window;
        private final int maxGroupX;
        private boolean done;
        private byte[] after;
        private final Set<LodNodeKey> batch=new LinkedHashSet<>();
        private final TreeSet<LodNodeKey> keys;
        private long scanned,omitted;
        private WindowScan(StreamingWindow window,boolean retainKeys){
            this.window=Objects.requireNonNull(window);
            if(window.minY()!=minY||window.height()!=height||window.distanceChunks()<1||window.distanceChunks()>2048)
                throw new IllegalArgumentException("Facts scan window dimension/radius mismatch");
            double radius=(window.distanceChunks()+16)*16.0;
            int minGroupX=groupCoordinate(window.x()-radius);maxGroupX=groupCoordinate(window.x()+radius);
            // Facts are ordered by group X/Z/Y. Seek to the first X stripe, then inspect only
            // physical keys. Enumerating every possible empty group delayed large-window
            // discovery by minutes even when only a few thousand source records existed.
            after=ByteBuffer.allocate(4).putInt(minGroupX^Integer.MIN_VALUE).array();
            keys=retainKeys?new TreeSet<>(window.priority()):null;
        }
        private int groupCoordinate(double block){return (int)Math.max(-8388608,Math.min(8388607,Math.floor(block/256)));}
        public boolean advance(int budget)throws IOException {
            ensureOpen();if(budget<1||budget>4096)throw new IllegalArgumentException("Invalid facts scan budget");
            batch.clear();if(done)return true;
            var page=database.scanKeys(Family.FACTS,new byte[0],after,budget);
            for(byte[] value:page.keys()){
                LodNodeKey key=fromSectionKey(value);
                if(Math.floorDiv(key.x(),16)>maxGroupX){done=true;break;}
                scanned++;validateKey(key);if(!window.includes(key))continue;
                batch.add(key);
                if(keys!=null){keys.add(key);if(keys.size()>StreamingWindow.MAX_KNOWN_NODES){keys.pollLast();omitted++;}}
            }
            after=page.nextAfter();done|=page.complete();return done;
        }
        public Set<LodNodeKey> batchKeys(){return Set.copyOf(batch);}
        public Set<LodNodeKey> keys(){if(keys==null)throw new IllegalStateException("Scan opened without retained keys");return Set.copyOf(keys);}
        public long scannedFiles(){return scanned;}
        public long omittedNodes(){return omitted;}
        public boolean complete(){return done;}
        @Override public void close(){done=true;scans.remove(this);}
    }
}
