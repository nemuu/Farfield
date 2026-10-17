package dev.farfield.server;

/** The extra raw ring supplies neighborhoods; it is not another ring of assemblable centers. */
public final class NativeSourceWindow {
    private NativeSourceWindow(){}
    public static boolean includes(int centerX,int centerZ,int radius,int x,int z,boolean halo){
        int bound=Math.min(64,radius)+(halo?1:0);
        return Math.abs((long)x-centerX)<=bound&&Math.abs((long)z-centerZ)<=bound;
    }
}
