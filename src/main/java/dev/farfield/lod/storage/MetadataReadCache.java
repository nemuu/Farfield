package dev.farfield.lod.storage;

import java.util.*;

/** Serial database-owner cache. Null values are present entries, never permanent absence. */
final class MetadataReadCache {
    private static final class Key {
        byte[] bytes;int hash;
        Key(){}
        Key(byte[] bytes){this.bytes=bytes.clone();hash=hash(bytes);}
        void pointTo(byte[] bytes){this.bytes=Objects.requireNonNull(bytes);hash=hash(bytes);}
        /**
         * FNV-1a with a final mix. Keys are packed node coordinates; Arrays.hashCode's base-31 sum aliased them into
         * long bucket chains (Key.equals was most of a lookup while rebuilds drained).
         */
        private static int hash(byte[] bytes){
            int h=0x811C9DC5;for(byte b:bytes){h^=b&255;h*=0x01000193;}
            h^=h>>>16;h*=0x85EBCA6B;h^=h>>>13;h*=0xC2B2AE35;return h^(h>>>16);
        }
        @Override public int hashCode(){return hash;}
        @Override public boolean equals(Object other){return other instanceof Key k&&Arrays.equals(bytes,k.bytes);}
    }
    record Value(byte[] data) { Value copy(){return data==null?this:new Value(data.clone());} }
    private final LinkedHashMap<Key,Value> values=new LinkedHashMap<>(256,.75f,true);
    // Serial database owner only. This borrowed probe is never inserted or retained in the map.
    private final Key lookup=new Key();
    private long bytes,hits;private final long limit;
    MetadataReadCache(long limit){this.limit=limit;}
    Value get(byte[] key){
        lookup.pointTo(key);
        try{var value=values.get(lookup);if(value!=null){hits++;return value.copy();}return null;}
        finally{lookup.bytes=null;}
    }
    /** As {@link #get} without copying: the caller only reads the value and does not keep it. */
    Value peek(byte[] key){
        lookup.pointTo(key);
        try{var value=values.get(lookup);if(value!=null)hits++;return value;}
        finally{lookup.bytes=null;}
    }
    void put(byte[] key,byte[] value){
        if(key.length>256||value!=null&&value.length>256)return;
        var k=new Key(key);remove(k);var v=new Value(value==null?null:value.clone());long cost=cost(k,v);
        if(cost>limit)return;
        while(bytes+cost>limit&&!values.isEmpty()){var e=values.pollFirstEntry();bytes-=cost(e.getKey(),e.getValue());}
        values.put(k,v);bytes+=cost;
    }
    void invalidate(byte[] key){lookup.pointTo(key);try{remove(lookup);}finally{lookup.bytes=null;}}
    private void remove(Key key){var old=values.remove(key);if(old!=null)bytes-=cost(key,old);}
    private static long cost(Key k,Value v){return 160L+k.bytes.length+(v.data==null?0:v.data.length);}
    void clear(){values.clear();bytes=0;}
    long bytes(){return bytes;}long hits(){return hits;}
}
