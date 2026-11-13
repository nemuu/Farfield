package dev.farfield.client.render;

import dev.farfield.lod.hierarchy.LodNodeKey;
import java.util.*;

/** Owner-thread sparse index. Each column stores native readiness then a separate 128-bit descendant plane. */
final class DescendantMasks {
    /** GPU publication membership is independent of the composition index used by the CPU fallback. */
    static final class Changes {
        private SceneSet<LodNodeKey> ready=SceneSet.empty();
        void replace(SceneSet<LodNodeKey> next,java.util.function.Consumer<LodNodeKey> changed){
            if(next==ready)return;
            next.changesFrom(ready,(key,present)->{
                for(var ancestor=key;ancestor.level()<GpuHierarchy.ROOT_LEVEL;){
                    ancestor=ancestor.parent();
                    if(next.contains(ancestor)){changed.accept(ancestor);break;}
                }
            });
            ready=next;
        }
        void clear(){ready=SceneSet.empty();}
    }
    private Set<LodNodeKey> ready=Set.of();
    private final SceneNodeIndex<Boolean> index=new SceneNodeIndex<>(dev.farfield.lod.selection.StreamingWindow.MAX_KNOWN_NODES * 2);
    void replace(Set<LodNodeKey> next){
        if(next==ready)return;
        if(next instanceof SceneSet<LodNodeKey> n&&ready instanceof SceneSet<LodNodeKey> old)n.changesFrom(old,this::set);
        else {for(var k:ready)if(!next.contains(k))index.remove(k);for(var k:next)if(!ready.contains(k))index.put(k,true);}
        ready=next;
    }
    private void set(LodNodeKey key,boolean present){if(present)index.put(key,true);else index.remove(key);}
    void clear(){ready=Set.of();index.clear();}
    int[] compose(LodNodeKey key,int[] nativeMask,boolean underlay){
        int span=dev.farfield.lod.MeshGroups.maskSpan(key),area=span*span;
        final int[][] result={nativeMask.length==0?null:new int[area*8]};
        if(result[0]!=null)for(int i=0;i<area;i++)System.arraycopy(nativeMask,i*4,result[0],i*8,4);
        if(underlay)index.frontierBelow(key,(below,ignored)->{
            if(result[0]==null)result[0]=new int[area*8];
            int x0=below.originChunkX()-key.originChunkX(),z0=below.originChunkZ()-key.originChunkZ();
            int first=below.originSectionY()-key.originSectionY(),last=first+below.spanSections()-1;
            for(int z=z0;z<z0+below.spanChunks();z++)for(int x=x0;x<x0+below.spanChunks();x++){
                int base=(z*span+x)*8+4;
                for(int w=first>>>5;w<=last>>>5;w++){
                    int lo=Math.max(first,w*32)-w*32,hi=Math.min(last,w*32+31)-w*32;
                    result[0][base+w]|=(int)((0xffffffffL<<lo)&(0xffffffffL>>>(31-hi)));
                }
            }
        });
        return result[0]==null?new int[0]:result[0];
    }
}
