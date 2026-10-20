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
 * at its timeout. Owned by the serial I/O owner.
 */
public final class LiveRebuildScheduler {
    public enum Kind { COMPLETE, PARTIAL, FALLBACK, DROP }
    public record Decision(LodNodeKey key,Kind kind,Map<LodNodeKey,CoreSectionSource> cores) {}
    @FunctionalInterface public interface StoredRevision { long of(LodNodeKey key)throws IOException; }
    private record Pending(LodNodeKey key,long since) {}
    private final LiveCoreWindow window;
    private final int minSection,maxSection;
    private final long timeoutNanos;
    private final HashMap<LodNodeKey,Long> pending=new HashMap<>();
    private final ArrayDeque<Pending> order=new ArrayDeque<>();
    /** Eagerly built views still pending a refresh, with how many cores their eager build had. */
    private final HashMap<LodNodeKey,Integer> eager=new HashMap<>();
    private long eagerBuilds,unchangedRefreshes;

    public LiveRebuildScheduler(LiveCoreWindow window,int minY,int height,long timeoutNanos){
        if(timeoutNanos<1)throw new IllegalArgumentException("Positive debounce timeout required");
        this.window=Objects.requireNonNull(window);this.timeoutNanos=timeoutNanos;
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
            if(!pending.containsKey(view)){pending.put(view,now);order.addLast(new Pending(view,now));}
            if(completeInWindow(view)){pending.remove(view);eager.remove(view);decided.add(decide(view,stored));continue;}
            if(eager.containsKey(view)||!window.contains(view)||!urgent.test(view))continue;
            var decision=decide(view,stored);decided.add(decision);
            if(decision.kind()==Kind.PARTIAL){eager.put(view,decision.cores().size());eagerBuilds++;}
            else pending.remove(view);
        }
        return decided;
    }
    /** Views whose first touch is older than the timeout, oldest first, at most {@code limit}. */
    public List<Decision> expired(long now,int limit,StoredRevision stored)throws IOException{
        var decided=new ArrayList<Decision>();
        while(decided.size()<limit&&!order.isEmpty()){
            var head=order.peekFirst();var since=pending.get(head.key());
            if(since==null||since!=head.since()){order.pollFirst();continue;} // decided earlier, or touched again later
            if(now-since<timeoutNanos)break;
            order.pollFirst();pending.remove(head.key());
            var built=eager.remove(head.key());
            if(built!=null&&built==presentInWindow(head.key())){unchangedRefreshes++;continue;} // the eager build is still current
            decided.add(decide(head.key(),stored));
        }
        return decided;
    }
    public int pending(){return pending.size();}
    public long eagerBuilds(){return eagerBuilds;}
    public long unchangedRefreshes(){return unchangedRefreshes;}
    public void clear(){pending.clear();order.clear();eager.clear();}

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
