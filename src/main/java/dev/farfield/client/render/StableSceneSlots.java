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
    }
    private final int bucketCapacity, nodeLimit;
    private final Function<P,B> batchOf;
    private final Object2IntOpenHashMap<K> nodeIds = new Object2IntOpenHashMap<>();
    private final IntAVLTreeSet freeNodes = new IntAVLTreeSet(), freeBuckets = new IntAVLTreeSet();
    private final Map<B,IntAVLTreeSet> available = new Object2ObjectOpenHashMap<>();
    private final ArrayList<Allocation<B>> allocations = new ArrayList<>();
    private SceneList<K> nodes = SceneList.empty();
    private SceneList<Part<P>> parts = SceneList.empty();
    private SceneList<Bucket<B>> buckets = SceneList.empty();
    private SceneMap<K,List<Integer>> owners = SceneMap.empty();
    private int liveParts;

    StableSceneSlots(int bucketCapacity, int nodeLimit, Function<P,B> batchOf) {
        if (bucketCapacity < 1 || nodeLimit < 1) throw new IllegalArgumentException("Invalid slot limits");
        this.bucketCapacity = bucketCapacity; this.nodeLimit = nodeLimit; this.batchOf = batchOf;
        nodeIds.defaultReturnValue(-1);
    }

    boolean replace(K key, List<P> next) {
        if (next.isEmpty()) { remove(key); return true; }
        int node = nodeIds.getInt(key);
        if (node < 0) {
            if (freeNodes.isEmpty() && nodes.size() >= nodeLimit) return false;
            node = freeNodes.isEmpty() ? nodes.size() : takeFirst(freeNodes);
            nodeIds.put(key,node); nodes = nodes.with(node,key);
        }
        List<Integer> old = owners.get(key);
        // Keep compatible part slots; a changed shape only touches this owner's records.
        var result = new ArrayList<Integer>(next.size());
        for (int i = 0; i < next.size(); i++) {
            P part = next.get(i); B batch = Objects.requireNonNull(batchOf.apply(part));
            int slot = old != null && i < old.size() ? old.get(i) : -1;
            if (slot >= 0 && !batch.equals(allocations.get(slot / bucketCapacity).key)) { release(slot); slot = -1; }
            if (slot < 0) slot = allocate(batch);
            parts = parts.with(slot,new Part<>(node,part)); result.add(slot);
        }
        if (old != null) for (int i = next.size(); i < old.size(); i++) release(old.get(i));
        owners = owners.with(key,List.copyOf(result));
        return true;
    }

    void remove(K key) {
        int node = nodeIds.removeInt(key);
        if (node < 0) return;
        List<Integer> old = owners.get(key);
        if (old != null) for (int slot : old) release(slot);
        owners = owners.without(key); nodes = nodes.with(node,null); freeNodes.add(node);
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
        int local = allocation.used.nextClearBit(0);
        allocation.used.set(local); allocation.count++; liveParts++;
        if (allocation.count == bucketCapacity) choices.remove(bucket);
        buckets = buckets.with(bucket,new Bucket<>(key,allocation.count));
        return Math.addExact(Math.multiplyExact(bucket,bucketCapacity),local);
    }

    private void release(int slot) {
        int bucket = slot / bucketCapacity, local = slot % bucketCapacity;
        Allocation<B> allocation = allocations.get(bucket);
        if (!allocation.used.get(local)) throw new IllegalStateException("Scene slot already free");
        allocation.used.clear(local); allocation.count--; liveParts--;
        parts = parts.with(slot,null);
        IntAVLTreeSet choices = available.computeIfAbsent(allocation.key, unused -> new IntAVLTreeSet());
        if (allocation.count == 0) {
            choices.remove(bucket); if (choices.isEmpty()) available.remove(allocation.key);
            allocation.key = null; freeBuckets.add(bucket); buckets = buckets.with(bucket,null);
        } else {
            choices.add(bucket); buckets = buckets.with(bucket,new Bucket<>(allocation.key,allocation.count));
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
