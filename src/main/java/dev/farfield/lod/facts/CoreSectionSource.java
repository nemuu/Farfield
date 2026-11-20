package dev.farfield.lod.facts;

import dev.farfield.lod.hierarchy.LodNodeKey;
import java.util.*;

/** Immutable 16-cubed source. No client world, registry, palette or mutable light object escapes. */
public class CoreSectionSource {
    private static final java.util.concurrent.atomic.AtomicLong PAGE_IDENTITIES=new java.util.concurrent.atomic.AtomicLong();
    private final long pageIdentity;
    final long pageIdentity(){return pageIdentity;}

    private static final boolean INDEXED_BIOME_NEIGHBORHOOD=Boolean.parseBoolean(System.getProperty("farfield.indexedBiomeNeighborhood","true"));
    protected final LodNodeKey key;
    protected final int minY,height;
    protected final boolean sky;
    protected final long seed;
    protected final CapturedNeighborhood.BlockSection blocks;
    protected final CapturedNeighborhood.LightSection blockLight,skyLight;
    private final String[] biomes;
    private final boolean uniformBiome;
    private final long bytes;

    public CoreSectionSource(LodNodeKey key,int minY,int height,boolean sky,long seed,
                          CapturedNeighborhood.BlockSection blocks,CapturedNeighborhood.LightSection blockLight,
                          CapturedNeighborhood.LightSection skyLight,String[] biomes){
        WorldSectionFacts.validateDimension(minY,height);
        if(key.level()!=0||biomes.length!=64||key.originBlockY()<minY||(long)key.originBlockY()+16>(long)minY+height)
            throw new IllegalArgumentException("Invalid native core");
        this.key=key;this.minY=minY;this.height=height;this.sky=sky;this.seed=seed;pageIdentity=PAGE_IDENTITIES.incrementAndGet();
        this.blocks=Objects.requireNonNull(blocks);this.blockLight=Objects.requireNonNull(blockLight);this.skyLight=Objects.requireNonNull(skyLight);
        this.biomes=biomes.clone();
        long size=776+blocks.estimatedBytes()+blockLight.estimatedBytes()+skyLight.estimatedBytes();
        // readUTF creates a fresh String for each quart. Reestablish local sharing so a
        // bounded live snapshot remains equally bounded after its durable handoff.
        boolean uniform=true;for(int i=1;i<this.biomes.length;i++)if(!Objects.equals(this.biomes[0],this.biomes[i])){uniform=false;break;}
        this.uniformBiome=uniform;
        if(uniform){
            if(this.biomes[0]!=null)size+=64L+this.biomes[0].length()*2L;
            Arrays.fill(this.biomes,this.biomes[0]);
        }else{
            var names=new HashMap<String,String>();
            for(int i=0;i<this.biomes.length;i++){
                String name=this.biomes[i];if(name==null)continue;
                String previous=names.putIfAbsent(name,name);
                if(previous==null)size+=64L+name.length()*2L;else this.biomes[i]=previous;
            }
        }
        bytes=size;
    }
    protected CoreSectionSource(CoreSectionSource source) {
        pageIdentity=source.pageIdentity;key=source.key;minY=source.minY;height=source.height;sky=source.sky;seed=source.seed;blocks=source.blocks;
        blockLight=source.blockLight;skyLight=source.skyLight;biomes=source.biomes;uniformBiome=source.uniformBiome;bytes=source.bytes;
    }
    public int minY(){return minY;}
    public int height(){return height;}
    public boolean hasSky(){return sky;}
    public long biomeSeed(){return seed;}
    public String blockState(int x,int y,int z){return blocks.state(x,y,z);}
    public int light(int x,int y,int z,boolean skylight){return (skylight?skyLight:blockLight).value(x,y,z);}
    public String noiseBiome(int x,int y,int z){return biomes[x+z*4+y*16];}
    public String[] blockPalette(){return blocks.palette();}
    public String[] noiseBiomes(){return biomes.clone();}
    /**
     * Direct path: the core's 4096 cells as {@code state << 8 | light} (x fastest, then z, then y), state IDs from
     * {@code ids}. Same states and light as {@link #blockState} and {@link #light} per cell.
     */
    public int[] idCells(dev.farfield.lod.ids.IdPalette ids){return idCells(ids,new int[4096]);}
    /** {@link #idCells(dev.farfield.lod.ids.IdPalette)} into {@code out} (4096 entries), which is returned. */
    public int[] idCells(dev.farfield.lod.ids.IdPalette ids,int[] out){
        if(out.length!=4096)throw new IllegalArgumentException("A section has 4096 cells");
        blocks.fillIdCells(ids,blockLight,skyLight,out);
        return out;
    }
    public record PreparedNode(dev.farfield.lod.ids.IdNode node,int[] cells,int stateMask,boolean lightSame,int firstLight,long contentHash){
        public PreparedNode(dev.farfield.lod.ids.IdNode node,int[] cells,int stateMask,boolean lightSame,int firstLight){
            this(node,cells,stateMask,lightSame,firstLight,0L);
        }
    }
    /** Builds an immutable IdNode directly from block/light sections plus cells only when coarse propagation reads them. */
    public PreparedNode toPreparedNode(dev.farfield.lod.ids.IdPalette ids){
        return blocks.toPreparedNode(ids,blockLight,skyLight);
    }
    /** Builds an immutable IdNode using caller-provided 4096-cell scratch for transient hashing/L1 reduction. */
    public PreparedNode toPreparedNode(dev.farfield.lod.ids.IdPalette ids,int[] scratchCells){
        return blocks.toPreparedNode(ids,blockLight,skyLight,scratchCells);
    }
    /** Direct path: the 64 noise biomes (quart x fastest, then z, then y) as IDs; -1 where unknown. */
    public int[] noiseBiomeIds(dev.farfield.lod.ids.IdPalette ids){
        int[] out=new int[64];
        if(uniformBiome){Arrays.fill(out,biomes[0]==null?-1:ids.biome(biomes[0]));return out;}
        String last=null;int lastId=-1;
        for(int i=0;i<64;i++){
            String b=biomes[i];
            if(b==null)out[i]=-1;
            else if(b==last)out[i]=lastId;
            else{last=b;lastId=ids.biome(b);out[i]=lastId;}
        }
        return out;
    }
    /** Compact noise biome IDs (length 1 when uniform, else 64). */
    public int[] compactNoiseBiomeIds(dev.farfield.lod.ids.IdPalette ids){
        return uniformBiome?new int[]{biomes[0]==null?-1:ids.biome(biomes[0])}:noiseBiomeIds(ids);
    }
    private volatile byte knownAir;
    /** Positive proof from all 4096 authoritative cells; unused palette entries are harmless. */
    public boolean hasKnownAirCore(){
        byte cached=knownAir;if(cached!=0)return cached==1;
        if(blocks.allPaletteAir()){knownAir=1;return true;}
        if(blocks.uniform()){knownAir=2;return false;}
        for(int y=0;y<16;y++)for(int z=0;z<16;z++)for(int x=0;x<16;x++)
            if(!air(blocks.state(x,y,z))){knownAir=2;return false;}
        knownAir=1;return true;
    }
    /** True when both light sections are uniform at the default unknown-air light (block=0, sky=15 or 0). */
    public boolean hasDefaultAirLight(boolean sky){
        return blockLight.uniformNibbleValue()==0&&skyLight.uniformNibbleValue()==(sky?15:0);
    }
    private static boolean air(String state){return "minecraft:air".equals(state)||"minecraft:cave_air".equals(state)||"minecraft:void_air".equals(state);}
    /** At least one non-air block in the core. */
    public boolean hasBlocks(){
        String last=null;
        for(int y=0;y<16;y++)for(int z=0;z<16;z++)for(int x=0;x<16;x++){
            String state=blocks.state(x,y,z);if(state==last)continue;last=state;
            if(state!=null&&!state.equals("minecraft:air")&&!state.equals("minecraft:cave_air")&&!state.equals("minecraft:void_air"))return true;
        }
        return false;
    }
    public LodNodeKey key(){return key;}
    public boolean dimensionMatches(int minY,int height,boolean sky){return this.minY==minY&&this.height==height&&this.sky==sky;}
    public long estimatedBytes(){return bytes;}
    public void write(java.io.DataOutput out)throws java.io.IOException{
        out.writeInt(key.x());out.writeInt(key.y());out.writeInt(key.z());out.writeInt(minY);out.writeInt(height);out.writeBoolean(sky);out.writeLong(seed);
        blocks.write(out);blockLight.write(out);skyLight.write(out);
        var names=new LinkedHashMap<String,Integer>();for(var biome:biomes)if(biome!=null)names.computeIfAbsent(biome,k->names.size());
        out.writeByte(names.size());for(var name:names.keySet())out.writeUTF(name);
        for(var biome:biomes)out.writeByte(biome==null?255:names.get(biome));
    }
    public static CoreSectionSource read(java.io.DataInput in,boolean legacyBiomes)throws java.io.IOException{
        var key=new LodNodeKey(0,in.readInt(),in.readInt(),in.readInt());int min=in.readInt(),height=in.readInt();boolean sky=in.readBoolean();long seed=in.readLong();
        var block=CapturedNeighborhood.BlockSection.read(in);var bl=CapturedNeighborhood.LightSection.read(in);var sl=CapturedNeighborhood.LightSection.read(in);
        var biomes=new String[64];
        if(legacyBiomes){for(int i=0;i<64;i++)if(in.readBoolean())biomes[i]=in.readUTF();}
        else{
            int count=in.readUnsignedByte();if(count>64)throw new java.io.IOException("Invalid native biome palette");
            var names=new String[count];for(int i=0;i<count;i++)names[i]=in.readUTF();
            for(int i=0;i<64;i++){int id=in.readUnsignedByte();if(id!=255){if(id>=count)throw new java.io.IOException("Invalid native biome index");biomes[i]=names[id];}}
        }
        try{if(height<16||height>4096||(height&15)!=0||(min&15)!=0||(long)min+height>(long)Integer.MAX_VALUE+1)throw new IllegalArgumentException("Invalid dimension");return new CoreSectionSource(key,min,height,sky,seed,block,bl,sl,biomes);}
        catch(IllegalArgumentException error){throw new java.io.IOException("Invalid native section",error);}
    }
    public boolean same(CoreSectionSource other){
        return key.equals(other.key)&&minY==other.minY&&height==other.height&&sky==other.sky&&seed==other.seed
                &&blocks.same(other.blocks)&&blockLight.same(other.blockLight)&&skyLight.same(other.skyLight)&&Arrays.equals(biomes,other.biomes);
    }
    /** Fast non-cryptographic 64-bit content hash covering every state, light and biome field. */
    long fastContentHash(){
        long h=key.hashCode()*0x9E3779B97F4A7C15L;
        h=(h^minY)*0xBF58476D1CE4E5B9L^(height*(sky?0x94D049BB133111EBL:0xD6E8FEB86659FD93L))^seed;
        h^=blocks.fastHash();h*=0xBF58476D1CE4E5B9L;h^=h>>>31;
        h^=blockLight.fastHash();h*=0x94D049BB133111EBL;h^=h>>>31;
        h^=skyLight.fastHash();h*=0xBF58476D1CE4E5B9L;h^=h>>>31;
        if(uniformBiome){String b=biomes[0];h^=(b==null?0:b.hashCode());h*=0x94D049BB133111EBL;h^=h>>>31;}
        else for(String b:biomes){h^=(b==null?0:b.hashCode());h*=0x94D049BB133111EBL;h^=h>>>31;}
        return h^(h>>>31);
    }
    /** Includes last accepted neighbors after vanilla unload; absent input stays unknown. */
    public CapturedNeighborhood captureNeighborhood(Map<LodNodeKey,? extends CoreSectionSource> sources,FactsAssembler.PageBatch pages){
        var nearby=new CoreSectionSource[27];
        var b=new CapturedNeighborhood.BlockSection[27];
        var bl=new CapturedNeighborhood.LightSection[27];var sl=new CapturedNeighborhood.LightSection[27];
        for(int y=-1;y<=1;y++)for(int z=-1;z<=1;z++)for(int x=-1;x<=1;x++){
            var core=sources.get(new LodNodeKey(0,key.x()+x,key.y()+y,key.z()+z));
            if(core==null)continue;
            if(core.minY!=minY||core.height!=height||core.sky!=sky||core.seed!=seed)throw new IllegalArgumentException("Mixed native world");
            int i=x+1+(z+1)*3+(y+1)*9;nearby[i]=core;b[i]=core.blocks;bl[i]=core.blockLight;sl[i]=core.skyLight;
        }
        var noise=new String[1000];int qx=key.x()*4-3,qy=key.y()*4-3,qz=key.z()*4-3;
        for(int y=0;y<10;y++)for(int z=0;z<10;z++)for(int x=0;x<10;x++){
            int wy=Math.clamp(qy+y,minY>>2,(int)(((long)minY+height-1)>>2)),wx=qx+x,wz=qz+z;
            var core=INDEXED_BIOME_NEIGHBORHOOD?nearby[((wx>>2)-key.x()+1)+((wz>>2)-key.z()+1)*3+((wy>>2)-key.y()+1)*9]
                    :sources.get(new LodNodeKey(0,wx>>2,wy>>2,wz>>2));
            if(core!=null)noise[x+z*10+y*100]=core.biomes[(wx&3)+(wz&3)*4+(wy&3)*16];
        }
        return new CapturedNeighborhood(key,minY,height,sky,seed,b,bl,sl,noise,pages);
    }
}
