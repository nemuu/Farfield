package dev.farfield.client.render;

import java.util.AbstractList;
import java.util.List;
import java.util.RandomAccess;
import java.util.function.IntConsumer;

/** Immutable sparse slots. An edit copies only its radix-tree path, never the live scene. */
final class SceneList<T> extends AbstractList<T> implements RandomAccess {
    private final Object[] root;
    private final int shift, size;

    private SceneList(Object[] root, int shift, int size) {
        this.root = root; this.shift = shift; this.size = size;
    }

    static <T> SceneList<T> empty() { return new SceneList<>(new Object[32], 0, 0); }

    @Override public int size() { return size; }

    @SuppressWarnings("unchecked")
    @Override public T get(int index) {
        java.util.Objects.checkIndex(index, size);
        Object[] node = root;
        for (int level = shift; level > 0; level -= 5) {
            node = (Object[]) node[(index >>> level) & 31];
            if (node == null) return null;
        }
        return (T) node[index & 31];
    }

    SceneList<T> with(int index, T value) {
        if (index < 0 || index == Integer.MAX_VALUE) throw new IllegalArgumentException("Invalid scene slot");
        if (index < size && get(index) == value) return this;
        Object[] top = root;
        int level = shift;
        while ((long) index >= (1L << (level + 5))) {
            Object[] next = new Object[32]; next[0] = top; top = next; level += 5;
        }
        return new SceneList<>(put(top, level, index, value), level, Math.max(size, index + 1));
    }

    private static Object[] put(Object[] node, int level, int index, Object value) {
        Object[] copy = node == null ? new Object[32] : node.clone();
        int slot = (index >>> level) & 31;
        copy[slot] = level == 0 ? value : put((Object[]) copy[slot], level - 5, index, value);
        return copy;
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

    /** Visits non-null slots in ascending index order, skipping empty subtrees. */
    @SuppressWarnings("unchecked")
    void forEachPresent(java.util.function.ObjIntConsumer<? super T> action) {
        present(root, shift, 0, (java.util.function.ObjIntConsumer<Object>) action);
    }

    private void present(Object[] node, int level, int base, java.util.function.ObjIntConsumer<Object> action) {
        for (int i = 0; i < 32; i++) {
            Object child = node[i];
            if (child == null) continue;
            int index = base | (i << level);
            if (level == 0) { if (index < size) action.accept(child, index); }
            else present((Object[]) child, level - 5, index, action);
        }
    }

    private static Object[] grow(Object[] node, int from, int to) {
        while (from < to) { Object[] top = new Object[32]; top[0] = node; node = top; from += 5; }
        return node;
    }

    private static void diff(Object[] now, Object[] old, int level, int base, IntConsumer changed) {
        if (now == old) return;
        for (int i = 0; i < 32; i++) {
            Object a = now == null ? null : now[i], b = old == null ? null : old[i];
            if (a == b) continue;
            int index = base | (i << level);
            if (level == 0) changed.accept(index);
            else diff((Object[]) a, (Object[]) b, level - 5, index, changed);
        }
    }
}
