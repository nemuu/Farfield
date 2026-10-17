package dev.farfield.server.client;

import dev.farfield.client.facts.*;
import dev.farfield.lod.hierarchy.LodNodeKey;
import dev.farfield.server.protocol.NativeColumn;
import java.util.*;
import java.util.function.Supplier;

/** Exactly nine saved columns, including the complete 8-block fact halo and seeded biome zoom. */
public final class Neighborhood {
    private final int x,z;
    private final NativeColumn[] columns;
    public Neighborhood(int x,int z,List<NativeColumn> columns){
        if(columns.size()!=9)throw new IllegalArgumentException("Nine halo columns required");this.x=x;this.z=z;this.columns=new NativeColumn[9];
        var center=columns.get(0);
        for(var column:columns){int dx=column.x-x+1,dz=column.z-z+1;
            if(dx<0||dx>2||dz<0||dz>2||this.columns[dx+dz*3]!=null||column.minY!=center.minY||column.height!=center.height||column.sky!=center.sky)
                throw new IllegalArgumentException("Mismatched halo columns");this.columns[dx+dz*3]=column;}
        if(columns.stream().mapToLong(NativeColumn::bytes).sum()>64L*1024*1024)throw new IllegalArgumentException("Halo exceeds memory budget");
    }
    public FactsAssembler.Source source(int sectionY,long seed){
        return sources(sectionY,seed).get();
    }
    /** Eight pages share immutable biome samples, but never their mutable palette translations. */
    public Supplier<FactsAssembler.Source> sources(int sectionY,long seed){
        int qx=(x*16-10)>>2,qy=(sectionY*16-10)>>2,qz=(z*16-10)>>2;
        // The supplier is confined to this section's assembly worker. Cached pages need no samples.
        BiomeNeighborhood[] shared=new BiomeNeighborhood[1];
        return ()->{
            if(shared[0]==null)shared[0]=new BiomeNeighborhood(seed,qx,qy,qz,(ax,ay,az)->column(ax>>2,az>>2).biome(ax,ay,az));
            var zoom=shared[0];
            return new FactsAssembler.Source(){
            private final NativeColumn.BlockIds[] blocks=new NativeColumn.BlockIds[9];
            private final int[] biomes=new int[1000];
            private FactsAssembler.Palette blockPalette,biomePalette;
            public String blockState(int bx,int by,int bz){return column(bx>>4,bz>>4).block(bx,by,bz);}
            public String biome(int bx,int by,int bz){return zoom.biome(zoom.index(bx,by,bz));}
            public int light(int bx,int by,int bz,boolean sky){return column(bx>>4,bz>>4).light(bx,by,bz,sky);}
            public int blockId(int bx,int by,int bz,FactsAssembler.Palette palette){
                if(blockPalette!=palette){blockPalette=palette;Arrays.fill(blocks,null);}
                int slot=slot(bx>>4,bz>>4);var ids=blocks[slot];if(ids==null)blocks[slot]=ids=columns[slot].blockIds(palette::id);
                return ids.get(bx,by,bz);
            }
            public int biomeId(int bx,int by,int bz,FactsAssembler.Palette palette){
                if(biomePalette!=palette){biomePalette=palette;Arrays.fill(biomes,-1);}
                int i=zoom.index(bx,by,bz),mapped=biomes[i];
                if(mapped<0)biomes[i]=mapped=palette.id(zoom.biome(i));return mapped;
            }
        };};
    }
    private int slot(int cx,int cz){int dx=cx-x+1,dz=cz-z+1;if(dx<0||dx>2||dz<0||dz>2)throw new IllegalArgumentException("Halo escaped bounds");return dx+dz*3;}
    private NativeColumn column(int cx,int cz){return columns[slot(cx,cz)];}
    /** Unlike max(), a sum changes when any monotonically increasing dependency changes. */
    public static long revision(long[] revisions){
        if(revisions.length!=9)throw new IllegalArgumentException("Nine revisions required");long sum=0;
        for(long value:revisions){if(value<1||value>dev.farfield.server.protocol.VersionedColumn.MAX_REVISION)throw new IllegalArgumentException("Invalid revision");sum=Math.addExact(sum,value);}return sum;
    }
}
