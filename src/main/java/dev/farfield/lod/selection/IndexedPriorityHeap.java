package dev.farfield.lod.selection;

import it.unimi.dsi.fastutil.ints.IntHeapPriorityQueue;
import it.unimi.dsi.fastutil.objects.Object2IntOpenHashMap;
import java.util.Arrays;
import java.util.Comparator;
import java.util.ConcurrentModificationException;
import java.util.Iterator;
import java.util.NoSuchElementException;
import java.util.Objects;

/** Owner-thread max heap with O(log N) arbitrary removal and allocation-free O(N) reprioritization. */
public final class IndexedPriorityHeap<E> {
    // Stable slot IDs avoid an Entry and a HashMap node for every member. Key range is unchanged.
    private final Object2IntOpenHashMap<E> members=new Object2IntOpenHashMap<>();
    private Object[] keys=new Object[0];
    private int[] heap=new int[0],positions=new int[0];
    private int size,allocatedIds,freeHead=-1;
    private Comparator<? super E> priority;
    private int version;

    public IndexedPriorityHeap(Comparator<? super E> priority){this.priority=Objects.requireNonNull(priority);members.defaultReturnValue(-1);}
    public int size(){return size;}
    public boolean contains(E key){return members.containsKey(key);}
    public void clear(){members.clear();members.trim();keys=new Object[0];heap=new int[0];positions=new int[0];size=allocatedIds=0;freeHead=-1;version++;}
    public E last(){if(size==0)throw new NoSuchElementException();return key(heap[0]);}
    public boolean add(E key){
        Objects.requireNonNull(key);
        if(members.containsKey(key))return false;
        int id;
        if(freeHead>=0){id=freeHead;freeHead=positions[id];}
        else {id=allocatedIds++;ensureCapacity(allocatedIds);}
        keys[id]=key;members.put(key,id);heap[size]=id;positions[id]=size;up(size++);version++;return true;
    }
    public boolean remove(E key){
        int id=members.removeInt(key);if(id<0)return false;
        int index=positions[id],replacement=heap[--size];
        if(index<size){
            heap[index]=replacement;positions[replacement]=index;
            if(index>0&&priority.compare(key(replacement),key(heap[(index-1)>>>1]))>0)up(index);
            else down(index);
        }
        keys[id]=null;positions[id]=freeHead;freeHead=id;
        version++;return true;
    }
    /** Only the comparison changes. Keep entries/positions and rebuild the heap without sorting or copying keys. */
    public void reorder(Comparator<? super E> next){
        priority=Objects.requireNonNull(next);
        reorder();
    }
    /** Call after externally cached priorities change, before querying or mutating this heap. */
    public void reorder(){
        for(int i=(size>>>1)-1;i>=0;i--)down(i);
        version++;
    }
    /** Read-only ordered walk: visit only the candidate frontier, without copying or sorting all members. */
    public Iterator<E> descendingIterator(){
        return new Iterator<>(){
            final int expectedVersion=version;
            final IntHeapPriorityQueue frontier=new IntHeapPriorityQueue(4,(a,b)->priority.compare(key(b),key(a)));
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
            if(priority.compare(key(candidate),key(id))>=0)break;
            heap[index]=candidate;positions[candidate]=index;index=parent;
        }
        heap[index]=id;positions[id]=index;
    }
    private void down(int index){
        int id=heap[index],half=size>>>1;
        while(index<half){
            int child=index*2+1;
            if(child+1<size&&priority.compare(key(heap[child+1]),key(heap[child]))>0)child++;
            int candidate=heap[child];
            if(priority.compare(key(id),key(candidate))>=0)break;
            heap[index]=candidate;positions[candidate]=index;index=child;
        }
        heap[index]=id;positions[id]=index;
    }
    @SuppressWarnings("unchecked") private E key(int id){return (E)keys[id];}
    private void ensureCapacity(int required){
        if(required<=keys.length)return;
        int capacity=Math.max(required,Math.max(16,keys.length*2));
        keys=Arrays.copyOf(keys,capacity);heap=Arrays.copyOf(heap,capacity);positions=Arrays.copyOf(positions,capacity);
    }
}
