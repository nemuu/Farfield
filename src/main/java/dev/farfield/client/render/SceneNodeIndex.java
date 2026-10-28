package dev.farfield.client.render;

import dev.farfield.lod.hierarchy.LodNodeIndex;
import dev.farfield.lod.hierarchy.LodNodeKey;
import java.util.function.BiConsumer;

/** Mutable owner-thread octree index; subtree queries never scan unrelated resident nodes. */
final class SceneNodeIndex<T> {
    private final LodNodeIndex<T> nodes;
    SceneNodeIndex(){this(0);}
    /** {@code expected} nodes (ancestors included) size the key table once for a large owner. */
    SceneNodeIndex(int expected){nodes=new LodNodeIndex<>(GpuHierarchy.ROOT_LEVEL,expected);}
    T get(LodNodeKey key){return nodes.get(key);}
    T ancestor(LodNodeKey key){return nodes.ancestor(key);}
    void put(LodNodeKey key,T value){nodes.put(key,value);}
    T remove(LodNodeKey key){return nodes.remove(key);}
    void under(LodNodeKey key,BiConsumer<LodNodeKey,T> action){nodes.under(key,true,action);}
    void frontierBelow(LodNodeKey key,BiConsumer<LodNodeKey,T> action){nodes.frontierUnder(key,false,action);}
    void clear(){nodes.clear();}
}
