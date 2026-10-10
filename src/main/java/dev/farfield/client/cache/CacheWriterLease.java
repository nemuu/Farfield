package dev.farfield.client.cache;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.*;
import java.nio.file.attribute.FileTime;
import static java.nio.file.StandardOpenOption.*;

/** Exclusive owner of a cache directory. Sessions lock both the shared world generation and derived cache. */
public final class CacheWriterLease implements AutoCloseable {
    public static final String LOCK_FILE="writer.lock", ACCESS_FILE="last-access";
    private final Path directory;
    private final FileChannel channel;
    private final FileLock lock;
    private boolean closed;

    private CacheWriterLease(Path directory,FileChannel channel,FileLock lock){
        this.directory=directory;this.channel=channel;this.lock=lock;
    }
    public static CacheWriterLease acquire(Path directory)throws IOException{
        var lease=tryAcquire(directory);
        if(lease==null)throw new IOException("FarField cache is in use by another session: "+directory);
        try{lease.touch();return lease;}catch(IOException failure){lease.close();throw failure;}
    }
    /** Null means busy, not a damaged cache. The lock inode is never unlinked by cleanup. */
    public static CacheWriterLease tryAcquire(Path directory)throws IOException{
        Path path=CachePaths.unlinked(directory);Files.createDirectories(path);
        if(Files.isSymbolicLink(path)||Files.isSymbolicLink(path.resolve(LOCK_FILE)))throw new IOException("Cache lease cannot follow links");
        var channel=FileChannel.open(path.resolve(LOCK_FILE),CREATE,WRITE,LinkOption.NOFOLLOW_LINKS);
        try{
            FileLock lock;
            try{lock=channel.tryLock();}catch(OverlappingFileLockException busy){channel.close();return null;}
            if(lock==null){channel.close();return null;}
            return new CacheWriterLease(path,channel,lock);
        }catch(IOException|RuntimeException failure){channel.close();throw failure;}
    }
    public void touch()throws IOException{
        Path access=directory.resolve(ACCESS_FILE);
        if(Files.isSymbolicLink(access))throw new IOException("Cache access marker cannot follow links");
        try(var ignored=FileChannel.open(access,CREATE,WRITE,LinkOption.NOFOLLOW_LINKS)){}
        Files.setLastModifiedTime(access,FileTime.fromMillis(System.currentTimeMillis()));
    }
    @Override public void close()throws IOException{
        if(closed)return;closed=true;
        try{lock.release();}finally{channel.close();}
    }
}
