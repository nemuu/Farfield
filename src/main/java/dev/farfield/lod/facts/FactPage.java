package dev.farfield.lod.facts;

import java.io.*;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;

/** Immutable 16-cube on the sampling grid (native section origin minus eight).
 * Eight pages exactly cover a legacy neighborhood; their identities include unknown samples.
 */
public final class FactPage {
    public static final int CELLS=4096;
    private static final ThreadLocal<byte[]> PACKED_IDS=ThreadLocal.withInitial(()->new byte[CELLS*2]);
    private static final ThreadLocal<HashScratch> HASH_SCRATCH=ThreadLocal.withInitial(HashScratch::new);
    private final String[] states,biomes;
    private final char[] blocks,biomeIds;
    private final int[] firstBlockUse,firstBiomeUse;
    private final byte[] blockLight,skyLight;
    private volatile String hash;
    public FactPage(String[] states,int[] blocks,String[] biomes,int[] biomeIds,byte[] blockLight,byte[] skyLight) {
        this.states=WorldSectionFacts.validatedPalette(states,false);
        this.biomes=WorldSectionFacts.validatedPalette(biomes,true);
        this.blocks=ids(blocks,states.length);this.biomeIds=ids(biomeIds,biomes.length);
        firstBlockUse=firstUses(this.blocks,states.length);firstBiomeUse=firstUses(this.biomeIds,biomes.length);
        this.blockLight=lights(blockLight);this.skyLight=lights(skyLight);
    }
    /** Only the decoder owns these checked arrays; no caller can retain a mutable alias. */
    private FactPage(String[] states,char[] blocks,String[] biomes,char[] biomeIds,byte[] blockLight,byte[] skyLight) {
        this.states=WorldSectionFacts.validatedPalette(states,false);
        this.biomes=WorldSectionFacts.validatedPalette(biomes,true);
        this.blocks=blocks;this.biomeIds=biomeIds;this.blockLight=blockLight;this.skyLight=skyLight;
        firstBlockUse=firstUses(blocks,states.length);firstBiomeUse=firstUses(biomeIds,biomes.length);
    }
    private static int[] firstUses(char[] ids,int size){
        int[] first=new int[size];Arrays.fill(first,-1);
        for(int i=0;i<ids.length;i++){int id=ids[i]-1;if(id>=0&&first[id]<0)first[id]=i;}
        return first;
    }
    int firstUse(boolean biome,int id){return (biome?firstBiomeUse:firstBlockUse)[id];}
    private static char[] ids(int[] values,int size) {
        if(values.length!=CELLS)throw new IllegalArgumentException("Invalid fact page samples");
        boolean constant=true;for(int i=0;i<CELLS;i++){
            if(values[i]<-1||values[i]>=size)throw new IllegalArgumentException("Invalid page palette index");
            constant&=values[i]==values[0];
        }
        char[] result=new char[constant?1:CELLS];for(int i=0;i<result.length;i++)result[i]=(char)(values[i]+1);return result;
    }
    private static byte[] lights(byte[] values) {
        if(values.length!=CELLS)throw new IllegalArgumentException("Invalid fact page light");
        boolean constant=true;for(byte v:values){if(v<-1||v>15)throw new IllegalArgumentException("Invalid page light");constant&=v==values[0];}
        return constant?new byte[]{values[0]}:values.clone();
    }
    int blockId(int index){return blocks[blocks.length==1?0:index]-1;}
    int biomeId(int index){return biomeIds[biomeIds.length==1?0:index]-1;}
    String[] states(){return states;}
    String[] biomes(){return biomes;}
    public String blockAt(int index){int id=blockId(index);return id<0?null:states[id];}
    public String biomeAt(int index){int id=biomeId(index);return id<0?null:biomes[id];}
    public int blockLightAt(int index){return blockLight[blockLight.length==1?0:index];}
    public int skyLightAt(int index){return skyLight[skyLight.length==1?0:index];}
    /** Bake-only row: numeric IDs and packed light (NumericFactRegistry.sample).
     * Caller has checked the row bounds. Read all four channels with one page lookup. */
    void copyBakeRow(int from,int count,int[] blockRemap,int[] biomeRemap,long[] output,int offset){
        boolean constantBlock=blocks.length==1,constantBiome=biomeIds.length==1;
        boolean constantBlockLight=blockLight.length==1,constantSkyLight=skyLight.length==1;
        for(int i=0;i<count;i++){
            int at=from+i,block=blocks[constantBlock?0:at]-1,biome=biomeIds[constantBiome?0:at]-1;
            int light=Math.max(0,blockLight[constantBlockLight?0:at])|Math.max(0,skyLight[constantSkyLight?0:at])<<4;
            output[offset+i]=NumericFactRegistry.sample(block<0?-1:blockRemap[block],biome<0?-1:biomeRemap[biome],light);
        }
    }
    long bakeSample(int index,NumericFactRegistry.Binding binding){
        int block=blockId(index),biome=biomeId(index);
        int light=Math.max(0,blockLightAt(index))|Math.max(0,skyLightAt(index))<<4;
        return NumericFactRegistry.sample(block<0?-1:binding.blocks[block],biome<0?-1:binding.biomes[biome],light);
    }
    /** Sixteen consecutive samples occupy an integral number of bytes at every palette width. */
    void packIdRow(boolean biome,int from,int[] remap,int bits,byte[] output,int offset){
        char[] values=biome?biomeIds:blocks;boolean constant=values.length==1;
        long buffer=0;int available=0;
        for(int x=0;x<16;x++){
            int value=values[constant?0:from+x];
            buffer|=(long)(value==0?0:remap[value-1]+1)<<available;available+=bits;
            while(available>=8){output[offset++]=(byte)buffer;buffer>>>=8;available-=8;}
        }
    }
    void packLightRow(boolean sky,int from,byte[] output,int bitmapOffset,int nibbleOffset){
        byte[] values=sky?skyLight:blockLight;
        if(values.length==1){
            int value=values[0];output[bitmapOffset]=output[bitmapOffset+1]=(byte)(value<0?0:255);
            Arrays.fill(output,nibbleOffset,nibbleOffset+8,(byte)(value<0?0:value|value<<4));return;
        }
        for(int half=0;half<2;half++){
            int known=0;
            for(int x=0;x<8;x+=2){
                int a=values[from+half*8+x],b=values[from+half*8+x+1];
                if(a>=0)known|=1<<x;if(b>=0)known|=2<<x;
                output[nibbleOffset+half*4+x/2]=(byte)(Math.max(0,a)|Math.max(0,b)<<4);
            }
            output[bitmapOffset+half]=(byte)known;
        }
    }
    public long estimatedBytes(){
        long bytes=240L+2L*(blocks.length+biomeIds.length)+blockLight.length+skyLight.length+4L*(firstBlockUse.length+firstBiomeUse.length);
        for(var palette:new String[][]{states,biomes}){bytes+=24L+palette.length*8L;for(String s:palette)bytes+=64L+s.length()*2L;}return bytes;
    }
    public String contentHash(){
        String value=hash;if(value==null)synchronized(this){if((value=hash)==null){
            var scratch=HASH_SCRATCH.get();scratch.buffer.clear();scratch.digest.reset();
            try{write(scratch.out,null);scratch.out.flush();hash=value=HexFormat.of().formatHex(scratch.digest.digest());}
            catch(IOException impossible){throw new IllegalStateException(impossible);}
            finally{scratch.buffer.clear();}
        }}return value;
    }
    /** Fixed per-worker scratch; no facts or encoded pages survive the hash call. */
    private static final class HashScratch {
        final MessageDigest digest;final HashBuffer buffer;final DataOutputStream out;
        HashScratch(){
            try{digest=MessageDigest.getInstance("SHA-256");}catch(NoSuchAlgorithmException impossible){throw new IllegalStateException(impossible);}
            buffer=new HashBuffer(new java.security.DigestOutputStream(OutputStream.nullOutputStream(),digest));out=new DataOutputStream(buffer);
        }
    }
    private static final class HashBuffer extends BufferedOutputStream {
        HashBuffer(OutputStream out){super(out,32768);}
        void clear(){count=0;}
    }
    void write(DataOutput out,WorldSectionFacts.MappingWriter mappings)throws IOException {
        if(mappings==null){WorldSectionFacts.writePalette(out,states);WorldSectionFacts.writePalette(out,biomes);}
        else{WorldSectionFacts.writeMappedPalette(out,states,false,mappings);WorldSectionFacts.writeMappedPalette(out,biomes,true,mappings);}
        writeIds(out,blocks);writeIds(out,biomeIds);writeLight(out,blockLight);writeLight(out,skyLight);
    }
    private static void writeIds(DataOutput out,char[] ids)throws IOException{
        out.writeBoolean(ids.length==1);
        if(ids.length==1){out.writeChar(ids[0]);return;}
        byte[] packed=PACKED_IDS.get();
        for(int i=0;i<ids.length;i++){packed[i*2]=(byte)(ids[i]>>>8);packed[i*2+1]=(byte)ids[i];}
        out.write(packed);
    }
    private static void writeLight(DataOutput out,byte[] light)throws IOException{out.writeBoolean(light.length==1);out.write(light);}
    static FactPage read(DataInput in,WorldSectionFacts.MappingReader mappings)throws IOException{
        var states=WorldSectionFacts.readMappedPalette(in,false,mappings);var biomes=WorldSectionFacts.readMappedPalette(in,true,mappings);
        return new FactPage(states,readIds(in,states.length),biomes,readIds(in,biomes.length),readLight(in),readLight(in));
    }
    private static char[] readIds(DataInput in,int paletteSize)throws IOException{
        if(flag(in)){
            int value=in.readUnsignedShort();if(value>paletteSize)throw new IOException("Invalid page palette index");
            return new char[]{(char)value};
        }
        byte[] packed=PACKED_IDS.get();in.readFully(packed);char[] result=new char[CELLS];boolean constant=true;
        for(int i=0;i<CELLS;i++){
            int value=(packed[i*2]&255)<<8|(packed[i*2+1]&255);
            if(value>paletteSize)throw new IOException("Invalid page palette index");
            result[i]=(char)value;constant&=value==result[0];
        }
        return constant?new char[]{result[0]}:result;
    }
    private static byte[] readLight(DataInput in)throws IOException{
        byte[] result=new byte[flag(in)?1:CELLS];in.readFully(result);boolean constant=true;
        for(byte value:result){if(value<-1||value>15)throw new IOException("Invalid page light");constant&=value==result[0];}
        return constant&&result.length>1?new byte[]{result[0]}:result;
    }
    private static boolean flag(DataInput in)throws IOException{int flag=in.readUnsignedByte();if(flag>1)throw new IOException("Invalid page flag");return flag==1;}
}
