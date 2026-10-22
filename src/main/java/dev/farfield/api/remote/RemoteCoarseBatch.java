package dev.farfield.api.remote;

import dev.farfield.lod.*;
import dev.farfield.lod.hierarchy.*;
import java.util.*;

/** A client-resource bake of lossy, complete server cells. These are never native source facts. */
public record RemoteCoarseBatch(String resource,long revision,String sourceHash,Map<LodNodeKey,VoxelTile> tiles) {
    /** One commit may carry a whole coarse column; the byte bound below still applies. */
    public static final int MAX_TILES=32;
    public RemoteCoarseBatch {
        tiles=Map.copyOf(tiles);Objects.requireNonNull(resource);
        if(resource.isEmpty()||revision<1||!sourceHash.matches("[0-9a-f]{64}")||tiles.isEmpty()||tiles.size()>MAX_TILES)throw new IllegalArgumentException("Invalid coarse batch");
        long bytes=0;
        for(var entry:tiles.entrySet()){
            var key=entry.getKey();if(key.level()<1||key.level()>7)throw new IllegalArgumentException("Coarse data cannot replace native facts");
            RegionPyramid.validate(key,entry.getValue());bytes+=VoxelMemory.estimatedBytes(entry.getValue());
        }
        if(bytes>16L*1024*1024)throw new IllegalArgumentException("Coarse batch exceeds memory bound");
    }
    public long estimatedBytes(){return tiles.values().stream().mapToLong(VoxelMemory::estimatedBytes).sum();}
}
