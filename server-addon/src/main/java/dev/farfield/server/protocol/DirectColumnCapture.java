package dev.farfield.server.protocol;

import io.netty.buffer.Unpooled;
import it.unimi.dsi.fastutil.ints.Int2IntOpenHashMap;
import java.util.*;
import net.minecraft.commands.arguments.blocks.BlockStateParser;
import net.minecraft.core.Holder;
import net.minecraft.core.SectionPos;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.DataLayer;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.PalettedContainerRO;
import net.minecraft.world.level.lighting.LayerLightEventListener;
import net.minecraft.world.level.lighting.LevelLightEngine;

/**
 * Singleplayer zero-copy snapshot from a live lit {@link LevelChunk} directly to {@link NativeColumn},
 * bypassing vanilla chunk markUnsaved / CompoundTag serialization and {@link SavedColumnDecoder} validation.
 * Owner-thread confined (not thread-safe across concurrent callers).
 */
public final class DirectColumnCapture {
    private static final String[] EMPTY_STRINGS = new String[0];
    private static final long[] EMPTY_LONGS = new long[0];
    private final IdentityHashMap<BlockState, String> stateNames = new IdentityHashMap<>(2048);
    private final IdentityHashMap<Holder<Biome>, String> biomeNames = new IdentityHashMap<>(256);
    private final FriendlyByteBuf blockBuffer = new FriendlyByteBuf(Unpooled.buffer(8192));
    private final Int2IntOpenHashMap globalRemap = new Int2IntOpenHashMap(512);
    private final int[] globalCells = new int[4096];
    private final Holder<?>[] biomePaletteScratch = new Holder<?>[64];
    private final int[] biomeIndicesScratch = new int[64];

    public DirectColumnCapture() {
        globalRemap.defaultReturnValue(-1);
    }

    /** Captures all non-empty terrain and light sections matching vanilla save semantics. */
    public NativeColumn capture(ServerLevel level, LevelChunk chunk) {
        if (stateNames.size() > 16384) stateNames.clear();
        if (biomeNames.size() > 2048) biomeNames.clear();
        ChunkPos pos = chunk.getPos();
        int minY = level.getMinY(), height = level.getHeight();
        boolean sky = level.dimensionType().hasSkyLight();
        LevelChunkSection[] chunkSections = chunk.getSections();
        LevelLightEngine lightEngine = level.getChunkSource().getLightEngine();
        LayerLightEventListener blockListener = lightEngine.getLayerListener(LightLayer.BLOCK);
        LayerLightEventListener skyListener = sky
                ? lightEngine.getLayerListener(LightLayer.SKY)
                : LayerLightEventListener.DummyLightLayerEventListener.INSTANCE;
        int minLight = lightEngine.getMinLightSection(), maxLight = lightEngine.getMaxLightSection();
        var sections = new HashMap<Integer, NativeColumn.Section>(chunkSections.length + 2);
        for (int sy = minLight; sy < maxLight; sy++) {
            int idx = chunk.getSectionIndexFromSectionY(sy);
            boolean inChunk = idx >= 0 && idx < chunkSections.length && chunkSections[idx] != null;
            SectionPos spos = SectionPos.of(pos, sy);
            DataLayer bl = blockListener.getDataLayerData(spos);
            byte[] blockLight = bl != null && !bl.isEmpty() ? bl.copy().getData() : null;
            DataLayer sl = sky ? skyListener.getDataLayerData(spos) : null;
            byte[] skyLight = sl != null && !sl.isEmpty() ? sl.copy().getData() : null;
            if (!inChunk && blockLight == null && skyLight == null) continue;
            String[] states = EMPTY_STRINGS, biomes = EMPTY_STRINGS;
            long[] blocks = EMPTY_LONGS, noise = EMPTY_LONGS;
            if (inChunk) {
                LevelChunkSection section = chunkSections[idx];
                var stateContainer = section.getStates();
                if (stateContainer.bitsPerEntry() == 0) {
                    states = new String[]{stateName(section.getBlockState(0, 0, 0))};
                } else {
                    var extractedBlocks = extractBlocks(stateContainer);
                    states = extractedBlocks.palette;
                    blocks = extractedBlocks.storage;
                }
                var biomeContainer = section.getBiomes();
                if (biomeContainer.bitsPerEntry() == 0) {
                    biomes = new String[]{biomeName(biomeContainer.get(0, 0, 0))};
                } else {
                    var extractedBiomes = extractBiomes(biomeContainer);
                    biomes = extractedBiomes.palette;
                    noise = extractedBiomes.storage;
                }
            }
            sections.put(sy, NativeColumn.Section.trusted(states, blocks, biomes, noise, blockLight, skyLight));
        }
        return new NativeColumn(pos.x(), pos.z(), minY, height, sky, sections);
    }

    private record PackedSection(String[] palette, long[] storage) {}

    private PackedSection extractBlocks(PalettedContainer<BlockState> source) {
        blockBuffer.clear();
        try {
            source.write(blockBuffer);
            int bits = blockBuffer.readUnsignedByte();
            if (bits == 0) {
                BlockState single = Block.BLOCK_STATE_REGISTRY.byId(blockBuffer.readVarInt());
                return new PackedSection(new String[]{stateName(single)}, EMPTY_LONGS);
            }
            if (bits <= 8) {
                int size = blockBuffer.readVarInt();
                String[] palette = new String[size];
                for (int i = 0; i < size; i++) {
                    palette[i] = stateName(Block.BLOCK_STATE_REGISTRY.byId(blockBuffer.readVarInt()));
                }
                int per = 64 / bits;
                int words = (4096 + per - 1) / per;
                long[] storage = new long[words];
                for (int w = 0; w < words; w++) storage[w] = blockBuffer.readLong();
                int expectedBits = NativeColumn.bits(size, 4);
                if (expectedBits != bits) storage = repack(storage, bits, 4096, expectedBits);
                return new PackedSection(palette, storage);
            }
            int per = 64 / bits;
            int words = (4096 + per - 1) / per;
            long mask = (1L << bits) - 1;
            globalRemap.clear();
            var local = new ArrayList<String>(64);
            int remaining = 4096, cell = 0;
            for (int w = 0; w < words; w++) {
                long word = blockBuffer.readLong();
                int count = Math.min(per, remaining);
                for (int i = 0; i < count; i++) {
                    int rawId = (int) (word & mask);
                    word >>>= bits;
                    int mapped = globalRemap.get(rawId);
                    if (mapped < 0) {
                        mapped = local.size();
                        globalRemap.put(rawId, mapped);
                        local.add(stateName(Block.BLOCK_STATE_REGISTRY.byId(rawId)));
                    }
                    globalCells[cell++] = mapped;
                }
                remaining -= count;
            }
            String[] palette = local.toArray(String[]::new);
            return new PackedSection(palette, packInts(globalCells, 4096, NativeColumn.bits(palette.length, 4)));
        } finally {
            blockBuffer.clear();
        }
    }

    @SuppressWarnings("unchecked")
    private PackedSection extractBiomes(PalettedContainerRO<Holder<Biome>> source) {
        int paletteCount = 0;
        for (int y = 0; y < 4; y++) {
            for (int z = 0; z < 4; z++) {
                for (int x = 0; x < 4; x++) {
                    Holder<Biome> holder = source.get(x, y, z);
                    int found = -1;
                    for (int p = 0; p < paletteCount; p++) {
                        if (biomePaletteScratch[p] == holder) { found = p; break; }
                    }
                    if (found < 0) {
                        found = paletteCount++;
                        biomePaletteScratch[found] = holder;
                    }
                    biomeIndicesScratch[x + z * 4 + y * 16] = found;
                }
            }
        }
        String[] palette = new String[paletteCount];
        for (int p = 0; p < paletteCount; p++) {
            palette[p] = biomeName((Holder<Biome>) biomePaletteScratch[p]);
            biomePaletteScratch[p] = null;
        }
        return new PackedSection(palette, packInts(biomeIndicesScratch, 64, NativeColumn.bits(paletteCount, 1)));
    }

    static long[] packInts(int[] values, int count, int bits) {
        if (bits == 0) return EMPTY_LONGS;
        int per = 64 / bits;
        long[] words = new long[(count + per - 1) / per];
        for (int i = 0; i < count; i++) {
            int w = i / per;
            words[w] |= (long) values[i] << ((i - w * per) * bits);
        }
        return words;
    }

    static long[] repack(long[] src, int srcBits, int count, int dstBits) {
        if (dstBits == 0) return EMPTY_LONGS;
        int srcPer = 64 / srcBits, dstPer = 64 / dstBits;
        long srcMask = (1L << srcBits) - 1;
        long[] dst = new long[(count + dstPer - 1) / dstPer];
        for (int i = 0; i < count; i++) {
            int sw = i / srcPer;
            int val = (int) ((src[sw] >>> ((i - sw * srcPer) * srcBits)) & srcMask);
            int dw = i / dstPer;
            dst[dw] |= (long) val << ((i - dw * dstPer) * dstBits);
        }
        return dst;
    }

    private String stateName(BlockState state) {
        if (state == null) return "minecraft:air";
        String cached = stateNames.get(state);
        if (cached == null) {
            cached = BlockStateParser.serialize(state);
            stateNames.put(state, cached);
        }
        return cached;
    }

    private String biomeName(Holder<Biome> holder) {
        String cached = biomeNames.get(holder);
        if (cached == null) {
            cached = holder.unwrapKey().map(k -> k.identifier().toString()).orElse("minecraft:plains");
            biomeNames.put(holder, cached);
        }
        return cached;
    }

    public void clear() {
        stateNames.clear();
        biomeNames.clear();
    }
}
