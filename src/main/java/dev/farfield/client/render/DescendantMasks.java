package dev.farfield.client.render;

import dev.farfield.lod.hierarchy.LodNodeKey;
import it.unimi.dsi.fastutil.longs.Long2ShortOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import java.util.*;

/** Owner-thread sparse index. Each column stores native readiness then a separate 128-bit descendant plane. */
final class DescendantMasks {
    /** GPU publication membership is independent of the composition index used by the CPU fallback. */
    static final class Changes {
        private SceneSet<LodNodeKey> ready=SceneSet.empty();
        private final LongOpenHashSet readyPacked = new LongOpenHashSet();
        private Set<LodNodeKey> readyOverflow;
        private PersistentEmptyMap emptyReady=PersistentEmptyMap.EMPTY;

        void replace(SceneSet<LodNodeKey> next,java.util.function.Consumer<LodNodeKey> changed){
            replace(next,PersistentEmptyMap.EMPTY,changed);
        }

        void replace(SceneSet<LodNodeKey> next,PersistentEmptyMap nextEmpty,java.util.function.Consumer<LodNodeKey> changed){
            PersistentEmptyMap effectiveEmpty=nextEmpty==null?PersistentEmptyMap.EMPTY:nextEmpty;
            if(next==ready&&effectiveEmpty==emptyReady)return;
            if(next!=ready){
                next.changesFrom(ready,(key,present)->{
                    long pk = key.packed();
                    if (pk != LodNodeKey.UNPACKED) {
                        if (present) readyPacked.add(pk);
                        else readyPacked.remove(pk);
                    } else {
                        if (present) {
                            if (readyOverflow == null) readyOverflow = new HashSet<>(4);
                            readyOverflow.add(key);
                        } else if (readyOverflow != null) {
                            readyOverflow.remove(key);
                        }
                    }
                });
                next.changesFrom(ready,(key,present)->notifyNearestAncestor(key,readyPacked,readyOverflow,effectiveEmpty,changed));
            }
            if(effectiveEmpty!=emptyReady){
                effectiveEmpty.changesFrom(emptyReady,
                        (pk,oldF,newF)->{
                            if((oldF==0)!=(newF==0))notifyNearestAncestorPacked(pk,readyPacked,readyOverflow,effectiveEmpty,changed);
                        },
                        (key,oldF,newF)->{
                            if((oldF==0)!=(newF==0))notifyNearestAncestor(key,readyPacked,readyOverflow,effectiveEmpty,changed);
                        });
            }
            ready=next;
            emptyReady=effectiveEmpty;
        }

        private static void notifyNearestAncestorPacked(long packed,LongOpenHashSet readyPacked,Set<LodNodeKey> readyOverflow,
                                                        PersistentEmptyMap empty,java.util.function.Consumer<LodNodeKey> changed){
            long ap = packed;
            int level = LodNodeKey.unpackLevel(ap);
            while (level < GpuHierarchy.ROOT_LEVEL) {
                ap = LodNodeKey.parentPacked(ap);
                if (ap == LodNodeKey.UNPACKED) break;
                level++;
                if (empty.containsPacked(ap) || readyPacked.contains(ap)
                        || (readyOverflow != null && !readyOverflow.isEmpty() && readyOverflow.contains(LodNodeKey.unpack(ap)))) {
                    changed.accept(LodNodeKey.unpack(ap));
                    break;
                }
            }
        }

        private static void notifyNearestAncestor(LodNodeKey key,LongOpenHashSet readyPacked,Set<LodNodeKey> readyOverflow,
                                                  PersistentEmptyMap empty,java.util.function.Consumer<LodNodeKey> changed){
            long packed = key.packed();
            if (packed != LodNodeKey.UNPACKED) {
                notifyNearestAncestorPacked(packed, readyPacked, readyOverflow, empty, changed);
                return;
            }
            for(var ancestor=key;ancestor.level()<GpuHierarchy.ROOT_LEVEL;){
                ancestor=ancestor.parent();
                long ap = ancestor.packed();
                if (ap != LodNodeKey.UNPACKED) {
                    if (empty.containsPacked(ap) || readyPacked.contains(ap)
                            || (readyOverflow != null && !readyOverflow.isEmpty() && readyOverflow.contains(ancestor))) {
                        changed.accept(ancestor);
                        break;
                    }
                    notifyNearestAncestorPacked(ap, readyPacked, readyOverflow, empty, changed);
                    break;
                }
                if(empty.contains(ancestor)||(readyOverflow!=null&&readyOverflow.contains(ancestor))){changed.accept(ancestor);break;}
            }
        }

        void clear(){ready=SceneSet.empty();readyPacked.clear();if(readyOverflow!=null)readyOverflow.clear();emptyReady=PersistentEmptyMap.EMPTY;}
    }

    static final int[] EMPTY_MASKS=new int[0];

    private final boolean ownerOnlyL0;
    private int[] scratchMasks=EMPTY_MASKS;
    private Set<LodNodeKey> ready=Set.of();
    private PersistentEmptyMap emptyReady=PersistentEmptyMap.EMPTY;
    private final SceneNodeIndex<Boolean> index=new SceneNodeIndex<>(dev.farfield.lod.selection.StreamingWindow.MAX_KNOWN_NODES * 2);
    // Low byte: any empty node at/below child octant; high byte: child octant directly in emptyReady.
    private final Long2ShortOpenHashMap emptyChildMasks=new Long2ShortOpenHashMap(4096);
    private Set<LodNodeKey> emptyOverflow;

    DescendantMasks(){
        this(GpuHierarchy.Persistent.defaultOwnerOnlyL0());
    }

    DescendantMasks(boolean ownerOnlyL0){
        this.ownerOnlyL0=ownerOnlyL0;
        emptyChildMasks.defaultReturnValue((short)0);
    }

    void replace(Set<LodNodeKey> next){
        replace(next,PersistentEmptyMap.EMPTY);
    }

    void replace(Set<LodNodeKey> next,PersistentEmptyMap nextEmpty){
        PersistentEmptyMap effectiveEmpty=nextEmpty==null?PersistentEmptyMap.EMPTY:nextEmpty;
        if(next==ready&&effectiveEmpty==emptyReady)return;
        if(next!=ready){
            if(next instanceof SceneSet<LodNodeKey> n&&ready instanceof SceneSet<LodNodeKey> old)n.changesFrom(old,this::set);
            else {for(var k:ready)if(!next.contains(k))index.remove(k);for(var k:next)if(!ready.contains(k))index.put(k,true);}
            ready=next;
        }
        if(effectiveEmpty!=emptyReady){
            PersistentEmptyMap prev=emptyReady;
            emptyReady=effectiveEmpty;
            effectiveEmpty.changesFrom(prev,
                    (pk,oldF,newF)->{
                        boolean before=oldF!=0,after=newF!=0;
                        if(before!=after)setEmptyPacked(pk,after);
                    },
                    (key,oldF,newF)->{
                        boolean before=oldF!=0,after=newF!=0;
                        if(before!=after){
                            if(after){if(emptyOverflow==null)emptyOverflow=new HashSet<>(4);emptyOverflow.add(key);}
                            else if(emptyOverflow!=null)emptyOverflow.remove(key);
                        }
                    });
        }
    }

    private void set(LodNodeKey key,boolean present){if(present)index.put(key,true);else index.remove(key);}

    private void setEmptyPacked(long packed,boolean present){
        long cur=packed;
        boolean updateDirect=true;
        boolean curAfter=present||((emptyChildMasks.get(cur)&0xff)!=0);
        int level=LodNodeKey.unpackLevel(cur);
        while(level<GpuHierarchy.ROOT_LEVEL){
            int x=LodNodeKey.unpackX(cur),y=LodNodeKey.unpackY(cur),z=LodNodeKey.unpackZ(cur);
            int bit=1<<((x&1)|((z&1)<<1)|((y&1)<<2));
            int pLevel=level+1,px=x>>1,py=y>>1,pz=z>>1;
            long parent=LodNodeKey.pack(pLevel,px,py,pz);
            if(parent==LodNodeKey.UNPACKED)break;
            int prevFull=emptyChildMasks.get(parent)&0xffff;
            int prevLow=prevFull&0xff;
            int prevHigh=prevFull&0xff00;
            int nextLow=curAfter?(prevLow|bit):(prevLow&~bit);
            int nextHigh=updateDirect?(present?(prevHigh|(bit<<8)):(prevHigh&~(bit<<8))):prevHigh;
            int nextFull=nextHigh|nextLow;
            if(nextFull==prevFull)break;
            if(nextFull==0)emptyChildMasks.remove(parent);else emptyChildMasks.put(parent,(short)nextFull);
            if(nextLow==prevLow)break;
            boolean parentWasEmpty=emptyReady.containsPacked(parent);
            boolean beforeParent=parentWasEmpty||(prevLow!=0);
            boolean afterParent=parentWasEmpty||(nextLow!=0);
            if(beforeParent==afterParent)break;
            cur=parent;level=pLevel;curAfter=afterParent;updateDirect=false;
        }
    }

    void clear(){
        ready=Set.of();emptyReady=PersistentEmptyMap.EMPTY;
        index.clear();emptyChildMasks.clear();
        if(emptyOverflow!=null)emptyOverflow.clear();
    }

    private int[] acquireScratch(int needed){
        if(scratchMasks.length<needed)scratchMasks=new int[needed];
        else Arrays.fill(scratchMasks,0,needed,0);
        return scratchMasks;
    }

    int[] compose(LodNodeKey key,int[] nativeMask,boolean underlay){
        return compose(key,nativeMask,underlay,null);
    }

    int[] compose(LodNodeKey key,int[] nativeMask,boolean underlay,int[] previous){
        if(!underlay){
            if(nativeMask.length==0)return EMPTY_MASKS;
            int span=dev.farfield.lod.MeshGroups.maskSpan(key),area=span*span,needed=area*8;
            if(previous!=null&&previous.length==needed){
                boolean same=true;
                for(int i=0;i<area&&same;i++){
                    int sBase=i*4,pBase=i*8;
                    for(int j=0;j<4;j++){
                        if(previous[pBase+j]!=nativeMask[sBase+j]||previous[pBase+4+j]!=0){
                            same=false;break;
                        }
                    }
                }
                if(same)return previous;
            }
            int[] out=new int[needed];
            for(int i=0;i<area;i++)System.arraycopy(nativeMask,i*4,out,i*8,4);
            return out;
        }
        int span=dev.farfield.lod.MeshGroups.maskSpan(key),area=span*span,needed=area*8;
        final int[][] result={null};
        if(nativeMask.length!=0){
            int[] buf=acquireScratch(needed);
            for(int i=0;i<area;i++)System.arraycopy(nativeMask,i*4,buf,i*8,4);
            result[0]=buf;
        }
        index.frontierBelow(key,(below,ignored)->fillDescendantBits(key,span,area,below,result));
            if(!emptyReady.isEmpty()){
                long packed=key.packed();
                if(packed!=LodNodeKey.UNPACKED&&key.level()<=GpuHierarchy.ROOT_LEVEL&&key.level()>0){
                    int rootChunkX=key.originChunkX(),rootSecY=key.originSectionY(),rootChunkZ=key.originChunkZ();
                    composeEmptyPacked(packed,key.level(),key.x(),key.y(),key.z(),rootChunkX,rootSecY,rootChunkZ,span,area,result);
                }else if(key.level()>0){
                    emptyReady.forEachKey(below->{
                        if(below.level()<key.level()&&key.contains(below))fillDescendantBits(key,span,area,below,result);
                    });
                }
                if(emptyOverflow!=null&&!emptyOverflow.isEmpty()&&packed!=LodNodeKey.UNPACKED&&key.level()<=GpuHierarchy.ROOT_LEVEL){
                    for(var below:emptyOverflow){
                        if(below.level()<key.level()&&key.contains(below))fillDescendantBits(key,span,area,below,result);
                    }
                }
            }
        int[] written=result[0];
        if(written==null)return EMPTY_MASKS;
        if(previous!=null&&previous.length==needed&&Arrays.equals(previous,0,needed,written,0,needed))return previous;
        return Arrays.copyOf(written,needed);
    }

    private void composeEmptyPacked(long packed,int level,int kx,int ky,int kz,
                                    int rootChunkX,int rootSecY,int rootChunkZ,int span,int area,int[][] result){
        int packedMask=emptyChildMasks.get(packed)&0xffff;
        int anyMask=packedMask&0xff;
        if(anyMask==0||level==0)return;
        int directMask=packedMask>>>8;
        int cLevel=level-1;
        if(directMask==0xff||(cLevel==0&&(anyMask==0xff||(ownerOnlyL0&&(anyMask&1)!=0)))){
            fillPackedBits(rootChunkX,rootSecY,rootChunkZ,span,area,level,kx,ky,kz,result);
            return;
        }
        for(int octant=0;octant<8;octant++){
            int bit=1<<octant;
            if((anyMask&bit)==0)continue;
            int cx=kx*2+(octant&1),cy=ky*2+(octant>>>2),cz=kz*2+((octant>>>1)&1);
            if(cLevel==0||(directMask&bit)!=0){
                fillPackedBits(rootChunkX,rootSecY,rootChunkZ,span,area,cLevel,cx,cy,cz,result);
            }else{
                long child=LodNodeKey.pack(cLevel,cx,cy,cz);
                if(child!=LodNodeKey.UNPACKED)composeEmptyPacked(child,cLevel,cx,cy,cz,rootChunkX,rootSecY,rootChunkZ,span,area,result);
            }
        }
    }

    private void fillDescendantBits(LodNodeKey root,int span,int area,LodNodeKey below,int[][] result){
        int bLevel=below.level(),bx=below.x(),by=below.y(),bz=below.z();
        if(ownerOnlyL0&&bLevel==0&&((bx|by|bz)&1)==0){
            bLevel=1;bx>>=1;by>>=1;bz>>=1;
        }
        fillPackedBits(root.originChunkX(),root.originSectionY(),root.originChunkZ(),span,area,
                bLevel,bx,by,bz,result);
    }

    private void fillPackedBits(int rootChunkX,int rootSecY,int rootChunkZ,int span,int area,
                                int bLevel,int bx,int by,int bz,int[][] result){
        int[] arr=result[0];
        if(arr==null){arr=acquireScratch(area*8);result[0]=arr;}
        int bSpan=1<<bLevel;
        int x0=(bx<<bLevel)-rootChunkX,z0=(bz<<bLevel)-rootChunkZ;
        int first=(by<<bLevel)-rootSecY,last=first+bSpan-1;
        int w0=first>>>5,w1=last>>>5;
        int zEnd=z0+bSpan,xEnd=x0+bSpan;
        if(w0==w1){
            int mask=(int)((0xffffffffL<<(first&31))&(0xffffffffL>>>(31-(last&31))));
            int off=4+w0;
            for(int z=z0;z<zEnd;z++){
                int rowBase=z*span*8+off;
                for(int x=x0;x<xEnd;x++)arr[rowBase+(x<<3)]|=mask;
            }
            return;
        }
        int firstMask=(int)(0xffffffffL<<(first&31));
        int lastMask=(int)(0xffffffffL>>>(31-(last&31)));
        for(int z=z0;z<zEnd;z++){
            int rowBase=z*span*8+4;
            for(int x=x0;x<xEnd;x++){
                int base=rowBase+(x<<3);
                arr[base+w0]|=firstMask;
                for(int w=w0+1;w<w1;w++)arr[base+w]=-1;
                arr[base+w1]|=lastMask;
            }
        }
    }
}
