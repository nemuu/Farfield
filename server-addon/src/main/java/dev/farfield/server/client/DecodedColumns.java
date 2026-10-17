package dev.farfield.server.client;

import dev.farfield.server.protocol.ColumnCodec;
import dev.farfield.server.protocol.NativeColumn;
import java.io.IOException;
import java.util.Arrays;
import java.util.LinkedHashMap;

/** One session, one I/O worker. Cache hits require the exact previously validated bytes. */
public final class DecodedColumns {
    private record Entry(int rawBytes,byte[] compressed,NativeColumn column,long bytes) {}
    private final long byteLimit;
    private final int entryLimit;
    private final LinkedHashMap<String,Entry> entries=new LinkedHashMap<>(16,.75f,true);
    private long bytes,hits,misses;
    public DecodedColumns(long byteLimit,int entryLimit){
        if(byteLimit<0||entryLimit<1)throw new IllegalArgumentException("Invalid decoded cache budget");
        this.byteLimit=byteLimit;this.entryLimit=entryLimit;
    }
    public NativeColumn decode(ColumnCodec.Encoded encoded)throws IOException {
        var old=entries.get(encoded.hash());
        // A disk header's hash alone is not proof that its current payload is intact.
        if(old!=null&&old.rawBytes==encoded.rawBytes()&&Arrays.equals(old.compressed,encoded.compressed())){hits++;return old.column;}
        misses++;var column=ColumnCodec.decode(encoded);
        long cost=column.bytes()+encoded.wireBytes()+256;
        if(cost>byteLimit)return column;
        if(old!=null){entries.remove(encoded.hash());bytes-=old.bytes;}
        while(bytes+cost>byteLimit||entries.size()>=entryLimit){var it=entries.values().iterator();var victim=it.next();it.remove();bytes-=victim.bytes;}
        entries.put(encoded.hash(),new Entry(encoded.rawBytes(),encoded.compressed().clone(),column,cost));bytes+=cost;
        return column;
    }
    public void clear(){entries.clear();bytes=0;}
    public long bytes(){return bytes;}
    public int size(){return entries.size();}
    public long hits(){return hits;}
    public long misses(){return misses;}
}
