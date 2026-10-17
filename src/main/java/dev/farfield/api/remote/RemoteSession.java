package dev.farfield.api.remote;

import java.util.Objects;
import java.util.UUID;

/** Ephemeral capability returned by the active client; never persist or reuse across connections. */
public record RemoteSession(UUID token, RemoteWorldIdentity identity) {
    public RemoteSession { Objects.requireNonNull(token); Objects.requireNonNull(identity); }
}
