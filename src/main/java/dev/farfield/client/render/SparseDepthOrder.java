package dev.farfield.client.render;

import it.unimi.dsi.fastutil.ints.Int2IntOpenHashMap;
import java.util.Arrays;

/**
 * Mutable render-thread depth index. Stable GPU slots are keys, not dense storage addresses.
 * A sorted base array from adopt() holds most entries; edits mark base entries dead and keep the
 * new values in a small treap, so instances() is one sequential merge instead of a full tree walk.
 */
final class SparseDepthOrder {
    // Sorted base: far-to-near slots and depths, dead flags, and base position by slot (-1 absent):
    // a dense array for GPU slot ranges, a map for sparse ones.
    private int[] baseSlots=new int[0],basePosition=new int[0];
    private Int2IntOpenHashMap sparsePosition;
    private double[] baseDepths=new double[0];
    private boolean[] dead=new boolean[0];
    private int baseLive,deadCount;
    // Edits since the base: a treap over its own node arrays.
    private final Int2IntOpenHashMap nodes=new Int2IntOpenHashMap();
    private int[] slots=new int[0],left=new int[0],right=new int[0],free=new int[0];
    private double[] depths=new double[0];
    private int root=-1,used,freeCount;
    SparseDepthOrder(){nodes.defaultReturnValue(-1);}
    int size(){return baseLive+nodes.size();}
    void clear(){
        clearEdits();baseSlots=basePosition=new int[0];sparsePosition=null;baseDepths=new double[0];dead=new boolean[0];baseLive=deadCount=0;
    }
    private void clearEdits(){nodes.clear();root=-1;used=freeCount=0;}
    private int basePosition(int slot){
        if(basePosition==null)return sparsePosition.get(slot);
        return slot<basePosition.length?basePosition[slot]:-1;
    }
    boolean put(int slot,double depth) {
        if(slot<0)throw new IllegalArgumentException("Negative GPU instance slot");
        int node=nodes.get(slot);
        if(node>=0) {
            if(Double.compare(depths[node],depth)==0)return false;
            root=erase(root,node);
        } else {
            int position=basePosition(slot);
            if(position>=0&&!dead[position]) {
                if(Double.compare(baseDepths[position],depth)==0)return false;
                dead[position]=true;baseLive--;deadCount++;
            }
            node=freeCount==0?used++:free[--freeCount];ensure(node+1);slots[node]=slot;nodes.put(slot,node);
        }
        depths[node]=depth;left[node]=right[node]=-1;root=insert(root,node);return true;
    }
    boolean remove(int slot) {
        int node=nodes.remove(slot);
        if(node>=0){root=erase(root,node);free[freeCount++]=node;return true;}
        int position=basePosition(slot);
        if(position<0||dead[position])return false;
        dead[position]=true;baseLive--;deadCount++;return true;
    }
    /** Far-to-near: larger depth first, then ascending slot. Folds large edit sets back into the base. */
    int[] instances(){
        int[] edits=new int[nodes.size()];writeNodes(root,edits,0);
        int[] result=new int[size()];
        boolean fold=edits.length+deadCount>Math.max(1024,baseLive/8);
        double[] foldedDepths=fold?new double[result.length]:null;
        int out=0,next=0;
        for(int i=0;i<baseSlots.length;i++) {
            if(dead[i])continue;
            while(next<edits.length&&before(depths[edits[next]],slots[edits[next]],baseDepths[i],baseSlots[i])) {
                if(fold)foldedDepths[out]=depths[edits[next]];result[out++]=slots[edits[next++]];
            }
            if(fold)foldedDepths[out]=baseDepths[i];result[out++]=baseSlots[i];
        }
        while(next<edits.length){if(fold)foldedDepths[out]=depths[edits[next]];result[out++]=slots[edits[next++]];}
        if(fold)useBase(Arrays.copyOf(result,result.length),foldedDepths,positions(result));
        return result;
    }
    private static boolean before(double depthA,int slotA,double depthB,int slotB) {
        int depth=Double.compare(depthB,depthA);return depth==0?slotA<slotB:depth<0;
    }
    /** Far-to-near slots, their depths, and the position of each slot (null when the slots are sparse). */
    record Sorted(int[] slots,double[] depths,int[] positions) {}
    /**
     * Sort {@code count} strictly ascending slots with one radix pass set. Touches no index state,
     * so a worker may run it on an immutable snapshot and the owner adopts the result.
     */
    static Sorted sort(int[] slotValues,double[] depthValues,int count) {
        for(int i=0;i<count;i++)if(slotValues[i]<0||i>0&&slotValues[i]<=slotValues[i-1])
            throw new IllegalArgumentException("Depth-index slots must be non-negative and strictly ascending");
        // Stable radix order keeps ascending slots for equal depths: the same tie rule as instances().
        int[] order=DepthOrder.farToNear(count==depthValues.length?depthValues:Arrays.copyOf(depthValues,count));
        int[] slots=new int[count];double[] depths=new double[count];
        for(int i=0;i<count;i++){slots[i]=slotValues[order[i]];depths[i]=depthValues[order[i]];}
        return new Sorted(slots,depths,positions(slots));
    }
    private static int[] positions(int[] slots) {
        long span=0;for(int slot:slots)span=Math.max(span,slot+1L);
        if(span>Math.max(4096L,8L*slots.length))return null;
        int[] positions=new int[(int)span];Arrays.fill(positions,-1);
        for(int i=0;i<slots.length;i++)positions[slots[i]]=i;
        return positions;
    }
    /** Replace the contents with a sort() result, taking its arrays, and return the far-to-near instances. */
    int[] adopt(Sorted sorted) {
        clearEdits();useBase(sorted.slots(),sorted.depths(),sorted.positions());
        return Arrays.copyOf(baseSlots,baseSlots.length);
    }
    private void useBase(int[] slots,double[] depths,int[] positions) {
        clearEdits();baseSlots=slots;baseDepths=depths;basePosition=positions;sparsePosition=null;dead=new boolean[slots.length];
        if(positions==null){
            sparsePosition=new Int2IntOpenHashMap(slots.length);sparsePosition.defaultReturnValue(-1);
            for(int i=0;i<slots.length;i++)sparsePosition.put(slots[i],i);
        }
        baseLive=slots.length;deadCount=0;
    }
    int[] rebuild(int[] slotValues,double[] depthValues,int count){return adopt(sort(slotValues,depthValues,count));}
    private void ensure(int count) {
        if(count<=slots.length)return;int capacity=Math.max(64,Math.max(count,slots.length*2));
        slots=Arrays.copyOf(slots,capacity);left=Arrays.copyOf(left,capacity);right=Arrays.copyOf(right,capacity);
        free=Arrays.copyOf(free,capacity);depths=Arrays.copyOf(depths,capacity);
    }
    private int compare(int a,int b) {
        int depth=Double.compare(depths[b],depths[a]);return depth==0?Integer.compare(slots[a],slots[b]):depth;
    }
    private int priority(int node) {
        int value=slots[node];value^=value>>>16;value*=0x7feb352d;value^=value>>>15;value*=0x846ca68b;return value^(value>>>16);
    }
    private boolean before(int a,int b){return Integer.compareUnsigned(priority(a),priority(b))<0;}
    private int insert(int tree,int node) {
        if(tree<0)return node;
        if(compare(node,tree)<0) {
            left[tree]=insert(left[tree],node);
            if(before(left[tree],tree)){int next=left[tree];left[tree]=right[next];right[next]=tree;return next;}
        } else {
            right[tree]=insert(right[tree],node);
            if(before(right[tree],tree)){int next=right[tree];right[tree]=left[next];left[next]=tree;return next;}
        }
        return tree;
    }
    private int merge(int a,int b) {
        if(a<0)return b;if(b<0)return a;
        if(before(a,b)){right[a]=merge(right[a],b);return a;}
        left[b]=merge(a,left[b]);return b;
    }
    private int erase(int tree,int target) {
        if(tree<0)throw new IllegalStateException("Missing depth-index node");
        int order=compare(target,tree);
        if(order==0)return merge(left[tree],right[tree]);
        if(order<0)left[tree]=erase(left[tree],target);else right[tree]=erase(right[tree],target);
        return tree;
    }
    private int writeNodes(int tree,int[] result,int at) {
        if(tree<0)return at;at=writeNodes(left[tree],result,at);result[at++]=tree;return writeNodes(right[tree],result,at);
    }
}
