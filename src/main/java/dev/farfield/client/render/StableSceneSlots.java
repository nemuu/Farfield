package dev.farfield.client.render;

import java.util.*;
import java.util.function.Function;
import it.unimi.dsi.fastutil.ints.IntAVLTreeSet;
import it.unimi.dsi.fastutil.objects.Object2IntOpenHashMap;
import it.unimi.dsi.fastutil.objects.Object2ObjectOpenHashMap;

/** Stable node/part addresses with independently reusable fixed-capacity draw buckets. */
final class StableSceneSlots<K,P,B> {
    /** A page bank shares all geometry bindings, so it can amortize more draws. */
    static int drawBucketCapacity(boolean paged,int deviceMaximum) {
        // Stable CPU addresses do not require a small native indirect-count range.
        // A bounded larger range avoids thousands of calls sharing identical bindings.
        int capacity=paged?Math.clamp(Integer.getInteger("farfield.pagedDrawBucketCapacity",16384),1,65536):128;
        return Math.min(capacity,Math.max(1,deviceMaximum));
    }
    record Part<P>(int node, P value) {}
    record Bucket<B>(B key, int used) {}
    private static final class Allocation<B> {
        B key;
        final BitSet used = new BitSet();
        int count;
        int nextFreeHint;
    }
    private final int bucketCapacity, nodeLimit;
    private final Function<P,B> batchOf;
    private final Object2IntOpenHashMap<K> nodeIds = new Object2IntOpenHashMap<>();
    private final IntAVLTreeSet freeNodes = new IntAVLTreeSet(), freeBuckets = new IntAVLTreeSet();
    private final Map<B,IntAVLTreeSet> available = new Object2ObjectOpenHashMap<>();
    private final ArrayList<Allocation<B>> allocations = new ArrayList<>();
    private final BitSet dirtyBuckets = new BitSet();
    private boolean batchActive;
    private SceneList<K> nodes = SceneList.empty();
    private SceneList<Part<P>> parts = SceneList.empty();
    private SceneList<Bucket<B>> buckets = SceneList.empty();
    private SceneMap<K,List<Integer>> owners = SceneMap.empty();
    private final Object2ObjectOpenHashMap<K,List<Integer>> liveOwners = new Object2ObjectOpenHashMap<>(1024);
    private SceneList.Editor<K> nodesEd;
    private SceneList.Editor<Part<P>> partsEd;
    private SceneMap.Editor<K,List<Integer>> ownersEd;
    private int liveParts;

    StableSceneSlots(int bucketCapacity, int nodeLimit, Function<P,B> batchOf) {
        if (bucketCapacity < 1 || nodeLimit < 1) throw new IllegalArgumentException("Invalid slot limits");
        this.bucketCapacity = bucketCapacity; this.nodeLimit = nodeLimit; this.batchOf = batchOf;
        nodeIds.defaultReturnValue(-1);
    }

    void beginBatch() {
        if (batchActive) throw new IllegalStateException("Scene slot batch already active");
        batchActive = true;
        nodesEd = nodes.edit();
        partsEd = parts.edit();
    }

    void endBatch() {
        if (!batchActive) return;
        batchActive = false;
        if (!dirtyBuckets.isEmpty()) {
            var bucketsEd = buckets.edit();
            for (int b = dirtyBuckets.nextSetBit(0); b >= 0; b = dirtyBuckets.nextSetBit(b + 1)) {
                Allocation<B> a = b < allocations.size() ? allocations.get(b) : null;
                bucketsEd.set(b, (a == null || a.count == 0) ? null : new Bucket<>(a.key, a.count));
            }
            dirtyBuckets.clear();
            buckets = bucketsEd.finish();
        }
        nodes = nodesEd.finish();
        parts = partsEd.finish();
        if (ownersEd != null) owners = ownersEd.finish();
        nodesEd = null;
        partsEd = null;
        ownersEd = null;
    }

    private int nodesSize() { return nodesEd != null ? nodesEd.size() : nodes.size(); }
    private void setNode(int index, K value) { if (nodesEd != null) nodesEd.set(index, value); else nodes = nodes.with(index, value); }
    private void setPart(int index, Part<P> value) { if (partsEd != null) partsEd.set(index, value); else parts = parts.with(index, value); }
    private void setBucket(int index, Bucket<B> value) { if (batchActive) dirtyBuckets.set(index); else buckets = buckets.with(index, value); }
    private List<Integer> getOwner(K key) { return liveOwners.get(key); }
    List<Integer> ownerParts(K key) { return liveOwners.get(key); }
    private void putOwner(K key, List<Integer> value) {
        liveOwners.put(key, value);
        if (batchActive) { if (ownersEd == null) ownersEd = owners.edit(); ownersEd.put(key, value); }
        else owners = owners.with(key, value);
    }
    private void removeOwner(K key) {
        liveOwners.remove(key);
        if (batchActive) { if (ownersEd == null) ownersEd = owners.edit(); ownersEd.remove(key); }
        else owners = owners.without(key);
    }

    boolean replace(K key, List<P> next) {
        if (next.isEmpty()) { remove(key); return true; }
        int node = nodeIds.getInt(key);
        if (node < 0) {
            if (freeNodes.isEmpty() && nodesSize() >= nodeLimit) return false;
            node = freeNodes.isEmpty() ? nodesSize() : takeFirst(freeNodes);
            nodeIds.put(key,node); setNode(node,key);
        }
        List<Integer> old = getOwner(key);
        if (next.size() == 1) {
            P part = next.get(0);
            B batch = Objects.requireNonNull(batchOf.apply(part));
            int prevSlot = old != null && !old.isEmpty() ? old.get(0) : -1;
            int slot = prevSlot;
            if (slot >= 0 && !batch.equals(allocations.get(slot / bucketCapacity).key)) { release(slot); slot = -1; }
            if (slot < 0) slot = allocate(batch);
            setPart(slot, new Part<>(node, part));
            if (old != null) for (int i = 1; i < old.size(); i++) release(old.get(i));
            if (old == null || old.size() != 1 || prevSlot != slot) putOwner(key, List.of(slot));
            return true;
        }
        // Keep compatible part slots; a changed shape only touches this owner's records.
        boolean slotsChanged = old == null || old.size() != next.size();
        int[] result = new int[next.size()];
        for (int i = 0; i < next.size(); i++) {
            P part = next.get(i); B batch = Objects.requireNonNull(batchOf.apply(part));
            int prevSlot = old != null && i < old.size() ? old.get(i) : -1;
            int slot = prevSlot;
            if (slot >= 0 && !batch.equals(allocations.get(slot / bucketCapacity).key)) { release(slot); slot = -1; }
            if (slot < 0) { slot = allocate(batch); slotsChanged = true; }
            setPart(slot,new Part<>(node,part)); result[i] = slot;
        }
        if (old != null) for (int i = next.size(); i < old.size(); i++) release(old.get(i));
        if (slotsChanged) {
            var list = new ArrayList<Integer>(result.length);
            for (int slot : result) list.add(slot);
            putOwner(key, List.copyOf(list));
        }
        return true;
    }

    void remove(K key) {
        int node = nodeIds.removeInt(key);
        if (node < 0) return;
        List<Integer> old = getOwner(key);
        if (old != null) for (int slot : old) release(slot);
        removeOwner(key); setNode(node,null); freeNodes.add(node);
    }

    private int allocate(B key) {
        IntAVLTreeSet choices = available.computeIfAbsent(key, unused -> new IntAVLTreeSet());
        int bucket;
        if (choices.isEmpty()) {
            bucket = freeBuckets.isEmpty() ? allocations.size() : takeFirst(freeBuckets);
            Allocation<B> allocation;
            if (bucket == allocations.size()) { allocation = new Allocation<>(); allocations.add(allocation); }
            else allocation = allocations.get(bucket);
            allocation.key = key; choices.add(bucket);
        } else bucket = choices.firstInt();
        Allocation<B> allocation = allocations.get(bucket);
        int local = allocation.used.nextClearBit(allocation.nextFreeHint);
        allocation.used.set(local); allocation.nextFreeHint = local + 1;
        allocation.count++; liveParts++;
        if (allocation.count == bucketCapacity) choices.remove(bucket);
        setBucket(bucket,new Bucket<>(key,allocation.count));
        return Math.addExact(Math.multiplyExact(bucket,bucketCapacity),local);
    }

    private void release(int slot) {
        int bucket = slot / bucketCapacity, local = slot % bucketCapacity;
        Allocation<B> allocation = allocations.get(bucket);
        if (!allocation.used.get(local)) throw new IllegalStateException("Scene slot already free");
        allocation.used.clear(local); if (local < allocation.nextFreeHint) allocation.nextFreeHint = local;
        allocation.count--; liveParts--;
        setPart(slot,null);
        IntAVLTreeSet choices = available.computeIfAbsent(allocation.key, unused -> new IntAVLTreeSet());
        if (allocation.count == 0) {
            choices.remove(bucket); if (choices.isEmpty()) available.remove(allocation.key);
            allocation.key = null; allocation.nextFreeHint = 0;
            freeBuckets.add(bucket); setBucket(bucket,null);
        } else {
            choices.add(bucket); setBucket(bucket,new Bucket<>(allocation.key,allocation.count));
        }
    }

    private static int takeFirst(IntAVLTreeSet set){int id=set.firstInt();set.remove(id);return id;}
    int nodeId(K key) { return nodeIds.getInt(key); }
    int nodeCount() { return nodeIds.size(); }
    int liveParts() { return liveParts; }
    int bucketCapacity() { return bucketCapacity; }
    int partSpan() { return Math.multiplyExact(allocations.size(),bucketCapacity); }
    SceneList<K> nodes() { return nodes; }
    SceneList<Part<P>> parts() { return parts; }
    SceneList<Bucket<B>> buckets() { return buckets; }
    SceneMap<K,List<Integer>> owners() { return owners; }
}
