package dev.farfield.server;

/** Saved hierarchy discovery must not flood a newly generating world's I/O owner. */
public final class CoarseProbeBudget {
    private long next;
    public int limit(long tick,boolean fast){return fast?4:tick>=next?1:0;}
    public void admitted(long tick,boolean fast){if(!fast)next=tick+2;}
    /** Only a completed save can make a negative saved-source result worth revisiting. */
    public static long changedRetry(long tick,long due,boolean saved){return saved?Math.min(due,tick+20):due;}
}
