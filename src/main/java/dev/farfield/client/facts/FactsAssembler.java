package dev.farfield.client.facts;

import dev.farfield.lod.facts.FactPage;
import dev.farfield.lod.facts.WorldSectionFacts;
import dev.farfield.lod.hierarchy.LodNodeKey;
import java.util.function.BiFunction;
import java.util.function.Supplier;

/** Retains the client API's binary names for already installed server add-ons. */
public final class FactsAssembler {
    private FactsAssembler() {}

    public interface Source {
        String blockState(int x,int y,int z);
        String biome(int x,int y,int z);
        int light(int x,int y,int z,boolean sky);
        default int blockId(int x,int y,int z,Palette palette){return palette.id(blockState(x,y,z));}
        default int biomeId(int x,int y,int z,Palette palette){return palette.id(biome(x,y,z));}
    }
    public static final class Palette {
        private final dev.farfield.lod.facts.FactsAssembler.Palette delegate;
        private Palette(dev.farfield.lod.facts.FactsAssembler.Palette delegate){this.delegate=delegate;}
        public int id(String value){return delegate.id(value);}
    }
    public static final class PageBatch extends dev.farfield.lod.facts.FactsAssembler.PageBatch {
        public PageBatch(){super();}
        public PageBatch(BiFunction<LodNodeKey,Supplier<FactPage>,FactPage> verifiedPages){super(verifiedPages);}
    }
    private static dev.farfield.lod.facts.FactsAssembler.Source adapt(Source source){
        return new dev.farfield.lod.facts.FactsAssembler.Source(){
            private Palette blocks,biomes;
            public String blockState(int x,int y,int z){return source.blockState(x,y,z);}
            public String biome(int x,int y,int z){return source.biome(x,y,z);}
            public int light(int x,int y,int z,boolean sky){return source.light(x,y,z,sky);}
            public int blockId(int x,int y,int z,dev.farfield.lod.facts.FactsAssembler.Palette palette){
                if(blocks==null||blocks.delegate!=palette)blocks=new Palette(palette);
                return source.blockId(x,y,z,blocks);
            }
            public int biomeId(int x,int y,int z,dev.farfield.lod.facts.FactsAssembler.Palette palette){
                if(biomes==null||biomes.delegate!=palette)biomes=new Palette(palette);
                return source.biomeId(x,y,z,biomes);
            }
        };
    }
    public static WorldSectionFacts assemble(LodNodeKey key,int minY,int height,boolean sky,Source source){
        return dev.farfield.lod.facts.FactsAssembler.assemble(key,minY,height,sky,adapt(source));
    }
    public static WorldSectionFacts assemblePages(LodNodeKey key,int minY,int height,boolean sky,Supplier<Source> sources,PageBatch batch){
        return dev.farfield.lod.facts.FactsAssembler.assemblePages(key,minY,height,sky,()->adapt(sources.get()),batch);
    }
}
