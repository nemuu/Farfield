package dev.farfield.client.cache;

import java.io.IOException;
import java.nio.file.*;

/** Cache mutation never traverses a symbolic link or a Windows junction in any ancestor. */
final class CachePaths {
    private CachePaths(){}
    static Path unlinked(Path path)throws IOException{
        Path absolute=path.toAbsolutePath().normalize();
        for(Path ancestor=absolute;ancestor!=null;ancestor=ancestor.getParent()){
            if(!Files.exists(ancestor,LinkOption.NOFOLLOW_LINKS))continue;
            if(Files.isSymbolicLink(ancestor)||!ancestor.toRealPath().equals(ancestor))
                throw new IOException("FarField cache path cannot traverse links: "+ancestor);
        }
        return absolute;
    }
}
