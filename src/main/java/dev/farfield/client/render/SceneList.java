package dev.farfield.client.render;

import java.util.AbstractList;
import java.util.List;
import java.util.RandomAccess;
import java.util.function.IntConsumer;

/** Immutable sparse slots. An edit copies only its radix-tree path, never the live scene. */
final class SceneList<T> extends AbstractList<T> implements RandomAccess {
    private static final class Node {
        final Object[] slots;
        final Object owner;

        Node(Object[] slots, Object owner) {
            this.slots = slots;
            this.owner = owner;
        }
    }

    private final Node root;
    private final int shift, size;

    private SceneList(Node root, int shift, int size) {
        this.root = root; this.shift = shift; this.size = size;
    }

    static <T> SceneList<T> empty() { return new SceneList<>(new Node(new Object[32], null), 0, 0); }

    @Override public int size() { return size; }

    @Override public T get(int index) {
        java.util.Objects.checkIndex(index, size);
        return getAt(root, shift, index);
    }

    @SuppressWarnings("unchecked")
    private static <T> T getAt(Node node, int shift, int index) {
        Node cur = node;
        for (int level = shift; level > 0; level -= 5) {
            cur = (Node) cur.slots[(index >>> level) & 31];
            if (cur == null) return null;
        }
        return (T) cur.slots[index & 31];
    }

    SceneList<T> with(int index, T value) {
        if (index < 0 || index == Integer.MAX_VALUE) throw new IllegalArgumentException("Invalid scene slot");
        if (index < size && getAt(root, shift, index) == value) return this;
        Node top = root;
        int level = shift;
        while ((long) index >= (1L << (level + 5))) {
            Object[] next = new Object[32]; next[0] = top; top = new Node(next, null); level += 5;
        }
        return new SceneList<>(put(top, level, index, value, null), level, Math.max(size, index + 1));
    }

    Editor<T> edit() { return new Editor<>(root, shift, size); }

    static final class Editor<T> {
        private final Object token = new Object();
        private Node root;
        private int shift, size;
        private boolean finished;

        private Editor(Node root, int shift, int size) {
            this.root = root; this.shift = shift; this.size = size;
        }

        int size() { return size; }

        T get(int index) {
            java.util.Objects.checkIndex(index, size);
            return getAt(root, shift, index);
        }

        void set(int index, T value) {
            if (finished) throw new IllegalStateException("SceneList.Editor already finished");
            if (index < 0 || index == Integer.MAX_VALUE) throw new IllegalArgumentException("Invalid scene slot");
            if (index < size && getAt(root, shift, index) == value) return;
            while ((long) index >= (1L << (shift + 5))) {
                Object[] next = new Object[32]; next[0] = root; root = new Node(next, token); shift += 5;
            }
            root = put(root, shift, index, value, token);
            if (index + 1 > size) size = index + 1;
        }

        SceneList<T> finish() {
            finished = true;
            return new SceneList<>(root, shift, size);
        }
    }

    private static Node put(Node node, int level, int index, Object value, Object owner) {
        Node target;
        if (node == null) {
            target = new Node(new Object[32], owner);
        } else if (owner != null && node.owner == owner) {
            target = node;
        } else {
            target = new Node(node.slots.clone(), owner);
        }
        int slot = (index >>> level) & 31;
        target.slots[slot] = level == 0 ? value : put((Node) target.slots[slot], level - 5, index, value, owner);
        return target;
    }

    @FunctionalInterface
    interface ChangeConsumer<T> {
        void accept(int index, T oldValue, T newValue);
    }

    /** Includes removals. Unchanged subtrees are skipped by identity, even across many revisions. */
    void changesFrom(List<T> previous, IntConsumer changed) {
        if (previous == this) return;
        if (!(previous instanceof SceneList<?> old)) {
            for (int i = 0, n = Math.max(size, previous.size()); i < n; i++)
                if ((i < size ? get(i) : null) != (i < previous.size() ? previous.get(i) : null)) changed.accept(i);
            return;
        }
        int depth = Math.max(shift, old.shift);
        diff(grow(root, shift, depth), grow(old.root, old.shift, depth), depth, 0, changed);
    }

    /** Reports (index, oldValue, newValue) for slot changes. Unchanged subtrees are skipped by identity. */
    @SuppressWarnings("unchecked")
    void changesWithValues(List<T> previous, ChangeConsumer<T> changed) {
        if (previous == this) return;
        if (!(previous instanceof SceneList<?> old)) {
            for (int i = 0, n = Math.max(size, previous.size()); i < n; i++) {
                T nowVal = i < size ? get(i) : null;
                T oldVal = i < previous.size() ? previous.get(i) : null;
                if (nowVal != oldVal) changed.accept(i, oldVal, nowVal);
            }
            return;
        }
        int depth = Math.max(shift, old.shift);
        diff(grow(root, shift, depth), grow(old.root, old.shift, depth), depth, 0, changed);
    }

    /** Visits non-null slots in ascending index order, skipping empty subtrees. */
    @SuppressWarnings("unchecked")
    void forEachPresent(java.util.function.ObjIntConsumer<? super T> action) {
        present(root, shift, 0, (java.util.function.ObjIntConsumer<Object>) action);
    }

    private void present(Node node, int level, int base, java.util.function.ObjIntConsumer<Object> action) {
        for (int i = 0; i < 32; i++) {
            Object child = node.slots[i];
            if (child == null) continue;
            int index = base | (i << level);
            if (level == 0) { if (index < size) action.accept(child, index); }
            else present((Node) child, level - 5, index, action);
        }
    }

    private static Node grow(Node node, int from, int to) {
        while (from < to) { Object[] top = new Object[32]; top[0] = node; node = new Node(top, null); from += 5; }
        return node;
    }

    private static void diff(Node now, Node old, int level, int base, IntConsumer changed) {
        if (now == old) return;
        for (int i = 0; i < 32; i++) {
            Object a = now == null ? null : now.slots[i], b = old == null ? null : old.slots[i];
            if (a == b) continue;
            int index = base | (i << level);
            if (level == 0) changed.accept(index);
            else diff((Node) a, (Node) b, level - 5, index, changed);
        }
    }

    @SuppressWarnings("unchecked")
    private static <T> void diff(Node now, Node old, int level, int base, ChangeConsumer<T> changed) {
        if (now == old) return;
        for (int i = 0; i < 32; i++) {
            Object a = now == null ? null : now.slots[i], b = old == null ? null : old.slots[i];
            if (a == b) continue;
            int index = base | (i << level);
            if (level == 0) changed.accept(index, (T) b, (T) a);
            else diff((Node) a, (Node) b, level - 5, index, changed);
        }
    }
}
