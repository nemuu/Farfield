package dev.farfield.server;

/** Preserve the installed fastload11 defaults; explicit JVM false always wins. */
public final class FastDefaults {
    private FastDefaults(){}
    public static boolean enabled(String option){return Boolean.parseBoolean(System.getProperty(option,"true"));}
    public static boolean supply(){return enabled("farfield.server.fastPreview");}
    public static boolean terrain(){return enabled("farfield.server.fastTerrain");}
}
