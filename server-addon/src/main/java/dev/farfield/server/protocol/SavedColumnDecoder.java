package dev.farfield.server.protocol;

import java.io.IOException;
import java.util.*;
import net.minecraft.nbt.CompoundTag;

/** Whitelists only terrain fields from an already completed vanilla save. */
public final class SavedColumnDecoder {
    private SavedColumnDecoder(){}
    /** Older/missing schemas must go through vanilla loading and data fixing before native delivery. */
    public static boolean currentSaved(CompoundTag tag,int x,int z,int version){
        return currentSaved(tag,x,z,version,false);
    }
    public static boolean currentSaved(CompoundTag tag,int x,int z,int version,boolean allowUnlit){
        return tag.getIntOr("DataVersion",-1)==version&&tag.getIntOr("xPos",Integer.MAX_VALUE)==x
                &&tag.getIntOr("zPos",Integer.MAX_VALUE)==z&&tag.getStringOr("Status","").equals("minecraft:full")
                &&(allowUnlit||tag.getBooleanOr("isLightOn",false));
    }
    public static NativeColumn decode(CompoundTag tag,int minY,int height,boolean sky)throws IOException{
        return decode(tag,minY,height,sky,false);
    }
    public static NativeColumn decode(CompoundTag tag,int minY,int height,boolean sky,boolean allowUnlit)throws IOException{
        boolean lit=tag.getBooleanOr("isLightOn",false);
        if(!tag.getStringOr("Status","").equals("minecraft:full")||(!allowUnlit&&!lit))throw new IOException("Incomplete saved source");
        int x=tag.getIntOr("xPos",Integer.MAX_VALUE),z=tag.getIntOr("zPos",Integer.MAX_VALUE);
        var list=tag.getList("sections").orElseThrow(()->new IOException("Missing sections"));
        var result=new HashMap<Integer,NativeColumn.Section>();
        try{
            for(int i=0;i<list.size();i++){
                var section=list.getCompound(i).orElseThrow(()->new IOException("Invalid section"));int y=section.getIntOr("Y",Integer.MAX_VALUE);
                String[] states=new String[0],biomes=new String[0];long[] blocks=new long[0],noise=new long[0];
                var state=section.getCompound("block_states").orElse(null);
                if(state!=null){var palette=state.getList("palette").orElseThrow(()->new IOException("Missing block palette"));states=new String[palette.size()];
                    for(int n=0;n<states.length;n++){
                        var simple=palette.getString(n);
                        states[n]=simple.isPresent()?simple.get():state(palette.getCompound(n).orElseThrow(()->new IOException("Invalid block state")));
                    }
                    blocks=state.getLongArray("data").orElseGet(()->new long[0]);}
                var biome=section.getCompound("biomes").orElse(null);
                if(biome!=null){var palette=biome.getList("palette").orElseThrow(()->new IOException("Missing biome palette"));biomes=new String[palette.size()];
                    for(int n=0;n<biomes.length;n++)biomes[n]=palette.getString(n).orElseThrow(()->new IOException("Invalid biome"));
                    noise=biome.getLongArray("data").orElseGet(()->new long[0]);}
                byte[] blockLight=lit?section.getByteArray("BlockLight").orElse(null):null;
                byte[] skyLight=lit?section.getByteArray("SkyLight").orElse(null):null;
                var value=NativeColumn.Section.validatedOwned(states,blocks,biomes,noise,blockLight,skyLight);
                if(result.put(y,value)!=null)throw new IOException("Duplicate saved section");
            }
            return new NativeColumn(x,z,minY,height,sky,result);
        }catch(IllegalArgumentException bad){throw new IOException("Invalid saved terrain",bad);}
    }
    private static String state(CompoundTag tag)throws IOException{
        String name=tag.getString("id").or(()->tag.getString("Name")).or(()->tag.getString("")).orElseThrow(()->new IOException("Missing block name"));
        var properties=tag.getCompound("properties").or(()->tag.getCompound("Properties")).orElse(null);if(properties==null||properties.isEmpty())return name;
        int size=properties.size();
        if(size==1){
            String k=properties.keySet().iterator().next();
            String v=properties.getString(k).orElseThrow(()->new IOException("Invalid state property"));
            return name+"["+k+"="+v+"]";
        }
        String[] keys=properties.keySet().toArray(String[]::new);
        Arrays.sort(keys);
        var sb=new StringBuilder(name.length()+size*16).append(name).append('[');
        for(int i=0;i<keys.length;i++){
            if(i>0)sb.append(',');
            String k=keys[i];
            sb.append(k).append('=').append(properties.getString(k).orElseThrow(()->new IOException("Invalid state property")));
        }
        return sb.append(']').toString();
    }
}
