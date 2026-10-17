package dev.farfield.lod.selection;

import dev.farfield.lod.hierarchy.LodNodeKey;
import java.util.List;

/** New plans cannot repeatedly restart an unfinished scan and starve its tail. */
public final class LoadCursor {
    private List<LodNodeKey> current=List.of(),latest=List.of();
    private int offset;
    public void update(List<LodNodeKey> next,boolean reset){latest=next;if(reset||current.isEmpty()){current=next;offset=0;}}
    /** A null ends this pass; the following pass sees the latest complete plan. */
    public LodNodeKey next(){if(offset<current.size())return current.get(offset++);current=latest;offset=0;return null;}
    public void clear(){current=latest=List.of();offset=0;}
}
