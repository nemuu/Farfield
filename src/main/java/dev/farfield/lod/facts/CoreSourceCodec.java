package dev.farfield.lod.facts;

import com.github.luben.zstd.Zstd;
import dev.farfield.lod.hierarchy.LodNodeKey;
import java.io.*;
import java.nio.ByteBuffer;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.zip.CRC32C;

/** Pure worker-side core encoding. Database revisions are attached by the serial commit owner. */
public final class CoreSourceCodec {
    public static final int VERSION=3,MAX_BYTES=2*1024*1024;
    private static final byte[] EMPTY_BYTES=new byte[0];
    private static final ThreadLocal<DigestState> LITE_DIGEST=ThreadLocal.withInitial(DigestState::new);
    private CoreSourceCodec() {}
    public static final class Encoded {
        private final LodNodeKey key;
        private final int minY,height,rawBytes,crc;
        private final long sourceBytes;
        private final CoreSectionSource source;
        private final byte[] compressed;
        private volatile String hash;
        private final long fastHash63;
        private Encoded(CoreSectionSource core,byte[] raw,byte[] compressed){
            key=core.key();minY=core.minY();height=core.height();rawBytes=raw.length;this.compressed=compressed;sourceBytes=core.estimatedBytes();source=core;
            var checksum=new CRC32C();checksum.update(raw);crc=(int)checksum.getValue();hash=CoreSourceCodec.hash(raw);fastHash63=0L;
        }
        private Encoded(CoreSectionSource core,int rawBytes,String hash,long fastHash63){
            key=core.key();minY=core.minY();height=core.height();this.rawBytes=rawBytes;this.compressed=EMPTY_BYTES;this.sourceBytes=core.estimatedBytes();this.source=core;
            this.crc=0;this.hash=hash;this.fastHash63=fastHash63;
        }
        public LodNodeKey key(){return key;}
        public int minY(){return minY;}
        public int height(){return height;}
        public String hash(){
            String h=hash;
            if(h==null){
                try{h=encodeLite(source).hash();}
                catch(IOException error){throw new UncheckedIOException(error);}
                hash=h;
            }
            return h;
        }
        public long fastHash63(){return fastHash63;}
        public long estimatedBytes(){return 256L+compressed.length;}
        public int storedBytes(){return compressed.length==0?0:28+compressed.length;}
        /** In-memory ownership of the encoded core (diagnostics; not part of the record). */
        public long sourceBytes(){return sourceBytes;}
        public int rawBytes(){return rawBytes;}
        /** The immutable core that was encoded (not part of the record). */
        public CoreSectionSource source(){return source;}
        public int compressedBytes(){return compressed.length;}
        byte[] record(long revision){
            if(compressed.length==0)throw new IllegalStateException("Metadata-only encoded core has no payload");
            return ByteBuffer.allocate(28+compressed.length).putInt(0x46464642).putInt(VERSION)
                    .putInt(rawBytes).putInt(compressed.length).putInt(crc).putLong(revision).put(compressed).array();
        }
    }
    /** Metadata-only encoding (farfield.idFactsLite): computes the exact SHA-256 content hash without Zstd compression or payload allocation. */
    public static Encoded encodeLite(CoreSectionSource core)throws IOException {
        var state=LITE_DIGEST.get();state.begin();
        try{
            core.write(state.out);state.out.flush();
            if(state.count<1||state.count>MAX_BYTES)throw new IOException("Core payload exceeds byte limit");
            return new Encoded(core,state.count,state.finish(),0L);
        }finally{state.digest.reset();}
    }
    /** ID-only encoding: skips SHA-256 serialization on workers and hashes structurally in-memory, computing SHA-256 lazily only if DB metadata exists. */
    public static Encoded encodeIdOnly(CoreSectionSource core){
        return new Encoded(core,1,null,(core.fastContentHash()>>>1)|1L);
    }
    private static final class DigestState extends OutputStream {
        final MessageDigest digest;
        final byte[] buffer=new byte[8192];
        final DataOutputStream out=new DataOutputStream(this);
        int pos,count;
        DigestState(){
            try{digest=MessageDigest.getInstance("SHA-256");}
            catch(NoSuchAlgorithmException impossible){throw new AssertionError(impossible);}
        }
        void begin(){pos=0;count=0;digest.reset();digest.update(new byte[]{'C','O','R','E',3});}
        @Override public void write(int b){if(pos==buffer.length)flushBuffer();buffer[pos++]=(byte)b;count++;}
        @Override public void write(byte[] b,int off,int len){
            count+=len;
            if(len>=buffer.length){flushBuffer();digest.update(b,off,len);return;}
            if(pos+len>buffer.length)flushBuffer();
            System.arraycopy(b,off,buffer,pos,len);pos+=len;
        }
        void flushBuffer(){if(pos>0){digest.update(buffer,0,pos);pos=0;}}
        String finish(){flushBuffer();return HexFormat.of().formatHex(digest.digest());}
    }
    public static Encoded encode(CoreSectionSource core)throws IOException {
        var bytes=new ByteArrayOutputStream();
        try(var out=new DataOutputStream(bytes)){core.write(out);}
        byte[] raw=bytes.toByteArray();if(raw.length<1||raw.length>MAX_BYTES)throw new IOException("Core payload exceeds byte limit");
        byte[] compressed;
        try{compressed=Zstd.compress(raw,1);}catch(RuntimeException|LinkageError error){throw new IOException("Cannot encode core source",error);}
        if(compressed.length<1||compressed.length>MAX_BYTES)throw new IOException("Compressed core exceeds byte limit");
        return new Encoded(core,raw,compressed);
    }
    static CoreSectionSource decode(byte[] raw,String expectedHash)throws IOException {
        if(raw.length<1||raw.length>MAX_BYTES||!hash(raw).equals(expectedHash))throw new IOException("Core content hash mismatch");
        try(var in=new DataInputStream(new dev.farfield.lod.UnsyncByteInput(raw))){
            var core=CoreSectionSource.read(in,false);
            if(in.read()!=-1||core.estimatedBytes()>8L*1024*1024)throw new IOException("Invalid core ownership/length");
            return core;
        }
    }
    private static String hash(byte[] raw){
        try{var digest=MessageDigest.getInstance("SHA-256");digest.update(new byte[]{'C','O','R','E',3});return HexFormat.of().formatHex(digest.digest(raw));}
        catch(NoSuchAlgorithmException impossible){throw new AssertionError(impossible);}
    }
}
