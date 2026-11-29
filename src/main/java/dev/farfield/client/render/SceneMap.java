package dev.farfield.client.render;

import java.lang.invoke.VarHandle;
import java.util.AbstractMap;
import java.util.AbstractSet;
import java.util.ArrayDeque;
import java.util.Iterator;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.Set;
import java.util.function.BiConsumer;

/** Persistent hash trie used at publication boundaries. Values and keys must be non-null. */
final class SceneMap<K, V> extends AbstractMap<K, V> {
    private sealed interface Node permits Leaf, Branch {}
    private sealed interface Leaf extends Node permits Single, Collision {
        int hash(); int count(); Object key(int i); Object value(int i);
    }
    private record Single(int hash,Object key,Object value) implements Leaf {
        public int count(){return 1;}
        public Object key(int i){return key;}
        public Object value(int i){return value;}
    }
    private record Collision(int hash,Object[] entries) implements Leaf {
        public int count(){return entries.length/2;}
        public Object key(int i){return entries[i*2];}
        public Object value(int i){return entries[i*2+1];}
    }
    private static final class Branch implements Node {
        final Object owner;
        int bitmap;
        Node[] children;

        Branch(Object owner, int bitmap, Node[] children) {
            this.owner = owner;
            this.bitmap = bitmap;
            this.children = children;
        }
    }
    private final Node root;
    private final int size;

    private SceneMap(Node root, int size) { this.root = root; this.size = size; }
    static <K,V> SceneMap<K,V> empty() { return new SceneMap<>(null, 0); }
    @Override public int size() { return size; }
    private static int hash(Object key) { int h = key.hashCode(); return h ^ (h >>> 16); }

    @Override public V get(Object key) { return key == null ? null : lookup(root, hash(key), key, 0); }
    @Override public boolean containsKey(Object key) { return get(key) != null; }

    Editor<K, V> edit() { return new Editor<>(root, size); }

    static final class Editor<K, V> {
        private final Object token = new Object();
        private Node root;
        private int size;
        private final int[] sizeDelta = new int[1];
        private final boolean[] removedOut = new boolean[1];
        private boolean finished;

        private Editor(Node root, int size) {
            this.root = root;
            this.size = size;
        }

        V get(K key) {
            if (finished) throw new IllegalStateException("SceneMap.Editor already finished");
            return key == null ? null : lookup(root, hash(key), key, 0);
        }

        void put(K key, V value) {
            if (finished) throw new IllegalStateException("SceneMap.Editor already finished");
            Objects.requireNonNull(key);
            Objects.requireNonNull(value);
            sizeDelta[0] = 0;
            root = SceneMap.put(root, hash(key), key, value, 0, token, sizeDelta);
            size += sizeDelta[0];
        }

        void remove(K key) {
            if (finished) throw new IllegalStateException("SceneMap.Editor already finished");
            if (key == null || root == null) return;
            removedOut[0] = false;
            root = SceneMap.remove(root, hash(key), key, 0, token, removedOut);
            if (removedOut[0]) size--;
        }

        SceneMap<K, V> finish() {
            if (finished) throw new IllegalStateException("SceneMap.Editor already finished");
            finished = true;
            VarHandle.releaseFence();
            return new SceneMap<>(root, size);
        }
    }

    @SuppressWarnings("unchecked")
    private static <V> V lookup(Node node, int hash, Object key, int shift) {
        while (node instanceof Branch b) {
            int bit = 1 << ((hash >>> shift) & 31);
            if ((b.bitmap & bit) == 0) return null;
            node = b.children[Integer.bitCount(b.bitmap & (bit - 1))]; shift += 5;
        }
        if (node instanceof Leaf l && l.hash() == hash)
            for (int i = 0; i < l.count(); i++)
                if (key.equals(l.key(i))) return (V) l.value(i);
        return null;
    }

    SceneMap<K,V> with(K key, V value) {
        Objects.requireNonNull(key); Objects.requireNonNull(value);
        int[] delta = new int[1];
        Node next = put(root, hash(key), key, value, 0, null, delta);
        return next == root ? this : new SceneMap<>(next, size + delta[0]);
    }

    SceneMap<K,V> without(K key) {
        if (key == null || root == null) return this;
        boolean[] removed = new boolean[1];
        Node next = remove(root, hash(key), key, 0, null, removed);
        return !removed[0] ? this : new SceneMap<>(next, size - 1);
    }

    private static Node put(Node node, int hash, Object key, Object value, int shift, Object owner, int[] delta) {
        if (node == null) {
            delta[0] = 1;
            return new Single(hash, key, value);
        }
        if (node instanceof Leaf l) {
            if (l.hash() == hash) {
                int found=-1;
                for(int i=0;i<l.count();i++)if(key.equals(l.key(i))){found=i;break;}
                if (found >= 0 && l.value(found) == value) return node;
                delta[0] = found < 0 ? 1 : 0;
                if(l.count()==1&&found==0)return new Single(hash,l.key(0),value);
                Object[] entries=new Object[(l.count()+(found<0?1:0))*2];
                for(int i=0;i<l.count();i++){entries[i*2]=l.key(i);entries[i*2+1]=i==found?value:l.value(i);}
                if(found<0){entries[l.count()*2]=key;entries[l.count()*2+1]=value;}
                return new Collision(hash,entries);
            }
            int a = (l.hash() >>> shift) & 31, b = (hash >>> shift) & 31;
            if (a == b) return new Branch(owner, 1 << a, new Node[]{put(l, hash, key, value, shift + 5, owner, delta)});
            delta[0] = 1;
            Node next = new Single(hash, key, value);
            return new Branch(owner, (1 << a) | (1 << b), a < b ? new Node[]{l, next} : new Node[]{next, l});
        }
        Branch b = (Branch) node;
        int bit = 1 << ((hash >>> shift) & 31), index = Integer.bitCount(b.bitmap & (bit - 1));
        if ((b.bitmap & bit) != 0) {
            Node child = b.children[index];
            Node next = put(child, hash, key, value, shift + 5, owner, delta);
            if (next == child) return b;
            if (owner != null && b.owner == owner) {
                b.children[index] = next;
                return b;
            }
            Node[] children = b.children.clone(); children[index] = next;
            return new Branch(owner, b.bitmap, children);
        }
        delta[0] = 1;
        Node[] children = new Node[b.children.length + 1];
        System.arraycopy(b.children, 0, children, 0, index);
        System.arraycopy(b.children, index, children, index + 1, b.children.length - index);
        children[index] = new Single(hash, key, value);
        if (owner != null && b.owner == owner) {
            b.bitmap |= bit;
            b.children = children;
            return b;
        }
        return new Branch(owner, b.bitmap | bit, children);
    }

    private static Node remove(Node node, int hash, Object key, int shift, Object owner, boolean[] removed) {
        if (node == null) return null;
        if (node instanceof Leaf l) {
            if (l.hash() != hash) return node;
            int found = -1;
            for (int i = 0; i < l.count(); i++) if (key.equals(l.key(i))) { found = i; break; }
            if (found < 0) return node;
            removed[0] = true;
            if(l.count()==1)return null;
            if(l.count()==2){int keep=1-found;return new Single(hash,l.key(keep),l.value(keep));}
            Object[] entries=new Object[(l.count()-1)*2];int out=0;
            for(int i=0;i<l.count();i++)if(i!=found){entries[out++]=l.key(i);entries[out++]=l.value(i);}
            return new Collision(hash,entries);
        }
        Branch b = (Branch) node;
        int bit = 1 << ((hash >>> shift) & 31);
        if ((b.bitmap & bit) == 0) return b;
        int index = Integer.bitCount(b.bitmap & (bit - 1));
        Node child = b.children[index];
        Node replacement = remove(child, hash, key, shift + 5, owner, removed);
        if (!removed[0]) return b;
        if (replacement != null) {
            if (replacement == child) return b;
            if (owner != null && b.owner == owner) {
                b.children[index] = replacement;
                return b;
            }
            Node[] children = b.children.clone(); children[index] = replacement;
            return new Branch(owner, b.bitmap, children);
        }
        if (b.children.length == 1) return null;
        Node[] children = new Node[b.children.length - 1];
        System.arraycopy(b.children, 0, children, 0, index);
        System.arraycopy(b.children, index + 1, children, index, children.length - index);
        // Branch levels cannot be collapsed; a leaf can be compared at any depth.
        if (children.length == 1 && children[0] instanceof Leaf) return children[0];
        if (owner != null && b.owner == owner) {
            b.bitmap ^= bit;
            b.children = children;
            return b;
        }
        return new Branch(owner, b.bitmap ^ bit, children);
    }

    @FunctionalInterface
    interface ChangeConsumer<K, V> {
        void accept(K key, V oldValue, V newValue);
    }

    /** Reports a null value for removal. Identity sharing skips all unrelated branches. */
    void changesFrom(SceneMap<K,V> previous, BiConsumer<K,V> changed) {
        changesFrom(previous, (key, oldValue, newValue) -> changed.accept(key, newValue));
    }

    /** Reports (key, oldValue, newValue) for updates/removals. Identity sharing skips all unrelated branches. */
    void changesFrom(SceneMap<K,V> previous, ChangeConsumer<K,V> changed) {
        diff(root, previous.root, 0, changed);
    }

    @SuppressWarnings("unchecked")
    private void diff(Node now, Node old, int shift, ChangeConsumer<K,V> changed) {
        if (now == old) return;
        if (old == null) {
            walk(now, (key, value) -> changed.accept(key, null, value));
            return;
        }
        if (now == null) {
            walk(old, (key, value) -> changed.accept(key, value, null));
            return;
        }
        if (now instanceof Branch a && old instanceof Branch b) {
            int bits = a.bitmap | b.bitmap;
            int nextShift = shift + 5;
            while (bits != 0) {
                int bit = Integer.lowestOneBit(bits); bits ^= bit;
                diff((a.bitmap & bit) == 0 ? null : a.children[Integer.bitCount(a.bitmap & (bit - 1))],
                        (b.bitmap & bit) == 0 ? null : b.children[Integer.bitCount(b.bitmap & (bit - 1))], nextShift, changed);
            }
            return;
        }
        walkDiffOldRemovals(now, old, shift, changed);
        walkDiffNowChanges(now, old, shift, changed);
    }

    @SuppressWarnings("unchecked")
    private static <K, V> void walkDiffOldRemovals(Node now, Node old, int shift, ChangeConsumer<K, V> changed) {
        if (old instanceof Leaf l) {
            int h = l.hash();
            for (int i = 0; i < l.count(); i++) {
                K k = (K) l.key(i);
                if (lookup(now, h, k, shift) == null) changed.accept(k, (V) l.value(i), null);
            }
        } else if (old instanceof Branch b) {
            for (Node child : b.children) walkDiffOldRemovals(now, child, shift, changed);
        }
    }

    @SuppressWarnings("unchecked")
    private static <K, V> void walkDiffNowChanges(Node now, Node old, int shift, ChangeConsumer<K, V> changed) {
        if (now instanceof Leaf l) {
            int h = l.hash();
            for (int i = 0; i < l.count(); i++) {
                K k = (K) l.key(i);
                V newV = (V) l.value(i);
                V oldV = lookup(old, h, k, shift);
                if (oldV != newV) changed.accept(k, oldV, newV);
            }
        } else if (now instanceof Branch b) {
            for (Node child : b.children) walkDiffNowChanges(child, old, shift, changed);
        }
    }

    @SuppressWarnings("unchecked")
    private void walk(Node node, BiConsumer<K,V> action) {
        if (node instanceof Leaf l) {
            for (int i = 0; i < l.count(); i++) action.accept((K) l.key(i), (V) l.value(i));
        } else if (node instanceof Branch b) for (Node child : b.children) walk(child, action);
    }

    @Override public void forEach(BiConsumer<? super K,? super V> action) { walk(root, action::accept); }

    @Override public Set<Map.Entry<K,V>> entrySet() {
        return new AbstractSet<>() {
            @Override public int size() { return SceneMap.this.size; }
            @Override public Iterator<Map.Entry<K,V>> iterator() { return entries(); }
        };
    }

    private Iterator<Map.Entry<K,V>> entries() {
        return new Iterator<>() {
            final ArrayDeque<Node> stack = new ArrayDeque<>();
            Leaf leaf; int offset;
            { if (root != null) stack.push(root); advance(); }
            private void advance() {
                while ((leaf == null || offset == leaf.count()) && !stack.isEmpty()) {
                    Node n = stack.pop();
                    if (n instanceof Leaf l) { leaf = l; offset = 0; }
                    else { Node[] children = ((Branch) n).children; for (int i = children.length - 1; i >= 0; i--) stack.push(children[i]); }
                }
            }
            @Override public boolean hasNext() { return leaf != null && offset < leaf.count(); }
            @SuppressWarnings("unchecked")
            @Override public Map.Entry<K,V> next() {
                if (!hasNext()) throw new NoSuchElementException();
                var entry = Map.entry((K) leaf.key(offset), (V) leaf.value(offset)); offset++; advance(); return entry;
            }
        };
    }
}
