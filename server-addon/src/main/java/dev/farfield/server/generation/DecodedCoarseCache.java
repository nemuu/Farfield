package dev.farfield.server.generation;

import dev.farfield.server.protocol.*;
import java.io.IOException;
import java.util.LinkedHashMap;

/** One worker owns this byte-bounded cache; hashes are still verified on every disk read. */
public final class DecodedCoarseCache {
    private final long limit;
    private final LinkedHashMap<String,CoarseColumn> values=new LinkedHashMap<>(32,.75f,true);
    private volatile long bytes,hits,decodes;
    public DecodedCoarseCache(long limit){if(limit<0)throw new IllegalArgumentException();this.limit=limit;}
    public CoarseColumn get(ColumnCodec.Encoded data)throws IOException {
        if(data.rawBytes()!=data.wireBytes()||!ColumnCodec.hash(data.compressed()).equals(data.hash()))throw new IOException("Corrupt coarse cache payload");
        var old=values.get(data.hash());if(old!=null){hits++;return old;}
        var column=CoarseCodec.decode(data);decodes++;long size=column.bytes();
        if(size<=limit){
            while(bytes>limit-size){var removed=values.pollFirstEntry();bytes-=removed.getValue().bytes();}
            values.put(data.hash(),column);bytes+=size;
        }
        return column;
    }
    public long bytes(){return bytes;}
    public long hits(){return hits;}
    public long decodes(){return decodes;}
}
