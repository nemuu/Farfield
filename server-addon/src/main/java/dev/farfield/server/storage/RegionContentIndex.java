package dev.farfield.server.storage;

import java.io.*;
import java.nio.ByteBuffer;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.*;
import java.util.*;
import java.util.function.IntToLongFunction;

/** Worker-owned, bounded content fingerprints. An unrelated chunk save cannot invalidate a subtree. */
public final class RegionContentIndex {
    public static final class ChangedException extends IOException { public ChangedException(){super("Region changed while fingerprinting");} }
    private record FileStamp(long size,java.nio.file.attribute.FileTime time,Object key) {}
    private record External(Path path,FileStamp file) {}
    private static final byte[] ABSENT=new byte[32];
    private static final class Entry {
        FileStamp file;long epoch,change;int[] locations;long[] versions;
        byte[][] tree=new byte[1365][];
        final Map<Integer,External> external=new HashMap<>();
    }
    private final int limit;
    private final LinkedHashMap<Path,Entry> entries=new LinkedHashMap<>(32,.75f,true);
    private final MessageDigest hash;
    private final String[] absent=new String[6];
    private volatile long payloadReads;
    private volatile int size;
    public RegionContentIndex(int limit){
        if(limit<1)throw new IllegalArgumentException();this.limit=limit;
        try{hash=MessageDigest.getInstance("SHA-256");}catch(NoSuchAlgorithmException e){throw new AssertionError(e);}
        byte[] empty=ABSENT;absent[0]=HexFormat.of().formatHex(empty);
        for(int i=1;i<absent.length;i++){hash.reset();for(int n=0;n<4;n++)hash.update(empty);empty=hash.digest();absent[i]=HexFormat.of().formatHex(empty);}
    }
    public String stamp(Path path,int x,int z,int span,long epoch,long change,IntToLongFunction versions)throws IOException {
        if(span<1||span>32||Integer.bitCount(span)!=1||x<0||z<0||x+span>32||z+span>32||x%span!=0||z%span!=0)
            throw new IllegalArgumentException("Aligned region subtree required");
        FileStamp file=attributes(path);
        // Vast ungenerated regions need neither a per-column tree nor cache space.
        if(file==null){entries.remove(path);size=entries.size();return absent[Integer.numberOfTrailingZeros(span)];}
        Entry entry=entries.get(path);
        boolean externalChanged=false;
        if(entry!=null)for(var item:entry.external.values())if(!Objects.equals(item.file,attributes(item.path))){externalChanged=true;break;}
        if(entry==null||entry.epoch!=epoch||entry.change!=change||!Objects.equals(file,entry.file)||externalChanged){
            entry=refresh(path,file,entry,epoch,change,versions,externalChanged);
            entries.put(path,entry);while(entries.size()>limit)entries.pollFirstEntry();size=entries.size();
        }
        int node=0;for(int side=32;side>span;side>>=1){int half=side>>1;node=node*4+1+(x/half&1)+2*(z/half&1);}
        return HexFormat.of().formatHex(entry.tree[node]);
    }
    private Entry refresh(Path path,FileStamp file,Entry old,long epoch,long change,IntToLongFunction versions,boolean externalChanged)throws IOException {
        Entry next=new Entry();next.file=file;next.epoch=epoch;next.change=change;next.locations=new int[1024];next.versions=new long[1024];
        boolean full=old==null||old.epoch!=epoch||externalChanged||old.change==change&&!Objects.equals(old.file,file);
        try(RandomAccessFile input=file==null?null:new RandomAccessFile(path.toFile(),"r")){
            if(input!=null){if(file.size<8192)throw new IOException("Truncated region header");byte[] header=new byte[4096];input.readFully(header);ByteBuffer.wrap(header).asIntBuffer().get(next.locations);}
            for(int slot=0;slot<1024;slot++){
                next.versions[slot]=versions.applyAsLong(slot);int leaf=leaf(slot&31,slot>>5),location=next.locations[slot];
                if(location==0){next.tree[leaf]=ABSENT;continue;}
                boolean reused=!full&&old.locations[slot]==location&&old.versions[slot]==next.versions[slot];
                if(reused){next.tree[leaf]=old.tree[leaf];if(old.external.containsKey(slot))next.external.put(slot,old.external.get(slot));continue;}
                long offset=(long)(location>>>8)*4096;int sectors=location&255;
                if(sectors==0||offset<8192||offset+5>file.size)throw new IOException("Invalid region allocation");
                input.seek(offset);int length=input.readInt(),codec=input.readUnsignedByte();
                if(length<1||length>sectors*4096-4)throw new IOException("Invalid region record length");
                byte[] data;
                if((codec&128)!=0){
                    String[] names=path.getFileName().toString().split("\\.");int rx=Integer.parseInt(names[1]),rz=Integer.parseInt(names[2]);
                    Path external=path.resolveSibling("c."+(rx*32+(slot&31))+"."+(rz*32+(slot>>5))+".mcc");
                    FileStamp ext=attributes(external);if(ext==null||ext.size>8*1024*1024)throw new IOException("Missing or oversized external chunk");
                    data=Files.readAllBytes(external);next.external.put(slot,new External(external,ext));
                }else{data=new byte[length-1];input.readFully(data);}
                hash.reset();hash.update((byte)(codec&127));next.tree[leaf]=hash.digest(data);payloadReads++;
            }
        }catch(IOException invalid){
            // A live region writer can publish its new header while this reader
            // still holds the old file size. Retry that snapshot; stable damage
            // remains an error and must never become a valid content proof.
            if(!Objects.equals(file,attributes(path)))throw new ChangedException();
            throw invalid;
        }
        for(int slot=0;slot<1024;slot++)if(next.versions[slot]!=versions.applyAsLong(slot))throw new ChangedException();
        for(int node=340;node>=0;node--){hash.reset();for(int i=1;i<=4;i++)hash.update(next.tree[node*4+i]);next.tree[node]=hash.digest();}
        if(!Objects.equals(file,attributes(path)))throw new ChangedException();
        for(var external:next.external.values())if(!Objects.equals(external.file,attributes(external.path)))throw new ChangedException();
        return next;
    }
    private static int leaf(int x,int z){int node=0;for(int half=16;half>0;half>>=1)node=node*4+1+(x/half&1)+2*(z/half&1);return node;}
    private static FileStamp attributes(Path path)throws IOException{
        try{var a=Files.readAttributes(path,BasicFileAttributes.class);return new FileStamp(a.size(),a.lastModifiedTime(),a.fileKey());}
        catch(NoSuchFileException missing){return null;}
    }
    public int size(){return size;}
    public long payloadReads(){return payloadReads;}
}
