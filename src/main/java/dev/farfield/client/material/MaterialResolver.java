package dev.farfield.client.material;

import com.mojang.brigadier.exceptions.CommandSyntaxException;
import dev.farfield.FarField;
import dev.farfield.client.TerrainWorkExecutor;
import java.util.concurrent.atomic.AtomicLong;
import net.minecraft.client.color.block.BlockTintSource;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import net.caffeinemc.mods.sodium.api.texture.SpriteUtil;
import net.minecraft.client.Minecraft;
import net.minecraft.client.model.geom.builders.UVPair;
import net.minecraft.client.renderer.block.BlockAndTintGetter;
import net.minecraft.client.renderer.block.FluidModel;
import net.minecraft.client.renderer.block.dispatch.BlockStateModelPart;
import net.minecraft.client.renderer.chunk.ChunkSectionLayer;
import net.minecraft.client.renderer.texture.MissingTextureAtlasSprite;
import net.minecraft.client.renderer.texture.TextureAtlas;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.client.resources.model.geometry.BakedQuad;
import net.minecraft.commands.arguments.blocks.BlockStateParser;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.data.AtlasIds;
import net.minecraft.tags.BlockTags;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.CardinalLighting;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.LeavesBlock;
import net.minecraft.world.level.block.RenderShape;
import net.minecraft.world.level.block.state.BlockState;

/**
 * Client-thread resource adapter. Persisted keys never contain atlas coordinates or runtime model IDs.
 * Coarse faces project complete static models into shared six-view proxies;
 * base/overlay descriptors remain the bounded fallback and native-detail path.
 */
public final class MaterialResolver {
    private static final Direction[] DIRECTIONS = {
            Direction.WEST, Direction.EAST, Direction.DOWN, Direction.UP, Direction.NORTH, Direction.SOUTH
    };
    private static final Map<String, StateMaterial> RESOLVED = new HashMap<>();
    private static final Map<BlockState, String> KEYS = new IdentityHashMap<>();
    private static final Map<BlockState,CaptureTemplate> CAPTURE_TEMPLATES=new IdentityHashMap<>();
    private static final Set<TextureAtlasSprite> ANIMATED_SPRITES = java.util.Collections.newSetFromMap(new IdentityHashMap<>());
    private static volatile long generation;
    private static final int MAX_RESOLVED = 16384;
    private static final long INPUT_RESERVATION = 1L * 1024 * 1024, MAX_INPUT_BYTES = 64L * 1024 * 1024;
    private static final AtomicLong inputBytes = new AtomicLong();
    private static final java.util.concurrent.atomic.AtomicInteger COMPLETED_PROJECTIONS = new java.util.concurrent.atomic.AtomicInteger();
    private static boolean hasUnsubmittedPending;
    private static long publishedProjections;
    private static final Map<String, ProjectionWork> PENDING = new java.util.LinkedHashMap<>();

    /** Retry on a later client budget; never execute queued projection on the caller. */
    public static final class PendingModelException extends RuntimeException {
        public PendingModelException() { super("Shared model projection pending", null, false, false); }
    }
    private static final class ProjectionWork {
        final long generation; final StateMaterial base; final List<ProjectedModel.Surface> input;
        final List<List<ProjectedModel.Surface>> animated; final boolean fluid,foliage;
        volatile ProjectedModel.Face[] result; volatile boolean done;
        volatile Throwable failure; volatile boolean cancelled; boolean submitted;
        private final java.util.concurrent.atomic.AtomicBoolean released=new java.util.concurrent.atomic.AtomicBoolean();
        ProjectionWork(StateMaterial base, List<ProjectedModel.Surface> input,
                       List<List<ProjectedModel.Surface>> animated, boolean fluid) {
            this.generation=MaterialResolver.generation; this.base=base; this.input=input; this.animated=animated; this.fluid=fluid;
            // Menu resource warmup may precede server tag binding; vanilla and
            // ordinary mod leaf blocks still get the same proxy when warmed early.
            foliage=!fluid&&FoliageProjection.supported(base.state()!=null
                            &&(base.state().getBlock() instanceof LeavesBlock||base.state().is(BlockTags.LEAVES)),
                    animated.stream().anyMatch(face->!face.isEmpty()),input);
        }
        void execute() {
            try {
                if(this.generation!=MaterialResolver.generation)return;
                var faces=foliage?FoliageProjection.bake(input):ProjectedModel.bake(input);
                for(int face=0;face<6;face++) {
                    if(fluid) faces[face]=faces[face].geometryOnlyCopy();
                    else if(!animated.get(face).isEmpty() && animated.get(face).getFirst()!=ANIMATED_FALLBACK)
                        faces[face]=ProjectedModel.liveTextureFaces(animated.get(face),face);
                }
                result=faces;
            } catch(Throwable error) { failure=error; }
            finally { done=true;COMPLETED_PROJECTIONS.incrementAndGet();if(cancelled||this.generation!=MaterialResolver.generation)release(); }
        }
        void release(){if(released.compareAndSet(false,true))releaseInput();}
    }
    private static boolean reserveInput() {
        if(!TerrainWorkExecutor.memoryBudget().tryAcquire(INPUT_RESERVATION))return false;
        while(true) {long current=inputBytes.get();
            if(current>MAX_INPUT_BYTES-INPUT_RESERVATION){TerrainWorkExecutor.memoryBudget().release(INPUT_RESERVATION);return false;}
            if(inputBytes.compareAndSet(current,current+INPUT_RESERVATION))return true;
        }
    }
    private static void releaseInput(){inputBytes.addAndGet(-INPUT_RESERVATION);TerrainWorkExecutor.memoryBudget().release(INPUT_RESERVATION);}

    /** Publish a bounded number of completed pure CPU projections on the resource owner. */
    public static void pump() { pump(8, 1_000_000L); }
    /** Publish a bounded warmup batch of completed projections without stalling frames. */
    public static void pumpWarmup() { pump(64, 2_000_000L); }
    /** Publish larger completed projection batches during warmup bursts. */
    public static void pumpHot() { pump(128, 6_000_000L); }
    private static void pump(int maxPublished, long budgetNanos) {
        requireClientThread(); int published=0; long deadline=System.nanoTime()+budgetNanos;
        boolean unsubmitted=false;
        var iterator=PENDING.entrySet().iterator();
        while(iterator.hasNext() && System.nanoTime()<deadline) {
            var entry=iterator.next(); var work=entry.getValue();
            if(!work.submitted) { work.submitted=TerrainWorkExecutor.tryExecuteProjection(work::execute); if(!work.submitted)unsubmitted=true; }
            if(!work.done)continue;
            if(published>=maxPublished){if(!unsubmitted)unsubmitted=PENDING.values().stream().anyMatch(w->!w.submitted);break;}
            iterator.remove(); published++;COMPLETED_PROJECTIONS.updateAndGet(v->v>0?v-1:0);
            try {
            if(work.generation!=generation)continue;
            if(work.failure!=null) { bakeFallbacks++; if(bakeFallbacks<=4)FarField.LOGGER.warn("Shared model projection failed; keeping textured proxy",work.failure); continue; }
            FaceMaterial[] faces=work.base.faces().clone(); int layer=work.foliage?0:work.base.layer();
            for(int face=0;face<6;face++) {
                var original=faces[face];
                // Complex animated faces intentionally retain their live-atlas proxy.
                if(!work.animated.get(face).isEmpty() && work.animated.get(face).getFirst()==ANIMATED_FALLBACK)continue;
                var projection=work.result[face]; int projectedLayer=projection.empty()?(work.foliage?0:original.layer()):projection.layer();
                layer=Math.max(layer,projectedLayer);
                faces[face]=new FaceMaterial(original.base(),original.overlay(),projectedLayer,original.shade(),
                        original.missing(),share(projection),original.lighting(),original.explicitTint(),
                        original.baseTint(),original.overlayTint(),original.extraLayers());
            }
            var base=work.base;
            RESOLVED.put(entry.getKey(),new StateMaterial(base.state(),faces,base.tintIndex(),layer,base.fluid(),base.tintIndices()));
            publishedProjections++;
            }finally{work.release();}
        }
        hasUnsubmittedPending=unsubmitted||(iterator.hasNext()&&hasUnsubmittedPending);
        if(PENDING.isEmpty())COMPLETED_PROJECTIONS.set(0);
    }
    // This identity sentinel is never passed to the rasterizer.
    private static final ProjectedModel.Surface ANIMATED_FALLBACK = new ProjectedModel.Surface(new float[12],new float[8],new int[4],new ProjectedModel.Texture(1,1,new int[]{0}),false,0);
    public static boolean prepare(String key) {
        requireClientThread();
        if(RESOLVED.containsKey(key) && !PENDING.containsKey(key))return true;
        if(!PENDING.isEmpty() && (COMPLETED_PROJECTIONS.get()>0 || hasUnsubmittedPending))pump();
        try {
            material(key);
            var work=PENDING.get(key);
            if(work!=null && !work.submitted){
                work.submitted=TerrainWorkExecutor.tryExecuteProjection(work::execute);
                if(!work.submitted)hasUnsubmittedPending=true;
            }
            return work==null;
        } catch(PendingModelException busy) { return false; }
    }

    private static final int MAX_BAKED_MODELS = 16384, MAX_SHARED_FACES = 8192, MAX_TINT_VARIANTS = 1024;
    private static final Map<ProjectedModel.Face, ProjectedModel.Face> SHARED_FACES = new HashMap<>();
    private static long bakedModels, bakeFallbacks, reusedFaces, tintVariants, tintFallbacks, animatedFaces, animatedFallbacks;

    private MaterialResolver() {}

    /** UV pairs are QuadMesh corners 0,1,2,3; overlays are composited after the base. */
    public record TextureLayer(float u00, float v00, float u10, float v10,
                               float u11, float v11, float u01, float v01, boolean tinted) {}
    public record AdditionalLayer(TextureLayer texture, int tint) {}

    public record FaceMaterial(TextureLayer base, TextureLayer overlay, int layer, float shade, boolean missing,
                               ProjectedModel.Face projection, CornerLighting lighting,
                               boolean explicitTint, int baseTint, int overlayTint, List<AdditionalLayer> extraLayers) {
        public FaceMaterial { extraLayers=List.copyOf(extraLayers); }
        public FaceMaterial(TextureLayer base, TextureLayer overlay, int layer, float shade, boolean missing,
                            ProjectedModel.Face projection, CornerLighting lighting,
                            boolean explicitTint, int baseTint, int overlayTint) {
            this(base,overlay,layer,shade,missing,projection,lighting,explicitTint,baseTint,overlayTint,List.of());
        }
        public FaceMaterial(TextureLayer base, TextureLayer overlay, int layer, float shade, boolean missing) {
            this(base, overlay, layer, shade, missing, null, null, false, -1, -1, List.of());
        }
        public FaceMaterial(TextureLayer base, TextureLayer overlay, int layer, float shade, boolean missing,
                             ProjectedModel.Face projection) {
            this(base, overlay, layer, shade, missing, projection, null, false, -1, -1, List.of());
        }
        public FaceMaterial(TextureLayer base, TextureLayer overlay, int layer, float shade, boolean missing,
                            ProjectedModel.Face projection, CornerLighting lighting) {
            this(base, overlay, layer, shade, missing, projection, lighting, false, -1, -1, List.of());
        }
    }

    public record CaptureMaterial(String key, int tint, byte layer, byte occlusion) {
        public CaptureMaterial(String key, int tint, byte layer) { this(key,tint,layer,(byte)(layer==0?63:0)); }
    }

    private record StateMaterial(BlockState state, FaceMaterial[] faces, int tintIndex, int layer, FluidModel fluid,
                                 int[] tintIndices) {}

    public static long generation() { return generation; }
    public static int pendingCount() { return PENDING.size(); }
    public static int maxPendingSlots() { return (int) (MAX_INPUT_BYTES / INPUT_RESERVATION); }
    public static boolean needsPump() { return COMPLETED_PROJECTIONS.get() > 0 || hasUnsubmittedPending; }
    public static long publishedProjections() { return publishedProjections; }
    public static Map<String, Long> debugModelBake() {
        return Map.of("bakedModels",bakedModels,"sharedFaces",(long)SHARED_FACES.size(),"reusedFaces",reusedFaces,
                "partialFaces",SHARED_FACES.keySet().stream().filter(f->f.coveredPixels()>0 && (f.coveredPixels()<256 || f.depth()>0)).count(),
                "bakeFallbacks",bakeFallbacks,"tintVariants",tintVariants,"tintFallbacks",tintFallbacks,
                "animatedFaces",animatedFaces,"animatedFallbacks",animatedFallbacks);
    }

    /** Call from the client mod-bus ModelEvent.BakingCompleted, after new model/atlas data is installed. */
    public static void clear() {
        requireClientThread();
        for(var work:PENDING.values()){
            work.cancelled=true;
            if(!work.submitted||work.done)work.release();
        }
        PENDING.clear();
        hasUnsubmittedPending=false;
        COMPLETED_PROJECTIONS.set(0);
        RESOLVED.clear();
        KEYS.clear();
        CAPTURE_TEMPLATES.clear();FrozenNativeModels.clearShared();
        ANIMATED_SPRITES.clear();
        SHARED_FACES.clear(); bakedModels=bakeFallbacks=reusedFaces=tintVariants=tintFallbacks=animatedFaces=animatedFallbacks=0;
        generation++;
    }

    public static String key(BlockState state) {
        requireClientThread();
        return KEYS.computeIfAbsent(state, BlockStateParser::serialize);
    }

    public static FaceMaterial resolve(String key, int face) {
        requireClientThread();
        if (face < 0 || face > 5) throw new IllegalArgumentException("Invalid face: " + face);
        if(!prepare(key))throw new PendingModelException();
        return material(key).faces()[face];
    }

    /** Registry identity for optional consumers of the baked material table. Zero means unknown. */
    public static int registryStateId(String key) {
        requireClientThread();
        var resolved = material(key).state();
        if (resolved != null) return Block.getId(resolved);
        // DETAIL descriptors retain their source key even though their per-face
        // texture is already captured from the native mesh.
        if (!DetailMaterialKey.isDetail(key)) return 0;
        try {
            return Block.getId(BlockStateParser.parseForBlock(BuiltInRegistries.BLOCK,
                    sourceStateKey(key), false).blockState());
        } catch (CommandSyntaxException | IllegalArgumentException missing) {
            return 0;
        }
    }

    /** Sodium otherwise stops atlas animation when a sprite is present only in distant geometry. */
    public static void markAnimatedSpritesActive() {
        requireClientThread();
        for (var sprite : ANIMATED_SPRITES) SpriteUtil.INSTANCE.markSpriteActive(sprite);
    }

    private static void rememberAnimation(TextureAtlasSprite sprite) {
        if (sprite.contents().isAnimated()) ANIMATED_SPRITES.add(sprite);
    }

    public static String sourceStateKey(String key) {
        String source = DetailMaterialKey.sourceStateKey(key);
        return TintMaterialKey.isTinted(source) ? TintMaterialKey.decode(source).sourceState() : source;
    }

    /** Intentional GPU-table fallback; unlike an unknown persisted state, this is not a warning. */
    public static FaceMaterial missingFace(int face) {
        requireClientThread();
        if (face < 0 || face > 5) throw new IllegalArgumentException("Invalid face: " + face);
        return missing(null).faces()[face];
    }

    /** Called only while taking the client-thread world snapshot, never from mesh/storage workers. */
    public static CaptureMaterial capture(BlockState state, BlockAndTintGetter level, BlockPos pos) {
        requireClientThread();
        String key = key(state);
        if(!prepare(key))throw new PendingModelException();
        StateMaterial material = material(key);
        int tint = 0xffffffff;
        if (material.fluid() != null && material.fluid().fluidTintSource() != null) {
            tint = material.fluid().fluidTintSource().colorInWorld(state.getFluidState(), state, level, pos);
        } else if (material.tintIndex() >= 0) {
            var source = Minecraft.getInstance().getBlockColors().getTintSource(state, material.tintIndex());
            if (source != null) tint = source.colorInWorld(state, level, pos);
        }
        if (material.tintIndices().length > 1 && material.tintIndices().length <= TintMaterialKey.MAX_TINTS) {
            var colors = new HashMap<Integer, Integer>();
            for (int index : material.tintIndices()) {
                var source = Minecraft.getInstance().getBlockColors().getTintSource(state, index);
                colors.put(index, source == null ? -1 : source.colorInWorld(state, level, pos));
            }
            key = TintMaterialKey.encode(key, colors);
            // Each layer gets its captured tint from the material key, including alpha.
            // Leaving the first tint in the voxel would apply its alpha twice.
            tint = -1;
        }
        int occlusion=0;
        for(int face=0;face<6;face++) {
            var projection=material.faces()[face].projection();
            // Unsupported models retain visible geometry but never prove hidden neighbours.
            if(projection!=null && projection.occludes())occlusion|=1<<face;
        }
        return new CaptureMaterial(key, tint, (byte) material.layer(), (byte)occlusion);
    }

    /** Frozen coarse metadata. Standard tint callbacks use only the immutable facts view. */
    public record CaptureTemplate(String key, int layer, byte occlusion, int tintIndex,
                                  int[] tintIndices, List<BlockTintSource> sources, FluidModel fluid) {
        public CaptureTemplate { tintIndices=tintIndices.clone(); sources=List.copyOf(sources); }
        @Override public int[] tintIndices() { return tintIndices.clone(); }
        private BlockTintSource source(int index) { return index<0 || index>=sources.size()?null:sources.get(index); }
        /** No tint callback can read the position: one capture serves every cell of this state. */
        public boolean positionIndependent() {
            return (fluid==null||fluid.fluidTintSource()==null)&&source(tintIndex)==null&&!(tintIndices.length>1&&tintIndices.length<=TintMaterialKey.MAX_TINTS);
        }
        public CaptureMaterial capture(BlockState state,BlockAndTintGetter world,BlockPos pos) {
            int tint=-1;
            if(fluid!=null && fluid.fluidTintSource()!=null)tint=fluid.fluidTintSource().colorInWorld(state.getFluidState(),state,world,pos);
            else {var source=source(tintIndex);if(source!=null)tint=source.colorInWorld(state,world,pos);}
            String capturedKey=key;
            if(tintIndices.length>1 && tintIndices.length<=TintMaterialKey.MAX_TINTS) {
                var colors=new HashMap<Integer,Integer>();
                for(int index:tintIndices) {var source=source(index);colors.put(index,source==null?-1:source.colorInWorld(state,world,pos));}
                capturedKey=TintMaterialKey.encode(key,colors);
                tint=-1;
            }
            return new CaptureMaterial(capturedKey,tint,(byte)layer,occlusion);
        }
        /** Direct single-channel tint evaluation without CaptureMaterial allocation; matches {@link #capture} .tint(). */
        public int captureTint(BlockState state,BlockAndTintGetter world,BlockPos pos) {
            if(tintIndices.length>1 && tintIndices.length<=TintMaterialKey.MAX_TINTS) return -1;
            if(fluid!=null && fluid.fluidTintSource()!=null) return fluid.fluidTintSource().colorInWorld(state.getFluidState(),state,world,pos);
            var source=source(tintIndex);
            return source!=null?source.colorInWorld(state,world,pos):-1;
        }
    }
    public static CaptureTemplate snapshot(BlockState state) {
        requireClientThread();var cached=CAPTURE_TEMPLATES.get(state);if(cached!=null)return cached;
        String key=key(state); if(!prepare(key))throw new PendingModelException();
        var material=material(key); int occlusion=0;
        for(int face=0;face<6;face++)if(material.faces()[face].projection()!=null && material.faces()[face].projection().occludes())occlusion|=1<<face;
        var template=new CaptureTemplate(key,material.layer(),(byte)occlusion,material.tintIndex(),material.tintIndices(),
                Minecraft.getInstance().getBlockColors().getTintSources(state),material.fluid());
        if(CAPTURE_TEMPLATES.size()<MAX_RESOLVED)CAPTURE_TEMPLATES.put(state,template);
        return template;
    }

    private static StateMaterial material(String key) {
        var existing = RESOLVED.get(key);
        if (existing != null) return existing;
        if (TintMaterialKey.isTinted(key)) {
            if (tintVariants >= MAX_TINT_VARIANTS) {
                tintFallbacks++;
                try { String source=TintMaterialKey.decode(key).sourceState();
                    if(!prepare(source))throw new PendingModelException();return material(source); }
                catch (IllegalArgumentException invalid) { return missing(null); }
            }
        }
        var built=build(key);
        if(TintMaterialKey.isTinted(key))tintVariants++;
        if(RESOLVED.size()>=MAX_RESOLVED) {
            var iterator=RESOLVED.keySet().iterator();
            while(iterator.hasNext())if(!PENDING.containsKey(iterator.next())) {iterator.remove();break;}
        }
        RESOLVED.put(key,built); return built;
    }

    private static StateMaterial build(String key) {
        if (DetailMaterialKey.isDetail(key)) return detailMaterial(key);
        if(!reserveInput())throw new PendingModelException();
        try { return buildPrepared(key); }
        finally { if(!PENDING.containsKey(key))releaseInput(); }
    }
    private static StateMaterial buildPrepared(String requestedKey) {
        String key=requestedKey;
        Map<Integer, Integer> worldTints = null;
        if (TintMaterialKey.isTinted(key)) {
            try {
                var descriptor = TintMaterialKey.decode(key);
                key = descriptor.sourceState();
                worldTints = descriptor.colors();
            } catch (IllegalArgumentException invalid) {
                FarField.LOGGER.warn("FarField rejected invalid static model tint material", invalid);
                return missing(null);
            }
        }
        BlockState state;
        try {
            state = BlockStateParser.parseForBlock(BuiltInRegistries.BLOCK, key, false).blockState();
        } catch (CommandSyntaxException exception) {
            FarField.LOGGER.warn("FarField material state no longer exists: {}; using missing texture", key);
            return missing(null);
        }
        var models = Minecraft.getInstance().getModelManager();
        // Pure fluids have a dedicated model API. Waterlogged solids retain their solid model this version.
        if (state.getRenderShape() == RenderShape.INVISIBLE && !state.getFluidState().isEmpty()) {
            var fluid = models.getFluidStateModelSet().get(state.getFluidState());
            FaceMaterial[] faces = new FaceMaterial[6];
            int layer = layer(fluid.layer());
            var input=SharedModelBaker.fluidInput(state.getFluidState().getOwnHeight());
            for (int face = 0; face < faces.length; face++) {
                var sprite = (face == 2 || face == 3 ? fluid.stillMaterial() : fluid.flowingMaterial()).sprite();
                faces[face] = new FaceMaterial(rectangle(sprite, fluid.fluidTintSource() != null), null,
                        layer, shade(face), isMissing(sprite));
            }
            var base=new StateMaterial(state, faces, -1, layer, fluid, new int[0]);
            PENDING.put(requestedKey,new ProjectionWork(base,input,
                    java.util.Collections.nCopies(6,List.of()),true));
            return base;
        }
        var model = models.getBlockStateModelSet().get(state);
        List<BlockStateModelPart> parts = new ArrayList<>();
        try {
            // Deterministic variant; dynamic connected/block-entity model data is intentionally not persisted.
            model.collectParts(BlockAndTintGetter.EMPTY, BlockPos.ZERO, state, RandomSource.create(42L), parts);
        } catch (RuntimeException exception) {
            FarField.LOGGER.warn("FarField cannot resolve model {}; using missing texture", key, exception);
            return missing(state);
        }
        FaceMaterial[] faces = new FaceMaterial[6];
        List<ProjectedModel.Surface> input=null;
        try {
            if(bakedModels>=MAX_BAKED_MODELS)throw new IllegalArgumentException("Shared model budget exhausted");
            input=SharedModelBaker.input(parts, worldTints);bakedModels++;
        } catch(RuntimeException failure) {
            bakeFallbacks++;
            if(bakeFallbacks<=4)FarField.LOGGER.warn("FarField model projection unavailable for {}; using conservative textured proxy",key,failure);
        }
        int tintIndex = -1, layer = 0;
        var tintIndices = new java.util.TreeSet<Integer>();
        for (var part : parts) {
            for (Direction direction : Direction.values()) collectTints(tintIndices, part.getQuads(direction));
            collectTints(tintIndices, part.getQuads(null));
        }
        for (int face = 0; face < faces.length; face++) {
            List<BakedQuad> quads = new ArrayList<>();
            for (var part : parts) {
                quads.addAll(part.getQuads(DIRECTIONS[face]));
                for (var quad : part.getQuads(null)) {
                    if (quad.direction() == DIRECTIONS[face]) quads.add(quad);
                }
            }
            quads.removeIf(quad -> !quad.materialInfo().sprite().atlasLocation().equals(TextureAtlas.LOCATION_BLOCKS));
            final int currentFace = face;
            quads.sort(Comparator.comparingDouble((BakedQuad quad) -> projectedArea(quad, currentFace)).reversed());
            BakedQuad base = quads.isEmpty() ? null : quads.getFirst();
            // Grass sides must retain both the untinted dirt/grass base and tinted grass overlay.
            for (var quad : quads) {
                if (!quad.materialInfo().isTinted()) { base = quad; break; }
            }
            BakedQuad overlay = null;
            if (base != null) {
                for (var quad : quads) {
                    if (quad != base && quad.materialInfo().isTinted()
                            && quad.materialInfo().sprite() != base.materialInfo().sprite()) {
                        overlay = quad;
                        break;
                    }
                }
                if (base.materialInfo().isTinted()) tintIndex = preferredTint(tintIndex, base.materialInfo().tintIndex());
                if (overlay != null) tintIndex = preferredTint(tintIndex, overlay.materialInfo().tintIndex());
                int faceLayer = layer(base.materialInfo().layer());
                if (overlay != null) faceLayer = Math.max(faceLayer, layer(overlay.materialInfo().layer()));
                layer = Math.max(layer, faceLayer);
                faces[face] = tintedFace(texture(base, face), overlay == null ? null : texture(overlay, face),
                        faceLayer, shade(parts, base, face), isMissing(base.materialInfo().sprite()),
                        worldTints,base,overlay);
            } else {
                var sprite = model.particleMaterial(BlockAndTintGetter.EMPTY, BlockPos.ZERO, state).sprite();
                // Crosses and non-cube models become textured coarse proxies, not empty terrain.
                var sources = Minecraft.getInstance().getBlockColors().getTintSources(state);
                boolean tinted = !sources.isEmpty();
                if (tinted) tintIndex = preferredTint(tintIndex, 0);
                int faceLayer = layer(ChunkSectionLayer.byTransparency(sprite.transparency()));
                layer = Math.max(layer, faceLayer);
                faces[face] = new FaceMaterial(rectangle(sprite, tinted), null, faceLayer, shade(parts, null, face), isMissing(sprite));
            }
        }
        var animatedInputs=new ArrayList<List<ProjectedModel.Surface>>(java.util.Collections.nCopies(6,List.of()));
        if(input!=null)for(int face=0;face<6;face++) {
            var original=faces[face]; var animated=SharedModelBaker.animatedFace(parts,face);
            if(!animated.animated())continue;
            if(!animated.surfaces().isEmpty()) {
                var quads=animated.quads(); var baseQuad=quads.getFirst();
                var overlayQuad=quads.size()>1?quads.get(1):null;
                int animatedLayer=quads.stream().mapToInt(q->layer(q.materialInfo().layer())).max().orElse(0);
                var extras=new ArrayList<AdditionalLayer>();
                for(int index=2;index<quads.size();index++) {
                    var quad=quads.get(index);
                    int tint=worldTints!=null && quad.materialInfo().isTinted()
                            ? worldTints.getOrDefault(quad.materialInfo().tintIndex(),-1):-1;
                    extras.add(new AdditionalLayer(texture(quad,face,true),tint));
                }
                var two=tintedFace(texture(baseQuad,face,true),
                        overlayQuad==null?null:texture(overlayQuad,face,true),animatedLayer,
                        original.shade(),original.missing(),worldTints,baseQuad,overlayQuad);
                faces[face]=new FaceMaterial(two.base(),two.overlay(),two.layer(),two.shade(),two.missing(),
                        null,null,two.explicitTint(),two.baseTint(),two.overlayTint(),extras);
                layer=Math.max(layer,animatedLayer); animatedInputs.set(face,animated.surfaces()); animatedFaces++;
            } else { animatedInputs.set(face,List.of(ANIMATED_FALLBACK)); animatedFallbacks++; }
        }
        var base=new StateMaterial(state,faces,tintIndex,layer,null,tintIndices.stream().mapToInt(Integer::intValue).toArray());
        if(input!=null)PENDING.put(requestedKey,new ProjectionWork(base,input,animatedInputs,false));
        return base;
    }
    private static FaceMaterial tintedFace(TextureLayer base,TextureLayer overlay,int layer,float shade,
                                           boolean missing,Map<Integer,Integer> tints,BakedQuad baseQuad,BakedQuad overlayQuad) {
        boolean explicit=tints!=null;
        int baseTint=explicit && baseQuad.materialInfo().isTinted()
                ? tints.getOrDefault(baseQuad.materialInfo().tintIndex(),-1):-1;
        int overlayTint=explicit && overlayQuad!=null && overlayQuad.materialInfo().isTinted()
                ? tints.getOrDefault(overlayQuad.materialInfo().tintIndex(),-1):-1;
        return new FaceMaterial(base,overlay,layer,shade,missing,null,null,explicit,baseTint,overlayTint);
    }

    private static void collectTints(java.util.Set<Integer> indices, List<BakedQuad> quads) {
        for (var quad : quads) if (quad.materialInfo().isTinted()) indices.add(quad.materialInfo().tintIndex());
    }

    private static ProjectedModel.Face share(ProjectedModel.Face face) {
        var existing=SHARED_FACES.get(face);
        if(existing!=null){reusedFaces++;return existing;}
        if(SHARED_FACES.size()>=MAX_SHARED_FACES){bakeFallbacks++;return null;}
        SHARED_FACES.put(face,face);return face;
    }

    private static StateMaterial detailMaterial(String key) {
        try {
            var descriptor = DetailMaterialKey.decode(key);
            var sprite = Minecraft.getInstance().getAtlasManager().getAtlasOrThrow(AtlasIds.BLOCKS)
                    .getSprite(net.minecraft.resources.Identifier.parse(descriptor.sprite()));
            rememberAnimation(sprite);
            float[] uv = descriptor.uv();
            var texture = new TextureLayer(sprite.getU(uv[0]), sprite.getV(uv[1]),
                    sprite.getU(uv[2]), sprite.getV(uv[3]), sprite.getU(uv[4]), sprite.getV(uv[5]),
                    sprite.getU(uv[6]), sprite.getV(uv[7]), false);
            FaceMaterial[] faces = new FaceMaterial[6];
            // Native capture has already applied tint and cardinal lighting to its vertex colors.
            java.util.Arrays.fill(faces, new FaceMaterial(texture, null, descriptor.layer(), 1, isMissing(sprite), null, null));
            return new StateMaterial(null, faces, -1, descriptor.layer(), null, new int[0]);
        } catch (IllegalArgumentException exception) {
            FarField.LOGGER.warn("FarField rejected invalid detail material {}; using missing texture", key, exception);
            return missing(null);
        }
    }

    private static int preferredTint(int previous, int candidate) {
        // The ordinary/fallback path has one tint; bounded multi-tint static models bake captured colors by index.
        return previous < 0 ? candidate : Math.min(previous, candidate);
    }

    private static TextureLayer texture(BakedQuad quad, int face) {
        return texture(quad, face, false);
    }

    private static TextureLayer texture(BakedQuad quad, int face, boolean wholeCell) {
        rememberAnimation(quad.materialInfo().sprite());
        float[][] vertices = new float[4][4];
        for (int vertex = 0; vertex < 4; vertex++) {
            var position = quad.position(vertex);
            vertices[vertex][0] = FaceUv.s(face, position.x(), position.y(), position.z());
            vertices[vertex][1] = FaceUv.t(face, position.x(), position.y(), position.z());
            vertices[vertex][2] = UVPair.unpackU(quad.packedUV(vertex));
            vertices[vertex][3] = UVPair.unpackV(quad.packedUV(vertex));
        }
        try {
            float[] uv = wholeCell ? FaceUv.projectWholeCell(vertices) : FaceUv.project(vertices);
            return new TextureLayer(uv[0], uv[1], uv[2], uv[3], uv[4], uv[5], uv[6], uv[7], quad.materialInfo().isTinted());
        } catch (IllegalArgumentException ignored) {
            return rectangle(quad.materialInfo().sprite(), quad.materialInfo().isTinted());
        }
    }

    private static double projectedArea(BakedQuad quad, int face) {
        float minS = Float.POSITIVE_INFINITY, minT = minS, maxS = Float.NEGATIVE_INFINITY, maxT = maxS;
        for (int vertex = 0; vertex < 4; vertex++) {
            var p = quad.position(vertex);
            float s = FaceUv.s(face, p.x(), p.y(), p.z()), t = FaceUv.t(face, p.x(), p.y(), p.z());
            minS = Math.min(minS, s); maxS = Math.max(maxS, s); minT = Math.min(minT, t); maxT = Math.max(maxT, t);
        }
        return (maxS - minS) * (maxT - minT);
    }

    private static TextureLayer rectangle(TextureAtlasSprite sprite, boolean tinted) {
        rememberAnimation(sprite);
        return new TextureLayer(sprite.getU0(), sprite.getV1(), sprite.getU1(), sprite.getV1(),
                sprite.getU1(), sprite.getV0(), sprite.getU0(), sprite.getV0(), tinted);
    }

    private static StateMaterial missing(BlockState state) {
        var sprite = Minecraft.getInstance().getAtlasManager().getAtlasOrThrow(AtlasIds.BLOCKS)
                .getSprite(MissingTextureAtlasSprite.getLocation());
        FaceMaterial[] faces = new FaceMaterial[6];
        for (int face = 0; face < 6; face++) faces[face] = new FaceMaterial(rectangle(sprite, false), null, 0, shade(face), true);
        return new StateMaterial(state, faces, -1, 0, null, new int[0]);
    }

    private static boolean isMissing(TextureAtlasSprite sprite) {
        return sprite.contents().name().equals(MissingTextureAtlasSprite.getLocation());
    }

    private static int layer(ChunkSectionLayer layer) {
        return switch (layer) { case SOLID -> 0; case CUTOUT -> 1; case TRANSLUCENT -> 2; };
    }

    private static float shade(List<BlockStateModelPart> parts, BakedQuad base, int face) {
        if (base != null) return shade(base.materialInfo().shadeDirectionOverride(), face);
        float maxShade = Float.NEGATIVE_INFINITY;
        for (var part : parts) {
            for (Direction direction : Direction.values()) {
                maxShade = Math.max(maxShade, maxShadeForFace(part.getQuads(direction), face));
            }
            maxShade = Math.max(maxShade, maxShadeForFace(part.getQuads(null), face));
        }
        return Float.isFinite(maxShade) ? maxShade : shade(face);
    }

    private static float maxShadeForFace(List<BakedQuad> quads, int face) {
        float maxShade = Float.NEGATIVE_INFINITY;
        for (var quad : quads) {
            if (SharedModelBaker.faces(quad, face)) {
                maxShade = Math.max(maxShade, shade(quad.materialInfo().shadeDirectionOverride(), face));
            }
        }
        return maxShade;
    }

    static float shade(Direction override, int face) {
        return CardinalLighting.DEFAULT.byFace(override != null ? override : DIRECTIONS[face]);
    }

    private static float shade(int face) { return CardinalLighting.DEFAULT.byFace(DIRECTIONS[face]); }

    private static void requireClientThread() {
        if (!Minecraft.getInstance().isSameThread()) throw new IllegalStateException("Material resolution requires the client thread");
    }
}
