package dev.farfield.lod.selection;

import dev.farfield.lod.hierarchy.LodNodeKey;
import dev.farfield.lod.hierarchy.LodNodeIndex;
import dev.farfield.lod.hierarchy.PackedKeyMap;
import it.unimi.dsi.fastutil.ints.IntHeapPriorityQueue;
import it.unimi.dsi.fastutil.longs.Long2DoubleOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import it.unimi.dsi.fastutil.objects.Object2DoubleOpenHashMap;
import it.unimi.dsi.fastutil.objects.Object2IntOpenHashMap;
import java.util.*;

/** Atomic CPU residency admission. Coverage and ordering do not depend on a partly loaded cut. */
public final class ResidentBudget {
    private static final class Group {
        final LodNodeKey key;
        Entry firstMember;
        double rank;
        Group(LodNodeKey key,double rank){this.key=key;this.rank=rank;}
        void addMember(Entry e){e.nextInGroup=firstMember;firstMember=e;}
        boolean removeMember(Entry e){
            Entry prev=null;
            for(Entry cur=firstMember;cur!=null;prev=cur,cur=cur.nextInGroup){
                if(cur==e){
                    if(prev==null)firstMember=cur.nextInGroup;
                    else prev.nextInGroup=cur.nextInGroup;
                    cur.nextInGroup=null;
                    return firstMember==null;
                }
            }
            return firstMember==null;
        }
    }
    private static final class Entry {
        final LodNodeKey key;
        final Group group;
        long bytes,retainedBytes;
        boolean empty,gpuBacked;
        int ancestors;
        int orderPos=-1;
        int coveredPos=-1;
        Entry nextInGroup;
        Entry(LodNodeKey key,Group group){this.key=key;this.group=group;}
    }
    private static final class EntryHeap {
        private final boolean covered;
        private Entry[] heap=new Entry[0];
        private int size;
        private int version;
        EntryHeap(boolean covered){this.covered=covered;}
        private int pos(Entry e){return covered?e.coveredPos:e.orderPos;}
        private void setPos(Entry e,int p){if(covered)e.coveredPos=p;else e.orderPos=p;}
        void add(Entry e){
            if(pos(e)>=0)return;
            ensureCapacity(size+1);
            heap[size]=e;setPos(e,size);
            up(size++);version++;
        }
        void addUnordered(Entry e){
            if(pos(e)>=0)return;
            ensureCapacity(size+1);
            heap[size]=e;setPos(e,size);
            size++;version++;
        }
        void remove(Entry e){
            int index=pos(e);if(index<0)return;
            setPos(e,-1);
            Entry replacement=heap[--size];
            heap[size]=null;
            if(index<size){
                heap[index]=replacement;setPos(replacement,index);
                if(index>0&&ResidentBudget.compare(replacement,heap[(index-1)>>>1])>0)up(index);
                else down(index);
            }
            version++;
        }
        void removeUnordered(Entry e){
            int index=pos(e);if(index<0)return;
            setPos(e,-1);
            Entry replacement=heap[--size];
            heap[size]=null;
            if(index<size){heap[index]=replacement;setPos(replacement,index);}
            version++;
        }
        void reorder(){
            for(int i=(size>>>1)-1;i>=0;i--)down(i);
            version++;
        }
        void clear(){
            for(int i=0;i<size;i++){
                if(heap[i]!=null){setPos(heap[i],-1);heap[i]=null;}
            }
            heap=new Entry[0];size=0;version++;
        }
        Iterator<Entry> descendingIterator(){
            return new Iterator<>(){
                final int expectedVersion=version;
                final IntHeapPriorityQueue frontier=new IntHeapPriorityQueue(4,(a,b)->ResidentBudget.compare(heap[b],heap[a]));
                {if(size>0)frontier.enqueue(0);}
                private void check(){if(version!=expectedVersion)throw new ConcurrentModificationException();}
                @Override public boolean hasNext(){check();return !frontier.isEmpty();}
                @Override public Entry next(){
                    check();int idx=frontier.dequeueInt();
                    int child=idx*2+1;
                    if(child<size)frontier.enqueue(child);
                    if(child+1<size)frontier.enqueue(child+1);
                    return heap[idx];
                }
            };
        }
        private void up(int index){
            Entry e=heap[index];
            while(index>0){
                int parent=(index-1)>>>1;
                Entry candidate=heap[parent];
                if(ResidentBudget.compare(candidate,e)>=0)break;
                heap[index]=candidate;setPos(candidate,index);
                index=parent;
            }
            heap[index]=e;setPos(e,index);
        }
        private void down(int index){
            Entry e=heap[index];
            int half=size>>>1;
            while(index<half){
                int child=index*2+1;
                if(child+1<size&&ResidentBudget.compare(heap[child+1],heap[child])>0)child++;
                Entry candidate=heap[child];
                if(ResidentBudget.compare(e,candidate)>=0)break;
                heap[index]=candidate;setPos(candidate,index);
                index=child;
            }
            heap[index]=e;setPos(e,index);
        }
        private void ensureCapacity(int required){
            if(required<=heap.length)return;
            int capacity=Math.max(required,Math.max(16,heap.length*2));
            heap=Arrays.copyOf(heap,capacity);
        }
    }

    private final LodNodeIndex<Entry> entries;
    private final Map<LodNodeKey,Group> groups;
    private final EntryHeap order=new EntryHeap(false);
    // Most sparse-world entries are unique coverage and cannot be retired. Keep
    // the legal subset indexed rather than scanning those entries on every admission.
    private final EntryHeap coveredOrder=new EntryHeap(true);
    private final Long2IntOpenHashMap packedErrors;
    private Object2IntOpenHashMap<LodNodeKey> unpackedErrors;
    private final Long2DoubleOpenHashMap packedIncoming;
    private Object2DoubleOpenHashMap<LodNodeKey> unpackedIncoming;
    private final int maxLevel;
    private long bytes,externalBytes;
    private int lastPlanExamined;
    private int empty,nonEmpty;
    private double x=8,y=8,z=8;
    private ScreenSpaceView screen;
    private Set<LodNodeKey> recent=Set.of();
    private boolean orderDirty;

    public ResidentBudget(int maxLevel){this(maxLevel,0);}
    /** {@code expectedNodes} sizes the index, groups, and auxiliary maps cleanly. */
    public ResidentBudget(int maxLevel,int expectedNodes){
        this.maxLevel=maxLevel;entries=new LodNodeIndex<>(maxLevel,expectedNodes);
        int groupCap=Math.min(16384,Math.max(16,expectedNodes>>>2));
        groups=new PackedKeyMap<>(groupCap);
        int auxCap=Math.min(4096,Math.max(16,expectedNodes>>>4));
        packedIncoming=new Long2DoubleOpenHashMap(auxCap);
        packedIncoming.defaultReturnValue(Double.NaN);
        packedErrors=new Long2IntOpenHashMap(auxCap);
    }

    private int getError(LodNodeKey key){
        long pk=key.packed();
        if(pk!=LodNodeKey.UNPACKED)return packedErrors.get(pk);
        return unpackedErrors==null?0:unpackedErrors.getInt(key);
    }
    private void setError(LodNodeKey key,int code){
        long pk=key.packed();
        if(pk!=LodNodeKey.UNPACKED){
            if(code==0)packedErrors.remove(pk);else packedErrors.put(pk,code);
            return;
        }
        if(code==0){if(unpackedErrors!=null)unpackedErrors.removeInt(key);}
        else{if(unpackedErrors==null)unpackedErrors=new Object2IntOpenHashMap<>(4);unpackedErrors.put(key,code);}
    }
    private double getIncoming(LodNodeKey key){
        long pk=key.packed();
        if(pk!=LodNodeKey.UNPACKED)return packedIncoming.get(pk);
        return unpackedIncoming==null?Double.NaN:unpackedIncoming.getDouble(key);
    }
    private void putIncoming(LodNodeKey key,double value){
        long pk=key.packed();
        if(pk!=LodNodeKey.UNPACKED){packedIncoming.put(pk,value);return;}
        if(unpackedIncoming==null){unpackedIncoming=new Object2DoubleOpenHashMap<>(4);unpackedIncoming.defaultReturnValue(Double.NaN);}
        unpackedIncoming.put(key,value);
    }
    private void removeIncoming(LodNodeKey key){
        long pk=key.packed();
        if(pk!=LodNodeKey.UNPACKED){packedIncoming.remove(pk);return;}
        if(unpackedIncoming!=null)unpackedIncoming.removeDouble(key);
    }
    private void clearIncoming(){
        packedIncoming.clear();
        if(unpackedIncoming!=null)unpackedIncoming=null;
    }

    public void view(double x,double y,double z){
        x=center(x);y=center(y);z=center(z);
        if(x==this.x&&y==this.y&&z==this.z)return;
        this.x=x;this.y=y;this.z=z;if(screen==null)invalidateOrder();
    }
    public void put(LodNodeKey key,long bytes,boolean empty){put(key,bytes,empty,0);}
    public void put(LodNodeKey key,long bytes,boolean empty,int errorCode){
        put(key,bytes,empty,errorCode,0);
    }
    /** retainedBytes is CPU metadata that can survive a cache eviction while its GPU mesh remains. */
    public void put(LodNodeKey key,long bytes,boolean empty,int errorCode,long retainedBytes){
        putInternal(key,bytes,empty,errorCode,retainedBytes,false,false);
    }
    public void put(LodNodeKey key,long bytes,boolean empty,int errorCode,long retainedBytes,boolean gpuBacked){
        putInternal(key,bytes,empty,errorCode,retainedBytes,true,gpuBacked);
    }
    private void putInternal(LodNodeKey key,long bytes,boolean empty,int errorCode,long retainedBytes,boolean setGpuBacked,boolean gpuBacked){
        if(bytes<0||retainedBytes<0||retainedBytes>bytes)throw new IllegalArgumentException("Invalid resident cost");
        error(key,errorCode);
        var entry=entries.get(key);
        if(entry!=null){
            subtract(entry);
            if(setGpuBacked&&entry.gpuBacked!=gpuBacked){
                entry.gpuBacked=gpuBacked;
                if(entry.ancestors==0){
                    if(gpuBacked)addCovered(entry);else removeCovered(entry);
                }
            }
        }else{
            var groupKey=groupKey(key);var group=groups.get(groupKey);
            if(group==null){group=new Group(groupKey,orderDirty?0.0:rank(groupKey));groups.put(groupKey,group);}
            entry=new Entry(key,group);entry.gpuBacked=setGpuBacked&&gpuBacked;
            entries.put(key,entry);group.addMember(entry);
            if(orderDirty)order.addUnordered(entry);else order.add(entry);
            entry.ancestors=entries.ancestors(key);
            if(entry.ancestors>0||entry.gpuBacked)addCovered(entry);
            entries.under(key,false,(ignored,child)->{if(child.ancestors++==0&&!child.gpuBacked)addCovered(child);});
        }
        entry.bytes=bytes;entry.empty=empty;entry.retainedBytes=retainedBytes;
        this.bytes+=bytes;if(empty)this.empty++;else nonEmpty++;
    }
    public void remove(LodNodeKey key){
        error(key,0);setError(key,0);
        var entry=entries.remove(key);if(entry==null)return;
        subtract(entry);
        if(orderDirty)order.removeUnordered(entry);else order.remove(entry);
        removeCovered(entry);
        if(entry.group.removeMember(entry))groups.remove(entry.group.key);
        entries.under(key,false,(ignored,child)->{if(--child.ancestors==0&&!child.gpuBacked)removeCovered(child);});
    }
    private void addCovered(Entry entry){if(orderDirty)coveredOrder.addUnordered(entry);else coveredOrder.add(entry);}
    private void removeCovered(Entry entry){if(orderDirty)coveredOrder.removeUnordered(entry);else coveredOrder.remove(entry);}
    private void subtract(Entry entry){bytes-=entry.bytes;if(entry.empty)empty--;else nonEmpty--;}
    public void clear(){
        entries.clear();groups.clear();order.clear();coveredOrder.clear();clearIncoming();
        packedErrors.clear();unpackedErrors=null;lastPlanExamined=0;
        screen=null;recent=Set.of();orderDirty=false;bytes=externalBytes=0;empty=nonEmpty=0;
    }
    /** Owner-accounted GPU-only demand state, which is outside the evictable CPU source cache. */
    public void externalBytes(long bytes){if(bytes<0)throw new IllegalArgumentException("Negative external state");externalBytes=bytes;}
    /** A matching GPU copy protects draw coverage independently of CPU ancestor presence. */
    public void gpuBacked(LodNodeKey key,boolean present){
        var entry=entries.get(key);if(entry==null||entry.gpuBacked==present)return;
        entry.gpuBacked=present;
        if(entry.ancestors==0){if(present)addCovered(entry);else removeCovered(entry);}
    }
    private void error(LodNodeKey key,int code){
        if(getError(key)==code)return;
        if(orderDirty){
            setError(key,code);
            removeIncoming(key);
            return;
        }
        var group=groups.get(key);
        // Remove under the old comparator before changing a group's cached rank.
        if(group!=null)removeOrder(group);
        setError(key,code);removeIncoming(key);
        if(group!=null){group.rank=rank(key);addOrder(group);}
    }
    public void screen(ScreenSpaceView next){if(next!=screen){screen=next;invalidateOrder();}}
    public void recent(Set<LodNodeKey> next){
        if(next==recent)return;
        if(orderDirty){recent=next;clearIncoming();return;}
        var affected=new ArrayList<Group>();
        // Consecutive GPU-use snapshots carry their membership delta. Skipped
        // snapshots or arbitrary sets keep the immediate reconciliation path.
        if(!RecentDraws.changes(recent,next,key->{
                var group=groups.get(key);if(group!=null){removeOrder(group);affected.add(group);}
            }))for(var group:groups.values())if(recent.contains(group.key)!=next.contains(group.key)){
            removeOrder(group);affected.add(group);
        }
        recent=next;clearIncoming();
        for(var group:affected){group.rank=rank(group.key);addOrder(group);}
    }
    private void removeOrder(Group group){
        for(Entry entry=group.firstMember;entry!=null;entry=entry.nextInGroup){order.remove(entry);coveredOrder.remove(entry);}
    }
    private void addOrder(Group group){
        for(Entry entry=group.firstMember;entry!=null;entry=entry.nextInGroup){order.add(entry);if(entry.ancestors>0||entry.gpuBacked)coveredOrder.add(entry);}
    }
    private void reorder(){
        clearIncoming();
        for(var group:groups.values())group.rank=rank(group.key);
        order.reorder();coveredOrder.reorder();
        orderDirty=false;
    }
    private void invalidateOrder(){orderDirty=true;clearIncoming();}
    private LodNodeKey groupKey(LodNodeKey key){return key.level()<maxLevel?key.parent():key;}
    public double priority(LodNodeKey key){
        var entry=entries.get(key);return entry==null?groupRank(groupKey(key)):orderDirty?rank(entry.group.key):entry.group.rank;
    }
    private double groupRank(LodNodeKey key){
        var group=groups.get(key);if(group!=null)return orderDirty?rank(key):group.rank;
        double cached=getIncoming(key);if(!Double.isNaN(cached))return cached;
        double value=rank(key);putIncoming(key,value);return value;
    }
    private double rank(LodNodeKey key){
        return screen==null?score(key,x,y,z):RecentDraws.priority(screen,key,getError(key),recent);
    }
    public double workPriority(LodNodeKey key,long groupBytes){
        var group=groupKey(key);
        return screen==null?groupRank(group):RecentDraws.retain(screen.workPriority(group,getError(group),groupBytes),recent.contains(group));
    }

    /** Null rejects the entire replacement, leaving the current resident and all other nodes intact. */
    public List<LodNodeKey> admit(LodNodeKey key,long bytes,boolean empty,long byteLimit,int solidLimit,int emptyLimit){
        return admit(key,bytes,empty,byteLimit,solidLimit,emptyLimit,0);
    }
    /** Rehydrating a GPU-only key atomically replaces, rather than duplicates, its external state. */
    public List<LodNodeKey> admit(LodNodeKey key,long bytes,boolean empty,long byteLimit,int solidLimit,int emptyLimit,long externalCredit){
        if(bytes<0||externalCredit<0||externalCredit>externalBytes)throw new IllegalArgumentException("Invalid admission cost");
        var old=entries.get(key);
        if(old==null||this.bytes+externalBytes-externalCredit+bytes-old.bytes>byteLimit)byteLimit=ResidencyAdmission.fillLimit(byteLimit);
        return plan(key,old,true,bytes,empty,byteLimit,solidLimit,emptyLimit,false,false,externalCredit);
    }
    /** Explicit budget reduction must fit the new cap; discard detail before coarse coverage. */
    public List<LodNodeKey> trim(long byteLimit,int solidLimit,int emptyLimit){return plan(null,null,false,0L,false,byteLimit,solidLimit,emptyLimit,true,false,0L);}
    public List<LodNodeKey> trimPreservingCoverage(long byteLimit,int solidLimit,int emptyLimit){return plan(null,null,false,0L,false,byteLimit,solidLimit,emptyLimit,true,true,0L);}
    private List<LodNodeKey> plan(LodNodeKey requested,Entry old,boolean hasIncoming,long incomingBytes,boolean incomingEmpty,long byteLimit,int solidLimit,int emptyLimit,boolean force,boolean preserve,long externalCredit){
        lastPlanExamined=0;
        long total=bytes+externalBytes-externalCredit;int solids=nonEmpty,empties=empty;
        if(hasIncoming){
            if(old!=null){total-=old.bytes;if(old.empty)empties--;else solids--;}
            total+=incomingBytes;if(incomingEmpty)empties++;else solids++;
        }
        if(total<=byteLimit&&solids<=solidLimit&&empties<=emptyLimit)return List.of();
        // Orientation changes affect eviction order, not free capacity. Rebuild
        // only when an actual admission/trim needs victims, using the latest
        // complete view. Heap scores stay untouched until this atomic rebuild.
        if(orderDirty)reorder();
        var victims=new ArrayList<LodNodeKey>();var removed=new HashSet<Entry>();var examined=new HashSet<LodNodeKey>();
        var requestedGroup=requested==null?null:groupKey(requested);
        double requestedRank=requested==null?0:groupRank(requestedGroup);
        boolean coverage=requested!=null;
        if(coverage)for(var a=requested;a.level()<maxLevel;){a=a.parent();if(entries.containsKey(a)){coverage=false;break;}}
        for(var iterator=candidates(requested,force,preserve);iterator.hasNext();){
            var entry=iterator.next();lastPlanExamined++;var key=entry.key;
            if(!force&&!coverage&&compare(entry,requested,requestedGroup,requestedRank)<=0)break;
            if(key.equals(requested)||removed.contains(entry))continue;
            if(!ResidencyAdmission.relieves(entry.empty,solids>solidLimit,empties>emptyLimit,total>byteLimit))continue;
            if(!force&&!requested.contains(key)&&entry.ancestors==0&&!entry.gpuBacked)continue;
            if(preserve&&entry.ancestors==0&&!entry.gpuBacked)continue;
            Iterable<Entry> branch;
            var parent=key.level()<maxLevel?entry.group.key:null;
            if(parent!=null&&entries.containsKey(parent)){
                if(!examined.add(parent))continue;
                // Retire the complete finer representation while retaining its parent.
                if(!force&&parent.contains(requested)&&!parent.equals(requested))continue;
                branch=entries.valuesUnder(parent,false);
            }else{
                branch=entries.valuesUnder(key,true);
            }
            boolean protectsIncoming=false;
            if(!force)for(var victim:branch)if(victim.key.equals(requested)||!coverage&&compare(victim,requested,requestedGroup,requestedRank)<=0){protectsIncoming=true;break;}
            if(protectsIncoming)continue;
            for(var victim:branch)if(removed.add(victim)){
                victims.add(victim.key);total-=victim.bytes-victim.retainedBytes;if(victim.empty)empties--;else solids--;
            }
            if(total<=byteLimit&&solids<=solidLimit&&empties<=emptyLimit)return List.copyOf(victims);
        }
        return null;
    }
    public int lastPlanExamined(){return lastPlanExamined;}
    private Iterator<Entry> candidates(LodNodeKey requested,boolean force,boolean preserve){
        if(force)return (preserve?coveredOrder:order).descendingIterator();
        // An incoming coarse ancestor can replace its own formerly unique children.
        // Merge only that exceptional subtree with the already covered global set.
        var extra=new TreeSet<Entry>(ResidentBudget::compare);
        entries.under(requested,false,(ignored,entry)->{if(entry.ancestors==0&&!entry.gpuBacked)extra.add(entry);});
        var a=coveredOrder.descendingIterator();if(extra.isEmpty())return a;
        var b=extra.descendingIterator();
        return new Iterator<>(){
            Entry left=a.hasNext()?a.next():null,right=b.hasNext()?b.next():null;
            public boolean hasNext(){return left!=null||right!=null;}
            public Entry next(){
                if(!hasNext())throw new NoSuchElementException();
                if(right==null||left!=null&&compare(left,right)>=0){var value=left;left=a.hasNext()?a.next():null;return value;}
                var value=right;right=b.hasNext()?b.next():null;return value;
            }
        };
    }
    private static int compare(Entry a,Entry b){return compare(a,b.key,b.group.key,b.group.rank);}
    private static int compare(Entry a,LodNodeKey b,LodNodeKey gb,double rank){
        var key=a.key;var ga=a.group.key;int c=Double.compare(a.group.rank,rank);
        if(c==0)c=Integer.compare(gb.level(),ga.level());
        if(c==0)c=Integer.compare(ga.x(),gb.x());
        if(c==0)c=Integer.compare(ga.y(),gb.y());
        if(c==0)c=Integer.compare(ga.z(),gb.z());
        if(c==0)c=Integer.compare(b.level(),key.level());
        if(c==0)c=Integer.compare(key.x(),b.x());
        if(c==0)c=Integer.compare(key.y(),b.y());
        return c==0?Integer.compare(key.z(),b.z()):c;
    }
    public static double priority(LodNodeKey key,double x,double y,double z){return score(key,center(x),center(y),center(z));}
    private static double center(double coordinate){return Math.floor(coordinate/16)*16+8;}
    private static double score(LodNodeKey key,double x,double y,double z){double span=key.spanBlocks();return key.distanceSquaredTo(x,y,z)/(span*span);}
}
