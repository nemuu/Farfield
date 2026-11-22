package dev.farfield.lod.selection;

import it.unimi.dsi.fastutil.ints.IntHeapPriorityQueue;
import it.unimi.dsi.fastutil.objects.Object2IntOpenHashMap;
import java.util.Arrays;
import java.util.Comparator;
import java.util.ConcurrentModificationException;
import java.util.Iterator;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.function.ToIntFunction;
import java.util.function.ToDoubleFunction;

/** Owner-thread max heap with O(log N) arbitrary removal and allocation-free O(N) reprioritization. */
public final class IndexedPriorityHeap<E> {
    // Stable slot IDs avoid an Entry and a HashMap node for every member. Key range is unchanged.
    private final Object2IntOpenHashMap<E> members;
    private final int expected;
    private Object[] keys=new Object[0];
    private int[] heap=new int[0],positions=new int[0];
    private int size,allocatedIds,freeHead=-1;
    private Comparator<? super E> priority;
    private int version;
    private ToIntFunction<? super E> rankTier;
    private ToDoubleFunction<? super E> rankCost;
    private int[] tiers=new int[0];
    private double[] costs=new double[0];

    public IndexedPriorityHeap(Comparator<? super E> priority){this(priority,0);}
    /** {@code expected} sizes the member table once; growing it rehashed every member while loading. */
    public IndexedPriorityHeap(Comparator<? super E> priority,int expected){
        this.priority=Objects.requireNonNull(priority);this.expected=Math.max(0,expected);
        members=new Object2IntOpenHashMap<>(Math.max(16,expected));members.defaultReturnValue(-1);
    }
    public int size(){return size;}
    public boolean contains(E key){return members.containsKey(key);}
    public void clear(){members.clear();if(expected>0)members.trim(expected);else members.trim();keys=new Object[0];heap=new int[0];positions=new int[0];tiers=new int[0];costs=new double[0];size=allocatedIds=0;freeHead=-1;version++;}
    /** Member slots in id order; free slots are null. A plain copy, so no key is dereferenced. */
    public Object[] memberSlots(){return Arrays.copyOf(keys,allocatedIds);}
    public E last(){if(size==0)throw new NoSuchElementException();return key(heap[0]);}
    public boolean add(E key){
        Objects.requireNonNull(key);
        if(members.containsKey(key))return false;
        int id;
        if(freeHead>=0){id=freeHead;freeHead=positions[id];}
        else {id=allocatedIds++;ensureCapacity(allocatedIds);}
        keys[id]=key;rank(id);members.put(key,id);heap[size]=id;positions[id]=size;up(size++);version++;return true;
    }
    /** Inserts without ranking or sifting; caller must invoke {@link #reorder()} before reading priority order. */
    public boolean addUnordered(E key){
        Objects.requireNonNull(key);
        if(members.containsKey(key))return false;
        int id;
        if(freeHead>=0){id=freeHead;freeHead=positions[id];}
        else {id=allocatedIds++;ensureCapacity(allocatedIds);}
        keys[id]=key;members.put(key,id);heap[size]=id;positions[id]=size++;version++;return true;
    }
    public boolean remove(E key){
        int id=members.removeInt(key);if(id<0)return false;
        int index=positions[id],replacement=heap[--size];
        if(index<size){
            heap[index]=replacement;positions[replacement]=index;
            if(index>0&&compare(replacement,heap[(index-1)>>>1])>0)up(index);
            else down(index);
        }
        keys[id]=null;positions[id]=freeHead;freeHead=id;
        version++;return true;
    }
    /** Removes in O(1) without sifting; caller must invoke {@link #reorder()} before reading priority order. */
    public boolean removeUnordered(E key){
        int id=members.removeInt(key);if(id<0)return false;
        int index=positions[id],replacement=heap[--size];
        if(index<size){heap[index]=replacement;positions[replacement]=index;}
        keys[id]=null;positions[id]=freeHead;freeHead=id;
        version++;return true;
    }
    /** Only the comparison changes. Keep entries/positions and rebuild the heap without sorting or copying keys. */
    public void reorder(Comparator<? super E> next){
        priority=Objects.requireNonNull(next);
        rankTier=null;rankCost=null;
        reorder();
    }
    /** Stable slot scores make a large spatial reheap one projection per key. */
    public void reorderRanked(Comparator<? super E> next,ToIntFunction<? super E> tier,ToDoubleFunction<? super E> cost){
        priority=Objects.requireNonNull(next);rankTier=Objects.requireNonNull(tier);rankCost=Objects.requireNonNull(cost);
        if(tiers.length<keys.length){tiers=new int[keys.length];costs=new double[keys.length];}
        reorder();
    }
    /** Call after externally cached priorities change, before querying or mutating this heap. */
    public void reorder(){
        // Ranking dereferences every member; ids own their tier and cost slots, so it splits across threads.
        if(rankTier!=null)WindowScan.forEach(allocatedIds,id->{if(keys[id]!=null)rank(id);});
        for(int i=(size>>>1)-1;i>=0;i--)down(i);
        version++;
    }
    /** Read-only ordered walk: visit only the candidate frontier, without copying or sorting all members. */
    public Iterator<E> descendingIterator(){
        return new Iterator<>(){
            final int expectedVersion=version;
            final IntHeapPriorityQueue frontier=new IntHeapPriorityQueue(4,(a,b)->compare(b,a));
            {if(size>0)frontier.enqueue(heap[0]);}
            private void check(){if(version!=expectedVersion)throw new ConcurrentModificationException();}
            public boolean hasNext(){check();return !frontier.isEmpty();}
            public E next(){
                check();int id=frontier.dequeueInt();
                int child=positions[id]*2+1;
                if(child<size)frontier.enqueue(heap[child]);
                if(child+1<size)frontier.enqueue(heap[child+1]);
                return key(id);
            }
        };
    }
    private void up(int index){
        int id=heap[index];
        while(index>0){
            int parent=(index-1)>>>1,candidate=heap[parent];
            if(compare(candidate,id)>=0)break;
            heap[index]=candidate;positions[candidate]=index;index=parent;
        }
        heap[index]=id;positions[id]=index;
    }
    private void down(int index){
        int id=heap[index],half=size>>>1;
        while(index<half){
            int child=index*2+1;
            if(child+1<size&&compare(heap[child+1],heap[child])>0)child++;
            int candidate=heap[child];
            if(compare(id,candidate)>=0)break;
            heap[index]=candidate;positions[candidate]=index;index=child;
        }
        heap[index]=id;positions[id]=index;
    }
    @SuppressWarnings("unchecked") private E key(int id){return (E)keys[id];}
    private void rank(int id){if(rankTier!=null){tiers[id]=rankTier.applyAsInt(key(id));costs[id]=rankCost.applyAsDouble(key(id));}}
    private int compare(int a,int b){
        if(rankTier!=null){int order=Integer.compare(tiers[a],tiers[b]);if(order!=0)return order;
            order=Double.compare(costs[a],costs[b]);if(order!=0)return order;}
        return priority.compare(key(a),key(b));
    }
    private void ensureCapacity(int required){
        if(required<=keys.length)return;
        int capacity=Math.max(required,Math.max(16,keys.length*2));
        keys=Arrays.copyOf(keys,capacity);heap=Arrays.copyOf(heap,capacity);positions=Arrays.copyOf(positions,capacity);
        if(rankTier!=null||tiers.length>0){tiers=Arrays.copyOf(tiers,capacity);costs=Arrays.copyOf(costs,capacity);}
    }
}
