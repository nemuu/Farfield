package dev.farfield.server.storage;

import dev.farfield.server.generation.*;
import dev.farfield.server.protocol.ColumnCodec;
import java.io.*;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.util.*;
import java.util.zip.CRC32C;

/** v2 single-task checkpoint, with immutable v1 migration evidence and atomic replacement. */
public final class ManualTaskStore {
    private static final int MAGIC=0x46464d54,VERSION=2,MAX_BYTES=65536;
    public record Saved(ManualGenerationTask.State<String> task,boolean paused,long sequence){}
    private final Path file,legacy;private final SourceIdentity identity;private long written=-1;
    public ManualTaskStore(Path file,Path legacy,SourceIdentity identity){this.file=file;this.legacy=legacy;this.identity=identity;}
    public synchronized Optional<Saved> load()throws IOException{
        if(!Files.exists(file)){
            var old=new ManualPlanStore(legacy,identity).load();if(old.isEmpty())return Optional.empty();
            byte[] original=Files.readAllBytes(legacy);String hash=ColumnCodec.hash(original);
            Path backup=legacy.resolveSibling("manual-plans-v1-"+hash+".backup");
            if(Files.exists(backup)){if(!Arrays.equals(original,Files.readAllBytes(backup)))throw new IOException("Migration backup mismatch");}
            else Files.write(backup,original,StandardOpenOption.CREATE_NEW);
            force(backup);
            String report="sourceSha256="+hash+"\npolicy=keep-head; archive-unstarted-plans; preserve-terrain\noldPlans="+old.get().queue().plans()+"\noldTotal="+old.get().queue().total()+"\n";
            Path note=backup.resolveSibling(backup.getFileName()+".txt");if(!Files.exists(note))Files.writeString(note,report,StandardOpenOption.CREATE_NEW);
            force(note);
            var state=new Saved(ManualGenerationTask.migrate(old.get().queue(),old.get().paused()),old.get().paused(),old.get().sequence()+1);save(state);return Optional.of(state);
        }
        if(Files.size(file)>MAX_BYTES)throw new IOException("Manual task checkpoint too large");
        byte[] raw=Files.readAllBytes(file);if(raw.length<64)throw new IOException("Truncated manual task checkpoint");
        var crc=new CRC32C();crc.update(raw,0,raw.length-4);
        // Identity is data covered by the checksum too. Corruption must not look like a
        // valid checkpoint belonging to another source and silently release the task slot.
        if(java.nio.ByteBuffer.wrap(raw,raw.length-4,4).getInt()!=(int)crc.getValue())throw new IOException("Invalid manual task checksum");
        try(var in=new DataInputStream(new ByteArrayInputStream(raw))){
            if(in.readInt()!=MAGIC||in.readInt()!=VERSION)throw new IOException("Unsupported manual task checkpoint");
            var source=new SourceIdentity(uuid(in),uuid(in),in.readLong());if(!identity.equals(source))return Optional.empty();
            long sequence=in.readLong();boolean paused=in.readBoolean();
            ManualGenerationTask.Info<String> info=null;
            if(in.readBoolean())info=new ManualGenerationTask.Info<>(uuid(in),dimension(in),new GenerationArea(in.readInt(),in.readInt(),in.readInt()),in.readBoolean(),in.readLong());
            long total=in.readLong(),completed=in.readLong(),failed=in.readLong(),cancelled=in.readLong(),revision=in.readLong();
            var plans=new ArrayList<ManualGenerationQueue.PlanState<String>>();
            for(int n=count(in,1);n>0;n--)plans.add(new ManualGenerationQueue.PlanState<>(dimension(in),new GenerationArea(in.readInt(),in.readInt(),in.readInt()),in.readLong()));
            var pending=columns(in,16);var failures=columns(in,64);
            if(in.readInt()!=(int)crc.getValue()||in.available()!=0||sequence<0)throw new IOException("Invalid manual task checksum");
            var state=new ManualGenerationTask.State<>(new ManualGenerationQueue.Snapshot<>(plans,pending,failures,total,completed,failed,cancelled,revision),info);
            new ManualGenerationTask<String>().restore(state);written=sequence;return Optional.of(new Saved(state,paused,sequence));
        }catch(IllegalArgumentException|ArithmeticException bad){throw new IOException("Invalid manual task checkpoint",bad);}
    }
    public synchronized void save(Saved state)throws IOException{
        if(state.sequence<0)throw new IOException("Invalid checkpoint sequence");
        if(state.sequence<=written)return;
        new ManualGenerationTask<String>().restore(state.task);
        var bytes=new ByteArrayOutputStream();try(var out=new DataOutputStream(bytes)){
            out.writeInt(MAGIC);out.writeInt(VERSION);uuid(out,identity.server());uuid(out,identity.world());out.writeLong(identity.epoch());out.writeLong(state.sequence);out.writeBoolean(state.paused);
            var info=state.task.info();out.writeBoolean(info!=null);if(info!=null){uuid(out,info.id());out.writeUTF(info.level());out.writeInt(info.area().x());out.writeInt(info.area().z());out.writeInt(info.area().radius());out.writeBoolean(info.paused());out.writeLong(info.verifyThrough());}
            var q=state.task.queue();out.writeLong(q.total());out.writeLong(q.completed());out.writeLong(q.failed());out.writeLong(q.cancelled());out.writeLong(q.revision());
            out.writeInt(q.plans().size());for(var p:q.plans()){out.writeUTF(p.level());out.writeInt(p.area().x());out.writeInt(p.area().z());out.writeInt(p.area().radius());out.writeLong(p.next());}
            columns(out,q.outstanding());columns(out,q.failures());out.flush();var crc=new CRC32C();crc.update(bytes.toByteArray());out.writeInt((int)crc.getValue());
        }
        if(bytes.size()>MAX_BYTES)throw new IOException("Manual task checkpoint exceeds bound");
        Files.createDirectories(file.getParent());Path temp=Files.createTempFile(file.getParent(),"manual-task-",".tmp");
        try{Files.write(temp,bytes.toByteArray(),StandardOpenOption.TRUNCATE_EXISTING);try(var channel=FileChannel.open(temp,StandardOpenOption.WRITE)){channel.force(true);}
            Files.move(temp,file,StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING);written=state.sequence;
        }finally{Files.deleteIfExists(temp);}
    }
    /** Explicit cancellation after failed recovery preserves the unreadable source before replacement. */
    public synchronized void archiveRecoveryFailure()throws IOException{
        for(Path source:List.of(file,legacy))if(Files.exists(source)){
            java.security.MessageDigest digest;
            try{digest=java.security.MessageDigest.getInstance("SHA-256");}catch(java.security.NoSuchAlgorithmException impossible){throw new AssertionError(impossible);}
            try(var input=Files.newInputStream(source)){byte[] block=new byte[8192];for(int n;(n=input.read(block))>=0;)digest.update(block,0,n);}
            Path backup=source.resolveSibling(source.getFileName()+"-recovery-"+HexFormat.of().formatHex(digest.digest())+".backup");
            if(Files.exists(backup)){if(Files.mismatch(source,backup)!=-1)throw new IOException("Recovery backup mismatch");}
            else Files.copy(source,backup);
            force(backup);
        }
    }
    private static void force(Path path)throws IOException{try(var channel=FileChannel.open(path,StandardOpenOption.WRITE)){channel.force(true);}}
    private static UUID uuid(DataInputStream in)throws IOException{return new UUID(in.readLong(),in.readLong());}
    private static void uuid(DataOutputStream out,UUID id)throws IOException{out.writeLong(id.getMostSignificantBits());out.writeLong(id.getLeastSignificantBits());}
    private static int count(DataInputStream in,int maximum)throws IOException{int n=in.readInt();if(n<0||n>maximum)throw new IOException("Invalid task count");return n;}
    private static String dimension(DataInputStream in)throws IOException{String value=in.readUTF();if(value.length()>256||!value.matches("[a-z0-9_.-]+:[a-z0-9_./-]+"))throw new IOException("Invalid dimension");return value;}
    private static List<ManualGenerationQueue.Column<String>> columns(DataInputStream in,int max)throws IOException{var result=new ArrayList<ManualGenerationQueue.Column<String>>();for(int n=count(in,max);n>0;n--)result.add(new ManualGenerationQueue.Column<>(dimension(in),in.readInt(),in.readInt()));return result;}
    private static void columns(DataOutputStream out,List<ManualGenerationQueue.Column<String>> values)throws IOException{out.writeInt(values.size());for(var c:values){out.writeUTF(c.level());out.writeInt(c.x());out.writeInt(c.z());}}
}
