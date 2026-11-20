package dev.farfield.server.generation;

import dev.farfield.server.CoarseOrder;
import dev.farfield.server.protocol.*;
import java.io.*;
import java.util.*;
import java.util.concurrent.*;
import net.minecraft.commands.arguments.blocks.BlockStateParser;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;

/**
 * Optional, disposable estimates. By default one lazy worker, eight shared jobs and a 16 MiB result cache;
 * farfield.server.fastPreview uses a third of the cores, 32 jobs, a 64 MiB cache and no pause between steps.
 */
public final class SeedPreviewService implements AutoCloseable {
    private static final boolean FAST=dev.farfield.server.FastDefaults.supply();
    private static final int WORKERS=Math.clamp(Integer.getInteger("farfield.server.previewWorkers",FAST?Math.max(2,Runtime.getRuntime().availableProcessors()/3):1),1,16),JOBS=FAST?32:8,
            STEP_COLUMNS=FAST?16:4,CACHE_ENTRIES=FAST?4096:256;
    private static final long STEP_NANOS=FAST?8_000_000L:4_000_000L,CACHE_BYTES=(FAST?64L:16L)*1024*1024;
    /** Noise only in a band around the preliminary surface of each sampled column; the full column when terrain leaves it. */
    private static final boolean BAND=dev.farfield.server.FastDefaults.enabled("farfield.server.previewBand");
    /** A forest column carries a leaf canopy at about its biome's tree density, so far forests read as forests. */
    private static final boolean CANOPY=dev.farfield.server.FastDefaults.enabled("farfield.server.previewCanopy");
    public static final int READY=0,SERVER_DISABLED=1,UNSUPPORTED=2,RADIUS_TOO_SMALL=3;
    private record Key(ServerLevel level,CoarseOrder.Key node){}
    private final MinecraftServer server;private final GenerationService generation;
    private final Map<Key,Job> jobs=new HashMap<>();
    private final SharedRequests<Key,VersionedColumn> requests=new SharedRequests<>(this::abandon);
    private final LinkedHashMap<Key,VersionedColumn> cache=new LinkedHashMap<>(16,.75f,true);
    private final ConcurrentLinkedQueue<Runnable> completions=new ConcurrentLinkedQueue<>();
    private final ScheduledThreadPoolExecutor worker=new ScheduledThreadPoolExecutor(WORKERS,r->{var t=new Thread(r,"FarField-seed-preview");t.setDaemon(true);
        // Fast mode: equal to vanilla generation. An estimate covers 64 chunks for the cost of a few real ones; at minimum
        // priority generation and the client's bake workers starved it whenever native supply ran at full concurrency.
        t.setPriority(FAST?Thread.NORM_PRIORITY:Thread.MIN_PRIORITY);return t;});
    private volatile boolean closed;private long bytes,completed,failed,cancelled,hits;private final java.util.concurrent.atomic.AtomicLong sampled=new java.util.concurrent.atomic.AtomicLong(),sampleNanos=new java.util.concurrent.atomic.AtomicLong(),
            bandColumns=new java.util.concurrent.atomic.AtomicLong(),bandFallbacks=new java.util.concurrent.atomic.AtomicLong();
    /**
     * Fast mode runs jobs to completion in priority order instead of interleaving their steps: coarser nodes first
     * (one estimate covers more of the screen), then the oldest request. Each executor task runs one step of the best job.
     */
    private final PriorityQueue<Job> runnable=new PriorityQueue<>(Comparator.comparingInt((Job job)->-job.key.node.level()).thenComparingLong(job->job.order));
    private long submitted;
    private void enqueue(Job job){synchronized(runnable){runnable.add(job);}worker.execute(this::stepBest);}
    private void stepBest(){Job job;synchronized(runnable){job=runnable.poll();}if(job!=null)step(job);}
    public SeedPreviewService(MinecraftServer server,GenerationService generation){this.server=server;this.generation=generation;worker.setRemoveOnCancelPolicy(true);worker.setKeepAliveTime(1,TimeUnit.SECONDS);worker.allowCoreThreadTimeOut(true);}
    public int availability(ServerLevel level){
        if(!generation.settings().allowSeedPreview())return SERVER_DISABLED;
        var generator=level.getChunkSource().getGenerator();
        if(generator.getClass()!=NoiseBasedChunkGenerator.class||level.getHeight()>512)return UNSUPPORTED;
        var settings=((NoiseBasedChunkGenerator)generator).generatorSettings().unwrapKey();
        return settings.isPresent()&&settings.get().identifier().getNamespace().equals("minecraft")?READY:UNSUPPORTED;
    }
    public SharedRequests.Subscription<VersionedColumn> subscribe(ServerLevel level,CoarseOrder.Key node){
        owner();if(closed||availability(level)!=READY)return SharedRequests.Subscription.failed(new IOException("Seed preview unavailable"));
        var key=new Key(level,node);var old=cache.get(key);if(old!=null){hits++;return SharedRequests.Subscription.completed(old);}
        if(requests.containsKey(key))return requests.subscribe(key);
        if(jobs.size()>=JOBS)return SharedRequests.Subscription.failed(new RejectedExecutionException("Preview slots full"));
        var sub=requests.subscribe(key);var job=new Job(key);job.order=submitted++;jobs.put(key,job);
        if(FAST)enqueue(job);else worker.execute(()->step(job));return sub;
    }
    private void abandon(Key key){owner();var job=jobs.remove(key);if(job!=null){job.cancelled=true;cancelled++;}}
    private final class Job {
        final Key key;final SeedPreviewBuild build;final NoiseBasedChunkGenerator generator;
        final net.minecraft.world.level.levelgen.RandomState random;
        final LevelHeightAccessor extent;final boolean overworld;
        net.minecraft.world.level.biome.BiomeResolver biomes;volatile boolean cancelled;long order;
        final Map<net.minecraft.world.level.block.state.BlockState,String> states=new IdentityHashMap<>();
        final net.minecraft.world.level.levelgen.NoiseGeneratorSettings settings;final long seed;
        final Map<net.minecraft.world.level.block.Block,String> leafStates=new IdentityHashMap<>();
        net.minecraft.world.level.levelgen.Aquifer.FluidPicker fluids;net.minecraft.world.level.levelgen.densityfunction.DensitySamplerSet surfaceSamplers;
        Job(Key key){this.key=key;var level=key.level;generator=(NoiseBasedChunkGenerator)level.getChunkSource().getGenerator();random=level.getChunkSource().randomState();
            settings=generator.generatorSettings().value();seed=level.getSeed();
            extent=LevelHeightAccessor.create(level.getMinY(),level.getHeight());overworld=level.dimension().equals(net.minecraft.world.level.Level.OVERWORLD);
            build=new SeedPreviewBuild(key.node,level.getMinY(),level.getHeight(),level.dimensionType().hasSkyLight());}
        SeedPreviewBuild.Sample sample(int x,int z)throws IOException{
            if(closed||cancelled)throw new InterruptedIOException();
            if(biomes==null)biomes=generator.getBiomeSource().createUncachedResolver(random);
            var blocks=new String[extent.getHeight()];int top=-1;long started=System.nanoTime();
            var column=column(x,z);sampleNanos.addAndGet(System.nanoTime()-started);
            for(int i=0;i<blocks.length;i++){var state=column[i];blocks[i]=states.computeIfAbsent(state,BlockStateParser::serialize);if(!state.isAir()&&state.getFluidState().isEmpty())top=i;}
            String biome=biomes.getNoiseBiome(x>>2,(extent.getMinY()+Math.max(0,top))>>2,z>>2).unwrapKey().orElseThrow().identifier().toString();
            // A small declared approximation; vanilla surface/feature/structure passes are not run.
            if(overworld&&top>=0&&blocks[top].equals("minecraft:stone")){
                String cover=biome.contains("badlands")?"minecraft:red_sand":biome.contains("desert")||biome.contains("beach")?"minecraft:sand":
                        biome.contains("snow")||biome.contains("frozen")?"minecraft:snow_block":biome.contains("mushroom")?"minecraft:mycelium":
                        extent.getMinY()+top<generator.getSeaLevel()?"minecraft:gravel":"minecraft:grass_block[snowy=false]";
                blocks[top]=cover;for(int i=top-1;i>=Math.max(0,top-3)&&blocks[i].equals("minecraft:stone");i--)blocks[i]=cover.startsWith("minecraft:grass")?"minecraft:dirt":cover;
            }
            if(CANOPY&&overworld&&top>=0)canopy(blocks,top,x,z,biome);
            return new SeedPreviewBuild.Sample(blocks,biome);
        }
        /** Leaves from a little below a look-alike tree's top to its top; trees stand on soil or snow with air above. */
        private void canopy(String[] blocks,int top,int x,int z,String biome){
            var kind=FastTerrain.kind(biome);if(kind==null||top+kind.maxHeight()+1>=blocks.length||!blocks[top+1].equals("minecraft:air"))return;
            var ground=blocks[top];
            if(!ground.startsWith("minecraft:grass_block")&&!ground.equals("minecraft:dirt")&&!ground.equals("minecraft:snow_block")&&!ground.startsWith("minecraft:podzol")
                    &&!ground.startsWith("minecraft:mycelium")&&!ground.equals("minecraft:mud")&&!ground.equals("minecraft:coarse_dirt"))return;
            long hash=seed^x*341873128712L^z*132897987541L;hash=(hash^hash>>>33)*0xff51afd7ed558ccdL;hash=(hash^hash>>>33)*0xc4ceb9fe1a85ec53L;hash^=hash>>>33;
            // A sampled column stands for a whole cell: dense forests cover most of it, sparse savanna little.
            if((hash>>>11)*0x1.0p-53>=Math.min(.85,kind.perChunk()/12))return;
            int height=kind.minHeight()+(int)Long.remainderUnsigned(hash>>>3,kind.maxHeight()-kind.minHeight()+1);
            var leaves=leafStates.computeIfAbsent(kind.leaves(),block->BlockStateParser.serialize(block.defaultBlockState()));
            for(int y=top+Math.max(2,height-3);y<=top+height;y++)blocks[y]=leaves;
        }
        /** Block states for the whole extent, bottom first. */
        private net.minecraft.world.level.block.state.BlockState[] column(int x,int z)throws IOException{
            int bottom=extent.getMinY(),height=extent.getHeight();
            var surface=BAND?settings.aquifers().map(net.minecraft.world.level.levelgen.Aquifer.Config::surfaceLevel).orElse(null):null;
            if(surface!=null){
                var noise=settings.noiseSettings().clampToHeightAccessor(extent);int noiseTop=noise.minY()+noise.height();
                if(surfaceSamplers==null){surfaceSamplers=random.samplersWithContext(net.minecraft.world.level.levelgen.densityfunction.SamplerContext.builder().build());fluids=FastTerrain.fluids(settings);}
                int level=(int)Math.floor(surfaceSamplers.sampleValue(surface,x,0,z));
                int low=Math.max(noise.minY(),Math.floorDiv(level-16,8)*8),high=Math.min(noiseTop,Math.ceilDiv(Math.max(level+40,generator.getSeaLevel()+8),8)*8);
                if(high-low>0&&high-low<noise.height()*3/4){
                    var band=band(x,z,low,high);
                    // Rock must hold the band's floor and air its ceiling; a sea or ravine floor below it or a peak above it needs the full column.
                    if(band[band.length-1].isAir()&&!band[0].isAir()&&band[0].getFluidState().isEmpty()){
                        var column=new net.minecraft.world.level.block.state.BlockState[height];var air=net.minecraft.world.level.block.Blocks.AIR.defaultBlockState();
                        for(int y=bottom;y<bottom+height;y++)column[y-bottom]=y>=low&&y<high?band[y-low]:y<low&&y>=noise.minY()?settings.defaultBlock():air;
                        bandColumns.incrementAndGet();return column;
                    }
                    bandFallbacks.incrementAndGet();
                }
            }
            var noise=generator.getBaseColumn(x,z,extent,random);if(noise==null)throw new IOException("Noise column unavailable");
            var column=new net.minecraft.world.level.block.state.BlockState[height];for(int i=0;i<height;i++)column[i]=noise.getBlock(bottom+i);
            return column;
        }
        /** vanilla's column iteration over blocks [low, high) only. */
        private net.minecraft.world.level.block.state.BlockState[] band(int x,int z,int low,int high){
            var volume=new net.minecraft.world.level.levelgen.densityfunction.DensityVolume(1,high-low,1,x,low,z);
            var band=new net.minecraft.world.level.block.state.BlockState[high-low];
            try(var noiseChunk=new net.minecraft.world.level.levelgen.NoiseChunk(random,null,settings,fluids,net.minecraft.world.level.levelgen.blending.Blender.empty(),volume);
                var density=noiseChunk.cachingSamplers().get(settings.noiseRouter().finalDensity()).sampleVolume(volume)){
                var aquifer=noiseChunk.aquifer();
                for(int y=band.length-1;y>=0;y--){
                    var state=aquifer.computeSubstance(x,low+y,z,density.get(volume.indexUnchecked(0,y,0)));
                    band[y]=state==null?settings.defaultBlock():state;
                }
            }
            return band;
        }
    }
    private void step(Job job){
        if(closed||job.cancelled)return;
        try{
            int before=job.build.sampledColumns();boolean done=job.build.step(job::sample,STEP_COLUMNS,STEP_NANOS);sampled.addAndGet(job.build.sampledColumns()-before);
            if(closed||job.cancelled)return;
            if(!done){if(FAST)enqueue(job);else worker.schedule(()->step(job),2,TimeUnit.MILLISECONDS);return;}
            var encoded=CoarseCodec.encode(job.build.result());if(encoded.wireBytes()>2*1024*1024)throw new IOException("Preview transfer too large");
            var value=new VersionedColumn(generation.revisionClock().next(),encoded);
            completions.add(()->finish(job,value,null));
        }catch(Throwable error){
            if(!closed&&!job.cancelled)completions.add(()->finish(job,null,error));
            if(error instanceof Error fatal)throw fatal;
        }
    }
    private void finish(Job job,VersionedColumn value,Throwable error){
        if(closed||jobs.get(job.key)!=job)return;jobs.remove(job.key);
        if(error==null){completed++;cache.put(job.key,value);bytes+=cost(value);while(bytes>CACHE_BYTES||cache.size()>CACHE_ENTRIES){var first=cache.entrySet().iterator();var old=first.next();bytes-=cost(old.getValue());first.remove();}}
        else{failed++;dev.farfield.server.FarFieldServer.LOGGER.warn("Seed preview failed at {}",job.key.node,error);}
        requests.finish(job.key,value,error);
    }
    private static long cost(VersionedColumn c){return 512L+c.data().wireBytes();}
    public void tick(){owner();for(int i=0;i<16;i++){var completion=completions.poll();if(completion==null)break;completion.run();}}
    public Map<String,Object> status(){return Map.ofEntries(Map.entry("pending",jobs.size()),Map.entry("completed",completed),Map.entry("failed",failed),
            Map.entry("cancelled",cancelled),Map.entry("cacheHits",hits),Map.entry("cacheBytes",bytes),Map.entry("sampledColumns",sampled.get()),Map.entry("workers",WORKERS),
            Map.entry("sampleMeanMicros",sampled.get()==0?0:sampleNanos.get()/1000/sampled.get()),Map.entry("bandColumns",bandColumns.get()),Map.entry("bandFallbacks",bandFallbacks.get()));}
    private void owner(){if(!server.isSameThread())throw new IllegalStateException("Preview owner is server thread");}
    @Override public void close(){owner();closed=true;jobs.values().forEach(j->j.cancelled=true);jobs.clear();requests.cancelAll();worker.shutdownNow();synchronized(runnable){runnable.clear();}completions.clear();cache.clear();bytes=0;}
}
