package dev.farfield.client.facts;

import dev.farfield.lod.facts.WorldSectionFacts;
import dev.farfield.lod.hierarchy.LodNodeKey;
import dev.farfield.mixin.BiomeManagerAccessor;
import dev.farfield.mixin.LayerLightSectionStorageAccessor;
import dev.farfield.mixin.LightEngineAccessor;
import dev.farfield.mixin.SkyDataLayerStorageMapAccessor;
import io.netty.buffer.Unpooled;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.TreeSet;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.commands.arguments.blocks.BlockStateParser;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.SectionPos;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.lighting.LayerLightEventListener;

/** Client-thread bulk copies. Published snapshots contain only owned primitive and string data. */
public final class TerrainFactsCapture {
    private TerrainFactsCapture() {}
    /** Retained for import sources and the source-format equivalence fixtures. */
    public interface Source extends FactsAssembler.Source {}

    public static boolean isLightingReady(ClientLevel level, int chunkX, int chunkZ) {
        return level.getChunkSource().getLightEngine().lightOnInColumn(SectionPos.getZeroNode(chunkX, chunkZ));
    }
    public static Batch newBatch(ClientLevel level) { return new Batch(level); }
    /** Session-local immutable-name reuse. Access only on the client thread. */
    public static final class Names {
        final IdentityHashMap<BlockState,String> states=new IdentityHashMap<>();
        final IdentityHashMap<Holder<Biome>,String> biomes=new IdentityHashMap<>();
    }
    public static Batch newBatch(ClientLevel level,Names names){return new Batch(level,names);}

    /** Synchronous compatibility entry point; production may assemble the returned snapshot on a worker. */
    public static WorldSectionFacts capture(LevelChunk center, int sectionY) {
        if (!(center.getLevel() instanceof ClientLevel level)) throw new IllegalArgumentException("Expected a client chunk");
        try (var batch = newBatch(level)) { return batch.capture(center, sectionY).assemble(); }
    }
    public static WorldSectionFacts capture(LodNodeKey key, int minY, int height, boolean hasSky, Source source) {
        return FactsAssembler.assemble(key, minY, height, hasSky, source);
    }

    /** Scope to one uninterrupted synchronous call, never a tick-spanning cache. */
    public static final class Batch implements AutoCloseable {
        private ClientLevel level;
        private final int minY, height;
        private final boolean hasSky;
        private final long biomeSeed;
        private final FactsAssembler.PageBatch factPages=new FactsAssembler.PageBatch();
        private final Map<Long, LevelChunk> chunks = new HashMap<>();
        private final Map<SectionKey, FrozenSection> sections = new HashMap<>();
        private final Map<QuartKey, String> quartBiomes = new HashMap<>();
        private final IdentityHashMap<BlockState, String> stateNames;
        private final IdentityHashMap<Holder<Biome>, String> biomeNames;
        private final FriendlyByteBuf blockBuffer=new FriendlyByteBuf(Unpooled.buffer(8192));

        private Batch(ClientLevel level) {this(level,new Names());}
        private Batch(ClientLevel level,Names names) {
            requireClientThread(); this.level = java.util.Objects.requireNonNull(level);
            if(names.states.size()>8192)names.states.clear();if(names.biomes.size()>2048)names.biomes.clear();
            stateNames=names.states;biomeNames=names.biomes;
            minY = level.getMinY(); height = level.getHeight(); hasSky = level.dimensionType().hasSkyLight();
            biomeSeed = ((BiomeManagerAccessor) level.getBiomeManager()).farfield$biomeZoomSeed();
        }
        public NativeSectionSnapshot core(LevelChunk center,int sectionY){
            requireClientThread();
            if(level==null||center.getLevel()!=level||chunk(center.getPos().x(),center.getPos().z())!=center)
                throw new IllegalStateException("Core capture requires a loaded, lit chunk");
            int cx=center.getPos().x(),cz=center.getPos().z();
            var key=new SectionKey(cx,sectionY,cz);var frozen=freeze(center,key);var noise=new String[64];
            // Core quart coordinates do not overlap another core and are already inside this
            // loaded column. Avoid 64 temporary coordinate keys and repeated chunk lookups.
            for(int y=0;y<4;y++)for(int z=0;z<4;z++)for(int x=0;x<4;x++)
                noise[x+z*4+y*16]=biomeName(center.getNoiseBiome(cx*4+x,sectionY*4+y,cz*4+z));
            return new NativeSectionSnapshot(new LodNodeKey(0,cx,sectionY,cz),minY,height,hasSky,biomeSeed,
                    frozen.blocks(),frozen.blockLight(),frozen.skyLight(),noise);
        }
        public CapturedNeighborhood capture(LevelChunk center, int sectionY) {
            requireClientThread();
            if (level == null) throw new IllegalStateException("Capture batch is closed");
            if (center.getLevel() != level || chunk(center.getPos().x(), center.getPos().z()) != center)
                throw new IllegalStateException("Capture requires a currently loaded, initially lit center chunk");
            int originY = Math.multiplyExact(sectionY, 16);
            if (originY < minY || (long) originY + 16 > (long) minY + height) throw new IllegalArgumentException("Section outside dimension");
            int cx = center.getPos().x(), cz = center.getPos().z();
            var blocks = new CapturedNeighborhood.BlockSection[27];
            var blockLight = new CapturedNeighborhood.LightSection[27];
            var skyLight = new CapturedNeighborhood.LightSection[27];
            for (int y = -1; y <= 1; y++) for (int z = -1; z <= 1; z++) for (int x = -1; x <= 1; x++) {
                int sy = sectionY + y;
                if ((long) sy * 16 < minY || (long) sy * 16 >= (long) minY + height) continue;
                var source = chunk(cx + x, cz + z);
                if (source == null) continue;
                var sectionKey = new SectionKey(cx + x, sy, cz + z);
                var frozen = sections.computeIfAbsent(sectionKey, ignored -> freeze(source, sectionKey));
                int index = x + 1 + (z + 1) * 3 + (y + 1) * 9;
                blocks[index] = frozen.blocks(); blockLight[index] = frozen.blockLight(); skyLight[index] = frozen.skyLight();
            }
            int qx = (cx * 16 - WorldSectionFacts.HALO - 2) >> 2;
            int qy = (originY - WorldSectionFacts.HALO - 2) >> 2;
            int qz = (cz * 16 - WorldSectionFacts.HALO - 2) >> 2;
            int extent = CapturedNeighborhood.NOISE_EXTENT;
            var biomes = new String[extent * extent * extent];
            for (int y = 0; y < extent; y++) for (int z = 0; z < extent; z++) for (int x = 0; x < extent; x++)
                biomes[x + z * extent + y * extent * extent] = biome(qx + x, qy + y, qz + z);
            return new CapturedNeighborhood(new LodNodeKey(0, cx, sectionY, cz), minY, height, hasSky, biomeSeed,
                    blocks, blockLight, skyLight, biomes, factPages);
        }
        public LevelChunk loadedChunk(int x,int z){requireClientThread();if(level==null)throw new IllegalStateException("Closed capture batch");return chunk(x,z);}
        private LevelChunk chunk(int x, int z) {
            long key = (long) x << 32 | z & 0xffffffffL;
            if (!chunks.containsKey(key)) {
                var source = level.getChunkSource().getChunk(x, z, false);
                chunks.put(key, source != null && isLightingReady(level, x, z) ? source : null);
            }
            return chunks.get(key);
        }
        private FrozenSection freeze(LevelChunk chunk, SectionKey key) {
            int sectionIndex = Math.floorDiv(key.y() * 16 - minY, 16);
            var blocks = freezeBlocks(chunk.getSections()[sectionIndex].getStates());
            var position = SectionPos.of(key.x(), key.y(), key.z());
            return new FrozenSection(blocks, freezeLight(level, LightLayer.BLOCK, position), freezeLight(level, LightLayer.SKY, position));
        }
        private CapturedNeighborhood.BlockSection freezeBlocks(PalettedContainer<BlockState> source) {
            var buffer = blockBuffer;buffer.clear();
            try {
                // Native write copies packed longs without unpacking/re-encoding 4096 block values.
                source.write(buffer);
                int bits = buffer.readUnsignedByte();
                if (bits > 31) throw new IllegalArgumentException("Unsupported block palette width");
                int[] paletteIds = null;
                if (bits == 0) paletteIds = new int[]{buffer.readVarInt()};
                else if (bits <= 8) {
                    int size = buffer.readVarInt();
                    if (size < 1 || size > 4096) throw new IllegalArgumentException("Invalid native block palette size");
                    paletteIds = new int[size];
                    for (int i = 0; i < size; i++) paletteIds[i] = buffer.readVarInt();
                }
                int words = bits == 0 ? 0 : (4096 + 64 / bits - 1) / (64 / bits);
                if (buffer.readableBytes() != words * Long.BYTES) throw new IllegalArgumentException("Invalid native block storage length");
                var storage = new long[words];
                for (int i = 0; i < words; i++) storage[i] = buffer.readLong();
                boolean global = paletteIds == null;
                if (global) {
                    // Resolve only used IDs on the owning thread; a worker never sees GlobalPalette's registry.
                    var used = new TreeSet<Integer>();
                    for (int i = 0; i < 4096; i++) used.add(CapturedNeighborhood.BlockSection.packedId(bits, storage, i));
                    paletteIds = used.stream().mapToInt(Integer::intValue).toArray();
                }
                var names = new String[paletteIds.length];
                for (int i = 0; i < paletteIds.length; i++) {
                    var state = Block.BLOCK_STATE_REGISTRY.byId(paletteIds[i]);
                    if (state == null) throw new IllegalArgumentException("Unknown native block state ID " + paletteIds[i]);
                    names[i] = stateNames.computeIfAbsent(state, BlockStateParser::serialize);
                }
                return new CapturedNeighborhood.BlockSection(bits, names, storage, global ? paletteIds : null);
            } finally { buffer.clear(); }
        }
        private String biome(int x, int y, int z) {
            // ChunkAccess clamps noise-biome Y even for a final block sample outside the dimension.
            y = Math.clamp(y, minY >> 2, (int) (((long) minY + height - 1) >> 2));
            var key = new QuartKey(x, y, z);
            if (quartBiomes.containsKey(key)) return quartBiomes.get(key);
            var chunk = chunk(x >> 2, z >> 2);
            String name = null;
            if (chunk != null) {
                name = biomeName(chunk.getNoiseBiome(x,y,z));
            }
            quartBiomes.put(key, name);
            return name;
        }
        private String biomeName(Holder<Biome> holder){
            if(!biomeNames.containsKey(holder))biomeNames.put(holder,holder.unwrapKey().map(value->value.identifier().toString()).orElse(null));
            return biomeNames.get(holder);
        }
        @Override public void close() {
            requireClientThread();if(level==null)return;level = null;blockBuffer.release();
            chunks.clear(); sections.clear(); quartBiomes.clear();
        }
    }

    private record SectionKey(int x, int y, int z) {}
    private record QuartKey(int x, int y, int z) {}
    private record FrozenSection(CapturedNeighborhood.BlockSection blocks, CapturedNeighborhood.LightSection blockLight,
                                 CapturedNeighborhood.LightSection skyLight) {}

    private static CapturedNeighborhood.LightSection freezeLight(ClientLevel level, LightLayer kind, SectionPos section) {
        var listener = level.getChunkSource().getLightEngine().getLayerListener(kind);
        if (listener == LayerLightEventListener.DummyLightLayerEventListener.INSTANCE) return CapturedNeighborhood.LightSection.constant(0);
        if (!(listener instanceof LightEngineAccessor engine)) return sampleListenerLight(listener, kind, section, level.getMaxSectionY());
        var view = ((LayerLightSectionStorageAccessor) engine.farfield$storage()).farfield$visibleSectionData();
        return freezeVisibleLight(listener, view, kind, section);
    }
    static CapturedNeighborhood.LightSection freezeVisibleLight(LayerLightEventListener listener,
            net.minecraft.world.level.lighting.DataLayerStorageMap<?> view, LightLayer kind, SectionPos section) {
        if (kind == LightLayer.SKY) {
            if (!(view instanceof SkyDataLayerStorageMapAccessor sky)) return sampleDenseLight(listener, section);
            int top = sky.farfield$topSections().get(SectionPos.getZeroNode(section.asLong()));
            if (top == sky.farfield$currentLowestY() || section.y() >= top) return CapturedNeighborhood.LightSection.constant(15);
        }
        var layer = view.getLayer(section.asLong());
        if (layer != null) return layer.isDefinitelyHomogenous() ? CapturedNeighborhood.LightSection.constant(layer.get(0, 0, 0))
                : CapturedNeighborhood.LightSection.layer(layer.getData());
        if (kind == LightLayer.BLOCK) return CapturedNeighborhood.LightSection.constant(0);
        // A missing sky layer takes the next layer's y=0, or full sky, for every local Y.
        var plane = new byte[128]; var pos = new BlockPos.MutableBlockPos();
        for (int z = 0; z < 16; z++) for (int x = 0; x < 16; x++) {
            int index = x + z * 16;
            int value = listener.getLightValue(pos.set(section.x() * 16 + x, section.y() * 16, section.z() * 16 + z));
            plane[index >> 1] |= (byte) (value << ((index & 1) * 4));
        }
        return CapturedNeighborhood.LightSection.column(plane);
    }
    private static final boolean LAYER_LIGHT=!"false".equalsIgnoreCase(System.getProperty("farfield.layerLightRead"));
    private static final boolean LAYER_LIGHT_VALIDATE_ALL=Boolean.getBoolean("farfield.layerLightValidateAll");
    private static final int LAYER_LIGHT_TRUST_AFTER=Math.max(0,Integer.getInteger("farfield.layerLightTrustAfter",64));
    /** Per listener class, for the layer read [0..3] and the column read [4..7]: sections fully validated, checks,
     *  mismatches, disabled flag. Client thread only. */
    private static final IdentityHashMap<Class<?>,long[]> LAYER_TRUST=new IdentityHashMap<>();
    public static final java.util.concurrent.atomic.AtomicLong layerLightReads=new java.util.concurrent.atomic.AtomicLong(),
            columnLightReads=new java.util.concurrent.atomic.AtomicLong(),
            layerLightDense=new java.util.concurrent.atomic.AtomicLong(),layerLightMismatches=new java.util.concurrent.atomic.AtomicLong();
    // Spot checks after trust: corners, center and a few interior cells (x + z*16 + y*256).
    private static final int[] SPOT={0,15,240,255,3840,3855,4080,4095,2184,1365,2730,819};
    /**
     * Non-vanilla light listener (for example a Starlight-based engine). Reading the whole section through
     * getDataLayerData costs one chunk lookup instead of 4096. When the listener has no layer for the section (sky above
     * or between stored sections), light does not vary with local Y: like vanilla, a missing sky section takes the
     * bottom plane of the nearest stored section above it, or full sky, so that plane is read from the layer above
     * (a few section lookups instead of 256 cell lookups). Each read is trusted per listener class only after it
     * matched getLightValue for every cell of the first
     * sections; later sections are still spot-checked, and a mismatch falls back to per-cell sampling for that section.
     * Repeated mismatches disable that read for the class.
     */
    private static CapturedNeighborhood.LightSection sampleListenerLight(LayerLightEventListener listener, LightLayer kind,
                                                                         SectionPos section, int maxSectionY) {
        if(LAYER_LIGHT){
            var trust=LAYER_TRUST.computeIfAbsent(listener.getClass(),ignored->new long[8]);
            var layer=listener.getDataLayerData(section);
            int slot=layer!=null?0:4;
            if(trust[slot+3]==0){
                boolean full=LAYER_LIGHT_VALIDATE_ALL||trust[slot]<LAYER_LIGHT_TRUST_AFTER;
                trust[slot+1]++;
                CapturedNeighborhood.LightSection result=null;
                var pos=new BlockPos.MutableBlockPos();
                if(layer!=null){
                    if(layerMatches(listener,layer,section,full,pos)){
                        layerLightReads.incrementAndGet();
                        result=layer.isDefinitelyHomogenous()?CapturedNeighborhood.LightSection.constant(layer.get(0,0,0))
                                :CapturedNeighborhood.LightSection.layer(layer.getData().clone());
                    }
                }else{
                    var plane=missingLayerPlane(listener,kind,section,maxSectionY,pos);int first=plane[0];boolean uniform=true;
                    for(int i=1;i<256&&uniform;i++)uniform=plane[i]==first;
                    if(columnMatches(listener,plane,section,full,pos)){
                        columnLightReads.incrementAndGet();
                        if(uniform)result=CapturedNeighborhood.LightSection.constant(first);
                        else{
                            var packed=new byte[128];
                            for(int i=0;i<256;i++)packed[i>>1]|=(byte)(plane[i]<<((i&1)*4));
                            result=CapturedNeighborhood.LightSection.column(packed);
                        }
                    }
                }
                if(result!=null){if(full)trust[slot]++;return result;}
                layerLightMismatches.incrementAndGet();
                // Light can change between the two reads; only a persistent disagreement disables the read.
                if(++trust[slot+2]>8&&trust[slot+2]*20>trust[slot+1]){
                    trust[slot+3]=1;
                    org.slf4j.LoggerFactory.getLogger(TerrainFactsCapture.class).warn(
                            "FarField: {} light from {} disagrees with per-block light ({} of {} sections); sampling per block",
                            slot==0?"Layer":"Column",listener.getClass().getName(),trust[slot+2],trust[slot+1]);
                }
            }
        }
        layerLightDense.incrementAndGet();
        return sampleDenseLight(listener,section);
    }
    private static boolean layerMatches(LayerLightEventListener listener,net.minecraft.world.level.chunk.DataLayer layer,SectionPos section,
                                        boolean full,BlockPos.MutableBlockPos pos){
        int count=full?4096:SPOT.length;
        for(int i=0;i<count;i++){
            int index=full?i:SPOT[i],x=index&15,z=index>>4&15,y=index>>8;
            if(listener.getLightValue(pos.set(section.x()*16+x,section.y()*16+y,section.z()*16+z))!=layer.get(x,y,z))return false;
        }
        return true;
    }
    /** The light of a section the listener stores no layer for: one value per (x,z), the same for every local Y. */
    private static int[] missingLayerPlane(LayerLightEventListener listener,LightLayer kind,SectionPos section,int maxSectionY,
                                           BlockPos.MutableBlockPos pos){
        var plane=new int[256];
        if(kind==LightLayer.SKY&&MISSING_SKY_FROM_ABOVE){
            for(int y=section.y()+1;y<=maxSectionY;y++){
                var above=listener.getDataLayerData(SectionPos.of(section.x(),y,section.z()));
                if(above==null)continue;
                for(int i=0;i<256;i++)plane[i]=above.get(i&15,0,i>>4);
                return plane;
            }
            java.util.Arrays.fill(plane,15);return plane;
        }
        if(kind==LightLayer.BLOCK&&MISSING_SKY_FROM_ABOVE)return plane;
        for(int i=0;i<256;i++)plane[i]=listener.getLightValue(pos.set(section.x()*16+(i&15),section.y()*16,section.z()*16+(i>>4)));
        return plane;
    }
    private static final boolean MISSING_SKY_FROM_ABOVE=!"false".equalsIgnoreCase(System.getProperty("farfield.missingLightFromAbove"));
    private static boolean columnMatches(LayerLightEventListener listener,int[] plane,SectionPos section,boolean full,BlockPos.MutableBlockPos pos){
        int count=full?4096:SPOT.length;
        for(int i=0;i<count;i++){
            int index=full?i:SPOT[i],x=index&15,z=index>>4&15,y=index>>8;
            if(y==0&&!MISSING_SKY_FROM_ABOVE)continue;
            if(listener.getLightValue(pos.set(section.x()*16+x,section.y()*16+y,section.z()*16+z))!=plane[x+z*16])return false;
        }
        return true;
    }
    /** Conservative compatibility path for a non-vanilla light listener. */
    private static CapturedNeighborhood.LightSection sampleDenseLight(LayerLightEventListener listener, SectionPos section) {
        var packed = new byte[2048]; var pos = new BlockPos.MutableBlockPos();
        for (int y = 0; y < 16; y++) for (int z = 0; z < 16; z++) for (int x = 0; x < 16; x++) {
            int index = x + z * 16 + y * 256;
            int value = listener.getLightValue(pos.set(section.x() * 16 + x, section.y() * 16 + y, section.z() * 16 + z));
            packed[index >> 1] |= (byte) (value << ((index & 1) * 4));
        }
        return CapturedNeighborhood.LightSection.layer(packed);
    }
    private static void requireClientThread() {
        if (!Minecraft.getInstance().isSameThread()) throw new IllegalStateException("Source snapshot capture requires the client thread");
    }
}
