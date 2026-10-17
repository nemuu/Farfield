package dev.farfield.api.remote;

import java.util.Objects;
import java.util.UUID;

/** Protocol-independent identity. A restored/replaced source must advance epoch before serving snapshots. */
public record RemoteWorldIdentity(UUID server, UUID world, long epoch, String dimension,
                                  long biomeZoomSeed, int minY, int height) {
    public RemoteWorldIdentity {
        Objects.requireNonNull(server); Objects.requireNonNull(world); Objects.requireNonNull(dimension);
        if (epoch < 0 || dimension.length() > 256 || !dimension.matches("[a-z0-9_.-]+:[a-z0-9_./-]+")
                || minY % 16 != 0 || height <= 0 || height % 16 != 0 || height > 4096
                || minY < -2048 || (long) minY + height > 4096)
            throw new IllegalArgumentException("Invalid remote world identity");
    }
    public String sourceKey() { return "farfield-remote-v1:" + server + ":" + world + ":" + epoch; }
}
