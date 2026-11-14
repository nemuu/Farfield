package dev.farfield.diagnostics;

import dev.farfield.lod.hierarchy.LodNodeKey;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLongArray;

/**
 * Opt-in (-Dfarfield.bakeRepeats=true): every section bake by key, neighbourhood revision and path, to tell repeated
 * bakes of unchanged input (same revision) from rebuilds after a neighbour changed (new revision), per pair of paths
 * (previous bake, this bake), with the gap between them.
 */
public final class BakeRepeats {
    private BakeRepeats(){}
    public static final boolean ENABLED=Boolean.getBoolean("farfield.bakeRepeats");
    public enum Kind { PREVIEW, LIVE, SAVED }
    private static final Kind[] KINDS=Kind.values();
    /** Per key: {bakes, last revision, last kind, last time (ms since start)}. */
    private static final ConcurrentHashMap<Long,long[]> KEYS=new ConcurrentHashMap<>();
    /** [previous kind][this kind][0 same revision, 1 new revision] */
    private static final AtomicLongArray PAIRS=new AtomicLongArray(KINDS.length*KINDS.length*2);
    /** [0 same, 1 new][gap bucket: under 5 s, 5-30 s, over 30 s] */
    private static final AtomicLongArray GAPS=new AtomicLongArray(6);
    private static final AtomicLongArray FIRST=new AtomicLongArray(KINDS.length);
    private static final long START=System.nanoTime();

    public static void record(LodNodeKey key,long revision,Kind kind){
        if(!ENABLED||key.level()!=0)return;
        long now=(System.nanoTime()-START)/1_000_000;
        long[] previous=new long[4];boolean first;
        var entry=KEYS.computeIfAbsent(key.packed(),k->new long[]{0,0,-1,0});
        synchronized(entry){
            first=entry[0]==0;System.arraycopy(entry,0,previous,0,4);
            entry[0]++;entry[1]=revision;entry[2]=kind.ordinal();entry[3]=now;
        }
        if(first){FIRST.incrementAndGet(kind.ordinal());return;}
        int same=previous[1]==revision?0:1;
        PAIRS.incrementAndGet(((int)previous[2]*KINDS.length+kind.ordinal())*2+same);
        long gap=now-previous[3];
        GAPS.incrementAndGet(same*3+(gap<5_000?0:gap<30_000?1:2));
    }

    public static Map<String,Object> report(){
        var out=new LinkedHashMap<String,Object>();
        long keys=KEYS.size(),bakes=0;long[] histogram=new long[5];
        for(var entry:KEYS.values()){long count;synchronized(entry){count=entry[0];}bakes+=count;histogram[(int)Math.min(4,count)]++;}
        out.put("keys",keys);out.put("bakes",bakes);
        out.put("keysBaked1/2/3/4+",histogram[1]+"/"+histogram[2]+"/"+histogram[3]+"/"+histogram[4]);
        var first=new StringBuilder();for(var k:KINDS)first.append(k).append('=').append(FIRST.get(k.ordinal())).append(' ');
        out.put("firstBakes",first.toString().trim());
        var repeats=new StringBuilder();
        for(var from:KINDS)for(var to:KINDS){
            long same=PAIRS.get((from.ordinal()*KINDS.length+to.ordinal())*2),changed=PAIRS.get((from.ordinal()*KINDS.length+to.ordinal())*2+1);
            if(same+changed>0)repeats.append(from).append('>').append(to).append(" same=").append(same).append(" new=").append(changed).append("; ");
        }
        out.put("repeats(previous>this)",repeats.toString().trim());
        out.put("gapsSame(<5s/5-30s/>30s)",GAPS.get(0)+"/"+GAPS.get(1)+"/"+GAPS.get(2));
        out.put("gapsNew(<5s/5-30s/>30s)",GAPS.get(3)+"/"+GAPS.get(4)+"/"+GAPS.get(5));
        return out;
    }
}
