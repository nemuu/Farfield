package dev.farfield.client.facts;

import java.io.*;
import java.nio.file.*;
import java.util.List;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

/** Bounded exit handoff for accepted sources. Rebuildable formats and existing facts are untouched. */
public final class NativeCaptureJournal {
    private static final int LEGACY_MAGIC=0x46464e31,MAGIC=0x46464e32;
    private static final long LIMIT=64L*1024*1024;
    private final Path file;
    // Keep the discovery path stable; the header distinguishes legacy repeated strings from palette records.
    public NativeCaptureJournal(Path worldRoot){file=worldRoot.resolve("native-intake-v1.gz");}
    public boolean exists(){return Files.exists(file,LinkOption.NOFOLLOW_LINKS);}
    @FunctionalInterface public interface Revisions {long revision(dev.farfield.lod.hierarchy.LodNodeKey key)throws IOException;}
    public void write(List<NativeSectionSnapshot> cores,Revisions revisions)throws IOException{
        if(cores.isEmpty()){clear();return;}
        long bytes=0;for(var core:cores)bytes=Math.addExact(bytes,core.estimatedBytes());
        if(bytes>LIMIT||cores.size()>131072)throw new IOException("Native journal exceeds ownership bound");
        if(Files.exists(file,LinkOption.NOFOLLOW_LINKS)&&!Files.isRegularFile(file,LinkOption.NOFOLLOW_LINKS))throw new IOException("Unsafe native journal");
        Path temp=file.resolveSibling("native-intake-v1-"+java.util.UUID.randomUUID()+".tmp");
        try{
            try(var out=new DataOutputStream(new GZIPOutputStream(Files.newOutputStream(temp,StandardOpenOption.CREATE_NEW)))){
                out.writeInt(MAGIC);out.writeInt(cores.size());for(var core:cores){
                    out.writeLong(revisions.revision(core.key()));
                    var bytesOut=new ByteArrayOutputStream();try(var record=new DataOutputStream(bytesOut)){core.write(record);}
                    byte[] data=bytesOut.toByteArray();if(data.length>2*1024*1024)throw new IOException("Native core exceeds journal bound");out.writeInt(data.length);out.write(data);
                }
            }
            try(var channel=java.nio.channels.FileChannel.open(temp,StandardOpenOption.WRITE)){channel.force(true);}
            Files.move(temp,file,StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING);
        }finally{Files.deleteIfExists(temp);}
    }
    @FunctionalInterface public interface Receiver {void accept(NativeSectionSnapshot core,long factRevision)throws IOException;}
    public void read(Receiver receiver)throws IOException{
        if(!exists())return;
        if(!Files.isRegularFile(file,LinkOption.NOFOLLOW_LINKS)||Files.size(file)>LIMIT)throw new IOException("Invalid native journal file");
        try(var raw=new FilterInputStream(new GZIPInputStream(Files.newInputStream(file))){
            long bytes;
            private void count(int n)throws IOException{if(n>0&&(bytes+=n)>LIMIT*2)throw new IOException("Native journal expansion exceeds bound");}
            @Override public int read()throws IOException{int n=in.read();if(n>=0)count(1);return n;}
            @Override public int read(byte[] b,int off,int len)throws IOException{int n=in.read(b,off,len);count(n);return n;}
        };var in=new DataInputStream(raw)){
            int magic=in.readInt();if(magic!=MAGIC&&magic!=LEGACY_MAGIC)throw new IOException("Unsupported native journal");int count=in.readInt();
            if(count<0||count>131072)throw new IOException("Invalid native journal count");
            long bytes=0;for(int i=0;i<count;i++){
                long factRevision=in.readLong();if(factRevision<0)throw new IOException("Invalid native source revision");
                int length=in.readInt();if(length<1||length>2*1024*1024)throw new IOException("Invalid native record size");
                byte[] data=new byte[length];in.readFully(data);
                try(var record=new DataInputStream(new ByteArrayInputStream(data))){
                    var core=NativeSectionSnapshot.read(record,magic==LEGACY_MAGIC);if(record.read()!=-1)throw new IOException("Trailing native record data");
                    bytes+=core.estimatedBytes();if(bytes>LIMIT)throw new IOException("Native journal exceeds memory bound");receiver.accept(core,factRevision);
                }
            }
            if(in.read()!=-1)throw new IOException("Trailing native journal data");
        }
    }
    public void clear()throws IOException{if(exists()&&!Files.isRegularFile(file,LinkOption.NOFOLLOW_LINKS))throw new IOException("Unsafe native journal");Files.deleteIfExists(file);}
    /** Preserve unreadable evidence while allowing a new native intake. */
    public Path quarantine()throws IOException{
        if(!Files.isRegularFile(file,LinkOption.NOFOLLOW_LINKS))throw new IOException("Unsafe native journal");
        var target=file.resolveSibling("native-intake-unreadable-"+java.util.UUID.randomUUID()+".gz");
        return Files.move(file,target,StandardCopyOption.ATOMIC_MOVE);
    }
}
