package dev.farfield.client;

/** Execution-only defaults. Source precision and native model detail are independent settings. */
public final class ExecutionDefaults {
    private ExecutionDefaults() {}
    public static boolean enabled(String option){return Boolean.parseBoolean(System.getProperty(option,"true"));}
    public static int terrainWorkers(int total){return Math.clamp(Integer.getInteger("farfield.terrainWorkers",Math.max(2,total/2)),1,total);}
}
