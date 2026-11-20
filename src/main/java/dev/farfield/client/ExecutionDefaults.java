package dev.farfield.client;

/** Execution-only defaults. Source precision and native model detail are independent settings. */
public final class ExecutionDefaults {
    static { dev.farfield.PipelineOptions.apply(); }
    private ExecutionDefaults() {}
    public static final boolean GPU_DRIVEN = dev.farfield.PipelineOptions.enabledByDefault("farfield.gpuDriven");
    public static boolean enabled(String option){return Boolean.parseBoolean(System.getProperty(option,"true"));}
    /**
     * Terrain assembly/bake concurrency (farfield.terrainWorkers). It was half the pool: with the pool's other threads
     * idle, five concurrent builds plus a 16-entry queue paced on-screen live builds while new terrain arrived.
     */
    public static int terrainWorkers(int total){return Math.clamp(Integer.getInteger("farfield.terrainWorkers",Math.max(2,total*4/5)),1,total);}
}
