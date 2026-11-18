package dev.farfield.client.render;

import dev.farfield.client.cache.WorkingSetCheckpoint.Source;
import dev.farfield.lod.hierarchy.LodNodeKey;
import it.unimi.dsi.fastutil.objects.ObjectOpenHashSet;
import java.util.Map;
import java.util.*;

/** Owner-thread metadata mirror. Snapshot publication is constant time and retains no meshes. */
public final class CheckpointIndex {
    public static final long MAX_BYTES=16L*1024*1024;
    public record Snapshot(Map<LodNodeKey,Source> entries,long bytes) {}
    private SceneMap<LodNodeKey,Source> entries=SceneMap.empty();
    private final ObjectOpenHashSet<LodNodeKey> present=new ObjectOpenHashSet<>();
    private static final class Material {final String value;int references;Material(String value){this.value=value;}}
    private final Map<String,Material> materials=new HashMap<>();
    private long bytes,skipped,revision,membershipRevision;
    private static long references(Source source){return 160L+source.materials().size()*8L;}
    private static long stringBytes(String value){return 160L+value.length()*2L;}
    public void put(RenderTile tile) {
        var old=present.contains(tile.key())?entries.get(tile.key()):null;
        // A stamp names immutable content; geometry packing does not change its materials.
        if(old!=null&&java.util.Objects.equals(old.stamp(),tile.cacheStamp()))return;
        var raw=Source.of(tile);long cost=references(raw),previous=old==null?0:references(old);
        var unseen=new HashSet<String>();
        for(String value:raw.materials())if(!materials.containsKey(value)&&unseen.add(value))cost+=stringBytes(value);
        if(cost>MAX_BYTES-(bytes-previous)){remove(tile.key());skipped++;return;}
        boolean wasPresent=old!=null;
        removeInternal(tile.key(),false);
        var canonical=new ArrayList<String>(raw.materials().size());
        for(String value:raw.materials()){
            var material=materials.get(value);
            if(material==null){material=new Material(value);materials.put(value,material);bytes+=stringBytes(value);}
            material.references++;canonical.add(material.value);
        }
        var next=new Source(raw.stamp(),canonical);entries=entries.with(tile.key(),next);present.add(tile.key());bytes+=references(next);
        revision++;
        if(!wasPresent)membershipRevision++;
    }
    public void remove(LodNodeKey key){removeInternal(key,true);}
    private void removeInternal(LodNodeKey key,boolean countMembership){
        if(!present.remove(key))return;
        var old=entries.get(key);if(old!=null){
        bytes-=references(old);entries=entries.without(key);
        for(String value:old.materials()){var material=materials.get(value);if(--material.references==0){materials.remove(value);bytes-=stringBytes(value);}}
        revision++;
        if(countMembership)membershipRevision++;
    }}
    public Snapshot snapshot(){return new Snapshot(entries,bytes);}
    public long bytes(){return bytes;}
    public long skipped(){return skipped;}
    public long revision(){return revision;}
    public long membershipRevision(){return membershipRevision;}
    public void clear(){entries=SceneMap.empty();present.clear();materials.clear();bytes=skipped=0;revision++;membershipRevision++;}
}
