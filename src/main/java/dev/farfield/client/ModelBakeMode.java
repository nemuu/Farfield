package dev.farfield.client;

/** Model representation, independent of source precision and seed/fast previews. */
public final class ModelBakeMode {
    public enum Mode { SHARED, NATIVE }
    private static final Mode MODE=parse(System.getProperty("farfield.modelBaking","shared"));
    private ModelBakeMode() {}
    public static Mode parse(String value) {
        return switch(value) {
            case "shared" -> Mode.SHARED;
            case "native" -> Mode.NATIVE;
            default -> throw new IllegalArgumentException("farfield.modelBaking must be shared or native: "+value);
        };
    }
    public static String name(){return MODE==Mode.SHARED?"shared":"native";}
    public static boolean shared(){return MODE==Mode.SHARED;}
    /** Untrusted callbacks continue through the established client-thread native path. */
    public static boolean sharedFor(boolean backgroundSafe){return shared()&&backgroundSafe;}
    public static boolean needsNativeScan(boolean backgroundSafe,int scale){return backgroundSafe&&scale==1&&!shared();}
    public static String cacheSuffix(Mode mode,boolean nativeDetailRequested){
        if(!nativeDetailRequested)return "-proxy-v1";
        return mode==Mode.SHARED?"-shared-model-v1":"";
    }
    public static String cacheSuffix(){return cacheSuffix(MODE,Boolean.parseBoolean(System.getProperty("farfield.nativeDetail","true")));}
}
