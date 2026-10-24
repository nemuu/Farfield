package dev.farfield.client.facts;

import dev.farfield.lod.facts.WorldSectionFacts;
import java.util.List;
import java.util.function.BiPredicate;

/** Worker-local palette IDs and light, including the one-cell face-sampling border. */
final class NumericBakeInput {
    static final int UNKNOWN=65535, OUTSIDE=65534, WIDTH=18, PLANE=WIDTH*WIDTH;
    private final int x,z,y,height;
    private final long[] cells;

    NumericBakeInput(List<WorldSectionFacts> sections,boolean litFrontier,BiPredicate<Integer,Integer> known) {
        this(sections,litFrontier,known,Boolean.parseBoolean(System.getProperty("farfield.bulkBakeInput","true")));
    }
    /** Scalar switch is retained for equal-input checks and runtime A/B comparisons. */
    NumericBakeInput(List<WorldSectionFacts> sections,boolean litFrontier,BiPredicate<Integer,Integer> known,boolean bulk) {
        var first=sections.getFirst();x=first.key().x()*16;z=first.key().z()*16;y=first.key().originBlockY();
        height=sections.size()*16;cells=new long[(height+2)*PLANE];
        for(int dy=-1;dy<=height;dy++) {
            int section=sectionIndex(dy),localY=dy-section*16;
            var facts=sections.get(section);
            boolean outside=(long)y+dy<first.dimensionMinY()||(long)y+dy>=(long)first.dimensionMinY()+first.dimensionHeight();
            for(int dz=-1;dz<=16;dz++){
                int row=(dz+1)*WIDTH+(dy+1)*PLANE;
                if(bulk){
                    facts.copyBakeRow(-1,localY,dz,WIDTH,cells,row);
                    if(outside){
                        long light=(long)(first.hasSky()&&(long)y+dy>=first.dimensionMinY()?240:0)<<32;
                        for(int dx=0;dx<WIDTH;dx++)cells[row+dx]=(cells[row+dx]&0xffff0000L)|OUTSIDE|light;
                    }else if(litFrontier){
                        boolean border=localY<0||localY>15||dz<0||dz>15;
                        long light=(long)(first.hasSky()?240:0)<<32;
                        for(int dx=0;dx<WIDTH;dx++){
                            if(!border&&dx!=0&&dx!=WIDTH-1)continue;
                            int id=block(cells[row+dx]);
                            if(id==UNKNOWN||!known.test(section,id))cells[row+dx]=(cells[row+dx]&0xffffffffL)|light;
                        }
                    }
                }else for(int dx=-1;dx<=16;dx++){
                    int id=outside?OUTSIDE:facts.blockIdAt(dx,localY,dz),biome=facts.biomeIdAt(dx,localY,dz);
                    int block,sky;
                    if(outside){block=0;sky=first.hasSky()&&(long)y+dy>=first.dimensionMinY()?15:0;}
                    else if(litFrontier&&(dx<0||dx>15||localY<0||localY>15||dz<0||dz>15)&&(id<0||!known.test(section,id))){block=0;sky=first.hasSky()?15:0;}
                    else {block=Math.max(0,facts.blockLightAt(dx,localY,dz));sky=Math.max(0,facts.skyLightAt(dx,localY,dz));}
                    cells[row+dx+1]=(id<0?UNKNOWN:id)|((long)(biome<0?UNKNOWN:biome)<<16)|((long)(block|sky<<4)<<32);
                }
            }
        }
    }
    int sectionIndex(int localY){return Math.clamp(localY>>4,0,height/16-1);}
    int index(int worldX,int worldY,int worldZ) {
        long dx=(long)worldX-x+1,dy=(long)worldY-y+1,dz=(long)worldZ-z+1;
        return dx<0||dx>=WIDTH||dz<0||dz>=WIDTH||dy<0||dy>=height+2?-1:(int)(dx+dz*WIDTH+dy*PLANE);
    }
    static int coreIndex(int x,int y,int z){return x+1+(z+1)*WIDTH+(y+1)*PLANE;}
    long combinedLight(int index,int emission,boolean full){
        return CellLight.combine(light(cells[index]),light(cells[index-1]),light(cells[index+1]),
                light(cells[index-PLANE]),light(cells[index+PLANE]),light(cells[index-WIDTH]),light(cells[index+WIDTH]),emission,full);
    }
    long cell(int index){return cells[index];}
    int sectionAt(int worldY){return sectionIndex(worldY-y);}
    static int block(long cell){return (int)cell&65535;}
    static int biome(long cell){return (int)(cell>>>16)&65535;}
    static int light(long cell){return (int)(cell>>>32)&255;}
}
