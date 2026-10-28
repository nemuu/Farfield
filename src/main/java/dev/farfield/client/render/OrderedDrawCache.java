package dev.farfield.client.render;

import java.util.Arrays;

/** Slot-local results can outlive one frame only while native visibility itself is reused. */
final class OrderedDrawCache {
    private Object order;
    private long epoch=-1;
    private int count;
    private boolean indexed;
    private int[] ranges;
    boolean matches(boolean visibilityReused,long epoch,Object order,int count,boolean indexed){
        return matches(visibilityReused,epoch,order,count,indexed,null);
    }
    /** Compacted results ({@code ranges} non-null) are only reused for the same draw ranges. */
    boolean matches(boolean visibilityReused,long epoch,Object order,int count,boolean indexed,int[] ranges){
        return visibilityReused&&this.epoch==epoch&&this.order==order&&this.count==count&&this.indexed==indexed
                &&Arrays.equals(this.ranges,ranges);
    }
    void publish(long epoch,Object order,int count,boolean indexed){publish(epoch,order,count,indexed,null);}
    void publish(long epoch,Object order,int count,boolean indexed,int[] ranges){
        this.epoch=epoch;this.order=order;this.count=count;this.indexed=indexed;this.ranges=ranges==null?null:ranges.clone();
    }
    void clear(){order=null;epoch=-1;count=0;ranges=null;}
}
