package dev.farfield.server.protocol;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.util.*;
import java.util.zip.*;

/** Bounded canonical encoding used for disk and wire. Every allocation is checked before decoding. */
public final class ColumnCodec {
    public static final int MAX_BYTES=8*1024*1024, FRAGMENT_BYTES=60_000;
    public record Encoded(String hash,int rawBytes,byte[] compressed){
        public Encoded { if(hash==null||!hash.matches("[0-9a-f]{64}")||rawBytes<1||rawBytes>MAX_BYTES||compressed.length<1||compressed.length>MAX_BYTES)throw new IllegalArgumentException("Invalid encoded column"); }
        public int wireBytes(){return compressed.length;}
    }
    private ColumnCodec(){}
    public static Encoded encode(NativeColumn column)throws IOException{
        var bytes=new ByteArrayOutputStream();
        try(var out=new DataOutputStream(bytes)){
            out.writeInt(0x46464331);out.writeInt(column.x);out.writeInt(column.z);out.writeInt(column.minY);out.writeInt(column.height);out.writeBoolean(column.sky);
            out.writeInt(column.sections().size());
            for(var entry:new TreeMap<>(column.sections()).entrySet()){
                out.writeInt(entry.getKey());var s=entry.getValue();palette(out,s.states);words(out,s.blocks);palette(out,s.biomes);words(out,s.noise);light(out,s.light);light(out,s.sun);
                if(bytes.size()>MAX_BYTES)throw new IOException("Column exceeds size limit");
            }
        }
        byte[] raw=bytes.toByteArray();var compressed=new ByteArrayOutputStream();
        try(var out=new DeflaterOutputStream(compressed)){out.write(raw);}
        return new Encoded(hash(raw),raw.length,compressed.toByteArray());
    }
    /** The fixed column header, as {@link #decode} reads it. */
    public record Header(int x,int z,int minY,int height,boolean sky){}
    /**
     * {@link #decode}'s size, compression and content-hash checks and its header, without parsing the sections: for
     * callers that only confirm stored or received bytes. Whoever uses the sections still decodes them in full.
     */
    public static Header verify(Encoded encoded)throws IOException{
        byte[] raw=inflate(encoded);
        try(var in=new DataInputStream(new ByteArrayInputStream(raw))){
            if(in.readInt()!=0x46464331)throw new IOException("Unsupported column schema");
            return new Header(in.readInt(),in.readInt(),in.readInt(),in.readInt(),in.readBoolean());
        }
    }
    private static byte[] inflate(Encoded encoded)throws IOException{
        byte[] raw=new byte[encoded.rawBytes()];var inflater=new Inflater();
        try{
            inflater.setInput(encoded.compressed());int offset=0;
            while(offset<raw.length&&!inflater.finished()){
                int n=inflater.inflate(raw,offset,raw.length-offset);if(n==0)break;offset+=n;
            }
            if(offset!=raw.length||!inflater.finished()||inflater.getRemaining()!=0||!hash(raw).equals(encoded.hash()))throw new IOException("Column size/hash/compression mismatch");
        }catch(DataFormatException bad){throw new IOException("Invalid compressed column",bad);}finally{inflater.end();}
        return raw;
    }
    public static NativeColumn decode(Encoded encoded)throws IOException{
        byte[] raw=inflate(encoded);
        try(var in=new DataInputStream(new ByteArrayInputStream(raw))){
            if(in.readInt()!=0x46464331)throw new IOException("Unsupported column schema");
            int x=in.readInt(),z=in.readInt(),minY=in.readInt(),height=in.readInt();boolean sky=in.readBoolean();int count=in.readInt();
            if(count<0||count>258)throw new IOException("Section count exceeds limit");
            var sections=new HashMap<Integer,NativeColumn.Section>();
            for(int i=0;i<count;i++){
                int y=in.readInt();var s=new NativeColumn.Section(palette(in,4096),words(in,1024),palette(in,64),words(in,8),light(in),light(in));
                if(sections.put(y,s)!=null)throw new IOException("Duplicate section");
            }
            if(in.read()!=-1)throw new IOException("Trailing column data");
            return new NativeColumn(x,z,minY,height,sky,sections);
        }catch(IllegalArgumentException bad){throw new IOException("Invalid native column",bad);}
    }
    private static void palette(DataOutputStream out,String[] values)throws IOException{
        out.writeInt(values.length);for(String value:values){byte[] text=value.getBytes(StandardCharsets.UTF_8);out.writeInt(text.length);out.write(text);}
    }
    private static String[] palette(DataInputStream in,int limit)throws IOException{
        int size=in.readInt();if(size<0||size>limit)throw new IOException("Invalid palette length");String[] result=new String[size];
        for(int i=0;i<size;i++){int length=in.readInt();if(length<1||length>4096||length>in.available())throw new IOException("Invalid string length");
            byte[] bytes=in.readNBytes(length);String text=new String(bytes,StandardCharsets.UTF_8);if(!Arrays.equals(bytes,text.getBytes(StandardCharsets.UTF_8)))throw new IOException("Invalid UTF-8");result[i]=text;}
        return result;
    }
    private static void words(DataOutputStream out,long[] values)throws IOException{out.writeInt(values.length);for(long word:values)out.writeLong(word);}
    private static long[] words(DataInputStream in,int limit)throws IOException{int size=in.readInt();if(size<0||size>limit||size*8L>in.available())throw new IOException("Invalid packed length");long[] result=new long[size];for(int i=0;i<size;i++)result[i]=in.readLong();return result;}
    private static void light(DataOutputStream out,byte[] light)throws IOException{out.writeBoolean(light!=null);if(light!=null)out.write(light);}
    private static byte[] light(DataInputStream in)throws IOException{if(!in.readBoolean())return null;byte[] result=in.readNBytes(2048);if(result.length!=2048)throw new EOFException();return result;}
    public static String hash(byte[] bytes){try{return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));}catch(NoSuchAlgorithmException impossible){throw new AssertionError(impossible);}}
}
