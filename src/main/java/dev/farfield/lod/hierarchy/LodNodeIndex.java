package dev.farfield.lod.hierarchy;

import it.unimi.dsi.fastutil.ints.IntAVLTreeSet;
import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import it.unimi.dsi.fastutil.objects.Object2IntOpenHashMap;
import java.util.ArrayList;
import java.util.Objects;
import java.util.Iterator;
import java.util.NoSuchElementException;
import java.util.ConcurrentModificationException;
import java.util.function.BiConsumer;

/** Owner-thread value index. Internal addresses never escape into a frame or asynchronous task. */
public final class LodNodeIndex<T> {
    private static final int PAGE_BITS=8, PAGE_SIZE=1<<PAGE_BITS;
    private static final class Page {
        final LodNodeKey[] keys=new LodNodeKey[PAGE_SIZE];
        final Object[] values=new Object[PAGE_SIZE];
        final int[] parent=new int[PAGE_SIZE],child=new int[PAGE_SIZE],next=new int[PAGE_SIZE],references=new int[PAGE_SIZE];
        int highWater,free=-1,live;
    }
    // Zero is absent; packable coordinates use primitive long keys while maintaining full LodNodeKey in Page.keys.
    private final Long2IntOpenHashMap packedIds;
    private Object2IntOpenHashMap<LodNodeKey> unpackedIds;
    private final int expected;
    private final ArrayList<Page> pages=new ArrayList<>();
    private final IntAVLTreeSet available=new IntAVLTreeSet();
    private final int maxLevel;
    private int revision;
    public LodNodeIndex(int maxLevel){this(maxLevel,0);}
    /** {@code expected} sizes the key table cleanly without over-allocating hundreds of thousands of idle slots. */
    public LodNodeIndex(int maxLevel,int expected){
        if(maxLevel<0||maxLevel>20)throw new IllegalArgumentException("Invalid index level");
        this.expected=Math.min(65536,Math.max(0,expected));
        packedIds=new Long2IntOpenHashMap(Math.max(16,this.expected));
        this.maxLevel=maxLevel;
    }
    private int getId(LodNodeKey key){
        long pk=key.packed();
        if(pk!=LodNodeKey.UNPACKED)return packedIds.get(pk);
        return unpackedIds==null?0:unpackedIds.getInt(key);
    }
    private void putId(LodNodeKey key,int id){
        long pk=key.packed();
        if(pk!=LodNodeKey.UNPACKED){packedIds.put(pk,id);return;}
        if(unpackedIds==null)unpackedIds=new Object2IntOpenHashMap<>(4);
        unpackedIds.put(key,id);
    }
    private void removeId(LodNodeKey key){
        long pk=key.packed();
        if(pk!=LodNodeKey.UNPACKED){packedIds.remove(pk);return;}
        if(unpackedIds!=null)unpackedIds.removeInt(key);
    }
    private int idCount(){
        return packedIds.size()+(unpackedIds==null?0:unpackedIds.size());
    }
    private Page page(int id){return pages.get((id-1)>>>PAGE_BITS);}
    private static int slot(int id){return (id-1)&(PAGE_SIZE-1);}
    @SuppressWarnings("unchecked") private T value(int id){return id==0?null:(T)page(id).values[slot(id)];}
    public T get(LodNodeKey key){return value(getId(key));}
    public boolean containsKey(LodNodeKey key){return get(key)!=null;}
    public T ancestor(LodNodeKey key){
        // A queried absent leaf might not have an indexed path yet.
        for(;;){T value=get(key);if(value!=null)return value;if(key.level()>=maxLevel)return null;key=key.parent();}
    }
    public int ancestors(LodNodeKey key){
        int id=getId(key),count=0;
        if(id==0)return 0;
        for(id=page(id).parent[slot(id)];id!=0;id=page(id).parent[slot(id)])if(value(id)!=null)count++;
        return count;
    }
    public void put(LodNodeKey key,T value){
        Objects.requireNonNull(value);
        if(key.level()>maxLevel)throw new IllegalArgumentException("Unsupported index level");
        int id=ensure(key);Page p=page(id);int s=slot(id);boolean added=p.values[s]==null;p.values[s]=value;
        if(added){revision++;for(int cursor=id;cursor!=0;){Page q=page(cursor);int i=slot(cursor);q.references[i]++;cursor=q.parent[i];}}
    }
    private int ensure(LodNodeKey key){
        int id=getId(key);if(id!=0)return id;
        int parent=key.level()==maxLevel?0:ensure(key.parent());
        id=allocate();Page p=page(id);int s=slot(id);p.keys[s]=key;p.parent[s]=parent;putId(key,id);
        if(parent!=0){
            Page q=page(parent);int j=slot(parent),previous=0,child=q.child[j],octant=octant(key);
            while(child!=0&&octant(page(child).keys[slot(child)])<octant){previous=child;child=page(child).next[slot(child)];}
            p.next[s]=child;
            if(previous==0)q.child[j]=id;else page(previous).next[slot(previous)]=id;
        }
        return id;
    }
    private int allocate(){
        int number;
        if(available.isEmpty()){number=pages.size();pages.add(new Page());available.add(number);}
        else number=available.firstInt();
        Page p=pages.get(number);if(p==null){p=new Page();pages.set(number,p);}
        int s;
        if(p.free>=0){s=p.free;p.free=p.references[s];p.references[s]=0;}
        else s=p.highWater++;
        if(++p.live==PAGE_SIZE)available.remove(number);
        return (number<<PAGE_BITS)+s+1;
    }
    private void release(int id){
        Page p=page(id);int s=slot(id),number=(id-1)>>>PAGE_BITS;
        p.keys[s]=null;p.values[s]=null;p.parent[s]=p.child[s]=p.next[s]=0;
        p.references[s]=p.free;p.free=s;available.add(number);
        if(--p.live==0){
            pages.set(number,null);
            while(!pages.isEmpty()&&pages.getLast()==null){available.remove(pages.size()-1);pages.removeLast();}
        }
    }
    private void replaceChild(int parent,int oldId,int newId){
        if(parent==0)return;
        Page p=page(parent);int s=slot(parent),child=p.child[s];
        if(child==oldId)p.child[s]=newId;
        else{while(page(child).next[slot(child)]!=oldId)child=page(child).next[slot(child)];page(child).next[slot(child)]=newId;}
    }
    /** Tolerate ordinary churn, then move at most twice the removed record count; no tree sweep. */
    private void compact(int removed){
        int total=idCount();
        if((long)pages.size()*PAGE_SIZE-total<=PAGE_SIZE+total/4)return;
        for(int moved=0;moved<removed*2&&!available.isEmpty()&&!pages.isEmpty();moved++){
            total=idCount();
            if((long)pages.size()*PAGE_SIZE-total<=PAGE_SIZE+total/4)break;
            int tail=pages.size()-1;if(available.firstInt()>=tail)break;
            Page source=pages.get(tail);int from=source.highWater-1;while(source.keys[from]==null)from--;
            int oldId=(tail<<PAGE_BITS)+from+1,newId=allocate();Page target=page(newId);int to=slot(newId);
            target.keys[to]=source.keys[from];target.values[to]=source.values[from];
            target.parent[to]=source.parent[from];target.child[to]=source.child[from];
            target.next[to]=source.next[from];target.references[to]=source.references[from];
            replaceChild(target.parent[to],oldId,newId);
            for(int child=target.child[to];child!=0;child=page(child).next[slot(child)])page(child).parent[slot(child)]=newId;
            putId(target.keys[to],newId);release(oldId);
        }
    }
    public T remove(LodNodeKey key){
        int id=getId(key);T old=value(id);if(old==null)return null;
        page(id).values[slot(id)]=null;revision++;int removed=0;
        while(id!=0){
            Page p=page(id);int s=slot(id),parent=p.parent[s];
            if(--p.references[s]==0){
                replaceChild(parent,id,p.next[s]);removeId(p.keys[s]);release(id);removed++;
            }
            id=parent;
        }
        compact(removed);return old;
    }
    /** Callback must not mutate the index. Only the requested subtree is visited. */
    public void under(LodNodeKey key,boolean includeSelf,BiConsumer<LodNodeKey,T> action){
        int id=getId(key);if(id==0)return;
        if(includeSelf)visit(id,action);
        else for(int child=page(id).child[slot(id)];child!=0;child=page(child).next[slot(child)])visit(child,action);
    }
    private void visit(int id,BiConsumer<LodNodeKey,T> action){
        Page p=page(id);int s=slot(id);T value=value(id);if(value!=null)action.accept(p.keys[s],value);
        for(int child=p.child[s];child!=0;child=page(child).next[slot(child)])visit(child,action);
    }
    /** Nearest valued nodes under the query; a value covers its subtree, so descendants are not visited.
     * The callback must not mutate the index. Excluding self still descends through a valued query root. */
    public void frontierUnder(LodNodeKey key,boolean includeSelf,BiConsumer<LodNodeKey,T> action){
        int id=getId(key);if(id==0)return;
        if(includeSelf)visitFrontier(id,action);
        else for(int child=page(id).child[slot(id)];child!=0;child=page(child).next[slot(child)])visitFrontier(child,action);
    }
    private void visitFrontier(int id,BiConsumer<LodNodeKey,T> action){
        Page p=page(id);int s=slot(id);T value=value(id);
        if(value!=null){action.accept(p.keys[s],value);return;}
        for(int child=p.child[s];child!=0;child=page(child).next[slot(child)])visitFrontier(child,action);
    }
    /** Lazy read-only subtree walk, valid until the next membership change or clear. */
    public Iterable<T> valuesUnder(LodNodeKey key,boolean includeSelf){
        int root=getId(key),expected=revision;
        return ()->{if(expected!=revision)throw new ConcurrentModificationException();return new Iterator<>(){
            int current=find(root==0?0:includeSelf?root:page(root).child[slot(root)]);
            private int nextNode(int id){
                int child=page(id).child[slot(id)];if(child!=0)return child;
                while(id!=root){int next=page(id).next[slot(id)];if(next!=0)return next;id=page(id).parent[slot(id)];}
                return 0;
            }
            private int find(int id){while(id!=0&&value(id)==null)id=nextNode(id);return id;}
            public boolean hasNext(){if(expected!=revision)throw new ConcurrentModificationException();return current!=0;}
            public T next(){if(!hasNext())throw new NoSuchElementException();T result=value(current);current=find(nextNode(current));return result;}
        };};
    }
    // Shrink only to the expected size: a presized owner is cleared on world load and must not regrow mid-frame.
    public void clear(){revision++;packedIds.clear();if(expected>0)packedIds.trim(expected);else packedIds.trim();unpackedIds=null;pages.clear();pages.trimToSize();available.clear();}
    int allocatedSlots(){return pages.size()*PAGE_SIZE;}
    int metadataNodes(){return idCount();}
    private static int octant(LodNodeKey key){return (key.x()&1)|((key.z()&1)<<1)|((key.y()&1)<<2);}
}
