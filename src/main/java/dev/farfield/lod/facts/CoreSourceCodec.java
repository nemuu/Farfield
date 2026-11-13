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
    private CoreSourceCodec() {}
    public static final class Encoded {
        private final LodNodeKey key;
        private final int minY,height,rawBytes,crc;
        private final long sourceBytes;
        private final CoreSectionSource source;
        private final byte[] compressed;
        private final String hash;
        private Encoded(CoreSectionSource core,byte[] raw,byte[] compressed){
            key=core.key();minY=core.minY();height=core.height();rawBytes=raw.length;this.compressed=compressed;sourceBytes=core.estimatedBytes();source=core;
            var checksum=new CRC32C();checksum.update(raw);crc=(int)checksum.getValue();hash=CoreSourceCodec.hash(raw);
        }
        public LodNodeKey key(){return key;}
        public int minY(){return minY;}
        public int height(){return height;}
        public String hash(){return hash;}
        public long estimatedBytes(){return 256L+compressed.length;}
        public int storedBytes(){return 28+compressed.length;}
        /** In-memory ownership of the encoded core (diagnostics; not part of the record). */
        public long sourceBytes(){return sourceBytes;}
        public int rawBytes(){return rawBytes;}
        /** The immutable core that was encoded (not part of the record). */
        public CoreSectionSource source(){return source;}
        public int compressedBytes(){return compressed.length;}
        byte[] record(long revision){
            return ByteBuffer.allocate(28+compressed.length).putInt(0x46464642).putInt(VERSION)
                    .putInt(rawBytes).putInt(compressed.length).putInt(crc).putLong(revision).put(compressed).array();
        }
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
