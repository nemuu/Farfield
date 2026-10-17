package dev.farfield.api.remote;

import dev.farfield.lod.hierarchy.LodNodeKey;
import java.util.Map;

/** COMMITTED means a synchronous facts WAL commit, not that the renderer has displayed the data. */
public record RemoteCommitResult(Status status, Map<LodNodeKey, SectionStatus> sections) {
    public enum Status { COMMITTED, RETRY, STALE_SESSION, LOCAL_PRIORITY, UNAVAILABLE }
    public enum SectionStatus { STORED, DUPLICATE, STALE }
    public RemoteCommitResult { sections = Map.copyOf(sections); }
    public static RemoteCommitResult of(Status status) { return new RemoteCommitResult(status, Map.of()); }
}
