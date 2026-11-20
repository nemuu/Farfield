package dev.farfield.lod.selection;

import dev.farfield.lod.hierarchy.LodNodeKey;
import it.unimi.dsi.fastutil.longs.Long2ObjectLinkedOpenHashMap;
import java.util.*;
import java.util.function.Predicate;

/** Pending coordinates only: one column with section bits and primitive revisions/times. */
public final class NativeSectionQueue {
    public static final int MAX_COLUMNS=8192;
    private static final long NEVER=Long.MIN_VALUE/2;
    private static final class Column {
        int lane=-1;final int x,z;final BitSet pending=new BitSet(),dirty=new BitSet();
        final long[] revisions,first,last,captured;
        Column(int x,int z,int height){this.x=x;this.z=z;revisions=new long[height];first=new long[height];last=new long[height];captured=new long[height];Arrays.fill(captured,NEVER);}
    }
    private final Long2ObjectLinkedOpenHashMap<Column> columns=new Long2ObjectLinkedOpenHashMap<>(256,0.75f);
    private final List<LinkedHashSet<Column>> lanes=List.of(new LinkedHashSet<>(),new LinkedHashSet<>(),new LinkedHashSet<>());
    private int min=-4,height=24,size,dirtyCount,turn;
    private long revision,omitted,lostFirst;
    private final long[] selected=new long[3];
    public void dimension(int minSection,int sectionCount){if(sectionCount<1||sectionCount>4096)throw new IllegalArgumentException();clear();min=minSection;height=sectionCount;}
    private static long pack(int x,int z){return (long)x<<32|z&0xffffffffL;}
    private int index(LodNodeKey key){int i=key.y()-min;if(key.level()!=0||i<0||i>=height)throw new IllegalArgumentException("Section outside dimension");return i;}
    public void enqueue(LodNodeKey key,long tick,boolean changed){
        int i=index(key);var c=column(key.x(),key.z(),1);if(c!=null&&enqueue(c,i,tick,changed))rank(c);
    }
    private Column column(int x,int z,int offered){
        long packed=pack(x,z);var c=columns.get(packed);
        if(c==null){if(columns.size()>=MAX_COLUMNS){omitted+=offered;return null;}c=new Column(x,z,height);columns.put(packed,c);}return c;
    }
    /** Column events and periodic refresh do not allocate a coordinate object for every section. */
    public void enqueueColumn(int x,int z,long tick,boolean changed){
        var c=column(x,z,height);if(c==null)return;boolean any=false;
        for(int i=0;i<height;i++)any|=enqueue(c,i,tick,changed);if(any)rank(c);
    }
    public void refreshColumn(int x,int z,long tick,long age){
        if(age<1)throw new IllegalArgumentException("Invalid refresh age");var c=column(x,z,height);if(c==null)return;boolean any=false;
        for(int i=0;i<height;i++)if(tick-c.captured[i]>=age)any|=enqueue(c,i,tick,false);if(any)rank(c);
    }
    private boolean enqueue(Column c,int i,long tick,boolean changed){
        if(!changed&&c.pending.get(i))return false;
        if(!c.pending.get(i)){c.first[i]=tick;c.pending.set(i);size++;}
        if(changed&&!c.dirty.get(i)){c.dirty.set(i);dirtyCount++;}
        c.last[i]=tick;c.revisions[i]=++revision;return true;
    }
    public long revision(LodNodeKey key){var c=columns.get(pack(key.x(),key.z()));int i=index(key);return c!=null&&c.pending.get(i)?c.revisions[i]:0;}
    public long capturedAt(LodNodeKey key){var c=columns.get(pack(key.x(),key.z()));return c==null?NEVER:c.captured[index(key)];}
    public boolean wasCaptured(LodNodeKey key){return capturedAt(key)!=NEVER;}
    public int size(){return size;}
    public int dirtyCount(){return dirtyCount;}
    public int historySize(){return columns.size()*height;}
    public long omitted(){return omitted;}
    public long lostFirst(){return lostFirst;}
    /** Keys returned by select so far, per lane: first observations, edits, periodic refreshes. */
    public long selected(int lane){return selected[lane];}
    public void setView(double x,double y,double z){} // Native arrival order already starts near the player.
    public int removeColumn(int x,int z){var c=columns.remove(pack(x,z));if(c==null)return 0;if(c.lane>=0)lanes.get(c.lane).remove(c);
        for(int i=c.pending.nextSetBit(0);i>=0;i=c.pending.nextSetBit(i+1))if(c.captured[i]==NEVER)lostFirst++;
        int count=c.pending.cardinality();size-=count;dirtyCount-=c.dirty.cardinality();return count;}
    public void clear(){columns.clear();lanes.forEach(Set::clear);size=dirtyCount=0;revision=omitted=lostFirst=0;}
    public void clearPending(){for(var c:columns.values()){c.pending.clear();c.dirty.clear();c.lane=-1;}lanes.forEach(Set::clear);size=dirtyCount=0;}
    public void complete(LodNodeKey key,long version,long tick){
        var c=columns.get(pack(key.x(),key.z()));if(c==null)return;int i=index(key);
        if(c.pending.get(i)&&c.revisions[i]==version){c.pending.clear(i);size--;if(c.dirty.get(i)){c.dirty.clear(i);dirtyCount--;}}
        c.captured[i]=tick;rank(c);
    }
    private void rank(Column c){
        int next=-1;
        for(int i=c.pending.nextSetBit(0);i>=0;i=c.pending.nextSetBit(i+1)){
            int candidate=c.captured[i]==NEVER?0:c.dirty.get(i)?1:2;
            if(next<0||candidate<next)next=candidate;if(next==0)break;
        }
        if(next==c.lane)return;if(c.lane>=0)lanes.get(c.lane).remove(c);c.lane=next;if(next>=0)lanes.get(next).add(c);
    }
    public List<LodNodeKey> select(double x,double y,double z,int budget,long tick,Predicate<LodNodeKey> eligible){
        return select(x,y,z,budget,tick,eligible,()->true);
    }
    public List<LodNodeKey> select(double x,double y,double z,int budget,long tick,Predicate<LodNodeKey> eligible,
                                   java.util.function.BooleanSupplier timeRemaining){
        return select(x,y,z,budget,tick,eligible,timeRemaining,null);
    }
    /**
     * laneLeft, when given, holds per lane how many keys may still be returned: [0] first observations, [1] edits,
     * [2] periodic refreshes (captured before, not dirty). Each returned key decrements its lane; an exhausted lane
     * is skipped.
     */
    public List<LodNodeKey> select(double x,double y,double z,int budget,long tick,Predicate<LodNodeKey> eligible,
                                   java.util.function.BooleanSupplier timeRemaining,int[] laneLeft){
        if(laneLeft!=null&&laneLeft.length!=3)throw new IllegalArgumentException("laneLeft needs one entry per lane");
        if(budget<1||size==0)return List.of();
        var result=new ArrayList<LodNodeKey>(Math.min(budget,size));
        // Reserve turns for edits/refreshes, but most turns receive first observations. FIFO rotation prevents
        // repeated near refreshes from displacing far sources. Only 128 column headers are visited per call.
        int preferred=(turn++&7)==7?2:(turn&3)==3?1:0,visited=0;
        int[] order=preferred==0?new int[]{0,1,2}:preferred==1?new int[]{1,0,2}:new int[]{2,0,1};
        for(int lane:order){
            if(laneLeft!=null&&laneLeft[lane]<=0)continue;
            var rotated=new ArrayList<Column>();
            for(var c:lanes.get(lane)){
                if(!timeRemaining.getAsBoolean())break;
                if(++visited>128||result.size()==budget)break;rotated.add(c);
                for(int i=c.pending.nextSetBit(0);i>=0;i=c.pending.nextSetBit(i+1)){
                    if((i&15)==0&&!timeRemaining.getAsBoolean())break;
                    int category=c.captured[i]==NEVER?0:c.dirty.get(i)?1:2;
                    if(category!=lane)continue;
                    if(c.dirty.get(i)&&tick-c.last[i]<2&&tick-c.first[i]<20)continue;
                    var key=new LodNodeKey(0,c.x,min+i,c.z);
                    if(eligible.test(key)){result.add(key);selected[lane]++;if(laneLeft!=null)laneLeft[lane]--;}
                    if(result.size()==budget||laneLeft!=null&&laneLeft[lane]<=0)break;
                }
                if(laneLeft!=null&&laneLeft[lane]<=0)break;
            }
            for(var c:rotated){lanes.get(lane).remove(c);lanes.get(lane).add(c);}
            if(visited>=128||result.size()==budget||!timeRemaining.getAsBoolean())break;
        }
        return result;
    }
    /** Direct lookup for a drop callback, without a global queue walk. */
    public List<LodNodeKey> column(int x,int z){
        var c=columns.get(pack(x,z));if(c==null)return List.of();var result=new ArrayList<LodNodeKey>();
        for(int lane=0;lane<3;lane++)for(int i=c.pending.nextSetBit(0);i>=0;i=c.pending.nextSetBit(i+1))
            if((c.captured[i]==NEVER?0:c.dirty.get(i)?1:2)==lane)result.add(new LodNodeKey(0,x,min+i,z));return result;
    }
}
