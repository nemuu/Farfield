package dev.farfield.lod.facts;

import dev.farfield.lod.facts.WorldSectionFacts;
import dev.farfield.lod.facts.FactPage;
import dev.farfield.lod.hierarchy.LodNodeKey;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;

/** Pure source-to-facts conversion. No world, registry, model or client-thread access. */
public class FactsAssembler {
    protected FactsAssembler() {}
    private static final ThreadLocal<PageScratch> PAGE_SCRATCH=ThreadLocal.withInitial(PageScratch::new);
    /** FactPage validates and copies inputs; these primitive buffers never escape assembly. */
    private static final class PageScratch {
        final int[] blocks=new int[4096],biomes=new int[4096];
        final byte[] blockLight=new byte[4096],skyLight=new byte[4096];
        boolean busy;
    }

    public interface Source {
        String blockState(int x, int y, int z);
        String biome(int x, int y, int z);
        int light(int x, int y, int z, boolean sky);
        default int blockId(int x,int y,int z,Palette palette) {return palette.id(blockState(x,y,z));}
        default int biomeId(int x,int y,int z,Palette palette) {return palette.id(biome(x,y,z));}
        /**
         * Optional bulk fill of one 16-cubed page at origin (ox, oy, oz): exactly the arrays the per-cell loop in
         * page() produces, with palette IDs assigned in the same first-use order. False: sample cell by cell.
         */
        default boolean fillPage(int ox,int oy,int oz,int minY,int height,boolean sky,int[] blocks,int[] biomes,
                                 byte[] blockLight,byte[] skyLight,Palette blockPalette,Palette biomePalette){return false;}
    }

    /** Per-assembly canonical IDs; indexed sources memoize translations only for this instance. */
    public static final class Palette {
        private final ArrayList<String> values=new ArrayList<>();
        private final Map<String,Integer> ids=new HashMap<>();
        private Palette(String first){id(first);}
        public int id(String value) {
            if(value==null)return -1;
            // Most of the 32768+ samples reuse a handful of IDs. Avoid a capturing
            // mapping lambda on every hit; append only when this palette grows.
            Integer existing=ids.get(value);if(existing!=null)return existing;
            int id=values.size();values.add(value);ids.put(value,id);return id;
        }
        private String[] keys(){return values.toArray(String[]::new);}
    }


    /** Valid only for sources from the same immutable dependency snapshot. */
    public static class PageBatch {
        private final java.util.concurrent.ConcurrentHashMap<LodNodeKey,java.lang.ref.WeakReference<FactPage>> pages=new java.util.concurrent.ConcurrentHashMap<>();
        private final java.util.function.BiFunction<LodNodeKey,java.util.function.Supplier<FactPage>,FactPage> verifiedPages;
        public PageBatch(){verifiedPages=null;}
        private boolean lazyHashes;
        /**
         * Pages of this batch compute their content hash on first use instead of right after assembly. For
         * assemblies whose facts are only baked (core neighbourhoods), never stored or verified, that hash was
         * computed and never read.
         */
        public PageBatch lazyHashes(){lazyHashes=true;return this;}
        /** The caller must include all sampled dependencies in its cache key and own retained page bytes. */
        public PageBatch(java.util.function.BiFunction<LodNodeKey,java.util.function.Supplier<FactPage>,FactPage> verifiedPages){
            this.verifiedPages=java.util.Objects.requireNonNull(verifiedPages);
        }
        private FactPage create(LodNodeKey key,java.util.function.Supplier<FactPage> create){
            return verifiedPages==null?create.get():verifiedPages.apply(key,create);
        }
        FactPage get(LodNodeKey key,java.util.function.Supplier<FactPage> create){
            if(pages.size()>=2048)return create(key,create);
            // The batch is an index, not an uncharged owner after a consumer releases its lease.
            FactPage[] held=new FactPage[1];
            pages.compute(key,(k,reference)->{
                FactPage page=reference==null?null:reference.get();
                if(page==null){page=create(key,create);reference=new java.lang.ref.WeakReference<>(page);}
                held[0]=page;return reference;
            });
            return held[0];
        }
    }
    public static WorldSectionFacts assemblePages(LodNodeKey key,int minY,int height,boolean sky,
                                                  java.util.function.Supplier<Source> sources,PageBatch batch) {
        FactPage[] pages=new FactPage[8];
        for(int p=0;p<8;p++){
            var pageKey=new LodNodeKey(0,key.x()+(p&1),key.y()+(p>>>2),key.z()+((p>>>1)&1));
            pages[p]=batch.get(pageKey,()->page(pageKey,minY,height,sky,sources.get(),!batch.lazyHashes));
        }
        return WorldSectionFacts.fromPages(key,minY,height,sky,pages);
    }
    private static FactPage page(LodNodeKey key,int minY,int height,boolean sky,Source source,boolean hash){
        var cached=PAGE_SCRATCH.get();var scratch=cached.busy?new PageScratch():cached;scratch.busy=true;
        try{return page(key,minY,height,sky,source,scratch,hash);}finally{scratch.busy=false;}
    }
    private static FactPage page(LodNodeKey key,int minY,int height,boolean sky,Source source,PageScratch scratch,boolean hash){
        int[] blocks=scratch.blocks,biomes=scratch.biomes;byte[] bl=scratch.blockLight,sl=scratch.skyLight;
        var bp=new Palette("minecraft:air");var mp=new Palette("minecraft:plains");
        int ox=Math.subtractExact(Math.multiplyExact(key.x(),16),8),oy=Math.subtractExact(Math.multiplyExact(key.y(),16),8),oz=Math.subtractExact(Math.multiplyExact(key.z(),16),8);
        if(!source.fillPage(ox,oy,oz,minY,height,sky,blocks,biomes,bl,sl,bp,mp))for(int i=0;i<4096;i++){
            int x=ox+(i&15),z=oz+((i>>>4)&15),y=oy+(i>>>8);boolean outside=y<minY||(long)y>=minY+(long)height;
            int block=outside?0:source.blockId(x,y,z,bp);blocks[i]=block;biomes[i]=source.biomeId(x,y,z,mp);
            bl[i]=(byte)(block<0?-1:outside?0:source.light(x,y,z,false));
            sl[i]=(byte)(block<0?-1:outside?sky&&y>=minY?15:0:source.light(x,y,z,true));
        }
        var page=new FactPage(bp.keys(),blocks,mp.keys(),biomes,bl,sl);if(hash)page.contentHash();return page;
    }

    public static WorldSectionFacts assemble(LodNodeKey key, int minY, int height, boolean hasSky, Source source) {
        int cells = WorldSectionFacts.SAMPLE_COUNT;
        int[] blocks = new int[cells], biomes = new int[cells];
        byte[] blockLight = new byte[cells], skyLight = new byte[cells];
        Arrays.fill(blocks, -1); Arrays.fill(biomes, -1);
        Arrays.fill(blockLight, (byte) -1); Arrays.fill(skyLight, (byte) -1);
        // This order is part of the existing canonical facts hash, including unused placeholders.
        var blockPalette=new Palette("minecraft:air");var biomePalette=new Palette("minecraft:plains");
        for (int y = -WorldSectionFacts.HALO; y < 16 + WorldSectionFacts.HALO; y++)
            for (int z = -WorldSectionFacts.HALO; z < 16 + WorldSectionFacts.HALO; z++)
                for (int x = -WorldSectionFacts.HALO; x < 16 + WorldSectionFacts.HALO; x++) {
                    int wx = Math.addExact(key.x() * 16, x), wy = Math.addExact(key.originBlockY(), y), wz = Math.addExact(key.z() * 16, z);
                    int index = WorldSectionFacts.index(x, y, z);
                    boolean outside = wy < minY || (long) wy >= (long) minY + height;
                    int block = outside ? 0 : source.blockId(wx, wy, wz,blockPalette);
                    int biome = source.biomeId(wx, wy, wz,biomePalette);
                    if (block >= 0) {
                        blocks[index] = block;
                        blockLight[index] = (byte) (outside ? 0 : source.light(wx, wy, wz, false));
                        skyLight[index] = (byte) (outside ? hasSky && wy >= minY ? 15 : 0 : source.light(wx, wy, wz, true));
                    }
                    if (biome >= 0) biomes[index] = biome;
                }
        return new WorldSectionFacts(key, minY, height, hasSky, blockPalette.keys(), blocks,
                biomePalette.keys(), biomes, blockLight, skyLight);
    }
}
