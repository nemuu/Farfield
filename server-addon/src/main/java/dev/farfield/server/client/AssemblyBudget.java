package dev.farfield.server.client;

/** Client-owner state. Frames consume a tick's shared quota; only ticks replenish it. */
final class AssemblyBudget {
    // Full-height continuations may coalesce cheap sections into fewer WAL round trips.
    // The shared tick allowance and the assembler's 8 ms slice remain unchanged.
    /** Fast supply (farfield.server.fastPreview) lets the serial assembler use a whole core: native supply outruns 16 sections per tick. */
    private static final boolean FAST=dev.farfield.server.FastDefaults.supply();
    /** Fast supply assembles on this many threads (farfield.server.assemblyThreads); the tick allowance scales with them. */
    static final int THREADS=FAST?Math.clamp(Integer.getInteger("farfield.server.assemblyThreads",Math.max(2,Runtime.getRuntime().availableProcessors()/4)),0,8):0;
    static final int MAX_SECTIONS=FAST?48*Math.max(1,THREADS):16,BATCH_SECTIONS=FAST?16:8;
    static final long BATCH_NANOS=FAST?16_000_000L:8_000_000L,TICK_NANOS=FAST?50_000_000L*Math.max(1,THREADS):20_000_000L;
    private final int maxSections,batchSections;
    private final long tickNanos;
    private double nanosPerSection=5_000_000;
    private int spent,remaining=4;
    private long measuredSections,measuredNanos;
    AssemblyBudget(){this(FAST,THREADS);}
    AssemblyBudget(boolean fast,int threads){
        this.maxSections=fast?48*Math.max(1,threads):16;
        this.batchSections=fast?16:8;
        this.tickNanos=fast?50_000_000L*Math.max(1,threads):20_000_000L;
    }
    void beginTick(){spent=0;remaining=quota();}
    int remaining(){return remaining;}
    int claim(int requested){int count=Math.min(Math.min(batchSections,remaining),requested);spent+=count;remaining-=count;return count;}
    void unused(int reserved,boolean sameTick){
        if(reserved<0||reserved>batchSections)throw new IllegalArgumentException("Invalid assembly refund");
        if(sameTick){spent-=reserved;remaining=Math.min(remaining+reserved,Math.max(0,quota()-spent));}
    }
    void sample(int reserved,int sections,long nanos,boolean sameTick){
        if(sections<1||reserved<sections||reserved>batchSections||nanos<0)throw new IllegalArgumentException("Invalid assembly sample");
        // A timed slice may stop early. Refund only its own tick; never add old credits to a new tick.
        if(sameTick){spent-=reserved-sections;remaining+=reserved-sections;}
        double cost=Math.max(1,(double)nanos/sections);measuredSections+=sections;measuredNanos+=nanos;
        // Wall time includes GC/descheduling. Work slower than the conservative four-section
        // floor cannot lower that floor further; do not let one pause poison later fast work.
        double bounded=Math.min(cost,(double)tickNanos/4);
        nanosPerSection=nanosPerSection*.75+bounded*.25;
        remaining=Math.min(remaining,Math.max(0,quota()-spent));
        if(cost>tickNanos/4)remaining=0;
    }
    private int quota(){return (int)Math.clamp((long)(tickNanos/nanosPerSection),4,maxSections);}
    String status(){return "assemblyQuota="+quota()+", sectionEstimateUs="+(long)(nanosPerSection/1000)+", sectionMeanUs="+(measuredSections==0?0:measuredNanos/measuredSections/1000);}
}
