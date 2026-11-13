package dev.farfield.lod.facts;

import java.util.WeakHashMap;
import java.util.function.ToIntFunction;

/** Resource-generation-scoped numeric bindings. Keys are weak; values never retain source pages. */
public final class NumericFactRegistry {
    static final class Binding {
        final int[] blocks,biomes;
        Binding(int[] blocks,int[] biomes){this.blocks=blocks;this.biomes=biomes;}
    }
    private final ToIntFunction<String> blockIds,biomeIds;
    private final WeakHashMap<FactPage,Binding> pages=new WeakHashMap<>();
    private long builds,hits,chargedBytes;
    private static final long MAX_BYTES=4L*1024*1024;
    public NumericFactRegistry(ToIntFunction<String> blockIds,ToIntFunction<String> biomeIds){
        this.blockIds=blockIds;this.biomeIds=biomeIds;
    }
    synchronized Binding bind(FactPage page){
        var found=pages.get(page);if(found!=null){hits++;return found;}
        int[] blocks=new int[page.states().length],biomes=new int[page.biomes().length];
        for(int i=0;i<blocks.length;i++)blocks[i]=page.firstUse(false,i)<0?-1:blockIds.applyAsInt(page.states()[i]);
        for(int i=0;i<biomes.length;i++)biomes[i]=page.firstUse(true,i)<0?-1:biomeIds.applyAsInt(page.biomes()[i]);
        found=new Binding(blocks,biomes);
        long bytes=64L+4L*(blocks.length+biomes.length);
        // Weak-key removals can leave this conservative charge high; clearing resets it.
        if(pages.size()>=2048||chargedBytes+bytes>MAX_BYTES){pages.clear();chargedBytes=0;}
        pages.put(page,found);chargedBytes+=bytes;builds++;return found;
    }
    Binding bind(String[] blocks,String[] biomes){
        return new Binding(java.util.Arrays.stream(blocks).mapToInt(blockIds).toArray(),java.util.Arrays.stream(biomes).mapToInt(biomeIds).toArray());
    }
    /** The ID a page binding gives this block key (-1 unknown); for samples read without a page. */
    int blockId(String key){return blockIds.applyAsInt(key);}
    int biomeId(String key){return biomeIds.applyAsInt(key);}
    public synchronized long builds(){return builds;}
    public synchronized long hits(){return hits;}
    public synchronized int entries(){return pages.size();}
    /** 32-bit state ID, 24-bit biome ID and two light nibbles; unknown IDs are all-one fields. */
    public static long sample(int block,int biome,int light){
        if(block< -1||biome< -1||biome>=0xffffff)throw new IllegalArgumentException("Numeric sample ID out of bounds");
        return Integer.toUnsignedLong(block)|((long)(biome<0?0xffffff:biome)<<32)|((long)(light&255)<<56);
    }
    public static int block(long sample){return (int)sample;}
    public static int biome(long sample){int id=(int)(sample>>>32)&0xffffff;return id==0xffffff?-1:id;}
    public static int light(long sample){return (int)(sample>>>56);}
}
