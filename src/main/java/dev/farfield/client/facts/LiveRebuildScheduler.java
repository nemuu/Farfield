package dev.farfield.client.facts;

import dev.farfield.lod.facts.CoreSectionSource;
import dev.farfield.lod.hierarchy.LodNodeKey;
import java.io.IOException;
import java.util.*;
import java.util.function.Predicate;

/**
 * Debounce for rebuilding live captures from {@link LiveCoreWindow}: a touched view is decided once its whole
 * in-dimension 27-section neighborhood is in the window, or when its first touch is older than the timeout.
 * A decision verifies every core against the stored revision, so a built neighborhood equals what storage
 * would return; anything held only in storage (older, evicted, legacy or remote data) falls back to the
 * storage path. An eager view (on screen and drawn by LOD) is built from a partial neighborhood at its first
 * touch with its center present, stays pending, and is rebuilt once complete or, if more neighbors arrived,
 * at its timeout. With a cooldown, a view rebuilt less than the cooldown ago is not rebuilt on every later
 * neighbor commit: changes are coalesced and the view is rebuilt once when its cooldown ends, from the newest
 * cores. Owned by the serial I/O owner.
 */
public final class LiveRebuildScheduler {
    public enum Kind { COMPLETE, PARTIAL, FALLBACK, DROP }
    public record Decision(LodNodeKey key,Kind kind,Map<LodNodeKey,CoreSectionSource> cores) {}
    @FunctionalInterface public interface StoredRevision { long of(LodNodeKey key)throws IOException; }
    private record Pending(LodNodeKey key,long deadline) {}
    private final LiveCoreWindow window;
    private final int minSection,maxSection;
    private final long timeoutNanos,cooldownNanos;
    /** Pending views and the time each must be decided by. */
    private final HashMap<LodNodeKey,Long> pending=new HashMap<>();
    private final PriorityQueue<Pending> order=new PriorityQueue<>(Comparator.comparingLong(Pending::deadline));
    /** When each recently built view was last decided, and the same in decision order for pruning. */
    private final HashMap<LodNodeKey,Long> lastBuilt=new HashMap<>();
    private final ArrayDeque<Pending> builtOrder=new ArrayDeque<>();
    private long cooldownDeferred;
    /** Eagerly built views still pending a refresh, with how many cores their eager build had. */
    private final HashMap<LodNodeKey,Integer> eager=new HashMap<>();
    private long eagerBuilds,unchangedRefreshes;
    private boolean previewEager;
    /**
     * Eager partial builds are previews that are drawn but not stored: a view whose eager build is still pending is
     * then always decided at its timeout, even with no neighbour added, so its stored result is built after all.
     */
    public void previewEager(boolean preview){previewEager=preview;}
    /** Whether the view's last decision was an eager partial build still awaiting its complete or timed-out rebuild. */
    public boolean eagerPending(LodNodeKey view){return eager.containsKey(view);}
    private long holdNanos;
    private final HashMap<LodNodeKey,Long> holdUntil=new HashMap<>();
    private long heldPartials,holdExpired;
    /**
     * A timed-out view whose neighborhood is still partial only because neighbors are not captured yet (nothing
     * newer in storage) keeps waiting, re-checked every debounce period, for at most {@code nanos} after its first
     * timeout; it is then built partial as before. The arrival of the last neighbor decides it at once. 0 disables.
     */
    public void holdPartial(long nanos){holdPartial(nanos,key->true);}
    /**
     * As {@link #holdPartial(long)}; a view is held only while some missing neighbour {@code mayArrive} (for example, lies
     * inside the streaming window): one whose missing neighbours can never come is decided at its timeout as before.
     */
    public void holdPartial(long nanos,java.util.function.Predicate<LodNodeKey> mayArrive){
        if(nanos<0)throw new IllegalArgumentException("Negative partial hold");holdNanos=nanos;this.mayArrive=Objects.requireNonNull(mayArrive);
    }
    private java.util.function.Predicate<LodNodeKey> mayArrive=key->true;
    private long unreachableNotHeld;
    public long unreachableNotHeld(){return unreachableNotHeld;}
    private boolean missingMayArrive(LodNodeKey view,Decision decision){
        for(int dy=-1;dy<=1;dy++){int y=view.y()+dy;if(!inside(y))continue;
            for(int dz=-1;dz<=1;dz++)for(int dx=-1;dx<=1;dx++){
                var at=new LodNodeKey(0,view.x()+dx,y,view.z()+dz);
                if(!decision.cores().containsKey(at)&&mayArrive.test(at))return true;
            }}
        return false;
    }
    /** Whether the view waits for a decision (debounce, cooldown or hold). */
    public boolean isPending(LodNodeKey view){return pending.containsKey(view);}
    public int countPending(java.util.function.Predicate<LodNodeKey> filter){int count=0;for(var key:pending.keySet())if(filter.test(key))count++;return count;}
    /** As {@link #countPending}, leaving out held views (already built partial, waiting only for neighbours to arrive). */
    public int countWaiting(java.util.function.Predicate<LodNodeKey> filter){
        int count=0;for(var key:pending.keySet())if(!holdUntil.containsKey(key)&&filter.test(key))count++;return count;
    }

    public LiveRebuildScheduler(LiveCoreWindow window,int minY,int height,long timeoutNanos){this(window,minY,height,timeoutNanos,0);}
    /** {@code cooldownNanos} 0 rebuilds a complete neighborhood on every commit that touches it. */
    public LiveRebuildScheduler(LiveCoreWindow window,int minY,int height,long timeoutNanos,long cooldownNanos){
        if(timeoutNanos<1)throw new IllegalArgumentException("Positive debounce timeout required");
        if(cooldownNanos<0)throw new IllegalArgumentException("Negative rebuild cooldown");
        this.window=Objects.requireNonNull(window);this.timeoutNanos=timeoutNanos;this.cooldownNanos=cooldownNanos;
        minSection=Math.floorDiv(minY,16);maxSection=Math.floorDiv(minY+height,16);
    }

    /** Views touched by a commit. Those whose neighborhood is now complete are decided immediately. */
    public List<Decision> touched(Collection<LodNodeKey> views,long now,StoredRevision stored)throws IOException{
        return touched(views,now,stored,view->false);
    }
    /** As {@link #touched(Collection,long,StoredRevision)}; views matching {@code urgent} do not wait for neighbors. */
    public List<Decision> touched(Collection<LodNodeKey> views,long now,StoredRevision stored,Predicate<LodNodeKey> urgent)throws IOException{
        var decided=new ArrayList<Decision>();
        for(var view:views){
            if(view.level()!=0||!inside(view.y()))continue;
            if(!pending.containsKey(view))schedule(view,now+timeoutNanos);
            if(completeInWindow(view)){
                var last=lastBuilt.get(view);
                // An eager build's first complete refresh is never delayed.
                if(last!=null&&!eager.containsKey(view)&&now-last<cooldownNanos){
                    if(pending.get(view)!=last+cooldownNanos){schedule(view,last+cooldownNanos);cooldownDeferred++;}
                    continue;
                }
                pending.remove(view);eager.remove(view);holdUntil.remove(view);decided.add(built(decide(view,stored),now));continue;
            }
            if(eager.containsKey(view)||!window.contains(view)||!urgent.test(view))continue;
            var decision=built(decide(view,stored),now);decided.add(decision);
            if(decision.kind()==Kind.PARTIAL){eager.put(view,decision.cores().size());eagerBuilds++;}
            else{pending.remove(view);holdUntil.remove(view);}
        }
        return decided;
    }
    /** Views whose deadline (debounce timeout or cooldown end) has passed, earliest first, at most {@code limit}. */
    public List<Decision> expired(long now,int limit,StoredRevision stored)throws IOException{
        var decided=new ArrayList<Decision>();
        while(decided.size()<limit&&!order.isEmpty()){
            var head=order.peek();var deadline=pending.get(head.key());
            if(deadline==null||deadline!=head.deadline()){order.poll();continue;} // decided earlier, or rescheduled
            if(now<deadline)break;
            order.poll();pending.remove(head.key());
            var built=eager.remove(head.key());
            if(built!=null&&!previewEager&&built==presentInWindow(head.key())){unchangedRefreshes++;holdUntil.remove(head.key());continue;} // the eager build is still current
            var decision=decide(head.key(),stored);
            if(holdNanos>0){
                long holdEnd=holdUntil.computeIfAbsent(head.key(),key->now+holdNanos);
                boolean reachable=decision.kind()==Kind.PARTIAL&&now<holdEnd&&missingMayArrive(head.key(),decision);
                if(decision.kind()==Kind.PARTIAL&&now<holdEnd&&!reachable)unreachableNotHeld++;
                if(reachable){
                    if(built!=null)eager.put(head.key(),built);
                    schedule(head.key(),Math.min(now+timeoutNanos,holdEnd));heldPartials++;continue;
                }
                if(holdUntil.remove(head.key())!=null&&decision.kind()==Kind.PARTIAL)holdExpired++;
            }
            decided.add(built(decision,now));
        }
        while(!builtOrder.isEmpty()&&now-builtOrder.peekFirst().deadline()>=cooldownNanos){
            var old=builtOrder.pollFirst();if(Long.valueOf(old.deadline()).equals(lastBuilt.get(old.key())))lastBuilt.remove(old.key());
        }
        return decided;
    }
    private void schedule(LodNodeKey view,long deadline){pending.put(view,deadline);order.add(new Pending(view,deadline));}
    /** Remembers when a view was last built, for the cooldown. */
    private Decision built(Decision decision,long now){
        if(cooldownNanos>0&&(decision.kind()==Kind.COMPLETE||decision.kind()==Kind.PARTIAL)){
            lastBuilt.put(decision.key(),now);builtOrder.addLast(new Pending(decision.key(),now));
        }
        return decision;
    }
    public int pending(){return pending.size();}
    public long eagerBuilds(){return eagerBuilds;}
    public long unchangedRefreshes(){return unchangedRefreshes;}
    public long cooldownDeferred(){return cooldownDeferred;}
    public long heldPartials(){return heldPartials;}
    public long holdExpired(){return holdExpired;}
    public int holding(){return holdUntil.size();}
    public void clear(){pending.clear();order.clear();eager.clear();lastBuilt.clear();builtOrder.clear();holdUntil.clear();}

    private boolean inside(int y){return y>=minSection&&y<maxSection;}
    private boolean completeInWindow(LodNodeKey view){
        for(int dy=-1;dy<=1;dy++){int y=view.y()+dy;if(!inside(y))continue;
            for(int dz=-1;dz<=1;dz++)for(int dx=-1;dx<=1;dx++)
                if(!window.contains(new LodNodeKey(0,view.x()+dx,y,view.z()+dz)))return false;}
        return true;
    }
    private int presentInWindow(LodNodeKey view){
        int present=0;
        for(int dy=-1;dy<=1;dy++){int y=view.y()+dy;if(!inside(y))continue;
            for(int dz=-1;dz<=1;dz++)for(int dx=-1;dx<=1;dx++)
                if(window.contains(new LodNodeKey(0,view.x()+dx,y,view.z()+dz)))present++;}
        return present;
    }
    private Decision decide(LodNodeKey view,StoredRevision stored)throws IOException{
        var cores=new LinkedHashMap<LodNodeKey,CoreSectionSource>();boolean complete=true;
        for(int dy=-1;dy<=1;dy++){int y=view.y()+dy;if(!inside(y))continue;
            for(int dz=-1;dz<=1;dz++)for(int dx=-1;dx<=1;dx++){
                var at=new LodNodeKey(0,view.x()+dx,y,view.z()+dz);
                var entry=window.get(at);long revision=stored.of(at);
                if(entry!=null&&entry.revision()==revision){cores.put(at,entry.core());continue;}
                // Storage holds a version the window does not: only the storage path reproduces it exactly.
                if(revision!=0)return new Decision(view,Kind.FALLBACK,Map.of());
                if(at.equals(view))return new Decision(view,Kind.DROP,Map.of()); // the center itself is not captured yet
                complete=false; // absent neighbor stays unknown, as on the storage path
            }}
        return new Decision(view,complete?Kind.COMPLETE:Kind.PARTIAL,Collections.unmodifiableMap(cores));
    }
}
