package dev.farfield.client.facts;

import com.mojang.brigadier.exceptions.CommandSyntaxException;
import dev.farfield.client.ChunkCapture;
import dev.farfield.client.material.FrozenNativeModels;
import dev.farfield.client.material.MaterialResolver;
import dev.farfield.client.material.NativeDetailCapture;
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
    public static long[] bakeStageNanos(){var out=new long[6];for(int i=0;i<6;i++)out[i]=BAKE_STAGE_NANOS.get(i);return out;}
    private static final Class<?> WATER_TINT=FluidTintSources.water().getClass();
    private static final Class<?> CONSTANT_FLUID_TINT=FluidTintSources.constant(0).getClass();

    public TerrainRebaker(ClientLevel environment) {
        requireClientThread(); cardinal=environment.cardinalLighting();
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
        for(String key:core.noiseBiomes())if(key!=null&&(stale||!r.biomes.containsKey(key)))biomes.add(key);
        // Assembled facts always carry this placeholder biome.
        if(stale||!r.biomes.containsKey("minecraft:plains"))biomes.add("minecraft:plains");
    }
    /**
     * Client thread: resolve keys exactly as a preparation does and publish them for bake workers. A state key is published
     * only once every state it adds has its material template; the keys still waiting for a model projection are returned.
     */
    public java.util.Set<String> warmKeys(java.util.Collection<String> stateKeys,java.util.Collection<String> biomeKeys){
        requireClientThread();MaterialResolver.pump();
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
            if(!backgroundSafe)requireClientThread();
            if(generation!=MaterialResolver.generation())throw new CancellationException("Resource generation changed before bake");
            long stage=System.nanoTime(),detailNanos=0;
            var world=new FactsWorld(sections,states,biomes,cardinal,blend,fallback,scale);
            world.extrapolateUnknownLight=preview;
            if(numeric&&numericRegistry!=null&&Boolean.parseBoolean(System.getProperty("farfield.sharedTintPages","true")))world.sharedTints=numericRegistry.tints();
            if(numeric&&numericRegistry!=null&&Boolean.parseBoolean(System.getProperty("farfield.globalBakeIds","true")))
                world.numeric=new NumericBakeInput(sections,LIT_FRONTIER,numericRegistry);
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
                if(uniform!=null){bakeStage(2,stage);BAKE_STAGE_NANOS.incrementAndGet(5);UNIFORM_SOLID_BAKES.incrementAndGet();return uniform;}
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
            for(int y=0;y<height;y++)for(int z=0;z<16;z++)for(int x=0;x<16;x++) {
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
                        }
                    }
                }
                boolean entityProxy=state!=null && state.hasBlockEntity() && state.getRenderShape()==RenderShape.INVISIBLE;
                boolean visible=state==null || entityProxy || state.getRenderShape()!=RenderShape.INVISIBLE;
                boolean hasFluid=state!=null && !state.getFluidState().isEmpty();
                if(!visible && !hasFluid)continue;
                boolean dark=ENCLOSED_DARK&&backgroundSafe&&state!=null&&!entityProxy&&!hasFluid&&enclosed(world,state,pos,neighbour);
                int index=x+z*16+y*256;
                boolean observe=PROFILE_CELLS&&(index&63)==((first.key().x()*31+first.key().y()*7+first.key().z())&63);
                long lightStarted=observe?dev.farfield.diagnostics.PerformanceMetrics.start():0;
                long sampled=!dark&&numeric&&state!=null&&!entityProxy?world.numeric.combinedLight(numericIndex,state.getLightEmission(world,pos),state.isCollisionShapeFullBlock(world,pos)):0;
                int light=dark?0:numeric&&state!=null&&!entityProxy?(int)(sampled>>>48):ChunkCapture.captureLight(world,pos);
                if(observe)dev.farfield.diagnostics.PerformanceMetrics.end(dev.farfield.diagnostics.PerformanceMetrics.Stage.CELL_LIGHT_SAMPLE,lightStarted);
                long materialStarted=observe?dev.farfield.diagnostics.PerformanceMetrics.start():0;
                if(state==null)solid.setMissing(index,key,light);
                else {
                    if(entityProxy)solid.setEntityProxy(index,state,world,pos,light);
                    else if(visible)set(solid,index,state,world,pos,light,dark,numeric?sampled:-1,capture);
                    if(hasFluid){
                        if(fluid==null)fluid=new ChunkCapture.Channel(height*256);set(fluid,index,state.getFluidState().createLegacyBlock(),world,pos,light,false,-1,capture==null?null:capture.fluid);
                        if(FLUID_SEAMS&&y==height-1){
                            var above=world.resolvedState(neighbour.set(pos.getX(),pos.getY()+1,pos.getZ()));
                            if(above!=null&&above.getFluidState().getType().isSame(state.getFluidState().getType()))fluid.continues(index,3);
                        }
                    }
                    if(details!=null){long detailStarted=System.nanoTime();details.captureCell(x,y,z,index);detailNanos+=System.nanoTime()-detailStarted;}
                }
                if(observe)dev.farfield.diagnostics.PerformanceMetrics.end(dev.farfield.diagnostics.PerformanceMetrics.Stage.CELL_MATERIAL_SAMPLE,materialStarted);
            }
            long cells=System.nanoTime();BAKE_STAGE_NANOS.addAndGet(2,cells-stage-detailNanos);BAKE_STAGE_NANOS.addAndGet(3,detailNanos);stage=cells;
            var tile=solid.tile(first.key().x(),first.key().z(),minY,height,details);
            if(fluid!=null&&fluid.any())tile=tile.withFluid(fluid.tile(first.key().x(),first.key().z(),minY,height,null));
            bakeStage(4,stage);BAKE_STAGE_NANOS.incrementAndGet(5);
            if(generation!=MaterialResolver.generation())throw new CancellationException("Resource generation changed during bake");
            return tile;
            } finally {if(captureWork!=null)captureWork.close();}
            } finally {if(world.numeric!=null)world.numeric.close();}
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
            CaptureState(BlockState state,MaterialResolver.CaptureTemplate template){
                this.state=state;this.template=template;constant=template!=null&&template.positionIndependent();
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
            var map=state.getMapColor(world,pos);int color=map==MapColor.NONE?0x858585:map.col;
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
        private static final class TintSlice {
            int y,queries;boolean built;TintIntegral integral;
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
                if(index>=0){int id=NumericBakeInput.biome(numeric.cell(index));return id==NumericBakeInput.UNKNOWN?null:numeric.global()?numeric.resolvedBiome(id):biomePalettes[numeric.sectionAt(pos.getY())][id];}
            }
            int section=sectionIndex(pos);var facts=sections.get(section);
            if(!contains(facts,pos))return null;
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
                var sample=new BlockPos.MutableBlockPos();int ox=first.key().x()*16-8,oz=first.key().z()*16-8,y=pos.getY();
                java.util.function.IntToLongFunction source=index->{
                    int x=ox+(index&31),z=oz+(index>>>5);var b=resolvedBiome(sample.set(x,y,z));
                    return b==null?-1:Integer.toUnsignedLong(rawTint(resolver,b,x,z));
                };
                if(slice.integral==null)slice.integral=new TintIntegral(32,source);else slice.integral.fill(source);
                slice.built=true;
            }
            int x=pos.getX()-first.key().x()*16+8,z=pos.getZ()-first.key().z()*16+8;
            return slice.integral.tint(x-blend,z-blend,x+blend+1,z+blend+1);
        }
        private String sourceBiome(BlockPos pos) {
            var facts = section(pos);
            return contains(facts, pos) ? facts.biomeAt(pos.getX() - facts.key().x() * 16,
                    pos.getY() - facts.key().originBlockY(), pos.getZ() - facts.key().z() * 16) : null;
        }
        @Override public int getBlockTint(BlockPos pos, ColorResolver resolver) {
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
