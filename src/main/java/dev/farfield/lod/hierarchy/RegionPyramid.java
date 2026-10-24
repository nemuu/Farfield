package dev.farfield.lod.hierarchy;

import dev.farfield.lod.VoxelTile;
import dev.farfield.lod.QuadMesh;
import dev.farfield.lod.CoarseSurfaces;
import java.util.*;

/** Octree updates reduce changed child bricks into only their corresponding parent octants. */
public final class RegionPyramid {
    public static final int GRID_WIDTH=16,BASE_CELL_SIZE=1,MAX_STORED_LEVEL=16;
    private RegionPyramid(){}
    public static VoxelTile combine(LodNodeKey parent,List<VoxelTile> children){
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
        return patch(parent,null,updates);
    }
    /** Existing parent supplies unchanged octants; absent parent requires all eight children. */
    public static VoxelTile patch(LodNodeKey parent,VoxelTile previous,Map<LodNodeKey,VoxelTile> updates){
        if(parent.level()==0||parent.level()>MAX_STORED_LEVEL)throw new IllegalArgumentException("Unsupported parent");
        if(previous!=null)validate(parent,previous);
        if(previous==null&&updates.size()!=8)throw new IllegalArgumentException("Unknown octants cannot be filled with air");
        var reduced=new LinkedHashMap<LodNodeKey,VoxelTile>();
        for(var entry:updates.entrySet()){
            if(!entry.getKey().parent().equals(parent))throw new IllegalArgumentException("Child outside parent");
            validate(entry.getKey(),entry.getValue());reduced.put(entry.getKey(),entry.getValue().coarsen());
        }
        VoxelTile solid=CoarseSurfaces.combine(parent,channel(parent,previous,reduced,false),previous,reduced);
        boolean hasFluid=previous!=null&&previous.hasFluid()||reduced.values().stream().anyMatch(VoxelTile::hasFluid);
        if(!hasFluid)return solid;
        VoxelTile fluid=channel(parent,previous,reduced,true);
        return Arrays.stream(fluid.colors()).anyMatch(c->c!=0)?solid.withFluid(fluid):solid;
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
