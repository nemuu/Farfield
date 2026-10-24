package dev.farfield.client.facts;

import java.util.LinkedHashMap;
import java.util.function.IntBinaryOperator;

/** Exact, immutable 16x16 color lookup pages shared across bakes of one resource generation. */
final class TintPageCache {
    static final class Page {
        private volatile int[] colors;
        int color(int index){return colors[index];}
        synchronized Page initialize(int x,int z,IntBinaryOperator sample){
            if(colors==null){
                int[] built=new int[256];
                for(int dz=0;dz<16;dz++)for(int dx=0;dx<16;dx++)built[dx+dz*16]=sample.applyAsInt(x+dx,z+dz);
                colors=built;
            }
            return this;
        }
    }
    private static final class Key {
        final Object resolver,biome;final int x,z,scale;
        Key(Object resolver,Object biome,int x,int z,int scale){this.resolver=resolver;this.biome=biome;this.x=x;this.z=z;this.scale=scale;}
        public int hashCode(){return (((System.identityHashCode(resolver)*31+System.identityHashCode(biome))*31+x)*31+z)*31+scale;}
        public boolean equals(Object other){return other instanceof Key k&&resolver==k.resolver&&biome==k.biome&&x==k.x&&z==k.z&&scale==k.scale;}
    }
    private final int limit;
    private final LinkedHashMap<Key,Page> pages=new LinkedHashMap<>(16,.75f,true);
    TintPageCache(){this(512);}
    TintPageCache(int limit){if(limit<1||limit>4096)throw new IllegalArgumentException("Invalid tint cache bound");this.limit=limit;}
    Page page(Object resolver,Object biome,int scale,int pageX,int pageZ,IntBinaryOperator sample){
        Page page;var key=new Key(resolver,biome,pageX,pageZ,scale);
        synchronized(this){
            page=pages.get(key);
            if(page==null){
                if(pages.size()>=limit)pages.remove(pages.keySet().iterator().next());
                page=new Page();pages.put(key,page);
            }
        }
        return page.initialize(Math.toIntExact((long)pageX*16-8),Math.toIntExact((long)pageZ*16-8),sample);
    }
    synchronized int size(){return pages.size();}
}
