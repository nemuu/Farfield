package dev.farfield.lod.ids;

import dev.farfield.lod.hierarchy.LodNodeKey;
import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectLinkedOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongIterator;
import it.unimi.dsi.fastutil.longs.LongLinkedOpenHashSet;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.LongAdder;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.concurrent.locks.StampedLock;

/**
 * Direct ID path: the in-memory ID pyramid (levels 0..{@link #TOP}).
 * <p>
 * L0 is each section's cells ({@code state << 8 | light}). Every ancestor has two channels, coarsened separately like
 * the baked tiles' solid and fluid channels: {@link #SOLID} votes among {@link IdPalette#SOLID} states and
 * {@link #FLUID} among {@link IdPalette#FLUID} states (a waterlogged block counts in both). A channel cell is
 * {@link IdNode#UNKNOWN} when no child is known, {@link #EMPTY_STATE} (with the known children's light) when no child is
 * a candidate, else the representative ({@link #representative}).
 * <p>
 * An update inserts a slice of L0 sections under a single lock with primitive {@code long} packed keys, propagates L1..L3
 * via minimal bounding boxes and L4..{@link #TOP} via 64-long octant bitmasks, and shares one {@code hotLimit} pool
 * across the entire pyramid.
 */
public final class IdWorld {
    /** Top level: the hierarchy's (HierarchyStorage.DEFAULT_MAX_LEVEL); a coarse source above it would have no node. */
    public static final int TOP=7,SOLID=0,FLUID=1;
    /** State field of an ancestor cell with known children but no candidate for the channel. */
    public static final int EMPTY_STATE=0xFFFFFE;
    /** Enables L0 content-hash deduplication even when levelZeroBudget == 0 and all ancestors already exist. */
    private static final boolean HASH_DEDUP=!"false".equalsIgnoreCase(System.getProperty("farfield.idHashDedup"));
    private static final int DEFAULT_WARM_ANCESTORS = Runtime.getRuntime().maxMemory() >= (6L << 30) ? 8_192 : 4_096;
    private static final int WARM_ANCESTOR_LIMIT=Math.clamp(Integer.getInteger("farfield.idWarmAncestors",DEFAULT_WARM_ANCESTORS),64,1_048_576);
    private final IdPalette palette;
    private final long levelZeroBudget;
    private final int hotLimit;
    private int warmLimit=WARM_ANCESTOR_LIMIT;
    /** A section's cells on demand, from storage the caller already holds (such as the received core). */
    public interface Section {int[] cells();long bytes();default Object source(){return null;}default IdNode node(){return null;}}
    public record L1Reduction(int[] solid,int[] fluid,byte[] fluidDrops){}
    public record BatchEntry(LodNodeKey key,IdNode node,int[] cells,int[] noise,Section section,boolean knownChanged,
                             boolean hasSummary,int stateMask,boolean lightSame,int firstLight,long contentHash,L1Reduction l1){
        public BatchEntry(LodNodeKey key,IdNode node,int[] cells,int[] noise,Section section,boolean knownChanged){
            this(key,node,cells,noise,section,knownChanged,false,0,false,0,0L,null);
        }
        public BatchEntry(LodNodeKey key,IdNode node,int[] cells,int[] noise,Section section,boolean knownChanged,
                          boolean hasSummary,int stateMask,boolean lightSame,int firstLight){
            this(key,node,cells,noise,section,knownChanged,hasSummary,stateMask,lightSame,firstLight,0L,null);
        }
        public BatchEntry(LodNodeKey key,IdNode node,int[] cells,int[] noise,Section section,boolean knownChanged,
                          boolean hasSummary,int stateMask,boolean lightSame,int firstLight,long contentHash){
            this(key,node,cells,noise,section,knownChanged,hasSummary,stateMask,lightSame,firstLight,contentHash,null);
        }
    }
    private final ReentrantReadWriteLock rwLock=new ReentrantReadWriteLock(false);
    private final Lock readLock=rwLock.readLock(),writeLock=rwLock.writeLock();
    private final Long2ObjectLinkedOpenHashMap<Section> levelZero=new Long2ObjectLinkedOpenHashMap<>(1024,0.75f);
    private Long2LongOpenHashMap levelZeroHashes=new Long2LongOpenHashMap();
    private LinkedHashMap<LodNodeKey,Section> unpackedLevelZero;
    private HashMap<LodNodeKey,Long> unpackedLevelZeroHashes;
    private final Channel[] channels;
    private final NoiseTable noiseBiomes=new NoiseTable();
    /** Ancestors whose solid or fluid channel changed since the last {@link #drainChanged}, in first-change order. */
    private final LongLinkedOpenHashSet changedPacked=new LongLinkedOpenHashSet();
    private java.util.LinkedHashSet<LodNodeKey> changedUnpacked;
    private volatile boolean hasChangedAncestors;
    private volatile boolean reportOnlyChangedAncestors;
    private long levelZeroBytes;
    private final LongAdder inserts=new LongAdder(),unchanged=new LongAdder(),parentUpdates=new LongAdder(),evicted=new LongAdder(),insertNanos=new LongAdder(),
            parentNanos=new LongAdder(),hotNanos=new LongAdder(),idleHotDemoted=new LongAdder();
    private final int[] dropSamples=new int[4],childScratch=new int[IdNode.CELLS];

    private void markAncestorChangedLocked(LodNodeKey key,long packed){
        if(packed!=LodNodeKey.UNPACKED){changedPacked.add(packed);}
        else{
            if(changedUnpacked==null)changedUnpacked=new java.util.LinkedHashSet<>(4);
            changedUnpacked.add(key);
        }
        hasChangedAncestors=true;
    }
    private void markAncestorsChangedLocked(LodNodeKey key,long packed){
        if(packed!=LodNodeKey.UNPACKED){
            long ap=packed;
            for(int level=1;level<=TOP;level++){ap=parentPacked(ap);changedPacked.add(ap);}
            hasChangedAncestors=true;
            return;
        }
        var ancestor=key;
        for(int level=1;level<=TOP;level++){
            ancestor=ancestor.parent();
            long ap=ancestor.packed();
            if(ap!=LodNodeKey.UNPACKED)changedPacked.add(ap);
            else{
                if(changedUnpacked==null)changedUnpacked=new java.util.LinkedHashSet<>(4);
                changedUnpacked.add(ancestor);
            }
        }
        hasChangedAncestors=true;
    }

    private static LodNodeKey unpackKey(long packed){
        return new LodNodeKey((int)(packed>>>59),(int)(packed<<14>>39),(int)(packed<<5>>55),(int)(packed<<39>>39));
    }
    private static long parentPacked(long packed){
        int lvl=(int)(packed>>>59)+1,py=(int)(packed<<5>>55)>>1,px=(int)(packed<<14>>39)>>1,pz=(int)(packed<<39>>39)>>1;
        return (long)lvl<<59|(long)(py&0x1ff)<<50|(long)(px&0x1ffffff)<<25|(pz&0x1ffffffL);
    }
    private static long childPacked(long parentPacked,int oct){
        int lvl=(int)(parentPacked>>>59)-1,py=(int)(parentPacked<<5>>55),px=(int)(parentPacked<<14>>39),pz=(int)(parentPacked<<39>>39);
        return (long)lvl<<59|(long)((py*2+(oct>>>2))&0x1ff)<<50|(long)((px*2+(oct&1))&0x1ffffff)<<25|((pz*2+((oct>>>1)&1))&0x1ffffffL);
    }
    private static int packedOctant(long packed){
        return (((int)(packed>>>25))&1)|((((int)packed)&1)<<1)|((((int)(packed>>>50))&1)<<2);
    }
    private static int packedLevel(long packed){return (int)(packed>>>59);}
    private static int packedX(long packed){return (int)(packed<<14>>39);}
    private static int packedY(long packed){return (int)(packed<<5>>55);}
    private static int packedZ(long packed){return (int)(packed<<39>>39);}

    private record HotSnapshot(Channel.HotSlot slot,int[] cells,int version){}

    private final class Channel {
        private static final class HotSlot {
            int[] cells;
            byte[] drops;
            volatile IdNode compact;
            volatile int version;
            volatile boolean shared;
            int unknownHint;
            long lastWriteNanos=System.nanoTime();
            HotSlot(int[] cells){this.cells=cells;}
            int[] writableCells(){
                lastWriteNanos=System.nanoTime();
                if(shared){
                    cells=cells.clone();
                    shared=false;
                }
                return cells;
            }
            IdNode compact(){
                IdNode c=compact;
                if(c!=null)return c;
                synchronized(this){
                    c=compact;
                    if(c==null)compact=c=IdNode.of(cells);
                    return c;
                }
            }
            Object snapshot(){
                IdNode c=compact;
                if(c!=null)return c;
                shared=true;
                return new HotSnapshot(this,cells,version);
            }
            void cacheCompact(IdNode c,int expectedVersion){
                if(version==expectedVersion&&compact==null){
                    synchronized(this){
                        if(version==expectedVersion&&compact==null)compact=c;
                    }
                }
            }
            void invalidate(){
                synchronized(this){
                    compact=null;
                    version++;
                    lastWriteNanos=System.nanoTime();
                }
            }
            void reset(IdNode initialCompact){
                synchronized(this){
                    compact=null;
                    version++;
                    lastWriteNanos=System.nanoTime();
                    if(initialCompact!=null)compact=initialCompact;
                }
            }
        }
        final int flag;
        final int channelHotLimit;
        final int channelWarmLimit;
        final Long2ObjectLinkedOpenHashMap<IdNode> ancestors=new Long2ObjectLinkedOpenHashMap<>(1024,0.75f);
        final OffHeapColdStore cold=new OffHeapColdStore();
        final Long2ObjectOpenHashMap<byte[]> drops=new Long2ObjectOpenHashMap<>();
        final Long2ObjectLinkedOpenHashMap<HotSlot> hot=new Long2ObjectLinkedOpenHashMap<>(1024,0.75f);
        HashMap<LodNodeKey,IdNode> unpackedAncestors;
        HashMap<LodNodeKey,byte[]> unpackedCold;
        HashMap<LodNodeKey,byte[]> unpackedDrops;
        LinkedHashMap<LodNodeKey,HotSlot> unpackedHot;
        long ancestorBytes;
        long dropsBytes;
        Channel(int flag,int channelHotLimit,int channelWarmLimit){
            this.flag=flag;
            this.channelHotLimit=channelHotLimit;
            this.channelWarmLimit=channelWarmLimit;
        }
        private static long coldBytes(byte[] blob){return 32L+blob.length;}
        private void trimWarm(){
            while(ancestors.size()>channelWarmLimit){
                long ek=ancestors.firstLongKey();
                IdNode evicted=ancestors.removeFirst();
                ancestorBytes-=evicted.bytes();
                byte[] blob=evicted.encodeCold(EMPTY_STATE);
                ancestorBytes+=cold.put(ek,blob);
            }
        }
        private void putWarm(long packed,IdNode node){
            ancestorBytes-=cold.removeBytes(packed);
            IdNode prev=ancestors.putAndMoveToLast(packed,node);
            if(prev!=null)ancestorBytes-=prev.bytes();
            ancestorBytes+=node.bytes();
            trimWarm();
        }
        boolean hasNode(LodNodeKey key,long packed){
            if(packed!=LodNodeKey.UNPACKED)return hot.containsKey(packed)||ancestors.containsKey(packed)||cold.containsKey(packed);
            return key!=null&&((unpackedHot!=null&&unpackedHot.containsKey(key))
                    ||(unpackedAncestors!=null&&unpackedAncestors.containsKey(key))
                    ||(unpackedCold!=null&&unpackedCold.containsKey(key)));
        }
        HotSlot lookupHotSlot(LodNodeKey key,long packed){
            if(packed!=LodNodeKey.UNPACKED)return hot.get(packed);
            return unpackedHot==null||key==null?null:unpackedHot.get(key);
        }
        int[] lookupHot(LodNodeKey key,long packed){
            HotSlot slot=lookupHotSlot(key,packed);
            return slot==null?null:slot.cells;
        }
        IdNode peekWarm(LodNodeKey key,long packed){
            if(packed!=LodNodeKey.UNPACKED)return ancestors.get(packed);
            return unpackedAncestors==null||key==null?null:unpackedAncestors.get(key);
        }
        int peekColdFlags(LodNodeKey key,long packed){
            if(packed!=LodNodeKey.UNPACKED)return cold.peekFlags(packed);
            byte[] b=unpackedCold==null||key==null?null:unpackedCold.get(key);
            return b==null?-1:(b[0]&255);
        }
        byte[] peekCold(LodNodeKey key,long packed){
            if(packed!=LodNodeKey.UNPACKED)return cold.get(packed);
            return unpackedCold==null||key==null?null:unpackedCold.get(key);
        }
        IdNode lookupAncestor(LodNodeKey key,long packed){
            if(packed!=LodNodeKey.UNPACKED){
                IdNode node=ancestors.getAndMoveToLast(packed);
                if(node!=null)return node;
                byte[] blob=cold.get(packed);
                if(blob==null)return null;
                ancestorBytes-=cold.removeBytes(packed);
                node=IdNode.decodeCold(blob);
                ancestors.putAndMoveToLast(packed,node);
                ancestorBytes+=node.bytes();
                trimWarm();
                return node;
            }
            if(key==null)return null;
            IdNode node=unpackedAncestors==null?null:unpackedAncestors.get(key);
            if(node!=null)return node;
            byte[] blob=unpackedCold==null?null:unpackedCold.remove(key);
            if(blob==null)return null;
            ancestorBytes-=coldBytes(blob);
            node=IdNode.decodeCold(blob);
            if(unpackedAncestors==null)unpackedAncestors=new HashMap<>();
            unpackedAncestors.put(key,node);
            ancestorBytes+=node.bytes();
            return node;
        }
        byte[] lookupDrops(LodNodeKey key,long packed){
            if(packed!=LodNodeKey.UNPACKED){
                HotSlot slot=hot.get(packed);
                if(slot!=null){
                    if(slot.drops!=null)return slot.drops;
                    byte[] enc=drops.get(packed);
                    if(enc==null)return null;
                    slot.drops=decodeDrops(enc);
                    return slot.drops;
                }
                return decodeDrops(drops.get(packed));
            }
            if(key==null)return null;
            HotSlot slot=unpackedHot==null?null:unpackedHot.get(key);
            if(slot!=null){
                if(slot.drops!=null)return slot.drops;
                byte[] enc=unpackedDrops==null?null:unpackedDrops.get(key);
                if(enc==null)return null;
                slot.drops=decodeDrops(enc);
                return slot.drops;
            }
            return unpackedDrops==null?null:decodeDrops(unpackedDrops.get(key));
        }
        void putDrops(LodNodeKey key,long packed,byte[] d){
            if(d!=null&&d.length==IdNode.CELLS){
                HotSlot slot=lookupHotSlot(key,packed);
                if(slot!=null){slot.drops=d;return;}
            }
            putDropsEncoded(key,packed,d);
        }
        private void putDropsEncoded(LodNodeKey key,long packed,byte[] rawOrEnc){
            byte[] enc=rawOrEnc==null?null:(rawOrEnc.length==IdNode.CELLS?encodeDrops(rawOrEnc):rawOrEnc);
            if(packed!=LodNodeKey.UNPACKED){
                if(enc==null){
                    byte[] prev=drops.remove(packed);
                    if(prev!=null)dropsBytes-=prev.length;
                }else{
                    byte[] prev=drops.put(packed,enc);
                    dropsBytes+=enc.length-(prev==null?0L:prev.length);
                }
                return;
            }
            if(enc==null){
                if(unpackedDrops!=null){
                    byte[] prev=unpackedDrops.remove(key);
                    if(prev!=null)dropsBytes-=prev.length;
                }
                return;
            }
            if(unpackedDrops==null)unpackedDrops=new HashMap<>();
            byte[] prev=unpackedDrops.put(key,enc);
            dropsBytes+=enc.length-(prev==null?0L:prev.length);
        }
        void flushAllHotDrops(){
            for(var it=hot.long2ObjectEntrySet().fastIterator();it.hasNext();){
                var e=it.next();HotSlot slot=e.getValue();
                if(slot.drops!=null){putDropsEncoded(null,e.getLongKey(),slot.drops);slot.drops=null;}
            }
            if(unpackedHot!=null)for(var e:unpackedHot.entrySet()){
                HotSlot slot=e.getValue();
                if(slot.drops!=null){putDropsEncoded(e.getKey(),LodNodeKey.UNPACKED,slot.drops);slot.drops=null;}
            }
        }
        void touchHot(LodNodeKey key,long packed){
            if(packed!=LodNodeKey.UNPACKED){
                HotSlot slot=hot.getAndMoveToLast(packed);
                if(slot!=null)slot.lastWriteNanos=System.nanoTime();
            }else if(unpackedHot!=null&&key!=null){
                HotSlot slot=unpackedHot.get(key);
                if(slot!=null)slot.lastWriteNanos=System.nanoTime();
            }
        }
        /** An ancestor's cells to update in place: from the hot set, else decoded (or initialized from solid / unknown). */
        int[] hotCells(LodNodeKey key,long packed,Channel solidInit){
            if(packed==LodNodeKey.UNPACKED)return hotCellsUnpacked(key,solidInit);
            HotSlot existing=hot.getAndMoveToLast(packed);
            if(existing!=null)return existing.writableCells();
            long started=System.nanoTime();
            // Evict first and reuse non-shared evicted arrays: off-lock HotSnapshot readers may still reference shared arrays.
            HotSlot reuse=null;
            while(hot.size()>=channelHotLimit){
                long ek=hot.firstLongKey();HotSlot ev=hot.removeFirst();
                if(ev.drops!=null){putDropsEncoded(null,ek,ev.drops);ev.drops=null;}
                if(!ancestors.containsKey(ek)&&!cold.containsKey(ek)){
                    putWarm(ek,ev.compact());
                }
                if(!ev.shared)reuse=ev;
            }
            HotSlot slot=reuse!=null?reuse:new HotSlot(new int[IdNode.CELLS]);
            slot.unknownHint=0;
            slot.drops=null;
            var compact=lookupAncestor(key,packed);
            if(compact!=null){
                compact.cellsInto(slot.cells);
                slot.reset(compact);
            }else{
                slot.reset(null);
                if(solidInit==null||!solidInit.readEmptyFluidInto(key,packed,slot.cells))Arrays.fill(slot.cells,IdNode.UNKNOWN);
            }
            hot.putAndMoveToLast(packed,slot);
            hotNanos.add(System.nanoTime()-started);
            return slot.cells;
        }
        private int[] hotCellsUnpacked(LodNodeKey key,Channel solidInit){
            if(unpackedHot==null)unpackedHot=new LinkedHashMap<>(16,0.75f,true);
            HotSlot existing=unpackedHot.get(key);if(existing!=null)return existing.writableCells();
            long started=System.nanoTime();
            HotSlot reuse=null;
            while(unpackedHot.size()>=channelHotLimit){
                var eldest=unpackedHot.entrySet().iterator().next();var ek=eldest.getKey();HotSlot ev=eldest.getValue();unpackedHot.remove(ek);
                if(ev.drops!=null){putDropsEncoded(ek,LodNodeKey.UNPACKED,ev.drops);ev.drops=null;}
                if(unpackedAncestors==null)unpackedAncestors=new HashMap<>();
                if(!unpackedAncestors.containsKey(ek)&&(unpackedCold==null||!unpackedCold.containsKey(ek))){
                    IdNode packedNode=ev.compact();unpackedAncestors.put(ek,packedNode);ancestorBytes+=packedNode.bytes();
                }
                if(!ev.shared)reuse=ev;
            }
            HotSlot slot=reuse!=null?reuse:new HotSlot(new int[IdNode.CELLS]);
            slot.unknownHint=0;
            slot.drops=null;
            var compact=lookupAncestor(key,LodNodeKey.UNPACKED);
            if(compact!=null){
                compact.cellsInto(slot.cells);
                slot.reset(compact);
            }else{
                slot.reset(null);
                if(solidInit==null||!solidInit.readEmptyFluidInto(key,LodNodeKey.UNPACKED,slot.cells))Arrays.fill(slot.cells,IdNode.UNKNOWN);
            }
            unpackedHot.put(key,slot);
            hotNanos.add(System.nanoTime()-started);
            return slot.cells;
        }
        boolean readEmptyFluidInto(LodNodeKey key,long packed,int[] out){
            int[] src=lookupHot(key,packed);
            if(src==null){
                var packedNode=lookupAncestor(key,packed);if(packedNode==null)return false;
                packedNode.cellsInto(out);src=out;
            }
            for(int i=0;i<IdNode.CELLS;i++){int v=src[i];out[i]=v==IdNode.UNKNOWN?IdNode.UNKNOWN:(EMPTY_STATE<<8|(v&255));}
            return true;
        }
        int[] readExistingCells(LodNodeKey key,long packed,int[] scratch){
            int[] src=lookupHot(key,packed);if(src!=null)return src;
            var packedNode=lookupAncestor(key,packed);
            return packedNode==null?null:packedNode.cellsInto(scratch);
        }
        void invalidate(LodNodeKey key,long packed){
            if(packed!=LodNodeKey.UNPACKED){
                HotSlot slot=hot.get(packed);if(slot!=null)slot.invalidate();
                var stale=ancestors.remove(packed);if(stale!=null)ancestorBytes-=stale.bytes();
                ancestorBytes-=cold.removeBytes(packed);
            }else if(key!=null){
                if(unpackedHot!=null){HotSlot slot=unpackedHot.get(key);if(slot!=null)slot.invalidate();}
                if(unpackedAncestors!=null){var stale=unpackedAncestors.remove(key);if(stale!=null)ancestorBytes-=stale.bytes();}
                if(unpackedCold!=null){var staleCold=unpackedCold.remove(key);if(staleCold!=null)ancestorBytes-=coldBytes(staleCold);}
            }
        }
        Object nodeRawLocked(LodNodeKey key,long packed){
            if(packed!=LodNodeKey.UNPACKED){
                IdNode warm=ancestors.get(packed);
                if(warm!=null)return warm;
                byte[] blob=cold.get(packed);
                if(blob!=null)return blob;
                HotSlot slot=hot.get(packed);
                return slot==null?null:slot.snapshot();
            }
            if(key==null)return null;
            IdNode warm=unpackedAncestors==null?null:unpackedAncestors.get(key);
            if(warm!=null)return warm;
            byte[] blob=unpackedCold==null?null:unpackedCold.get(key);
            if(blob!=null)return blob;
            HotSlot slot=unpackedHot==null?null:unpackedHot.get(key);
            return slot==null?null:slot.snapshot();
        }
        void putAncestorIfAbsent(LodNodeKey key,long packed,IdNode node){
            if(packed!=LodNodeKey.UNPACKED){
                if(!hot.containsKey(packed)&&!ancestors.containsKey(packed)&&!cold.containsKey(packed))putWarm(packed,node);
                return;
            }
            if(unpackedHot==null||!unpackedHot.containsKey(key)){
                if(unpackedCold!=null&&unpackedCold.containsKey(key))return;
                if(unpackedAncestors==null)unpackedAncestors=new HashMap<>();
                if(unpackedAncestors.putIfAbsent(key,node)==null)ancestorBytes+=node.bytes();
            }
        }
        void putColdIfAbsent(LodNodeKey key,long packed,byte[] blob){
            if(packed!=LodNodeKey.UNPACKED){
                if(!hot.containsKey(packed)&&!ancestors.containsKey(packed)&&!cold.containsKey(packed)){
                    ancestorBytes+=cold.putSliceIfAbsent(packed,blob,0,blob.length);
                }
                return;
            }
            if(unpackedHot==null||!unpackedHot.containsKey(key)){
                if(unpackedAncestors!=null&&unpackedAncestors.containsKey(key))return;
                if(unpackedCold==null)unpackedCold=new HashMap<>();
                if(unpackedCold.putIfAbsent(key,blob)==null)ancestorBytes+=coldBytes(blob);
            }
        }
        void putColdSliceIfAbsent(long packed,int lvl,int x,int y,int z,byte[] src,int len){
            if(packed!=LodNodeKey.UNPACKED){
                if(!hot.containsKey(packed)&&!ancestors.containsKey(packed)){
                    ancestorBytes+=cold.putSliceIfAbsent(packed,src,0,len);
                }
                return;
            }
            LodNodeKey key=new LodNodeKey(lvl,x,y,z);
            if(unpackedHot==null||!unpackedHot.containsKey(key)){
                if(unpackedAncestors!=null&&unpackedAncestors.containsKey(key))return;
                if(unpackedCold==null)unpackedCold=new HashMap<>();
                if(!unpackedCold.containsKey(key)){
                    byte[] copy=Arrays.copyOf(src,len);
                    unpackedCold.put(key,copy);
                    ancestorBytes+=coldBytes(copy);
                }
            }
        }
        void putDropsIfAbsent(LodNodeKey key,long packed,byte[] d){
            if(d==null)return;
            if(packed!=LodNodeKey.UNPACKED){
                if(!drops.containsKey(packed))putDropsEncoded(key,packed,d);
                return;
            }
            if(unpackedDrops==null||!unpackedDrops.containsKey(key))putDropsEncoded(key,LodNodeKey.UNPACKED,d);
        }
    }

    static byte[] encodeDrops(byte[] raw){
        if(raw==null)return null;
        if(raw.length!=IdNode.CELLS)return raw;
        int nz=0;
        for(int i=0;i<IdNode.CELLS;i++)if(raw[i]!=0)nz++;
        if(nz==0)return null;
        if(2+nz*3>=IdNode.CELLS)return raw;
        byte[] sparse=new byte[2+nz*3];
        sparse[0]=(byte)(nz>>>8);
        sparse[1]=(byte)nz;
        int p=2;
        for(int i=0;i<IdNode.CELLS;i++){
            byte v=raw[i];
            if(v!=0){
                sparse[p++]=(byte)(i>>>8);
                sparse[p++]=(byte)i;
                sparse[p++]=v;
            }
        }
        return sparse;
    }

    static byte[] decodeDrops(byte[] stored){
        if(stored==null)return null;
        if(stored.length==IdNode.CELLS)return stored;
        int nz=((stored[0]&255)<<8)|(stored[1]&255);
        byte[] out=new byte[IdNode.CELLS];
        for(int i=0,p=2;i<nz;i++,p+=3){
            int idx=((stored[p]&255)<<8)|(stored[p+1]&255);
            out[idx]=stored[p+2];
        }
        return out;
    }

    public IdWorld(IdPalette palette,long levelZeroBudget){this(palette,levelZeroBudget,8192);}
    public IdWorld(IdPalette palette,long levelZeroBudget,int hotAncestors){
        this(palette,levelZeroBudget,hotAncestors,Math.max(Math.max(4,hotAncestors),WARM_ANCESTOR_LIMIT));
    }
    IdWorld(IdPalette palette,long levelZeroBudget,int hotAncestors,int warmAncestors){
        this.palette=palette;this.levelZeroBudget=levelZeroBudget;this.hotLimit=Math.max(4,hotAncestors);
        this.warmLimit=Math.max(this.hotLimit,warmAncestors);
        int fluidHot=Math.max(4,Math.min(this.hotLimit,this.hotLimit>>>2));
        int fluidWarm=Math.min(this.warmLimit,Math.max(4,this.warmLimit>>>1));
        this.channels=new Channel[]{new Channel(IdPalette.SOLID,this.hotLimit,this.warmLimit),new Channel(IdPalette.FLUID,fluidHot,fluidWarm)};
        levelZeroHashes.defaultReturnValue(0L);
    }
    int channelHotLimit(int channelIndex){return channels[channelIndex].channelHotLimit;}
    int channelWarmLimit(int channelIndex){return channels[channelIndex].channelWarmLimit;}
    public IdPalette palette(){return palette;}

    /** Inserts one section's cells (IdNode cell values) and its 64 noise biome IDs; held compactly as itself. */
    public void insert(LodNodeKey key,int[] cells,int[] noise){
        var node=IdNode.of(cells);insert(key,cells,noise,new Section(){public int[] cells(){return node.cells();}public long bytes(){return node.bytes();}public IdNode node(){return node;}},false);
    }
    /**
     * Inserts one section: {@code cells} for this update, {@code section} to keep. With {@code knownChanged} the caller
     * guarantees the section differs from what was last inserted (the core store already compared it), so no hash is taken.
     */
    public void insert(LodNodeKey key,int[] cells,int[] noise,Section section,boolean knownChanged){
        insert(key,cells,noise,section,knownChanged,false);
    }
    /**
     * As {@link #insert(LodNodeKey,int[],int[],Section,boolean)}; a {@code silent} insert (filling the world from stored
     * sections whose coarse nodes are already stored) updates ancestors without reporting them in {@link #drainChanged}.
     */
    public void insert(LodNodeKey key,int[] cells,int[] noise,Section section,boolean knownChanged,boolean silent){
        if(key.level()!=0)throw new IllegalArgumentException("Sections are level 0");
        if(cells.length!=IdNode.CELLS)throw new IllegalArgumentException("A section has 4096 cells");
        insertBatch(List.of(new BatchEntry(key,section.node(),cells,noise,section,knownChanged)),silent);
    }
    private record PreparedEntry(LodNodeKey key,long packed,IdNode node,int[] cells,int uniformNoise,int[] variedNoise,Section section,boolean knownChanged,boolean uniformValue,long hash,L0Summary summary){}
    private record SyntheticUpper(LodNodeKey grandKey,long grandPacked,int grandOct,long[] bits){}

    /** Inserts a batch of L0 sections under one lock, propagating level-by-level across shared ancestors. */
    public void insertBatch(List<BatchEntry> batch,boolean silent){
        if(batch.isEmpty())return;
        var prepared=new ArrayList<PreparedEntry>(batch.size());
        int[] scratch=null;
        for(var entry:batch){
            var key=entry.key();var node=entry.node();int[] cells=entry.cells();var section=entry.section();
            if(key.level()!=0)throw new IllegalArgumentException("Sections are level 0");
            if(cells==null?node==null:cells.length!=IdNode.CELLS)throw new IllegalArgumentException("A section has 4096 cells");
            long packed=key.packed();
            boolean uniformValue=cells==null&&node!=null&&node.uniformValue();
            long hash=entry.contentHash();
            if(hash==0L&&!entry.knownChanged()){
                if(uniformValue)hash=uniformHash(node.cell(0))|1L;
                else{
                    int[] cmpCells=cells;
                    if(cmpCells==null){if(scratch==null)scratch=new int[IdNode.CELLS];cmpCells=node.cellsInto(scratch);}
                    hash=hash(cmpCells)|1L;
                }
            }
            int[] rawNoise=entry.noise();
            int uniformNoise=-1;
            int[] variedNoise=null;
            boolean uniform=true;
            for(int i=1;i<rawNoise.length;i++)if(rawNoise[i]!=rawNoise[0]){uniform=false;break;}
            if(uniform&&rawNoise[0]>=0)uniformNoise=rawNoise[0];
            else variedNoise=rawNoise.clone();
            var summary=summarize(entry,packed,uniformValue);
            if(summary.l1()==null&&!summary.uniform()&&(summary.cells()!=null||node!=null)){
                var l1=reduceLevelOne(node,summary.cells(),summary.stateMask(),false,summary.hasUnknown(),summary.lightSame(),palette);
                if(l1!=null)summary=summary.withL1(l1);
            }
            prepared.add(new PreparedEntry(key,packed,node,cells,uniformNoise,variedNoise,section,entry.knownChanged(),uniformValue,hash,summary));
        }
        byte[] paletteFlags=palette.flagsSnapshot();
        int n=prepared.size();
        for(int from=0;from<n;from+=1024){
            var slice=n<=1024?prepared:prepared.subList(from,Math.min(n,from+1024));
            writeLock.lock();
            try{insertBatchUnlocked(slice,paletteFlags,silent);}finally{writeLock.unlock();}
        }
    }
    /** Whether a section was ever inserted (and not evicted). */
    public boolean hasSection(LodNodeKey key){return noiseBiomes.contains(key);}
    /** Whether section {@code (sx, sy, sz)} was ever inserted (and not evicted). */
    public boolean hasSection(int sx,int sy,int sz){return noiseBiomes.contains(sx,sy,sz);}
    /** Whether packed L0 section {@code packed} was ever inserted (and not evicted). */
    public boolean hasSectionPacked(long packed){return noiseBiomes.containsPacked(packed);}
    /** Monotonically incremented whenever the L0 noise-biome table changes. */
    public long noiseVersion(){return noiseBiomes.version.get();}
    private static int retainChannel(Channel ch,java.util.function.LongPredicate packedKeep,java.util.function.Predicate<LodNodeKey> keep){
        int removed=0;
        ch.flushAllHotDrops();
        for(var it=ch.hot.long2ObjectEntrySet().fastIterator();it.hasNext();)if(!packedKeep.test(it.next().getLongKey()))it.remove();
        for(var it=ch.drops.long2ObjectEntrySet().fastIterator();it.hasNext();){
            var e=it.next();if(!packedKeep.test(e.getLongKey())){ch.dropsBytes-=e.getValue().length;it.remove();}
        }
        for(var it=ch.ancestors.long2ObjectEntrySet().fastIterator();it.hasNext();){
            var e=it.next();if(!packedKeep.test(e.getLongKey())){ch.ancestorBytes-=e.getValue().bytes();it.remove();removed++;}
        }
        long[] coldRemoved={0L};
        removed+=ch.cold.retain(packedKeep,coldRemoved);
        ch.ancestorBytes-=coldRemoved[0];
        if(ch.unpackedHot!=null)ch.unpackedHot.keySet().removeIf(k->!keep.test(k));
        if(ch.unpackedDrops!=null)for(var it=ch.unpackedDrops.entrySet().iterator();it.hasNext();){
            var e=it.next();if(!keep.test(e.getKey())){ch.dropsBytes-=e.getValue().length;it.remove();}
        }
        if(ch.unpackedAncestors!=null)for(var it=ch.unpackedAncestors.entrySet().iterator();it.hasNext();){
            var e=it.next();if(!keep.test(e.getKey())){ch.ancestorBytes-=e.getValue().bytes();it.remove();removed++;}
        }
        if(ch.unpackedCold!=null)for(var it=ch.unpackedCold.entrySet().iterator();it.hasNext();){
            var e=it.next();if(!keep.test(e.getKey())){ch.ancestorBytes-=Channel.coldBytes(e.getValue());it.remove();removed++;}
        }
        return removed;
    }
    /** Drops sections and ancestors {@code keep} rejects (outside the streaming window); they read as unknown again. */
    public int retain(java.util.function.Predicate<LodNodeKey> keep){
        return retain(pk->keep.test(unpackKey(pk)),keep);
    }
    /** Zero-allocation retain using packed-key predicate; prunes noise table shards before taking world writeLock. */
    public int retain(java.util.function.LongPredicate packedKeep,java.util.function.Predicate<LodNodeKey> overflowKeep){
        int removed=noiseBiomes.retain(packedKeep,overflowKeep);
        writeLock.lock();
        try{
            for(var it=levelZeroHashes.long2LongEntrySet().fastIterator();it.hasNext();)if(!packedKeep.test(it.next().getLongKey()))it.remove();
            for(var it=levelZero.long2ObjectEntrySet().fastIterator();it.hasNext();){
                var e=it.next();if(!packedKeep.test(e.getLongKey())){levelZeroBytes-=e.getValue().bytes();it.remove();}
            }
            if(unpackedLevelZeroHashes!=null)unpackedLevelZeroHashes.keySet().removeIf(key->!overflowKeep.test(key));
            if(unpackedLevelZero!=null)for(var it=unpackedLevelZero.entrySet().iterator();it.hasNext();){
                var e=it.next();if(!overflowKeep.test(e.getKey())){levelZeroBytes-=e.getValue().bytes();it.remove();}
            }
            for(var channel:channels)removed+=retainChannel(channel,packedKeep,overflowKeep);
            for(var it=changedPacked.iterator();it.hasNext();)if(!packedKeep.test(it.nextLong()))it.remove();
            if(changedUnpacked!=null)changedUnpacked.removeIf(key->!overflowKeep.test(key));
            hasChangedAncestors=!changedPacked.isEmpty()||(changedUnpacked!=null&&!changedUnpacked.isEmpty());
            return removed;
        }finally{writeLock.unlock();}
    }

    /**
     * Non-blocking idle demotion: moves oldest inactive {@code HotSlot} entries into compact warm/cold storage.
     * Never mutates {@code HotSlot.cells} in place so off-lock {@code HotSnapshot} readers stay safe.
     */
    public int demoteIdleHot(long idleNanos,int maxSlotsPerChannel){
        if(maxSlotsPerChannel<=0)return 0;
        if(!writeLock.tryLock())return 0;
        int demoted=0;
        try{
            long cutoff=System.nanoTime()-Math.max(0L,idleNanos);
            for(Channel ch:channels){
                int count=0;
                while(!ch.hot.isEmpty()&&count<maxSlotsPerChannel){
                    long ek=ch.hot.firstLongKey();
                    Channel.HotSlot ev=ch.hot.get(ek);
                    if(ev==null){ch.hot.removeFirst();continue;}
                    if(ev.lastWriteNanos>cutoff)break;
                    ch.hot.removeFirst();
                    if(ev.drops!=null){ch.putDropsEncoded(null,ek,ev.drops);ev.drops=null;}
                    if(!ch.ancestors.containsKey(ek)&&!ch.cold.containsKey(ek)){
                        ch.putWarm(ek,ev.compact());
                    }
                    count++;demoted++;
                }
                if(ch.unpackedHot!=null&&!ch.unpackedHot.isEmpty()&&count<maxSlotsPerChannel){
                    var it=ch.unpackedHot.entrySet().iterator();
                    while(it.hasNext()&&count<maxSlotsPerChannel){
                        var e=it.next();
                        Channel.HotSlot ev=e.getValue();
                        if(ev==null){it.remove();continue;}
                        if(ev.lastWriteNanos>cutoff)break;
                        LodNodeKey ek=e.getKey();
                        it.remove();
                        if(ev.drops!=null){ch.putDropsEncoded(ek,LodNodeKey.UNPACKED,ev.drops);ev.drops=null;}
                        if(ch.unpackedAncestors==null)ch.unpackedAncestors=new HashMap<>();
                        if(!ch.unpackedAncestors.containsKey(ek)&&(ch.unpackedCold==null||!ch.unpackedCold.containsKey(ek))){
                            IdNode packedNode=ev.compact();ch.unpackedAncestors.put(ek,packedNode);ch.ancestorBytes+=packedNode.bytes();
                        }
                        count++;demoted++;
                    }
                }
            }
        }finally{writeLock.unlock();}
        if(demoted>0)idleHotDemoted.add(demoted);
        return demoted;
    }

    private record L0Summary(LodNodeKey key,long packed,IdNode node,int[] cells,boolean uniform,int first,boolean hasUnknown,boolean lightSame,int firstLight,int stateMask,L1Reduction l1){
        L0Summary withL1(L1Reduction next){return new L0Summary(key,packed,node,cells,uniform,first,hasUnknown,lightSame,firstLight,stateMask,next);}
    }
    private L0Summary summarize(BatchEntry entry,long packed,boolean uniformVal){
        var key=entry.key();var node=entry.node();int[] cells=entry.cells();var l1=entry.l1();
        if(entry.hasSummary()){
            boolean uniform=cells==null&&node!=null&&node.uniformValue();
            int first=node!=null?node.cell(0):cells[0];
            return new L0Summary(key,packed,node,uniform?null:cells,uniform,first,false,entry.lightSame(),entry.firstLight(),entry.stateMask(),l1);
        }
        if(uniformVal){
            int first=node.cell(0);boolean hasUnknown=first==IdNode.UNKNOWN;
            return new L0Summary(key,packed,node,null,true,first,hasUnknown,true,hasUnknown?0:first&255,hasUnknown?0:palette.flags(first>>>8),null);
        }
        if(node!=null){
            boolean lightSame=node.lightSame();
            int firstLight=node.firstLight();
            int stateMask=node.stateMask(palette);
            boolean hasUnknown=node.hasUnknown();
            boolean uniform=node.uniformValue();
            int[] rawCells=uniform||l1!=null?null:(cells!=null?cells:node.cells());
            return new L0Summary(key,packed,node,rawCells,uniform,node.cell(0),hasUnknown,lightSame,firstLight,stateMask,l1);
        }
        int first=cells[0];boolean uniform=true,hasUnknown=first==IdNode.UNKNOWN,lightSame=true;
        int firstLight=hasUnknown?0:first&255,stateMask=hasUnknown?0:palette.flags(first>>>8);
        int lastState=hasUnknown?IdNode.UNKNOWN:first>>>8;
        for(int i=1;i<IdNode.CELLS;i++){
            int v=cells[i];
            if(v!=first){
                uniform=false;
                if(v==IdNode.UNKNOWN){hasUnknown=true;continue;}
                lightSame&=(v&255)==firstLight;
                int st=v>>>8;
                if(st!=lastState){lastState=st;stateMask|=palette.flags(st);}
            }
        }
        return new L0Summary(key,packed,null,cells,uniform,first,hasUnknown,lightSame,firstLight,stateMask,l1);
    }
    private static final class DirtyChild {
        final LodNodeKey key;
        final long packed;
        final IdNode l0Node;
        final int[] l0Cells;
        final int[] l1Cells;
        final byte[] l1Drops;
        final int rx0,ry0,rz0,rx1,ry1,rz1;
        final boolean octantUniform;
        final int uniformValue;
        final boolean noCandidate;
        DirtyChild(LodNodeKey key,long packed,int[] l0Cells,int rx0,int ry0,int rz0,int rx1,int ry1,int rz1,boolean octantUniform,int uniformValue,boolean noCandidate){
            this(key,packed,null,l0Cells,null,null,rx0,ry0,rz0,rx1,ry1,rz1,octantUniform,uniformValue,noCandidate);
        }
        DirtyChild(LodNodeKey key,long packed,IdNode l0Node,int[] l0Cells,int[] l1Cells,byte[] l1Drops,int rx0,int ry0,int rz0,int rx1,int ry1,int rz1,boolean octantUniform,int uniformValue,boolean noCandidate){
            this.key=key;this.packed=packed;this.l0Node=l0Node;this.l0Cells=l0Cells;this.l1Cells=l1Cells;this.l1Drops=l1Drops;
            this.rx0=rx0;this.ry0=ry0;this.rz0=rz0;this.rx1=rx1;this.ry1=ry1;this.rz1=rz1;
            this.octantUniform=octantUniform;this.uniformValue=uniformValue;this.noCandidate=noCandidate;
        }
    }

    private void insertBatchUnlocked(List<PreparedEntry> batch,byte[] paletteFlags,boolean silent){
        long started=System.nanoTime();
        var activeL0=new Long2ObjectLinkedOpenHashMap<L0Summary>(batch.size());
        ArrayList<L0Summary> unpackedActive=null;
        int[] scratch=null;
        for(var entry:batch){
            var key=entry.key();long packed=entry.packed();var node=entry.node();int[] cells=entry.cells();var section=entry.section();
            inserts.increment();
            int noiseStatus=noiseBiomes.putStatus(key,packed,entry.uniformNoise(),entry.variedNoise());
            boolean noiseChanged=(noiseStatus&2)!=0;
            if(!entry.knownChanged()&&!noiseChanged){
                if(packed!=LodNodeKey.UNPACKED){
                    long previousHash=levelZeroHashes.get(packed);
                    if(previousHash!=0L&&previousHash==entry.hash()){
                        var previous=levelZero.getAndMoveToLast(packed);
                        if(previous!=null
                                ?isSameL0(previous,entry,node,cells,scratch==null?(scratch=new int[IdNode.CELLS]):scratch)
                                :(HASH_DEDUP&&allAncestorsExistLocked(key,packed))){
                            unchanged.increment();continue;
                        }
                    }
                    levelZeroHashes.put(packed,entry.hash());
                }else{
                    Long previousHash=unpackedLevelZeroHashes==null?null:unpackedLevelZeroHashes.get(key);
                    if(previousHash!=null&&previousHash==entry.hash()){
                        var previous=unpackedLevelZero==null?null:unpackedLevelZero.get(key);
                        if(previous!=null
                                ?isSameL0(previous,entry,node,cells,scratch==null?(scratch=new int[IdNode.CELLS]):scratch)
                                :(HASH_DEDUP&&allAncestorsExistLocked(key,LodNodeKey.UNPACKED))){
                            unchanged.increment();continue;
                        }
                    }
                    if(unpackedLevelZeroHashes==null)unpackedLevelZeroHashes=new HashMap<>();
                    unpackedLevelZeroHashes.put(key,entry.hash());
                }
            }else if(entry.knownChanged()&&entry.hash()!=0L){
                // Record precomputed hash (computed off-lock) without adding hashing CPU to the write lock.
                if(packed!=LodNodeKey.UNPACKED)levelZeroHashes.put(packed,entry.hash());
                else{if(unpackedLevelZeroHashes==null)unpackedLevelZeroHashes=new HashMap<>();unpackedLevelZeroHashes.put(key,entry.hash());}
            }
            if(levelZeroBudget>0){
                if(packed!=LodNodeKey.UNPACKED){
                    var replaced=levelZero.putAndMoveToLast(packed,section);if(replaced!=null)levelZeroBytes-=replaced.bytes();
                }else{
                    if(unpackedLevelZero==null)unpackedLevelZero=new LinkedHashMap<>(16,0.75f,true);
                    var replaced=unpackedLevelZero.put(key,section);if(replaced!=null)levelZeroBytes-=replaced.bytes();
                }
                levelZeroBytes+=section.bytes();
            }else evicted.increment();
            if(!silent&&(!reportOnlyChangedAncestors||noiseStatus!=0)){
                markAncestorsChangedLocked(key,packed);
            }
            if(packed!=LodNodeKey.UNPACKED)activeL0.put(packed,entry.summary());
            else{if(unpackedActive==null)unpackedActive=new ArrayList<>(2);unpackedActive.add(entry.summary());}
        }
        if(!activeL0.isEmpty()||unpackedActive!=null){
            long parentStarted=System.nanoTime();
            Collection<L0Summary> summaries;
            if(unpackedActive==null)summaries=activeL0.values();
            else{
                var merged=new ArrayList<L0Summary>(activeL0.size()+unpackedActive.size());
                merged.addAll(activeL0.values());merged.addAll(unpackedActive);summaries=merged;
            }
            if(VIRTUAL_EMPTY_FLUID){
                @SuppressWarnings("unchecked") ArrayList<DirtyChild>[] synLow=new ArrayList[4];
                @SuppressWarnings("unchecked") ArrayList<SyntheticUpper>[] synUp=new ArrayList[TOP+1];
                propagateChannelBatch(channels[SOLID],summaries,paletteFlags,silent,null,synLow,synUp,null,null);
                var fluidSummaries=new ArrayList<L0Summary>(summaries.size());
                for(var s:summaries){
                    boolean hasFl=(s.stateMask()&IdPalette.FLUID)!=0;
                    if(!hasFl){
                        hasFl=s.packed()!=LodNodeKey.UNPACKED?channels[FLUID].hasNode(null,parentPacked(s.packed()))
                                :channels[FLUID].hasNode(s.key().parent(),LodNodeKey.UNPACKED);
                    }
                    if(hasFl)fluidSummaries.add(s);
                }
                propagateChannelBatch(channels[FLUID],fluidSummaries,paletteFlags,silent,channels[SOLID],null,null,synLow,synUp);
            }else{
                for(var channel:channels)propagateChannelBatch(channel,summaries,paletteFlags,silent,null,null,null,null,null);
            }
            parentNanos.add(System.nanoTime()-parentStarted);
        }
        while(levelZeroBytes>levelZeroBudget&&!levelZero.isEmpty()){
            levelZeroBytes-=levelZero.removeFirst().bytes();evicted.increment();
        }
        while(levelZeroBytes>levelZeroBudget&&unpackedLevelZero!=null&&!unpackedLevelZero.isEmpty()){
            var eldest=unpackedLevelZero.entrySet().iterator().next();
            levelZeroBytes-=eldest.getValue().bytes();unpackedLevelZero.remove(eldest.getKey());evicted.increment();
        }
        insertNanos.add(System.nanoTime()-started);
    }

    private static final ThreadLocal<int[]> HASH_SCRATCH=ThreadLocal.withInitial(()->new int[IdNode.CELLS]);

    /** Computes the 64-bit L0 cell content hash off-lock for pre-staging pipelines ({@link IdSectionStore}, warm fill). */
    public static long computeEntryHash(IdNode node,int[] cells){
        if(cells==null&&node!=null&&node.uniformValue())return uniformHash(node.cell(0))|1L;
        int[] src=cells!=null?cells:node.cellsInto(HASH_SCRATCH.get());
        return hash(src)|1L;
    }

    private boolean allAncestorsExistLocked(LodNodeKey key,long packed){
        Channel solid=channels[SOLID];
        if(packed!=LodNodeKey.UNPACKED){
            long ap=packed;
            for(int level=1;level<=TOP;level++){
                ap=parentPacked(ap);
                if(!solid.hasNode(null,ap))return false;
            }
            return true;
        }
        LodNodeKey ancestor=key;
        for(int level=1;level<=TOP;level++){
            ancestor=ancestor.parent();
            if(!solid.hasNode(ancestor,ancestor.packed()))return false;
        }
        return true;
    }

    private static boolean isSameL0(Section previous,PreparedEntry entry,IdNode node,int[] cells,int[] scratch){
        return isSameL0Cells(previous,entry.uniformValue(),node,cells,scratch);
    }

    private static boolean isSameL0Cells(Section previous,boolean uniformValue,IdNode node,int[] cells,int[] scratch){
        if(previous==null)return true;
        if(uniformValue){
            var prevNode=previous.node();
            if(prevNode!=null&&prevNode.uniformValue())return prevNode.cell(0)==node.cell(0);
            return Arrays.equals(previous.cells(),node.cellsInto(scratch));
        }
        int[] cmpCells=cells!=null?cells:node.cellsInto(scratch);
        return Arrays.equals(previous.cells(),cmpCells);
    }

    /** Read-only check whether L0 section {@code key} already exists in the pyramid with matching cells, noise biomes and ancestors. */
    public boolean isUnchangedL0(LodNodeKey key,long contentHash,IdNode node,int[] cells,int[] noise){
        if(key==null||key.level()!=0||contentHash==0L||noise==null||noise.length==0||!HASH_DEDUP)return false;
        long packed=key.packed();
        if(!noiseBiomes.matches(key,packed,noise))return false;
        readLock.lock();
        try{
            if(packed!=LodNodeKey.UNPACKED){
                long previousHash=levelZeroHashes.get(packed);
                if(previousHash==0L||previousHash!=contentHash)return false;
                var previous=levelZero.get(packed);
                if(previous!=null&&node!=null){
                    return isSameL0Cells(previous,node.uniformValue(),node,cells,HASH_SCRATCH.get());
                }
                return allAncestorsExistLocked(key,packed);
            }else{
                Long previousHash=unpackedLevelZeroHashes==null?null:unpackedLevelZeroHashes.get(key);
                if(previousHash==null||previousHash!=contentHash)return false;
                var previous=unpackedLevelZero==null?null:unpackedLevelZero.get(key);
                if(previous!=null&&node!=null){
                    return isSameL0Cells(previous,node.uniformValue(),node,cells,HASH_SCRATCH.get());
                }
                return allAncestorsExistLocked(key,LodNodeKey.UNPACKED);
            }
        }finally{readLock.unlock();}
    }

    /** Records pre-filtered unchanged L0 sections so insert/dedup counters stay consistent. */
    public void recordExternalUnchanged(long count){
        if(count>0L){
            inserts.add(count);
            unchanged.add(count);
        }
    }

    private void propagateChannelBatch(Channel channel,Collection<L0Summary> summaries,byte[] paletteFlags,boolean silent,Channel solidFallback,
                                       ArrayList<DirtyChild>[] outSynLow,ArrayList<SyntheticUpper>[] outSynUp,
                                       ArrayList<DirtyChild>[] inSynLow,ArrayList<SyntheticUpper>[] inSynUp){
        boolean trackDrops=channel.flag==IdPalette.FLUID;
        Channel fluidPeer=outSynLow!=null?channels[FLUID]:null;
        var curDirty=new ArrayList<DirtyChild>(summaries.size());
        for(var s:summaries){
            boolean octantUniform=s.uniform()||(!s.hasUnknown()&&s.lightSame()&&(s.stateMask()&channel.flag)==0);
            int uniformValue=0;
            if(octantUniform){
                if(s.uniform()){
                    int first=s.first();
                    if(first==IdNode.UNKNOWN)uniformValue=IdNode.UNKNOWN;
                    else{int st=first>>>8;int fl=st<paletteFlags.length?paletteFlags[st]:0;uniformValue=(fl&channel.flag)!=0?first:(EMPTY_STATE<<8|(first&255));}
                }else uniformValue=(EMPTY_STATE<<8|s.firstLight());
            }
            boolean noCandidate=(s.stateMask()&channel.flag)==0;
            var l1=s.l1();
            int[] l1Cells=l1==null?null:(channel.flag==IdPalette.SOLID?l1.solid():l1.fluid());
            byte[] l1Drops=l1==null||!trackDrops?null:l1.fluidDrops();
            curDirty.add(new DirtyChild(s.key(),s.packed(),s.node(),s.cells(),l1Cells,l1Drops,0,0,0,15,15,15,octantUniform,uniformValue,noCandidate));
        }
        for(int level=1;level<=3;level++){
            if(inSynLow!=null&&level>=2&&inSynLow[level-1]!=null&&!inSynLow[level-1].isEmpty())curDirty.addAll(inSynLow[level-1]);
            if(curDirty.isEmpty()){curDirty=new ArrayList<>();continue;}
            boolean levelZeroChild=level==1;
            int childCellSize=1<<(level-1);
            var groups=new Long2ObjectLinkedOpenHashMap<ArrayList<DirtyChild>>(curDirty.size());
            LinkedHashMap<LodNodeKey,ArrayList<DirtyChild>> unpackedGroups=null;
            for(var d:curDirty){
                if(d.packed!=LodNodeKey.UNPACKED){
                    long pp=parentPacked(d.packed);
                    var list=groups.get(pp);if(list==null){list=new ArrayList<>(4);groups.put(pp,list);}
                    list.add(d);
                }else{
                    var pk=d.key.parent();
                    if(unpackedGroups==null)unpackedGroups=new LinkedHashMap<>(4);
                    unpackedGroups.computeIfAbsent(pk,k->new ArrayList<>(4)).add(d);
                }
            }
            var nextDirty=new ArrayList<DirtyChild>(groups.size()+(unpackedGroups==null?0:unpackedGroups.size()));
            for(var it=groups.long2ObjectEntrySet().fastIterator();it.hasNext();){
                var group=it.next();
                propagateGroup(channel,level,levelZeroChild,childCellSize,trackDrops,fluidPeer,solidFallback,paletteFlags,silent,outSynLow,outSynUp,nextDirty,null,group.getLongKey(),group.getValue());
            }
            if(unpackedGroups!=null){
                for(var group:unpackedGroups.entrySet()){
                    var pk=group.getKey();
                    propagateGroup(channel,level,levelZeroChild,childCellSize,trackDrops,fluidPeer,solidFallback,paletteFlags,silent,outSynLow,outSynUp,nextDirty,pk,pk.packed(),group.getValue());
                }
            }
            curDirty=nextDirty;
        }
        if(curDirty.isEmpty()){
            boolean anyUp=false;if(inSynUp!=null)for(int l=4;l<=TOP;l++)if(inSynUp[l]!=null&&!inSynUp[l].isEmpty()){anyUp=true;break;}
            if(!anyUp)return;
        }
        var curUpper=new Long2ObjectLinkedOpenHashMap<long[]>(Math.max(4,curDirty.size()));
        LinkedHashMap<LodNodeKey,long[]> unpackedUpper=null;
        for(var d:curDirty){
            if(d.packed!=LodNodeKey.UNPACKED){
                long pp=parentPacked(d.packed);
                long[] bits=curUpper.get(pp);if(bits==null){bits=new long[64];curUpper.put(pp,bits);}
                int octOff=packedOctant(d.packed)<<3;
                int x0=d.rx0>>1,x1=d.rx1>>1,y0=d.ry0>>1,y1=d.ry1>>1,z0=d.rz0>>1,z1=d.rz1>>1;
                for(int y=y0;y<=y1;y++)for(int z=z0;z<=z1;z++)for(int x=x0;x<=x1;x++){
                    int bit=x|(z<<3)|(y<<6);
                    bits[octOff+(bit>>>6)]|=1L<<(bit&63);
                }
            }else{
                var pk=d.key.parent();
                if(unpackedUpper==null)unpackedUpper=new LinkedHashMap<>(4);
                long[] bits=unpackedUpper.computeIfAbsent(pk,k->new long[64]);
                int oct=(d.key.x()&1)|((d.key.z()&1)<<1)|((d.key.y()&1)<<2),octOff=oct<<3;
                int x0=d.rx0>>1,x1=d.rx1>>1,y0=d.ry0>>1,y1=d.ry1>>1,z0=d.rz0>>1,z1=d.rz1>>1;
                for(int y=y0;y<=y1;y++)for(int z=z0;z<=z1;z++)for(int x=x0;x<=x1;x++){
                    int bit=x|(z<<3)|(y<<6);
                    bits[octOff+(bit>>>6)]|=1L<<(bit&63);
                }
            }
        }
        for(int level=4;level<=TOP;level++){
            if(inSynUp!=null&&inSynUp[level]!=null){
                for(var syn:inSynUp[level]){
                    if(syn.grandPacked!=LodNodeKey.UNPACKED){
                        long[] bits=curUpper.get(syn.grandPacked);if(bits==null){bits=new long[64];curUpper.put(syn.grandPacked,bits);}
                        int octOff=syn.grandOct<<3;for(int w=0;w<8;w++)bits[octOff+w]|=syn.bits[w];
                    }else{
                        if(unpackedUpper==null)unpackedUpper=new LinkedHashMap<>(4);
                        long[] bits=unpackedUpper.computeIfAbsent(syn.grandKey,k->new long[64]);
                        int octOff=syn.grandOct<<3;for(int w=0;w<8;w++)bits[octOff+w]|=syn.bits[w];
                    }
                }
            }
            if(curUpper.isEmpty()&&(unpackedUpper==null||unpackedUpper.isEmpty())){
                if(inSynUp==null)break;
                boolean more=false;for(int l=level+1;l<=TOP;l++)if(inSynUp[l]!=null){more=true;break;}
                if(!more)break;
                curUpper=new Long2ObjectLinkedOpenHashMap<>();continue;
            }
            int childCellSize=1<<(level-1);
            var nextUpper=level<TOP?new Long2ObjectLinkedOpenHashMap<long[]>(Math.max(4,curUpper.size())):null;
            LinkedHashMap<LodNodeKey,long[]> nextUnpacked=null;
            for(var it=curUpper.long2ObjectEntrySet().fastIterator();it.hasNext();){
                var group=it.next();
                long parentPacked=group.getLongKey();long[] octBits=group.getValue();
                int[] parent=channel.hotCells(null,parentPacked,solidFallback);
                byte[] parentDrops=trackDrops?channel.lookupDrops(null,parentPacked):null;
                boolean parentChanged=false;
                long grandPacked=nextUpper!=null?parentPacked(parentPacked):LodNodeKey.UNPACKED;
                int grandOct=nextUpper!=null?packedOctant(parentPacked):0;
                int grandOff=grandOct<<3;long[] grandBits=null;
                boolean trackSynGrand=outSynUp!=null&&grandPacked!=LodNodeKey.UNPACKED&&!fluidPeer.hasNode(null,parentPacked)&&fluidPeer.hasNode(null,grandPacked);
                for(int o=0;o<8;o++){
                    int octOff=o<<3;
                    if((octBits[octOff]|octBits[octOff+1]|octBits[octOff+2]|octBits[octOff+3]
                            |octBits[octOff+4]|octBits[octOff+5]|octBits[octOff+6]|octBits[octOff+7])==0)continue;
                    long childPacked=childPacked(parentPacked,o);
                    boolean fluidDryChild=solidFallback!=null&&!channel.hasNode(null,childPacked);
                    int[] child;byte[] childDrops;
                    if(fluidDryChild){child=solidFallback.readExistingCells(null,childPacked,childScratch);childDrops=null;}
                    else{child=channel.readExistingCells(null,childPacked,childScratch);channel.touchHot(null,parentPacked);childDrops=trackDrops?channel.lookupDrops(null,childPacked):null;}
                    int ox=(o&1)*8,oy=(o>>>2)*8,oz=((o>>>1)&1)*8;
                    for(int w=0;w<8;w++){
                        long word=octBits[octOff+w];
                        while(word!=0){
                            int tz=Long.numberOfTrailingZeros(word);
                            word&=word-1;
                            int local=(w<<6)|tz;
                            int lx=local&7,lz=(local>>>3)&7,ly=local>>>6;
                            int px=ox+lx,py=oy+ly,pz=oz+lz;
                            int at=px+(pz<<4)+(py<<8);
                            int cx=lx<<1,cy=ly<<1,cz=lz<<1;
                            int value=fluidDryChild?emptyRepresentative(child,cx+cz*16+cy*256):representative(child,cx,cy,cz,0,paletteFlags);
                            boolean diff=parent[at]!=value;
                            if(diff)parent[at]=value;
                            if(trackDrops){
                                int drop=fluidDryChild?0:computeFluidDrop(paletteFlags,value,child,childDrops,cx,cy,cz,childCellSize,false,channel.flag);
                                if(drop!=0){
                                    if(parentDrops==null){parentDrops=new byte[4096];channel.putDrops(null,parentPacked,parentDrops);}
                                    if((parentDrops[at]&255)!=drop){parentDrops[at]=(byte)drop;diff=true;}
                                }else if(parentDrops!=null&&parentDrops[at]!=0){parentDrops[at]=0;diff=true;}
                            }
                            if(diff){
                                parentChanged=true;
                                if(nextUpper!=null){
                                    if(grandBits==null){grandBits=nextUpper.get(grandPacked);if(grandBits==null){grandBits=new long[64];nextUpper.put(grandPacked,grandBits);}}
                                    int gBit=(px>>>1)|((pz>>>1)<<3)|((py>>>1)<<6);
                                    grandBits[grandOff+(gBit>>>6)]|=1L<<(gBit&63);
                                }
                            }
                        }
                    }
                }
                if(!parentChanged)continue;
                channel.invalidate(null,parentPacked);parentUpdates.increment();
                if(!silent)markAncestorChangedLocked(null,parentPacked);
                if(trackSynGrand&&grandBits!=null){
                    var list=outSynUp[level+1];if(list==null)outSynUp[level+1]=list=new ArrayList<>();
                    list.add(new SyntheticUpper(null,grandPacked,grandOct,Arrays.copyOfRange(grandBits,grandOff,grandOff+8)));
                }
            }
            if(unpackedUpper!=null){
                for(var group:unpackedUpper.entrySet()){
                    var parentKey=group.getKey();long parentPacked=parentKey.packed();long[] octBits=group.getValue();
                    int[] parent=channel.hotCells(parentKey,parentPacked,solidFallback);
                    byte[] parentDrops=trackDrops?channel.lookupDrops(parentKey,parentPacked):null;
                    boolean parentChanged=false;
                    LodNodeKey grandKey=level<TOP?parentKey.parent():null;long grandPacked=grandKey==null?LodNodeKey.UNPACKED:grandKey.packed();
                    int grandOct=grandKey!=null?((parentKey.x()&1)|((parentKey.z()&1)<<1)|((parentKey.y()&1)<<2)):0;
                    int grandOff=grandOct<<3;long[] grandBits=null;
                    boolean trackSynGrand=outSynUp!=null&&grandKey!=null&&!fluidPeer.hasNode(parentKey,parentPacked)&&fluidPeer.hasNode(grandKey,grandPacked);
                    for(int o=0;o<8;o++){
                        int octOff=o<<3;
                        if((octBits[octOff]|octBits[octOff+1]|octBits[octOff+2]|octBits[octOff+3]
                                |octBits[octOff+4]|octBits[octOff+5]|octBits[octOff+6]|octBits[octOff+7])==0)continue;
                        var childKey=new LodNodeKey(level-1,parentKey.x()*2+(o&1),parentKey.y()*2+(o>>>2),parentKey.z()*2+((o>>>1)&1));
                        long childPacked=childKey.packed();
                        boolean fluidDryChild=solidFallback!=null&&!channel.hasNode(childKey,childPacked);
                        int[] child;byte[] childDrops;
                        if(fluidDryChild){child=solidFallback.readExistingCells(childKey,childPacked,childScratch);childDrops=null;}
                        else{child=channel.readExistingCells(childKey,childPacked,childScratch);childDrops=trackDrops?channel.lookupDrops(childKey,childPacked):null;}
                        int ox=(o&1)*8,oy=(o>>>2)*8,oz=((o>>>1)&1)*8;
                        for(int w=0;w<8;w++){
                            long word=octBits[octOff+w];
                            while(word!=0){
                                int tz=Long.numberOfTrailingZeros(word);word&=word-1;
                                int local=(w<<6)|tz,lx=local&7,lz=(local>>>3)&7,ly=local>>>6;
                                int px=ox+lx,py=oy+ly,pz=oz+lz,at=px+(pz<<4)+(py<<8),cx=lx<<1,cy=ly<<1,cz=lz<<1;
                                int value=fluidDryChild?emptyRepresentative(child,cx+cz*16+cy*256):representative(child,cx,cy,cz,0,paletteFlags);
                                boolean diff=parent[at]!=value;
                                if(diff)parent[at]=value;
                                if(trackDrops){
                                    int drop=fluidDryChild?0:computeFluidDrop(paletteFlags,value,child,childDrops,cx,cy,cz,childCellSize,false,channel.flag);
                                    if(drop!=0){
                                        if(parentDrops==null){parentDrops=new byte[4096];channel.putDrops(parentKey,parentPacked,parentDrops);}
                                        if((parentDrops[at]&255)!=drop){parentDrops[at]=(byte)drop;diff=true;}
                                    }else if(parentDrops!=null&&parentDrops[at]!=0){parentDrops[at]=0;diff=true;}
                                }
                                if(diff){
                                    parentChanged=true;
                                    if(level<TOP){
                                        if(grandPacked!=LodNodeKey.UNPACKED){
                                            if(grandBits==null){grandBits=nextUpper.get(grandPacked);if(grandBits==null){grandBits=new long[64];nextUpper.put(grandPacked,grandBits);}}
                                        }else{
                                            if(nextUnpacked==null)nextUnpacked=new LinkedHashMap<>(4);
                                            if(grandBits==null)grandBits=nextUnpacked.computeIfAbsent(grandKey,k->new long[64]);
                                        }
                                        int gBit=(px>>>1)|((pz>>>1)<<3)|((py>>>1)<<6);
                                        grandBits[grandOff+(gBit>>>6)]|=1L<<(gBit&63);
                                    }
                                }
                            }
                        }
                    }
                    if(!parentChanged)continue;
                    channel.invalidate(parentKey,parentPacked);parentUpdates.increment();
                    if(!silent)markAncestorChangedLocked(parentKey,parentPacked);
                    if(trackSynGrand&&grandBits!=null){
                        var list=outSynUp[level+1];if(list==null)outSynUp[level+1]=list=new ArrayList<>();
                        list.add(new SyntheticUpper(grandKey,grandPacked,grandOct,Arrays.copyOfRange(grandBits,grandOff,grandOff+8)));
                    }
                }
            }
            curUpper=nextUpper;unpackedUpper=nextUnpacked;
        }
    }

    private void propagateGroup(Channel channel,int level,boolean levelZeroChild,int childCellSize,boolean trackDrops,
                                Channel fluidPeer,Channel solidFallback,byte[] paletteFlags,boolean silent,
                                ArrayList<DirtyChild>[] outSynLow,ArrayList<SyntheticUpper>[] outSynUp,ArrayList<DirtyChild> nextDirty,
                                LodNodeKey parentKey,long parentPacked,ArrayList<DirtyChild> children){
        int[] parent=channel.hotCells(parentKey,parentPacked,solidFallback);
        byte[] parentDrops=trackDrops?channel.lookupDrops(parentKey,parentPacked):null;
        boolean parentChanged=false;
        int pMinX=16,pMinY=16,pMinZ=16,pMaxX=-1,pMaxY=-1,pMaxZ=-1;
        for(var c:children){
            int cxCoord=c.packed!=LodNodeKey.UNPACKED?packedX(c.packed):c.key.x();
            int cyCoord=c.packed!=LodNodeKey.UNPACKED?packedY(c.packed):c.key.y();
            int czCoord=c.packed!=LodNodeKey.UNPACKED?packedZ(c.packed):c.key.z();
            int ox=(cxCoord&1)*8,oy=(cyCoord&1)*8,oz=(czCoord&1)*8;
            int x0=c.rx0>>1,x1=c.rx1>>1,y0=c.ry0>>1,y1=c.ry1>>1,z0=c.rz0>>1,z1=c.rz1>>1;
            int cMinX=16,cMinY=16,cMinZ=16,cMaxX=-1,cMaxY=-1,cMaxZ=-1;
            if(c.octantUniform&&(c.rx0&1)==0&&(c.ry0&1)==0&&(c.rz0&1)==0&&(c.rx1&1)==1&&(c.ry1&1)==1&&(c.rz1&1)==1){
                int val=c.uniformValue;
                if(parentDrops==null){
                    for(int y=y0;y<=y1;y++){
                        int pyOff=(oy+y)*256;boolean yDiff=false;
                        for(int z=z0;z<=z1;z++){
                            int pRow=(oz+z)*16+pyOff+ox,rMinX=16,rMaxX=-1;
                            for(int x=x0;x<=x1;x++){
                                int at=pRow+x;
                                if(parent[at]!=val){parent[at]=val;if(rMaxX<0)rMinX=ox+x;rMaxX=ox+x;}
                            }
                            if(rMaxX>=0){
                                if(rMinX<cMinX)cMinX=rMinX;if(rMaxX>cMaxX)cMaxX=rMaxX;
                                int pz=oz+z;if(pz<cMinZ)cMinZ=pz;if(pz>cMaxZ)cMaxZ=pz;
                                yDiff=true;
                            }
                        }
                        if(yDiff){int py=oy+y;if(cMaxY<0)cMinY=py;cMaxY=py;parentChanged=true;}
                    }
                }else{
                    for(int y=y0;y<=y1;y++){
                        int pyOff=(oy+y)*256;boolean yDiff=false;
                        for(int z=z0;z<=z1;z++){
                            int pRow=(oz+z)*16+pyOff+ox,rMinX=16,rMaxX=-1;
                            for(int x=x0;x<=x1;x++){
                                int at=pRow+x;
                                if(parent[at]!=val||parentDrops[at]!=0){parent[at]=val;parentDrops[at]=0;if(rMaxX<0)rMinX=ox+x;rMaxX=ox+x;}
                            }
                            if(rMaxX>=0){
                                if(rMinX<cMinX)cMinX=rMinX;if(rMaxX>cMaxX)cMaxX=rMaxX;
                                int pz=oz+z;if(pz<cMinZ)cMinZ=pz;if(pz>cMaxZ)cMaxZ=pz;
                                yDiff=true;
                            }
                        }
                        if(yDiff){int py=oy+y;if(cMaxY<0)cMinY=py;cMaxY=py;parentChanged=true;}
                    }
                }
            }else if(levelZeroChild&&c.l1Cells!=null){
                int[] l1=c.l1Cells;byte[] l1Drops=c.l1Drops;
                if(l1Drops==null&&parentDrops==null){
                    for(int y=0;y<8;y++){
                        int pyOff=(oy+y)*256,lBase=y<<6;boolean yDiff=false;
                        for(int z=0;z<8;z++){
                            int pRow=(oz+z)*16+pyOff+ox,lzBase=lBase|(z<<3),diffMask=0;
                            for(int x=0;x<8;x++){
                                int v=l1[lzBase+x];
                                if(parent[pRow+x]!=v){parent[pRow+x]=v;diffMask|=1<<x;}
                            }
                            if(diffMask!=0){
                                int rMinX=ox+Integer.numberOfTrailingZeros(diffMask);
                                int rMaxX=ox+(31-Integer.numberOfLeadingZeros(diffMask));
                                if(rMinX<cMinX)cMinX=rMinX;if(rMaxX>cMaxX)cMaxX=rMaxX;
                                int pz=oz+z;if(pz<cMinZ)cMinZ=pz;if(pz>cMaxZ)cMaxZ=pz;
                                yDiff=true;
                            }
                        }
                        if(yDiff){int py=oy+y;if(cMaxY<0)cMinY=py;cMaxY=py;parentChanged=true;}
                    }
                }else{
                    for(int y=0;y<8;y++){
                        int pyOff=(oy+y)*256,lBase=y<<6;boolean yDiff=false;
                        for(int z=0;z<8;z++){
                            int pRow=(oz+z)*16+pyOff+ox,lzBase=lBase|(z<<3),rMinX=16,rMaxX=-1;
                            for(int x=0;x<8;x++){
                                int at=pRow+x,idx=lzBase|x,v=l1[idx];
                                boolean diff=parent[at]!=v;
                                if(diff)parent[at]=v;
                                if(trackDrops){
                                    int drop=l1Drops==null?0:Byte.toUnsignedInt(l1Drops[idx]);
                                    if(drop!=0){
                                        if(parentDrops==null){parentDrops=new byte[4096];channel.putDrops(parentKey,parentPacked,parentDrops);}
                                        if((parentDrops[at]&255)!=drop){parentDrops[at]=(byte)drop;diff=true;}
                                    }else if(parentDrops!=null&&parentDrops[at]!=0){parentDrops[at]=0;diff=true;}
                                }
                                if(diff){if(rMaxX<0)rMinX=ox+x;rMaxX=ox+x;}
                            }
                            if(rMaxX>=0){
                                if(rMinX<cMinX)cMinX=rMinX;if(rMaxX>cMaxX)cMaxX=rMaxX;
                                int pz=oz+z;if(pz<cMinZ)cMinZ=pz;if(pz>cMaxZ)cMaxZ=pz;
                                yDiff=true;
                            }
                        }
                        if(yDiff){int py=oy+y;if(cMaxY<0)cMinY=py;cMaxY=py;parentChanged=true;}
                    }
                }
            }else if(levelZeroChild&&c.noCandidate){
                int[] child=c.l0Cells!=null?c.l0Cells:c.l0Node.cellsInto(childScratch);
                if(parentDrops==null){
                    for(int y=y0;y<=y1;y++){
                        int pyOff=(oy+y)*256,cyBase=(y*2)*256;boolean yDiff=false;
                        for(int z=z0;z<=z1;z++){
                            int pRow=(oz+z)*16+pyOff+ox,czBase=cyBase+(z*2)*16,rMinX=16,rMaxX=-1;
                            for(int x=x0;x<=x1;x++){
                                int at=pRow+x,v=emptyRepresentative(child,czBase+x*2);
                                if(parent[at]!=v){parent[at]=v;if(rMaxX<0)rMinX=ox+x;rMaxX=ox+x;}
                            }
                            if(rMaxX>=0){
                                if(rMinX<cMinX)cMinX=rMinX;if(rMaxX>cMaxX)cMaxX=rMaxX;
                                int pz=oz+z;if(pz<cMinZ)cMinZ=pz;if(pz>cMaxZ)cMaxZ=pz;
                                yDiff=true;
                            }
                        }
                        if(yDiff){int py=oy+y;if(cMaxY<0)cMinY=py;cMaxY=py;parentChanged=true;}
                    }
                }else{
                    for(int y=y0;y<=y1;y++){
                        int pyOff=(oy+y)*256,cyBase=(y*2)*256;boolean yDiff=false;
                        for(int z=z0;z<=z1;z++){
                            int pRow=(oz+z)*16+pyOff+ox,czBase=cyBase+(z*2)*16,rMinX=16,rMaxX=-1;
                            for(int x=x0;x<=x1;x++){
                                int at=pRow+x,v=emptyRepresentative(child,czBase+x*2);
                                if(parent[at]!=v||parentDrops[at]!=0){parent[at]=v;parentDrops[at]=0;if(rMaxX<0)rMinX=ox+x;rMaxX=ox+x;}
                            }
                            if(rMaxX>=0){
                                if(rMinX<cMinX)cMinX=rMinX;if(rMaxX>cMaxX)cMaxX=rMaxX;
                                int pz=oz+z;if(pz<cMinZ)cMinZ=pz;if(pz>cMaxZ)cMaxZ=pz;
                                yDiff=true;
                            }
                        }
                        if(yDiff){int py=oy+y;if(cMaxY<0)cMinY=py;cMaxY=py;parentChanged=true;}
                    }
                }
            }else{
                boolean fluidDryChild=!levelZeroChild&&solidFallback!=null&&!channel.hasNode(c.key,c.packed);
                int[] child;byte[] childDrops;
                if(levelZeroChild){child=c.l0Cells!=null?c.l0Cells:c.l0Node.cellsInto(childScratch);childDrops=null;}
                else if(fluidDryChild){child=solidFallback.readExistingCells(c.key,c.packed,childScratch);childDrops=null;}
                else{child=channel.readExistingCells(c.key,c.packed,childScratch);childDrops=trackDrops?channel.lookupDrops(c.key,c.packed):null;}
                if(fluidDryChild){
                    for(int y=y0;y<=y1;y++){
                        int pyOff=(oy+y)*256,cyBase=(y*2)*256;boolean yDiff=false;
                        for(int z=z0;z<=z1;z++){
                            int pRow=(oz+z)*16+pyOff+ox,czBase=cyBase+(z*2)*16,rMinX=16,rMaxX=-1;
                            for(int x=x0;x<=x1;x++){
                                int at=pRow+x,v=emptyRepresentative(child,czBase+x*2);
                                if(parent[at]!=v||(parentDrops!=null&&parentDrops[at]!=0)){
                                    parent[at]=v;if(parentDrops!=null)parentDrops[at]=0;
                                    if(rMaxX<0)rMinX=ox+x;rMaxX=ox+x;
                                }
                            }
                            if(rMaxX>=0){
                                if(rMinX<cMinX)cMinX=rMinX;if(rMaxX>cMaxX)cMaxX=rMaxX;
                                int pz=oz+z;if(pz<cMinZ)cMinZ=pz;if(pz>cMaxZ)cMaxZ=pz;
                                yDiff=true;
                            }
                        }
                        if(yDiff){int py=oy+y;if(cMaxY<0)cMinY=py;cMaxY=py;parentChanged=true;}
                    }
                }else{
                    int flag=levelZeroChild?channel.flag:0;
                    for(int y=y0;y<=y1;y++){
                        int pyOff=(oy+y)*256,cyBase=(y*2)*256;boolean yDiff=false;
                        for(int z=z0;z<=z1;z++){
                            int pRow=(oz+z)*16+pyOff+ox,czBase=cyBase+(z*2)*16,rMinX=16,rMaxX=-1;
                            for(int x=x0;x<=x1;x++){
                                int at=pRow+x,cx=x*2,cy=y*2,cz=z*2;
                                int value=representative(child,cx,cy,cz,flag,paletteFlags);
                                boolean diff=parent[at]!=value;
                                if(diff)parent[at]=value;
                                if(trackDrops){
                                    int drop=computeFluidDrop(paletteFlags,value,child,childDrops,cx,cy,cz,childCellSize,levelZeroChild,channel.flag);
                                    if(drop!=0){
                                        if(parentDrops==null){parentDrops=new byte[4096];channel.putDrops(parentKey,parentPacked,parentDrops);}
                                        if((parentDrops[at]&255)!=drop){parentDrops[at]=(byte)drop;diff=true;}
                                    }else if(parentDrops!=null&&parentDrops[at]!=0){parentDrops[at]=0;diff=true;}
                                }
                                if(diff){if(rMaxX<0)rMinX=ox+x;rMaxX=ox+x;}
                            }
                            if(rMaxX>=0){
                                if(rMinX<cMinX)cMinX=rMinX;if(rMaxX>cMaxX)cMaxX=rMaxX;
                                int pz=oz+z;if(pz<cMinZ)cMinZ=pz;if(pz>cMaxZ)cMaxZ=pz;
                                yDiff=true;
                            }
                        }
                        if(yDiff){int py=oy+y;if(cMaxY<0)cMinY=py;cMaxY=py;parentChanged=true;}
                    }
                }
            }
            if(cMaxX<0)continue;
            if(cMinX<pMinX)pMinX=cMinX;if(cMaxX>pMaxX)pMaxX=cMaxX;
            if(cMinY<pMinY)pMinY=cMinY;if(cMaxY>pMaxY)pMaxY=cMaxY;
            if(cMinZ<pMinZ)pMinZ=cMinZ;if(cMaxZ>pMaxZ)pMaxZ=cMaxZ;
            if(parentKey==null&&parentPacked==LodNodeKey.UNPACKED)throw new IllegalStateException("Missing parent key");
            if(c.octantUniform&&level<3){
                int px0=ox+x0,px1=ox+x1,py0=oy+y0,py1=oy+y1,pz0=oz+z0,pz1=oz+z1;
                nextDirty.add(new DirtyChild(parentKey,parentPacked,null,px0,py0,pz0,px1,py1,pz1,true,c.uniformValue,false));
            }else{
                nextDirty.add(new DirtyChild(parentKey,parentPacked,null,cMinX,cMinY,cMinZ,cMaxX,cMaxY,cMaxZ,false,0,false));
            }
        }
        if(!parentChanged)return;
        channel.invalidate(parentKey,parentPacked);parentUpdates.increment();
        if(!silent)markAncestorChangedLocked(parentKey,parentPacked);
        if(fluidPeer!=null&&!fluidPeer.hasNode(parentKey,parentPacked)){
            long gp=parentPacked!=LodNodeKey.UNPACKED?parentPacked(parentPacked):LodNodeKey.UNPACKED;
            LodNodeKey gk=gp!=LodNodeKey.UNPACKED?null:(parentKey!=null?parentKey.parent():unpackKey(parentPacked).parent());
            if(fluidPeer.hasNode(gk,gp)){
                if(level<3){
                    var syn=outSynLow[level];if(syn==null)outSynLow[level]=syn=new ArrayList<>();
                    syn.add(new DirtyChild(parentKey,parentPacked,null,pMinX,pMinY,pMinZ,pMaxX,pMaxY,pMaxZ,false,0,true));
                }else{
                    var pKey=parentKey!=null?parentKey:unpackKey(parentPacked);
                    long[] bits=new long[8];
                    int x0=pMinX>>1,x1=pMaxX>>1,y0=pMinY>>1,y1=pMaxY>>1,z0=pMinZ>>1,z1=pMaxZ>>1;
                    for(int y=y0;y<=y1;y++)for(int z=z0;z<=z1;z++)for(int x=x0;x<=x1;x++){
                        int bit=x|(z<<3)|(y<<6);bits[bit>>>6]|=1L<<(bit&63);
                    }
                    int oct=(pKey.x()&1)|((pKey.z()&1)<<1)|((pKey.y()&1)<<2);
                    long grandPacked=pKey.parent().packed();
                    var list=outSynUp[4];if(list==null)outSynUp[4]=list=new ArrayList<>();
                    list.add(new SyntheticUpper(grandPacked==LodNodeKey.UNPACKED?pKey.parent():null,grandPacked,oct,bits));
                }
            }
        }
    }

    public static final long HASH_K0=0x9E3779B97F4A7C15L,HASH_K1=0xBF58476D1CE4E5B9L,HASH_K2=0x94D049BB133111EBL,HASH_K3=0xD6E8FEB86659FD93L;
    public static long finalizeEntryHash(long h0,long h1,long h2,long h3){
        return finalizeHash(h0,h1,h2,h3)|1L;
    }
    private static long finalizeHash(long h0,long h1,long h2,long h3){
        long h=h0^Long.rotateLeft(h1,13)^Long.rotateLeft(h2,29)^Long.rotateLeft(h3,47);
        h^=h>>>31;h*=HASH_K1;h^=h>>>29;
        return h;
    }
    private static final class UniformHashCache {
        final int[] keys=new int[64];
        final long[] vals=new long[64];
        final boolean[] valid=new boolean[64];
    }
    private static final ThreadLocal<UniformHashCache> UNIFORM_HASH_CACHE=ThreadLocal.withInitial(UniformHashCache::new);
    private static long uniformHash(int value){
        var cache=UNIFORM_HASH_CACHE.get();
        int slot=(value*0x9E3779B1)>>>26;
        if(cache.valid[slot]&&cache.keys[slot]==value)return cache.vals[slot];
        long h0=HASH_K0,h1=HASH_K1,h2=HASH_K2,h3=HASH_K3;
        for(int i=0;i<IdNode.CELLS;i+=4){
            h0=(h0^value)*HASH_K1;h1=(h1^value)*HASH_K1;h2=(h2^value)*HASH_K1;h3=(h3^value)*HASH_K1;
        }
        long res=finalizeHash(h0,h1,h2,h3);
        cache.keys[slot]=value;cache.vals[slot]=res;cache.valid[slot]=true;
        return res;
    }
    private static int emptyRepresentative(int[] child,int base){
        int v0=child[base],v1=child[base+1],v2=child[base+16],v3=child[base+17],
                v4=child[base+256],v5=child[base+257],v6=child[base+272],v7=child[base+273];
        if(v0==v1&&v0==v2&&v0==v3&&v0==v4&&v0==v5&&v0==v6&&v0==v7)
            return v0==IdNode.UNKNOWN?IdNode.UNKNOWN:(EMPTY_STATE<<8|(v0&255));
        if(v0!=IdNode.UNKNOWN&&v1!=IdNode.UNKNOWN&&v2!=IdNode.UNKNOWN&&v3!=IdNode.UNKNOWN
                &&v4!=IdNode.UNKNOWN&&v5!=IdNode.UNKNOWN&&v6!=IdNode.UNKNOWN&&v7!=IdNode.UNKNOWN){
            int b0=Math.max(Math.max(v0&15,v1&15),Math.max(v2&15,v3&15));
            int b1=Math.max(Math.max(v4&15,v5&15),Math.max(v6&15,v7&15));
            int s0=Math.max(Math.max(v0&0xF0,v1&0xF0),Math.max(v2&0xF0,v3&0xF0));
            int s1=Math.max(Math.max(v4&0xF0,v5&0xF0),Math.max(v6&0xF0,v7&0xF0));
            return (EMPTY_STATE<<8)|Math.max(b0,b1)|Math.max(s0,s1);
        }
        int l=-1;
        if(v0!=IdNode.UNKNOWN)l=v0&255;
        if(v1!=IdNode.UNKNOWN)l=l<0?(v1&255):nibbleMax(l,v1&255);
        if(v2!=IdNode.UNKNOWN)l=l<0?(v2&255):nibbleMax(l,v2&255);
        if(v3!=IdNode.UNKNOWN)l=l<0?(v3&255):nibbleMax(l,v3&255);
        if(v4!=IdNode.UNKNOWN)l=l<0?(v4&255):nibbleMax(l,v4&255);
        if(v5!=IdNode.UNKNOWN)l=l<0?(v5&255):nibbleMax(l,v5&255);
        if(v6!=IdNode.UNKNOWN)l=l<0?(v6&255):nibbleMax(l,v6&255);
        if(v7!=IdNode.UNKNOWN)l=l<0?(v7&255):nibbleMax(l,v7&255);
        return l<0?IdNode.UNKNOWN:(EMPTY_STATE<<8|l);
    }
    private static long hash(int[] cells){
        long h0=HASH_K0,h1=HASH_K1,h2=HASH_K2,h3=HASH_K3;
        int i=0,n=cells.length,limit=n&~3;
        for(;i<limit;i+=4){
            h0=(h0^cells[i])*HASH_K1;
            h1=(h1^cells[i+1])*HASH_K1;
            h2=(h2^cells[i+2])*HASH_K1;
            h3=(h3^cells[i+3])*HASH_K1;
        }
        for(;i<n;i++)h0=(h0^cells[i])*HASH_K1;
        return finalizeHash(h0,h1,h2,h3);
    }

    /**
     * One channel's parent cell of the 2×2×2 children at ({@code x},{@code y},{@code z}). From L0 ({@code classFlag}
     * non-zero) a child is a candidate when its state has that class; from a channel node, when it is neither unknown
     * nor empty. Candidates vote by state; ties go to the higher sample, as VoxelTile.coarsen does without face lights.
     * Light is the nibble-wise maximum over candidates, or over all known children for an empty cell.
     */
    private static final class RepScratch {
        final int[] samples=new int[8],raw=new int[8],uniqStates=new int[8],uniqScores=new int[8];
    }
    private final RepScratch repScratch=new RepScratch();
    private static final ThreadLocal<RepScratch> STATIC_REP=ThreadLocal.withInitial(RepScratch::new);
    private static final ThreadLocal<int[]> REDUCE_CELLS_SCRATCH=ThreadLocal.withInitial(()->new int[IdNode.CELLS]);

    /**
     * Precomputes non-uniform L0 -> L1 channel octants off-lock so {@link #insertBatchUnlocked} can copy into L1
     * ancestors without calling {@link #representative} or {@link #computeFluidDrop} under the write lock.
     */
    public static L1Reduction reduceLevelOne(IdNode node,int[] cells,int stateMask,boolean uniform,boolean hasUnknown,boolean lightSame,IdPalette palette){
        if(uniform||(cells==null&&node==null))return null;
        boolean needSolid=!(!hasUnknown&&lightSame&&(stateMask&IdPalette.SOLID)==0);
        boolean hasFluid=(stateMask&IdPalette.FLUID)!=0;
        if(!needSolid&&!hasFluid)return null;
        int[] src=cells!=null?cells:node.cellsInto(REDUCE_CELLS_SCRATCH.get());
        byte[] flags=palette.flagsSnapshot();
        int singleSolidState=-1,singleFluidState=-1;
        if(node!=null&&!hasUnknown&&LIGHT_ALL){
            int pSize=node.paletteSize(),flLen=flags.length,sc=0,fc=0,ss=-1,fs=-1;
            for(int i=0;i<pSize;i++){
                int st=node.paletteState(i);
                if(st>=0&&st<flLen){
                    int fl=flags[st];
                    if((fl&IdPalette.SOLID)!=0){if(++sc==1)ss=st;}
                    if((fl&IdPalette.FLUID)!=0){if(++fc==1)fs=st;}
                }
            }
            if(sc==1)singleSolidState=ss;
            if(fc==1)singleFluidState=fs;
        }
        RepScratch rep=STATIC_REP.get();
        int[] solid=needSolid?new int[512]:null;
        int[] fluid=hasFluid?new int[512]:null;
        byte[] drops=null;
        if(needSolid){
            if((stateMask&IdPalette.SOLID)==0){
                for(int y=0;y<8;y++){
                    int yBase=(y*2)*256,oY=y<<6;
                    for(int z=0;z<8;z++){
                        int zBase=yBase+(z*2)*16,oZ=oY|(z<<3);
                        for(int x=0;x<8;x++)solid[oZ|x]=emptyRepresentative(src,zBase+x*2);
                    }
                }
            }else if(singleSolidState>=0){
                int sSt=singleSolidState,sBase=sSt<<8,eBase=EMPTY_STATE<<8;
                for(int y=0;y<8;y++){
                    int yBase=(y*2)*256,oY=y<<6;
                    for(int z=0;z<8;z++){
                        int zBase=yBase+(z*2)*16,oZ=oY|(z<<3);
                        for(int x=0;x<8;x++){
                            int base=zBase+x*2;
                            int v0=src[base],v1=src[base+1],v2=src[base+16],v3=src[base+17],
                                    v4=src[base+256],v5=src[base+257],v6=src[base+272],v7=src[base+273];
                            int light=lightSame?(v0&255):fastLight8(v0,v1,v2,v3,v4,v5,v6,v7);
                            boolean anyS=(v0>>>8)==sSt||(v1>>>8)==sSt||(v2>>>8)==sSt||(v3>>>8)==sSt
                                    ||(v4>>>8)==sSt||(v5>>>8)==sSt||(v6>>>8)==sSt||(v7>>>8)==sSt;
                            solid[oZ|x]=(anyS?sBase:eBase)|light;
                        }
                    }
                }
            }else{
                for(int y=0;y<8;y++){
                    int yBase=(y*2)*256,oY=y<<6;
                    for(int z=0;z<8;z++){
                        int zBase=yBase+(z*2)*16,oZ=oY|(z<<3);
                        for(int x=0;x<8;x++)solid[oZ|x]=representativeStatic(src,zBase+x*2,IdPalette.SOLID,flags,rep);
                    }
                }
            }
        }
        if(hasFluid){
            if(singleFluidState>=0){
                int fSt=singleFluidState,fBase=fSt<<8,eBase=EMPTY_STATE<<8;
                for(int y=0;y<8;y++){
                    int yBase=(y*2)*256,oY=y<<6;
                    for(int z=0;z<8;z++){
                        int zBase=yBase+(z*2)*16,oZ=oY|(z<<3);
                        for(int x=0;x<8;x++){
                            int base=zBase+x*2;
                            int v0=src[base],v1=src[base+1],v2=src[base+16],v3=src[base+17],
                                    v4=src[base+256],v5=src[base+257],v6=src[base+272],v7=src[base+273];
                            int light=lightSame?(v0&255):fastLight8(v0,v1,v2,v3,v4,v5,v6,v7);
                            boolean u0=(v4>>>8)==fSt,u1=(v5>>>8)==fSt,u2=(v6>>>8)==fSt,u3=(v7>>>8)==fSt;
                            boolean l0=(v0>>>8)==fSt,l1=(v1>>>8)==fSt,l2=(v2>>>8)==fSt,l3=(v3>>>8)==fSt;
                            int idx=oZ|x;
                            if(u0|u1|u2|u3|l0|l1|l2|l3){
                                fluid[idx]=fBase|light;
                                int upperFluid=(u0?1:0)+(u1?1:0)+(u2?1:0)+(u3?1:0);
                                int lowerFluid=(!u0&&l0?1:0)+(!u1&&l1?1:0)+(!u2&&l2?1:0)+(!u3&&l3?1:0);
                                if(lowerFluid>upperFluid){
                                    if(drops==null)drops=new byte[512];
                                    drops[idx]=1;
                                }
                            }else{
                                fluid[idx]=eBase|light;
                            }
                        }
                    }
                }
            }else{
                for(int y=0;y<8;y++){
                    int yBase=(y*2)*256,oY=y<<6;
                    for(int z=0;z<8;z++){
                        int zBase=yBase+(z*2)*16,oZ=oY|(z<<3);
                        for(int x=0;x<8;x++){
                            int base=zBase+x*2;
                            int val=representativeStatic(src,base,IdPalette.FLUID,flags,rep);
                            int idx=oZ|x;
                            fluid[idx]=val;
                            if(val!=IdNode.UNKNOWN&&(val>>>8)!=EMPTY_STATE){
                                int upperFluid=0,lowerFluid=0;
                                int up0=base+256,up1=base+272;
                                if(isFluidCandidate(flags,src[up0],true,IdPalette.FLUID))upperFluid++;
                                else if(isFluidCandidate(flags,src[base],true,IdPalette.FLUID))lowerFluid++;
                                if(isFluidCandidate(flags,src[up0+1],true,IdPalette.FLUID))upperFluid++;
                                else if(isFluidCandidate(flags,src[base+1],true,IdPalette.FLUID))lowerFluid++;
                                if(isFluidCandidate(flags,src[up1],true,IdPalette.FLUID))upperFluid++;
                                else if(isFluidCandidate(flags,src[base+16],true,IdPalette.FLUID))lowerFluid++;
                                if(isFluidCandidate(flags,src[up1+1],true,IdPalette.FLUID))upperFluid++;
                                else if(isFluidCandidate(flags,src[base+17],true,IdPalette.FLUID))lowerFluid++;
                                if(lowerFluid>upperFluid){
                                    if(drops==null)drops=new byte[512];
                                    drops[idx]=1;
                                }
                            }
                        }
                    }
                }
            }
        }
        return new L1Reduction(solid,fluid,drops);
    }

    private static int fastLight8(int v0,int v1,int v2,int v3,int v4,int v5,int v6,int v7){
        if((((v0^v1)|(v0^v2)|(v0^v3)|(v0^v4)|(v4^v5)|(v4^v6)|(v4^v7))&255)==0)return v0&255;
        int b0=Math.max(Math.max(v0&15,v1&15),Math.max(v2&15,v3&15));
        int b1=Math.max(Math.max(v4&15,v5&15),Math.max(v6&15,v7&15));
        int s0=Math.max(Math.max(v0&0xF0,v1&0xF0),Math.max(v2&0xF0,v3&0xF0));
        int s1=Math.max(Math.max(v4&0xF0,v5&0xF0),Math.max(v6&0xF0,v7&0xF0));
        return Math.max(b0,b1)|Math.max(s0,s1);
    }

    int representative(int[] child,int x,int y,int z,int classFlag){
        return representative(child,x,y,z,classFlag,palette.flagsSnapshot());
    }
    private int representative(int[] child,int x,int y,int z,int classFlag,byte[] paletteFlags){
        return representativeStatic(child,x+z*16+y*256,classFlag,paletteFlags,repScratch);
    }
    private static int representativeStatic(int[] child,int base,int classFlag,byte[] paletteFlags,RepScratch rep){
        int v0=child[base],v1=child[base+1],v2=child[base+16],v3=child[base+17],
                v4=child[base+256],v5=child[base+257],v6=child[base+272],v7=child[base+273];
        if(v0==v1&&v0==v2&&v0==v3&&v0==v4&&v0==v5&&v0==v6&&v0==v7){
            if(v0==IdNode.UNKNOWN||classFlag==0)return v0;
            int st=v0>>>8;int fl=st<paletteFlags.length?paletteFlags[st]:0;
            return (fl&classFlag)!=0?v0:(EMPTY_STATE<<8|(v0&255));
        }
        int st0=v0>>>8,st4=v4>>>8;
        int diffHalf=(v0^v1)|(v0^v2)|(v0^v3)|(v4^v5)|(v4^v6)|(v4^v7);
        if(st0!=0xFFFFFF&&st4!=0xFFFFFF&&(diffHalf>>>8)==0){
            int allLight=(((diffHalf|(v0^v4))&255)==0)?(v0&255):fastLight8(v0,v1,v2,v3,v4,v5,v6,v7);
            boolean cand0=classFlag!=0?(st0<paletteFlags.length&&(paletteFlags[st0]&classFlag)!=0):st0!=EMPTY_STATE;
            if(st0==st4)return (cand0?(st0<<8):(EMPTY_STATE<<8))|allLight;
            boolean cand4=classFlag!=0?(st4<paletteFlags.length&&(paletteFlags[st4]&classFlag)!=0):st4!=EMPTY_STATE;
            if(cand4){
                if(LIGHT_ALL||cand0)return (st4<<8)|allLight;
                int b1=Math.max(Math.max(v4&15,v5&15),Math.max(v6&15,v7&15));
                int s1=Math.max(Math.max(v4&0xF0,v5&0xF0),Math.max(v6&0xF0,v7&0xF0));
                return (st4<<8)|(b1|s1);
            }
            if(cand0){
                if(LIGHT_ALL)return (st0<<8)|allLight;
                int b0=Math.max(Math.max(v0&15,v1&15),Math.max(v2&15,v3&15));
                int s0=Math.max(Math.max(v0&0xF0,v1&0xF0),Math.max(v2&0xF0,v3&0xF0));
                return (st0<<8)|(b0|s0);
            }
            return (EMPTY_STATE<<8)|allLight;
        }
        if(LIGHT_ALL&&v0!=IdNode.UNKNOWN&&v1!=IdNode.UNKNOWN&&v2!=IdNode.UNKNOWN&&v3!=IdNode.UNKNOWN
                &&v4!=IdNode.UNKNOWN&&v5!=IdNode.UNKNOWN&&v6!=IdNode.UNKNOWN&&v7!=IdNode.UNKNOWN){
            int knownLight=(((diffHalf|(v0^v4))&255)==0)?(v0&255):fastLight8(v0,v1,v2,v3,v4,v5,v6,v7);
            int s0=st0,s1=v1>>>8,s2=v2>>>8,s3=v3>>>8,s4=st4,s5=v5>>>8,s6=v6>>>8,s7=v7>>>8;
            int c0,c1,c2,c3,c4,c5,c6,c7;
            if(classFlag==0){
                c0=s0!=EMPTY_STATE?s0:-1;c1=s1!=EMPTY_STATE?s1:-1;c2=s2!=EMPTY_STATE?s2:-1;c3=s3!=EMPTY_STATE?s3:-1;
                c4=s4!=EMPTY_STATE?s4:-1;c5=s5!=EMPTY_STATE?s5:-1;c6=s6!=EMPTY_STATE?s6:-1;c7=s7!=EMPTY_STATE?s7:-1;
            }else{
                int flLen=paletteFlags.length;
                c0=s0<flLen&&(paletteFlags[s0]&classFlag)!=0?s0:-1;
                c1=s1<flLen&&(paletteFlags[s1]&classFlag)!=0?s1:-1;
                c2=s2<flLen&&(paletteFlags[s2]&classFlag)!=0?s2:-1;
                c3=s3<flLen&&(paletteFlags[s3]&classFlag)!=0?s3:-1;
                c4=s4<flLen&&(paletteFlags[s4]&classFlag)!=0?s4:-1;
                c5=s5<flLen&&(paletteFlags[s5]&classFlag)!=0?s5:-1;
                c6=s6<flLen&&(paletteFlags[s6]&classFlag)!=0?s6:-1;
                c7=s7<flLen&&(paletteFlags[s7]&classFlag)!=0?s7:-1;
            }
            int first=c0>=0?c0:(c1>=0?c1:(c2>=0?c2:(c3>=0?c3:(c4>=0?c4:(c5>=0?c5:(c6>=0?c6:c7))))));
            if(first<0)return (EMPTY_STATE<<8)|knownLight;
            if((c0<0||c0==first)&&(c1<0||c1==first)&&(c2<0||c2==first)&&(c3<0||c3==first)
                    &&(c4<0||c4==first)&&(c5<0||c5==first)&&(c6<0||c6==first)&&(c7<0||c7==first)){
                return (first<<8)|knownLight;
            }
            // Fast 2-state register-only majority + upper-half tie-break (covers >95% of multi-state 2x2x2 cells).
            int second=(c0>=0&&c0!=first)?c0:(c1>=0&&c1!=first)?c1:(c2>=0&&c2!=first)?c2:(c3>=0&&c3!=first)?c3
                    :(c4>=0&&c4!=first)?c4:(c5>=0&&c5!=first)?c5:(c6>=0&&c6!=first)?c6:c7;
            if((c0<0||c0==first||c0==second)&&(c1<0||c1==first||c1==second)&&(c2<0||c2==first||c2==second)&&(c3<0||c3==first||c3==second)
                    &&(c4<0||c4==first||c4==second)&&(c5<0||c5==first||c5==second)&&(c6<0||c6==first||c6==second)&&(c7<0||c7==first||c7==second)){
                int cntA=(c0==first?1:0)+(c1==first?1:0)+(c2==first?1:0)+(c3==first?1:0)
                        +(c4==first?1:0)+(c5==first?1:0)+(c6==first?1:0)+(c7==first?1:0);
                int cntB=(c0==second?1:0)+(c1==second?1:0)+(c2==second?1:0)+(c3==second?1:0)
                        +(c4==second?1:0)+(c5==second?1:0)+(c6==second?1:0)+(c7==second?1:0);
                if(cntA>cntB)return (first<<8)|knownLight;
                if(cntB>cntA)return (second<<8)|knownLight;
                boolean topA=c4==first||c5==first||c6==first||c7==first;
                boolean topB=c4==second||c5==second||c6==second||c7==second;
                if(topA!=topB)return ((topA?first:second)<<8)|knownLight;
                if(!topA)return (first<<8)|knownLight;
                int winner=c4==first?first:(c4==second?second:(c5==first?first:(c5==second?second:(c6==first?first:second))));
                return (winner<<8)|knownLight;
            }
            int[] raw=rep.raw;
            raw[0]=c0;raw[1]=c1;raw[2]=c2;raw[3]=c3;raw[4]=c4;raw[5]=c5;raw[6]=c6;raw[7]=c7;
            int stA=-1,scA=0,stB=-1,scB=0,occupied=0,uniq=0;
            int[] uStates=null,uScores=null;
            for(int k=0;k<8;k++){
                int state=raw[k];
                if(state<0)continue;
                int a=occupied++,top=k>>>2;
                if(uniq==0){
                    if(stA<0){stA=state;scA=32|(top!=0?(15-a):(7-a));}
                    else if(state==stA){scA+=32;if(top!=0&&(scA&31)<8)scA=(scA&~31)|(15-a);}
                    else if(stB<0){stB=state;scB=32|(top!=0?(15-a):(7-a));}
                    else if(state==stB){scB+=32;if(top!=0&&(scB&31)<8)scB=(scB&~31)|(15-a);}
                    else{
                        uStates=rep.uniqStates;uScores=rep.uniqScores;
                        uStates[0]=stA;uScores[0]=scA;
                        uStates[1]=stB;uScores[1]=scB;
                        uStates[2]=state;uScores[2]=32|(top!=0?(15-a):(7-a));
                        uniq=3;
                    }
                }else{
                    int hit=-1;
                    for(int u=0;u<uniq;u++)if(uStates[u]==state){hit=u;break;}
                    if(hit>=0){
                        int sc=uScores[hit]+32;
                        if(top!=0&&(sc&31)<8)sc=(sc&~31)|(15-a);
                        uScores[hit]=sc;
                    }else{
                        uStates[uniq]=state;
                        uScores[uniq]=32|(top!=0?(15-a):(7-a));
                        uniq++;
                    }
                }
            }
            if(uniq==0)return ((scB>scA?stB:stA)<<8)|knownLight;
            int bestState=uStates[0],bestScore=uScores[0];
            for(int u=1;u<uniq;u++){
                int sc=uScores[u];
                if(sc>bestScore){bestScore=sc;bestState=uStates[u];}
            }
            return (bestState<<8)|knownLight;
        }
        return representativeSlow(v0,v1,v2,v3,v4,v5,v6,v7,classFlag,paletteFlags,rep);
    }
    private static int representativeSlow(int v0,int v1,int v2,int v3,int v4,int v5,int v6,int v7,
                                          int classFlag,byte[] paletteFlags,RepScratch rep){
        int[] raw=rep.raw,samples=rep.samples;
        raw[0]=v0;raw[1]=v1;raw[2]=v2;raw[3]=v3;raw[4]=v4;raw[5]=v5;raw[6]=v6;raw[7]=v7;
        int known=0,occupied=0,lightMax=0,knownLight=0,ys=0;
        int lastState=Integer.MIN_VALUE;boolean lastCand=false;
        int firstCandState=-1;boolean oneCandState=true;
        for(int k=0;k<8;k++){
            int value=raw[k];
            if(value==IdNode.UNKNOWN)continue;
            known++;int vl=value&255;knownLight=nibbleMax(knownLight,vl);
            int state=value>>>8;
            boolean candidate;
            if(state==lastState)candidate=lastCand;
            else{
                lastState=state;
                candidate=classFlag!=0?(state<paletteFlags.length&&(paletteFlags[state]&classFlag)!=0):state!=EMPTY_STATE;
                lastCand=candidate;
            }
            if(!candidate)continue;
            if(occupied==0)firstCandState=state;
            else if(state!=firstCandState)oneCandState=false;
            samples[occupied]=state;ys|=(k>>>2)<<occupied;occupied++;
            if(!LIGHT_ALL)lightMax=nibbleMax(lightMax,vl);
        }
        if(known==0)return IdNode.UNKNOWN;
        if(occupied==0)return EMPTY_STATE<<8|knownLight;
        int light=LIGHT_ALL?knownLight:lightMax;
        if(oneCandState)return (firstCandState<<8)|light;
        if(occupied==2){
            int st1=samples[1];
            return ((ys&3)==2?st1:firstCandState)<<8|light;
        }
        return scoreStates(samples,occupied,ys,firstCandState,light,rep);
    }
    private static int scoreStates(int[] samples,int occupied,int ys,int firstCandState,int light,RepScratch rep){
        int[] uStates=rep.uniqStates,uScores=rep.uniqScores;
        uStates[0]=firstCandState;
        int uniq=1;
        uScores[0]=(1<<5)|((ys&1)!=0?15:7);
        for(int a=1;a<occupied;a++){
            int st=samples[a],top=(ys>>>a)&1;
            int hit=-1;
            for(int u=0;u<uniq;u++)if(uStates[u]==st){hit=u;break;}
            if(hit>=0){
                int sc=uScores[hit]+(1<<5);
                if(top!=0&&(sc&31)<8)sc=(sc&~31)|(15-a);
                uScores[hit]=sc;
            }else{
                uStates[uniq]=st;
                uScores[uniq]=(1<<5)|(top!=0?(15-a):(7-a));
                uniq++;
            }
        }
        int bestState=uStates[0],bestScore=uScores[0];
        for(int u=1;u<uniq;u++){
            int sc=uScores[u];
            if(sc>bestScore){bestScore=sc;bestState=uStates[u];}
        }
        return (bestState<<8)|light;
    }

    /** farfield.idLightAll (default true): occupied ancestor cells take all known children's light, not only candidates'. */
    static final boolean LIGHT_ALL=!"false".equalsIgnoreCase(System.getProperty("farfield.idLightAll"));
    /** farfield.idVirtualFluid (default true with LIGHT_ALL): skips storing non-fluid ancestors separately in FLUID. */
    static final boolean VIRTUAL_EMPTY_FLUID=LIGHT_ALL&&!"false".equalsIgnoreCase(System.getProperty("farfield.idVirtualFluid"));
    private static int nibbleMax(int a,int b){return Math.max(a&15,b&15)|Math.max(a>>>4,b>>>4)<<4;}

    /** The section at L0 (its cells), or null when not held. */
    public Section section(LodNodeKey key){
        long packed=key.packed();readLock.lock();
        try{return packed!=LodNodeKey.UNPACKED?levelZero.get(packed):(unpackedLevelZero==null?null:unpackedLevelZero.get(key));}
        finally{readLock.unlock();}
    }
    /** Coarse fluid top-drop offsets in blocks (0..cellSize-1) when any exposed fluid surface lies below a coarse cell top; null otherwise. */
    public byte[] fluidDrops(LodNodeKey key){
        if(key.level()==0)throw new IllegalArgumentException("Level 0 is a section; fluid drops are zero");
        long packed=key.packed();readLock.lock();
        try{byte[] d=channels[FLUID].lookupDrops(key,packed);return d==null?null:d.clone();}
        finally{readLock.unlock();}
    }
    private static boolean isFluidCandidate(byte[] paletteFlags,int cell,boolean levelZeroChild,int classFlag){
        if(cell==IdNode.UNKNOWN)return false;
        int state=cell>>>8;if(state==EMPTY_STATE)return false;
        return !levelZeroChild||(state<paletteFlags.length&&(paletteFlags[state]&classFlag)!=0);
    }
    private int computeFluidDrop(byte[] paletteFlags,int value,int[] child,byte[] childDrops,int cx,int cy,int cz,int childCellSize,boolean levelZeroChild,int classFlag){
        return (value==IdNode.UNKNOWN||(value>>>8)==EMPTY_STATE)?0:fluidTopDrop(paletteFlags,child,childDrops,cx,cy,cz,childCellSize,levelZeroChild,classFlag);
    }
    private int fluidTopDrop(byte[] paletteFlags,int[] child,byte[] childDrops,int x,int y,int z,int childCellSize,boolean levelZeroChild,int classFlag){
        if(childDrops==null){
            int upperFluid=0,lowerFluid=0;
            for(int dz=0;dz<2;dz++)for(int dx=0;dx<2;dx++){
                int upper=x+dx+(z+dz)*16+(y+1)*256,lower=upper-256;
                if(isFluidCandidate(paletteFlags,child[upper],levelZeroChild,classFlag))upperFluid++;
                else if(isFluidCandidate(paletteFlags,child[lower],levelZeroChild,classFlag))lowerFluid++;
            }
            return lowerFluid>upperFluid?childCellSize:0;
        }
        int count=0;
        for(int dz=0;dz<2;dz++)for(int dx=0;dx<2;dx++){
            int upper=x+dx+(z+dz)*16+(y+1)*256,lower=upper-256;
            if(isFluidCandidate(paletteFlags,child[upper],levelZeroChild,classFlag)){
                dropSamples[count++]=Byte.toUnsignedInt(childDrops[upper]);
            }else if(isFluidCandidate(paletteFlags,child[lower],levelZeroChild,classFlag)){
                dropSamples[count++]=childCellSize+Byte.toUnsignedInt(childDrops[lower]);
            }
        }
        return dev.farfield.lod.VoxelTile.selectMajorityDrop(dropSamples,count);
    }
    private static IdNode resolveRaw(Object raw){
        if(raw==null)return null;
        if(raw instanceof IdNode n)return n;
        if(raw instanceof byte[] blob)return IdNode.decodeCold(blob);
        if(raw instanceof HotSnapshot snap){
            IdNode existing=snap.slot.compact;
            if(existing!=null&&snap.slot.version==snap.version)return existing;
            IdNode c=IdNode.of(snap.cells);
            snap.slot.cacheCompact(c,snap.version);
            return c;
        }
        return IdNode.of((int[])raw);
    }
    private static boolean rawNeedNeighbors(Object raw){
        if(raw==null)return false;
        if(raw instanceof IdNode n)return !n.onlyEmptyOrUnknown(EMPTY_STATE);
        if(raw instanceof byte[] blob)return !IdNode.coldOnlyEmptyOrUnknown(blob);
        int[] cells=raw instanceof HotSnapshot snap?snap.cells:(int[])raw;
        for(int c:cells)if(c!=IdNode.UNKNOWN&&(c>>>8)!=EMPTY_STATE)return true;
        return false;
    }
    private static boolean isFullOpaqueState(int state,int[] stateFlags,int fullOpaqueFlag){
        return state>=0&&state<stateFlags.length&&(stateFlags[state]&fullOpaqueFlag)!=0;
    }
    private static boolean rawAllFullOpaque(Object raw,int[] stateFlags,int fullOpaqueFlag){
        if(raw==null)return false;
        if(raw instanceof HotSnapshot snap){
            IdNode compact=snap.slot.compact;
            if(compact!=null&&snap.slot.version==snap.version)return compact.allFullOpaque(stateFlags,fullOpaqueFlag);
            raw=snap.cells;
        }
        if(raw instanceof IdNode n)return n.allFullOpaque(stateFlags,fullOpaqueFlag);
        if(raw instanceof byte[] blob){
            int uniformState=IdNode.coldUniformState(blob);
            if(uniformState!=IdNode.UNKNOWN)return isFullOpaqueState(uniformState,stateFlags,fullOpaqueFlag);
            if((blob[0]&IdNode.COLD_UNIFORM)!=0||IdNode.coldHasUnknown(blob))return false;
            if(IdNode.coldOnlyEmptyOrUnknown(blob)&&!isFullOpaqueState(EMPTY_STATE,stateFlags,fullOpaqueFlag))return false;
            return IdNode.decodeCold(blob).allFullOpaque(stateFlags,fullOpaqueFlag);
        }
        int[] cells=(int[])raw;
        for(int c:cells)if(c==IdNode.UNKNOWN||!isFullOpaqueState(c>>>8,stateFlags,fullOpaqueFlag))return false;
        return true;
    }
    private static boolean rawFaceAllFullOpaque(Object raw,int neighborFace,int[] stateFlags,int fullOpaqueFlag){
        if(raw==null)return false;
        if(raw instanceof HotSnapshot snap){
            IdNode compact=snap.slot.compact;
            if(compact!=null&&snap.slot.version==snap.version)return compact.boundaryFaceAllFullOpaque(neighborFace,stateFlags,fullOpaqueFlag);
            raw=snap.cells;
        }
        if(raw instanceof IdNode n)return n.boundaryFaceAllFullOpaque(neighborFace,stateFlags,fullOpaqueFlag);
        if(raw instanceof byte[] blob){
            int uniformState=IdNode.coldUniformState(blob);
            if(uniformState!=IdNode.UNKNOWN)return isFullOpaqueState(uniformState,stateFlags,fullOpaqueFlag);
            if((blob[0]&IdNode.COLD_UNIFORM)!=0)return false;
            if(IdNode.coldOnlyEmptyOrUnknown(blob)&&!isFullOpaqueState(EMPTY_STATE,stateFlags,fullOpaqueFlag))return false;
            return IdNode.decodeCold(blob).boundaryFaceAllFullOpaque(neighborFace,stateFlags,fullOpaqueFlag);
        }
        int[] cells=(int[])raw;
        switch(neighborFace){
            case 0,1->{
                int srcX=neighborFace==0?15:0;
                for(int y=0;y<16;y++){
                    int ySrc=(y<<8)|srcX;
                    for(int z=0;z<16;z++){
                        int c=cells[ySrc|(z<<4)];
                        if(c==IdNode.UNKNOWN||!isFullOpaqueState(c>>>8,stateFlags,fullOpaqueFlag))return false;
                    }
                }
                return true;
            }
            case 2,3->{
                int yBase=(neighborFace==2?15:0)<<8;
                for(int i=0;i<256;i++){
                    int c=cells[yBase|i];
                    if(c==IdNode.UNKNOWN||!isFullOpaqueState(c>>>8,stateFlags,fullOpaqueFlag))return false;
                }
                return true;
            }
            default->{
                int zBase=(neighborFace==4?15:0)<<4;
                for(int y=0;y<16;y++){
                    int yzBase=(y<<8)|zBase;
                    for(int x=0;x<16;x++){
                        int c=cells[yzBase|x];
                        if(c==IdNode.UNKNOWN||!isFullOpaqueState(c>>>8,stateFlags,fullOpaqueFlag))return false;
                    }
                }
                return true;
            }
        }
    }
    /**
     * Conservative fast-path: returns {@code true} only when coarse ancestor {@code key} has no fluid,
     * all 4096 solid cells satisfy {@code fullOpaqueFlag}, and all six face-adjacent solid neighbours
     * exist with full-opaque touching boundary faces (so coarse meshing emits zero geometry).
     */
    public boolean isEnclosedFullOpaque(LodNodeKey key,int minY,int height,int[] stateFlags,int fullOpaqueFlag){
        if(key==null||key.level()<=0||stateFlags==null||fullOpaqueFlag==0)return false;
        long p=key.packed();
        int lvl=key.level(),x=key.x(),y=key.y(),z=key.z();
        readLock.lock();
        try{
            Object fluidRaw=channels[FLUID].nodeRawLocked(key,p);
            if(fluidRaw!=null?rawNeedNeighbors(fluidRaw):!VIRTUAL_EMPTY_FLUID)return false;
            Object selfRaw=channels[SOLID].nodeRawLocked(key,p);
            if(!rawAllFullOpaque(selfRaw,stateFlags,fullOpaqueFlag))return false;
            for(int f=0;f<6;f++){
                int axis=f>>>1,step=(f&1)==0?-1:1;
                int nx=x+(axis==0?step:0),ny=y+(axis==1?step:0),nz=z+(axis==2?step:0);
                long ap=LodNodeKey.pack(lvl,nx,ny,nz);
                LodNodeKey at=ap==LodNodeKey.UNPACKED?new LodNodeKey(lvl,nx,ny,nz):null;
                Object nRaw=channels[SOLID].nodeRawLocked(at,ap);
                if(!rawFaceAllFullOpaque(nRaw,f,stateFlags,fullOpaqueFlag))return false;
            }
            return true;
        }finally{readLock.unlock();}
    }
    /** An ancestor's channel node, compact; null when never written. */
    public IdNode node(LodNodeKey key,int channel){
        if(key.level()==0)throw new IllegalArgumentException("Level 0 is a section; use section()");
        long packed=key.packed();
        Object raw,rawSolid=null;
        readLock.lock();
        try{
            raw=channels[channel].nodeRawLocked(key,packed);
            if(raw==null&&channel==FLUID&&VIRTUAL_EMPTY_FLUID)rawSolid=channels[SOLID].nodeRawLocked(key,packed);
        }finally{readLock.unlock();}
        if(raw!=null)return resolveRaw(raw);
        if(rawSolid==null)return null;
        return resolveRaw(rawSolid).asEmptyChannel(EMPTY_STATE);
    }
    public record CoarseInputs(IdNode[] nodes,byte[] fluidDrops){}
    /** Self and six face-adjacent nodes for both channels (0..6 SOLID, 7..13 FLUID). */
    public IdNode[] nodesAround(LodNodeKey key){return readAround(key,false,false).nodes();}
    /** Self and only the face-adjacent channel nodes needed by non-empty channels of {@code key}. */
    public IdNode[] nodesAroundForCoarse(LodNodeKey key){return readAround(key,true,false).nodes();}
    /** {@link #nodesAroundForCoarse(LodNodeKey)} plus {@link #fluidDrops(LodNodeKey)} when fluid is active, under one read lock. */
    public CoarseInputs coarseInputs(LodNodeKey key){return readAround(key,true,true);}
    private CoarseInputs readAround(LodNodeKey key,boolean coarseOnly,boolean includeDrops){
        if(key.level()==0)throw new IllegalArgumentException("Level 0 is a section; use section()");
        var raw=new Object[14];
        int lvl=key.level(),x=key.x(),y=key.y(),z=key.z();
        long p=key.packed();
        boolean needSolid,needFluid;
        byte[] drops=null;
        readLock.lock();
        try{
            raw[0]=channels[SOLID].nodeRawLocked(key,p);
            raw[7]=channels[FLUID].nodeRawLocked(key,p);
            needSolid=!coarseOnly||rawNeedNeighbors(raw[0]);
            needFluid=!coarseOnly||rawNeedNeighbors(raw[7]);
            if(needSolid||needFluid){
                for(int f=0;f<6;f++){
                    int axis=f>>>1,step=(f&1)==0?-1:1;
                    int nx=x+(axis==0?step:0),ny=y+(axis==1?step:0),nz=z+(axis==2?step:0);
                    long ap=LodNodeKey.pack(lvl,nx,ny,nz);
                    LodNodeKey at=ap==LodNodeKey.UNPACKED?new LodNodeKey(lvl,nx,ny,nz):null;
                    Object fn=needFluid?channels[FLUID].nodeRawLocked(at,ap):null;
                    if(needFluid)raw[8+f]=fn;
                    if(needSolid||(needFluid&&fn==null&&VIRTUAL_EMPTY_FLUID))raw[1+f]=channels[SOLID].nodeRawLocked(at,ap);
                }
            }
            if(includeDrops&&rawNeedNeighbors(raw[7])){
                byte[] d=channels[FLUID].lookupDrops(key,p);
                if(d!=null)drops=d.clone();
            }
        }finally{readLock.unlock();}
        var out=new IdNode[14];
        IdNode solid0=resolveRaw(raw[0]);
        out[0]=solid0;
        out[7]=raw[7]!=null?resolveRaw(raw[7]):(VIRTUAL_EMPTY_FLUID&&solid0!=null?solid0.asEmptyChannel(EMPTY_STATE):null);
        if(!coarseOnly||needSolid||needFluid){
            for(int f=0;f<6;f++){
                IdNode sn=(needSolid||(needFluid&&raw[8+f]==null&&VIRTUAL_EMPTY_FLUID))?resolveRaw(raw[1+f]):null;
                if(needSolid)out[1+f]=sn;
                if(needFluid)out[8+f]=raw[8+f]!=null?resolveRaw(raw[8+f]):(VIRTUAL_EMPTY_FLUID&&sn!=null?sn.asEmptyChannel(EMPTY_STATE):null);
            }
        }
        return new CoarseInputs(out,drops);
    }
    /** Whether ancestor {@code key} has no unknown cell inside [minY, minY+height) in either channel. */
    public boolean complete(LodNodeKey key,int minY,int height){
        if(key.level()==0)throw new IllegalArgumentException("Level 0 is a section");
        long packed=key.packed();readLock.lock();
        try{return completeLocked(key,packed,minY,height);}finally{readLock.unlock();}
    }
    /** Non-blocking variant of {@link #complete}: returns 1 if complete, 0 if incomplete, -1 if write-locked. */
    public int tryComplete(LodNodeKey key,int minY,int height){
        if(key.level()==0)throw new IllegalArgumentException("Level 0 is a section");
        long packed=key.packed();
        if(!readLock.tryLock())return -1;
        try{return completeLocked(key,packed,minY,height)?1:0;}
        finally{readLock.unlock();}
    }
    /** Calls {@link #complete} for every key under one lock. */
    public java.util.List<LodNodeKey> filterComplete(java.util.Collection<LodNodeKey> keys,int minY,int height){
        var out=new ArrayList<LodNodeKey>(keys.size());
        readLock.lock();
        try{for(var key:keys)if(key.level()>0&&completeLocked(key,key.packed(),minY,height))out.add(key);return out;}
        finally{readLock.unlock();}
    }

    /**
     * For each level-0 key in {@code keys}, checks under one read lock (with batch-local memoization of shared
     * ancestors) whether every non-exterior ancestor at levels 1..{@link #TOP} already exists and is complete.
     */
    public boolean[] ancestorsComplete(List<LodNodeKey> keys,int minY,int height){
        return ancestorsComplete(keys,minY,height,TOP);
    }

    /** Checks whether every non-exterior ancestor at levels 1..{@code maxLevel} exists and is complete. */
    public boolean[] ancestorsComplete(List<LodNodeKey> keys,int minY,int height,int maxLevel){
        int n=keys.size();
        boolean[] out=new boolean[n];
        int top=Math.clamp(maxLevel,1,TOP);
        if(n==0)return out;
        var memo=new it.unimi.dsi.fastutil.longs.Long2BooleanOpenHashMap(Math.min(n*2,4096));
        readLock.lock();
        try{
            long maxYBound=(long)minY+height;
            for(int i=0;i<n;i++){
                LodNodeKey key=keys.get(i);
                if(key==null||key.level()!=0)continue;
                long ap=key.packed();
                boolean ok=true;
                if(ap!=LodNodeKey.UNPACKED){
                    for(int lvl=1;lvl<=top;lvl++){
                        ap=parentPacked(ap);
                        int py=packedY(ap);
                        long originY=(long)py*16*(1<<lvl);
                        if(originY+(16L<<lvl)<=minY||originY>=maxYBound)continue;
                        if(memo.containsKey(ap)){
                            if(!memo.get(ap)){ok=false;break;}
                        }else{
                            boolean complete=completeLocked(null,ap,minY,height);
                            memo.put(ap,complete);
                            if(!complete){ok=false;break;}
                        }
                    }
                }else{
                    LodNodeKey anc=key;
                    for(int lvl=1;lvl<=top;lvl++){
                        anc=anc.parent();
                        long originY=(long)anc.y()*16*(1<<lvl);
                        if(originY+(16L<<lvl)<=minY||originY>=maxYBound)continue;
                        long apk=anc.packed();
                        if(apk!=LodNodeKey.UNPACKED&&memo.containsKey(apk)){
                            if(!memo.get(apk)){ok=false;break;}
                        }else{
                            boolean complete=completeLocked(anc,apk,minY,height);
                            if(apk!=LodNodeKey.UNPACKED)memo.put(apk,complete);
                            if(!complete){ok=false;break;}
                        }
                    }
                }
                out[i]=ok;
            }
            return out;
        }finally{readLock.unlock();}
    }

    /** Restores L0 noise-biome arrays directly into the lock-sharded noise table without acquiring the pyramid write lock. */
    public void restoreNoiseBatch(List<LodNodeKey> keys,List<int[]> noises){
        int n=Math.min(keys.size(),noises.size());
        if(n==0)return;
        noiseBiomes.restoreNoiseBatch(keys,noises,n);
    }
    private static boolean yInBounds(int ySlice,long originY,int cellSize,int minY,int height){
        long bottom=originY+(long)ySlice*cellSize,top=bottom+cellSize;
        return top>minY&&bottom<(long)minY+height;
    }
    /** True when both channels have no unknown cell inside [minY, minY+height) and every cell inside is {@link #EMPTY_STATE}. */
    public boolean isEmptyComplete(LodNodeKey key,int minY,int height){
        if(key.level()==0)throw new IllegalArgumentException("Level 0 is a section");
        long packed=key.packed();readLock.lock();
        try{return isEmptyCompleteLocked(key,packed,minY,height);}finally{readLock.unlock();}
    }
    /** Partitions level>0 keys into non-empty vs empty-complete under a single read lock. */
    public void partitionEmptyComplete(List<LodNodeKey> keys,int minY,int height,List<LodNodeKey> nonEmptyOut,List<LodNodeKey> emptyOut){
        if(keys.isEmpty())return;
        readLock.lock();
        try{
            for(int i=0,n=keys.size();i<n;i++){
                LodNodeKey key=keys.get(i);
                if(key.level()==0)throw new IllegalArgumentException("Level 0 is a section");
                if(isEmptyCompleteLocked(key,key.packed(),minY,height))emptyOut.add(key);
                else nonEmptyOut.add(key);
            }
        }finally{readLock.unlock();}
    }
    private boolean isEmptyCompleteLocked(LodNodeKey key,long packed,int minY,int height){
        int cellSize=1<<key.level();long originY=(long)key.y()*16*cellSize;
        boolean fullHeight=originY>=minY&&originY+16L*cellSize<=(long)minY+height;
        for(int ch=0;ch<=1;ch++){
            Channel channel=channels[ch];
            Channel.HotSlot slot=channel.lookupHotSlot(key,packed);
            IdNode node=slot!=null?slot.compact:channel.peekWarm(key,packed);
            int[] hotCells=slot!=null&&node==null?slot.cells:null;
            if(slot==null&&node==null){
                int coldFlags=channel.peekColdFlags(key,packed);
                if(coldFlags<0){if(ch==FLUID&&VIRTUAL_EMPTY_FLUID)continue;return false;}
                if(!IdNode.coldOnlyEmptyOrUnknown(coldFlags))return false;
                if(!IdNode.coldHasUnknown(coldFlags))continue;
                if(fullHeight)return false;
                node=IdNode.decodeCold(channel.peekCold(key,packed));
            }
            if(node!=null){
                if(!node.onlyEmptyOrUnknown(EMPTY_STATE))return false;
                if(!node.hasUnknown())continue;
                if(fullHeight)return false;
            }else if(hotCells!=null){
                int hint=slot.unknownHint;
                if(hint>=0&&hint<IdNode.CELLS&&hotCells[hint]==IdNode.UNKNOWN&&yInBounds(hint>>>8,originY,cellSize,minY,height))return false;
            }
            for(int y=0;y<16;y++){
                if(!yInBounds(y,originY,cellSize,minY,height))continue;
                if(hotCells!=null){for(int i=y*256;i<y*256+256;i++){int v=hotCells[i];if(v==IdNode.UNKNOWN){slot.unknownHint=i;return false;}if((v>>>8)!=EMPTY_STATE)return false;}}
                else{for(int i=y*256;i<y*256+256;i++)if(node.state(i)!=EMPTY_STATE)return false;}
            }
        }
        return true;
    }
    private boolean completeLocked(LodNodeKey key,long packed,int minY,int height){
        int level=key!=null?key.level():packedLevel(packed),ky=key!=null?key.y():packedY(packed);
        int cellSize=1<<level;long originY=(long)ky*16*cellSize;
        boolean fullHeight=originY>=minY&&originY+16L*cellSize<=(long)minY+height;
        for(int ch=0;ch<=1;ch++){
            Channel channel=channels[ch];
            Channel.HotSlot slot=channel.lookupHotSlot(key,packed);
            IdNode node=slot!=null?slot.compact:channel.peekWarm(key,packed);
            int[] hotCells=slot!=null&&node==null?slot.cells:null;
            if(slot==null&&node==null){
                int coldFlags=channel.peekColdFlags(key,packed);
                if(coldFlags<0){if(ch==FLUID&&VIRTUAL_EMPTY_FLUID)continue;return false;}
                if(!IdNode.coldHasUnknown(coldFlags))continue;
                if(fullHeight)return false;
                node=IdNode.decodeCold(channel.peekCold(key,packed));
            }
            if(node!=null){
                if(!node.hasUnknown())continue;
                if(fullHeight)return false;
            }else if(hotCells!=null){
                int hint=slot.unknownHint;
                if(hint>=0&&hint<IdNode.CELLS&&hotCells[hint]==IdNode.UNKNOWN&&yInBounds(hint>>>8,originY,cellSize,minY,height))return false;
            }
            for(int y=0;y<16;y++){
                if(!yInBounds(y,originY,cellSize,minY,height))continue;
                if(hotCells!=null){for(int i=y*256;i<y*256+256;i++)if(hotCells[i]==IdNode.UNKNOWN){slot.unknownHint=i;return false;}}
                else{for(int i=y*256;i<y*256+256;i++)if(node.state(i)==IdNode.UNKNOWN)return false;}
            }
        }
        return true;
    }
    private static boolean isExteriorY(int level,int ky,int minY,int height){
        long span=16L<<level;
        long bottom=(long)ky*span;
        return bottom+span<=minY||bottom>=(long)minY+height;
    }
    /** Returns 0 if incomplete, 1 if complete non-empty, 2 if complete empty-only. */
    private int classifyCoarseLocked(LodNodeKey key,long packed,int minY,int height){
        int level=key!=null?key.level():packedLevel(packed),ky=key!=null?key.y():packedY(packed);
        int cellSize=1<<level;long originY=(long)ky*16*cellSize;
        boolean fullHeight=originY>=minY&&originY+16L*cellSize<=(long)minY+height;
        boolean allEmpty=true;
        for(int ch=0;ch<=1;ch++){
            Channel channel=channels[ch];
            Channel.HotSlot slot=channel.lookupHotSlot(key,packed);
            IdNode node=slot!=null?slot.compact:channel.peekWarm(key,packed);
            int[] hotCells=slot!=null&&node==null?slot.cells:null;
            if(slot==null&&node==null){
                int coldFlags=channel.peekColdFlags(key,packed);
                if(coldFlags<0){if(ch==FLUID&&VIRTUAL_EMPTY_FLUID)continue;return 0;}
                if(!IdNode.coldOnlyEmptyOrUnknown(coldFlags))allEmpty=false;
                if(!IdNode.coldHasUnknown(coldFlags))continue;
                if(fullHeight)return 0;
                node=IdNode.decodeCold(channel.peekCold(key,packed));
            }
            if(node!=null){
                if(!node.onlyEmptyOrUnknown(EMPTY_STATE))allEmpty=false;
                if(!node.hasUnknown())continue;
                if(fullHeight)return 0;
            }else if(hotCells!=null){
                int hint=slot.unknownHint;
                if(hint>=0&&hint<IdNode.CELLS&&hotCells[hint]==IdNode.UNKNOWN&&yInBounds(hint>>>8,originY,cellSize,minY,height))return 0;
            }
            for(int y=0;y<16;y++){
                if(!yInBounds(y,originY,cellSize,minY,height))continue;
                if(hotCells!=null){
                    for(int i=y*256;i<y*256+256;i++){
                        int v=hotCells[i];
                        if(v==IdNode.UNKNOWN){slot.unknownHint=i;return 0;}
                        if((v>>>8)!=EMPTY_STATE)allEmpty=false;
                    }
                }else{
                    for(int i=y*256;i<y*256+256;i++){
                        int st=node.state(i);
                        if(st==IdNode.UNKNOWN)return 0;
                        if(st!=EMPTY_STATE)allEmpty=false;
                    }
                }
            }
        }
        return allEmpty?2:1;
    }
    /** L0 as a compact node, or the solid channel above it. */
    public IdNode node(LodNodeKey key){
        if(key.level()==0){
            long packed=key.packed();readLock.lock();
            try{
                var section=packed!=LodNodeKey.UNPACKED?levelZero.get(packed):(unpackedLevelZero==null?null:unpackedLevelZero.get(key));
                if(section==null)return null;var existing=section.node();return existing!=null?existing:IdNode.of(section.cells());
            }finally{readLock.unlock();}
        }
        return node(key,SOLID);
    }
    public int lookupNoiseSection(int sx,int sy,int sz,int[][] variedOut){
        return noiseBiomes.lookupSection(sx,sy,sz,variedOut);
    }
    public int[] noiseBiomes(LodNodeKey key){
        return noiseBiomes.clone64(key);
    }
    /** Read-only raw noise biome array ({@code int[1]} if uniform, {@code int[64]} otherwise), or null if absent. */
    public int[] rawNoiseBiomes(LodNodeKey key){return noiseBiomes.rawArray(key);}
    /** One noise biome ID of a section (quart index x + z*4 + y*16), or -1 when the section was never inserted. */
    public int noiseBiome(LodNodeKey key,int index){
        return noiseBiomes.biomeAt(key,index);
    }
    /** Noise biome IDs (-1 unknown) of the quarts x in [qx0, qx0+nx), z in [qz0, qz0+nz) at each quart Y of {@code qys}. */
    public void noiseBiomes(int qx0,int qz0,int[] qys,int nx,int nz,int[] out){
        int sections=0;int[] sx=new int[8],sy=new int[8],sz=new int[8],foundUniform=new int[8];int[][] foundVaried=new int[8][];
        int[][] variedScratch=new int[1][];
        int curUniform=-1;int[] curVaried=null;int lastX=Integer.MIN_VALUE,lastY=0,lastZ=0;
        for(int i=0;i<qys.length;i++){int qy=qys[i];
            for(int z=0;z<nz;z++)for(int x=0;x<nx;x++){
                int qx=qx0+x,qz=qz0+z;
                if(lastX!=qx>>2||lastY!=qy>>2||lastZ!=qz>>2){
                    lastX=qx>>2;lastY=qy>>2;lastZ=qz>>2;int s=0;
                    while(s<sections&&(sx[s]!=lastX||sy[s]!=lastY||sz[s]!=lastZ))s++;
                    if(s<sections){curUniform=foundUniform[s];curVaried=foundVaried[s];}
                    else{
                        curUniform=noiseBiomes.lookupSection(lastX,lastY,lastZ,variedScratch);
                        curVaried=variedScratch[0];variedScratch[0]=null;
                        if(sections==sx.length){sx=Arrays.copyOf(sx,sections*2);sy=Arrays.copyOf(sy,sections*2);sz=Arrays.copyOf(sz,sections*2);foundUniform=Arrays.copyOf(foundUniform,sections*2);foundVaried=Arrays.copyOf(foundVaried,sections*2);}
                        sx[sections]=lastX;sy[sections]=lastY;sz[sections]=lastZ;foundUniform[sections]=curUniform;foundVaried[sections++]=curVaried;
                    }
                }
                int id=curUniform>=0?curUniform:(curVaried==null?-1:curVaried[(qx&3)+(qz&3)*4+(qy&3)*16]);
                out[x+z*nx+i*nx*nz]=id;
            }
        }
    }
    public record NoiseEntry(LodNodeKey key,int[] noise){}
    public record NodeEntry(LodNodeKey key,IdNode node){}
    public record DropEntry(LodNodeKey key,byte[] drops){}
    public record ColdEntry(LodNodeKey key,byte[] blob){}
    public record PackedNoise(long[] packedKeys,int[] inlineOrVaried,List<int[]> variedNodes,List<NoiseEntry> overflow){
        public static final PackedNoise EMPTY=new PackedNoise(new long[0],new int[0],List.of(),List.of());
        public int size(){return packedKeys.length+overflow.size();}
    }
    public record WarmData(List<NoiseEntry> noiseBiomes,List<NodeEntry> solidNodes,List<NodeEntry> fluidNodes,List<DropEntry> fluidDrops,List<ColdEntry> coldSolidNodes,List<ColdEntry> coldFluidNodes,PackedNoise packedNoise,long[] l0HashKeys,long[] l0Hashes){
        private static final long[] EMPTY_LONGS=new long[0];
        public WarmData(List<NoiseEntry> noiseBiomes,List<NodeEntry> solidNodes,List<NodeEntry> fluidNodes,List<DropEntry> fluidDrops,List<ColdEntry> coldSolidNodes,List<ColdEntry> coldFluidNodes,PackedNoise packedNoise){
            this(noiseBiomes,solidNodes,fluidNodes,fluidDrops,coldSolidNodes,coldFluidNodes,packedNoise,EMPTY_LONGS,EMPTY_LONGS);
        }
        public WarmData(List<NoiseEntry> noiseBiomes,List<NodeEntry> solidNodes,List<NodeEntry> fluidNodes,List<DropEntry> fluidDrops){
            this(noiseBiomes,solidNodes,fluidNodes,fluidDrops,List.of(),List.of(),PackedNoise.EMPTY,EMPTY_LONGS,EMPTY_LONGS);
        }
        public WarmData(List<NoiseEntry> noiseBiomes,List<NodeEntry> solidNodes,List<NodeEntry> fluidNodes,List<DropEntry> fluidDrops,List<ColdEntry> coldSolidNodes,List<ColdEntry> coldFluidNodes){
            this(noiseBiomes,solidNodes,fluidNodes,fluidDrops,coldSolidNodes,coldFluidNodes,PackedNoise.EMPTY,EMPTY_LONGS,EMPTY_LONGS);
        }
        public int noiseCount(){return noiseBiomes.size()+packedNoise.size();}
        public int solidCount(){return solidNodes.size()+coldSolidNodes.size();}
        public int fluidCount(){return fluidNodes.size()+coldFluidNodes.size();}
    }

    private static void snapshotChannel(Channel ch,List<NodeEntry> nodes,List<Map.Entry<LodNodeKey,byte[]>> coldNodes,List<Map.Entry<LodNodeKey,int[]>> raw){
        for(var it=ch.ancestors.long2ObjectEntrySet().fastIterator();it.hasNext();){var e=it.next();nodes.add(new NodeEntry(unpackKey(e.getLongKey()),e.getValue()));}
        ch.cold.forEach((pk,blob)->coldNodes.add(Map.entry(unpackKey(pk),blob)));
        for(var it=ch.hot.long2ObjectEntrySet().fastIterator();it.hasNext();){
            var e=it.next();long k=e.getLongKey();
            if(!ch.ancestors.containsKey(k)&&!ch.cold.containsKey(k)){
                var slot=e.getValue();IdNode cached=slot.compact;
                if(cached!=null)nodes.add(new NodeEntry(unpackKey(k),cached));
                else raw.add(Map.entry(unpackKey(k),slot.cells.clone()));
            }
        }
        if(ch.unpackedAncestors!=null)for(var e:ch.unpackedAncestors.entrySet())nodes.add(new NodeEntry(e.getKey(),e.getValue()));
        if(ch.unpackedCold!=null)for(var e:ch.unpackedCold.entrySet())coldNodes.add(Map.entry(e.getKey(),e.getValue()));
        if(ch.unpackedHot!=null)for(var e:ch.unpackedHot.entrySet()){
            if((ch.unpackedAncestors==null||!ch.unpackedAncestors.containsKey(e.getKey()))&&(ch.unpackedCold==null||!ch.unpackedCold.containsKey(e.getKey()))){
                var slot=e.getValue();IdNode cached=slot.compact;
                if(cached!=null)nodes.add(new NodeEntry(e.getKey(),cached));
                else raw.add(Map.entry(e.getKey(),slot.cells.clone()));
            }
        }
    }

    /** Snapshots L0 noise biomes and L1..TOP ancestors/drops cleanly with minimal lock time (hot/cold decoding runs off-lock). */
    public WarmData snapshotWarmData(){
        return snapshotWarmData(true);
    }
    /** Snapshots L0 noise biomes and L1..TOP ancestors/drops while keeping cold blobs compressed for zero-decode serialization. */
    public WarmData snapshotWarmDataFast(){
        return snapshotWarmData(false);
    }
    private WarmData snapshotWarmData(boolean decodeCold){
        var solidNodes=new ArrayList<NodeEntry>();
        var fluidNodes=new ArrayList<NodeEntry>();
        var fluidDrops=new ArrayList<DropEntry>();
        var solidCold=new ArrayList<Map.Entry<LodNodeKey,byte[]>>();
        var fluidCold=new ArrayList<Map.Entry<LodNodeKey,byte[]>>();
        var solidRaw=new ArrayList<Map.Entry<LodNodeKey,int[]>>();
        var fluidRaw=new ArrayList<Map.Entry<LodNodeKey,int[]>>();
        long[] hashKeys;long[] hashVals;
        List<NoiseEntry> noiseList;
        PackedNoise packedNoise;
        readLock.lock();
        try{
            snapshotChannel(channels[SOLID],solidNodes,solidCold,solidRaw);
            snapshotChannel(channels[FLUID],fluidNodes,fluidCold,fluidRaw);
            var seenDropKeys=new it.unimi.dsi.fastutil.longs.LongOpenHashSet();
            for(var it=channels[FLUID].hot.long2ObjectEntrySet().fastIterator();it.hasNext();){
                var e=it.next();byte[] hd=e.getValue().drops;
                if(hd!=null){
                    seenDropKeys.add(e.getLongKey());
                    byte[] enc=decodeCold?hd.clone():encodeDrops(hd);
                    if(enc!=null)fluidDrops.add(new DropEntry(unpackKey(e.getLongKey()),enc));
                }
            }
            for(var it=channels[FLUID].drops.long2ObjectEntrySet().fastIterator();it.hasNext();){
                var e=it.next();
                if(!seenDropKeys.contains(e.getLongKey())){
                    byte[] d=decodeCold?decodeDrops(e.getValue()).clone():e.getValue().clone();
                    fluidDrops.add(new DropEntry(unpackKey(e.getLongKey()),d));
                }
            }
            java.util.HashSet<LodNodeKey> seenUnpackedDrops=null;
            if(channels[FLUID].unpackedHot!=null)for(var e:channels[FLUID].unpackedHot.entrySet()){
                byte[] hd=e.getValue().drops;
                if(hd!=null){
                    if(seenUnpackedDrops==null)seenUnpackedDrops=new java.util.HashSet<>();
                    seenUnpackedDrops.add(e.getKey());
                    byte[] enc=decodeCold?hd.clone():encodeDrops(hd);
                    if(enc!=null)fluidDrops.add(new DropEntry(e.getKey(),enc));
                }
            }
            if(channels[FLUID].unpackedDrops!=null)for(var e:channels[FLUID].unpackedDrops.entrySet()){
                if(seenUnpackedDrops==null||!seenUnpackedDrops.contains(e.getKey())){
                    byte[] d=decodeCold?decodeDrops(e.getValue()).clone():e.getValue().clone();
                    fluidDrops.add(new DropEntry(e.getKey(),d));
                }
            }
            int hc=levelZeroHashes.size();
            hashKeys=new long[hc];hashVals=new long[hc];int hi=0;
            for(var it=levelZeroHashes.long2LongEntrySet().fastIterator();it.hasNext();){var e=it.next();hashKeys[hi]=e.getLongKey();hashVals[hi++]=e.getLongValue();}
            noiseList=decodeCold?noiseBiomes.snapshotLegacyList():List.<NoiseEntry>of();
            packedNoise=decodeCold?PackedNoise.EMPTY:noiseBiomes.snapshotPacked();
        }finally{readLock.unlock();}
        var coldSolidNodes=decodeCold?List.<ColdEntry>of():new ArrayList<ColdEntry>(solidCold.size());
        var coldFluidNodes=decodeCold?List.<ColdEntry>of():new ArrayList<ColdEntry>(fluidCold.size());
        if(decodeCold){
            for(var c:solidCold)solidNodes.add(new NodeEntry(c.getKey(),IdNode.decodeCold(c.getValue())));
            for(var c:fluidCold)fluidNodes.add(new NodeEntry(c.getKey(),IdNode.decodeCold(c.getValue())));
        }else{
            for(var c:solidCold)coldSolidNodes.add(new ColdEntry(c.getKey(),c.getValue()));
            for(var c:fluidCold)coldFluidNodes.add(new ColdEntry(c.getKey(),c.getValue()));
        }
        for(var r:solidRaw)solidNodes.add(new NodeEntry(r.getKey(),IdNode.of(r.getValue())));
        for(var r:fluidRaw)fluidNodes.add(new NodeEntry(r.getKey(),IdNode.of(r.getValue())));
        return new WarmData(noiseList,solidNodes,fluidNodes,fluidDrops,coldSolidNodes,coldFluidNodes,packedNoise,hashKeys,hashVals);
    }
    private static void splitWarmCold(List<NodeEntry> entries,int warmCap,List<NodeEntry> warmOut,List<Map.Entry<LodNodeKey,byte[]>> coldOut){
        int n=entries.size();
        int coldCutoff=Math.max(0,n-warmCap);
        if(coldCutoff>=256){
            var parallelCold=java.util.stream.IntStream.range(0,coldCutoff).parallel()
                    .mapToObj(i->{var e=entries.get(i);return Map.entry(e.key(),e.node().encodeCold(EMPTY_STATE));})
                    .toList();
            coldOut.addAll(parallelCold);
            for(int i=coldCutoff;i<n;i++)warmOut.add(entries.get(i));
            return;
        }
        for(int i=0;i<n;i++){
            var e=entries.get(i);
            if(i<coldCutoff)coldOut.add(Map.entry(e.key(),e.node().encodeCold(EMPTY_STATE)));
            else warmOut.add(e);
        }
    }
    /** Restores sharded L0 noise-biome entries without holding the channel {@code writeLock}. */
    public void restorePackedNoise(PackedNoise packedNoise){
        if(packedNoise!=null&&packedNoise.size()>0)noiseBiomes.restorePacked(packedNoise);
    }
    /** Restores warm/cold ancestor nodes and fluid drops using putIfAbsent so newer live writes win. */
    public void restoreWarmAncestors(List<NodeEntry> solidNodes,List<NodeEntry> fluidNodes,List<DropEntry> fluidDrops,
            List<ColdEntry> coldSolidNodes,List<ColdEntry> coldFluidNodes){
        var solidWarm=new ArrayList<NodeEntry>(Math.min(channels[SOLID].channelWarmLimit,solidNodes.size()));
        var solidCold=new ArrayList<Map.Entry<LodNodeKey,byte[]>>(Math.max(0,solidNodes.size()-channels[SOLID].channelWarmLimit));
        splitWarmCold(solidNodes,channels[SOLID].channelWarmLimit,solidWarm,solidCold);
        var fluidWarm=new ArrayList<NodeEntry>(Math.min(channels[FLUID].channelWarmLimit,fluidNodes.size()));
        var fluidCold=new ArrayList<Map.Entry<LodNodeKey,byte[]>>(Math.max(0,fluidNodes.size()-channels[FLUID].channelWarmLimit));
        splitWarmCold(fluidNodes,channels[FLUID].channelWarmLimit,fluidWarm,fluidCold);
        writeLock.lock();
        try{
            if(!solidCold.isEmpty()||!coldSolidNodes.isEmpty()){
                channels[SOLID].cold.prepareForBulkLoad(solidCold.size()+coldSolidNodes.size());
            }
            if(!fluidCold.isEmpty()||!coldFluidNodes.isEmpty()){
                channels[FLUID].cold.prepareForBulkLoad(fluidCold.size()+coldFluidNodes.size());
            }
            for(var e:solidWarm)channels[SOLID].putAncestorIfAbsent(e.key(),e.key().packed(),e.node());
            for(var e:solidCold)channels[SOLID].putColdIfAbsent(e.getKey(),e.getKey().packed(),e.getValue());
            for(var c:coldSolidNodes)channels[SOLID].putColdIfAbsent(c.key(),c.key().packed(),c.blob());
            for(var e:fluidWarm)channels[FLUID].putAncestorIfAbsent(e.key(),e.key().packed(),e.node());
            for(var e:fluidCold)channels[FLUID].putColdIfAbsent(e.getKey(),e.getKey().packed(),e.getValue());
            for(var c:coldFluidNodes)channels[FLUID].putColdIfAbsent(c.key(),c.key().packed(),c.blob());
            for(var e:fluidDrops)channels[FLUID].putDropsIfAbsent(e.key(),e.key().packed(),e.drops());
        }finally{writeLock.unlock();}
    }
    /** Builds large hash maps off-lock and swaps them under {@code writeLock} while preserving newer live entries. */
    public void restoreL0Hashes(long[] hk,long[] hv){
        if(hk==null||hv==null)return;
        int hlen=Math.min(hk.length,hv.length);
        if(hlen<=0)return;
        if(hlen>1024){
            var built=new Long2LongOpenHashMap(hlen);
            built.defaultReturnValue(0L);
            for(int i=0;i<hlen;i++)built.put(hk[i],hv[i]);
            writeLock.lock();
            try{
                if(levelZeroHashes.isEmpty()){
                    levelZeroHashes=built;
                }else{
                    for(var it=levelZeroHashes.long2LongEntrySet().fastIterator();it.hasNext();){
                        var e=it.next();
                        built.put(e.getLongKey(),e.getLongValue());
                    }
                    levelZeroHashes=built;
                }
            }finally{writeLock.unlock();}
            return;
        }
        writeLock.lock();
        try{
            for(int i=0;i<hlen;i++)levelZeroHashes.putIfAbsent(hk[i],hv[i]);
        }finally{writeLock.unlock();}
    }
    /** Restores warm-reloaded noise biomes and ancestors using putIfAbsent so newer live writes win. */
    public void restoreWarmData(WarmData data){
        if(data==null)return;
        for(var e:data.noiseBiomes())noiseBiomes.putIfAbsentEntry(e.key(),e.noise());
        restorePackedNoise(data.packedNoise());
        restoreWarmAncestors(data.solidNodes(),data.fluidNodes(),data.fluidDrops(),data.coldSolidNodes(),data.coldFluidNodes());
        restoreL0Hashes(data.l0HashKeys(),data.l0Hashes());
    }

    /** Streams encoded cold blobs from {@code in} directly into {@code OffHeapColdStore} without heap per-node objects. */
    public int restoreColdChannelStream(int channelIndex,java.io.DataInputStream in,int maxCount)throws java.io.IOException{
        int count=in.readInt();
        if(count<0||count>maxCount)throw new java.io.IOException("Invalid warm cold-node count: "+count);
        if(count==0)return 0;
        Channel ch=channels[channelIndex];
        writeLock.lock();
        try{ch.cold.prepareForBulkLoad(count);}finally{writeLock.unlock();}

        final int batchCap=4096;
        final int bufLimit=4*1024*1024;
        long[] bPacked=new long[batchCap];
        int[] bLvl=new int[batchCap],bX=new int[batchCap],bY=new int[batchCap],bZ=new int[batchCap];
        int[] bOff=new int[batchCap],bLen=new int[batchCap];
        byte[] arena=new byte[bufLimit];
        byte[] hdr=new byte[17];
        var hb=java.nio.ByteBuffer.wrap(hdr);

        int idx=0;
        while(idx<count){
            int n=0,arenaUsed=0;
            while(idx<count&&n<batchCap){
                in.readFully(hdr,0,17);
                hb.position(0);
                int lvl=hb.get()&255;
                int x=hb.getInt(),y=hb.getInt(),z=hb.getInt();
                int len=hb.getInt();
                if(len<1||len>IdNode.MAX_ENCODED_BYTES+64)throw new java.io.IOException("Invalid warm cold-node byte length: "+len);
                if(arenaUsed+len>arena.length){
                    if(arenaUsed==0){
                        arena=new byte[len];
                    }else if(len<=bufLimit){
                        // Flush accumulated batch before overwriting arena, carrying this already-read header cleanly.
                        commitColdSliceBatch(ch,n,bPacked,bLvl,bX,bY,bZ,bOff,bLen,arena);
                        n=0;arenaUsed=0;
                    }else{
                        arena=Arrays.copyOf(arena,arenaUsed+len);
                    }
                }
                in.readFully(arena,arenaUsed,len);
                bPacked[n]=LodNodeKey.pack(lvl,x,y,z);
                bLvl[n]=lvl;bX[n]=x;bY[n]=y;bZ[n]=z;
                bOff[n]=arenaUsed;bLen[n]=len;
                arenaUsed+=len;
                n++;idx++;
            }
            if(n>0)commitColdSliceBatch(ch,n,bPacked,bLvl,bX,bY,bZ,bOff,bLen,arena);
        }
        return count;
    }

    private void commitColdSliceBatch(Channel ch,int n,long[] packed,int[] lvl,int[] x,int[] y,int[] z,
                                      int[] off,int[] len,byte[] arena){
        writeLock.lock();
        try{
            for(int i=0;i<n;i++){
                long pk=packed[i];
                if(pk!=LodNodeKey.UNPACKED){
                    if(!ch.hot.containsKey(pk)&&!ch.ancestors.containsKey(pk)){
                        ch.ancestorBytes+=ch.cold.putSliceIfAbsent(pk,arena,off[i],len[i]);
                    }
                }else{
                    var key=new LodNodeKey(lvl[i],x[i],y[i],z[i]);
                    if((ch.unpackedHot==null||!ch.unpackedHot.containsKey(key))
                            &&(ch.unpackedAncestors==null||!ch.unpackedAncestors.containsKey(key))){
                        if(ch.unpackedCold==null)ch.unpackedCold=new HashMap<>();
                        if(!ch.unpackedCold.containsKey(key)){
                            byte[] copy=Arrays.copyOfRange(arena,off[i],off[i]+len[i]);
                            ch.unpackedCold.put(key,copy);
                            ch.ancestorBytes+=Channel.coldBytes(copy);
                        }
                    }
                }
            }
        }finally{writeLock.unlock();}
    }

    /** Collects restored L0 noise keys matching {@code filter} without acquiring the ancestor write/read lock. */
    public void collectWarmL0Keys(java.util.function.LongPredicate packedFilter,java.util.function.Predicate<LodNodeKey> filter,List<LodNodeKey> l0Out){
        noiseBiomes.collectKeys(packedFilter,filter,l0Out);
    }
    /** Collects and partitions restored complete L1..TOP keys in a single lock pass without allocating skipped keys. */
    public void collectAndPartitionWarmCoarseKeys(
            java.util.function.LongPredicate packedFilter,java.util.function.Predicate<LodNodeKey> filter,
            int minY,int height,boolean skipExterior,List<LodNodeKey> nonEmptyOut,List<LodNodeKey> emptyOut){
        readLock.lock();
        try{
            var solid=channels[SOLID];
            for(LongIterator it=solid.ancestors.keySet().iterator();it.hasNext();){
                long pk=it.nextLong();int lvl=packedLevel(pk);
                if(lvl<=0||(skipExterior&&isExteriorY(lvl,packedY(pk),minY,height))||!packedFilter.test(pk))continue;
                int cls=classifyCoarseLocked(null,pk,minY,height);if(cls==0)continue;
                var key=unpackKey(pk);if(filter.test(key))(cls==2?emptyOut:nonEmptyOut).add(key);
            }
            for(LongIterator it=solid.cold.keyIterator();it.hasNext();){
                long pk=it.nextLong();int lvl=packedLevel(pk);
                if(lvl<=0||(skipExterior&&isExteriorY(lvl,packedY(pk),minY,height))||!packedFilter.test(pk))continue;
                int cls=classifyCoarseLocked(null,pk,minY,height);if(cls==0)continue;
                var key=unpackKey(pk);if(filter.test(key))(cls==2?emptyOut:nonEmptyOut).add(key);
            }
            for(LongIterator it=solid.hot.keySet().iterator();it.hasNext();){
                long pk=it.nextLong();int lvl=packedLevel(pk);
                if(lvl<=0||(skipExterior&&isExteriorY(lvl,packedY(pk),minY,height))
                        ||solid.ancestors.containsKey(pk)||solid.cold.containsKey(pk)||!packedFilter.test(pk))continue;
                int cls=classifyCoarseLocked(null,pk,minY,height);if(cls==0)continue;
                var key=unpackKey(pk);if(filter.test(key))(cls==2?emptyOut:nonEmptyOut).add(key);
            }
            if(solid.unpackedAncestors!=null)for(var key:solid.unpackedAncestors.keySet()){
                int lvl=key.level();if(lvl<=0||(skipExterior&&isExteriorY(lvl,key.y(),minY,height))||!filter.test(key))continue;
                int cls=classifyCoarseLocked(key,LodNodeKey.UNPACKED,minY,height);if(cls!=0)(cls==2?emptyOut:nonEmptyOut).add(key);
            }
            if(solid.unpackedCold!=null)for(var key:solid.unpackedCold.keySet()){
                int lvl=key.level();if(lvl<=0||(skipExterior&&isExteriorY(lvl,key.y(),minY,height))||!filter.test(key))continue;
                int cls=classifyCoarseLocked(key,LodNodeKey.UNPACKED,minY,height);if(cls!=0)(cls==2?emptyOut:nonEmptyOut).add(key);
            }
            if(solid.unpackedHot!=null)for(var key:solid.unpackedHot.keySet()){
                int lvl=key.level();if(lvl<=0||(skipExterior&&isExteriorY(lvl,key.y(),minY,height))
                        ||(solid.unpackedAncestors!=null&&solid.unpackedAncestors.containsKey(key))
                        ||(solid.unpackedCold!=null&&solid.unpackedCold.containsKey(key))
                        ||!filter.test(key))continue;
                int cls=classifyCoarseLocked(key,LodNodeKey.UNPACKED,minY,height);if(cls!=0)(cls==2?emptyOut:nonEmptyOut).add(key);
            }
        }finally{readLock.unlock();}
    }
    /** Collects restored complete L1..TOP keys matching {@code filter} without scanning L0 noise biomes. */
    public void collectWarmCoarseKeys(java.util.function.LongPredicate packedFilter,java.util.function.Predicate<LodNodeKey> filter,int minY,int height,List<LodNodeKey> coarseOut){
        readLock.lock();
        try{
            var solid=channels[SOLID];
            for(LongIterator it=solid.ancestors.keySet().iterator();it.hasNext();){
                long pk=it.nextLong();if(packedLevel(pk)<=0||!packedFilter.test(pk))continue;
                var key=unpackKey(pk);if(filter.test(key)&&completeLocked(key,pk,minY,height))coarseOut.add(key);
            }
            for(LongIterator it=solid.cold.keyIterator();it.hasNext();){
                long pk=it.nextLong();if(packedLevel(pk)<=0||!packedFilter.test(pk))continue;
                var key=unpackKey(pk);if(filter.test(key)&&completeLocked(key,pk,minY,height))coarseOut.add(key);
            }
            for(LongIterator it=solid.hot.keySet().iterator();it.hasNext();){
                long pk=it.nextLong();if(packedLevel(pk)<=0||solid.ancestors.containsKey(pk)||solid.cold.containsKey(pk)||!packedFilter.test(pk))continue;
                var key=unpackKey(pk);if(filter.test(key)&&completeLocked(key,pk,minY,height))coarseOut.add(key);
            }
            if(solid.unpackedAncestors!=null)for(var key:solid.unpackedAncestors.keySet())if(key.level()>0&&filter.test(key)&&completeLocked(key,LodNodeKey.UNPACKED,minY,height))coarseOut.add(key);
            if(solid.unpackedCold!=null)for(var key:solid.unpackedCold.keySet())if(key.level()>0&&filter.test(key)&&completeLocked(key,LodNodeKey.UNPACKED,minY,height))coarseOut.add(key);
            if(solid.unpackedHot!=null)for(var key:solid.unpackedHot.keySet())if(key.level()>0&&(solid.unpackedAncestors==null||!solid.unpackedAncestors.containsKey(key))&&(solid.unpackedCold==null||!solid.unpackedCold.containsKey(key))&&filter.test(key)&&completeLocked(key,LodNodeKey.UNPACKED,minY,height))coarseOut.add(key);
        }finally{readLock.unlock();}
    }
    /** Collects restored L0 and complete L1..TOP keys matching {@code filter} without hitting storage. */
    public void collectWarmKeys(java.util.function.Predicate<LodNodeKey> filter,int minY,int height,List<LodNodeKey> l0Out,List<LodNodeKey> coarseOut){
        collectWarmKeys(pk->filter.test(unpackKey(pk)),filter,minY,height,l0Out,coarseOut);
    }
    public void collectWarmKeys(java.util.function.LongPredicate packedFilter,java.util.function.Predicate<LodNodeKey> filter,int minY,int height,List<LodNodeKey> l0Out,List<LodNodeKey> coarseOut){
        collectWarmL0Keys(packedFilter,filter,l0Out);
        collectWarmCoarseKeys(packedFilter,filter,minY,height,coarseOut);
    }
    /** When true (idFactsLite + idCoarseOnDemand), updates to existing sections only report ancestors whose voxels/drops or biomes changed. */
    public void setReportOnlyChangedAncestors(boolean enabled){this.reportOnlyChangedAncestors=enabled;}
    public boolean hasChanged(){return hasChangedAncestors;}
    public long insertCount(){return inserts.sum();}
    /** Ancestors changed since the last call (each once), and forgets them. */
    public java.util.List<LodNodeKey> drainChanged(){
        if(!hasChangedAncestors)return java.util.List.of();
        writeLock.lock();
        try{
            int count=changedPacked.size()+(changedUnpacked==null?0:changedUnpacked.size());
            if(count==0){hasChangedAncestors=false;return java.util.List.of();}
            var out=new java.util.ArrayList<LodNodeKey>(count);
            for(LongIterator it=changedPacked.iterator();it.hasNext();)out.add(unpackKey(it.nextLong()));
            changedPacked.clear();
            if(changedUnpacked!=null){out.addAll(changedUnpacked);changedUnpacked.clear();}
            hasChangedAncestors=false;
            return out;
        }
        finally{writeLock.unlock();}
    }
    public int pendingChanged(){
        readLock.lock();
        try{return changedPacked.size()+(changedUnpacked==null?0:changedUnpacked.size());}
        finally{readLock.unlock();}
    }
    private static long channelNodeCount(Channel c){
        long nodes=c.ancestors.size()+c.cold.size()+(c.unpackedAncestors==null?0:c.unpackedAncestors.size())+(c.unpackedCold==null?0:c.unpackedCold.size());
        for(LongIterator it=c.hot.keySet().iterator();it.hasNext();){long k=it.nextLong();if(!c.ancestors.containsKey(k)&&!c.cold.containsKey(k))nodes++;}
        if(c.unpackedHot!=null)for(var k:c.unpackedHot.keySet())if((c.unpackedAncestors==null||!c.unpackedAncestors.containsKey(k))&&(c.unpackedCold==null||!c.unpackedCold.containsKey(k)))nodes++;
        return nodes;
    }
    private static long channelHotBytes(Channel c){
        long hotCount=c.hot.size()+(c.unpackedHot==null?0:c.unpackedHot.size());
        long hotDropBytes=0L;
        for(var it=c.hot.long2ObjectEntrySet().fastIterator();it.hasNext();)if(it.next().getValue().drops!=null)hotDropBytes+=4096L;
        if(c.unpackedHot!=null)for(var s:c.unpackedHot.values())if(s.drops!=null)hotDropBytes+=4096L;
        return c.ancestorBytes+hotCount*16384L+c.dropsBytes+hotDropBytes;
    }
    public Map<String,Long> stats(){
        readLock.lock();
        try{
            var out=new LinkedHashMap<String,Long>();
            out.put("idInserts",inserts.sum());out.put("idUnchanged",unchanged.sum());out.put("idParentUpdates",parentUpdates.sum());
            out.put("idInsertNanos",insertNanos.sum());out.put("idParentNanos",parentNanos.sum());out.put("idHotNanos",hotNanos.sum());
            out.put("idEvicted",evicted.sum());out.put("idLevelZeroNodes",(long)(levelZero.size()+(unpackedLevelZero==null?0:unpackedLevelZero.size())));out.put("idLevelZeroBytes",levelZeroBytes);
            long nodes=0,bytes=0,hotSlots=0,coldNativeBytes=0;
            for(var c:channels){
                nodes+=channelNodeCount(c);
                bytes+=channelHotBytes(c);
                hotSlots+=c.hot.size()+(c.unpackedHot==null?0:c.unpackedHot.size());
                coldNativeBytes+=c.cold.nativeAllocatedBytes();
            }
            out.put("idAncestorNodes",nodes);out.put("idAncestorBytes",bytes);out.put("idStates",(long)palette.states());
            out.put("idHotSlots",hotSlots);out.put("idIdleHotDemoted",idleHotDemoted.sum());
            out.put("idColdNativeBytes",coldNativeBytes);
            return out;
        }finally{readLock.unlock();}
    }

    /** Sharded primitive L0 noise-biome map: uniform sections store single biome ID inline without array or key objects. */
    private static final class NoiseTable {
        private static final int SHARDS=64,SHARD_MASK=SHARDS-1;
        private static final class Shard {
            final StampedLock lock=new StampedLock();
            Long2IntOpenHashMap uniform=new Long2IntOpenHashMap(256);
            Long2ObjectOpenHashMap<int[]> varied=new Long2ObjectOpenHashMap<>(32);
            HashMap<LodNodeKey,int[]> unpacked;
            Shard(){uniform.defaultReturnValue(-1);}
        }
        private final Shard[] shards=new Shard[SHARDS];
        final java.util.concurrent.atomic.AtomicLong version=new java.util.concurrent.atomic.AtomicLong(1L);
        NoiseTable(){for(int i=0;i<SHARDS;i++)shards[i]=new Shard();}
        private static int shardIdx(long packed){long h=packed*0x9E3779B97F4A7C15L;return (int)((h^(h>>>32))&SHARD_MASK);}
        private static int[] rawArrayFor(int uniform,int[] varied){return uniform>=0?new int[]{uniform}:varied;}

        boolean contains(LodNodeKey key){
            long packed=key.packed();
            if(packed==LodNodeKey.UNPACKED){
                Shard s=shards[0];long st=s.lock.readLock();
                try{return s.unpacked!=null&&s.unpacked.containsKey(key);}
                finally{s.lock.unlockRead(st);}
            }
            Shard s=shards[shardIdx(packed)];long st=s.lock.readLock();
            try{return s.uniform.containsKey(packed)||s.varied.containsKey(packed);}
            finally{s.lock.unlockRead(st);}
        }

        boolean contains(int sx,int sy,int sz){
            long packed=LodNodeKey.pack(0,sx,sy,sz);
            if(packed==LodNodeKey.UNPACKED)return contains(new LodNodeKey(0,sx,sy,sz));
            Shard s=shards[shardIdx(packed)];long st=s.lock.readLock();
            try{return s.uniform.containsKey(packed)||s.varied.containsKey(packed);}
            finally{s.lock.unlockRead(st);}
        }

        private static boolean sameBiomeArray(int[] stored,int[] incoming,int first,boolean allSame){
            if(stored==null||incoming==null||incoming.length==0)return false;
            if(stored.length==1)return allSame&&first==stored[0];
            if(incoming.length==1){
                int v=incoming[0];
                for(int x:stored)if(x!=v)return false;
                return true;
            }
            return Arrays.equals(stored,incoming);
        }

        boolean matches(LodNodeKey key,long packed,int[] incoming){
            if(incoming==null||incoming.length==0)return false;
            int first=incoming[0];
            boolean allSame=true;
            for(int i=1;i<incoming.length;i++)if(incoming[i]!=first){allSame=false;break;}
            if(packed==LodNodeKey.UNPACKED){
                Shard s=shards[0];long st=s.lock.readLock();
                try{
                    int[] arr=s.unpacked==null?null:s.unpacked.get(key);
                    return sameBiomeArray(arr,incoming,first,allSame);
                }finally{s.lock.unlockRead(st);}
            }
            Shard s=shards[shardIdx(packed)];long st=s.lock.readLock();
            try{
                int u=s.uniform.get(packed);
                if(u>=0)return allSame&&first==u;
                int[] v=s.varied.get(packed);
                return sameBiomeArray(v,incoming,first,allSame);
            }finally{s.lock.unlockRead(st);}
        }

        boolean containsPacked(long packed){
            if(packed==LodNodeKey.UNPACKED)return false;
            Shard s=shards[shardIdx(packed)];long st=s.lock.readLock();
            try{return s.uniform.containsKey(packed)||s.varied.containsKey(packed);}
            finally{s.lock.unlockRead(st);}
        }

        /** Returns 0 if existed unchanged, 1 if newly inserted, 2 if existed and noise changed. */
        int putStatus(LodNodeKey key,long packed,int uniformBiome,int[] varied){
            int status;
            if(packed==LodNodeKey.UNPACKED){
                int[] next=varied!=null?varied:new int[]{uniformBiome};
                Shard s=shards[0];long st=s.lock.writeLock();
                try{
                    if(s.unpacked==null)s.unpacked=new HashMap<>();
                    int[] prev=s.unpacked.put(key,next);
                    status=prev==null?1:(Arrays.equals(prev,next)?0:2);
                }finally{s.lock.unlockWrite(st);}
            }else{
                Shard s=shards[shardIdx(packed)];long st=s.lock.writeLock();
                try{
                    if(varied==null){
                        int prevU=s.uniform.put(packed,uniformBiome);
                        if(prevU>=0)status=prevU!=uniformBiome?2:0;
                        else status=s.varied.remove(packed)!=null?2:1;
                    }else{
                        int[] prevV=s.varied.put(packed,varied);
                        if(prevV!=null)status=Arrays.equals(prevV,varied)?0:2;
                        else status=s.uniform.remove(packed)>=0?2:1;
                    }
                }finally{s.lock.unlockWrite(st);}
            }
            if(status!=0)version.incrementAndGet();
            return status;
        }

        void putIfAbsentEntry(LodNodeKey key,int[] rawNoise){
            if(rawNoise==null||rawNoise.length==0)return;
            int uniformBiome=-1;int[] varied=null;
            boolean uniform=true;
            for(int i=1;i<rawNoise.length;i++)if(rawNoise[i]!=rawNoise[0]){uniform=false;break;}
            if(uniform&&rawNoise[0]>=0)uniformBiome=rawNoise[0];
            else varied=rawNoise;
            long packed=key.packed();
            if(packed==LodNodeKey.UNPACKED){
                int[] stored=varied!=null?varied:new int[]{uniformBiome};
                boolean inserted;
                Shard s=shards[0];long st=s.lock.writeLock();
                try{
                    if(s.unpacked==null)s.unpacked=new HashMap<>();
                    inserted=s.unpacked.putIfAbsent(key,stored)==null;
                }finally{s.lock.unlockWrite(st);}
                if(inserted)version.incrementAndGet();
                return;
            }
            putPackedIfAbsent(packed,uniformBiome,varied);
        }

        void putPackedIfAbsent(long packed,int uniformBiome,int[] varied){
            boolean inserted=false;
            Shard s=shards[shardIdx(packed)];long st=s.lock.writeLock();
            try{
                if(!s.uniform.containsKey(packed)&&!s.varied.containsKey(packed)){
                    if(varied==null&&uniformBiome>=0)s.uniform.put(packed,uniformBiome);
                    else s.varied.put(packed,varied!=null?varied:new int[]{uniformBiome});
                    inserted=true;
                }
            }finally{s.lock.unlockWrite(st);}
            if(inserted)version.incrementAndGet();
        }

        void restorePacked(PackedNoise data){
            long[] keys=data.packedKeys();int[] vals=data.inlineOrVaried();List<int[]> variedList=data.variedNodes();
            boolean changed=false;
            if(keys.length>0){
                int[] counts=new int[SHARDS];
                int[] uCounts=new int[SHARDS];
                int[] vCounts=new int[SHARDS];
                for(int i=0;i<keys.length;i++){
                    int b=shardIdx(keys[i]);
                    counts[b]++;
                    if(vals[i]>=0)uCounts[b]++;else vCounts[b]++;
                }
                int[][] buckets=new int[SHARDS][];
                for(int b=0;b<SHARDS;b++)if(counts[b]>0)buckets[b]=new int[counts[b]];
                Arrays.fill(counts,0);
                for(int i=0;i<keys.length;i++){
                    int b=shardIdx(keys[i]);
                    buckets[b][counts[b]++]=i;
                }
                var anyChanged=new java.util.concurrent.atomic.AtomicBoolean();
                java.util.function.IntConsumer applyShard=b->{
                    int[] idx=buckets[b];
                    if(idx==null)return;
                    Shard s=shards[b];long st=s.lock.writeLock();
                    try{
                        boolean fastEmpty=s.uniform.isEmpty()&&s.varied.isEmpty();
                        if(s.uniform.isEmpty()&&uCounts[b]>256){
                            s.uniform=new Long2IntOpenHashMap(uCounts[b]);
                            s.uniform.defaultReturnValue(-1);
                        }
                        if(s.varied.isEmpty()&&vCounts[b]>32){
                            s.varied=new Long2ObjectOpenHashMap<>(vCounts[b]);
                        }
                        boolean localChanged=false;
                        if(fastEmpty){
                            for(int i:idx){
                                int v=vals[i];
                                if(v>=0)s.uniform.put(keys[i],v);
                                else s.varied.put(keys[i],variedList.get(-1-v));
                            }
                            localChanged=idx.length>0;
                        }else{
                            for(int i:idx){
                                long pk=keys[i];
                                if(s.uniform.containsKey(pk)||s.varied.containsKey(pk))continue;
                                int v=vals[i];
                                if(v>=0)s.uniform.put(pk,v);
                                else s.varied.put(pk,variedList.get(-1-v));
                                localChanged=true;
                            }
                        }
                        if(localChanged)anyChanged.set(true);
                    }finally{s.lock.unlockWrite(st);}
                };
                if(keys.length>=65_536)java.util.stream.IntStream.range(0,SHARDS).parallel().forEach(applyShard);
                else for(int b=0;b<SHARDS;b++)applyShard.accept(b);
                changed=anyChanged.get();
            }
            if(changed)version.incrementAndGet();
            for(var oe:data.overflow())putIfAbsentEntry(oe.key(),oe.noise());
        }

        void restoreNoiseBatch(List<LodNodeKey> keys,List<int[]> noises,int count){
            int[] shardCounts=new int[SHARDS];
            long[] packed=new long[count];
            for(int i=0;i<count;i++){
                long pk=keys.get(i).packed();
                packed[i]=pk;
                if(pk!=LodNodeKey.UNPACKED)shardCounts[shardIdx(pk)]++;
            }
            int[][] buckets=new int[SHARDS][];
            for(int b=0;b<SHARDS;b++)if(shardCounts[b]>0)buckets[b]=new int[shardCounts[b]];
            Arrays.fill(shardCounts,0);
            for(int i=0;i<count;i++){
                long pk=packed[i];
                if(pk==LodNodeKey.UNPACKED)putIfAbsentEntry(keys.get(i),noises.get(i));
                else{int b=shardIdx(pk);buckets[b][shardCounts[b]++]=i;}
            }
            boolean changed=false;
            for(int b=0;b<SHARDS;b++){
                int[] idx=buckets[b];
                if(idx==null)continue;
                Shard s=shards[b];long st=s.lock.writeLock();
                try{
                    for(int i:idx){
                        long pk=packed[i];
                        if(s.uniform.containsKey(pk)||s.varied.containsKey(pk))continue;
                        int[] rawNoise=noises.get(i);
                        if(rawNoise==null||rawNoise.length==0)continue;
                        boolean uniform=true;
                        for(int j=1;j<rawNoise.length;j++)if(rawNoise[j]!=rawNoise[0]){uniform=false;break;}
                        if(uniform&&rawNoise[0]>=0)s.uniform.put(pk,rawNoise[0]);
                        else s.varied.put(pk,rawNoise);
                        changed=true;
                    }
                }finally{s.lock.unlockWrite(st);}
            }
            if(changed)version.incrementAndGet();
        }

        int lookupSection(int sx,int sy,int sz,int[][] variedOut){
            long packed=LodNodeKey.pack(0,sx,sy,sz);
            if(packed==LodNodeKey.UNPACKED){
                var key=new LodNodeKey(0,sx,sy,sz);
                Shard s=shards[0];long st=s.lock.readLock();
                try{
                    int[] arr=s.unpacked==null?null:s.unpacked.get(key);
                    if(arr==null){variedOut[0]=null;return -1;}
                    if(arr.length==1&&arr[0]>=0){variedOut[0]=null;return arr[0];}
                    variedOut[0]=arr;return -2;
                }finally{s.lock.unlockRead(st);}
            }
            Shard s=shards[shardIdx(packed)];long st=s.lock.readLock();
            try{
                int u=s.uniform.get(packed);
                if(u>=0){variedOut[0]=null;return u;}
                int[] v=s.varied.get(packed);
                if(v==null){variedOut[0]=null;return -1;}
                variedOut[0]=v;return -2;
            }finally{s.lock.unlockRead(st);}
        }

        int biomeAt(LodNodeKey key,int index){
            long packed=key.packed();
            if(packed==LodNodeKey.UNPACKED){
                Shard s=shards[0];long st=s.lock.readLock();
                try{
                    int[] arr=s.unpacked==null?null:s.unpacked.get(key);
                    return arr==null?-1:arr[arr.length==1?0:index];
                }finally{s.lock.unlockRead(st);}
            }
            Shard s=shards[shardIdx(packed)];long st=s.lock.readLock();
            try{
                int u=s.uniform.get(packed);
                if(u>=0)return u;
                int[] v=s.varied.get(packed);
                return v==null?-1:v[v.length==1?0:index];
            }finally{s.lock.unlockRead(st);}
        }

        int[] rawArray(LodNodeKey key){
            long packed=key.packed();
            if(packed==LodNodeKey.UNPACKED){
                Shard s=shards[0];long st=s.lock.readLock();
                try{return s.unpacked==null?null:s.unpacked.get(key);}
                finally{s.lock.unlockRead(st);}
            }
            Shard s=shards[shardIdx(packed)];long st=s.lock.readLock();
            try{
                int u=s.uniform.get(packed);
                return u>=0?new int[]{u}:s.varied.get(packed);
            }finally{s.lock.unlockRead(st);}
        }

        int[] clone64(LodNodeKey key){
            long packed=key.packed();
            if(packed==LodNodeKey.UNPACKED){
                Shard s=shards[0];long st=s.lock.readLock();
                try{
                    int[] arr=s.unpacked==null?null:s.unpacked.get(key);
                    if(arr==null)return null;
                    if(arr.length==64)return arr.clone();
                    int[] out=new int[64];Arrays.fill(out,arr[0]);return out;
                }finally{s.lock.unlockRead(st);}
            }
            Shard s=shards[shardIdx(packed)];long st=s.lock.readLock();
            try{
                int u=s.uniform.get(packed);
                if(u>=0){int[] out=new int[64];Arrays.fill(out,u);return out;}
                int[] v=s.varied.get(packed);
                if(v==null)return null;
                if(v.length==64)return v.clone();
                int[] out=new int[64];Arrays.fill(out,v[0]);return out;
            }finally{s.lock.unlockRead(st);}
        }

        int retain(java.util.function.Predicate<LodNodeKey> keep){
            return retain(pk->keep.test(unpackKey(pk)),keep);
        }

        int retain(java.util.function.LongPredicate packedKeep,java.util.function.Predicate<LodNodeKey> overflowKeep){
            int removed=0;
            for(Shard s:shards){
                long st=s.lock.writeLock();
                try{
                    for(var it=s.uniform.keySet().iterator();it.hasNext();){
                        if(!packedKeep.test(it.nextLong())){it.remove();removed++;}
                    }
                    for(var it=s.varied.keySet().iterator();it.hasNext();){
                        if(!packedKeep.test(it.nextLong())){it.remove();removed++;}
                    }
                    if(s.unpacked!=null){
                        for(var it=s.unpacked.keySet().iterator();it.hasNext();){
                            if(!overflowKeep.test(it.next())){it.remove();removed++;}
                        }
                    }
                }finally{s.lock.unlockWrite(st);}
            }
            if(removed>0)version.incrementAndGet();
            return removed;
        }

        void collectKeys(java.util.function.LongPredicate packedFilter,java.util.function.Predicate<LodNodeKey> filter,List<LodNodeKey> out){
            for(Shard s:shards){
                long st=s.lock.readLock();
                try{
                    for(var it=s.uniform.keySet().iterator();it.hasNext();){
                        long pk=it.nextLong();
                        if(packedFilter.test(pk)){var k=unpackKey(pk);if(filter.test(k))out.add(k);}
                    }
                    for(var it=s.varied.keySet().iterator();it.hasNext();){
                        long pk=it.nextLong();
                        if(packedFilter.test(pk)){var k=unpackKey(pk);if(filter.test(k))out.add(k);}
                    }
                    if(s.unpacked!=null)for(var k:s.unpacked.keySet())if(filter.test(k))out.add(k);
                }finally{s.lock.unlockRead(st);}
            }
        }

        List<NoiseEntry> snapshotLegacyList(){
            var list=new ArrayList<NoiseEntry>();
            for(Shard s:shards){
                long st=s.lock.readLock();
                try{
                    for(var it=s.uniform.long2IntEntrySet().fastIterator();it.hasNext();){
                        var e=it.next();list.add(new NoiseEntry(unpackKey(e.getLongKey()),new int[]{e.getIntValue()}));
                    }
                    for(var it=s.varied.long2ObjectEntrySet().fastIterator();it.hasNext();){
                        var e=it.next();list.add(new NoiseEntry(unpackKey(e.getLongKey()),e.getValue()));
                    }
                    if(s.unpacked!=null)for(var e:s.unpacked.entrySet())list.add(new NoiseEntry(e.getKey(),e.getValue()));
                }finally{s.lock.unlockRead(st);}
            }
            return list;
        }

        PackedNoise snapshotPacked(){
            int approx=0;
            for(Shard s:shards){
                long st=s.lock.readLock();
                try{approx+=s.uniform.size()+s.varied.size();}
                finally{s.lock.unlockRead(st);}
            }
            var keys=new it.unimi.dsi.fastutil.longs.LongArrayList(approx);
            var vals=new it.unimi.dsi.fastutil.ints.IntArrayList(approx);
            var variedList=new ArrayList<int[]>();
            var overflow=new ArrayList<NoiseEntry>();
            for(Shard s:shards){
                long st=s.lock.readLock();
                try{
                    for(var it=s.uniform.long2IntEntrySet().fastIterator();it.hasNext();){
                        var e=it.next();keys.add(e.getLongKey());vals.add(e.getIntValue());
                    }
                    for(var it=s.varied.long2ObjectEntrySet().fastIterator();it.hasNext();){
                        var e=it.next();int idx=variedList.size();variedList.add(e.getValue());
                        keys.add(e.getLongKey());vals.add(-1-idx);
                    }
                    if(s.unpacked!=null)for(var e:s.unpacked.entrySet())overflow.add(new NoiseEntry(e.getKey(),e.getValue()));
                }finally{s.lock.unlockRead(st);}
            }
            return new PackedNoise(keys.toLongArray(),vals.toIntArray(),variedList,overflow);
        }
    }
}
