package dev.farfield.lod.facts;

import dev.farfield.client.cache.CacheWriterLease;
import java.io.IOException;
import java.nio.file.*;

/** Offline recovery utility: requires the world to be closed and a new destination. */
public final class FactsExport {
    private FactsExport(){}
    public static void main(String[] args)throws Exception{
        if(args.length!=4)throw new IllegalArgumentException("Usage: FactsExport <generation-root> <new-destination> <min-y> <height>");
        Path source=Path.of(args[0]);
        if(!Files.isDirectory(source.resolve("world-db-v2"),LinkOption.NOFOLLOW_LINKS)
                &&!Files.isDirectory(source.resolve("world-db-v1"),LinkOption.NOFOLLOW_LINKS))
            throw new IOException("No existing facts database in generation: "+source);
        try(var lease=CacheWriterLease.acquire(source);
                var facts=new WorldFactsStorage(source,Integer.parseInt(args[2]),Integer.parseInt(args[3]))){
            System.out.println("Verified legacy sections: "+facts.exportLegacy(Path.of(args[1])));
        }
    }
}
