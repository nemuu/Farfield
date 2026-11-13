package dev.farfield.lod.hierarchy;

import dev.farfield.lod.VoxelTile;
import dev.farfield.lod.QuadMesh;
import dev.farfield.lod.CoarseSurfaces;
import java.util.*;

/** Octree updates reduce changed child bricks into only their corresponding parent octants. */
public final class RegionPyramid {
    public static final int GRID_WIDTH=16,BASE_CELL_SIZE=1,MAX_STORED_LEVEL=16;
    private RegionPyramid(){}
    /**
     * farfield.idCoarse: when set, a parent brick comes from this function (the ID pyramid) instead
     * of merging its children; a null answer keeps the merge. One client session owns it at a time.
     */
    private static volatile java.util.function.Function<LodNodeKey,VoxelTile> idCoarse;
    public static void setIdCoarse(java.util.function.Function<LodNodeKey,VoxelTile> source){idCoarse=source;}
    /** Clears the source only if it is still {@code source}, so a newer session's source survives an old one's retirement. */
    public static synchronized void clearIdCoarse(java.util.function.Function<LodNodeKey,VoxelTile> source){if(idCoarse==source)idCoarse=null;}
    private static VoxelTile fromIds(LodNodeKey parent){var source=idCoarse;return source==null||COMPARE?null:source.apply(parent);}
    /**
     * farfield.idCoarseCompare (diagnostic): the merge is used, and each parent is also built from IDs and compared
     * cell by cell (occupancy per channel); differences are logged per level.
     */
    private static final boolean COMPARE=Boolean.getBoolean("farfield.idCoarseCompare");
    private static final java.util.concurrent.atomic.AtomicLongArray DIFFS=new java.util.concurrent.atomic.AtomicLongArray(8*6);
    private static final java.util.concurrent.atomic.AtomicLong COMPARED=new java.util.concurrent.atomic.AtomicLong();
    /** solid [colour, tint, light, layer, occlusion, both], fluid [same], merged with face lights, ids with face lights. */
    private static final java.util.concurrent.atomic.AtomicLongArray FIELDS=new java.util.concurrent.atomic.AtomicLongArray(14);
    private static VoxelTile compared(LodNodeKey parent,VoxelTile merged){
        var source=idCoarse;if(!COMPARE||source==null||merged==null)return merged;
        VoxelTile ids;try{ids=source.apply(parent);}catch(RuntimeException failure){org.slf4j.LoggerFactory.getLogger("FarField").warn("ID coarse failed for {}",parent,failure);return merged;}
        if(ids==null)return merged;
        long[] d=new long[6];int[] fluidOnlyIdY=new int[16];
        int[] mc=merged.colors(),ic=ids.colors(),mf=merged.hasFluid()?merged.fluid().colors():null,idf=ids.hasFluid()?ids.fluid().colors():null;
        int[] mm=merged.materialIds(),im=ids.materialIds();String[] mk=merged.materialKeys(),ik=ids.materialKeys();
        for(int i=0;i<4096;i++){
            boolean os=mc[i]!=0,is=ic[i]!=0,of=mf!=null&&mf[i]!=0,iff=idf!=null&&idf[i]!=0;
            if(os&&!is)d[0]++;if(is&&!os)d[1]++;if(of&&!iff)d[2]++;if(iff&&!of){d[3]++;fluidOnlyIdY[i>>>8]++;}
            if(os&&is&&!mk[mm[i]].equals(ik[im[i]]))d[4]++;
            if(os)d[5]++;
        }
        int level=Math.min(7,parent.level());for(int k=0;k<6;k++)DIFFS.addAndGet(level*6+k,d[k]);
        // Every attribute the mesher reads, per channel, for cells occupied in both: colour, tint, light, layer, occlusion.
        for(int channel=0;channel<2;channel++){
            var m=channel==0?merged:merged.hasFluid()?merged.fluid():null;var t=channel==0?ids:ids.hasFluid()?ids.fluid():null;
            if(m==null||t==null)continue;
            int[] a1=m.colors(),a2=t.colors(),t1=m.tints(),t2=t.tints();byte[] l1=m.lights(),l2=t.lights(),y1=m.layers(),y2=t.layers(),o1=m.occlusionMasks(),o2=t.occlusionMasks();
            for(int i=0;i<4096;i++){
                if(a1[i]==0||a2[i]==0)continue;
                if(a1[i]!=a2[i])FIELDS.incrementAndGet(channel*6);if(t1[i]!=t2[i])FIELDS.incrementAndGet(channel*6+1);
                if(l1[i]!=l2[i])FIELDS.incrementAndGet(channel*6+2);if(y1[i]!=y2[i])FIELDS.incrementAndGet(channel*6+3);
                if(o1[i]!=o2[i])FIELDS.incrementAndGet(channel*6+4);FIELDS.incrementAndGet(channel*6+5);
            }
        }
        if(merged.hasFaceLights())FIELDS.incrementAndGet(12);if(ids.hasFaceLights())FIELDS.incrementAndGet(13);
        long n=COMPARED.incrementAndGet();
        if(n<=40||n%500==0)org.slf4j.LoggerFactory.getLogger("FarField").info(
                "ID coarse compare {}: solid old-only {} id-only {} fluid old-only {} id-only {} (by y {}) material differs {} of {} solid; totals {} fields {}",
                parent,d[0],d[1],d[2],d[3],java.util.Arrays.toString(fluidOnlyIdY),d[4],d[5],DIFFS,FIELDS);
        return merged;
    }
    public static VoxelTile combine(LodNodeKey parent,List<VoxelTile> children){
        if(COMPARE)return compared(parent,combineMerged(parent,children));
        var ids=fromIds(parent);if(ids!=null)return ids;
        return combineMerged(parent,children);
    }
    private static VoxelTile combineMerged(LodNodeKey parent,List<VoxelTile> children){
        if(children.size()!=8)throw new IllegalArgumentException("A parent requires all eight known child bricks");
        var updates=new LinkedHashMap<LodNodeKey,VoxelTile>();
        for(var child:children){
            if(child==null)throw new IllegalArgumentException("Unknown child cannot become air");
            var key=LodNodeKey.fromSection(parent.level()-1,child.chunkX(),child.minY()>>4,child.chunkZ());
            if(updates.put(key,child)!=null)throw new IllegalArgumentException("Duplicate child octant");
        }
        if(children.stream().allMatch(VoxelTile::isKnownEmpty)){
            for(var entry:updates.entrySet()){
                if(!entry.getKey().parent().equals(parent))throw new IllegalArgumentException("Child outside parent");
                validate(entry.getKey(),entry.getValue());
            }
            return VoxelTile.emptyBrick(parent.originChunkX(),parent.originChunkZ(),parent.originBlockY(),cellSize(parent.level()));
        }
        return patchMerged(parent,null,updates);
    }
    /** Existing parent supplies unchanged octants; absent parent requires all eight children. */
    public static VoxelTile patch(LodNodeKey parent,VoxelTile previous,Map<LodNodeKey,VoxelTile> updates){
        if(parent.level()==0||parent.level()>MAX_STORED_LEVEL)throw new IllegalArgumentException("Unsupported parent");
        if(COMPARE)return compared(parent,patchMerged(parent,previous,updates));
        var ids=fromIds(parent);if(ids!=null)return ids;
        return patchMerged(parent,previous,updates);
    }
    private static VoxelTile patchMerged(LodNodeKey parent,VoxelTile previous,Map<LodNodeKey,VoxelTile> updates){
        if(previous!=null)validate(parent,previous);
        if(previous==null&&updates.size()!=8)throw new IllegalArgumentException("Unknown octants cannot be filled with air");
        var reduced=coarsenAll(parent,updates);
        VoxelTile solid=CoarseSurfaces.combine(parent,channel(parent,previous,reduced,false),previous,reduced);
        boolean hasFluid=previous!=null&&previous.hasFluid()||reduced.values().stream().anyMatch(VoxelTile::hasFluid);
        if(!hasFluid)return solid;
        VoxelTile fluid=channel(parent,previous,reduced,true);
        return Arrays.stream(fluid.colors()).anyMatch(c->c!=0)?solid.withFluid(fluid):solid;
    }
    /**
     * Each updated child, checked and coarsened, in update order. Coarsening was about two thirds of every parent
     * update, run one child after another on the single derived-encoding thread; the children are independent, so
     * they coarsen on decode helpers (OwnerHelpers). Checks run first in order, and the first failure in update order
     * (a failed check, or a coarsening error before it) is thrown, as the serial loop threw it.
     */
    private static LinkedHashMap<LodNodeKey,VoxelTile> coarsenAll(LodNodeKey parent,Map<LodNodeKey,VoxelTile> updates){
        var entries=List.copyOf(updates.entrySet());int invalidAt=entries.size();RuntimeException invalid=null;
        for(int i=0;i<entries.size();i++){
            var entry=entries.get(i);
            try{
                if(!entry.getKey().parent().equals(parent))throw new IllegalArgumentException("Child outside parent");
                validate(entry.getKey(),entry.getValue());
            }catch(RuntimeException failure){invalidAt=i;invalid=failure;break;}
        }
        var coarse=dev.farfield.lod.OwnerHelpers.map(invalidAt,i->entries.get(i).getValue().coarsen());
        var reduced=new LinkedHashMap<LodNodeKey,VoxelTile>();
        for(int i=0;i<invalidAt;i++){
            var failure=coarse.get(i).failure();
            if(failure instanceof RuntimeException runtime)throw runtime;
            if(failure instanceof Error error)throw error;
            if(failure!=null)throw new IllegalStateException(failure);
            reduced.put(entries.get(i).getKey(),coarse.get(i).value());
        }
        if(invalid!=null)throw invalid;
        return reduced;
    }
    private static VoxelTile channel(LodNodeKey key,VoxelTile previous,Map<LodNodeKey,VoxelTile> reduced,boolean fluid){
        VoxelTile old=previous==null?null:fluid?previous.fluid():previous;
        int[] colors=old==null?new int[4096]:old.colors(),tints=old==null?new int[4096]:old.tints();
        byte[] lights=old==null?new byte[4096]:old.lights(),layers=old==null?new byte[4096]:old.layers();
        byte[] occlusion=old==null?new byte[4096]:old.occlusionMasks();
        float[] errors=old==null?new float[8]:old.lodErrors();
        boolean directional = old != null && old.hasFaceLights() || reduced.values().stream()
                .map(tile -> fluid ? tile.fluid() : tile).anyMatch(tile -> tile != null && tile.hasFaceLights());
        long[] faceLights = directional ? new long[4096] : null;
        if (directional && old != null) for (int i = 0; i < 4096; i++) faceLights[i] = old.packedFaceLights(i);
        // Merge each small palette once. Cells carry integer IDs throughout the patch.
        var palette=new TreeSet<String>();palette.add("");
        String[] oldKeys=old==null?new String[]{""}:old.materialKeys();
        palette.addAll(Arrays.asList(oldKeys));
        var sources=new LinkedHashMap<LodNodeKey,VoxelTile>();
        var sourceKeys=new LinkedHashMap<LodNodeKey,String[]>();
        for(var entry:reduced.entrySet()) {
            var child=fluid?entry.getValue().fluid():entry.getValue();
            sources.put(entry.getKey(),child);
            String[] keys=child==null?new String[]{""}:child.materialKeys();
            sourceKeys.put(entry.getKey(),keys);palette.addAll(Arrays.asList(keys));
        }
        String[] union=palette.toArray(String[]::new);
        int[] ids=old==null?new int[4096]:old.materialIds(),oldRemap=remap(oldKeys,union);
        for(int i=0;i<4096;i++)ids[i]=colors[i]==0?0:oldRemap[ids[i]];
        for(var entry:sources.entrySet()) {
            VoxelTile child=entry.getValue();
            int octant=(entry.getKey().x()&1)|((entry.getKey().y()&1)<<1)|((entry.getKey().z()&1)<<2);
            errors[octant]=child==null?0:child.channelLodError();
            int ox=(entry.getKey().x()&1)*8,oy=(entry.getKey().y()&1)*8,oz=(entry.getKey().z()&1)*8;
            int[] mapping=remap(sourceKeys.get(entry.getKey()),union);
            byte[] masks=child==null?null:child.occlusionMasks();
            for(int y=0;y<8;y++)for(int z=0;z<8;z++)for(int x=0;x<8;x++) {
                int to=x+ox+(z+oz)*16+(y+oy)*256,from=x+z*8+y*64;
                colors[to]=child==null?0:child.color(x,y,z);ids[to]=colors[to]==0?0:mapping[child.materialId(x,y,z)];
                tints[to]=child==null?0:child.tint(x,y,z);lights[to]=(byte)(child==null?0:child.light(x,y,z));
                layers[to]=(byte)(child==null?0:child.layer(x,y,z));occlusion[to]=masks==null?0:masks[from];
                if (directional) faceLights[to] = child == null ? 0 : child.packedFaceLights(from);
            }
        }
        // Drop unused entries in canonical order, including names removed by an overwritten octant.
        boolean[] used=new boolean[union.length];used[0]=true;
        for(int i=0;i<4096;i++)if(colors[i]!=0)used[ids[i]]=true;
        int count=0;for(boolean present:used)if(present)count++;
        String[] keys=new String[count];int[] compact=new int[union.length];
        for(int i=0,next=0;i<union.length;i++)if(used[i]){compact[i]=next;keys[next++]=union[i];}
        for(int i=0;i<4096;i++)ids[i]=compact[ids[i]];
        return new VoxelTile(key.originChunkX(),key.originChunkZ(),key.originBlockY(),16,16,16,1<<key.level(),colors,keys,ids,tints,lights,layers,new int[0],QuadMesh.empty(),occlusion).withFaceLights(faceLights).withLodErrors(errors);
    }
    private static int[] remap(String[] source,String[] target) {
        int[] mapping=new int[source.length];
        for(int i=1;i<source.length;i++)mapping[i]=Arrays.binarySearch(target,source[i]);
        return mapping;
    }
    public static int cellSize(int level){if(level<0||level>MAX_STORED_LEVEL)throw new IllegalArgumentException("Unsupported level");return 1<<level;}
    public static void validate(LodNodeKey key,VoxelTile tile){
        Objects.requireNonNull(tile);
        if(tile.chunkX()!=key.originChunkX()||tile.chunkZ()!=key.originChunkZ()||tile.minY()!=key.originBlockY()||tile.width()!=16||tile.height()!=16||tile.depth()!=16||tile.cellSize()!=cellSize(key.level()))
            throw new IllegalArgumentException("Brick does not match "+key);
    }
}
