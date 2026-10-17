package dev.farfield.client.facts;

import dev.farfield.lod.hierarchy.LodNodeKey;

/** Client capture API; all owned inputs and assembly are resource-independent. */
public final class CapturedNeighborhood extends dev.farfield.lod.facts.CapturedNeighborhood {
    CapturedNeighborhood(LodNodeKey key,int minY,int height,boolean sky,long seed,BlockSection[] blocks,
                         LightSection[] blockLight,LightSection[] skyLight,String[] biomes){
        super(key,minY,height,sky,seed,blocks,blockLight,skyLight,biomes);
    }
    CapturedNeighborhood(LodNodeKey key,int minY,int height,boolean sky,long seed,BlockSection[] blocks,
                         LightSection[] blockLight,LightSection[] skyLight,String[] biomes,FactsAssembler.PageBatch pages){
        super(key,minY,height,sky,seed,blocks,blockLight,skyLight,biomes,pages);
    }
    CapturedNeighborhood(dev.farfield.lod.facts.CapturedNeighborhood source){super(source);}
}
