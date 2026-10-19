package dev.farfield.diagnostics;

import dev.farfield.lod.hierarchy.LodNodeKey;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

/**
 * Opt-in (-Dfarfield.liveProbe=true) stage-0 measurements for rebuilding live captures from memory:
 * in-memory core size, whether a view's 27-section neighborhood is complete when a commit touches it, and how
 * long a "wait until complete" debounce would delay it. Read-only; called by the serial I/O owner only.
 */
public final class LiveRebuildProbe {
    private static volatile boolean enabled=Boolean.getBoolean("farfield.liveProbe");
    private static Object owner;
    private static long origin;
    private static final Set<LodNodeKey> committed=new HashSet<>();
    private static final Map<LodNodeKey,long[]> views=new HashMap<>(); // firstTrigger, complete (0 = never), triggers, missingAtFirst
    private static long cores,coreSourceBytes,coreSourceMax,coreRawBytes,coreCompressedBytes,triggers,completeTriggers;
    private static final long[] sourceBuckets=new long[8];
    private LiveRebuildProbe() {}

    public static boolean enabled(){return enabled;}

    /** One committed core batch: sizes of the committed cores and the views their halos touch. */
    public static synchronized void committed(Object session,int minY,int height,List<long[]> coreSizes,
                                              Collection<LodNodeKey> keys,Collection<LodNodeKey> touched,long nowNanos){
        if(!enabled)return;
        // Origin one nanosecond early: zero stays reserved for "never complete".
        if(owner!=session){owner=session;origin=nowNanos-1;committed.clear();views.clear();}
        for(var size:coreSizes){
            cores++;coreSourceBytes+=size[0];coreSourceMax=Math.max(coreSourceMax,size[0]);coreRawBytes+=size[1];coreCompressedBytes+=size[2];
            sourceBuckets[Math.min(sourceBuckets.length-1,Math.max(0,63-Long.numberOfLeadingZeros(Math.max(1,size[0]>>10))))]++;
        }
        committed.addAll(keys);
        int minSection=Math.floorDiv(minY,16),maxSection=Math.floorDiv(minY+height,16);
        for(var view:touched){
            var state=views.get(view);
            int missing=missingNeighbors(view,minSection,maxSection);
            if(state==null){state=new long[]{nowNanos-origin,0,0,missing};views.put(view,state);}
            state[2]++;triggers++;
            if(missing==0){completeTriggers++;if(state[1]==0)state[1]=nowNanos-origin;}
        }
    }
    private static int missingNeighbors(LodNodeKey view,int minSection,int maxSection){
        int missing=0;
        for(int dy=-1;dy<=1;dy++){int y=view.y()+dy;if(y<minSection||y>=maxSection)continue;
            for(int dz=-1;dz<=1;dz++)for(int dx=-1;dx<=1;dx++)if(!committed.contains(new LodNodeKey(0,view.x()+dx,y,view.z()+dz)))missing++;}
        return missing;
    }

    public static synchronized void write(Path file)throws IOException{
        if(!enabled)return;
        var delays=new ArrayList<Double>();long never=0,completeAtFirst=0;var neverMissing=new TreeMap<Integer,Integer>();var firstMissing=new TreeMap<Integer,Integer>();
        var triggerCounts=new ArrayList<Long>();
        for(var state:views.values()){
            firstMissing.merge((int)state[3],1,Integer::sum);triggerCounts.add(state[2]);
            if(state[3]==0)completeAtFirst++;
            if(state[1]==0){never++;neverMissing.merge(missingNeighbors0(state),1,Integer::sum);}
            else delays.add((state[1]-state[0])/1e9);
        }
        Collections.sort(delays);Collections.sort(triggerCounts);
        var out=new StringBuilder("{");
        out.append("\"cores\":").append(cores).append(",\"coreSourceBytesMean\":").append(cores==0?0:coreSourceBytes/cores)
           .append(",\"coreSourceBytesMax\":").append(coreSourceMax).append(",\"coreSourceBytesTotal\":").append(coreSourceBytes)
           .append(",\"coreRawBytesMean\":").append(cores==0?0:coreRawBytes/cores).append(",\"coreCompressedBytesMean\":").append(cores==0?0:coreCompressedBytes/cores)
           .append(",\"coreSourceKiBLog2Buckets\":").append(Arrays.toString(sourceBuckets))
           .append(",\"views\":").append(views.size()).append(",\"triggers\":").append(triggers).append(",\"completeTriggers\":").append(completeTriggers)
           .append(",\"viewsCompleteAtFirstTrigger\":").append(completeAtFirst).append(",\"viewsEverComplete\":").append(delays.size())
           .append(",\"viewsNeverComplete\":").append(never)
           .append(",\"completionDelaySeconds\":{").append(percentiles(delays)).append('}')
           .append(",\"completedWithin\":{");
        double[] limits={0.1,0.25,0.5,1,2,5,10};
        for(int i=0;i<limits.length;i++){double limit=limits[i];if(i>0)out.append(',');out.append('"').append(limit).append("s\":").append(delays.stream().filter(d->d<=limit).count());}
        out.append("},\"triggersPerView\":{").append(percentilesLong(triggerCounts)).append('}')
           .append(",\"missingAtFirstTrigger\":").append(json(firstMissing)).append("}");
        Files.writeString(file,out,StandardCharsets.UTF_8);
    }
    private static int missingNeighbors0(long[] state){return (int)state[3];}
    private static String percentiles(List<Double> sorted){
        if(sorted.isEmpty())return "";
        return String.format(Locale.ROOT,"\"p50\":%.3f,\"p90\":%.3f,\"p95\":%.3f,\"p99\":%.3f,\"max\":%.3f",
                at(sorted,.5),at(sorted,.9),at(sorted,.95),at(sorted,.99),sorted.getLast());
    }
    private static String percentilesLong(List<Long> sorted){
        if(sorted.isEmpty())return "";
        return "\"p50\":"+sorted.get(index(sorted,.5))+",\"p90\":"+sorted.get(index(sorted,.9))+",\"p99\":"+sorted.get(index(sorted,.99))+",\"max\":"+sorted.getLast();
    }
    private static double at(List<Double> sorted,double q){return sorted.get(index(sorted,q));}
    private static int index(List<?> sorted,double q){return Math.min(sorted.size()-1,(int)(sorted.size()*q));}
    private static String json(Map<Integer,Integer> map){
        var out=new StringBuilder("{");boolean first=true;
        for(var e:map.entrySet()){if(!first)out.append(',');first=false;out.append('"').append(e.getKey()).append("\":").append(e.getValue());}
        return out.append('}').toString();
    }
    static synchronized void resetForTest(boolean on){enabled=on;owner=null;origin=0;committed.clear();views.clear();
        cores=coreSourceBytes=coreSourceMax=coreRawBytes=coreCompressedBytes=triggers=completeTriggers=0;Arrays.fill(sourceBuckets,0);}
}
