package dev.farfield.client.render;

/** A free tail must stay free for two seconds; physical high water includes fence-pending pages. */
final class GeometryTailTrim {
    static final long DELAY=2_000_000_000L;
    private int candidate=-1;
    private long since;
    boolean ready(int needed,int allocated,long now){
        if(needed>=allocated){candidate=-1;return false;}
        if(candidate!=needed){candidate=needed;since=now;return false;}
        return now-since>=DELAY;
    }
}
