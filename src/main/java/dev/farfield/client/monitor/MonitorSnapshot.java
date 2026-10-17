package dev.farfield.client.monitor;

/** Scalar observations, never a world/renderer or a copy of the terrain graph. */
public record MonitorSnapshot(long sampledNanos, long epoch, Terrain terrain, Geometry geometry,Memory memory,
                              dev.farfield.client.render.ResidentPayloadStats.Snapshot payloads,Work work,NativeIntake nativeIntake) {
    public record NativeIntake(int loadedColumns,int queuedSections,long accepted,long completed,int waiting,int assembling,
                               long bytes,long limit,long lostFirst,long omitted,long failures,long storedSections,long completeColumns){
        public NativeIntake(int loadedColumns,int queuedSections,long accepted,long completed,int waiting,int assembling,
                            long bytes,long limit,long lostFirst,long omitted,long failures){
            this(loadedColumns,queuedSections,accepted,completed,waiting,assembling,bytes,limit,lostFirst,omitted,failures,0,0);
        }
        public static final NativeIntake UNKNOWN=new NativeIntake(0,0,0,0,0,0,0,0,0,0,0);
    }
    public MonitorSnapshot(long sampledNanos,long epoch,Terrain terrain,Geometry geometry,Memory memory,
                           dev.farfield.client.render.ResidentPayloadStats.Snapshot payloads,Work work){
        this(sampledNanos,epoch,terrain,geometry,memory,payloads,work,NativeIntake.UNKNOWN);
    }
    public record Work(long sourceChanges,long adoptedRebuilds,int queued,int active,long oldestTicks){
        public static final Work UNKNOWN=new Work(-1,-1,0,0,0);
    }
    public MonitorSnapshot(long sampledNanos,long epoch,Terrain terrain,Geometry geometry,Memory memory,
                           dev.farfield.client.render.ResidentPayloadStats.Snapshot payloads){
        this(sampledNanos,epoch,terrain,geometry,memory,payloads,Work.UNKNOWN);
    }
    public MonitorSnapshot(long sampledNanos,long epoch,Terrain terrain,Geometry geometry,Memory memory){
        this(sampledNanos,epoch,terrain,geometry,memory,dev.farfield.client.render.ResidentPayloadStats.Snapshot.EMPTY);
    }
    public MonitorSnapshot(long sampledNanos,long epoch,Terrain terrain,Geometry geometry){this(sampledNanos,epoch,terrain,geometry,Memory.UNKNOWN);}
    public record Memory(long heapUsed,long heapMax,long afterGc,long requested,long effective,long baseLimit,
                         long workBytes,long workLimit,long metadataBytes,String reason) {
        public static final Memory UNKNOWN=new Memory(-1,-1,-1,0,0,0,0,0,0,"unknown");
        public boolean pressured(){return reason.equals("pressure")||reason.equals("work");}
    }
    public enum State { NO_WORLD, DISABLED, READ_ERROR, BUDGET, INDEXING, RESTORING, SOURCE_UNKNOWN, READY }
    public record Terrain(boolean inWorld, boolean enabled, boolean indexing, long bytes, long budget,
                          int nonEmpty, int nodeLimit, int cpuWaiting, int loads, int rebuilds,
                          int readErrors, int derivedAbsent, int captureQueued,
                          long completedNodes, int ioActive, int cpuActive, int coarseCoverage, int refreshingCoverage) {
        public Terrain(boolean inWorld,boolean enabled,boolean indexing,long bytes,long budget,int nonEmpty,int nodeLimit,
                       int cpuWaiting,int loads,int rebuilds,int readErrors,int derivedAbsent,int captureQueued,long completedNodes,int ioActive,int cpuActive){
            this(inWorld,enabled,indexing,bytes,budget,nonEmpty,nodeLimit,cpuWaiting,loads,rebuilds,readErrors,derivedAbsent,captureQueued,completedNodes,ioActive,cpuActive,0,0);
        }
        /** Client background tasks at sampling time, not queued nodes or GPU work. */
        public int executingTasks() { return ioActive + cpuActive; }
    }
    public record Geometry(long bytes, long allocated, long retired, long dataCapacity, long budget,
                           int uploads, int deferredGroups, int migrations, int loadedChunks,
                           long minimumCoverageBytes,long planningBudgetBytes,int admittedDetailGroups,
                           dev.farfield.lod.selection.RefinementPlanner.Status refinement) {
        public Geometry(long bytes,long allocated,long retired,long dataCapacity,long budget,int uploads,int deferredGroups,int migrations,int loadedChunks,
                        long minimumCoverageBytes,long planningBudgetBytes,int admittedDetailGroups){
            this(bytes,allocated,retired,dataCapacity,budget,uploads,deferredGroups,migrations,loadedChunks,minimumCoverageBytes,planningBudgetBytes,admittedDetailGroups,
                    new dev.farfield.lod.selection.RefinementPlanner.Status(0,deferredGroups,0,0,0,bytes));
        }
        public Geometry(long bytes,long allocated,long retired,long dataCapacity,long budget,int uploads,int deferredGroups,int migrations,int loadedChunks){
            this(bytes,allocated,retired,dataCapacity,budget,uploads,deferredGroups,migrations,loadedChunks,0,budget,0);
        }
        public long coverageShortfall(){return Math.max(0,minimumCoverageBytes-planningBudgetBytes);}
    }
    /** Horizontal union of uploaded non-empty LOD footprints; -1 means unavailable in this render path. */
    public int loadedChunks() { return terrain.inWorld() ? geometry.loadedChunks() : 0; }
    public State state() {
        if (!terrain.inWorld()) return State.NO_WORLD;
        if (!terrain.enabled()) return State.DISABLED;
        if (terrain.readErrors() > 0) return State.READ_ERROR;
        if (terrain.cpuWaiting() > 0 || geometry.refinement().budgetGroups() > 0 || geometry.coverageShortfall()>0||memory.pressured()) return State.BUDGET;
        if (terrain.indexing()) return State.INDEXING;
        if (terrain.loads() > 0 || terrain.rebuilds() > 0 || terrain.captureQueued() > 0
                || geometry.uploads() > 0 || geometry.migrations() > 0 || terrain.refreshingCoverage()>0) return State.RESTORING;
        if (terrain.derivedAbsent() > 0 || geometry.refinement().sourceGroups()>0) return State.SOURCE_UNKNOWN;
        return State.READY;
    }
}
