package dev.farfield.client.render;

import java.util.Iterator;
import java.util.Set;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.function.BiConsumer;
import java.util.function.LongSupplier;

/** Producer transactions retain their revision while the render owner drains bounded slices. */
final class FrameInvalidations<K> {
    private record Batch<K>(Set<K> keys,long revision){}
    private final ConcurrentLinkedQueue<Batch<K>> queue=new ConcurrentLinkedQueue<>();
    private final LongSupplier clock;
    private Iterator<K> cursor;
    private long revision,deadline;
    private int remaining;
    FrameInvalidations(){this(System::nanoTime);}
    FrameInvalidations(LongSupplier clock){this.clock=clock;}
    void add(Set<K> keys,long revision){if(!keys.isEmpty())queue.add(new Batch<>(Set.copyOf(keys),revision));}
    void beginFrame(int count,long nanos){remaining=count;deadline=clock.getAsLong()+nanos;}
    void drain(BiConsumer<K,Long> consume){
        while(remaining>0&&clock.getAsLong()<deadline){
            if(cursor==null||!cursor.hasNext()){
                var next=queue.poll();if(next==null){cursor=null;return;}
                cursor=next.keys().iterator();revision=next.revision();
            }
            K key=cursor.next();remaining--;consume.accept(key,revision);
        }
    }
    void clear(){queue.clear();cursor=null;remaining=0;}
}
