package dev.farfield.api.remote;

import dev.farfield.lod.facts.WorldSectionFacts;
import java.util.*;

/** Immutable, already-decoded neighborhoods. Wire decoding and native-section assembly belong to the bridge. */
public record RemoteFactsBatch(List<Section> sections,boolean deferredRefresh) {
    /** Existing callers and actual terrain edits retain immediate rebuild admission. */
    public RemoteFactsBatch(List<Section> sections){this(sections,false);}
    public static final int MAX_SECTIONS = 16;
    public static final long MAX_BYTES = 16L * 1024 * 1024;
    public RemoteFactsBatch {
        sections = List.copyOf(sections);
        if (sections.isEmpty() || sections.size() > MAX_SECTIONS) throw new IllegalArgumentException("Invalid remote batch size");
        var keys = new HashSet<>(); long bytes = 0;
        for (var section : sections) {
            if (!keys.add(section.facts().key())) throw new IllegalArgumentException("Duplicate remote section");
            bytes = Math.addExact(bytes, section.facts().estimatedBytes());
        }
        if (bytes > MAX_BYTES) throw new IllegalArgumentException("Remote batch exceeds memory budget");
    }
    public long estimatedBytes() { return sections.stream().mapToLong(section -> section.facts().estimatedBytes()).sum(); }
    public record Section(long serverRevision, WorldSectionFacts facts) {
        public Section {
            Objects.requireNonNull(facts);
            if (serverRevision <= 0) throw new IllegalArgumentException("Remote revision must be positive");
        }
    }
}
