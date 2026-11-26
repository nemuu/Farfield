package dev.farfield.client.render;

import java.util.Arrays;

/** Slot-local results can outlive one frame only while native visibility itself is reused. */
final class OrderedDrawCache {
    private Object order;
    private long epoch=-1;
    private int count;
    private boolean indexed;
    private boolean splitClassic;
    private int[] ranges;
    boolean matches(boolean visibilityReused,long epoch,Object order,int count,boolean indexed){
        return matches(visibilityReused,epoch,order,count,indexed,null,false);
    }
    /** Compacted results ({@code ranges} non-null) are only reused for the same draw ranges. */
    boolean matches(boolean visibilityReused,long epoch,Object order,int count,boolean indexed,int[] ranges){
        return matches(visibilityReused,epoch,order,count,indexed,ranges,false);
    }
    boolean matches(boolean visibilityReused,long epoch,Object order,int count,boolean indexed,int[] ranges,boolean splitClassic){
        return visibilityReused&&this.epoch==epoch&&this.order==order&&this.count==count&&this.indexed==indexed
                &&this.splitClassic==splitClassic&&Arrays.equals(this.ranges,ranges);
    }
    void publish(long epoch,Object order,int count,boolean indexed){publish(epoch,order,count,indexed,null,false);}
    void publish(long epoch,Object order,int count,boolean indexed,int[] ranges){publish(epoch,order,count,indexed,ranges,false);}
    void publish(long epoch,Object order,int count,boolean indexed,int[] ranges,boolean splitClassic){
        this.epoch=epoch;this.order=order;this.count=count;this.indexed=indexed;this.splitClassic=splitClassic;
        this.ranges=ranges==null?null:ranges.clone();
    }
    void clear(){order=null;epoch=-1;count=0;splitClassic=false;ranges=null;}
}
