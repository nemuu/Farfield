package dev.farfield.lod.ids;

import dev.farfield.lod.hierarchy.LodNodeKey;
import it.unimi.dsi.fastutil.longs.Long2ObjectLinkedOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;
import org.rocksdb.*;

/**
 * Persistent L0 ID sections ({@link IdNode} compact form plus the section's 64 noise biome IDs), in a
 * database of its own beside the world database so that turning it off leaves that database untouched.
 * <p>
 * Records: {@code n}+node key -> node and noise; {@code p}+state ID -> state name, {@code b}+biome ID -> biome name (the
 * session palette, appended as IDs first reach the store). Reads and writes share a 64-shard primitive cache split
 * between an LRU read pool and a bounded write-staging pool so unrequested capture bursts do not evict active bake
 * neighborhoods.
 */
public final class IdSectionStore implements AutoCloseable {
    public static final String DIRECTORY = "id-sections-v1";
    private static final int SHARDS = 64, SHARD_MASK = SHARDS - 1;
    private static final int ABSENT_LIMIT = 1 << 20, ABSENT_PER_SHARD = ABSENT_LIMIT / SHARDS;

    /** A section to store: its cells ({@code state << 8 | light}) and noise biome IDs (64, quart x + z*4 + y*16). */
    public record Put(LodNodeKey key, int[] cells, int[] noise) {}
    /** A pre-encoded section ready to write to RocksDB and insert into IdWorld without re-converting cells. */
    public record PreparedPut(LodNodeKey key, IdNode node, int[] cells, int[] noise, byte[] value, long encodeNanos,
                              int stateMask, boolean lightSame, int firstLight, long contentHash, IdWorld.L1Reduction l1) {
        public PreparedPut(LodNodeKey key, IdNode node, int[] cells, int[] noise, byte[] value, long encodeNanos,
                           int stateMask, boolean lightSame, int firstLight) {
            this(key, node, cells, noise, value, encodeNanos, stateMask, lightSame, firstLight, 0L, null);
        }
        public PreparedPut(LodNodeKey key, IdNode node, int[] cells, int[] noise, byte[] value, long encodeNanos,
                           int stateMask, boolean lightSame, int firstLight, long contentHash) {
            this(key, node, cells, noise, value, encodeNanos, stateMask, lightSame, firstLight, contentHash, null);
        }
    }
    /** A stored section. */
    public record Stored(IdNode node, int[] noise) {
        public Stored {
            noise = compact(noise);
        }
        long bytes() { return node.bytes() + 16L + (noise == null ? 0L : noise.length * 4L); }
    }

    private static final class CacheShard {
        final Long2ObjectLinkedOpenHashMap<Stored> read = new Long2ObjectLinkedOpenHashMap<>(64, 0.75f);
        final Long2ObjectLinkedOpenHashMap<Stored> write = new Long2ObjectLinkedOpenHashMap<>(32, 0.75f);
        final LongOpenHashSet absent = new LongOpenHashSet(64);
        final LongOpenHashSet present = new LongOpenHashSet(64);
        HashMap<LodNodeKey, Stored> unpackedRead, unpackedWrite;
        HashSet<LodNodeKey> unpackedAbsent, unpackedPresent;
        long readBytes, writeBytes;
    }

    private static final org.slf4j.Logger LOGGER = org.slf4j.LoggerFactory.getLogger(IdSectionStore.class);
    private final RocksDB db;
    private final Options options;
    private final WriteOptions writes;
    private final ReadOptions reads;
    private final LRUCache blockCache;
    private final BloomFilter bloomFilter;
    private final IdPalette palette;
    private final long readBudget, writeBudget;
    private final CacheShard[] shards = new CacheShard[SHARDS];
    private final AtomicLong readTotalBytes = new AtomicLong(), writeTotalBytes = new AtomicLong();
    private final AtomicInteger readEvictCursor = new AtomicInteger(), writeEvictCursor = new AtomicInteger();
    private final AtomicBoolean trimmingRead = new AtomicBoolean(), trimmingWrite = new AtomicBoolean();
    private volatile long lastReadActivityNanos = System.nanoTime();
    private int storedStates, storedBiomes;
    private volatile long generation = 1L;
    private static final byte[] GENERATION_KEY = new byte[]{'g'};
    private final LongAdder puts = new LongAdder(), putBytes = new LongAdder(), putNanos = new LongAdder(),
            encodeNanos = new LongAdder(), gets = new LongAdder(), cacheHits = new LongAdder(),
            loads = new LongAdder(), loadNanos = new LongAdder(), absent = new LongAdder(),
            windows = new LongAdder(), windowNanos = new LongAdder(), windowMissing = new LongAdder(),
            absentHits = new LongAdder();
    private final Object writer = new Object();
    /** Lock order: writer -> life (writeLock only in close()) -> shard locks. */
    private final java.util.concurrent.locks.ReentrantReadWriteLock life = new java.util.concurrent.locks.ReentrantReadWriteLock();
    private final java.util.concurrent.atomic.AtomicLong corruptLogCount = new java.util.concurrent.atomic.AtomicLong();
    private volatile boolean closed;
    /** Incremented by every put and cache clear: a read before one never caches stale values or absence. */
    private final AtomicLong epoch = new AtomicLong();
    private volatile long resets;

    public IdSectionStore(Path directory, IdPalette palette, long cacheBudget) throws IOException {
        this.palette = palette;
        if (cacheBudget <= 128) {
            this.readBudget = 0L;
            this.writeBudget = 0L;
        } else {
            this.writeBudget = cacheBudget / 4L;
            this.readBudget = cacheBudget - this.writeBudget;
        }
        for (int i = 0; i < SHARDS; i++) shards[i] = new CacheShard();
        try {
            RocksDB.loadLibrary();
            Files.createDirectories(directory);
        } catch (LinkageError | RuntimeException failure) {
            throw new IOException("Cannot load RocksDB", failure);
        }
        long dbBlockCacheBytes = cacheBudget > (16L << 20)
                ? Math.max(16L, Integer.getInteger("farfield.idStoreBlockCacheMiB", 64)) << 20
                : Math.max(1L << 20, Math.min(16L << 20, cacheBudget <= 128 ? 1L << 20 : cacheBudget * 4L));
        LRUCache bc = null;
        BloomFilter bf = null;
        Options opts = null;
        WriteOptions w = null;
        ReadOptions r = null;
        RocksDB opened = null;
        try {
            bc = new LRUCache(dbBlockCacheBytes);
            bf = new BloomFilter(10);
            long writeBufferSize = cacheBudget > (16L << 20) ? 16L << 20 : 8L << 20;
            int maxWriteBuffers = cacheBudget > (16L << 20) ? 3 : 2;
            int maxBgJobs = cacheBudget > (16L << 20) ? 2 : 1;
            opts = new Options().setCreateIfMissing(true).setWriteBufferSize(writeBufferSize).setMaxWriteBufferNumber(maxWriteBuffers).setMaxBackgroundJobs(maxBgJobs)
                    .setMaxOpenFiles(Integer.getInteger("farfield.idStoreMaxOpenFiles", -1)).setTableCacheNumshardbits(0)
                    .setCompressionType(CompressionType.NO_COMPRESSION)
                    .setParanoidChecks(true)
                    .setWalRecoveryMode(org.rocksdb.WALRecoveryMode.TolerateCorruptedTailRecords)
                    .setTableFormatConfig(new BlockBasedTableConfig().setBlockCache(bc).setCacheIndexAndFilterBlocks(true).setFilterPolicy(bf));
            w = new WriteOptions();
            r = new ReadOptions().setVerifyChecksums(true);
            opened = RocksDB.open(opts, directory.toString());
            blockCache = bc;
            bloomFilter = bf;
            options = opts;
            writes = w;
            reads = r;
            db = opened;
            generation = readGeneration(opened);
        } catch (IOException | RocksDBException | RuntimeException failure) {
            if (opened != null) try { opened.close(); } catch (RuntimeException ignored) {}
            if (w != null) try { w.close(); } catch (RuntimeException ignored) {}
            if (r != null) try { r.close(); } catch (RuntimeException ignored) {}
            if (opts != null) try { opts.close(); } catch (RuntimeException ignored) {}
            if (bf != null) try { bf.close(); } catch (RuntimeException ignored) {}
            if (bc != null) try { bc.close(); } catch (RuntimeException ignored) {}
            if (failure instanceof IOException io) throw io;
            throw new IOException("Cannot open ID section store", failure);
        }
    }

    private static final ThreadLocal<int[]> PREPARE_CELLS = ThreadLocal.withInitial(() -> new int[IdNode.CELLS]);

    /** Pre-encodes one core section into an immutable payload ready for batched DB writes and ID world insertion. */
    public static PreparedPut prepare(LodNodeKey key, dev.farfield.lod.facts.CoreSectionSource source, IdPalette palette) {
        long started = System.nanoTime();
        var prepared = source.toPreparedNode(palette, PREPARE_CELLS.get());
        int[] noise = source.compactNoiseBiomeIds(palette);
        byte[] value = encodeValue(prepared.node(), noise);
        long contentHash = prepared.contentHash() != 0L ? prepared.contentHash() : IdWorld.computeEntryHash(prepared.node(), prepared.cells());
        var l1 = IdWorld.reduceLevelOne(prepared.node(), prepared.cells(), prepared.stateMask(),
                prepared.node().uniformValue(), false, prepared.lightSame(), palette);
        return new PreparedPut(key, prepared.node(), null, noise, value, System.nanoTime() - started,
                prepared.stateMask(), prepared.lightSame(), prepared.firstLight(), contentHash, l1);
    }

    private static byte[] encodeValue(IdNode node, int[] noise) {
        var value = ByteBuffer.allocate(node.encodedBytes() + 1 + noise.length * 4);
        value.put((byte) noise.length);
        for (int id : noise) value.putInt(id);
        node.write(value);
        return value.array();
    }

    /** Stores sections whose ID nodes and serialized payloads were prepared ahead of the store writer thread. */
    public void putPrepared(List<PreparedPut> sections) throws IOException {
        if (sections.isEmpty()) return;
        long started = System.nanoTime();
        var keys = new LodNodeKey[sections.size()];
        var nodes = new Stored[sections.size()];
        var values = new byte[sections.size()][];
        long prepEncode = 0;
        for (int i = 0; i < nodes.length; i++) {
            var s = sections.get(i);
            keys[i] = s.key();
            nodes[i] = new Stored(s.node(), s.noise());
            values[i] = s.value();
            prepEncode += s.encodeNanos();
        }
        writePrepared(keys, nodes, values, prepEncode, started);
    }

    /** Stores multiple changed sections together; each value stores compacted noise IDs followed by its IdNode. */
    public void put(List<Put> sections) throws IOException {
        if (sections.isEmpty()) return;
        long started = System.nanoTime();
        var keys = new LodNodeKey[sections.size()];
        var nodes = new Stored[sections.size()];
        var values = new byte[sections.size()][];
        for (int i = 0; i < nodes.length; i++) {
            var section = sections.get(i);
            var node = IdNode.of(section.cells());
            int[] noise = compact(section.noise());
            keys[i] = section.key();
            nodes[i] = new Stored(node, noise);
            values[i] = encodeValue(node, noise);
        }
        writePrepared(keys, nodes, values, System.nanoTime() - started, started);
    }

    private void touchReadActivity() {
        long now = System.nanoTime();
        if ((now - lastReadActivityNanos) >= 1_000_000_000L) {
            lastReadActivityNanos = now;
        }
    }

    private void writePrepared(LodNodeKey[] keys, Stored[] nodes, byte[][] values, long encodeElapsed, long started) throws IOException {
        touchReadActivity();
        synchronized (writer) {
            try (var batch = new WriteBatch()) {
                int nextStates = palette.states();
                for (int s = storedStates; s < nextStates; s++)
                    batch.put(nameKey('p', s), palette.stateName(s).getBytes(StandardCharsets.UTF_8));
                int nextBiomes = palette.biomes();
                for (int b = storedBiomes; b < nextBiomes; b++)
                    batch.put(nameKey('b', b), palette.biomeName(b).getBytes(StandardCharsets.UTF_8));
                byte[] keyScratch = NODE_KEY_SCRATCH.get();
                long bytes = 0;
                for (int i = 0; i < nodes.length; i++) {
                    var k = keys[i];
                    fillNodeKey(k.x(), k.y(), k.z(), keyScratch);
                    batch.put(keyScratch, values[i]);
                    bytes += values[i].length;
                }
                life.readLock().lock();
                try {
                    if (closed) throw new IOException("ID section store closed");
                    db.write(writes, batch);
                    storedStates = nextStates;
                    storedBiomes = nextBiomes;
                } finally {
                    life.readLock().unlock();
                }
                epoch.incrementAndGet();
                for (int i = 0; i < nodes.length; i++) putWrite(keys[i], nodes[i]);
                if (writeBudget > 0 && writeTotalBytes.get() > writeBudget) trimGlobalWrite();
                if (readBudget > 0 && readTotalBytes.get() > effectiveReadBudget()) trimGlobalRead();
                puts.add(nodes.length);
                putBytes.add(bytes);
                encodeNanos.add(encodeElapsed);
                putNanos.add(System.nanoTime() - started);
            } catch (RocksDBException failure) {
                throw new IOException("Cannot write ID sections", failure);
            }
        }
    }

    /** Returns true if {@code key} is already known to be present in in-memory caches without touching RocksDB. */
    public boolean isKnownPresentCached(LodNodeKey key) {
        if (key == null || key.level() != 0) return false;
        long packed = key.packed();
        CacheShard shard = shardFor(packed);
        synchronized (shard) {
            if (packed != LodNodeKey.UNPACKED) {
                return shard.read.containsKey(packed) || shard.write.containsKey(packed) || shard.present.contains(packed);
            }
            return (shard.unpackedRead != null && shard.unpackedRead.containsKey(key))
                    || (shard.unpackedWrite != null && shard.unpackedWrite.containsKey(key))
                    || (shard.unpackedPresent != null && shard.unpackedPresent.contains(key));
        }
    }

    /** Returns true if L0 section {@code (x, y, z)} is already known to be present in in-memory caches without touching RocksDB. */
    public boolean isKnownPresentCached(int x, int y, int z) {
        long packed = LodNodeKey.pack(0, x, y, z);
        if (packed == LodNodeKey.UNPACKED) return isKnownPresentCached(new LodNodeKey(0, x, y, z));
        CacheShard shard = shardFor(packed);
        synchronized (shard) {
            return shard.read.containsKey(packed) || shard.write.containsKey(packed) || shard.present.contains(packed);
        }
    }

    private static final class OctantWarmScratch {
        final int[] missSlots = new int[8];
        final int[] missCoords = new int[8 * 3];
        final long[] missPacked = new long[8];
        final LodNodeKey[] missKeys = new LodNodeKey[8];
        final int[] sortOrder = new int[8];
        final byte[][] keyBufs = new byte[8][13];
        final ArrayList<byte[]> keyList = new ArrayList<>(8);
        final long[] seenOut = new long[1];

        void clearRefs() {
            Arrays.fill(missKeys, null);
            keyList.clear();
        }
    }

    private static final ThreadLocal<OctantWarmScratch> OCTANT_WARM_SCRATCH = ThreadLocal.withInitial(OctantWarmScratch::new);

    private static int compareCoords(int[] coords, int ia, int ib) {
        int ba = ia * 3, bb = ib * 3;
        int cmp = Integer.compare(coords[ba], coords[bb]);
        if (cmp != 0) return cmp;
        cmp = Integer.compare(coords[ba + 2], coords[bb + 2]);
        if (cmp != 0) return cmp;
        return Integer.compare(coords[ba + 1], coords[bb + 1]);
    }

    private static void sortCoordsOrder(int[] coords, int count, int[] orderOut) {
        for (int i = 0; i < count; i++) {
            int pos = i;
            while (pos > 0 && compareCoords(coords, orderOut[pos - 1], i) > 0) {
                orderOut[pos] = orderOut[pos - 1];
                pos--;
            }
            orderOut[pos] = i;
        }
    }

    /**
     * Checks and warms up to 8 octants of a 2x2x2 L0 group starting at {@code (ox, oy, oz)} in a single sorted
     * RocksDB {@code multiGetAsList} (or single {@code db.get} when 1 miss), returning the 8-bit present mask.
     */
    public int containsAndWarmOctants(int ox, int oy, int oz, int candidateMask) throws IOException {
        int masked = candidateMask & 0xff;
        if (masked == 0) return 0;
        var sc = OCTANT_WARM_SCRATCH.get();
        int presentMask = 0;
        int missCount = 0;
        try {
            for (int o = 0; o < 8; o++) {
                if ((masked & (1 << o)) == 0) continue;
                int cx = ox + (o & 1), cy = oy + ((o >>> 1) & 1), cz = oz + ((o >>> 2) & 1);
                long packed = LodNodeKey.pack(0, cx, cy, cz);
                LodNodeKey key = packed == LodNodeKey.UNPACKED ? new LodNodeKey(0, cx, cy, cz) : null;
                CacheShard shard = shardFor(packed);
                boolean hit = false, knownAbsent = false;
                synchronized (shard) {
                    if (packed != LodNodeKey.UNPACKED) {
                        if (shard.read.containsKey(packed) || shard.write.containsKey(packed) || shard.present.contains(packed)) hit = true;
                        else if (shard.absent.contains(packed)) knownAbsent = true;
                    } else {
                        if ((shard.unpackedRead != null && shard.unpackedRead.containsKey(key))
                                || (shard.unpackedWrite != null && shard.unpackedWrite.containsKey(key))
                                || (shard.unpackedPresent != null && shard.unpackedPresent.contains(key))) hit = true;
                        else if (shard.unpackedAbsent != null && shard.unpackedAbsent.contains(key)) knownAbsent = true;
                    }
                }
                if (hit) {
                    presentMask |= 1 << o;
                } else if (!knownAbsent) {
                    sc.missSlots[missCount] = o;
                    int base = missCount * 3;
                    sc.missCoords[base] = cx;
                    sc.missCoords[base + 1] = cy;
                    sc.missCoords[base + 2] = cz;
                    sc.missPacked[missCount] = packed;
                    sc.missKeys[missCount] = key;
                    missCount++;
                }
            }
            if (missCount == 0) return presentMask;
            if (missCount == 1) {
                int cx = sc.missCoords[0], cy = sc.missCoords[1], cz = sc.missCoords[2];
                long packed = sc.missPacked[0];
                LodNodeKey key = sc.missKeys[0];
                byte[] keyBuf = fillNodeKey(cx, cy, cz, sc.keyBufs[0]);
                long seen;
                byte[] value;
                long loadStarted = System.nanoTime();
                life.readLock().lock();
                try {
                    if (closed) throw new IOException("ID section store closed");
                    seen = epoch.get();
                    value = db.get(reads, keyBuf);
                } catch (RocksDBException failure) {
                    throw new IOException("Cannot read ID section", failure);
                } finally {
                    life.readLock().unlock();
                }
                if (value == null || value.length == 0) {
                    recordExistence(packed, key, false, seen);
                    if (epoch.get() != seen && lookupCachedOnly(packed, key) != null) presentMask |= 1 << sc.missSlots[0];
                } else if (readBudget > 0) {
                    Stored decoded = decodeOrHeal(value, cx, cy, cz);
                    if (decoded == null) {
                        recordExistence(packed, key, false, seen);
                        if (epoch.get() != seen && lookupCachedOnly(packed, key) != null) presentMask |= 1 << sc.missSlots[0];
                    } else {
                        loads.increment();
                        putLoaded(packed, key, decoded, seen);
                        presentMask |= 1 << sc.missSlots[0];
                    }
                } else {
                    recordExistence(packed, key, true, seen);
                    presentMask |= 1 << sc.missSlots[0];
                }
                loadNanos.add(System.nanoTime() - loadStarted);
                return presentMask;
            }
            sortCoordsOrder(sc.missCoords, missCount, sc.sortOrder);
            sc.keyList.clear();
            for (int s = 0; s < missCount; s++) {
                int m = sc.sortOrder[s];
                int base = m * 3;
                sc.keyList.add(fillNodeKey(sc.missCoords[base], sc.missCoords[base + 1], sc.missCoords[base + 2], sc.keyBufs[s]));
            }
            long loadStarted = System.nanoTime();
            List<byte[]> values = multiGetRaw(sc.keyList, sc.seenOut);
            long seen = sc.seenOut[0];
            long loadedCount = 0;
            for (int s = 0; s < missCount; s++) {
                byte[] value = values.get(s);
                int m = sc.sortOrder[s];
                long packed = sc.missPacked[m];
                LodNodeKey key = sc.missKeys[m];
                int base = m * 3;
                int cx = sc.missCoords[base], cy = sc.missCoords[base + 1], cz = sc.missCoords[base + 2];
                if (value == null || value.length == 0) {
                    recordExistence(packed, key, false, seen);
                    if (epoch.get() != seen && lookupCachedOnly(packed, key) != null) presentMask |= 1 << sc.missSlots[m];
                } else if (readBudget > 0) {
                    Stored decoded = decodeOrHeal(value, cx, cy, cz);
                    if (decoded == null) {
                        recordExistence(packed, key, false, seen);
                        if (epoch.get() != seen && lookupCachedOnly(packed, key) != null) presentMask |= 1 << sc.missSlots[m];
                    } else {
                        loadedCount++;
                        putLoaded(packed, key, decoded, seen);
                        presentMask |= 1 << sc.missSlots[m];
                    }
                } else {
                    recordExistence(packed, key, true, seen);
                    presentMask |= 1 << sc.missSlots[m];
                }
            }
            if (loadedCount > 0) loads.add(loadedCount);
            loadNanos.add(System.nanoTime() - loadStarted);
            return presentMask;
        } finally {
            sc.clearRefs();
        }
    }

    /** Whether a section is stored (cache/negative cache, else Bloom + DB check without polluting the read LRU). */
    public boolean contains(LodNodeKey key) throws IOException {
        return containsInternal(key.x(), key.y(), key.z(), key, false);
    }

    /**
     * Like {@link #contains(LodNodeKey)}, and when a DB lookup loads an uncached value it promotes that decoded
     * section straight into the read cache so an imminent mesh/window read avoids a second DB fetch.
     */
    public boolean containsAndWarm(LodNodeKey key) throws IOException {
        return containsInternal(key.x(), key.y(), key.z(), key, true);
    }

    private boolean containsInternal(int x, int y, int z, LodNodeKey key, boolean warmOnHit) throws IOException {
        long packed = LodNodeKey.pack(0, x, y, z);
        CacheShard shard = shardFor(packed);
        synchronized (shard) {
            if (packed != LodNodeKey.UNPACKED) {
                if (shard.read.containsKey(packed) || shard.write.containsKey(packed) || shard.present.contains(packed)) return true;
                if (shard.absent.contains(packed)) return false;
            } else {
                if ((shard.unpackedRead != null && shard.unpackedRead.containsKey(key))
                        || (shard.unpackedWrite != null && shard.unpackedWrite.containsKey(key))
                        || (shard.unpackedPresent != null && shard.unpackedPresent.contains(key))) return true;
                if (shard.unpackedAbsent != null && shard.unpackedAbsent.contains(key)) return false;
            }
        }
        long seen = epoch.get();
        byte[] keyBuf = fillNodeKey(x, y, z, NODE_KEY_SCRATCH.get());
        Holder<byte[]> holder = CONTAINS_HOLDER.get();
        holder.setValue(null);
        byte[] value = null;
        boolean exists;
        boolean loadedFromDb = false;
        life.readLock().lock();
        try {
            if (closed) throw new IOException("ID section store closed");
            if (!db.keyMayExist(reads, keyBuf, holder)) {
                exists = false;
            } else {
                value = holder.getValue();
                // rocksdbjni 10.2 returns empty byte[0] (instead of null) in Holder when keyMayExist
                // matches Bloom/range but the data block is not yet in blockCache (value_found == false).
                if (value == null || value.length == 0) {
                    long loadStarted = System.nanoTime();
                    value = db.get(reads, keyBuf);
                    loadNanos.add(System.nanoTime() - loadStarted);
                    loadedFromDb = value != null;
                }
                exists = value != null && value.length > 0;
            }
        } catch (RocksDBException failure) {
            throw new IOException("Cannot read ID section", failure);
        } finally {
            holder.setValue(null);
            life.readLock().unlock();
        }
        if (!exists) {
            recordExistence(packed, key, false, seen);
            return false;
        }
        if (warmOnHit && readBudget > 0) {
            Stored decoded = decodeOrHeal(value, x, y, z);
            if (decoded == null) {
                recordExistence(packed, key, false, seen);
                return false;
            }
            if (loadedFromDb) loads.increment();
            putLoaded(packed, key, decoded, seen);
        } else {
            recordExistence(packed, key, true, seen);
        }
        return true;
    }

    /** Warms existence caches (present and absent) for a batch of L0 keys using one native RocksDB MultiGet. */
    public void prefetchContains(Collection<LodNodeKey> keys) throws IOException {
        if (keys.isEmpty()) return;
        var missKeys = new ArrayList<LodNodeKey>(keys.size());
        var dbKeys = new ArrayList<byte[]>(keys.size());
        LongOpenHashSet seenPacked = null;
        HashSet<LodNodeKey> seenUnpacked = null;
        for (var key : keys) {
            if (key.level() != 0) continue;
            long packed = key.packed();
            if (packed != LodNodeKey.UNPACKED) {
                if (seenPacked == null) seenPacked = new LongOpenHashSet(keys.size());
                if (!seenPacked.add(packed)) continue;
            } else {
                if (seenUnpacked == null) seenUnpacked = new HashSet<>(4);
                if (!seenUnpacked.add(key)) continue;
            }
            CacheShard shard = shardFor(packed);
            boolean known;
            synchronized (shard) {
                if (packed != LodNodeKey.UNPACKED) {
                    known = shard.read.containsKey(packed) || shard.write.containsKey(packed)
                            || shard.present.contains(packed) || shard.absent.contains(packed);
                } else {
                    known = (shard.unpackedRead != null && shard.unpackedRead.containsKey(key))
                            || (shard.unpackedWrite != null && shard.unpackedWrite.containsKey(key))
                            || (shard.unpackedPresent != null && shard.unpackedPresent.contains(key))
                            || (shard.unpackedAbsent != null && shard.unpackedAbsent.contains(key));
                }
            }
            if (!known) {
                missKeys.add(key);
                dbKeys.add(fillNodeKey(key.x(), key.y(), key.z(), new byte[13]));
            }
        }
        if (dbKeys.isEmpty()) return;
        long seen;
        List<byte[]> values;
        long started = System.nanoTime();
        life.readLock().lock();
        try {
            if (closed) throw new IOException("ID section store closed");
            seen = epoch.get();
            values = db.multiGetAsList(reads, dbKeys);
            loadNanos.add(System.nanoTime() - started);
        } catch (RocksDBException failure) {
            throw new IOException("Cannot prefetch ID sections", failure);
        } finally {
            life.readLock().unlock();
        }
        for (int i = 0; i < missKeys.size(); i++) {
            LodNodeKey key = missKeys.get(i);
            byte[] value = values.get(i);
            recordExistence(key.packed(), key, value != null && value.length > 0, seen);
        }
    }

    /** A section, from the cache or the database (read outside the store lock); null when never stored. */
    public Stored get(LodNodeKey key) throws IOException {
        return getSection(key.x(), key.y(), key.z(), key);
    }

    private Stored getSection(int x, int y, int z, LodNodeKey keyOrNull) throws IOException {
        touchReadActivity();
        gets.increment();
        long packed = LodNodeKey.pack(0, x, y, z);
        boolean[] absentHit = ABSENT_FLAG.get();
        Stored hit = checkCacheOrAbsent(x, y, z, packed, keyOrNull, true, absentHit);
        if (hit != null) {
            cacheHits.increment();
            return hit;
        }
        if (absentHit[0]) {
            absentHits.increment();
            return null;
        }
        LodNodeKey resolved = packed == LodNodeKey.UNPACKED && keyOrNull == null ? new LodNodeKey(0, x, y, z) : keyOrNull;
        return loadSection(x, y, z, packed, resolved);
    }

    private static final ThreadLocal<boolean[]> ABSENT_FLAG = ThreadLocal.withInitial(() -> new boolean[1]);

    private long effectiveReadBudget() {
        if (readBudget <= 0L) return 0L;
        long unusedWrite = Math.max(0L, writeBudget - writeTotalBytes.get());
        return readBudget + unusedWrite;
    }

    private Stored checkCacheOrAbsent(int x, int y, int z, long packed, LodNodeKey keyOrNull, boolean promoteWrite, boolean[] outAbsent) {
        outAbsent[0] = false;
        CacheShard shard = shardFor(packed);
        synchronized (shard) {
            if (packed != LodNodeKey.UNPACKED) {
                long cap = effectiveReadBudget();
                boolean moveToLast = promoteWrite && cap > 0L && readTotalBytes.get() >= (cap * 3L) / 4L;
                Stored hit = moveToLast ? shard.read.getAndMoveToLast(packed) : shard.read.get(packed);
                if (hit != null) return hit;
                if (promoteWrite) {
                    Stored promoted = shard.write.remove(packed);
                    if (promoted != null) {
                        long b = promoted.bytes();
                        shard.writeBytes -= b;
                        writeTotalBytes.addAndGet(-b);
                        insertReadInShard(shard, packed, null, promoted);
                        return promoted;
                    }
                } else {
                    Stored written = shard.write.get(packed);
                    if (written != null) return written;
                }
                if (shard.absent.contains(packed)) outAbsent[0] = true;
                return null;
            }
            LodNodeKey key = keyOrNull != null ? keyOrNull : new LodNodeKey(0, x, y, z);
            if (shard.unpackedRead != null) {
                Stored hit = shard.unpackedRead.get(key);
                if (hit != null) return hit;
            }
            if (shard.unpackedWrite != null) {
                if (promoteWrite) {
                    Stored promoted = shard.unpackedWrite.remove(key);
                    if (promoted != null) {
                        long b = promoted.bytes();
                        shard.writeBytes -= b;
                        writeTotalBytes.addAndGet(-b);
                        insertReadInShard(shard, packed, key, promoted);
                        return promoted;
                    }
                } else {
                    Stored written = shard.unpackedWrite.get(key);
                    if (written != null) return written;
                }
            }
            if (shard.unpackedAbsent != null && shard.unpackedAbsent.contains(key)) outAbsent[0] = true;
            return null;
        }
    }

    /** Reads one section from the database outside the store lock, caching what it found (or its absence) unless a put landed meanwhile. */
    private Stored loadSection(int x, int y, int z, long packed, LodNodeKey keyOrNull) throws IOException {
        long seen = epoch.get();
        long started = System.nanoTime();
        byte[] keyBuf = fillNodeKey(x, y, z, NODE_KEY_SCRATCH.get());
        byte[] value;
        life.readLock().lock();
        try {
            if (closed) throw new IOException("ID section store closed");
            value = db.get(reads, keyBuf);
        } catch (RocksDBException failure) {
            throw new IOException("Cannot read ID section", failure);
        } finally {
            life.readLock().unlock();
        }
        Stored stored = value == null ? null : decodeOrHeal(value, x, y, z);
        loadNanos.add(System.nanoTime() - started);
        if (stored == null) {
            absent.increment();
            recordAbsent(packed, keyOrNull, seen);
            // A concurrent put may have landed between db.get and recording absence; check shard if epoch moved.
            if (epoch.get() != seen) {
                Stored concurrent = lookupCachedOnly(packed, keyOrNull);
                if (concurrent != null) return concurrent;
            }
            return null;
        }
        loads.increment();
        return putLoaded(packed, keyOrNull, stored, seen);
    }

    private Stored lookupCachedOnly(long packed, LodNodeKey keyOrNull) {
        CacheShard shard = shardFor(packed);
        synchronized (shard) {
            if (packed != LodNodeKey.UNPACKED) {
                Stored s = shard.read.get(packed);
                return s != null ? s : shard.write.get(packed);
            }
            LodNodeKey key = keyOrNull;
            if (key == null) return null;
            if (shard.unpackedRead != null) {
                Stored s = shard.unpackedRead.get(key);
                if (s != null) return s;
            }
            return shard.unpackedWrite == null ? null : shard.unpackedWrite.get(key);
        }
    }

    private Stored decodeOrHeal(byte[] value, int x, int y, int z) {
        if (value == null) return null;
        try {
            return decodeValue(value);
        } catch (RuntimeException corrupt) {
            long count = corruptLogCount.incrementAndGet();
            if (count <= 8 || (count & (count - 1)) == 0) {
                LOGGER.warn("Discarding corrupt ID section ({}, {}, {}) (occurrence #{})", x, y, z, count, corrupt);
            }
            deleteCorruptKey(x, y, z);
            return null;
        }
    }

    private void deleteCorruptKey(int x, int y, int z) {
        byte[] keyBuf = fillNodeKey(x, y, z, NODE_KEY_SCRATCH.get());
        life.readLock().lock();
        try {
            if (!closed) db.delete(writes, keyBuf);
        } catch (RocksDBException ignored) {
        } finally {
            life.readLock().unlock();
        }
    }

    private static Stored decodeValue(byte[] value) {
        if (value == null || value.length < 1 + IdNode.MIN_ENCODED_BYTES) {
            throw new IllegalArgumentException("Truncated ID section record: " + (value == null ? 0 : value.length));
        }
        var in = ByteBuffer.wrap(value);
        int noiseCount = in.get() & 255;
        if (in.remaining() < noiseCount * 4 + IdNode.MIN_ENCODED_BYTES) {
            throw new IllegalArgumentException("Truncated ID section noise table: count=" + noiseCount + ", remaining=" + in.remaining());
        }
        int[] noise = new int[noiseCount];
        for (int i = 0; i < noise.length; i++) noise[i] = in.getInt();
        return new Stored(IdNode.read(in), noise);
    }

    public static final int GROUP_WINDOW_SIDE = 34, GROUP_WINDOW_CELLS = GROUP_WINDOW_SIDE * GROUP_WINDOW_SIDE * GROUP_WINDOW_SIDE;

    /** Bit index in the 24-bit neighbour skip mask used by {@link #groupFaceWindow}. */
    public static int faceNeighbourBit(int face, int a, int b) {
        return (face << 2) | (b << 1) | a;
    }

    private static int faceOctant(int face, int a, int b) {
        return switch (face) {
            case 0 -> ((b & 1) << 2) | ((a & 1) << 1);
            case 1 -> 1 | ((b & 1) << 2) | ((a & 1) << 1);
            case 2 -> (a & 1) | ((b & 1) << 2);
            case 3 -> (a & 1) | 2 | ((b & 1) << 2);
            case 4 -> (a & 1) | ((b & 1) << 1);
            default -> (a & 1) | ((b & 1) << 1) | 4;
        };
    }

    /**
     * Populates a 34³ window for a 32³ L0 group ({@code owner} = octant 0), reading only the 8 group octants and the
     * 24 outer face-adjacent neighbours adjacent to present octants. Returns the 8-bit octant presence mask ({@code 0}
     * before reading any neighbour if all 8 octants are absent).
     */
    public int groupFaceWindow(LodNodeKey owner, int[] out, int[][] octantNoiseOut) throws IOException {
        return groupFaceWindow(owner, 0, 0, false, out, octantNoiseOut);
    }

    private static final class GroupWindowScratch {
        final int[] coords = new int[32 * 3];
        final long[] packed = new long[32];
        final LodNodeKey[] keys = new LodNodeKey[32];
        final Stored[] resolved = new Stored[32];
        final Stored[] octants = new Stored[8];
        final int[] octantSlots = new int[8];
        final byte[] nbOct = new byte[24];
        final byte[] nbFaces = new byte[24];
        final byte[] nbA = new byte[24];
        final byte[] nbB = new byte[24];
        final int[] missIdx = new int[32];
        final int[] missCoords = new int[32 * 3];
        final int[] sortOrder = new int[32];
        final byte[][] keyBufs = new byte[32][13];
        final ArrayList<byte[]> keyList = new ArrayList<>(32);
        final long[] seenOut = new long[1];

        void clearRefs() {
            Arrays.fill(keys, null);
            Arrays.fill(octants, null);
            Arrays.fill(resolved, null);
            keyList.clear();
        }
    }

    private static final ThreadLocal<GroupWindowScratch> GROUP_SCRATCH = ThreadLocal.withInitial(GroupWindowScratch::new);

    /**
     * Same as {@link #groupFaceWindow(LodNodeKey, int[], int[][])}, skipping cache/DB probes for any octant bit set in
     * {@code skipOctantsMask} (known-air or exterior octants that are never stored in {@code IdSectionStore}).
     */
    public int groupFaceWindow(LodNodeKey owner, int skipOctantsMask, int[] out, int[][] octantNoiseOut) throws IOException {
        return groupFaceWindow(owner, skipOctantsMask, 0, false, out, octantNoiseOut);
    }

    /**
     * Populates a 34³ window for a 32³ L0 group, skipping octant probes in {@code skipOctantsMask} and neighbour probes
     * in {@code skipNeighboursMask} (indexed by {@link #faceNeighbourBit(int, int, int)}). When {@code combineProbe} is
     * true and at least one octant is unskipped, unskipped octants and unskipped face neighbours are resolved together in
     * a single sorted {@code multiGetAsList}.
     */
    public int groupFaceWindow(LodNodeKey owner, int skipOctantsMask, int skipNeighboursMask, boolean combineProbe,
                               int[] out, int[][] octantNoiseOut) throws IOException {
        touchReadActivity();
        long started = System.nanoTime();
        int ox = owner.x(), oy = owner.y(), oz = owner.z();
        Arrays.fill(octantNoiseOut, 0, 8, null);
        if ((skipOctantsMask & 0xFF) == 0xFF) {
            windows.increment();
            windowMissing.increment();
            windowNanos.add(System.nanoTime() - started);
            return 0;
        }
        var sc = GROUP_SCRATCH.get();
        int[] coords = sc.coords;
        long[] packed = sc.packed;
        LodNodeKey[] keys = sc.keys;
        Stored[] resolved = sc.resolved;
        Stored[] octants = sc.octants;
        int[] octantSlots = sc.octantSlots;
        byte[] nbOct = sc.nbOct;
        byte[] nbFaces = sc.nbFaces;
        byte[] nbA = sc.nbA;
        byte[] nbB = sc.nbB;
        try {
            int queryCount = 0;
            for (int o = 0; o < 8; o++) {
                if ((skipOctantsMask & (1 << o)) != 0) continue;
                int cx = ox + (o & 1), cy = oy + ((o >>> 1) & 1), cz = oz + ((o >>> 2) & 1);
                int base = queryCount * 3;
                coords[base] = cx; coords[base + 1] = cy; coords[base + 2] = cz;
                long pk = LodNodeKey.pack(0, cx, cy, cz);
                packed[queryCount] = pk;
                keys[queryCount] = pk == LodNodeKey.UNPACKED ? new LodNodeKey(0, cx, cy, cz) : null;
                octantSlots[queryCount] = o;
                queryCount++;
            }
            int nbCount = 0;
            if (combineProbe) {
                for (int f = 0; f < 6; f++) {
                    for (int b = 0; b < 2; b++) {
                        for (int a = 0; a < 2; a++) {
                            int oct = faceOctant(f, a, b);
                            if ((skipOctantsMask & (1 << oct)) != 0) continue;
                            if ((skipNeighboursMask & (1 << faceNeighbourBit(f, a, b))) != 0) continue;
                            int nx = f == 0 ? ox - 1 : f == 1 ? ox + 2 : ox + a;
                            int ny = f == 2 ? oy - 1 : f == 3 ? oy + 2 : oy + (f < 2 ? a : b);
                            int nz = f == 4 ? oz - 1 : f == 5 ? oz + 2 : oz + b;
                            int slot = queryCount + nbCount;
                            int base = slot * 3;
                            coords[base] = nx; coords[base + 1] = ny; coords[base + 2] = nz;
                            long pk = LodNodeKey.pack(0, nx, ny, nz);
                            packed[slot] = pk;
                            keys[slot] = pk == LodNodeKey.UNPACKED ? new LodNodeKey(0, nx, ny, nz) : null;
                            nbOct[nbCount] = (byte) oct;
                            nbFaces[nbCount] = (byte) f;
                            nbA[nbCount] = (byte) a;
                            nbB[nbCount] = (byte) b;
                            nbCount++;
                        }
                    }
                }
                resolveSections(sc, queryCount + nbCount, resolved);
            } else {
                resolveSections(sc, queryCount, resolved);
            }
            int presentMask = 0;
            for (int i = 0; i < queryCount; i++) {
                Stored s = resolved[i];
                if (s != null) {
                    int o = octantSlots[i];
                    octants[o] = s;
                    presentMask |= 1 << o;
                    octantNoiseOut[o] = s.noise();
                }
            }
            if (presentMask == 0) {
                windows.increment();
                windowMissing.increment();
                windowNanos.add(System.nanoTime() - started);
                return 0;
            }
            fillGroupWindowBorderUnknown(out);
            for (int o = 0; o < 8; o++) {
                int dx = o & 1, dy = (o >>> 1) & 1, dz = (o >>> 2) & 1;
                if (octants[o] != null) {
                    copyGroupOctant(octants[o], dx, dy, dz, out);
                } else {
                    fillGroupOctantUnknown(dx, dy, dz, out);
                }
            }
            int missing = 0;
            if (combineProbe) {
                for (int i = 0; i < nbCount; i++) {
                    if ((presentMask & (1 << nbOct[i])) == 0) continue;
                    Stored nb = resolved[queryCount + i];
                    if (nb != null) {
                        copyGroupBoundaryLayer(nb, nbFaces[i], nbA[i], nbB[i], out);
                    } else {
                        missing++;
                    }
                }
            } else {
                for (int f = 0; f < 6; f++) {
                    for (int b = 0; b < 2; b++) {
                        for (int a = 0; a < 2; a++) {
                            int oct = faceOctant(f, a, b);
                            if ((presentMask & (1 << oct)) == 0) continue;
                            if ((skipNeighboursMask & (1 << faceNeighbourBit(f, a, b))) != 0) continue;
                            int nx = f == 0 ? ox - 1 : f == 1 ? ox + 2 : ox + a;
                            int ny = f == 2 ? oy - 1 : f == 3 ? oy + 2 : oy + (f < 2 ? a : b);
                            int nz = f == 4 ? oz - 1 : f == 5 ? oz + 2 : oz + b;
                            int base = nbCount * 3;
                            coords[base] = nx; coords[base + 1] = ny; coords[base + 2] = nz;
                            long pk = LodNodeKey.pack(0, nx, ny, nz);
                            packed[nbCount] = pk;
                            keys[nbCount] = pk == LodNodeKey.UNPACKED ? new LodNodeKey(0, nx, ny, nz) : null;
                            nbFaces[nbCount] = (byte) f;
                            nbA[nbCount] = (byte) a;
                            nbB[nbCount] = (byte) b;
                            nbCount++;
                        }
                    }
                }
                missing = resolveSections(sc, nbCount, resolved);
                for (int i = 0; i < nbCount; i++) {
                    Stored nb = resolved[i];
                    if (nb != null) {
                        copyGroupBoundaryLayer(nb, nbFaces[i], nbA[i], nbB[i], out);
                    }
                }
            }
            windows.increment();
            if (missing > 0) windowMissing.add(missing);
            windowNanos.add(System.nanoTime() - started);
            return presentMask;
        } finally {
            sc.clearRefs();
        }
    }

    private static void fillGroupOctantUnknown(int dx, int dy, int dz, int[] out) {
        final int W = GROUP_WINDOW_SIDE, P = W * W;
        int xOff = 1 + dx * 16, yOff = 1 + dy * 16, zOff = 1 + dz * 16;
        for (int y = 0; y < 16; y++) {
            int yBase = (yOff + y) * P + xOff;
            for (int z = 0; z < 16; z++) {
                int row = yBase + (zOff + z) * W;
                Arrays.fill(out, row, row + 16, IdNode.UNKNOWN);
            }
        }
    }

    private static void fillGroupWindowBorderUnknown(int[] out) {
        final int W = GROUP_WINDOW_SIDE, P = W * W;
        Arrays.fill(out, 0, P, IdNode.UNKNOWN);
        Arrays.fill(out, 33 * P, GROUP_WINDOW_CELLS, IdNode.UNKNOWN);
        for (int y = 1; y < 33; y++) {
            int yBase = y * P;
            Arrays.fill(out, yBase, yBase + W, IdNode.UNKNOWN);
            Arrays.fill(out, yBase + 33 * W, yBase + P, IdNode.UNKNOWN);
            for (int z = 1; z < 33; z++) {
                int row = yBase + z * W;
                out[row] = IdNode.UNKNOWN;
                out[row + 33] = IdNode.UNKNOWN;
            }
        }
    }

    private int resolveSections(GroupWindowScratch sc, int count, Stored[] out) throws IOException {
        if (count == 0) return 0;
        int[] coords = sc.coords;
        long[] packed = sc.packed;
        LodNodeKey[] keys = sc.keys;
        int[] missIdx = sc.missIdx;
        int[] missCoords = sc.missCoords;
        int missing = 0;
        int missCount = 0;
        boolean[] absentHit = ABSENT_FLAG.get();
        gets.add(count);
        for (int i = 0; i < count; i++) {
            int base = i * 3;
            int nx = coords[base], ny = coords[base + 1], nz = coords[base + 2];
            Stored cached = checkCacheOrAbsent(nx, ny, nz, packed[i], keys[i], true, absentHit);
            if (cached != null) {
                cacheHits.increment();
                out[i] = cached;
            } else if (absentHit[0]) {
                absentHits.increment();
                out[i] = null;
                missing++;
            } else {
                out[i] = null;
                missIdx[missCount] = i;
                int mBase = missCount * 3;
                missCoords[mBase] = nx; missCoords[mBase + 1] = ny; missCoords[mBase + 2] = nz;
                missCount++;
            }
        }
        if (missCount == 1) {
            int idx = missIdx[0];
            Stored loaded = loadSection(missCoords[0], missCoords[1], missCoords[2], packed[idx], keys[idx]);
            out[idx] = loaded;
            if (loaded == null) missing++;
        } else if (missCount > 1) {
            sortCoordsOrder(missCoords, missCount, sc.sortOrder);
            sc.keyList.clear();
            for (int s = 0; s < missCount; s++) {
                int m = sc.sortOrder[s];
                int mBase = m * 3;
                sc.keyList.add(fillNodeKey(missCoords[mBase], missCoords[mBase + 1], missCoords[mBase + 2], sc.keyBufs[s]));
            }
            long loadStarted = System.nanoTime();
            List<byte[]> values = multiGetRaw(sc.keyList, sc.seenOut);
            sc.keyList.clear();
            long seen = sc.seenOut[0];
            long absentCount = 0, loadedCount = 0;
            for (int s = 0; s < missCount; s++) {
                byte[] value = values.get(s);
                int m = sc.sortOrder[s];
                int idx = missIdx[m];
                long np = packed[idx];
                LodNodeKey nKey = keys[idx];
                Stored nb;
                if (value == null) {
                    absentCount++;
                    recordAbsent(np, nKey, seen);
                    nb = epoch.get() != seen ? lookupCachedOnly(np, nKey) : null;
                } else {
                    int mBase = m * 3;
                    Stored decoded = decodeOrHeal(value, missCoords[mBase], missCoords[mBase + 1], missCoords[mBase + 2]);
                    if (decoded == null) {
                        absentCount++;
                        recordAbsent(np, nKey, seen);
                        nb = epoch.get() != seen ? lookupCachedOnly(np, nKey) : null;
                    } else {
                        loadedCount++;
                        nb = putLoaded(np, nKey, decoded, seen);
                    }
                }
                out[idx] = nb;
                if (nb == null) missing++;
            }
            if (absentCount > 0) absent.add(absentCount);
            if (loadedCount > 0) loads.add(loadedCount);
            loadNanos.add(System.nanoTime() - loadStarted);
        }
        return missing;
    }

    private static void copyGroupOctant(Stored stored, int dx, int dy, int dz, int[] out) {
        final int W = GROUP_WINDOW_SIDE, P = W * W;
        stored.node().cellsIntoWindow(out, 1 + dx * 16, 1 + dy * 16, 1 + dz * 16, W, P);
    }

    private static void copyGroupBoundaryLayer(Stored stored, int face, int a, int b, int[] out) {
        final int W = GROUP_WINDOW_SIDE, P = W * W;
        IdNode node = stored.node();
        switch (face) {
            case 0 -> node.copyFaceIntoWindow(0, out, 0, 1 + a * 16, 1 + b * 16, W, P);
            case 1 -> node.copyFaceIntoWindow(1, out, 33, 1 + a * 16, 1 + b * 16, W, P);
            case 2 -> node.copyFaceIntoWindow(2, out, 1 + a * 16, 0, 1 + b * 16, W, P);
            case 3 -> node.copyFaceIntoWindow(3, out, 1 + a * 16, 33, 1 + b * 16, W, P);
            case 4 -> node.copyFaceIntoWindow(4, out, 1 + a * 16, 1 + b * 16, 0, W, P);
            default -> node.copyFaceIntoWindow(5, out, 1 + a * 16, 1 + b * 16, 33, W, P);
        }
    }

    /**
     * Populates the 18³ window for {@link #window(LodNodeKey, int[])}, reading only the center and its six
     * face-adjacent neighbours (edges and corners remain {@link IdNode#UNKNOWN}). Short-circuits with {@code null}
     * before reading any neighbour when the center section itself is absent.
     */
    public Stored faceWindow(LodNodeKey key, int[] out) throws IOException {
        touchReadActivity();
        long started = System.nanoTime();
        int kx = key.x(), ky = key.y(), kz = key.z();
        Stored centre = getSection(kx, ky, kz, key);
        if (centre == null) {
            windows.increment();
            windowMissing.increment();
            windowNanos.add(System.nanoTime() - started);
            return null;
        }
        Arrays.fill(out, IdNode.UNKNOWN);
        copyCentre(centre, out);
        int missing = 0;
        int missCount = 0;
        int[] missCoords = new int[18];
        long[] missPacked = new long[6];
        LodNodeKey[] missUnpacked = new LodNodeKey[6];
        boolean[] absentHit = ABSENT_FLAG.get();
        gets.add(6);
        for (int f = 0; f < 6; f++) {
            int dx = f == 0 ? -1 : f == 1 ? 1 : 0;
            int dy = f == 2 ? -1 : f == 3 ? 1 : 0;
            int dz = f == 4 ? -1 : f == 5 ? 1 : 0;
            int nx = kx + dx, ny = ky + dy, nz = kz + dz;
            long np = LodNodeKey.pack(0, nx, ny, nz);
            LodNodeKey nKey = np == LodNodeKey.UNPACKED ? new LodNodeKey(0, nx, ny, nz) : null;
            Stored nb = checkCacheOrAbsent(nx, ny, nz, np, nKey, true, absentHit);
            if (nb != null) {
                cacheHits.increment();
                copyNeighbourLayer(nb, dx, dy, dz, out);
            } else if (absentHit[0]) {
                absentHits.increment();
                missing++;
            } else {
                int base = missCount * 3;
                missCoords[base] = nx;
                missCoords[base + 1] = ny;
                missCoords[base + 2] = nz;
                missPacked[missCount] = np;
                missUnpacked[missCount] = nKey;
                missCount++;
            }
        }
        if (missCount == 1) {
            int nx = missCoords[0], ny = missCoords[1], nz = missCoords[2];
            Stored nb = loadSection(nx, ny, nz, missPacked[0], missUnpacked[0]);
            if (nb == null) missing++;
            else copyNeighbourLayer(nb, nx - kx, ny - ky, nz - kz, out);
        } else if (missCount > 1) {
            var dbKeys = new ArrayList<byte[]>(missCount);
            for (int i = 0; i < missCount; i++) {
                int base = i * 3;
                dbKeys.add(fillNodeKey(missCoords[base], missCoords[base + 1], missCoords[base + 2], new byte[13]));
            }
            long[] seenOut = new long[1];
            long loadStarted = System.nanoTime();
            List<byte[]> values = multiGetRaw(dbKeys, seenOut);
            long seen = seenOut[0];
            long absentCount = 0, loadedCount = 0;
            for (int i = 0; i < missCount; i++) {
                byte[] value = values.get(i);
                int base = i * 3;
                int nx = missCoords[base], ny = missCoords[base + 1], nz = missCoords[base + 2];
                long np = missPacked[i];
                LodNodeKey nKey = missUnpacked[i];
                Stored nb;
                if (value == null) {
                    absentCount++;
                    recordAbsent(np, nKey, seen);
                    nb = epoch.get() != seen ? lookupCachedOnly(np, nKey) : null;
                } else {
                    Stored decoded = decodeOrHeal(value, nx, ny, nz);
                    if (decoded == null) {
                        absentCount++;
                        recordAbsent(np, nKey, seen);
                        nb = epoch.get() != seen ? lookupCachedOnly(np, nKey) : null;
                    } else {
                        loadedCount++;
                        nb = putLoaded(np, nKey, decoded, seen);
                    }
                }
                if (nb == null) missing++;
                else copyNeighbourLayer(nb, nx - kx, ny - ky, nz - kz, out);
            }
            if (absentCount > 0) absent.add(absentCount);
            if (loadedCount > 0) loads.add(loadedCount);
            loadNanos.add(System.nanoTime() - loadStarted);
        }
        windows.increment();
        if (missing > 0) windowMissing.add(missing);
        windowNanos.add(System.nanoTime() - started);
        return centre;
    }

    /**
     * Batch-reads level-0 sections without inserting cold disk entries into the read LRU cache.
     * Used by background pyramid backfill so bulk disk scans do not evict live viewport sections.
     */
    public Map<LodNodeKey, Stored> getBatchBypassReadCache(List<LodNodeKey> keys) throws IOException {
        if (keys.isEmpty()) return Map.of();
        var result = new HashMap<LodNodeKey, Stored>(keys.size());
        var missKeys = new ArrayList<LodNodeKey>(keys.size());
        var dbKeys = new ArrayList<byte[]>(keys.size());
        boolean[] absentHit = ABSENT_FLAG.get();
        long hitCount = 0, absHitCount = 0, getCount = 0;
        for (LodNodeKey key : keys) {
            if (key == null || key.level() != 0 || result.containsKey(key)) continue;
            getCount++;
            long packed = key.packed();
            Stored hit = checkCacheOrAbsent(key.x(), key.y(), key.z(), packed, key, false, absentHit);
            if (hit != null) {
                hitCount++;
                result.put(key, hit);
            } else if (absentHit[0]) {
                absHitCount++;
            } else {
                missKeys.add(key);
                dbKeys.add(fillNodeKey(key.x(), key.y(), key.z(), new byte[13]));
            }
        }
        if (getCount > 0) gets.add(getCount);
        if (hitCount > 0) cacheHits.add(hitCount);
        if (absHitCount > 0) absentHits.add(absHitCount);
        if (missKeys.isEmpty()) return result;
        long[] seenOut = new long[1];
        for (int from = 0; from < missKeys.size(); from += 128) {
            int to = Math.min(missKeys.size(), from + 128);
            List<byte[]> subDbKeys = from == 0 && to == missKeys.size() ? dbKeys : dbKeys.subList(from, to);
            long loadStarted = System.nanoTime();
            List<byte[]> values = multiGetRaw(subDbKeys, seenOut);
            long seen = seenOut[0];
            long absentCount = 0, loadedCount = 0;
            for (int i = from; i < to; i++) {
                LodNodeKey key = missKeys.get(i);
                byte[] raw = values.get(i - from);
                Stored decoded = raw == null ? null : decodeOrHeal(raw, key.x(), key.y(), key.z());
                if (decoded == null) {
                    absentCount++;
                    recordAbsent(key.packed(), key, seen);
                    if (epoch.get() != seen) {
                        Stored concurrent = lookupCachedOnly(key.packed(), key);
                        if (concurrent != null) result.put(key, concurrent);
                    }
                } else {
                    loadedCount++;
                    result.put(key, decoded);
                }
            }
            if (absentCount > 0) absent.add(absentCount);
            if (loadedCount > 0) loads.add(loadedCount);
            loadNanos.add(System.nanoTime() - loadStarted);
        }
        return result;
    }

    private List<byte[]> multiGetRaw(List<byte[]> dbKeys, long[] seenEpochOut) throws IOException {
        life.readLock().lock();
        try {
            if (closed) throw new IOException("ID section store closed");
            seenEpochOut[0] = epoch.get();
            return db.multiGetAsList(reads, dbKeys);
        } catch (RocksDBException failure) {
            throw new IOException("Cannot batch-read ID sections", failure);
        } finally {
            life.readLock().unlock();
        }
    }

    /**
     * The 18³ window around section {@code key} (core plus one cell of each neighbour), cells as {@code state << 8 | light}
     * indexed x + z*18 + y*324 with the core at 1..16; cells of absent neighbours are {@link IdNode#UNKNOWN}. Returns the
     * number of absent sections among the 27.
     */
    public int window(LodNodeKey key, int[] out) throws IOException {
        touchReadActivity();
        long started = System.nanoTime();
        int missing = 0;
        int kx = key.x(), ky = key.y(), kz = key.z();
        for (int dy = -1; dy <= 1; dy++) {
            for (int dz = -1; dz <= 1; dz++) {
                for (int dx = -1; dx <= 1; dx++) {
                    Stored stored = getSection(kx + dx, ky + dy, kz + dz, dx == 0 && dy == 0 && dz == 0 ? key : null);
                    if (stored == null) missing++;
                    if (dx == 0 && dy == 0 && dz == 0) {
                        if (stored == null) {
                            fillCentreUnknown(out);
                        } else {
                            copyCentre(stored, out);
                        }
                    } else {
                        copyNeighbourLayer(stored, dx, dy, dz, out);
                    }
                }
            }
        }
        windows.increment();
        windowMissing.add(missing);
        windowNanos.add(System.nanoTime() - started);
        return missing;
    }

    private static void fillCentreUnknown(int[] out) {
        for (int y = 0; y < 16; y++) {
            int yBase = 1 + (y + 1) * 324;
            for (int z = 0; z < 16; z++) {
                int row = yBase + (z + 1) * 18;
                Arrays.fill(out, row, row + 16, IdNode.UNKNOWN);
            }
        }
    }

    private static void copyCentre(Stored stored, int[] out) {
        stored.node().cellsIntoWindow(out, 1, 1, 1, 18, 324);
    }

    private static void copyNeighbourLayer(Stored stored, int dx, int dy, int dz, int[] out) {
        int x0 = dx < 0 ? 15 : 0, x1 = dx > 0 ? 0 : 15;
        int y0 = dy < 0 ? 15 : 0, y1 = dy > 0 ? 0 : 15;
        int z0 = dz < 0 ? 15 : 0, z1 = dz > 0 ? 0 : 15;
        int xStart = x0 + 1 + dx * 16;
        if (stored == null) {
            int span = x1 - x0 + 1;
            for (int y = y0; y <= y1; y++) {
                int wyBase = (y + 1 + dy * 16) * 324;
                for (int z = z0; z <= z1; z++) {
                    int at = wyBase + (z + 1 + dz * 16) * 18 + xStart;
                    if (span == 1) out[at] = IdNode.UNKNOWN;
                    else Arrays.fill(out, at, at + span, IdNode.UNKNOWN);
                }
            }
            return;
        }
        IdNode node = stored.node();
        if (node.uniformValue()) {
            int uniformCell = node.uniformCell();
            int span = x1 - x0 + 1;
            for (int y = y0; y <= y1; y++) {
                int wyBase = (y + 1 + dy * 16) * 324;
                for (int z = z0; z <= z1; z++) {
                    int at = wyBase + (z + 1 + dz * 16) * 18 + xStart;
                    if (span == 1) out[at] = uniformCell;
                    else Arrays.fill(out, at, at + span, uniformCell);
                }
            }
            return;
        }
        for (int y = y0; y <= y1; y++) {
            int wyBase = (y + 1 + dy * 16) * 324;
            int srcY = y * 256;
            for (int z = z0; z <= z1; z++) {
                int row = wyBase + (z + 1 + dz * 16) * 18 + 1 + dx * 16;
                int base = z * 16 + srcY;
                for (int x = x0; x <= x1; x++) out[row + x] = node.cell(base + x);
            }
        }
    }

    private CacheShard shardFor(long packed) {
        if (packed == LodNodeKey.UNPACKED) return shards[0];
        long h = packed * 0x9E3779B97F4A7C15L;
        return shards[(int) ((h ^ (h >>> 32)) & SHARD_MASK)];
    }

    private void putWrite(LodNodeKey key, Stored stored) {
        long packed = key.packed();
        CacheShard shard = shardFor(packed);
        long bytes = stored.bytes();
        synchronized (shard) {
            if (packed != LodNodeKey.UNPACKED) {
                shard.absent.remove(packed);
                if (readBudget > 0 && shard.read.containsKey(packed)) {
                    Stored old = shard.read.putAndMoveToLast(packed, stored);
                    long delta = bytes - old.bytes();
                    shard.readBytes += delta;
                    readTotalBytes.addAndGet(delta);
                } else if (writeBudget > 0 && bytes <= writeBudget) {
                    Stored old = shard.write.putAndMoveToLast(packed, stored);
                    long delta = bytes - (old == null ? 0L : old.bytes());
                    shard.writeBytes += delta;
                    writeTotalBytes.addAndGet(delta);
                    trimLocalWrite(shard);
                }
            } else {
                if (shard.unpackedAbsent != null) shard.unpackedAbsent.remove(key);
                if (readBudget > 0 && shard.unpackedRead != null && shard.unpackedRead.containsKey(key)) {
                    Stored old = shard.unpackedRead.put(key, stored);
                    long delta = bytes - old.bytes();
                    shard.readBytes += delta;
                    readTotalBytes.addAndGet(delta);
                } else if (writeBudget > 0 && bytes <= writeBudget) {
                    if (shard.unpackedWrite == null) shard.unpackedWrite = new HashMap<>(4);
                    Stored old = shard.unpackedWrite.put(key, stored);
                    long delta = bytes - (old == null ? 0L : old.bytes());
                    shard.writeBytes += delta;
                    writeTotalBytes.addAndGet(delta);
                    trimLocalWrite(shard);
                }
            }
        }
    }

    private Stored putLoaded(long packed, LodNodeKey keyOrNull, Stored stored, long seenEpoch) {
        long cap = effectiveReadBudget();
        if (cap <= 0 || stored.bytes() > cap) {
            Stored existing = lookupCachedOnly(packed, keyOrNull);
            return existing != null ? existing : stored;
        }
        CacheShard shard = shardFor(packed);
        boolean trimRead = false;
        synchronized (shard) {
            if (packed != LodNodeKey.UNPACKED) {
                Stored cur = shard.read.getAndMoveToLast(packed);
                if (cur != null) return cur;
                cur = shard.write.get(packed);
                if (cur != null) return cur;
                if (epoch.get() != seenEpoch) return stored;
                shard.absent.remove(packed);
                trimRead = insertReadInShard(shard, packed, null, stored);
            } else {
                if (keyOrNull == null) return stored;
                LodNodeKey key = keyOrNull;
                if (shard.unpackedRead != null) {
                    Stored cur = shard.unpackedRead.get(key);
                    if (cur != null) return cur;
                }
                if (shard.unpackedWrite != null) {
                    Stored cur = shard.unpackedWrite.get(key);
                    if (cur != null) return cur;
                }
                if (epoch.get() != seenEpoch) return stored;
                if (shard.unpackedAbsent != null) shard.unpackedAbsent.remove(key);
                trimRead = insertReadInShard(shard, packed, key, stored);
            }
        }
        if (trimRead) trimGlobalRead();
        return stored;
    }

    private boolean insertReadInShard(CacheShard shard, long packed, LodNodeKey key, Stored stored) {
        long cap = effectiveReadBudget();
        if (cap <= 0 || stored.bytes() > cap) return false;
        long bytes = stored.bytes();
        if (packed != LodNodeKey.UNPACKED) {
            Stored old = shard.read.putAndMoveToLast(packed, stored);
            long delta = bytes - (old == null ? 0L : old.bytes());
            shard.readBytes += delta;
            readTotalBytes.addAndGet(delta);
        } else {
            if (shard.unpackedRead == null) shard.unpackedRead = new HashMap<>(4);
            Stored old = shard.unpackedRead.put(key, stored);
            long delta = bytes - (old == null ? 0L : old.bytes());
            shard.readBytes += delta;
            readTotalBytes.addAndGet(delta);
        }
        long localCap = Math.max(bytes, (cap * 3L) / (SHARDS * 2L));
        while (!shard.read.isEmpty() && shard.readBytes > localCap && readTotalBytes.get() > cap) {
            Stored evicted = shard.read.removeFirst();
            long eb = evicted.bytes();
            shard.readBytes -= eb;
            readTotalBytes.addAndGet(-eb);
        }
        return readTotalBytes.get() > cap;
    }

    private void trimLocalWrite(CacheShard shard) {
        long localCap = Math.max(4096L, (writeBudget * 3L) / (SHARDS * 2L));
        while (!shard.write.isEmpty() && shard.writeBytes > localCap && writeTotalBytes.get() > writeBudget) {
            Stored evicted = shard.write.removeFirst();
            long eb = evicted.bytes();
            shard.writeBytes -= eb;
            writeTotalBytes.addAndGet(-eb);
        }
    }

    private void trimGlobalRead() {
        if (!trimmingRead.compareAndSet(false, true)) return;
        try {
            long cap = effectiveReadBudget();
            long target = cap - (cap >>> 4);
            for (int spins = 0; spins < SHARDS * 2 && readTotalBytes.get() > target; spins++) {
                CacheShard peer = shards[readEvictCursor.getAndIncrement() & SHARD_MASK];
                synchronized (peer) {
                    for (int n = 0; n < 8 && !peer.read.isEmpty() && readTotalBytes.get() > target; n++) {
                        Stored evicted = peer.read.removeFirst();
                        long eb = evicted.bytes();
                        peer.readBytes -= eb;
                        readTotalBytes.addAndGet(-eb);
                    }
                    if (peer.unpackedRead != null && !peer.unpackedRead.isEmpty() && readTotalBytes.get() > target) {
                        var it = peer.unpackedRead.values().iterator();
                        while (it.hasNext() && readTotalBytes.get() > target) {
                            long eb = it.next().bytes();
                            it.remove();
                            peer.readBytes -= eb;
                            readTotalBytes.addAndGet(-eb);
                        }
                    }
                }
            }
        } finally {
            trimmingRead.set(false);
        }
    }

    /**
     * Trims the shard read cache down toward {@code floorBytes} once section/window reads have been idle for {@code idleNanos}.
     * Data stays durable in RocksDB and reloads transparently on subsequent misses.
     */
    public long trimIdleReadCache(long idleNanos, long floorBytes) {
        if (closed || readBudget <= 0L) return 0L;
        long now = System.nanoTime();
        if ((now - lastReadActivityNanos) < Math.max(0L, idleNanos)) return 0L;
        long target = Math.min(effectiveReadBudget(), Math.max(0L, floorBytes));
        long before = readTotalBytes.get();
        if (before <= target) return 0L;
        if (!trimmingRead.compareAndSet(false, true)) return 0L;
        try {
            int emptySweeps = 0;
            for (int step = 0; step < SHARDS * 8 && readTotalBytes.get() > target && emptySweeps < SHARDS; step++) {
                CacheShard peer = shards[readEvictCursor.getAndIncrement() & SHARD_MASK];
                boolean removedAny = false;
                synchronized (peer) {
                    for (int n = 0; n < 32 && !peer.read.isEmpty() && readTotalBytes.get() > target; n++) {
                        Stored evicted = peer.read.removeFirst();
                        long eb = evicted.bytes();
                        peer.readBytes -= eb;
                        readTotalBytes.addAndGet(-eb);
                        removedAny = true;
                    }
                    if (peer.unpackedRead != null && !peer.unpackedRead.isEmpty() && readTotalBytes.get() > target) {
                        var it = peer.unpackedRead.values().iterator();
                        while (it.hasNext() && readTotalBytes.get() > target) {
                            long eb = it.next().bytes();
                            it.remove();
                            peer.readBytes -= eb;
                            readTotalBytes.addAndGet(-eb);
                            removedAny = true;
                        }
                    }
                }
                if (removedAny) emptySweeps = 0;
                else emptySweeps++;
            }
        } finally {
            trimmingRead.set(false);
        }
        long after = readTotalBytes.get();
        return Math.max(0L, before - after);
    }

    private void trimGlobalWrite() {
        if (!trimmingWrite.compareAndSet(false, true)) return;
        try {
            long target = writeBudget - (writeBudget >>> 4);
            for (int spins = 0; spins < SHARDS * 2 && writeTotalBytes.get() > target; spins++) {
                CacheShard peer = shards[writeEvictCursor.getAndIncrement() & SHARD_MASK];
                synchronized (peer) {
                    for (int n = 0; n < 16 && !peer.write.isEmpty() && writeTotalBytes.get() > target; n++) {
                        Stored evicted = peer.write.removeFirst();
                        long eb = evicted.bytes();
                        peer.writeBytes -= eb;
                        writeTotalBytes.addAndGet(-eb);
                    }
                    if (peer.unpackedWrite != null && !peer.unpackedWrite.isEmpty() && writeTotalBytes.get() > target) {
                        var it = peer.unpackedWrite.values().iterator();
                        while (it.hasNext() && writeTotalBytes.get() > target) {
                            long eb = it.next().bytes();
                            it.remove();
                            peer.writeBytes -= eb;
                            writeTotalBytes.addAndGet(-eb);
                        }
                    }
                }
            }
        } finally {
            trimmingWrite.set(false);
        }
    }

    private void recordAbsent(long packed, LodNodeKey keyOrNull, long seenEpoch) {
        recordExistence(packed, keyOrNull, false, seenEpoch);
    }

    private void recordExistence(long packed, LodNodeKey keyOrNull, boolean exists, long seenEpoch) {
        if (epoch.get() != seenEpoch) return;
        CacheShard shard = shardFor(packed);
        synchronized (shard) {
            if (epoch.get() != seenEpoch) return;
            if (packed != LodNodeKey.UNPACKED) {
                if (shard.read.containsKey(packed) || shard.write.containsKey(packed)) return;
                if (exists) {
                    shard.absent.remove(packed);
                    if (shard.present.size() >= ABSENT_PER_SHARD) shard.present.clear();
                    shard.present.add(packed);
                } else {
                    shard.present.remove(packed);
                    if (shard.absent.size() >= ABSENT_PER_SHARD) shard.absent.clear();
                    shard.absent.add(packed);
                }
            } else if (keyOrNull != null) {
                if ((shard.unpackedRead != null && shard.unpackedRead.containsKey(keyOrNull))
                        || (shard.unpackedWrite != null && shard.unpackedWrite.containsKey(keyOrNull))) return;
                if (exists) {
                    if (shard.unpackedAbsent != null) shard.unpackedAbsent.remove(keyOrNull);
                    if (shard.unpackedPresent == null) shard.unpackedPresent = new HashSet<>(4);
                    if (shard.unpackedPresent.size() >= ABSENT_PER_SHARD) shard.unpackedPresent.clear();
                    shard.unpackedPresent.add(keyOrNull);
                } else {
                    if (shard.unpackedPresent != null) shard.unpackedPresent.remove(keyOrNull);
                    if (shard.unpackedAbsent == null) shard.unpackedAbsent = new HashSet<>(4);
                    if (shard.unpackedAbsent.size() >= ABSENT_PER_SHARD) shard.unpackedAbsent.clear();
                    shard.unpackedAbsent.add(keyOrNull);
                }
            }
        }
    }

    private static final ThreadLocal<int[]> WINDOW_CENTRE = ThreadLocal.withInitial(() -> new int[IdNode.CELLS]);
    private static final ThreadLocal<byte[]> NODE_KEY_SCRATCH = ThreadLocal.withInitial(() -> new byte[13]);
    private static final ThreadLocal<Holder<byte[]>> CONTAINS_HOLDER = ThreadLocal.withInitial(Holder::new);

    private static byte[] fillNodeKey(int x, int y, int z, byte[] out) {
        out[0] = 'n';
        putIntBE(out, 1, x ^ Integer.MIN_VALUE);
        putIntBE(out, 5, z ^ Integer.MIN_VALUE);
        putIntBE(out, 9, y ^ Integer.MIN_VALUE);
        return out;
    }

    private static void putIntBE(byte[] out, int off, int value) {
        out[off] = (byte) (value >>> 24);
        out[off + 1] = (byte) (value >>> 16);
        out[off + 2] = (byte) (value >>> 8);
        out[off + 3] = (byte) value;
    }

    private static byte[] nameKey(char kind, int id) { return ByteBuffer.allocate(5).put((byte) kind).putInt(id).array(); }

    /** Monotonic store generation, below {@code 1L << 62}, incremented when palette mismatch clears the store. */
    public long generation() { return generation; }

    private long readGeneration(RocksDB handle) throws IOException {
        byte[] raw;
        try {
            raw = handle.get(reads, GENERATION_KEY);
        } catch (RocksDBException failure) {
            throw new IOException("Cannot read ID section store generation", failure);
        }
        if (raw == null) return 1L;
        if (raw.length != 8) throw new IOException("Invalid ID section store generation");
        long value = ByteBuffer.wrap(raw).getLong();
        return value > 0 && value < (1L << 62) ? value : 1L;
    }

    private void writeGenerationLocked(long value) throws IOException {
        byte[] bytes = ByteBuffer.allocate(8).putLong(value).array();
        try {
            db.put(writes, GENERATION_KEY, bytes);
        } catch (RocksDBException failure) {
            throw new IOException("Cannot persist ID section store generation", failure);
        }
    }

    /**
     * Binds the stored state and biome names to the session palette, in ID order, so stored sections keep their meaning.
     * Call before the palette assigns anything else. A palette that already names an ID differently (an ID assigned
     * before the store opened) makes the stored sections meaningless: they are deleted and false is returned.
     */
    public boolean bindPalette() throws IOException {
        synchronized (writer) {
            life.readLock().lock();
            try {
                if (closed) throw new IOException("ID section store closed");
                long current = readGeneration(db);
                var states = namesLocked('p');
                var biomes = namesLocked('b');
                boolean consistent = true;
                for (int id = 0; id < states.size() && consistent; id++) consistent = palette.state(states.get(id)) == id;
                for (int id = 0; id < biomes.size() && consistent; id++) consistent = palette.biome(biomes.get(id)) == id;
                if (consistent) {
                    storedStates = states.size();
                    storedBiomes = biomes.size();
                    generation = current;
                    writeGenerationLocked(current);
                    return true;
                }
                try {
                    db.deleteRange(new byte[]{0}, new byte[]{(byte) 0xff});
                } catch (RocksDBException failure) {
                    throw new IOException("Cannot clear ID section store", failure);
                }
                long next = current + 1L >= (1L << 62) ? 1L : current + 1L;
                writeGenerationLocked(next);
                generation = next;
                clearCache();
                storedStates = 0;
                storedBiomes = 0;
                resets++;
                return false;
            } finally {
                life.readLock().unlock();
            }
        }
    }

    private java.util.List<String> namesLocked(char kind) {
        var out = new java.util.ArrayList<String>();
        try (var iterator = db.newIterator(reads)) {
            for (iterator.seek(nameKey(kind, 0)); iterator.isValid(); iterator.next()) {
                byte[] key = iterator.key();
                if (key.length != 5 || key[0] != kind) break;
                if (ByteBuffer.wrap(key, 1, 4).getInt() != out.size()) break;
                out.add(new String(iterator.value(), StandardCharsets.UTF_8));
            }
        }
        return out;
    }

    /** Every stored section key (benches and tools). */
    public java.util.List<LodNodeKey> keys() {
        life.readLock().lock();
        try {
            if (closed) return java.util.List.of();
            var out = new java.util.ArrayList<LodNodeKey>();
            try (var iterator = db.newIterator(reads)) {
                for (iterator.seek(new byte[]{'n'}); iterator.isValid(); iterator.next()) {
                    byte[] key = iterator.key();
                    if (key.length != 13 || key[0] != 'n') break;
                    var in = ByteBuffer.wrap(key, 1, 12);
                    int x = in.getInt() ^ Integer.MIN_VALUE, z = in.getInt() ^ Integer.MIN_VALUE, y = in.getInt() ^ Integer.MIN_VALUE;
                    out.add(new LodNodeKey(0, x, y, z));
                }
            }
            return out;
        } finally {
            life.readLock().unlock();
        }
    }

    private static int readIntBE(byte[] src, int off) {
        return ((src[off] & 0xFF) << 24)
                | ((src[off + 1] & 0xFF) << 16)
                | ((src[off + 2] & 0xFF) << 8)
                | (src[off + 3] & 0xFF);
    }

    /** Visits every persisted L0 section key sequentially without value decoding, allocating per-key buffers, or polluting blockCache. */
    public void forEachKey(java.util.function.Consumer<LodNodeKey> consumer) throws IOException {
        forEachPackedKey(
                pk -> consumer.accept(LodNodeKey.unpack(pk)),
                consumer,
                null);
    }

    /** Visits every persisted L0 section key sequentially in packed form when representable, supporting cancellation. */
    public void forEachPackedKey(
            java.util.function.LongConsumer packedConsumer,
            java.util.function.Consumer<LodNodeKey> unpackedConsumer,
            java.util.function.BooleanSupplier cancelled) throws IOException {
        life.readLock().lock();
        try {
            if (closed) throw new IOException("ID section store closed");
            try (var scanOpts = new ReadOptions().setFillCache(false).setVerifyChecksums(false).setReadaheadSize(2L << 20);
                 var iterator = db.newIterator(scanOpts)) {
                int steps = 0;
                for (iterator.seek(new byte[]{'n'}); iterator.isValid(); iterator.next()) {
                    if ((steps++ & 255) == 0 && cancelled != null && cancelled.getAsBoolean()) break;
                    byte[] key = iterator.key();
                    if (key.length != 13 || key[0] != 'n') break;
                    int x = readIntBE(key, 1) ^ Integer.MIN_VALUE;
                    int z = readIntBE(key, 5) ^ Integer.MIN_VALUE;
                    int y = readIntBE(key, 9) ^ Integer.MIN_VALUE;
                    long packed = LodNodeKey.pack(0, x, y, z);
                    if (packed != LodNodeKey.UNPACKED) packedConsumer.accept(packed);
                    else unpackedConsumer.accept(new LodNodeKey(0, x, y, z));
                }
            }
        } finally {
            life.readLock().unlock();
        }
    }

    /** Drops every cached section (benches: cold reads). */
    public void clearCache() {
        epoch.incrementAndGet();
        for (CacheShard shard : shards) {
            synchronized (shard) {
                long rb = shard.readBytes;
                long wb = shard.writeBytes;
                shard.read.clear();
                shard.write.clear();
                shard.absent.clear();
                shard.present.clear();
                if (shard.unpackedRead != null) shard.unpackedRead.clear();
                if (shard.unpackedWrite != null) shard.unpackedWrite.clear();
                if (shard.unpackedAbsent != null) shard.unpackedAbsent.clear();
                if (shard.unpackedPresent != null) shard.unpackedPresent.clear();
                shard.readBytes = 0L;
                shard.writeBytes = 0L;
                if (rb != 0L) readTotalBytes.addAndGet(-rb);
                if (wb != 0L) writeTotalBytes.addAndGet(-wb);
            }
        }
    }

    private static int[] compact(int[] noise) {
        if (noise == null || noise.length <= 1) return noise;
        int first = noise[0];
        for (int i = 1; i < noise.length; i++) if (noise[i] != first) return noise;
        return new int[]{first};
    }

    void flushForTest() throws IOException {
        life.readLock().lock();
        try {
            if (closed) throw new IOException("ID section store closed");
            try (var opts = new FlushOptions().setWaitForFlush(true)) {
                db.flush(opts);
            }
        } catch (RocksDBException failure) {
            throw new IOException("Cannot flush ID section store", failure);
        } finally {
            life.readLock().unlock();
        }
    }

    public Map<String, Long> stats() {
        long sections = 0L;
        long absents = 0L;
        for (CacheShard shard : shards) {
            synchronized (shard) {
                sections += shard.read.size() + shard.write.size()
                        + (shard.unpackedRead == null ? 0L : shard.unpackedRead.size())
                        + (shard.unpackedWrite == null ? 0L : shard.unpackedWrite.size());
                absents += shard.absent.size() + (shard.unpackedAbsent == null ? 0L : shard.unpackedAbsent.size());
            }
        }
        var out = new LinkedHashMap<String, Long>();
        out.put("idStorePuts", puts.sum());
        out.put("idStorePutBytes", putBytes.sum());
        out.put("idStorePutNanos", putNanos.sum());
        out.put("idStoreEncodeNanos", encodeNanos.sum());
        out.put("idStoreGets", gets.sum());
        out.put("idStoreCacheHits", cacheHits.sum());
        out.put("idStoreLoads", loads.sum());
        out.put("idStoreLoadNanos", loadNanos.sum());
        out.put("idStoreAbsent", absent.sum());
        out.put("idStoreWindows", windows.sum());
        out.put("idStoreWindowNanos", windowNanos.sum());
        out.put("idStoreWindowMissing", windowMissing.sum());
        out.put("idStoreResets", resets);
        out.put("idStoreCorruptDiscards", corruptLogCount.get());
        out.put("idStoreAbsentHits", absentHits.sum());
        out.put("idStoreAbsentKeys", absents);
        out.put("idStoreCacheSections", sections);
        out.put("idStoreCacheBytes", readTotalBytes.get() + writeTotalBytes.get());
        life.readLock().lock();
        try {
            if (!closed) {
                out.put("idStoreMemtableBytes", Long.parseLong(db.getProperty("rocksdb.cur-size-all-mem-tables")));
                out.put("idStoreBlockCacheBytes", blockCache.getUsage());
            }
        } catch (RocksDBException | NumberFormatException ignored) {
        } finally {
            life.readLock().unlock();
        }
        return out;
    }

    @Override
    public void close() {
        life.writeLock().lock();
        try {
            if (closed) return;
            closed = true;
            db.close();
            writes.close();
            reads.close();
            options.close();
            bloomFilter.close();
            blockCache.close();
        } finally {
            life.writeLock().unlock();
        }
        clearCache();
    }
}
