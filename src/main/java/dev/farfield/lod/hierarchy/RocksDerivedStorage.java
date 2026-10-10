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
    public static final int BAKER_SCHEMA = 2;
    private static final int MAGIC = 0x46464442, HEADER = 16, MAX_PAYLOAD = 32 * 1024 * 1024;
    private final Path ownedRoot;
    private final byte[] prefix;
    private WorldDatabase database;
    private boolean closed;
    private long loads, commits, reads, writes, staleRecords;
    private long revision = -1;
    /** Logical damage to this disposable record, distinct from failures reading the database/WAL. */
    public static final class CorruptRecordException extends IOException {
        private CorruptRecordException(String message,Throwable cause){super(message,cause);}
        private CorruptRecordException(String message){super(message);}
    }

    public RocksDerivedStorage(WorldDatabase database, String resource) {
        this.database = Objects.requireNonNull(database); ownedRoot = null; prefix = prefix(resource);
    }
    RocksDerivedStorage(Path root) { ownedRoot = root.toAbsolutePath().normalize(); prefix = prefix("fixture"); }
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
    public Path directory() { return database == null ? ownedRoot.resolve("world-db-v1") : database.directory(); }
    public long nodeStamp(LodNodeKey key) throws IOException { return db().nodeStamp(key); }
    byte[] key(LodNodeKey key) {
        byte[] node = WorldDatabase.nodeKey(key);
        return ByteBuffer.allocate(prefix.length + node.length).put(prefix).put(node).array();
    }
    byte[] levelPrefix(int level) { return ByteBuffer.allocate(prefix.length + 1).put(prefix).put((byte) level).array(); }
    private byte[] stampKey(LodNodeKey key) { byte[] recordKey=key(key); return ByteBuffer.allocate(recordKey.length+1).put((byte)'d').put(recordKey).array(); }
    private byte[] revisionKey() { return ByteBuffer.allocate(prefix.length+1).put((byte)'r').put(prefix).array(); }
    public long revision() throws IOException {
        if(revision<0)revision=WorldDatabase.decodeCounter(db().get(WorldDatabase.Family.META,revisionKey()),"derived resource revision");
        return revision;
    }
    LodNodeKey node(byte[] key) throws IOException {
        if (key.length != prefix.length + 13) throw new IOException("Invalid derived node key");
        return WorldDatabase.nodeFromKey(Arrays.copyOfRange(key, prefix.length, key.length));
    }
    WorldDatabase.KeyPage scanKeys(byte[] scanPrefix, byte[] after, int budget) throws IOException {
        return db().scanKeys(WorldDatabase.Family.DERIVED, scanPrefix, after, budget);
    }
    private byte[] currentRecord(LodNodeKey key) throws IOException {
        byte[] record = db().get(WorldDatabase.Family.DERIVED, key(key)); reads++;
        if (record == null) return null;
        if (record.length < HEADER || record.length > HEADER + MAX_PAYLOAD) throw new CorruptRecordException("Invalid derived record size");
        var header = ByteBuffer.wrap(record);
        if (header.getInt() != MAGIC) throw new CorruptRecordException("Invalid derived record header");
        long stamp = header.getLong(); int length = header.getInt();
        if (stamp < 0 || length != record.length - HEADER) throw new CorruptRecordException("Invalid derived record bounds");
        if (stamp != nodeStamp(key)) { staleRecords++; return null; }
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
        byte[] record = currentRecord(key); if (record == null) return Optional.empty();
        loads++;
        try {
            VoxelTile tile = TileStorage.decodeZstd(Arrays.copyOfRange(record, HEADER, record.length), key.originChunkX(), key.originChunkZ());
            RegionPyramid.validate(key, tile);return Optional.of(tile);
        }catch(IOException|IllegalArgumentException invalid){throw new CorruptRecordException("Invalid derived payload for "+key,invalid);}
    }
    /** Encode the whole transaction before committing. No leaf/ancestor subset becomes visible. */
    public void commit(Map<LodNodeKey,VoxelTile> updates, Set<LodNodeKey> deletions) throws IOException {
        if (updates.isEmpty() && deletions.isEmpty()) return;
        long nextRevision=Math.addExact(revision(),1);
        try (var batch = db().newBatch()) {
            for (var entry : updates.entrySet()) {
                RegionPyramid.validate(entry.getKey(), entry.getValue());
                byte[] payload = TileStorage.encodeZstd(entry.getValue());
                if (payload.length > MAX_PAYLOAD) throw new IOException("Derived payload exceeds its byte limit");
                long stamp=nodeStamp(entry.getKey());
                byte[] record = ByteBuffer.allocate(HEADER + payload.length).putInt(MAGIC)
                        .putLong(stamp).putInt(payload.length).put(payload).array();
                batch.put(WorldDatabase.Family.DERIVED, key(entry.getKey()), record);
                batch.put(WorldDatabase.Family.META,stampKey(entry.getKey()),ByteBuffer.allocate(8).putLong(stamp).array());
            }
            for (var key : deletions) if (!updates.containsKey(key)) {
                batch.delete(WorldDatabase.Family.DERIVED, key(key));batch.delete(WorldDatabase.Family.META,stampKey(key));
            }
            batch.put(WorldDatabase.Family.META,revisionKey(),ByteBuffer.allocate(8).putLong(nextRevision).array());
            // WAL is enabled; the owner's periodic/retirement flush supplies the durability boundary.
            batch.commit(false);revision=nextRevision; commits++; writes += updates.size();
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
                    batch.delete(WorldDatabase.Family.META,stampKey(node(encoded)));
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
        return result;
    }
    public void flush() throws IOException { if (database != null) database.flush(); }
    @Override public void close() throws IOException {
        if (closed) return; closed = true;
        if (database != null && ownedRoot != null) database.close();
    }
}
