package dev.farfield.client.cache;

import dev.farfield.lod.hierarchy.LodNodeKey;
import java.util.*;
import java.util.function.*;

/** Owner-thread observations. Node progress is not a percentage of screen pixels. */
public final class RecoveryProgress {
    private static final int MAX_TRACKED=32_768;
    private final LongSupplier clock;
    private final long started;
    private final Map<LodNodeKey,Long> waiting=new HashMap<>();
    private Set<LodNodeKey> target=Set.of();
    private Map<String,Integer> stages=Map.of();
    private Map<String,Double> ages=Map.of();
    private long firstReady=-1,ninetyFive=-1,allReady=-1;
    private int ready;
    private int targetOmitted;
    public RecoveryProgress(){this(System::nanoTime);}
    RecoveryProgress(LongSupplier clock){this.clock=clock;started=clock.getAsLong();}
    public void observe(Set<LodNodeKey> demand,Predicate<LodNodeKey> visible,Function<LodNodeKey,String> stage,boolean completeIndex){
        long now=clock.getAsLong();
        if(target.isEmpty()&&completeIndex&&!demand.isEmpty()){
            target=Set.copyOf(demand.stream().limit(MAX_TRACKED).toList());targetOmitted=demand.size()-target.size();
        }
        var counts=new HashMap<String,Integer>();var oldest=new HashMap<String,Double>();
        waiting.keySet().removeIf(key->!demand.contains(key)||!visible.test(key)||stage.apply(key).equals("READY"));
        for(var key:demand)if(visible.test(key)){
            String state=stage.apply(key);if(state.equals("READY")){if(firstReady<0)firstReady=now-started;continue;}
            if(waiting.size()<MAX_TRACKED)waiting.putIfAbsent(key,now);
            long since=waiting.getOrDefault(key,now);counts.merge(state,1,Integer::sum);oldest.merge(state,(now-since)/1e6,Math::max);
        }
        stages=Map.copyOf(counts);ages=Map.copyOf(oldest);ready=0;
        for(var key:target)if(stage.apply(key).equals("READY"))ready++;
        if(!target.isEmpty()){
            if(ninetyFive<0&&ready>=Math.ceil(target.size()*.95))ninetyFive=now-started;
            if(allReady<0&&ready==target.size())allReady=now-started;
        }
    }
    public Map<String,Object> stats(){
        var result=new LinkedHashMap<String,Object>(Map.of("recoverySessionMs",(clock.getAsLong()-started)/1e6,"recoveryVisibleWaiting",waiting.size(),
                "recoveryVisibleStages",stages,"recoveryStageOldestMs",ages,
                "recoveryFixedTargetNodes",target.size(),"recoveryFixedReadyNodes",ready,
                "recoveryFirstReadyMs",firstReady<0?-1:firstReady/1e6,"recovery95Ms",ninetyFive<0?-1:ninetyFive/1e6,
                "recoveryAllMs",allReady<0?-1:allReady/1e6));
        result.put("recoveryTargetOmitted",targetOmitted);result.put("recoveryMetadataBytes",128L*(waiting.size()+target.size()));return Map.copyOf(result);
    }
}
