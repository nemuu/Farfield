package dev.farfield.lod.selection;

import dev.farfield.lod.hierarchy.LodNodeKey;
import java.util.*;
import java.util.function.ToLongFunction;

/** I/O-owner queue: one pending payload per coordinate, stable age, bounded metadata and replaceable view ranks. */
public final class LatestRebuildQueue<T> {
    public record Request<T>(LodNodeKey key,T value,long priority,long since,long sequence) {}
    private final int capacity;
    private final Map<LodNodeKey,Request<T>> entries=new HashMap<>();
    private final NavigableSet<Request<T>> ranked=new TreeSet<>(Comparator.<Request<T>>comparingLong(Request::priority).thenComparingLong(Request::sequence));
    private final NavigableSet<Request<T>> aged=new TreeSet<>(Comparator.<Request<T>>comparingLong(Request::since).thenComparingLong(Request::sequence));
    private long sequence;
    public LatestRebuildQueue(int capacity){if(capacity<1)throw new IllegalArgumentException("Positive capacity required");this.capacity=capacity;}
    public int size(){return entries.size();}
    public boolean contains(LodNodeKey key){return entries.containsKey(key);}
    public int count(java.util.function.Predicate<LodNodeKey> filter){int count=0;for(var key:entries.keySet())if(filter.test(key))count++;return count;}
    public boolean isEmpty(){return entries.isEmpty();}
    /** Returns displaced work, whose durable source must be rediscovered by the caller. */
    public Request<T> put(LodNodeKey key,T value,long priority,long now){
        Objects.requireNonNull(key);Objects.requireNonNull(value);
        var previous=remove(key);
        var next=new Request<>(key,value,priority,previous==null?now:previous.since(),previous==null?sequence++:previous.sequence());
        insert(next);
        if(entries.size()<=capacity)return null;
        var displaced=ranked.last();remove(displaced);return displaced;
    }
    public Request<T> peek(long now,boolean allowAged){
        if(entries.isEmpty())return null;
        var oldest=aged.first();return allowAged&&now-oldest.since()>=10_000_000_000L?oldest:ranked.first();
    }
    public Request<T> remove(LodNodeKey key){var previous=entries.remove(key);if(previous!=null){ranked.remove(previous);aged.remove(previous);}return previous;}
    public boolean remove(Request<T> request){
        if(entries.get(request.key())!=request)return false;
        remove(request.key());return true;
    }
    /** Executor rejection restores the same age; an already newer payload always wins. */
    public Request<T> restore(Request<T> request){if(entries.containsKey(request.key()))return null;if(entries.size()>=capacity)return request;insert(request);return null;}
    private void insert(Request<T> request){entries.put(request.key(),request);ranked.add(request);aged.add(request);}
    /** Re-ranks entries whose priority changed; unchanged ones keep their place (age and order are unaffected). */
    public void prioritize(ToLongFunction<LodNodeKey> priority){
        for(var item:List.copyOf(entries.values())){
            long next=priority.applyAsLong(item.key());if(next==item.priority())continue;
            ranked.remove(item);aged.remove(item);
            var updated=new Request<>(item.key(),item.value(),next,item.since(),item.sequence());
            entries.put(item.key(),updated);ranked.add(updated);aged.add(updated);
        }
    }
    public void clear(){entries.clear();ranked.clear();aged.clear();sequence=0;}
}
