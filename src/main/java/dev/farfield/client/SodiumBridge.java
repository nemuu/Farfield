package dev.farfield.client;

import dev.farfield.FarField;
import net.caffeinemc.mods.sodium.client.SodiumClientMod;
import net.caffeinemc.mods.sodium.client.render.SodiumWorldRenderer;
import net.caffeinemc.mods.sodium.client.render.chunk.RenderSectionManager;
import net.caffeinemc.mods.sodium.client.render.viewport.CameraTransform;
import net.caffeinemc.mods.sodium.client.util.FogStorage;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.util.Mth;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import java.util.concurrent.atomic.AtomicLong;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;
import java.util.function.BiPredicate;

/** Integration with the pinned Sodium 0.9.2 renderer, independent of its GPU backend. */
public final class SodiumBridge {
    private static boolean versionLogged;
    private static boolean unavailableLogged;
    private static final AtomicLong READINESS_REVISION = new AtomicLong();
    private static final int MAX_CHANGED_COLUMNS=8192;
    private static final Object CHANGED_LOCK = new Object();
    private static final LongOpenHashSet CHANGED_COLUMNS = new LongOpenHashSet(256);
    private static boolean CHANGED_OVERFLOW;
    private static final long[] EMPTY_COLUMNS = new long[0];

    private SodiumBridge() {}

    private static final AtomicLong SECTION_EVENTS=new AtomicLong(),READINESS_EVENTS=new AtomicLong();
    /** Sodium section state calls seen, and those forwarded as readiness changes (diagnostic). */
    public static long sectionEvents(){return SECTION_EVENTS.get();}
    public static long readinessEvents(){return READINESS_EVENTS.get();}

    /**
     * Called when Sodium installs or removes a built section. farfield.readinessTransitionsOnly (default on, read per
     * call): only a change of its built state is forwarded; re-meshing a built section while flying otherwise
     * invalidated its whole column and re-queried Sodium for every tile above it, frame after frame.
     */
    public static void sectionReadinessChanged(int chunkX,int sectionY,int chunkZ,boolean builtChanged,boolean built) {
        SECTION_EVENTS.incrementAndGet();
        boolean effectiveChange = builtChanged;
        if (builtChanged) {
            setBuilt(chunkX, sectionY, chunkZ, built);
        } else if (built && ensureBuiltIfMissing(chunkX, sectionY, chunkZ)) {
            effectiveChange = true;
        }
        if(!effectiveChange&&!"false".equalsIgnoreCase(System.getProperty("farfield.readinessTransitionsOnly")))return;
        READINESS_EVENTS.incrementAndGet();
        READINESS_REVISION.incrementAndGet();
        long packedCol=((long)chunkX<<32)|Integer.toUnsignedLong(chunkZ);
        synchronized (CHANGED_LOCK) {
            if (CHANGED_OVERFLOW || CHANGED_COLUMNS.contains(packedCol)) return;
            if (CHANGED_COLUMNS.size() >= MAX_CHANGED_COLUMNS) {
                CHANGED_OVERFLOW = true;
                CHANGED_COLUMNS.clear();
                return;
            }
            CHANGED_COLUMNS.add(packedCol);
        }
    }

    /**
     * Built sections per chunk column, section Y -128..127 as four longs. Sodium's isSectionReady is exactly "the
     * section exists and isBuilt()", and every change of that state passes setRenderState/clearRenderState (delete()
     * clears through clearRenderState), so this mirror answers readiness without Sodium's per-section map lookups.
     */
    private static final Long2ObjectOpenHashMap<long[]> BUILT=new Long2ObjectOpenHashMap<>(4096);
    private static RenderSectionManager trackedManager;
    private static boolean resyncRequired;
    private static final int[] EMPTY_RAW_MASKS = new int[4];
    private static final AtomicLong VERIFY_MISMATCHES=new AtomicLong(),VERIFY_READS=new AtomicLong();
    public static long readinessVerifyMismatches(){return VERIFY_MISMATCHES.get();}
    public static long readinessVerifyReads(){return VERIFY_READS.get();}

    private static void markAllReadinessChanged() {
        READINESS_REVISION.incrementAndGet();
        synchronized (CHANGED_LOCK) {
            CHANGED_OVERFLOW = true;
            CHANGED_COLUMNS.clear();
        }
    }

    /** Clears cached Sodium built-section bits and tracked manager state when Sodium tears down its renderer. */
    public static void onSodiumRendererCleared() {
        synchronized (BUILT) {
            BUILT.clear();
            trackedManager = null;
            resyncRequired = false;
        }
        markAllReadinessChanged();
    }

    /** Clears all cached Sodium built-section bits and flags a resync if Sodium still owns built sections. */
    public static void clearBuilt() {
        synchronized (BUILT) {
            BUILT.clear();
            resyncRequired = true;
        }
    }

    public static void extractBuiltMasks(long[] words, int worldMinY, int worldMaxY, int minSectionY, int[] dst) {
        int first = Math.max(Math.max(minSectionY, worldMinY), -128);
        int last = Math.min(Math.min(minSectionY + 127, worldMaxY), 127);
        if (first > last) {
            dst[0] = 0; dst[1] = 0; dst[2] = 0; dst[3] = 0;
            return;
        }
        for (int i = 0; i < 4; i++) {
            int outStart = minSectionY + i * 32;
            int outEnd = outStart + 31;
            int lo = Math.max(first, outStart);
            int hi = Math.min(last, outEnd);
            if (lo > hi) {
                dst[i] = 0;
                continue;
            }
            int startBit = lo + 128;
            int endBit = hi + 128;
            int w0 = startBit >>> 6;
            int w1 = endBit >>> 6;
            int shift = startBit & 63;
            long raw = words[w0] >>> shift;
            if (w1 != w0 && shift != 0) raw |= words[w1] << (64 - shift);
            int count = hi - lo + 1;
            int validMask = count == 32 ? -1 : (1 << count) - 1;
            dst[i] = (((int) raw) & validMask) << (lo - outStart);
        }
    }

    private static long column(int chunkX,int chunkZ){return ((long)chunkX<<32)|Integer.toUnsignedLong(chunkZ);}
    private static void setBuilt(int chunkX,int sectionY,int chunkZ,boolean built){
        int bit=sectionY+128;if(bit<0||bit>=256)return;
        synchronized(BUILT){
            long key=column(chunkX,chunkZ);long[] words=BUILT.get(key);
            if(words==null){if(!built)return;words=new long[4];BUILT.put(key,words);}
            if(built)words[bit>>>6]|=1L<<(bit&63);
            else{words[bit>>>6]&=~(1L<<(bit&63));if((words[0]|words[1]|words[2]|words[3])==0)BUILT.remove(key);}
        }
    }

    private static boolean ensureBuiltIfMissing(int chunkX, int sectionY, int chunkZ) {
        int bit = sectionY + 128;
        if (bit < 0 || bit >= 256) return false;
        int w = bit >>> 6;
        long mask = 1L << (bit & 63);
        synchronized (BUILT) {
            long key = column(chunkX, chunkZ);
            long[] words = BUILT.get(key);
            if (words == null) {
                words = new long[4];
                words[w] = mask;
                BUILT.put(key, words);
                return true;
            }
            if ((words[w] & mask) != 0L) return false;
            words[w] |= mask;
            return true;
        }
    }

    @FunctionalInterface
    interface SectionReadyQuery {
        boolean isReady(int chunkX, int sectionY, int chunkZ);
    }

    /** Seeds missing built bits from a Sodium-like section readiness source without holding BUILT across callbacks. */
    static int reconcileColumns(int centerChunkX, int centerChunkZ, int radiusChunks, int minSectionY, int maxSectionY,
            BiPredicate<Integer, Integer> columnLoaded, SectionReadyQuery readyQuery) {
        if (radiusChunks < 0) return 0;
        int first = Math.max(minSectionY, -128);
        int last = Math.min(maxSectionY, 127);
        if (first > last) return 0;
        int added = 0;
        for (int cz = centerChunkZ - radiusChunks; cz <= centerChunkZ + radiusChunks; cz++) {
            for (int cx = centerChunkX - radiusChunks; cx <= centerChunkX + radiusChunks; cx++) {
                if (!columnLoaded.test(cx, cz)) continue;
                long w0 = 0L, w1 = 0L, w2 = 0L, w3 = 0L;
                for (int sy = first; sy <= last; sy++) {
                    if (!readyQuery.isReady(cx, sy, cz)) continue;
                    int bit = sy + 128;
                    long m = 1L << (bit & 63);
                    switch (bit >>> 6) {
                        case 0 -> w0 |= m;
                        case 1 -> w1 |= m;
                        case 2 -> w2 |= m;
                        default -> w3 |= m;
                    }
                }
                if ((w0 | w1 | w2 | w3) == 0L) continue;
                synchronized (BUILT) {
                    long key = column(cx, cz);
                    long[] words = BUILT.get(key);
                    if (words == null) {
                        BUILT.put(key, new long[]{w0, w1, w2, w3});
                        added += Long.bitCount(w0) + Long.bitCount(w1) + Long.bitCount(w2) + Long.bitCount(w3);
                    } else {
                        long d0 = w0 & ~words[0];
                        long d1 = w1 & ~words[1];
                        long d2 = w2 & ~words[2];
                        long d3 = w3 & ~words[3];
                        if ((d0 | d1 | d2 | d3) != 0L) {
                            words[0] |= d0;
                            words[1] |= d1;
                            words[2] |= d2;
                            words[3] |= d3;
                            added += Long.bitCount(d0) + Long.bitCount(d1) + Long.bitCount(d2) + Long.bitCount(d3);
                        }
                    }
                }
            }
        }
        if (added > 0) {
            markAllReadinessChanged();
        }
        return added;
    }

    /** Reconciles any sections Sodium already built around the player/camera before FarField began tracking. */
    public static int reconcileBuiltFromSodium(ClientLevel level, int centerChunkX, int centerChunkZ, int radiusChunks) {
        if (level == null || !bitmapReadiness()) return 0;
        var renderer = SodiumWorldRenderer.instanceNullable();
        if (renderer == null) return 0;
        RenderSectionManager manager = (renderer instanceof dev.farfield.mixin.SodiumWorldRendererAccessor accessor)
                ? accessor.farfield$renderSectionManager() : null;
        if (manager == null) return 0;
        try {
            int added = reconcileColumns(centerChunkX, centerChunkZ, radiusChunks,
                    level.getMinSectionY(), level.getMaxSectionY(),
                    (cx, cz) -> level.getChunkSource().getChunk(cx, cz, ChunkStatus.FULL, false) != null,
                    renderer::isSectionReady);
            synchronized (BUILT) {
                trackedManager = manager;
                resyncRequired = false;
            }
            if (added > 0) {
                FarField.LOGGER.debug("Reconciled {} already-built Sodium sections around chunk ({}, {})",
                        added, centerChunkX, centerChunkZ);
            }
            return added;
        } catch (IllegalStateException | NullPointerException exception) {
            if (!unavailableLogged) {
                unavailableLogged = true;
                FarField.LOGGER.debug("Sodium readiness temporarily unavailable during reconcile", exception);
            }
            return 0;
        }
    }

    static boolean isBuiltForTest(int chunkX, int sectionY, int chunkZ) {
        int bit = sectionY + 128;
        if (bit < 0 || bit >= 256) return false;
        synchronized (BUILT) {
            long[] words = BUILT.get(column(chunkX, chunkZ));
            return words != null && (words[bit >>> 6] & (1L << (bit & 63))) != 0L;
        }
    }

    static int builtColumnCountForTest() {
        synchronized (BUILT) {
            return BUILT.size();
        }
    }

    public static int builtColumnCount() {
        synchronized (BUILT) {
            return BUILT.size();
        }
    }
    /** farfield.readinessBitmap (default on, read per call); false queries Sodium per section as before. */
    static boolean bitmapReadiness(){return !"false".equalsIgnoreCase(System.getProperty("farfield.readinessBitmap"));}

    public record ReadinessChanges(boolean all, long[] packedColumns) {
        public ReadinessChanges(boolean all, Set<Long> columns) {
            this(all, toArray(columns));
        }

        private static long[] toArray(Set<Long> columns) {
            if (columns == null || columns.isEmpty()) return EMPTY_COLUMNS;
            long[] arr = new long[columns.size()];
            int i = 0;
            for (long c : columns) arr[i++] = c;
            return arr;
        }

        public boolean isEmpty() {
            return packedColumns.length == 0;
        }

        public Set<Long> columns() {
            if (packedColumns.length == 0) return Set.of();
            var set = new HashSet<Long>(packedColumns.length * 2);
            for (long c : packedColumns) set.add(c);
            return Collections.unmodifiableSet(set);
        }
    }

    /** One render owner consumes changed columns; a missed/overflowed event requests a full refresh. */
    public static ReadinessChanges drainReadinessChanges() {
        boolean all;
        long[] columns;
        synchronized (CHANGED_LOCK) {
            all = CHANGED_OVERFLOW;
            CHANGED_OVERFLOW = false;
            if (CHANGED_COLUMNS.isEmpty()) {
                columns = EMPTY_COLUMNS;
            } else {
                columns = CHANGED_COLUMNS.toLongArray();
                int prev = CHANGED_COLUMNS.size();
                CHANGED_COLUMNS.clear();
                if (prev > 4096) CHANGED_COLUMNS.trim(256);
            }
        }
        return new ReadinessChanges(all, columns);
    }

    public static void logVersion() {
        if (!versionLogged) {
            versionLogged = true;
            FarField.LOGGER.info("FarField Sodium bridge active: Sodium {}, Minecraft 26.3; section readiness checks enabled",
                    SodiumClientMod.getVersion());
        }
    }

    /**
     * Call during render preparation, after Sodium has processed its build/upload results.
     * Bit i permits hiding LOD fragments in section minSectionY+i; four ints cover 128 sections.
     * No mutable client chunk data is read: empty sections are also marked built by Sodium.
     * Readiness means a mesh has been built, not that it is visible through occlusion or in the camera frustum.
     */
    public static int[] readySectionMasks(ClientLevel level, int chunkX, int chunkZ, int minSectionY) {
        return readinessSnapshot(level).readySectionMasks(chunkX, chunkZ, minSectionY);
    }

    private static final boolean SODIUM_YIELD = !"false".equalsIgnoreCase(System.getProperty("farfield.sodiumYield", "true"));

    /** Best-effort count of Sodium chunk builder threads currently active or needed for queued jobs. */
    public static int busyBuilderThreads() {
        if (!SODIUM_YIELD) return 0;
        try {
            var renderer = SodiumWorldRenderer.instanceNullable();
            if (!(renderer instanceof dev.farfield.mixin.SodiumWorldRendererAccessor accessor)) return 0;
            var manager = accessor.farfield$renderSectionManager();
            if (manager == null) return 0;
            var builder = manager.getBuilder();
            if (builder == null) return 0;
            int busy = builder.getBusyThreadCount();
            if (busy == 0 && !builder.isBuildQueueEmpty()) {
                return Math.max(0, Math.min(builder.getTotalThreadCount(), Math.max(1, builder.getScheduledJobCount())));
            }
            return Math.max(0, busy);
        } catch (RuntimeException | LinkageError ignored) {
            return 0;
        }
    }

    /** Capture camera, fog and Sodium state once per render preparation. */
    public static ReadinessSnapshot readinessSnapshot(ClientLevel level) {
        var client = Minecraft.getInstance();
        if (level == null || client.level != level) {
            return ReadinessSnapshot.UNAVAILABLE;
        }
        var frame = client.gameRenderer.gameRenderState();
        var camera = frame.levelRenderState.cameraRenderState;
        if (!frame.shouldRenderLevel || !camera.initialized) {
            return ReadinessSnapshot.UNAVAILABLE;
        }
        logVersion();

        // Match Sodium's draw-distance cylinder and optional opaque-fog culling.
        // Historical meshes outside this range must not erase the distant fallback.
        float radius = Math.max(0, frame.optionsRenderState.renderDistance) * 16.0f;
        if (SodiumClientMod.options().performance.useFogOcclusion && client.gameRenderer instanceof FogStorage storage) {
            var fog = storage.sodium$getFogParameters();
            if (fog != null && Mth.equal(fog.alpha(), 1.0f)) {
                radius = Math.min(radius, fog.cullDistance() + 0.5f);
            }
        }
        var transform = new CameraTransform(camera.pos.x, camera.pos.y, camera.pos.z);
        var renderer = SodiumWorldRenderer.instanceNullable();
        if (renderer == null) {
            return ReadinessSnapshot.UNAVAILABLE;
        }
        RenderSectionManager manager = (renderer instanceof dev.farfield.mixin.SodiumWorldRendererAccessor accessor)
                ? accessor.farfield$renderSectionManager() : null;
        boolean managerSwapped = false;
        boolean needsSync = false;
        synchronized (BUILT) {
            if (trackedManager != null && manager != trackedManager) {
                BUILT.clear();
                trackedManager = manager;
                resyncRequired = (manager != null);
                managerSwapped = true;
            } else if (trackedManager == null && manager != null) {
                trackedManager = manager;
            }
            needsSync = resyncRequired && manager != null;
        }
        if (managerSwapped) {
            markAllReadinessChanged();
        }
        if (needsSync) {
            int syncRadius = Math.max(frame.optionsRenderState.renderDistance,
                    client.options.getEffectiveRenderDistance()) + 4;
            reconcileBuiltFromSodium(level,
                    Math.floorDiv(transform.intX, 16), Math.floorDiv(transform.intZ, 16), syncRadius);
        }
        return new ReadinessSnapshot(level, renderer, manager, transform, radius,
                level.getMinSectionY(), level.getMaxSectionY(), READINESS_REVISION.get());
    }

    public static final class ReadinessSnapshot {
        private static final ReadinessSnapshot UNAVAILABLE = new ReadinessSnapshot(null, null, null, null, 0, 0, 0, -1);
        private final ClientLevel level;
        private final SodiumWorldRenderer renderer;
        private final RenderSectionManager manager;
        private final CameraTransform transform;
        private final float radius;
        private final int worldMinY, worldMaxY;
        private final long revision;

        private ReadinessSnapshot(ClientLevel level, SodiumWorldRenderer renderer, RenderSectionManager manager,
                CameraTransform transform, float radius, int worldMinY, int worldMaxY, long revision) {
            this.level = level;
            this.renderer = renderer;
            this.manager = manager;
            this.transform = transform;
            this.radius = radius;
            this.worldMinY = worldMinY;
            this.worldMaxY = worldMaxY;
            this.revision = revision;
        }

        public boolean sameReadinessAs(ReadinessSnapshot other) {
            if (!sameSourceAs(other) || revision!=other.revision
                    || Float.floatToRawIntBits(radius) != Float.floatToRawIntBits(other.radius)) return false;
            if (transform == null || other.transform == null) return transform == other.transform;
            return transform.intX == other.transform.intX && transform.intY == other.transform.intY
                    && transform.intZ == other.transform.intZ
                    && Float.floatToRawIntBits(transform.fracX) == Float.floatToRawIntBits(other.transform.fracX)
                    && Float.floatToRawIntBits(transform.fracY) == Float.floatToRawIntBits(other.transform.fracY)
                    && Float.floatToRawIntBits(transform.fracZ) == Float.floatToRawIntBits(other.transform.fracZ);
        }

        /** Mesh readiness only changes when Sodium installs/removes a section, not when the camera moves. */
        public boolean sameSourceAs(ReadinessSnapshot other) {
            return other != null && level == other.level && renderer == other.renderer
                    && manager == other.manager
                    && worldMinY == other.worldMinY && worldMaxY == other.worldMaxY;
        }

        public long revision() {return revision;}
        public float radius() {return radius;}

        public int[] readySectionMasks(int chunkX, int chunkZ, int minSectionY) {
            int[] masks=rawSectionMasks(chunkX,chunkZ,minSectionY);
            clipToCamera(chunkX,chunkZ,minSectionY,masks,0);
            return masks;
        }

        /** Unclipped read-only section bits shared across camera frames; never mutated by callers. */
        public int[] rawSectionMasksReadOnly(int chunkX, int chunkZ, int minSectionY) {
            if (renderer == null) return EMPTY_RAW_MASKS;
            if (bitmapReadiness() && !Boolean.getBoolean("farfield.readinessVerify")) {
                int[] masks;
                synchronized (BUILT) {
                    long[] words = BUILT.get(column(chunkX, chunkZ));
                    if (words == null) return EMPTY_RAW_MASKS;
                    masks = new int[4];
                    extractBuiltMasks(words, worldMinY, worldMaxY, minSectionY, masks);
                }
                return (masks[0] | masks[1] | masks[2] | masks[3]) == 0 ? EMPTY_RAW_MASKS : masks;
            }
            return rawSectionMasks(chunkX, chunkZ, minSectionY);
        }

        /** Unclipped section bits are shared across camera frames until the readiness revision changes. */
        public int[] rawSectionMasks(int chunkX, int chunkZ, int minSectionY) {
            int[] masks = new int[4];
            if (renderer == null) return masks;
            int first = Math.max(minSectionY, worldMinY);
            int last = Math.min(minSectionY + 127, worldMaxY);
            if (bitmapReadiness()) {
                synchronized (BUILT) {
                    long[] words = BUILT.get(column(chunkX, chunkZ));
                    if (words != null) extractBuiltMasks(words, worldMinY, worldMaxY, minSectionY, masks);
                }
                if (!Boolean.getBoolean("farfield.readinessVerify")) return masks;
                VERIFY_READS.incrementAndGet();
                if (!Arrays.equals(masks, queriedMasks(chunkX, chunkZ, minSectionY, first, last))) VERIFY_MISMATCHES.incrementAndGet();
                return masks;
            }
            return queriedMasks(chunkX, chunkZ, minSectionY, first, last);
        }

        private int[] queriedMasks(int chunkX, int chunkZ, int minSectionY, int first, int last) {
            int[] masks = new int[4];
            try {
                for (int sectionY = first; sectionY <= last; sectionY++) {
                    if (renderer.isSectionReady(chunkX, sectionY, chunkZ)) {
                        int bit = sectionY - minSectionY;
                        masks[bit >>> 5] |= 1 << (bit & 31);
                    }
                }
                return masks;
            } catch (IllegalStateException | NullPointerException exception) {
                // Sodium may have detached its private section manager during a world change
                // or renderer reload. Retain the LOD until the replacement is ready.
                if (!unavailableLogged) {
                    unavailableLogged = true;
                    FarField.LOGGER.debug("Sodium readiness temporarily unavailable; retaining distant terrain", exception);
                }
                return new int[4];
            }
        }

        /** Camera bounds are applied to cached raw bits so a distant Sodium mesh never erases LOD. */
        public void clipToCamera(int chunkX,int chunkZ,int minSectionY,int[] masks,int offset) {
            if(transform==null) {
                for(int word=0;word<4;word++)masks[offset+word]=0;
                return;
            }
            float dx=sectionDistance(chunkX,transform.intX,transform.fracX);
            float dz=sectionDistance(chunkZ,transform.intZ,transform.fracZ);
            if(dx*dx+dz*dz>=radius*radius) {
                for(int word=0;word<4;word++)masks[offset+word]=0;
                return;
            }
            for(int word=0;word<4;word++) {
                int bits=masks[offset+word];
                while(bits!=0) {
                    int bit=Integer.numberOfTrailingZeros(bits);
                    int sectionY=minSectionY+word*32+bit;
                    if(Math.abs(sectionDistance(sectionY,transform.intY,transform.fracY))>=radius)
                        masks[offset+word]&=~(1<<bit);
                    bits&=bits-1;
                }
            }
        }
    }

    private static float sectionDistance(int section, int cameraInteger, float cameraFraction) {
        int lower = (section << 4) - cameraInteger - 1;
        int upper = lower + 18;
        int nearest = lower > 0 ? lower : Math.min(upper, 0);
        return nearest - cameraFraction;
    }
}
