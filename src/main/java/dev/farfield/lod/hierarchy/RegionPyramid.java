package dev.farfield.lod.hierarchy;

import dev.farfield.lod.VoxelTile;
import dev.farfield.lod.QuadMesh;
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
        VoxelTile solid=channel(parent,previous,reduced,false);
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
        String[] names=new String[4096];Arrays.fill(names,"");
        if(old!=null){String[] palette=old.materialKeys();int[] ids=old.materialIds();for(int i=0;i<4096;i++)if(colors[i]!=0)names[i]=palette[ids[i]];}
        for(var entry:reduced.entrySet()){
            VoxelTile child=fluid?entry.getValue().fluid():entry.getValue();
            int ox=(entry.getKey().x()&1)*8,oy=(entry.getKey().y()&1)*8,oz=(entry.getKey().z()&1)*8;
            String[] palette=child==null?new String[]{""}:child.materialKeys();
            byte[] masks=child==null?null:child.occlusionMasks();
            for(int y=0;y<8;y++)for(int z=0;z<8;z++)for(int x=0;x<8;x++){
                int to=x+ox+(z+oz)*16+(y+oy)*256,from=x+z*8+y*64;
                colors[to]=child==null?0:child.color(x,y,z);names[to]=colors[to]==0?"":palette[child.materialId(x,y,z)];
                tints[to]=child==null?0:child.tint(x,y,z);lights[to]=(byte)(child==null?0:child.light(x,y,z));
                layers[to]=(byte)(child==null?0:child.layer(x,y,z));occlusion[to]=masks==null?0:masks[from];
            }
        }
        var palette=new TreeSet<String>();palette.add("");for(int i=0;i<4096;i++)if(colors[i]!=0)palette.add(names[i]);
        String[] keys=palette.toArray(String[]::new);var mapping=new HashMap<String,Integer>();for(int i=0;i<keys.length;i++)mapping.put(keys[i],i);
        int[] ids=new int[4096];for(int i=0;i<4096;i++)if(colors[i]!=0)ids[i]=mapping.get(names[i]);
        return new VoxelTile(key.originChunkX(),key.originChunkZ(),key.originBlockY(),16,16,16,1<<key.level(),colors,keys,ids,tints,lights,layers,new int[0],QuadMesh.empty(),occlusion);
    }
    public static int cellSize(int level){if(level<0||level>MAX_STORED_LEVEL)throw new IllegalArgumentException("Unsupported level");return 1<<level;}
    public static void validate(LodNodeKey key,VoxelTile tile){
        Objects.requireNonNull(tile);
        if(tile.chunkX()!=key.originChunkX()||tile.chunkZ()!=key.originChunkZ()||tile.minY()!=key.originBlockY()||tile.width()!=16||tile.height()!=16||tile.depth()!=16||tile.cellSize()!=cellSize(key.level())||key.level()!=0&&tile.hasDetails())
            throw new IllegalArgumentException("Brick does not match "+key);
    }
}
