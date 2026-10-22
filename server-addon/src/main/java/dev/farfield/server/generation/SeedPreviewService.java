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
    private static final boolean FAST=Boolean.getBoolean("farfield.server.fastPreview");
    /**
     * Sample each row of a preview's 16x16 columns as one strided density volume (default off): one noise chunk per
     * row instead of one per column, with the same aquifer and the same block at every sampled position.
     */
    private static final boolean STRIDED=Boolean.getBoolean("farfield.server.stridedPreview");
    private static final int WORKERS=Math.clamp(Integer.getInteger("farfield.server.previewWorkers",FAST?Math.max(2,Runtime.getRuntime().availableProcessors()/3):1),1,16),JOBS=FAST?32:8,
            STEP_COLUMNS=FAST?16:4,CACHE_ENTRIES=FAST?4096:256;
    private static final long STEP_NANOS=FAST?8_000_000L:4_000_000L,CACHE_BYTES=(FAST?64L:16L)*1024*1024;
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
    private volatile boolean closed;private long bytes,completed,failed,cancelled,hits;private final java.util.concurrent.atomic.AtomicLong sampled=new java.util.concurrent.atomic.AtomicLong();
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
        var sub=requests.subscribe(key);var job=new Job(key);jobs.put(key,job);worker.execute(()->step(job));return sub;
    }
    private void abandon(Key key){owner();var job=jobs.remove(key);if(job!=null){job.cancelled=true;cancelled++;}}
    private final class Job {
        final Key key;final SeedPreviewBuild build;final NoiseBasedChunkGenerator generator;
        final net.minecraft.world.level.levelgen.RandomState random;
        final LevelHeightAccessor extent;final boolean overworld;
        net.minecraft.world.level.biome.BiomeResolver biomes;volatile boolean cancelled;
        final Map<net.minecraft.world.level.block.state.BlockState,String> states=new IdentityHashMap<>();
        /** Strided sampling: the last sampled row, one column of block states per sample. */
        private int rowZ=Integer.MIN_VALUE;private net.minecraft.world.level.block.state.BlockState[][] row;
        Job(Key key){this.key=key;var level=key.level;generator=(NoiseBasedChunkGenerator)level.getChunkSource().getGenerator();random=level.getChunkSource().randomState();
            extent=LevelHeightAccessor.create(level.getMinY(),level.getHeight());overworld=level.dimension().equals(net.minecraft.world.level.Level.OVERWORLD);
            build=new SeedPreviewBuild(key.node,level.getMinY(),level.getHeight(),level.dimensionType().hasSkyLight());}
        SeedPreviewBuild.Sample sample(int x,int z)throws IOException{
            if(closed||cancelled)throw new InterruptedIOException();
            if(biomes==null)biomes=generator.getBiomeSource().createUncachedResolver(random);
            var blocks=new String[extent.getHeight()];int top=-1;
            if(STRIDED){
                int scale=1<<key.node.level(),first=key.node.x()*16*scale+scale/2;
                if(z!=rowZ){row=sampleRow(first,z,scale);rowZ=z;}
                var column=row[Math.floorDiv(x-first,scale)];
                for(int i=0;i<blocks.length;i++){var state=column[i];blocks[i]=states.computeIfAbsent(state,BlockStateParser::serialize);if(!state.isAir()&&state.getFluidState().isEmpty())top=i;}
            }else{
                var noise=generator.getBaseColumn(x,z,extent,random);if(noise==null)throw new IOException("Noise column unavailable");
                for(int i=0;i<blocks.length;i++){var state=noise.getBlock(extent.getMinY()+i);blocks[i]=states.computeIfAbsent(state,BlockStateParser::serialize);if(!state.isAir()&&state.getFluidState().isEmpty())top=i;}
            }
            String biome=biomes.getNoiseBiome(x>>2,(extent.getMinY()+Math.max(0,top))>>2,z>>2).unwrapKey().orElseThrow().identifier().toString();
            // A small declared approximation; vanilla surface/feature/structure passes are not run.
            if(overworld&&top>=0&&blocks[top].equals("minecraft:stone")){
                String cover=biome.contains("badlands")?"minecraft:red_sand":biome.contains("desert")||biome.contains("beach")?"minecraft:sand":
                        biome.contains("snow")||biome.contains("frozen")?"minecraft:snow_block":biome.contains("mushroom")?"minecraft:mycelium":
                        extent.getMinY()+top<generator.getSeaLevel()?"minecraft:gravel":"minecraft:grass_block[snowy=false]";
                blocks[top]=cover;for(int i=top-1;i>=Math.max(0,top-3)&&blocks[i].equals("minecraft:stone");i--)blocks[i]=cover.startsWith("minecraft:grass")?"minecraft:dirt":cover;
            }
            return new SeedPreviewBuild.Sample(blocks,biome);
        }
        /** Vanilla's base column (iterateNoiseColumn) for 16 columns spaced by scale along x, from one noise chunk. */
        private net.minecraft.world.level.block.state.BlockState[][] sampleRow(int firstX,int z,int scale){
            var settings=generator.generatorSettings().value();var noise=settings.noiseSettings().clampToHeightAccessor(extent);
            var air=net.minecraft.world.level.block.Blocks.AIR.defaultBlockState();
            var result=new net.minecraft.world.level.block.state.BlockState[16][extent.getHeight()];
            for(var column:result)Arrays.fill(column,air);
            if(noise.height()<=0)return result;
            var volume=new net.minecraft.world.level.levelgen.densityfunction.DensityVolume(16,noise.height(),1,firstX,noise.minY(),z,scale,1,1);
            // Vanilla's global fluid picker, which the generator keeps private.
            var lava=new net.minecraft.world.level.levelgen.Aquifer.FluidStatus(-54,net.minecraft.world.level.block.Blocks.LAVA.defaultBlockState());
            var sea=new net.minecraft.world.level.levelgen.Aquifer.FluidStatus(settings.seaLevel(),settings.defaultFluid());
            int lavaBelow=Math.min(-54,settings.seaLevel());
            net.minecraft.world.level.levelgen.Aquifer.FluidPicker fluids=(fx,fy,fz)->fy<lavaBelow?lava:sea;
            try(var chunk=new net.minecraft.world.level.levelgen.NoiseChunk(random,null,settings,fluids,net.minecraft.world.level.levelgen.blending.Blender.empty(),volume)){
                var aquifer=chunk.aquifer();var fallback=settings.defaultBlock();
                try(var density=chunk.cachingSamplers().get(settings.noiseRouter().finalDensity()).sampleVolume(volume)){
                    for(int i=0;i<16;i++){
                        int blockX=volume.blockX(i);var column=result[i];
                        for(int y=volume.sizeY()-1;y>=0;y--){
                            int blockY=volume.blockY(y),at=blockY-extent.getMinY();if(at<0||at>=column.length)continue;
                            var state=aquifer.computeSubstance(blockX,blockY,z,density.get(volume.indexUnchecked(i,y,0)));
                            column[at]=state==null?fallback:state;
                        }
                    }
                }
            }
            return result;
        }
    }
    private void step(Job job){
        if(closed||job.cancelled)return;
        try{
            int before=job.build.sampledColumns();boolean done=job.build.step(job::sample,STEP_COLUMNS,STEP_NANOS);sampled.addAndGet(job.build.sampledColumns()-before);
            if(closed||job.cancelled)return;
            if(!done){if(FAST)worker.execute(()->step(job));else worker.schedule(()->step(job),2,TimeUnit.MILLISECONDS);return;}
            var encoded=CoarseCodec.encode(job.build.result());if(encoded.wireBytes()>2*1024*1024)throw new IOException("Preview transfer too large");
            var value=new VersionedColumn(generation.revisionClock().next(),encoded);
            completions.add(()->finish(job,value,null));
        }catch(Exception error){if(!closed&&!job.cancelled)completions.add(()->finish(job,null,error));}
    }
    private void finish(Job job,VersionedColumn value,Throwable error){
        if(closed||jobs.get(job.key)!=job)return;jobs.remove(job.key);
        if(error==null){completed++;cache.put(job.key,value);bytes+=cost(value);while(bytes>CACHE_BYTES||cache.size()>CACHE_ENTRIES){var first=cache.entrySet().iterator();var old=first.next();bytes-=cost(old.getValue());first.remove();}}
        else{failed++;dev.farfield.server.FarFieldServer.LOGGER.warn("Seed preview failed at {}",job.key.node,error);}
        requests.finish(job.key,value,error);
    }
    private static long cost(VersionedColumn c){return 512L+c.data().wireBytes();}
    public void tick(){owner();for(int i=0;i<16;i++){var completion=completions.poll();if(completion==null)break;completion.run();}}
    public Map<String,Object> status(){return Map.of("pending",jobs.size(),"completed",completed,"failed",failed,"cancelled",cancelled,"cacheHits",hits,"cacheBytes",bytes,"sampledColumns",sampled.get(),"workers",WORKERS);}
    private void owner(){if(!server.isSameThread())throw new IllegalStateException("Preview owner is server thread");}
    @Override public void close(){owner();closed=true;jobs.values().forEach(j->j.cancelled=true);jobs.clear();requests.cancelAll();worker.shutdownNow();completions.clear();cache.clear();bytes=0;}
}
