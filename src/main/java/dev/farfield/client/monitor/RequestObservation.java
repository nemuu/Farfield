package dev.farfield.client.monitor;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.function.Function;
import java.util.function.LongSupplier;
import java.util.function.Predicate;

/** A bounded visible-request sample, not a world completion percentage or a full queue census. */
public final class RequestObservation<K> {
    public enum Stage { READY, UPLOAD, CPU_BUDGET, READ_ERROR, DERIVED_ABSENT, SOURCE_REBUILD, ADMISSION, READ, BUILD }
    public record Context(int currentLevel,int requestedLevel,long sourceRevision,long derivedRevision,String source) {}
    public record Example(String key,Stage stage,long observedWaitNanos,Context context) {}
    public record Result(int inspected,int visible,boolean partial,int[] counts,long[] observedWaitNanos,java.util.List<Example> examples) {
        public Result(int inspected,int visible,boolean partial,int[] counts,long[] observedWaitNanos){this(inspected,visible,partial,counts,observedWaitNanos,java.util.List.of());}
        public int count(Stage stage) { return counts[stage.ordinal()]; }
        public long waitNanos(Stage stage) { return observedWaitNanos[stage.ordinal()]; }
    }
    private record Wait(Stage stage,long since) {}
    private static final int LIMIT=2048;
    private final Map<K,Wait> waiting=new HashMap<>();
    public Result sample(Iterable<K> first,Iterable<K> second,Predicate<K> visible,Function<K,Stage> stage,LongSupplier clock) {
        return sample(first,second,visible,stage,key->null,clock);
    }
    public Result sample(Iterable<K> first,Iterable<K> second,Predicate<K> visible,Function<K,Stage> stage,Function<K,Context> context,LongSupplier clock) {
        long now=clock.getAsLong(),deadline=now+200_000L;
        var seen=new HashSet<K>();var retained=new HashSet<K>();int inspected=0,shown=0;boolean partial=false;
        var examples=new java.util.ArrayList<Example>();int[] perStage=new int[Stage.values().length];
        int[] counts=new int[Stage.values().length];long[] ages=new long[counts.length];
        outer: for(var source:java.util.List.of(first,second))for(K key:source) {
            if(inspected>=LIMIT||(inspected%32==0&&inspected>0&&clock.getAsLong()>=deadline)){partial=true;break outer;}
            inspected++;if(!seen.add(key)||!visible.test(key))continue;
            shown++;Stage value=stage.apply(key);counts[value.ordinal()]++;
            if(value==Stage.READY){waiting.remove(key);continue;}
            retained.add(key);
            Wait old=waiting.get(key);
            if(old==null||old.stage()!=value){old=new Wait(value,now);waiting.put(key,old);}
            ages[value.ordinal()]=Math.max(ages[value.ordinal()],Math.max(0,now-old.since()));
            if(perStage[value.ordinal()]++<3)examples.add(new Example(key.toString(),value,Math.max(0,now-old.since()),context.apply(key)));
        }
        waiting.keySet().retainAll(retained);
        return new Result(inspected,shown,partial,counts,ages,java.util.List.copyOf(examples));
    }
    public int tracked() { return waiting.size(); }
    public void clear() { waiting.clear(); }
}
