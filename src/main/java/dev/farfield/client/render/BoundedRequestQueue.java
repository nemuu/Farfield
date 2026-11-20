package dev.farfield.client.render;

import it.unimi.dsi.fastutil.objects.ObjectLinkedOpenHashSet;
import java.util.Collection;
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
        var result=new ObjectLinkedOpenHashSet<T>(Math.min(Math.max(16,maximum),1024),0.75f);
        int priorityBudget=maximum==0?0:Math.max(1,maximum/2);
        for(T value:priority)if(result.size()<priorityBudget&&eligible.test(value))result.add(value);
        T value;while(result.size()<maximum&&(value=poll())!=null)if(eligible.test(value))result.add(value);
        for(T next:priority)if(result.size()<maximum&&eligible.test(next))result.add(next);
        return List.copyOf(result);
    }
    /** Drain high-priority entries up to {@code highMaximum} even when the normal budget is saturated. */
    List<T> drainWithPriority(Predicate<T> eligible,int normalMaximum,int highMaximum) {
        if(normalMaximum<0||highMaximum<0)throw new IllegalArgumentException("Negative request budget");
        var result=new ObjectLinkedOpenHashSet<T>(Math.min(Math.max(16,normalMaximum+highMaximum),1024),0.75f);
        T value;
        while(result.size()<highMaximum&&!high.isEmpty()){
            value=high.removeFirst();
            if(eligible.test(value))result.add(value);
        }
        int normalCount=0;
        while(normalCount<normalMaximum&&(value=pollNormal())!=null){
            if(eligible.test(value)&&result.add(value))normalCount++;
        }
        return List.copyOf(result);
    }
    void clear(){high.clear();pending.clear();}
}
