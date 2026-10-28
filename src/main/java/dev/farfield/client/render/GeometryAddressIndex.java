package dev.farfield.client.render;

import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.ints.IntOpenHashSet;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.function.IntConsumer;

/** Reverse references for direct-address instances. One moved page never dirties the whole scene. */
final class GeometryAddressIndex {
    static final class Snapshot {
        private final Map<Object,SceneList<GeometryPageTable.Page>> pages;
        Snapshot(Map<Object,SceneList<GeometryPageTable.Page>> pages){
            this.pages=Collections.unmodifiableMap(new IdentityHashMap<>(pages));
        }
        int banks(){return pages.size();}
        boolean matches(Object bank,SceneList<GeometryPageTable.Page> value){return pages.get(bank)==value;}
    }
    private final Map<Object,Int2ObjectOpenHashMap<IntOpenHashSet>> owners=new IdentityHashMap<>();
    private int slots;
    private static int page(int offset,int bytes){
        return bytes>0&&bytes<=GeometryPageTable.PAGE_BYTES-(offset&(GeometryPageTable.PAGE_BYTES-1))
                ?offset/GeometryPageTable.PAGE_BYTES:-1;
    }
    void add(Object bank,int offset,int bytes,int slot){
        int page=page(offset,bytes);if(page<0)return;
        var byPage=owners.computeIfAbsent(bank,ignored->new Int2ObjectOpenHashMap<>());
        var entries=byPage.get(page);if(entries==null){entries=new IntOpenHashSet();byPage.put(page,entries);}
        if(entries.add(slot))slots++;
    }
    void remove(Object bank,int offset,int bytes,int slot){
        int page=page(offset,bytes);if(page<0)return;
        var byPage=owners.get(bank);if(byPage==null)return;var entries=byPage.get(page);if(entries==null)return;
        if(entries.remove(slot))slots--;
        if(entries.isEmpty()){byPage.remove(page);if(byPage.isEmpty())owners.remove(bank);}
    }
    /** Snapshots belong to individual fence-completed frame slots, so skipped moves remain visible. */
    void changes(Snapshot before,Snapshot after,IntConsumer changed){
        if(before==after)return;
        for(var entry:after.pages.entrySet()){
            var byPage=owners.get(entry.getKey());if(byPage==null)continue;
            var now=entry.getValue();var old=before==null?null:before.pages.get(entry.getKey());
            now.changesFrom(old==null?SceneList.empty():old,page->{
                var current=page<now.size()?now.get(page):null;var previous=old!=null&&page<old.size()?old.get(page):null;
                // Generation-only edits and pages with no current direct-address owners need no write.
                if(current==null||previous!=null&&current.physical()==previous.physical())return;
                var entries=byPage.get(page);if(entries!=null)for(var iterator=entries.iterator();iterator.hasNext();)changed.accept(iterator.nextInt());
            });
        }
    }
    int slots(){return slots;}
    void clear(){owners.clear();slots=0;}
}
