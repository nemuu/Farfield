package dev.farfield.server;

/**
 * Transfer tuning keeps the fastload11 default (explicit JVM false wins). Estimated terrain never appears by default:
 * FastTerrain surface estimates (and the coarse estimates built from them) need an explicit
 * -Dfarfield.server.fastTerrain=true; otherwise native columns are real generated or saved chunks.
 */
public final class FastDefaults {
    private FastDefaults(){}
    public static boolean enabled(String option){return Boolean.parseBoolean(System.getProperty(option,"true"));}
    public static boolean supply(){return enabled("farfield.server.fastPreview");}
    public static boolean terrain(){return Boolean.getBoolean("farfield.server.fastTerrain");}
}
