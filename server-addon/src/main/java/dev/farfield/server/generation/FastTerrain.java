package dev.farfield.server.generation;

import dev.farfield.server.protocol.NativeColumn;
import java.util.*;
import java.util.random.RandomGenerator;
import net.minecraft.commands.arguments.blocks.BlockStateParser;
import net.minecraft.core.Holder;
import net.minecraft.core.QuartPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeManager;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ProtoChunk;
import net.minecraft.world.level.chunk.UpgradeData;
import net.minecraft.world.level.levelgen.*;
import net.minecraft.world.level.levelgen.blending.Blender;
import net.minecraft.world.level.levelgen.densityfunction.DensityVolume;
import net.minecraft.world.level.levelgen.densityfunction.SamplerContext;

/**
 * A surface estimate of one column from the world's own generator (farfield.server.fastTerrain): biomes, noise and
 * surface rules in a temporary proto chunk, look-alike trees by biome, and sky light straight down each column.
 * No tickets, structures, carvers, vanilla features, lighting engine or region files; real chunks replace it.
 */
final class FastTerrain {
    private FastTerrain(){}
    /**
     * Noise is evaluated only in a band around the preliminary surface; rock fills below it and air stays above. A
     * column whose terrain leaves the band (a peak above it, a sea or ravine floor below it) is redone at full height.
     */
    private static final boolean BAND=Boolean.parseBoolean(System.getProperty("farfield.server.fastTerrainBand","true"));
    static final java.util.concurrent.atomic.AtomicLong BAND_FALLBACKS=new java.util.concurrent.atomic.AtomicLong();
    static boolean supported(ServerLevel level){return level.getChunkSource().getGenerator() instanceof NoiseBasedChunkGenerator;}

    /** Any worker thread: reads only the generator, the random state and registries, never the world's chunks. */
    static NativeColumn generate(ServerLevel level,int x,int z,boolean trees){
        var generator=(NoiseBasedChunkGenerator)level.getChunkSource().getGenerator();
        var settings=generator.generatorSettings().value();var random=level.getChunkSource().randomState();
        var pos=new ChunkPos(x,z);
        var chunk=new ProtoChunk(pos,UpgradeData.EMPTY,level,level.palettedContainerFactory(),null);
        // vanilla createBiomes, without blending: nothing old borders a temporary chunk
        var pool=random.acquireDensityBufferPool();
        try{
            var sampler=random.createClimateSampler(SamplerContext.builder().enableCaches().useBufferArena(pool).build());
            chunk.fillBiomesFromNoise(generator.getBiomeSource().createResolverForChunk(sampler,QuartPos.fromBlock(pos.getMinBlockX()),
                    QuartPos.fromBlock(chunk.getMinY()),QuartPos.fromBlock(pos.getMinBlockZ()),4,QuartPos.fromBlock(chunk.getHeight()),4));
        }finally{random.releaseDensityBufferPool(pool);}
        var noise=settings.noiseSettings().clampToHeightAccessor(chunk.getHeightAccessorForGeneration());
        if(noise.height()>0){
            int bottom=noise.minY(),top=noise.minY()+noise.height();
            int[] band=BAND?band(random,settings,pos,bottom,top):null;ProtoChunk filled=null;
            if(band!=null){
                var trial=new ProtoChunk(pos,UpgradeData.EMPTY,level,level.palettedContainerFactory(),null);copyBiomes(chunk,trial);
                if(terrain(level,generator,settings,random,trial,band[0],band[1],true))filled=trial;else BAND_FALLBACKS.incrementAndGet();
            }
            if(filled==null){terrain(level,generator,settings,random,chunk,bottom,top,false);filled=chunk;}
            chunk=filled;
        }
        if(trees)plantTrees(chunk,level.getSeed());
        return column(level,chunk);
    }

    /** [low, high) block range around the preliminary surface of the chunk, cell aligned; null when it would not help. */
    private static int[] band(RandomState random,NoiseGeneratorSettings settings,ChunkPos pos,int bottom,int top){
        var surface=settings.aquifers().map(Aquifer.Config::surfaceLevel).orElse(null);if(surface==null)return null;
        var samplers=random.samplersWithContext(SamplerContext.builder().build());
        int low=Integer.MAX_VALUE,high=Integer.MIN_VALUE;
        for(int dz=0;dz<=16;dz+=8)for(int dx=0;dx<=16;dx+=8){
            int level=(int)Math.floor(samplers.sampleValue(surface,pos.getMinBlockX()+Math.min(dx,15),0,pos.getMinBlockZ()+Math.min(dz,15)));
            low=Math.min(low,level);high=Math.max(high,level);
        }
        low=Math.max(bottom,Math.floorDiv(low-16,8)*8);high=Math.min(top,Math.ceilDiv(Math.max(high+40,settings.seaLevel()+8),8)*8);
        return high-low>=(top-bottom)*3/4?null:new int[]{low,high};
    }
    private static void copyBiomes(ProtoChunk from,ProtoChunk to){
        to.fillBiomesFromNoise((quartX,quartY,quartZ)->from.getSection(from.getSectionIndex(QuartPos.toBlock(quartY))).getNoiseBiome(quartX&3,quartY&3,quartZ&3));
    }
    /**
     * Noise and surface rules for blocks [low, high). A band must hold every column's surface strictly inside it on
     * solid ground, else false before any surface work; rock then fills below it, after the rules walked it as air.
     */
    private static boolean terrain(ServerLevel level,NoiseBasedChunkGenerator generator,NoiseGeneratorSettings settings,RandomState random,
                                   ProtoChunk chunk,int low,int high,boolean band){
        var pos=chunk.getPos();var volume=new DensityVolume(16,high-low,16,pos.getMinBlockX(),low,pos.getMinBlockZ());
        // No beardifier: structure starts would be read from the live world off its owner thread.
        try(var noiseChunk=new NoiseChunk(random,null,settings,fluids(settings),Blender.empty(),volume)){
            fill(noiseChunk,chunk,settings);
            if(band)for(int z=0;z<16;z++)for(int x=0;x<16;x++){
                if(!chunk.getSection(chunk.getSectionIndex(high-1)).getBlockState(x,(high-1)&15,z).isAir())return false;
                var floor=chunk.getSection(chunk.getSectionIndex(low)).getBlockState(x,low&15,z);
                if(floor.isAir()||!floor.getFluidState().isEmpty())return false;
            }
            var biomes=new HashSet<Holder<Biome>>();chunk.collectBiomesInPalette(biomes);
            random.surfaceSystem().buildSurface(random,new BiomeManager(generator.getBiomeSource().createCachingResolver(random),BiomeManager.obfuscateSeed(level.getSeed())),
                    new WorldGenerationContext(generator,chunk.getHeightAccessorForGeneration()),chunk,noiseChunk,settings.materialRule().value(),biomes);
        }
        if(band)fillBelow(chunk,low,settings.defaultBlock());
        return true;
    }
    private static void fillBelow(ProtoChunk chunk,int low,BlockState rock){
        for(int y=chunk.getMinY();y<low;y++){var section=chunk.getSection(chunk.getSectionIndex(y));
            for(int z=0;z<16;z++)for(int x=0;x<16;x++)section.setBlockState(x,y&15,z,rock,false);}
    }
    /** vanilla's private doFill: final density and aquifer for every block of the volume. */
    private static void fill(NoiseChunk noiseChunk,ProtoChunk chunk,NoiseGeneratorSettings settings){
        var oceanFloor=chunk.getOrCreateHeightmapUnprimed(Heightmap.Types.OCEAN_FLOOR_WG);
        var surface=chunk.getOrCreateHeightmapUnprimed(Heightmap.Types.WORLD_SURFACE_WG);
        var aquifer=noiseChunk.aquifer();var volume=noiseChunk.volume();var fallback=settings.defaultBlock();
        try(var density=noiseChunk.cachingSamplers().get(settings.noiseRouter().finalDensity()).sampleVolume(volume)){
            for(int z=0;z<volume.sizeZ();z++){int blockZ=volume.blockZ(z);
                for(int x=0;x<volume.sizeX();x++){int blockX=volume.blockX(x);
                    for(int y=volume.sizeY()-1;y>=0;y--){
                        int blockY=volume.blockY(y);
                        var state=aquifer.computeSubstance(blockX,blockY,blockZ,density.get(volume.indexUnchecked(x,y,z)));
                        if(state==null)state=fallback;
                        if(state.isAir())continue;
                        chunk.getSection(chunk.getSectionIndex(blockY)).setBlockState(x,blockY&15,z,state,false);
                        oceanFloor.update(x,blockY,z,state);surface.update(x,blockY,z,state);
                    }
                }
            }
        }
    }
    /** vanilla's global fluid picker, which the generator keeps private. */
    private static Aquifer.FluidPicker fluids(NoiseGeneratorSettings settings){
        var lava=new Aquifer.FluidStatus(-54,Blocks.LAVA.defaultBlockState());var sea=new Aquifer.FluidStatus(settings.seaLevel(),settings.defaultFluid());
        int lavaBelow=Math.min(-54,settings.seaLevel());
        return (x,y,z)->y<lavaBelow?lava:sea;
    }

    /** Native sections with light: sky light falls straight down, losing each block's dampening; block light is emission. */
    private static NativeColumn column(ServerLevel level,ProtoChunk chunk){
        int minY=level.getMinY(),height=level.getHeight(),count=height/16;boolean sky=level.dimensionType().hasSkyLight();
        String[][] states=new String[count][4096],biomes=new String[count][64];byte[][] sun=sky?new byte[count][2048]:null,light=new byte[count][];
        var names=new IdentityHashMap<BlockState,String>();var biomeNames=new HashMap<Holder<Biome>,String>();
        for(int z=0;z<16;z++)for(int x=0;x<16;x++){
            int sunlight=15;
            for(int s=count-1;s>=0;s--){var section=chunk.getSection(s);
                for(int y=15;y>=0;y--){
                    var state=section.getBlockState(x,y,z);int at=x+z*16+y*256;
                    states[s][at]=names.computeIfAbsent(state,BlockStateParser::serialize);
                    if(sky){sunlight=Math.max(0,sunlight-state.getLightDampening());nibble(sun[s],at,sunlight);}
                    int emission=state.getLightEmission();
                    if(emission>0){if(light[s]==null)light[s]=new byte[2048];nibble(light[s],at,emission);}
                }
            }
        }
        var sections=new HashMap<Integer,NativeColumn.Section>();
        for(int s=0;s<count;s++){
            var section=chunk.getSection(s);
            for(int i=0;i<64;i++)biomes[s][i]=biomeNames.computeIfAbsent(section.getNoiseBiome(i&3,i>>4,(i>>2)&3),
                    biome->biome.unwrapKey().orElseThrow().identifier().toString());
            sections.put(minY/16+s,NativeColumn.Section.dense(states[s],biomes[s],light[s],sky?sun[s]:null));
        }
        return new NativeColumn(chunk.getPos().x(),chunk.getPos().z(),minY,height,sky,sections);
    }
    private static void nibble(byte[] bytes,int at,int value){int shift=(at&1)*4;bytes[at>>1]=(byte)((bytes[at>>1]&~(15<<shift))|value<<shift);}

    // ---- look-alike trees: the biome's species at roughly its density, in random spots inside the chunk ----
    private enum Shape{ROUND,CONE,TALL,FLAT,WIDE}
    private record Kind(Block log,Block leaves,Shape shape,int minHeight,int maxHeight,double perChunk){}
    private static Kind kind(String biome){
        if(biome.contains("dark_forest"))return new Kind(Blocks.DARK_OAK_LOG,Blocks.DARK_OAK_LEAVES,Shape.WIDE,6,8,14);
        if(biome.contains("birch"))return new Kind(Blocks.BIRCH_LOG,Blocks.BIRCH_LEAVES,Shape.ROUND,5,7,9);
        if(biome.contains("old_growth_spruce")||biome.contains("old_growth_pine"))return new Kind(Blocks.SPRUCE_LOG,Blocks.SPRUCE_LEAVES,Shape.CONE,12,20,7);
        if(biome.contains("taiga")||biome.contains("grove"))return new Kind(Blocks.SPRUCE_LOG,Blocks.SPRUCE_LEAVES,Shape.CONE,6,10,8);
        if(biome.contains("bamboo_jungle"))return new Kind(Blocks.JUNGLE_LOG,Blocks.JUNGLE_LEAVES,Shape.TALL,8,14,8);
        if(biome.contains("sparse_jungle"))return new Kind(Blocks.JUNGLE_LOG,Blocks.JUNGLE_LEAVES,Shape.TALL,6,12,2);
        if(biome.contains("jungle"))return new Kind(Blocks.JUNGLE_LOG,Blocks.JUNGLE_LEAVES,Shape.TALL,8,18,14);
        if(biome.contains("savanna"))return new Kind(Blocks.ACACIA_LOG,Blocks.ACACIA_LEAVES,Shape.FLAT,5,7,1.5);
        if(biome.contains("cherry"))return new Kind(Blocks.CHERRY_LOG,Blocks.CHERRY_LEAVES,Shape.ROUND,5,7,6);
        if(biome.contains("mangrove"))return new Kind(Blocks.MANGROVE_LOG,Blocks.MANGROVE_LEAVES,Shape.ROUND,5,8,10);
        if(biome.contains("swamp"))return new Kind(Blocks.OAK_LOG,Blocks.OAK_LEAVES,Shape.ROUND,5,7,2);
        if(biome.contains("wooded_badlands"))return new Kind(Blocks.OAK_LOG,Blocks.OAK_LEAVES,Shape.ROUND,4,6,4);
        if(biome.contains("forest"))return new Kind(Blocks.OAK_LOG,Blocks.OAK_LEAVES,Shape.ROUND,4,7,9);
        if(biome.contains("windswept_hills")||biome.contains("windswept_gravelly"))return new Kind(Blocks.SPRUCE_LOG,Blocks.SPRUCE_LEAVES,Shape.CONE,6,9,0.5);
        if(biome.contains("meadow"))return new Kind(Blocks.OAK_LOG,Blocks.OAK_LEAVES,Shape.ROUND,4,6,0.2);
        if(biome.contains("snowy_plains"))return new Kind(Blocks.SPRUCE_LOG,Blocks.SPRUCE_LEAVES,Shape.CONE,6,9,0.1);
        if(biome.contains("plains"))return new Kind(Blocks.OAK_LOG,Blocks.OAK_LEAVES,Shape.ROUND,4,6,0.15);
        return null;
    }
    private static void plantTrees(ProtoChunk chunk,long seed){
        var pos=chunk.getPos();
        RandomGenerator random=new SplittableRandom(seed^pos.x()*341873128712L^pos.z()*132897987541L);
        int centerTop=Math.clamp(chunk.getHeight(Heightmap.Types.WORLD_SURFACE_WG,8,8),chunk.getMinY(),chunk.getMaxY());
        // The section's own biomes: a proto chunk still at status EMPTY refuses biome queries.
        var biome=chunk.getSection(chunk.getSectionIndex(centerTop)).getNoiseBiome(2,(centerTop&15)>>2,2);
        var kind=kind(biome.unwrapKey().map(key->key.identifier().getPath()).orElse(""));
        if(kind==null)return;
        int count=(int)kind.perChunk()+(random.nextDouble()<kind.perChunk()%1?1:0);
        for(int tree=0;tree<count;tree++){
            int x=2+random.nextInt(12),z=2+random.nextInt(12),ground=chunk.getHeight(Heightmap.Types.WORLD_SURFACE_WG,x,z);
            var below=chunk.getBlockState(new net.minecraft.core.BlockPos(pos.getMinBlockX()+x,ground,pos.getMinBlockZ()+z));
            if(!below.is(net.minecraft.tags.BlockTags.DIRT)&&!below.is(Blocks.SNOW_BLOCK))continue;
            grow(chunk,kind,x,ground+1,z,kind.minHeight()+random.nextInt(kind.maxHeight()-kind.minHeight()+1),random);
        }
    }
    private static void grow(ProtoChunk chunk,Kind kind,int x,int base,int z,int height,RandomGenerator random){
        var log=kind.log().defaultBlockState();var leaves=kind.leaves().defaultBlockState();
        int top=base+height-1;
        switch(kind.shape()){
            case ROUND -> {for(int y=top-3;y<=top+1;y++){int r=y>=top?1:2;blob(chunk,leaves,x,y,z,r,y<top-1,random);}}
            case CONE -> {int r=1;for(int y=top+1;y>=base+2;y--){blob(chunk,leaves,x,y,z,r,false,random);r=r>=3||(top-y)%2==0?1:r+1;}}
            case TALL -> {for(int y=top-2;y<=top+1;y++)blob(chunk,leaves,x,y,z,y>top?2:3,true,random);}
            case FLAT -> {blob(chunk,leaves,x,top+1,z,3,true,random);blob(chunk,leaves,x,top+2,z,2,true,random);}
            case WIDE -> {for(int y=top-1;y<=top+1;y++)blob(chunk,leaves,x,y,z,y>top?2:3,true,random);
                for(int y=base;y<=top;y++)for(int dx=0;dx<2;dx++)for(int dz=0;dz<2;dz++)place(chunk,log,x+dx,y,z+dz,true);}
        }
        for(int y=base;y<=top;y++)place(chunk,log,x,y,z,true);
    }
    private static void blob(ProtoChunk chunk,BlockState leaves,int cx,int y,int cz,int r,boolean trimCorners,RandomGenerator random){
        for(int dx=-r;dx<=r;dx++)for(int dz=-r;dz<=r;dz++){
            if(Math.abs(dx)==r&&Math.abs(dz)==r&&(trimCorners||random.nextBoolean()))continue;
            place(chunk,leaves,cx+dx,y,cz+dz,false);
        }
    }
    /** Inside this chunk only, never replacing terrain: a temporary chunk cannot write into its neighbours. */
    private static void place(ProtoChunk chunk,BlockState state,int x,int y,int z,boolean replaceLeaves){
        if(x<0||x>15||z<0||z>15||y<chunk.getMinY()||y>chunk.getMaxY())return;
        var section=chunk.getSection(chunk.getSectionIndex(y));var old=section.getBlockState(x,y&15,z);
        if(old.isAir()||replaceLeaves&&old.is(net.minecraft.tags.BlockTags.LEAVES))section.setBlockState(x,y&15,z,state,false);
    }
}
