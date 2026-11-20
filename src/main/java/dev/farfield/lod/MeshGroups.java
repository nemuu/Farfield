package dev.farfield.lod;

import dev.farfield.lod.hierarchy.LodNodeKey;
import java.util.Arrays;
import java.util.List;
import java.util.TreeSet;

/**
 * farfield.meshGroups (default on): level-0 leaves are meshed and drawn in 32³ groups, the
 * eight children of one level-1 node, like Voxy's sections. Storage, selection and traversal stay per 16³ leaf: the
 * group's owner (the octant-0 child) carries the whole group's mesh and a doubled culling box, and its seven siblings
 * are published ready with no geometry. Greedy merging then crosses the inner 16-block boundaries (about 20% fewer
 * quads) and seven of every eight leaves submit nothing.
 */
public final class MeshGroups {
    static { dev.farfield.PipelineOptions.apply(); }
    public static final boolean ENABLED=dev.farfield.PipelineOptions.enabledByDefault("farfield.meshGroups");
    private MeshGroups(){}

    /** Whether this key's geometry belongs to a group (every level-0 key while enabled). */
    public static boolean grouped(LodNodeKey key){return ENABLED&&key.level()==0;}
    public static boolean isOwner(LodNodeKey key){return grouped(key)&&(key.x()&1)==0&&(key.y()&1)==0&&(key.z()&1)==0;}
    public static boolean isOwnerPacked(long packed){return ENABLED&&packed!=LodNodeKey.UNPACKED&&LodNodeKey.unpackLevel(packed)==0&&(packed&((1L<<50)|(1L<<25)|1L))==0L;}
    public static LodNodeKey owner(LodNodeKey key){return new LodNodeKey(0,key.x()&~1,key.y()&~1,key.z()&~1);}
    public static List<LodNodeKey> members(LodNodeKey owner){return owner.parent().children();}
    /** Octant of a member inside its group: x bit 0, y bit 1, z bit 2. */
    public static int octant(LodNodeKey member){return (member.x()&1)|((member.y()&1)<<1)|((member.z()&1)<<2);}
    /** Horizontal chunk span of a node's native-readiness mask: a group owner covers two chunks per side. */
    public static int maskSpan(LodNodeKey key){return isOwner(key)?2:key.spanChunks();}

    /**
     * One 32³ unit-cell tile of a group: both channels, materials, tint, light, layer, occlusion and face lights of each
     * member (null = air) copied to its octant. Members are 16³ unit-cell tiles; model detail cells are not carried.
     */
    public static VoxelTile combine(LodNodeKey owner,VoxelTile[] members){
        if(members.length!=8)throw new IllegalArgumentException("A group has eight members");
        for(var tile:members)if(tile!=null&&(tile.width()!=16||tile.height()!=16||tile.depth()!=16||tile.cellSize()!=1))
            throw new IllegalArgumentException("Group members are 16³ unit-cell tiles");
        var solid=channel(owner,members,false);
        boolean fluid=false;for(var tile:members)fluid|=tile!=null&&tile.hasFluid();
        return fluid?solid.withFluid(channel(owner,members,true)):solid;
    }
    private static VoxelTile channel(LodNodeKey owner,VoxelTile[] members,boolean fluid){
        int n=32*32*32;int[] colors=new int[n],ids=new int[n],tints=new int[n];
        byte[] lights=new byte[n],layers=new byte[n],occlusion=new byte[n];long[] faces=new long[n];
        var keys=new TreeSet<String>();keys.add("");
        for(var member:members){var tile=member==null?null:fluid?member.fluid():member;if(tile!=null)keys.addAll(Arrays.asList(tile.materialKeys()));}
        String[] union=keys.toArray(String[]::new);boolean anyFaces=false;
        for(int o=0;o<8;o++){
            var member=members[o];var tile=member==null?null:fluid?member.fluid():member;if(tile==null)continue;
            String[] own=tile.materialKeys();int[] remap=new int[own.length];
            for(int i=0;i<own.length;i++)remap[i]=Arrays.binarySearch(union,own[i]);
            anyFaces|=tile.hasFaceLights();
            int ox=(o&1)*16,oy=((o>>1)&1)*16,oz=((o>>2)&1)*16;
            for(int y=0;y<16;y++)for(int z=0;z<16;z++)for(int x=0;x<16;x++){
                int from=x+z*16+y*256,to=(ox+x)+(oz+z)*32+(oy+y)*1024;
                int color=tile.colorAt(from);if(color==0)continue;
                colors[to]=color;ids[to]=remap[tile.materialIdAt(from)];tints[to]=tile.tintAt(from);lights[to]=(byte)tile.lightAt(from);
                layers[to]=(byte)tile.layerAt(from);occlusion[to]=(byte)tile.occlusionAt(from);faces[to]=tile.packedFaceLights(from);
            }
        }
        var tile=new VoxelTile(owner.originChunkX(),owner.originChunkZ(),owner.originBlockY(),32,32,32,1,colors,union,ids,tints,lights,layers,
                new int[0],QuadMesh.empty(),occlusion);
        return anyFaces?tile.withFaceLights(faces):tile;
    }
}
