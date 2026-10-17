package dev.farfield.server.client;

import dev.farfield.server.protocol.ColumnCodec;
import dev.farfield.server.protocol.VersionedColumn;
import java.nio.charset.StandardCharsets;

/** Session-local proof only, formed AFTER all nine payloads and world coordinates were validated. */
final class NeighborhoodContent {
    private NeighborhoodContent(){}
    static String fingerprint(VersionedColumn[] validated){
        if(validated.length!=9)throw new IllegalArgumentException("Nine validated columns required");
        var hashes=new StringBuilder(9*64);
        // Fixed z-major order, fixed-width SHA-256; every hash includes terrain, biome,
        // both light arrays, coordinates and dimension geometry, but no server revision.
        for(var column:validated)hashes.append(column.data().hash());
        return ColumnCodec.hash(hashes.toString().getBytes(StandardCharsets.US_ASCII));
    }
}
