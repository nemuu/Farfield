package dev.farfield.server;

import java.io.*;
import java.nio.file.*;
import java.util.Properties;

/** Installation settings. Server bounds always override client preferences. Restart to reload. */
public record ServerSettings(boolean enabled, int radius, int concurrent, int perPlayerBytes,
                             int globalBytes, long cacheBytes, int maxClients,boolean allowSeedPreview) {
    public ServerSettings(boolean enabled,int radius,int concurrent,int perPlayerBytes,int globalBytes,long cacheBytes,int maxClients){this(enabled,radius,concurrent,perPlayerBytes,globalBytes,cacheBytes,maxClients,true);}
    /**
     * Upper bound in chunks (a square around the player's chunk). Each client requests its own LOD distance
     * (FarFieldConfig.effectiveDistanceChunks), so the default must not shrink it. Native generation stays
     * limited to 64 chunks (32 with fast terrain) independently of this bound; farther terrain is saved-only.
     */
    public static final int DEFAULT_RADIUS=2048;
    private static final String HEADER_TAIL=" Up to 64 generate/save native chunks; farther terrain is saved-only.\n"
            + "# Optional seed estimates require explicit client opt-in; they never generate or save chunks.\n";
    private static final String VALUES="\nconcurrent=2\nperPlayerKiB=1024\nglobalKiB=8192\ncacheMiB=1024\nmaxClients=16\nallowSeedPreview=true\n";
    static final String LEGACY_TEMPLATE="# FarField Server: radius in chunks (2..2048)."+HEADER_TAIL+"enabled=true\nradius=16"+VALUES;
    static final String TEMPLATE="# FarField Server: radius in chunks (2..2048) caps each client's own LOD distance."+HEADER_TAIL
            +"enabled=true\nradius="+DEFAULT_RADIUS+VALUES;
    public static ServerSettings load(Path config) throws IOException {
        Path file = config.resolve("farfield-server.properties");
        var p = new Properties();
        // A file still byte-identical to the 0.2.x template carries no operator choice: its radius=16 silently
        // capped every client's LOD distance, so it is replaced by the current template. Edited files are kept.
        if (Files.exists(file) && Files.readString(file).replace("\r\n", "\n").equals(LEGACY_TEMPLATE)) Files.writeString(file, TEMPLATE);
        if (Files.exists(file)) try (var in = Files.newInputStream(file)) { p.load(in); }
        else {
            Files.createDirectories(config);
            Files.writeString(file, TEMPLATE);
        }
        return new ServerSettings(Boolean.parseBoolean(p.getProperty("enabled", "true")),
                number(p,"radius",DEFAULT_RADIUS,2,2048),number(p,"concurrent",2,1,32),
                number(p,"perPlayerKiB",1024,64,8192)*1024,number(p,"globalKiB",8192,64,65536)*1024,
                number(p,"cacheMiB",1024,64,16384)*1024L*1024,number(p,"maxClients",16,1,64),Boolean.parseBoolean(p.getProperty("allowSeedPreview","true")));
    }
    private static int number(Properties p,String key,int fallback,int min,int max)throws IOException {
        try { int n=Integer.parseInt(p.getProperty(key,""+fallback)); if(n<min||n>max)throw new NumberFormatException();return n; }
        catch(NumberFormatException bad){throw new IOException("Invalid "+key+" (expected "+min+".."+max+")",bad);}
    }
}
