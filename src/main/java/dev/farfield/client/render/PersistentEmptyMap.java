package dev.farfield.client.render;

import dev.farfield.lod.hierarchy.LodNodeKey;
import it.unimi.dsi.fastutil.longs.Long2ByteOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongIterator;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import java.lang.invoke.VarHandle;
import java.util.*;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

/**
 * Copy-on-write 32-way HAMT with compact sorted primitive leaves storing 1-byte
 * certificates for known-empty LOD nodes across scene, GPU hierarchy, and renderer boundaries.
 */
public final class PersistentEmptyMap {
    public static final byte FLAG_PRESENT = 1;
    public static final byte FLAG_UNDERLAY = 2;
    public static final byte FLAG_STAMPED = 4;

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
        Node[] children;

        Branch(Object owner, int nodeMap, Node[] children) {
            this.owner = owner;
            this.nodeMap = nodeMap;
            this.children = children;
        }
    }

    private static final class Leaf implements Node {
        final Object owner;
        int len;
        long[] keys;
        byte[] vals;

        Leaf(Object owner, int len, long[] keys, byte[] vals) {
            this.owner = owner;
            this.len = len;
            this.keys = keys;
            this.vals = vals;
        }

        static Leaf single(Object owner, long key, byte val) {
            return new Leaf(owner, 1, new long[]{key, 0L}, new byte[]{val, 0});
        }

        Leaf copyForValueUpdate(Object nextOwner) {
            return new Leaf(nextOwner, len, keys.clone(), vals.clone());
        }

        void ensureCapacity(int minCap) {
            if (keys.length >= minCap) return;
            int cap = nextCap(minCap);
            keys = Arrays.copyOf(keys, cap);
            vals = Arrays.copyOf(vals, cap);
        }

        static int nextCap(int minCap) {
            if (minCap <= 2) return 2;
            if (minCap <= 4) return 4;
            if (minCap <= 8) return 8;
            if (minCap <= 16) return 16;
            return minCap;
        }
    }

    public static final PersistentEmptyMap EMPTY = new PersistentEmptyMap(null, Map.of(), 0);

    @FunctionalInterface
    public interface PackedConsumer {
        void accept(long packed, byte flags);
    }

    @FunctionalInterface
    public interface PackedChangeConsumer {
        void accept(long packed, byte oldFlags, byte newFlags);
    }

    @FunctionalInterface
    public interface ObjectChangeConsumer {
        void accept(LodNodeKey key, byte oldFlags, byte newFlags);
    }

    public static final class EmptyDelta {
        public static final EmptyDelta EMPTY = new EmptyDelta(
                new long[0], new byte[0], 0, new long[0], 0, Map.of(), Set.of());

        private final long[] upsertPacked;
        private final byte[] upsertFlags;
        private final int upsertCount;
        private final long[] removedPacked;
        private final int removedCount;
        private final Map<LodNodeKey, Byte> overflowUpserts;
        private final Set<LodNodeKey> overflowRemovals;

        public EmptyDelta(long[] upsertPacked, byte[] upsertFlags, int upsertCount,
                          long[] removedPacked, int removedCount,
                          Map<LodNodeKey, Byte> overflowUpserts, Set<LodNodeKey> overflowRemovals) {
            this.upsertPacked = upsertPacked;
            this.upsertFlags = upsertFlags;
            this.upsertCount = upsertCount;
            this.removedPacked = removedPacked;
            this.removedCount = removedCount;
            this.overflowUpserts = overflowUpserts == null || overflowUpserts.isEmpty() ? Map.of() : Map.copyOf(overflowUpserts);
            this.overflowRemovals = overflowRemovals == null || overflowRemovals.isEmpty() ? Set.of() : Set.copyOf(overflowRemovals);
        }

        public boolean isEmpty() {
            return upsertCount == 0 && removedCount == 0 && overflowUpserts.isEmpty() && overflowRemovals.isEmpty();
        }

        public int upsertCount() { return upsertCount; }
        public long upsertPackedAt(int index) { return upsertPacked[index]; }
        public byte upsertFlagsAt(int index) { return upsertFlags[index]; }
        public int removedCount() { return removedCount; }
        public long removedPackedAt(int index) { return removedPacked[index]; }
        public Map<LodNodeKey, Byte> overflowUpserts() { return overflowUpserts; }
        public Set<LodNodeKey> overflowRemovals() { return overflowRemovals; }
    }

    private final Node root;
    private final Map<LodNodeKey, Byte> overflow;
    private final int size;

    private PersistentEmptyMap(Node root, Map<LodNodeKey, Byte> overflow, int size) {
        this.root = root;
        this.overflow = overflow;
        this.size = size;
    }

    public static byte flags(boolean underlay, boolean stamped) {
        return (byte) (FLAG_PRESENT | (underlay ? FLAG_UNDERLAY : 0) | (stamped ? FLAG_STAMPED : 0));
    }

    public static byte flagsFromDerived(long sourceStamp, long derivedVersion) {
        return flagsFromDerived(1, sourceStamp, derivedVersion);
    }

    public static byte flagsFromDerived(int level, long sourceStamp, long derivedVersion) {
        boolean saved = sourceStamp >= 0L && derivedVersion >= 0L;
        boolean underlay = RefinementService.underlay(level, saved && derivedVersion >= (1L << 62));
        return flags(underlay, saved);
    }

    public static boolean isUnderlay(byte flags) {
        return (flags & FLAG_UNDERLAY) != 0;
    }

    public static boolean isStamped(byte flags) {
        return (flags & FLAG_STAMPED) != 0;
    }

    /** Invertible SplitMix64 bijection guaranteeing collision-free 64-bit HAMT routing. */
    private static long mix64(long z) {
        z = (z ^ (z >>> 30)) * 0xbf58476d1ce4e5b9L;
        z = (z ^ (z >>> 27)) * 0x94d049bb133111ebL;
        return z ^ (z >>> 31);
    }

    private static byte findInLeaf(Leaf leaf, long packed) {
        long[] ks = leaf.keys;
        int len = leaf.len;
        for (int i = 0; i < len; i++) {
            long k = ks[i];
            if (k == packed) return leaf.vals[i];
            if (k > packed) return (byte) 0;
        }
        return (byte) 0;
    }

    private static byte getFromNode(Node cur, long packed, long hash, int shift) {
        while (cur instanceof Branch b) {
            int bit = 1 << ((int) ((hash >>> shift) & MASK_32));
            if ((b.nodeMap & bit) == 0) return (byte) 0;
            cur = b.children[Integer.bitCount(b.nodeMap & (bit - 1))];
            shift += SHIFT_STEP;
        }
        return cur instanceof Leaf leaf ? findInLeaf(leaf, packed) : (byte) 0;
    }

    public int size() {
        return size;
    }

    public boolean isEmpty() {
        return size == 0;
    }

    public byte get(LodNodeKey key) {
        long packed = key.packed();
        if (packed == LodNodeKey.UNPACKED) {
            Byte val = overflow.get(key);
            return val == null ? (byte) 0 : val;
        }
        return getPacked(packed);
    }

    public byte getPacked(long packed) {
        return root == null ? (byte) 0 : getFromNode(root, packed, mix64(packed), 0);
    }

    public boolean contains(LodNodeKey key) {
        return get(key) != 0;
    }

    public boolean containsPacked(long packed) {
        return getPacked(packed) != 0;
    }

    private static void visitNode(Node node, PackedConsumer action) {
        if (node instanceof Leaf leaf) {
            for (int i = 0; i < leaf.len; i++) {
                action.accept(leaf.keys[i], leaf.vals[i]);
            }
        } else if (node instanceof Branch branch) {
            for (Node child : branch.children) {
                visitNode(child, action);
            }
        }
    }

    private static void emitSubtreeChanges(Node node, boolean added, PackedChangeConsumer out) {
        if (node instanceof Leaf leaf) {
            for (int i = 0; i < leaf.len; i++) {
                if (added) {
                    out.accept(leaf.keys[i], (byte) 0, leaf.vals[i]);
                } else {
                    out.accept(leaf.keys[i], leaf.vals[i], (byte) 0);
                }
            }
        } else if (node instanceof Branch branch) {
            for (Node child : branch.children) {
                emitSubtreeChanges(child, added, out);
            }
        }
    }

    public void forEachPacked(PackedConsumer packedAction, BiConsumer<LodNodeKey, Byte> overflowAction) {
        if (size == 0) return;
        if (root != null && packedAction != null) {
            visitNode(root, packedAction);
        }
        if (!overflow.isEmpty() && overflowAction != null) {
            overflow.forEach(overflowAction);
        }
    }

    public void forEachKey(Consumer<LodNodeKey> consumer) {
        if (size == 0) return;
        if (root != null) {
            visitNode(root, (k, unused) -> consumer.accept(LodNodeKey.unpack(k)));
        }
        if (!overflow.isEmpty()) {
            overflow.keySet().forEach(consumer);
        }
    }

    public Set<LodNodeKey> copyKeys() {
        if (size == 0) return Set.of();
        var set = new HashSet<LodNodeKey>(size);
        forEachKey(set::add);
        return Set.copyOf(set);
    }

    private static void diffLeaves(Leaf a, Leaf b, PackedChangeConsumer out) {
        int i = 0, j = 0;
        int la = a.len, lb = b.len;
        long[] ka = a.keys, kb = b.keys;
        byte[] va = a.vals, vb = b.vals;
        while (i < la && j < lb) {
            long keyA = ka[i];
            long keyB = kb[j];
            if (keyA == keyB) {
                byte oldV = va[i];
                byte newV = vb[j];
                if (oldV != newV) out.accept(keyA, oldV, newV);
                i++;
                j++;
            } else if (keyA < keyB) {
                out.accept(keyA, va[i], (byte) 0);
                i++;
            } else {
                out.accept(keyB, (byte) 0, vb[j]);
                j++;
            }
        }
        while (i < la) {
            out.accept(ka[i], va[i], (byte) 0);
            i++;
        }
        while (j < lb) {
            out.accept(kb[j], (byte) 0, vb[j]);
            j++;
        }
    }

    private static void visitBranchAgainstLeaf(Node sub, Leaf leaf, int shift, boolean branchIsPrev,
                                               PackedChangeConsumer out) {
        if (sub instanceof Leaf bLeaf) {
            if (branchIsPrev) {
                diffLeafVsSubsetHint(bLeaf, leaf, true, out);
            } else {
                diffLeafVsSubsetHint(bLeaf, leaf, false, out);
            }
            return;
        }
        Branch b = (Branch) sub;
        for (Node child : b.children) {
            visitBranchAgainstLeaf(child, leaf, shift + SHIFT_STEP, branchIsPrev, out);
        }
    }

    private static void diffLeafVsSubsetHint(Leaf branchLeaf, Leaf otherLeaf, boolean branchIsPrev,
                                             PackedChangeConsumer out) {
        for (int i = 0; i < branchLeaf.len; i++) {
            long k = branchLeaf.keys[i];
            byte bv = branchLeaf.vals[i];
            byte ov = findInLeaf(otherLeaf, k);
            if (bv != ov) {
                if (branchIsPrev) {
                    out.accept(k, bv, ov);
                } else {
                    out.accept(k, ov, bv);
                }
            }
        }
    }

    private static void diffBranchAndLeaf(Branch branch, Leaf leaf, int shift, boolean branchIsPrev,
                                          PackedChangeConsumer out) {
        visitBranchAgainstLeaf(branch, leaf, shift, branchIsPrev, out);
        for (int i = 0; i < leaf.len; i++) {
            long k = leaf.keys[i];
            if (getFromNode(branch, k, mix64(k), shift) == 0) {
                byte lv = leaf.vals[i];
                if (branchIsPrev) {
                    out.accept(k, (byte) 0, lv);
                } else {
                    out.accept(k, lv, (byte) 0);
                }
            }
        }
    }

    private static void diffNodes(Node prev, Node cur, int shift, PackedChangeConsumer out) {
        if (prev == cur) return;
        if (prev == null) {
            emitSubtreeChanges(cur, true, out);
            return;
        }
        if (cur == null) {
            emitSubtreeChanges(prev, false, out);
            return;
        }
        if (prev instanceof Leaf leafA && cur instanceof Leaf leafB) {
            diffLeaves(leafA, leafB, out);
            return;
        }
        if (prev instanceof Branch ba && cur instanceof Branch bb) {
            int union = ba.nodeMap | bb.nodeMap;
            while (union != 0) {
                int bit = Integer.lowestOneBit(union);
                union ^= bit;
                Node ca = (ba.nodeMap & bit) != 0 ? ba.children[Integer.bitCount(ba.nodeMap & (bit - 1))] : null;
                Node cb = (bb.nodeMap & bit) != 0 ? bb.children[Integer.bitCount(bb.nodeMap & (bit - 1))] : null;
                if (ca != cb) {
                    diffNodes(ca, cb, shift + SHIFT_STEP, out);
                }
            }
            return;
        }
        if (prev instanceof Branch ba && cur instanceof Leaf lb) {
            diffBranchAndLeaf(ba, lb, shift, true, out);
        } else {
            diffBranchAndLeaf((Branch) cur, (Leaf) prev, shift, false, out);
        }
    }

    public void changesFrom(PersistentEmptyMap previous, PackedChangeConsumer packedChanges, ObjectChangeConsumer overflowChanges) {
        if (this == previous) return;
        if (packedChanges != null && this.root != previous.root) {
            diffNodes(previous.root, this.root, 0, packedChanges);
        }
        if ((!previous.overflow.isEmpty() || !this.overflow.isEmpty()) && overflowChanges != null) {
            for (var entry : previous.overflow.entrySet()) {
                if (!this.overflow.containsKey(entry.getKey())) {
                    overflowChanges.accept(entry.getKey(), entry.getValue(), (byte) 0);
                }
            }
            for (var entry : this.overflow.entrySet()) {
                Byte prevV = previous.overflow.get(entry.getKey());
                byte oldB = prevV == null ? (byte) 0 : prevV;
                byte newB = entry.getValue();
                if (oldB != newB) {
                    overflowChanges.accept(entry.getKey(), oldB, newB);
                }
            }
        }
    }

    private static Node putFresh(Node node, long key, byte val, long hash, int shift, Object owner) {
        return putNode(node, key, val, hash, shift, owner, new byte[1]);
    }

    private static Node putNode(Node node, long key, byte val, long hash, int shift, Object owner, byte[] prevOut) {
        if (node == null) {
            prevOut[0] = (byte) 0;
            return Leaf.single(owner, key, val);
        }
        if (node instanceof Leaf leaf) {
            long[] ks = leaf.keys;
            int len = leaf.len;
            int pos = 0;
            while (pos < len && ks[pos] < key) pos++;
            if (pos < len && ks[pos] == key) {
                byte old = leaf.vals[pos];
                prevOut[0] = old;
                if (old == val) return leaf;
                Leaf w = leaf.owner == owner ? leaf : leaf.copyForValueUpdate(owner);
                w.vals[pos] = val;
                return w;
            }
            prevOut[0] = (byte) 0;
            if (len < MAX_LEAF || shift > MAX_SHIFT) {
                if (leaf.owner == owner) {
                    leaf.ensureCapacity(len + 1);
                    if (pos < len) {
                        System.arraycopy(leaf.keys, pos, leaf.keys, pos + 1, len - pos);
                        System.arraycopy(leaf.vals, pos, leaf.vals, pos + 1, len - pos);
                    }
                    leaf.keys[pos] = key;
                    leaf.vals[pos] = val;
                    leaf.len = len + 1;
                    return leaf;
                }
                int cap = Leaf.nextCap(len + 1);
                long[] nks = new long[cap];
                byte[] nvs = new byte[cap];
                System.arraycopy(ks, 0, nks, 0, pos);
                System.arraycopy(leaf.vals, 0, nvs, 0, pos);
                nks[pos] = key;
                nvs[pos] = val;
                if (pos < len) {
                    System.arraycopy(ks, pos, nks, pos + 1, len - pos);
                    System.arraycopy(leaf.vals, pos, nvs, pos + 1, len - pos);
                }
                return new Leaf(owner, len + 1, nks, nvs);
            }
            Branch split = new Branch(owner, 0, EMPTY_NODES);
            for (int i = 0; i < len; i++) {
                long ek = ks[i];
                split = (Branch) putFresh(split, ek, leaf.vals[i], mix64(ek), shift, owner);
            }
            return putFresh(split, key, val, hash, shift, owner);
        }
        Branch branch = (Branch) node;
        int slot = (int) ((hash >>> shift) & MASK_32);
        int bit = 1 << slot;
        int idx = Integer.bitCount(branch.nodeMap & (bit - 1));
        if ((branch.nodeMap & bit) == 0) {
            prevOut[0] = (byte) 0;
            Node child = Leaf.single(owner, key, val);
            int curLen = branch.children.length;
            Node[] nextChildren = new Node[curLen + 1];
            System.arraycopy(branch.children, 0, nextChildren, 0, idx);
            nextChildren[idx] = child;
            if (idx < curLen) {
                System.arraycopy(branch.children, idx, nextChildren, idx + 1, curLen - idx);
            }
            if (branch.owner == owner) {
                branch.nodeMap |= bit;
                branch.children = nextChildren;
                return branch;
            }
            return new Branch(owner, branch.nodeMap | bit, nextChildren);
        }
        Node oldChild = branch.children[idx];
        Node newChild = putNode(oldChild, key, val, hash, shift + SHIFT_STEP, owner, prevOut);
        if (newChild == oldChild) return branch;
        if (branch.owner == owner) {
            branch.children[idx] = newChild;
            return branch;
        }
        Node[] nextChildren = branch.children.clone();
        nextChildren[idx] = newChild;
        return new Branch(owner, branch.nodeMap, nextChildren);
    }

    private static Node removeNode(Node node, long key, long hash, int shift, Object owner, byte[] prevOut) {
        if (node == null) {
            prevOut[0] = (byte) 0;
            return null;
        }
        if (node instanceof Leaf leaf) {
            long[] ks = leaf.keys;
            int len = leaf.len;
            int pos = 0;
            while (pos < len && ks[pos] < key) pos++;
            if (pos >= len || ks[pos] != key) {
                prevOut[0] = (byte) 0;
                return leaf;
            }
            prevOut[0] = leaf.vals[pos];
            if (len == 1) return null;
            int newLen = len - 1;
            if (leaf.owner == owner) {
                if (pos < newLen) {
                    System.arraycopy(ks, pos + 1, ks, pos, newLen - pos);
                    System.arraycopy(leaf.vals, pos + 1, leaf.vals, pos, newLen - pos);
                }
                leaf.len = newLen;
                if (ks.length > 4 && newLen <= (ks.length >> 2)) {
                    int cap = Leaf.nextCap(newLen);
                    leaf.keys = Arrays.copyOf(ks, cap);
                    leaf.vals = Arrays.copyOf(leaf.vals, cap);
                }
                return leaf;
            }
            int cap = Leaf.nextCap(newLen);
            long[] nks = new long[cap];
            byte[] nvs = new byte[cap];
            System.arraycopy(ks, 0, nks, 0, pos);
            System.arraycopy(leaf.vals, 0, nvs, 0, pos);
            if (pos < newLen) {
                System.arraycopy(ks, pos + 1, nks, pos, newLen - pos);
                System.arraycopy(leaf.vals, pos + 1, nvs, pos, newLen - pos);
            }
            return new Leaf(owner, newLen, nks, nvs);
        }
        Branch branch = (Branch) node;
        int slot = (int) ((hash >>> shift) & MASK_32);
        int bit = 1 << slot;
        if ((branch.nodeMap & bit) == 0) {
            prevOut[0] = (byte) 0;
            return branch;
        }
        int idx = Integer.bitCount(branch.nodeMap & (bit - 1));
        Node oldChild = branch.children[idx];
        Node newChild = removeNode(oldChild, key, hash, shift + SHIFT_STEP, owner, prevOut);
        if (newChild == oldChild) return branch;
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
                branch.children = nextChildren;
                return branch;
            }
            return new Branch(owner, nextMap, nextChildren);
        }
        if (branch.children.length == 1 && newChild instanceof Leaf) {
            return newChild;
        }
        if (branch.owner == owner) {
            branch.children[idx] = newChild;
            return branch;
        }
        Node[] nextChildren = branch.children.clone();
        nextChildren[idx] = newChild;
        return new Branch(owner, branch.nodeMap, nextChildren);
    }

    public PersistentEmptyMap applyBatch(
            Long2ByteOpenHashMap upserts, LongOpenHashSet removals,
            Map<LodNodeKey, Byte> overflowUpserts, Set<LodNodeKey> overflowRemovals,
            PackedChangeConsumer membershipChanges, ObjectChangeConsumer overflowMembershipChanges) {
        boolean hasPacked = (upserts != null && !upserts.isEmpty()) || (removals != null && !removals.isEmpty());
        boolean hasOverflow = (overflowUpserts != null && !overflowUpserts.isEmpty())
                || (overflowRemovals != null && !overflowRemovals.isEmpty());
        if (!hasPacked && !hasOverflow) return this;

        Node nextRoot = this.root;
        int nextSize = this.size;
        boolean changed = false;
        Object batchOwner = new Object();
        byte[] prevOut = new byte[1];

        if (removals != null && !removals.isEmpty()) {
            LongIterator it = removals.iterator();
            while (it.hasNext()) {
                long k = it.nextLong();
                if (nextRoot == null) break;
                nextRoot = removeNode(nextRoot, k, mix64(k), 0, batchOwner, prevOut);
                byte old = prevOut[0];
                if (old == 0) continue;
                nextSize--;
                changed = true;
                if (membershipChanges != null) membershipChanges.accept(k, old, (byte) 0);
            }
        }

        if (upserts != null && !upserts.isEmpty()) {
            var it = upserts.long2ByteEntrySet().fastIterator();
            while (it.hasNext()) {
                var e = it.next();
                long k = e.getLongKey();
                byte val = e.getByteValue();
                if (val == 0) continue;
                nextRoot = putNode(nextRoot, k, val, mix64(k), 0, batchOwner, prevOut);
                byte old = prevOut[0];
                if (old == val) continue;
                if (old == 0) nextSize++;
                changed = true;
                if (old == 0 && membershipChanges != null) {
                    membershipChanges.accept(k, (byte) 0, val);
                }
            }
        }

        Map<LodNodeKey, Byte> nextOverflow = overflow;
        if (hasOverflow) {
            HashMap<LodNodeKey, Byte> mutableOverflow = null;
            if (overflowRemovals != null) {
                for (var key : overflowRemovals) {
                    Byte old = mutableOverflow != null ? mutableOverflow.get(key) : nextOverflow.get(key);
                    if (old == null) continue;
                    if (mutableOverflow == null) mutableOverflow = new HashMap<>(nextOverflow);
                    mutableOverflow.remove(key);
                    nextSize--;
                    changed = true;
                    if (overflowMembershipChanges != null) overflowMembershipChanges.accept(key, old, (byte) 0);
                }
            }
            if (overflowUpserts != null) {
                for (var e : overflowUpserts.entrySet()) {
                    byte val = e.getValue();
                    if (val == 0) continue;
                    LodNodeKey key = e.getKey();
                    Byte oldObj = mutableOverflow != null ? mutableOverflow.get(key) : nextOverflow.get(key);
                    byte old = oldObj == null ? (byte) 0 : oldObj;
                    if (old == val) continue;
                    if (mutableOverflow == null) mutableOverflow = new HashMap<>(nextOverflow);
                    mutableOverflow.put(key, val);
                    if (old == 0) nextSize++;
                    changed = true;
                    if (old == 0 && overflowMembershipChanges != null) {
                        overflowMembershipChanges.accept(key, (byte) 0, val);
                    }
                }
            }
            if (mutableOverflow != null) {
                nextOverflow = mutableOverflow.isEmpty() ? Map.of() : Map.copyOf(mutableOverflow);
            }
        }

        if (!changed) return this;
        if (nextSize == 0) return EMPTY;
        VarHandle.releaseFence();
        return new PersistentEmptyMap(nextRoot, nextOverflow, nextSize);
    }

    @Override
    public boolean equals(Object obj) {
        if (this == obj) return true;
        if (!(obj instanceof PersistentEmptyMap other)) return false;
        if (this.size != other.size || !this.overflow.equals(other.overflow)) return false;
        if (this.root == other.root) return true;
        boolean[] equal = {true};
        if (this.root != null) {
            visitNode(this.root, (k, v) -> {
                if (equal[0] && other.getPacked(k) != v) {
                    equal[0] = false;
                }
            });
        }
        return equal[0];
    }

    @Override
    public int hashCode() {
        int[] h = {size * 31 + overflow.hashCode()};
        if (root != null) {
            visitNode(root, (k, v) -> {
                long m = mix64(k ^ v);
                h[0] += (int) (m ^ (m >>> 32));
            });
        }
        return h[0];
    }

    /** Single-owner mutable builder producing immutable HAMT snapshots via O(1) epoch bump. */
    public static final class Mutable {
        private Node root;
        private Object owner = new Object();
        private final byte[] prevOut = new byte[1];
        private Map<LodNodeKey, Byte> overflow = Map.of();
        private boolean overflowOwned;
        private int size;
        private PersistentEmptyMap cachedSnapshot = EMPTY;

        public int size() {
            return size;
        }

        public boolean isEmpty() {
            return size == 0;
        }

        public byte get(LodNodeKey key) {
            long packed = key.packed();
            if (packed == LodNodeKey.UNPACKED) {
                Byte v = overflow.get(key);
                return v == null ? (byte) 0 : v;
            }
            return getPacked(packed);
        }

        public byte getPacked(long packed) {
            return root == null ? (byte) 0 : getFromNode(root, packed, mix64(packed), 0);
        }

        public boolean contains(LodNodeKey key) {
            return get(key) != 0;
        }

        public boolean containsPacked(long packed) {
            return getPacked(packed) != 0;
        }

        public byte put(LodNodeKey key, byte flags) {
            long packed = key.packed();
            if (packed == LodNodeKey.UNPACKED) {
                if (flags == 0) throw new IllegalArgumentException("Empty flags must be non-zero");
                Byte prevObj = overflow.get(key);
                byte prev = prevObj == null ? (byte) 0 : prevObj;
                if (prev == flags) return prev;
                if (!overflowOwned) {
                    overflow = overflow.isEmpty() ? new HashMap<>(4) : new HashMap<>(overflow);
                    overflowOwned = true;
                }
                overflow.put(key, flags);
                if (prev == 0) size++;
                cachedSnapshot = null;
                return prev;
            }
            return putPacked(packed, flags);
        }

        public byte putPacked(long packed, byte flags) {
            if (flags == 0) throw new IllegalArgumentException("Empty flags must be non-zero");
            root = putNode(root, packed, flags, mix64(packed), 0, owner, prevOut);
            byte prev = prevOut[0];
            if (prev == flags) return prev;
            if (prev == 0) size++;
            cachedSnapshot = null;
            return prev;
        }

        public byte remove(LodNodeKey key) {
            long packed = key.packed();
            if (packed == LodNodeKey.UNPACKED) {
                if (overflow.isEmpty()) return (byte) 0;
                Byte prevObj = overflow.get(key);
                if (prevObj == null) return (byte) 0;
                if (!overflowOwned) {
                    overflow = new HashMap<>(overflow);
                    overflowOwned = true;
                }
                overflow.remove(key);
                size--;
                cachedSnapshot = null;
                return prevObj;
            }
            return removePacked(packed);
        }

        public byte removePacked(long packed) {
            if (root == null) return (byte) 0;
            root = removeNode(root, packed, mix64(packed), 0, owner, prevOut);
            byte prev = prevOut[0];
            if (prev == 0) return (byte) 0;
            size--;
            cachedSnapshot = null;
            return prev;
        }

        public void clear() {
            if (size == 0) return;
            root = null;
            owner = new Object();
            overflow = Map.of();
            overflowOwned = false;
            size = 0;
            cachedSnapshot = EMPTY;
        }

        public PersistentEmptyMap snapshot() {
            if (cachedSnapshot != null) return cachedSnapshot;
            if (size == 0) {
                cachedSnapshot = EMPTY;
                return EMPTY;
            }
            owner = new Object();
            if (overflowOwned) {
                overflow = overflow.isEmpty() ? Map.of() : Map.copyOf(overflow);
                overflowOwned = false;
            }
            VarHandle.releaseFence();
            cachedSnapshot = new PersistentEmptyMap(root, overflow, size);
            return cachedSnapshot;
        }
    }
}
