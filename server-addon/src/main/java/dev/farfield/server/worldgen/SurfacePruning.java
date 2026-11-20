package dev.farfield.server.worldgen;

import dev.farfield.server.mixin.BiomeManagerAccess;
import dev.farfield.server.mixin.MaterialRuleContextAccess;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.Function;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeManager;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.levelgen.densityfunction.DensityFunction;
import net.minecraft.world.level.levelgen.densityfunction.DensityFunctions;
import net.minecraft.world.level.levelgen.densityfunction.DensitySamplerSet;
import net.minecraft.world.level.levelgen.densityfunction.op.RangeChoiceFunction;
import net.minecraft.world.level.levelgen.material.MaterialRuleContext;
import net.minecraft.world.level.levelgen.material.condition.*;
import net.minecraft.world.level.levelgen.material.rule.*;

/**
 * Exact surface-rule evaluation with dead rules skipped (farfield.server.fastSurface, default on). Vanilla runs the whole
 * rule tree for every stone block: in the overworld the bedrock floor, two ore veins and the near-surface rules are
 * tried and fail at almost every depth, which made rule evaluation 15% of world generation. Each sequence entry gets a
 * conservative guard (see YGuard) derived from its own conditions; outside it the entry provably returns null and is not
 * called. Sequences and conditions are compiled as vanilla compiles them; every other rule type compiles itself. Biome
 * lookups for the rules go through ZoomedBiomes. farfield.server.verifySurface runs vanilla alongside and counts any
 * difference.
 */
public final class SurfacePruning {
    public static final boolean ENABLED = dev.farfield.server.FastDefaults.enabled("farfield.server.fastSurface");
    public static final boolean VERIFY = Boolean.getBoolean("farfield.server.verifySurface");
    /** farfield.server.surfaceTiming: report the surface pass's mean thread CPU time per chunk, pruned or not. */
    private static final boolean TIMING = Boolean.getBoolean("farfield.server.surfaceTiming");
    private static final java.lang.management.ThreadMXBean THREADS = java.lang.management.ManagementFactory.getThreadMXBean();
    private static final LongAdder CHUNKS = new LongAdder(), CHECKED = new LongAdder(), MISMATCHES = new LongAdder(),
            BIOME_FAST = new LongAdder(), BIOME_SLOW = new LongAdder(), BIOME_MISMATCHES = new LongAdder(), CPU_NANOS = new LongAdder(), TIMED = new LongAdder();
    private static final class PassHolder { volatile Pass pass; }
    private static final Set<PassHolder> PASS_HOLDERS = ConcurrentHashMap.newKeySet();
    private static final ThreadLocal<PassHolder> PASS = ThreadLocal.withInitial(() -> {
        var holder = new PassHolder();
        PASS_HOLDERS.add(holder);
        return holder;
    });
    /** Ore-vein guards depend only on y (see veinGuard), so they are shared by every chunk of the same height range. */
    private static final Map<VeinKey, YGuard> VEINS = new ConcurrentHashMap<>();
    private record VeinKey(DensityFunction density, int minY, int maxY) {}

    private SurfacePruning() {}

    public static void clearAll() {
        VEINS.clear();
        for (var holder : PASS_HOLDERS) holder.pass = null;
    }

    private static final class Pass {
        final BiomeManager biomes; final ChunkAccess chunk; final int minY, maxY;
        final long cpuStart = TIMING ? THREADS.getCurrentThreadCpuTime() : 0;
        ZoomedBiomes<Holder<Biome>> zoomed;
        Pass(BiomeManager biomes, ChunkAccess chunk) {
            this.biomes = biomes; this.chunk = chunk;
            var height = chunk.getHeightAccessorForGeneration(); minY = height.getMinY(); maxY = height.getMaxY();
        }
    }

    /** MaterialSystem.buildSurface start; the pass ends at {@link #end()}. */
    public static void begin(BiomeManager biomes, ChunkAccess chunk) {
        if (ENABLED || TIMING) { PASS.get().pass = new Pass(biomes, chunk); CHUNKS.increment(); }
    }

    public static void end() {
        var holder = PASS.get();
        var pass = holder.pass;
        if (pass == null) return;
        holder.pass = null;
        if (TIMING) { CPU_NANOS.add(THREADS.getCurrentThreadCpuTime() - pass.cpuStart); TIMED.increment(); }
        if (pass.zoomed != null) { BIOME_FAST.add(pass.zoomed.fast); BIOME_SLOW.add(pass.zoomed.slow); }
    }

    /** The biome getter the rule context uses. */
    public static Function<BlockPos, Holder<Biome>> biomes(Function<BlockPos, Holder<Biome>> original) {
        var pass = PASS.get().pass;
        if (pass == null || !ENABLED) return original;
        var manager = pass.biomes; var source = ((BiomeManagerAccess) (Object) manager).farfield$noiseBiomeSource(); var pos = pass.chunk.getPos();
        var zoomed = new ZoomedBiomes<Holder<Biome>>(source::getNoiseBiome, manager::getBiome, pos.x(), pos.z(), pass.minY, pass.maxY);
        pass.zoomed = zoomed;
        if (!VERIFY) return block -> zoomed.get(block.getX(), block.getY(), block.getZ());
        return block -> {
            var expected = original.apply(block);
            if (zoomed.get(block.getX(), block.getY(), block.getZ()) != expected) BIOME_MISMATCHES.increment();
            return expected;
        };
    }

    /** Replaces the root rule's compile in MaterialSystem.buildSurface. */
    public static RuleEvaluator compile(MaterialRule rule, MaterialRuleContext context) {
        var pass = PASS.get().pass;
        if (pass == null || !ENABLED) return rule.compile(context);
        var compiler = new Compiler(context, pass);
        if (!VERIFY) return compiler.rule(rule);
        RuleEvaluator vanilla = rule.compile(context), pruned = compiler.rule(rule);
        return (x, y, z) -> {
            BlockState expected = vanilla.tryApply(x, y, z);
            CHECKED.increment();
            if (pruned.tryApply(x, y, z) != expected) MISMATCHES.increment();
            return expected;
        };
    }

    public static Map<String, Object> status() {
        var result = new LinkedHashMap<String, Object>();
        result.put("enabled", ENABLED); result.put("chunks", CHUNKS.sum());
        result.put("biomeFast", BIOME_FAST.sum()); result.put("biomeExact", BIOME_SLOW.sum());
        if (TIMING) result.put("cpuMicrosPerChunk", TIMED.sum() == 0 ? 0 : CPU_NANOS.sum() / TIMED.sum() / 1000);
        if (VERIFY) { result.put("checked", CHECKED.sum()); result.put("mismatches", MISMATCHES.sum()); result.put("biomeMismatches", BIOME_MISMATCHES.sum()); }
        return result;
    }

    private static final class Compiler {
        private final MaterialRuleContext context; private final Pass pass;
        private final IdentityHashMap<Object, YGuard> guards = new IdentityHashMap<>();
        Compiler(MaterialRuleContext context, Pass pass) { this.context = context; this.pass = pass; }

        RuleEvaluator rule(MaterialRule rule) {
            if (rule instanceof MaterialRule.HolderHolder(Holder<MaterialRule> holder)) return rule(holder.value());
            if (rule instanceof SequenceRule(List<MaterialRule> sequence)) {
                if (sequence.size() == 1) return rule(sequence.getFirst());
                var rules = new ArrayList<RuleEvaluator>(); var kept = new ArrayList<YGuard>();
                for (var child : sequence) {
                    var guard = guard(child);
                    // A child that can never apply is not compiled: compiling only binds samplers and caches.
                    if (guard.empty()) continue;
                    rules.add(rule(child)); kept.add(guard);
                }
                return new PrunedSequence(rules.toArray(RuleEvaluator[]::new), kept.toArray(YGuard[]::new), context);
            }
            if (rule instanceof ConditionRule(MaterialCondition ifTrue, MaterialRule thenRun)) {
                ConditionEvaluator condition = ifTrue.compile(context); RuleEvaluator then = rule(thenRun);
                return (x, y, z) -> !condition.test() ? null : then.tryApply(x, y, z);
            }
            return rule.compile(context);
        }

        YGuard guard(MaterialRule rule) {
            var known = guards.get(rule);
            if (known != null) return known;
            YGuard result = switch (rule) {
                case MaterialRule.HolderHolder(Holder<MaterialRule> holder) -> guard(holder.value());
                case SequenceRule(List<MaterialRule> sequence) -> {
                    YGuard union = YGuard.NEVER;
                    for (var child : sequence) union = union.or(guard(child));
                    yield union;
                }
                case ConditionRule(MaterialCondition ifTrue, MaterialRule thenRun) -> condition(ifTrue).and(guard(thenRun));
                case OreVeinRule vein -> VEINS.computeIfAbsent(new VeinKey(vein.density(), pass.minY, pass.maxY), key -> veinGuard(key.density()));
                default -> YGuard.ANY;
            };
            guards.put(rule, result);
            return result;
        }

        /** Where the condition may be true. */
        private YGuard condition(MaterialCondition condition) {
            return switch (condition) {
                case MaterialCondition.HolderHolder(Holder<MaterialCondition> holder) -> condition(holder.value());
                // True at and below trueAtAndBelow, false at and above falseAtAndAbove, random in between.
                case VerticalGradientCondition gradient -> YGuard.atMost(Math.max(context.resolveAnchorY(gradient.trueAtAndBelow()),
                        context.resolveAnchorY(gradient.falseAtAndAbove()) - 1));
                case AbovePreliminarySurfaceCondition ignored -> YGuard.surface();
                // Vanilla folds a biome test against the chunk's possible biomes to a constant (BiomeCondition.compile),
                // yet still compiles the rules it guards; a never-true test lets the whole branch go uncompiled.
                case BiomeCondition biome when neverMatches(biome) -> YGuard.NEVER;
                case YCondition above when above.surfaceDepthMultiplier() == 0 && !above.addStoneDepth() -> YGuard.atLeast(context.resolveAnchorY(above.anchor()));
                case NotCondition(MaterialCondition target) -> switch (unwrap(target)) {
                    case BiomeCondition biome when alwaysMatches(biome) -> YGuard.NEVER;
                    case YCondition above when above.surfaceDepthMultiplier() == 0 && !above.addStoneDepth() -> YGuard.atMost(context.resolveAnchorY(above.anchor()) - 1);
                    case VerticalGradientCondition gradient -> YGuard.atLeast(context.resolveAnchorY(gradient.trueAtAndBelow()) + 1);
                    default -> YGuard.ANY;
                };
                default -> YGuard.ANY;
            };
        }
        private boolean neverMatches(BiomeCondition condition) {
            var possible = context.possibleBiomes();
            if (possible == null) return false;
            for (Holder<Biome> biome : condition.biomes()) if (possible.contains(biome)) return false;
            return true;
        }
        private boolean alwaysMatches(BiomeCondition condition) {
            var possible = context.possibleBiomes();
            if (possible == null) return false;
            for (Holder<Biome> biome : possible) if (!condition.biomes().contains(biome)) return false;
            return true;
        }
        private static MaterialCondition unwrap(MaterialCondition condition) {
            while (condition instanceof MaterialCondition.HolderHolder(Holder<MaterialCondition> holder)) condition = holder.value();
            return condition;
        }

        /** An ore vein places a block only where its density is above zero (OreVeinRule.compile). */
        private YGuard veinGuard(DensityFunction density) {
            var samplers = ((MaterialRuleContextAccess) (Object) context).farfield$densitySamplers();
            int x = pass.chunk.getPos().getMinBlockX(), z = pass.chunk.getPos().getMinBlockZ();
            int low = Integer.MAX_VALUE, high = Integer.MIN_VALUE;
            for (int y = pass.minY; y <= pass.maxY; y++) if (mayBePositive(density, samplers, x, y, z)) { low = Math.min(low, y); high = Math.max(high, y); }
            return low > high ? YGuard.NEVER : YGuard.between(low, high);
        }

        /**
         * False only when the function cannot exceed zero at this y anywhere: its whole range is at most zero, or it is a
         * range choice on a y-only input whose chosen branch cannot. Inputs near a range boundary keep both branches, so
         * a rounding difference between point and volume sampling cannot exclude a positive value.
         */
        private static boolean mayBePositive(DensityFunction function, DensitySamplerSet samplers, int x, int y, int z) {
            while (function instanceof DensityFunctions.HolderHolder(Holder<DensityFunction> holder)) function = holder.value();
            var range = function.range();
            if (!range.isNaI() && range.max() <= 0.0F) return false;
            if (function instanceof RangeChoiceFunction choice && (choice.input().domainAxes() & ~DensityFunction.AXIS_Y) == 0) {
                float input = samplers.sampleValue(choice.input(), x, y, z);
                if (Float.isNaN(input)) return true;
                float min = choice.minInclusive(), max = choice.maxExclusive();
                boolean nearEdge = Math.abs(input - min) < 1.0E-3F || Math.abs(input - max) < 1.0E-3F;
                boolean inside = input >= min && input < max;
                if (nearEdge) return mayBePositive(choice.whenInRange(), samplers, x, y, z) || mayBePositive(choice.whenOutOfRange(), samplers, x, y, z);
                return mayBePositive(inside ? choice.whenInRange() : choice.whenOutOfRange(), samplers, x, y, z);
            }
            return true;
        }
    }

    /** A vanilla sequence with entries skipped where their guard proves they return null. */
    private record PrunedSequence(RuleEvaluator[] rules, int[] min, int[] max, boolean[] aboveSurface, MaterialRuleContext context) implements RuleEvaluator {
        PrunedSequence(RuleEvaluator[] rules, YGuard[] guards, MaterialRuleContext context) {
            this(rules, Arrays.stream(guards).mapToInt(YGuard::min).toArray(), Arrays.stream(guards).mapToInt(YGuard::max).toArray(), aboveSurface(guards), context);
        }
        private static boolean[] aboveSurface(YGuard[] guards) {
            var result = new boolean[guards.length];
            for (int i = 0; i < guards.length; i++) result[i] = guards[i].aboveSurface();
            return result;
        }
        @Override public BlockState tryApply(int x, int y, int z) {
            for (int i = 0; i < rules.length; i++) {
                if (y < min[i] || y > max[i] || aboveSurface[i] && y < context.getMinSurfaceLevel()) continue;
                BlockState state = rules[i].tryApply(x, y, z);
                if (state != null) return state;
            }
            return null;
        }
    }
}
