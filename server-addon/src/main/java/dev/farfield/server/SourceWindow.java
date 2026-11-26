package dev.farfield.server;

/** Visible detail repairs share transfer quotas, but may reach beyond automatic native supply. */
final class SourceWindow {
    private SourceWindow() {}
    static int radius(int requested,int nativeLimit,boolean detail){return Math.min(detail?Math.max(64,nativeLimit):nativeLimit,requested)+1;}
    static boolean outside(int x,int z,int centerX,int centerZ,int requested,int nativeLimit,boolean detail){
        int radius=radius(requested,nativeLimit,detail);
        return Math.abs((long)x-centerX)>radius||Math.abs((long)z-centerZ)>radius;
    }
}
