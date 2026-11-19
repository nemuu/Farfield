package dev.farfield.client.render;

import dev.farfield.client.cache.WorkingSetCheckpoint.Source;
import dev.farfield.lod.hierarchy.LodNodeKey;
import it.unimi.dsi.fastutil.HashCommon;
import it.unimi.dsi.fastutil.objects.Object2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.objects.ObjectOpenHashSet;
import java.util.*;
import java.util.function.BiConsumer;

/**
 * Owner-thread metadata mirror backed by a sharded copy-on-write map.
 * Snapshot publication clones only dirty shards so steady-state updates avoid persistent-trie allocations.
 */
public final class CheckpointIndex {
    public static final long MAX_BYTES = 16L * 1024 * 1024;
    private static final int SHARDS = 256;
    private static final int SHARD_MASK = SHARDS - 1;
    private static final String[] EMPTY_KEYS = new String[0];

    public record Snapshot(Map<LodNodeKey, Source> entries, long bytes) {}

    private static final class Material {
        final String value;
        int references;

        Material(String value) {
            this.value = value;
        }
    }

    private static final class Palette {
        final List<String> list;
        int references;

        Palette(List<String> list) {
            this.list = list;
        }
    }

    @SuppressWarnings("unchecked")
    private final Object2ObjectOpenHashMap<LodNodeKey, Source>[] mutableShards = new Object2ObjectOpenHashMap[SHARDS];
    @SuppressWarnings("unchecked")
    private final Map<LodNodeKey, Source>[] frozenShards = new Map[SHARDS];
    private final long[] dirtyMask = new long[SHARDS >>> 6];
    private final Map<String, Material> materials = new HashMap<>();
    private final Map<List<String>, Palette> palettes = new HashMap<>();
    private final ObjectOpenHashSet<String> unseenScratch = new ObjectOpenHashSet<>();
    private final ArrayList<String> paletteScratch = new ArrayList<>();
    private int totalSize;
    private long bytes, skipped, revision, membershipRevision;

    public CheckpointIndex() {
        Arrays.fill(frozenShards, Map.of());
    }

    private static int shardIndex(LodNodeKey key) {
        // Mix into high bits so shard partitioning stays orthogonal to fastutil's low-bit table mask.
        return (HashCommon.mix(key.hashCode()) >>> 24) & SHARD_MASK;
    }

    private static long references(int materialCount) {
        return 160L + materialCount * 8L;
    }

    private static long references(Source source) {
        return references(source.materials().size());
    }

    private static long stringBytes(String value) {
        return 160L + value.length() * 2L;
    }

    private void markDirty(int shard) {
        dirtyMask[shard >>> 6] |= 1L << (shard & 63);
    }

    public void put(RenderTile tile) {
        var key = tile.key();
        int shard = shardIndex(key);
        var map = mutableShards[shard];
        var old = map == null ? null : map.get(key);
        var stamp = tile.cacheStamp();
        // A stamp names immutable content; geometry packing does not change its materials.
        if (old != null && Objects.equals(old.stamp(), stamp)) {
            return;
        }

        String[] rawKeys = stamp == null ? EMPTY_KEYS : tile.mesh().materialKeys();
        long cost = references(rawKeys.length);
        long previous = old == null ? 0L : references(old);
        if (rawKeys.length > 0) {
            unseenScratch.clear();
            for (String value : rawKeys) {
                if (!materials.containsKey(value) && unseenScratch.add(value)) {
                    cost += stringBytes(value);
                }
            }
            unseenScratch.clear();
        }
        if (cost > MAX_BYTES - (bytes - previous)) {
            remove(key);
            skipped++;
            return;
        }

        boolean wasPresent = old != null;
        if (old != null) {
            bytes -= references(old);
            releaseMaterials(old.materials());
        }

        List<String> canonical = acquireMaterials(rawKeys);
        var next = new Source(stamp, canonical);
        if (map == null) {
            map = new Object2ObjectOpenHashMap<>();
            mutableShards[shard] = map;
        }
        map.put(key, next);
        markDirty(shard);
        bytes += references(next);
        revision++;
        if (!wasPresent) {
            totalSize++;
            membershipRevision++;
        }
    }

    private List<String> acquireMaterials(String[] rawKeys) {
        if (rawKeys.length == 0) {
            return List.of();
        }
        paletteScratch.clear();
        paletteScratch.ensureCapacity(rawKeys.length);
        for (String value : rawKeys) {
            var material = materials.get(value);
            if (material == null) {
                material = new Material(value);
                materials.put(value, material);
                bytes += stringBytes(value);
            }
            material.references++;
            paletteScratch.add(material.value);
        }
        var palette = palettes.get(paletteScratch);
        if (palette == null) {
            var frozen = List.copyOf(paletteScratch);
            palette = new Palette(frozen);
            palettes.put(frozen, palette);
        }
        palette.references++;
        paletteScratch.clear();
        return palette.list;
    }

    private void releaseMaterials(List<String> list) {
        if (list.isEmpty()) {
            return;
        }
        var palette = palettes.get(list);
        if (palette != null && --palette.references == 0) {
            palettes.remove(palette.list);
        }
        for (String value : list) {
            var material = materials.get(value);
            if (material != null && --material.references == 0) {
                materials.remove(value);
                bytes -= stringBytes(value);
            }
        }
    }

    public void remove(LodNodeKey key) {
        int shard = shardIndex(key);
        var map = mutableShards[shard];
        if (map == null) {
            return;
        }
        var old = map.remove(key);
        if (old == null) {
            return;
        }
        if (map.isEmpty()) {
            mutableShards[shard] = null;
        }
        markDirty(shard);
        bytes -= references(old);
        releaseMaterials(old.materials());
        totalSize--;
        revision++;
        membershipRevision++;
    }

    public Snapshot snapshot() {
        for (int word = 0; word < dirtyMask.length; word++) {
            long bits = dirtyMask[word];
            if (bits == 0L) {
                continue;
            }
            dirtyMask[word] = 0L;
            while (bits != 0L) {
                int bit = Long.numberOfTrailingZeros(bits);
                int shard = (word << 6) + bit;
                var map = mutableShards[shard];
                frozenShards[shard] = (map == null || map.isEmpty()) ? Map.of() : Map.copyOf(map);
                bits &= bits - 1L;
            }
        }
        return new Snapshot(new ShardedSnapshotMap(frozenShards.clone(), totalSize), bytes);
    }

    public long bytes() {
        return bytes;
    }

    public long skipped() {
        return skipped;
    }

    public long revision() {
        return revision;
    }

    public long membershipRevision() {
        return membershipRevision;
    }

    public void clear() {
        for (int s = 0; s < SHARDS; s++) {
            if (mutableShards[s] != null) {
                mutableShards[s] = null;
                markDirty(s);
            }
        }
        materials.clear();
        palettes.clear();
        unseenScratch.clear();
        paletteScratch.clear();
        totalSize = 0;
        bytes = skipped = 0L;
        revision++;
        membershipRevision++;
    }

    private static final class ShardedSnapshotMap extends AbstractMap<LodNodeKey, Source> {
        private final Map<LodNodeKey, Source>[] shards;
        private final int size;
        private Set<Entry<LodNodeKey, Source>> entrySet;
        private Set<LodNodeKey> keySet;

        ShardedSnapshotMap(Map<LodNodeKey, Source>[] shards, int size) {
            this.shards = shards;
            this.size = size;
        }

        @Override
        public int size() {
            return size;
        }

        @Override
        public boolean isEmpty() {
            return size == 0;
        }

        @Override
        public boolean containsKey(Object key) {
            if (!(key instanceof LodNodeKey nodeKey)) {
                return false;
            }
            return shards[shardIndex(nodeKey)].containsKey(nodeKey);
        }

        @Override
        public Source get(Object key) {
            if (!(key instanceof LodNodeKey nodeKey)) {
                return null;
            }
            return shards[shardIndex(nodeKey)].get(nodeKey);
        }

        @Override
        public void forEach(BiConsumer<? super LodNodeKey, ? super Source> action) {
            Objects.requireNonNull(action);
            for (var shard : shards) {
                if (!shard.isEmpty()) {
                    shard.forEach(action);
                }
            }
        }

        @Override
        public Set<LodNodeKey> keySet() {
            if (keySet == null) {
                keySet = new AbstractSet<>() {
                    @Override
                    public int size() {
                        return size;
                    }

                    @Override
                    public boolean isEmpty() {
                        return size == 0;
                    }

                    @Override
                    public boolean contains(Object o) {
                        return containsKey(o);
                    }

                    @Override
                    public Iterator<LodNodeKey> iterator() {
                        var entries = entrySet().iterator();
                        return new Iterator<>() {
                            @Override
                            public boolean hasNext() {
                                return entries.hasNext();
                            }

                            @Override
                            public LodNodeKey next() {
                                return entries.next().getKey();
                            }
                        };
                    }

                    @Override
                    public void clear() {
                        throw new UnsupportedOperationException();
                    }
                };
            }
            return keySet;
        }

        @Override
        public Set<Entry<LodNodeKey, Source>> entrySet() {
            if (entrySet == null) {
                entrySet = new AbstractSet<>() {
                    @Override
                    public int size() {
                        return size;
                    }

                    @Override
                    public boolean isEmpty() {
                        return size == 0;
                    }

                    @Override
                    public boolean contains(Object o) {
                        if (!(o instanceof Entry<?, ?> entry)) {
                            return false;
                        }
                        var value = get(entry.getKey());
                        return value != null && value.equals(entry.getValue());
                    }

                    @Override
                    public Iterator<Entry<LodNodeKey, Source>> iterator() {
                        return new ShardEntryIterator(shards);
                    }

                    @Override
                    public void clear() {
                        throw new UnsupportedOperationException();
                    }
                };
            }
            return entrySet;
        }

        @Override
        public Source put(LodNodeKey key, Source value) {
            throw new UnsupportedOperationException();
        }

        @Override
        public Source remove(Object key) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void putAll(Map<? extends LodNodeKey, ? extends Source> m) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void clear() {
            throw new UnsupportedOperationException();
        }
    }

    private static final class ShardEntryIterator implements Iterator<Map.Entry<LodNodeKey, Source>> {
        private final Map<LodNodeKey, Source>[] shards;
        private int shardIndex;
        private Iterator<Map.Entry<LodNodeKey, Source>> current = Collections.emptyIterator();

        ShardEntryIterator(Map<LodNodeKey, Source>[] shards) {
            this.shards = shards;
            advance();
        }

        private void advance() {
            while (!current.hasNext() && shardIndex < shards.length) {
                var shard = shards[shardIndex++];
                if (!shard.isEmpty()) {
                    current = shard.entrySet().iterator();
                }
            }
        }

        @Override
        public boolean hasNext() {
            return current.hasNext();
        }

        @Override
        public Map.Entry<LodNodeKey, Source> next() {
            var next = current.next();
            if (!current.hasNext()) {
                advance();
            }
            return next;
        }
    }
}
