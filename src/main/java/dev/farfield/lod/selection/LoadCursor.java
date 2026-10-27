package dev.farfield.lod.selection;

import dev.farfield.lod.hierarchy.LodNodeKey;
import java.util.List;

/** New plans cannot repeatedly restart an unfinished scan and starve its tail. */
public final class LoadCursor {
    private List<LodNodeKey> current=List.of(),latest=List.of();
    private final java.util.LinkedHashSet<LodNodeKey> deferred=new java.util.LinkedHashSet<>();
    private final java.util.LinkedHashSet<LodNodeKey> urgent=new java.util.LinkedHashSet<>();
    private long turns;
    private int offset;
    public void update(List<LodNodeKey> next,boolean reset){latest=next;if(reset||current.isEmpty()){current=next;offset=0;if(reset){deferred.clear();urgent.clear();turns=0;}}}
    /** Latest visible priorities need not wait for a large old scan. One in eight turns still advances it. */
    public void promote(java.util.Collection<LodNodeKey> keys){urgent.clear();for(var key:keys){if(urgent.size()>=128)break;urgent.add(key);}}
    /** Scanning is not admission. Keep the bounded unselected batch ahead of the next scan. */
    public void retry(java.util.Collection<LodNodeKey> keys){for(var key:keys){if(deferred.size()>=256)break;deferred.add(key);}}
    /** A null ends this pass; the following pass sees the latest complete plan. */
    public LodNodeKey next(){if(!urgent.isEmpty()&&(turns++&7)!=7)return urgent.removeFirst();if(!deferred.isEmpty())return deferred.removeFirst();if(offset<current.size())return current.get(offset++);current=latest;offset=0;return null;}
    public void clear(){current=latest=List.of();offset=0;deferred.clear();urgent.clear();turns=0;}
}
