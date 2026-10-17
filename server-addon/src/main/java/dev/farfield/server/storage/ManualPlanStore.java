package dev.farfield.server.storage;

import dev.farfield.server.generation.*;
import java.io.*;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.util.*;
import java.util.zip.CRC32C;

/** A small atomic plan checkpoint. Outstanding columns replay after a crash; saved progress never assumes admission completed. */
public final class ManualPlanStore {
    private static final int MAGIC=0x46464d50,VERSION=1,MAX_BYTES=65536;
    public record Saved(ManualGenerationQueue.Snapshot<String> queue,boolean paused,long sequence){}
    private final Path file;private final SourceIdentity identity;private long written=-1;
    public ManualPlanStore(Path file,SourceIdentity identity){this.file=file;this.identity=identity;}
    public synchronized Optional<Saved> load()throws IOException{
        if(!Files.exists(file))return Optional.empty();
        if(Files.size(file)>MAX_BYTES)throw new IOException("Manual checkpoint too large");
        byte[] raw=Files.readAllBytes(file);if(raw.length<12)throw new IOException("Truncated manual checkpoint");
        var crc=new CRC32C();crc.update(raw,0,raw.length-4);
        try(var in=new DataInputStream(new ByteArrayInputStream(raw))){
            if(in.readInt()!=MAGIC||in.readInt()!=VERSION)throw new IOException("Unsupported manual checkpoint");
            var source=new SourceIdentity(uuid(in),uuid(in),in.readLong());
            if(!identity.equals(source))return Optional.empty();
            long sequence=in.readLong();boolean paused=in.readBoolean();
            long total=in.readLong(),completed=in.readLong(),failed=in.readLong(),cancelled=in.readLong(),revision=in.readLong();
            var plans=new ArrayList<ManualGenerationQueue.PlanState<String>>();int count=count(in,16);
            for(int i=0;i<count;i++)plans.add(new ManualGenerationQueue.PlanState<>(dimension(in),new GenerationArea(in.readInt(),in.readInt(),in.readInt()),in.readLong()));
            var pending=columns(in,16);var failures=columns(in,64);
            if(in.readInt()!=(int)crc.getValue()||in.available()!=0||sequence<0)throw new IOException("Invalid manual checkpoint checksum");
            var queue=new ManualGenerationQueue.Snapshot<>(plans,pending,failures,total,completed,failed,cancelled,revision);
            new ManualGenerationQueue<String>(16,16).restore(queue);written=sequence;return Optional.of(new Saved(queue,paused,sequence));
        }catch(IllegalArgumentException|ArithmeticException bad){throw new IOException("Invalid manual checkpoint",bad);}
    }
    public synchronized void save(Saved state)throws IOException{
        if(state.sequence<=written)return; // An older queued write cannot resurrect a cancelled plan.
        new ManualGenerationQueue<String>(16,16).restore(state.queue);
        var buffer=new ByteArrayOutputStream();
        try(var out=new DataOutputStream(buffer)){
            out.writeInt(MAGIC);out.writeInt(VERSION);uuid(out,identity.server());uuid(out,identity.world());out.writeLong(identity.epoch());
            out.writeLong(state.sequence);out.writeBoolean(state.paused);var q=state.queue;
            out.writeLong(q.total());out.writeLong(q.completed());out.writeLong(q.failed());out.writeLong(q.cancelled());out.writeLong(q.revision());
            out.writeInt(q.plans().size());for(var p:q.plans()){out.writeUTF(p.level());out.writeInt(p.area().x());out.writeInt(p.area().z());out.writeInt(p.area().radius());out.writeLong(p.next());}
            columns(out,q.outstanding());columns(out,q.failures());out.flush();var crc=new CRC32C();crc.update(buffer.toByteArray());out.writeInt((int)crc.getValue());
        }
        byte[] bytes=buffer.toByteArray();if(bytes.length>MAX_BYTES)throw new IOException("Manual checkpoint exceeds bound");
        Files.createDirectories(file.getParent());Path temporary=Files.createTempFile(file.getParent(),"manual-",".tmp");
        try{
            Files.write(temporary,bytes,StandardOpenOption.TRUNCATE_EXISTING);
            try(var channel=FileChannel.open(temporary,StandardOpenOption.WRITE)){channel.force(true);}
            Files.move(temporary,file,StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING);written=state.sequence;
        }finally{Files.deleteIfExists(temporary);}
    }
    private static UUID uuid(DataInputStream in)throws IOException{return new UUID(in.readLong(),in.readLong());}
    private static void uuid(DataOutputStream out,UUID id)throws IOException{out.writeLong(id.getMostSignificantBits());out.writeLong(id.getLeastSignificantBits());}
    private static int count(DataInputStream in,int maximum)throws IOException{int n=in.readInt();if(n<0||n>maximum)throw new IOException("Invalid checkpoint count");return n;}
    private static String dimension(DataInputStream in)throws IOException{String value=in.readUTF();if(value.length()>256||!value.matches("[a-z0-9_.-]+:[a-z0-9_./-]+"))throw new IOException("Invalid dimension");return value;}
    private static List<ManualGenerationQueue.Column<String>> columns(DataInputStream in,int maximum)throws IOException{
        var result=new ArrayList<ManualGenerationQueue.Column<String>>();for(int i=0,n=count(in,maximum);i<n;i++)result.add(new ManualGenerationQueue.Column<>(dimension(in),in.readInt(),in.readInt()));return result;
    }
    private static void columns(DataOutputStream out,List<ManualGenerationQueue.Column<String>> values)throws IOException{
        out.writeInt(values.size());for(var c:values){out.writeUTF(c.level());out.writeInt(c.x());out.writeInt(c.z());}
    }
}
