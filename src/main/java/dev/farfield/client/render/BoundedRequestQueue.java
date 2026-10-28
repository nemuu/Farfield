package dev.farfield.client.render;

import java.util.LinkedHashSet;
import java.util.Objects;
import java.util.Collection;
import java.util.List;
import java.util.function.Predicate;

/** Render-thread FIFO: keep unsent requests across ticks without duplicate queue entries. */
final class BoundedRequestQueue<T> {
    private final int capacity;
    private final LinkedHashSet<T> pending=new LinkedHashSet<>();
    BoundedRequestQueue(int capacity){if(capacity<1)throw new IllegalArgumentException("Empty request capacity");this.capacity=capacity;}
    boolean add(T value){Objects.requireNonNull(value);return pending.size()<capacity&&pending.add(value);}
    T poll(){return pending.isEmpty()?null:pending.removeFirst();}
    int size(){return pending.size();}
    int remaining(){return capacity-pending.size();}
    List<T> drain(Collection<T> priority,Predicate<T> eligible,int maximum) {
        if(maximum<0)throw new IllegalArgumentException("Negative request budget");
        var result=new LinkedHashSet<T>();int priorityBudget=maximum==0?0:Math.max(1,maximum/2);
        for(T value:priority)if(result.size()<priorityBudget&&eligible.test(value))result.add(value);
        T value;while(result.size()<maximum&&(value=poll())!=null)if(eligible.test(value))result.add(value);
        for(T next:priority)if(result.size()<maximum&&eligible.test(next))result.add(next);
        return List.copyOf(result);
    }
    void clear(){pending.clear();}
}
