package dev.farfield.lod.selection;

import dev.farfield.lod.hierarchy.LodNodeKey;
import java.util.List;
import java.util.function.IntConsumer;
import java.util.stream.IntStream;

/**
 * Per-key work of a window crossing. Catalogues hold up to {@link StreamingWindow#MAX_KNOWN_NODES} keys and each
 * key is a cache miss, so one sequential pass took 20-45 ms on the client thread; the tests are pure and split
 * across the common pool. farfield.parallelWindowScan=false keeps them sequential.
 */
public final class WindowScan {
    static final int PARALLEL_MIN=16384,CHUNK=8192;
    private static final boolean PARALLEL=!"false".equals(System.getProperty("farfield.parallelWindowScan"));
    private WindowScan(){}
    /** Runs {@code body} for 0..size-1; each index must touch only its own slots. */
    static void forEach(int size,IntConsumer body){run(size,size>=PARALLEL_MIN,body);}
    private static void run(int count,boolean large,IntConsumer body){
        if(PARALLEL&&large)IntStream.range(0,count).parallel().forEach(body);
        else for(int i=0;i<count;i++)body.accept(i);
    }
    /**
     * Marks keys outside {@code window} and adds the others to {@code bounds}; returns the outside count. Callers copy
     * a set into an {@code Object[]}: storing into a {@code LodNodeKey[]} type-checks, and so dereferences, every key.
     * Null slots are neither outside nor bounded.
     */
    public static int split(Object[] keys,int size,StreamingWindow window,boolean[] outside,NodeWindowBounds bounds){
        int chunks=(size+CHUNK-1)/CHUNK;var parts=new NodeWindowBounds[chunks];var counts=new int[chunks];
        run(chunks,size>=PARALLEL_MIN,c->scan(keys,size,window,outside,parts,counts,c));
        int count=0;for(int c=0;c<chunks;c++){bounds.merge(parts[c]);count+=counts[c];}
        return count;
    }
    private static void scan(Object[] keys,int size,StreamingWindow window,boolean[] outside,NodeWindowBounds[] parts,int[] counts,int chunk){
        var bounds=new NodeWindowBounds();int count=0;
        for(int i=chunk*CHUNK,end=Math.min(size,i+CHUNK);i<end;i++){
            var key=(LodNodeKey)keys[i];if(key==null)continue;if(window.includes(key))bounds.add(key);else{outside[i]=true;count++;}
        }
        parts[chunk]=bounds;counts[chunk]=count;
    }
    /** Scans packed 64-bit tokens without allocating or dereferencing an {@code Object[]}, returning outside tokens. */
    public static long[] splitPacked(long[] tokens,List<LodNodeKey> overflowSlots,int size,StreamingWindow window,NodeWindowBounds bounds){
        if(size<=0)return new long[0];
        int chunks=(size+CHUNK-1)/CHUNK;var parts=new NodeWindowBounds[chunks];var counts=new int[chunks];var outside=new boolean[size];
        run(chunks,size>=PARALLEL_MIN,c->scanPacked(tokens,overflowSlots,size,window,outside,parts,counts,c));
        int total=0;for(int c=0;c<chunks;c++){bounds.merge(parts[c]);total+=counts[c];}
        if(total==0)return new long[0];
        var stale=new long[total];
        for(int i=0,o=0;i<size;i++)if(outside[i])stale[o++]=tokens[i];
        return stale;
    }
    private static void scanPacked(long[] tokens,List<LodNodeKey> overflowSlots,int size,StreamingWindow window,
                                   boolean[] outside,NodeWindowBounds[] parts,int[] counts,int chunk){
        var bounds=new NodeWindowBounds();int count=0;
        for(int i=chunk*CHUNK,end=Math.min(size,i+CHUNK);i<end;i++){
            long token=tokens[i];
            if(token==PackedNodePriorityHeap.EMPTY_SLOT)continue;
            if(PackedNodePriorityHeap.isOverflowToken(token)){
                var key=overflowSlots.get((int)token);
                if(window.includes(key))bounds.add(key);else{outside[i]=true;count++;}
            }else{
                int level=LodNodeKey.unpackLevel(token),x=LodNodeKey.unpackX(token),y=LodNodeKey.unpackY(token),z=LodNodeKey.unpackZ(token);
                if(window.includes(level,x,y,z))bounds.add(level,x,y,z);else{outside[i]=true;count++;}
            }
        }
        parts[chunk]=bounds;counts[chunk]=count;
    }
}
