package dev.farfield.lod.storage;

import java.util.*;

/** Serial database-owner cache. Null values are present entries, never permanent absence. */
final class MetadataReadCache {
    private record Key(byte[] bytes,int hash) {
        Key(byte[] bytes){this(bytes.clone(),Arrays.hashCode(bytes));}
        @Override public int hashCode(){return hash;}
        @Override public boolean equals(Object other){return other instanceof Key k&&Arrays.equals(bytes,k.bytes);}
    }
    record Value(byte[] data) { Value copy(){return new Value(data==null?null:data.clone());} }
    private final LinkedHashMap<Key,Value> values=new LinkedHashMap<>(256,.75f,true);
    private long bytes,hits;private final long limit;
    MetadataReadCache(long limit){this.limit=limit;}
    Value get(byte[] key){var value=values.get(new Key(key));if(value!=null){hits++;return value.copy();}return null;}
    void put(byte[] key,byte[] value){
        if(key.length>256||value!=null&&value.length>256)return;
        var k=new Key(key);remove(k);var v=new Value(value==null?null:value.clone());long cost=cost(k,v);
        if(cost>limit)return;
        while(bytes+cost>limit&&!values.isEmpty()){var e=values.pollFirstEntry();bytes-=cost(e.getKey(),e.getValue());}
        values.put(k,v);bytes+=cost;
    }
    void invalidate(byte[] key){remove(new Key(key));}
    private void remove(Key key){var old=values.remove(key);if(old!=null)bytes-=cost(key,old);}
    private static long cost(Key k,Value v){return 160L+k.bytes.length+(v.data==null?0:v.data.length);}
    void clear(){values.clear();bytes=0;}
    long bytes(){return bytes;}long hits(){return hits;}
}
