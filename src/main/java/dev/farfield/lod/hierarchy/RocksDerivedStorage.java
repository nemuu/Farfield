package dev.farfield.lod.hierarchy;

import dev.farfield.lod.TileStorage;
import dev.farfield.lod.VoxelTile;
import dev.farfield.lod.storage.WorldDatabase;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.*;

/** Resource-specific derived records in the world's shared database. All calls have one I/O owner. */
public final class RocksDerivedStorage implements AutoCloseable {
    public static final int BAKER_SCHEMA = 9;
    private static final int MAGIC = 0x46464442, HEADER = 16, MAX_PAYLOAD = 32 * 1024 * 1024;
    private final Path ownedRoot;
    private final byte[] prefix;
    private final String resource;
    private WorldDatabase database;
    private boolean closed;
    private long loads, commits, reads, writes, staleRecords,emptyReads,emptyWrites;
    private long revision = -1;
    /** Logical damage to this disposable record, distinct from failures reading the database/WAL. */
    public static final class CorruptRecordException extends IOException {
        private CorruptRecordException(String message,Throwable cause){super(message,cause);}
        private CorruptRecordException(String message){super(message);}
    }

    public RocksDerivedStorage(WorldDatabase database, String resource) {
        this.database = Objects.requireNonNull(database); ownedRoot = null;this.resource=resource; prefix = prefix(resource);
    }
    RocksDerivedStorage(Path root) { ownedRoot = root.toAbsolutePath().normalize();resource="fixture"; prefix = prefix(resource); }
    RocksDerivedStorage previewStore()throws IOException{return new RocksDerivedStorage(db(),resource+"/seed-preview-v1");}
    private static byte[] claimKey(LodNodeKey key,boolean subtree){return ByteBuffer.allocate(18).putInt(0x50525641).put((byte)(subtree?1:0)).put(WorldDatabase.nodeKey(key)).array();}
    void claimReal(Collection<LodNodeKey> keys)throws IOException{
        var parents=new HashSet<LodNodeKey>();try(var batch=db().newBatch()){
            for(var key:keys){batch.put(WorldDatabase.Family.META,claimKey(key,false),new byte[]{1});
                for(var parent=key;;parent=parent.parent()){parents.add(parent);if(parent.level()==HierarchyStorage.DEFAULT_MAX_LEVEL)break;}}
            for(var parent:parents)batch.put(WorldDatabase.Family.META,claimKey(parent,true),new byte[]{1});
            if(!keys.isEmpty())batch.commit(false);
        }
    }
    /** A real record at this node or an ancestor: real terrain covers the whole node. */
    boolean realCovers(LodNodeKey key)throws IOException{
        for(var node=key;;node=node.parent()){
            if(contains(node))return true;
            if(node.level()==HierarchyStorage.DEFAULT_MAX_LEVEL)return false;
        }
    }
    /** Facts stamps persist after eviction. Coarse claims additionally protect their descendants. */
    boolean realClaimed(LodNodeKey key)throws IOException{
        if(nodeStamp(key)>0||db().get(WorldDatabase.Family.META,claimKey(key,true))!=null)return true;
        for(var node=key;;node=node.parent()){
            if(db().get(WorldDatabase.Family.META,claimKey(node,false))!=null||contains(node))return true;
            if(node.level()==HierarchyStorage.DEFAULT_MAX_LEVEL)break;
        }
        // Migration: old coarse records predate claims. Seek within the subtree, never scan all terrain.
        for(int level=key.level()-1;level>=0;level--){
            int shift=key.level()-level,minX=key.x()<<shift,maxX=((key.x()+1)<<shift)-1;
            int minY=key.y()<<shift,maxY=((key.y()+1)<<shift)-1,minZ=key.z()<<shift,maxZ=((key.z()+1)<<shift)-1;
            byte[] p=levelPrefix(level),after=before(p,minX,minY,minZ);
            for(int attempts=0;attempts<128;attempts++){
                var page=scanKeys(p,after,1);if(page.keys().isEmpty())break;
                var encoded=page.keys().getFirst();var node=node(encoded);if(node.x()>maxX)break;
                if(attempts==127)return true; // Bounded migration must fail closed, including coordinate jumps.
                if(node.y()<minY){after=before(p,node.x(),minY,minZ);continue;}
                if(node.y()>maxY){after=before(p,node.x()+1,minY,minZ);continue;}
                if(node.z()<minZ){after=before(p,node.x(),node.y(),minZ);continue;}
                if(node.z()>maxZ){after=before(p,node.x(),node.y()+1,minZ);continue;}
                if(contains(node))return true;after=encoded;
            }
        }
        return false;
    }
    private static byte[] before(byte[] p,int x,int y,int z){return ByteBuffer.allocate(p.length+12).put(p).putInt(x^Integer.MIN_VALUE).putInt(y^Integer.MIN_VALUE).putInt((z-1)^Integer.MIN_VALUE).array();}
    private static byte[] prefix(String resource) {
        byte[] name = Objects.requireNonNull(resource).getBytes(StandardCharsets.UTF_8);
        if (name.length == 0 || name.length > 4096) throw new IllegalArgumentException("Invalid resource identity");
        return ByteBuffer.allocate(8 + name.length).putInt(BAKER_SCHEMA).putInt(name.length).put(name).array();
    }
    private WorldDatabase db() throws IOException {
        if (closed) throw new IOException("Derived storage is closed");
        if (database == null) database = new WorldDatabase(ownedRoot);
        return database;
    }
    public Path directory() { return database == null ? ownedRoot.resolve(WorldDatabase.NAMESPACE) : database.directory(); }
    public long nodeStamp(LodNodeKey key) throws IOException { return db().nodeStamp(key); }
    byte[] key(LodNodeKey key) {
        byte[] node = WorldDatabase.nodeKey(key);
        return ByteBuffer.allocate(prefix.length + node.length).put(prefix).put(node).array();
    }
    byte[] levelPrefix(int level) { return ByteBuffer.allocate(prefix.length + 1).put(prefix).put((byte) level).array(); }
    private byte[] emptyKey(LodNodeKey key){return ByteBuffer.allocate(prefix.length+14).put((byte)'e').put(key(key)).array();}
    public boolean isKnownEmpty(LodNodeKey key)throws IOException{
        byte[] flag=db().get(WorldDatabase.Family.META,emptyKey(key));
        return flag!=null&&flag.length==1&&flag[0]==1&&contains(key);
    }
    private byte[] stampKey(LodNodeKey key) { byte[] recordKey=key(key); return ByteBuffer.allocate(recordKey.length+1).put((byte)'d').put(recordKey).array(); }
    private byte[] contentKey(LodNodeKey key){return ByteBuffer.allocate(prefix.length+14).put((byte)'v').put(key(key)).array();}
    public long contentVersion(LodNodeKey key)throws IOException{
        byte[] value=db().get(WorldDatabase.Family.META,contentKey(key));
        if(value!=null)return WorldDatabase.decodeCounter(value,"derived node version");
        // Lazily pin old-format nodes once; unrelated future commits must not invalidate their geometry.
        long version=revision();try(var batch=db().newBatch()){batch.put(WorldDatabase.Family.META,contentKey(key),ByteBuffer.allocate(8).putLong(version).array());batch.commit(false);}return version;
    }
    /** Conflict proof for actual records. An unknown node neither pins a global revision nor writes metadata. */
    public long existingVersion(LodNodeKey key)throws IOException{
        byte[] value=db().get(WorldDatabase.Family.META,contentKey(key));
        if(value!=null)return WorldDatabase.decodeCounter(value,"derived node version");
        return db().get(WorldDatabase.Family.META,stampKey(key))==null?-1:contentVersion(key);
    }
    private byte[] revisionKey() { return ByteBuffer.allocate(prefix.length+1).put((byte)'r').put(prefix).array(); }
    private byte[] remoteKey(LodNodeKey key){return ByteBuffer.allocate(prefix.length+14).put((byte)'h').put(key(key)).array();}
    public record RemoteReceipt(String source,long revision,String hash){}
    RemoteReceipt remoteReceipt(LodNodeKey key)throws IOException{
        byte[] value=db().get(WorldDatabase.Family.META,remoteKey(key));if(value==null)return null;
        try(var in=new java.io.DataInputStream(new java.io.ByteArrayInputStream(value))){
            String source=in.readUTF();long revision=in.readLong();String hash=in.readUTF();
            if(revision<1||!hash.matches("[0-9a-f]{64}")||in.read()!=-1)throw new IOException("Invalid remote coarse receipt");
            return new RemoteReceipt(source,revision,hash);
        }
    }
    public long revision() throws IOException {
        if(revision<0)revision=WorldDatabase.decodeCounter(db().get(WorldDatabase.Family.META,revisionKey()),"derived resource revision");
        return revision;
    }
    LodNodeKey node(byte[] key) throws IOException {
        if (key.length != prefix.length + 13) throw new IOException("Invalid derived node key");
        return WorldDatabase.nodeFromKey(Arrays.copyOfRange(key, prefix.length, key.length));
    }
    /** Warms the stamp, node-stamp and remote-receipt reads contains() and remoteReceipt() make for these nodes. */
    void prefetchProbes(Collection<LodNodeKey> nodes) throws IOException {
        if(nodes.isEmpty())return;
        var keys=new ArrayList<byte[]>(nodes.size()*3);
        for(var node:nodes){keys.add(stampKey(node));keys.add(WorldDatabase.nodeStampKey(node));keys.add(remoteKey(node));}
        db().prefetchMetadata(keys);
    }
    /** Warms what a cache-stamp check reads: contains(), contentVersion(), and the parent probes contains() schedules. */
    void prefetchStamps(Collection<LodNodeKey> nodes,int maxLevel) throws IOException {
        if(nodes.isEmpty())return;
        var keys=new ArrayList<byte[]>(nodes.size()*7);
        for(var node:nodes){
            keys.add(stampKey(node));keys.add(WorldDatabase.nodeStampKey(node));keys.add(remoteKey(node));keys.add(contentKey(node));
            if(node.level()<maxLevel){var parent=node.parent();keys.add(stampKey(parent));keys.add(WorldDatabase.nodeStampKey(parent));keys.add(remoteKey(parent));}
        }
        db().prefetchMetadata(keys);
    }
    /** Warms the empty-flag, stamp, node-stamp and content-version reads a node load makes. */
    void prefetchLoads(Collection<LodNodeKey> nodes) throws IOException {
        if(nodes.isEmpty())return;
        var keys=new ArrayList<byte[]>(nodes.size()*4);
        for(var node:nodes){keys.add(emptyKey(node));keys.add(stampKey(node));keys.add(WorldDatabase.nodeStampKey(node));keys.add(contentKey(node));}
        db().prefetchMetadata(keys);
    }
    WorldDatabase.KeyPage scanKeys(byte[] scanPrefix, byte[] after, int budget) throws IOException {
        return db().scanKeys(WorldDatabase.Family.DERIVED, scanPrefix, after, budget);
    }
    private byte[] currentRecord(LodNodeKey key,boolean retainedCoverage) throws IOException {
        byte[] record = db().get(WorldDatabase.Family.DERIVED, key(key)); reads++;
        if (record == null) return null;
        if (record.length < HEADER || record.length > HEADER + MAX_PAYLOAD) throw new CorruptRecordException("Invalid derived record size");
        var header = ByteBuffer.wrap(record);
        if (header.getInt() != MAGIC) throw new CorruptRecordException("Invalid derived record header");
        long stamp = header.getLong(); int length = header.getInt();
        if (stamp < 0 || length != record.length - HEADER) throw new CorruptRecordException("Invalid derived record bounds");
        if (stamp != nodeStamp(key)&&!retainedCoverage) { staleRecords++; return null; }
        return record;
    }
    public boolean contains(LodNodeKey key) throws IOException {
        byte[] stamp = db().get(WorldDatabase.Family.META, stampKey(key)); reads++;
        if(stamp==null)return false;
        long stored;
        try{stored=WorldDatabase.decodeCounter(stamp,"derived stamp");}
        catch(IOException invalid){throw new CorruptRecordException("Invalid derived stamp",invalid);}
        if(stored!=nodeStamp(key)){staleRecords++;return false;}
        return true;
    }
    public Optional<VoxelTile> load(LodNodeKey key) throws IOException {
        return load(key,false);
    }
    /** Records that do not derive from facts (seed estimates): a written record stays current when facts below change. */
    Optional<VoxelTile> loadUnstamped(LodNodeKey key)throws IOException{return load(key,true);}
    boolean containsUnstamped(LodNodeKey key)throws IOException{reads++;return db().get(WorldDatabase.Family.META,stampKey(key))!=null;}
    /** Only a previously validated, same-session remote fallback may outlive local fact stamps. */
    Optional<VoxelTile> loadRetainedCoverage(LodNodeKey key)throws IOException{
        return key.level()>0&&remoteReceipt(key)!=null?load(key,true):Optional.empty();
    }
    private Optional<VoxelTile> load(LodNodeKey key,boolean retainedCoverage)throws IOException{
        byte[] record=readRecord(key,retainedCoverage);
        return record==null?Optional.empty():Optional.of(decodeRecord(key,record));
    }
    /** Owner: every read and check load() makes, short of decoding the payload. Null where load() is empty. */
    byte[] readRecord(LodNodeKey key,boolean retainedCoverage)throws IOException{
        byte[] record = currentRecord(key,retainedCoverage); if (record == null) return null;
        loads++;if(record.length==HEADER)emptyReads++;
        return record;
    }
    /** As loadRetainedCoverage(), short of decoding the payload. */
    byte[] readRetainedCoverageRecord(LodNodeKey key)throws IOException{
        return key.level()>0&&remoteReceipt(key)!=null?readRecord(key,true):null;
    }
    /** Any thread: the payload of a record readRecord() returned. Touches no storage state. */
    static VoxelTile decodeRecord(LodNodeKey key,byte[] record)throws CorruptRecordException{
        if(record.length==HEADER)return VoxelTile.emptyBrick(key.originChunkX(),key.originChunkZ(),key.originBlockY(),1<<key.level());
        try {
            VoxelTile tile = TileStorage.decodeZstd(record, HEADER, record.length - HEADER, key.originChunkX(), key.originChunkZ());
            RegionPyramid.validate(key, tile);return tile;
        }catch(IOException|IllegalArgumentException invalid){throw new CorruptRecordException("Invalid derived payload for "+key,invalid);}
    }
    /**
     * farfield.parallelDerivedEncode (default on): a transaction's payloads are encoded on helper threads while the
     * owner encodes one itself. Encoding ran serially on the storage owner, about a quarter of that saturated thread.
     */
    private static final boolean PARALLEL_ENCODE=dev.farfield.client.ExecutionDefaults.enabled("farfield.parallelDerivedEncode");
    private static final java.util.concurrent.ExecutorService ENCODERS=PARALLEL_ENCODE?java.util.concurrent.Executors.newFixedThreadPool(
            Math.clamp(Runtime.getRuntime().availableProcessors()/4,2,4),r->{var t=new Thread(r,"FarField derived encode");t.setDaemon(true);return t;}):null;
    private static Map<LodNodeKey,byte[]> encode(Map<LodNodeKey,VoxelTile> updates)throws IOException{
        var payloads=new HashMap<LodNodeKey,byte[]>(updates.size()*2);
        if(!PARALLEL_ENCODE||updates.size()<2){for(var entry:updates.entrySet())payloads.put(entry.getKey(),encodeOne(entry.getKey(),entry.getValue()));return payloads;}
        var futures=new LinkedHashMap<LodNodeKey,java.util.concurrent.Future<byte[]>>();Map.Entry<LodNodeKey,VoxelTile> own=null;
        for(var entry:updates.entrySet()){
            if(own==null){own=entry;continue;}
            futures.put(entry.getKey(),ENCODERS.submit(()->encodeOne(entry.getKey(),entry.getValue())));
        }
        try{
            payloads.put(own.getKey(),encodeOne(own.getKey(),own.getValue()));
            for(var future:futures.entrySet())payloads.put(future.getKey(),future.getValue().get());
        }catch(java.util.concurrent.ExecutionException failure){
            futures.values().forEach(f->f.cancel(false));
            if(failure.getCause() instanceof IOException io)throw io;
            if(failure.getCause() instanceof RuntimeException runtime)throw runtime;
            throw new IOException("Derived encode failed",failure.getCause());
        }catch(InterruptedException interrupted){
            futures.values().forEach(f->f.cancel(false));Thread.currentThread().interrupt();throw new java.io.InterruptedIOException("Derived encode interrupted");
        }
        return payloads;
    }
    private static byte[] encodeOne(LodNodeKey key,VoxelTile tile)throws IOException{
        RegionPyramid.validate(key,tile);
        if(tile.isKnownEmpty())return new byte[0]; // Stamp-only record; namespace 8 distinguishes this format.
        long started=dev.farfield.diagnostics.PerformanceMetrics.start();byte[] payload;
        try{payload=TileStorage.encodeZstd(tile);}
        finally{dev.farfield.diagnostics.PerformanceMetrics.end(dev.farfield.diagnostics.PerformanceMetrics.Stage.DERIVED_ENCODE,started);}
        if (payload.length > MAX_PAYLOAD) throw new IOException("Derived payload exceeds its byte limit");
        return payload;
    }
    /** Encode the whole transaction before committing. No leaf/ancestor subset becomes visible. */
    public void commit(Map<LodNodeKey,VoxelTile> updates, Set<LodNodeKey> deletions) throws IOException {
        commit(updates,deletions,null);
    }
    static final class EncodedUpdate {
        final Map<LodNodeKey,VoxelTile> updates;
        final Map<LodNodeKey,byte[]> payloads;
        EncodedUpdate(Map<LodNodeKey,VoxelTile> updates,Map<LodNodeKey,byte[]> payloads){this.updates=updates;this.payloads=payloads;}
        long bytes(){long bytes=0;for(var payload:payloads.values())bytes+=payload.length;return bytes;}
    }
    /** Pure work on immutable tiles; no database, revisions or owner caches are accessed. */
    static EncodedUpdate encodeUpdate(Map<LodNodeKey,VoxelTile> updates)throws IOException{
        var snapshot=Map.copyOf(updates);return new EncodedUpdate(snapshot,encode(snapshot));
    }
    void commit(Map<LodNodeKey,VoxelTile> updates,Set<LodNodeKey> deletions,RemoteReceipt remote)throws IOException{
        commitEncoded(encodeUpdate(updates),deletions,remote);
    }
    void commitEncoded(EncodedUpdate encoded,Set<LodNodeKey> deletions,RemoteReceipt remote)throws IOException{
        var updates=encoded.updates;
        if (updates.isEmpty() && deletions.isEmpty()) return;
        long nextRevision=Math.addExact(revision(),1);
        var payloads=encoded.payloads;
        try (var batch = db().newBatch()) {
            for (var entry : updates.entrySet()) {
                byte[] payload=payloads.get(entry.getKey());
                long stamp=nodeStamp(entry.getKey());
                byte[] record = ByteBuffer.allocate(HEADER + payload.length).putInt(MAGIC)
                        .putLong(stamp).putInt(payload.length).put(payload).array();
                batch.put(WorldDatabase.Family.DERIVED, key(entry.getKey()), record);
                if(entry.getValue().isKnownEmpty())batch.put(WorldDatabase.Family.META,emptyKey(entry.getKey()),new byte[]{1});
                else batch.delete(WorldDatabase.Family.META,emptyKey(entry.getKey()));
                batch.put(WorldDatabase.Family.META,contentKey(entry.getKey()),ByteBuffer.allocate(8).putLong(nextRevision).array());
                batch.put(WorldDatabase.Family.META,stampKey(entry.getKey()),ByteBuffer.allocate(8).putLong(stamp).array());
                if(remote==null)batch.delete(WorldDatabase.Family.META,remoteKey(entry.getKey()));
                else{
                    var bytes=new java.io.ByteArrayOutputStream();try(var out=new java.io.DataOutputStream(bytes)){out.writeUTF(remote.source);out.writeLong(remote.revision);out.writeUTF(remote.hash);}
                    batch.put(WorldDatabase.Family.META,remoteKey(entry.getKey()),bytes.toByteArray());
                }
            }
            for (var key : deletions) if (!updates.containsKey(key)) {
                batch.delete(WorldDatabase.Family.META,emptyKey(key));
                batch.delete(WorldDatabase.Family.DERIVED, key(key));batch.delete(WorldDatabase.Family.META,stampKey(key));batch.delete(WorldDatabase.Family.META,contentKey(key));
                batch.delete(WorldDatabase.Family.META,remoteKey(key));
            }
            batch.put(WorldDatabase.Family.META,revisionKey(),ByteBuffer.allocate(8).putLong(nextRevision).array());
            // WAL is enabled; the owner's periodic/retirement flush supplies the durability boundary.
            batch.commit(false);revision=nextRevision; commits++; writes += updates.size();
            emptyWrites+=updates.values().stream().filter(VoxelTile::isKnownEmpty).count();
        }
    }
    public Set<LodNodeKey> listKeys() throws IOException {
        var result = new HashSet<LodNodeKey>(); byte[] after = null;
        do {
            var page = scanKeys(prefix, after, 1024);
            for (byte[] key : page.keys()) { var node = node(key); if (contains(node)) result.add(node); }
            if (page.complete()) break; after = page.nextAfter();
        } while (true);
        return result;
    }
    public long payloadLoads() { return loads; }
    public void clearResource() throws IOException {
        byte[] after=null;
        do {
            var page=scanKeys(prefix,after,1024);
            try(var batch=db().newBatch()){
                for(byte[] encoded:page.keys()){
                    batch.delete(WorldDatabase.Family.DERIVED,encoded);
                    batch.delete(WorldDatabase.Family.META,stampKey(node(encoded)));batch.delete(WorldDatabase.Family.META,contentKey(node(encoded)));
                    batch.delete(WorldDatabase.Family.META,remoteKey(node(encoded)));
                }
                if(!page.keys().isEmpty()){
                    long nextRevision=Math.addExact(revision(),1);
                    batch.put(WorldDatabase.Family.META,revisionKey(),ByteBuffer.allocate(8).putLong(nextRevision).array());
                    batch.commit(false);revision=nextRevision;
                }
            }
            if(page.complete())break;after=page.nextAfter();
        }while(true);
        db().flush();
    }
    public long committedBatches() { return commits; }
    public Map<String,Long> stats() {
        var result = new LinkedHashMap<String,Long>();
        result.put("databaseBatches", commits); result.put("derivedRecordsWritten", writes);
        result.put("derivedRecordReads", reads); result.put("derivedStaleRecords", staleRecords); result.put("storageReads", loads);
        result.put("derivedEmptyReads",emptyReads);result.put("derivedEmptyWrites",emptyWrites);
        return result;
    }
    public void flush() throws IOException { if (database != null) database.flush(); }
    @Override public void close() throws IOException {
        if (closed) return; closed = true;
        if (database != null && ownedRoot != null) database.close();
    }
}
