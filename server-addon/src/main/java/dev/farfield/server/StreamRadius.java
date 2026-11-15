package dev.farfield.server;

/** Stream radius negotiation, in chunks (square/Chebyshev distance around the player's chunk). */
public final class StreamRadius {
    public static final int MIN=2,MAX=2048;
    private StreamRadius(){}
    /**
     * What a client asks for: the distance its LOD renderer actually loads (FarFieldConfig.effectiveDistanceChunks,
     * never inside the native view), or 0 to close the stream.
     */
    public static int request(boolean active,int effectiveDistanceChunks){return active?Math.clamp(effectiveDistanceChunks,MIN,MAX):0;}
    /** The server setting is an upper bound; a smaller client request is honoured as is. */
    public static int grant(int requested,int serverCap){return Math.clamp(requested,MIN,Math.clamp(serverCap,MIN,MAX));}
}
