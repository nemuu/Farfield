package dev.farfield.server.client;

import dev.farfield.client.facts.BiomeZoomSampler;
import java.util.Objects;

/** Detached quart samples shared by all pages of one section. Equal corners need no seeded search. */
final class BiomeNeighborhood {
    @FunctionalInterface interface Source { String biome(int x,int y,int z); }
    private final int x,y,z;
    private final String[] values=new String[1000];
    private final boolean[] uniform=new boolean[1000];
    private final BiomeZoomSampler zoom;

    BiomeNeighborhood(long seed,int x,int y,int z,Source source){
        this.x=x;this.y=y;this.z=z;
        for(int dy=0;dy<10;dy++)for(int dz=0;dz<10;dz++)for(int dx=0;dx<10;dx++)
            values[dx+dz*10+dy*100]=source.biome(x+dx,y+dy,z+dz);
        boolean mixed=false;
        for(int dy=0;dy<9;dy++)for(int dz=0;dz<9;dz++)for(int dx=0;dx<9;dx++){
            int i=dx+dz*10+dy*100;String first=values[i];boolean same=true;
            for(int corner=1;corner<8;corner++)
                same&=Objects.equals(first,values[i+(corner>>2&1)+(corner&1)*10+(corner>>1&1)*100]);
            uniform[i]=same;mixed|=!same;
        }
        zoom=mixed?new BiomeZoomSampler(seed,x,y,z,10):null;
    }
    int index(int bx,int by,int bz){
        int dx=((bx-2)>>2)-x,dy=((by-2)>>2)-y,dz=((bz-2)>>2)-z;
        if(dx<0||dx>=9||dy<0||dy>=9||dz<0||dz>=9)throw new IllegalArgumentException("Biome sample outside neighborhood");
        int i=dx+dz*10+dy*100;
        // All eight possible vanilla results name the same biome, including an unknown sample.
        return uniform[i]?i:zoom.index(bx,by,bz);
    }
    String biome(int index){return values[index];}
}
