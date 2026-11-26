package dev.farfield.server.protocol;

import java.util.*;

/** Resource-independent representative states, biome samples and light in a complete coarse column.
 * Missing child columns never become air. The grid is a lossy source for coarse fallback, not native facts.
 */
public record CoarseColumn(int level,int x,int z,int worldMinY,int worldHeight,boolean sky,NativeColumn grid) {
    public static final int MAX_LEVEL=7;
    public CoarseColumn {
        if(level<0||level>MAX_LEVEL||worldMinY%16!=0||worldHeight<16||worldHeight>4096||worldHeight%16!=0
                ||worldMinY< -2048||(long)worldMinY+worldHeight>4096||Math.abs((long)x<<level)>1_875_000||Math.abs((long)z<<level)>1_875_000)
            throw new IllegalArgumentException("Invalid coarse column extent");
        int scale=1<<level,start=Math.floorDiv(worldMinY,scale*16)*16,end=-Math.floorDiv(-(worldMinY+worldHeight),scale*16)*16;
        if(grid.x!=x||grid.z!=z||grid.minY!=start||grid.height!=end-start||grid.sky!=sky)throw new IllegalArgumentException("Coarse grid mismatch");
    }
    public static CoarseColumn nativeColumn(NativeColumn column){return new CoarseColumn(0,column.x,column.z,column.minY,column.height,column.sky,column);}
    public static CoarseColumn empty(int level,int x,int z,int worldMinY,int worldHeight,boolean sky){
        int scale=1<<level,start=Math.floorDiv(worldMinY,scale*16)*16,end=-Math.floorDiv(-(worldMinY+worldHeight),scale*16)*16;
        return new CoarseColumn(level,x,z,worldMinY,worldHeight,sky,new NativeColumn(x,z,start,end-start,sky,Map.of()));
    }
    public long bytes(){return 64+grid.bytes();}
    public static CoarseColumn aggregate(int level,int x,int z,List<CoarseColumn> children){
        if(level<1||level>MAX_LEVEL||children.size()!=4)throw new IllegalArgumentException("Four complete direct children required");
        var child=new CoarseColumn[4];var first=children.getFirst();
        for(var c:children){
            int dx=c.x-x*2,dz=c.z-z*2;
            if(c.level!=level-1||dx<0||dx>1||dz<0||dz>1||c.worldMinY!=first.worldMinY||c.worldHeight!=first.worldHeight||c.sky!=first.sky||child[dx+dz*2]!=null)
                throw new IllegalArgumentException("Invalid coarse child group");
            child[dx+dz*2]=c;
        }
        int size=1<<level,start=Math.floorDiv(first.worldMinY,size*16)*16,end=-Math.floorDiv(-(first.worldMinY+first.worldHeight),size*16)*16;
        var sections=new HashMap<Integer,NativeColumn.Section>();
        // These eight-vote scratch arrays never escape. Allocating them for each
        // output voxel creates megabytes of garbage for a single coarse column.
        String[] states=new String[8];int[] weights=new int[8];
        for(int sy=start/16;sy<end/16;sy++){
            String[] biomes=new String[64];byte[] light=new byte[2048],sun=first.sky?new byte[2048]:null;
            for(int by=0;by<4;by++)for(int bz=0;bz<4;bz++)for(int bx=0;bx<4;bx++){
                int sx=bx*8+4,sz=bz*8+4,y=(sy*16+by*4+2)*2;var c=child[sx/16+sz/16*2].grid;
                biomes[bx+bz*4+by*16]=c.biome(sx>>2,y>>2,sz>>2);
            }
            boolean allAir=true,allOpenSky=true;
            for(int i=0;i<4;i++){
                var g=child[i].grid;
                if(!g.isAirSection(sy*2)||!g.isAirSection(sy*2+1)){allAir=false;allOpenSky=false;break;}
                if(!g.isOpenSkyAirSection(sy*2)||!g.isOpenSkyAirSection(sy*2+1))allOpenSky=false;
            }
            if(allOpenSky){
                if(sun!=null)Arrays.fill(sun,(byte)0xFF);
                sections.put(sy,NativeColumn.Section.airDense(biomes,light,sun));
                continue;
            }
            if(allAir){
                for(int by=0;by<16;by++)for(int bz=0;bz<16;bz++)for(int bx=0;bx<16;bx++){
                    int lit=0,skyLight=0;
                    for(int dy=0;dy<2;dy++)for(int dz=0;dz<2;dz++)for(int dx=0;dx<2;dx++){
                        int sx=bx*2+dx,sz=bz*2+dz,y=(sy*16+by)*2+dy;var c=child[sx/16+sz/16*2].grid;
                        lit=Math.max(lit,c.light(sx,y,sz,false));skyLight=Math.max(skyLight,c.light(sx,y,sz,true));
                    }
                    int at=bx+bz*16+by*256;nibble(light,at,lit);if(sun!=null)nibble(sun,at,skyLight);
                }
                sections.put(sy,NativeColumn.Section.airDense(biomes,light,sun));
                continue;
            }
            String[] blocks=new String[4096];
            for(int by=0;by<16;by++)for(int bz=0;bz<16;bz++)for(int bx=0;bx<16;bx++){
                int unique=0,lit=0,skyLight=0;
                for(int dy=0;dy<2;dy++)for(int dz=0;dz<2;dz++)for(int dx=0;dx<2;dx++){
                    int sx=bx*2+dx,sz=bz*2+dz,y=(sy*16+by)*2+dy;var c=child[sx/16+sz/16*2].grid;
                    String state=c.block(sx,y,sz);int id=0;while(id<unique&&!states[id].equals(state))id++;
                    if(id==unique){states[unique++]=state;weights[id]=1;}else weights[id]++;
                    lit=Math.max(lit,c.light(sx,y,sz,false));skyLight=Math.max(skyLight,c.light(sx,y,sz,true));
                }
                // Preserve occupancy even for a minority thin feature. Equal votes use a
                // canonical lexical order; input list/hash-map order cannot change terrain.
                int best=-1;
                for(int i=0;i<unique;i++)if(!air(states[i])&&(best<0||weights[i]>weights[best]||weights[i]==weights[best]&&states[i].compareTo(states[best])<0))best=i;
                int at=bx+bz*16+by*256;blocks[at]=best<0?"minecraft:air":states[best];nibble(light,at,lit);if(sun!=null)nibble(sun,at,skyLight);
            }
            sections.put(sy,NativeColumn.Section.dense(blocks,biomes,light,sun));
        }
        return new CoarseColumn(level,x,z,first.worldMinY,first.worldHeight,first.sky,new NativeColumn(x,z,start,end-start,first.sky,sections));
    }
    public static boolean air(String state){return state.equals("minecraft:air")||state.equals("minecraft:cave_air")||state.equals("minecraft:void_air");}
    private static void nibble(byte[] into,int index,int value){int shift=(index&1)*4;into[index>>1]=(byte)((into[index>>1]&~(15<<shift))|(value<<shift));}
}
