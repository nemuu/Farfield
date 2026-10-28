package dev.farfield.client.render;

/** Slot-local results can outlive one frame only while native visibility itself is reused. */
final class OrderedDrawCache {
    private Object order;
    private long epoch=-1;
    private int count;
    private boolean indexed;
    boolean matches(boolean visibilityReused,long epoch,Object order,int count,boolean indexed){
        return visibilityReused&&this.epoch==epoch&&this.order==order&&this.count==count&&this.indexed==indexed;
    }
    void publish(long epoch,Object order,int count,boolean indexed){this.epoch=epoch;this.order=order;this.count=count;this.indexed=indexed;}
    void clear(){order=null;epoch=-1;count=0;}
}
