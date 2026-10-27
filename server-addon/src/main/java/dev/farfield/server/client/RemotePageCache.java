package dev.farfield.server.client;

import dev.farfield.client.facts.FactsAssembler;
import dev.farfield.lod.facts.FactPage;
import dev.farfield.lod.hierarchy.LodNodeKey;
import dev.farfield.lod.selection.SnapshotBudget;
import dev.farfield.server.protocol.VersionedColumn;
import java.util.*;
import java.util.function.Supplier;

/** Session-local immutable samples, keyed by verified content rather than server revision.
 * A sampling page spans four native columns. Their hashes cover every height, light and biome
 * sample; seed and dimension identity are fixed by this cache's remote session.
 */
final class RemotePageCache implements AutoCloseable {
    private static final boolean SUPPORTED=supported();
    private static boolean supported(){
        try{FactsAssembler.PageBatch.class.getConstructor(java.util.function.BiFunction.class);return true;}
        catch(NoSuchMethodException olderCore){return false;}
    }
    private record Key(LodNodeKey page,String nw,String ne,String sw,String se) {}
    private record Entry(FactPage page,long bytes) {}
    private final LinkedHashMap<Key,Entry> pages=new LinkedHashMap<>(128,.75f,true);
    private final SnapshotBudget budget;
    private final int maxEntries;
    private boolean closed;
    private volatile long hits,misses,retainedBytes;
    RemotePageCache(SnapshotBudget parent){this(parent,8L*1024*1024,2048);}
    RemotePageCache(SnapshotBudget parent,long bytes,int maxEntries){
        if(maxEntries<1)throw new IllegalArgumentException("Positive page limit required");
        budget=new SnapshotBudget(bytes,parent);this.maxEntries=maxEntries;
    }
    /** Only call after all nine columns have passed payload, coordinate and dimension validation. */
    FactsAssembler.PageBatch batch(int x,int z,VersionedColumn[] validated){
        if(validated.length!=9)throw new IllegalArgumentException("Nine validated columns required");
        if(!SUPPORTED)return new FactsAssembler.PageBatch();
        String[] hashes=new String[9];for(int i=0;i<9;i++)hashes[i]=validated[i].data().hash();
        // Retain hashes only, never the compressed columns or decoded neighborhood.
        return new FactsAssembler.PageBatch((page,create)->{
            int dx=page.x()-x,dz=page.z()-z;
            if(dx<0||dx>1||dz<0||dz>1)throw new IllegalArgumentException("Page outside verified halo");
            int first=dx+dz*3;
            return get(new Key(page,hashes[first],hashes[first+1],hashes[first+3],hashes[first+4]),create);
        });
    }
    private FactPage get(Key key,Supplier<FactPage> create){
        synchronized(this){
            var cached=pages.get(key);if(cached!=null){hits++;return cached.page();}
            misses++;
        }
        // Assembly already owns its work reservation. Closing a session can proceed during sampling.
        var page=create.get();long bytes=page.estimatedBytes()+1024; // Conservative key/four hashes/map overhead.
        synchronized(this){
            if(closed||bytes>budget.limit())return page;
            var existing=pages.get(key);if(existing!=null)return existing.page();
            while(pages.size()>=maxEntries)evict();
            while(!budget.tryAcquire(bytes))if(pages.isEmpty())return page;else evict();
            pages.put(key,new Entry(page,bytes));retainedBytes+=bytes;return page;
        }
    }
    private void evict(){var it=pages.values().iterator();var entry=it.next();it.remove();budget.release(entry.bytes());retainedBytes-=entry.bytes();}
    // Diagnostics run on the client thread. They must never wait for a page
    // eviction or the assembly budget's lock held by background sampling.
    long hits(){return hits;}
    long misses(){return misses;}
    long bytes(){return retainedBytes;}
    @Override public synchronized void close(){closed=true;while(!pages.isEmpty())evict();}
}
