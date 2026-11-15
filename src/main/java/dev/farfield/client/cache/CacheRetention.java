package dev.farfield.client.cache;

import java.io.IOException;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.*;

/** Reclaims only recognized, inactive FarField namespaces; active worlds are never evicted. */
public final class CacheRetention {
    public record Result(long bytes,long reclaimedBytes,int reclaimedNamespaces,boolean overBudget){}
    public record Entry(String identity,String generation,long bytes,long accessed,boolean inUse){}
    private record Candidate(Path directory,long bytes,long accessed){}
    private CacheRetention(){}

    /** Intended for a UI worker: enumerate recognized generations without opening a database. */
    public static List<Entry> list(Path cacheRoot)throws IOException{
        Path root=CachePaths.unlinked(cacheRoot).resolve(NamespaceGenerations.IDENTITY_NAMESPACE);
        CachePaths.unlinked(root);
        if(!Files.isDirectory(root,LinkOption.NOFOLLOW_LINKS))return List.of();
        var result=new ArrayList<Entry>();
        for(Path identity:children(root,"[0-9a-f]{64}"))
            for(Path generation:children(identity,"generation-[0-9a-fA-F-]{36}")){
                long bytes=size(generation);
                Path access=generation.resolve(CacheWriterLease.ACCESS_FILE);
                long accessed=Files.getLastModifiedTime(Files.exists(access,LinkOption.NOFOLLOW_LINKS)?access:generation,
                        LinkOption.NOFOLLOW_LINKS).toMillis();
                boolean inUse;
                try(var lease=CacheWriterLease.tryAcquire(generation)){inUse=lease==null;}
                result.add(new Entry(identity.getFileName().toString(),generation.getFileName().toString(),
                        bytes,accessed,inUse));
            }
        result.sort(Comparator.comparingLong(Entry::accessed).reversed());
        return List.copyOf(result);
    }

    /** Removes only recognized payloads, never a pointer or lock. A busy generation is untouched. */
    public static long reclaim(Path cacheRoot,String identity,String generation)throws IOException{
        if(identity==null||!identity.matches("[0-9a-f]{64}")||generation==null
                ||!generation.matches("generation-[0-9a-fA-F-]{36}"))throw new IllegalArgumentException("Invalid cache generation");
        Path root=CachePaths.unlinked(cacheRoot).resolve(NamespaceGenerations.IDENTITY_NAMESPACE);
        CachePaths.unlinked(root);
        Path target=root.resolve(identity).resolve(generation).toAbsolutePath().normalize();
        if(!Files.isDirectory(target,LinkOption.NOFOLLOW_LINKS)||!safeAncestors(root,target))return 0;
        try(var lease=CacheWriterLease.tryAcquire(target)){
            if(lease==null)throw new IOException("Cache generation is in use");
            long before=size(target);
            deleteRecognized(root,target);
            return Math.max(0,before-size(target));
        }
    }

    public static Result maintain(Path cacheRoot,long budgetBytes,long retentionMillis)throws IOException{
        if(budgetBytes<1||retentionMillis<0)throw new IllegalArgumentException("Invalid cache retention policy");
        Path root=CachePaths.unlinked(cacheRoot).resolve(NamespaceGenerations.IDENTITY_NAMESPACE);
        CachePaths.unlinked(root);
        if(!Files.isDirectory(root,LinkOption.NOFOLLOW_LINKS))return new Result(0,0,0,false);
        long total=0;var candidates=new ArrayList<Candidate>();
        // Facts are shared by every resource cache in a generation. Account and protect them together.
        for(Path identity:children(root,"[0-9a-f]{64}"))
            for(Path generation:children(identity,"generation-[0-9a-fA-F-]{36}")){
                long bytes=size(generation);total=Math.addExact(total,bytes);
                Path access=generation.resolve(CacheWriterLease.ACCESS_FILE);
                long accessed=Files.getLastModifiedTime(Files.exists(access,LinkOption.NOFOLLOW_LINKS)?access:generation,LinkOption.NOFOLLOW_LINKS).toMillis();
                candidates.add(new Candidate(generation,bytes,accessed));
            }
        candidates.sort(Comparator.comparingLong(Candidate::accessed));
        long now=System.currentTimeMillis(),reclaimed=0;int count=0;
        for(var candidate:candidates){
            if(Thread.currentThread().isInterrupted())break;
            if(Files.exists(candidate.directory.resolve("facts-v2-migration.protected"),LinkOption.NOFOLLOW_LINKS)
                    ||Files.exists(candidate.directory.resolve("facts-core-migration.protected"),LinkOption.NOFOLLOW_LINKS))continue;
            if(total<=budgetBytes&&now-candidate.accessed<retentionMillis)continue;
            // Every candidate was discovered under root without traversing links. Recheck before mutation.
            Path target=candidate.directory.toAbsolutePath().normalize();
            if(!target.startsWith(root)||target.equals(root)||!safeAncestors(root,target))continue;
            try(var lease=CacheWriterLease.tryAcquire(target)){
                if(lease==null)continue;
                // A session may have acquired/released its lease between enumeration and this lock.
                Path access=target.resolve(CacheWriterLease.ACCESS_FILE);
                if(Files.exists(access,LinkOption.NOFOLLOW_LINKS)&&Files.getLastModifiedTime(access,LinkOption.NOFOLLOW_LINKS).toMillis()>candidate.accessed)continue;
                long before=size(target);
                deleteRecognized(root,target);
                long removed=Math.max(0,before-size(target));total=Math.max(0,total-removed);reclaimed+=removed;if(removed>0)count++;
            }
        }
        return new Result(total,reclaimed,count,total>=budgetBytes);
    }
    private static void deleteRecognized(Path root,Path target)throws IOException{
        try(var entries=Files.newDirectoryStream(target)){
            for(Path entry:entries){
                String name=entry.getFileName().toString();
                if(name.equals("world-db-v1")||name.equals("world-db-v2")||name.equals("world-db-v2-before-core")||name.equals("world-db-v2-ids")||name.equals(dev.farfield.lod.ids.IdSectionStore.DIRECTORY)
                        ||name.matches("core-checkpoint-[0-9a-fA-F-]{36}")||name.matches("w2t-[0-9a-f]{8}")||name.equals("facts-v1"))deleteTree(root,entry);
                else if(name.matches("resources-[A-Za-z0-9_-]{1,160}")&&Files.isDirectory(entry,LinkOption.NOFOLLOW_LINKS)){
                    CachePaths.unlinked(entry);
                    try(var caches=Files.newDirectoryStream(entry)){
                        for(Path cache:caches){
                            String child=cache.getFileName().toString();
                            if(child.matches("derived-[0-9a-fA-F-]{36}")||child.equals("baked-v1")
                                    ||child.equals("baked-v"+dev.farfield.lod.hierarchy.RocksDerivedStorage.BAKER_SCHEMA))deleteTree(root,cache);
                            else if(child.equals("derived-state.bin")&&Files.isRegularFile(cache,LinkOption.NOFOLLOW_LINKS))Files.delete(cache);
                        }
                    }
                }
            }
        }
    }
    private static List<Path> children(Path directory,String pattern)throws IOException{
        var result=new ArrayList<Path>();
        try(var entries=Files.newDirectoryStream(directory)){
            for(Path entry:entries)if(entry.getFileName().toString().matches(pattern)&&Files.isDirectory(entry,LinkOption.NOFOLLOW_LINKS)
                    &&entry.toRealPath().equals(entry.toAbsolutePath().normalize()))result.add(entry);
        }
        return result;
    }
    private static boolean safeAncestors(Path root,Path target)throws IOException{
        Path realRoot=root.toRealPath();
        for(Path path=target;path!=null&&path.startsWith(root);path=path.getParent())
            if(Files.isSymbolicLink(path)||!path.toRealPath().startsWith(realRoot))return false;
        return true;
    }
    private static long size(Path directory)throws IOException{
        long[] bytes={0};Path realRoot=directory.toRealPath();
        Files.walkFileTree(directory,new SimpleFileVisitor<>(){
            @Override public FileVisitResult preVisitDirectory(Path path,BasicFileAttributes attrs)throws IOException{
                if(Thread.currentThread().isInterrupted())throw new IOException("Cache accounting interrupted");
                return path.toRealPath().startsWith(realRoot)?FileVisitResult.CONTINUE:FileVisitResult.SKIP_SUBTREE;
            }
            @Override public FileVisitResult visitFile(Path file,BasicFileAttributes attrs){if(attrs.isRegularFile())bytes[0]+=attrs.size();return FileVisitResult.CONTINUE;}
            @Override public FileVisitResult visitFileFailed(Path file,IOException failure)throws IOException{
                if(failure instanceof NoSuchFileException)return FileVisitResult.CONTINUE;throw failure;
            }
        });return bytes[0];
    }
    private static void deleteTree(Path root,Path target)throws IOException{
        Path checked=target.toAbsolutePath().normalize();
        if(!checked.startsWith(root)||checked.equals(root)||!safeAncestors(root,checked))throw new IOException("Unsafe cache cleanup target");
        Path realRoot=root.toRealPath();
        Files.walkFileTree(checked,new SimpleFileVisitor<>(){
            @Override public FileVisitResult preVisitDirectory(Path directory,BasicFileAttributes attrs)throws IOException{
                CachePaths.unlinked(directory);
                if(!directory.toRealPath().startsWith(realRoot))throw new IOException("Cache cleanup cannot traverse a junction outside its root");
                return FileVisitResult.CONTINUE;
            }
            @Override public FileVisitResult visitFile(Path file,BasicFileAttributes attrs)throws IOException{Files.delete(file);return FileVisitResult.CONTINUE;}
            @Override public FileVisitResult postVisitDirectory(Path directory,IOException failure)throws IOException{
                if(failure!=null)throw failure;Files.delete(directory);return FileVisitResult.CONTINUE;
            }
        });
    }
}
