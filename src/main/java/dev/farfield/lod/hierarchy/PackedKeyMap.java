package dev.farfield.lod.hierarchy;

import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.objects.Object2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.objects.ObjectIterator;
import java.util.AbstractCollection;
import java.util.AbstractMap;
import java.util.AbstractSet;
import java.util.Collection;
import java.util.Iterator;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.Set;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

/**
 * {@link Map} keyed by {@link LodNodeKey} without per-entry hash nodes or key-object retention
 * for coordinates fitting in the 64-bit {@link LodNodeKey#packed()} encoding.
 */
public final class PackedKeyMap<V> extends AbstractMap<LodNodeKey, V> {
    private final Long2ObjectOpenHashMap<V> packed;
    private Object2ObjectOpenHashMap<LodNodeKey, V> unpacked;

    private Set<LodNodeKey> keySetView;
    private Collection<V> valuesView;
    private Set<Entry<LodNodeKey, V>> entrySetView;

    public PackedKeyMap() {
        this(16);
    }

    public PackedKeyMap(int expected) {
        this.packed = new Long2ObjectOpenHashMap<>(Math.max(16, expected));
    }

    @Override
    public int size() {
        return packed.size() + (unpacked == null ? 0 : unpacked.size());
    }

    @Override
    public boolean isEmpty() {
        return packed.isEmpty() && (unpacked == null || unpacked.isEmpty());
    }

    @Override
    public boolean containsKey(Object key) {
        if (!(key instanceof LodNodeKey k)) return false;
        long pk = k.packed();
        if (pk != LodNodeKey.UNPACKED) return packed.containsKey(pk);
        return unpacked != null && unpacked.containsKey(k);
    }

    @Override
    public V get(Object key) {
        if (!(key instanceof LodNodeKey k)) return null;
        long pk = k.packed();
        if (pk != LodNodeKey.UNPACKED) return packed.get(pk);
        return unpacked == null ? null : unpacked.get(k);
    }

    @Override
    public V put(LodNodeKey key, V value) {
        Objects.requireNonNull(key);
        long pk = key.packed();
        if (pk != LodNodeKey.UNPACKED) return packed.put(pk, value);
        if (unpacked == null) unpacked = new Object2ObjectOpenHashMap<>(4);
        return unpacked.put(key, value);
    }

    @Override
    public V remove(Object key) {
        if (!(key instanceof LodNodeKey k)) return null;
        long pk = k.packed();
        if (pk != LodNodeKey.UNPACKED) return packed.remove(pk);
        if (unpacked == null) return null;
        V removed = unpacked.remove(k);
        if (unpacked.isEmpty()) unpacked = null;
        return removed;
    }

    @Override
    public void clear() {
        packed.clear();
        unpacked = null;
    }

    @Override
    public void forEach(BiConsumer<? super LodNodeKey, ? super V> action) {
        Objects.requireNonNull(action);
        for (var it = packed.long2ObjectEntrySet().fastIterator(); it.hasNext(); ) {
            var e = it.next();
            action.accept(LodNodeKey.unpack(e.getLongKey()), e.getValue());
        }
        if (unpacked != null) {
            unpacked.forEach(action);
        }
    }

    @Override
    public Set<LodNodeKey> keySet() {
        if (keySetView == null) keySetView = new KeySet();
        return keySetView;
    }

    @Override
    public Collection<V> values() {
        if (valuesView == null) valuesView = new Values();
        return valuesView;
    }

    @Override
    public Set<Entry<LodNodeKey, V>> entrySet() {
        if (entrySetView == null) entrySetView = new EntrySet();
        return entrySetView;
    }

    private final class KeySet extends AbstractSet<LodNodeKey> {
        @Override public int size() { return PackedKeyMap.this.size(); }
        @Override public boolean isEmpty() { return PackedKeyMap.this.isEmpty(); }
        @Override public boolean contains(Object o) { return PackedKeyMap.this.containsKey(o); }
        @Override public boolean remove(Object o) {
            if (!PackedKeyMap.this.containsKey(o)) return false;
            PackedKeyMap.this.remove(o);
            return true;
        }
        @Override public void clear() { PackedKeyMap.this.clear(); }
        @Override public Iterator<LodNodeKey> iterator() { return new KeyIterator(); }
    }

    private final class Values extends AbstractCollection<V> {
        @Override public int size() { return PackedKeyMap.this.size(); }
        @Override public boolean isEmpty() { return PackedKeyMap.this.isEmpty(); }
        @Override public void clear() { PackedKeyMap.this.clear(); }
        @Override public void forEach(Consumer<? super V> action) {
            Objects.requireNonNull(action);
            packed.values().forEach(action);
            if (unpacked != null) unpacked.values().forEach(action);
        }
        @Override public Iterator<V> iterator() { return new ValueIterator(); }
    }

    private final class EntrySet extends AbstractSet<Entry<LodNodeKey, V>> {
        @Override public int size() { return PackedKeyMap.this.size(); }
        @Override public boolean isEmpty() { return PackedKeyMap.this.isEmpty(); }
        @Override public void clear() { PackedKeyMap.this.clear(); }
        @Override public boolean contains(Object o) {
            if (!(o instanceof Entry<?, ?> e)) return false;
            if (!(e.getKey() instanceof LodNodeKey k)) return false;
            if (!PackedKeyMap.this.containsKey(k)) return false;
            return Objects.equals(PackedKeyMap.this.get(k), e.getValue());
        }
        @Override public boolean remove(Object o) {
            if (!contains(o)) return false;
            PackedKeyMap.this.remove(((Entry<?, ?>) o).getKey());
            return true;
        }
        @Override public Iterator<Entry<LodNodeKey, V>> iterator() { return new MapEntryIterator(); }
    }

    private final class KeyIterator implements Iterator<LodNodeKey> {
        private final it.unimi.dsi.fastutil.longs.LongIterator packedIt = packed.keySet().iterator();
        private final Iterator<LodNodeKey> unpackedIt = unpacked == null ? null : unpacked.keySet().iterator();
        private boolean onUnpacked;

        @Override
        public boolean hasNext() {
            return packedIt.hasNext() || (unpackedIt != null && unpackedIt.hasNext());
        }

        @Override
        public LodNodeKey next() {
            if (packedIt.hasNext()) {
                onUnpacked = false;
                return LodNodeKey.unpack(packedIt.nextLong());
            }
            if (unpackedIt != null && unpackedIt.hasNext()) {
                onUnpacked = true;
                return unpackedIt.next();
            }
            throw new NoSuchElementException();
        }

        @Override
        public void remove() {
            if (onUnpacked) {
                unpackedIt.remove();
            } else {
                packedIt.remove();
            }
        }
    }

    private final class ValueIterator implements Iterator<V> {
        private final Iterator<V> packedIt = packed.values().iterator();
        private final Iterator<V> unpackedIt = unpacked == null ? null : unpacked.values().iterator();
        private boolean onUnpacked;

        @Override
        public boolean hasNext() {
            return packedIt.hasNext() || (unpackedIt != null && unpackedIt.hasNext());
        }

        @Override
        public V next() {
            if (packedIt.hasNext()) {
                onUnpacked = false;
                return packedIt.next();
            }
            if (unpackedIt != null && unpackedIt.hasNext()) {
                onUnpacked = true;
                return unpackedIt.next();
            }
            throw new NoSuchElementException();
        }

        @Override
        public void remove() {
            if (onUnpacked) {
                unpackedIt.remove();
            } else {
                packedIt.remove();
            }
        }
    }

    private final class MapEntryIterator implements Iterator<Entry<LodNodeKey, V>> {
        private final ObjectIterator<Long2ObjectMap.Entry<V>> packedIt = packed.long2ObjectEntrySet().fastIterator();
        private final Iterator<Entry<LodNodeKey, V>> unpackedIt = unpacked == null ? null : unpacked.entrySet().iterator();
        private boolean onUnpacked;

        @Override
        public boolean hasNext() {
            return packedIt.hasNext() || (unpackedIt != null && unpackedIt.hasNext());
        }

        @Override
        public Entry<LodNodeKey, V> next() {
            if (packedIt.hasNext()) {
                onUnpacked = false;
                Long2ObjectMap.Entry<V> e = packedIt.next();
                return new PackedEntry(e.getLongKey(), e.getValue());
            }
            if (unpackedIt != null && unpackedIt.hasNext()) {
                onUnpacked = true;
                return unpackedIt.next();
            }
            throw new NoSuchElementException();
        }

        @Override
        public void remove() {
            if (onUnpacked) {
                unpackedIt.remove();
            } else {
                packedIt.remove();
            }
        }
    }

    private final class PackedEntry implements Entry<LodNodeKey, V> {
        private final long pk;
        private V value;
        private LodNodeKey unpackedKey;

        PackedEntry(long pk, V value) {
            this.pk = pk;
            this.value = value;
        }

        @Override
        public LodNodeKey getKey() {
            if (unpackedKey == null) unpackedKey = LodNodeKey.unpack(pk);
            return unpackedKey;
        }

        @Override
        public V getValue() {
            return value;
        }

        @Override
        public V setValue(V next) {
            V prev = value;
            value = next;
            packed.put(pk, next);
            return prev;
        }

        @Override
        public boolean equals(Object o) {
            return o instanceof Entry<?, ?> e
                    && Objects.equals(getKey(), e.getKey())
                    && Objects.equals(getValue(), e.getValue());
        }

        @Override
        public int hashCode() {
            return Objects.hashCode(getKey()) ^ Objects.hashCode(getValue());
        }
    }
}
