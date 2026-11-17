package dev.farfield.server;

/**
 * Transfer tuning keeps the fastload11 default (explicit JVM false wins). Estimated terrain never appears by default:
 * FastTerrain surface estimates (and the coarse estimates built from them) need an explicit
 * -Dfarfield.server.fastTerrain=true; otherwise native columns are real generated or saved chunks.
 */
public final class FastDefaults {
    static { applySavedConfig(); }
    private FastDefaults(){}
    public static synchronized void applySavedConfig(){
        try{
            java.nio.file.Path dir=null;
            try{dir=net.neoforged.fml.loading.FMLPaths.CONFIGDIR.get();}catch(RuntimeException|LinkageError ignored){}
            java.nio.file.Path path=dir!=null?dir.resolve("farfield.properties"):java.nio.file.Path.of("config","farfield.properties");
            if(!java.nio.file.Files.isRegularFile(path))return;
            var props=new java.util.Properties();
            try(var in=java.nio.file.Files.newInputStream(path)){props.load(in);}
            for(String name:props.stringPropertyNames()){
                if(name.startsWith("pipeline.farfield.")){
                    String key=name.substring("pipeline.".length());
                    if(System.getProperty(key)==null){
                        System.setProperty(key,Boolean.toString(Boolean.parseBoolean(props.getProperty(name,"").trim())));
                    }
                }
            }
        }catch(Exception ignored){}
    }
    public static boolean enabled(String option){return Boolean.parseBoolean(System.getProperty(option,"true"));}
    public static boolean supply(){return enabled("farfield.server.fastPreview");}
    public static boolean terrain(){return Boolean.getBoolean("farfield.server.fastTerrain");}
}
