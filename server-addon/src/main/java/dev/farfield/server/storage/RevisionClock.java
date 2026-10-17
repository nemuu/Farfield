package dev.farfield.server.storage;

import dev.farfield.server.protocol.VersionedColumn;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.*;

/** Durable reservations outside the world save prevent revision reuse after a world rollback. Single I/O owner. */
public final class RevisionClock {
    private final Path file;
    private final long bootFloor;
    private long next,limit;
    public RevisionClock(Path config,SourceIdentity identity)throws IOException{
        file=config.resolve("farfield-revisions").resolve(identity.world()+"-"+identity.epoch()+".txt");
        try{next=Files.exists(file)?Long.parseLong(Files.readString(file).trim()):1;}
        catch(NumberFormatException bad){throw new IOException("Invalid revision clock",bad);}
        if(next<1||next>VersionedColumn.MAX_REVISION-1024)throw new IOException("Revision clock exhausted/corrupt");
        limit=next;
        bootFloor=next;
    }
    public long bootFloor(){return bootFloor;}
    public synchronized long next()throws IOException{
        if(next==limit){
            long reserved=Math.addExact(next,1024);if(reserved>VersionedColumn.MAX_REVISION)throw new IOException("Revision clock exhausted");
            Files.createDirectories(file.getParent());Path tmp=Files.createTempFile(file.getParent(),"revision-",".tmp");
            try{
                Files.writeString(tmp,""+reserved,StandardOpenOption.TRUNCATE_EXISTING);
                try(var channel=FileChannel.open(tmp,StandardOpenOption.WRITE)){channel.force(true);}
                Files.move(tmp,file,StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING);limit=reserved;
            }finally{Files.deleteIfExists(tmp);}
        }
        return next++;
    }
}
