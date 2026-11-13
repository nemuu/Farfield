package dev.farfield.lod;

import java.util.Objects;

/** Exact color/tint and numeric surface metadata. No registry objects or mutable aliases. */
final class PackedVoxelCells {
    final long[] appearance;
    final int[] metadata;
    PackedVoxelCells(int count){appearance=new long[count];metadata=new int[count];}
    int size(){return metadata.length;}
    int color(int i){return (int)appearance[i];}
    int tint(int i){return (int)(appearance[i]>>>32);}
    int material(int i){return metadata[i]&65535;}
    int light(int i){return (metadata[i]>>>16)&255;}
    int layer(int i){return (metadata[i]>>>24)&3;}
    int occlusion(int i){return metadata[i]>>>26;}
    void set(int i,int color,int material,int tint,int light,int layer,int occlusion){
        if((material&~65535)!=0||layer<0||layer>2||(occlusion&~63)!=0)throw new IllegalArgumentException("Invalid packed voxel metadata");
        appearance[i]=Integer.toUnsignedLong(color)|((long)tint<<32);
        metadata[i]=material|((light&255)<<16)|(layer<<24)|(occlusion<<26);
    }
    /** Already packed words, as set() packs them; the caller has validated the fields. */
    void setPacked(int i,long appearance,int metadata){this.appearance[i]=appearance;this.metadata[i]=metadata;}
    static PackedVoxelCells copy(int count,String[] keys,int[] colors,int[] ids,int[] tints,byte[] lights,byte[] layers,byte[] occlusion,boolean colorOnly){
        Objects.requireNonNull(keys,"materialKeys");Objects.requireNonNull(colors,"colors");
        if(colors.length!=count)throw new IllegalArgumentException("Every voxel channel must match the cell count");
        if(!colorOnly){
            Objects.requireNonNull(ids,"materialIds");Objects.requireNonNull(tints,"tints");
            Objects.requireNonNull(lights,"lights");Objects.requireNonNull(layers,"layers");
            if(ids.length!=count||tints.length!=count||lights.length!=count||layers.length!=count)
                throw new IllegalArgumentException("Every voxel channel must match the cell count");
        }
        if(occlusion!=null&&occlusion.length!=count)throw new IllegalArgumentException("Occlusion channel must match cell count");
        var result=new PackedVoxelCells(count);
        for(int i=0;i<count;i++){
            int id=colorOnly?0:ids[i],layer=colorOnly?0:Byte.toUnsignedInt(layers[i]);
            if(id<0||id>=keys.length)throw new IllegalArgumentException("Invalid voxel material");
            int mask=occlusion==null?(colors[i]!=0&&layer==0?63:0):Byte.toUnsignedInt(occlusion[i]);
            result.set(i,colors[i],id,colorOnly?colors[i]:tints[i],colorOnly?(colors[i]!=0?240:0):Byte.toUnsignedInt(lights[i]),layer,mask);
        }
        return result;
    }
}
