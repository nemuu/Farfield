package dev.farfield.client.monitor;

/** Exists only while a panel/HUD owns a MonitorSession. Counters are events, not all-time unique coordinates. */
final class WorkTrend {
    private static final int CAPACITY=121;
    private record Point(long time,MonitorSnapshot.Work work){}
    record Rate(boolean known,double seconds,double source,double adopted,double backlog){}
    private final Point[] points=new Point[CAPACITY];private int size,cursor;
    void clear(){java.util.Arrays.fill(points,null);size=cursor=0;}
    void sample(long now,MonitorSnapshot.Work work){
        if(work.sourceChanges()<0){clear();return;}
        if(size>0){var last=point(size-1);if(now<last.time||now-last.time>5_000_000_000L||work.sourceChanges()<last.work.sourceChanges()||work.adoptedRebuilds()<last.work.adoptedRebuilds())clear();}
        points[cursor]=new Point(now,work);cursor=(cursor+1)%CAPACITY;size=Math.min(size+1,CAPACITY);
    }
    Rate rate(int seconds){
        if(size<2)return new Rate(false,0,0,0,0);
        var end=point(size-1);Point start=null;
        for(int i=size-2;i>=0;i--){var candidate=point(i);if(end.time-candidate.time>=seconds*1_000_000_000L){start=candidate;break;}}
        if(start==null)return new Rate(false,0,0,0,0);
        double elapsed=(end.time-start.time)/1e9;
        return new Rate(true,elapsed,(end.work.sourceChanges()-start.work.sourceChanges())/elapsed,
                (end.work.adoptedRebuilds()-start.work.adoptedRebuilds())/elapsed,
                ((long)end.work.queued()+end.work.active()-start.work.queued()-start.work.active())/elapsed);
    }
    private Point point(int index){return points[(cursor-size+index+CAPACITY)%CAPACITY];}
}
