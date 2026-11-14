package dev.farfield.lod.ids;

import dev.farfield.lod.hierarchy.LodNodeKey;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.LongAdder;

/**
 * Direct path: the in-memory ID pyramid (levels 0..{@link #TOP}).
 * <p>
 * L0 is each section's cells ({@code state << 8 | light}). Every ancestor has two channels, coarsened separately like
 * the baked tiles' solid and fluid channels: {@link #SOLID} votes among {@link IdPalette#SOLID} states and
 * {@link #FLUID} among {@link IdPalette#FLUID} states (a waterlogged block counts in both). A channel cell is
 * {@link IdNode#UNKNOWN} when no child is known, {@link #EMPTY_STATE} (with the known children's light) when no child is
 * a candidate, else the representative ({@link #representative}).
 * <p>
 * Inserting a section recomputes only the box of each ancestor it covers (512, 64, 8, 1, 1 cells) and stops per channel
 * at the first ancestor that did not change. L0 sections are kept up to a byte budget (a parent update needs only the
 * inserted child); ancestors are always kept, the most recently touched as plain arrays and the rest compact. Noise
 * biomes are kept for every section ever inserted (one value when uniform). One owner inserts; reads may come from any
 * thread (coarse tiles are built on encode threads), so public methods lock this world.
 */
public final class IdWorld {
    /** Top level: the hierarchy's (HierarchyStorage.DEFAULT_MAX_LEVEL); a coarse source above it would have no node. */
    public static final int TOP=7,SOLID=0,FLUID=1;
    /** State field of an ancestor cell with known children but no candidate for the channel. */
    public static final int EMPTY_STATE=0xFFFFFE;
    private final IdPalette palette;
    private final long levelZeroBudget;
    private final int hotLimit;
    /** A section's cells on demand, from storage the caller already holds (such as the received core). */
    public interface Section {int[] cells();long bytes();default Object source(){return null;}}
    private final LinkedHashMap<LodNodeKey,Section> levelZero=new LinkedHashMap<>(1024,0.75f,true);
    private final HashMap<LodNodeKey,Long> levelZeroHashes=new HashMap<>();
    private final Channel[] channels={new Channel(IdPalette.SOLID),new Channel(IdPalette.FLUID)};
    private final Map<LodNodeKey,int[]> noiseBiomes=new HashMap<>();
    /** Ancestors whose solid or fluid channel changed since the last {@link #drainChanged}, in first-change order. */
    private final java.util.LinkedHashSet<LodNodeKey> changedAncestors=new java.util.LinkedHashSet<>();
    private long levelZeroBytes;
    private final LongAdder inserts=new LongAdder(),unchanged=new LongAdder(),parentUpdates=new LongAdder(),evicted=new LongAdder(),insertNanos=new LongAdder(),
            parentNanos=new LongAdder(),hotNanos=new LongAdder();

    private final class Channel {
        final int flag;
        final HashMap<LodNodeKey,IdNode> ancestors=new HashMap<>();
        final LinkedHashMap<LodNodeKey,int[]> hot=new LinkedHashMap<>(1024,0.75f,true);
        long ancestorBytes;
        Channel(int flag){this.flag=flag;}
        /** An ancestor's cells to update in place: from the hot set, else decoded (or unknown when new). */
        int[] hotCells(LodNodeKey key){
            int[] cells=hot.get(key);if(cells!=null)return cells;
            long started=System.nanoTime();
            // Evict first and reuse the evicted array: the eldest is never one of the few ancestors propagate is
            // holding (they were touched last), and nothing outside this lock keeps a hot array.
            int[] reuse=null;
            while(hot.size()>=hotLimit){
                var eldest=hot.entrySet().iterator().next();hot.remove(eldest.getKey());
                if(!ancestors.containsKey(eldest.getKey())){var packed=IdNode.of(eldest.getValue());ancestors.put(eldest.getKey(),packed);ancestorBytes+=packed.bytes();}
                reuse=eldest.getValue();
            }
            var compact=ancestors.get(key);
            if(compact!=null)cells=compact.cellsInto(reuse!=null?reuse:new int[IdNode.CELLS]);
            else{cells=reuse!=null?reuse:new int[IdNode.CELLS];Arrays.fill(cells,IdNode.UNKNOWN);}
            hot.put(key,cells);
            hotNanos.add(System.nanoTime()-started);
            return cells;
        }
        void invalidate(LodNodeKey key){var stale=ancestors.remove(key);if(stale!=null)ancestorBytes-=stale.bytes();}
        IdNode node(LodNodeKey key){int[] cells=hot.get(key);return cells!=null?IdNode.of(cells):ancestors.get(key);}
    }

    public IdWorld(IdPalette palette,long levelZeroBudget){this(palette,levelZeroBudget,4096);}
    public IdWorld(IdPalette palette,long levelZeroBudget,int hotAncestors){
        this.palette=palette;this.levelZeroBudget=levelZeroBudget;this.hotLimit=Math.max(8,hotAncestors);
    }
    public IdPalette palette(){return palette;}

    /** Inserts one section's cells (IdNode cell values) and its 64 noise biome IDs; held compactly as itself. */
    public void insert(LodNodeKey key,int[] cells,int[] noise){
        var node=IdNode.of(cells);insert(key,cells,noise,new Section(){public int[] cells(){return node.cells();}public long bytes(){return node.bytes();}},false);
    }
    /**
     * Inserts one section: {@code cells} for this update, {@code section} to keep. With {@code knownChanged} the caller
     * guarantees the section differs from what was last inserted (the core store already compared it), so no hash is taken.
     */
    public synchronized void insert(LodNodeKey key,int[] cells,int[] noise,Section section,boolean knownChanged){
        insert(key,cells,noise,section,knownChanged,false);
    }
    /**
     * As {@link #insert(LodNodeKey,int[],int[],Section,boolean)}; a {@code silent} insert (filling the world from stored
     * sections whose coarse nodes are already stored) updates ancestors without reporting them in {@link #drainChanged}.
     */
    public synchronized void insert(LodNodeKey key,int[] cells,int[] noise,Section section,boolean knownChanged,boolean silent){
        boolean wasSilent=this.silent;this.silent=silent;
        try{insertNow(key,cells,noise,section,knownChanged);}finally{this.silent=wasSilent;}
    }
    private boolean silent;
    /** Whether a section was ever inserted (and not evicted). */
    public synchronized boolean hasSection(LodNodeKey key){return noiseBiomes.containsKey(key);}
    /** Drops sections and ancestors {@code keep} rejects (outside the streaming window); they read as unknown again. */
    public synchronized int retain(java.util.function.Predicate<LodNodeKey> keep){
        int removed=0;
        for(var iterator=noiseBiomes.keySet().iterator();iterator.hasNext();)if(!keep.test(iterator.next())){iterator.remove();removed++;}
        levelZeroHashes.keySet().removeIf(key->!keep.test(key));
        for(var iterator=levelZero.entrySet().iterator();iterator.hasNext();){var e=iterator.next();if(!keep.test(e.getKey())){levelZeroBytes-=e.getValue().bytes();iterator.remove();}}
        for(var channel:channels){
            channel.hot.keySet().removeIf(key->!keep.test(key));
            for(var iterator=channel.ancestors.entrySet().iterator();iterator.hasNext();){var e=iterator.next();if(!keep.test(e.getKey())){channel.ancestorBytes-=e.getValue().bytes();iterator.remove();removed++;}}
        }
        changedAncestors.removeIf(key->!keep.test(key));
        return removed;
    }
    private void insertNow(LodNodeKey key,int[] cells,int[] noise,Section section,boolean knownChanged){
        if(key.level()!=0)throw new IllegalArgumentException("Sections are level 0");
        if(cells.length!=IdNode.CELLS)throw new IllegalArgumentException("A section has 4096 cells");
        long started=System.nanoTime();inserts.increment();
        noiseBiomes.put(key,compactNoise(noise));
        if(!knownChanged){
            long hash=hash(cells);Long previousHash=levelZeroHashes.get(key);
            if(previousHash!=null&&previousHash==hash){
                var previous=levelZero.get(key);
                // Equal hashes are confirmed against the cells when the section is still held; a dropped one is trusted by hash.
                if(previous==null||Arrays.equals(previous.cells(),cells)){unchanged.increment();insertNanos.add(System.nanoTime()-started);return;}
            }
            levelZeroHashes.put(key,hash);
        }
        var replaced=levelZero.put(key,section);if(replaced!=null)levelZeroBytes-=replaced.bytes();
        levelZeroBytes+=section.bytes();
        long parentStarted=System.nanoTime();
        for(var channel:channels)propagate(channel,key,cells);
        // A changed source re-stamps every stored ancestor (WorldFactsStorage.saveCores), so each must be rebuilt even
        // where its ID cells did not change: a stamp-stale node reads as absent.
        if(!silent){var ancestor=key;for(int level=1;level<=TOP;level++){ancestor=ancestor.parent();changedAncestors.add(ancestor);}}
        parentNanos.add(System.nanoTime()-parentStarted);
        while(levelZeroBytes>levelZeroBudget&&!levelZero.isEmpty()){
            var eldest=levelZero.entrySet().iterator().next();
            levelZeroBytes-=eldest.getValue().bytes();levelZero.remove(eldest.getKey());evicted.increment();
        }
        insertNanos.add(System.nanoTime()-started);
    }
    private void propagate(Channel channel,LodNodeKey key,int[] cells){
        int[] child=cells;var childKey=key;boolean levelZeroChild=true;
        // The changed box in the child's cells: the whole section at L0, then half as wide (at least one cell) per level.
        int rx=0,ry=0,rz=0,size=16;
        for(int level=1;level<=TOP;level++){
            var parentKey=childKey.parent();
            int[] parent=channel.hotCells(parentKey);
            int px=(childKey.x()&1)*8+rx/2,py=(childKey.y()&1)*8+ry/2,pz=(childKey.z()&1)*8+rz/2,psize=Math.max(1,size/2);
            int cx=rx&~1,cy=ry&~1,cz=rz&~1;
            boolean changed=false;
            for(int y=0;y<psize;y++)for(int z=0;z<psize;z++)for(int x=0;x<psize;x++){
                int value=representative(child,cx+x*2,cy+y*2,cz+z*2,levelZeroChild?channel.flag:0);
                int at=(px+x)+(pz+z)*16+(py+y)*256;
                if(parent[at]!=value){parent[at]=value;changed=true;}
            }
            if(!changed)break;
            channel.invalidate(parentKey);parentUpdates.increment();if(!silent)changedAncestors.add(parentKey);
            child=parent;childKey=parentKey;levelZeroChild=false;
            rx=px;ry=py;rz=pz;size=psize;
        }
    }
    private static long hash(int[] cells){
        long h=0x9E3779B97F4A7C15L;
        for(int value:cells){h^=value;h*=0xBF58476D1CE4E5B9L;h^=h>>>31;}
        return h;
    }

    /**
     * One channel's parent cell of the 2×2×2 children at ({@code x},{@code y},{@code z}). From L0 ({@code classFlag}
     * non-zero) a child is a candidate when its state has that class; from a channel node, when it is neither unknown
     * nor empty. Candidates vote by state; ties go to the higher sample, as VoxelTile.coarsen does without face lights.
     * Light is the nibble-wise maximum over candidates, or over all known children for an empty cell.
     */
    int representative(int[] child,int x,int y,int z,int classFlag){
        int base=x+z*16+y*256,first=child[base];
        boolean same=child[base+1]==first&&child[base+16]==first&&child[base+17]==first&&child[base+256]==first&&child[base+257]==first
                &&child[base+272]==first&&child[base+273]==first;
        if(same){
            // Eight identical children: the vote below returns that value, or that light as empty.
            if(first==IdNode.UNKNOWN||classFlag==0||(palette.flags(first>>>8)&classFlag)!=0)return first;
            return EMPTY_STATE<<8|first&255;
        }
        int known=0,occupied=0,lightMax=0,knownLight=0,ys=0;
        int[] samples=this.samples;
        for(int dy=0;dy<2;dy++)for(int dz=0;dz<2;dz++)for(int dx=0;dx<2;dx++){
            int value=child[(x+dx)+(z+dz)*16+(y+dy)*256];
            if(value==IdNode.UNKNOWN)continue;
            known++;knownLight=nibbleMax(knownLight,value&255);
            int state=value>>>8;
            boolean candidate=classFlag!=0?(palette.flags(state)&classFlag)!=0:state!=EMPTY_STATE;
            if(!candidate)continue;
            samples[occupied]=value;ys|=dy<<occupied;occupied++;
            lightMax=nibbleMax(lightMax,value&255);
        }
        if(known==0)return IdNode.UNKNOWN;
        if(occupied==0)return EMPTY_STATE<<8|knownLight;
        int best=0,bestCount=-1;
        for(int a=0;a<occupied;a++){
            int state=samples[a]>>>8,count=0;for(int b=0;b<occupied;b++)if(samples[b]>>>8==state)count++;
            if(count>bestCount||count==bestCount&&((ys>>>a)&1)>((ys>>>best)&1)){best=a;bestCount=count;}
        }
        // Light is every known child's maximum, air included: an opaque block's own light is zero, so a surface cell
        // would otherwise be dark (coarse faces take it where no neighbour lights them).
        return (samples[best]>>>8)<<8|(LIGHT_ALL?knownLight:lightMax);
    }
    private final int[] samples=new int[8];
    /** farfield.idLightAll (default true): occupied ancestor cells take all known children's light, not only candidates'. */
    static final boolean LIGHT_ALL=!"false".equalsIgnoreCase(System.getProperty("farfield.idLightAll"));
    private static int nibbleMax(int a,int b){return Math.max(a&15,b&15)|Math.max(a>>>4,b>>>4)<<4;}

    /** The section at L0 (its cells), or null when not held. */
    public synchronized Section section(LodNodeKey key){return levelZero.get(key);}
    /** An ancestor's channel node, compact; null when never written. */
    public synchronized IdNode node(LodNodeKey key,int channel){
        if(key.level()==0)throw new IllegalArgumentException("Level 0 is a section; use section()");
        return channels[channel].node(key);
    }
    /**
     * Whether ancestor {@code key} has no unknown cell inside the dimension [minY, minY+height) in either channel, i.e.
     * every section below it that the dimension holds has been inserted. False for a node never written.
     */
    public synchronized boolean complete(LodNodeKey key,int minY,int height){
        if(key.level()==0)throw new IllegalArgumentException("Level 0 is a section");
        for(var channel:channels){
            int[] cells=channel.hot.get(key);IdNode node=cells==null?channel.ancestors.get(key):null;
            if(cells==null&&node==null)return false;
            if(node!=null&&!node.hasUnknown())continue;
            int cellSize=1<<key.level();long originY=(long)key.y()*16*cellSize;
            for(int y=0;y<16;y++){
                long bottom=originY+(long)y*cellSize,top=bottom+cellSize;
                if(top<=minY||bottom>=(long)minY+height)continue;
                for(int i=y*256;i<y*256+256;i++)if((cells!=null?cells[i]:node.cell(i))==IdNode.UNKNOWN)return false;
            }
        }
        return true;
    }
    /** L0 as a compact node, or the solid channel above it. */
    public synchronized IdNode node(LodNodeKey key){
        if(key.level()==0){var section=levelZero.get(key);return section==null?null:IdNode.of(section.cells());}
        return node(key,SOLID);
    }
    public synchronized int[] noiseBiomes(LodNodeKey key){
        int[] noise=noiseBiomes.get(key);if(noise==null)return null;
        if(noise.length==64)return noise.clone();
        int[] out=new int[64];Arrays.fill(out,noise[0]);return out;
    }
    /** One noise biome ID of a section (quart index x + z*4 + y*16), or -1 when the section was never inserted. */
    public synchronized int noiseBiome(LodNodeKey key,int index){
        int[] noise=noiseBiomes.get(key);return noise==null?-1:noise[noise.length==1?0:index];
    }
    /**
     * Noise biome IDs (-1 unknown) of the quarts x in [qx0, qx0+nx), z in [qz0, qz0+nz) at each quart Y of {@code qys},
     * into out[x + z*nx + i*nx*nz]: {@link #noiseBiome} for a block of quarts under one lock.
     */
    public synchronized void noiseBiomes(int qx0,int qz0,int[] qys,int nx,int nz,int[] out){
        // Each section is looked up once per call: rows re-enter the sections the previous row crossed.
        int sections=0;int[] sx=new int[8],sy=new int[8],sz=new int[8];int[][] found=new int[8][];
        int[] noise=null;int lastX=Integer.MIN_VALUE,lastY=0,lastZ=0;
        for(int i=0;i<qys.length;i++){int qy=qys[i];
            for(int z=0;z<nz;z++)for(int x=0;x<nx;x++){
                int qx=qx0+x,qz=qz0+z;
                if(lastX!=qx>>2||lastY!=qy>>2||lastZ!=qz>>2){
                    lastX=qx>>2;lastY=qy>>2;lastZ=qz>>2;int s=0;
                    while(s<sections&&(sx[s]!=lastX||sy[s]!=lastY||sz[s]!=lastZ))s++;
                    if(s<sections)noise=found[s];
                    else{
                        noise=noiseBiomes.get(new LodNodeKey(0,lastX,lastY,lastZ));
                        if(sections==sx.length){sx=java.util.Arrays.copyOf(sx,sections*2);sy=java.util.Arrays.copyOf(sy,sections*2);sz=java.util.Arrays.copyOf(sz,sections*2);found=java.util.Arrays.copyOf(found,sections*2);}
                        sx[sections]=lastX;sy[sections]=lastY;sz[sections]=lastZ;found[sections++]=noise;
                    }
                }
                out[x+z*nx+i*nx*nz]=noise==null?-1:noise[noise.length==1?0:(qx&3)+(qz&3)*4+(qy&3)*16];
            }
        }
    }
    private static int[] compactNoise(int[] noise){
        for(int i=1;i<noise.length;i++)if(noise[i]!=noise[0])return noise.clone();
        return new int[]{noise[0]};
    }
    /** Ancestors changed since the last call (each once), and forgets them. */
    public synchronized java.util.List<LodNodeKey> drainChanged(){
        var out=new java.util.ArrayList<>(changedAncestors);changedAncestors.clear();return out;
    }
    public synchronized int pendingChanged(){return changedAncestors.size();}
    public synchronized Map<String,Long> stats(){
        var out=new LinkedHashMap<String,Long>();
        out.put("idInserts",inserts.sum());out.put("idUnchanged",unchanged.sum());out.put("idParentUpdates",parentUpdates.sum());
        out.put("idInsertNanos",insertNanos.sum());out.put("idParentNanos",parentNanos.sum());out.put("idHotNanos",hotNanos.sum());
        out.put("idEvicted",evicted.sum());out.put("idLevelZeroNodes",(long)levelZero.size());out.put("idLevelZeroBytes",levelZeroBytes);
        long nodes=0,bytes=0;for(var c:channels){nodes+=c.ancestors.size()+c.hot.size();bytes+=c.ancestorBytes+c.hot.size()*16384L;}
        out.put("idAncestorNodes",nodes);out.put("idAncestorBytes",bytes);out.put("idStates",(long)palette.states());
        return out;
    }
}
