package dev.farfield.client;

import dev.farfield.lod.selection.SnapshotBudget;
import java.util.concurrent.TimeUnit;
import static dev.farfield.client.BoundedCpuExecutor.Kind.*;

/** Shared bounded CPU services. No queued work ever executes on the submitting thread. */
public final class TerrainWorkExecutor {
    static { dev.farfield.PipelineOptions.apply(); }
    private static final int PROJECTION_WORKERS=Math.clamp(Runtime.getRuntime().availableProcessors()/2,2,8);
    private static final int WORKERS=Math.clamp(Integer.getInteger("farfield.buildWorkers",Runtime.getRuntime().availableProcessors()-2),2,PROJECTION_WORKERS+4);
    /**
     * Shared work memory (farfield.workMemoryMiB): by default a twelfth of the maximum heap, 224 to 512 MiB. A fixed
     * 224 MiB filled once live builds dispatched without the derived commit's pacing, and bakes fell back to the
     * client thread; 512 MiB brought on-screen far sections from data to screen in ~0.5 s median.
     */
    private static final long DEFAULT_WORK_MIB=Math.clamp(Runtime.getRuntime().maxMemory()/12/(1024*1024),224L,512L);
    private static final SnapshotBudget MEMORY=new SnapshotBudget(Math.clamp(Long.getLong("farfield.workMemoryMiB",DEFAULT_WORK_MIB),224L,4096L)*1024*1024);
    // Each pool worker plus the two preload owners can retain a bounded mesher scratch.
    public static final long SCRATCH_RESERVATION=(WORKERS+2L)*2*1024*1024;
    static {if(!MEMORY.tryAcquire(SCRATCH_RESERVATION))throw new ExceptionInInitializerError("Scratch exceeds work budget");}
    // Live rebuilding (farfield.liveRebuild) scales terrain assembly/bake concurrency with the worker count.
    private static final int TERRAIN_WORKERS=ExecutionDefaults.terrainWorkers(WORKERS);
    /**
     * Upload encodes the renderer keeps in flight (farfield.encodeInFlight). Results are adopted once per frame,
     * so this bound caps encodes per frame: at 8 it held cache-warm loads to ~8 per frame while encode workers idled.
     * The renderer's byte lease still bounds expansion memory.
     */
    public static final int ENCODE_IN_FLIGHT=Math.max(1,Integer.getInteger("farfield.encodeInFlight",64));
    private static final int DEFAULT_MESH_WORKERS=dev.farfield.PipelineOptions.enabledByDefault("farfield.sodiumBorrow")?Math.clamp((WORKERS*3)/4,4,10):Math.clamp((WORKERS*2)/3,3,8);
    private static final int ENCODE_WORKERS=Math.clamp(Integer.getInteger("farfield.encodeWorkers",Math.clamp(WORKERS/3,2,4)),1,WORKERS);
    private static final int ENCODE_CAPACITY=Math.max(32,ENCODE_IN_FLIGHT*4);
    private static final int ENCODE_URGENT_RESERVE=Math.min(32,Math.max(8,ENCODE_CAPACITY/8));
    private static final BoundedCpuExecutor POOL=new BoundedCpuExecutor(WORKERS,
            new int[]{TERRAIN_WORKERS,PROJECTION_WORKERS,Math.clamp(Integer.getInteger("farfield.meshWorkers",DEFAULT_MESH_WORKERS),1,WORKERS),ENCODE_WORKERS},
            new int[]{64,128,Math.max(128,Integer.getInteger("farfield.meshQueueCapacity",512)),ENCODE_CAPACITY},250_000_000L);
    static { SodiumBorrowBridge.attachPool(POOL); }
    private TerrainWorkExecutor() {}
    public static SnapshotBudget memoryBudget(){return MEMORY;}
    public static boolean tryExecute(Runnable task){return POOL.tryExecute(TERRAIN,1,task);}
    public static boolean tryExecuteCapture(Runnable task){return POOL.tryExecute(TERRAIN,0,task);}
    /** An on-screen live build: ahead of ordinary terrain work, beside capture encoding. */
    public static boolean tryExecuteUrgent(Runnable task){return POOL.tryExecute(TERRAIN,0,task);}
    public static boolean tryExecuteProjection(Runnable task){return POOL.tryExecute(PROJECTION,0,task);}
    public static boolean tryExecuteMesh(int priority,Runnable task){return POOL.tryExecute(MESH,priority,task);}
    public static boolean tryExecuteEncoding(Runnable task){return POOL.tryExecute(ENCODE,0,task);}
    public static boolean tryExecuteCacheEncoding(Runnable task){return POOL.tryExecuteWithHeadroom(ENCODE,3,ENCODE_URGENT_RESERVE,task);}
    public static int projectionActive(){return POOL.active(PROJECTION);}
    public static int projectionQueued(){return POOL.queued(PROJECTION);}
    public static int meshActive(){return POOL.active(MESH);}
    public static int meshQueued(){return POOL.queued(MESH);}
    public static int meshRemainingCapacity(){return POOL.remaining(MESH);}
    public static int queued(){return POOL.queued(TERRAIN);}
    public static int active(){return POOL.active(TERRAIN);}
    public static int activeTasks(){return POOL.activeTasks();}
    public static int remainingCapacity(){return POOL.remaining(TERRAIN);}
    public static long oldestQueuedNanos(){return POOL.oldestQueuedNanos();}
    public static int workers(){return WORKERS;}
    private static final long SODIUM_RESTORE_HOLD_NANOS=500_000_000L;
    private static final Object LIMIT_LOCK=new Object();
    private static boolean memoryPressured;
    private static int sodiumBusyThreads;
    private static int externalReserve;
    private static int currentActiveLimit=WORKERS;
    private static long lastSodiumBusyIncreaseNanos;

    public static void setPressure(boolean pressured){
        synchronized(LIMIT_LOCK){
            if(memoryPressured==pressured)return;
            memoryPressured=pressured;
            updateActiveLimitLocked();
        }
    }
    /** Yields background worker slots while Sodium's chunk builder is actively using CPU cores. */
    public static void setSodiumBusyThreads(int busy){
        setSodiumBusyThreads(busy,0);
    }
    /** Yields background worker slots for busy Sodium threads plus optional warmup/integrated-server headroom. */
    public static void setSodiumBusyThreads(int busy,int extraReserve){
        int clamped=Math.max(0,busy);
        int clampedReserve=Math.max(0,extraReserve);
        long now=System.nanoTime();
        synchronized(LIMIT_LOCK){
            boolean changed=false;
            if(clampedReserve!=externalReserve){
                externalReserve=clampedReserve;
                changed=true;
            }
            if(clamped>sodiumBusyThreads){
                sodiumBusyThreads=clamped;
                lastSodiumBusyIncreaseNanos=now;
                changed=true;
            }else if(clamped<sodiumBusyThreads&&now-lastSodiumBusyIncreaseNanos>=SODIUM_RESTORE_HOLD_NANOS){
                sodiumBusyThreads=clamped;
                lastSodiumBusyIncreaseNanos=clamped>0?now:0L;
                changed=true;
            }
            if(changed)updateActiveLimitLocked();
        }
    }
    public static void resetSodiumYield(){
        synchronized(LIMIT_LOCK){
            if(sodiumBusyThreads==0&&externalReserve==0)return;
            sodiumBusyThreads=0;
            externalReserve=0;
            lastSodiumBusyIncreaseNanos=0L;
            updateActiveLimitLocked();
        }
    }
    private static void updateActiveLimitLocked(){
        int floor=(sodiumBusyThreads>0&&externalReserve>=5)?1:2;
        int memoryCap=memoryPressured?Math.max(2,WORKERS/2):WORKERS;
        int cpuBudget=Math.max(floor,Runtime.getRuntime().availableProcessors()-2-sodiumBusyThreads-externalReserve);
        int target=Math.clamp(Math.min(memoryCap,cpuBudget),floor,WORKERS);
        if(target!=currentActiveLimit){
            currentActiveLimit=target;
            POOL.setActiveLimit(target);
        }
    }
    public static int activeLimit(){return POOL.activeLimit();}
    public static boolean idle(){return POOL.idle();}
    public static void shutdown(){POOL.close();}
    public static boolean awaitTermination(long timeout,TimeUnit unit)throws InterruptedException{return POOL.awaitTermination(timeout,unit);}
}
