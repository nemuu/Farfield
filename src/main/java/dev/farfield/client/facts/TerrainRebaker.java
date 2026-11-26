package dev.farfield.client.facts;

import com.mojang.brigadier.exceptions.CommandSyntaxException;
import dev.farfield.client.ChunkCapture;
import dev.farfield.client.material.FrozenNativeModels;
import dev.farfield.client.material.MaterialResolver;
import dev.farfield.client.material.NativeDetailCapture;
import dev.farfield.lod.QuadMesh;
import dev.farfield.lod.VoxelTile;
import dev.farfield.lod.facts.WorldSectionFacts;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.function.Function;
import net.minecraft.client.Minecraft;
import net.minecraft.client.color.block.BlockColors;
import net.minecraft.client.color.block.BlockTintSource;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.block.BlockAndTintGetter;
import net.minecraft.client.renderer.block.FluidModel;
import net.minecraft.client.renderer.block.FluidRenderer;
import net.minecraft.client.renderer.block.FluidStateModelSet;
import net.minecraft.client.renderer.block.ModelBlockRenderer;
import net.minecraft.client.renderer.block.dispatch.BlockStateModel;
import net.minecraft.commands.arguments.blocks.BlockStateParser;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.Identifier;
import net.minecraft.world.level.CardinalLighting;
import net.minecraft.world.level.ColorResolver;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.RenderShape;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.lighting.LevelLightEngine;
import net.minecraft.world.level.material.Fluid;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.level.material.MapColor;
import net.neoforged.neoforge.client.fluid.FluidTintSources;

/** Resource-owner preparation followed by bounded, independent snapshot tessellation. */
public final class TerrainRebaker {
    /** Stratified 1/64 non-air cell observations; disabled in normal play. Samples are not whole-bake totals. */
    private static final boolean PROFILE_CELLS=Boolean.getBoolean("farfield.profileBakeCells");
    public static Map<String,Long> lightSampleStats(){return NumericBakeInput.lightSamples();}
    private final Map<String,BlockState> states=new HashMap<>();
    private final Map<String,Biome> biomes=new HashMap<>();
    private final CardinalLighting cardinal;
    private final int blend;
    private final boolean ambientOcclusion;
    private final Biome fallback;
    private final Function<String,Biome> biomeLookup;
    private Preparation preparing;
    /** One state key's resolution: the parsed state (null if unknown) and the states it adds, with the key each used. */
    private record KeyResolution(BlockState state,List<BlockState> added,List<String> addedKeys) {}
    /** Per-state resources a finished preparation resolved. {@code safe} matches the client backgroundSafe checks. */
    private record StateResources(MaterialResolver.CaptureTemplate template,List<BlockTintSource> tints,Fluid fluidType,FluidModel fluidModel,boolean safe) {}
    /** Immutable copy-on-write snapshot published by the client thread, read by bake workers (farfield.directBake). */
    private record Resources(long generation,Function<BlockState,BlockStateModel> models,Map<String,KeyResolution> keys,
                             Map<BlockState,StateResources> states,Map<String,Biome> biomes) {}
    private volatile Resources resources;
    private volatile int resourcesVersion;
    public boolean hasCurrentResources(){var r=resources;return r!=null&&r.generation==MaterialResolver.generation();}
    public int resourcesVersion(){return resourcesVersion;}
    private BakeRegistry numericRegistry;
    private synchronized BakeRegistry numericRegistry(long generation){
        if(numericRegistry==null||numericRegistry.generation!=generation)numericRegistry=new BakeRegistry(generation);
        return numericRegistry;
    }

    /** Scan cells and freeze native models on the bake worker instead of the client thread (default off). */
    public static final boolean OFFTHREAD_SCAN=dev.farfield.client.ExecutionDefaults.enabled("farfield.offthreadPrepare");
    /**
     * Light faces toward uncaptured neighbors with open sky instead of darkness (default off). Such a face is the cut
     * edge of known terrain: unlit it draws as a black wall until the neighbor arrives and the face is culled.
     */
    private static final boolean LIT_FRONTIER=Boolean.getBoolean("farfield.litFrontier");
    /**
     * Skip the 13 light lookups of an opaque, dark cell whose six known neighbours are opaque and dark too (default
     * off): no light reaches it, so its light and face lights are 0 either way. Most cells under the surface qualify.
     */
    private static final boolean ENCLOSED_DARK=Boolean.getBoolean("farfield.enclosedDark");
    private static final net.minecraft.core.Direction[] NEIGHBOURS=net.minecraft.core.Direction.values();
    /**
     * A section of one opaque, dark state with position-independent material, inside opaque and dark neighbours, is
     * filled directly (default off): every cell would capture the same material with light 0.
     */
    private static final boolean UNIFORM_SOLID=Boolean.getBoolean("farfield.uniformSolid");
    /** A fluid cell on the tile's top row marks the same fluid above it, so the mesher keeps no surface there (default on). */
    private static final boolean FLUID_SEAMS=Boolean.parseBoolean(System.getProperty("farfield.fluidSeams","true"));
    public static final java.util.concurrent.atomic.AtomicLong UNIFORM_SOLID_BAKES=new java.util.concurrent.atomic.AtomicLong();
    /** The worker scan exceeded the snapshot limit; prepare again on the client to take the compatibility path. */
    public static final class ClientPreparationRequired extends RuntimeException {
        ClientPreparationRequired(){super("Native model scan needs the client preparation path",null,false,false);}
    }
    /** Per potential quad in the bake work estimate; calibrated against measured bake allocation (farfield.calibratedBakeMemory, default off). */
    private static final long QUAD_WORK_BYTES=dev.farfield.client.ExecutionDefaults.enabled("farfield.calibratedBakeMemory")?128L:768L;
    /** Diagnostic nanoseconds per bake stage: setup, model scan, cell capture, native detail, tile assembly; and bake count. */
    private static final java.util.concurrent.atomic.AtomicLongArray BAKE_STAGE_NANOS=new java.util.concurrent.atomic.AtomicLongArray(6);
    public static final java.util.concurrent.atomic.LongAdder SHARED_MODEL_BAKES=new java.util.concurrent.atomic.LongAdder();
    /**
     * farfield.bakeCensus (default off): how many baked cells could be produced from
     * tables alone. Per bake: sections, visible cells, then cells that need CPU-only work: native detail geometry,
     * fluid, block-entity proxy, missing source, and position-dependent material capture (tint callbacks).
     */
    public static final boolean BAKE_CENSUS=Boolean.getBoolean("farfield.bakeCensus");
    private static final String[] CENSUS_NAMES={"bakes","sections","visible","detail","fluid","entityProxy","missing","positionDependent",
            "cpuCells","sectionsWithCpu","cpuCellsNoTint","sectionsWithCpuNoTint","detailBakes","uniformBakes","uniformSections"};
    private static final java.util.concurrent.atomic.AtomicLongArray CENSUS=new java.util.concurrent.atomic.AtomicLongArray(CENSUS_NAMES.length);
    public static Map<String,Long> bakeCensus(){var out=new java.util.LinkedHashMap<String,Long>();for(int i=0;i<CENSUS_NAMES.length;i++)out.put(CENSUS_NAMES[i],CENSUS.get(i));return out;}
    private static final byte CENSUS_VISIBLE=1,CENSUS_FLUID=2,CENSUS_ENTITY=4,CENSUS_MISSING=8,CENSUS_POSITION=16;
    private static void census(byte[] flags,VoxelTile tile,int sections,boolean detail){
        long visible=0,detailed=0,fluid=0,entity=0,missing=0,position=0,cpu=0,cpuNoTint=0,withCpu=0,withCpuNoTint=0;
        for(int section=0;section<sections;section++){
            long sectionCpu=0,sectionCpuNoTint=0;
            for(int i=section*4096;i<section*4096+4096;i++){
                int f=flags[i];if(f==0)continue;
                boolean isDetail=tile.isDetailedCell(i);
                if((f&CENSUS_VISIBLE)!=0)visible++;
                if(isDetail)detailed++;if((f&CENSUS_FLUID)!=0)fluid++;if((f&CENSUS_ENTITY)!=0)entity++;if((f&CENSUS_MISSING)!=0)missing++;if((f&CENSUS_POSITION)!=0)position++;
                boolean hard=isDetail||(f&(CENSUS_FLUID|CENSUS_ENTITY|CENSUS_MISSING))!=0;
                if(hard||(f&CENSUS_POSITION)!=0)sectionCpu++;if(hard)sectionCpuNoTint++;
            }
            cpu+=sectionCpu;cpuNoTint+=sectionCpuNoTint;if(sectionCpu>0)withCpu++;if(sectionCpuNoTint>0)withCpuNoTint++;
        }
        long[] add={1,sections,visible,detailed,fluid,entity,missing,position,cpu,withCpu,cpuNoTint,withCpuNoTint,detail?1:0};
        for(int i=0;i<add.length;i++)CENSUS.addAndGet(i,add[i]);
    }
    /**
     * Exact bake shortcuts (default on; both keep the tile byte-identical):
     * farfield.fluidNumericLight takes fluid face lights from the numeric light window, as solid cells already do;
     * farfield.tintPlaneReuse keeps a resolver's tint integral across Y layers whose biome IDs are identical;
     * farfield.tintCorePlane sizes that integral to the core plus the blend radius instead of a fixed 32x32 plane.
     * farfield.bakeDiff=N re-bakes every Nth numeric bake without them and counts byte differences.
     */
    private static final boolean FLUID_NUMERIC_LIGHT=Boolean.parseBoolean(System.getProperty("farfield.fluidNumericLight","true"));
    private static final boolean TINT_PLANE_REUSE=Boolean.parseBoolean(System.getProperty("farfield.tintPlaneReuse","true"));
    private static final boolean TINT_CORE_PLANE=Boolean.parseBoolean(System.getProperty("farfield.tintCorePlane","true"));
    /**
     * farfield.bakeStateTable (default on; the GPU-bake design's state table, 6.1): per-state constants of the cell loop
     * are read once per state per bake instead of once per cell. Values reached through block hooks a block class can
     * override (light emission, map colour) and the collision shape of dynamic-shape blocks stay per cell.
     */
    private static final boolean STATE_TABLE=Boolean.parseBoolean(System.getProperty("farfield.bakeStateTable","true"));
    /** Per block class: bit 0, getLightEmission(state,level,pos) is NeoForge's default; bit 1, getMapColor(...) is. */
    private static final ClassValue<Integer> DEFAULT_HOOKS=new ClassValue<>(){
        @Override protected Integer computeValue(Class<?> type){
            int hooks=0;
            try{
                if(type.getMethod("getLightEmission",BlockState.class,net.minecraft.world.level.BlockGetter.class,BlockPos.class).getDeclaringClass()
                        ==net.neoforged.neoforge.common.extensions.IBlockExtension.class)hooks|=1;
                if(type.getMethod("getMapColor",BlockState.class,net.minecraft.world.level.BlockGetter.class,BlockPos.class,MapColor.class).getDeclaringClass()
                        ==net.neoforged.neoforge.common.extensions.IBlockExtension.class)hooks|=2;
            }catch(NoSuchMethodException|SecurityException ignored){}
            return hooks;
        }
    };
    /**
     * farfield.bakeKernel (default on): single-section numeric bakes run {@link BakeKernel} over the window first, the
     * GPU kernel's contract in Java; the cell loop then takes kernel cells as packed words and runs per cell only for the
     * rest. farfield.bakeDiff compares against the per-cell bake.
     */
    private static final boolean BAKE_KERNEL=Boolean.parseBoolean(System.getProperty("farfield.bakeKernel","true"));
    private static final java.util.concurrent.atomic.LongAdder GPU_KERNEL_BAKES=new java.util.concurrent.atomic.LongAdder();
    private static final java.util.concurrent.atomic.LongAdder KERNEL_BAKES=new java.util.concurrent.atomic.LongAdder(),KERNEL_CELLS=new java.util.concurrent.atomic.LongAdder(),
            KERNEL_CPU_CELLS=new java.util.concurrent.atomic.LongAdder();
    private static final int BAKE_DIFF=Integer.getInteger("farfield.bakeDiff",0);
    private static final java.util.concurrent.atomic.AtomicLong DIFF_SEQUENCE=new java.util.concurrent.atomic.AtomicLong();
    private static final java.util.concurrent.atomic.LongAdder TINT_PLANES_FILLED=new java.util.concurrent.atomic.LongAdder(),TINT_PLANES_REUSED=new java.util.concurrent.atomic.LongAdder(),
            DIFF_CHECKED=new java.util.concurrent.atomic.LongAdder(),DIFF_MISMATCHED=new java.util.concurrent.atomic.LongAdder(),DIFF_ERRORS=new java.util.concurrent.atomic.LongAdder();
    /**
     * farfield.exposureCensus=N (default 0, measurement only): every Nth kernel bake records how many
     * occupied and slow-path (non-kernel) cells have a visible face, and times the kernel run, the slow-path cells, the
     * kernel cell copies and a mesh of the finished tile.
     */
    private static final int EXPOSURE_CENSUS=Integer.getInteger("farfield.exposureCensus",0);
    private static final java.util.concurrent.atomic.AtomicLong CENSUS_SEQUENCE=new java.util.concurrent.atomic.AtomicLong();
    private static final String[] EXPOSURE_NAMES={"tiles","occupied","exposed","faces","cpuCells","cpuExposed","kernelRunNanos","cpuNanos","kernelCopyNanos",
            "meshNanos","quads","fluidTiles","fluidOccupied","fluidExposed","fluidFaces","fluidCpuExposed"};
    /** Per bake thread accumulation is folded under the lock; [5..7] are this bake's timings before folding. */
    private static final long[] EXPOSURE_TOTALS=new long[EXPOSURE_NAMES.length];
    private static final ThreadLocal<long[]> EXPOSURE_LOCAL=ThreadLocal.withInitial(()->new long[8]);
    private static void exposureCensus(VoxelTile tile,long[] cpuCells){
        long[] local=EXPOSURE_LOCAL.get();
        var solid=dev.farfield.lod.TileMesher.exposureCensus(tile,cpuCells);
        long[] fluid=tile.hasFluid()?dev.farfield.lod.TileMesher.exposureCensus(tile.fluid(),cpuCells):null;
        long started=System.nanoTime();var mesh=dev.farfield.lod.TileMesher.quads(tile);long meshNanos=System.nanoTime()-started;
        synchronized(EXPOSURE_TOTALS){
            EXPOSURE_TOTALS[0]++;for(int i=0;i<5;i++)EXPOSURE_TOTALS[1+i]+=solid[i];
            EXPOSURE_TOTALS[6]+=local[5];EXPOSURE_TOTALS[7]+=local[6];EXPOSURE_TOTALS[8]+=local[7];
            EXPOSURE_TOTALS[9]+=meshNanos;EXPOSURE_TOTALS[10]+=mesh.quadCount();
            if(fluid!=null){EXPOSURE_TOTALS[11]++;EXPOSURE_TOTALS[12]+=fluid[0];EXPOSURE_TOTALS[13]+=fluid[1];EXPOSURE_TOTALS[14]+=fluid[2];EXPOSURE_TOTALS[15]+=fluid[4];}
        }
        java.util.Arrays.fill(local,0);
        if(MESH_DUMP!=null)dumpTile(tile);
    }
    /**
     * farfield.idMeshDump=<file>: every 50th kernel bake, up to 3000, its 18³ numeric window, the
     * kernel table entries and material keys of the states in it, and the baked tile (encoded, with its materials'
     * empty-face masks) as the reference, for the offline ID mesher bench (IdMeshBench).
     */
    private static final String ID_MESH_DUMP=System.getProperty("farfield.idMeshDump");
    private static final java.util.concurrent.atomic.AtomicLong ID_MESH_SEQUENCE=new java.util.concurrent.atomic.AtomicLong();
    private static int idMeshDumped;private static java.io.DataOutputStream idMeshOut;
    private static synchronized void dumpIdMesh(long[] window,int[] entries,String[] keys,VoxelTile tile,int minY){
        if(idMeshDumped>=3000)return;
        try{
            if(idMeshOut==null)idMeshOut=new java.io.DataOutputStream(new java.io.BufferedOutputStream(new java.io.FileOutputStream(ID_MESH_DUMP)));
            var out=idMeshOut;out.writeInt(tile.chunkX());out.writeInt(tile.chunkZ());out.writeInt(minY);
            out.writeInt(window.length);for(long cell:window)out.writeLong(cell);
            var ids=new java.util.TreeSet<Integer>();for(long cell:window){int id=NumericBakeInput.block(cell);if(id>=0)ids.add(id);}
            out.writeInt(ids.size());
            for(int id:ids){
                out.writeInt(id);boolean known=id*BakeKernel.WORDS<entries.length;
                for(int w=0;w<BakeKernel.WORDS;w++)out.writeInt(known?entries[id*BakeKernel.WORDS+w]:0);
                int flags=known?entries[id*BakeKernel.WORDS]:0;int material=known?entries[id*BakeKernel.WORDS+3]&0xffff:0;
                out.writeUTF((flags&BakeKernel.KERNEL)!=0&&material<keys.length?keys[material]:"");
            }
            byte[] encoded=dev.farfield.lod.TileStorage.encode(tile);
            var meshKeys=dev.farfield.lod.TileMesher.meshKeys(tile);
            out.writeInt(encoded.length);out.write(encoded);
            out.writeInt(meshKeys.size());for(var key:meshKeys){out.writeUTF(key);out.writeInt(dev.farfield.lod.TileMesher.emptyFaceMask(key));}
            if(++idMeshDumped%500==0||idMeshDumped==3000)out.flush();
            if(idMeshDumped==3000){out.close();dev.farfield.FarField.LOGGER.info("FarField ID mesh dump complete: {}",ID_MESH_DUMP);}
        }catch(java.io.IOException failure){dev.farfield.FarField.LOGGER.warn("ID mesh dump failed",failure);idMeshDumped=3000;}
    }
    /** farfield.meshDump=<file> (with exposureCensus): the first 3000 census tiles, encoded, with their materials' empty-face masks, for offline mesher benches. */
    private static final String MESH_DUMP=System.getProperty("farfield.meshDump");
    private static int meshDumped;private static java.io.DataOutputStream meshDumpOut;
    private static synchronized void dumpTile(VoxelTile tile){
        if(meshDumped>=3000)return;
        try{
            if(meshDumpOut==null)meshDumpOut=new java.io.DataOutputStream(new java.io.BufferedOutputStream(new java.io.FileOutputStream(MESH_DUMP)));
            byte[] encoded=dev.farfield.lod.TileStorage.encode(tile);
            var keys=dev.farfield.lod.TileMesher.meshKeys(tile);
            meshDumpOut.writeInt(tile.chunkX());meshDumpOut.writeInt(tile.chunkZ());meshDumpOut.writeInt(encoded.length);meshDumpOut.write(encoded);
            meshDumpOut.writeInt(keys.size());for(var key:keys){meshDumpOut.writeUTF(key);meshDumpOut.writeInt(dev.farfield.lod.TileMesher.emptyFaceMask(key));}
            if(++meshDumped%500==0||meshDumped==3000)meshDumpOut.flush();
            if(meshDumped==3000){meshDumpOut.close();dev.farfield.FarField.LOGGER.info("FarField mesh dump complete: {}",MESH_DUMP);}
        }catch(java.io.IOException failure){dev.farfield.FarField.LOGGER.warn("Mesh dump failed",failure);meshDumped=3000;}
    }
    public static Map<String,Long> exposureStats(){
        var out=new java.util.LinkedHashMap<String,Long>();
        synchronized(EXPOSURE_TOTALS){for(int i=0;i<EXPOSURE_NAMES.length;i++)out.put(EXPOSURE_NAMES[i],EXPOSURE_TOTALS[i]);}
        return out;
    }
    public static Map<String,Long> bakeExactStats(){
        var out=new java.util.LinkedHashMap<String,Long>();out.putAll(NumericBakeInput.windowStats());
        out.put("kernelBakes",KERNEL_BAKES.sum());out.put("gpuKernelBakes",GPU_KERNEL_BAKES.sum());out.put("kernelCells",KERNEL_CELLS.sum());out.put("kernelCpuCells",KERNEL_CPU_CELLS.sum());out.putAll(WorldSectionFacts.deferredStats());
        out.put("tintPlanesFilled",TINT_PLANES_FILLED.sum());out.put("tintPlanesReused",TINT_PLANES_REUSED.sum());
        if(BAKE_DIFF>0){out.put("diffChecked",DIFF_CHECKED.sum());out.put("diffMismatched",DIFF_MISMATCHED.sum());out.put("diffErrors",DIFF_ERRORS.sum());}
        return out;
    }
    /**
     * Direct path: the ID pyramid class of a state key ({@link dev.farfield.lod.ids.IdPalette} flags), from the parsed
     * state alone so it works on any thread before the key was ever prepared. Visible states (and block-entity proxies)
     * are solid, states with a fluid are fluid, both for waterlogged blocks; invisible states without fluid are air.
     */
    public static int idClass(String key){
        BlockState state;
        try{state=BlockStateParser.parseForBlock(BuiltInRegistries.BLOCK,key,false).blockState();}
        catch(CommandSyntaxException|RuntimeException unknown){return dev.farfield.lod.ids.IdPalette.SOLID;}
        if(state.isAir())return dev.farfield.lod.ids.IdPalette.AIR;
        boolean entityProxy=state.hasBlockEntity()&&state.getRenderShape()==RenderShape.INVISIBLE;
        boolean visible=entityProxy||state.getRenderShape()!=RenderShape.INVISIBLE;
        int flags=(visible?dev.farfield.lod.ids.IdPalette.SOLID:0)|(state.getFluidState().isEmpty()?0:dev.farfield.lod.ids.IdPalette.FLUID);
        return flags==0?dev.farfield.lod.ids.IdPalette.AIR:flags;
    }
    /** A block position's biome key in the ID world (vanilla zoom over stored noise biomes), or null when unknown. */
    public interface IdBiomes{
        String biomeAt(int x,int y,int z);
        /**
         * The one biome every zoomed position in x0..x1, z0..z1 at height y must have, because every quart the zoom can
         * choose there holds it; null when they differ or are unknown (then each position is zoomed).
         */
        default String uniformAround(int x0,int x1,int y,int z0,int z1){return null;}
        /**
         * Palette biome IDs (negative unknown) of every position x0..x1, z0..z1 at height y into out[(x-x0)+(z-z0)*(x1-x0+1)],
         * each equal to {@link #biomeAt}'s; false when not supported (then {@link #biomeAt} is used per position).
         */
        default boolean biomeIdsAround(int x0,int x1,int y,int z0,int z1,int[] out){return false;}
        default String biomeName(int id){return null;}
        /** Fast appearance: the palette biome ID of the quart cell containing (x, y, z), unzoomed; MIN_VALUE when not supported. */
        default int quartBiomeId(int x,int y,int z){return Integer.MIN_VALUE;}
        /** Returns a worker-thread-bound view that avoids per-voxel ThreadLocal lookups during one tile build. */
        default IdBiomes bindThread(){return this;}
    }
    private static final java.util.concurrent.atomic.LongAdder ID_COARSE_FALLBACKS=new java.util.concurrent.atomic.LongAdder();
    static final java.util.concurrent.atomic.LongAdder BOUNDARY_COVERS=new java.util.concurrent.atomic.LongAdder();
    static final java.util.concurrent.atomic.LongAdder ID_COARSE_TILES=new java.util.concurrent.atomic.LongAdder(),ID_COARSE_MISSING=new java.util.concurrent.atomic.LongAdder(),
            ID_COARSE_TINTED=new java.util.concurrent.atomic.LongAdder(),ID_COARSE_NANOS=new java.util.concurrent.atomic.LongAdder();
    public static Map<String,Long> idCoarseStats(){
        return Map.of("boundaryCovers",BOUNDARY_COVERS.sum(),"idCoarseFallbacks",ID_COARSE_FALLBACKS.sum(),"idCoarseTiles",ID_COARSE_TILES.sum(),"idCoarseMissing",ID_COARSE_MISSING.sum(),"idCoarseTinted",ID_COARSE_TINTED.sum(),"idCoarseNanos",ID_COARSE_NANOS.sum());
    }
    /**
     * Direct coarse path (farfield.idCoarse): a coarse brick from the ID pyramid's
     * solid and fluid channel nodes, instead of merging baked children.
     * <ul>
     * <li>An occupied cell takes its representative state's map colour, material, layer and occlusion from the state's
     * capture template, and the cell's light (the maximum of its candidates).</li>
     * <li>A position-dependent material (biome tint) is captured at the cell's centre block, where the tint is vanilla's
     * blended tint over the biome blend radius ({@link IdBiomes} supplies zoomed biomes).</li>
     * <li>The fluid channel uses the state's fluid block. Unknown and empty cells stay empty. LOD errors are zero.</li>
     * </ul>
     * Null when resources are not published yet.
     */
    public VoxelTile coarseFromIds(dev.farfield.lod.hierarchy.LodNodeKey key,dev.farfield.lod.ids.IdNode solid,dev.farfield.lod.ids.IdNode fluid,
                                   dev.farfield.lod.ids.IdPalette palette,IdBiomes biomes,int minY,int height){
        return coarseFromIds(key,solid,fluid,palette,biomes,null,minY,height);
    }
    /** A same-level ID node of one channel (IdWorld.SOLID or FLUID), or null when absent. */
    @FunctionalInterface public interface IdNeighbours{
        dev.farfield.lod.ids.IdNode node(dev.farfield.lod.hierarchy.LodNodeKey key,int channel);
        default byte[] fluidDrops(dev.farfield.lod.hierarchy.LodNodeKey key){return null;}
    }
    /** Direct ID-to-QuadMesh result for coarse bricks when skipping VoxelTile assembly. */
    public record CoarseMeshResult(dev.farfield.lod.QuadMesh mesh,float lodError,boolean knownEmpty){}
    /** farfield.idCoarseDirectMesh (default on): mesh coarse bricks directly on Grid16 without building an intermediate VoxelTile. */
    public static final boolean ID_COARSE_DIRECT_MESH=!"false".equalsIgnoreCase(System.getProperty("farfield.idCoarseDirectMesh"));
    public static final boolean BINARY_MESHER=!"false".equalsIgnoreCase(System.getProperty("farfield.binaryMesher"));

    /**
     * Meshes a coarse ID brick directly via {@link dev.farfield.lod.TileMesher.Grid16} without constructing a
     * {@link VoxelTile}. Skips coarse corner light probing while preserving fluid top-surface drops;
     * returns null when inputs are incomplete or require fallback to {@link #coarseFromIds}.
     */
    public CoarseMeshResult meshCoarseIds(dev.farfield.lod.hierarchy.LodNodeKey key,dev.farfield.lod.ids.IdNode solid,dev.farfield.lod.ids.IdNode fluid,
                                          dev.farfield.lod.ids.IdPalette palette,IdBiomes biomes,IdNeighbours neighbours,int minY,int height,
                                          java.util.function.BooleanSupplier cancelled){
        var r=resources;if(r==null||key.level()<=0||!ID_COARSE_DIRECT_MESH||!ID_COARSE_FAST||!dev.farfield.lod.facts.FastAppearance.ENABLED)return null;
        int cellSize=1<<key.level();if(cellSize>128)return null;
        if(solid==null||fluid==null||unknownInside(key,solid,minY,height)||unknownInside(key,fluid,minY,height)){ID_COARSE_FALLBACKS.increment();return null;}
        long started=System.nanoTime();
        boolean noSolid=solid.onlyEmptyOrUnknown(dev.farfield.lod.ids.IdWorld.EMPTY_STATE);
        boolean noFluid=fluid==null||fluid.onlyEmptyOrUnknown(dev.farfield.lod.ids.IdWorld.EMPTY_STATE);
        if(noSolid&&noFluid){
            ID_COARSE_TILES.increment();ID_COARSE_FAST_TILES.increment();ID_COARSE_NANOS.add(System.nanoTime()-started);
            return new CoarseMeshResult(dev.farfield.lod.QuadMesh.empty(),0f,true);
        }
        var t=idBakeTable(r,palette);
        if((!noSolid&&!coarseReadyNode(t,r,solid))||(!noFluid&&!coarseReadyNode(t,r,fluid))){ID_COARSE_FAST_FALLBACKS.increment();return null;}
        int[] solidCells=noSolid?null:solid.cellsInto(ID_SOLID_CELLS.get()),fluidCells=noFluid?null:fluid.cellsInto(ID_CHANNEL_CELLS.get());
        if(biomes!=null)biomes=biomes.bindThread();
        int originX=key.x()*16*cellSize,originY=key.y()*16*cellSize,originZ=key.z()*16*cellSize;
        var v=t.view;
        byte[] fluidDrops=fluidCells==null||neighbours==null?null:neighbours.fluidDrops(key);
        if(BINARY_MESHER){
            var result=BinaryIdMesher.meshCoarse(key,solidCells,solidCells==null?null:around(key,neighbours,dev.farfield.lod.ids.IdWorld.SOLID),
                    fluidCells,fluidCells==null?null:around(key,neighbours,dev.farfield.lod.ids.IdWorld.FLUID),fluidDrops,
                    v,biomes,cellSize,originX,originY,originZ,(id,biome,fl)->idTinted(t,r,palette,id,biome,fl,key),cancelled);
            if(result==null)return null;
            ID_COARSE_TILES.increment();ID_COARSE_FAST_TILES.increment();ID_COARSE_NANOS.add(System.nanoTime()-started);
            return result;
        }
        var grid=ID_GRID.get();grid.reset(cellSize);
        boolean exposed=false;
        if(solidCells!=null){
            int status=fillCoarseGridChannel(grid,key,solidCells,around(key,neighbours,dev.farfield.lod.ids.IdWorld.SOLID),null,t,v,r,palette,biomes,false,cellSize,originX,originY,originZ,cancelled);
            if(status<0)return null;
            exposed|=(status&1)!=0;
        }
        if(fluidCells!=null){
            grid.setFluidDrops(fluidDrops);
            int status=fillCoarseGridChannel(grid,key,fluidCells,around(key,neighbours,dev.farfield.lod.ids.IdWorld.FLUID),fluidDrops,t,v,r,palette,biomes,true,cellSize,originX,originY,originZ,cancelled);
            if(status<0)return null;
            exposed|=(status&1)!=0;
        }
        if(cancelled!=null&&cancelled.getAsBoolean())return null;
        var mesh=cancelled==null?dev.farfield.lod.TileMesher.quadsFromGrid(grid):dev.farfield.lod.TileMesher.quadsFromGrid(grid,cancelled);
        ID_COARSE_TILES.increment();ID_COARSE_FAST_TILES.increment();ID_COARSE_NANOS.add(System.nanoTime()-started);
        float lodError=exposed?1.733f*(cellSize-1):0f;
        return new CoarseMeshResult(mesh,lodError,false);
    }

    private int fillCoarseGridChannel(dev.farfield.lod.TileMesher.Grid16 grid,dev.farfield.lod.hierarchy.LodNodeKey key,int[] cells,
                                      dev.farfield.lod.ids.IdNode[] around,byte[] fluidDrops,IdBakeTable t,IdBakeTable.View v,Resources r,
                                      dev.farfield.lod.ids.IdPalette palette,IdBiomes biomes,boolean fluid,int cellSize,
                                      int originX,int originY,int originZ,java.util.function.BooleanSupplier cancelled){
        int[] flags=v.flags(),color=fluid?v.fColor():v.color(),tint=fluid?v.fTint():v.tint(),layerOcc=fluid?v.fLayerOcc():v.layerOcc();
        String[] keys=fluid?v.fKey():v.key();
        int need=fluid?IdBakeTable.FLUID:IdBakeTable.SOLID,tinted=fluid?IdBakeTable.FLUID_TINTED:IdBakeTable.SOLID_TINTED;
        var scratch=ID_FAST_SCRATCH.get();
        int n=flags.length;int[] state=scratch.state;
        if(state.length<n*7){state=new int[n*7];scratch.state=state;}
        java.util.Arrays.fill(state,0,n,-1);
        java.util.Arrays.fill(state,n,2*n,Integer.MIN_VALUE);
        java.util.Arrays.fill(state,4*n,5*n,Integer.MIN_VALUE);
        int singleBiome=ID_FAST_SINGLE_TINT&&biomes!=null?biomes.quartBiomeId(originX+cellSize*8,originY+cellSize*8,originZ+cellSize*8):Integer.MIN_VALUE;
        int lastQx=Integer.MIN_VALUE,lastQy=Integer.MIN_VALUE,lastQz=Integer.MIN_VALUE,lastBiome=Integer.MIN_VALUE;
        boolean exposed=false;int tintedCount=0,missingCount=0,halfCell=cellSize>>1;
        final int empty=dev.farfield.lod.ids.IdWorld.EMPTY_STATE;
        for(int y=0;y<16;y++){
            if(cancelled!=null&&cancelled.getAsBoolean())return -2;
            int yGrid=y<<8;boolean interiorY=y>0&&y<15;
            for(int z=0;z<16;z++){
                int zGrid=yGrid|(z<<4);boolean interiorYZ=interiorY&&z>0&&z<15;
                for(int x=0;x<16;x++){
                    int i=zGrid|x,value=cells[i];
                    if(value==dev.farfield.lod.ids.IdNode.UNKNOWN||(value>>>8)==empty)continue;
                    int id=value>>>8,f=flags[id];
                    boolean interior=interiorYZ&&x>0&&x<15;
                    int wc=0,ec=0,dc=0,uc=0,nc=0,sc=0;
                    if(interior){
                        wc=cells[i-1];ec=cells[i+1];dc=cells[i-256];uc=cells[i+256];nc=cells[i-16];sc=cells[i+16];
                        if(!fluid&&(f&need)!=0&&(f&IdBakeTable.PROXY)==0){
                            int lo=layerOcc[id];
                            if((lo&3)!=2&&(wc|ec|dc|uc|nc|sc)>=0){
                                int wf=layerOcc[wc>>>8]>>>8,ef=layerOcc[ec>>>8]>>>8,
                                    df=layerOcc[dc>>>8]>>>8,uf=layerOcc[uc>>>8]>>>8,
                                    nf=layerOcc[nc>>>8]>>>8,sf=layerOcc[sc>>>8]>>>8;
                                if((wf&2)!=0&&(ef&1)!=0&&(df&8)!=0&&(uf&4)!=0&&(nf&32)!=0&&(sf&16)!=0){
                                    grid.setSolidOccluded(i,lo&255,(lo>>>8)&63);
                                    continue;
                                }
                            }
                        }
                    }
                    int c,mat,tn,lo;
                    if(!fluid&&(f&IdBakeTable.PROXY)!=0){c=color[id];mat=0;tn=-1;lo=0;}
                    else if((f&need)!=0){
                        c=color[id];lo=layerOcc[id];
                        if((f&tinted)!=0){
                            int biome;
                            if(ID_FAST_SINGLE_TINT&&singleBiome!=Integer.MIN_VALUE)biome=singleBiome;
                            else{
                                int bx=originX+x*cellSize+halfCell,by=originY+y*cellSize+halfCell,bz=originZ+z*cellSize+halfCell;
                                int qx=bx>>2,qy=by>>2,qz=bz>>2;
                                if(qx==lastQx&&qy==lastQy&&qz==lastQz)biome=lastBiome;
                                else{
                                    biome=biomes==null?Integer.MIN_VALUE:biomes.quartBiomeId(bx,by,bz);
                                    if(biome==Integer.MIN_VALUE){
                                        if(tintedCount>0)ID_COARSE_TINTED.add(tintedCount);
                                        if(missingCount>0)ID_COARSE_MISSING.add(missingCount);
                                        return -1;
                                    }
                                    lastQx=qx;lastQy=qy;lastQz=qz;lastBiome=biome;
                                }
                            }
                            if(state[n+id]==biome){
                                mat=state[2*n+id];tn=state[3*n+id];
                            }else if(state[4*n+id]==biome){
                                mat=state[5*n+id];tn=state[6*n+id];
                            }else{
                                var captured=idTinted(t,r,palette,id,biome,fluid,key);
                                mat=grid.bindMaterial(captured.key());tn=captured.tint();
                                state[4*n+id]=state[n+id];state[5*n+id]=state[2*n+id];state[6*n+id]=state[3*n+id];
                                state[n+id]=biome;state[2*n+id]=mat;state[3*n+id]=tn;
                            }
                            tintedCount++;
                        }else{mat=state[id];if(mat<0)state[id]=mat=grid.bindMaterial(keys[id]);tn=tint[id];}
                    }else{missingCount++;continue;}
                    int occ=(lo>>>8)&63;
                    if(FLUID_SEAMS&&fluid&&i>=3840&&around!=null&&around[3]!=null&&(fluidDrops==null||fluidDrops[i]==0)&&(around[3].cell(i&255)>>>8)==id)occ|=8;
                    int own=value&255;
                    if(!interior){
                        int zy=(z<<4)|yGrid,unk=dev.farfield.lod.ids.IdNode.UNKNOWN;
                        wc=x>0?cells[i-1]:around!=null&&around[0]!=null?around[0].cell(15|zy):unk;
                        ec=x<15?cells[i+1]:around!=null&&around[1]!=null?around[1].cell(zy):unk;
                        dc=y>0?cells[i-256]:around!=null&&around[2]!=null?around[2].cell(x|(z<<4)|(15<<8)):unk;
                        uc=y<15?cells[i+256]:around!=null&&around[3]!=null?around[3].cell(x|(z<<4)):unk;
                        nc=z>0?cells[i-16]:around!=null&&around[4]!=null?around[4].cell(x|(15<<4)|yGrid):unk;
                        sc=z<15?cells[i+16]:around!=null&&around[5]!=null?around[5].cell(x|yGrid):unk;
                    }
                    long facesLight=Integer.toUnsignedLong(faceLightByte(own,wc)|(faceLightByte(own,ec)<<8)|(faceLightByte(own,dc)<<16)|(faceLightByte(own,uc)<<24))
                            |((long)(faceLightByte(own,nc)|(faceLightByte(own,sc)<<8))<<32);
                    if(!exposed)exposed=(wc>>>8)==empty||(ec>>>8)==empty||(dc>>>8)==empty||(uc>>>8)==empty||(nc>>>8)==empty||(sc>>>8)==empty;
                    if(fluid)grid.setFluid(i,c,mat,tn,lo&255,occ,own,facesLight);
                    else grid.setSolid(i,c,mat,tn,lo&255,occ,own,facesLight);
                }
            }
        }
        if(tintedCount>0)ID_COARSE_TINTED.add(tintedCount);
        if(missingCount>0)ID_COARSE_MISSING.add(missingCount);
        return exposed?1:0;
    }

    /** As above; {@code neighbours} (nullable) supplies the six adjacent nodes so border faces take the adjacent cell's light. */
    public VoxelTile coarseFromIds(dev.farfield.lod.hierarchy.LodNodeKey key,dev.farfield.lod.ids.IdNode solid,dev.farfield.lod.ids.IdNode fluid,
                                   dev.farfield.lod.ids.IdPalette palette,IdBiomes biomes,IdNeighbours neighbours,int minY,int height){
        var r=resources;if(r==null||key.level()==0)return null;
        // Only a complete ID node replaces the merge: a missing node, or unknown cells (sources this pyramid has not seen,
        // such as sections stored by an earlier session), keep the merged parent.
        if(solid==null||fluid==null||unknownInside(key,solid,minY,height)||unknownInside(key,fluid,minY,height)){ID_COARSE_FALLBACKS.increment();return null;}
        if(biomes!=null)biomes=biomes.bindThread();
        if(ID_COARSE_FAST&&dev.farfield.lod.facts.FastAppearance.ENABLED){
            var fast=idTileFast(r,key,solid,fluid,palette,biomes,neighbours);
            if(fast!=null){
                if(ID_COARSE_PROBE>0&&ID_COARSE_PROBE_SEQ.incrementAndGet()%ID_COARSE_PROBE==0){
                    // Measurement only: the general path for the same brick, meshes compared.
                    var general=idTile(r,key,solid,fluid,palette,biomes,neighbours,minY,height);
                    var a=dev.farfield.lod.TileMesher.quads(general);var b=dev.farfield.lod.TileMesher.quads(fast);
                    ID_COARSE_PROBE_COUNTS[0].increment();if(a.contentHash()==b.contentHash())ID_COARSE_PROBE_COUNTS[1].increment();
                    if(a.quadCount()==b.quadCount())ID_COARSE_PROBE_COUNTS[2].increment();
                    ID_COARSE_PROBE_COUNTS[3].add(a.quadCount());ID_COARSE_PROBE_COUNTS[4].add(b.quadCount());
                    if(java.util.Arrays.equals(general.lodErrors(),fast.lodErrors()))ID_COARSE_PROBE_COUNTS[5].increment();
                }
                return fast;
            }
        }
        return idTile(r,key,solid,fluid,palette,biomes,neighbours,minY,height);
    }
    /** Direct fallback path for callers that already ruled out the fast coarse table. */
    public VoxelTile coarseFromIdsFallback(dev.farfield.lod.hierarchy.LodNodeKey key,dev.farfield.lod.ids.IdNode solid,dev.farfield.lod.ids.IdNode fluid,
                                           dev.farfield.lod.ids.IdPalette palette,IdBiomes biomes,IdNeighbours neighbours,int minY,int height){
        var r=resources;if(r==null||key.level()==0)return null;
        if(solid==null||fluid==null||unknownInside(key,solid,minY,height)||unknownInside(key,fluid,minY,height)){ID_COARSE_FALLBACKS.increment();return null;}
        if(biomes!=null)biomes=biomes.bindThread();
        return idTile(r,key,solid,fluid,palette,biomes,neighbours,minY,height);
    }
    /**
     * farfield.idCoarseFast (default on): with fast appearance, coarse ID bricks take each state's
     * appearance from the ID bake's table (one entry per palette ID) and tinted states one colour per (state, quart biome),
     * instead of resolving every cell through maps. Null (the general path runs) when a state is not in the table.
     */
    public static final boolean ID_COARSE_FAST=!"false".equalsIgnoreCase(System.getProperty("farfield.idCoarseFast"));
    /** Opt-in (default off, preserving exact-terrain-default): coarse bricks reuse one center-quart biome tint per block state. */
    public static final boolean ID_FAST_SINGLE_TINT=Boolean.getBoolean("farfield.idFastSingleTint");
    private static final java.util.concurrent.atomic.LongAdder ID_COARSE_FAST_TILES=new java.util.concurrent.atomic.LongAdder(),ID_COARSE_FAST_FALLBACKS=new java.util.concurrent.atomic.LongAdder();
    public static Map<String,Long> idCoarseFastStats(){return Map.of("idCoarseFastTiles",ID_COARSE_FAST_TILES.sum(),"idCoarseFastFallbacks",ID_COARSE_FAST_FALLBACKS.sum(),
            "probeSamples",ID_COARSE_PROBE_COUNTS[0].sum(),"probeSameHash",ID_COARSE_PROBE_COUNTS[1].sum(),"probeSameQuads",ID_COARSE_PROBE_COUNTS[2].sum(),
            "probeGeneralQuads",ID_COARSE_PROBE_COUNTS[3].sum(),"probeFastQuads",ID_COARSE_PROBE_COUNTS[4].sum(),"probeSameErrors",ID_COARSE_PROBE_COUNTS[5].sum());}
    /** farfield.idCoarseProbe=N: every Nth fast coarse brick is also built by the general path and the meshes compared. */
    private static final int ID_COARSE_PROBE=Integer.getInteger("farfield.idCoarseProbe",0);
    private static final java.util.concurrent.atomic.AtomicLong ID_COARSE_PROBE_SEQ=new java.util.concurrent.atomic.AtomicLong();
    private static final java.util.concurrent.atomic.LongAdder[] ID_COARSE_PROBE_COUNTS=java.util.stream.Stream.generate(java.util.concurrent.atomic.LongAdder::new).limit(6).toArray(java.util.concurrent.atomic.LongAdder[]::new);
    private VoxelTile idTileFast(Resources r,dev.farfield.lod.hierarchy.LodNodeKey key,dev.farfield.lod.ids.IdNode solid,dev.farfield.lod.ids.IdNode fluid,
                                 dev.farfield.lod.ids.IdPalette palette,IdBiomes biomes,IdNeighbours neighbours){
        long started=System.nanoTime();
        boolean noSolid=solid.onlyEmptyOrUnknown(dev.farfield.lod.ids.IdWorld.EMPTY_STATE);
        boolean noFluid=fluid==null||fluid.onlyEmptyOrUnknown(dev.farfield.lod.ids.IdWorld.EMPTY_STATE);
        int cellSize=1<<key.level(),originX=key.x()*16*cellSize,originY=key.y()*16*cellSize,originZ=key.z()*16*cellSize;
        if(noSolid&&noFluid){
            ID_COARSE_TILES.increment();ID_COARSE_FAST_TILES.increment();ID_COARSE_NANOS.add(System.nanoTime()-started);
            return VoxelTile.emptyBrick(key.originChunkX(),key.originChunkZ(),key.originBlockY(),cellSize);
        }
        var t=idBakeTable(r,palette);
        if((!noSolid&&!coarseReadyNode(t,r,solid))||(!noFluid&&!coarseReadyNode(t,r,fluid))){ID_COARSE_FAST_FALLBACKS.increment();return null;}
        int[] solidCells=noSolid?null:solid.cellsInto(ID_SOLID_CELLS.get()),fluidCells=noFluid?null:fluid.cellsInto(ID_CHANNEL_CELLS.get());
        var v=t.view;
        var solidTile=solidCells==null?null:idChannelFast(key,solidCells,around(key,neighbours,dev.farfield.lod.ids.IdWorld.SOLID),null,t,v,r,palette,biomes,false,cellSize,originX,originY,originZ);
        byte[] fluidDrops=fluidCells==null||neighbours==null?null:neighbours.fluidDrops(key);
        var fluidTile=fluidCells==null?null:idChannelFast(key,fluidCells,around(key,neighbours,dev.farfield.lod.ids.IdWorld.FLUID),fluidDrops,t,v,r,palette,biomes,true,cellSize,originX,originY,originZ);
        VoxelTile result=solidTile==null?VoxelTile.emptyBrick(key.originChunkX(),key.originChunkZ(),key.originBlockY(),cellSize):solidTile;
        if(fluidTile!=null){
            if(solidTile==null)result=idChannelEmpty(key,cellSize);
            result=result.withFluid(fluidTile);
        }
        ID_COARSE_TILES.increment();ID_COARSE_FAST_TILES.increment();ID_COARSE_NANOS.add(System.nanoTime()-started);
        return result;
    }
    /** Palette-level readiness check (O(palette.length) instead of O(4096) cells). */
    private static boolean coarseReadyNode(IdBakeTable t,Resources r,dev.farfield.lod.ids.IdNode node){
        if(t.seen!=r)t.refreshMissing(r);
        var v=t.view;int[] flags=v.flags();boolean filled=true;
        int palSize=node.paletteSize();
        for(int k=0;k<palSize;k++){
            int id=node.paletteState(k);
            if(id==dev.farfield.lod.ids.IdNode.UNKNOWN||id==dev.farfield.lod.ids.IdWorld.EMPTY_STATE)continue;
            int f=id<flags.length?(int)IdBakeTable.FLAG.getAcquire(flags,id):0;
            if(f==0){filled=false;break;}
            if((f&IdBakeTable.MISSING)!=0)return false;
        }
        if(filled)return true;
        synchronized(t){
            t.refreshMissing(r);
            for(int k=0;k<palSize;k++){
                int id=node.paletteState(k);
                if(id==dev.farfield.lod.ids.IdNode.UNKNOWN||id==dev.farfield.lod.ids.IdWorld.EMPTY_STATE)continue;
                if(id>=t.flags.length)t.grow(Math.max(id+1,t.flags.length*2));
                if(t.flags[id]==0)t.fill(id,r);
                if((t.flags[id]&IdBakeTable.MISSING)!=0)return false;
            }
        }
        return true;
    }
    /** Palette readiness: 0 ready, 1 deferred only on unwarmed states, 2 permanently missing in fast table. */
    private static int coarseReadiness(IdBakeTable t,Resources r,dev.farfield.lod.ids.IdNode node){
        if(t.seen!=r)t.refreshMissing(r);
        var v=t.view;int[] flags=v.flags();boolean filled=true,hasUnwarmed=false;
        int palSize=node.paletteSize();
        for(int k=0;k<palSize;k++){
            int id=node.paletteState(k);
            if(id==dev.farfield.lod.ids.IdNode.UNKNOWN||id==dev.farfield.lod.ids.IdWorld.EMPTY_STATE)continue;
            int f=id<flags.length?(int)IdBakeTable.FLAG.getAcquire(flags,id):0;
            if(f==0){filled=false;break;}
            if((f&IdBakeTable.MISSING)!=0){
                if((f&IdBakeTable.UNWARMED)==0)return 2;
                hasUnwarmed=true;
            }
        }
        if(filled)return hasUnwarmed?1:0;
        synchronized(t){
            t.refreshMissing(r);
            hasUnwarmed=false;
            for(int k=0;k<palSize;k++){
                int id=node.paletteState(k);
                if(id==dev.farfield.lod.ids.IdNode.UNKNOWN||id==dev.farfield.lod.ids.IdWorld.EMPTY_STATE)continue;
                if(id>=t.flags.length)t.grow(Math.max(id+1,t.flags.length*2));
                if(t.flags[id]==0)t.fill(id,r);
                int f=t.flags[id];
                if((f&IdBakeTable.MISSING)!=0){
                    if((f&IdBakeTable.UNWARMED)==0)return 2;
                    hasUnwarmed=true;
                }
            }
        }
        return hasUnwarmed?1:0;
    }
    private static void collectUnwarmedStates(IdBakeTable t,dev.farfield.lod.ids.IdNode node,List<String> out){
        if(node==null||out.size()>=16)return;
        int[] flags=t.view.flags();
        int palSize=node.paletteSize();
        for(int k=0;k<palSize&&out.size()<16;k++){
            int id=node.paletteState(k);
            if(id==dev.farfield.lod.ids.IdNode.UNKNOWN||id==dev.farfield.lod.ids.IdWorld.EMPTY_STATE)continue;
            int f=id<flags.length?(int)IdBakeTable.FLAG.getAcquire(flags,id):0;
            if((f&IdBakeTable.UNWARMED)!=0){
                String name=t.palette.stateName(id);
                if(name!=null&&!name.isEmpty()&&!name.equals("minecraft:air")&&!out.contains(name))out.add(name);
            }
        }
    }
    /** Every state in these cells has a table entry, none missing (unknown and empty cells aside); fills under the lock when needed. */
    private static boolean coarseReady(IdBakeTable t,Resources r,int[] cells){
        if(t.seen!=r)t.refreshMissing(r);
        var v=t.view;int[] flags=v.flags();boolean filled=true;
        int lastId=-1;
        for(int value:cells){
            int id=value>>>8;
            if(id==lastId||value==dev.farfield.lod.ids.IdNode.UNKNOWN||id==dev.farfield.lod.ids.IdWorld.EMPTY_STATE)continue;
            lastId=id;
            int f=id<flags.length?(int)IdBakeTable.FLAG.getAcquire(flags,id):0;
            if(f==0){filled=false;break;}
            if((f&IdBakeTable.MISSING)!=0)return false;
        }
        if(filled)return true;
        synchronized(t){
            t.refreshMissing(r);
            for(int value:cells){
                if(value==dev.farfield.lod.ids.IdNode.UNKNOWN||(value>>>8)==dev.farfield.lod.ids.IdWorld.EMPTY_STATE)continue;
                int id=value>>>8;if(id>=t.flags.length)t.grow(Math.max(id+1,t.flags.length*2));
                if(t.flags[id]==0)t.fill(id,r);
                if((t.flags[id]&IdBakeTable.MISSING)!=0)return false;
            }
        }
        return true;
    }
    private static final class FastChannelScratch {
        final long[] app=new long[4096],faces=new long[4096];
        final int[] meta=new int[4096],occupied=new int[4096];
        int[] state=new int[0];
    }
    private static final ThreadLocal<FastChannelScratch> ID_FAST_SCRATCH=ThreadLocal.withInitial(FastChannelScratch::new);
    private static final ThreadLocal<int[]> ID_SOLID_CELLS=ThreadLocal.withInitial(()->new int[4096]);
    static int faceLightByte(int own,int value){
        return value==dev.farfield.lod.ids.IdNode.UNKNOWN?own:Math.max(own&15,value&15)|Math.max(own>>>4,(value>>>4)&15)<<4;
    }
    /** One channel of a coarse ID brick from the table: the same cells as idChannel, appearance per state (tint per quart biome). */
    private VoxelTile idChannelFast(dev.farfield.lod.hierarchy.LodNodeKey key,int[] cells,dev.farfield.lod.ids.IdNode[] around,byte[] fluidDrops,IdBakeTable t,IdBakeTable.View v,Resources r,
                                    dev.farfield.lod.ids.IdPalette palette,IdBiomes biomes,boolean fluid,int cellSize,int originX,int originY,int originZ){
        int[] flags=v.flags(),color=fluid?v.fColor():v.color(),tint=fluid?v.fTint():v.tint(),layerOcc=fluid?v.fLayerOcc():v.layerOcc();String[] keys=fluid?v.fKey():v.key();
        int need=fluid?IdBakeTable.FLUID:IdBakeTable.SOLID,tinted=fluid?IdBakeTable.FLUID_TINTED:IdBakeTable.SOLID_TINTED;
        var scratch=ID_FAST_SCRATCH.get();
        long[] app=scratch.app,faces=scratch.faces;int[] meta=scratch.meta,occupied=scratch.occupied;
        // Per state: [0,n) local key of a constant state; [n,4n) slot 0 (biome, key, tint); [4n,7n) slot 1 (biome, key, tint).
        int n=flags.length;int[] state=scratch.state;
        if(state.length<n*7){state=new int[n*7];scratch.state=state;}
        java.util.Arrays.fill(state,0,n,-1);
        java.util.Arrays.fill(state,n,2*n,Integer.MIN_VALUE);
        java.util.Arrays.fill(state,4*n,5*n,Integer.MIN_VALUE);
        int singleBiome=ID_FAST_SINGLE_TINT?biomes.quartBiomeId(originX+cellSize*8,originY+cellSize*8,originZ+cellSize*8):Integer.MIN_VALUE;
        int lastQx=Integer.MIN_VALUE,lastQy=Integer.MIN_VALUE,lastQz=Integer.MIN_VALUE,lastBiome=Integer.MIN_VALUE;
        var keyIds=new HashMap<String,Integer>();var keyList=new ArrayList<String>();keyIds.put("",0);keyList.add("");
        boolean exposed=false,allowOccludedSkip=!fluid&&ID_COARSE_PROBE<=0;
        int occupiedCount=0,tintedCount=0,missingCount=0,halfCell=cellSize>>1;
        for(int i=0;i<4096;i++){
            int value=cells[i];
            if(value==dev.farfield.lod.ids.IdNode.UNKNOWN||(value>>>8)==dev.farfield.lod.ids.IdWorld.EMPTY_STATE)continue;
            int id=value>>>8,f=flags[id];
            int x=i&15,z=(i>>>4)&15,y=i>>>8;
            boolean interior=x>0&&x<15&&y>0&&y<15&&z>0&&z<15;
            int wc=0,ec=0,dc=0,uc=0,nc=0,sc=0;
            if(interior){
                wc=cells[i-1];ec=cells[i+1];dc=cells[i-256];uc=cells[i+256];nc=cells[i-16];sc=cells[i+16];
                if(allowOccludedSkip&&(f&need)!=0&&(f&IdBakeTable.PROXY)==0){
                    int lo=layerOcc[id];
                    if((lo&3)!=2&&(wc|ec|dc|uc|nc|sc)>=0){
                        int wf=layerOcc[wc>>>8]>>>8,ef=layerOcc[ec>>>8]>>>8,
                            df=layerOcc[dc>>>8]>>>8,uf=layerOcc[uc>>>8]>>>8,
                            nf=layerOcc[nc>>>8]>>>8,sf=layerOcc[sc>>>8]>>>8;
                        if((wf&2)!=0&&(ef&1)!=0&&(df&8)!=0&&(uf&4)!=0&&(nf&32)!=0&&(sf&16)!=0){
                            int own=value&255;
                            app[i]=Integer.toUnsignedLong(0xff000000|color[id])|0xffffffff00000000L;
                            meta[i]=(own<<16)|((lo&3)<<24)|(((lo>>>8)&63)<<26);
                            faces[i]=(own&255L)*0x010101010101L;
                            occupied[occupiedCount++]=i;
                            continue;
                        }
                    }
                }
            }
            int c,k,tn,lo;
            if(!fluid&&(f&IdBakeTable.PROXY)!=0){c=0xff000000|color[id];k=0;tn=-1;lo=0;}
            else if((f&need)!=0){
                c=0xff000000|color[id];lo=layerOcc[id];
                if((f&tinted)!=0){
                    int biome;
                    if(ID_FAST_SINGLE_TINT&&singleBiome!=Integer.MIN_VALUE)biome=singleBiome;
                    else{
                        int bx=originX+x*cellSize+halfCell,by=originY+y*cellSize+halfCell,bz=originZ+z*cellSize+halfCell;
                        int qx=bx>>2,qy=by>>2,qz=bz>>2;
                        if(qx==lastQx&&qy==lastQy&&qz==lastQz)biome=lastBiome;
                        else{
                            biome=biomes.quartBiomeId(bx,by,bz);
                            if(biome==Integer.MIN_VALUE){
                                if(tintedCount>0)ID_COARSE_TINTED.add(tintedCount);
                                if(missingCount>0)ID_COARSE_MISSING.add(missingCount);
                                return null;
                            }
                            lastQx=qx;lastQy=qy;lastQz=qz;lastBiome=biome;
                        }
                    }
                    if(state[n+id]==biome){
                        k=state[2*n+id];tn=state[3*n+id];
                    }else if(state[4*n+id]==biome){
                        k=state[5*n+id];tn=state[6*n+id];
                    }else{
                        var captured=idTinted(t,r,palette,id,biome,fluid,key);
                        k=localKey(captured.key(),keyIds,keyList);tn=captured.tint();
                        state[4*n+id]=state[n+id];state[5*n+id]=state[2*n+id];state[6*n+id]=state[3*n+id];
                        state[n+id]=biome;state[2*n+id]=k;state[3*n+id]=tn;
                    }
                    tintedCount++;
                }else{k=state[id];if(k<0)state[id]=k=localKey(keys[id],keyIds,keyList);tn=tint[id];}
            }else{missingCount++;continue;}
            int occ=(lo>>>8)&63;
            if(FLUID_SEAMS&&fluid&&i>=3840&&around!=null&&around[3]!=null&&(fluidDrops==null||fluidDrops[i]==0)&&(around[3].cell(i&255)>>>8)==id)occ|=8;
            int own=value&255;
            app[i]=Integer.toUnsignedLong(c)|((long)tn<<32);
            meta[i]=k|(own<<16)|((lo&3)<<24)|(occ<<26);
            if(interior){
                faces[i]=Integer.toUnsignedLong(faceLightByte(own,wc)|(faceLightByte(own,ec)<<8)|(faceLightByte(own,dc)<<16)|(faceLightByte(own,uc)<<24))
                        |((long)(faceLightByte(own,nc)|(faceLightByte(own,sc)<<8))<<32);
                // As idExposed: a known empty neighbour. UNKNOWN (-1) has state 0xFFFFFF, never EMPTY_STATE.
                if(!exposed){
                    final int empty=dev.farfield.lod.ids.IdWorld.EMPTY_STATE;
                    exposed=(wc>>>8)==empty||(ec>>>8)==empty||(dc>>>8)==empty||(uc>>>8)==empty||(nc>>>8)==empty||(sc>>>8)==empty;
                }
            }else{
                faces[i]=idFaceLights(cells,around,i);
                if(!exposed)exposed=idExposed(cells,around,i);
            }
            occupied[occupiedCount++]=i;
        }
        if(tintedCount>0)ID_COARSE_TINTED.add(tintedCount);
        if(missingCount>0)ID_COARSE_MISSING.add(missingCount);
        if(occupiedCount==0)return null;
        // Keys sorted, as idChannel's TreeMap orders them: local key index -> sorted index.
        String[] sorted=keyList.toArray(String[]::new);java.util.Arrays.sort(sorted);
        int[] remap=new int[keyList.size()];for(int j=0;j<remap.length;j++)remap[j]=java.util.Arrays.binarySearch(sorted,keyList.get(j));
        var builder=new VoxelTile.Builder(4096);
        for(int j=0;j<occupiedCount;j++){
            int i=occupied[j],m=meta[i];
            builder.setPacked(i,app[i],(m&~65535)|remap[m&65535],faces[i]);
        }
        var result=builder.build(key.originChunkX(),key.originChunkZ(),key.originBlockY(),16,16,16,cellSize,sorted,new int[0],dev.farfield.lod.QuadMesh.empty())
                .withLodErrors(idErrors(exposed,cellSize));
        return fluidDrops==null?result:result.withTopDrops(fluidDrops);
    }
    private static int localKey(String key,HashMap<String,Integer> ids,ArrayList<String> list){
        Integer known=ids.get(key);if(known!=null)return known;
        int id=list.size();list.add(key);ids.put(key,id);return id;
    }
    /**
     * Measurement only (farfield.idL0Diff): the L0 tile {@link #idChannel} builds at cell
     * size 1 from the ID cells of a bake's committed cores (the centre and its six face neighbours; the biome zoom reads
     * all of them), to compare with the bake. Null without resources or the centre core.
     */
    public VoxelTile l0FromCores(dev.farfield.lod.hierarchy.LodNodeKey key,Map<dev.farfield.lod.hierarchy.LodNodeKey,dev.farfield.lod.facts.CoreSectionSource> cores,int minY,int height){
        var r=resources;var center=cores.get(key);if(r==null||center==null||key.level()!=0)return null;
        var palette=L0_PALETTE;var solid=new HashMap<dev.farfield.lod.hierarchy.LodNodeKey,dev.farfield.lod.ids.IdNode>();var fluid=new HashMap<dev.farfield.lod.hierarchy.LodNodeKey,dev.farfield.lod.ids.IdNode>();
        for(int face=-1;face<6;face++){
            int axis=face<0?0:face>>>1,step=face<0?0:(face&1)==0?-1:1;
            var at=new dev.farfield.lod.hierarchy.LodNodeKey(0,key.x()+(axis==0?step:0),key.y()+(axis==1?step:0),key.z()+(axis==2?step:0));
            var core=cores.get(at);if(core==null)continue;
            int[] cells=core.idCells(palette),s=new int[4096],f=new int[4096];
            for(int i=0;i<4096;i++){
                int value=cells[i],flags=palette.flags(value>>>8),empty=dev.farfield.lod.ids.IdWorld.EMPTY_STATE<<8|value&255;
                s[i]=(flags&dev.farfield.lod.ids.IdPalette.SOLID)!=0?value:empty;f[i]=(flags&dev.farfield.lod.ids.IdPalette.FLUID)!=0?value:empty;
            }
            solid.put(at,dev.farfield.lod.ids.IdNode.of(s));fluid.put(at,dev.farfield.lod.ids.IdNode.of(f));
        }
        long seed=center.biomeSeed();int low=minY>>2,high=(int)(((long)minY+height-1)>>2);
        IdBiomes biomes=(x,y,z)->{
            int qx=(x-2)>>2,qy=(y-2)>>2,qz=(z-2)>>2;
            int index=new dev.farfield.lod.facts.BiomeZoomSampler(seed,qx,qy,qz,2).index(x,y,z);
            int sx=qx+index%2,sz=qz+index/2%2,sy=Math.clamp(qy+index/4,low,high);
            var core=cores.get(new dev.farfield.lod.hierarchy.LodNodeKey(0,sx>>2,sy>>2,sz>>2));
            return core==null?null:core.noiseBiome(sx&3,sy&3,sz&3);
        };
        IdNeighbours neighbours=(at,channel)->(channel==dev.farfield.lod.ids.IdWorld.SOLID?solid:fluid).get(at);
        return idTile(r,key,solid.get(key),fluid.get(key),palette,biomes,neighbours,minY,height);
    }
    private static final dev.farfield.lod.ids.IdPalette L0_PALETTE=new dev.farfield.lod.ids.IdPalette(TerrainRebaker::idClass);
    private VoxelTile idTile(Resources r,dev.farfield.lod.hierarchy.LodNodeKey key,dev.farfield.lod.ids.IdNode solid,dev.farfield.lod.ids.IdNode fluid,
                             dev.farfield.lod.ids.IdPalette palette,IdBiomes biomes,IdNeighbours neighbours,int minY,int height){
        long started=System.nanoTime();
        int cellSize=1<<key.level(),originX=key.x()*16*cellSize,originY=key.y()*16*cellSize,originZ=key.z()*16*cellSize;
        boolean noSolid=solid.onlyEmptyOrUnknown(dev.farfield.lod.ids.IdWorld.EMPTY_STATE);
        boolean noFluid=fluid==null||fluid.onlyEmptyOrUnknown(dev.farfield.lod.ids.IdWorld.EMPTY_STATE);
        var world=(noSolid&&noFluid)?null:new IdTintWorld(r,biomes,cardinal,blend,fallback,minY,height);
        var solidTile=noSolid?null:idChannel(key,solid,around(key,neighbours,dev.farfield.lod.ids.IdWorld.SOLID),null,palette,r,world,false,cellSize,originX,originY,originZ);
        byte[] fluidDrops=noFluid||neighbours==null?null:neighbours.fluidDrops(key);
        var fluidTile=noFluid?null:idChannel(key,fluid,around(key,neighbours,dev.farfield.lod.ids.IdWorld.FLUID),fluidDrops,palette,r,world,true,cellSize,originX,originY,originZ);
        VoxelTile result=solidTile==null?VoxelTile.emptyBrick(key.originChunkX(),key.originChunkZ(),key.originBlockY(),cellSize):solidTile;
        if(fluidTile!=null){
            if(solidTile==null)result=idChannelEmpty(key,cellSize);
            result=result.withFluid(fluidTile);
        }
        ID_COARSE_TILES.increment();ID_COARSE_NANOS.add(System.nanoTime()-started);
        return result;
    }
    /** The six adjacent nodes in face order (-x, +x, -y, +y, -z, +z), each null when absent. */
    private static dev.farfield.lod.ids.IdNode[] around(dev.farfield.lod.hierarchy.LodNodeKey key,IdNeighbours neighbours,int channel){
        var out=new dev.farfield.lod.ids.IdNode[6];if(neighbours==null)return out;
        for(int face=0;face<6;face++){
            int axis=face>>>1,step=(face&1)==0?-1:1;
            out[face]=neighbours.node(new dev.farfield.lod.hierarchy.LodNodeKey(key.level(),key.x()+(axis==0?step:0),key.y()+(axis==1?step:0),key.z()+(axis==2?step:0)),channel);
        }
        return out;
    }
    /**
     * Face lights of an occupied cell, as ChunkCapture.captureFaceLights does for a full block: each face takes the light
     * of the adjacent cell (its children's maximum when empty), with the cell's own light as the floor. A face whose
     * neighbour is unknown or in an absent node keeps the cell's own light.
     */
    private static long idFaceLights(int[] cells,dev.farfield.lod.ids.IdNode[] around,int index){
        int own=cells[index]&255,x=index&15,z=(index>>>4)&15,y=index>>>8;long packed=0;
        for(int face=0;face<6;face++){
            int axis=face>>>1,step=(face&1)==0?-1:1;
            int nx=x+(axis==0?step:0),ny=y+(axis==1?step:0),nz=z+(axis==2?step:0),value;
            if((nx|ny|nz)>>>4==0)value=cells[nx+nz*16+ny*256];
            else{var node=around[face];value=node==null?dev.farfield.lod.ids.IdNode.UNKNOWN:node.cell((nx&15)+(nz&15)*16+(ny&15)*256);}
            int light=value==dev.farfield.lod.ids.IdNode.UNKNOWN?own:Math.max(own&15,value&15)|Math.max(own>>>4,(value>>>4)&15)<<4;
            packed|=(long)light<<(face*8);
        }
        return packed;
    }
    /** Whether a node has an unknown cell inside the dimension; cells wholly above or below it are empty, as exterior children are. */
    public static boolean unknownInside(dev.farfield.lod.hierarchy.LodNodeKey key,dev.farfield.lod.ids.IdNode node,int minY,int height){
        if(!node.hasUnknown())return false;
        int cellSize=1<<key.level();long originY=(long)key.y()*16*cellSize,maxY=(long)minY+height;
        int yStart=0,yEnd=16;
        while(yStart<16&&originY+(long)(yStart+1)*cellSize<=minY)yStart++;
        while(yEnd>yStart&&originY+(long)(yEnd-1)*cellSize>=maxY)yEnd--;
        return node.hasUnknownInYRange(yStart,yEnd);
    }
    private static VoxelTile idChannelEmpty(dev.farfield.lod.hierarchy.LodNodeKey key,int cellSize){
        return new VoxelTile(key.originChunkX(),key.originChunkZ(),key.originBlockY(),16,16,16,cellSize,new int[4096],new String[]{""},new int[4096],new int[4096],
                new byte[4096],new byte[4096],new int[0],dev.farfield.lod.QuadMesh.empty(),new byte[4096]).withLodErrors(new float[8]);
    }
    private record IdAppearance(int color,String key,int tint,int layer,int occlusion,boolean tinted,BlockState state,MaterialResolver.CaptureTemplate template){}
    private static final ThreadLocal<String[]> ID_CELL_KEYS=ThreadLocal.withInitial(()->new String[4096]);
    private static final ThreadLocal<int[]> ID_CHANNEL_CELLS=ThreadLocal.withInitial(()->new int[4096]);
    /** One channel of a coarse ID brick, or null when no cell is occupied. */
    private VoxelTile idChannel(dev.farfield.lod.hierarchy.LodNodeKey key,dev.farfield.lod.ids.IdNode node,dev.farfield.lod.ids.IdNode[] around,byte[] fluidDrops,dev.farfield.lod.ids.IdPalette palette,Resources r,
                                IdTintWorld world,boolean fluid,int cellSize,int originX,int originY,int originZ){
        if(node==null)return null;
        int[] colors=new int[4096],ids=new int[4096],tints=new int[4096];byte[] lights=new byte[4096],layers=new byte[4096],occlusion=new byte[4096];
        var appearances=new HashMap<Integer,IdAppearance>();var keyIds=new java.util.TreeMap<String,Integer>();keyIds.put("",0);
        // Scratch: cellKeys is read only where colors[i] != 0, i.e. at cells written by this call.
        String[] cellKeys=ID_CELL_KEYS.get();boolean any=false;var pos=new BlockPos.MutableBlockPos();
        int[] cells=node.cellsInto(ID_CHANNEL_CELLS.get());long[] faceLights=new long[4096];boolean exposed=false;
        for(int i=0;i<4096;i++){
            int value=cells[i];
            if(value==dev.farfield.lod.ids.IdNode.UNKNOWN||(value>>>8)==dev.farfield.lod.ids.IdWorld.EMPTY_STATE)continue;
            int state=value>>>8;
            var look=appearances.computeIfAbsent(state,id->idAppearance(palette.stateName(id),r,fluid));
            if(look==null){ID_COARSE_MISSING.increment();continue;}
            int tint=look.tint();String material=look.key();
            if(look.tinted()){
                int x=i&15,z=(i>>>4)&15,y=i>>>8;
                pos.set(originX+x*cellSize+cellSize/2,originY+y*cellSize+cellSize/2,originZ+z*cellSize+cellSize/2);
                var captured=look.template().capture(look.state(),world,pos);tint=captured.tint();material=captured.key();ID_COARSE_TINTED.increment();
            }
            int occ=look.occlusion();
            if(FLUID_SEAMS&&fluid&&i>=3840&&around!=null&&around[3]!=null&&(fluidDrops==null||fluidDrops[i]==0)&&(around[3].cell(i&255)>>>8)==(value>>>8))occ|=8;
            colors[i]=look.color();tints[i]=tint;lights[i]=(byte)(value&255);layers[i]=(byte)look.layer();occlusion[i]=(byte)occ;
            faceLights[i]=idFaceLights(cells,around,i);if(!exposed)exposed=idExposed(cells,around,i);
            cellKeys[i]=material;keyIds.putIfAbsent(material,0);any=true;
        }
        if(!any)return null;
        String[] keys=keyIds.keySet().toArray(String[]::new);
        for(int i=0;i<4096;i++)if(colors[i]!=0)ids[i]=java.util.Arrays.binarySearch(keys,cellKeys[i]);
        var result=new VoxelTile(key.originChunkX(),key.originChunkZ(),key.originBlockY(),16,16,16,cellSize,colors,keys,ids,tints,lights,layers,
                new int[0],dev.farfield.lod.QuadMesh.empty(),occlusion).withFaceLights(faceLights).withLodErrors(idErrors(exposed,cellSize));
        return fluidDrops==null?result:result.withTopDrops(fluidDrops);
    }
    /**
     * LOD error of an ID brick, which the selector reads as the tile maximum. A merged brick with a surface (an occupied
     * cell beside an empty one) accumulates the occupancy-dilation loss of every level below, 1.733 × child cell size,
     * so 1.733 × (cellSize - 1); a buried or empty brick has none. Without it every ID brick claimed zero error and the
     * selector drew much coarser levels close to the camera.
     */
    private static float[] idErrors(boolean exposed,int cellSize){
        var errors=new float[8];if(exposed)java.util.Arrays.fill(errors,1.733f*(cellSize-1));return errors;
    }
    /** Whether an occupied cell has a known empty neighbour (in this node or an adjacent one). */
    private static boolean idExposed(int[] cells,dev.farfield.lod.ids.IdNode[] around,int index){
        int x=index&15,z=(index>>>4)&15,y=index>>>8;
        for(int face=0;face<6;face++){
            int axis=face>>>1,step=(face&1)==0?-1:1;
            int nx=x+(axis==0?step:0),ny=y+(axis==1?step:0),nz=z+(axis==2?step:0),value;
            if((nx|ny|nz)>>>4==0)value=cells[nx+nz*16+ny*256];
            else{var node=around[face];value=node==null?dev.farfield.lod.ids.IdNode.UNKNOWN:node.cell((nx&15)+(nz&15)*16+(ny&15)*256);}
            if(value!=dev.farfield.lod.ids.IdNode.UNKNOWN&&(value>>>8)==dev.farfield.lod.ids.IdWorld.EMPTY_STATE)return true;
        }
        return false;
    }
    /** Appearance of a state for one channel, or null when the state cannot be drawn there or is not prepared yet. */
    private static IdAppearance idAppearance(String name,Resources r,boolean fluid){
        var resolution=r.keys.get(name);var state=resolution==null?null:resolution.state();
        if(state==null)return null;
        if(fluid){if(state.getFluidState().isEmpty())return null;state=state.getFluidState().createLegacyBlock();}
        else{
            boolean entityProxy=state.hasBlockEntity()&&state.getRenderShape()==RenderShape.INVISIBLE;
            if(entityProxy){var map=state.getMapColor(net.minecraft.world.level.EmptyBlockGetter.INSTANCE,BlockPos.ZERO);
                return new IdAppearance(0xff000000|(map==MapColor.NONE?0x858585:map.col),"",-1,0,0,false,state,null);}
            if(state.getRenderShape()==RenderShape.INVISIBLE)return null;
        }
        var resources=r.states.get(state);var template=resources==null?null:resources.template();
        if(template==null)return null;
        var map=state.getMapColor(net.minecraft.world.level.EmptyBlockGetter.INSTANCE,BlockPos.ZERO);int color=0xff000000|(map==MapColor.NONE?0x858585:map.col);
        if(!template.positionIndependent())return new IdAppearance(color,template.key(),-1,template.layer(),Byte.toUnsignedInt(template.occlusion()),true,state,template);
        var material=template.capture(state,null,BlockPos.ZERO);
        return new IdAppearance(color,material.key(),material.tint(),Byte.toUnsignedInt(material.layer()),Byte.toUnsignedInt(material.occlusion()),false,state,template);
    }
    /**
     * Per resource generation and session palette, each ID palette state's appearance for
     * {@link #bakeIds}: what the bake's state table and kernel entries hold, looked up by ID instead of per bake.
     * Filled lazily under its own lock; a bake reads the arrays it got back from {@link #ensure}.
     */
    static final class IdBakeTable {
        static final int FILLED=1,SKIP=2,SOLID=4,PROXY=8,FLUID=16,MISSING=32,SOLID_TINTED=64,FLUID_TINTED=128,FULL_OPAQUE=256,UNWARMED=512;
        final long generation;final dev.farfield.lod.ids.IdPalette palette;
        int[] flags=new int[0],color=new int[0],tint=new int[0],layerOcc=new int[0],light=new int[0],cover=new int[0],
                fColor=new int[0],fTint=new int[0],fLayerOcc=new int[0],fLight=new int[0],fluidType=new int[0];
        String[] key=new String[0],fKey=new String[0];BlockState[] state=new BlockState[0],legacy=new BlockState[0];
        MaterialResolver.CaptureTemplate[] template=new MaterialResolver.CaptureTemplate[0],fTemplate=new MaterialResolver.CaptureTemplate[0];
        final IdentityHashMap<Fluid,Integer> fluids=new IdentityHashMap<>();
        final java.util.concurrent.ConcurrentHashMap<Long,MaterialResolver.CaptureMaterial> tinted=new java.util.concurrent.ConcurrentHashMap<>();
        /** Lock-free primitive per-thread tint lookup cache; avoids Long boxing and ConcurrentHashMap probes. */
        static final class LocalTintCache {
            java.lang.ref.WeakReference<IdBakeTable> owner;java.lang.ref.WeakReference<Resources> seen;
            final it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap<MaterialResolver.CaptureMaterial> map=new it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap<>(256);
        }
        static final ThreadLocal<LocalTintCache> LOCAL_TINT=ThreadLocal.withInitial(LocalTintCache::new);
        IdBakeTable(long generation,dev.farfield.lod.ids.IdPalette palette){this.generation=generation;this.palette=palette;publishView();}
        /** The arrays as one immutable reference: a bake reads them without the table lock (see {@link #ready}). */
        record View(int[] flags,int[] color,int[] tint,int[] layerOcc,int[] light,int[] cover,int[] fColor,int[] fTint,int[] fLayerOcc,int[] fLight,int[] fluidType,String[] key,String[] fKey){}
        volatile View view;
        private void publishView(){view=new View(flags,color,tint,layerOcc,light,cover,fColor,fTint,fLayerOcc,fLight,fluidType,key,fKey);}
        private static final java.lang.invoke.VarHandle FLAG=java.lang.invoke.MethodHandles.arrayElementVarHandle(int[].class);
        /** An entry's fields are written first, its flags last with release: a reader that sees the flags (acquire) sees them. */
        private void publish(int id,int value){FLAG.setRelease(flags,id,value);}
        /**
         * Lock-free: whether every state in the window has an entry in {@code v} and no core cell's is MISSING (then the
         * bake needs no lock; otherwise {@link #ensure} fills or retries under it).
         */
        static boolean ready(View v,int[] window){return ready(v,window,16);}
        static boolean ready(View v,int[] window,int side){
            int[] flags=v.flags();
            int lastId=-1;
            int w=side+2,p=w*w,end=(side+1)*p;
            for(int i=0,len=w*w*w;i<len;i++){
                int cell=window[i];if(cell==dev.farfield.lod.ids.IdNode.UNKNOWN)continue;
                int id=cell>>>8;if(id==lastId)continue;
                if(id>=flags.length)return false;
                int f=(int)FLAG.getAcquire(flags,id);
                if(f==0)return false;
                if((f&MISSING)!=0){if(core(i,side,w,p))return false;}
                else lastId=id;
            }
            return true;
        }
        /** Fills every ID in the window; returns false when a core cell's state is not resolved yet. */
        /** The snapshot MISSING entries were filled from: a newer one (more keys published) retries them. */
        private volatile Resources seen;
        private volatile int filledUpTo,cleanUpTo;
        boolean fastReady(Resources r){
            int n=palette.flagsSnapshot().length;
            return n>0&&seen==r&&cleanUpTo>=n&&view.flags().length>=n;
        }
        boolean paletteFilled(Resources r){
            int n=palette.flagsSnapshot().length;
            return n>0&&seen==r&&filledUpTo>=n&&view.flags().length>=n;
        }
        boolean needsPaletteFill(Resources r){
            return seen!=r||filledUpTo<palette.flagsSnapshot().length;
        }
        synchronized View ensurePalette(Resources r){
            if(r!=seen){
                filledUpTo=0;cleanUpTo=0;
                for(int id=0;id<flags.length;id++)if((flags[id]&MISSING)!=0)publish(id,0);
            }
            int n=palette.flagsSnapshot().length;
            if(n>flags.length)grow(Math.max(n,Math.max(64,flags.length*2)));
            int clean=cleanUpTo;
            for(int id=clean;id<n;id++){
                if(flags[id]==0)fill(id,r);
                if((flags[id]&MISSING)==0&&clean==id)clean=id+1;
            }
            filledUpTo=n;
            cleanUpTo=clean;
            seen=r;
            return view;
        }
        synchronized void refreshMissing(Resources r){
            if(r!=seen){
                filledUpTo=0;cleanUpTo=0;
                for(int id=0;id<flags.length;id++)if((flags[id]&MISSING)!=0)publish(id,0);
                seen=r;
            }
        }
        synchronized boolean ensure(int[] window,Resources r){return ensure(window,r,16);}
        synchronized boolean ensure(int[] window,Resources r,int side){
            ensurePalette(r);
            int w=side+2,p=w*w,len=w*w*w;
            boolean ready=true;
            for(int i=0;i<len;i++){
                int cell=window[i];if(cell==dev.farfield.lod.ids.IdNode.UNKNOWN)continue;
                int id=cell>>>8;
                if(id>=flags.length)grow(Math.max(id+1,flags.length*2));
                if(flags[id]==0)fill(id,r);
                if((flags[id]&MISSING)!=0&&core(i,side,w,p))ready=false;
            }
            return ready;
        }
        private static boolean core(int i,int side,int w,int p){
            int x=i%w,z=(i/w)%w,y=i/p;
            return x>=1&&x<=side&&y>=1&&y<=side&&z>=1&&z<=side;
        }
        private void grow(int n){
            flags=java.util.Arrays.copyOf(flags,n);color=java.util.Arrays.copyOf(color,n);tint=java.util.Arrays.copyOf(tint,n);layerOcc=java.util.Arrays.copyOf(layerOcc,n);
            light=java.util.Arrays.copyOf(light,n);cover=java.util.Arrays.copyOf(cover,n);fColor=java.util.Arrays.copyOf(fColor,n);fTint=java.util.Arrays.copyOf(fTint,n);
            fLayerOcc=java.util.Arrays.copyOf(fLayerOcc,n);fLight=java.util.Arrays.copyOf(fLight,n);fluidType=java.util.Arrays.copyOf(fluidType,n);
            key=java.util.Arrays.copyOf(key,n);fKey=java.util.Arrays.copyOf(fKey,n);state=java.util.Arrays.copyOf(state,n);legacy=java.util.Arrays.copyOf(legacy,n);
            template=java.util.Arrays.copyOf(template,n);fTemplate=java.util.Arrays.copyOf(fTemplate,n);
            publishView();
        }
        private void fill(int id,Resources r){
            int f=FILLED;
            try{
                if(palette.air(id)){publish(id,f|SKIP);return;}
                var resolution=r.keys.get(palette.stateName(id));
                if(resolution==null){publish(id,f|MISSING|UNWARMED);return;}
                var s=resolution.state();
                if(s==null||s.isAir()){publish(id,f|SKIP);return;}
                boolean proxy=s.hasBlockEntity()&&s.getRenderShape()==RenderShape.INVISIBLE,visible=proxy||s.getRenderShape()!=RenderShape.INVISIBLE,hasFluid=!s.getFluidState().isEmpty();
                if(!visible&&!hasFluid){publish(id,f|SKIP);return;}
                var empty=net.minecraft.world.level.EmptyBlockGetter.INSTANCE;
                state[id]=s;light[id]=(s.getLightEmission()&15)|(s.isCollisionShapeFullBlock(empty,BlockPos.ZERO)?16:0);
                var map=s.getMapColor(empty,BlockPos.ZERO);color[id]=map==MapColor.NONE?0x858585:map.col;
                if(proxy)f|=PROXY;
                else if(visible){
                    var res=r.states.get(s);if(res==null||!res.safe()||res.template()==null){publish(id,f|MISSING);return;}
                    var t=res.template();template[id]=t;cover[id]=Byte.toUnsignedInt(t.occlusion());f|=SOLID;
                    if(t.positionIndependent()){var m=t.capture(s,null,BlockPos.ZERO);key[id]=m.key();tint[id]=m.tint();layerOcc[id]=Byte.toUnsignedInt(m.layer())|Byte.toUnsignedInt(m.occlusion())<<8;}
                    else{f|=SOLID_TINTED;layerOcc[id]=t.layer()&255|Byte.toUnsignedInt(t.occlusion())<<8;}
                }
                if(hasFluid){
                    var l=s.getFluidState().createLegacyBlock();var res=r.states.get(l);
                    if(res==null||!res.safe()||res.template()==null){publish(id,f|MISSING);return;}
                    var t=res.template();legacy[id]=l;fTemplate[id]=t;f|=FLUID;
                    var lmap=l.getMapColor(empty,BlockPos.ZERO);fColor[id]=lmap==MapColor.NONE?0x858585:lmap.col;
                    fLight[id]=(l.getLightEmission()&15)|(l.isCollisionShapeFullBlock(empty,BlockPos.ZERO)?16:0);
                    fluidType[id]=fluids.computeIfAbsent(s.getFluidState().getType(),k->fluids.size()+1);
                    if(t.positionIndependent()){var m=t.capture(l,null,BlockPos.ZERO);fKey[id]=m.key();fTint[id]=m.tint();fLayerOcc[id]=Byte.toUnsignedInt(m.layer())|Byte.toUnsignedInt(m.occlusion())<<8;}
                    else{f|=FLUID_TINTED;fLayerOcc[id]=t.layer()&255|Byte.toUnsignedInt(t.occlusion())<<8;}
                }
                if((f&(SOLID|FLUID|PROXY|MISSING))==SOLID){
                    int lo=layerOcc[id];
                    if((lo&3)!=2&&((lo>>>8)&63)==63)f|=FULL_OPAQUE;
                }
                publish(id,f);
            }catch(RuntimeException failure){publish(id,FILLED|MISSING);}
        }
    }
    public static final int ID_FLAG_SKIP = IdBakeTable.SKIP,
            ID_FLAG_SOLID = IdBakeTable.SOLID,
            ID_FLAG_PROXY = IdBakeTable.PROXY,
            ID_FLAG_FLUID = IdBakeTable.FLUID,
            ID_FLAG_MISSING = IdBakeTable.MISSING,
            ID_FLAG_SOLID_TINTED = IdBakeTable.SOLID_TINTED,
            ID_FLAG_FLUID_TINTED = IdBakeTable.FLUID_TINTED,
            ID_FLAG_FULL_OPAQUE = IdBakeTable.FULL_OPAQUE,
            ID_FLAG_UNWARMED = IdBakeTable.UNWARMED;

    public static final class GpuStateOut {
        public int rawFlags, layerOcc, light, cover, color, tint;
        public String solidKey;
        public boolean solidMultiTint;
        public int fluidLayerOcc, fluidLight, fluidColor, fluidTint, fluidType;
        public String fluidKey;
        public boolean fluidMultiTint;
    }

    public long idBakeResourceGeneration() {
        var r = resources;
        return r == null ? -1L : r.generation;
    }

    public int ensureIdBakePalette(dev.farfield.lod.ids.IdPalette palette) {
        var r = resources;
        if (r == null || palette == null || r.generation != MaterialResolver.generation()) return 0;
        var t = idBakeTable(r, palette);
        if (t.needsPaletteFill(r)) t.ensurePalette(r);
        return t.view.flags().length;
    }

    public boolean readGpuState(dev.farfield.lod.ids.IdPalette palette, int id, GpuStateOut out) {
        var r = resources;
        if (r == null || palette == null || r.generation != MaterialResolver.generation()) return false;
        var t = idBakeTable(r, palette);
        synchronized (t) {
            var v = t.view;
            int[] fl = v.flags();
            if (id < 0 || id >= fl.length) return false;
            int f = fl[id];
            if (f == 0) return false;
            out.rawFlags = f;
            out.color = v.color()[id];
            out.tint = v.tint()[id];
            out.layerOcc = v.layerOcc()[id];
            out.light = v.light()[id];
            out.cover = v.cover()[id];
            if ((f & IdBakeTable.SOLID_TINTED) != 0) {
                var tpl = t.template[id];
                out.solidKey = tpl == null ? null : tpl.key();
                out.solidMultiTint = tpl != null && tpl.tintIndices().length > 1;
            } else {
                out.solidKey = v.key()[id];
                out.solidMultiTint = false;
            }
            out.fluidColor = v.fColor()[id];
            out.fluidTint = v.fTint()[id];
            out.fluidLayerOcc = v.fLayerOcc()[id];
            out.fluidLight = v.fLight()[id];
            out.fluidType = v.fluidType()[id];
            if ((f & IdBakeTable.FLUID_TINTED) != 0) {
                var ftpl = t.fTemplate[id];
                out.fluidKey = ftpl == null ? null : ftpl.key();
                out.fluidMultiTint = ftpl != null && ftpl.tintIndices().length > 1;
            } else {
                out.fluidKey = v.fKey()[id];
                out.fluidMultiTint = false;
            }
            return true;
        }
    }

    private static final dev.farfield.lod.hierarchy.LodNodeKey ZERO_L0_KEY = new dev.farfield.lod.hierarchy.LodNodeKey(0, 0, 0, 0);
    private static final BlockPos ZERO_CENTER_POS = new BlockPos(8, 8, 8);
    private final FastBiomeTintWorld gpuTintWorld;
    private MaterialResolver.CaptureTemplate[] gpuTintTemplates = new MaterialResolver.CaptureTemplate[0];
    private BlockState[] gpuTintStates = new BlockState[0];

    public int resolveGpuTint(dev.farfield.lod.ids.IdPalette palette, int id, int biomeId, boolean fluid) {
        var r = resources;
        if (r == null || palette == null || r.generation != MaterialResolver.generation()) return -1;
        var t = idBakeTable(r, palette);
        return idTinted(t, r, palette, id, biomeId, fluid, ZERO_L0_KEY).tint();
    }

    /** Resolves all dirty single-tint rows for one biome column without per-cell CaptureMaterial/World allocations. */
    public void resolveGpuTintsForBiome(
            dev.farfield.lod.ids.IdPalette palette,
            int[] rowStateChan,
            int fromRow,
            int toRow,
            int biomeId,
            int[] outTints,
            int outOffset,
            int outStride) {
        int count = toRow - fromRow;
        if (count <= 0) return;
        var r = resources;
        if (r == null || palette == null || r.generation != MaterialResolver.generation()) {
            for (int row = fromRow; row < toRow; row++) outTints[row * outStride + outOffset] = -1;
            return;
        }
        var t = idBakeTable(r, palette);
        if (!dev.farfield.lod.facts.FastAppearance.ENABLED) {
            for (int row = fromRow; row < toRow; row++) {
                int sc = rowStateChan[row];
                outTints[row * outStride + outOffset] = idTinted(t, r, palette, sc >>> 1, biomeId, (sc & 1) != 0, ZERO_L0_KEY).tint();
            }
            return;
        }
        Biome resolvedBiome;
        if (biomeId < 0) {
            resolvedBiome = fallback;
        } else {
            String bName = palette.biomeName(biomeId);
            Biome b = bName == null ? null : r.biomes().get(bName);
            resolvedBiome = b == null ? fallback : b;
        }
        if (gpuTintTemplates.length < count) {
            int nextCap = Math.max(count, Math.max(64, gpuTintTemplates.length * 2));
            gpuTintTemplates = new MaterialResolver.CaptureTemplate[nextCap];
            gpuTintStates = new BlockState[nextCap];
        }
        synchronized (t) {
            for (int i = 0; i < count; i++) {
                int sc = rowStateChan[fromRow + i];
                int id = sc >>> 1;
                if ((sc & 1) != 0) {
                    gpuTintTemplates[i] = id < t.fTemplate.length ? t.fTemplate[id] : null;
                    gpuTintStates[i] = id < t.legacy.length ? t.legacy[id] : null;
                } else {
                    gpuTintTemplates[i] = id < t.template.length ? t.template[id] : null;
                    gpuTintStates[i] = id < t.state.length ? t.state[id] : null;
                }
            }
        }
        gpuTintWorld.setBiome(resolvedBiome);
        try {
            for (int i = 0; i < count; i++) {
                var tpl = gpuTintTemplates[i];
                var st = gpuTintStates[i];
                gpuTintTemplates[i] = null;
                gpuTintStates[i] = null;
                outTints[(fromRow + i) * outStride + outOffset] =
                        (tpl != null && st != null) ? tpl.captureTint(st, gpuTintWorld, ZERO_CENTER_POS) : -1;
            }
        } finally {
            gpuTintWorld.setBiome(null);
        }
    }

    public record CoarseGpuView(int[] flags, int[] fLayerOcc, boolean deferUnwarmed, List<String> unwarmedStates) {}

    public CoarseGpuView prepareCoarseGpuView(
            dev.farfield.lod.ids.IdPalette palette,
            dev.farfield.lod.ids.IdNode solid,
            dev.farfield.lod.ids.IdNode fluid,
            boolean noSolid,
            boolean noFluid) {
        var r = resources;
        if (r == null || palette == null || r.generation != MaterialResolver.generation()) return null;
        var t = idBakeTable(r, palette);
        int solidState = noSolid ? 0 : coarseReadiness(t, r, solid);
        if (solidState == 2) {
            ID_COARSE_FAST_FALLBACKS.increment();
            return null;
        }
        int fluidState = noFluid ? 0 : coarseReadiness(t, r, fluid);
        if (fluidState == 2) {
            ID_COARSE_FAST_FALLBACKS.increment();
            return null;
        }
        var v = t.view;
        if (solidState == 1 || fluidState == 1) {
            var unwarmed = new ArrayList<String>();
            if (solidState == 1) collectUnwarmedStates(t, solid, unwarmed);
            if (fluidState == 1) collectUnwarmedStates(t, fluid, unwarmed);
            return new CoarseGpuView(v.flags(), v.fLayerOcc(), true, unwarmed);
        }
        return new CoarseGpuView(v.flags(), v.fLayerOcc(), false, List.of());
    }

    /** Non-blocking read of already-materialized palette state flags, or null if not yet initialized. */
    public int[] peekCoarseStateFlags(dev.farfield.lod.ids.IdPalette palette) {
        var r = resources;
        if (r == null || palette == null || r.generation != MaterialResolver.generation()) return null;
        var table = idBakeTable;
        if (table == null || table.generation != r.generation || table.palette != palette) return null;
        return table.view.flags();
    }

    public static boolean nodeHasAnyFlag(dev.farfield.lod.ids.IdNode node, int[] flags, int mask) {
        if (node == null || flags == null || mask == 0) return false;
        int palSize = node.paletteSize();
        for (int k = 0; k < palSize; k++) {
            int id = node.paletteState(k);
            if (id < 0 || id == dev.farfield.lod.ids.IdNode.UNKNOWN || id == dev.farfield.lod.ids.IdWorld.EMPTY_STATE) continue;
            if (id < flags.length && (flags[id] & mask) != 0) return true;
        }
        return false;
    }

    private volatile IdBakeTable idBakeTable;
    private IdBakeTable idBakeTable(Resources r,dev.farfield.lod.ids.IdPalette palette){
        var table=idBakeTable;
        if(table==null||table.generation!=r.generation||table.palette!=palette){
            synchronized(this){table=idBakeTable;if(table==null||table.generation!=r.generation||table.palette!=palette)idBakeTable=table=new IdBakeTable(r.generation,palette);}
        }
        return table;
    }
    private static final java.util.concurrent.atomic.LongAdder ID_BAKES=new java.util.concurrent.atomic.LongAdder(),ID_BAKE_NULLS=new java.util.concurrent.atomic.LongAdder(),
            ID_BAKE_NANOS=new java.util.concurrent.atomic.LongAdder(),ID_BAKE_TINT_MISSES=new java.util.concurrent.atomic.LongAdder(),ID_BAKE_SLOW=new java.util.concurrent.atomic.LongAdder();
    public static Map<String,Long> idBakeStats(){return Map.of("idBakes",ID_BAKES.sum(),"idBakeNulls",ID_BAKE_NULLS.sum(),"idBakeNanos",ID_BAKE_NANOS.sum(),"idBakeTintMisses",ID_BAKE_TINT_MISSES.sum(),"idBakeSlow",ID_BAKE_SLOW.sum());}
    private static final ThreadLocal<int[]> ID_BAKE_MATERIALS=ThreadLocal.withInitial(()->new int[0]);
    private static final ThreadLocal<dev.farfield.lod.TileMesher.Grid16> ID_GRID=ThreadLocal.withInitial(dev.farfield.lod.TileMesher.Grid16::new);

    /**
     * Meshes an L0 section directly from ID cells to {@link QuadMesh} without allocating {@link ChunkCapture.Channel}
     * or {@link VoxelTile}. Uses the exact same appearance, lighting and merging rules as {@link #bakeIds}.
     */
    public QuadMesh meshIds(dev.farfield.lod.hierarchy.LodNodeKey key,int[] window,dev.farfield.lod.ids.IdPalette palette,
            int[] noise,boolean sky,java.util.function.BooleanSupplier cancelled){
        if(!BINARY_MESHER){
            long started=System.nanoTime();
            var grid=ID_GRID.get();
            if(!populateIdGrid(grid,key,window,palette,noise,sky,true))return null;
            var mesh=dev.farfield.lod.TileMesher.quadsFromGrid(grid,cancelled);
            ID_BAKES.increment();ID_BAKE_NANOS.add(System.nanoTime()-started);
            return mesh;
        }
        var r=resources;if(r==null||r.generation!=MaterialResolver.generation()||key.level()!=0){ID_BAKE_NULLS.increment();return null;}
        long started=System.nanoTime();
        var t=idBakeTable(r,palette);
        if(t.needsPaletteFill(r)){t.ensurePalette(r);ID_BAKE_SLOW.increment();}
        var v=t.view;
        QuadMesh mesh;
        if(t.paletteFilled(r)){
            mesh=BinaryIdMesher.meshWindow(16,key,window,v,noise,null,sky,true,
                    (id,biome,fl)->idTinted(t,r,palette,id,biome,fl,key),cancelled);
            if(mesh==null){
                if(!t.ensure(window,r,16)){ID_BAKE_NULLS.increment();return null;}
                v=t.view;ID_BAKE_SLOW.increment();
                mesh=BinaryIdMesher.meshWindow(16,key,window,v,noise,null,sky,true,
                        (id,biome,fl)->idTinted(t,r,palette,id,biome,fl,key),cancelled);
            }
        }else{
            if(!IdBakeTable.ready(v,window,16)){
                if(!t.ensure(window,r,16)){ID_BAKE_NULLS.increment();return null;}
                v=t.view;ID_BAKE_SLOW.increment();
            }
            mesh=BinaryIdMesher.meshWindow(16,key,window,v,noise,null,sky,true,
                    (id,biome,fl)->idTinted(t,r,palette,id,biome,fl,key),cancelled);
        }
        if(mesh==null){ID_BAKE_NULLS.increment();return null;}
        ID_BAKES.increment();ID_BAKE_NANOS.add(System.nanoTime()-started);
        return mesh;
    }

    /** Meshes a 32³ L0 group (owner = octant 0) straight from a 34³ ID window via binary greedy meshing. */
    public QuadMesh meshGroup32Ids(dev.farfield.lod.hierarchy.LodNodeKey owner,int[] window34,dev.farfield.lod.ids.IdPalette palette,
            int[][] octantNoise,boolean sky,java.util.function.BooleanSupplier cancelled){
        var r=resources;if(r==null||r.generation!=MaterialResolver.generation()||owner.level()!=0){ID_BAKE_NULLS.increment();return null;}
        long started=System.nanoTime();
        var t=idBakeTable(r,palette);
        if(t.needsPaletteFill(r)){t.ensurePalette(r);ID_BAKE_SLOW.increment();}
        var v=t.view;
        QuadMesh mesh;
        if(t.paletteFilled(r)){
            mesh=BinaryIdMesher.meshWindow(32,owner,window34,v,null,octantNoise,sky,true,
                    (id,biome,fl)->idTinted(t,r,palette,id,biome,fl,owner),cancelled);
            if(mesh==null){
                if(!t.ensure(window34,r,32)){ID_BAKE_NULLS.increment();return null;}
                v=t.view;ID_BAKE_SLOW.increment();
                mesh=BinaryIdMesher.meshWindow(32,owner,window34,v,null,octantNoise,sky,true,
                        (id,biome,fl)->idTinted(t,r,palette,id,biome,fl,owner),cancelled);
            }
        }else{
            if(!IdBakeTable.ready(v,window34,32)){
                if(!t.ensure(window34,r,32)){ID_BAKE_NULLS.increment();return null;}
                v=t.view;ID_BAKE_SLOW.increment();
            }
            mesh=BinaryIdMesher.meshWindow(32,owner,window34,v,null,octantNoise,sky,true,
                    (id,biome,fl)->idTinted(t,r,palette,id,biome,fl,owner),cancelled);
        }
        if(mesh==null){ID_BAKE_NULLS.increment();return null;}
        ID_BAKES.increment();ID_BAKE_NANOS.add(System.nanoTime()-started);
        return mesh;
    }

    /**
     * Builds an L0 tile straight from ID cells, without facts or the 27-core window. {@code window} is the 18³
     * window of IdSectionStore#window ({@code state << 8 | light}, x + z*18 + y*324, core at 1..16, UNKNOWN absent),
     * {@code noise} the section's noise biome IDs (64, or 1 when uniform). Same channels, light rule, fluid seams and
     * boundary cover as the bake's kernel and state-table paths; appearance is fast appearance with one tint per
     * (state, quart biome), evaluated at the section centre. Null while a state in the core is not resolved.
     */
    public VoxelTile bakeIds(dev.farfield.lod.hierarchy.LodNodeKey key,int[] window,dev.farfield.lod.ids.IdPalette palette,int[] noise,boolean sky){
        long started=System.nanoTime();
        var grid=ID_GRID.get();
        if(!populateIdGrid(grid,key,window,palette,noise,sky,false))return null;
        var tile=grid.toVoxelTile(key.x(),key.z(),key.y()*16);
        ID_BAKES.increment();ID_BAKE_NANOS.add(System.nanoTime()-started);
        return tile;
    }

    private boolean populateIdGrid(dev.farfield.lod.TileMesher.Grid16 grid,dev.farfield.lod.hierarchy.LodNodeKey key,int[] window,
            dev.farfield.lod.ids.IdPalette palette,int[] noise,boolean sky,boolean meshOnly){
        var r=resources;if(r==null||r.generation!=MaterialResolver.generation()||key.level()!=0){ID_BAKE_NULLS.increment();return false;}
        var t=idBakeTable(r,palette);
        var v=t.view;
        if(!IdBakeTable.ready(v,window)){
            if(!t.ensure(window,r)){ID_BAKE_NULLS.increment();return false;}
            v=t.view;ID_BAKE_SLOW.increment();
        }
        int[] flags=v.flags(),color=v.color(),tint=v.tint(),layerOcc=v.layerOcc(),light=v.light(),fColor=v.fColor(),fTint=v.fTint(),fLayerOcc=v.fLayerOcc(),
                fLight=v.fLight(),fluidType=v.fluidType(),cover=v.cover();String[] keys=v.key(),fKeys=v.fKey();
        int unknownLight=sky?0xF0:0;
        grid.reset();
        int[] materials=ID_BAKE_MATERIALS.get();
        if(materials.length<flags.length*8){materials=new int[flags.length*8];ID_BAKE_MATERIALS.set(materials);}
        // Per state and channel (solid 2i, fluid 2i+1): bound material ID; for tinted states also the last biome and its
        // material and tint (most sections hold one biome), at 2n+ and 4n+.
        int n2=flags.length*2;java.util.Arrays.fill(materials,0,n2,-1);java.util.Arrays.fill(materials,n2,n2*2,Integer.MIN_VALUE);
        boolean checkBoundaryCover=meshOnly&&dev.farfield.lod.TileMesher.usesGridBoundaryCover();
        final int unknown=dev.farfield.lod.ids.IdNode.UNKNOWN,W=18,P=324;
        for(int y=0;y<16;y++){
            int yWin=(y+1)*P+1,yGrid=y<<8;
            boolean interiorY=y>0&&y<15;
            for(int z=0;z<16;z++){
                int zWin=yWin+(z+1)*W,zGrid=yGrid|(z<<4);
                boolean interiorYZ=interiorY&&z>0&&z<15;
                for(int x=0;x<16;x++){
                    int at=zWin+x,cell=window[at];
                    if(cell==unknown)continue;
                    int id=cell>>>8,f=flags[id];
                    if((f&(IdBakeTable.SKIP|IdBakeTable.MISSING))!=0)continue;
                    int index=zGrid|x;
                    int wc=window[at-1],ec=window[at+1],dc=window[at-P],uc=window[at+P],nc=window[at-W],sc=window[at+W];
                    if(meshOnly&&(f&IdBakeTable.FLUID)==0&&(f&IdBakeTable.SOLID)!=0){
                        int lo=layerOcc[id];
                        if((lo&3)!=2&&(checkBoundaryCover||(interiorYZ&&x>0&&x<15))){
                            if((wc|ec|dc|uc|nc|sc)>=0){
                                int wi=wc>>>8,ei=ec>>>8,di=dc>>>8,ui=uc>>>8,ni=nc>>>8,si=sc>>>8;
                                int wf=x==0?cover[wi]:(layerOcc[wi]>>>8),ef=x==15?cover[ei]:(layerOcc[ei]>>>8),
                                    df=y==0?cover[di]:(layerOcc[di]>>>8),uf=y==15?cover[ui]:(layerOcc[ui]>>>8),
                                    nf=z==0?cover[ni]:(layerOcc[ni]>>>8),sf=z==15?cover[si]:(layerOcc[si]>>>8);
                                if((wf&2)!=0&&(ef&1)!=0&&(df&8)!=0&&(uf&4)!=0&&(nf&32)!=0&&(sf&16)!=0){
                                    grid.setSolidOccluded(index,lo&255,(lo>>>8)&63);
                                    continue;
                                }
                            }
                        }
                    }
                    int c=cell&255;
                    int w=lightOf(wc,unknownLight),e=lightOf(ec,unknownLight),d=lightOf(dc,unknownLight),
                            u=lightOf(uc,unknownLight),n=lightOf(nc,unknownLight),s=lightOf(sc,unknownLight);
                    int ownLight;
                    if((f&IdBakeTable.PROXY)!=0){
                        int m=materials[id*2];if(m<0)materials[id*2]=m=grid.bindMaterial("");
                        grid.setSolid(index,color[id],m,-1,0,0,c,(c&255L)*0x010101010101L);ownLight=c;
                    }else{
                        long sampled=CellLight.combine(c,w,e,d,u,n,s,light[id]&15,(light[id]&16)!=0);ownLight=(int)(sampled>>>48);
                        if((f&IdBakeTable.SOLID)!=0){
                            int m,tn;
                            if((f&IdBakeTable.SOLID_TINTED)!=0){
                                int biome=biomeAt(noise,x,y,z),slot=id*2;
                                if(materials[n2+slot]!=biome){var captured=idTinted(t,r,palette,id,biome,false,key);
                                    materials[n2+slot]=biome;materials[n2*2+slot]=grid.bindMaterial(captured.key());materials[n2*2+slot+n2]=captured.tint();}
                                m=materials[n2*2+slot];tn=materials[n2*3+slot];
                            }else{m=materials[id*2];if(m<0)materials[id*2]=m=grid.bindMaterial(keys[id]);tn=tint[id];}
                            grid.setSolid(index,color[id],m,tn,layerOcc[id]&255,(layerOcc[id]>>>8)&63,ownLight,sampled&0xffffffffffffL);
                        }
                    }
                    if((f&IdBakeTable.FLUID)!=0){
                        long fluidSampled=CellLight.combine(c,w,e,d,u,n,s,fLight[id]&15,(fLight[id]&16)!=0);
                        int m,tn;
                        if((f&IdBakeTable.FLUID_TINTED)!=0){
                            int biome=biomeAt(noise,x,y,z),slot=id*2+1;
                            if(materials[n2+slot]!=biome){var captured=idTinted(t,r,palette,id,biome,true,key);
                                materials[n2+slot]=biome;materials[n2*2+slot]=grid.bindMaterial(captured.key());materials[n2*2+slot+n2]=captured.tint();}
                            m=materials[n2*2+slot];tn=materials[n2*3+slot];
                        }else{m=materials[id*2+1];if(m<0)materials[id*2+1]=m=grid.bindMaterial(fKeys[id]);tn=fTint[id];}
                        grid.setFluid(index,fColor[id],m,tn,fLayerOcc[id]&255,(fLayerOcc[id]>>>8)&63,ownLight,fluidSampled&0xffffffffffffL);
                        if(FLUID_SEAMS&&y==15){if(uc!=unknown&&(uc>>>8)<fluidType.length&&fluidType[uc>>>8]==fluidType[id])grid.continuesFluid(index,3);}
                    }
                }
            }
        }
        if(!meshOnly||checkBoundaryCover){
            int covLen=cover.length;
            for(int y=0;y<16;y++){
                int yOff=(y+1)*P;
                for(int z=0;z<16;z++){
                    int row=yOff+(z+1)*W;
                    int wc=window[row];if(wc!=unknown){int id=wc>>>8;if(id<covLen&&(cover[id]&2)!=0)grid.setBoundaryCover(0,0,y,z);}
                    int ec=window[row+17];if(ec!=unknown){int id=ec>>>8;if(id<covLen&&(cover[id]&1)!=0)grid.setBoundaryCover(1,15,y,z);}
                }
            }
            for(int z=0;z<16;z++){
                int zOff=(z+1)*W+1;
                for(int x=0;x<16;x++){
                    int dc=window[zOff+x];if(dc!=unknown){int id=dc>>>8;if(id<covLen&&(cover[id]&8)!=0)grid.setBoundaryCover(2,x,0,z);}
                    int uc=window[zOff+17*P+x];if(uc!=unknown){int id=uc>>>8;if(id<covLen&&(cover[id]&4)!=0)grid.setBoundaryCover(3,x,15,z);}
                }
            }
            for(int y=0;y<16;y++){
                int yOff=(y+1)*P+1;
                for(int x=0;x<16;x++){
                    int nc=window[yOff+x];if(nc!=unknown){int id=nc>>>8;if(id<covLen&&(cover[id]&32)!=0)grid.setBoundaryCover(4,x,y,0);}
                    int sc=window[yOff+17*W+x];if(sc!=unknown){int id=sc>>>8;if(id<covLen&&(cover[id]&16)!=0)grid.setBoundaryCover(5,x,y,15);}
                }
            }
        }
        return true;
    }
    private static int lightOf(int cell,int unknown){return cell==dev.farfield.lod.ids.IdNode.UNKNOWN?unknown:cell&255;}
    private static int biomeAt(int[] noise,int x,int y,int z){return noise==null?-1:noise.length==1?noise[0]:noise[(x>>2)+(z>>2)*4+(y>>2)*16];}
    /** Tinted material of a state in one quart biome, at the section centre; cached per (state, biome, channel) for the generation. */
    private MaterialResolver.CaptureMaterial idTinted(IdBakeTable t,Resources r,dev.farfield.lod.ids.IdPalette palette,int id,int biome,boolean fluid,dev.farfield.lod.hierarchy.LodNodeKey key){
        long cacheKey=(long)id<<33|(biome&0xffffffffL)<<1|(fluid?1:0);
        var local=IdBakeTable.LOCAL_TINT.get();
        if(local.owner==null||local.owner.get()!=t||local.seen==null||local.seen.get()!=r){
            local.owner=new java.lang.ref.WeakReference<>(t);
            local.seen=new java.lang.ref.WeakReference<>(r);
            local.map.clear();
        }
        else if(local.map.size()>16384)local.map.clear();
        var fast=local.map.get(cacheKey);
        if(fast!=null)return fast;
        var cached=t.tinted.get(cacheKey);
        if(cached!=null){local.map.put(cacheKey,cached);return cached;}
        ID_BAKE_TINT_MISSES.increment();
        IdBiomes biomes=new IdBiomes(){
            public String biomeAt(int x,int y,int z){return biome<0?null:palette.biomeName(biome);}
            public String biomeName(int i){return i<0?null:palette.biomeName(i);}
            public int quartBiomeId(int x,int y,int z){return biome;}
        };
        var world=new IdTintWorld(r,biomes,cardinal,blend,fallback,key.y()*16,16);
        var pos=new BlockPos(key.x()*16+8,key.y()*16+8,key.z()*16+8);
        MaterialResolver.CaptureMaterial captured;
        synchronized(t){captured=fluid?t.fTemplate[id].capture(t.legacy[id],world,pos):t.template[id].capture(t.state[id],world,pos);}
        t.tinted.put(cacheKey,captured);
        local.map.put(cacheKey,captured);
        return captured;
    }
    /** Only biome tint is answered: vanilla's blended average over the blend radius at the asked block position. */
    private static final class IdTintWorld implements BlockAndTintGetter {
        private final Resources resources;private final IdBiomes biomes;private final CardinalLighting cardinal;private final int blend;
        private final Biome fallback;private final int minY,height;
        IdTintWorld(Resources resources,IdBiomes biomes,CardinalLighting cardinal,int blend,Biome fallback,int minY,int height){
            this.resources=resources;this.biomes=biomes;this.cardinal=cardinal;this.blend=blend;this.fallback=fallback;this.minY=minY;this.height=height;
        }
        private int[] ids=new int[0];private Biome[] byId=new Biome[0];
        private Biome biome(int id){
            if(id<0)return fallback;
            if(id>=byId.length)byId=java.util.Arrays.copyOf(byId,Math.max(id+1,byId.length*2));
            var biome=byId[id];
            if(biome==null){var key=biomes.biomeName(id);biome=key==null?null:resources.biomes().get(key);byId[id]=biome=biome==null?fallback:biome;}
            return biome;
        }
        @Override public int getBlockTint(BlockPos pos,ColorResolver resolver){
            if(dev.farfield.lod.facts.FastAppearance.ENABLED){
                int id=biomes.quartBiomeId(pos.getX(),pos.getY(),pos.getZ());
                if(id!=Integer.MIN_VALUE)return resolver.getColor(biome(id),pos.getX(),pos.getZ());
            }
            int red=0,green=0,blue=0,side=blend*2+1,count=side*side;
            if(ids.length<count)ids=new int[count];
            // Batched: one lookup of the quarts around the window, then the zoom per position (same biomes as biomeAt).
            if(biomes.biomeIdsAround(pos.getX()-blend,pos.getX()+blend,pos.getY(),pos.getZ()-blend,pos.getZ()+blend,ids)){
                for(int dz=0,i=0;dz<side;dz++)for(int dx=0;dx<side;dx++,i++){
                    int color=resolver.getColor(biome(ids[i]),pos.getX()-blend+dx,pos.getZ()-blend+dz);
                    red+=color>>16&255;green+=color>>8&255;blue+=color&255;
                }
                return 0xff000000|red/count<<16|green/count<<8|blue/count;
            }
            // Exact shortcut: when every candidate quart holds one biome, every zoomed position is that biome.
            String uniform=biomes.uniformAround(pos.getX()-blend,pos.getX()+blend,pos.getY(),pos.getZ()-blend,pos.getZ()+blend);
            Biome uniformBiome=uniform==null?null:resources.biomes().get(uniform);
            for(int z=pos.getZ()-blend;z<=pos.getZ()+blend;z++)for(int x=pos.getX()-blend;x<=pos.getX()+blend;x++){
                String key=uniformBiome!=null?uniform:biomes.biomeAt(x,pos.getY(),z);Biome biome=uniformBiome!=null?uniformBiome:key==null?null:resources.biomes().get(key);
                int color=resolver.getColor(biome==null?fallback:biome,x,z);
                red+=color>>16&255;green+=color>>8&255;blue+=color&255;
            }
            return 0xff000000|red/count<<16|green/count<<8|blue/count;
        }
        @Override public CardinalLighting cardinalLighting(){return cardinal;}
        @Override public LevelLightEngine getLightEngine(){return LevelLightEngine.EMPTY;}
        @Override public int getBrightness(LightLayer layer,BlockPos pos){return layer==LightLayer.SKY?15:0;}
        @Override public int getRawBrightness(BlockPos pos,int darkening){return Math.max(0,15-darkening);}
        @Override public BlockEntity getBlockEntity(BlockPos pos){return null;}
        @Override public BlockState getBlockState(BlockPos pos){return Blocks.AIR.defaultBlockState();}
        @Override public FluidState getFluidState(BlockPos pos){return Blocks.AIR.defaultBlockState().getFluidState();}
        @Override public int getHeight(){return height;}
        @Override public int getMinY(){return minY;}
    }
    private static final class FastBiomeTintWorld implements BlockAndTintGetter {
        private final CardinalLighting cardinal;
        private Biome biome;
        FastBiomeTintWorld(CardinalLighting cardinal) { this.cardinal = cardinal; }
        void setBiome(Biome biome) { this.biome = biome; }
        @Override public int getBlockTint(BlockPos pos, ColorResolver resolver) {
            return resolver.getColor(biome, pos.getX(), pos.getZ());
        }
        @Override public CardinalLighting cardinalLighting() { return cardinal; }
        @Override public LevelLightEngine getLightEngine() { return LevelLightEngine.EMPTY; }
        @Override public int getBrightness(LightLayer layer, BlockPos pos) { return layer == LightLayer.SKY ? 15 : 0; }
        @Override public int getRawBrightness(BlockPos pos, int darkening) { return Math.max(0, 15 - darkening); }
        @Override public BlockEntity getBlockEntity(BlockPos pos) { return null; }
        @Override public BlockState getBlockState(BlockPos pos) { return Blocks.AIR.defaultBlockState(); }
        @Override public FluidState getFluidState(BlockPos pos) { return Blocks.AIR.defaultBlockState().getFluidState(); }
        @Override public int getHeight() { return 16; }
        @Override public int getMinY() { return 0; }
    }
    public static long[] bakeStageNanos(){var out=new long[6];for(int i=0;i<6;i++)out[i]=BAKE_STAGE_NANOS.get(i);return out;}
    private static final Class<?> WATER_TINT=FluidTintSources.water().getClass();
    private static final Class<?> CONSTANT_FLUID_TINT=FluidTintSources.constant(0).getClass();

    public TerrainRebaker(ClientLevel environment) {
        requireClientThread(); cardinal=environment.cardinalLighting();
        gpuTintWorld=new FastBiomeTintWorld(cardinal);
        blend=Math.clamp(Minecraft.getInstance().options.biomeBlendRadius().get(),0,7);
        ambientOcclusion=Minecraft.getInstance().options.ambientOcclusion().get();
        var registry=environment.registryAccess().lookupOrThrow(Registries.BIOME);
        fallback=registry.get(Identifier.withDefaultNamespace("plains")).orElseThrow().value();
        biomeLookup=key->{var id=Identifier.tryParse(key);return id==null?fallback:registry.get(id).map(holder->holder.value()).orElse(fallback);};
    }
    public int biomeBlendRadius() { return blend; }
    public PreparedBake prepare(WorldSectionFacts facts) { return prepareColumn(List.of(facts)); }
    /** As {@link #prepare(WorldSectionFacts)}; with {@code deferScan} the cell scan runs in {@link PreparedBake#bake()}. */
    public PreparedBake prepare(WorldSectionFacts facts,boolean deferScan) { return prepareColumn(List.of(facts),1,deferScan); }

    /** Returns null while inputs/models are pending. Call again with the same facts under a client budget. */
    public PreparedBake prepareColumn(List<WorldSectionFacts> input) {
        return prepareColumn(input,1,false);
    }
    /** Representative cells use resource materials/tint/light without inventing native model detail. */
    public PreparedBake prepareCoarse(WorldSectionFacts facts,int scale){
        if(scale<2||scale>128||Integer.bitCount(scale)!=1)throw new IllegalArgumentException("Invalid coarse scale");
        return prepareColumn(List.of(facts),scale,false);
    }
    private PreparedBake prepareColumn(List<WorldSectionFacts> input,int scale,boolean deferScan){
        requireClientThread(); MaterialResolver.pump();
        if(preparing==null || !preparing.input.equals(input) || preparing.generation!=MaterialResolver.generation()||preparing.scale!=scale
                ||preparing.deferScan!=deferScan)
            preparing=new Preparation(input,scale,deferScan);
        try {
            if(!preparing.advance())return null;
        } catch(MaterialResolver.PendingModelException pending) {
            // Resolving a canonical template can enqueue a projection even when
            // the source palette's spelling was already prepared. Keep the same
            // bounded preparation instead of treating asynchronous work as failure.
            preparing.modelsPending=true;
            return null;
        }
        var result=preparing.finish();
        if(scale==1)publish(preparing);
        preparing=null;return result;
    }
    /** Client thread: merge a finished preparation's resolutions into the worker-visible snapshot. */
    private void publish(Preparation done){
        publish(done.generation,done.resolutions,done.resolvedBiomes,done.templates,done.tintSources,done.fluidModels,done.unsafe);
    }
    private void publish(long resolvedGeneration,Map<String,KeyResolution> resolutions,Map<String,Biome> resolvedBiomes,
                         Map<BlockState,MaterialResolver.CaptureTemplate> resolvedTemplates,Map<BlockState,List<BlockTintSource>> tintSources,
                         Map<Fluid,FluidModel> fluidModels,java.util.Set<BlockState> unsafe){
        long generation=MaterialResolver.generation();if(resolvedGeneration!=generation)return;
        var current=resources;if(current!=null&&current.generation!=generation)current=null;
        boolean grows=current==null;
        if(!grows)for(var key:resolutions.keySet())if(!current.keys.containsKey(key)){grows=true;break;}
        if(!grows)for(var key:resolvedBiomes.keySet())if(!current.biomes.containsKey(key)){grows=true;break;}
        if(!grows)return;
        var keys=new HashMap<String,KeyResolution>(current==null?Map.of():current.keys);
        var states=new IdentityHashMap<BlockState,StateResources>(current==null?Map.of():current.states);
        var biomes=new HashMap<String,Biome>(current==null?Map.of():current.biomes);
        keys.putAll(resolutions);biomes.putAll(resolvedBiomes);
        for(var entry:resolvedTemplates.entrySet()){
            var state=entry.getKey();var fluid=state.getFluidState().isEmpty()?null:state.getFluidState().getType();
            states.putIfAbsent(state,new StateResources(entry.getValue(),tintSources.getOrDefault(state,List.of()),fluid,
                    fluid==null?null:fluidModels.get(fluid),!unsafe.contains(state)));
        }
        Function<BlockState,BlockStateModel> models=current!=null?current.models:Minecraft.getInstance().getModelManager().getBlockStateModelSet()::get;
        resources=new Resources(generation,models,java.util.Collections.unmodifiableMap(keys),java.util.Collections.unmodifiableMap(states),java.util.Collections.unmodifiableMap(biomes));
        resourcesVersion++;
    }
    /** Any thread: adds the block-state and biome keys of assembled facts that the published snapshot does not resolve yet. */
    public void collectMissing(WorldSectionFacts facts,java.util.Set<String> states,java.util.Set<String> biomes){
        var r=resources;boolean stale=r==null||r.generation!=MaterialResolver.generation();
        for(String key:facts.blockKeys())if(!key.equals("minecraft:air")&&(stale||!r.keys.containsKey(key)))states.add(key);
        for(String key:facts.biomeKeys())if(key!=null&&(stale||!r.biomes.containsKey(key)))biomes.add(key);
    }
    /** Any thread: adds this core's block-state and biome keys that the published snapshot does not resolve yet. */
    public void collectMissing(dev.farfield.lod.facts.CoreSectionSource core,java.util.Set<String> states,java.util.Set<String> biomes){
        var r=resources;boolean stale=r==null||r.generation!=MaterialResolver.generation();
        for(String key:core.blockPalette())if(!key.equals("minecraft:air")&&(stale||!r.keys.containsKey(key)))states.add(key);
        String lastBiome=null;
        for(String key:core.noiseBiomes()){
            if(key==null||key.equals(lastBiome))continue;
            lastBiome=key;
            if(stale||!r.biomes.containsKey(key))biomes.add(key);
        }
        // Assembled facts always carry this placeholder biome.
        if(stale||!r.biomes.containsKey("minecraft:plains"))biomes.add("minecraft:plains");
    }
    /**
     * Client thread: resolve keys exactly as a preparation does and publish them for bake workers. A state key is published
     * only once every state it adds has its material template; the keys still waiting for a model projection are returned.
     */
    public java.util.Set<String> warmKeys(java.util.Collection<String> stateKeys,java.util.Collection<String> biomeKeys){
        requireClientThread();
        if(stateKeys.size()>32||MaterialResolver.needsPump())MaterialResolver.pumpWarmup();else MaterialResolver.pump();
        if(stateKeys.isEmpty()&&biomeKeys.isEmpty())return java.util.Set.of();
        long generation=MaterialResolver.generation();
        var resolutions=new HashMap<String,KeyResolution>();var resolvedBiomes=new HashMap<String,Biome>();
        var templates=new IdentityHashMap<BlockState,MaterialResolver.CaptureTemplate>();var tints=new IdentityHashMap<BlockState,List<BlockTintSource>>();
        var fluidModels=new IdentityHashMap<Fluid,FluidModel>();var unsafe=java.util.Collections.newSetFromMap(new IdentityHashMap<BlockState,Boolean>());
        var waiting=new java.util.HashSet<String>();
        for(String key:stateKeys){
            if(key.equals("minecraft:air"))continue; // a preparation never resolves the pre-seeded air key
            var state=state(key);var added=new ArrayList<BlockState>(2);var addedKeys=new ArrayList<String>(2);
            if(state!=null){added.add(state);addedKeys.add(key);if(!state.getFluidState().isEmpty()){
                var legacy=state.getFluidState().createLegacyBlock();added.add(legacy);addedKeys.add(MaterialResolver.key(legacy));
            }}
            boolean ready=true;
            for(var resolved:added){
                if(!resolved.getBlock().getClass().getName().startsWith("net.minecraft.world.level.block."))unsafe.add(resolved);
                if(!resolved.getFluidState().isEmpty()&&!resolved.getFluidState().getType().getClass().getName().startsWith("net.minecraft.world.level.material."))unsafe.add(resolved);
                if(templates.containsKey(resolved))continue;
                try{
                    if(!MaterialResolver.prepare(MaterialResolver.key(resolved))){ready=false;continue;}
                    var template=MaterialResolver.snapshot(resolved);templates.put(resolved,template);tints.put(resolved,template.sources());
                    for(var source:template.sources())if(!standardTint(source))unsafe.add(resolved);
                    if(template.fluid()!=null&&!standardTint(template.fluid().fluidTintSource()))unsafe.add(resolved);
                    if(!resolved.getFluidState().isEmpty()){
                        var fluid=Minecraft.getInstance().getModelManager().getFluidStateModelSet().get(resolved.getFluidState());
                        fluidModels.put(resolved.getFluidState().getType(),fluid);
                        if(fluid.customRenderer()!=null||!standardTint(fluid.fluidTintSource()))unsafe.add(resolved);
                    }
                }catch(MaterialResolver.PendingModelException pending){ready=false;}
            }
            if(ready)resolutions.put(key,new KeyResolution(state,List.copyOf(added),List.copyOf(addedKeys)));else waiting.add(key);
        }
        for(String key:biomeKeys)resolvedBiomes.computeIfAbsent(key,this::biome);
        if(!resolutions.isEmpty()||!resolvedBiomes.isEmpty())
            publish(generation,resolutions,resolvedBiomes,templates,tints,fluidModels,unsafe);
        return waiting;
    }
    /**
     * Any thread: the preparation the client would produce for one section, built from the published snapshot, with the
     * cell scan deferred to {@link PreparedBake#bake()}. Null when anything is unresolved or not background safe.
     */
    public PreparedBake prepareOffThread(WorldSectionFacts facts){return prepareOffThread(facts,1);}
    /**
     * As {@link #prepareOffThread(WorldSectionFacts)} for a representative coarse bake at {@code scale}: like the client
     * preparation, no native models, no biome blend and no cell scan.
     */
    public PreparedBake prepareOffThread(WorldSectionFacts facts,int scale){
        if(scale<1||scale>128||Integer.bitCount(scale)!=1)throw new IllegalArgumentException("Invalid bake scale");
        var r=resources;if(r==null||r.generation!=MaterialResolver.generation())return null;
        var resolvedStates=new HashMap<String,BlockState>();resolvedStates.put("minecraft:air",Blocks.AIR.defaultBlockState());
        var keys=new IdentityHashMap<BlockState,String>();var templates=new IdentityHashMap<BlockState,MaterialResolver.CaptureTemplate>();
        var tints=new IdentityHashMap<BlockState,List<BlockTintSource>>();var fluidModels=new IdentityHashMap<Fluid,FluidModel>();
        for(var key:facts.blockKeys()){
            if(resolvedStates.containsKey(key))continue;
            var resolution=r.keys.get(key);if(resolution==null)return null;
            resolvedStates.put(key,resolution.state());
            for(int i=0;i<resolution.added().size();i++){
                var state=resolution.added().get(i);var res=r.states.get(state);
                if(res==null||!res.safe())return null;
                keys.putIfAbsent(state,resolution.addedKeys().get(i));templates.put(state,res.template());tints.put(state,res.tints());
                if(res.fluidModel()!=null)fluidModels.put(res.fluidType(),res.fluidModel());
            }
        }
        var biomes=new HashMap<String,Biome>();
        for(var key:facts.biomeKeys()){if(biomes.containsKey(key))continue;var biome=r.biomes.get(key);if(biome==null)return null;biomes.put(key,biome);}
        var sections=List.of(facts);boolean coarse=scale>1,skipNative=coarse||dev.farfield.client.ModelBakeMode.shared();
        return new PreparedBake(sections,r.generation,java.util.Collections.unmodifiableMap(resolvedStates),Map.copyOf(biomes),Map.copyOf(keys),
                Map.copyOf(templates),Map.copyOf(fluidModels),new FrozenBlockColors(tints),new BlockStateModel[skipNative?0:4096],true,cardinal,coarse?0:blend,fallback,
                0,skipNative?0:estimateQuads(sections,resolvedStates),ambientOcclusion,scale,skipNative?null:r.models,numericRegistry(r.generation));
    }
    public boolean preparationWaitingForModels() { return preparing!=null && preparing.modelsPending; }
    public void cancelPreparation() { requireClientThread(); preparing=null; }

    /** Compatibility/diagnostic entry: projection may still be pending; callers retry, never join workers. */
    public VoxelTile bake(WorldSectionFacts facts) { return bakeColumn(List.of(facts)); }
    public VoxelTile bakeColumn(List<WorldSectionFacts> input) {
        var prepared=prepareColumn(input);
        if(prepared==null)throw new MaterialResolver.PendingModelException();
        return prepared.bake();
    }
    private BlockState state(String key) {
        if(states.containsKey(key))return states.get(key);
        BlockState state;
        try {state=BlockStateParser.parseForBlock(BuiltInRegistries.BLOCK,key,false).blockState();}
        catch(CommandSyntaxException missing){state=null;}
        if(states.size()>=8192)states.clear();states.put(key,state);return state;
    }
    private Biome biome(String key) {
        if(biomes.size()>=1024 && !biomes.containsKey(key))biomes.clear();
        return biomes.computeIfAbsent(key,biomeLookup);
    }
    private static boolean standardTint(BlockTintSource source) {
        if(source==null)return true;
        String name=source.getClass().getName();
        return name.startsWith("net.minecraft.client.color.block.BlockTintSources$")
                || source.getClass()==WATER_TINT
                || source.getClass()==CONSTANT_FLUID_TINT;
    }

    private final class Preparation {
        final List<WorldSectionFacts> input,sections;
        final long generation=MaterialResolver.generation();
        final Map<String,BlockState> resolvedStates=new HashMap<>();
        final Map<String,Biome> resolvedBiomes=new HashMap<>();
        final Map<BlockState,String> keys=new IdentityHashMap<>();
        final Map<BlockState,MaterialResolver.CaptureTemplate> templates=new IdentityHashMap<>();
        final Map<Fluid,FluidModel> fluidModels=new IdentityHashMap<>();
        final Map<BlockState,List<BlockTintSource>> tintSources=new IdentityHashMap<>();
        final Map<String,KeyResolution> resolutions=new HashMap<>();
        final java.util.Set<BlockState> unsafe=java.util.Collections.newSetFromMap(new IdentityHashMap<>());
        final FrozenNativeModels snapshots=new FrozenNativeModels();
        final BlockStateModel[] nativeModels;
        final List<BlockState> needed=new ArrayList<>();
        final List<String> stateKeys=new ArrayList<>(),biomeKeys=new ArrayList<>();
        final FactsWorld world;
        final int originX,originZ,minY,count,scale;
        final boolean deferScan;
        Function<BlockState,BlockStateModel> deferredModels;
        int stateCursor,biomeCursor,modelCursor,cellCursor; long potentialQuads;
        boolean backgroundSafe=true,modelsPending;
        Preparation(List<WorldSectionFacts> input,int scale,boolean deferScan) {
            if(input.isEmpty())throw new IllegalArgumentException("Cannot rebake an empty source column");
            this.input=List.copyOf(input);this.scale=scale;this.deferScan=deferScan;
            sections=input.stream().sorted(java.util.Comparator.comparingInt(f->f.key().y())).toList();
            var first=sections.getFirst();
            var stateNames=new java.util.LinkedHashSet<String>();var biomeNames=new java.util.LinkedHashSet<String>();
            for(int i=0;i<sections.size();i++) {
                var fact=sections.get(i);
                if(fact.key().level()!=0 || fact.key().x()!=first.key().x() || fact.key().z()!=first.key().z()
                        || fact.key().y()!=first.key().y()+i || fact.dimensionMinY()!=first.dimensionMinY()
                        || fact.dimensionHeight()!=first.dimensionHeight() || fact.hasSky()!=first.hasSky())
                    throw new IllegalArgumentException("Inconsistent source column");
                for(var name:fact.blockKeys())stateNames.add(name);
                for(var name:fact.biomeKeys())biomeNames.add(name);
            }
            stateKeys.addAll(stateNames);biomeKeys.addAll(biomeNames);
            resolvedStates.putIfAbsent("minecraft:air",Blocks.AIR.defaultBlockState());
            world=new FactsWorld(sections,resolvedStates,resolvedBiomes,cardinal,scale>1?0:blend,fallback,scale);
            originX=first.key().x()*16;originZ=first.key().z()*16;minY=first.key().originBlockY();
            count=Math.multiplyExact(sections.size(),4096);nativeModels=new BlockStateModel[scale>1||dev.farfield.client.ModelBakeMode.shared()?0:count];
        }
        void add(BlockState state,String key) {
            if(keys.putIfAbsent(state,key)==null)needed.add(state);
            if(!state.getBlock().getClass().getName().startsWith("net.minecraft.world.level.block.")){backgroundSafe=false;unsafe.add(state);}
            if(!state.getFluidState().isEmpty() && !state.getFluidState().getType().getClass().getName().startsWith("net.minecraft.world.level.material.")){backgroundSafe=false;unsafe.add(state);}
        }
        boolean advance() {
            modelsPending=false;long deadline=System.nanoTime()+2_000_000;int operations=0;
            while(stateCursor<stateKeys.size() && operations++<64 && System.nanoTime()<deadline) {
                String key=stateKeys.get(stateCursor++);
                if(resolvedStates.containsKey(key))continue;
                var state=state(key);resolvedStates.put(key,state);
                var added=new ArrayList<BlockState>(2);var addedKeys=new ArrayList<String>(2);
                if(state!=null) {add(state,key);added.add(state);addedKeys.add(key);if(!state.getFluidState().isEmpty()) {
                    var legacy=state.getFluidState().createLegacyBlock();var legacyKey=MaterialResolver.key(legacy);
                    add(legacy,legacyKey);added.add(legacy);addedKeys.add(legacyKey);
                }}
                resolutions.put(key,new KeyResolution(state,List.copyOf(added),List.copyOf(addedKeys)));
            }
            if(stateCursor<stateKeys.size())return false;
            while(biomeCursor<biomeKeys.size() && operations++<96 && System.nanoTime()<deadline) {
                String key=biomeKeys.get(biomeCursor++);resolvedBiomes.computeIfAbsent(key,TerrainRebaker.this::biome);
            }
            if(biomeCursor<biomeKeys.size())return false;
            operations=0;
            while(modelCursor<needed.size() && operations++<32 && System.nanoTime()<deadline) {
                var state=needed.get(modelCursor);String key=MaterialResolver.key(state);
                if(templates.containsKey(state)) {modelCursor++;continue;}
                if(!MaterialResolver.prepare(key)) {modelsPending=true;modelCursor++;continue;}
                var template=MaterialResolver.snapshot(state); templates.put(state,template);
                tintSources.put(state,template.sources());
                for(var source:template.sources())if(!standardTint(source)){backgroundSafe=false;unsafe.add(state);}
                if(template.fluid()!=null && !standardTint(template.fluid().fluidTintSource())){backgroundSafe=false;unsafe.add(state);}
                if(!state.getFluidState().isEmpty()) {
                    var fluid=Minecraft.getInstance().getModelManager().getFluidStateModelSet().get(state.getFluidState());
                    fluidModels.put(state.getFluidState().getType(),fluid);
                    if(fluid.customRenderer()!=null || !standardTint(fluid.fluidTintSource())){backgroundSafe=false;unsafe.add(state);}
                }
                modelCursor++;
            }
            if(modelCursor<needed.size()) {modelsPending=false;return false;}
            if(templates.size()<needed.size()) {modelCursor=0;modelsPending=true;return false;}
            modelsPending=false;
            if(!dev.farfield.client.ModelBakeMode.needsNativeScan(backgroundSafe,scale))return true;
            if(deferScan){
                // Resource state is read here; cells are scanned by the bake worker against this model set.
                if(deferredModels==null){var set=Minecraft.getInstance().getModelManager().getBlockStateModelSet();deferredModels=set::get;potentialQuads=estimateQuads();}
                return true;
            }
            var pos=new BlockPos.MutableBlockPos();int advanced=0;
            Function<BlockState,BlockStateModel> models=Minecraft.getInstance().getModelManager().getBlockStateModelSet()::get;
            while(cellCursor<count && advanced++<256 && System.nanoTime()<deadline) {
                try {potentialQuads+=freezeCell(cellCursor++,pos,world,models,snapshots,nativeModels,originX,minY,originZ);}
                catch(FrozenNativeModels.CapacityException limit) {backgroundSafe=false;return true;}
            }
            return cellCursor==count;
        }
        /** Scheduling estimate for a deferred scan: six faces per model cell, sixteen per fluid cell. */
        private long estimateQuads(){return TerrainRebaker.estimateQuads(sections,resolvedStates);}
        PreparedBake finish() {
            return new PreparedBake(sections,generation,java.util.Collections.unmodifiableMap(new HashMap<>(resolvedStates)),
                    Map.copyOf(resolvedBiomes),Map.copyOf(keys),Map.copyOf(templates),Map.copyOf(fluidModels),new FrozenBlockColors(tintSources),
                    nativeModels,backgroundSafe,cardinal,scale>1?0:blend,fallback,snapshots.estimatedBytes(),potentialQuads,ambientOcclusion,scale,
                    backgroundSafe&&scale==1?deferredModels:null,numericRegistry(generation));
        }
    }
    /** Scheduling estimate for a deferred scan: six faces per model cell, sixteen per fluid cell. */
    private static long estimateQuads(List<WorldSectionFacts> sections,Map<String,BlockState> resolvedStates){
        long quads=0;
        for(var section:sections){
            var keys=section.blockStates();var weight=new int[keys.length];
            for(int i=0;i<keys.length;i++){var state=resolvedStates.get(keys[i]);
                if(state==null||state.isAir())continue;
                weight[i]=(state.getRenderShape()==RenderShape.MODEL?6:0)+(state.getFluidState().isEmpty()?0:16);}
            for(int y=0;y<16;y++)for(int z=0;z<16;z++)for(int x=0;x<16;x++){int id=section.blockIdAt(x,y,z);if(id>=0)quads+=weight[id];}
        }
        return quads;
    }
    /** Freezes one cell's native model; returns its potential quad count. Shared by client and worker scans. */
    private static long freezeCell(int index,BlockPos.MutableBlockPos pos,BlockAndTintGetter world,Function<BlockState,BlockStateModel> models,
                                   FrozenNativeModels snapshots,BlockStateModel[] out,int originX,int minY,int originZ){
        int x=index&15,z=(index>>>4)&15,y=index>>>8;
        pos.set(originX+x,minY+y,originZ+z);var state=world.getBlockState(pos);
        if(state.isAir())return 0;
        boolean fluid=!state.getFluidState().isEmpty();
        if(!fluid && state.getRenderShape()!=RenderShape.MODEL)return 0;
        long quads=fluid?16:0;
        if(state.getRenderShape()==RenderShape.MODEL) {
            try {
                var source=models.apply(state);
                // Persist only resource-defined static block-state geometry for
                // block entities. A custom model may inspect unsaved entity data.
                if(state.hasBlockEntity() && !source.getClass().getName().startsWith("net.minecraft.client.resources.model.")
                        && !source.getClass().getName().startsWith("net.minecraft.client.renderer.block.dispatch."))
                    return quads;
                var frozen=snapshots.capture(source,world,pos,state);out[index]=frozen;
                quads+=FrozenNativeModels.quadCount(frozen);
            } catch(FrozenNativeModels.CapacityException limit) {throw limit;}
            catch(RuntimeException unsupported) {out[index]=null;}
        }
        return quads;
    }

    /** Never calls BlockColors.register: Sodium hooks that method as a global registration event. */
    private static final class FrozenBlockColors extends BlockColors {
        private final Map<BlockState,List<BlockTintSource>> sources;
        FrozenBlockColors(Map<BlockState,List<BlockTintSource>> sources) { this.sources=Map.copyOf(sources); }
        @Override public List<BlockTintSource> getTintSources(BlockState state) { return sources.getOrDefault(state,List.of()); }
        @Override public BlockTintSource getTintSource(BlockState state,int layer) {
            var values=getTintSources(state);return layer<0 || layer>=values.size()?null:values.get(layer);
        }
    }

    /** A bake's kernel input and output arrays, between {@link PreparedBake#kernelInput} and {@link PreparedBake#bake(KernelInput)}. */
    public static final class KernelInput implements dev.farfield.client.render.VulkanBakeKernel.Work {
        final NumericBakeInput numeric;final BakeKernel.Snapshot snapshot;final BakeKernel.Output output=new BakeKernel.Output();
        private volatile boolean gpu;private volatile Runnable resume;
        KernelInput(NumericBakeInput numeric,BakeKernel.Snapshot snapshot){this.numeric=numeric;this.snapshot=snapshot;}
        /** Runs once the GPU has answered (or declined): on the render thread. */
        public void onDone(Runnable resume){this.resume=resume;}
        @Override public long[] window(){return numeric.cells();}
        @Override public int[] entries(){return snapshot.entries();}
        @Override public int[] kind(){return output.kind;}
        @Override public int[] metadata(){return output.metadata;}
        @Override public long[] appearance(){return output.appearance;}
        @Override public long[] faces(){return output.faces;}
        @Override public void done(boolean gpu){this.gpu=gpu;var next=resume;if(next!=null)next.run();}
    }
    public static final class PreparedBake {
        private final List<WorldSectionFacts> sections;
        private final long generation;
        private final Map<String,BlockState> states;
        private final Map<String,Biome> biomes;
        private final Map<BlockState,String> keys;
        private final Map<BlockState,MaterialResolver.CaptureTemplate> templates;
        private final Map<Fluid,FluidModel> fluidModels;
        private final BlockColors colors;
        private final BlockStateModel[] nativeModels;
        private final boolean backgroundSafe;
        private final boolean ambientOcclusion;
        private final CardinalLighting cardinal;
        private final int blend;
        private final int scale;
        private final Biome fallback;
        private final long modelBytes,potentialQuads;
        private final Function<BlockState,BlockStateModel> deferredModels;
        private final BakeRegistry.View numericRegistry;
        private PreparedBake(List<WorldSectionFacts> sections,long generation,Map<String,BlockState> states,Map<String,Biome> biomes,
                             Map<BlockState,String> keys,Map<BlockState,MaterialResolver.CaptureTemplate> templates,Map<Fluid,FluidModel> fluidModels,
                             BlockColors colors,BlockStateModel[] nativeModels,boolean backgroundSafe,CardinalLighting cardinal,int blend,Biome fallback,
                             long modelBytes,long potentialQuads,boolean ambientOcclusion,int scale,Function<BlockState,BlockStateModel> deferredModels,BakeRegistry registry) {
            this.deferredModels=deferredModels;
            this.numericRegistry=backgroundSafe?registry.view(states,biomes):null;
            this.sections=sections;this.generation=generation;this.states=states;this.biomes=biomes;this.keys=keys;this.templates=templates;
            this.fluidModels=fluidModels;this.colors=colors;this.nativeModels=nativeModels;this.backgroundSafe=backgroundSafe;
            this.cardinal=cardinal;this.blend=blend;this.fallback=fallback;this.modelBytes=modelBytes;this.potentialQuads=potentialQuads;
            this.ambientOcclusion=ambientOcclusion;this.scale=scale;
        }
        public boolean backgroundSafe() {return backgroundSafe;}
        public long potentialQuads() {return potentialQuads;}
        public long generation() {return generation;}
        public long estimatedBytes() {return sections.stream().mapToLong(WorldSectionFacts::estimatedBytes).sum()+modelBytes+nativeModels.length*8L+templates.size()*256L;}
        /** Scheduling charge, not a JVM/native allocator hard limit. */
        public long estimatedWorkBytes() {if(dev.farfield.client.ModelBakeMode.sharedFor(backgroundSafe))return Math.min(48L*1024*1024,estimatedBytes()+4L*1024*1024);if(!backgroundSafe)return 48L*1024*1024;return Math.min(48L*1024*1024,estimatedBytes()+2L*1024*1024+(scale==1&&dev.farfield.client.material.NativeGeometryReuse.ENABLED?dev.farfield.client.material.NativeGeometryReuse.WORK_BYTES:0)+Math.min(65536,potentialQuads)*QUAD_WORK_BYTES+nativeModels.length*64L);}
        public VoxelTile bake() {
            if(dev.farfield.client.ModelBakeMode.sharedFor(backgroundSafe)){
                VoxelTile result=bake(false,false,Boolean.parseBoolean(System.getProperty("farfield.sharedNumeric","true")));SHARED_MODEL_BAKES.increment();return result;
            }
            return bake(true,false,false);
        }
        /** The same cells, materials and light without native model detail: every block is its full-cell proxy. */
        public VoxelTile bakePreview() {return bake(false,true,false);}
        /** Same shared representation with the scalar lookup path, for differential diagnostics. */
        public VoxelTile bakeSharedReference() {
            if(!backgroundSafe)throw new IllegalStateException("Reference requires a frozen shared bake");
            return bake(false,false,false);
        }
        private VoxelTile bake(boolean detail,boolean preview,boolean numeric) {
            var tile=bake(detail,preview,numeric,true,null);
            if(BAKE_DIFF>0&&numeric&&(FLUID_NUMERIC_LIGHT||TINT_PLANE_REUSE||TINT_CORE_PLANE||STATE_TABLE||BAKE_KERNEL)&&DIFF_SEQUENCE.incrementAndGet()%BAKE_DIFF==0)
                diff(tile,bake(detail,preview,numeric,false,null));
            return tile;
        }
        /**
         * farfield.gpuBake, first half: the kernel input of this bake (its own numeric window and the table entries it
         * needs), for {@link dev.farfield.client.render.VulkanBakeKernel}. Null when the bake would not run the kernel.
         * The bake itself is then {@link #bake(KernelInput)}, with the GPU's words or, without them, the Java kernel.
         */
        public KernelInput kernelInput(){
            if(!BAKE_KERNEL||!backgroundSafe||numericRegistry==null||sections.size()!=1||scale!=1||ENCLOSED_DARK||PROFILE_CELLS||BAKE_CENSUS||UNIFORM_SOLID
                    ||!dev.farfield.client.ModelBakeMode.sharedFor(backgroundSafe)||!Boolean.parseBoolean(System.getProperty("farfield.sharedNumeric","true"))
                    ||!Boolean.parseBoolean(System.getProperty("farfield.globalBakeIds","true"))||!Boolean.parseBoolean(System.getProperty("farfield.paletteCapture","true"))
                    ||generation!=MaterialResolver.generation())return null;
            var world=new FactsWorld(sections,states,biomes,cardinal,blend,fallback,scale);world.corePlane=TINT_CORE_PLANE;
            var numeric=new NumericBakeInput(sections,LIT_FRONTIER,numericRegistry,world.tintMargin(),false);
            return new KernelInput(numeric,kernelSnapshot(numeric,world));
        }
        /** As bake(), with the kernel words of {@code input} (the GPU's when it wrote them). */
        public VoxelTile bake(KernelInput input){
            var tile=bake(false,false,true,true,input);SHARED_MODEL_BAKES.increment();
            if(BAKE_DIFF>0&&DIFF_SEQUENCE.incrementAndGet()%BAKE_DIFF==0)diff(tile,bake(false,false,true,false,null));
            return tile;
        }
        /** Table entries for every state of the window's core, added to the registry's table if missing. */
        private BakeKernel.Snapshot kernelSnapshot(NumericBakeInput numeric,FactsWorld world){
            var table=numericRegistry.kernel();var snapshot=table.current();
            int[] missing=null;int count=0;
            for(int i=0;i<4096;i++){
                int id=NumericBakeInput.block(numeric.cell(NumericBakeInput.coreIndex(i&15,i>>>8,(i>>>4)&15)));
                if(id<0||snapshot.has(id))continue;
                if(missing==null)missing=new int[16];
                boolean seen=false;for(int k=0;k<count;k++)if(missing[k]==id){seen=true;break;}
                if(seen)continue;
                if(count==missing.length)missing=java.util.Arrays.copyOf(missing,count*2);
                missing[count++]=id;
            }
            return count>0?table.ensure(missing,count,id->kernelEntry(id,world)):snapshot;
        }
        private void diff(VoxelTile fast,VoxelTile reference){
            try{
                DIFF_CHECKED.increment();
                if(!java.util.Arrays.equals(dev.farfield.lod.TileStorage.encode(fast),dev.farfield.lod.TileStorage.encode(reference))){
                    DIFF_MISMATCHED.increment();
                    if(DIFF_MISMATCHED.sum()<=5)dev.farfield.FarField.LOGGER.warn("FarField bake shortcut differs from the reference bake at {}",sections.getFirst().key());
                }
            }catch(java.io.IOException|RuntimeException failure){DIFF_ERRORS.increment();}
        }
        private VoxelTile bake(boolean detail,boolean preview,boolean numeric,boolean fast,KernelInput input) {
            if(!backgroundSafe)requireClientThread();
            if(generation!=MaterialResolver.generation())throw new CancellationException("Resource generation changed before bake");
            long stage=System.nanoTime(),detailNanos=0;
            var world=new FactsWorld(sections,states,biomes,cardinal,blend,fallback,scale);
            world.extrapolateUnknownLight=preview;world.reuseTintPlanes=fast&&TINT_PLANE_REUSE;world.corePlane=fast&&TINT_CORE_PLANE;
            if(numeric&&numericRegistry!=null&&Boolean.parseBoolean(System.getProperty("farfield.sharedTintPages","true")))world.sharedTints=numericRegistry.tints();
            if(numeric&&numericRegistry!=null&&Boolean.parseBoolean(System.getProperty("farfield.globalBakeIds","true")))
                world.numeric=input!=null?input.numeric:new NumericBakeInput(sections,LIT_FRONTIER,numericRegistry,fast?world.tintMargin():-1);
            else {
                world.resolvePalettes();
                if(numeric)world.numeric=new NumericBakeInput(sections,LIT_FRONTIER,(section,id)->world.palettes[section][id]!=null);
            }
            try {
            var first=sections.getFirst();int minY=first.key().originBlockY(),height=sections.size()*16;
            int originX=first.key().x()*16,originZ=first.key().z()*16;
            stage=bakeStage(0,stage);
            if(detail&&deferredModels!=null){
                var snapshots=new FrozenNativeModels();var scan=new BlockPos.MutableBlockPos();
                try {for(int index=0;index<nativeModels.length;index++)freezeCell(index,scan,world,deferredModels,snapshots,nativeModels,originX,minY,originZ);}
                catch(FrozenNativeModels.CapacityException limit) {throw new ClientPreparationRequired();}
                if(generation!=MaterialResolver.generation())throw new CancellationException("Resource generation changed during model scan");
            }
            stage=bakeStage(1,stage);
            if(UNIFORM_SOLID&&backgroundSafe&&scale==1&&sections.size()==1&&(!detail||deferredModels==null)){
                var uniform=uniformSolid(world,originX,minY,originZ);
                if(uniform!=null){if(BAKE_CENSUS){CENSUS.incrementAndGet(13);CENSUS.addAndGet(14,height/16);}bakeStage(2,stage);BAKE_STAGE_NANOS.incrementAndGet(5);UNIFORM_SOLID_BAKES.incrementAndGet();return withCover(uniform,world);}
            }
            // The fluid channel is created on its first fluid cell: most sections hold none.
            var solid=new ChunkCapture.Channel(height*256);ChunkCapture.Channel fluid=null;
            NativeDetailCapture details;
            if(scale>1||!detail)details=null;
            else if(backgroundSafe) {
                var access=new NativeDetailCapture.ModelAccess() {
                    @Override public String key(BlockState state) {return keys.get(state);}
                    @Override public BlockStateModel blockModel(BlockState state,BlockPos pos) {
                        int x=pos.getX()-originX,z=pos.getZ()-originZ,y=pos.getY()-minY;
                        var model=nativeModels[x+z*16+y*256];
                        if(model==null && !state.hasBlockEntity())throw new UnsupportedOperationException("Native model could not be frozen");return model;
                    }
                    @Override public FluidModel fluidModel(FluidState state) {return fluidModels.get(state.getType());}
                };
                var fallbackFluid=fluidModels.values().stream().findFirst().orElse(null);
                details=new NativeDetailCapture(world,world::known,first.key().x(),first.key().z(),minY,1,
                        new ModelBlockRenderer(ambientOcclusion,false,colors),new FluidRenderer(new FluidStateModelSet(fluidModels,fallbackFluid)),access);
            } else details=new NativeDetailCapture(world,world::known,first.key().x(),first.key().z(),minY,1);
            boolean bindCaptures=numeric&&Boolean.parseBoolean(System.getProperty("farfield.paletteCapture","true"));
            var captureWork=bindCaptures&&world.numeric.global()?CaptureWorkspace.acquire(world.numeric.states().length):null;
            try {
            var captures=bindCaptures?(captureWork!=null?captureWork.rows:capturePalettes(world.palettes)):null;
            var pos=new BlockPos.MutableBlockPos();var neighbour=new BlockPos.MutableBlockPos();
            byte[] censusFlags=BAKE_CENSUS&&fast?new byte[height*256]:null;boolean fluidLight=fast&&FLUID_NUMERIC_LIGHT&&numeric;
            BakeKernel.Output kernel=null;String[] kernelKeys=null;int[] kernelEntries=null;long kernelCells=0,kernelCpuCells=0;
            boolean kernelReady=fast&&BAKE_KERNEL&&backgroundSafe&&captureWork!=null&&height==16&&scale==1&&details==null&&!ENCLOSED_DARK&&!PROFILE_CELLS&&censusFlags==null;
            boolean census=EXPOSURE_CENSUS>0&&kernelReady&&CENSUS_SEQUENCE.incrementAndGet()%EXPOSURE_CENSUS==0;
            long[] cpuCells=census?new long[64]:null;long censusStarted=census?System.nanoTime():0,cpuNanos=0;
            if(kernelReady&&input!=null){
                if(input.gpu)GPU_KERNEL_BAKES.increment();else BakeKernel.run(input.numeric.cells(),input.snapshot.entries(),input.output);
                kernel=input.output;kernelKeys=input.snapshot.materialKeys();kernelEntries=input.snapshot.entries();KERNEL_BAKES.increment();
            }else if(kernelReady){
                var snapshot=kernelSnapshot(world.numeric,world);
                kernel=BakeKernel.Output.local();BakeKernel.run(world.numeric.cells(),snapshot.entries(),kernel);kernelKeys=snapshot.materialKeys();kernelEntries=snapshot.entries();
                if(dev.farfield.client.render.VulkanBakeKernel.sample())dev.farfield.client.render.VulkanBakeKernel.offer(new dev.farfield.client.render.VulkanBakeKernel.Job(
                        java.util.Arrays.copyOf(world.numeric.cells(),5832),snapshot.entries(),kernel.kind.clone(),kernel.metadata.clone(),kernel.appearance.clone(),kernel.faces.clone()));
                KERNEL_BAKES.increment();
            }
            if(census)EXPOSURE_LOCAL.get()[5]+=System.nanoTime()-censusStarted;
            long loopStarted=census?System.nanoTime():0;
            boolean stateTable=fast&&STATE_TABLE&&backgroundSafe;
            for(int y=0;y<height;y++)for(int z=0;z<16;z++)for(int x=0;x<16;x++) {
                if(kernel!=null){
                    int at=x+z*16+y*256,kind=kernel.kind[at];
                    if(kind==BakeKernel.SKIP)continue;
                    if(kind==BakeKernel.CELL){solid.setKernel(at,kernel.appearance[at],kernel.metadata[at],kernel.faces[at],kernelKeys);kernelCells++;continue;}
                    kernelCpuCells++;
                }
                long cpuStarted=census?System.nanoTime():0;
                if(census){int at=x+z*16+y*256;cpuCells[at>>>6]|=1L<<at;}
                try{
                pos.set(originX+x,minY+y,originZ+z);
                int numericIndex=numeric?NumericBakeInput.coreIndex(x,y,z):-1;
                var state=numeric?world.coreState(numericIndex,y>>4):world.resolvedState(pos);String key=null;
                if(state==null){
                    key=world.sourceState(pos);
                    if(key==null)throw new IllegalArgumentException("Unknown source inside section core at "+pos);
                }
                if(state!=null && state.isAir())continue;
                CaptureState capture=null;
                if(captures!=null&&state!=null){
                    int sourceId=NumericBakeInput.block(world.numeric.cell(numericIndex)),section=world.numeric.global()?0:y>>4;
                    capture=captures[section][sourceId];
                    if(capture==null){
                        capture=new CaptureState(state,templates.get(state));
                        if(captureWork!=null)captureWork.record(sourceId);
                        captures[section][sourceId]=capture;
                        if(!state.getFluidState().isEmpty()){
                            var legacy=state.getFluidState().createLegacyBlock();capture.fluid=new CaptureState(legacy,templates.get(legacy));
                            if(stateTable)capture.fluid.table();
                        }
                        if(stateTable)capture.table();
                    }
                }
                boolean tabled=capture!=null&&capture.tabled;
                boolean entityProxy=tabled?capture.entityProxy:state!=null && state.hasBlockEntity() && state.getRenderShape()==RenderShape.INVISIBLE;
                boolean visible=tabled?capture.visible:state==null || entityProxy || state.getRenderShape()!=RenderShape.INVISIBLE;
                boolean hasFluid=tabled?capture.hasFluid:state!=null && !state.getFluidState().isEmpty();
                if(!visible && !hasFluid)continue;
                if(censusFlags!=null){
                    int f=(visible?CENSUS_VISIBLE:0)|(hasFluid?CENSUS_FLUID:0)|(entityProxy?CENSUS_ENTITY:0)|(state==null?CENSUS_MISSING:0);
                    if(state!=null&&visible&&!entityProxy){var template=templates.get(state);if(template==null||!template.positionIndependent())f|=CENSUS_POSITION;}
                    censusFlags[x+z*16+y*256]=(byte)f;
                }
                boolean dark=ENCLOSED_DARK&&backgroundSafe&&state!=null&&!entityProxy&&!hasFluid&&enclosed(world,state,pos,neighbour);
                int index=x+z*16+y*256;
                boolean observe=PROFILE_CELLS&&(index&63)==((first.key().x()*31+first.key().y()*7+first.key().z())&63);
                long lightStarted=observe?dev.farfield.diagnostics.PerformanceMetrics.start():0;
                long sampled=!dark&&numeric&&state!=null&&!entityProxy?world.numeric.combinedLight(numericIndex,
                        tabled&&capture.emission>=0?capture.emission:state.getLightEmission(world,pos),
                        tabled&&capture.full>=0?capture.full==1:state.isCollisionShapeFullBlock(world,pos)):0;
                int light=dark?0:numeric&&state!=null&&!entityProxy?(int)(sampled>>>48):ChunkCapture.captureLight(world,pos);
                if(observe)dev.farfield.diagnostics.PerformanceMetrics.end(dev.farfield.diagnostics.PerformanceMetrics.Stage.CELL_LIGHT_SAMPLE,lightStarted);
                long materialStarted=observe?dev.farfield.diagnostics.PerformanceMetrics.start():0;
                if(state==null)solid.setMissing(index,key,light);
                else {
                    if(entityProxy)solid.setEntityProxy(index,state,world,pos,light);
                    else if(visible)set(solid,index,state,world,pos,light,dark,numeric?sampled:-1,capture);
                    if(hasFluid){
                        if(fluid==null)fluid=new ChunkCapture.Channel(height*256);
                        var fluidTable=tabled?capture.fluid:null;
                        var legacy=fluidTable!=null?fluidTable.state:state.getFluidState().createLegacyBlock();
                        // Same window and combine rule as the solid cell's sampled light, with the fluid block's own emission and shape.
                        long fluidSampled=fluidLight?world.numeric.combinedLight(numericIndex,
                                fluidTable!=null&&fluidTable.emission>=0?fluidTable.emission:legacy.getLightEmission(world,pos),
                                fluidTable!=null&&fluidTable.full>=0?fluidTable.full==1:legacy.isCollisionShapeFullBlock(world,pos)):-1;
                        set(fluid,index,legacy,world,pos,light,false,fluidSampled,capture==null?null:capture.fluid);
                        if(FLUID_SEAMS&&y==height-1){
                            var above=world.resolvedState(neighbour.set(pos.getX(),pos.getY()+1,pos.getZ()));
                            if(above!=null&&above.getFluidState().getType().isSame(state.getFluidState().getType()))fluid.continues(index,3);
                        }
                    }
                    if(details!=null){long detailStarted=System.nanoTime();details.captureCell(x,y,z,index);detailNanos+=System.nanoTime()-detailStarted;}
                }
                if(observe)dev.farfield.diagnostics.PerformanceMetrics.end(dev.farfield.diagnostics.PerformanceMetrics.Stage.CELL_MATERIAL_SAMPLE,materialStarted);
                }finally{if(census)cpuNanos+=System.nanoTime()-cpuStarted;}
            }
            if(census){long loop=System.nanoTime()-loopStarted;EXPOSURE_LOCAL.get()[6]+=cpuNanos;EXPOSURE_LOCAL.get()[7]+=loop-cpuNanos;}
            if(kernel!=null){KERNEL_CELLS.add(kernelCells);KERNEL_CPU_CELLS.add(kernelCpuCells);}
            long cells=System.nanoTime();BAKE_STAGE_NANOS.addAndGet(2,cells-stage-detailNanos);BAKE_STAGE_NANOS.addAndGet(3,detailNanos);stage=cells;
            var tile=solid.tile(first.key().x(),first.key().z(),minY,height,details);
            if(fluid!=null&&fluid.any())tile=tile.withFluid(fluid.tile(first.key().x(),first.key().z(),minY,height,null));
            if(censusFlags!=null)census(censusFlags,tile,height/16,details!=null);
            if(details==null)tile=withCover(tile,world);
            if(ID_MESH_DUMP!=null&&kernelEntries!=null&&ID_MESH_SEQUENCE.incrementAndGet()%50==0)dumpIdMesh(world.numeric.cells(),kernelEntries,kernelKeys,tile,minY);
            bakeStage(4,stage);BAKE_STAGE_NANOS.incrementAndGet(5);
            if(census)exposureCensus(tile,cpuCells);
            if(generation!=MaterialResolver.generation())throw new CancellationException("Resource generation changed during bake");
            return tile;
            } finally {if(captureWork!=null)captureWork.close();}
            } finally {if(world.numeric!=null)world.numeric.close();}
        }
        /**
         * A 16³ leaf with its boundary cover (VoxelTile#boundaryIndex): for each boundary cell and face, whether the
         * block across the boundary, read from this bake's own neighbour window, fully covers that face, with the
         * occlusion its own bake would record. Unknown or outside cells never cover. Leaves without a global numeric
         * window keep no cover (every boundary face drawn).
         */
        private VoxelTile withCover(VoxelTile tile,FactsWorld world){
            var numeric=world.numeric;
            if(numeric==null||!numeric.global()||scale!=1||sections.size()!=1||tile.width()!=16||tile.height()!=16||tile.cellSize()!=1)return tile;
            long[] words=new long[VoxelTile.BOUNDARY_COVER_WORDS];var occlusion=new java.util.IdentityHashMap<BlockState,Integer>();
            for(int face=0;face<6;face++)for(int a=0;a<16;a++)for(int b=0;b<16;b++){
                int x,y,z;
                switch(face){
                    case 0->{x=0;y=a;z=b;} case 1->{x=15;y=a;z=b;}
                    case 2->{y=0;z=a;x=b;} case 3->{y=15;z=a;x=b;}
                    case 4->{z=0;y=a;x=b;} default->{z=15;y=a;x=b;}
                }
                int nx=x+(face==0?-1:face==1?1:0),ny=y+(face==2?-1:face==3?1:0),nz=z+(face==4?-1:face==5?1:0);
                int id=NumericBakeInput.block(numeric.cell(NumericBakeInput.coreIndex(nx,ny,nz)));
                if(id<0)continue;
                var state=numeric.state(id);if(state==null)continue;
                int mask=occlusion.computeIfAbsent(state,this::coverOcclusion);
                if((mask&(1<<(face^1)))!=0){int bit=VoxelTile.boundaryIndex(face,x,y,z);words[bit>>>6]|=1L<<bit;}
            }
            BOUNDARY_COVERS.increment();
            return tile.withBoundaryCover(words);
        }
        /** The six-face occlusion a solid cell of this state records, or 0 when the state draws no occluding solid cell. */
        private int coverOcclusion(BlockState state){
            if(state.isAir()||state.getRenderShape()==RenderShape.INVISIBLE)return 0;
            var template=templates.get(state);
            return template==null?0:Byte.toUnsignedInt(template.occlusion());
        }
        /** The kernel table entry of a global state ID, from this bake's templates; see BakeKernel.Entry. */
        private BakeKernel.Entry kernelEntry(int id,FactsWorld world){
            var all=numericRegistry.states();var state=id<all.length?all[id]:null;
            if(state==null)return BakeKernel.Entry.CPU_ONLY;
            if(state.isAir())return BakeKernel.Entry.SKIPPED;
            var capture=new CaptureState(state,templates.get(state));capture.table();
            if(!capture.visible&&!capture.hasFluid)return BakeKernel.Entry.SKIPPED;
            if(!capture.visible||capture.entityProxy||capture.hasFluid||capture.template==null||!capture.constant
                    ||capture.emission<0||capture.full<0||capture.mapColor==Integer.MIN_VALUE)return BakeKernel.Entry.CPU_ONLY;
            // A position-independent template reads neither world nor position.
            var material=capture.template.capture(state,world,BlockPos.ZERO);
            return BakeKernel.Entry.kernel(capture.emission,capture.full==1,capture.mapColor,material.tint(),material.key(),
                    Byte.toUnsignedInt(material.layer()),Byte.toUnsignedInt(material.occlusion()));
        }
        private static long bakeStage(int index,long started){long now=System.nanoTime();BAKE_STAGE_NANOS.addAndGet(index,now-started);return now;}
        /**
         * Per-bake bindings, indexed by the already decoded source palette. Solid and
         * fluid bindings are separate because each output channel owns its material IDs.
         * Nothing survives a resource generation or crosses worker ownership.
         */
        private CaptureState[][] capturePalettes(BlockState[][] palettes){
            var solid=new IdentityHashMap<BlockState,CaptureState>();var fluid=new IdentityHashMap<BlockState,CaptureState>();
            var result=new CaptureState[palettes.length][];
            for(int section=0;section<palettes.length;section++){
                result[section]=new CaptureState[palettes[section].length];
                for(int id=0;id<palettes[section].length;id++){
                    var state=palettes[section][id];if(state==null)continue;
                    var capture=solid.computeIfAbsent(state,value->new CaptureState(value,templates.get(value)));
                    result[section][id]=capture;
                    if(!state.getFluidState().isEmpty()&&capture.fluid==null){
                        var legacy=state.getFluidState().createLegacyBlock();
                        capture.fluid=fluid.computeIfAbsent(legacy,value->new CaptureState(value,templates.get(value)));
                    }
                }
            }
            return result;
        }
        private static final ThreadLocal<CaptureWorkspace> CAPTURE_WORK=ThreadLocal.withInitial(CaptureWorkspace::new);
        private static final class CaptureWorkspace implements AutoCloseable {
            final CaptureState[][] rows={new CaptureState[0]};
            int[] used=new int[0];int count;boolean active;
            static CaptureWorkspace acquire(int capacity){
                var value=CAPTURE_WORK.get();if(value.active)value=new CaptureWorkspace();
                if(value.rows[0].length<capacity)value.rows[0]=new CaptureState[capacity];
                value.active=true;return value;
            }
            void record(int id){
                if(count==used.length)used=java.util.Arrays.copyOf(used,Math.max(16,count*2));
                used[count++]=id;
            }
            public void close(){
                for(int i=0;i<count;i++)rows[0][used[i]]=null;
                count=0;active=false;
                if(rows[0].length>65536)rows[0]=new CaptureState[0];
                if(used.length>65536)used=new int[0];
            }
        }
        private static final class CaptureState {
            final BlockState state;final MaterialResolver.CaptureTemplate template;final boolean constant;
            MaterialResolver.CaptureMaterial material;CaptureState fluid;
            String boundKey;int materialId;
            /** State table (STATE_TABLE): valid when tabled. emission -1 and full -1 are per cell; mapColor MIN_VALUE is per cell. */
            boolean tabled,entityProxy,visible,hasFluid;int emission=-1,full=-1,mapColor=Integer.MIN_VALUE;
            CaptureState(BlockState state,MaterialResolver.CaptureTemplate template){
                this.state=state;this.template=template;constant=template!=null&&template.positionIndependent();
            }
            void table(){
                entityProxy=state.hasBlockEntity()&&state.getRenderShape()==RenderShape.INVISIBLE;
                visible=entityProxy||state.getRenderShape()!=RenderShape.INVISIBLE;
                hasFluid=!state.getFluidState().isEmpty();
                int hooks=DEFAULT_HOOKS.get(state.getBlock().getClass());
                var empty=net.minecraft.world.level.EmptyBlockGetter.INSTANCE;
                if((hooks&1)!=0)emission=state.getLightEmission();
                // Without a dynamic shape the state's cache answers, whatever the position.
                if(!state.getBlock().hasDynamicShape())full=state.isCollisionShapeFullBlock(empty,BlockPos.ZERO)?1:0;
                if((hooks&2)!=0){var map=state.getMapColor(empty,BlockPos.ZERO);mapColor=map==MapColor.NONE?0x858585:map.col;}
                tabled=true;
            }
            void write(ChunkCapture.Channel channel,int index,int color,FactsWorld world,BlockPos pos,int light){
                var captured=material;
                if(captured==null||!constant){
                    captured=template.capture(state,world,pos);
                    if(constant)material=captured;
                }
                if(!captured.key().equals(boundKey)){
                    materialId=channel.bindMaterial(captured.key());boundKey=captured.key();
                }
                channel.setPrepared(index,color,materialId,captured.tint(),captured.layer(),captured.occlusion(),light);
            }
        }
        private void set(ChunkCapture.Channel channel,int index,BlockState state,FactsWorld world,BlockPos pos,int light,boolean dark,long sampled,CaptureState capture) {
            if(!backgroundSafe) {channel.set(index,state,world,pos,light);return;}
            int color;
            if(capture!=null&&capture.tabled&&capture.mapColor!=Integer.MIN_VALUE)color=capture.mapColor;
            else {var map=state.getMapColor(world,pos);color=map==MapColor.NONE?0x858585:map.col;}
            // Position-dependent tint callbacks still run for every cell.
            if(capture!=null)capture.write(channel,index,color,world,pos,light);
            else {
                var template=templates.get(state);
                var material=world.numeric!=null&&template.positionIndependent()
                        ?world.constantMaterials.computeIfAbsent(state,ignored->template.capture(state,world,pos)):template.capture(state,world,pos);
                channel.setPrepared(index,color,material,light);
            }
            if(!dark)channel.setFaceLights(index,sampled>=0?sampled&0xffffffffffffL:ChunkCapture.captureFaceLights(world,pos,state));
        }
        /** The whole core one state and every face neighbour outside it opaque and dark; null when any cell differs. */
        private VoxelTile uniformSolid(FactsWorld world,int originX,int minY,int originZ){
            var pos=new BlockPos.MutableBlockPos();BlockState only=null;
            for(int y=0;y<16;y++)for(int z=0;z<16;z++)for(int x=0;x<16;x++){
                var state=world.resolvedState(pos.set(originX+x,minY+y,originZ+z));
                if(state==null||only!=null&&state!=only)return null;
                if(only==null){
                    only=state;
                    if(state.isAir()||state.getLightDampening()<15||state.getLightEmission()>0||!state.getFluidState().isEmpty()
                            ||state.hasBlockEntity()||state.getRenderShape()==RenderShape.INVISIBLE)return null;
                }
            }
            for(int a=0;a<16;a++)for(int b=0;b<16;b++)
                if(!dark(world,pos.set(originX-1,minY+a,originZ+b))||!dark(world,pos.set(originX+16,minY+a,originZ+b))
                        ||!dark(world,pos.set(originX+a,minY-1,originZ+b))||!dark(world,pos.set(originX+a,minY+16,originZ+b))
                        ||!dark(world,pos.set(originX+a,minY+b,originZ-1))||!dark(world,pos.set(originX+a,minY+b,originZ+16)))return null;
            var template=templates.get(only);if(template==null||!template.positionIndependent())return null;
            pos.set(originX,minY,originZ);var map=only.getMapColor(world,pos);var material=template.capture(only,world,pos);
            var solid=new ChunkCapture.Channel(4096);int color=map==MapColor.NONE?0x858585:map.col;
            for(int index=0;index<4096;index++)solid.setPrepared(index,color,material,0);
            var first=sections.getFirst();
            if(generation!=MaterialResolver.generation())throw new CancellationException("Resource generation changed during bake");
            return solid.tile(first.key().x(),first.key().z(),minY,16,null);
        }
        private static boolean dark(FactsWorld world,BlockPos pos){var state=world.resolvedState(pos);return state!=null&&state.getLightDampening()>=15&&state.getLightEmission()==0;}
        /** Opaque and dark, inside six known opaque, dark neighbours: unknown or open neighbours keep the full lookup. */
        private static boolean enclosed(FactsWorld world,BlockState state,BlockPos pos,BlockPos.MutableBlockPos neighbour) {
            if(state.getLightDampening()<15||state.getLightEmission()>0)return false;
            for(var direction:NEIGHBOURS){
                var next=world.resolvedState(neighbour.setWithOffset(pos,direction));
                if(next==null||next.getLightDampening()<15||next.getLightEmission()>0)return false;
            }
            return true;
        }
    }
    private static final class FactsWorld implements BlockAndTintGetter {
        private final List<WorldSectionFacts> sections;
        private final WorldSectionFacts first;
        private final Map<ColorResolver, Map<Long, Integer>> tints = new IdentityHashMap<>();
        private final int blend;
        private final CardinalLighting cardinal;
        private final Map<String,BlockState> states;
        private final Map<String,Biome> biomes;
        private final Biome fallback;
        private final int scale;
        private BlockState[][] palettes;
        private Biome[][] biomePalettes;
        private NumericBakeInput numeric;
        private final Map<BlockState,MaterialResolver.CaptureMaterial> constantMaterials=new IdentityHashMap<>();
        private final Map<ColorResolver,Map<Biome,RawTintPlane>> rawTints=new IdentityHashMap<>();
        private final Map<ColorResolver,TintSlice> tintSlices=new IdentityHashMap<>();
        private boolean reuseTintPlanes,corePlane;
        private static final class TintSlice {
            int y,queries;boolean built;TintIntegral integral;
            /** Biome registry IDs the integral was filled from; valid while keyed. */
            int[] key;boolean keyed;
            final int[] colors=new int[256];final long[] valid=new long[4];
            TintSlice(int y){this.y=y;}
            void reset(int y){this.y=y;queries=0;built=false;java.util.Arrays.fill(valid,0);}
        }
        private TintPageCache sharedTints;
        private static final class RawTintPlane {
            final int[] colors;final long[] valid;final TintPageCache.Page[] pages;
            RawTintPlane(boolean shared){colors=shared?null:new int[1024];valid=shared?null:new long[16];pages=shared?new TintPageCache.Page[4]:null;}
        }
        private FactsWorld(List<WorldSectionFacts> sections,Map<String,BlockState> states,Map<String,Biome> biomes,
                           CardinalLighting cardinal,int blend,Biome fallback,int scale) {
            this.sections=sections;first=sections.getFirst();this.states=states;this.biomes=biomes;
            this.cardinal=cardinal;this.blend=blend;this.fallback=fallback;this.scale=scale;
        }
        /** Previews only: an uncaptured neighbor cell takes the light of the nearest core cell instead of darkness. */
        private boolean extrapolateUnknownLight;
        /** Only called after every palette key has been resolved on the resource owner. */
        private void resolvePalettes() {
            if(palettes!=null)return;
            palettes=new BlockState[sections.size()][];
            biomePalettes=new Biome[sections.size()][];
            for(int section=0;section<sections.size();section++){
                var names=sections.get(section).blockStates();var values=new BlockState[names.length];
                for(int i=0;i<names.length;i++)values[i]=states.get(names[i]);
                palettes[section]=values;
                var biomeNames=sections.get(section).biomes();var biomeValues=new Biome[biomeNames.length];
                for(int i=0;i<biomeNames.length;i++)biomeValues[i]=biome(biomeNames[i]);
                biomePalettes[section]=biomeValues;
            }
        }
        private Biome biome(String key) { return key==null?fallback:biomes.getOrDefault(key,fallback); }
        private WorldSectionFacts section(BlockPos pos) {
            return sections.size()==1?first:sections.get(sectionIndex(pos));
        }
        private int sectionIndex(BlockPos pos) {return sections.size()==1?0:Math.clamp((pos.getY()>>4)-first.key().y(),0,sections.size()-1);}
        private BlockState resolvedState(BlockPos pos) {
            if(numeric!=null){
                int index=numeric.index(pos.getX(),pos.getY(),pos.getZ());
                if(index>=0){
                    int id=NumericBakeInput.block(numeric.cell(index));
                    return id==NumericBakeInput.OUTSIDE?Blocks.AIR.defaultBlockState():id==NumericBakeInput.UNKNOWN?null:numeric.global()?numeric.state(id):palettes[numeric.sectionAt(pos.getY())][id];
                }
            }
            if(outsideHeight(pos))return Blocks.AIR.defaultBlockState();
            int section=sectionIndex(pos);var facts=sections.get(section);
            if(!contains(facts,pos))return null;
            if(numeric!=null&&numeric.global())return numeric.state(NumericBakeInput.block(numeric.mappedSample(section,pos.getX()-facts.key().x()*16,pos.getY()-facts.key().originBlockY(),pos.getZ()-facts.key().z()*16)));
            resolvePalettes();
            int id=facts.blockIdAt(pos.getX()-facts.key().x()*16,pos.getY()-facts.key().originBlockY(),pos.getZ()-facts.key().z()*16);
            return id<0?null:palettes[section][id];
        }
        private boolean contains(WorldSectionFacts facts, BlockPos pos) {
            int x = pos.getX() - facts.key().x() * 16, y = pos.getY() - facts.key().originBlockY(), z = pos.getZ() - facts.key().z() * 16;
            return x >= -8 && x < 24 && y >= -8 && y < 24 && z >= -8 && z < 24;
        }
        private String sourceState(BlockPos pos) {
            if (outsideHeight(pos)) return "minecraft:air";
            var facts = section(pos);
            return contains(facts, pos) ? facts.blockStateAt(pos.getX() - facts.key().x() * 16,
                    pos.getY() - facts.key().originBlockY(), pos.getZ() - facts.key().z() * 16) : null;
        }
        private boolean known(BlockPos pos) { return resolvedState(pos)!=null; }
        private boolean outsideHeight(BlockPos pos) {
            return pos.getY() < first.dimensionMinY() || (long) pos.getY() >= (long) first.dimensionMinY() + first.dimensionHeight();
        }
        @Override public CardinalLighting cardinalLighting() { return cardinal; }
        @Override public LevelLightEngine getLightEngine() { return LevelLightEngine.EMPTY; }
        @Override public int getBrightness(LightLayer layer, BlockPos pos) {
            if(numeric!=null){
                int index=numeric.index(pos.getX(),pos.getY(),pos.getZ());
                if(index>=0){int light=NumericBakeInput.light(numeric.cell(index));return layer==LightLayer.SKY?light>>>4:light&15;}
            }
            if (outsideHeight(pos)) return layer == LightLayer.SKY && first.hasSky() && pos.getY() >= first.dimensionMinY() ? 15 : 0;
            var facts = section(pos);
            int x = pos.getX() - facts.key().x() * 16, y = pos.getY() - facts.key().originBlockY(), z = pos.getZ() - facts.key().z() * 16;
            if (LIT_FRONTIER && (x & ~15 | y & ~15 | z & ~15) != 0 && (!contains(facts, pos) || !known(pos)))
                return layer == LightLayer.SKY && first.hasSky() ? 15 : 0;
            if (!contains(facts, pos)) return 0;
            if (extrapolateUnknownLight && !known(pos)) { x = Math.clamp(x, 0, 15); y = Math.clamp(y, 0, 15); z = Math.clamp(z, 0, 15); }
            return Math.max(0, layer == LightLayer.SKY ? facts.skyLightAt(x, y, z) : facts.blockLightAt(x, y, z));
        }
        @Override public int getRawBrightness(BlockPos pos, int darkening) {
            return Math.max(getBrightness(LightLayer.BLOCK, pos), getBrightness(LightLayer.SKY, pos) - darkening);
        }
        private BlockState coreState(int index,int section){
            int id=NumericBakeInput.block(numeric.cell(index));
            return id==NumericBakeInput.UNKNOWN?null:numeric.global()?numeric.state(id):palettes[section][id];
        }
        private Biome resolvedBiome(BlockPos pos){
            if(numeric!=null){
                int index=numeric.index(pos.getX(),pos.getY(),pos.getZ());
                if(index>=0){int id=numeric.biomeAt(index);return id==NumericBakeInput.UNKNOWN?null:numeric.global()?numeric.resolvedBiome(id):biomePalettes[numeric.sectionAt(pos.getY())][id];}
            }
            int section=sectionIndex(pos);var facts=sections.get(section);
            if(!contains(facts,pos))return null;
            if(numeric!=null&&numeric.global()){int id=numeric.planeBiome(pos.getX(),pos.getY(),pos.getZ());if(id!=Integer.MIN_VALUE)return numeric.resolvedBiome(id);}
            if(numeric!=null&&numeric.global())return numeric.resolvedBiome(NumericBakeInput.biome(numeric.mappedSample(section,pos.getX()-facts.key().x()*16,pos.getY()-facts.key().originBlockY(),pos.getZ()-facts.key().z()*16)));
            resolvePalettes();
            int id=facts.biomeIdAt(pos.getX()-facts.key().x()*16,pos.getY()-facts.key().originBlockY(),pos.getZ()-facts.key().z()*16);
            return id<0?null:biomePalettes[section][id];
        }
        private int rawTint(ColorResolver resolver,Biome biome,int x,int z){
            int dx=x-first.key().x()*16+8,dz=z-first.key().z()*16+8;
            if(dx<0||dx>=32||dz<0||dz>=32)return resolver.getColor(biome,x*(double)scale+(scale-1)*.5,z*(double)scale+(scale-1)*.5);
            var planes=rawTints.computeIfAbsent(resolver,ignored->new IdentityHashMap<>());
            var plane=planes.get(biome);
            if(plane==null){
                if(planes.size()>=32)return resolver.getColor(biome,x*(double)scale+(scale-1)*.5,z*(double)scale+(scale-1)*.5);
                plane=new RawTintPlane(sharedTints!=null);planes.put(biome,plane);
            }
            if(plane.pages!=null){
                int pageIndex=(dx>>4)|((dz>>4)<<1);var page=plane.pages[pageIndex];
                if(page==null){
                    page=sharedTints.page(resolver,biome,scale,first.key().x()+(dx>>4),first.key().z()+(dz>>4),
                            (sx,sz)->resolver.getColor(biome,sx*(double)scale+(scale-1)*.5,sz*(double)scale+(scale-1)*.5));
                    plane.pages[pageIndex]=page;
                }
                return page.color((dx&15)+((dz&15)<<4));
            }
            int index=dx+dz*32;long bit=1L<<(index&63);
            if((plane.valid[index>>>6]&bit)==0){
                plane.colors[index]=resolver.getColor(biome,x*(double)scale+(scale-1)*.5,z*(double)scale+(scale-1)*.5);
                plane.valid[index>>>6]|=bit;
            }
            return plane.colors[index];
        }
        private TintSlice tintSlice(ColorResolver resolver,int y){
            var slice=tintSlices.get(resolver);
            if(slice==null){slice=new TintSlice(y);tintSlices.put(resolver,slice);}
            else if(slice.y!=y)slice.reset(y);
            return slice;
        }
        private long integralTint(BlockPos pos,ColorResolver resolver,TintSlice slice){
            if(blend==0||++slice.queries<16)return -1;
            if(!slice.built){
                // Core cells read at most blend samples past the core, so the plane needs only that margin.
                int margin=tintMargin(),side=16+2*margin,area=side*side;
                var sample=new BlockPos.MutableBlockPos();int ox=first.key().x()*16-margin,oz=first.key().z()*16-margin,y=pos.getY();
                java.util.function.IntToLongFunction source;
                if(reuseTintPlanes&&numeric!=null&&numeric.global()){
                    // The integral is a function of the plane's biome IDs alone: the same IDs at another Y give the same sums.
                    boolean same=slice.integral!=null&&slice.keyed;
                    if(same)for(int index=0;index<area;index++)if(globalBiomeId(sample.set(ox+index%side,y,oz+index/side))!=slice.key[index]){same=false;break;}
                    if(same){TINT_PLANES_REUSED.increment();slice.built=true;}
                    if(slice.key==null)slice.key=new int[1024];
                    int[] key=slice.key;slice.keyed=true;
                    source=index->{
                        int x=ox+index%side,z=oz+index/side,id=globalBiomeId(sample.set(x,y,z));key[index]=id;
                        var b=id<0?null:numeric.resolvedBiome(id);
                        return b==null?-1:Integer.toUnsignedLong(rawTint(resolver,b,x,z));
                    };
                }else{
                    slice.keyed=false;
                    source=index->{
                        int x=ox+index%side,z=oz+index/side;var b=resolvedBiome(sample.set(x,y,z));
                        return b==null?-1:Integer.toUnsignedLong(rawTint(resolver,b,x,z));
                    };
                }
                if(!slice.built){
                    TINT_PLANES_FILLED.increment();
                    if(slice.integral==null)slice.integral=new TintIntegral(side,source);else slice.integral.fill(source);
                    slice.built=true;
                }
            }
            int margin=tintMargin(),x=pos.getX()-first.key().x()*16+margin,z=pos.getZ()-first.key().z()*16+margin;
            return slice.integral.tint(x-blend,z-blend,x+blend+1,z+blend+1);
        }
        /** Plane margin around the core: blend with farfield.tintCorePlane (same sums, fewer samples), else the original 8. */
        private int tintMargin(){return corePlane&&blend<=8?blend:8;}
        /** resolvedBiome for a global numeric input, as a registry ID; negative is no biome. */
        private int globalBiomeId(BlockPos pos){
            int index=numeric.index(pos.getX(),pos.getY(),pos.getZ());
            if(index>=0)return numeric.biomeAt(index);
            int section=sectionIndex(pos);var facts=sections.get(section);
            if(!contains(facts,pos))return -3;
            int id=numeric.planeBiome(pos.getX(),pos.getY(),pos.getZ());if(id!=Integer.MIN_VALUE)return id;
            return NumericBakeInput.biome(numeric.mappedSample(section,pos.getX()-facts.key().x()*16,pos.getY()-facts.key().originBlockY(),pos.getZ()-facts.key().z()*16));
        }
        private String sourceBiome(BlockPos pos) {
            var facts = section(pos);
            return contains(facts, pos) ? facts.biomeAt(pos.getX() - facts.key().x() * 16,
                    pos.getY() - facts.key().originBlockY(), pos.getZ() - facts.key().z() * 16) : null;
        }
        @Override public int getBlockTint(BlockPos pos, ColorResolver resolver) {
            if(dev.farfield.lod.facts.FastAppearance.ENABLED){
                // The cell's own biome colour: no blend radius (the biome itself is already unzoomed).
                if(numeric!=null){var b=resolvedBiome(pos);return rawTint(resolver,b!=null?b:this.fallback,pos.getX(),pos.getZ());}
                String key=sourceBiome(pos);
                return resolver.getColor(key==null?this.fallback:biome(key),pos.getX()*(double)scale+(scale-1)*.5,pos.getZ()*(double)scale+(scale-1)*.5);
            }
            if(numeric!=null){
                int x=pos.getX()-first.key().x()*16,z=pos.getZ()-first.key().z()*16;
                if(x>=0&&x<16&&z>=0&&z<16){
                    var slice=tintSlice(resolver,pos.getY());int index=x+z*16;long bit=1L<<(index&63);
                    if((slice.valid[index>>>6]&bit)!=0)return slice.colors[index];
                    long averaged=integralTint(pos,resolver,slice);
                    int color=averaged>=0?(int)averaged:calculateTint(pos,resolver);
                    // Standard tint callbacks only read this Y. Keep one bounded plane per resolver.
                    slice.colors[index]=color;slice.valid[index>>>6]|=bit;return color;
                }
            }
            var cache=tints.computeIfAbsent(resolver,ignored->new HashMap<>());
            if(cache.size()>=65536)cache.clear();
            return cache.computeIfAbsent(pos.asLong(),ignored->calculateTint(pos,resolver));
        }
        private int calculateTint(BlockPos pos,ColorResolver resolver){
            int red=0,green=0,blue=0,count=(blend*2+1)*(blend*2+1);
            String fallback=numeric==null?sourceBiome(pos):null;Biome center=numeric==null?null:resolvedBiome(pos);
            var sample=new BlockPos.MutableBlockPos();
            for(int z=pos.getZ()-blend;z<=pos.getZ()+blend;z++)for(int x=pos.getX()-blend;x<=pos.getX()+blend;x++){
                sample.set(x,pos.getY(),z);int color;
                if(numeric!=null){var b=resolvedBiome(sample);color=rawTint(resolver,b!=null?b:center!=null?center:this.fallback,x,z);}
                else {String key=sourceBiome(sample);color=resolver.getColor(biome(key==null?fallback:key),x*(double)scale+(scale-1)*.5,z*(double)scale+(scale-1)*.5);}
                red+=color>>16&255;green+=color>>8&255;blue+=color&255;
            }
            return 0xff000000|red/count<<16|green/count<<8|blue/count;
        }
        @Override public BlockEntity getBlockEntity(BlockPos pos) { return null; }
        @Override public BlockState getBlockState(BlockPos pos) {
            var state=resolvedState(pos);
            if(state!=null)return state;
            // Unknown samples are air for neighbor queries; unresolved registry keys
            // still use the existing stone fallback and remain unknown to culling.
            return sourceState(pos)==null?Blocks.AIR.defaultBlockState():Blocks.STONE.defaultBlockState();
        }
        @Override public FluidState getFluidState(BlockPos pos) { return getBlockState(pos).getFluidState(); }
        @Override public int getHeight() { return first.dimensionHeight(); }
        @Override public int getMinY() { return first.dimensionMinY(); }
    }

    private static void requireClientThread() {
        if(!Minecraft.getInstance().isSameThread())throw new IllegalStateException("Terrain preparation requires client thread");
    }
}
