package dev.farfield.client.render;

import it.unimi.dsi.fastutil.objects.ObjectLinkedOpenHashSet;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.function.Predicate;

/** Render-thread FIFO: keep unsent requests across ticks without duplicate queue entries. */
final class BoundedRequestQueue<T> {
    private final int capacity;
    private final Predicate<T> highFilter;
    private final ObjectLinkedOpenHashSet<T> high;
    private final ObjectLinkedOpenHashSet<T> pending;
    BoundedRequestQueue(int capacity){this(capacity,null);}
    BoundedRequestQueue(int capacity,Predicate<T> highFilter){
        if(capacity<1)throw new IllegalArgumentException("Empty request capacity");
        this.capacity=capacity;
        this.highFilter=highFilter;
        this.high=new ObjectLinkedOpenHashSet<>(Math.max(16,Math.min(capacity,512)),0.75f);
        this.pending=new ObjectLinkedOpenHashSet<>(Math.max(16,Math.min(capacity,2048)),0.75f);
    }
    boolean add(T value){
        Objects.requireNonNull(value);
        if(highFilter!=null&&highFilter.test(value))return high.size()<capacity&&high.add(value);
        return pending.size()<capacity&&pending.add(value);
    }
    T poll(){
        if(!high.isEmpty())return high.removeFirst();
        return pending.isEmpty()?null:pending.removeFirst();
    }
    private T pollNormal(){return pending.isEmpty()?null:pending.removeFirst();}
    int size(){return high.size()+pending.size();}
    int remaining(){return capacity-pending.size();}
    int highRemaining(){return capacity-high.size();}
    List<T> drain(Collection<T> priority,Predicate<T> eligible,int maximum) {
        if(maximum<0)throw new IllegalArgumentException("Negative request budget");
        if(maximum==0||(priority.isEmpty()&&high.isEmpty()&&pending.isEmpty()))return List.of();
        var result=new ObjectLinkedOpenHashSet<T>(Math.min(Math.max(16,maximum),1024),0.75f);
        int priorityBudget=Math.max(1,maximum/2);
        for(T value:priority)if(result.size()<priorityBudget&&eligible.test(value))result.add(value);
        T value;while(result.size()<maximum&&(value=poll())!=null)if(eligible.test(value))result.add(value);
        for(T next:priority)if(result.size()<maximum&&eligible.test(next))result.add(next);
        return result.isEmpty()?List.of():List.copyOf(result);
    }
    /** Drain high-priority entries up to {@code highMaximum} even when the normal budget is saturated. */
    List<T> drainWithPriority(Predicate<T> eligible,int normalMaximum,int highMaximum) {
        if(normalMaximum<0||highMaximum<0)throw new IllegalArgumentException("Negative request budget");
        boolean drainHigh=highMaximum>0&&!high.isEmpty();
        boolean drainNormal=normalMaximum>0&&!pending.isEmpty();
        if(!drainHigh&&!drainNormal)return List.of();
        long totalCap=(drainHigh?Math.min(high.size(),(long)highMaximum):0L)
                +(drainNormal?Math.min(pending.size(),(long)normalMaximum):0L);
        var out=new ArrayList<T>((int)Math.min(Math.max(16L,totalCap),1024L));
        T value;
        if(drainHigh){
            while(out.size()<highMaximum&&!high.isEmpty()){
                value=high.removeFirst();
                if(eligible.test(value))out.add(value);
            }
        }
        if(drainNormal){
            int normalCount=0;
            while(normalCount<normalMaximum&&(value=pollNormal())!=null){
                if(eligible.test(value)){out.add(value);normalCount++;}
            }
        }
        return out.isEmpty()?List.of():Collections.unmodifiableList(out);
    }
    void clear(){high.clear();pending.clear();}
}
