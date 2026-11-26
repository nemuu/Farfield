package dev.farfield.server;

/** The extra raw ring supplies neighborhoods; it is not another ring of assemblable centers. */
public final class NativeSourceWindow {
    private NativeSourceWindow(){}
    public static boolean includes(int centerX,int centerZ,int radius,int x,int z,boolean halo){
        return includes(centerX,centerZ,radius,64,x,z,halo);
    }
    public static boolean includes(int centerX,int centerZ,int radius,int nativeLimit,int x,int z,boolean halo){
        int bound=Math.min(nativeLimit,radius)+(halo?1:0);
        return Math.abs((long)x-centerX)<=bound&&Math.abs((long)z-centerZ)<=bound;
    }
}
