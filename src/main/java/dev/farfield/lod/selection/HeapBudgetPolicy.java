package dev.farfield.lod.selection;

/** Low-frequency owner-thread policy. Logical budgets are not measurements of JVM heap ownership. */
public final class HeapBudgetPolicy {
    public static final long MIB=1024L*1024,SECOND=1_000_000_000L;
    private long capacity=-1,lastRequested=-1,lastGc=-1,nextAdjustment,reliefSince=-1;
    private int highSamples;
    private boolean pressured;
    public record Decision(long requested,long baseLimit,long residentLimit,boolean pressured,boolean workLimited) {
        public String reason(){return pressured?"pressure":workLimited?"work":residentLimit<requested?"limited":"normal";}
        public boolean optionalAllowed(){return !pressured&&!workLimited;}
    }
    /** Reserve for the game/server plus transient work and a GC evacuation margin. */
    public static long residentLimit(long requested,long heapMax,boolean integrated,long workLimit) {
        if(requested<0||heapMax<=0||workLimit<0)throw new IllegalArgumentException("Invalid heap budget");
        long gameReserve=Math.min((integrated?3072L:2048L)*MIB,heapMax/2);
        long headroom=Math.max(512*MIB,heapMax/10);
        return Math.min(requested,Math.max(8*MIB,heapMax-gameReserve-headroom-workLimit-16*MIB));
    }
    public Decision update(long now,long requested,long heapMax,long heapUsed,long afterGc,long gcEnd,
                           boolean integrated,long resident,long workUsed,long workLimit) {
        long heapCeiling=residentLimit(Long.MAX_VALUE,heapMax,integrated,workLimit),base=Math.min(requested,heapCeiling);
        if(capacity<0||requested!=lastRequested&&!pressured)capacity=base;
        capacity=Math.min(capacity,base);lastRequested=requested;
        boolean fresh=gcEnd>lastGc&&afterGc>=0;if(fresh)lastGc=gcEnd;
        boolean high=fresh&&afterGc>=heapMax-heapMax/7;
        boolean critical=heapUsed>=heapMax-heapMax/50;
        if(high||critical)highSamples++;else if(fresh||heapUsed<heapMax*3/4)highSamples=0;
        if(highSamples>=2)pressured=true;
        if(pressured&&(high||critical)){
            reliefSince=-1;
            if(fresh&&now>=nextAdjustment){
                capacity=Math.max(Math.min(base,64*MIB),Math.min(capacity-256*MIB,resident-128*MIB));
                nextAdjustment=now+5*SECOND;
            }
        }else if(heapUsed<heapMax*4/5&&(afterGc<0||afterGc<heapMax*3/4)){
            if(reliefSince<0)reliefSince=now;
            if(now-reliefSince>=10*SECOND){
                pressured=false;highSamples=0;
                if(now>=nextAdjustment){capacity=Math.min(base,capacity+128*MIB);nextAdjustment=now+5*SECOND;}
            }
        }else reliefSince=-1;
        return new Decision(requested,heapCeiling,capacity,pressured,workLimit>0&&workUsed>=workLimit*7/8);
    }
    public void reset(){capacity=lastRequested=lastGc=reliefSince=-1;nextAdjustment=0;highSamples=0;pressured=false;}
}
