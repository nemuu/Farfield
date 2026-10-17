package dev.farfield.server.generation;

import java.util.ArrayDeque;
import java.util.HashSet;
import java.util.Objects;
import java.util.Set;
import java.util.List;
import java.util.function.Function;
import java.util.function.BiPredicate;
import java.util.function.Predicate;

/** Owner-thread area feeder. Memory is bounded by area count and admitted columns, not radius. */
public final class ManualGenerationQueue<L> {
    public record Column<L>(L level, int x, int z) {}
    private record Plan<L>(L level, GenerationArea area, GenerationArea.Cursor cursor) {}
    public record PlanState<L>(L level,GenerationArea area,long next) {}
    public record Snapshot<L>(List<PlanState<L>> plans,List<Column<L>> outstanding,List<Column<L>> failures,
                              long total,long completed,long failed,long cancelled,long revision) {
        public Snapshot { plans=List.copyOf(plans);outstanding=List.copyOf(outstanding);failures=List.copyOf(failures); }
        public <T> Snapshot<T> map(Function<L,T> convert){
            return new Snapshot<>(plans.stream().map(p->new PlanState<>(convert.apply(p.level),p.area,p.next)).toList(),
                    outstanding.stream().map(c->new Column<>(convert.apply(c.level),c.x,c.z)).toList(),
                    failures.stream().map(c->new Column<>(convert.apply(c.level),c.x,c.z)).toList(),total,completed,failed,cancelled,revision);
        }
    }
    private final int maxAreas, lookahead;
    private final ArrayDeque<Plan<L>> plans = new ArrayDeque<>();
    private final Set<Column<L>> outstanding = new HashSet<>();
    private final ArrayDeque<Column<L>> replay=new ArrayDeque<>(),failures=new ArrayDeque<>();
    private long total, completed, failed, cancelled;
    private long revision;

    public ManualGenerationQueue(int maxAreas, int lookahead) {
        if (maxAreas < 1 || lookahead < 1) throw new IllegalArgumentException("Invalid manual queue bounds");
        this.maxAreas = maxAreas; this.lookahead = lookahead;
    }

    public boolean offer(L level, GenerationArea area) {
        Objects.requireNonNull(level); Objects.requireNonNull(area);
        for (var plan : plans) if (plan.level.equals(level) && plan.area.equals(area)) return true;
        if (plans.size() == maxAreas) return false;
        total = Math.addExact(total, area.columns());
        plans.addLast(new Plan<>(level, area, area.cursor()));
        revision++;
        return true;
    }

    /** A rejected column stays at the cursor; completion, not admission, advances progress. */
    public void pump(BiPredicate<L, GenerationArea> valid, Predicate<Column<L>> admit) {
        while(!replay.isEmpty()){
            var column=replay.getFirst();
            if(!valid.test(column.level,new GenerationArea(column.x,column.z,0))){outstanding.remove(column);cancelled++;revision++;replay.removeFirst();continue;}
            if(!admit.test(column))return;
            replay.removeFirst();
        }
        while (outstanding.size() < lookahead && !plans.isEmpty()) {
            var plan = plans.getFirst();
            if (!plan.cursor.hasNext()) {
                if (!outstanding.isEmpty()) return;
                plans.removeFirst();
                revision++;
                continue;
            }
            if (!valid.test(plan.level, plan.area)) {
                cancelled += plan.cursor.skipRemaining();
                revision++;
                continue;
            }
            var position = plan.cursor.peek();
            var column = new Column<>(plan.level, position.x(), position.z());
            if (!admit.test(column)) return;
            outstanding.add(column);
            plan.cursor.advance();
            revision++;
        }
    }

    public boolean contains(L level, int x, int z) { return outstanding.contains(new Column<>(level, x, z)); }
    public void finish(L level, int x, int z, boolean success) {
        if (!outstanding.remove(new Column<>(level, x, z))) return;
        replay.remove(new Column<>(level,x,z));revision++;
        if (success) completed++; else {failed++;failures.addLast(new Column<>(level,x,z));if(failures.size()>64)failures.removeFirst();}
        if (outstanding.isEmpty() && !plans.isEmpty() && !plans.getFirst().cursor.hasNext()) plans.removeFirst();
    }
    public void cancel() {
        cancelled += remaining();
        plans.clear(); outstanding.clear();
        replay.clear();revision++;
    }
    public long total() { return total; }
    public long completed() { return completed; }
    public long failed() { return failed; }
    public long cancelled() { return cancelled; }
    public long remaining() { return total - completed - failed - cancelled; }
    public int areas() { return plans.size(); }
    public int inFlight() { return outstanding.size(); }
    public long revision(){return revision;}
    public Snapshot<L> snapshot(){
        return new Snapshot<>(plans.stream().map(p->new PlanState<>(p.level,p.area,p.cursor.emitted())).toList(),
                List.copyOf(outstanding),List.copyOf(failures),total,completed,failed,cancelled,revision);
    }
    public void restore(Snapshot<L> state){
        if(state.plans.size()>maxAreas||state.outstanding.size()>lookahead||state.failures.size()>64
                ||state.total<0||state.completed<0||state.failed<0||state.cancelled<0||state.revision<0)
            throw new IllegalArgumentException("Invalid saved manual plan");
        var restored=new ArrayDeque<Plan<L>>();long remaining=state.outstanding.size();
        for(var plan:state.plans){Objects.requireNonNull(plan.level);var cursor=plan.area.cursor(plan.next);remaining=Math.addExact(remaining,cursor.remaining());restored.add(new Plan<>(plan.level,plan.area,cursor));}
        if(Math.addExact(Math.addExact(state.completed,state.failed),Math.addExact(state.cancelled,remaining))!=state.total
                ||new HashSet<>(state.outstanding).size()!=state.outstanding.size())throw new IllegalArgumentException("Saved progress does not balance");
        for(var column:state.outstanding)if(restored.isEmpty()||!restored.getFirst().level.equals(column.level)
                ||column.x<restored.getFirst().area.minX()||column.x>restored.getFirst().area.maxX()
                ||column.z<restored.getFirst().area.minZ()||column.z>restored.getFirst().area.maxZ())throw new IllegalArgumentException("In-flight column outside current plan");
        plans.clear();plans.addAll(restored);outstanding.clear();outstanding.addAll(state.outstanding);replay.clear();replay.addAll(state.outstanding);
        failures.clear();failures.addAll(state.failures);total=state.total;completed=state.completed;failed=state.failed;cancelled=state.cancelled;revision=state.revision;
    }
}
