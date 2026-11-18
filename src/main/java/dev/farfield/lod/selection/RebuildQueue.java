package dev.farfield.lod.selection;

import dev.farfield.lod.hierarchy.LodNodeKey;
import java.util.*;
import java.util.function.Predicate;
import java.util.function.ToDoubleFunction;

/** Metadata only. Visible coverage is ordered as sibling groups; one aged request prevents starvation. */
public final class RebuildQueue extends AbstractSet<LodNodeKey> {
    /** Coordinate work keeps its first admission age across failed/superseded attempts. */
    public record Request(LodNodeKey key,long since) {}
    /** Priority changes only while the entry is out of the ranked set; age order never depends on it. */
    private static final class Entry {
        final LodNodeKey key;final long since,sequence;double priority;long until;
        Entry(LodNodeKey key,long since,long sequence,double priority){this.key=key;this.since=since;this.sequence=sequence;this.priority=priority;}
        LodNodeKey key(){return key;}
        long since(){return since;}
        double priority(){return priority;}
    }
    private static final Comparator<Entry> AGE=(a,b)->{
        int order=Long.compare(a.since,b.since);return order!=0?order:Long.compare(a.sequence,b.sequence);
    };
    private static final Comparator<Entry> RANK=(a,b)->{
        int order=Double.compare(a.priority,b.priority);if(order!=0)return order;
        order=Integer.compare(a.key.x()>>1,b.key.x()>>1);if(order!=0)return order;
        order=Integer.compare(a.key.y()>>1,b.key.y()>>1);if(order!=0)return order;
        order=Integer.compare(a.key.z()>>1,b.key.z()>>1);return order!=0?order:Long.compare(a.sequence,b.sequence);
    };
    private final Map<LodNodeKey,Entry> entries=new LinkedHashMap<>();
    private final NavigableSet<Entry> aged=new TreeSet<>(AGE);
    private final NavigableSet<Entry> readyAged=new TreeSet<>(AGE);
    private final NavigableSet<Entry> delayed=new TreeSet<>(Comparator.comparingLong((Entry e)->e.until).thenComparingLong(e->e.sequence));
    private final NavigableSet<Entry> ordered=new TreeSet<>(RANK);
    private ToDoubleFunction<LodNodeKey> priority=key->0;
    private List<Entry> priorityPass=List.of();
    private int priorityCursor;
    private ToDoubleFunction<LodNodeKey> passPriority,nextPriority;
    private long tick,sequence;
    public void tick(long value){tick=value;while(!delayed.isEmpty()&&delayed.first().until<=tick){var e=delayed.pollFirst();e.until=0;ordered.add(e);readyAged.add(e);}}
    /** Delayed work owns metadata/age, but never consumes the per-frame ready scan. */
    public void defer(LodNodeKey key,long until){var e=entries.get(key);if(e==null)return;ordered.remove(e);readyAged.remove(e);delayed.remove(e);e.until=until>tick?until:0;if(e.until==0){ordered.add(e);readyAged.add(e);}else delayed.add(e);}
    public void wake(LodNodeKey key){
        var entry=entries.get(key);if(entry==null)return;
        // Explicit native-loss/source-repair demand must not wait behind the tail
        // of an incremental view pass with its old native-covered/offscreen rank.
        ordered.remove(entry);entry.priority=priority.applyAsDouble(key);defer(key,tick);
    }
    public int delayedCount(){return delayed.size();}
    /** Measurement only: the first {@code n} keys in admission order (excluding the aged reservation). */
    public List<LodNodeKey> debugHead(int n){var out=new ArrayList<LodNodeKey>(n);for(var e:ordered){if(out.size()>=n)break;out.add(e.key());}return out;}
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
        if(previous!=null)remove(key);
        var entry=new Entry(key,Math.min(tick,since),previous==null?sequence++:previous.sequence,priority.applyAsDouble(key));
        entries.put(key,entry);ordered.add(entry);aged.add(entry);readyAged.add(entry);return previous==null;
    }
    @Override public boolean remove(Object key){var entry=entries.remove(key);if(entry==null)return false;ordered.remove(entry);aged.remove(entry);readyAged.remove(entry);delayed.remove(entry);return true;}
    @Override public boolean removeIf(Predicate<? super LodNodeKey> filter){
        Objects.requireNonNull(filter);if(entries.isEmpty())return false;
        var doomed=new ArrayList<Entry>();
        for(var entry:entries.values())if(filter.test(entry.key))doomed.add(entry);
        if(doomed.isEmpty())return false;
        if(doomed.size()<=32){
            for(var entry:doomed){entries.remove(entry.key);ordered.remove(entry);aged.remove(entry);readyAged.remove(entry);delayed.remove(entry);}
            return true;
        }
        for(var entry:doomed)entries.remove(entry.key);
        rebuildTree(ordered,RANK);rebuildTree(aged,AGE);rebuildTree(readyAged,AGE);rebuildTree(delayed,delayed.comparator());
        return true;
    }
    @SuppressWarnings("unchecked")
    private void rebuildTree(NavigableSet<Entry> tree,Comparator<? super Entry> cmp){
        if(tree.isEmpty())return;
        var kept=new ArrayList<Entry>(entries.size());
        for(var entry:tree)if(entries.get(entry.key)==entry)kept.add(entry);
        tree.clear();
        if(!kept.isEmpty())tree.addAll(new Sorted(kept,(Comparator<Entry>)cmp));
    }
    @Override public void clear(){entries.clear();ordered.clear();aged.clear();readyAged.clear();delayed.clear();priority=key->0;sequence=0;
        priorityPass=List.of();priorityCursor=0;passPriority=nextPriority=null;}
    @Override public Iterator<LodNodeKey> iterator(){
        var iterator=entries.values().iterator();
        return new Iterator<>(){
            Entry current;
            public boolean hasNext(){return iterator.hasNext();}
            public LodNodeKey next(){current=iterator.next();return current.key();}
            public void remove(){iterator.remove();ordered.remove(current);aged.remove(current);readyAged.remove(current);delayed.remove(current);}
        };
    }
    /** The client thread re-ranks the whole queue: entries whose rank moved are reinserted,
     * and a broad change is one sort with a linear rebuild of the ranked set. */
    public void prioritize(ToDoubleFunction<LodNodeKey> next){
        priorityPass=List.of();priorityCursor=0;passPriority=nextPriority=null;
        priority=Objects.requireNonNull(next);ordered.clear();var ranked=new ArrayList<Entry>();
        for(var entry:entries.values()){entry.priority=next.applyAsDouble(entry.key);if(entry.until==0)ranked.add(entry);}
        ranked.sort(RANK);ordered.addAll(new Sorted(ranked,RANK));
    }
    /** Coalesces view changes without restarting an in-progress pass and starving its tail. */
    public void beginPrioritize(ToDoubleFunction<LodNodeKey> next){
        priority=Objects.requireNonNull(next);
        if(priorityCursor<priorityPass.size()){nextPriority=next;return;}
        priorityPass=new ArrayList<>(entries.values());priorityCursor=0;passPriority=next;
    }
    /** Current order stays usable while a bounded rotating pass updates ranks in place. */
    public int prioritizeStep(int limit,long nanos){
        if(limit<1||nanos<1)throw new IllegalArgumentException("Positive ranking bounds required");
        long started=System.nanoTime();int visited=0;
        while(priorityCursor<priorityPass.size()&&visited<limit&&(visited==0||System.nanoTime()-started<nanos)){
            var entry=priorityPass.get(priorityCursor++);visited++;
            if(entries.get(entry.key)!=entry)continue;
            ordered.remove(entry);entry.priority=passPriority.applyAsDouble(entry.key);if(entry.until==0)ordered.add(entry);
        }
        if(priorityCursor==priorityPass.size()){
            priorityPass=List.of();priorityCursor=0;passPriority=null;
            if(nextPriority!=null){var next=nextPriority;nextPriority=null;beginPrioritize(next);}
        }
        return visited;
    }
    public boolean prioritizing(){return priorityCursor<priorityPass.size();}
    /** TreeSet builds from a SortedSet with its own comparator in linear time; only size and iteration are read. */
    private static final class Sorted extends AbstractSet<Entry> implements SortedSet<Entry> {
        private final List<Entry> entries;
        private final Comparator<Entry> comparator;
        Sorted(List<Entry> entries,Comparator<Entry> comparator){this.entries=entries;this.comparator=comparator;}
        @Override public Comparator<? super Entry> comparator(){return comparator;}
        @Override public Iterator<Entry> iterator(){return entries.iterator();}
        @Override public int size(){return entries.size();}
        @Override public Entry first(){return entries.getFirst();}
        @Override public Entry last(){return entries.getLast();}
        @Override public SortedSet<Entry> subSet(Entry from,Entry to){throw new UnsupportedOperationException();}
        @Override public SortedSet<Entry> headSet(Entry to){throw new UnsupportedOperationException();}
        @Override public SortedSet<Entry> tailSet(Entry from){throw new UnsupportedOperationException();}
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
        for(var entry:readyAged){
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
