package dev.farfield.lod.selection;

import dev.farfield.lod.hierarchy.LodNodeKey;
import java.util.*;
import it.unimi.dsi.fastutil.objects.ObjectOpenHashSet;
import it.unimi.dsi.fastutil.objects.Object2ByteOpenHashMap;

/** Exact full-volume proof. A missing octant never counts as known empty space. */
public final class SubtreeCoverage {
    private final int maxLevel;
    private final Set<LodNodeKey> direct;
    private final Object2ByteOpenHashMap<LodNodeKey> masks;
    public SubtreeCoverage(int maxLevel){this(maxLevel,0);}
    /** {@code expected} covered nodes size both tables once, so a large owner never rehashes them mid-frame. */
    public SubtreeCoverage(int maxLevel,int expected){
        if(maxLevel<0||maxLevel>30)throw new IllegalArgumentException();this.maxLevel=maxLevel;
        direct=new ObjectOpenHashSet<>(Math.max(16,expected));masks=new Object2ByteOpenHashMap<>(Math.max(16,expected));
    }
    public boolean covers(LodNodeKey key){return direct.contains(key)||descendantsCover(key);}
    public boolean descendantsCover(LodNodeKey key){return key.level()>0&&(masks.getByte(key)&255)==255;}
    public void set(LodNodeKey key,boolean present){
        if(key.level()>maxLevel)throw new IllegalArgumentException("Coverage level exceeds tree");
        boolean before=covers(key),changed=present?direct.add(key):direct.remove(key);
        if(!changed)return;
        boolean after=covers(key);
        while(before!=after&&key.level()<maxLevel){
            var parent=key.parent();before=covers(parent);
            int bit=1<<((key.x()&1)|((key.z()&1)<<1)|((key.y()&1)<<2));
            int mask=masks.getByte(parent)&255;mask=after?mask|bit:mask&~bit;
            if(mask==0)masks.removeByte(parent);else masks.put(parent,(byte)mask);
            key=parent;after=covers(key);
        }
    }
    public void replace(Set<LodNodeKey> next){
        for(var key:List.copyOf(direct))if(!next.contains(key))set(key,false);
        for(var key:next)set(key,true);
    }
    public int metadataNodes(){return masks.size();}
    public void clear(){direct.clear();masks.clear();}
}
