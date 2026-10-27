package dev.farfield.monitor;

import java.util.List;

/** Bounded, immutable progress shared by optional client and dedicated-server integrations. */
public final class Pregeneration {
    public static final int MAX_TASKS=17;
    public enum State { IDLE, RUNNING, PAUSED, WAITING, COMPLETE, FAILED, CANCELLED, UNAVAILABLE }
    public record Task(String provider,String world,State state,long completed,long total,long failed,long cancelled,int inFlight) {
        public Task {
            if(!provider.equals("farfield")&&!provider.equals("chunky"))throw new IllegalArgumentException("Unknown provider");
            if(world==null||world.length()>128||world.chars().anyMatch(Character::isISOControl)||state==null
                    ||completed<0||total<0||failed<0||cancelled<0||completed>total||failed>total-completed
                    ||cancelled>total-completed-failed||inFlight< -1||inFlight>65536)
                throw new IllegalArgumentException("Invalid generation progress");
        }
        public long remaining(){return total-completed-failed-cancelled;}
        public double percent(){return total==0?0:100.0*completed/total;}
        public static Task idle(String provider){return new Task(provider,"",State.IDLE,0,0,0,0,-1);}
        public static Task unavailable(String provider){return new Task(provider,"",State.UNAVAILABLE,0,0,0,0,-1);}
    }
    public enum Wait { NONE, PAUSED, SERVER_LOAD, DISK, RECOVERY, VERIFYING }
    public record Manual(java.util.UUID id,int x,int z,int radius,Wait waiting) {
        public Manual{if(id==null||waiting==null||Math.abs((long)x)>1_875_000||Math.abs((long)z)>1_875_000||radius<0||radius>2048)throw new IllegalArgumentException("Invalid manual details");}
    }
    /** Counts belong to this player/session/current demand, never to the whole saved world. */
    public record Supply(java.util.UUID nonce,String dimension,int radius,int nativeColumns,int coarseNodes,int sourcePending,int transfers,long bytes,long unknownProbes,int unknownNodes,boolean paused) {
        public Supply{if(nonce==null||dimension==null||dimension.length()>128||dimension.chars().anyMatch(Character::isISOControl)||radius<2||radius>2048
            ||nativeColumns<0||nativeColumns>17161||coarseNodes<0||coarseNodes>65536||sourcePending<0||sourcePending>32||transfers<0||transfers>24||bytes<0||bytes>16*1024*1024||unknownProbes<0||unknownNodes<0||unknownNodes>65536)throw new IllegalArgumentException("Invalid supply details");}
    }
    /** Unique columns; active is a subset, not another queue. Completion events include refreshes. */
    public record Assembly(int first,int continuing,int refreshing,int active,long completedColumns,long completedSections) {
        public Assembly{if(first<0||continuing<0||refreshing<0||(long)first+continuing+refreshing>65536||active<0||active>1||active>(long)first+continuing+refreshing||completedColumns<0||completedSections<0)throw new IllegalArgumentException("Invalid assembly details");}
        public int total(){return first+continuing+refreshing;}
    }
    public record Recovery(int centerRadius,int demandedColumns,int missingRawColumns,long requested,long repaired,long metadataDeferrals){
        public Recovery{if(centerRadius<0||centerRadius>64||demandedColumns<0||demandedColumns>1024||missingRawColumns<0||missingRawColumns>1024||requested<0||repaired<0||metadataDeferrals<0)throw new IllegalArgumentException("Invalid recovery details");}
    }
    public record Reception(long nativeReceived,long cacheHits,int assembling,int appliedColumns,long coarseApplied,long bytes,Assembly assembly,Recovery recovery) {
        public Reception(long nativeReceived,long cacheHits,int assembling,int appliedColumns,long coarseApplied,long bytes,Assembly assembly){this(nativeReceived,cacheHits,assembling,appliedColumns,coarseApplied,bytes,assembly,null);}
        /** Binary compatibility for older client companions. These details never travel over the wire. */
        public Reception(long nativeReceived,long cacheHits,int assembling,int appliedColumns,long coarseApplied,long bytes){this(nativeReceived,cacheHits,assembling,appliedColumns,coarseApplied,bytes,null);}
        public Reception{if(nativeReceived<0||cacheHits<0||assembling<0||assembling>65536||appliedColumns<0||appliedColumns>17161||coarseApplied<0||bytes<0||bytes>8*1024*1024||assembly!=null&&assembly.total()!=assembling)throw new IllegalArgumentException("Invalid reception details");}
    }
    public record Snapshot(List<Task> tasks,boolean truncated,Manual manual,Supply supply,Reception reception) {
        public static final Snapshot EMPTY=new Snapshot(List.of(),false);
        public Snapshot(List<Task> tasks,boolean truncated){this(tasks,truncated,null,null,null);}
        public Snapshot {tasks=List.copyOf(tasks);if(tasks.size()>MAX_TASKS)throw new IllegalArgumentException("Too many generation tasks");}
    }
    private Pregeneration(){}
}
