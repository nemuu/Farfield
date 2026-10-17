package dev.farfield.server.generation;

import java.util.*;
import java.util.function.*;

/** One world-wide manual task. The area feeder remains bounded independently of its radius. */
public final class ManualGenerationTask<L> {
    public record Info<L>(UUID id,L level,GenerationArea area,boolean paused,long verifyThrough){
        public Info { Objects.requireNonNull(id);Objects.requireNonNull(level);Objects.requireNonNull(area);if(verifyThrough<0||verifyThrough>area.columns())throw new IllegalArgumentException("Invalid recovery boundary"); }
        public <T>Info<T> map(Function<L,T> convert){return new Info<>(id,convert.apply(level),area,paused,verifyThrough);}
    }
    public record State<L>(ManualGenerationQueue.Snapshot<L> queue,Info<L> info){
        public <T>State<T> map(Function<L,T> convert){return new State<>(queue.map(convert),info==null?null:info.map(convert));}
    }
    private final ManualGenerationQueue<L> queue=new ManualGenerationQueue<>(1,16);
    private Info<L> info;
    public boolean active(){return queue.remaining()>0||queue.inFlight()>0;}
    public boolean paused(){return info!=null&&info.paused;}
    public boolean verifying(){return info!=null&&queue.completed()+queue.failed()<info.verifyThrough;}
    public Info<L> info(){return info;}
    public UUID id(){return info==null?null:info.id;}
    public boolean offer(L level,GenerationArea area){
        Objects.requireNonNull(level);Objects.requireNonNull(area);
        if(active())return false;
        queue.restore(new ManualGenerationQueue.Snapshot<>(List.of(),List.of(),List.of(),0,0,0,0,queue.revision()+1));
        info=new Info<>(UUID.randomUUID(),level,area,false,0);
        return queue.offer(level,area);
    }
    public void pump(BiPredicate<L,GenerationArea> valid,Predicate<ManualGenerationQueue.Column<L>> admit){if(!paused())queue.pump(valid,admit);}
    public boolean contains(L level,int x,int z){return queue.contains(level,x,z);}
    public void finish(UUID task,L level,int x,int z,boolean success){if(task!=null&&task.equals(id()))queue.finish(level,x,z,success);}
    public void pause(boolean value){if(info!=null)info=new Info<>(info.id,info.level,info.area,value,info.verifyThrough);}
    public void cancel(){queue.cancel();}
    public long total(){return queue.total();}public long completed(){return queue.completed();}public long failed(){return queue.failed();}
    public long cancelled(){return queue.cancelled();}public long remaining(){return queue.remaining();}public int inFlight(){return queue.inFlight();}
    public int areas(){return active()?1:0;}public long revision(){return queue.revision();}
    public State<L> snapshot(){return new State<>(queue.snapshot(),info);}
    public void restore(State<L> state){
        var q=state.queue;var i=state.info;
        if(q.plans().size()>1||(q.total()>0||!q.plans().isEmpty())&&i==null||i!=null&&q.total()!=i.area.columns())throw new IllegalArgumentException("Invalid single task identity");
        if(!q.plans().isEmpty()&&(!q.plans().getFirst().level().equals(i.level)||!q.plans().getFirst().area().equals(i.area)))throw new IllegalArgumentException("Task/feeder mismatch");
        queue.restore(q);info=i;
    }
    /** v1 counters were cumulative. Preserve exact progress only when it can be attributed to the head. */
    public static <L>State<L> migrate(ManualGenerationQueue.Snapshot<L> old,boolean paused){
        if(old.plans().isEmpty())return new State<>(new ManualGenerationQueue.Snapshot<>(List.of(),List.of(),List.of(),0,0,0,0,old.revision()+1),null);
        var head=old.plans().getFirst();long total=0;boolean tailsUntouched=true;
        for(int n=0;n<old.plans().size();n++){var p=old.plans().get(n);total=Math.addExact(total,p.area().columns());if(n>0&&p.next()!=0)tailsUntouched=false;}
        boolean exact=tailsUntouched&&total==old.total()&&head.next()-old.outstanding().size()==old.completed()+old.failed()+old.cancelled();
        var q=exact?new ManualGenerationQueue.Snapshot<>(List.of(head),old.outstanding(),old.failures(),head.area().columns(),old.completed(),old.failed(),old.cancelled(),old.revision()+1)
                :new ManualGenerationQueue.Snapshot<>(List.of(new ManualGenerationQueue.PlanState<>(head.level(),head.area(),0)),List.of(),List.of(),head.area().columns(),0,0,0,old.revision()+1);
        return new State<>(q,new Info<>(UUID.randomUUID(),head.level(),head.area(),paused,exact?0:head.next()));
    }
}
