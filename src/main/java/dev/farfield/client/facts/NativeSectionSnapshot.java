package dev.farfield.client.facts;

import dev.farfield.lod.facts.CoreSectionSource;
import dev.farfield.lod.hierarchy.LodNodeKey;
import java.util.Map;

/** Immutable native input; durable representation has no client/world dependency. */
public final class NativeSectionSnapshot extends CoreSectionSource {
    final CapturedNeighborhood.BlockSection blocks;
    final CapturedNeighborhood.LightSection blockLight,skyLight;
    NativeSectionSnapshot(LodNodeKey key,int minY,int height,boolean sky,long seed,
                          CapturedNeighborhood.BlockSection blocks,CapturedNeighborhood.LightSection blockLight,
                          CapturedNeighborhood.LightSection skyLight,String[] biomes){
        super(key,minY,height,sky,seed,blocks,blockLight,skyLight,biomes);
        this.blocks=blocks;this.blockLight=blockLight;this.skyLight=skyLight;
    }
    /** A section copied by another trusted source of native terrain, such as the FarField server's saved columns. */
    public static NativeSectionSnapshot of(LodNodeKey key,int minY,int height,boolean sky,long seed,
                                           CapturedNeighborhood.BlockSection blocks,CapturedNeighborhood.LightSection blockLight,
                                           CapturedNeighborhood.LightSection skyLight,String[] biomes){
        return new NativeSectionSnapshot(key,minY,height,sky,seed,blocks,blockLight,skyLight,biomes);
    }
    private NativeSectionSnapshot(CoreSectionSource source){super(source);blocks=super.blocks;blockLight=super.blockLight;skyLight=super.skyLight;}
    public static NativeSectionSnapshot read(java.io.DataInput in,boolean legacyBiomes)throws java.io.IOException{
        return new NativeSectionSnapshot(CoreSectionSource.read(in,legacyBiomes));
    }
    boolean same(NativeSectionSnapshot other){return super.same(other);}
    CapturedNeighborhood neighborhood(Map<LodNodeKey,NativeSectionSnapshot> sources,FactsAssembler.PageBatch pages){
        return new CapturedNeighborhood(captureNeighborhood(sources,pages));
    }
}
