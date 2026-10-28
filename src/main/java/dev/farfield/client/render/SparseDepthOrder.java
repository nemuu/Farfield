package dev.farfield.client.render;

import it.unimi.dsi.fastutil.ints.Int2IntOpenHashMap;
import java.util.Arrays;

/** Mutable render-thread depth index. Stable GPU slots are keys, not dense storage addresses. */
final class SparseDepthOrder {
    private final Int2IntOpenHashMap nodes=new Int2IntOpenHashMap();
    private int[] slots=new int[0],left=new int[0],right=new int[0],free=new int[0];
    private double[] depths=new double[0];
    private int root=-1,used,freeCount;
    SparseDepthOrder(){nodes.defaultReturnValue(-1);}
    int size(){return nodes.size();}
    void clear(){nodes.clear();root=-1;used=freeCount=0;}
    boolean put(int slot,double depth) {
        if(slot<0)throw new IllegalArgumentException("Negative GPU instance slot");
        int node=nodes.get(slot);
        if(node>=0) {
            if(Double.compare(depths[node],depth)==0)return false;
            root=erase(root,node);
        } else {
            node=freeCount==0?used++:free[--freeCount];ensure(node+1);slots[node]=slot;nodes.put(slot,node);
        }
        depths[node]=depth;left[node]=right[node]=-1;root=insert(root,node);return true;
    }
    boolean remove(int slot) {
        int node=nodes.remove(slot);if(node<0)return false;
        root=erase(root,node);free[freeCount++]=node;return true;
    }
    int[] instances(){int[] result=new int[nodes.size()];write(root,result,0);return result;}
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
    private int write(int tree,int[] result,int at) {
        if(tree<0)return at;at=write(left[tree],result,at);result[at++]=slots[tree];return write(right[tree],result,at);
    }
}
