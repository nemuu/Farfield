package dev.farfield.client.facts;

/** Client compatibility name; seeded sampling is shared with persistent sources. */
public final class BiomeZoomSampler extends dev.farfield.lod.facts.BiomeZoomSampler {
    public BiomeZoomSampler(long seed,int minX,int minY,int minZ,int extent){super(seed,minX,minY,minZ,extent);}
}
