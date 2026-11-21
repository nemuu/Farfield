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

    record Changes(BitSet nodes, BitSet parts, BitSet roots) {
        boolean empty() { return nodes.isEmpty() && parts.isEmpty() && roots.isEmpty(); }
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

        private final Long2IntOpenHashMap idByPacked = new Long2IntOpenHashMap(16384);
        private Object2IntOpenHashMap<LodNodeKey> idByUnpacked;

        private byte[] slotMeta = new byte[INITIAL_SLOTS];
        private long[] slotPacked = new long[INITIAL_SLOTS];
        private LodNodeKey[] slotUnpacked;
        private int[] slotRefs = new int[INITIAL_SLOTS];
        private int[] slotCoverage = new int[INITIAL_SLOTS];
        private int[] slotChildren = new int[INITIAL_SLOTS * 8];
        private int[] slotFirstPart = new int[INITIAL_SLOTS];
        private int[] slotPartCount = new int[INITIAL_SLOTS];
        private int[] slotPartCap = new int[INITIAL_SLOTS];
        private int[] slotError = new int[INITIAL_SLOTS];
        private int[] slotBounds = new int[INITIAL_SLOTS];
        private int[] slotOutFlags = new int[INITIAL_SLOTS];
        private byte[] slotOutMask = new byte[INITIAL_SLOTS];
        private int[] slotOutFirstPart = new int[INITIAL_SLOTS];
        private int[] slotOutPartCount = new int[INITIAL_SLOTS];
        private long[] slotOutHistory = new long[INITIAL_SLOTS];
        private Node[] slotCachedNode;
        private int nodeSpan, nodeCount;

        private final BitSet freeIdBits = new BitSet();
        private final IntArrayList roots = new IntArrayList();
        private final Int2IntOpenHashMap rootPositions = new Int2IntOpenHashMap();
        private final TreeMap<Integer, Integer> freeParts = new TreeMap<>();
        private final it.unimi.dsi.fastutil.ints.IntOpenHashSet[] freePartsByBucket = new it.unimi.dsi.fastutil.ints.IntOpenHashSet[24];
        private int freePartBucketMask;
        private int[] parts = new int[4096];
        private int partSpan;

        private Set<LodNodeKey> ready = SceneSet.empty();
        private final LongOpenHashSet readyPacked = new LongOpenHashSet(4096);
        private Set<LodNodeKey> readyOverflow;
        private PersistentEmptyMap emptyReady = PersistentEmptyMap.EMPTY;
        private PersistentKeySet known = PersistentKeySet.EMPTY;
        private final boolean ownerOnlyL0;
        private final dev.farfield.lod.selection.SubtreeCoverage coverageProof;
        private Set<LodNodeKey> partOwners = Set.of();
        private SceneMap<LodNodeKey, List<Integer>> sceneOwners = SceneMap.empty();
        private SceneSet<LodNodeKey> terminalEmpty = SceneSet.empty(), underlayKeys = SceneSet.empty();
        private final LongOpenHashSet terminalEmptyPacked = new LongOpenHashSet();
        private final LongOpenHashSet underlayPacked = new LongOpenHashSet();
        private Set<LodNodeKey> terminalEmptyOverflow, underlayOverflow;
        private long historySequence;

        // Single-owner linked scratch tables keep iterators O(size) and trim after bursts.
        private final LongLinkedOpenHashSet scratchChangedPacked = new LongLinkedOpenHashSet(256);
        private final LongLinkedOpenHashSet scratchFlagUpdatedPacked = new LongLinkedOpenHashSet(64);
        private final LongLinkedOpenHashSet scratchAffectedPacked = new LongLinkedOpenHashSet(512);
        private final Long2IntLinkedOpenHashMap scratchRefsPacked = new Long2IntLinkedOpenHashMap(512);
        private final Long2IntLinkedOpenHashMap scratchCoveragePacked = new Long2IntLinkedOpenHashMap(256);
        private final LongArrayList scratchCovAddedPacked = new LongArrayList(256);
        private final LongArrayList scratchCovRemovedPacked = new LongArrayList(256);
        private final LongArrayList scratchToCreatePacked = new LongArrayList(1024);
        private Set<LodNodeKey> scratchChangedOverflow;
        private Set<LodNodeKey> scratchFlagUpdatedOverflow;
        private Set<LodNodeKey> scratchAffectedOverflow;
        private Object2IntOpenHashMap<LodNodeKey> scratchRefsOverflow;
        private Object2IntOpenHashMap<LodNodeKey> scratchCoverageOverflow;

        static boolean defaultOwnerOnlyL0() {
            return dev.farfield.lod.MeshGroups.ENABLED
                    && dev.farfield.lod.ids.IdSource.DIRECT_L0
                    && dev.farfield.client.ExecutionDefaults.GPU_DRIVEN;
        }

        Persistent() {
            this(defaultOwnerOnlyL0());
        }

        Persistent(boolean ownerOnlyL0) {
            this.ownerOnlyL0 = ownerOnlyL0;
            this.coverageProof = new dev.farfield.lod.selection.SubtreeCoverage(
                    ROOT_LEVEL, dev.farfield.lod.selection.StreamingWindow.MAX_KNOWN_NODES, ownerOnlyL0);
            idByPacked.defaultReturnValue(-1);
            rootPositions.defaultReturnValue(-1);
            Arrays.fill(slotPacked, LodNodeKey.UNPACKED);
            Arrays.fill(slotChildren, -1);
            scratchRefsPacked.defaultReturnValue(0);
            scratchCoveragePacked.defaultReturnValue(0);
        }

        private void ensureSlotCapacity(int minCap) {
            if (minCap <= slotPacked.length) return;
            int cap = Math.min(MAX_NODES, Math.max(INITIAL_SLOTS, Integer.highestOneBit(Math.max(1, minCap - 1)) << 1));
            if (cap < minCap) cap = minCap;
            int oldCap = slotPacked.length;
            slotMeta = Arrays.copyOf(slotMeta, cap);
            slotPacked = Arrays.copyOf(slotPacked, cap);
            Arrays.fill(slotPacked, oldCap, cap, LodNodeKey.UNPACKED);
            if (slotUnpacked != null) slotUnpacked = Arrays.copyOf(slotUnpacked, cap);
            slotRefs = Arrays.copyOf(slotRefs, cap);
            slotCoverage = Arrays.copyOf(slotCoverage, cap);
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
            PersistentEmptyMap prevEmpty = emptyReady;
            PersistentKeySet diskSet = PersistentKeySet.copyOf(disk);
            clearScratch();

            if (resident != ready) {
                resident.changesFrom(SceneSet.copyOf(ready), (key, present) -> {
                    long pk = key.packed();
                    if (pk != LodNodeKey.UNPACKED) {
                        if (ignoredNonOwnerL0Packed(pk)) return;
                        if (present) readyPacked.add(pk);
                        else readyPacked.remove(pk);
                        scratchChangedPacked.add(pk);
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
                            if (ignoredNonOwnerL0Packed(pk)) return;
                            if ((oldF == 0) != (newF == 0)) scratchChangedPacked.add(pk);
                            else scratchFlagUpdatedPacked.add(pk);
                        },
                        (key, oldF, newF) -> {
                            if (ignoredNonOwnerL0(key)) return;
                            if ((oldF == 0) != (newF == 0)) markChangedOverflow(key);
                            else markFlagUpdatedOverflow(key);
                        });
            }
            if (diskSet != known) {
                diskSet.changesFrom(known,
                        (pk, present) -> { if (!ignoredNonOwnerL0Packed(pk)) scratchChangedPacked.add(pk); },
                        (key, present) -> { if (!ignoredNonOwnerL0(key)) markChangedOverflow(key); });
            }
            Map<LodNodeKey, List<Integer>> partChanges;
            if (owners == sceneOwners) {
                partChanges = Map.of();
            } else {
                partChanges = new Object2ObjectOpenHashMap<>();
                owners.changesFrom(sceneOwners, (key, value) -> {
                    if (!ignoredNonOwnerL0(key)) partChanges.put(key, value == null ? List.of() : value);
                });
            }
            var result = apply(resident, empty, diskSet, partChanges);
            sceneOwners = owners;
            return result;
        }

        Changes update(Set<LodNodeKey> resident, Set<LodNodeKey> disk, List<LodNodeKey> partNodes) {
            return update(resident, disk, partNodes, true, true, true);
        }

        Changes update(Set<LodNodeKey> resident, Set<LodNodeKey> disk, List<LodNodeKey> partNodes,
                       boolean readyChanged, boolean diskChanged, boolean partsChanged) {
            readyChanged = readyChanged && ready != resident;
            PersistentKeySet diskSet = diskChanged ? PersistentKeySet.copyOf(disk) : known;
            diskChanged = diskChanged && known != diskSet;
            clearScratch();

            if (readyChanged) {
                for (var key : ready) {
                    if (!resident.contains(key)) recordChangedKey(key);
                }
                for (var key : resident) {
                    if (!ready.contains(key)) recordChangedKey(key);
                }
                syncReadyMirror(resident);
            }
            if (diskChanged) {
                diskSet.changesFrom(known,
                        (pk, present) -> { if (!ignoredNonOwnerL0Packed(pk)) scratchChangedPacked.add(pk); },
                        (key, present) -> { if (!ignoredNonOwnerL0(key)) markChangedOverflow(key); });
            }
            Map<LodNodeKey, List<Integer>> grouped = new Object2ObjectOpenHashMap<>();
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
            return apply(resident, emptyReady, diskSet, grouped);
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

        private void recordChangedKey(LodNodeKey key) {
            long pk = key.packed();
            if (pk != LodNodeKey.UNPACKED) {
                if (!ignoredNonOwnerL0Packed(pk)) scratchChangedPacked.add(pk);
            } else if (!ignoredNonOwnerL0(key)) {
                markChangedOverflow(key);
            }
        }

        private static void clearScratchSet(LongLinkedOpenHashSet set, int baseCap) {
            if (set.isEmpty()) return;
            int prev = set.size();
            if (prev <= 32) {
                while (!set.isEmpty()) set.removeFirstLong();
                return;
            }
            set.clear();
            if (prev > baseCap * 4) set.trim(baseCap);
        }

        private static void clearScratchMap(Long2IntLinkedOpenHashMap map, int baseCap) {
            if (map.isEmpty()) return;
            int prev = map.size();
            if (prev <= 32) {
                while (!map.isEmpty()) map.removeFirstInt();
                return;
            }
            map.clear();
            if (prev > baseCap * 4) map.trim(baseCap);
        }

        private static void clearScratchList(LongArrayList list, int baseCap) {
            int prev = list.size();
            if (prev > 0) list.clear();
            if (prev > 4096) list.trim(baseCap);
        }

        private void clearScratch() {
            clearScratchSet(scratchChangedPacked, 256);
            clearScratchSet(scratchFlagUpdatedPacked, 64);
            clearScratchSet(scratchAffectedPacked, 512);
            clearScratchMap(scratchRefsPacked, 512);
            clearScratchMap(scratchCoveragePacked, 256);
            clearScratchList(scratchCovAddedPacked, 256);
            clearScratchList(scratchCovRemovedPacked, 256);
            clearScratchList(scratchToCreatePacked, 1024);
            if (scratchChangedOverflow != null && !scratchChangedOverflow.isEmpty()) scratchChangedOverflow.clear();
            if (scratchFlagUpdatedOverflow != null && !scratchFlagUpdatedOverflow.isEmpty()) scratchFlagUpdatedOverflow.clear();
            if (scratchAffectedOverflow != null && !scratchAffectedOverflow.isEmpty()) scratchAffectedOverflow.clear();
            if (scratchRefsOverflow != null && !scratchRefsOverflow.isEmpty()) scratchRefsOverflow.clear();
            if (scratchCoverageOverflow != null && !scratchCoverageOverflow.isEmpty()) scratchCoverageOverflow.clear();
        }

        private void markChangedOverflow(LodNodeKey key) {
            if (scratchChangedOverflow == null) scratchChangedOverflow = new ObjectOpenHashSet<>(4);
            scratchChangedOverflow.add(key);
        }

        private void markFlagUpdatedOverflow(LodNodeKey key) {
            if (scratchFlagUpdatedOverflow == null) scratchFlagUpdatedOverflow = new ObjectOpenHashSet<>(4);
            scratchFlagUpdatedOverflow.add(key);
        }

        private void markAffectedOverflow(LodNodeKey key) {
            if (scratchAffectedOverflow == null) scratchAffectedOverflow = new ObjectOpenHashSet<>(4);
            scratchAffectedOverflow.add(key);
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

        private void markAffectedKey(LodNodeKey key) {
            long pk = key.packed();
            if (pk != LodNodeKey.UNPACKED) scratchAffectedPacked.add(pk);
            else markAffectedOverflow(key);
        }

        private void updateParentChildLink(int childId, long childPk, LodNodeKey childFallback, boolean link) {
            int level = childPk != LodNodeKey.UNPACKED ? LodNodeKey.unpackLevel(childPk) : childFallback.level();
            if (level >= ROOT_LEVEL) return;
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
            int slotIdx = pid * 8 + oct;
            int cur = slotChildren[slotIdx];
            if (link ? (cur != childId) : (cur == childId)) {
                slotChildren[slotIdx] = link ? childId : -1;
                slotMeta[pid] |= META_CHILDREN_DIRTY;
                if (parentPk != LodNodeKey.UNPACKED) scratchAffectedPacked.add(parentPk);
                else markAffectedOverflow(parentObj);
            }
        }

        private void addCovDeltaOverflow(LodNodeKey key, int delta) {
            if (scratchCoverageOverflow == null) {
                scratchCoverageOverflow = new Object2IntOpenHashMap<>(4);
                scratchCoverageOverflow.defaultReturnValue(0);
            }
            int next = scratchCoverageOverflow.getInt(key) + delta;
            if (next == 0) scratchCoverageOverflow.removeInt(key);
            else scratchCoverageOverflow.put(key, next);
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
                              Map<LodNodeKey, List<Integer>> grouped) {
            try {
            if (scratchChangedPacked.isEmpty() && scratchFlagUpdatedPacked.isEmpty() && grouped.isEmpty()
                    && (scratchChangedOverflow == null || scratchChangedOverflow.isEmpty())
                    && (scratchFlagUpdatedOverflow == null || scratchFlagUpdatedOverflow.isEmpty())) {
                this.ready = nextReady instanceof SceneSet<?> ? nextReady : Set.copyOf(nextReady);
                this.emptyReady = nextEmpty;
                this.known = nextDisk;
                return new Changes(new BitSet(), new BitSet(), new BitSet());
            }
            for (LongIterator it = scratchChangedPacked.iterator(); it.hasNext(); ) {
                long pk = it.nextLong();
                if (ignoredNonOwnerL0Packed(pk)) continue;
                int id = idByPacked.get(pk);
                boolean wasReady = id >= 0 && (slotMeta[id] & META_READY) != 0;
                boolean wasOnDisk = id >= 0 && (slotMeta[id] & META_ON_DISK) != 0;
                byte ef = nextEmpty.getPacked(pk);
                boolean isEmpty = ef != 0;
                boolean isReady = readyPacked.contains(pk) || isEmpty;
                boolean isOnDisk = nextDisk.containsPacked(pk);
                boolean isTerminal = isEmpty || terminalEmptyPacked.contains(pk);
                boolean isUnderlay = PersistentEmptyMap.isUnderlay(ef) || underlayPacked.contains(pk);
                if (id >= 0) {
                    int m = slotMeta[id] & ~(META_READY | META_ON_DISK | META_TERMINAL_EMPTY | META_UNDERLAY);
                    if (isReady) m |= META_READY;
                    if (isOnDisk) m |= META_ON_DISK;
                    if (isTerminal) m |= META_TERMINAL_EMPTY;
                    if (isUnderlay) m |= META_UNDERLAY;
                    slotMeta[id] = (byte) m;
                }
                if (wasReady != isReady) {
                    pathDeltaPacked(scratchCoveragePacked, pk, isReady ? 1 : -1);
                    if (isReady) scratchCovAddedPacked.add(pk);
                    else scratchCovRemovedPacked.add(pk);
                }
                boolean before = wasReady || wasOnDisk;
                boolean after = isReady || isOnDisk;
                if (before != after) {
                    pathDeltaPacked(scratchRefsPacked, pk, after ? 1 : -1);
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
                    boolean isReady = (readyOverflow != null && readyOverflow.contains(key)) || isEmpty;
                    boolean isOnDisk = nextDisk.contains(key);
                    boolean isTerminal = isEmpty || containsTerminalOverflow(key);
                    boolean isUnderlay = PersistentEmptyMap.isUnderlay(ef) || containsUnderlayOverflow(key);
                    if (id >= 0) {
                        int m = slotMeta[id] & ~(META_READY | META_ON_DISK | META_TERMINAL_EMPTY | META_UNDERLAY);
                        if (isReady) m |= META_READY;
                        if (isOnDisk) m |= META_ON_DISK;
                        if (isTerminal) m |= META_TERMINAL_EMPTY;
                        if (isUnderlay) m |= META_UNDERLAY;
                        slotMeta[id] = (byte) m;
                    }
                    if (wasReady != isReady) {
                        pathDeltaMixed(false, key, isReady ? 1 : -1);
                        coverageProof.set(key, isReady, this::markAffectedKey);
                    }
                    boolean before = wasReady || wasOnDisk;
                    boolean after = isReady || isOnDisk;
                    if (before != after) {
                        pathDeltaMixed(true, key, after ? 1 : -1);
                    }
                }
            }

            for (LongIterator it = scratchFlagUpdatedPacked.iterator(); it.hasNext(); ) {
                long pk = it.nextLong();
                int id = idByPacked.get(pk);
                if (id >= 0) {
                    byte ef = nextEmpty.getPacked(pk);
                    int m = slotMeta[id] & ~(META_TERMINAL_EMPTY | META_UNDERLAY);
                    if (ef != 0 || terminalEmptyPacked.contains(pk)) m |= META_TERMINAL_EMPTY;
                    if (PersistentEmptyMap.isUnderlay(ef) || underlayPacked.contains(pk)) m |= META_UNDERLAY;
                    slotMeta[id] = (byte) m;
                }
            }
            if (scratchFlagUpdatedOverflow != null && !scratchFlagUpdatedOverflow.isEmpty()) {
                for (var key : scratchFlagUpdatedOverflow) {
                    int id = idOverflow(key);
                    if (id >= 0) {
                        byte ef = nextEmpty.get(key);
                        int m = slotMeta[id] & ~(META_TERMINAL_EMPTY | META_UNDERLAY);
                        if (ef != 0 || containsTerminalOverflow(key)) m |= META_TERMINAL_EMPTY;
                        if (PersistentEmptyMap.isUnderlay(ef) || containsUnderlayOverflow(key)) m |= META_UNDERLAY;
                        slotMeta[id] = (byte) m;
                    }
                }
            }

            int nextSize = nodeCount;
            for (var it = scratchRefsPacked.long2IntEntrySet().fastIterator(); it.hasNext(); ) {
                var e = it.next();
                int id = idByPacked.get(e.getLongKey());
                int before = id < 0 ? 0 : slotRefs[id];
                int after = before + e.getIntValue();
                if (before == 0 && after > 0) nextSize++;
                else if (before > 0 && after == 0) nextSize--;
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

            for (int i = 0, n = scratchCovAddedPacked.size(); i < n; i++) {
                coverageProof.setPacked(scratchCovAddedPacked.getLong(i), true, scratchAffectedPacked::add);
            }
            for (int i = 0, n = scratchCovRemovedPacked.size(); i < n; i++) {
                coverageProof.setPacked(scratchCovRemovedPacked.getLong(i), false, scratchAffectedPacked::add);
            }

            Changes changes = new Changes(new BitSet(), new BitSet(), new BitSet());

            for (LongIterator it = scratchChangedPacked.iterator(); it.hasNext(); ) scratchAffectedPacked.add(it.nextLong());
            for (LongIterator it = scratchFlagUpdatedPacked.iterator(); it.hasNext(); ) scratchAffectedPacked.add(it.nextLong());
            if (scratchChangedOverflow != null) for (var k : scratchChangedOverflow) markAffectedOverflow(k);
            if (scratchFlagUpdatedOverflow != null) for (var k : scratchFlagUpdatedOverflow) markAffectedOverflow(k);

            // Remove first so an equally sized replacement forest needs no transient growth.
            for (var it = scratchRefsPacked.long2IntEntrySet().fastIterator(); it.hasNext(); ) {
                var e = it.next();
                long pk = e.getLongKey();
                int id = idByPacked.get(pk);
                if (id >= 0 && slotRefs[id] + e.getIntValue() == 0) {
                    freeSlot(id, pk, null, changes);
                }
            }
            if (scratchRefsOverflow != null && !scratchRefsOverflow.isEmpty()) {
                for (var it = scratchRefsOverflow.object2IntEntrySet().fastIterator(); it.hasNext(); ) {
                    var e = it.next();
                    LodNodeKey key = e.getKey();
                    int id = idOverflow(key);
                    if (id >= 0 && slotRefs[id] + e.getIntValue() == 0) {
                        freeSlot(id, LodNodeKey.UNPACKED, key, changes);
                    }
                }
            }

            ArrayList<LodNodeKey> toCreateOverflow = null;
            for (var it = scratchRefsPacked.long2IntEntrySet().fastIterator(); it.hasNext(); ) {
                var e = it.next();
                long pk = e.getLongKey();
                int delta = e.getIntValue();
                int id = idByPacked.get(pk);
                if (id >= 0) slotRefs[id] += delta;
                else if (delta > 0) scratchToCreatePacked.add(pk);
            }
            if (scratchRefsOverflow != null && !scratchRefsOverflow.isEmpty()) {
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

            if (!scratchToCreatePacked.isEmpty()) {
                long[] createArr = scratchToCreatePacked.elements();
                int n = scratchToCreatePacked.size();
                if (n > 1) LongArrays.quickSort(createArr, 0, n, PACKED_ORDER);
                for (int i = 0; i < n; i++) {
                    long pk = createArr[i];
                    int id = allocateSlotId();
                    idByPacked.put(pk, id);
                    slotPacked[id] = pk;
                    byte ef = nextEmpty.getPacked(pk);
                    boolean isReady = readyPacked.contains(pk) || ef != 0;
                    boolean isOnDisk = nextDisk.containsPacked(pk);
                    boolean isTerminal = ef != 0 || terminalEmptyPacked.contains(pk);
                    boolean isUnderlay = PersistentEmptyMap.isUnderlay(ef) || underlayPacked.contains(pk);
                    int meta = META_OCCUPIED
                            | (isReady ? META_READY : 0)
                            | (isOnDisk ? META_ON_DISK : 0)
                            | (isTerminal ? META_TERMINAL_EMPTY : 0)
                            | (isUnderlay ? META_UNDERLAY : 0);
                    slotMeta[id] = (byte) meta;
                    slotRefs[id] = scratchRefsPacked.get(pk);
                    scratchAffectedPacked.add(pk);
                    updateParentChildLink(id, pk, null, true);
                    if (LodNodeKey.unpackLevel(pk) == ROOT_LEVEL) {
                        rootPositions.put(id, roots.size());
                        changes.roots.set(roots.size());
                        roots.add(id);
                    }
                }
            }
            if (toCreateOverflow != null) {
                if (toCreateOverflow.size() > 1) toCreateOverflow.sort(ORDER);
                for (int i = 0, n = toCreateOverflow.size(); i < n; i++) {
                    LodNodeKey key = toCreateOverflow.get(i);
                    int id = allocateSlotId();
                    if (idByUnpacked == null) {
                        idByUnpacked = new Object2IntOpenHashMap<>(4);
                        idByUnpacked.defaultReturnValue(-1);
                    }
                    idByUnpacked.put(key, id);
                    if (slotUnpacked == null) slotUnpacked = new LodNodeKey[slotPacked.length];
                    slotPacked[id] = LodNodeKey.UNPACKED;
                    slotUnpacked[id] = key;
                    byte ef = nextEmpty.get(key);
                    boolean isReady = (readyOverflow != null && readyOverflow.contains(key)) || ef != 0;
                    boolean isOnDisk = nextDisk.contains(key);
                    boolean isTerminal = ef != 0 || containsTerminalOverflow(key);
                    boolean isUnderlay = PersistentEmptyMap.isUnderlay(ef) || containsUnderlayOverflow(key);
                    int meta = META_OCCUPIED
                            | (isReady ? META_READY : 0)
                            | (isOnDisk ? META_ON_DISK : 0)
                            | (isTerminal ? META_TERMINAL_EMPTY : 0)
                            | (isUnderlay ? META_UNDERLAY : 0);
                    slotMeta[id] = (byte) meta;
                    slotRefs[id] = scratchRefsOverflow.getInt(key);
                    markAffectedOverflow(key);
                    updateParentChildLink(id, LodNodeKey.UNPACKED, key, true);
                    if (key.level() == ROOT_LEVEL) {
                        rootPositions.put(id, roots.size());
                        changes.roots.set(roots.size());
                        roots.add(id);
                    }
                }
            }

            while (nodeSpan > 0 && (slotMeta[nodeSpan - 1] & META_OCCUPIED) == 0) {
                freeIdBits.clear(--nodeSpan);
            }

            for (var it = scratchCoveragePacked.long2IntEntrySet().fastIterator(); it.hasNext(); ) {
                var e = it.next();
                long pk = e.getLongKey();
                int id = idByPacked.get(pk);
                if (id >= 0) {
                    int before = slotCoverage[id];
                    int after = before + e.getIntValue();
                    slotCoverage[id] = after;
                    if ((before == 0) != (after == 0)) scratchAffectedPacked.add(pk);
                }
            }
            if (scratchCoverageOverflow != null && !scratchCoverageOverflow.isEmpty()) {
                for (var it = scratchCoverageOverflow.object2IntEntrySet().fastIterator(); it.hasNext(); ) {
                    var e = it.next();
                    LodNodeKey k = e.getKey();
                    int id = idOverflow(k);
                    if (id >= 0) {
                        int before = slotCoverage[id];
                        int after = before + e.getIntValue();
                        slotCoverage[id] = after;
                        if ((before == 0) != (after == 0)) markAffectedOverflow(k);
                    }
                }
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
                if (ownerPk != LodNodeKey.UNPACKED) scratchAffectedPacked.add(ownerPk);
                else markAffectedOverflow(owner);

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
                if (nextCount == 0) slotBounds[id] = 0;
            }

            this.ready = nextReady instanceof SceneSet<?> ? nextReady : Set.copyOf(nextReady);
            this.emptyReady = nextEmpty;
            this.known = nextDisk;

            for (LongIterator it = scratchAffectedPacked.iterator(); it.hasNext(); ) {
                long pk = it.nextLong();
                int id = idByPacked.get(pk);
                if (id >= 0) updateSlotRecordPacked(id, pk, changes.nodes);
            }
            if (scratchAffectedOverflow != null && !scratchAffectedOverflow.isEmpty()) {
                for (var key : scratchAffectedOverflow) {
                    int id = idOverflow(key);
                    if (id >= 0) updateSlotRecordOverflow(id, key, changes.nodes);
                }
            }
            return changes;
            } finally {
                clearScratch();
            }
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
            slotRefs[id] = 0;
            slotCoverage[id] = 0;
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
            nodeCount--;
            changes.nodes.set(id);
        }

        private int allocateSlotId() {
            int free = freeIdBits.nextSetBit(0);
            int id;
            if (free >= 0) {
                freeIdBits.clear(free);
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

        private int computeChildrenMask(int id, int level) {
            if (level <= 0) return 0;
            int childBase = id * 8;
            if (ownerOnlyL0 && level == 1) {
                int cid = slotChildren[childBase];
                return (cid >= 0 && (slotMeta[cid] & META_READY) != 0) ? 0xFF : 0;
            }
            int mask = 0;
            for (int i = 0; i < 8; i++) {
                int cid = slotChildren[childBase + i];
                if (cid < 0) continue;
                if ((slotMeta[cid] & META_READY) != 0) {
                    mask |= 1 << i;
                } else if (level > 1) {
                    long cp = slotPacked[cid];
                    boolean desc = cp != LodNodeKey.UNPACKED
                            ? coverageProof.descendantsCoverPacked(cp)
                            : coverageProof.descendantsCover(slotUnpacked[cid]);
                    if (desc) mask |= 1 << i;
                }
            }
            return mask;
        }

        private void updateSlotRecordPacked(int id, long pk, BitSet dirtyNodes) {
            int level = LodNodeKey.unpackLevel(pk);
            boolean recordChanged = (slotMeta[id] & (META_HAS_RECORD | META_CHILDREN_DIRTY)) != META_HAS_RECORD;
            int mask = computeChildrenMask(id, level);
            boolean groupOwner = dev.farfield.lod.MeshGroups.isOwnerPacked(pk)
                    || (ownerOnlyL0 && level == 0 && (pk & ((1L << 50) | (1L << 25) | 1L)) == 0L);
            finalizeSlotRecord(id, groupOwner, mask, recordChanged, dirtyNodes);
        }

        private void updateSlotRecordOverflow(int id, LodNodeKey key, BitSet dirtyNodes) {
            boolean recordChanged = (slotMeta[id] & (META_HAS_RECORD | META_CHILDREN_DIRTY)) != META_HAS_RECORD;
            int mask = computeChildrenMask(id, key.level());
            boolean groupOwner = dev.farfield.lod.MeshGroups.isOwner(key)
                    || (ownerOnlyL0 && key.level() == 0 && (key.x() & 1) == 0 && (key.y() & 1) == 0 && (key.z() & 1) == 0);
            finalizeSlotRecord(id, groupOwner, mask, recordChanged, dirtyNodes);
        }

        private void finalizeSlotRecord(int id, boolean groupOwner, int mask, boolean recordChanged, BitSet dirtyNodes) {
            byte rawMeta = slotMeta[id];
            byte m = (byte) (rawMeta & ~META_CHILDREN_DIRTY);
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
                slotMeta[id] = (byte) (m | META_HAS_RECORD);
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
                boolean flag = present || (pk != LodNodeKey.UNPACKED ? emptyReady.containsPacked(pk) : emptyReady.contains(key));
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
                boolean flag = present || PersistentEmptyMap.isUnderlay(pk != LodNodeKey.UNPACKED ? emptyReady.getPacked(pk) : emptyReady.get(key));
                if (flag) slotMeta[id] |= META_UNDERLAY;
                else slotMeta[id] &= ~META_UNDERLAY;
                slotOutFlags[id] = (slotOutFlags[id] & ~UNDERLAY) | (flag ? UNDERLAY : 0);
                if (slotCachedNode != null) slotCachedNode[id] = null;
                changes.nodes().set(id);
            });
            underlayKeys = next;
        }

        private static void pathDeltaPacked(Long2IntLinkedOpenHashMap into, long cur, int delta) {
            int level = LodNodeKey.unpackLevel(cur);
            if (level > ROOT_LEVEL) throw new IllegalArgumentException("Unsupported GPU hierarchy level");
            while (true) {
                into.addTo(cur, delta);
                if (level == ROOT_LEVEL) break;
                cur = LodNodeKey.parentPacked(cur);
                level++;
            }
        }

        private void pathDeltaMixed(boolean refs, LodNodeKey key, int delta) {
            if (key.level() > ROOT_LEVEL) throw new IllegalArgumentException("Unsupported GPU hierarchy level");
            while (true) {
                long pk = key.packed();
                if (pk != LodNodeKey.UNPACKED) {
                    pathDeltaPacked(refs ? scratchRefsPacked : scratchCoveragePacked, pk, delta);
                    return;
                }
                if (refs) addRefDeltaOverflow(key, delta);
                else addCovDeltaOverflow(key, delta);
                if (key.level() == ROOT_LEVEL) break;
                key = key.parent();
            }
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
            if (id < 0 || id >= nodeSpan || (slotMeta[id] & META_OCCUPIED) == 0) {
                submitted.keyPacked(id, LodNodeKey.UNPACKED, null);
                submitted.receipt(id, null);
                Arrays.fill(dstNodes, at, at + 16, 0);
                return false;
            }
            long pk = slotPacked[id];
            LodNodeKey fallback = pk == LodNodeKey.UNPACKED && slotUnpacked != null ? slotUnpacked[id] : null;
            submitted.keyPacked(id, pk, fallback);
            int pc = slotOutPartCount[id];
            if (pc == 0) submitted.receipt(id, null);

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
