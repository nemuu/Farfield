package dev.farfield.client.cache;

import java.io.IOException;
import java.nio.file.*;
import java.util.Properties;

/** Human-readable UI label kept beside the hash; it never participates in cache identity. */
public final class CacheIdentityLabel {
    private static final String NAME="identity.properties";
    private CacheIdentityLabel(){}

    public static void remember(Path cacheRoot,WorldIdentity identity)throws IOException{
        Path directory=CachePaths.unlinked(cacheRoot).resolve(NamespaceGenerations.IDENTITY_NAMESPACE)
                .resolve(identity.cacheKey());
        CachePaths.unlinked(directory);
        Files.createDirectories(directory);
        Path target=directory.resolve(NAME);
        if(Files.exists(target,LinkOption.NOFOLLOW_LINKS)){
            CachePaths.unlinked(target);
            return;
        }
        var values=new Properties();
        values.setProperty("source",identity.source());
        values.setProperty("dimension",identity.dimension());
        Path temporary=Files.createTempFile(directory,".identity-",".tmp");
        try{
            try(var output=Files.newOutputStream(temporary)){values.store(output,"FarField cache display label");}
            Files.move(temporary,target,StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING);
        }finally{Files.deleteIfExists(temporary);}
    }

    public static String display(Path cacheRoot,String identity)throws IOException{
        if(identity==null||!identity.matches("[0-9a-f]{64}"))throw new IllegalArgumentException("Invalid identity key");
        Path directory=CachePaths.unlinked(cacheRoot).resolve(NamespaceGenerations.IDENTITY_NAMESPACE).resolve(identity);
        CachePaths.unlinked(directory);
        Path target=directory.resolve(NAME);
        if(!Files.isRegularFile(target,LinkOption.NOFOLLOW_LINKS)||Files.size(target)>8192)return identity.substring(0,12);
        var values=new Properties();
        // A stale or partly-written display label cannot hide the rest of the
        // cache catalog. Identity itself always comes from the directory hash.
        try(var input=Files.newInputStream(target,LinkOption.NOFOLLOW_LINKS)){values.load(input);}
        catch(IOException | IllegalArgumentException invalid){return identity.substring(0,12);}
        String source=values.getProperty("source","").replace('\n',' ').replace('\r',' ');
        String dimension=values.getProperty("dimension","").replace('\n',' ').replace('\r',' ');
        if(source.isBlank()||dimension.isBlank())return identity.substring(0,12);
        if(source.startsWith("local:")){
            try{source=Path.of(source.substring(6)).getFileName().toString();}
            catch(InvalidPathException ignored){source=source.substring(6);}
        }
        else if(source.startsWith("server:"))source=source.substring(7);
        int delimiter=dimension.lastIndexOf(':');
        if(delimiter>=0)dimension=dimension.substring(delimiter+1);
        if(source.length()>48)source="…"+source.substring(source.length()-47);
        return source+" / "+dimension;
    }
}
