package dev.farfield.server.worldgen;

import dev.farfield.server.mixin.BiomeManagerAccess;
import dev.farfield.server.mixin.ChunkAccessHeightmaps;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.Function;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.SectionPos;
import net.minecraft.server.level.WorldGenRegion;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.levelgen.feature.AbstractOreFeature;
import net.minecraft.world.level.levelgen.feature.BlockReplacement;
import net.minecraft.util.RandomSource;

/**
 * Exact shortcuts in the feature step (farfield.server.fastFeatures, default on). Vanilla runs every chunk's features on
 * one serial executor per level (ChunkMap's "worldgen" ConsecutiveExecutor), so this step caps generation; these cut its
 * three largest avoidable costs:
 * <ul>
 * <li>Ore placement probes. Before placing, an ore checks every column around its origin (up to 121) for one whose
 * OCEAN_FLOOR_WG height reaches the ore's lowest y; ores placed above the terrain (90 upper iron and 30 upper coal tries
 * per chunk) check them all and give up. An upper bound of each chunk's heights (see HeightmapBound) proves "none"
 * without the scan; any doubt runs the vanilla scan.</li>
 * <li>Air exposure tests of ores read their six neighbours through a lookup function each; when all six lie in the
 * ore position's own section they are read from it directly.</li>
 * <li>BiomeFilter placement checks use ZoomedBiomes for the chunk being decorated.</li>
 * </ul>
 * Random draws, block reads and writes happen exactly as in vanilla. farfield.server.verifyFeatures runs the vanilla
 * computation alongside each shortcut and counts differences.
 */
public final class FeatureFastPaths {
    public static final boolean ENABLED = dev.farfield.server.FastDefaults.enabled("farfield.server.fastFeatures");
    public static final boolean VERIFY = Boolean.getBoolean("farfield.server.verifyFeatures");
    private static final LongAdder PROBES = new LongAdder(), PROBES_SKIPPED = new LongAdder(), PROBE_MISMATCHES = new LongAdder(),
            AIR_FAST = new LongAdder(), AIR_EXACT = new LongAdder(), AIR_MISMATCHES = new LongAdder(), BIOME_MISMATCHES = new LongAdder();
    private static final java.util.Set<Current> ALL = java.util.concurrent.ConcurrentHashMap.newKeySet();
    private static final ThreadLocal<Current> CURRENT = ThreadLocal.withInitial(() -> {
        var current = new Current();
        ALL.add(current);
        return current;
    });

    private record BiomeCache(Object region, ZoomedBiomes<Holder<Biome>> biomes) {}

    /** Per-thread state: the section of the ore position being tested, and the biome cache of the region being decorated. */
    private static final class Current {
        volatile LevelChunkSection section; long sectionKey;
        volatile BiomeCache biomeCache;
    }

    private FeatureFastPaths() {}

    /**
     * True only when no column of the probe square [xStart, xStart + size]^2 can have an OCEAN_FLOOR_WG height of at
     * least yStart. False means "unknown": the caller runs the vanilla scan.
     */
    public static boolean noColumnReaches(WorldGenLevel level, int xStart, int zStart, int size, int yStart) {
        PROBES.increment();
        if (!(level instanceof WorldGenRegion region)) return false;
        for (int cx = SectionPos.blockToSectionCoord(xStart); cx <= SectionPos.blockToSectionCoord(xStart + size); cx++)
            for (int cz = SectionPos.blockToSectionCoord(zStart); cz <= SectionPos.blockToSectionCoord(zStart + size); cz++) {
                if (!region.hasChunk(cx, cz)) return false;
                Heightmap heightmap = ((ChunkAccessHeightmaps) region.getChunk(cx, cz)).farfield$heightmaps().get(Heightmap.Types.OCEAN_FLOOR_WG);
                // A missing heightmap is primed by the vanilla scan; leave that to it.
                if (heightmap == null || ((HeightmapBound) heightmap).farfield$maxFirstAvailable() >= yStart) return false;
            }
        PROBES_SKIPPED.increment();
        return true;
    }

    /** The vanilla probe of OreFeature.place. */
    public static boolean anyColumnReaches(WorldGenLevel level, int xStart, int zStart, int size, int yStart) {
        for (int x = xStart; x <= xStart + size; x++)
            for (int z = zStart; z <= zStart + size; z++)
                if (yStart <= level.getHeight(Heightmap.Types.OCEAN_FLOOR_WG, x, z)) return true;
        return false;
    }

    public static void probeChecked(boolean vanillaFound) { if (vanillaFound) PROBE_MISMATCHES.increment(); }

    /** OreFeature.doPlace just looked up the section of pos. */
    public static void section(LevelChunkSection section, BlockPos pos) {
        var current = CURRENT.get(); current.section = section; current.sectionKey = SectionPos.asLong(pos);
    }

    /** AbstractOreFeature.canPlaceOre, with the air test reading an interior position's neighbours from its section. */
    public static boolean canPlaceOre(AbstractOreFeature feature, BlockState state, Function<BlockPos, BlockState> blockGetter, RandomSource random,
            BlockReplacement target, BlockPos.MutableBlockPos pos) {
        if (!target.target().test(state, pos, random)) return false;
        if (skipAirCheck(feature.discardChanceOnAirExposure(), random::nextFloat)) return true;
        return !adjacentToAir(blockGetter, pos);
    }

    @FunctionalInterface interface FloatSource { float next(); }

    /** AbstractOreFeature.shouldSkipAirCheck: a random value is drawn only for a chance strictly between 0 and 1. */
    static boolean skipAirCheck(float discard, FloatSource random) {
        return discard <= 0.0F || discard < 1.0F && random.next() >= discard;
    }

    private static boolean adjacentToAir(Function<BlockPos, BlockState> blockGetter, BlockPos pos) {
        var current = CURRENT.get(); var section = current.section;
        int x = pos.getX() & 15, y = pos.getY() & 15, z = pos.getZ() & 15;
        if (section == null || current.sectionKey != SectionPos.asLong(pos) || x == 0 || x == 15 || y == 0 || y == 15 || z == 0 || z == 15) {
            AIR_EXACT.increment();
            return AbstractOreFeature.isAdjacentToAir(blockGetter, pos);
        }
        AIR_FAST.increment();
        boolean air = section.getBlockState(x, y - 1, z).isAir() || section.getBlockState(x, y + 1, z).isAir()
                || section.getBlockState(x, y, z - 1).isAir() || section.getBlockState(x, y, z + 1).isAir()
                || section.getBlockState(x - 1, y, z).isAir() || section.getBlockState(x + 1, y, z).isAir();
        if (VERIFY && air != AbstractOreFeature.isAdjacentToAir(blockGetter, pos)) AIR_MISMATCHES.increment();
        return air;
    }

    /** Clears the per-thread section reference after an ore placement finishes. */
    public static void clearSection() {
        CURRENT.get().section = null;
    }

    /** Clears all thread-local references held for worldgen cleanup on server stop. */
    public static void clearAll() {
        for (var current : ALL) {
            current.section = null;
            current.biomeCache = null;
        }
    }

    /** BiomeFilter's biome lookup. */
    public static Holder<Biome> biome(WorldGenLevel level, BlockPos pos) {
        if (!(level instanceof WorldGenRegion region)) return level.getBiome(pos);
        var current = CURRENT.get();
        var cache = current.biomeCache;
        if (cache == null || cache.region() != region) {
            var manager = region.getBiomeManager(); var source = ((BiomeManagerAccess) (Object) manager).farfield$noiseBiomeSource(); var center = region.getCenter();
            cache = new BiomeCache(region, new ZoomedBiomes<>(source::getNoiseBiome, manager::getBiome, center.x(), center.z(), region.getMinY(), region.getMaxY()));
            current.biomeCache = cache;
        }
        var biome = cache.biomes().get(pos.getX(), pos.getY(), pos.getZ());
        if (VERIFY && biome != level.getBiome(pos)) BIOME_MISMATCHES.increment();
        return biome;
    }

    public static Map<String, Object> status() {
        var result = new LinkedHashMap<String, Object>();
        result.put("enabled", ENABLED);
        result.put("oreProbes", PROBES.sum()); result.put("oreProbesSkipped", PROBES_SKIPPED.sum());
        result.put("airFast", AIR_FAST.sum()); result.put("airExact", AIR_EXACT.sum());
        if (VERIFY) { result.put("probeMismatches", PROBE_MISMATCHES.sum()); result.put("airMismatches", AIR_MISMATCHES.sum()); result.put("biomeMismatches", BIOME_MISMATCHES.sum()); }
        return result;
    }
}
