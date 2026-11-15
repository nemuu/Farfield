package dev.farfield.lod.facts;

import dev.farfield.lod.hierarchy.LodNodeKey;
import java.util.*;

/** Immutable, versioned I/O snapshot. Expansion is pure CPU work and owns no database handles. */
public final class SourceNeighborhood {
    private final LodNodeKey key;
    private final long revision;
    private final Map<LodNodeKey,CoreSectionSource> cores;
    private final Map<LodNodeKey,WorldSectionFacts> legacy;
    private final long bytes;
    SourceNeighborhood(LodNodeKey key,long revision,Map<LodNodeKey,CoreSectionSource> cores,
                       Map<LodNodeKey,WorldSectionFacts> legacy){
        this(key,revision,cores,legacy,false);
    }
    /** {@code presence}: core values may be null (present neighbours whose content is in the ID store). */
    private SourceNeighborhood(LodNodeKey key,long revision,Map<LodNodeKey,CoreSectionSource> cores,
                       Map<LodNodeKey,WorldSectionFacts> legacy,boolean presence){
        this.key=key;this.revision=revision;this.legacy=Map.copyOf(legacy);
        this.cores=presence?java.util.Collections.unmodifiableMap(new java.util.LinkedHashMap<>(cores)):Map.copyOf(cores);
        if(!cores.containsKey(key)&&!legacy.containsKey(key))throw new IllegalArgumentException("Missing center source");
        long size=1024L+128L*(cores.size()+legacy.size());
        for(var core:cores.values())if(core!=null)size=Math.addExact(size,core.estimatedBytes());
        // Conservative: pages shared by several legacy views may be counted more than once.
        for(var fact:legacy.values())size=Math.addExact(size,fact.estimatedBytes());
        bytes=size;
    }
    /** A neighborhood of committed cores held in memory; equal to what storage returns for the same revisions. */
    public static SourceNeighborhood ofCores(LodNodeKey key,long revision,Map<LodNodeKey,CoreSectionSource> cores){
        return new SourceNeighborhood(key,revision,cores,Map.of());
    }
    /**
     * Presence only (farfield.idSource): the cores map names the present neighbours with null values; the centre's
     * known-air proof is given. Such a neighbourhood is never assembled: its content is in the ID store.
     */
    public static SourceNeighborhood ofPresence(LodNodeKey key,long revision,Map<LodNodeKey,CoreSectionSource> cores,boolean centreAir){
        var source=new SourceNeighborhood(key,revision,cores,Map.of(),true);source.centreAir=centreAir;return source;
    }
    private Boolean centreAir;
    /** Whether this is a presence neighbourhood (never assembled). */
    public boolean presence(){return centreAir!=null;}
    public long revision(){return revision;}
    /** The committed cores of this neighbourhood (empty for legacy sources). */
    public Map<LodNodeKey,CoreSectionSource> cores(){return cores;}
    public long estimatedBytes(){return bytes;}
    public boolean needsAssembly(){return !cores.isEmpty();}
    public boolean hasKnownAirCore(){
        if(centreAir!=null)return centreAir;
        var center=cores.get(key);return center!=null?center.hasKnownAirCore():legacy.get(key).hasKnownAirCore();
    }
    public WorldSectionFacts assemble(){return assemble(null);}
    /**
     * farfield.directBakeWindow: for a pure core neighbourhood, the facts {@link #assemble(SourcePageCache)} returns, but
     * deferred: no page is built unless something reads page data (a bake reads its window from the cores instead).
     * Null for a mixed neighbourhood or one without a center core.
     */
    public WorldSectionFacts deferred(SourcePageCache cache){
        var center=cores.get(key);
        if(center==null||!legacy.isEmpty())return null;
        var batch=cache!=null?new FactsAssembler.PageBatch((page,create)->cache.get(page,center,cores,create)):new FactsAssembler.PageBatch();
        batch.lazyHashes();
        var captured=center.captureNeighborhood(cores,batch);
        long bytes=captured.estimatedBytes()+CapturedNeighborhood.bakeWindowBytes(WorldSectionFacts.HALO)+64L*1024;
        return WorldSectionFacts.deferred(key,center.minY(),center.height(),center.hasSky(),captured,captured::assemble,center.hasKnownAirCore(),bytes);
    }
    /** Only pure core inputs use cross-neighborhood reuse; mixed legacy ownership retains its existing semantics. */
    public WorldSectionFacts assemble(SourcePageCache cache){
        var center=cores.get(key);var oldCenter=legacy.get(key);
        if(cores.isEmpty())return Objects.requireNonNull(oldCenter);
        int minY=center!=null?center.minY():oldCenter.dimensionMinY(),height=center!=null?center.height():oldCenter.dimensionHeight();
        boolean sky=center!=null?center.hasSky():oldCenter.hasSky();
        // The seed belongs to the world. A legacy resolved biome is never inverted into noise input.
        var seedSource=center!=null?center:cores.values().iterator().next();
        var root=center!=null?center:new CoreSectionSource(key,minY,height,sky,seedSource.biomeSeed(),
                new CapturedNeighborhood.BlockSection(0,new String[]{"minecraft:air"},new long[0],null),
                CapturedNeighborhood.LightSection.constant(0),CapturedNeighborhood.LightSection.constant(0),new String[64]);
        var batch=cache!=null&&legacy.isEmpty()
                ?new FactsAssembler.PageBatch((page,create)->cache.get(page,root,cores,create)):new FactsAssembler.PageBatch();
        // A pure core neighbourhood is baked, not stored: its page hashes are computed only if something asks.
        if(legacy.isEmpty())batch.lazyHashes();
        var captured=root.captureNeighborhood(cores,batch);
        if(legacy.isEmpty())return captured.assemble();
        var nativeSources=captured.sources();
        // Fixed arrays avoid allocating a coordinate key for every sample in a mixed neighborhood.
        var nativeSections=new CoreSectionSource[27];var oldSections=new WorldSectionFacts[27];
        for(int y=-1;y<=1;y++)for(int z=-1;z<=1;z++)for(int x=-1;x<=1;x++){
            int index=x+1+(z+1)*3+(y+1)*9;var at=new LodNodeKey(0,key.x()+x,key.y()+y,key.z()+z);
            nativeSections[index]=cores.get(at);oldSections[index]=legacy.get(at);
        }
        return FactsAssembler.assemblePages(key,minY,height,sky,()->{
            var nativeSource=nativeSources.get();
            return new FactsAssembler.Source(){
                private int section(int x,int y,int z){return ((x>>4)-key.x()+1)+((z>>4)-key.z()+1)*3+((y>>4)-key.y()+1)*9;}
                private WorldSectionFacts fallback(int x,int y,int z){
                    if(y<minY||(long)y>=(long)minY+height)return oldCenter;
                    var owner=oldSections[section(x,y,z)];if(owner!=null)return owner;
                    if(oldCenter!=null)return oldCenter;
                    for(var fact:oldSections)if(fact!=null&&contains(fact,x,y,z))return fact;
                    return null;
                }
                // Native cells take the native source's cached ids: first-use order of each key, so the same ids as
                // looking every sample up by name. Legacy cells keep the by-name lookup.
                @Override public int blockId(int x,int y,int z,FactsAssembler.Palette palette){
                    if(nativeSections[section(x,y,z)]!=null)return nativeSource.blockId(x,y,z,palette);
                    return palette.id(blockState(x,y,z));
                }
                @Override public int biomeId(int x,int y,int z,FactsAssembler.Palette palette){
                    if(nativeSections[section(x,Math.clamp(y,minY,minY+height-1),z)]!=null)return nativeSource.biomeId(x,y,z,palette);
                    return palette.id(biome(x,y,z));
                }
                @Override public String blockState(int x,int y,int z){
                    if(nativeSections[section(x,y,z)]!=null)return nativeSource.blockState(x,y,z);
                    var fact=fallback(x,y,z);return fact==null?null:fact.blockStateAt(x-fact.key().x()*16,y-fact.key().originBlockY(),z-fact.key().z()*16);
                }
                @Override public String biome(int x,int y,int z){
                    // Resolved legacy biomes remain authoritative for legacy-owned cells.
                    int sy=Math.clamp(y,minY,minY+height-1);int index=section(x,sy,z);
                    if(nativeSections[index]!=null)return nativeSource.biome(x,y,z);
                    var fact=fallback(x,y,z);return fact==null||!contains(fact,x,y,z)?null:fact.biomeAt(x-fact.key().x()*16,y-fact.key().originBlockY(),z-fact.key().z()*16);
                }
                @Override public int light(int x,int y,int z,boolean skylight){
                    if(nativeSections[section(x,y,z)]!=null)return nativeSource.light(x,y,z,skylight);
                    var fact=fallback(x,y,z);if(fact==null)return -1;
                    int lx=x-fact.key().x()*16,ly=y-fact.key().originBlockY(),lz=z-fact.key().z()*16;
                    return skylight?fact.skyLightAt(lx,ly,lz):fact.blockLightAt(lx,ly,lz);
                }
            };
        },new FactsAssembler.PageBatch());
    }
    private static boolean contains(WorldSectionFacts fact,int x,int y,int z){
        int dx=x-fact.key().x()*16,dy=y-fact.key().originBlockY(),dz=z-fact.key().z()*16;
        return dx>=-8&&dx<24&&dy>=-8&&dy<24&&dz>=-8&&dz<24;
    }
}
