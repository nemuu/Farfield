package dev.farfield.client.render;

import java.util.ArrayList;
import java.util.function.LongConsumer;

/** Render-thread buffer-owned views. Never evict a view that recorded commands may still reference. */
public final class TexelBufferViews {
    public static final int LIMIT=8;
    private int format;
    private long offset,range,handle;
    private ArrayList<Entry> extra;
    private boolean retired;
    private record Entry(int format,long offset,long range,long handle) {}

    public long find(int format,long offset,long range){
        if(retired)return 0;
        if(handle!=0&&this.format==format&&this.offset==offset&&this.range==range)return handle;
        if(extra!=null)for(var e:extra)if(e.format==format&&e.offset==offset&&e.range==range)return e.handle;
        return 0;
    }
    /** False leaves ownership with the caller's existing deferred-destruction path. */
    public boolean remember(int format,long offset,long range,long handle){
        if(retired||handle==0||find(format,offset,range)!=0)return false;
        if(this.handle==0){this.format=format;this.offset=offset;this.range=range;this.handle=handle;return true;}
        if(extra==null)extra=new ArrayList<>(LIMIT-1);
        if(extra.size()==LIMIT-1)return false;
        extra.add(new Entry(format,offset,range,handle));return true;
    }
    /** Called at physical buffer destruction, after the backend's existing GPU completion boundary. */
    public void destroy(LongConsumer destroy){
        if(retired)return;
        retired=true;
        long first=handle;var remaining=extra;handle=0;extra=null;
        if(first!=0)destroy.accept(first);
        if(remaining!=null)for(var entry:remaining)destroy.accept(entry.handle);
    }

    private static final boolean METRICS=Boolean.getBoolean("farfield.texelViewCacheMetrics");
    private static long hits,creates,retained,destroyed;
    private static int scopeDepth;
    public static void beginScope(){scopeDepth++;}
    public static void endScope(){if(scopeDepth>0)scopeDepth--;}
    public static boolean inScope(){return scopeDepth>0;}
    public record Metrics(long hits,long creates,long retained,long destroyed) {}
    public static Metrics metrics(){return new Metrics(hits,creates,retained,destroyed);}
    public static void hit(){if(METRICS)hits++;}
    public static void created(){if(METRICS)creates++;}
    public static void retained(){if(METRICS)retained++;}
    public static void destroyed(){if(METRICS)destroyed++;}
}
