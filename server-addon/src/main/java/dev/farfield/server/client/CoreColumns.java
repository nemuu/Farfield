package dev.farfield.server.client;

import dev.farfield.client.facts.NativeSectionSnapshot;
import dev.farfield.lod.facts.CapturedNeighborhood;
import dev.farfield.lod.hierarchy.LodNodeKey;
import dev.farfield.server.protocol.NativeColumn;
import java.util.ArrayList;
import java.util.List;

/**
 * One received column as native section snapshots, the same input the client copies from its own loaded chunks.
 * Pure CPU on immutable decoded data; no world, registry or client-thread access.
 */
final class CoreColumns {
    private static final String[] AIR={"minecraft:air"};
    private CoreColumns(){}
    static List<NativeSectionSnapshot> snapshots(NativeColumn column,long zoomSeed){
        int bottom=column.minY>>4,top=(column.minY+column.height)>>4;
        var result=new ArrayList<NativeSectionSnapshot>(top-bottom);
        for(int sy=bottom;sy<top;sy++){
            var section=column.sectionAt(sy);
            CapturedNeighborhood.BlockSection blocks;
            String[] states=section==null?null:section.states();
            if(states==null||states.length==0)blocks=new CapturedNeighborhood.BlockSection(0,AIR,new long[0],null);
            else blocks=new CapturedNeighborhood.BlockSection(section.blockBits(),states,section.blockData(),null);
            var blockLight=light(column,section==null?null:section.blockLight(),sy,false);
            var skyLight=column.sky?light(column,section==null?null:section.skyLight(),sy,true):CapturedNeighborhood.LightSection.constant(0);
            var biomes=new String[64];
            for(int y=0;y<4;y++)for(int z=0;z<4;z++)for(int x=0;x<4;x++)
                biomes[x+z*4+y*16]=column.biome(column.x*4+x,sy*4+y,column.z*4+z);
            result.add(NativeSectionSnapshot.of(new LodNodeKey(0,column.x,sy,column.z),column.minY,column.height,column.sky,zoomSeed,
                    blocks,blockLight,skyLight,biomes));
        }
        return result;
    }
    /** A stored layer as is; a missing one is constant per (x,z) for every local Y (block light 0, sky from above). */
    private static CapturedNeighborhood.LightSection light(NativeColumn column,byte[] layer,int sectionY,boolean sky){
        if(layer!=null){
            int first=layer[0]&15;boolean uniform=(layer[0]>>4&15)==first;
            for(int i=1;i<layer.length&&uniform;i++)uniform=layer[i]==layer[0];
            return uniform?CapturedNeighborhood.LightSection.constant(first):CapturedNeighborhood.LightSection.layer(layer);
        }
        if(!sky)return CapturedNeighborhood.LightSection.constant(0);
        var plane=new byte[128];int first=-1;boolean uniform=true;int y=sectionY*16;
        for(int i=0;i<256;i++){
            int value=column.light(column.x*16+(i&15),y,column.z*16+(i>>4),true);
            if(first<0)first=value;else if(value!=first)uniform=false;
            plane[i>>1]|=(byte)(value<<((i&1)*4));
        }
        return uniform?CapturedNeighborhood.LightSection.constant(first):CapturedNeighborhood.LightSection.column(plane);
    }
}
