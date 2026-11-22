package dev.farfield.lod.selection;

import dev.farfield.lod.hierarchy.LodNodeKey;
import it.unimi.dsi.fastutil.ints.IntArrayList;
import it.unimi.dsi.fastutil.longs.Long2LongLinkedOpenHashMap;
import it.unimi.dsi.fastutil.objects.Object2IntOpenHashMap;
import java.util.*;
import java.util.function.Predicate;

/** Payload-free cost hints stored in primitive long tables. The owner invalidates these with source changes and session epochs. */
public final class ResidentCostHints {
    public record Cost(long bytes,boolean empty) {}
    private static final long TAG_MASK = 31L << 59;
    private static final long OVERFLOW_TAG = 30L << 59;

    private final int capacity;
    private final Long2LongLinkedOpenHashMap costs;
    private final Object2IntOpenHashMap<LodNodeKey> overflowIds = new Object2IntOpenHashMap<>();
    private final List<LodNodeKey> overflowSlots = new ArrayList<>();
    private final IntArrayList overflowFree = new IntArrayList();
    private final NodeWindowBounds bounds=new NodeWindowBounds();

    /** Sized for its bound once: growing a linked table rehashes every entry on the render thread (tens of ms while loading). */
    public ResidentCostHints(int capacity){
        if(capacity<1)throw new IllegalArgumentException();this.capacity=capacity;
        this.costs=new Long2LongLinkedOpenHashMap(Math.min(capacity,1<<20)+1);
        this.costs.defaultReturnValue(-1L);
        this.overflowIds.defaultReturnValue(-1);
    }

    private static boolean isOverflow(long token){return (token&TAG_MASK)==OVERFLOW_TAG;}
    public static long bytesOf(long encoded){return encoded>>>1;}
    public static boolean emptyOf(long encoded){return (encoded&1L)!=0L;}

    private long tokenForLookup(LodNodeKey key){
        long packed=key.packed();
        if(packed!=LodNodeKey.UNPACKED)return packed;
        int id=overflowIds.getInt(key);
        return id<0?LodNodeKey.UNPACKED:OVERFLOW_TAG|Integer.toUnsignedLong(id);
    }

    private long tokenForPut(LodNodeKey key){
        long packed=key.packed();
        if(packed!=LodNodeKey.UNPACKED)return packed;
        int id=overflowIds.getInt(key);
        if(id<0){
            if(!overflowFree.isEmpty()){
                id=overflowFree.removeInt(overflowFree.size()-1);
                overflowSlots.set(id,key);
            }else{
                id=overflowSlots.size();
                overflowSlots.add(key);
            }
            overflowIds.put(key,id);
        }
        return OVERFLOW_TAG|Integer.toUnsignedLong(id);
    }

    private void releaseToken(long token){
        if(!isOverflow(token))return;
        int id=(int)token;
        LodNodeKey key=overflowSlots.set(id,null);
        if(key!=null)overflowIds.removeInt(key);
        if(overflowIds.isEmpty()){
            overflowSlots.clear();
            overflowFree.clear();
        }else{
            overflowFree.add(id);
        }
    }

    private LodNodeKey keyOfToken(long token){
        return isOverflow(token)?overflowSlots.get((int)token):LodNodeKey.unpack(token);
    }

    public void put(LodNodeKey key,long bytes,boolean empty){
        if(bytes<0||bytes>(Long.MAX_VALUE>>>1))throw new IllegalArgumentException();
        long token=tokenForPut(key);
        long encoded=(bytes<<1)|(empty?1L:0L);
        costs.putAndMoveToLast(token,encoded);
        bounds.add(key);
        while(costs.size()>capacity){
            long oldest=costs.firstLongKey();
            costs.removeFirstLong();
            releaseToken(oldest);
        }
    }

    /** Returns the encoded hint {@code >= 0}, or {@code -1L} when absent; avoids allocating {@link Cost}. */
    public long getEncoded(LodNodeKey key){
        long token=tokenForLookup(key);
        return token==LodNodeKey.UNPACKED?-1L:costs.get(token);
    }

    public long getEncodedPacked(long packed){
        return costs.get(packed);
    }

    public Cost get(LodNodeKey key){
        long encoded=getEncoded(key);
        return encoded<0L?null:new Cost(bytesOf(encoded),emptyOf(encoded));
    }

    public void invalidate(LodNodeKey key){
        long token=tokenForLookup(key);
        if(token==LodNodeKey.UNPACKED)return;
        if(costs.remove(token)!=-1L)releaseToken(token);
    }

    public void retain(Predicate<LodNodeKey> wanted){
        for(var it=costs.keySet().iterator();it.hasNext();){
            long token=it.nextLong();
            if(!wanted.test(keyOfToken(token))){
                it.remove();
                releaseToken(token);
            }
        }
    }

    public void retain(StreamingWindow window){
        if(bounds.allIncluded(window))return;
        bounds.clear();
        for(var it=costs.keySet().iterator();it.hasNext();){
            long token=it.nextLong();
            if(isOverflow(token)){
                LodNodeKey key=overflowSlots.get((int)token);
                if(!window.includes(key)){
                    it.remove();
                    releaseToken(token);
                }else{
                    bounds.add(key);
                }
            }else{
                int level=LodNodeKey.unpackLevel(token);
                int x=LodNodeKey.unpackX(token),y=LodNodeKey.unpackY(token),z=LodNodeKey.unpackZ(token);
                if(!window.includes(level,x,y,z)){
                    it.remove();
                }else{
                    bounds.add(level,x,y,z);
                }
            }
        }
    }

    public void clear(){
        costs.clear();overflowIds.clear();overflowSlots.clear();overflowFree.clear();bounds.clear();
    }
    public int size(){return costs.size();}
}
