package dev.farfield.client.render;

import dev.farfield.lod.hierarchy.LodNodeKey;
import dev.farfield.lod.hierarchy.PackedNodeStateTable;
import it.unimi.dsi.fastutil.longs.LongIterator;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import java.lang.invoke.VarHandle;
import java.util.*;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

/**
 * Copy-on-write 32-way HAMT with compact sorted primitive {@code long} leaves.
 * Implements {@link Set}{@code <LodNodeKey>} without storing heap {@link LodNodeKey} objects
 * for packed coordinates, supporting O(changed) structural diffs and bounded step-toward catch-up.
 */
public final class PersistentKeySet extends AbstractSet<LodNodeKey> {
    private static final int SHIFT_STEP = 5;
    private static final int MASK_32 = 0x1F;
    private static final int MAX_SHIFT = 60;
    private static final int MAX_LEAF = 16;
    private static final Node[] EMPTY_NODES = new Node[0];

    private sealed interface Node permits Branch, Leaf {
    }

    private static final class Branch implements Node {
        final Object owner;
        int nodeMap;
        int size;
        Node[] children;

        Branch(Object owner, int nodeMap, int size, Node[] children) {
            this.owner = owner;
            this.nodeMap = nodeMap;
            this.size = size;
            this.children = children;
        }
    }

    private static final class Leaf implements Node {
        final Object owner;
        int len;
        long[] keys;

        Leaf(Object owner, int len, long[] keys) {
            this.owner = owner;
            this.len = len;
            this.keys = keys;
        }

        static Leaf single(Object owner, long key) {
            return new Leaf(owner, 1, new long[]{key, 0L});
        }

        void ensureCapacity(int minCap) {
            if (keys.length >= minCap) return;
            keys = Arrays.copyOf(keys, nextCap(minCap));
        }

        static int nextCap(int minCap) {
            if (minCap <= 2) return 2;
            if (minCap <= 4) return 4;
            if (minCap <= 8) return 8;
            if (minCap <= 16) return 16;
            return minCap;
        }
    }

    @FunctionalInterface
    public interface PackedPresenceConsumer {
        void accept(long packed, boolean present);
    }

    @FunctionalInterface
    private interface PackedStepConsumer {
        boolean accept(long packed, boolean present);
    }

    public static final PersistentKeySet EMPTY = new PersistentKeySet(null, Set.of(), 0);
    private static final Object STEP_OWNER = new Object();

    private final Node root;
    private final Set<LodNodeKey> overflow;
    private final int size;

    private PersistentKeySet(Node root, Set<LodNodeKey> overflow, int size) {
        this.root = root;
        this.overflow = overflow;
        this.size = size;
    }

    public static PersistentKeySet copyOf(Collection<LodNodeKey> keys) {
        if (keys == null || keys.isEmpty()) return EMPTY;
        if (keys instanceof PersistentKeySet set) return set;
        Mutable mut = new Mutable();
        if (keys instanceof PackedNodeStateTable.FlaggedKeySet flagged) {
            flagged.forEachPacked(mut::addPacked, mut::add);
        } else {
            for (LodNodeKey key : keys) mut.add(key);
        }
        return mut.snapshot();
    }

    private static long mix64(long z) {
        return PersistentEmptyMap.mix64(z);
    }

    private static boolean containsInLeaf(Leaf leaf, long packed) {
        long[] ks = leaf.keys;
        int len = leaf.len;
        for (int i = 0; i < len; i++) {
            long k = ks[i];
            if (k == packed) return true;
            if (k > packed) return false;
        }
        return false;
    }

    private static boolean containsInNode(Node cur, long packed, long hash, int shift) {
        while (cur instanceof Branch b) {
            int bit = 1 << ((int) ((hash >>> shift) & MASK_32));
            if ((b.nodeMap & bit) == 0) return false;
            cur = b.children[Integer.bitCount(b.nodeMap & (bit - 1))];
            shift += SHIFT_STEP;
        }
        return cur instanceof Leaf leaf && containsInLeaf(leaf, packed);
    }

    @Override
    public int size() {
        return size;
    }

    @Override
    public boolean isEmpty() {
        return size == 0;
    }

    public boolean containsPacked(long packed) {
        return root != null && containsInNode(root, packed, mix64(packed), 0);
    }

    @Override
    public boolean contains(Object obj) {
        if (!(obj instanceof LodNodeKey key)) return false;
        long packed = key.packed();
        if (packed == LodNodeKey.UNPACKED) {
            return overflow.contains(key);
        }
        return containsPacked(packed);
    }

    public PersistentKeySet with(LodNodeKey key) {
        Objects.requireNonNull(key);
        long packed = key.packed();
        if (packed != LodNodeKey.UNPACKED) return withPacked(packed);
        if (overflow.contains(key)) return this;
        var nextOverflow = new HashSet<LodNodeKey>(overflow.size() + 1);
        nextOverflow.addAll(overflow);
        nextOverflow.add(key);
        return new PersistentKeySet(root, Set.copyOf(nextOverflow), size + 1);
    }

    public PersistentKeySet withPacked(long packed) {
        boolean[] changed = new boolean[1];
        Node nextRoot = addNode(root, packed, mix64(packed), 0, new Object(), changed);
        if (!changed[0]) return this;
        VarHandle.releaseFence();
        return new PersistentKeySet(nextRoot, overflow, size + 1);
    }

    public PersistentKeySet without(LodNodeKey key) {
        if (key == null || size == 0) return this;
        long packed = key.packed();
        if (packed != LodNodeKey.UNPACKED) return withoutPacked(packed);
        if (!overflow.contains(key)) return this;
        if (size == 1) return EMPTY;
        Set<LodNodeKey> nextOverflow;
        if (overflow.size() == 1) {
            nextOverflow = Set.of();
        } else {
            var tmp = new HashSet<>(overflow);
            tmp.remove(key);
            nextOverflow = Set.copyOf(tmp);
        }
        return new PersistentKeySet(root, nextOverflow, size - 1);
    }

    public PersistentKeySet withoutPacked(long packed) {
        if (root == null) return this;
        boolean[] changed = new boolean[1];
        Node nextRoot = removeNode(root, packed, mix64(packed), 0, new Object(), changed);
        if (!changed[0]) return this;
        if (size == 1) return EMPTY;
        VarHandle.releaseFence();
        return new PersistentKeySet(nextRoot, overflow, size - 1);
    }

    public PersistentKeySet applyBatch(
            LongOpenHashSet additions, LongOpenHashSet removals,
            Set<LodNodeKey> overflowAdditions, Set<LodNodeKey> overflowRemovals) {
        boolean hasPacked = (additions != null && !additions.isEmpty()) || (removals != null && !removals.isEmpty());
        boolean hasOverflow = (overflowAdditions != null && !overflowAdditions.isEmpty())
                || (overflowRemovals != null && !overflowRemovals.isEmpty());
        if (!hasPacked && !hasOverflow) return this;

        Node nextRoot = this.root;
        int nextSize = this.size;
        boolean changed = false;
        Object batchOwner = new Object();
        boolean[] changedOut = new boolean[1];

        if (removals != null && !removals.isEmpty()) {
            for (LongIterator it = removals.iterator(); it.hasNext(); ) {
                long k = it.nextLong();
                if (nextRoot == null) break;
                changedOut[0] = false;
                nextRoot = removeNode(nextRoot, k, mix64(k), 0, batchOwner, changedOut);
                if (changedOut[0]) {
                    nextSize--;
                    changed = true;
                }
            }
        }
        if (additions != null && !additions.isEmpty()) {
            for (LongIterator it = additions.iterator(); it.hasNext(); ) {
                long k = it.nextLong();
                changedOut[0] = false;
                nextRoot = addNode(nextRoot, k, mix64(k), 0, batchOwner, changedOut);
                if (changedOut[0]) {
                    nextSize++;
                    changed = true;
                }
            }
        }

        Set<LodNodeKey> nextOverflow = this.overflow;
        if (hasOverflow) {
            HashSet<LodNodeKey> mutOverflow = null;
            if (overflowRemovals != null) {
                for (var key : overflowRemovals) {
                    boolean present = mutOverflow != null ? mutOverflow.contains(key) : nextOverflow.contains(key);
                    if (!present) continue;
                    if (mutOverflow == null) mutOverflow = new HashSet<>(nextOverflow);
                    mutOverflow.remove(key);
                    nextSize--;
                    changed = true;
                }
            }
            if (overflowAdditions != null) {
                for (var key : overflowAdditions) {
                    boolean present = mutOverflow != null ? mutOverflow.contains(key) : nextOverflow.contains(key);
                    if (present) continue;
                    if (mutOverflow == null) mutOverflow = new HashSet<>(nextOverflow);
                    mutOverflow.add(key);
                    nextSize++;
                    changed = true;
                }
            }
            if (mutOverflow != null) {
                nextOverflow = mutOverflow.isEmpty() ? Set.of() : Set.copyOf(mutOverflow);
            }
        }

        if (!changed) return this;
        if (nextSize == 0) return EMPTY;
        VarHandle.releaseFence();
        return new PersistentKeySet(nextRoot, nextOverflow, nextSize);
    }

    public void changesFrom(PersistentKeySet previous, PackedPresenceConsumer packedChanges,
                            BiConsumer<LodNodeKey, Boolean> overflowChanges) {
        if (this == previous) return;
        if (packedChanges != null && this.root != previous.root) {
            diffLimitedNodes(this.root, previous.root, 0, (pk, present) -> {
                packedChanges.accept(pk, present);
                return true;
            });
        }
        if ((!previous.overflow.isEmpty() || !this.overflow.isEmpty()) && overflowChanges != null) {
            for (var key : previous.overflow) {
                if (!this.overflow.contains(key)) overflowChanges.accept(key, false);
            }
            for (var key : this.overflow) {
                if (!previous.overflow.contains(key)) overflowChanges.accept(key, true);
            }
        }
    }

    /** Visits every key present in {@code previous} and absent from {@code this}, skipping added subtrees in O(1). */
    public void forEachRemovalFrom(PersistentKeySet previous, java.util.function.LongConsumer packedRemovals,
                                     Consumer<LodNodeKey> overflowRemovals) {
        if (this == previous || previous == null || previous.isEmpty()) return;
        if (packedRemovals != null && previous.root != null && this.root != previous.root) {
            diffRemovals(this.root, previous.root, 0, packedRemovals);
        }
        if (overflowRemovals != null && !previous.overflow.isEmpty()) {
            for (var key : previous.overflow) {
                if (!this.overflow.contains(key)) overflowRemovals.accept(key);
            }
        }
    }

    public void changesFrom(Set<LodNodeKey> previous, BiConsumer<LodNodeKey, Boolean> changes) {
        if (this == previous || changes == null) return;
        if (previous instanceof PersistentKeySet prevSet) {
            changesFrom(prevSet,
                    (pk, present) -> changes.accept(LodNodeKey.unpack(pk), present),
                    changes);
            return;
        }
        for (var key : previous) {
            if (!contains(key)) changes.accept(key, false);
        }
        forEachPacked(pk -> {
            LodNodeKey k = LodNodeKey.unpack(pk);
            if (!previous.contains(k)) changes.accept(k, true);
        }, key -> {
            if (!previous.contains(key)) changes.accept(key, true);
        });
    }

    public PersistentKeySet stepToward(PersistentKeySet target, int limit) {
        return stepToward(target, limit, null, null);
    }

    public PersistentKeySet stepToward(PersistentKeySet target, int limit,
                                     PackedPresenceConsumer packedDelta,
                                     BiConsumer<LodNodeKey, Boolean> overflowDelta) {
        if (target == this) return this;
        int[] left = {Math.max(1, limit)};
        int[] sizeDelta = {0};
        Node nextRoot = stepMerge(target.root, this.root, 0, left, sizeDelta, packedDelta);
        int nextSize = this.size + sizeDelta[0];
        boolean complete = (nextRoot == target.root);

        Set<LodNodeKey> nextOverflow = this.overflow;
        if (complete && (!this.overflow.isEmpty() || !target.overflow.isEmpty())) {
            HashSet<LodNodeKey> mutOverflow = null;
            for (var key : this.overflow) {
                if (!target.overflow.contains(key)) {
                    if (left[0] <= 0) {
                        complete = false;
                        break;
                    }
                    if (mutOverflow == null) mutOverflow = new HashSet<>(nextOverflow);
                    mutOverflow.remove(key);
                    nextSize--;
                    left[0]--;
                    if (overflowDelta != null) overflowDelta.accept(key, false);
                }
            }
            if (complete) {
                for (var key : target.overflow) {
                    boolean present = mutOverflow == null ? nextOverflow.contains(key) : mutOverflow.contains(key);
                    if (!present) {
                        if (left[0] <= 0) {
                            complete = false;
                            break;
                        }
                        if (mutOverflow == null) mutOverflow = new HashSet<>(nextOverflow);
                        mutOverflow.add(key);
                        nextSize++;
                        left[0]--;
                        if (overflowDelta != null) overflowDelta.accept(key, true);
                    }
                }
            }
            if (mutOverflow != null) {
                nextOverflow = mutOverflow.isEmpty() ? Set.of() : Set.copyOf(mutOverflow);
            }
        }

        if (complete) return target;
        if (nextSize == 0) return EMPTY;
        VarHandle.releaseFence();
        return new PersistentKeySet(nextRoot, nextOverflow, nextSize);
    }

    private static int nodeSize(Node node) {
        if (node == null) return 0;
        return node instanceof Leaf leaf ? leaf.len : ((Branch) node).size;
    }

    private static Branch promoteLeaf(Leaf leaf, int shift) {
        Object owner = new Object();
        Node branch = new Branch(owner, 0, 0, EMPTY_NODES);
        boolean[] addedOut = new boolean[1];
        for (int i = 0; i < leaf.len; i++) {
            long ek = leaf.keys[i];
            addedOut[0] = false;
            branch = addNode(branch, ek, mix64(ek), shift, owner, addedOut);
        }
        return (Branch) branch;
    }

    private static Node stepMerge(Node target, Node cur, int shift, int[] left, int[] sizeDelta,
                                  PackedPresenceConsumer packedDelta) {
        if (target == cur || left[0] <= 0) return cur;
        if (cur == null) {
            int cnt = nodeSize(target);
            if (cnt <= left[0]) {
                left[0] -= cnt;
                sizeDelta[0] += cnt;
                if (packedDelta != null) visitNode(target, pk -> packedDelta.accept(pk, true));
                return target;
            }
            if (target instanceof Leaf lt) {
                int take = left[0];
                left[0] = 0;
                sizeDelta[0] += take;
                if (packedDelta != null) {
                    for (int k = 0; k < take; k++) packedDelta.accept(lt.keys[k], true);
                }
                return new Leaf(STEP_OWNER, take, Arrays.copyOf(lt.keys, Leaf.nextCap(take)));
            }
            Branch bt = (Branch) target;
            int outMap = 0, outCount = 0, outSize = 0;
            Node[] tmp = new Node[bt.children.length];
            int bits = bt.nodeMap;
            int idx = 0;
            boolean matchesTarget = true;
            while (bits != 0 && left[0] > 0) {
                int bit = Integer.lowestOneBit(bits);
                bits ^= bit;
                Node ca = bt.children[idx++];
                Node merged = stepMerge(ca, null, shift + SHIFT_STEP, left, sizeDelta, packedDelta);
                if (merged != null) {
                    outMap |= bit;
                    outSize += nodeSize(merged);
                    tmp[outCount++] = merged;
                }
                if (merged != ca) matchesTarget = false;
            }
            if (bits != 0) matchesTarget = false;
            if (matchesTarget) return bt;
            if (outCount == 0) return null;
            if (outCount == 1 && tmp[0] instanceof Leaf) return tmp[0];
            return new Branch(STEP_OWNER, outMap, outSize, Arrays.copyOf(tmp, outCount));
        }
        if (target == null) {
            int cnt = nodeSize(cur);
            if (cnt <= left[0]) {
                left[0] -= cnt;
                sizeDelta[0] -= cnt;
                if (packedDelta != null) visitNode(cur, pk -> packedDelta.accept(pk, false));
                return null;
            }
            if (cur instanceof Leaf lc) {
                int drop = left[0];
                left[0] = 0;
                sizeDelta[0] -= drop;
                if (packedDelta != null) {
                    for (int k = 0; k < drop; k++) packedDelta.accept(lc.keys[k], false);
                }
                int keep = lc.len - drop;
                long[] nks = new long[Leaf.nextCap(keep)];
                System.arraycopy(lc.keys, drop, nks, 0, keep);
                return new Leaf(STEP_OWNER, keep, nks);
            }
            Branch bc = (Branch) cur;
            int outMap = 0, outCount = 0, outSize = 0;
            Node[] tmp = new Node[bc.children.length];
            int bits = bc.nodeMap;
            int idx = 0;
            boolean matchesCur = true;
            while (bits != 0) {
                int bit = Integer.lowestOneBit(bits);
                bits ^= bit;
                Node cb = bc.children[idx++];
                Node merged = left[0] > 0 ? stepMerge(null, cb, shift + SHIFT_STEP, left, sizeDelta, packedDelta) : cb;
                if (merged != null) {
                    outMap |= bit;
                    outSize += nodeSize(merged);
                    tmp[outCount++] = merged;
                }
                if (merged != cb) matchesCur = false;
            }
            if (matchesCur) return bc;
            if (outCount == 0) return null;
            if (outCount == 1 && tmp[0] instanceof Leaf) return tmp[0];
            return new Branch(STEP_OWNER, outMap, outSize, Arrays.copyOf(tmp, outCount));
        }
        if (target instanceof Leaf lt && cur instanceof Leaf lc) {
            long[] ka = lt.keys, kb = lc.keys;
            int la = lt.len, lb = lc.len;
            long[] merged = new long[la + lb];
            int i = 0, j = 0, mLen = 0;
            boolean changed = false;
            while (i < la && j < lb) {
                long va = ka[i], vb = kb[j];
                if (va == vb) {
                    merged[mLen++] = va;
                    i++;
                    j++;
                } else if (va < vb) {
                    if (left[0] <= 0) break;
                    merged[mLen++] = va;
                    i++;
                    left[0]--;
                    sizeDelta[0]++;
                    changed = true;
                    if (packedDelta != null) packedDelta.accept(va, true);
                } else {
                    if (left[0] <= 0) break;
                    j++;
                    left[0]--;
                    sizeDelta[0]--;
                    changed = true;
                    if (packedDelta != null) packedDelta.accept(vb, false);
                }
            }
            if (left[0] > 0) {
                while (i < la && left[0] > 0) {
                    long va = ka[i++];
                    merged[mLen++] = va;
                    left[0]--;
                    sizeDelta[0]++;
                    changed = true;
                    if (packedDelta != null) packedDelta.accept(va, true);
                }
                while (j < lb && left[0] > 0) {
                    long vb = kb[j++];
                    left[0]--;
                    sizeDelta[0]--;
                    changed = true;
                    if (packedDelta != null) packedDelta.accept(vb, false);
                }
            }
            if ((la - i) == (lb - j) && Arrays.equals(ka, i, la, kb, j, lb)) {
                return lt;
            }
            while (j < lb) merged[mLen++] = kb[j++];
            if (!changed) return lc;
            if (mLen == 0) return null;
            if (mLen <= MAX_LEAF || shift > MAX_SHIFT) {
                return new Leaf(STEP_OWNER, mLen, Arrays.copyOf(merged, Leaf.nextCap(mLen)));
            }
            Object splitOwner = new Object();
            Node split = new Branch(splitOwner, 0, 0, EMPTY_NODES);
            boolean[] addedOut = new boolean[1];
            for (int p = 0; p < mLen; p++) {
                long ek = merged[p];
                addedOut[0] = false;
                split = addNode(split, ek, mix64(ek), shift, splitOwner, addedOut);
            }
            return split;
        }
        if (target instanceof Branch bt && cur instanceof Branch bc) {
            int union = bt.nodeMap | bc.nodeMap;
            int outMap = 0, outCount = 0, outSize = 0;
            Node[] tmp = new Node[Integer.bitCount(union)];
            int ia = 0, ib = 0;
            boolean matchesTarget = true, matchesCur = true;
            while (union != 0) {
                int bit = Integer.lowestOneBit(union);
                union ^= bit;
                Node ca = (bt.nodeMap & bit) != 0 ? bt.children[ia++] : null;
                Node cb = (bc.nodeMap & bit) != 0 ? bc.children[ib++] : null;
                Node merged = (ca == cb || left[0] <= 0) ? cb : stepMerge(ca, cb, shift + SHIFT_STEP, left, sizeDelta, packedDelta);
                if (merged != null) {
                    outMap |= bit;
                    outSize += nodeSize(merged);
                    tmp[outCount++] = merged;
                    if (merged != ca) matchesTarget = false;
                    if (merged != cb) matchesCur = false;
                } else {
                    if (ca != null) matchesTarget = false;
                    if (cb != null) matchesCur = false;
                }
            }
            if (matchesTarget) return bt;
            if (matchesCur) return bc;
            if (outCount == 0) return null;
            if (outCount == 1 && tmp[0] instanceof Leaf) return tmp[0];
            return new Branch(STEP_OWNER, outMap, outSize, Arrays.copyOf(tmp, outCount));
        }
        if (target instanceof Branch bt && cur instanceof Leaf lc) {
            return stepMerge(bt, promoteLeaf(lc, shift), shift, left, sizeDelta, packedDelta);
        }
        Leaf lt = (Leaf) target;
        Branch bc = (Branch) cur;
        Branch targetBranch = promoteLeaf(lt, shift);
        Node merged = stepMerge(targetBranch, bc, shift, left, sizeDelta, packedDelta);
        return merged == targetBranch ? lt : merged;
    }

    public void forEachPacked(java.util.function.LongConsumer packedAction, Consumer<LodNodeKey> overflowAction) {
        if (size == 0) return;
        if (root != null && packedAction != null) visitNode(root, packedAction);
        if (!overflow.isEmpty() && overflowAction != null) overflow.forEach(overflowAction);
    }

    @Override
    public void forEach(Consumer<? super LodNodeKey> action) {
        Objects.requireNonNull(action);
        if (size == 0) return;
        if (root != null) visitNode(root, pk -> action.accept(LodNodeKey.unpack(pk)));
        if (!overflow.isEmpty()) overflow.forEach(action);
    }

    @Override
    public Iterator<LodNodeKey> iterator() {
        return new Iterator<>() {
            final ArrayDeque<Node> stack = new ArrayDeque<>();
            final Iterator<LodNodeKey> overflowIt = overflow.isEmpty() ? null : overflow.iterator();
            Leaf leaf;
            int offset;
            {
                if (root != null) stack.push(root);
                advance();
            }

            private void advance() {
                while ((leaf == null || offset >= leaf.len) && !stack.isEmpty()) {
                    Node n = stack.pop();
                    if (n instanceof Leaf l) {
                        leaf = l;
                        offset = 0;
                    } else {
                        Node[] children = ((Branch) n).children;
                        for (int i = children.length - 1; i >= 0; i--) stack.push(children[i]);
                    }
                }
            }

            @Override
            public boolean hasNext() {
                return (leaf != null && offset < leaf.len) || (overflowIt != null && overflowIt.hasNext());
            }

            @Override
            public LodNodeKey next() {
                if (leaf != null && offset < leaf.len) {
                    LodNodeKey k = LodNodeKey.unpack(leaf.keys[offset++]);
                    advance();
                    return k;
                }
                if (overflowIt != null && overflowIt.hasNext()) {
                    return overflowIt.next();
                }
                throw new NoSuchElementException();
            }
        };
    }

    @Override
    public boolean equals(Object obj) {
        if (this == obj) return true;
        if (!(obj instanceof Set<?> other) || this.size != other.size()) return false;
        if (this.size == 0) return true;
        if (other instanceof PersistentKeySet p) {
            if (!this.overflow.equals(p.overflow)) return false;
            if (this.root == p.root) return true;
            boolean[] equal = {true};
            if (this.root != null) {
                visitLimited(this.root, pk -> {
                    if (!p.containsPacked(pk)) {
                        equal[0] = false;
                        return false;
                    }
                    return true;
                });
            }
            return equal[0];
        }
        for (Object e : other) {
            if (!contains(e)) return false;
        }
        return true;
    }

    @Override
    public int hashCode() {
        int[] h = {0};
        if (root != null) {
            visitNode(root, pk -> h[0] += LodNodeKey.hashPacked(pk));
        }
        if (!overflow.isEmpty()) {
            for (LodNodeKey k : overflow) h[0] += k.hashCode();
        }
        return h[0];
    }

    private static void visitNode(Node node, java.util.function.LongConsumer action) {
        if (node instanceof Leaf leaf) {
            for (int i = 0; i < leaf.len; i++) action.accept(leaf.keys[i]);
        } else if (node instanceof Branch branch) {
            for (Node child : branch.children) visitNode(child, action);
        }
    }

    private static boolean visitLimited(Node node, java.util.function.LongPredicate action) {
        if (node == null) return true;
        if (node instanceof Leaf leaf) {
            for (int i = 0; i < leaf.len; i++) {
                if (!action.test(leaf.keys[i])) return false;
            }
            return true;
        }
        Branch branch = (Branch) node;
        for (Node child : branch.children) {
            if (!visitLimited(child, action)) return false;
        }
        return true;
    }

    private static boolean diffLeavesLimited(Leaf now, Leaf old, PackedStepConsumer out) {
        int i = 0, j = 0;
        int la = now.len, lb = old.len;
        long[] ka = now.keys, kb = old.keys;
        while (i < la && j < lb) {
            long keyNow = ka[i];
            long keyOld = kb[j];
            if (keyNow == keyOld) {
                i++;
                j++;
            } else if (keyNow < keyOld) {
                if (!out.accept(keyNow, true)) return false;
                i++;
            } else {
                if (!out.accept(keyOld, false)) return false;
                j++;
            }
        }
        while (i < la) {
            if (!out.accept(ka[i++], true)) return false;
        }
        while (j < lb) {
            if (!out.accept(kb[j++], false)) return false;
        }
        return true;
    }

    private static void diffRemovals(Node cur, Node prev, int shift, java.util.function.LongConsumer out) {
        if (cur == prev || prev == null) return;
        if (cur == null) {
            visitNode(prev, out);
            return;
        }
        if (cur instanceof Leaf leafCur && prev instanceof Leaf leafPrev) {
            long[] ka = leafCur.keys, kb = leafPrev.keys;
            int i = 0, j = 0, la = leafCur.len, lb = leafPrev.len;
            while (i < la && j < lb) {
                long keyNow = ka[i];
                long keyOld = kb[j];
                if (keyNow == keyOld) {
                    i++;
                    j++;
                } else if (keyNow < keyOld) {
                    i++;
                } else {
                    out.accept(keyOld);
                    j++;
                }
            }
            while (j < lb) out.accept(kb[j++]);
            return;
        }
        if (cur instanceof Branch bc && prev instanceof Branch bp) {
            int map = bp.nodeMap;
            int ib = 0;
            while (map != 0) {
                int bit = Integer.lowestOneBit(map);
                map ^= bit;
                Node pb = bp.children[ib++];
                if ((bc.nodeMap & bit) == 0) {
                    visitNode(pb, out);
                } else {
                    Node ca = bc.children[Integer.bitCount(bc.nodeMap & (bit - 1))];
                    if (ca != pb) diffRemovals(ca, pb, shift + SHIFT_STEP, out);
                }
            }
            return;
        }
        if (cur instanceof Leaf leafCur) {
            visitNode(prev, k -> {
                if (!containsInLeaf(leafCur, k)) out.accept(k);
            });
            return;
        }
        Leaf leafPrev = (Leaf) prev;
        Branch bc = (Branch) cur;
        for (int j = 0; j < leafPrev.len; j++) {
            long k = leafPrev.keys[j];
            if (!containsInNode(bc, k, mix64(k), shift)) out.accept(k);
        }
    }

    private static boolean diffLimitedNodes(Node now, Node old, int shift, PackedStepConsumer out) {
        if (now == old) return true;
        if (old == null) return visitLimited(now, k -> out.accept(k, true));
        if (now == null) return visitLimited(old, k -> out.accept(k, false));
        if (now instanceof Leaf leafNow && old instanceof Leaf leafOld) {
            return diffLeavesLimited(leafNow, leafOld, out);
        }
        if (now instanceof Branch ba && old instanceof Branch bb) {
            int union = ba.nodeMap | bb.nodeMap;
            while (union != 0) {
                int bit = Integer.lowestOneBit(union);
                union ^= bit;
                Node ca = (ba.nodeMap & bit) != 0 ? ba.children[Integer.bitCount(ba.nodeMap & (bit - 1))] : null;
                Node cb = (bb.nodeMap & bit) != 0 ? bb.children[Integer.bitCount(bb.nodeMap & (bit - 1))] : null;
                if (ca != cb && !diffLimitedNodes(ca, cb, shift + SHIFT_STEP, out)) return false;
            }
            return true;
        }
        if (!visitLimited(old, k -> containsInNode(now, k, mix64(k), shift) || out.accept(k, false))) return false;
        return visitLimited(now, k -> containsInNode(old, k, mix64(k), shift) || out.accept(k, true));
    }

    private static Node addFresh(Node node, long key, long hash, int shift, Object owner) {
        return addNode(node, key, hash, shift, owner, new boolean[1]);
    }

    private static Node addNode(Node node, long key, long hash, int shift, Object owner, boolean[] addedOut) {
        if (node == null) {
            addedOut[0] = true;
            return Leaf.single(owner, key);
        }
        if (node instanceof Leaf leaf) {
            long[] ks = leaf.keys;
            int len = leaf.len;
            int pos = 0;
            while (pos < len && ks[pos] < key) pos++;
            if (pos < len && ks[pos] == key) {
                return leaf;
            }
            addedOut[0] = true;
            if (len < MAX_LEAF || shift > MAX_SHIFT) {
                if (leaf.owner == owner) {
                    leaf.ensureCapacity(len + 1);
                    if (pos < len) {
                        System.arraycopy(leaf.keys, pos, leaf.keys, pos + 1, len - pos);
                    }
                    leaf.keys[pos] = key;
                    leaf.len = len + 1;
                    return leaf;
                }
                int cap = Leaf.nextCap(len + 1);
                long[] nks = new long[cap];
                System.arraycopy(ks, 0, nks, 0, pos);
                nks[pos] = key;
                if (pos < len) {
                    System.arraycopy(ks, pos, nks, pos + 1, len - pos);
                }
                return new Leaf(owner, len + 1, nks);
            }
            Branch split = new Branch(owner, 0, 0, EMPTY_NODES);
            boolean[] splitAdded = new boolean[1];
            for (int i = 0; i < len; i++) {
                long ek = ks[i];
                splitAdded[0] = false;
                split = (Branch) addNode(split, ek, mix64(ek), shift, owner, splitAdded);
            }
            return addNode(split, key, hash, shift, owner, addedOut);
        }
        Branch branch = (Branch) node;
        int slot = (int) ((hash >>> shift) & MASK_32);
        int bit = 1 << slot;
        int idx = Integer.bitCount(branch.nodeMap & (bit - 1));
        if ((branch.nodeMap & bit) == 0) {
            addedOut[0] = true;
            Node child = Leaf.single(owner, key);
            int curLen = branch.children.length;
            Node[] nextChildren = new Node[curLen + 1];
            System.arraycopy(branch.children, 0, nextChildren, 0, idx);
            nextChildren[idx] = child;
            if (idx < curLen) {
                System.arraycopy(branch.children, idx, nextChildren, idx + 1, curLen - idx);
            }
            if (branch.owner == owner) {
                branch.nodeMap |= bit;
                branch.size++;
                branch.children = nextChildren;
                return branch;
            }
            return new Branch(owner, branch.nodeMap | bit, branch.size + 1, nextChildren);
        }
        Node oldChild = branch.children[idx];
        Node newChild = addNode(oldChild, key, hash, shift + SHIFT_STEP, owner, addedOut);
        if (!addedOut[0]) return branch;
        if (branch.owner == owner) {
            branch.size++;
            if (newChild != oldChild) branch.children[idx] = newChild;
            return branch;
        }
        Node[] nextChildren = branch.children.clone();
        nextChildren[idx] = newChild;
        return new Branch(owner, branch.nodeMap, branch.size + 1, nextChildren);
    }

    private static Node removeNode(Node node, long key, long hash, int shift, Object owner, boolean[] removedOut) {
        if (node == null) return null;
        if (node instanceof Leaf leaf) {
            long[] ks = leaf.keys;
            int len = leaf.len;
            int pos = 0;
            while (pos < len && ks[pos] < key) pos++;
            if (pos >= len || ks[pos] != key) return leaf;
            removedOut[0] = true;
            if (len == 1) return null;
            int newLen = len - 1;
            if (leaf.owner == owner) {
                if (pos < newLen) {
                    System.arraycopy(ks, pos + 1, ks, pos, newLen - pos);
                }
                leaf.len = newLen;
                if (ks.length > 4 && newLen <= (ks.length >> 2)) {
                    leaf.keys = Arrays.copyOf(ks, Leaf.nextCap(newLen));
                }
                return leaf;
            }
            int cap = Leaf.nextCap(newLen);
            long[] nks = new long[cap];
            System.arraycopy(ks, 0, nks, 0, pos);
            if (pos < newLen) {
                System.arraycopy(ks, pos + 1, nks, pos, newLen - pos);
            }
            return new Leaf(owner, newLen, nks);
        }
        Branch branch = (Branch) node;
        int slot = (int) ((hash >>> shift) & MASK_32);
        int bit = 1 << slot;
        if ((branch.nodeMap & bit) == 0) return branch;
        int idx = Integer.bitCount(branch.nodeMap & (bit - 1));
        Node oldChild = branch.children[idx];
        Node newChild = removeNode(oldChild, key, hash, shift + SHIFT_STEP, owner, removedOut);
        if (!removedOut[0]) return branch;
        if (newChild == null) {
            int nextMap = branch.nodeMap ^ bit;
            if (nextMap == 0) return null;
            int curLen = branch.children.length;
            if (curLen == 2) {
                Node remaining = branch.children[idx == 0 ? 1 : 0];
                if (remaining instanceof Leaf) return remaining;
            }
            Node[] nextChildren = new Node[curLen - 1];
            System.arraycopy(branch.children, 0, nextChildren, 0, idx);
            if (idx < curLen - 1) {
                System.arraycopy(branch.children, idx + 1, nextChildren, idx, curLen - 1 - idx);
            }
            if (branch.owner == owner) {
                branch.nodeMap = nextMap;
                branch.size--;
                branch.children = nextChildren;
                return branch;
            }
            return new Branch(owner, nextMap, branch.size - 1, nextChildren);
        }
        if (branch.children.length == 1 && newChild instanceof Leaf) return newChild;
        if (branch.owner == owner) {
            branch.size--;
            if (newChild != oldChild) branch.children[idx] = newChild;
            return branch;
        }
        Node[] nextChildren = branch.children.clone();
        nextChildren[idx] = newChild;
        return new Branch(owner, branch.nodeMap, branch.size - 1, nextChildren);
    }

    /** Single-owner mutable builder producing immutable HAMT snapshots via O(1) epoch bump. */
    public static final class Mutable {
        private Node root;
        private Object owner = new Object();
        private final boolean[] changedOut = new boolean[1];
        private Set<LodNodeKey> overflow = Set.of();
        private boolean overflowOwned;
        private int size;
        private PersistentKeySet cachedSnapshot = EMPTY;

        public boolean add(LodNodeKey key) {
            long packed = key.packed();
            if (packed == LodNodeKey.UNPACKED) {
                if (overflow.contains(key)) return false;
                if (!overflowOwned) {
                    overflow = overflow.isEmpty() ? new HashSet<>(4) : new HashSet<>(overflow);
                    overflowOwned = true;
                }
                overflow.add(key);
                size++;
                cachedSnapshot = null;
                return true;
            }
            return addPacked(packed);
        }

        public boolean addPacked(long packed) {
            changedOut[0] = false;
            root = addNode(root, packed, mix64(packed), 0, owner, changedOut);
            if (!changedOut[0]) return false;
            size++;
            cachedSnapshot = null;
            return true;
        }

        public boolean remove(LodNodeKey key) {
            long packed = key.packed();
            if (packed == LodNodeKey.UNPACKED) {
                if (!overflow.contains(key)) return false;
                if (!overflowOwned) {
                    overflow = new HashSet<>(overflow);
                    overflowOwned = true;
                }
                overflow.remove(key);
                size--;
                cachedSnapshot = null;
                return true;
            }
            return removePacked(packed);
        }

        public boolean removePacked(long packed) {
            if (root == null) return false;
            changedOut[0] = false;
            root = removeNode(root, packed, mix64(packed), 0, owner, changedOut);
            if (!changedOut[0]) return false;
            size--;
            cachedSnapshot = null;
            return true;
        }

        public PersistentKeySet snapshot() {
            if (cachedSnapshot != null) return cachedSnapshot;
            if (size == 0) {
                cachedSnapshot = EMPTY;
                return EMPTY;
            }
            owner = new Object();
            if (overflowOwned) {
                overflow = overflow.isEmpty() ? Set.of() : Set.copyOf(overflow);
                overflowOwned = false;
            }
            VarHandle.releaseFence();
            cachedSnapshot = new PersistentKeySet(root, overflow, size);
            return cachedSnapshot;
        }
    }
}
