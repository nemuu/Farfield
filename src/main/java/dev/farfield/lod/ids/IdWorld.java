package dev.farfield.lod.ids;

import dev.farfield.lod.hierarchy.LodNodeKey;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.LongAdder;
import java.util.concurrent.locks.ReentrantLock;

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
    public interface Section {int[] cells();long bytes();default Object source(){return null;}default IdNode node(){return null;}}
    public record BatchEntry(LodNodeKey key,IdNode node,int[] cells,int[] noise,Section section,boolean knownChanged){}
    private static final boolean FAIR_LOCK=!"false".equalsIgnoreCase(System.getProperty("farfield.idFairLock"));
    private final ReentrantLock lock=new ReentrantLock(FAIR_LOCK);
    private final LinkedHashMap<LodNodeKey,Section> levelZero=new LinkedHashMap<>(1024,0.75f,true);
    private final HashMap<LodNodeKey,Long> levelZeroHashes=new HashMap<>();
    private final Channel[] channels={new Channel(IdPalette.SOLID),new Channel(IdPalette.FLUID)};
    private final Map<LodNodeKey,int[]> noiseBiomes=new ConcurrentHashMap<>();
    /** Ancestors whose solid or fluid channel changed since the last {@link #drainChanged}, in first-change order. */
    private final java.util.LinkedHashSet<LodNodeKey> changedAncestors=new java.util.LinkedHashSet<>();
    private volatile boolean hasChangedAncestors;
    private long levelZeroBytes;
    private final LongAdder inserts=new LongAdder(),unchanged=new LongAdder(),parentUpdates=new LongAdder(),evicted=new LongAdder(),insertNanos=new LongAdder(),
            parentNanos=new LongAdder(),hotNanos=new LongAdder();

    private final class Channel {
        final int flag;
        final HashMap<LodNodeKey,IdNode> ancestors=new HashMap<>();
        final HashMap<LodNodeKey,byte[]> drops=new HashMap<>();
        final LinkedHashMap<LodNodeKey,int[]> hot=new LinkedHashMap<>(1024,0.75f,true);
        long ancestorBytes;
        Channel(int flag){this.flag=flag;}
        boolean hasNode(LodNodeKey key){return hot.containsKey(key)||ancestors.containsKey(key);}
        int[] hotCells(LodNodeKey key){return hotCells(key,null);}
        /** An ancestor's cells to update in place: from the hot set, else decoded (or initialized from solid / unknown). */
        int[] hotCells(LodNodeKey key,Channel solidInit){
            int[] cells=hot.get(key);if(cells!=null)return cells;
            long started=System.nanoTime();
            // Evict first and reuse the evicted array: the eldest is never one of the few ancestors propagate is
            // holding (they were touched last), and nothing outside this lock keeps a hot array.
            int[] reuse=null;
            while(hot.size()>=hotLimit){
                var eldest=hot.entrySet().iterator().next();var ek=eldest.getKey();hot.remove(ek);
                if(!ancestors.containsKey(ek)){
                    var packed=IdNode.of(eldest.getValue());ancestors.put(ek,packed);ancestorBytes+=packed.bytes();
                }
                reuse=eldest.getValue();
            }
            var compact=ancestors.get(key);
            if(compact!=null)cells=compact.cellsInto(reuse!=null?reuse:new int[IdNode.CELLS]);
            else{
                cells=reuse!=null?reuse:new int[IdNode.CELLS];
                if(solidInit==null||!solidInit.readEmptyFluidInto(key,cells))Arrays.fill(cells,IdNode.UNKNOWN);
            }
            hot.put(key,cells);
            hotNanos.add(System.nanoTime()-started);
            return cells;
        }
        boolean readEmptyFluidInto(LodNodeKey key,int[] out){
            int[] src=hot.get(key);
            if(src==null){
                var packed=ancestors.get(key);if(packed==null)return false;
                packed.cellsInto(out);src=out;
            }
            for(int i=0;i<IdNode.CELLS;i++){int v=src[i];out[i]=v==IdNode.UNKNOWN?IdNode.UNKNOWN:(EMPTY_STATE<<8|(v&255));}
            return true;
        }
        int[] readExistingCells(LodNodeKey key,int[] scratch){
            int[] src=hot.get(key);if(src!=null)return src;
            var packed=ancestors.get(key);
            return packed==null?null:packed.cellsInto(scratch);
        }
        void invalidate(LodNodeKey key){var stale=ancestors.remove(key);if(stale!=null)ancestorBytes-=stale.bytes();}
        IdNode node(LodNodeKey key){
            IdNode packed=ancestors.get(key);
            if(packed!=null)return packed;
            int[] cells=hot.get(key);
            if(cells==null)return null;
            packed=IdNode.of(cells);
            ancestors.put(key,packed);
            ancestorBytes+=packed.bytes();
            return packed;
        }
    }

    public IdWorld(IdPalette palette,long levelZeroBudget){this(palette,levelZeroBudget,4096);}
    public IdWorld(IdPalette palette,long levelZeroBudget,int hotAncestors){
        this.palette=palette;this.levelZeroBudget=levelZeroBudget;this.hotLimit=Math.max(8,hotAncestors);
    }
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
    private record PreparedEntry(LodNodeKey key,IdNode node,int[] cells,int[] noise,Section section,boolean knownChanged,boolean uniformValue,long hash,L0Summary summary){}
    private record SyntheticUpper(LodNodeKey grandKey,int grandOct,long[] bits){}

    /** Inserts a batch of L0 sections under one lock, propagating level-by-level across shared ancestors. */
    public void insertBatch(List<BatchEntry> batch,boolean silent){
        if(batch.isEmpty())return;
        var prepared=new ArrayList<PreparedEntry>(batch.size());
        int[] scratch=null;
        for(var entry:batch){
            var key=entry.key();var node=entry.node();int[] cells=entry.cells();var section=entry.section();
            if(key.level()!=0)throw new IllegalArgumentException("Sections are level 0");
            if(cells==null?node==null:cells.length!=IdNode.CELLS)
                throw new IllegalArgumentException("A section has 4096 cells");
            boolean uniformValue=cells==null&&node!=null&&node.uniformValue();
            long hash=0;
            if(!entry.knownChanged()){
                if(uniformValue)hash=uniformHash(node.cell(0));
                else{
                    int[] cmpCells=cells;
                    if(cmpCells==null){if(scratch==null)scratch=new int[IdNode.CELLS];cmpCells=node.cellsInto(scratch);}
                    hash=hash(cmpCells);
                }
            }
            int[] noise=compactNoise(entry.noise());
            var summary=summarize(key,node,cells);
            prepared.add(new PreparedEntry(key,node,cells,noise,section,entry.knownChanged(),uniformValue,hash,summary));
        }
        int n=prepared.size();
        for(int from=0;from<n;from+=128){
            var slice=n<=128?prepared:prepared.subList(from,Math.min(n,from+128));
            lock.lock();
            try{insertBatchUnlocked(slice,silent);}finally{lock.unlock();}
        }
    }
    /** Whether a section was ever inserted (and not evicted). */
    public boolean hasSection(LodNodeKey key){return noiseBiomes.containsKey(key);}
    /** Drops sections and ancestors {@code keep} rejects (outside the streaming window); they read as unknown again. */
    public int retain(java.util.function.Predicate<LodNodeKey> keep){
        lock.lock();
        try{
            int removed=0;
            for(var iterator=noiseBiomes.keySet().iterator();iterator.hasNext();)if(!keep.test(iterator.next())){iterator.remove();removed++;}
            levelZeroHashes.keySet().removeIf(key->!keep.test(key));
            for(var iterator=levelZero.entrySet().iterator();iterator.hasNext();){var e=iterator.next();if(!keep.test(e.getKey())){levelZeroBytes-=e.getValue().bytes();iterator.remove();}}
            for(var channel:channels){
                channel.hot.keySet().removeIf(key->!keep.test(key));
                channel.drops.keySet().removeIf(key->!keep.test(key));
                for(var iterator=channel.ancestors.entrySet().iterator();iterator.hasNext();){var e=iterator.next();if(!keep.test(e.getKey())){channel.ancestorBytes-=e.getValue().bytes();iterator.remove();removed++;}}
            }
            changedAncestors.removeIf(key->!keep.test(key));hasChangedAncestors=!changedAncestors.isEmpty();
            return removed;
        }finally{lock.unlock();}
    }
    private record L0Summary(LodNodeKey key,int[] cells,boolean uniform,int first,boolean hasUnknown,boolean lightSame,int firstLight,int stateMask){}
    private L0Summary summarize(LodNodeKey key,IdNode node,int[] cells){
        boolean uniformVal=cells==null&&node!=null&&node.uniformValue();
        if(uniformVal){
            int first=node.cell(0);boolean hasUnknown=first==IdNode.UNKNOWN;
            return new L0Summary(key,null,true,first,hasUnknown,true,hasUnknown?0:first&255,hasUnknown?0:palette.flags(first>>>8));
        }
        if(node!=null){
            boolean lightSame=node.lightSame();
            int firstLight=node.firstLight();
            int stateMask=node.stateMask(palette);
            boolean hasUnknown=node.hasUnknown();
            boolean uniform=node.uniformValue();
            int[] rawCells=uniform?null:(cells!=null?cells:node.cells());
            return new L0Summary(key,rawCells,uniform,node.cell(0),hasUnknown,lightSame,firstLight,stateMask);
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
        return new L0Summary(key,cells,uniform,first,hasUnknown,lightSame,firstLight,stateMask);
    }
    private static final class DirtyChild {
        final LodNodeKey key;
        final int[] l0Cells;
        final int rx0,ry0,rz0,rx1,ry1,rz1;
        final boolean octantUniform;
        final int uniformValue;
        final boolean noCandidate;
        DirtyChild(LodNodeKey key,int[] l0Cells,int rx0,int ry0,int rz0,int rx1,int ry1,int rz1,boolean octantUniform,int uniformValue,boolean noCandidate){
            this.key=key;this.l0Cells=l0Cells;this.rx0=rx0;this.ry0=ry0;this.rz0=rz0;this.rx1=rx1;this.ry1=ry1;this.rz1=rz1;
            this.octantUniform=octantUniform;this.uniformValue=uniformValue;this.noCandidate=noCandidate;
        }
    }
    private void insertBatchUnlocked(List<PreparedEntry> batch,boolean silent){
        long started=System.nanoTime();
        var activeL0=new LinkedHashMap<LodNodeKey,L0Summary>(batch.size());
        int[] scratch=null;
        for(var entry:batch){
            var key=entry.key();var node=entry.node();int[] cells=entry.cells();var section=entry.section();
            inserts.increment();
            noiseBiomes.put(key,entry.noise());
            if(!entry.knownChanged()){
                Long previousHash=levelZeroHashes.get(key);
                if(previousHash!=null&&previousHash==entry.hash()){
                    var previous=levelZero.get(key);
                    boolean same;
                    if(previous==null)same=true;
                    else if(entry.uniformValue()){
                        var prevNode=previous.node();
                        if(prevNode!=null&&prevNode.uniformValue())same=prevNode.cell(0)==node.cell(0);
                        else{if(scratch==null)scratch=new int[IdNode.CELLS];same=Arrays.equals(previous.cells(),node.cellsInto(scratch));}
                    }else{
                        int[] cmpCells=cells;
                        if(cmpCells==null){if(scratch==null)scratch=new int[IdNode.CELLS];cmpCells=node.cellsInto(scratch);}
                        same=Arrays.equals(previous.cells(),cmpCells);
                    }
                    if(same){unchanged.increment();continue;}
                }
                levelZeroHashes.put(key,entry.hash());
            }
            var replaced=levelZero.put(key,section);if(replaced!=null)levelZeroBytes-=replaced.bytes();
            levelZeroBytes+=section.bytes();
            if(!silent){var ancestor=key;for(int level=1;level<=TOP;level++){ancestor=ancestor.parent();changedAncestors.add(ancestor);}hasChangedAncestors=true;}
            activeL0.put(key,entry.summary());
        }
        if(!activeL0.isEmpty()){
            long parentStarted=System.nanoTime();
            var summaries=new ArrayList<>(activeL0.values());
            if(VIRTUAL_EMPTY_FLUID){
                @SuppressWarnings("unchecked")
                ArrayList<DirtyChild>[] synLow=new ArrayList[4];
                @SuppressWarnings("unchecked")
                ArrayList<SyntheticUpper>[] synUp=new ArrayList[TOP+1];
                propagateChannelBatch(channels[SOLID],summaries,silent,null,synLow,synUp,null,null);
                var fluidSummaries=new ArrayList<L0Summary>(summaries.size());
                for(var s:summaries)if((s.stateMask()&IdPalette.FLUID)!=0||channels[FLUID].hasNode(s.key().parent()))fluidSummaries.add(s);
                propagateChannelBatch(channels[FLUID],fluidSummaries,silent,channels[SOLID],null,null,synLow,synUp);
            }else{
                for(var channel:channels)propagateChannelBatch(channel,summaries,silent,null,null,null,null,null);
            }
            parentNanos.add(System.nanoTime()-parentStarted);
        }
        while(levelZeroBytes>levelZeroBudget&&!levelZero.isEmpty()){
            var eldest=levelZero.entrySet().iterator().next();
            levelZeroBytes-=eldest.getValue().bytes();levelZero.remove(eldest.getKey());evicted.increment();
        }
        insertNanos.add(System.nanoTime()-started);
    }
    private final int[] childScratch=new int[IdNode.CELLS];
    private void propagateChannelBatch(Channel channel,List<L0Summary> summaries,boolean silent,Channel solidFallback,
            ArrayList<DirtyChild>[] outSynLow,ArrayList<SyntheticUpper>[] outSynUp,
            ArrayList<DirtyChild>[] inSynLow,ArrayList<SyntheticUpper>[] inSynUp){
        boolean trackDrops=channel.flag==IdPalette.FLUID;
        Channel fluidPeer=outSynLow!=null?channels[FLUID]:null;
        var curDirty=new ArrayList<DirtyChild>(summaries.size());
        for(var s:summaries){
            boolean octantUniform=s.uniform()||(!s.hasUnknown()&&s.lightSame()&&(s.stateMask()&channel.flag)==0);
            int uniformValue=0;
            if(octantUniform){
                uniformValue=s.uniform()
                        ?(s.first()==IdNode.UNKNOWN||((palette.flags(s.first()>>>8)&channel.flag)!=0)?s.first():(EMPTY_STATE<<8|(s.first()&255)))
                        :(EMPTY_STATE<<8|s.firstLight());
            }
            boolean noCandidate=(s.stateMask()&channel.flag)==0;
            curDirty.add(new DirtyChild(s.key(),s.cells(),0,0,0,15,15,15,octantUniform,uniformValue,noCandidate));
        }
        for(int level=1;level<=3;level++){
            if(inSynLow!=null&&level>=2&&inSynLow[level-1]!=null&&!inSynLow[level-1].isEmpty())curDirty.addAll(inSynLow[level-1]);
            if(curDirty.isEmpty()){curDirty=new ArrayList<>();continue;}
            boolean levelZeroChild=level==1;
            int childCellSize=1<<(level-1);
            var groups=new LinkedHashMap<LodNodeKey,ArrayList<DirtyChild>>(curDirty.size());
            for(var d:curDirty)groups.computeIfAbsent(d.key.parent(),k->new ArrayList<>(4)).add(d);
            var nextDirty=new ArrayList<DirtyChild>(groups.size());
            for(var group:groups.entrySet()){
                var parentKey=group.getKey();var children=group.getValue();
                int[] parent=channel.hotCells(parentKey,solidFallback);
                byte[] parentDrops=trackDrops?channel.drops.get(parentKey):null;
                boolean parentChanged=false;
                int pMinX=16,pMinY=16,pMinZ=16,pMaxX=-1,pMaxY=-1,pMaxZ=-1;
                for(var c:children){
                    int ox=(c.key.x()&1)*8,oy=(c.key.y()&1)*8,oz=(c.key.z()&1)*8;
                    int x0=c.rx0>>1,x1=c.rx1>>1,y0=c.ry0>>1,y1=c.ry1>>1,z0=c.rz0>>1,z1=c.rz1>>1;
                    int cMinX=16,cMinY=16,cMinZ=16,cMaxX=-1,cMaxY=-1,cMaxZ=-1;
                    if(c.octantUniform&&(c.rx0&1)==0&&(c.ry0&1)==0&&(c.rz0&1)==0&&(c.rx1&1)==1&&(c.ry1&1)==1&&(c.rz1&1)==1){
                        int val=c.uniformValue;
                        for(int y=y0;y<=y1;y++){
                            int pyOff=(oy+y)*256;
                            for(int z=z0;z<=z1;z++){
                                int pRow=(oz+z)*16+pyOff+ox;
                                for(int x=x0;x<=x1;x++){
                                    int at=pRow+x;
                                    boolean diff=parent[at]!=val||(parentDrops!=null&&parentDrops[at]!=0);
                                    if(diff){
                                        parent[at]=val;if(parentDrops!=null)parentDrops[at]=0;
                                        parentChanged=true;
                                        int px=ox+x,py=oy+y,pz=oz+z;
                                        if(px<cMinX)cMinX=px;if(px>cMaxX)cMaxX=px;
                                        if(py<cMinY)cMinY=py;if(py>cMaxY)cMaxY=py;
                                        if(pz<cMinZ)cMinZ=pz;if(pz>cMaxZ)cMaxZ=pz;
                                    }
                                }
                            }
                        }
                    }else if(levelZeroChild&&c.noCandidate){
                        int[] child=c.l0Cells;
                        for(int y=y0;y<=y1;y++){
                            int pyOff=(oy+y)*256,cyBase=(y*2)*256;
                            for(int z=z0;z<=z1;z++){
                                int pRow=(oz+z)*16+pyOff+ox,czBase=cyBase+(z*2)*16;
                                for(int x=x0;x<=x1;x++){
                                    int at=pRow+x,v=emptyRepresentative(child,czBase+x*2);
                                    boolean diff=parent[at]!=v||(parentDrops!=null&&parentDrops[at]!=0);
                                    if(diff){
                                        parent[at]=v;if(parentDrops!=null)parentDrops[at]=0;
                                        parentChanged=true;
                                        int px=ox+x,py=oy+y,pz=oz+z;
                                        if(px<cMinX)cMinX=px;if(px>cMaxX)cMaxX=px;
                                        if(py<cMinY)cMinY=py;if(py>cMaxY)cMaxY=py;
                                        if(pz<cMinZ)cMinZ=pz;if(pz>cMaxZ)cMaxZ=pz;
                                    }
                                }
                            }
                        }
                    }else{
                        boolean fluidDryChild=!levelZeroChild&&solidFallback!=null&&!channel.hasNode(c.key);
                        int[] child;byte[] childDrops;
                        if(levelZeroChild){child=c.l0Cells;childDrops=null;}
                        else if(fluidDryChild){child=solidFallback.readExistingCells(c.key,childScratch);childDrops=null;}
                        else{child=channel.hotCells(c.key,solidFallback);channel.hot.get(parentKey);childDrops=trackDrops?channel.drops.get(c.key):null;}
                        if(fluidDryChild){
                            for(int y=y0;y<=y1;y++){
                                int pyOff=(oy+y)*256,cyBase=(y*2)*256;
                                for(int z=z0;z<=z1;z++){
                                    int pRow=(oz+z)*16+pyOff+ox,czBase=cyBase+(z*2)*16;
                                    for(int x=x0;x<=x1;x++){
                                        int at=pRow+x,v=emptyRepresentative(child,czBase+x*2);
                                        boolean diff=parent[at]!=v||(parentDrops!=null&&parentDrops[at]!=0);
                                        if(diff){
                                            parent[at]=v;if(parentDrops!=null)parentDrops[at]=0;
                                            parentChanged=true;
                                            int px=ox+x,py=oy+y,pz=oz+z;
                                            if(px<cMinX)cMinX=px;if(px>cMaxX)cMaxX=px;
                                            if(py<cMinY)cMinY=py;if(py>cMaxY)cMaxY=py;
                                            if(pz<cMinZ)cMinZ=pz;if(pz>cMaxZ)cMaxZ=pz;
                                        }
                                    }
                                }
                            }
                        }else{
                            int flag=levelZeroChild?channel.flag:0;
                            for(int y=y0;y<=y1;y++){
                                int pyOff=(oy+y)*256,cyBase=(y*2)*256;
                                for(int z=z0;z<=z1;z++){
                                    int pRow=(oz+z)*16+pyOff+ox,czBase=cyBase+(z*2)*16;
                                    for(int x=x0;x<=x1;x++){
                                        int at=pRow+x,cx=x*2,cy=y*2,cz=z*2;
                                        int value=representative(child,cx,cy,cz,flag);
                                        boolean diff=parent[at]!=value;
                                        if(diff)parent[at]=value;
                                        if(trackDrops){
                                            int drop=computeFluidDrop(value,child,childDrops,cx,cy,cz,childCellSize,levelZeroChild,channel.flag);
                                            if(drop!=0){
                                                if(parentDrops==null){parentDrops=new byte[4096];channel.drops.put(parentKey,parentDrops);}
                                                if((parentDrops[at]&255)!=drop){parentDrops[at]=(byte)drop;diff=true;}
                                            }else if(parentDrops!=null&&parentDrops[at]!=0){parentDrops[at]=0;diff=true;}
                                        }
                                        if(diff){
                                            parentChanged=true;
                                            int px=ox+x,py=oy+y,pz=oz+z;
                                            if(px<cMinX)cMinX=px;if(px>cMaxX)cMaxX=px;
                                            if(py<cMinY)cMinY=py;if(py>cMaxY)cMaxY=py;
                                            if(pz<cMinZ)cMinZ=pz;if(pz>cMaxZ)cMaxZ=pz;
                                        }
                                    }
                                }
                            }
                        }
                    }
                    if(cMaxX<0)continue;
                    if(cMinX<pMinX)pMinX=cMinX;if(cMaxX>pMaxX)pMaxX=cMaxX;
                    if(cMinY<pMinY)pMinY=cMinY;if(cMaxY>pMaxY)pMaxY=cMaxY;
                    if(cMinZ<pMinZ)pMinZ=cMinZ;if(cMaxZ>pMaxZ)pMaxZ=cMaxZ;
                    if(c.octantUniform&&level<3){
                        int px0=ox+x0,px1=ox+x1,py0=oy+y0,py1=oy+y1,pz0=oz+z0,pz1=oz+z1;
                        nextDirty.add(new DirtyChild(parentKey,null,px0,py0,pz0,px1,py1,pz1,true,c.uniformValue,false));
                    }else{
                        nextDirty.add(new DirtyChild(parentKey,null,cMinX,cMinY,cMinZ,cMaxX,cMaxY,cMaxZ,false,0,false));
                    }
                }
                if(!parentChanged)continue;
                channel.invalidate(parentKey);parentUpdates.increment();
                if(!silent){changedAncestors.add(parentKey);hasChangedAncestors=true;}
                if(fluidPeer!=null&&!fluidPeer.hasNode(parentKey)&&fluidPeer.hasNode(parentKey.parent())){
                    var syn=outSynLow[level];if(syn==null)outSynLow[level]=syn=new ArrayList<>();
                    syn.add(new DirtyChild(parentKey,null,pMinX,pMinY,pMinZ,pMaxX,pMaxY,pMaxZ,false,0,true));
                }
            }
            curDirty=nextDirty;
        }
        if(inSynLow!=null&&inSynLow[3]!=null&&!inSynLow[3].isEmpty())curDirty.addAll(inSynLow[3]);
        if(curDirty.isEmpty()){
            if(inSynUp==null)return;
            boolean anyUp=false;for(int l=4;l<=TOP;l++)if(inSynUp[l]!=null){anyUp=true;break;}
            if(!anyUp)return;
        }
        var curUpper=new LinkedHashMap<LodNodeKey,long[]>(curDirty.size());
        for(var d:curDirty){
            var pKey=d.key.parent();
            long[] bits=curUpper.computeIfAbsent(pKey,k->new long[64]);
            int oct=(d.key.x()&1)|((d.key.z()&1)<<1)|((d.key.y()&1)<<2);
            int octOff=oct<<3;
            int x0=d.rx0>>1,x1=d.rx1>>1,y0=d.ry0>>1,y1=d.ry1>>1,z0=d.rz0>>1,z1=d.rz1>>1;
            for(int y=y0;y<=y1;y++)for(int z=z0;z<=z1;z++)for(int x=x0;x<=x1;x++){
                int bit=x|(z<<3)|(y<<6);
                bits[octOff+(bit>>>6)]|=1L<<(bit&63);
            }
        }
        for(int level=4;level<=TOP;level++){
            if(inSynUp!=null&&inSynUp[level]!=null){
                for(var syn:inSynUp[level]){
                    long[] bits=curUpper.computeIfAbsent(syn.grandKey,k->new long[64]);
                    int octOff=syn.grandOct<<3;
                    for(int w=0;w<8;w++)bits[octOff+w]|=syn.bits[w];
                }
            }
            if(curUpper.isEmpty()){if(inSynUp==null)break;boolean more=false;for(int l=level+1;l<=TOP;l++)if(inSynUp[l]!=null){more=true;break;}if(!more)break;curUpper=new LinkedHashMap<>();continue;}
            int childCellSize=1<<(level-1);
            var nextUpper=level<TOP?new LinkedHashMap<LodNodeKey,long[]>(curUpper.size()):null;
            for(var group:curUpper.entrySet()){
                var parentKey=group.getKey();long[] octBits=group.getValue();
                int[] parent=channel.hotCells(parentKey,solidFallback);
                byte[] parentDrops=trackDrops?channel.drops.get(parentKey):null;
                boolean parentChanged=false;
                LodNodeKey grandKey=nextUpper!=null?parentKey.parent():null;
                int grandOct=nextUpper!=null?((parentKey.x()&1)|((parentKey.z()&1)<<1)|((parentKey.y()&1)<<2)):0;
                int grandOff=grandOct<<3;long[] grandBits=null;
                boolean trackSynGrand=outSynUp!=null&&grandKey!=null&&!fluidPeer.hasNode(parentKey)&&fluidPeer.hasNode(grandKey);
                for(int o=0;o<8;o++){
                    int octOff=o<<3;
                    if((octBits[octOff]|octBits[octOff+1]|octBits[octOff+2]|octBits[octOff+3]
                            |octBits[octOff+4]|octBits[octOff+5]|octBits[octOff+6]|octBits[octOff+7])==0)continue;
                    var childKey=new LodNodeKey(level-1,parentKey.x()*2+(o&1),parentKey.y()*2+(o>>>2),parentKey.z()*2+((o>>>1)&1));
                    boolean fluidDryChild=solidFallback!=null&&!channel.hasNode(childKey);
                    int[] child;byte[] childDrops;
                    if(fluidDryChild){child=solidFallback.readExistingCells(childKey,childScratch);childDrops=null;}
                    else{child=channel.hotCells(childKey,solidFallback);channel.hot.get(parentKey);childDrops=trackDrops?channel.drops.get(childKey):null;}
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
                            int value=fluidDryChild?emptyRepresentative(child,cx+cz*16+cy*256):representative(child,cx,cy,cz,0);
                            boolean diff=parent[at]!=value;
                            if(diff)parent[at]=value;
                            if(trackDrops){
                                int drop=fluidDryChild?0:computeFluidDrop(value,child,childDrops,cx,cy,cz,childCellSize,false,channel.flag);
                                if(drop!=0){
                                    if(parentDrops==null){parentDrops=new byte[4096];channel.drops.put(parentKey,parentDrops);}
                                    if((parentDrops[at]&255)!=drop){parentDrops[at]=(byte)drop;diff=true;}
                                }else if(parentDrops!=null&&parentDrops[at]!=0){parentDrops[at]=0;diff=true;}
                            }
                            if(diff){
                                parentChanged=true;
                                if(nextUpper!=null){
                                    if(grandBits==null)grandBits=nextUpper.computeIfAbsent(grandKey,k->new long[64]);
                                    int gBit=(px>>>1)|((pz>>>1)<<3)|((py>>>1)<<6);
                                    grandBits[grandOff+(gBit>>>6)]|=1L<<(gBit&63);
                                }
                            }
                        }
                    }
                }
                if(!parentChanged)continue;
                channel.invalidate(parentKey);parentUpdates.increment();
                if(!silent){changedAncestors.add(parentKey);hasChangedAncestors=true;}
                if(trackSynGrand&&grandBits!=null){
                    var list=outSynUp[level+1];if(list==null)outSynUp[level+1]=list=new ArrayList<>();
                    list.add(new SyntheticUpper(grandKey,grandOct,Arrays.copyOfRange(grandBits,grandOff,grandOff+8)));
                }
            }
            curUpper=nextUpper;
        }
    }
    private static long uniformHash(int value){
        long h=0x9E3779B97F4A7C15L;
        for(int i=0;i<IdNode.CELLS;i++){h^=value;h*=0xBF58476D1CE4E5B9L;h^=h>>>31;}
        return h;
    }
    private static int emptyRepresentative(int[] child,int base){
        int v0=child[base],v1=child[base+1],v2=child[base+16],v3=child[base+17],
                v4=child[base+256],v5=child[base+257],v6=child[base+272],v7=child[base+273];
        if(v0==v1&&v0==v2&&v0==v3&&v0==v4&&v0==v5&&v0==v6&&v0==v7)
            return v0==IdNode.UNKNOWN?IdNode.UNKNOWN:(EMPTY_STATE<<8|(v0&255));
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
        int base=x+z*16+y*256;
        int v0=child[base],v1=child[base+1],v2=child[base+16],v3=child[base+17],
                v4=child[base+256],v5=child[base+257],v6=child[base+272],v7=child[base+273];
        if(v0==v1&&v0==v2&&v0==v3&&v0==v4&&v0==v5&&v0==v6&&v0==v7){
            // Eight identical children: the vote below returns that value, or that light as empty.
            if(v0==IdNode.UNKNOWN||classFlag==0||(palette.flags(v0>>>8)&classFlag)!=0)return v0;
            return EMPTY_STATE<<8|v0&255;
        }
        int[] raw=this.rawSamples,samples=this.samples;
        raw[0]=v0;raw[1]=v1;raw[2]=v2;raw[3]=v3;raw[4]=v4;raw[5]=v5;raw[6]=v6;raw[7]=v7;
        int known=0,occupied=0,lightMax=0,knownLight=0,ys=0;
        int lastState=Integer.MIN_VALUE;boolean lastCand=false;
        for(int k=0;k<8;k++){
            int value=raw[k];
            if(value==IdNode.UNKNOWN)continue;
            known++;knownLight=nibbleMax(knownLight,value&255);
            int state=value>>>8;
            boolean candidate;
            if(state==lastState)candidate=lastCand;
            else{
                lastState=state;
                candidate=classFlag!=0?(palette.flags(state)&classFlag)!=0:state!=EMPTY_STATE;
                lastCand=candidate;
            }
            if(!candidate)continue;
            samples[occupied]=value;ys|=(k>>>2)<<occupied;occupied++;
            lightMax=nibbleMax(lightMax,value&255);
        }
        if(known==0)return IdNode.UNKNOWN;
        if(occupied==0)return EMPTY_STATE<<8|knownLight;
        int light=LIGHT_ALL?knownLight:lightMax;
        if(occupied==1)return (samples[0]>>>8)<<8|light;
        if(occupied==2){
            int st0=samples[0]>>>8,st1=samples[1]>>>8;
            return ((st0!=st1&&(ys&3)==2)?st1:st0)<<8|light;
        }
        int best=0,bestCount=-1;
        for(int a=0;a<occupied;a++){
            int state=samples[a]>>>8,count=0;for(int b=0;b<occupied;b++)if(samples[b]>>>8==state)count++;
            if(count>bestCount||count==bestCount&&((ys>>>a)&1)>((ys>>>best)&1)){best=a;bestCount=count;}
        }
        // Light is every known child's maximum, air included: an opaque block's own light is zero, so a surface cell
        // would otherwise be dark (coarse faces take it where no neighbour lights them).
        return (samples[best]>>>8)<<8|light;
    }
    private final int[] samples=new int[8],rawSamples=new int[8];
    /** farfield.idLightAll (default true): occupied ancestor cells take all known children's light, not only candidates'. */
    static final boolean LIGHT_ALL=!"false".equalsIgnoreCase(System.getProperty("farfield.idLightAll"));
    /** farfield.idVirtualFluid (default true with LIGHT_ALL): skips storing non-fluid ancestors separately in FLUID. */
    static final boolean VIRTUAL_EMPTY_FLUID=LIGHT_ALL&&!"false".equalsIgnoreCase(System.getProperty("farfield.idVirtualFluid"));
    private static int nibbleMax(int a,int b){return Math.max(a&15,b&15)|Math.max(a>>>4,b>>>4)<<4;}

    /** The section at L0 (its cells), or null when not held. */
    public Section section(LodNodeKey key){lock.lock();try{return levelZero.get(key);}finally{lock.unlock();}}
    /** Coarse fluid top-drop offsets in blocks (0..cellSize-1) when any exposed fluid surface lies below a coarse cell top; null otherwise. */
    public byte[] fluidDrops(LodNodeKey key){
        if(key.level()==0)throw new IllegalArgumentException("Level 0 is a section; fluid drops are zero");
        lock.lock();try{byte[] d=channels[FLUID].drops.get(key);return d==null?null:d.clone();}finally{lock.unlock();}
    }
    private boolean isFluidCandidate(int cell,boolean levelZeroChild,int classFlag){
        if(cell==IdNode.UNKNOWN)return false;
        int state=cell>>>8;if(state==EMPTY_STATE)return false;
        return !levelZeroChild||(palette.flags(state)&classFlag)!=0;
    }
    private final int[] dropSamples=new int[4];
    private int computeFluidDrop(int value,int[] child,byte[] childDrops,int cx,int cy,int cz,int childCellSize,boolean levelZeroChild,int classFlag){
        return (value==IdNode.UNKNOWN||(value>>>8)==EMPTY_STATE)?0:fluidTopDrop(child,childDrops,cx,cy,cz,childCellSize,levelZeroChild,classFlag);
    }
    private int fluidTopDrop(int[] child,byte[] childDrops,int x,int y,int z,int childCellSize,boolean levelZeroChild,int classFlag){
        int[] colDrops=this.dropSamples;int count=0;
        for(int dz=0;dz<2;dz++)for(int dx=0;dx<2;dx++){
            int upperIdx=x+dx+(z+dz)*16+(y+1)*256;
            int lowerIdx=upperIdx-256;
            if(isFluidCandidate(child[upperIdx],levelZeroChild,classFlag)){
                colDrops[count++]=childDrops==null?0:Byte.toUnsignedInt(childDrops[upperIdx]);
            }else if(isFluidCandidate(child[lowerIdx],levelZeroChild,classFlag)){
                colDrops[count++]=childCellSize+(childDrops==null?0:Byte.toUnsignedInt(childDrops[lowerIdx]));
            }
        }
        return dev.farfield.lod.VoxelTile.selectMajorityDrop(colDrops,count);
    }
    private IdNode readChannelNode(LodNodeKey key,int ch){
        IdNode node=channels[ch].node(key);
        if(node!=null||ch==SOLID||!VIRTUAL_EMPTY_FLUID)return node;
        IdNode solid=channels[SOLID].node(key);
        return solid==null?null:solid.asEmptyChannel(EMPTY_STATE);
    }
    /** An ancestor's channel node, compact; null when never written. */
    public IdNode node(LodNodeKey key,int channel){
        if(key.level()==0)throw new IllegalArgumentException("Level 0 is a section; use section()");
        lock.lock();try{return readChannelNode(key,channel);}finally{lock.unlock();}
    }
    /** Self and six face-adjacent nodes for both channels (0..6 SOLID, 7..13 FLUID) under one lock. */
    public IdNode[] nodesAround(LodNodeKey key){
        if(key.level()==0)throw new IllegalArgumentException("Level 0 is a section; use section()");
        var out=new IdNode[14];
        lock.lock();
        try{
            out[0]=channels[SOLID].node(key);
            out[7]=readChannelNode(key,FLUID);
            int lvl=key.level(),x=key.x(),y=key.y(),z=key.z();
            for(int f=0;f<6;f++){
                int axis=f>>>1,step=(f&1)==0?-1:1;
                var at=new LodNodeKey(lvl,x+(axis==0?step:0),y+(axis==1?step:0),z+(axis==2?step:0));
                out[1+f]=channels[SOLID].node(at);
                out[8+f]=readChannelNode(at,FLUID);
            }
            return out;
        }finally{lock.unlock();}
    }
    /**
     * Whether ancestor {@code key} has no unknown cell inside the dimension [minY, minY+height) in either channel, i.e.
     * every section below it that the dimension holds has been inserted. False for a node never written.
     */
    public boolean complete(LodNodeKey key,int minY,int height){
        if(key.level()==0)throw new IllegalArgumentException("Level 0 is a section");
        lock.lock();try{return completeLocked(key,minY,height);}finally{lock.unlock();}
    }
    /** Batch {@link #complete} under a single lock; returns only keys complete inside [minY, minY+height). */
    public java.util.List<LodNodeKey> filterComplete(java.util.Collection<LodNodeKey> keys,int minY,int height){
        var out=new java.util.ArrayList<LodNodeKey>(keys.size());
        lock.lock();
        try{for(var key:keys)if(key.level()>0&&completeLocked(key,minY,height))out.add(key);return out;}
        finally{lock.unlock();}
    }
    /** True when both channels have no unknown cell inside [minY, minY+height) and every cell inside is {@link #EMPTY_STATE}. */
    public boolean isEmptyComplete(LodNodeKey key,int minY,int height){
        if(key.level()==0)throw new IllegalArgumentException("Level 0 is a section");
        int cellSize=1<<key.level();long originY=(long)key.y()*16*cellSize;
        lock.lock();
        try{
            for(int ch=0;ch<=1;ch++){
                Channel channel=channels[ch];
                int[] hotCells=channel.hot.get(key);
                IdNode node=hotCells!=null?null:channel.ancestors.get(key);
                if(hotCells==null&&node==null){if(ch==FLUID&&VIRTUAL_EMPTY_FLUID)continue;return false;}
                if(node!=null&&node.uniformState(EMPTY_STATE))continue;
                if(node!=null&&!node.onlyEmptyOrUnknown(EMPTY_STATE))return false;
                for(int y=0;y<16;y++){
                    long bottom=originY+(long)y*cellSize,top=bottom+cellSize;
                    if(top<=minY||bottom>=(long)minY+height)continue;
                    if(hotCells!=null){for(int i=y*256;i<y*256+256;i++){int v=hotCells[i];if(v==IdNode.UNKNOWN||(v>>>8)!=EMPTY_STATE)return false;}}
                    else{for(int i=y*256;i<y*256+256;i++)if(node.state(i)!=EMPTY_STATE)return false;}
                }
            }
            return true;
        }finally{lock.unlock();}
    }
    private boolean completeLocked(LodNodeKey key,int minY,int height){
        for(int ch=0;ch<=1;ch++){
            Channel channel=channels[ch];
            int[] hotCells=channel.hot.get(key);
            IdNode node=hotCells!=null?null:channel.ancestors.get(key);
            if(hotCells==null&&node==null){if(ch==FLUID&&VIRTUAL_EMPTY_FLUID)continue;return false;}
            if(node!=null&&!node.hasUnknown())continue;
            int cellSize=1<<key.level();long originY=(long)key.y()*16*cellSize;
            for(int y=0;y<16;y++){
                long bottom=originY+(long)y*cellSize,top=bottom+cellSize;
                if(top<=minY||bottom>=(long)minY+height)continue;
                if(hotCells!=null){for(int i=y*256;i<y*256+256;i++)if(hotCells[i]==IdNode.UNKNOWN)return false;}
                else{for(int i=y*256;i<y*256+256;i++)if(node.state(i)==IdNode.UNKNOWN)return false;}
            }
        }
        return true;
    }
    /** L0 as a compact node, or the solid channel above it. */
    public IdNode node(LodNodeKey key){
        lock.lock();
        try{
            if(key.level()==0){var section=levelZero.get(key);if(section==null)return null;var existing=section.node();return existing!=null?existing:IdNode.of(section.cells());}
            return channels[SOLID].node(key);
        }finally{lock.unlock();}
    }
    public int[] noiseBiomes(LodNodeKey key){
        int[] noise=noiseBiomes.get(key);if(noise==null)return null;
        if(noise.length==64)return noise.clone();
        int[] out=new int[64];Arrays.fill(out,noise[0]);return out;
    }
    /** Read-only raw noise biome array ({@code int[1]} if uniform, {@code int[64]} otherwise), or null if absent. */
    public int[] rawNoiseBiomes(LodNodeKey key){return noiseBiomes.get(key);}
    /** One noise biome ID of a section (quart index x + z*4 + y*16), or -1 when the section was never inserted. */
    public int noiseBiome(LodNodeKey key,int index){
        int[] noise=noiseBiomes.get(key);return noise==null?-1:noise[noise.length==1?0:index];
    }
    /**
     * Noise biome IDs (-1 unknown) of the quarts x in [qx0, qx0+nx), z in [qz0, qz0+nz) at each quart Y of {@code qys},
     * into out[x + z*nx + i*nx*nz]: {@link #noiseBiome} for a block of quarts in one pass.
     */
    public void noiseBiomes(int qx0,int qz0,int[] qys,int nx,int nz,int[] out){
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
    public record NoiseEntry(LodNodeKey key,int[] noise){}
    public record NodeEntry(LodNodeKey key,IdNode node){}
    public record DropEntry(LodNodeKey key,byte[] drops){}
    public record WarmData(List<NoiseEntry> noiseBiomes,List<NodeEntry> solidNodes,List<NodeEntry> fluidNodes,List<DropEntry> fluidDrops){}

    /** Snapshots L0 noise biomes and L1..TOP ancestors/drops cleanly with minimal lock time (hot packing runs off-lock). */
    public WarmData snapshotWarmData(){
        var solidNodes=new ArrayList<NodeEntry>();
        var fluidNodes=new ArrayList<NodeEntry>();
        var fluidDrops=new ArrayList<DropEntry>();
        record RawHot(LodNodeKey key,int[] cells){}
        var solidRaw=new ArrayList<RawHot>();
        var fluidRaw=new ArrayList<RawHot>();
        lock.lock();
        try{
            for(var e:channels[SOLID].ancestors.entrySet())solidNodes.add(new NodeEntry(e.getKey(),e.getValue()));
            for(var e:channels[SOLID].hot.entrySet())if(!channels[SOLID].ancestors.containsKey(e.getKey()))solidRaw.add(new RawHot(e.getKey(),e.getValue().clone()));
            for(var e:channels[FLUID].ancestors.entrySet())fluidNodes.add(new NodeEntry(e.getKey(),e.getValue()));
            for(var e:channels[FLUID].hot.entrySet())if(!channels[FLUID].ancestors.containsKey(e.getKey()))fluidRaw.add(new RawHot(e.getKey(),e.getValue().clone()));
            for(var e:channels[FLUID].drops.entrySet())fluidDrops.add(new DropEntry(e.getKey(),e.getValue().clone()));
        }finally{lock.unlock();}
        for(var r:solidRaw)solidNodes.add(new NodeEntry(r.key(),IdNode.of(r.cells())));
        for(var r:fluidRaw)fluidNodes.add(new NodeEntry(r.key(),IdNode.of(r.cells())));
        var noiseList=new ArrayList<NoiseEntry>(noiseBiomes.size());
        for(var e:noiseBiomes.entrySet())noiseList.add(new NoiseEntry(e.getKey(),e.getValue()));
        return new WarmData(noiseList,solidNodes,fluidNodes,fluidDrops);
    }
    /** Restores warm-reloaded noise biomes and ancestors using putIfAbsent so newer live writes win. */
    public void restoreWarmData(WarmData data){
        if(data==null)return;
        for(var e:data.noiseBiomes())noiseBiomes.putIfAbsent(e.key(),e.noise());
        lock.lock();
        try{
            for(var e:data.solidNodes()){
                if(!channels[SOLID].hot.containsKey(e.key())&&channels[SOLID].ancestors.putIfAbsent(e.key(),e.node())==null)
                    channels[SOLID].ancestorBytes+=e.node().bytes();
            }
            for(var e:data.fluidNodes()){
                if(!channels[FLUID].hot.containsKey(e.key())&&channels[FLUID].ancestors.putIfAbsent(e.key(),e.node())==null)
                    channels[FLUID].ancestorBytes+=e.node().bytes();
            }
            for(var e:data.fluidDrops())channels[FLUID].drops.putIfAbsent(e.key(),e.drops());
        }finally{lock.unlock();}
    }
    /** Collects restored L0 and complete L1..TOP keys matching {@code filter} without hitting storage. */
    public void collectWarmKeys(java.util.function.Predicate<LodNodeKey> filter,int minY,int height,List<LodNodeKey> l0Out,List<LodNodeKey> coarseOut){
        for(var key:noiseBiomes.keySet())if(filter.test(key))l0Out.add(key);
        lock.lock();
        try{
            for(var key:channels[SOLID].ancestors.keySet())
                if(key.level()>0&&filter.test(key)&&completeLocked(key,minY,height))coarseOut.add(key);
            for(var key:channels[SOLID].hot.keySet())
                if(key.level()>0&&!channels[SOLID].ancestors.containsKey(key)&&filter.test(key)&&completeLocked(key,minY,height))coarseOut.add(key);
        }finally{lock.unlock();}
    }
    public boolean hasChanged(){return hasChangedAncestors;}
    public long insertCount(){return inserts.sum();}
    /** Ancestors changed since the last call (each once), and forgets them. */
    public java.util.List<LodNodeKey> drainChanged(){
        if(!hasChangedAncestors)return java.util.List.of();
        lock.lock();
        try{var out=new java.util.ArrayList<>(changedAncestors);changedAncestors.clear();hasChangedAncestors=false;return out;}
        finally{lock.unlock();}
    }
    public int pendingChanged(){lock.lock();try{return changedAncestors.size();}finally{lock.unlock();}}
    public Map<String,Long> stats(){
        lock.lock();
        try{
            var out=new LinkedHashMap<String,Long>();
            out.put("idInserts",inserts.sum());out.put("idUnchanged",unchanged.sum());out.put("idParentUpdates",parentUpdates.sum());
            out.put("idInsertNanos",insertNanos.sum());out.put("idParentNanos",parentNanos.sum());out.put("idHotNanos",hotNanos.sum());
            out.put("idEvicted",evicted.sum());out.put("idLevelZeroNodes",(long)levelZero.size());out.put("idLevelZeroBytes",levelZeroBytes);
            long nodes=0,bytes=0;
            for(var c:channels){
                nodes+=c.ancestors.size();bytes+=c.ancestorBytes+c.hot.size()*16384L+c.drops.size()*4096L;
                for(var k:c.hot.keySet())if(!c.ancestors.containsKey(k))nodes++;
            }
            out.put("idAncestorNodes",nodes);out.put("idAncestorBytes",bytes);out.put("idStates",(long)palette.states());
            return out;
        }finally{lock.unlock();}
    }
}
