package dev.farfield.lod.selection;

import java.util.Set;
import java.util.function.BiConsumer;

/** Immutable membership snapshot whose producer can enumerate changes without walking unchanged branches. */
public interface IncrementalSet<K> extends Set<K> {
    void changesFrom(Set<K> previous,BiConsumer<K,Boolean> change);
}
