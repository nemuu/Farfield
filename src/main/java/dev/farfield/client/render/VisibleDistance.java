package dev.farfield.client.render;

import dev.farfield.lod.hierarchy.LodNodeKey;

/** Camera-centered horizontal cylinder with an independent vertical bound, like native distance fog. */
public final class VisibleDistance {
    private VisibleDistance() {}

    /** Conservative brick test, mirrored in traverse.comp; fragments enforce the exact boundary. */
    public static boolean intersects(LodNodeKey key,double x,double y,double z,int radius) {
        double span=key.spanBlocks()+2.0;
        double dx=nearest(key.originChunkX()*16.0-1-x,span);
        double dy=nearest(key.originBlockY()-1.0-y,span);
        double dz=nearest(key.originChunkZ()*16.0-1-z,span);
        return dx*dx+dz*dz<=(double)radius*radius && dy<=radius;
    }
    private static double nearest(double minimum,double span) {
        return Math.max(Math.max(minimum,-minimum-span),0);
    }
    /** Reuse the readiness header: low bit is texture filtering, remaining bits are draw radius in blocks. */
    public static int packedOptions(int radius,boolean rgss) { return radius<<1 | (rgss?1:0); }
}
