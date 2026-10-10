package dev.farfield.client.render;

/** Shared handoff policy and packed draw ABI; no renderer or Minecraft state. */
public final class LodHandoff {
    public static final float SPLIT_AREA_FACTOR=1.21f,MERGE_AREA_FACTOR=.81f;
    public static final int DURATION_MILLIS=150,REQUEST_INTERVAL_MILLIS=120;
    public static final int ACTIVE=256,FINE=512,NODE_BITS=18,NODE_MASK=(1<<NODE_BITS)-1;
    private LodHandoff(){}

    public static boolean wantsChildren(boolean previouslySplit,double areaRatio){
        return areaRatio>(previouslySplit?MERGE_AREA_FACTOR:SPLIT_AREA_FACTOR);
    }
    /** Unknown octants cannot contribute to a handoff; an empty but ready child can. */
    public static boolean mayHandoff(boolean parentReady,int readyChildren){return parentReady&&readyChildren==255;}
    public static int drawInfo(int fineCoverage,boolean fine){
        if(fineCoverage<0||fineCoverage>255)throw new IllegalArgumentException("Invalid child coverage");
        return ACTIVE|(fine?FINE:0)|fineCoverage;
    }
    public static int queueEntry(int node,int drawInfo){
        if(node<0||node>NODE_MASK||(drawInfo&~1023)!=0)throw new IllegalArgumentException("Invalid handoff queue entry");
        return node|(drawInfo<<NODE_BITS);
    }
    public static int node(int queued){return queued&NODE_MASK;}
    public static int drawInfo(int queued){return (queued>>>NODE_BITS)&1023;}
    /** Identical complementary predicate is used by depth/color and every geometry encoding. */
    public static boolean keepsSample(int info,int bayerRank,boolean translucent){
        if((info&ACTIVE)==0)return true;
        if(bayerRank<0||bayerRank>=64)throw new IllegalArgumentException("Invalid dither rank");
        int coverage=info&255;boolean fine=(info&FINE)!=0;
        // The same coverage mask is used by every surface pass. Transparent
        // geometry must not switch the entire parent/child branch at midpoint.
        boolean keepFine=(bayerRank+.5)*255.0/64.0<coverage;
        return fine==keepFine;
    }
}
