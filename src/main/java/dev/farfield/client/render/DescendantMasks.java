package dev.farfield.client.render;

import dev.farfield.lod.hierarchy.LodNodeKey;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import java.util.*;

/** Owner-thread sparse index. Each column stores native readiness then a separate 128-bit descendant plane. */
final class DescendantMasks {
    /** GPU publication membership is independent of the composition index used by the CPU fallback. */
    static final class Changes {
        private SceneSet<LodNodeKey> ready=SceneSet.empty();
        private final LongOpenHashSet readyPacked = new LongOpenHashSet();
        private Set<LodNodeKey> readyOverflow;
        private PersistentEmptyMap emptyReady=PersistentEmptyMap.EMPTY;
        private final LongArrayList changedPackedScratch = new LongArrayList(256);
        private final ArrayList<LodNodeKey> changedOverflowScratch = new ArrayList<>();

        void replace(SceneSet<LodNodeKey> next,java.util.function.Consumer<LodNodeKey> changed){
            replace(next,PersistentEmptyMap.EMPTY,changed);
        }

        void replace(SceneSet<LodNodeKey> next,PersistentEmptyMap nextEmpty,java.util.function.Consumer<LodNodeKey> changed){
            PersistentEmptyMap effectiveEmpty=nextEmpty==null?PersistentEmptyMap.EMPTY:nextEmpty;
            if(next==ready&&effectiveEmpty==emptyReady)return;
            if(next!=ready){
                changedPackedScratch.clear();
                changedOverflowScratch.clear();
                next.changesFrom(ready,(key,present)->{
                    long pk = key.packed();
                    if (pk != LodNodeKey.UNPACKED) {
                        if (present) readyPacked.add(pk);
                        else readyPacked.remove(pk);
                        changedPackedScratch.add(pk);
                    } else {
                        if (present) {
                            if (readyOverflow == null) readyOverflow = new HashSet<>(4);
                            readyOverflow.add(key);
                        } else if (readyOverflow != null) {
                            readyOverflow.remove(key);
                        }
                        changedOverflowScratch.add(key);
                    }
                });
                for (int i = 0, n = changedPackedScratch.size(); i < n; i++) {
                    notifyNearestAncestorPacked(changedPackedScratch.getLong(i), readyPacked, readyOverflow, effectiveEmpty, changed);
                }
                for (int i = 0, n = changedOverflowScratch.size(); i < n; i++) {
                    notifyNearestAncestor(changedOverflowScratch.get(i), readyPacked, readyOverflow, effectiveEmpty, changed);
                }
                int packedPrev = changedPackedScratch.size();
                changedPackedScratch.clear();
                if (packedPrev > 4096) changedPackedScratch.trim(256);
                int overflowPrev = changedOverflowScratch.size();
                changedOverflowScratch.clear();
                if (overflowPrev > 256) changedOverflowScratch.trimToSize();
            }
            if(effectiveEmpty!=emptyReady){
                effectiveEmpty.changesFrom(emptyReady,
                        (pk,oldF,newF)->{
                            if((oldF==0)!=(newF==0))notifyNearestAncestorPacked(pk,readyPacked,readyOverflow,effectiveEmpty,changed);
                        },
                        (key,oldF,newF)->{
                            if((oldF==0)!=(newF==0))notifyNearestAncestor(key,readyPacked,readyOverflow,effectiveEmpty,changed);
                        });
            }
            ready=next;
            emptyReady=effectiveEmpty;
        }

        private static void notifyNearestAncestorPacked(long packed,LongOpenHashSet readyPacked,Set<LodNodeKey> readyOverflow,
                                                        PersistentEmptyMap empty,java.util.function.Consumer<LodNodeKey> changed){
            if(changed==null)return;
            notifyNearestAncestorPackedKey(packed,packed,false,readyPacked,readyOverflow,null,empty,
                    (ap,childPk,added)->changed.accept(LodNodeKey.unpack(ap)),changed);
        }

        private static void notifyNearestAncestorPackedKey(long packed,long childPacked,boolean added,
                                                           LongOpenHashSet readyPacked,Set<LodNodeKey> readyOverflow,
                                                           LongOpenHashSet emptyPacked,
                                                           PersistentEmptyMap empty,PackedDeltaConsumer packedChanged,
                                                           java.util.function.Consumer<LodNodeKey> overflowChanged){
            long ap = packed;
            int level = LodNodeKey.unpackLevel(ap);
            while (level < GpuHierarchy.ROOT_LEVEL) {
                long next = LodNodeKey.parentPacked(ap);
                if (next == LodNodeKey.UNPACKED) {
                    notifyNearestAncestorKey(LodNodeKey.unpack(ap),false,added,readyPacked,readyOverflow,emptyPacked,empty,packedChanged,overflowChanged);
                    return;
                }
                ap = next;
                level++;
                if (readyPacked.contains(ap)
                        || (emptyPacked != null ? emptyPacked.contains(ap) : empty.containsPacked(ap))
                        || (readyOverflow != null && !readyOverflow.isEmpty() && readyOverflow.contains(LodNodeKey.unpack(ap)))) {
                    if (childPacked != LodNodeKey.UNPACKED && packedChanged != null) packedChanged.accept(ap, childPacked, added);
                    else if (overflowChanged != null) overflowChanged.accept(LodNodeKey.unpack(ap));
                    break;
                }
            }
        }

        private static void notifyNearestAncestor(LodNodeKey key,LongOpenHashSet readyPacked,Set<LodNodeKey> readyOverflow,
                                                  PersistentEmptyMap empty,java.util.function.Consumer<LodNodeKey> changed){
            if(changed==null)return;
            notifyNearestAncestorKey(key,true,false,readyPacked,readyOverflow,null,empty,
                    (ap,childPk,added)->changed.accept(LodNodeKey.unpack(ap)),changed);
        }

        private static void notifyNearestAncestorKey(LodNodeKey key,boolean allowPackedSelf,boolean added,
                                                     LongOpenHashSet readyPacked,Set<LodNodeKey> readyOverflow,
                                                     LongOpenHashSet emptyPacked,
                                                     PersistentEmptyMap empty,PackedDeltaConsumer packedChanged,
                                                     java.util.function.Consumer<LodNodeKey> overflowChanged){
            long packed = allowPackedSelf ? key.packed() : LodNodeKey.UNPACKED;
            if (packed != LodNodeKey.UNPACKED) {
                notifyNearestAncestorPackedKey(packed, packed, added, readyPacked, readyOverflow, emptyPacked, empty, packedChanged, overflowChanged);
                return;
            }
            for(var ancestor=key;ancestor.level()<GpuHierarchy.ROOT_LEVEL;){
                ancestor=ancestor.parent();
                long ap = ancestor.packed();
                if (ap != LodNodeKey.UNPACKED) {
                    if ((emptyPacked != null ? emptyPacked.contains(ap) : empty.containsPacked(ap)) || readyPacked.contains(ap)
                            || (readyOverflow != null && !readyOverflow.isEmpty() && readyOverflow.contains(ancestor))) {
                        if (overflowChanged != null) overflowChanged.accept(ancestor);
                        break;
                    }
                    notifyNearestAncestorPackedKey(ap, LodNodeKey.UNPACKED, added, readyPacked, readyOverflow, emptyPacked, empty, packedChanged, overflowChanged);
                    break;
                }
                if(empty.contains(ancestor)||(readyOverflow!=null&&readyOverflow.contains(ancestor))){
                    if (overflowChanged != null) overflowChanged.accept(ancestor);
                    break;
                }
            }
        }

        void clear(){ready=SceneSet.empty();readyPacked.clear();if(readyOverflow!=null)readyOverflow.clear();emptyReady=PersistentEmptyMap.EMPTY;}
    }

    @FunctionalInterface
    interface PackedDeltaConsumer {
        void accept(long ancestorPacked, long childPacked, boolean added);
    }

    static final int[] EMPTY_MASKS=new int[0];

    private final boolean ownerOnlyL0;
    private int[] scratchMasks=EMPTY_MASKS;
    private Set<LodNodeKey> ready=Set.of();
    private final LongOpenHashSet readyPacked = new LongOpenHashSet(16384);
    private Set<LodNodeKey> readyOverflow;
    private final LongArrayList changedAddedPackedScratch = new LongArrayList(256);
    private final LongArrayList changedRemovedPackedScratch = new LongArrayList(256);
    private final ArrayList<LodNodeKey> changedAddedOverflowScratch = new ArrayList<>();
    private final ArrayList<LodNodeKey> changedRemovedOverflowScratch = new ArrayList<>();
    private final ArrayList<LodNodeKey> emptyAddedOverflowScratch = new ArrayList<>();
    private final ArrayList<LodNodeKey> emptyRemovedOverflowScratch = new ArrayList<>();
    private PersistentEmptyMap emptyReady=PersistentEmptyMap.EMPTY;
    // Unified packed octree occupancy: bits 0..7 any ready/empty descendant, bits 8..15 direct child, bits 16..23 full child subtree.
    private final it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap childMasks=new it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap(65536);
    private final LongOpenHashSet emptyPacked=new LongOpenHashSet(65536);
    private Set<LodNodeKey> emptyOverflow;
    private boolean lastComposeHadDescendants;

    DescendantMasks(){
        this(GpuHierarchy.Persistent.defaultOwnerOnlyL0());
    }

    DescendantMasks(boolean ownerOnlyL0){
        this.ownerOnlyL0=ownerOnlyL0;
        childMasks.defaultReturnValue(0);
    }

    boolean lastComposeHadDescendants() {
        return lastComposeHadDescendants;
    }

    void replace(Set<LodNodeKey> next){
        replace(next,PersistentEmptyMap.EMPTY);
    }

    void replace(Set<LodNodeKey> next,PersistentEmptyMap nextEmpty){
        PersistentEmptyMap effectiveEmpty=nextEmpty==null?PersistentEmptyMap.EMPTY:nextEmpty;
        if(next==ready&&effectiveEmpty==emptyReady)return;
        if(next!=ready){
            if(next instanceof SceneSet<LodNodeKey> n&&ready instanceof SceneSet<LodNodeKey> old)n.changesFrom(old,this::set);
            else {for(var k:ready)if(!next.contains(k))set(k,false);for(var k:next)if(!ready.contains(k))set(k,true);}
            ready=next;
        }
        if(effectiveEmpty!=emptyReady){
            PersistentEmptyMap prev=emptyReady;
            emptyReady=effectiveEmpty;
            effectiveEmpty.changesFrom(prev,
                    (pk,oldF,newF)->{
                        boolean before=oldF!=0,after=newF!=0;
                        if(before!=after)setEmptyPacked(pk,after);
                    },
                    (key,oldF,newF)->{
                        boolean before=oldF!=0,after=newF!=0;
                        if(before!=after){
                            if(after){if(emptyOverflow==null)emptyOverflow=new HashSet<>(4);emptyOverflow.add(key);}
                            else if(emptyOverflow!=null)emptyOverflow.remove(key);
                        }
                    });
        }
    }

    /** Updates descendant composition state and notifies nearest ready ancestor in one diff pass. */
    void replaceAndNotify(SceneSet<LodNodeKey> next,PersistentEmptyMap nextEmpty,java.util.function.Consumer<LodNodeKey> changed){
        replaceAndNotifyPacked(next, nextEmpty,
                changed == null ? null : ap -> changed.accept(LodNodeKey.unpack(ap)),
                changed);
    }

    /** Updates descendant composition state, delivering packed ancestor notifications without unpacking unless needed. */
    void replaceAndNotifyPacked(SceneSet<LodNodeKey> next,PersistentEmptyMap nextEmpty,
                                java.util.function.LongConsumer packedChanged,
                                java.util.function.Consumer<LodNodeKey> overflowChanged){
        replaceAndNotifyPackedDelta(next, nextEmpty,
                packedChanged == null ? null : (ap, childPk, added) -> packedChanged.accept(ap),
                overflowChanged);
    }

    /** Updates descendant composition state, delivering ancestor, child, and add/remove polarity for incremental masking. */
    void replaceAndNotifyPackedDelta(SceneSet<LodNodeKey> next,PersistentEmptyMap nextEmpty,
                                     PackedDeltaConsumer packedChanged,
                                     java.util.function.Consumer<LodNodeKey> overflowChanged){
        PersistentEmptyMap effectiveEmpty=nextEmpty==null?PersistentEmptyMap.EMPTY:nextEmpty;
        if(next==ready&&effectiveEmpty==emptyReady)return;
        boolean notify = packedChanged != null || overflowChanged != null;
        if(notify){
            changedAddedPackedScratch.clear();
            changedRemovedPackedScratch.clear();
            changedAddedOverflowScratch.clear();
            changedRemovedOverflowScratch.clear();
            emptyAddedOverflowScratch.clear();
            emptyRemovedOverflowScratch.clear();
        }
        if(next!=ready){
            if(ready instanceof SceneSet<LodNodeKey> old){
                next.changesFrom(old,(key,present)->{
                    set(key,present);
                    if (notify) {
                        long pk=key.packed();
                        if(pk!=LodNodeKey.UNPACKED){
                            if(present)changedAddedPackedScratch.add(pk);
                            else changedRemovedPackedScratch.add(pk);
                        }else{
                            if(present)changedAddedOverflowScratch.add(key);
                            else changedRemovedOverflowScratch.add(key);
                        }
                    }
                });
            }else{
                for(var k:ready)if(!next.contains(k)){
                    set(k,false);
                    if (notify) {
                        long pk=k.packed();
                        if(pk!=LodNodeKey.UNPACKED)changedRemovedPackedScratch.add(pk);
                        else changedRemovedOverflowScratch.add(k);
                    }
                }
                for(var k:next)if(!ready.contains(k)){
                    set(k,true);
                    if (notify) {
                        long pk=k.packed();
                        if(pk!=LodNodeKey.UNPACKED)changedAddedPackedScratch.add(pk);
                        else changedAddedOverflowScratch.add(k);
                    }
                }
            }
            ready=next;
        }
        if(effectiveEmpty!=emptyReady){
            PersistentEmptyMap prev=emptyReady;
            emptyReady=effectiveEmpty;
            effectiveEmpty.changesFrom(prev,
                    (pk,oldF,newF)->{
                        boolean before=oldF!=0,after=newF!=0;
                        if(before!=after){
                            setEmptyPacked(pk,after);
                            if(notify){
                                if(after)changedAddedPackedScratch.add(pk);
                                else changedRemovedPackedScratch.add(pk);
                            }
                        }
                    },
                    (key,oldF,newF)->{
                        boolean before=oldF!=0,after=newF!=0;
                        if(before!=after){
                            if(after){if(emptyOverflow==null)emptyOverflow=new HashSet<>(4);emptyOverflow.add(key);}
                            else if(emptyOverflow!=null)emptyOverflow.remove(key);
                            if(notify){
                                if(after)emptyAddedOverflowScratch.add(key);
                                else emptyRemovedOverflowScratch.add(key);
                            }
                        }
                    });
        }
        if(notify){
            for(int i=0,n=changedAddedPackedScratch.size();i<n;i++){
                long cp=changedAddedPackedScratch.getLong(i);
                Changes.notifyNearestAncestorPackedKey(cp,cp,true,readyPacked,readyOverflow,emptyPacked,effectiveEmpty,packedChanged,overflowChanged);
            }
            for(int i=0,n=changedRemovedPackedScratch.size();i<n;i++){
                long cp=changedRemovedPackedScratch.getLong(i);
                Changes.notifyNearestAncestorPackedKey(cp,cp,false,readyPacked,readyOverflow,emptyPacked,effectiveEmpty,packedChanged,overflowChanged);
            }
            for(int i=0,n=changedAddedOverflowScratch.size();i<n;i++){
                Changes.notifyNearestAncestorKey(changedAddedOverflowScratch.get(i),true,true,readyPacked,readyOverflow,emptyPacked,effectiveEmpty,packedChanged,overflowChanged);
            }
            for(int i=0,n=changedRemovedOverflowScratch.size();i<n;i++){
                Changes.notifyNearestAncestorKey(changedRemovedOverflowScratch.get(i),true,false,readyPacked,readyOverflow,emptyPacked,effectiveEmpty,packedChanged,overflowChanged);
            }
            for(int i=0,n=emptyAddedOverflowScratch.size();i<n;i++){
                Changes.notifyNearestAncestorKey(emptyAddedOverflowScratch.get(i),false,true,readyPacked,readyOverflow,emptyPacked,effectiveEmpty,packedChanged,overflowChanged);
            }
            for(int i=0,n=emptyRemovedOverflowScratch.size();i<n;i++){
                Changes.notifyNearestAncestorKey(emptyRemovedOverflowScratch.get(i),false,false,readyPacked,readyOverflow,emptyPacked,effectiveEmpty,packedChanged,overflowChanged);
            }
            int addedPrev=changedAddedPackedScratch.size();
            changedAddedPackedScratch.clear();
            if(addedPrev>4096)changedAddedPackedScratch.trim(256);
            int removedPrev=changedRemovedPackedScratch.size();
            changedRemovedPackedScratch.clear();
            if(removedPrev>4096)changedRemovedPackedScratch.trim(256);
            int addedOvPrev=changedAddedOverflowScratch.size();
            changedAddedOverflowScratch.clear();
            if(addedOvPrev>256)changedAddedOverflowScratch.trimToSize();
            int removedOvPrev=changedRemovedOverflowScratch.size();
            changedRemovedOverflowScratch.clear();
            if(removedOvPrev>256)changedRemovedOverflowScratch.trimToSize();
            int emptyAddPrev=emptyAddedOverflowScratch.size();
            emptyAddedOverflowScratch.clear();
            if(emptyAddPrev>256)emptyAddedOverflowScratch.trimToSize();
            int emptyRemPrev=emptyRemovedOverflowScratch.size();
            emptyRemovedOverflowScratch.clear();
            if(emptyRemPrev>256)emptyRemovedOverflowScratch.trimToSize();
        }
    }

    /**
     * Incrementally ORs descendant coverage bits for a newly-ready child into an already-composed underlay mask
     * and logs modified texel pairs to {@code log}. Returns {@code false} if full recomposition is required.
     */
    static boolean patchDescendantBitsPacked(
            long ancestorPk, long childPk, boolean ownerOnlyL0,
            int maskBase, int[] dst, ReadinessTexelPatchLog log) {
        if (maskBase <= 0 || dst == null || ancestorPk == LodNodeKey.UNPACKED || childPk == LodNodeKey.UNPACKED) return false;
        int rootLevel = LodNodeKey.unpackLevel(ancestorPk);
        if (rootLevel <= 0) return false;
        int span = 1 << rootLevel;
        if (dst.length != span * span * 8) return false;
        int bLevel = LodNodeKey.unpackLevel(childPk);
        int bx = LodNodeKey.unpackX(childPk);
        int by = LodNodeKey.unpackY(childPk);
        int bz = LodNodeKey.unpackZ(childPk);
        if (ownerOnlyL0 && bLevel == 0 && ((bx | by | bz) & 1) == 0) {
            bLevel = 1;
            bx >>= 1;
            by >>= 1;
            bz >>= 1;
        }
        if (bLevel >= rootLevel) return false;
        int bSpan = 1 << bLevel;
        if (bSpan > 16) return false;
        int rootChunkX = LodNodeKey.unpackX(ancestorPk) << rootLevel;
        int rootSecY = LodNodeKey.unpackY(ancestorPk) << rootLevel;
        int rootChunkZ = LodNodeKey.unpackZ(ancestorPk) << rootLevel;
        int x0 = (bx << bLevel) - rootChunkX;
        int z0 = (bz << bLevel) - rootChunkZ;
        int first = (by << bLevel) - rootSecY;
        int last = first + bSpan - 1;
        if (x0 < 0 || z0 < 0 || x0 + bSpan > span || z0 + bSpan > span || first < 0 || last >= 128) return false;
        int w0 = first >>> 5, w1 = last >>> 5;
        int zEnd = z0 + bSpan, xEnd = x0 + bSpan;
        if (w0 == w1) {
            int mask = (int) ((0xffffffffL << (first & 31)) & (0xffffffffL >>> (31 - (last & 31))));
            for (int z = z0; z < zEnd; z++) {
                int rowCol = z * span;
                for (int x = x0; x < xEnd; x++) {
                    int colIdx = rowCol + x;
                    int base = colIdx * 8 + 4;
                    int before = dst[base + w0];
                    int after = before | mask;
                    if (after != before) {
                        dst[base + w0] = after;
                        log.append(maskBase + colIdx * 2 + 1, dst[base], dst[base + 1], dst[base + 2], dst[base + 3]);
                    }
                }
            }
            return true;
        }
        int firstMask = (int) (0xffffffffL << (first & 31));
        int lastMask = (int) (0xffffffffL >>> (31 - (last & 31)));
        for (int z = z0; z < zEnd; z++) {
            int rowCol = z * span;
            for (int x = x0; x < xEnd; x++) {
                int colIdx = rowCol + x;
                int base = colIdx * 8 + 4;
                boolean changed = false;
                int v0 = dst[base + w0] | firstMask;
                if (v0 != dst[base + w0]) {
                    dst[base + w0] = v0;
                    changed = true;
                }
                for (int w = w0 + 1; w < w1; w++) {
                    if (dst[base + w] != -1) {
                        dst[base + w] = -1;
                        changed = true;
                    }
                }
                int v1 = dst[base + w1] | lastMask;
                if (v1 != dst[base + w1]) {
                    dst[base + w1] = v1;
                    changed = true;
                }
                if (changed) {
                    log.append(maskBase + colIdx * 2 + 1, dst[base], dst[base + 1], dst[base + 2], dst[base + 3]);
                }
            }
        }
        return true;
    }

    private boolean isDirectPacked(long pk){
        return readyPacked.contains(pk)||emptyPacked.contains(pk);
    }

    private void set(LodNodeKey key,boolean present){
        long pk=key.packed();
        if(pk!=LodNodeKey.UNPACKED){
            boolean changed=present?readyPacked.add(pk):readyPacked.remove(pk);
            if(changed)updateMasksPacked(pk,present||emptyPacked.contains(pk));
            return;
        }
        if(present){if(readyOverflow==null)readyOverflow=new HashSet<>(4);readyOverflow.add(key);}
        else if(readyOverflow!=null)readyOverflow.remove(key);
    }

    private void setEmptyPacked(long packed,boolean present){
        boolean changed=present?emptyPacked.add(packed):emptyPacked.remove(packed);
        if(changed)updateMasksPacked(packed,present||readyPacked.contains(packed));
    }

    private void updateMasksPacked(long packed,boolean curDirect){
        long cur=packed;
        int level=LodNodeKey.unpackLevel(cur);
        int curVal=childMasks.get(cur);
        int curAny=curVal&0xff;
        int curFull=(curVal>>>16)&0xff;
        boolean curAnySelf=curDirect||(curAny!=0);
        boolean curFullSelf=curDirect||(curFull==0xff)||(level==1&&ownerOnlyL0&&(curAny&1)!=0);
        boolean updateDirect=true;
        while(level<GpuHierarchy.ROOT_LEVEL){
            int x=LodNodeKey.unpackX(cur),y=LodNodeKey.unpackY(cur),z=LodNodeKey.unpackZ(cur);
            int bit=1<<((x&1)|((z&1)<<1)|((y&1)<<2));
            int pLevel=level+1,px=x>>1,py=y>>1,pz=z>>1;
            long parent=LodNodeKey.pack(pLevel,px,py,pz);
            if(parent==LodNodeKey.UNPACKED)break;
            int prevMask=childMasks.get(parent);
            int prevAny=prevMask&0xff;
            int prevDirect=(prevMask>>>8)&0xff;
            int prevFull=(prevMask>>>16)&0xff;
            int nextAny=curAnySelf?(prevAny|bit):(prevAny&~bit);
            int nextDirect=updateDirect?(curDirect?(prevDirect|bit):(prevDirect&~bit)):prevDirect;
            int nextFull=curFullSelf?(prevFull|bit):(prevFull&~bit);
            int nextMask=(nextFull<<16)|(nextDirect<<8)|nextAny;
            if(nextMask==prevMask)break;
            if(nextMask==0)childMasks.remove(parent);else childMasks.put(parent,nextMask);
            boolean bAny=prevAny!=0;
            boolean aAny=nextAny!=0;
            boolean bFull=(prevFull==0xff)||(pLevel==1&&ownerOnlyL0&&(prevAny&1)!=0);
            boolean aFull=(nextFull==0xff)||(pLevel==1&&ownerOnlyL0&&(nextAny&1)!=0);
            if((bAny==aAny&&bFull==aFull)||isDirectPacked(parent))break;
            cur=parent;level=pLevel;curAnySelf=aAny;curFullSelf=aFull;updateDirect=false;
        }
    }

    void clear(){
        ready=Set.of();readyPacked.clear();readyPacked.trim(4096);if(readyOverflow!=null)readyOverflow.clear();
        emptyReady=PersistentEmptyMap.EMPTY;
        emptyPacked.clear();emptyPacked.trim(4096);
        childMasks.clear();childMasks.trim(4096);
        if(emptyOverflow!=null)emptyOverflow.clear();
        lastComposeHadDescendants=false;
    }

    private int[] acquireScratch(int needed){
        if(scratchMasks.length<needed)scratchMasks=new int[needed];
        else Arrays.fill(scratchMasks,0,needed,0);
        return scratchMasks;
    }

    int[] compose(LodNodeKey key,int[] nativeMask,boolean underlay){
        return compose(key,nativeMask,underlay,null);
    }

    int[] compose(LodNodeKey key,int[] nativeMask,boolean underlay,int[] previous){
        lastComposeHadDescendants=false;
        if(!underlay){
            if(nativeMask.length==0)return EMPTY_MASKS;
            int span=dev.farfield.lod.MeshGroups.maskSpan(key),area=span*span,needed=area*8;
            if(previous!=null&&previous.length==needed){
                boolean same=true;
                for(int i=0;i<area&&same;i++){
                    int sBase=i*4,pBase=i*8;
                    for(int j=0;j<4;j++){
                        if(previous[pBase+j]!=nativeMask[sBase+j]||previous[pBase+4+j]!=0){
                            same=false;break;
                        }
                    }
                }
                if(same)return previous;
            }
            int[] out=new int[needed];
            for(int i=0;i<area;i++)System.arraycopy(nativeMask,i*4,out,i*8,4);
            return out;
        }
        int span=dev.farfield.lod.MeshGroups.maskSpan(key),area=span*span,needed=area*8;
        final int[][] result={null};
        if(nativeMask.length!=0){
            int[] buf=acquireScratch(needed);
            for(int i=0;i<area;i++)System.arraycopy(nativeMask,i*4,buf,i*8,4);
            result[0]=buf;
        }
        if(key.level()>0){
            long packed=key.packed();
            boolean packedInRange=packed!=LodNodeKey.UNPACKED&&key.level()<=GpuHierarchy.ROOT_LEVEL;
            boolean anyPacked=!readyPacked.isEmpty()||!emptyPacked.isEmpty();
            boolean anyReadyOverflow=readyOverflow!=null&&!readyOverflow.isEmpty();
            boolean anyEmptyOverflow=emptyOverflow!=null&&!emptyOverflow.isEmpty();
            if(packedInRange){
                if(anyPacked){
                    int rootChunkX=key.originChunkX(),rootSecY=key.originSectionY(),rootChunkZ=key.originChunkZ();
                    composeChildMaskPacked(packed,key.level(),key.x(),key.y(),key.z(),rootChunkX,rootSecY,rootChunkZ,span,area,result);
                }
                if(anyReadyOverflow){
                    for(var below:readyOverflow){
                        if(below.level()<key.level()&&key.contains(below))fillDescendantBits(key,span,area,below,result);
                    }
                }
                if(anyEmptyOverflow){
                    for(var below:emptyOverflow){
                        if(below.level()<key.level()&&key.contains(below))fillDescendantBits(key,span,area,below,result);
                    }
                }
            }else{
                if(anyPacked||anyReadyOverflow){
                    for(var below:ready){
                        if(below.level()<key.level()&&key.contains(below))fillDescendantBits(key,span,area,below,result);
                    }
                }
                if(!emptyReady.isEmpty()){
                    emptyReady.forEachKey(below->{
                        if(below.level()<key.level()&&key.contains(below))fillDescendantBits(key,span,area,below,result);
                    });
                }
            }
        }
        int[] written=result[0];
        if(written==null)return EMPTY_MASKS;
        if(previous!=null&&previous.length==needed&&Arrays.equals(previous,0,needed,written,0,needed))return previous;
        return Arrays.copyOf(written,needed);
    }

    private void composeChildMaskPacked(long packed,int level,int kx,int ky,int kz,
                                        int rootChunkX,int rootSecY,int rootChunkZ,int span,int area,int[][] result){
        int packedMask=childMasks.get(packed);
        int anyMask=packedMask&0xff;
        if(anyMask==0||level==0)return;
        int directMask=(packedMask>>>8)&0xff;
        int fullMask=(packedMask>>>16)&0xff;
        int cLevel=level-1;
        if(fullMask==0xff||(cLevel==0&&(anyMask==0xff||(ownerOnlyL0&&(anyMask&1)!=0)))){
            fillPackedBits(rootChunkX,rootSecY,rootChunkZ,span,area,level,kx,ky,kz,result);
            return;
        }
        for(int octant=0;octant<8;octant++){
            int bit=1<<octant;
            if((anyMask&bit)==0)continue;
            int cx=kx*2+(octant&1),cy=ky*2+(octant>>>2),cz=kz*2+((octant>>>1)&1);
            if(cLevel==0||((directMask|fullMask)&bit)!=0){
                fillPackedBits(rootChunkX,rootSecY,rootChunkZ,span,area,cLevel,cx,cy,cz,result);
            }else{
                long child=LodNodeKey.pack(cLevel,cx,cy,cz);
                if(child!=LodNodeKey.UNPACKED)composeChildMaskPacked(child,cLevel,cx,cy,cz,rootChunkX,rootSecY,rootChunkZ,span,area,result);
            }
        }
    }

    private void fillDescendantBits(LodNodeKey root,int span,int area,LodNodeKey below,int[][] result){
        int bLevel=below.level(),bx=below.x(),by=below.y(),bz=below.z();
        if(ownerOnlyL0&&bLevel==0&&((bx|by|bz)&1)==0){
            bLevel=1;bx>>=1;by>>=1;bz>>=1;
        }
        fillPackedBits(root.originChunkX(),root.originSectionY(),root.originChunkZ(),span,area,
                bLevel,bx,by,bz,result);
    }

    private void fillPackedBits(int rootChunkX,int rootSecY,int rootChunkZ,int span,int area,
                                int bLevel,int bx,int by,int bz,int[][] result){
        lastComposeHadDescendants = true;
        int[] arr=result[0];
        if(arr==null){arr=acquireScratch(area*8);result[0]=arr;}
        int bSpan=1<<bLevel;
        int x0=(bx<<bLevel)-rootChunkX,z0=(bz<<bLevel)-rootChunkZ;
        int first=(by<<bLevel)-rootSecY,last=first+bSpan-1;
        int w0=first>>>5,w1=last>>>5;
        int zEnd=z0+bSpan,xEnd=x0+bSpan;
        if(w0==w1){
            int mask=(int)((0xffffffffL<<(first&31))&(0xffffffffL>>>(31-(last&31))));
            int off=4+w0;
            for(int z=z0;z<zEnd;z++){
                int rowBase=z*span*8+off;
                for(int x=x0;x<xEnd;x++)arr[rowBase+(x<<3)]|=mask;
            }
            return;
        }
        int firstMask=(int)(0xffffffffL<<(first&31));
        int lastMask=(int)(0xffffffffL>>>(31-(last&31)));
        for(int z=z0;z<zEnd;z++){
            int rowBase=z*span*8+4;
            for(int x=x0;x<xEnd;x++){
                int base=rowBase+(x<<3);
                arr[base+w0]|=firstMask;
                for(int w=w0+1;w<w1;w++)arr[base+w]=-1;
                arr[base+w1]|=lastMask;
            }
        }
    }
}
