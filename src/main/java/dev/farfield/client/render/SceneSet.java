package dev.farfield.client.render;

import java.lang.invoke.VarHandle;
import java.util.*;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

/** Persistent CHAMP membership trie. Single keys live inline without per-leaf wrappers; only hash collisions allocate arrays. */
final class SceneSet<K> extends AbstractSet<K> {
    private static final class Collision {
        final int hash;
        final Object[] keys;
        Collision(int hash, Object[] keys) {
            this.hash = hash;
            this.keys = keys;
        }
    }

    private static final class Branch {
        final Object owner;
        int dataMap;
        int nodeMap;
        Object[] items;

        Branch(Object owner, int dataMap, int nodeMap, Object[] items) {
            this.owner = owner;
            this.dataMap = dataMap;
            this.nodeMap = nodeMap;
            this.items = items;
        }
    }

    private final Object root;
    private final int size;

    private SceneSet(Object root, int size) {
        this.root = root;
        this.size = size;
    }

    static <K> SceneSet<K> empty() { return new SceneSet<>(null, 0); }

    static <K> SceneSet<K> copyOf(Set<K> keys) {
        if (keys instanceof SceneSet<K> scene) return scene;
        if (keys == null || keys.isEmpty()) return empty();
        Editor<K> editor = SceneSet.<K>empty().edit();
        for (K key : keys) editor.add(key);
        return editor.finish();
    }

    Editor<K> edit() { return new Editor<>(this); }

    static final class Editor<K> {
        private final Object token = new Object();
        private final SceneSet<K> original;
        private Object root;
        private int size;
        private boolean mutated;
        private boolean finished;
        private final boolean[] changedOut = new boolean[1];

        private Editor(SceneSet<K> original) {
            this.original = original;
            this.root = original.root;
            this.size = original.size;
        }

        boolean contains(K key) {
            if (finished) throw new IllegalStateException("SceneSet.Editor already finished");
            return key != null && nodeContains(root, hash(key), key, 0);
        }

        void add(K key) {
            if (finished) throw new IllegalStateException("SceneSet.Editor already finished");
            Objects.requireNonNull(key);
            changedOut[0] = false;
            root = put(root, hash(key), key, 0, token, changedOut);
            if (changedOut[0]) {
                size++;
                mutated = true;
            }
        }

        void remove(K key) {
            if (finished) throw new IllegalStateException("SceneSet.Editor already finished");
            if (root == null || key == null) return;
            changedOut[0] = false;
            root = SceneSet.remove(root, hash(key), key, 0, token, changedOut);
            if (changedOut[0]) {
                size--;
                mutated = true;
            }
        }

        SceneSet<K> finish() {
            if (finished) throw new IllegalStateException("SceneSet.Editor already finished");
            finished = true;
            if (!mutated) return original;
            VarHandle.releaseFence();
            return new SceneSet<>(root, size);
        }
    }

    private static boolean isInternal(Object node) {
        return node instanceof Branch || node instanceof Collision;
    }

    private static int hash(Object key) {
        int h = key.hashCode();
        return h ^ (h >>> 16);
    }

    @Override public int size() { return size; }

    @Override public boolean contains(Object key) {
        if (key == null) return false;
        return nodeContains(root, hash(key), key, 0);
    }

    private static boolean nodeContains(Object node, int hash, Object key, int shift) {
        while (node instanceof Branch b) {
            int bit = 1 << ((hash >>> shift) & 31);
            if ((b.dataMap & bit) != 0) {
                Object loc = b.items[Integer.bitCount(b.dataMap & (bit - 1))];
                return key == loc || (hash(loc) == hash && key.equals(loc));
            }
            if ((b.nodeMap & bit) == 0) return false;
            node = b.items[Integer.bitCount(b.dataMap) + Integer.bitCount(b.nodeMap & (bit - 1))];
            shift += 5;
        }
        if (node == null) return false;
        if (node instanceof Collision c) {
            if (c.hash != hash) return false;
            for (Object loc : c.keys) {
                if (key == loc || key.equals(loc)) return true;
            }
            return false;
        }
        return key == node || (hash(node) == hash && key.equals(node));
    }

    SceneSet<K> with(K key) {
        Objects.requireNonNull(key);
        Object next = put(root, hash(key), key, 0, null, null);
        return next == root ? this : new SceneSet<>(next, size + 1);
    }

    SceneSet<K> without(K key) {
        if (root == null || key == null) return this;
        Object next = remove(root, hash(key), key, 0, null, null);
        return next == root ? this : new SceneSet<>(next, size - 1);
    }

    private static Object mergeTwoKeys(Object k1, int h1, Object k2, int h2, int shift, Object owner) {
        if (h1 == h2) {
            return new Collision(h1, new Object[]{k1, k2});
        }
        int a = (h1 >>> shift) & 31;
        int b = (h2 >>> shift) & 31;
        if (a == b) {
            return new Branch(owner, 0, 1 << a, new Object[]{mergeTwoKeys(k1, h1, k2, h2, shift + 5, owner)});
        }
        return new Branch(owner, (1 << a) | (1 << b), 0, a < b ? new Object[]{k1, k2} : new Object[]{k2, k1});
    }

    private static Object mergeCollisionAndKey(Collision c, Object key, int hash, int shift, Object owner) {
        int a = (c.hash >>> shift) & 31;
        int b = (hash >>> shift) & 31;
        if (a == b) {
            return new Branch(owner, 0, 1 << a, new Object[]{mergeCollisionAndKey(c, key, hash, shift + 5, owner)});
        }
        return new Branch(owner, 1 << b, 1 << a, new Object[]{key, c});
    }

    private static Object put(Object node, int hash, Object key, int shift, Object owner, boolean[] changed) {
        if (node == null) {
            if (changed != null) changed[0] = true;
            return key;
        }
        if (node instanceof Collision c) {
            if (c.hash == hash) {
                for (Object loc : c.keys) {
                    if (key == loc || key.equals(loc)) return node;
                }
                if (changed != null) changed[0] = true;
                Object[] keys = Arrays.copyOf(c.keys, c.keys.length + 1);
                keys[c.keys.length] = key;
                return new Collision(hash, keys);
            }
            if (changed != null) changed[0] = true;
            return mergeCollisionAndKey(c, key, hash, shift, owner);
        }
        if (!(node instanceof Branch br)) {
            if (node == key || node.equals(key)) return node;
            if (changed != null) changed[0] = true;
            return mergeTwoKeys(node, hash(node), key, hash, shift, owner);
        }

        int bit = 1 << ((hash >>> shift) & 31);
        int dataCount = Integer.bitCount(br.dataMap);
        if ((br.dataMap & bit) != 0) {
            int di = Integer.bitCount(br.dataMap & (bit - 1));
            Object existing = br.items[di];
            if (existing == key || existing.equals(key)) return br;
            if (changed != null) changed[0] = true;
            Object sub = mergeTwoKeys(existing, hash(existing), key, hash, shift + 5, owner);
            int ni = dataCount + Integer.bitCount(br.nodeMap & (bit - 1));
            int len = br.items.length;
            Object[] nextItems = (owner != null && br.owner == owner) ? br.items : new Object[len];
            if (nextItems != br.items) {
                System.arraycopy(br.items, 0, nextItems, 0, di);
            }
            System.arraycopy(br.items, di + 1, nextItems, di, ni - di - 1);
            nextItems[ni - 1] = sub;
            if (nextItems != br.items && len - ni > 0) {
                System.arraycopy(br.items, ni, nextItems, ni, len - ni);
            }
            if (owner != null && br.owner == owner) {
                br.dataMap ^= bit;
                br.nodeMap |= bit;
                return br;
            }
            return new Branch(owner, br.dataMap ^ bit, br.nodeMap | bit, nextItems);
        }
        if ((br.nodeMap & bit) != 0) {
            int idx = dataCount + Integer.bitCount(br.nodeMap & (bit - 1));
            Object child = br.items[idx];
            Object next = put(child, hash, key, shift + 5, owner, changed);
            if (next == child) return br;
            if (owner != null && br.owner == owner) {
                br.items[idx] = next;
                return br;
            }
            Object[] items = br.items.clone();
            items[idx] = next;
            return new Branch(owner, br.dataMap, br.nodeMap, items);
        }

        if (changed != null) changed[0] = true;
        int di = Integer.bitCount(br.dataMap & (bit - 1));
        Object[] items = new Object[br.items.length + 1];
        System.arraycopy(br.items, 0, items, 0, di);
        items[di] = key;
        System.arraycopy(br.items, di, items, di + 1, br.items.length - di);
        if (owner != null && br.owner == owner) {
            br.dataMap |= bit;
            br.items = items;
            return br;
        }
        return new Branch(owner, br.dataMap | bit, br.nodeMap, items);
    }

    private static Object remove(Object node, int hash, Object key, int shift, Object owner, boolean[] changed) {
        if (node == null) return null;
        if (node instanceof Collision c) {
            if (c.hash != hash) return node;
            int match = -1;
            for (int i = 0; i < c.keys.length; i++) {
                Object loc = c.keys[i];
                if (key == loc || key.equals(loc)) { match = i; break; }
            }
            if (match < 0) return node;
            if (changed != null) changed[0] = true;
            if (c.keys.length == 2) return c.keys[1 - match];
            Object[] keys = new Object[c.keys.length - 1];
            System.arraycopy(c.keys, 0, keys, 0, match);
            System.arraycopy(c.keys, match + 1, keys, match, c.keys.length - 1 - match);
            return new Collision(hash, keys);
        }
        if (!(node instanceof Branch br)) {
            if (key == node || node.equals(key)) {
                if (changed != null) changed[0] = true;
                return null;
            }
            return node;
        }

        int bit = 1 << ((hash >>> shift) & 31);
        int dataCount = Integer.bitCount(br.dataMap);
        if ((br.dataMap & bit) != 0) {
            int di = Integer.bitCount(br.dataMap & (bit - 1));
            Object loc = br.items[di];
            if (key != loc && !key.equals(loc)) return br;
            if (changed != null) changed[0] = true;
            if (br.items.length == 1) return null;
            if (dataCount == 2 && br.nodeMap == 0) return br.items[1 - di];
            Object[] items = new Object[br.items.length - 1];
            System.arraycopy(br.items, 0, items, 0, di);
            System.arraycopy(br.items, di + 1, items, di, br.items.length - 1 - di);
            if (owner != null && br.owner == owner) {
                br.dataMap ^= bit;
                br.items = items;
                return br;
            }
            return new Branch(owner, br.dataMap ^ bit, br.nodeMap, items);
        }
        if ((br.nodeMap & bit) == 0) return br;

        int ni = dataCount + Integer.bitCount(br.nodeMap & (bit - 1));
        Object child = br.items[ni];
        Object next = remove(child, hash, key, shift + 5, owner, changed);
        if (next == child) return br;

        if (next == null) {
            if (br.items.length == 1) return null;
            if (dataCount == 1 && br.items.length == 2) return br.items[0];
            Object[] items = new Object[br.items.length - 1];
            System.arraycopy(br.items, 0, items, 0, ni);
            System.arraycopy(br.items, ni + 1, items, ni, br.items.length - 1 - ni);
            if (owner != null && br.owner == owner) {
                br.nodeMap ^= bit;
                br.items = items;
                return br;
            }
            return new Branch(owner, br.dataMap, br.nodeMap ^ bit, items);
        }

        if (!isInternal(next)) {
            if (br.items.length == 1) return next;
            int di = Integer.bitCount(br.dataMap & (bit - 1));
            int len = br.items.length;
            Object[] nextItems = (owner != null && br.owner == owner) ? br.items : new Object[len];
            if (nextItems != br.items) {
                System.arraycopy(br.items, 0, nextItems, 0, di);
            }
            System.arraycopy(br.items, di, nextItems, di + 1, ni - di);
            nextItems[di] = next;
            if (nextItems != br.items && len - ni - 1 > 0) {
                System.arraycopy(br.items, ni + 1, nextItems, ni + 1, len - ni - 1);
            }
            if (owner != null && br.owner == owner) {
                br.dataMap |= bit;
                br.nodeMap ^= bit;
                return br;
            }
            return new Branch(owner, br.dataMap | bit, br.nodeMap ^ bit, nextItems);
        }

        if (owner != null && br.owner == owner) {
            br.items[ni] = next;
            return br;
        }
        Object[] items = br.items.clone();
        items[ni] = next;
        return new Branch(owner, br.dataMap, br.nodeMap, items);
    }

    void changesFrom(SceneSet<K> previous, BiConsumer<K, Boolean> changed) {
        diff(root, previous.root, 0, changed);
    }

    @FunctionalInterface interface Step<K> { boolean accept(K key, boolean present); }

    /** At most {@code limit} membership changes from this set toward {@code target}; {@code target} itself once within reach. */
    SceneSet<K> stepToward(SceneSet<K> target, int limit) {
        if (target == this) return this;
        var step = new Object() { SceneSet<K> next = SceneSet.this; int left = limit; };
        boolean complete = SceneSet.<K>diffLimited(target.root, root, 0, (key, present) -> {
            step.next = present ? step.next.with(key) : step.next.without(key);
            return --step.left > 0;
        });
        return complete ? target : step.next;
    }

    private static Object branchChildAtBit(Branch b, int bit) {
        if ((b.dataMap & bit) != 0) return b.items[Integer.bitCount(b.dataMap & (bit - 1))];
        if ((b.nodeMap & bit) != 0) return b.items[Integer.bitCount(b.dataMap) + Integer.bitCount(b.nodeMap & (bit - 1))];
        return null;
    }

    /** {@link #diff} that stops when {@code changed} returns false; true when every difference was visited. */
    @SuppressWarnings("unchecked")
    private static <K> boolean diffLimited(Object now, Object old, int shift, Step<K> changed) {
        if (now == old) return true;
        if (old == null) return SceneSet.<K>walkLimited(now, k -> changed.accept(k, true));
        if (now == null) return SceneSet.<K>walkLimited(old, k -> changed.accept(k, false));
        if (!isInternal(now) && !isInternal(old)) {
            if (now.equals(old)) return true;
            return changed.accept((K) old, false) && changed.accept((K) now, true);
        }
        if (now instanceof Branch a && old instanceof Branch b) {
            int bits = a.dataMap | a.nodeMap | b.dataMap | b.nodeMap;
            while (bits != 0) {
                int bit = Integer.lowestOneBit(bits);
                bits ^= bit;
                if (!diffLimited(branchChildAtBit(a, bit), branchChildAtBit(b, bit), shift + 5, changed)) return false;
            }
            return true;
        }
        if (!SceneSet.<K>walkLimited(old, k -> nodeContains(now, hash(k), k, shift) || changed.accept(k, false))) return false;
        return SceneSet.<K>walkLimited(now, k -> nodeContains(old, hash(k), k, shift) || changed.accept(k, true));
    }

    @SuppressWarnings("unchecked")
    private static <K> boolean walkLimited(Object node, java.util.function.Predicate<K> action) {
        if (node == null) return true;
        if (node instanceof Collision c) {
            for (Object k : c.keys) if (!action.test((K) k)) return false;
            return true;
        }
        if (node instanceof Branch b) {
            for (Object item : b.items) if (!walkLimited(item, action)) return false;
            return true;
        }
        return action.test((K) node);
    }

    @SuppressWarnings("unchecked")
    private void diff(Object now, Object old, int shift, BiConsumer<K, Boolean> changed) {
        if (now == old) return;
        if (old == null) { walk(now, k -> changed.accept(k, true)); return; }
        if (now == null) { walk(old, k -> changed.accept(k, false)); return; }
        if (!isInternal(now) && !isInternal(old)) {
            if (!now.equals(old)) {
                changed.accept((K) old, false);
                changed.accept((K) now, true);
            }
            return;
        }
        if (now instanceof Branch a && old instanceof Branch b) {
            int bits = a.dataMap | a.nodeMap | b.dataMap | b.nodeMap;
            while (bits != 0) {
                int bit = Integer.lowestOneBit(bits);
                bits ^= bit;
                diff(branchChildAtBit(a, bit), branchChildAtBit(b, bit), shift + 5, changed);
            }
            return;
        }
        walk(old, k -> { if (!nodeContains(now, hash(k), k, shift)) changed.accept(k, false); });
        walk(now, k -> { if (!nodeContains(old, hash(k), k, shift)) changed.accept(k, true); });
    }

    @SuppressWarnings("unchecked")
    private void walk(Object node, Consumer<? super K> action) {
        if (node == null) return;
        if (node instanceof Collision c) {
            for (Object k : c.keys) action.accept((K) k);
        } else if (node instanceof Branch b) {
            for (Object item : b.items) walk(item, action);
        } else {
            action.accept((K) node);
        }
    }

    @Override public void forEach(Consumer<? super K> action) {
        Objects.requireNonNull(action);
        walk(root, action);
    }

    @Override public Iterator<K> iterator() {
        return new Iterator<>() {
            final ArrayDeque<Object> stack = new ArrayDeque<>();
            final Object[] singleItem = new Object[1];
            Object[] leafKeys;
            int offset;
            int leafLimit;

            { if (root != null) stack.push(root); advance(); }

            private void advance() {
                while ((leafKeys == null || offset >= leafLimit) && !stack.isEmpty()) {
                    Object n = stack.pop();
                    if (n instanceof Collision c) {
                        leafKeys = c.keys;
                        offset = 0;
                        leafLimit = c.keys.length;
                    } else if (n instanceof Branch b) {
                        int dataCount = Integer.bitCount(b.dataMap);
                        for (int i = b.items.length - 1; i >= dataCount; i--) {
                            stack.push(b.items[i]);
                        }
                        if (dataCount > 0) {
                            leafKeys = b.items;
                            offset = 0;
                            leafLimit = dataCount;
                        }
                    } else {
                        singleItem[0] = n;
                        leafKeys = singleItem;
                        offset = 0;
                        leafLimit = 1;
                    }
                }
            }

            @Override public boolean hasNext() {
                return leafKeys != null && offset < leafLimit;
            }

            @Override @SuppressWarnings("unchecked") public K next() {
                if (!hasNext()) throw new NoSuchElementException();
                K key = (K) leafKeys[offset++];
                if (offset >= leafLimit) advance();
                return key;
            }
        };
    }
}
