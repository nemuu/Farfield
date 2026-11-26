package dev.farfield.client.render;

import java.util.BitSet;
import java.util.HashMap;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;

/** Render-owner virtual ranges; physical pages may move without changing any geometry address. */
final class GeometryPageTable {
    static final int PAGE_BYTES = 65536;
    record Page(int physical, int generation) {}
    record Range(int offset,int bytes,long generation) {}
    record Move(int virtualPage,int from,int to,int generation) {}
    private final int pageBytes, physicalLimit;
    private final TreeMap<Integer,Integer> free = new TreeMap<>();
    private final TreeMap<Integer,TreeSet<Integer>> freeBySize=new TreeMap<>();
    private final Map<Integer,Range> live = new HashMap<>();
    private final Map<Integer,Integer> references = new HashMap<>();
    private final BitSet physical = new BitSet();
    private SceneList<Page> pages=SceneList.empty();
    private long generation;
    private int used,retired,allocated,lastAllocationChecks;

    GeometryPageTable(int physicalBytes) {this(physicalBytes,PAGE_BYTES);}
    GeometryPageTable(int physicalBytes,int pageBytes) {
        if(Integer.bitCount(pageBytes)!=1||physicalBytes<pageBytes||physicalBytes%pageBytes!=0)
            throw new IllegalArgumentException("Invalid page capacity");
        this.pageBytes=pageBytes;physicalLimit=physicalBytes/pageBytes;
        // Virtual holes consume no physical memory. Keep room for replacement while old ranges retire.
        addFree(0,Math.multiplyExact(physicalBytes,4));
    }
    Range allocate(int bytes) {
        if(bytes<=0||(bytes&63)!=0)throw new IllegalArgumentException("Unaligned geometry range");
        lastAllocationChecks=0;
        // Skip undersized holes without walking them for every upload. Prefer the
        // smallest fitting interval; physical-page availability is still checked.
        for(var entry:freeBySize.tailMap(bytes,true).entrySet())for(int start:entry.getValue()) {
            lastAllocationChecks++;
            int holeBytes=entry.getKey();
            int first=start/pageBytes,last=(start+bytes-1)/pageBytes;
            // Keep sub-page uploads within a single 64 KiB page when room exists so shaders use direct physical addressing.
            if(pageBytes==PAGE_BYTES&&bytes<=pageBytes&&first!=last){
                int alignedStart=(first+1)*pageBytes,pad=alignedStart-start;
                int alignedPage=first+1;
                int alignedMissing=references.containsKey(alignedPage)?0:1;
                if(holeBytes>=pad+bytes&&allocated+alignedMissing<=physicalLimit){
                    removeFree(start);
                    addFree(start,pad);
                    int tail=holeBytes-pad-bytes;
                    if(tail!=0)addFree(alignedStart+bytes,tail);
                    if(alignedMissing!=0){
                        int slot=physical.nextClearBit(0);physical.set(slot);allocated++;
                        pages=pages.with(alignedPage,new Page(slot,(int)++generation));
                    }
                    references.merge(alignedPage,1,Integer::sum);
                    Range result=new Range(alignedStart,bytes,++generation);live.put(alignedStart,result);used+=bytes;return result;
                }
            }
            int missing=0;
            for(int p=first;p<=last;p++)if(!references.containsKey(p))missing++;
            if(allocated+missing>physicalLimit)continue;
            int remainder=holeBytes-bytes;removeFree(start);if(remainder!=0)addFree(start+bytes,remainder);
            for(int p=first;p<=last;p++){
                if(!references.containsKey(p)){
                    int slot=physical.nextClearBit(0);physical.set(slot);allocated++;
                    pages=pages.with(p,new Page(slot,(int)++generation));
                }
                references.merge(p,1,Integer::sum);
            }
            Range result=new Range(start,bytes,++generation);live.put(start,result);used+=bytes;return result;
        }
        return null;
    }
    void release(Range range) {
        if(!range.equals(live.get(range.offset())))throw new IllegalStateException("Stale geometry allocation");
        live.remove(range.offset());
        used-=range.bytes();int end=range.offset()+range.bytes();
        for(int p=range.offset()/pageBytes;p<=(end-1)/pageBytes;p++){
            int left=references.get(p)-1;
            if(left==0){references.remove(p);physical.clear(pages.get(p).physical());allocated--;pages=pages.with(p,null);}
            else references.put(p,left);
        }
        int start=range.offset(),length=range.bytes();var previous=free.lowerEntry(start);
        if(previous!=null&&previous.getKey()+previous.getValue()==start){start=previous.getKey();length+=previous.getValue();removeFree(previous.getKey());}
        var next=free.ceilingEntry(start);if(next!=null&&start+length==next.getKey()){length+=next.getValue();removeFree(next.getKey());}
        addFree(start,length);
    }
    private void addFree(int start,int length){free.put(start,length);freeBySize.computeIfAbsent(length,ignored->new TreeSet<>()).add(start);}
    private void removeFree(int start){int length=free.remove(start);var starts=freeBySize.get(length);starts.remove(start);if(starts.isEmpty())freeBySize.remove(length);}
    Move beginMove(int minimumSourcePage) {
        int target=physical.nextClearBit(0),source=physical.length()-1;
        if(target>=source||source<minimumSourcePage)return null;
        for(var entry:references.entrySet()){
            int p=entry.getKey();Page page=pages.get(p);
            if(page.physical()==source){physical.set(target);allocated++;retired++;return new Move(p,source,target,page.generation());}
        }
        return null;
    }
    void publishMove(Move move) {
        Page old=pages.get(move.virtualPage());
        if(old==null||old.physical()!=move.from()||old.generation()!=move.generation())throw new IllegalStateException("Stale page move");
        pages=pages.with(move.virtualPage(),new Page(move.to(),(int)++generation));
    }
    void cancelMove(Move move) {
        Page page=pages.get(move.virtualPage());
        if(page==null||page.physical()!=move.from()||page.generation()!=move.generation())
            throw new IllegalStateException("Cannot cancel a published page move");
        physical.clear(move.to());allocated--;retired--;
    }
    void finishMove(Move move){if(!physical.get(move.from()))throw new IllegalStateException("Move already retired");physical.clear(move.from());allocated--;retired--;}
    SceneList<Page> pages(){return pages;}
    int usedBytes(){return used;}
    int allocatedPages(){return allocated;}
    int lastAllocationChecks(){return lastAllocationChecks;}
    int physicalHighWater(){return physical.length();}
    int pageBytes(){return pageBytes;}
    int retiredPages(){return retired;}
}
