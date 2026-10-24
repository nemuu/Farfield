package dev.farfield.lod.facts;

import dev.farfield.lod.hierarchy.LodNodeKey;
import java.lang.ref.WeakReference;
import java.util.*;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.Supplier;

/** Session-local, bounded weak index. Source identities include every sampled core, including absence. */
public final class SourcePageCache {
    private record Key(LodNodeKey page,int minY,int height,boolean sky,long seed,
                       long a,long b,long c,long d,long e,long f,long g,long h) {}
    private static final class Entry {WeakReference<FactPage> page=new WeakReference<>(null);}
    private final LinkedHashMap<Key,Entry> entries=new LinkedHashMap<>(128,.75f,true);
    private final int limit;
    private final LongAdder hits=new LongAdder(),builds=new LongAdder(),evictions=new LongAdder();
    public SourcePageCache(int limit){if(limit<1||limit>8192)throw new IllegalArgumentException("Invalid source page index limit");this.limit=limit;}
    FactPage get(LodNodeKey page,CoreSectionSource root,Map<LodNodeKey,CoreSectionSource> sources,Supplier<FactPage> create){
        long[] ids=new long[8];
        for(int i=0;i<8;i++){
            var source=sources.get(new LodNodeKey(0,page.x()-1+(i&1),page.y()-1+(i>>>2),page.z()-1+((i>>>1)&1)));
            ids[i]=source==null?0:source.pageIdentity();
        }
        var key=new Key(page,root.minY(),root.height(),root.hasSky(),root.biomeSeed(),ids[0],ids[1],ids[2],ids[3],ids[4],ids[5],ids[6],ids[7]);
        Entry entry;
        synchronized(entries){
            entry=entries.get(key);
            if(entry==null){
                if(entries.size()==limit){var oldest=entries.entrySet().iterator();oldest.next();oldest.remove();evictions.increment();}
                entry=new Entry();entries.put(key,entry);
            }
        }
        // Only matching pages serialize; different pages build concurrently. Neither keys nor entries own sources.
        synchronized(entry){
            var pageValue=entry.page.get();
            if(pageValue!=null){hits.increment();return pageValue;}
            pageValue=Objects.requireNonNull(create.get());builds.increment();entry.page=new WeakReference<>(pageValue);return pageValue;
        }
    }
    public Map<String,Long> stats(){
        synchronized(entries){return Map.of("sourcePageCacheHits",hits.sum(),"sourcePageCacheBuilds",builds.sum(),
                "sourcePageCacheEntries",(long)entries.size(),"sourcePageCacheEvictions",evictions.sum());}
    }
}
