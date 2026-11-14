package dev.farfield.diagnostics;

import dev.farfield.lod.hierarchy.LodNodeKey;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Measurement only (-Dfarfield.sectionTimeline=true): the latest time, in milliseconds
 * since start, at which every L0 section reached each {@link DisplayTrace.Stage}, fed from the DisplayTrace marks (all
 * sections, not a sample). {@link #report} takes the sections drawn in one frame and answers when their geometry last
 * changed, how long after the last of their 27 neighbours was committed, and which stage came last before it.
 */
public final class SectionTimeline {
    public static final boolean ENABLED=Boolean.getBoolean("farfield.sectionTimeline");
    private static final DisplayTrace.Stage[] STAGES=DisplayTrace.Stage.values();
    private static final long START=System.nanoTime();
    /** Per packed key: latest time of each stage (0 = never), then the RESIDENT count. */
    private static final ConcurrentHashMap<Long,int[]> TIMES=new ConcurrentHashMap<>();
    private SectionTimeline() {}

    static void mark(LodNodeKey key,DisplayTrace.Stage stage){
        if(key==null||key.level()!=0)return;long packed=key.packed();if(packed==LodNodeKey.UNPACKED)return;
        int now=(int)Math.max(1,(System.nanoTime()-START)/1_000_000L);
        var times=TIMES.computeIfAbsent(packed,ignored->new int[STAGES.length+2]);
        times[stage.ordinal()]=now;if(stage==DisplayTrace.Stage.RESIDENT)times[STAGES.length]++;
        // The first commit is kept apart: a section's cores can be sent again later, which moves the latest COMMITTED.
        if(stage==DisplayTrace.Stage.COMMITTED&&times[STAGES.length+1]==0)times[STAGES.length+1]=now;
    }
    private static int at(LodNodeKey key,DisplayTrace.Stage stage){var t=TIMES.get(key.packed());return t==null?0:t[stage.ordinal()];}

    /** Summary over {@code drawn} (level 0, more than 16 chunks from the camera chunk); times are seconds since start. */
    public static Map<String,Object> report(Collection<LodNodeKey> drawn,int cameraX,int cameraZ){
        var out=new LinkedHashMap<String,Object>();if(!ENABLED)return out;
        int resident=DisplayTrace.Stage.RESIDENT.ordinal(),committed=DisplayTrace.Stage.COMMITTED.ordinal();
        record Row(LodNodeKey key,int ready,int neighbours,int[] times,int dataComplete){}
        var rows=new ArrayList<Row>();
        for(var key:drawn){
            if(key.level()!=0||Math.max(Math.abs(key.x()-cameraX),Math.abs(key.z()-cameraZ))<=16)continue;var t=TIMES.get(key.packed());if(t==null||t[resident]==0)continue;
            int last=0,firstData=0;
            for(int dy=-1;dy<=1;dy++)for(int dz=-1;dz<=1;dz++)for(int dx=-1;dx<=1;dx++){
                var n=TIMES.get(new LodNodeKey(0,key.x()+dx,key.y()+dy,key.z()+dz).packed());
                if(n!=null){last=Math.max(last,n[committed]);firstData=Math.max(firstData,n[STAGES.length+1]);}
            }
            rows.add(new Row(key,t[resident],last,t.clone(),firstData));
        }
        rows.sort(Comparator.comparingInt(Row::ready));
        int[] readyBySec10=new int[40];for(var r:rows)readyBySec10[Math.min(39,r.ready()/10_000)]++;
        out.put("drawnL0",rows.size());
        // Data complete = the first commit of the last of the 27 neighbours; ready = the last geometry change.
        if(!rows.isEmpty()){
            int[] data=rows.stream().mapToInt(Row::dataComplete).sorted().toArray(),ready=rows.stream().mapToInt(Row::ready).sorted().toArray();
            java.util.function.IntFunction<String> pct=p->(data[Math.min(data.length-1,data.length*p/100)]/1000)+"/"+(ready[Math.min(ready.length-1,ready.length*p/100)]/1000);
            out.put("dataCompleteVsReady(s) p50 p90 p99 max",pct.apply(50)+" "+pct.apply(90)+" "+pct.apply(99)+" "+pct.apply(100));
            int rebuildWait=0;for(var r:rows)if(r.ready()-r.dataComplete()>10_000)rebuildWait++;
            out.put("readyMoreThan10sAfterData",rebuildWait);
        }
        out.put("lastResidentPer10s",Arrays.toString(readyBySec10));
        // The latest tenth: how long after the neighbourhood was complete, and which stage preceded the final change.
        int tail=Math.max(1,rows.size()/10);var late=rows.subList(rows.size()-tail,rows.size());
        long[] waitBuckets=new long[8];var lastStage=new TreeMap<String,Integer>();
        for(var r:late){
            int wait=r.ready()-r.neighbours();
            waitBuckets[wait<0?0:wait<2_000?1:wait<5_000?2:wait<10_000?3:wait<20_000?4:wait<40_000?5:wait<80_000?6:7]++;
            int best=-1,bestTime=0;
            for(int s=0;s<STAGES.length;s++)if(s!=resident&&s!=DisplayTrace.Stage.GPU_READY.ordinal()&&r.times()[s]<=r.ready()&&r.times()[s]>bestTime){best=s;bestTime=r.times()[s];}
            lastStage.merge(best<0?"none":STAGES[best].name(),1,Integer::sum);
        }
        out.put("lateTenthFromSec",late.isEmpty()?0:late.getFirst().ready()/1000);
        out.put("lateWaitAfterNeighbours(<0,<2,<5,<10,<20,<40,<80,>=80 s)",Arrays.toString(waitBuckets));
        out.put("lateLastStageBeforeFinal",lastStage.toString());
        var samples=new StringBuilder();
        for(int i=Math.max(0,late.size()-25);i<late.size();i++){
            var r=late.get(i);samples.append(r.key().x()-cameraX).append('/').append(r.key().y()).append('/').append(r.key().z()-cameraZ).append(" ready=").append(r.ready()/1000)
                    .append(" nbr=").append(r.neighbours()/1000).append(" res#=").append(r.times()[STAGES.length]);
            for(int s=0;s<STAGES.length;s++)if(r.times()[s]!=0)samples.append(' ').append(STAGES[s].name(),0,Math.min(6,STAGES[s].name().length())).append('=').append(r.times()[s]/1000);
            samples.append(" | ");
        }
        out.put("lateSamples",samples.toString());
        return out;
    }
}
