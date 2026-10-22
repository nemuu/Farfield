package dev.farfield.server;

import java.io.*;
import java.nio.file.*;
import java.util.Properties;

/** Installation settings. Server bounds always override client preferences. Restart to reload. */
public record ServerSettings(boolean enabled, int radius, int concurrent, int perPlayerBytes,
                             int globalBytes, long cacheBytes, int maxClients,boolean allowSeedPreview) {
    public ServerSettings(boolean enabled,int radius,int concurrent,int perPlayerBytes,int globalBytes,long cacheBytes,int maxClients){this(enabled,radius,concurrent,perPlayerBytes,globalBytes,cacheBytes,maxClients,true);}
    public static ServerSettings load(Path config) throws IOException {
        Path file = config.resolve("farfield-server.properties");
        var p = new Properties();
        if (Files.exists(file)) try (var in = Files.newInputStream(file)) { p.load(in); }
        else {
            Files.createDirectories(config);
            Files.writeString(file, "# FarField Server: radius in chunks (2..2048). Up to 64 generate/save native chunks; farther terrain is saved-only.\n"
                    + "# Optional seed estimates require explicit client opt-in; they never generate or save chunks.\n"
                    + "enabled=true\nradius=16\nconcurrent=2\nperPlayerKiB=1024\nglobalKiB=8192\ncacheMiB=1024\nmaxClients=16\nallowSeedPreview=true\n");
        }
        return new ServerSettings(Boolean.parseBoolean(p.getProperty("enabled", "true")),
                number(p,"radius",16,2,2048),number(p,"concurrent",2,1,32),
                number(p,"perPlayerKiB",1024,64,8192)*1024,number(p,"globalKiB",8192,64,65536)*1024,
                number(p,"cacheMiB",1024,64,16384)*1024L*1024,number(p,"maxClients",16,1,64),Boolean.parseBoolean(p.getProperty("allowSeedPreview","true")));
    }
    private static int number(Properties p,String key,int fallback,int min,int max)throws IOException {
        try { int n=Integer.parseInt(p.getProperty(key,""+fallback)); if(n<min||n>max)throw new NumberFormatException();return n; }
        catch(NumberFormatException bad){throw new IOException("Invalid "+key+" (expected "+min+".."+max+")",bad);}
    }
}
