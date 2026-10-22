package dev.farfield.lod.selection;

import dev.farfield.lod.hierarchy.LodNodeKey;
import java.util.*;
import java.util.function.Predicate;
import java.util.function.ToDoubleFunction;

/** Metadata only. Visible coverage is ordered as sibling groups; one aged request prevents starvation. */
public final class RebuildQueue extends AbstractSet<LodNodeKey> {
    /** Coordinate work keeps its first admission age across failed/superseded attempts. */
    public record Request(LodNodeKey key,long since) {}
    private record Entry(LodNodeKey key,long since,long sequence,double priority) {}
    private final Map<LodNodeKey,Entry> entries=new LinkedHashMap<>();
    private final NavigableSet<Entry> aged=new TreeSet<>(Comparator.comparingLong(Entry::since).thenComparingLong(Entry::sequence));
    private final NavigableSet<Entry> ordered=new TreeSet<>(Comparator.comparingDouble(Entry::priority)
            .thenComparingInt(e->e.key().x()>>1).thenComparingInt(e->e.key().y()>>1)
            .thenComparingInt(e->e.key().z()>>1).thenComparingLong(Entry::sequence));
    private ToDoubleFunction<LodNodeKey> priority=key->0;
    private long tick,sequence;
    public void tick(long value){tick=value;}
    @Override public int size(){return entries.size();}
    @Override public boolean contains(Object key){return entries.containsKey(key);}
    @Override public boolean add(LodNodeKey key){
        return add(key,tick);
    }
    public boolean retry(Request request){return add(request.key(),request.since());}
    /** Duplicate repair hints already have a durable place and must not trigger a source rescan. */
    public boolean offerRepair(LodNodeKey key,int capacity){
        if(contains(key))return true;
        if(size()>=capacity)return false;
        add(key);return true;
    }
    /** A full discovery page may replace lower-priority queued work, retaining the oldest request.
     * False means some durable source still needs rediscovery, including a displaced request. */
    public boolean offerRankedRepair(LodNodeKey key,int capacity){
        if(contains(key))return true;
        if(size()<capacity){add(key);return true;}
        if(capacity<2||ordered.isEmpty())return false;
        var worst=ordered.last();if(worst==aged.first())worst=ordered.lower(worst);
        if(worst!=null&&priority.applyAsDouble(key)<worst.priority()){
            remove(worst.key());add(key);
        }
        return false;
    }
    private boolean add(LodNodeKey key,long since){
        if(key.level()!=0)throw new IllegalArgumentException("Rebuild source must be a leaf");
        var previous=entries.get(key);
        if(previous!=null&&previous.since()<=since)return false;
        if(previous!=null){ordered.remove(previous);aged.remove(previous);}
        var entry=new Entry(key,Math.min(tick,since),previous==null?sequence++:previous.sequence(),priority.applyAsDouble(key));
        entries.put(key,entry);ordered.add(entry);aged.add(entry);return previous==null;
    }
    @Override public boolean remove(Object key){var entry=entries.remove(key);if(entry==null)return false;ordered.remove(entry);aged.remove(entry);return true;}
    @Override public void clear(){entries.clear();ordered.clear();aged.clear();priority=key->0;sequence=0;}
    @Override public Iterator<LodNodeKey> iterator(){
        var iterator=entries.values().iterator();
        return new Iterator<>(){
            Entry current;
            public boolean hasNext(){return iterator.hasNext();}
            public LodNodeKey next(){current=iterator.next();return current.key();}
            public void remove(){iterator.remove();ordered.remove(current);aged.remove(current);}
        };
    }
    public void prioritize(ToDoubleFunction<LodNodeKey> next){
        priority=Objects.requireNonNull(next);ordered.clear();aged.clear();
        entries.replaceAll((key,value)->new Entry(key,value.since(),value.sequence(),next.applyAsDouble(key)));
        ordered.addAll(entries.values());aged.addAll(entries.values());
    }
    public List<LodNodeKey> take(int limit,Predicate<LodNodeKey> eligible){
        return takeRequests(limit,eligible).stream().map(Request::key).toList();
    }
    public List<Request> takeRequests(int limit,Predicate<LodNodeKey> eligible){return takeRequests(limit,eligible,Integer.MAX_VALUE);}
    /** Tests at most scanLimit queued keys: a caller polling every frame must not walk a long ineligible prefix each time. */
    public List<Request> takeRequests(int limit,Predicate<LodNodeKey> eligible,int scanLimit){
        if(limit<1)return List.of();
        var result=new ArrayList<Request>(limit);LodNodeKey agedKey=null;int scanned=0;
        // Reserve one slot only after ten seconds. Invisible source discovery still converges.
        for(var entry:aged){
            if(tick-entry.since()<200||scanned++>=scanLimit)break;
            if(eligible.test(entry.key())){result.add(new Request(entry.key(),entry.since()));agedKey=entry.key();break;}
        }
        for(var entry:ordered){
            if(result.size()==limit||scanned++>=scanLimit)break;
            if(!entry.key().equals(agedKey)&&eligible.test(entry.key()))result.add(new Request(entry.key(),entry.since()));
        }
        result.forEach(r->remove(r.key()));return List.copyOf(result);
    }
    public long oldestTicks(){return aged.isEmpty()?0:Math.max(0,tick-aged.first().since());}
}
