package dev.farfield.client.render;

import dev.farfield.lod.hierarchy.LodNodeKey;
import it.unimi.dsi.fastutil.ints.Int2IntOpenHashMap;
import it.unimi.dsi.fastutil.ints.IntArrayList;
import it.unimi.dsi.fastutil.longs.Long2IntLinkedOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import it.unimi.dsi.fastutil.longs.LongArrays;
import it.unimi.dsi.fastutil.longs.LongComparator;
import it.unimi.dsi.fastutil.longs.LongIterator;
import it.unimi.dsi.fastutil.longs.LongLinkedOpenHashSet;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import it.unimi.dsi.fastutil.objects.Object2IntOpenHashMap;
import it.unimi.dsi.fastutil.objects.Object2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.objects.ObjectOpenHashSet;
import java.util.*;

/** Camera-independent topology and stable-slot incremental node/part tables. */
final class GpuHierarchy {
    static final int ROOT_LEVEL = dev.farfield.lod.hierarchy.HierarchyStorage.DEFAULT_MAX_LEVEL;
    static final boolean OWNER_ONLY_L0 = Persistent.defaultOwnerOnlyL0();
    static final int READY = 1, ON_DISK = 2, HAS_READY_DESCENDANT = 4, TERMINAL_EMPTY = 8, UNDERLAY = 16;
    /** farfield.meshGroups: this leaf draws its whole 32³ group; traversal culls it with the doubled box. */
    static final int GROUP_OWNER = 32;
    static final int BOUNDS_VALID_BIT = 1 << 30;
    private static final List<Integer> LEAF_CHILDREN = List.of(-1, -1, -1, -1, -1, -1, -1, -1);

    /**
     * Quantizes local mesh bounds [min..max] relative to node origin into 31 bits:
     * bit 30 = valid, bits 0..14 = qMin(X,Y,Z) (5 bits each), bits 15..29 = qMax(X,Y,Z) (5 bits each).
     * Reconstructed box is [qMin * (span/32), (qMax + 1) * (span/32)], conservatively enclosing [min..max].
     * Returns 0 if bounds are non-finite, empty, or extend outside [0, span] (e.g. overhanging DETAIL models).
     */
    static int packTightBounds(LodNodeKey key, double minX, double minY, double minZ,
                               double maxX, double maxY, double maxZ) {
        return packTightBounds(key, dev.farfield.lod.MeshGroups.isOwner(key),
                minX, minY, minZ, maxX, maxY, maxZ);
    }

    static int packTightBounds(LodNodeKey key, boolean groupOwner, double minX, double minY, double minZ,
                               double maxX, double maxY, double maxZ) {
        if (!Double.isFinite(minX) || !Double.isFinite(minY) || !Double.isFinite(minZ)
                || !Double.isFinite(maxX) || !Double.isFinite(maxY) || !Double.isFinite(maxZ)) return 0;
        if (maxX < minX || maxY < minY || maxZ < minZ) return 0;
        int span = (16 << key.level()) * (groupOwner ? 2 : 1);
        if (minX < 0.0 || minY < 0.0 || minZ < 0.0 || maxX > span || maxY > span || maxZ > span) return 0;
        double invStep = 32.0 / span;
        int qMinX = Math.clamp((int) Math.floor(minX * invStep), 0, 31);
        int qMinY = Math.clamp((int) Math.floor(minY * invStep), 0, 31);
        int qMinZ = Math.clamp((int) Math.floor(minZ * invStep), 0, 31);
        int qMaxX = Math.clamp(Math.max(qMinX, (int) Math.ceil(maxX * invStep) - 1), 0, 31);
        int qMaxY = Math.clamp(Math.max(qMinY, (int) Math.ceil(maxY * invStep) - 1), 0, 31);
        int qMaxZ = Math.clamp(Math.max(qMinZ, (int) Math.ceil(maxZ * invStep) - 1), 0, 31);
        return BOUNDS_VALID_BIT | qMinX | (qMinY << 5) | (qMinZ << 10)
                | (qMaxX << 15) | (qMaxY << 20) | (qMaxZ << 25);
    }

    record Node(LodNodeKey key, List<Integer> children, int firstPart, int partCount,
                int flags, int childrenReady, long historyVersion) {
        Node(LodNodeKey key, List<Integer> children, int firstPart, int partCount, int flags, int childrenReady) {
            this(key, children, firstPart, partCount, flags, childrenReady, 1);
        }

        // GPU area selection no longer consumes reduction-loss metadata. Use
        // those bits and the unused coverage bits for a 48-bit lifetime token,
        // without increasing the 64-byte node or 48-byte history ABI.
        int gpuFlags() { return (flags & 255) | ((int) historyVersion << 8); }
        int gpuCoverage() { return childrenReady | ((int) (historyVersion >>> 24) << 8); }
    }

    record Topology(List<Node> nodes, Map<LodNodeKey, Integer> indices, List<Integer> roots,
                    List<Integer> partIndices, List<LodNodeKey> keys) {}

    record Changes(BitSet nodes, BitSet parts, BitSet roots, BitSet identityNodes) {
        Changes(BitSet nodes, BitSet parts, BitSet roots) {
            this(nodes, parts, roots, new BitSet());
        }

        boolean empty() { return nodes.isEmpty() && parts.isEmpty() && roots.isEmpty() && identityNodes.isEmpty(); }
    }

    /**
     * Primitive SoA GPU node/part hierarchy.
     * Consumers retain their own submitted ID-to-key view until their fence completes:
     * freed CPU slots may already name a different node meanwhile.
     */
    static final class Persistent {
        static final int NODE_ID_BITS = 21, MAX_NODES = 1 << NODE_ID_BITS, MAX_PARTS = 8_388_608;
        private static final int INITIAL_SLOTS = 4096;
        private static final int META_OCCUPIED = 1;
        private static final int META_READY = 1 << 1;
        private static final int META_ON_DISK = 1 << 2;
        private static final int META_TERMINAL_EMPTY = 1 << 3;
        private static final int META_UNDERLAY = 1 << 4;
        private static final int META_HAS_RECORD = 1 << 5;
        private static final int META_CHILDREN_DIRTY = 1 << 6;
        private static final int META_EMPTY_PRESENT = 1 << 7;
        private static final int META_EMPTY_UNDERLAY = 1 << 8;
        private static final int META_RESIDENT = 1 << 9;
        private static final int META_OCTANT_SHIFT = 10;
        private static final int META_LEVEL_ZERO = 1 << 13;
        private static final int META_COV_DIRECT = 1 << 14;
        private static final int META_REF_DELTA_QUEUED = 1 << 15;

        private static final int DELTA_READY_CHANGED = 1;
        private static final int DELTA_READY_VAL = 1 << 1;
        private static final int DELTA_DISK_CHANGED = 1 << 2;
        private static final int DELTA_DISK_VAL = 1 << 3;
        private static final int DELTA_EMPTY_CHANGED = 1 << 4;

        private static final Comparator<LodNodeKey> ORDER = Comparator.comparingInt(LodNodeKey::level).reversed()
                .thenComparingInt(LodNodeKey::x).thenComparingInt(LodNodeKey::y).thenComparingInt(LodNodeKey::z);
        private static final LongComparator PACKED_ORDER = (a, b) -> {
            int c = Integer.compare(LodNodeKey.unpackLevel(b), LodNodeKey.unpackLevel(a));
            if (c != 0) return c;
            c = Integer.compare(LodNodeKey.unpackX(a), LodNodeKey.unpackX(b));
            if (c != 0) return c;
            c = Integer.compare(LodNodeKey.unpackY(a), LodNodeKey.unpackY(b));
            if (c != 0) return c;
            return Integer.compare(LodNodeKey.unpackZ(a), LodNodeKey.unpackZ(b));
        };

        private final Long2IntOpenHashMap idByPacked;
        private Object2IntOpenHashMap<LodNodeKey> idByUnpacked;

        private short[] slotMeta;
        private long[] slotPacked;
        private LodNodeKey[] slotUnpacked;
        private int[] slotParent;
        private int[] slotRefs;
        private int[] slotRefDelta;
        private int[] slotCoverage;
        private byte[] slotCovMask;
        private int[] slotChildren;
        private int[] slotFirstPart;
        private int[] slotPartCount;
        private int[] slotPartCap;
        private int[] slotError;
        private int[] slotBounds;
        private int[] slotOutFlags;
        private byte[] slotOutMask;
        private int[] slotOutFirstPart;
        private int[] slotOutPartCount;
        private long[] slotOutHistory;
        private Node[] slotCachedNode;
        private int nodeSpan, nodeCount, nextFreeSearch;

        private final BitSet freeIdBits = new BitSet();
        private final IntArrayList roots = new IntArrayList();
        private final Int2IntOpenHashMap rootPositions = new Int2IntOpenHashMap();
        private final TreeMap<Integer, Integer> freeParts = new TreeMap<>();
        private final it.unimi.dsi.fastutil.ints.IntOpenHashSet[] freePartsByBucket = new it.unimi.dsi.fastutil.ints.IntOpenHashSet[24];
        private int freePartBucketMask;
        private int[] parts = new int[4096];
        private int partSpan;

        private Set<LodNodeKey> ready = SceneSet.empty();
        private final LongOpenHashSet readyPacked;
        private Set<LodNodeKey> readyOverflow;
        private PersistentEmptyMap emptyReady = PersistentEmptyMap.EMPTY;
        private PersistentKeySet known = PersistentKeySet.EMPTY;
        private final boolean ownerOnlyL0;
        private Set<LodNodeKey> partOwners = Set.of();
        private SceneMap<LodNodeKey, List<Integer>> sceneOwners = SceneMap.empty();
        private SceneSet<LodNodeKey> terminalEmpty = SceneSet.empty(), underlayKeys = SceneSet.empty();
        private final LongOpenHashSet terminalEmptyPacked = new LongOpenHashSet();
        private final LongOpenHashSet underlayPacked = new LongOpenHashSet();
        private Set<LodNodeKey> terminalEmptyOverflow, underlayOverflow;
        private long historySequence;

        // Single-owner linked scratch tables keep iterators O(size) and retain capacities across normal streaming bursts.
        private final Long2IntLinkedOpenHashMap scratchDeltaPacked = new Long2IntLinkedOpenHashMap(1024);
        private final Long2IntLinkedOpenHashMap scratchNewRefsPacked = new Long2IntLinkedOpenHashMap(1024);
        private final IntArrayList scratchRefDeltaIds = new IntArrayList(1024);
        private final BitSet scratchAffectedIds = new BitSet();
        private final IntArrayList scratchAffectedList = new IntArrayList(1024);
        private final LongLinkedOpenHashSet scratchFlagUpdatedPacked = new LongLinkedOpenHashSet(64);
        private final IntArrayList scratchCovAddedIds = new IntArrayList(1024);
        private final IntArrayList scratchCovRemovedIds = new IntArrayList(1024);
        @SuppressWarnings("unchecked")
        private final LongArrayList[] scratchCreateByLevel = new LongArrayList[ROOT_LEVEL + 1];
        private final IntArrayList[] scratchCreateRefsByLevel = new IntArrayList[ROOT_LEVEL + 1];
        private final Object2ObjectOpenHashMap<LodNodeKey, List<Integer>> scratchPartChanges = new Object2ObjectOpenHashMap<>(256);
        private Set<LodNodeKey> scratchChangedOverflow;
        private Set<LodNodeKey> scratchFlagUpdatedOverflow;
        private Object2IntOpenHashMap<LodNodeKey> scratchRefsOverflow;

        static boolean defaultOwnerOnlyL0() {
            return dev.farfield.lod.MeshGroups.ENABLED
                    && dev.farfield.lod.ids.IdSource.DIRECT_L0
                    && dev.farfield.client.ExecutionDefaults.GPU_DRIVEN;
        }

        static Persistent forLiveScene() {
            return new Persistent(defaultOwnerOnlyL0(), 32768, 262144, 32768);
        }

        Persistent() {
            this(defaultOwnerOnlyL0());
        }

        Persistent(boolean ownerOnlyL0) {
            this(ownerOnlyL0, INITIAL_SLOTS, 131072, 4096);
        }

        Persistent(boolean ownerOnlyL0, int initialSlots, int initialPackedMap, int initialReadyPacked) {
            this.ownerOnlyL0 = ownerOnlyL0;
            this.idByPacked = new Long2IntOpenHashMap(initialPackedMap);
            this.readyPacked = new LongOpenHashSet(initialReadyPacked);
            this.slotMeta = new short[initialSlots];
            this.slotPacked = new long[initialSlots];
            this.slotParent = new int[initialSlots];
            this.slotRefs = new int[initialSlots];
            this.slotRefDelta = new int[initialSlots];
            this.slotCoverage = new int[initialSlots];
            this.slotCovMask = new byte[initialSlots];
            this.slotChildren = new int[initialSlots * 8];
            this.slotFirstPart = new int[initialSlots];
            this.slotPartCount = new int[initialSlots];
            this.slotPartCap = new int[initialSlots];
            this.slotError = new int[initialSlots];
            this.slotBounds = new int[initialSlots];
            this.slotOutFlags = new int[initialSlots];
            this.slotOutMask = new byte[initialSlots];
            this.slotOutFirstPart = new int[initialSlots];
            this.slotOutPartCount = new int[initialSlots];
            this.slotOutHistory = new long[initialSlots];
            for (int i = 0; i <= ROOT_LEVEL; i++) {
                scratchCreateByLevel[i] = new LongArrayList(512);
                scratchCreateRefsByLevel[i] = new IntArrayList(512);
            }
            idByPacked.defaultReturnValue(-1);
            rootPositions.defaultReturnValue(-1);
            Arrays.fill(slotPacked, LodNodeKey.UNPACKED);
            Arrays.fill(slotParent, -1);
            Arrays.fill(slotChildren, -1);
            scratchDeltaPacked.defaultReturnValue(0);
            scratchNewRefsPacked.defaultReturnValue(0);
        }

        private void ensureSlotCapacity(int minCap) {
            if (minCap <= slotPacked.length) return;
            int cap = Math.min(MAX_NODES, VulkanVisibility.nextTableCapacity(minCap, INITIAL_SLOTS));
            if (cap < minCap) cap = minCap;
            int oldCap = slotPacked.length;
            slotMeta = Arrays.copyOf(slotMeta, cap);
            slotPacked = Arrays.copyOf(slotPacked, cap);
            Arrays.fill(slotPacked, oldCap, cap, LodNodeKey.UNPACKED);
            if (slotUnpacked != null) slotUnpacked = Arrays.copyOf(slotUnpacked, cap);
            slotParent = Arrays.copyOf(slotParent, cap);
            Arrays.fill(slotParent, oldCap, cap, -1);
            slotRefs = Arrays.copyOf(slotRefs, cap);
            slotRefDelta = Arrays.copyOf(slotRefDelta, cap);
            slotCoverage = Arrays.copyOf(slotCoverage, cap);
            slotCovMask = Arrays.copyOf(slotCovMask, cap);
            slotChildren = Arrays.copyOf(slotChildren, cap * 8);
            Arrays.fill(slotChildren, oldCap * 8, cap * 8, -1);
            slotFirstPart = Arrays.copyOf(slotFirstPart, cap);
            slotPartCount = Arrays.copyOf(slotPartCount, cap);
            slotPartCap = Arrays.copyOf(slotPartCap, cap);
            slotError = Arrays.copyOf(slotError, cap);
            slotBounds = Arrays.copyOf(slotBounds, cap);
            slotOutFlags = Arrays.copyOf(slotOutFlags, cap);
            slotOutMask = Arrays.copyOf(slotOutMask, cap);
            slotOutFirstPart = Arrays.copyOf(slotOutFirstPart, cap);
            slotOutPartCount = Arrays.copyOf(slotOutPartCount, cap);
            slotOutHistory = Arrays.copyOf(slotOutHistory, cap);
            if (slotCachedNode != null) slotCachedNode = Arrays.copyOf(slotCachedNode, cap);
        }

        private boolean ignoredNonOwnerL0Packed(long pk) {
            return ownerOnlyL0 && LodNodeKey.unpackLevel(pk) == 0 && LodNodeKey.childOctantPacked(pk) != 0;
        }

        private boolean ignoredNonOwnerL0(LodNodeKey key) {
            return ownerOnlyL0 && key.level() == 0 && ((key.x() | key.y() | key.z()) & 1) != 0;
        }

        private long nextHistoryVersion() {
            if (historySequence == 0xffffffffffffL) throw new IllegalStateException("GPU history lifetime exhausted");
            return ++historySequence;
        }

        Changes update(SceneSet<LodNodeKey> resident, Set<LodNodeKey> disk, SceneMap<LodNodeKey, List<Integer>> owners) {
            return update(resident, emptyReady, disk, owners);
        }

        Changes update(SceneSet<LodNodeKey> resident, PersistentEmptyMap empty, Set<LodNodeKey> disk,
                       SceneMap<LodNodeKey, List<Integer>> owners) {
            return updateInto(resident, empty, disk, owners, new Changes(new BitSet(), new BitSet(), new BitSet()));
        }

        Changes updateInto(SceneSet<LodNodeKey> resident, PersistentEmptyMap empty, Set<LodNodeKey> disk,
                           SceneMap<LodNodeKey, List<Integer>> owners, Changes out) {
            return updateIntoInternal(resident, empty, PersistentKeySet.copyOf(disk), false, null, 0, null, 0, null, owners, out);
        }

        Changes updateIntoWithDiskDelta(SceneSet<LodNodeKey> resident, PersistentEmptyMap empty, PersistentKeySet nextDisk,
                                        long[] diskAdded, int diskAddedCount,
                                        long[] diskRemoved, int diskRemovedCount,
                                        List<LodNodeKey> diskOverflowChanged,
                                        SceneMap<LodNodeKey, List<Integer>> owners, Changes out) {
            return updateIntoInternal(resident, empty, PersistentKeySet.copyOf(nextDisk), true,
                    diskAdded, diskAddedCount, diskRemoved, diskRemovedCount, diskOverflowChanged, owners, out);
        }

        private Changes updateIntoInternal(SceneSet<LodNodeKey> resident, PersistentEmptyMap empty, PersistentKeySet diskSet,
                                           boolean useExplicitDiskDelta,
                                           long[] diskAdded, int diskAddedCount,
                                           long[] diskRemoved, int diskRemovedCount,
                                           List<LodNodeKey> diskOverflowChanged,
                                           SceneMap<LodNodeKey, List<Integer>> owners, Changes out) {
            out.nodes().clear();
            out.parts().clear();
            out.roots().clear();
            out.identityNodes().clear();
            try {
                PersistentEmptyMap prevEmpty = emptyReady;

                if (resident != ready) {
                    resident.changesFrom(SceneSet.copyOf(ready), (key, present) -> {
                        long pk = key.packed();
                        if (pk != LodNodeKey.UNPACKED) {
                            if (ignoredNonOwnerL0Packed(pk)) return;
                            if (present) readyPacked.add(pk);
                            else readyPacked.remove(pk);
                            recordReadyDeltaPacked(pk, present);
                        } else {
                            if (ignoredNonOwnerL0(key)) return;
                            if (present) {
                                if (readyOverflow == null) readyOverflow = new ObjectOpenHashSet<>(4);
                                readyOverflow.add(key);
                            } else if (readyOverflow != null) {
                                readyOverflow.remove(key);
                            }
                            markChangedOverflow(key);
                        }
                    });
                }
                if (empty != prevEmpty) {
                    empty.changesFrom(prevEmpty,
                            (pk, oldF, newF) -> {
                                if (!ignoredNonOwnerL0Packed(pk)) recordEmptyDeltaPacked(pk, newF);
                            },
                            (key, oldF, newF) -> {
                                if (ignoredNonOwnerL0(key)) return;
                                if ((oldF == 0) != (newF == 0)) markChangedOverflow(key);
                                else markFlagUpdatedOverflow(key);
                            });
                }
                if (useExplicitDiskDelta) {
                    if (diskAdded != null) {
                        for (int i = 0; i < diskAddedCount; i++) {
                            long pk = diskAdded[i];
                            if (!ignoredNonOwnerL0Packed(pk)) recordDiskDeltaPacked(pk, true);
                        }
                    }
                    if (diskRemoved != null) {
                        for (int i = 0; i < diskRemovedCount; i++) {
                            long pk = diskRemoved[i];
                            if (!ignoredNonOwnerL0Packed(pk)) recordDiskDeltaPacked(pk, false);
                        }
                    }
                    if (diskOverflowChanged != null) {
                        for (int i = 0, n = diskOverflowChanged.size(); i < n; i++) {
                            LodNodeKey key = diskOverflowChanged.get(i);
                            if (!ignoredNonOwnerL0(key)) markChangedOverflow(key);
                        }
                    }
                } else if (diskSet != known) {
                    diskSet.changesFrom(known,
                            (pk, present) -> { if (!ignoredNonOwnerL0Packed(pk)) recordDiskDeltaPacked(pk, present); },
                            (key, present) -> { if (!ignoredNonOwnerL0(key)) markChangedOverflow(key); });
                }
                Map<LodNodeKey, List<Integer>> partChanges;
                if (owners == sceneOwners) {
                    partChanges = Map.of();
                } else {
                    partChanges = scratchPartChanges;
                    owners.changesFrom(sceneOwners, (key, value) -> {
                        if (!ignoredNonOwnerL0(key)) partChanges.put(key, value == null ? List.of() : value);
                    });
                }
                var result = apply(resident, empty, diskSet, partChanges, out);
                sceneOwners = owners;
                return result;
            } finally {
                clearScratch();
            }
        }

        Changes update(Set<LodNodeKey> resident, Set<LodNodeKey> disk, List<LodNodeKey> partNodes) {
            return update(resident, disk, partNodes, true, true, true);
        }

        Changes update(Set<LodNodeKey> resident, Set<LodNodeKey> disk, List<LodNodeKey> partNodes,
                       boolean readyChanged, boolean diskChanged, boolean partsChanged) {
            try {
                readyChanged = readyChanged && ready != resident;
                PersistentKeySet diskSet = diskChanged ? PersistentKeySet.copyOf(disk) : known;
                diskChanged = diskChanged && known != diskSet;

                if (readyChanged) {
                    for (var key : ready) {
                        if (!resident.contains(key)) recordLegacyReadyKey(key, false);
                    }
                    for (var key : resident) {
                        if (!ready.contains(key)) recordLegacyReadyKey(key, true);
                    }
                    syncReadyMirror(resident);
                }
                if (diskChanged) {
                    diskSet.changesFrom(known,
                            (pk, present) -> { if (!ignoredNonOwnerL0Packed(pk)) recordDiskDeltaPacked(pk, present); },
                            (key, present) -> { if (!ignoredNonOwnerL0(key)) markChangedOverflow(key); });
                }
                Map<LodNodeKey, List<Integer>> grouped = scratchPartChanges;
                if (partsChanged) {
                    for (var owner : partOwners) if (!ignoredNonOwnerL0(owner)) grouped.put(owner, new ArrayList<>());
                    for (int i = 0; i < partNodes.size(); i++) {
                        var key = partNodes.get(i);
                        if (ignoredNonOwnerL0(key)) continue;
                        if (!resident.contains(key)) throw new IllegalArgumentException("GPU geometry must belong to a ready node");
                        grouped.computeIfAbsent(key, unused -> new ArrayList<>()).add(i);
                    }
                    partOwners = Set.copyOf(partNodes);
                }
                return apply(resident, emptyReady, diskSet, grouped, new Changes(new BitSet(), new BitSet(), new BitSet()));
            } finally {
                clearScratch();
            }
        }

        private void recordReadyDeltaPacked(long pk, boolean present) {
            int prev = scratchDeltaPacked.get(pk);
            scratchDeltaPacked.put(pk, (prev & ~DELTA_READY_VAL) | DELTA_READY_CHANGED | (present ? DELTA_READY_VAL : 0));
        }

        private void recordEmptyDeltaPacked(long pk, byte newF) {
            int prev = scratchDeltaPacked.get(pk);
            scratchDeltaPacked.put(pk, (prev & 0xff) | DELTA_EMPTY_CHANGED | ((newF & 0xff) << 8));
        }

        private void recordDiskDeltaPacked(long pk, boolean present) {
            int prev = scratchDeltaPacked.get(pk);
            scratchDeltaPacked.put(pk, (prev & ~DELTA_DISK_VAL) | DELTA_DISK_CHANGED | (present ? DELTA_DISK_VAL : 0));
        }

        private void syncReadyMirror(Set<LodNodeKey> next) {
            readyPacked.clear();
            if (readyOverflow != null) readyOverflow.clear();
            for (var key : next) {
                long pk = key.packed();
                if (pk != LodNodeKey.UNPACKED) {
                    if (!ignoredNonOwnerL0Packed(pk)) readyPacked.add(pk);
                } else if (!ignoredNonOwnerL0(key)) {
                    if (readyOverflow == null) readyOverflow = new ObjectOpenHashSet<>(4);
                    readyOverflow.add(key);
                }
            }
        }

        private void recordLegacyReadyKey(LodNodeKey key, boolean present) {
            long pk = key.packed();
            if (pk != LodNodeKey.UNPACKED) {
                if (!ignoredNonOwnerL0Packed(pk)) recordReadyDeltaPacked(pk, present);
            } else if (!ignoredNonOwnerL0(key)) {
                markChangedOverflow(key);
            }
        }

        private static void clearScratchSet(LongLinkedOpenHashSet set, int baseCap) {
            if (set.isEmpty()) return;
            int prev = set.size();
            if (prev <= 128) {
                while (!set.isEmpty()) set.removeFirstLong();
                return;
            }
            set.clear();
            if (prev > baseCap * 4) set.trim(baseCap);
        }

        private static void clearScratchMap(Long2IntLinkedOpenHashMap map, int baseCap) {
            if (map.isEmpty()) return;
            int prev = map.size();
            if (prev <= 128) {
                while (!map.isEmpty()) map.removeFirstInt();
                return;
            }
            map.clear();
            if (prev > baseCap * 8) map.trim(baseCap);
        }

        private static void clearScratchList(LongArrayList list, int baseCap) {
            int prev = list.size();
            if (prev > 0) list.clear();
            if (prev > 32768) list.trim(baseCap);
        }

        private static void clearScratchIntList(IntArrayList list, int baseCap) {
            int prev = list.size();
            if (prev > 0) list.clear();
            if (prev > 32768) list.trim(baseCap);
        }

        private void clearScratch() {
            clearScratchMap(scratchDeltaPacked, 4096);
            clearScratchMap(scratchNewRefsPacked, 4096);
            for (int i = 0, n = scratchRefDeltaIds.size(); i < n; i++) {
                int id = scratchRefDeltaIds.getInt(i);
                if (id < slotMeta.length) {
                    slotMeta[id] = (short) (slotMeta[id] & ~META_REF_DELTA_QUEUED);
                    slotRefDelta[id] = 0;
                }
            }
            clearScratchIntList(scratchRefDeltaIds, 4096);
            int affCount = scratchAffectedList.size();
            if (affCount > 0) {
                if (affCount <= 1024) {
                    for (int i = 0; i < affCount; i++) scratchAffectedIds.clear(scratchAffectedList.getInt(i));
                } else {
                    scratchAffectedIds.clear();
                }
                scratchAffectedList.clear();
                if (affCount > 32768) scratchAffectedList.trim(4096);
            }
            clearScratchSet(scratchFlagUpdatedPacked, 64);
            clearScratchIntList(scratchCovAddedIds, 4096);
            clearScratchIntList(scratchCovRemovedIds, 4096);
            for (int lvl = 0; lvl <= ROOT_LEVEL; lvl++) {
                clearScratchList(scratchCreateByLevel[lvl], 4096);
                clearScratchIntList(scratchCreateRefsByLevel[lvl], 4096);
            }
            if (!scratchPartChanges.isEmpty()) scratchPartChanges.clear();
            if (scratchChangedOverflow != null && !scratchChangedOverflow.isEmpty()) scratchChangedOverflow.clear();
            if (scratchFlagUpdatedOverflow != null && !scratchFlagUpdatedOverflow.isEmpty()) scratchFlagUpdatedOverflow.clear();
            if (scratchRefsOverflow != null && !scratchRefsOverflow.isEmpty()) scratchRefsOverflow.clear();
        }

        private void markChangedOverflow(LodNodeKey key) {
            if (scratchChangedOverflow == null) scratchChangedOverflow = new ObjectOpenHashSet<>(4);
            scratchChangedOverflow.add(key);
        }

        private void markFlagUpdatedOverflow(LodNodeKey key) {
            if (scratchFlagUpdatedOverflow == null) scratchFlagUpdatedOverflow = new ObjectOpenHashSet<>(4);
            scratchFlagUpdatedOverflow.add(key);
        }

        private void markAffectedId(int id) {
            if (id >= 0 && !scratchAffectedIds.get(id)) {
                scratchAffectedIds.set(id);
                scratchAffectedList.add(id);
            }
        }

        private void addRefDeltaOverflow(LodNodeKey key, int delta) {
            if (scratchRefsOverflow == null) {
                scratchRefsOverflow = new Object2IntOpenHashMap<>(4);
                scratchRefsOverflow.defaultReturnValue(0);
            }
            int next = scratchRefsOverflow.getInt(key) + delta;
            if (next == 0) scratchRefsOverflow.removeInt(key);
            else scratchRefsOverflow.put(key, next);
        }

        private void updateParentChildLink(int childId, long childPk, LodNodeKey childFallback, boolean link) {
            int level = childPk != LodNodeKey.UNPACKED ? LodNodeKey.unpackLevel(childPk) : childFallback.level();
            if (level >= ROOT_LEVEL) {
                if (link) slotParent[childId] = -1;
                return;
            }
            int oct;
            long parentPk = LodNodeKey.UNPACKED;
            LodNodeKey parentObj = null;
            int pid;
            if (childPk != LodNodeKey.UNPACKED) {
                oct = LodNodeKey.childOctantPacked(childPk);
                if (ownerOnlyL0 && level == 0 && oct != 0) return;
                parentPk = LodNodeKey.parentPacked(childPk);
                if (parentPk != LodNodeKey.UNPACKED) {
                    pid = idByPacked.get(parentPk);
                } else {
                    parentObj = LodNodeKey.unpack(childPk).parent();
                    pid = idOverflow(parentObj);
                }
            } else {
                oct = (childFallback.x() & 1) | ((childFallback.z() & 1) << 1) | ((childFallback.y() & 1) << 2);
                if (ownerOnlyL0 && level == 0 && oct != 0) return;
                parentObj = childFallback.parent();
                parentPk = parentObj.packed();
                pid = parentPk != LodNodeKey.UNPACKED ? idByPacked.get(parentPk) : idOverflow(parentObj);
            }
            if (pid < 0) return;
            if (link) slotParent[childId] = pid;
            int slotIdx = pid * 8 + oct;
            int cur = slotChildren[slotIdx];
            if (link ? (cur != childId) : (cur == childId)) {
                slotChildren[slotIdx] = link ? childId : -1;
                slotMeta[pid] |= META_CHILDREN_DIRTY;
                markAffectedId(pid);
            }
        }

        private void addExistingRefDelta(int id, int delta) {
            if ((slotMeta[id] & META_REF_DELTA_QUEUED) == 0) {
                slotMeta[id] = (short) (slotMeta[id] | META_REF_DELTA_QUEUED);
                scratchRefDeltaIds.add(id);
            }
            slotRefDelta[id] += delta;
        }

        private void addPackedRefChain(long pk, int idIfKnown, int delta) {
            if (delta < 0) {
                int cid = idIfKnown != Integer.MIN_VALUE ? idIfKnown : idByPacked.get(pk);
                for (int a = cid; a >= 0; a = slotParent[a]) {
                    addExistingRefDelta(a, delta);
                }
                return;
            }
            int level = LodNodeKey.unpackLevel(pk);
            if (level > ROOT_LEVEL) throw new IllegalArgumentException("Unsupported GPU hierarchy level");
            int cid = idIfKnown != Integer.MIN_VALUE ? idIfKnown : idByPacked.get(pk);
            if (cid >= 0) {
                for (int a = cid; a >= 0; a = slotParent[a]) {
                    addExistingRefDelta(a, delta);
                }
                return;
            }
            if (scratchNewRefsPacked.addTo(pk, delta) == 0) {
                scratchCreateByLevel[level].add(pk);
            }
        }

        private void pathDeltaMixedRefs(LodNodeKey key, int delta) {
            if (key.level() > ROOT_LEVEL) throw new IllegalArgumentException("Unsupported GPU hierarchy level");
            while (true) {
                long pk = key.packed();
                if (pk != LodNodeKey.UNPACKED) {
                    addPackedRefChain(pk, Integer.MIN_VALUE, delta);
                    return;
                }
                addRefDeltaOverflow(key, delta);
                if (key.level() == ROOT_LEVEL) break;
                key = key.parent();
            }
        }

        private void propagateSlotCoverage(int id, boolean present) {
            int meta = slotMeta[id] & 0xFFFF;
            boolean wasDirect = (meta & META_COV_DIRECT) != 0;
            if (wasDirect == present) return;
            slotMeta[id] = (short) (present ? (meta | META_COV_DIRECT) : (meta & ~META_COV_DIRECT));
            if ((meta & META_LEVEL_ZERO) == 0 && (slotCovMask[id] & 0xFF) == 0xFF) return;
            int cur = id;
            boolean childCovered = present;
            for (int p = slotParent[cur]; p >= 0; p = slotParent[cur]) {
                int curMeta = slotMeta[cur] & 0xFFFF;
                boolean isL0 = (curMeta & META_LEVEL_ZERO) != 0;
                int oct = (curMeta >>> META_OCTANT_SHIFT) & 7;
                if (ownerOnlyL0 && isL0 && oct != 0) return;
                int bit = (ownerOnlyL0 && isL0) ? 0xFF : (1 << oct);
                int oldMask = slotCovMask[p] & 0xFF;
                int nextMask = childCovered ? (oldMask | bit) : (oldMask & ~bit);
                if (nextMask == oldMask) return;
                slotCovMask[p] = (byte) nextMask;
                markAffectedId(p);
                boolean beforeFull = oldMask == 0xFF;
                boolean afterFull = nextMask == 0xFF;
                if (beforeFull == afterFull || (slotMeta[p] & META_COV_DIRECT) != 0) return;
                cur = p;
                childCovered = afterFull;
            }
        }

        private boolean containsTerminalOverflow(LodNodeKey key) {
            return terminalEmptyOverflow != null && terminalEmptyOverflow.contains(key);
        }

        private boolean containsUnderlayOverflow(LodNodeKey key) {
            return underlayOverflow != null && underlayOverflow.contains(key);
        }

        private int idOverflow(LodNodeKey key) {
            return idByUnpacked == null ? -1 : idByUnpacked.getInt(key);
        }

        private Changes apply(Set<LodNodeKey> nextReady, PersistentEmptyMap nextEmpty, PersistentKeySet nextDisk,
                              Map<LodNodeKey, List<Integer>> grouped, Changes changes) {
            if (scratchDeltaPacked.isEmpty() && scratchFlagUpdatedPacked.isEmpty() && grouped.isEmpty()
                    && (scratchChangedOverflow == null || scratchChangedOverflow.isEmpty())
                    && (scratchFlagUpdatedOverflow == null || scratchFlagUpdatedOverflow.isEmpty())) {
                this.ready = nextReady instanceof SceneSet<?> ? nextReady : Set.copyOf(nextReady);
                this.emptyReady = nextEmpty;
                this.known = nextDisk;
                return changes;
            }
            for (var it = scratchDeltaPacked.long2IntEntrySet().fastIterator(); it.hasNext(); ) {
                var e = it.next();
                long pk = e.getLongKey();
                if (ignoredNonOwnerL0Packed(pk)) continue;
                int delta = e.getIntValue();
                int id = idByPacked.get(pk);
                int prevMeta = id >= 0 ? (slotMeta[id] & 0xffff) : 0;
                boolean wasResident = (prevMeta & META_RESIDENT) != 0;
                boolean wasEmpty = (prevMeta & META_EMPTY_PRESENT) != 0;
                boolean wasReady = (prevMeta & META_READY) != 0;
                boolean wasOnDisk = (prevMeta & META_ON_DISK) != 0;

                boolean isResident = (delta & DELTA_READY_CHANGED) != 0 ? ((delta & DELTA_READY_VAL) != 0) : wasResident;
                boolean isEmpty;
                boolean isEmptyUnderlay;
                if ((delta & DELTA_EMPTY_CHANGED) != 0) {
                    int ef = (delta >>> 8) & 0xff;
                    isEmpty = ef != 0;
                    isEmptyUnderlay = PersistentEmptyMap.isUnderlay((byte) ef);
                } else {
                    isEmpty = wasEmpty;
                    isEmptyUnderlay = (prevMeta & META_EMPTY_UNDERLAY) != 0;
                }
                boolean isOnDisk = (delta & DELTA_DISK_CHANGED) != 0 ? ((delta & DELTA_DISK_VAL) != 0) : wasOnDisk;
                boolean isReady = isResident || isEmpty;
                boolean isTerminal = isEmpty || (!terminalEmptyPacked.isEmpty() && terminalEmptyPacked.contains(pk));
                boolean isUnderlay = isEmptyUnderlay || (!underlayPacked.isEmpty() && underlayPacked.contains(pk));
                if (id >= 0) {
                    int m = prevMeta & ~(META_READY | META_ON_DISK | META_TERMINAL_EMPTY | META_UNDERLAY
                            | META_RESIDENT | META_EMPTY_PRESENT | META_EMPTY_UNDERLAY);
                    if (isReady) m |= META_READY;
                    if (isOnDisk) m |= META_ON_DISK;
                    if (isTerminal) m |= META_TERMINAL_EMPTY;
                    if (isUnderlay) m |= META_UNDERLAY;
                    if (isResident) m |= META_RESIDENT;
                    if (isEmpty) m |= META_EMPTY_PRESENT;
                    if (isEmptyUnderlay) m |= META_EMPTY_UNDERLAY;
                    slotMeta[id] = (short) m;
                    markAffectedId(id);
                }
                if (wasReady != isReady && id >= 0) {
                    if (isReady) scratchCovAddedIds.add(id);
                    else scratchCovRemovedIds.add(id);
                }
                boolean before = wasReady || wasOnDisk;
                boolean after = isReady || isOnDisk;
                if (before != after) {
                    addPackedRefChain(pk, id, after ? 1 : -1);
                }
            }

            if (scratchChangedOverflow != null && !scratchChangedOverflow.isEmpty()) {
                for (var key : scratchChangedOverflow) {
                    if (ignoredNonOwnerL0(key)) continue;
                    int id = idOverflow(key);
                    boolean wasReady = id >= 0 && (slotMeta[id] & META_READY) != 0;
                    boolean wasOnDisk = id >= 0 && (slotMeta[id] & META_ON_DISK) != 0;
                    byte ef = nextEmpty.get(key);
                    boolean isEmpty = ef != 0;
                    boolean isEmptyUnderlay = PersistentEmptyMap.isUnderlay(ef);
                    boolean isResident = readyOverflow != null && readyOverflow.contains(key);
                    boolean isReady = isResident || isEmpty;
                    boolean isOnDisk = nextDisk.contains(key);
                    boolean isTerminal = isEmpty || containsTerminalOverflow(key);
                    boolean isUnderlay = isEmptyUnderlay || containsUnderlayOverflow(key);
                    if (id >= 0) {
                        int m = slotMeta[id] & ~(META_READY | META_ON_DISK | META_TERMINAL_EMPTY | META_UNDERLAY
                                | META_RESIDENT | META_EMPTY_PRESENT | META_EMPTY_UNDERLAY);
                        if (isReady) m |= META_READY;
                        if (isOnDisk) m |= META_ON_DISK;
                        if (isTerminal) m |= META_TERMINAL_EMPTY;
                        if (isUnderlay) m |= META_UNDERLAY;
                        if (isResident) m |= META_RESIDENT;
                        if (isEmpty) m |= META_EMPTY_PRESENT;
                        if (isEmptyUnderlay) m |= META_EMPTY_UNDERLAY;
                        slotMeta[id] = (short) m;
                        markAffectedId(id);
                    }
                    if (wasReady != isReady && id >= 0) {
                        if (isReady) scratchCovAddedIds.add(id);
                        else scratchCovRemovedIds.add(id);
                    }
                    boolean before = wasReady || wasOnDisk;
                    boolean after = isReady || isOnDisk;
                    if (before != after) {
                        pathDeltaMixedRefs(key, after ? 1 : -1);
                    }
                }
            }

            if (scratchFlagUpdatedOverflow != null && !scratchFlagUpdatedOverflow.isEmpty()) {
                for (var key : scratchFlagUpdatedOverflow) {
                    int id = idOverflow(key);
                    if (id >= 0) {
                        byte ef = nextEmpty.get(key);
                        boolean isEmpty = ef != 0;
                        boolean isEmptyUnderlay = PersistentEmptyMap.isUnderlay(ef);
                        int m = slotMeta[id] & ~(META_TERMINAL_EMPTY | META_UNDERLAY | META_EMPTY_PRESENT | META_EMPTY_UNDERLAY);
                        if (isEmpty || containsTerminalOverflow(key)) m |= META_TERMINAL_EMPTY;
                        if (isEmptyUnderlay || containsUnderlayOverflow(key)) m |= META_UNDERLAY;
                        if (isEmpty) m |= META_EMPTY_PRESENT;
                        if (isEmptyUnderlay) m |= META_EMPTY_UNDERLAY;
                        slotMeta[id] = (short) m;
                        markAffectedId(id);
                    }
                }
            }

            for (int lvl = 0; lvl < ROOT_LEVEL; lvl++) {
                LongArrayList levelCreate = scratchCreateByLevel[lvl];
                int n = levelCreate.size();
                if (n == 0) continue;
                long[] arr = levelCreate.elements();
                IntArrayList refsOut = scratchCreateRefsByLevel[lvl];
                for (int i = 0; i < n; i++) {
                    long pk = arr[i];
                    int refs = scratchNewRefsPacked.get(pk);
                    refsOut.add(refs);
                    long parentPk = LodNodeKey.parentPacked(pk);
                    if (parentPk == LodNodeKey.UNPACKED) {
                        pathDeltaMixedRefs(LodNodeKey.unpack(pk).parent(), refs);
                    } else {
                        int pid = idByPacked.get(parentPk);
                        if (pid >= 0) {
                            for (int a = pid; a >= 0; a = slotParent[a]) {
                                addExistingRefDelta(a, refs);
                            }
                        } else if (scratchNewRefsPacked.addTo(parentPk, refs) == 0) {
                            scratchCreateByLevel[lvl + 1].add(parentPk);
                        }
                    }
                }
            }

            int nextSize = nodeCount + scratchNewRefsPacked.size();
            for (int i = 0, n = scratchRefDeltaIds.size(); i < n; i++) {
                int id = scratchRefDeltaIds.getInt(i);
                if (slotRefs[id] + slotRefDelta[id] == 0) nextSize--;
            }
            if (scratchRefsOverflow != null && !scratchRefsOverflow.isEmpty()) {
                for (var it = scratchRefsOverflow.object2IntEntrySet().fastIterator(); it.hasNext(); ) {
                    var e = it.next();
                    int id = idOverflow(e.getKey());
                    int before = id < 0 ? 0 : slotRefs[id];
                    int after = before + e.getIntValue();
                    if (before == 0 && after > 0) nextSize++;
                    else if (before > 0 && after == 0) nextSize--;
                }
            }
            if (nextSize > MAX_NODES) {
                throw new IllegalArgumentException("GPU node table exceeds " + MAX_NODES + " nodes");
            }

            // Decrement coverage while surviving and soon-to-be-freed slotParent chains are intact.
            for (int i = 0, n = scratchCovRemovedIds.size(); i < n; i++) {
                int rid = scratchCovRemovedIds.getInt(i);
                for (int a = rid; a >= 0; a = slotParent[a]) {
                    int before = slotCoverage[a];
                    int after = before - 1;
                    slotCoverage[a] = after;
                    if (before > 0 && after == 0) markAffectedId(a);
                }
                propagateSlotCoverage(rid, false);
            }

            // Remove first so an equally sized replacement forest needs no transient growth.
            for (int i = 0, n = scratchRefDeltaIds.size(); i < n; i++) {
                int id = scratchRefDeltaIds.getInt(i);
                int delta = slotRefDelta[id];
                slotMeta[id] = (short) (slotMeta[id] & ~META_REF_DELTA_QUEUED);
                slotRefDelta[id] = 0;
                int nextRef = slotRefs[id] + delta;
                if (nextRef == 0) {
                    long pk = slotPacked[id];
                    LodNodeKey fallback = pk == LodNodeKey.UNPACKED && slotUnpacked != null ? slotUnpacked[id] : null;
                    freeSlot(id, pk, fallback, changes);
                } else {
                    slotRefs[id] = nextRef;
                }
            }
            scratchRefDeltaIds.clear();
            ArrayList<LodNodeKey> toCreateOverflow = null;
            if (scratchRefsOverflow != null && !scratchRefsOverflow.isEmpty()) {
                for (var it = scratchRefsOverflow.object2IntEntrySet().fastIterator(); it.hasNext(); ) {
                    var e = it.next();
                    LodNodeKey key = e.getKey();
                    int delta = e.getIntValue();
                    int id = idOverflow(key);
                    if (id >= 0 && slotRefs[id] + delta == 0) {
                        freeSlot(id, LodNodeKey.UNPACKED, key, changes);
                    }
                }
                for (var it = scratchRefsOverflow.object2IntEntrySet().fastIterator(); it.hasNext(); ) {
                    var e = it.next();
                    LodNodeKey key = e.getKey();
                    int delta = e.getIntValue();
                    int id = idOverflow(key);
                    if (id >= 0) slotRefs[id] += delta;
                    else if (delta > 0) {
                        if (toCreateOverflow == null) toCreateOverflow = new ArrayList<>(4);
                        toCreateOverflow.add(key);
                    }
                }
            }

            if (!scratchNewRefsPacked.isEmpty()) {
                LongArrayList rootCreate = scratchCreateByLevel[ROOT_LEVEL];
                if (rootCreate.size() > 1) {
                    LongArrays.quickSort(rootCreate.elements(), 0, rootCreate.size(), PACKED_ORDER);
                }
                for (int lvl = ROOT_LEVEL; lvl >= 0; lvl--) {
                    LongArrayList levelCreate = scratchCreateByLevel[lvl];
                    int n = levelCreate.size();
                    if (n == 0) continue;
                    long[] createArr = levelCreate.elements();
                    int[] refsArr = lvl < ROOT_LEVEL ? scratchCreateRefsByLevel[lvl].elements() : null;
                    int lvlBit = lvl == 0 ? META_LEVEL_ZERO : 0;
                    for (int i = 0; i < n; i++) {
                        long pk = createArr[i];
                        int id = allocateSlotId();
                        idByPacked.put(pk, id);
                        changes.identityNodes.set(id);
                        slotPacked[id] = pk;
                        int delta = scratchDeltaPacked.get(pk);
                        boolean isResident = (delta & DELTA_READY_VAL) != 0;
                        int ef = (delta & DELTA_EMPTY_CHANGED) != 0 ? ((delta >>> 8) & 0xff) : 0;
                        boolean isEmpty = ef != 0;
                        boolean isEmptyUnderlay = PersistentEmptyMap.isUnderlay((byte) ef);
                        boolean isReady = isResident || isEmpty;
                        boolean isOnDisk = (delta & DELTA_DISK_VAL) != 0;
                        boolean isTerminal = isEmpty || (!terminalEmptyPacked.isEmpty() && terminalEmptyPacked.contains(pk));
                        boolean isUnderlay = isEmptyUnderlay || (!underlayPacked.isEmpty() && underlayPacked.contains(pk));
                        int oct = lvl < ROOT_LEVEL ? LodNodeKey.childOctantPacked(pk) : 0;
                        int meta = META_OCCUPIED
                                | (isReady ? META_READY : 0)
                                | (isOnDisk ? META_ON_DISK : 0)
                                | (isTerminal ? META_TERMINAL_EMPTY : 0)
                                | (isUnderlay ? META_UNDERLAY : 0)
                                | (isResident ? META_RESIDENT : 0)
                                | (isEmpty ? META_EMPTY_PRESENT : 0)
                                | (isEmptyUnderlay ? META_EMPTY_UNDERLAY : 0)
                                | (oct << META_OCTANT_SHIFT)
                                | lvlBit;
                        slotMeta[id] = (short) meta;
                        slotRefs[id] = refsArr != null ? refsArr[i] : scratchNewRefsPacked.get(pk);
                        markAffectedId(id);
                        updateParentChildLink(id, pk, null, true);
                        if (isReady) scratchCovAddedIds.add(id);
                        if (lvl == ROOT_LEVEL) {
                            rootPositions.put(id, roots.size());
                            changes.roots.set(roots.size());
                            roots.add(id);
                        }
                    }
                }
            }
            if (toCreateOverflow != null) {
                if (toCreateOverflow.size() > 1) toCreateOverflow.sort(ORDER);
                for (int i = 0, n = toCreateOverflow.size(); i < n; i++) {
                    LodNodeKey key = toCreateOverflow.get(i);
                    int id = allocateSlotId();
                    changes.identityNodes.set(id);
                    if (idByUnpacked == null) {
                        idByUnpacked = new Object2IntOpenHashMap<>(4);
                        idByUnpacked.defaultReturnValue(-1);
                    }
                    idByUnpacked.put(key, id);
                    if (slotUnpacked == null) slotUnpacked = new LodNodeKey[slotPacked.length];
                    slotPacked[id] = LodNodeKey.UNPACKED;
                    slotUnpacked[id] = key;
                    byte ef = nextEmpty.get(key);
                    boolean isResident = readyOverflow != null && readyOverflow.contains(key);
                    boolean isEmpty = ef != 0;
                    boolean isEmptyUnderlay = PersistentEmptyMap.isUnderlay(ef);
                    boolean isReady = isResident || isEmpty;
                    boolean isOnDisk = nextDisk.contains(key);
                    boolean isTerminal = isEmpty || containsTerminalOverflow(key);
                    boolean isUnderlay = isEmptyUnderlay || containsUnderlayOverflow(key);
                    int lvl = key.level();
                    int oct = lvl < ROOT_LEVEL ? ((key.x() & 1) | ((key.z() & 1) << 1) | ((key.y() & 1) << 2)) : 0;
                    int meta = META_OCCUPIED
                            | (isReady ? META_READY : 0)
                            | (isOnDisk ? META_ON_DISK : 0)
                            | (isTerminal ? META_TERMINAL_EMPTY : 0)
                            | (isUnderlay ? META_UNDERLAY : 0)
                            | (isResident ? META_RESIDENT : 0)
                            | (isEmpty ? META_EMPTY_PRESENT : 0)
                            | (isEmptyUnderlay ? META_EMPTY_UNDERLAY : 0)
                            | (oct << META_OCTANT_SHIFT)
                            | (lvl == 0 ? META_LEVEL_ZERO : 0);
                    slotMeta[id] = (short) meta;
                    slotRefs[id] = scratchRefsOverflow.getInt(key);
                    markAffectedId(id);
                    updateParentChildLink(id, LodNodeKey.UNPACKED, key, true);
                    if (isReady) scratchCovAddedIds.add(id);
                    if (lvl == ROOT_LEVEL) {
                        rootPositions.put(id, roots.size());
                        changes.roots.set(roots.size());
                        roots.add(id);
                    }
                }
            }

            while (nodeSpan > 0 && (slotMeta[nodeSpan - 1] & META_OCCUPIED) == 0) {
                freeIdBits.clear(--nodeSpan);
            }
            if (nextFreeSearch > nodeSpan) nextFreeSearch = nodeSpan;

            for (int i = 0, n = scratchCovAddedIds.size(); i < n; i++) {
                int cid = scratchCovAddedIds.getInt(i);
                for (int a = cid; a >= 0; a = slotParent[a]) {
                    int before = slotCoverage[a];
                    int after = before + 1;
                    slotCoverage[a] = after;
                    if (before == 0 && after > 0) markAffectedId(a);
                }
                propagateSlotCoverage(cid, true);
            }

            for (var entry : grouped.entrySet()) {
                LodNodeKey owner = entry.getKey();
                long ownerPk = owner.packed();
                int id = ownerPk != LodNodeKey.UNPACKED ? idByPacked.get(ownerPk) : idOverflow(owner);
                if (id < 0) continue;
                List<Integer> next = entry.getValue() == null ? List.of() : entry.getValue();
                int curFirst = slotFirstPart[id];
                int curCount = slotPartCount[id];
                if (partsEqual(curFirst, curCount, next)) continue;
                markAffectedId(id);

                int nextCount = next.size();
                boolean allocated = nextCount > slotPartCap[id] || nextCount == 0;
                if (allocated) {
                    releaseParts(curFirst, slotPartCap[id]);
                    int nextCap = nextCount == 0 ? 0 : (nextCount == 1 ? 1 : Integer.highestOneBit(nextCount - 1) << 1);
                    slotPartCap[id] = nextCap;
                    slotFirstPart[id] = allocateParts(nextCap);
                }
                int writeFirst = slotFirstPart[id];
                for (int i = 0; i < nextCount; i++) {
                    int position = writeFirst + i;
                    int value = next.get(i);
                    if (allocated || i >= curCount || parts[position] != value) {
                        changes.parts.set(position);
                    }
                    parts[position] = value;
                }
                slotPartCount[id] = nextCount;
                if (curCount > 0 && nextCount == 0) changes.identityNodes.set(id);
                if (nextCount == 0) slotBounds[id] = 0;
            }

            this.ready = nextReady instanceof SceneSet<?> ? nextReady : Set.copyOf(nextReady);
            this.emptyReady = nextEmpty;
            this.known = nextDisk;

            for (int i = 0, n = scratchAffectedList.size(); i < n; i++) {
                int id = scratchAffectedList.getInt(i);
                if (id >= nodeSpan || (slotMeta[id] & META_OCCUPIED) == 0) continue;
                long pk = slotPacked[id];
                if (pk != LodNodeKey.UNPACKED) updateSlotRecordPacked(id, pk, changes.nodes);
                else updateSlotRecordOverflow(id, slotUnpacked[id], changes.nodes);
            }
            return changes;
        }

        private void freeSlot(int id, long pk, LodNodeKey fallback, Changes changes) {
            updateParentChildLink(id, pk, fallback, false);
            if (pk != LodNodeKey.UNPACKED) idByPacked.remove(pk);
            else if (idByUnpacked != null && fallback != null) idByUnpacked.removeInt(fallback);
            releaseParts(slotFirstPart[id], slotPartCap[id]);
            int level = pk != LodNodeKey.UNPACKED ? LodNodeKey.unpackLevel(pk) : fallback.level();
            if (level == ROOT_LEVEL) removeRoot(id, changes.roots);

            slotMeta[id] = 0;
            slotPacked[id] = LodNodeKey.UNPACKED;
            if (slotUnpacked != null) slotUnpacked[id] = null;
            slotParent[id] = -1;
            slotRefs[id] = 0;
            slotRefDelta[id] = 0;
            slotCoverage[id] = 0;
            slotCovMask[id] = 0;
            Arrays.fill(slotChildren, id * 8, id * 8 + 8, -1);
            slotFirstPart[id] = 0;
            slotPartCount[id] = 0;
            slotPartCap[id] = 0;
            slotError[id] = 0;
            slotBounds[id] = 0;
            slotOutFlags[id] = 0;
            slotOutMask[id] = 0;
            slotOutFirstPart[id] = 0;
            slotOutPartCount[id] = 0;
            slotOutHistory[id] = 0;
            if (slotCachedNode != null) slotCachedNode[id] = null;

            freeIdBits.set(id);
            if (id < nextFreeSearch) nextFreeSearch = id;
            nodeCount--;
            changes.nodes.set(id);
            changes.identityNodes.set(id);
        }

        private int allocateSlotId() {
            int free = freeIdBits.nextSetBit(nextFreeSearch);
            if (free < 0 && nextFreeSearch > 0) free = freeIdBits.nextSetBit(0);
            int id;
            if (free >= 0) {
                freeIdBits.clear(free);
                nextFreeSearch = free + 1;
                id = free;
            } else {
                id = nodeSpan++;
                ensureSlotCapacity(nodeSpan);
            }
            nodeCount++;
            return id;
        }

        private boolean partsEqual(int first, int count, List<Integer> next) {
            if (count != next.size()) return false;
            for (int i = 0; i < count; i++) {
                if (parts[first + i] != next.get(i)) return false;
            }
            return true;
        }

        private int computeChildrenMaskPacked(int id, long pk, int level) {
            return (level <= 0 || slotCoverage[id] == 0) ? 0 : (slotCovMask[id] & 0xFF);
        }

        private int computeChildrenMaskOverflow(int id, LodNodeKey key, int level) {
            return (level <= 0 || slotCoverage[id] == 0) ? 0 : (slotCovMask[id] & 0xFF);
        }

        private void updateSlotRecordPacked(int id, long pk, BitSet dirtyNodes) {
            int level = LodNodeKey.unpackLevel(pk);
            boolean recordChanged = (slotMeta[id] & (META_HAS_RECORD | META_CHILDREN_DIRTY)) != META_HAS_RECORD;
            int mask = computeChildrenMaskPacked(id, pk, level);
            boolean groupOwner = dev.farfield.lod.MeshGroups.isOwnerPacked(pk)
                    || (ownerOnlyL0 && level == 0 && (pk & ((1L << 50) | (1L << 25) | 1L)) == 0L);
            finalizeSlotRecord(id, groupOwner, mask, recordChanged, dirtyNodes);
        }

        private void updateSlotRecordOverflow(int id, LodNodeKey key, BitSet dirtyNodes) {
            boolean recordChanged = (slotMeta[id] & (META_HAS_RECORD | META_CHILDREN_DIRTY)) != META_HAS_RECORD;
            int mask = computeChildrenMaskOverflow(id, key, key.level());
            boolean groupOwner = dev.farfield.lod.MeshGroups.isOwner(key)
                    || (ownerOnlyL0 && key.level() == 0 && (key.x() & 1) == 0 && (key.y() & 1) == 0 && (key.z() & 1) == 0);
            finalizeSlotRecord(id, groupOwner, mask, recordChanged, dirtyNodes);
        }

        private void finalizeSlotRecord(int id, boolean groupOwner, int mask, boolean recordChanged, BitSet dirtyNodes) {
            short rawMeta = slotMeta[id];
            short m = (short) (rawMeta & ~META_CHILDREN_DIRTY);
            int flags = ((m & META_READY) != 0 ? READY : 0)
                    | ((m & META_ON_DISK) != 0 ? ON_DISK : 0)
                    | (slotCoverage[id] > 0 ? HAS_READY_DESCENDANT : 0)
                    | ((m & META_TERMINAL_EMPTY) != 0 ? TERMINAL_EMPTY : 0)
                    | ((m & META_UNDERLAY) != 0 ? UNDERLAY : 0)
                    | (groupOwner ? GROUP_OWNER : 0)
                    | (slotError[id] << 8);

            boolean hadRecord = (m & META_HAS_RECORD) != 0;
            long historyVersion = !hadRecord ? nextHistoryVersion() : slotOutHistory[id];
            int oldFlags = slotOutFlags[id];
            int oldMask = slotOutMask[id] & 255;
            if (hadRecord && (((oldMask & ~mask) != 0) || ((oldFlags & READY) != 0 && (flags & READY) == 0))) {
                historyVersion = nextHistoryVersion();
            }

            int fp = slotFirstPart[id];
            int pc = slotPartCount[id];
            if (recordChanged
                    || slotOutFirstPart[id] != fp
                    || slotOutPartCount[id] != pc
                    || oldFlags != flags
                    || oldMask != mask
                    || slotOutHistory[id] != historyVersion) {
                slotMeta[id] = (short) (m | META_HAS_RECORD);
                slotOutFirstPart[id] = fp;
                slotOutPartCount[id] = pc;
                slotOutFlags[id] = flags;
                slotOutMask[id] = (byte) mask;
                slotOutHistory[id] = historyVersion;
                if (slotCachedNode != null) slotCachedNode[id] = null;
                dirtyNodes.set(id);
            } else if (rawMeta != m) {
                slotMeta[id] = m;
            }
        }

        void error(LodNodeKey key, int code, Changes changes) {
            if (code < 0 || code > dev.farfield.lod.selection.ContentLod.MAX_CODE) {
                throw new IllegalArgumentException("Invalid content error code");
            }
            int id = id(key);
            if (id < 0 || slotError[id] == code) return;
            slotError[id] = code;
            slotOutFlags[id] = (slotOutFlags[id] & 255) | (code << 8);
            if (slotCachedNode != null) slotCachedNode[id] = null;
            changes.nodes().set(id);
        }

        void tightBounds(LodNodeKey key, int packedBounds, Changes changes) {
            int id = id(key);
            if (id < 0 || slotBounds[id] == packedBounds) return;
            slotBounds[id] = packedBounds;
            changes.nodes().set(id);
        }

        void terminalEmpty(SceneSet<LodNodeKey> next, Changes changes) {
            next.changesFrom(terminalEmpty, (key, present) -> {
                long pk = key.packed();
                if (pk != LodNodeKey.UNPACKED) {
                    if (present) terminalEmptyPacked.add(pk);
                    else terminalEmptyPacked.remove(pk);
                } else {
                    if (present) {
                        if (terminalEmptyOverflow == null) terminalEmptyOverflow = new ObjectOpenHashSet<>(4);
                        terminalEmptyOverflow.add(key);
                    } else if (terminalEmptyOverflow != null) {
                        terminalEmptyOverflow.remove(key);
                    }
                }
                int id = pk != LodNodeKey.UNPACKED ? idByPacked.get(pk) : idOverflow(key);
                if (id < 0) return;
                boolean flag = present || (slotMeta[id] & META_EMPTY_PRESENT) != 0;
                if (flag) slotMeta[id] |= META_TERMINAL_EMPTY;
                else slotMeta[id] &= ~META_TERMINAL_EMPTY;
                slotOutFlags[id] = (slotOutFlags[id] & ~TERMINAL_EMPTY) | (flag ? TERMINAL_EMPTY : 0);
                if (slotCachedNode != null) slotCachedNode[id] = null;
                changes.nodes().set(id);
            });
            terminalEmpty = next;
        }

        /** Estimates drawn together with their ready descendants while their subtree is incomplete. */
        void underlay(SceneSet<LodNodeKey> next, Changes changes) {
            next.changesFrom(underlayKeys, (key, present) -> {
                long pk = key.packed();
                if (pk != LodNodeKey.UNPACKED) {
                    if (present) underlayPacked.add(pk);
                    else underlayPacked.remove(pk);
                } else {
                    if (present) {
                        if (underlayOverflow == null) underlayOverflow = new ObjectOpenHashSet<>(4);
                        underlayOverflow.add(key);
                    } else if (underlayOverflow != null) {
                        underlayOverflow.remove(key);
                    }
                }
                int id = pk != LodNodeKey.UNPACKED ? idByPacked.get(pk) : idOverflow(key);
                if (id < 0) return;
                boolean flag = present || (slotMeta[id] & META_EMPTY_UNDERLAY) != 0;
                if (flag) slotMeta[id] |= META_UNDERLAY;
                else slotMeta[id] &= ~META_UNDERLAY;
                slotOutFlags[id] = (slotOutFlags[id] & ~UNDERLAY) | (flag ? UNDERLAY : 0);
                if (slotCachedNode != null) slotCachedNode[id] = null;
                changes.nodes().set(id);
            });
            underlayKeys = next;
        }

        private void removeRoot(int id, BitSet dirty) {
            int position = rootPositions.remove(id);
            int last = roots.removeInt(roots.size() - 1);
            if (position < roots.size()) {
                roots.set(position, last);
                rootPositions.put(last, position);
                dirty.set(position);
            }
        }

        private static int partBucket(int len) {
            return Math.min(23, 31 - Integer.numberOfLeadingZeros(Math.max(1, len)));
        }

        private void addFreePartRange(int start, int len) {
            freeParts.put(start, len);
            int b = partBucket(len);
            var set = freePartsByBucket[b];
            if (set == null) {
                set = new it.unimi.dsi.fastutil.ints.IntOpenHashSet(8);
                freePartsByBucket[b] = set;
            }
            set.add(start);
            freePartBucketMask |= 1 << b;
        }

        private void removeFreePartRange(int start, int len) {
            freeParts.remove(start);
            int b = partBucket(len);
            var set = freePartsByBucket[b];
            if (set != null && set.remove(start) && set.isEmpty()) {
                freePartBucketMask &= ~(1 << b);
            }
        }

        private int takeFreePartRange(int start, int available, int count) {
            removeFreePartRange(start, available);
            if (available > count) addFreePartRange(start + count, available - count);
            return start;
        }

        private int allocateParts(int count) {
            if (count == 0) return 0;
            int b = partBucket(count);
            if ((freePartBucketMask & (1 << b)) != 0) {
                var set = freePartsByBucket[b];
                if ((count & (count - 1)) == 0 && b < 23) {
                    int start = set.iterator().nextInt();
                    return takeFreePartRange(start, freeParts.get(start), count);
                }
                for (var it = set.iterator(); it.hasNext(); ) {
                    int start = it.nextInt();
                    int available = freeParts.get(start);
                    if (available >= count) {
                        return takeFreePartRange(start, available, count);
                    }
                }
            }
            int higherMask = b < 23 ? (freePartBucketMask & (~0 << (b + 1))) : 0;
            if (higherMask != 0) {
                int hb = Integer.numberOfTrailingZeros(higherMask);
                int start = freePartsByBucket[hb].iterator().nextInt();
                return takeFreePartRange(start, freeParts.get(start), count);
            }
            if ((long) partSpan + count > MAX_PARTS) throw new IllegalArgumentException("GPU part table exceeds safe capacity");
            int offset = partSpan;
            partSpan += count;
            if (parts.length < partSpan) parts = Arrays.copyOf(parts, Integer.highestOneBit(partSpan - 1) << 1);
            return offset;
        }

        private void releaseParts(int offset, int count) {
            if (count == 0) return;
            var lower = freeParts.lowerEntry(offset);
            if (lower != null && lower.getKey() + lower.getValue() == offset) {
                int lStart = lower.getKey();
                int lLen = lower.getValue();
                removeFreePartRange(lStart, lLen);
                offset = lStart;
                count += lLen;
            }
            var upper = freeParts.ceilingEntry(offset);
            if (upper != null && offset + count == upper.getKey()) {
                int uStart = upper.getKey();
                int uLen = upper.getValue();
                removeFreePartRange(uStart, uLen);
                count += uLen;
            }
            if (offset + count == partSpan) partSpan = offset;
            else addFreePartRange(offset, count);
        }

        boolean writeTableNode(int id, int[] dstNodes, int at, SubmittedNodes submitted) {
            return writeTableNode(id, dstNodes, at, submitted, true);
        }

        boolean writeTableNode(int id, int[] dstNodes, int at, SubmittedNodes submitted, boolean updateSubmitted) {
            if (id < 0 || id >= nodeSpan || (slotMeta[id] & META_OCCUPIED) == 0) {
                if (updateSubmitted && submitted != null) {
                    submitted.keyPacked(id, LodNodeKey.UNPACKED, null);
                    submitted.receipt(id, null);
                }
                Arrays.fill(dstNodes, at, at + 16, 0);
                return false;
            }
            long pk = slotPacked[id];
            LodNodeKey fallback = pk == LodNodeKey.UNPACKED && slotUnpacked != null ? slotUnpacked[id] : null;
            int pc = slotOutPartCount[id];
            if (updateSubmitted && submitted != null) {
                submitted.keyPacked(id, pk, fallback);
                if (pc == 0) submitted.receipt(id, null);
            }

            int tb = slotBounds[id];
            boolean hasBounds = (tb & BOUNDS_VALID_BIT) != 0 && pc > 0 && pc <= 0xffff;
            int boundsLow = hasBounds ? (8 | ((tb & 0x7fff) << 4)) : 0;
            int boundsHigh = hasBounds ? (((tb >>> 15) & 0x7fff) << 16) : 0;

            if (pk != LodNodeKey.UNPACKED) {
                int level = LodNodeKey.unpackLevel(pk);
                int shift = level + 4;
                dstNodes[at] = LodNodeKey.unpackX(pk) << shift;
                dstNodes[at + 1] = LodNodeKey.unpackY(pk) << shift;
                dstNodes[at + 2] = LodNodeKey.unpackZ(pk) << shift;
                dstNodes[at + 3] = level | boundsLow;
            } else {
                dstNodes[at] = fallback.originChunkX() * 16;
                dstNodes[at + 1] = fallback.originBlockY();
                dstNodes[at + 2] = fallback.originChunkZ() * 16;
                dstNodes[at + 3] = fallback.level() | boundsLow;
            }
            System.arraycopy(slotChildren, id * 8, dstNodes, at + 4, 8);
            int flags = slotOutFlags[id];
            int mask = slotOutMask[id] & 255;
            long history = slotOutHistory[id];
            dstNodes[at + 12] = slotOutFirstPart[id];
            dstNodes[at + 13] = pc | boundsHigh;
            dstNodes[at + 14] = (flags & 255) | ((int) history << 8);
            dstNodes[at + 15] = mask | ((int) (history >>> 24) << 8);
            return true;
        }

        Node node(int id) {
            if (id < 0 || id >= nodeSpan || (slotMeta[id] & META_OCCUPIED) == 0) return null;
            if (slotCachedNode == null) slotCachedNode = new Node[slotPacked.length];
            Node cached = slotCachedNode[id];
            if (cached != null) return cached;
            LodNodeKey k = key(id);
            List<Integer> children = LEAF_CHILDREN;
            if (k.level() > 0) {
                int base = id * 8;
                children = List.of(
                        slotChildren[base], slotChildren[base + 1], slotChildren[base + 2], slotChildren[base + 3],
                        slotChildren[base + 4], slotChildren[base + 5], slotChildren[base + 6], slotChildren[base + 7]);
            }
            cached = new Node(k, children, slotOutFirstPart[id], slotOutPartCount[id],
                    slotOutFlags[id], slotOutMask[id] & 255, slotOutHistory[id]);
            slotCachedNode[id] = cached;
            return cached;
        }

        LodNodeKey key(int id) {
            if (id < 0 || id >= nodeSpan || (slotMeta[id] & META_OCCUPIED) == 0) return null;
            long pk = slotPacked[id];
            if (pk != LodNodeKey.UNPACKED) return LodNodeKey.unpack(pk);
            return slotUnpacked == null ? null : slotUnpacked[id];
        }

        int id(LodNodeKey key) {
            long pk = key.packed();
            if (pk != LodNodeKey.UNPACKED) return idByPacked.get(pk);
            return idOverflow(key);
        }

        int nodeSpan() { return nodeSpan; }
        int nodeCount() { return nodeCount; }
        boolean isOccupied(int id) { return id >= 0 && id < nodeSpan && (slotMeta[id] & META_OCCUPIED) != 0; }
        long packedKeyAt(int id) { return slotPacked[id]; }
        LodNodeKey unpackedKeyAt(int id) { return slotUnpacked == null ? null : slotUnpacked[id]; }
        int outPartCountAt(int id) { return slotOutPartCount[id]; }
        /** The disk membership the table currently reflects. */
        PersistentKeySet known() { return known; }
        int partSpan() { return partSpan; }
        int part(int index) { return parts[index]; }
        int rootCount() { return roots.size(); }
        int root(int index) { return roots.getInt(index); }
    }

    static Topology build(Set<LodNodeKey> resident, Set<LodNodeKey> knownDisk, List<LodNodeKey> partNodes) {
        Set<LodNodeKey> all = new HashSet<>(knownDisk);
        all.addAll(resident);
        for (LodNodeKey key : List.copyOf(all)) {
            if (key.level() > ROOT_LEVEL) throw new IllegalArgumentException("Unsupported GPU hierarchy level");
            while (key.level() < ROOT_LEVEL) { key = key.parent(); all.add(key); }
        }
        List<LodNodeKey> keys = all.stream().sorted(Comparator.comparingInt(LodNodeKey::level).reversed()
                .thenComparingInt(LodNodeKey::x).thenComparingInt(LodNodeKey::y).thenComparingInt(LodNodeKey::z)).toList();
        if (keys.size() > Persistent.MAX_NODES) throw new IllegalArgumentException("GPU node table exceeds " + Persistent.MAX_NODES + " nodes");
        Map<LodNodeKey, Integer> indices = new HashMap<>();
        Map<LodNodeKey, List<Integer>> parts = new HashMap<>();
        for (int i = 0; i < keys.size(); i++) indices.put(keys.get(i), i);
        for (int i = 0; i < partNodes.size(); i++) parts.computeIfAbsent(partNodes.get(i), unused -> new ArrayList<>()).add(i);
        Set<LodNodeKey> hasCoverage = new HashSet<>(resident);
        var coverageProof = new dev.farfield.lod.selection.SubtreeCoverage(ROOT_LEVEL); coverageProof.replace(resident);
        for (LodNodeKey key : resident) while (key.level() < ROOT_LEVEL) { key = key.parent(); hasCoverage.add(key); }
        List<Node> nodes = new ArrayList<>();
        List<Integer> roots = new ArrayList<>(), partIndices = new ArrayList<>();
        for (LodNodeKey key : keys) {
            List<Integer> children = LEAF_CHILDREN;
            int mask = 0;
            if (key.level() > 0) {
                children = new ArrayList<>(8);
                List<LodNodeKey> childKeys = key.children();
                for (int i = 0; i < 8; i++) {
                    children.add(indices.getOrDefault(childKeys.get(i), -1));
                    if (coverageProof.covers(childKeys.get(i))) mask |= 1 << i;
                }
                children = List.copyOf(children);
            }
            List<Integer> nodeParts = parts.getOrDefault(key, List.of());
            int offset = partIndices.size();
            partIndices.addAll(nodeParts);
            int flags = (resident.contains(key) ? READY : 0) | (knownDisk.contains(key) ? ON_DISK : 0)
                    | (hasCoverage.contains(key) ? HAS_READY_DESCENDANT : 0) | (dev.farfield.lod.MeshGroups.isOwner(key) ? GROUP_OWNER : 0);
            nodes.add(new Node(key, children, offset, nodeParts.size(), flags, mask));
            if (key.level() == ROOT_LEVEL) roots.add(indices.get(key));
        }
        return new Topology(List.copyOf(nodes), Map.copyOf(indices), List.copyOf(roots), List.copyOf(partIndices), keys);
    }
}
