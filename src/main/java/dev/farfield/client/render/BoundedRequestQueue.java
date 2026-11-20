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
    private final ObjectLinkedOpenHashSet<T> high=new ObjectLinkedOpenHashSet<>(64,0.75f);
    private final ObjectLinkedOpenHashSet<T> pending=new ObjectLinkedOpenHashSet<>(256,0.75f);
    BoundedRequestQueue(int capacity){this(capacity,null);}
    BoundedRequestQueue(int capacity,Predicate<T> highFilter){
        if(capacity<1)throw new IllegalArgumentException("Empty request capacity");
        this.capacity=capacity;
        this.highFilter=highFilter;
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
        if(!drainHigh||!drainNormal){
            int cap=drainHigh?Math.min(high.size(),highMaximum):Math.min(pending.size(),normalMaximum);
            var out=new ArrayList<T>(Math.min(cap,256));
            if(drainHigh){
                while(out.size()<highMaximum&&!high.isEmpty()){
                    T value=high.removeFirst();
                    if(eligible.test(value))out.add(value);
                }
            }else{
                while(out.size()<normalMaximum&&!pending.isEmpty()){
                    T value=pending.removeFirst();
                    if(eligible.test(value))out.add(value);
                }
            }
            return out.isEmpty()?List.of():Collections.unmodifiableList(out);
        }
        long totalCap=(long)Math.min(high.size(),highMaximum)+Math.min(pending.size(),normalMaximum);
        var result=new ObjectLinkedOpenHashSet<T>((int)Math.min(Math.max(16L,totalCap),1024L),0.75f);
        T value;
        while(result.size()<highMaximum&&!high.isEmpty()){
            value=high.removeFirst();
            if(eligible.test(value))result.add(value);
        }
        int normalCount=0;
        while(normalCount<normalMaximum&&(value=pollNormal())!=null){
            if(eligible.test(value)&&result.add(value))normalCount++;
        }
        return result.isEmpty()?List.of():List.copyOf(result);
    }
    void clear(){high.clear();pending.clear();}
}
