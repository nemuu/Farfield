package dev.farfield.server.client;

import dev.farfield.server.protocol.*;
import dev.farfield.server.storage.ColumnFiles;
import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.function.LongSupplier;

/** One I/O owner. Reuses validated immutable bytes for assembly, never for wire acknowledgements. */
public final class ColumnReadCache {
    private record Key(String dimension,int x,int z) {}
    private record Entry(long stamp,long expires,VersionedColumn value,long bytes) {}
    @FunctionalInterface public interface Validator { void validate(VersionedColumn value)throws IOException; }
    private final LinkedHashMap<Key,Entry> entries=new LinkedHashMap<>(16,.75f,true);
    private final ColumnFiles files;
    private final long limit;
    private final int capacity;
    private final LongSupplier clock;
    private volatile long bytes,hits,misses,absentHits;
    public ColumnReadCache(ColumnFiles files,long limit,int capacity){this(files,limit,capacity,System::nanoTime);}
    ColumnReadCache(ColumnFiles files,long limit,int capacity,LongSupplier clock){
        if(limit<0||capacity<1)throw new IllegalArgumentException("Invalid snapshot budget");
        this.files=files;this.limit=limit;this.capacity=capacity;this.clock=clock;
    }
    public VersionedColumn read(String dimension,int x,int z,Validator validator)throws IOException {
        var key=new Key(dimension,x,z);long now=clock.getAsLong();var old=entries.get(key);
        if(old!=null&&old.stamp==files.contentStamp(dimension,x,z)&&now-old.expires<0){
            if(old.value==null){hits++;absentHits++;return null;}
            // The private byte copy never escapes; validators still check this world's coordinates/schema.
            var result=copy(old.value);validator.validate(result);files.touch(dimension,x,z);hits++;return result;
        }
        remove(key);misses++;
        var value=files.read(dimension,x,z);if(value!=null)validator.validate(value);
        long cost=256L+(value==null?0:value.data().wireBytes());
        if(cost<=limit){
            while(!entries.isEmpty()&&(bytes+cost>limit||entries.size()>=capacity))remove(entries.keySet().iterator().next());
            // External disk changes are rechecked too. Owned writes/deletes invalidate immediately by stamp.
            long ttl=value==null?250_000_000L:5_000_000_000L;
            entries.put(key,new Entry(files.contentStamp(dimension,x,z),now+ttl,copy(value),cost));bytes+=cost;
        }
        return value;
    }
    /**
     * Owner, right after its own write of {@code value}: keep it for a later read of the same file content, for up to
     * {@code ttlNanos} (received columns wait in the intake queue far longer than the read TTL).
     */
    public void remember(String dimension,int x,int z,VersionedColumn value,long ttlNanos){
        long stamp=files.contentStamp(dimension,x,z);if(stamp==0||value==null)return;
        var key=new Key(dimension,x,z);long cost=256L+value.data().wireBytes();
        remove(key);if(cost>limit)return;
        while(!entries.isEmpty()&&(bytes+cost>limit||entries.size()>=capacity))remove(entries.keySet().iterator().next());
        entries.put(key,new Entry(stamp,clock.getAsLong()+ttlNanos,copy(value),cost));bytes+=cost;remembered++;
    }
    private volatile long remembered;
    public long remembered(){return remembered;}
    private static VersionedColumn copy(VersionedColumn value){
        if(value==null)return null;var data=value.data();
        return new VersionedColumn(value.revision(),new ColumnCodec.Encoded(data.hash(),data.rawBytes(),data.compressed().clone()));
    }
    private void remove(Key key){var removed=entries.remove(key);if(removed!=null)bytes-=removed.bytes;}
    public long bytes(){return bytes;}public long hits(){return hits;}public long misses(){return misses;}public long absentHits(){return absentHits;}
}
