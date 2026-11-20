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
    private static final CapturedNeighborhood.BlockSection AIR_BLOCKS=new CapturedNeighborhood.BlockSection(0,AIR,new long[0],null);
    private static final CapturedNeighborhood.BlockSection CAVE_AIR_BLOCKS=new CapturedNeighborhood.BlockSection(0,new String[]{"minecraft:cave_air"},new long[0],null);
    private static final CapturedNeighborhood.BlockSection VOID_AIR_BLOCKS=new CapturedNeighborhood.BlockSection(0,new String[]{"minecraft:void_air"},new long[0],null);
    private static final java.util.concurrent.ConcurrentHashMap<String,CapturedNeighborhood.BlockSection> UNIFORM_BLOCK_CACHE=new java.util.concurrent.ConcurrentHashMap<>();
    private static final CapturedNeighborhood.LightSection[] CONST_LIGHTS=new CapturedNeighborhood.LightSection[16];
    static{for(int i=0;i<16;i++)CONST_LIGHTS[i]=CapturedNeighborhood.LightSection.constant(i);}
    private CoreColumns(){}
    static List<NativeSectionSnapshot> snapshots(NativeColumn column,long zoomSeed){
        int bottom=column.minY>>4,top=(column.minY+column.height)>>4,count=top-bottom;
        var result=new ArrayList<NativeSectionSnapshot>(count);
        CapturedNeighborhood.LightSection[] missingSkyCache=null;
        for(int sy=bottom;sy<top;sy++){
            var section=column.sectionAt(sy);
            CapturedNeighborhood.BlockSection blocks;
            if(section==null)blocks=AIR_BLOCKS;
            else{
                String uniformState=section.uniformState();
                blocks=uniformState!=null?uniformBlocks(uniformState):CapturedNeighborhood.BlockSection.trusted(section.blockBits(),section.statesShared(),section.blockDataShared());
            }
            CapturedNeighborhood.LightSection blockLight=section==null||!section.hasBlockLight()?CONST_LIGHTS[0]:lightLayer(section,false);
            CapturedNeighborhood.LightSection skyLight;
            if(!column.sky)skyLight=CONST_LIGHTS[0];
            else if(section!=null&&section.hasSkyLight())skyLight=lightLayer(section,true);
            else{
                int srcSy=column.skySourceSectionY(sy);
                if(srcSy==Integer.MIN_VALUE)skyLight=CONST_LIGHTS[15];
                else{
                    int slot=srcSy-bottom;
                    if(slot>=0&&slot<=count){
                        if(missingSkyCache==null)missingSkyCache=new CapturedNeighborhood.LightSection[count+1];
                        skyLight=missingSkyCache[slot];
                        if(skyLight==null)missingSkyCache[slot]=skyLight=missingSky(column,sy);
                    }else skyLight=missingSky(column,sy);
                }
            }
            var biomes=new String[64];
            String uniformBiome=section==null?"minecraft:plains":section.uniformBiome();
            if(uniformBiome!=null)java.util.Arrays.fill(biomes,uniformBiome);
            else for(int y=0;y<4;y++)for(int z=0;z<4;z++)for(int x=0;x<4;x++)
                biomes[x+z*4+y*16]=column.biome(column.x*4+x,sy*4+y,column.z*4+z);
            result.add(NativeSectionSnapshot.of(new LodNodeKey(0,column.x,sy,column.z),column.minY,column.height,column.sky,zoomSeed,
                    blocks,blockLight,skyLight,biomes));
        }
        return result;
    }
    private static CapturedNeighborhood.BlockSection uniformBlocks(String state){
        if("minecraft:air".equals(state))return AIR_BLOCKS;
        if("minecraft:cave_air".equals(state))return CAVE_AIR_BLOCKS;
        if("minecraft:void_air".equals(state))return VOID_AIR_BLOCKS;
        var cached=UNIFORM_BLOCK_CACHE.get(state);
        if(cached!=null)return cached;
        var created=CapturedNeighborhood.BlockSection.trusted(0,new String[]{state},new long[0]);
        if(UNIFORM_BLOCK_CACHE.size()<256)UNIFORM_BLOCK_CACHE.putIfAbsent(state,created);
        return created;
    }
    private static CapturedNeighborhood.LightSection lightLayer(NativeColumn.Section section,boolean sky){
        int constant=section.uniformLightValue(sky);
        if(constant>=0)return CONST_LIGHTS[constant];
        return CapturedNeighborhood.LightSection.trustedLayer(sky?section.skyLightShared():section.blockLightShared());
    }
    private static CapturedNeighborhood.LightSection missingSky(NativeColumn column,int sectionY){
        var plane=new byte[128];int first=-1;boolean uniform=true;int y=sectionY*16;
        for(int i=0;i<256;i++){
            int value=column.light(column.x*16+(i&15),y,column.z*16+(i>>4),true);
            if(first<0)first=value;else if(value!=first)uniform=false;
            plane[i>>1]|=(byte)(value<<((i&1)*4));
        }
        return uniform?CONST_LIGHTS[first]:CapturedNeighborhood.LightSection.column(plane);
    }
}
