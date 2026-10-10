package dev.farfield.lod.facts;

import dev.farfield.lod.hierarchy.LodNodeKey;
import java.io.BufferedOutputStream;
import java.io.DataInput;
import java.io.DataOutput;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.Objects;

/** Resource-independent source observations. All coordinates passed to sample accessors are section-local. */
public final class WorldSectionFacts {
    public static final int SECTION_SIZE=16, HALO=8, EXTENT=SECTION_SIZE+HALO*2;
    public static final int SAMPLE_COUNT=EXTENT*EXTENT*EXTENT;
    public static final int UNKNOWN=-1, MAX_PALETTE_ENTRIES=SAMPLE_COUNT;
    public static final int MAX_STRING_BYTES=4096, MAX_PALETTE_BYTES=2*1024*1024;
    private final LodNodeKey key;
    private final int dimensionMinY,dimensionHeight;
    private final boolean hasSky;
    private final String[] blockStates,biomes;
    private final int[] blockIds,biomeIds;
    private final byte[] blockLight,skyLight;
    private volatile String contentHash;

    public WorldSectionFacts(LodNodeKey key,int dimensionMinY,int dimensionHeight,boolean hasSky,
                             String[] blockStates,int[] blockIds,String[] biomes,int[] biomeIds,
                             byte[] blockLight,byte[] skyLight) {
        this.key=Objects.requireNonNull(key);
        validateDimension(dimensionMinY,dimensionHeight);
        if(key.level()!=0 || key.originBlockY()<dimensionMinY
                || (long)key.originBlockY()+SECTION_SIZE>(long)dimensionMinY+dimensionHeight)
            throw new IllegalArgumentException("Facts must name an L0 section inside the dimension");
        this.dimensionMinY=dimensionMinY;this.dimensionHeight=dimensionHeight;this.hasSky=hasSky;
        this.blockStates=validatedPalette(blockStates,false);this.biomes=validatedPalette(biomes,true);
        this.blockIds=validatedIds(blockIds,this.blockStates.length);this.biomeIds=validatedIds(biomeIds,this.biomes.length);
        this.blockLight=validatedLights(blockLight);this.skyLight=validatedLights(skyLight);
    }
    static void validateDimension(int minY,int height) {
        if(height<16||height>4096||minY%16!=0||height%16!=0
                || (long)minY+height>(long)Integer.MAX_VALUE+1)
            throw new IllegalArgumentException("Unsupported facts dimension bounds");
    }
    private static String[] validatedPalette(String[] values,boolean biome) {
        Objects.requireNonNull(values);if(values.length<1||values.length>MAX_PALETTE_ENTRIES)
            throw new IllegalArgumentException("Invalid facts palette size");
        String[] result=values.clone();long bytes=0;var unique=new HashSet<String>();
        for(String value:result){
            if(value==null||value.isBlank()||!unique.add(value)||value.length()>MAX_STRING_BYTES
                    ||!StandardCharsets.UTF_8.newEncoder().canEncode(value))
                throw new IllegalArgumentException("Invalid facts palette entry");
            for(int i=0;i<value.length();i++)if(Character.isISOControl(value.charAt(i)))
                throw new IllegalArgumentException("Control character in facts key");
            int bracket=value.indexOf('[');String identifier=bracket<0?value:value.substring(0,bracket);
            if(!identifier.matches("[a-z0-9_.-]+:[a-z0-9_./-]+")
                    ||biome&&bracket>=0||bracket>=0&&(!value.endsWith("]")||value.indexOf('[',bracket+1)>=0))
                throw new IllegalArgumentException("Invalid facts registry key");
            int size=value.getBytes(StandardCharsets.UTF_8).length;bytes+=size;
            if(size>MAX_STRING_BYTES||bytes>MAX_PALETTE_BYTES)throw new IllegalArgumentException("Facts palette byte limit exceeded");
        }
        return result;
    }
    private static int[] validatedIds(int[] values,int size){
        Objects.requireNonNull(values);if(values.length!=SAMPLE_COUNT)throw new IllegalArgumentException("Incorrect facts sample count");
        int[] copy=values.clone();for(int value:copy)if(value<UNKNOWN||value>=size)throw new IllegalArgumentException("Invalid facts palette index");return copy;
    }
    private static byte[] validatedLights(byte[] values){
        Objects.requireNonNull(values);if(values.length!=SAMPLE_COUNT)throw new IllegalArgumentException("Incorrect facts light count");
        byte[] copy=values.clone();for(byte value:copy)if(value<UNKNOWN||value>15)throw new IllegalArgumentException("Invalid raw light value");return copy;
    }
    public static int index(int x,int y,int z){
        if(x < -HALO||x>=SECTION_SIZE+HALO||y < -HALO||y>=SECTION_SIZE+HALO||z < -HALO||z>=SECTION_SIZE+HALO)
            throw new IndexOutOfBoundsException("Facts sample is outside its captured halo");
        return x+HALO+(z+HALO)*EXTENT+(y+HALO)*EXTENT*EXTENT;
    }
    public LodNodeKey key(){return key;}
    public int dimensionMinY(){return dimensionMinY;}
    public int dimensionHeight(){return dimensionHeight;}
    public boolean hasSky(){return hasSky;}
    public String[] blockStates(){return blockStates.clone();}
    public int[] blockIds(){return blockIds.clone();}
    public String[] biomes(){return biomes.clone();}
    public int[] biomeIds(){return biomeIds.clone();}
    public byte[] blockLight(){return blockLight.clone();}
    public byte[] skyLight(){return skyLight.clone();}
    public boolean known(int x,int y,int z){return blockIds[index(x,y,z)]!=UNKNOWN;}
    public String blockStateAt(int x,int y,int z){int id=blockIds[index(x,y,z)];return id==UNKNOWN?null:blockStates[id];}
    public String biomeAt(int x,int y,int z){int id=biomeIds[index(x,y,z)];return id==UNKNOWN?null:biomes[id];}
    public int blockLightAt(int x,int y,int z){return blockLight[index(x,y,z)];}
    public int skyLightAt(int x,int y,int z){return skyLight[index(x,y,z)];}
    /** The immutable snapshot is cheap to publish; storage computes its identity on first use. */
    public String contentHash(){
        String value=contentHash;
        if(value==null)synchronized(this){
            value=contentHash;
            if(value==null)contentHash=value=hash();
        }
        return value;
    }
    public long estimatedBytes(){
        long bytes=512L+SAMPLE_COUNT*10L;
        for(String[] palette:new String[][]{blockStates,biomes}){bytes+=24L+palette.length*8L;for(String value:palette)bytes+=64L+value.length()*2L;}
        return bytes;
    }
    private String hash(){
        try{
            var digest=MessageDigest.getInstance("SHA-256");
            try(var output=new DataOutputStream(new BufferedOutputStream(
                    new DigestOutputStream(OutputStream.nullOutputStream(),digest),8192))){writeTo(output);}
            return HexFormat.of().formatHex(digest.digest());
        }catch(NoSuchAlgorithmException|IOException impossible){throw new IllegalStateException(impossible);}
    }
    /** Streaming compact hash input: no full serialized snapshot is materialized by hash(). */
    void writeTo(DataOutput out)throws IOException{
        writeHeader(out);writePalette(out,blockStates);writePalette(out,biomes);writeSamples(out);
    }
    @FunctionalInterface interface MappingWriter { int id(boolean biome,String value)throws IOException; }
    @FunctionalInterface interface MappingReader { String value(boolean biome,int id)throws IOException; }
    void writeMapped(DataOutput out,MappingWriter mappings)throws IOException{
        writeHeader(out);writeMappedPalette(out,blockStates,false,mappings);writeMappedPalette(out,biomes,true,mappings);writeSamples(out);
    }
    private void writeHeader(DataOutput out)throws IOException{
        out.writeInt(key.x());out.writeInt(key.y());out.writeInt(key.z());out.writeInt(dimensionMinY);out.writeInt(dimensionHeight);
        out.writeBoolean(hasSky);out.writeByte(HALO);
    }
    private void writeSamples(DataOutput out)throws IOException{
        writeIds(out,blockIds,blockStates.length);writeIds(out,biomeIds,biomes.length);
        writeLights(out,blockLight);writeLights(out,skyLight);
    }
    private static void writePalette(DataOutput out,String[] palette)throws IOException{
        writeVarInt(out,palette.length);for(String entry:palette){byte[] bytes=entry.getBytes(StandardCharsets.UTF_8);writeVarInt(out,bytes.length);out.write(bytes);}
    }
    static WorldSectionFacts readFrom(DataInput in)throws IOException{
        return read(in,null);
    }
    static WorldSectionFacts readMapped(DataInput in,MappingReader mappings)throws IOException{return read(in,Objects.requireNonNull(mappings));}
    private static WorldSectionFacts read(DataInput in,MappingReader mappings)throws IOException{
        var key=new LodNodeKey(0,in.readInt(),in.readInt(),in.readInt());int minY=in.readInt(),height=in.readInt();
        int sky=in.readUnsignedByte(),halo=in.readUnsignedByte();if(sky>1||halo!=HALO)throw new IOException("Unsupported facts sampling layout");
        String[] states=mappings==null?readPalette(in):readMappedPalette(in,false,mappings);
        String[] biomes=mappings==null?readPalette(in):readMappedPalette(in,true,mappings);
        int[] ids=readIds(in,states.length),biomeIds=readIds(in,biomes.length);
        byte[] blockLight=readLights(in),skyLight=readLights(in);
        return new WorldSectionFacts(key,minY,height,sky==1,states,ids,biomes,biomeIds,blockLight,skyLight);
    }
    private static String[] readPalette(DataInput in)throws IOException{
        int count=paletteCount(in);
        String[] values=new String[count];long total=0;
        for(int i=0;i<count;i++){
            int size=readVarInt(in);total+=size;if(size<1||size>MAX_STRING_BYTES||total>MAX_PALETTE_BYTES)throw new IOException("Facts palette exceeds byte limit");
            byte[] bytes=new byte[size];in.readFully(bytes);
            try{values[i]=StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString();}
            catch(CharacterCodingException invalid){throw new IOException("Invalid facts UTF-8",invalid);}
        }
        return values;
    }
    private static void writeMappedPalette(DataOutput out,String[] values,boolean biome,MappingWriter mappings)throws IOException{
        writeVarInt(out,values.length);for(String value:values){int id=mappings.id(biome,value);if(id<1)throw new IOException("Invalid global mapping ID");writeVarInt(out,id);}
    }
    private static String[] readMappedPalette(DataInput in,boolean biome,MappingReader mappings)throws IOException{
        String[] values=new String[paletteCount(in)];long bytes=0;
        for(int i=0;i<values.length;i++){
            int id=readVarInt(in);if(id<1)throw new IOException("Invalid global mapping ID");values[i]=mappings.value(biome,id);
            if(values[i]==null)throw new IOException("Missing global mapping "+id);bytes+=values[i].getBytes(StandardCharsets.UTF_8).length;
            if(bytes>MAX_PALETTE_BYTES)throw new IOException("Facts palette byte limit exceeded");
        }
        return values;
    }
    private static int paletteCount(DataInput in)throws IOException{int count=readVarInt(in);if(count<1||count>MAX_PALETTE_ENTRIES)throw new IOException("Invalid facts palette size");return count;}
    private static void writeIds(DataOutput out,int[] ids,int paletteSize)throws IOException{
        int bits=32-Integer.numberOfLeadingZeros(paletteSize);out.writeByte(bits);
        long buffer=0;int available=0;
        for(int id:ids){buffer|=(long)(id+1)<<available;available+=bits;
            while(available>=8){out.writeByte((int)buffer);buffer>>>=8;available-=8;}}
        if(available!=0)out.writeByte((int)buffer);
    }
    private static int[] readIds(DataInput in,int paletteSize)throws IOException{
        int bits=in.readUnsignedByte();if(bits!=32-Integer.numberOfLeadingZeros(paletteSize))throw new IOException("Invalid facts palette bit width");
        int[] result=new int[SAMPLE_COUNT];int available=0,mask=(1<<bits)-1;long buffer=0;
        for(int i=0;i<result.length;i++){
            while(available<bits){buffer|=(long)in.readUnsignedByte()<<available;available+=8;}
            int id=(int)buffer&mask;if(id>paletteSize)throw new IOException("Facts palette index out of bounds");result[i]=id-1;buffer>>>=bits;available-=bits;
        }
        if(buffer!=0)throw new IOException("Nonzero palette padding");return result;
    }
    /** Unknown needs a separate bitmap: nibble 0 must remain distinguishable from absent light. */
    private static void writeLights(DataOutput out,byte[] values)throws IOException{
        for(int base=0;base<values.length;base+=8){int known=0;for(int bit=0;bit<8;bit++)if(values[base+bit]!=UNKNOWN)known|=1<<bit;out.writeByte(known);}
        for(int base=0;base<values.length;base+=2)out.writeByte(Math.max(0,values[base])|Math.max(0,values[base+1])<<4);
    }
    private static byte[] readLights(DataInput in)throws IOException{
        byte[] known=new byte[SAMPLE_COUNT/8],values=new byte[SAMPLE_COUNT];in.readFully(known);
        for(int base=0;base<values.length;base+=2){int packed=in.readUnsignedByte();
            for(int offset=0;offset<2;offset++){int i=base+offset,value=(packed>>>(offset*4))&15;boolean present=(known[i>>>3]&(1<<(i&7)))!=0;
                if(!present&&value!=0)throw new IOException("Nonzero unknown light nibble");values[i]=(byte)(present?value:UNKNOWN);}}
        return values;
    }
    private static void writeVarInt(DataOutput out,int value)throws IOException{
        if(value<0)throw new IOException("Negative unsigned value");while((value&~127)!=0){out.writeByte((value&127)|128);value>>>=7;}out.writeByte(value);
    }
    private static int readVarInt(DataInput in)throws IOException{
        int result=0;for(int shift=0;shift<35;shift+=7){int part=in.readUnsignedByte();
            if(shift==28&&(part&0xf8)!=0)throw new IOException("Facts varint overflow");result|=(part&127)<<shift;
            if((part&128)==0){if(shift>0&&part==0)throw new IOException("Noncanonical facts varint");return result;}}
        throw new IOException("Facts varint overflow");
    }
}
