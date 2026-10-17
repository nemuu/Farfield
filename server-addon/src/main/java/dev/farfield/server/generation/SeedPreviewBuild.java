package dev.farfield.server.generation;

import dev.farfield.server.CoarseOrder;
import dev.farfield.server.protocol.*;
import java.io.IOException;
import java.util.*;

/** Samples one vertical column per projected voxel. No native chunks or persisted world facts. */
public final class SeedPreviewBuild {
    public record Sample(String[] blocks,String biome){
        public Sample{Objects.requireNonNull(biome);blocks=blocks.clone();for(var state:blocks)Objects.requireNonNull(state);}
    }
    public interface Sampler {Sample sample(int blockX,int blockZ)throws IOException;}
    private final CoarseOrder.Key key;private final int minY,height,scale,start,end;private final boolean sky;
    private final String[][] states,biomes;private final byte[][] sun,light;private int cursor;
    public SeedPreviewBuild(CoarseOrder.Key key,int minY,int height,boolean sky){
        if(height<16||height>4096||height%16!=0||minY%16!=0)throw new IllegalArgumentException("Invalid preview height");
        this.key=key;this.minY=minY;this.height=height;this.sky=sky;scale=1<<key.level();
        start=Math.floorDiv(minY,scale*16)*16;end=-Math.floorDiv(-(minY+height),scale*16)*16;
        int n=(end-start)/16;states=new String[n][4096];biomes=new String[n][64];sun=sky?new byte[n][2048]:null;light=new byte[n][2048];
    }
    public int sampledColumns(){return cursor;}
    public boolean step(Sampler sampler,int columns,long nanos)throws IOException{
        if(columns<1||nanos<1)throw new IllegalArgumentException();long began=System.nanoTime();
        for(int work=0;cursor<256&&work<columns&&(work==0||System.nanoTime()-began<nanos);work++,cursor++){
            int bx=cursor&15,bz=cursor>>4;var sample=sampler.sample((key.x()*16+bx)*scale+scale/2,(key.z()*16+bz)*scale+scale/2);
            if(sample.blocks.length!=height)throw new IOException("Invalid preview sample extent");
            int top=minY-1;for(int y=height-1;y>=0;y--)if(!air(sample.blocks[y])){top=minY+y;break;}
            for(int y=start;y<end;y++){
                String state="minecraft:air";int selected=-1,first=Math.max(minY,y*scale),last=Math.min(minY+height,(y+1)*scale);
                // Preserve the exposed material and minority occupied cells in each vertical interval.
                for(int sy=last-1;sy>=first;sy--)if(!air(sample.blocks[sy-minY])){state=sample.blocks[sy-minY];selected=sy;break;}
                int section=(y-start)/16,at=bx+bz*16+(y&15)*256;states[section][at]=state;
                if(sky)set(sun[section],at,selected>=top||y*scale>top?15:0);
                if(state.startsWith("minecraft:lava"))set(light[section],at,15);
                if((bx&3)==0&&(bz&3)==0&&(y&3)==0)biomes[section][(bx>>2)+(bz>>2)*4+((y&15)>>2)*16]=sample.biome;
            }
        }
        return cursor==256;
    }
    public CoarseColumn result(){
        if(cursor!=256)throw new IllegalStateException("Preview is incomplete");var sections=new HashMap<Integer,NativeColumn.Section>();
        for(int i=0;i<states.length;i++)sections.put(start/16+i,NativeColumn.Section.dense(states[i],biomes[i],light[i],sky?sun[i]:null));
        return new CoarseColumn(key.level(),key.x(),key.z(),minY,height,sky,new NativeColumn(key.x(),key.z(),start,end-start,sky,sections));
    }
    private static boolean air(String s){return s.equals("minecraft:air")||s.equals("minecraft:cave_air")||s.equals("minecraft:void_air");}
    private static void set(byte[] bytes,int at,int value){int shift=(at&1)*4;bytes[at>>1]=(byte)((bytes[at>>1]&~(15<<shift))|value<<shift);}
}
