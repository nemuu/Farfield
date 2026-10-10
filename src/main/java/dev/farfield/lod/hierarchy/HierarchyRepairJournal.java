package dev.farfield.lod.hierarchy;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.util.*;
import java.util.zip.CRC32C;
import static java.nio.file.StandardOpenOption.WRITE;

/** Durable set of derived nodes that must be rebuilt after an interrupted hierarchy update. */
final class HierarchyRepairJournal {
    static final int MAX_NODES=65_536;
    private static final int MAGIC=0x4646524a,VERSION=1,HEADER_BYTES=16,ENTRY_BYTES=16;
    static final Comparator<LodNodeKey> ORDER=Comparator.comparingInt(LodNodeKey::level)
            .thenComparingInt(LodNodeKey::x).thenComparingInt(LodNodeKey::y).thenComparingInt(LodNodeKey::z);
    private final Path path;
    private Set<LodNodeKey> dirty;

    HierarchyRepairJournal(Path directory){path=directory.resolve("hierarchy-repair.bin");}
    Set<LodNodeKey> read()throws IOException{
        if(dirty!=null)return Set.copyOf(dirty);
        byte[] bytes;
        try{
            long size=Files.size(path);
            if(size<HEADER_BYTES||size>HEADER_BYTES+(long)MAX_NODES*ENTRY_BYTES)throw invalid("size");
            bytes=Files.readAllBytes(path);
        }catch(NoSuchFileException missing){dirty=new HashSet<>();return Set.of();}
        if(bytes.length<HEADER_BYTES||bytes.length>HEADER_BYTES+(long)MAX_NODES*ENTRY_BYTES)throw invalid("size");
        ByteBuffer data=ByteBuffer.wrap(bytes);
        if(data.getInt()!=MAGIC||data.getInt()!=VERSION)throw invalid("format");
        int count=data.getInt();
        if(count<0||count>MAX_NODES||bytes.length!=HEADER_BYTES+count*ENTRY_BYTES)throw invalid("count");
        if(ByteBuffer.wrap(bytes,bytes.length-4,4).getInt()!=checksum(bytes,bytes.length-4))throw invalid("checksum");
        var nodes=new HashSet<LodNodeKey>();
        try{
            for(int i=0;i<count;i++){
                var key=new LodNodeKey(data.getInt(),data.getInt(),data.getInt(),data.getInt());
                if(key.level()==0||key.level()>RegionPyramid.MAX_STORED_LEVEL||!nodes.add(key))throw invalid("node");
            }
        }catch(IllegalArgumentException invalid){throw new IOException("Invalid hierarchy repair journal node: "+path,invalid);}
        dirty=nodes;return Set.copyOf(dirty);
    }
    void mark(Collection<LodNodeKey> nodes)throws IOException{
        read();if(dirty.containsAll(nodes))return;
        var next=new HashSet<>(dirty);next.addAll(nodes);publish(next);
    }
    void complete(Collection<LodNodeKey> nodes)throws IOException{
        read();if(Collections.disjoint(dirty,nodes))return;
        var next=new HashSet<>(dirty);next.removeAll(nodes);publish(next);
    }
    private void publish(Set<LodNodeKey> nodes)throws IOException{
        if(nodes.size()>MAX_NODES)throw new IOException("Hierarchy repair journal capacity reached; finish recovery before further writes");
        var ordered=new TreeSet<>(ORDER);ordered.addAll(nodes);
        ByteBuffer data=ByteBuffer.allocate(HEADER_BYTES+nodes.size()*ENTRY_BYTES);
        data.putInt(MAGIC).putInt(VERSION).putInt(nodes.size());
        for(var key:ordered){
            if(key.level()==0||key.level()>RegionPyramid.MAX_STORED_LEVEL)throw new IOException("Repair journal only accepts derived nodes");
            data.putInt(key.level()).putInt(key.x()).putInt(key.y()).putInt(key.z());
        }
        data.putInt(checksum(data.array(),data.position()));data.flip();
        Files.createDirectories(path.getParent());Path temporary=Files.createTempFile(path.getParent(),"repair-",".tmp");
        try{
            try(var file=FileChannel.open(temporary,WRITE)){
                while(data.hasRemaining())if(file.write(data)<=0)throw new IOException("Repair journal write made no progress");
                file.force(true);
            }
            Files.move(temporary,path,StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING);
            dirty=new HashSet<>(nodes);
        }finally{Files.deleteIfExists(temporary);}
    }
    private IOException invalid(String field){return new IOException("Invalid hierarchy repair journal "+field+": "+path);}
    private static int checksum(byte[] bytes,int length){var crc=new CRC32C();crc.update(bytes,0,length);return(int)crc.getValue();}
}
