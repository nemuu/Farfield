package dev.farfield.lod.selection;

import dev.farfield.lod.hierarchy.LodNodeKey;
import java.util.*;

/** Bounded nearest-source hints. New facts never sort the entire source catalogue on the client. */
public final class SourceKeyIndex {
    private final Set<LodNodeKey> keys=new HashSet<>();
    private final LodNodeKey[] worstFirst;
    private final double[] distances;
    private int size;
    private StreamingWindow window;
    private final NodeWindowBounds bounds=new NodeWindowBounds();
    public SourceKeyIndex(int capacity){
        if(capacity<1||capacity>StreamingWindow.MAX_KNOWN_NODES)throw new IllegalArgumentException("Invalid source hint capacity");
        worstFirst=new LodNodeKey[capacity];distances=new double[capacity];
    }
    public int size(){return size+deferred.size();}
    public boolean isEmpty(){return size()==0;}
    public boolean contains(LodNodeKey key){return keys.contains(key);}
    public void clear(){Arrays.fill(worstFirst,0,size,null);keys.clear();bounds.clear();size=0;window=null;filterRead=heapCursor=-1;deferred.clear();}
    /** Window changes retain the old hints and heapify in linear time, without a full sort or extra tree. */
    public void window(StreamingWindow next){if(beginWindow(next))continueWindow(Long.MAX_VALUE);}
    // A window change filters and rescores every hint, then heapifies bottom-up; both resume at a cursor, so a
    // client tick can spend a few ms on it instead of 20-35 ms at once.
    private static final int SLICE=4096;
    private int filterRead=-1,filterWrite,heapCursor=-1;
    /** Hints added while a change is pending: in {@link #keys} at once, in the heap when it completes. */
    private final List<LodNodeKey> deferred=new ArrayList<>();
    public boolean reordering(){return filterRead>=0||heapCursor>=0;}
    /** Starts a window change that {@link #continueWindow} completes; false when the window is unchanged. */
    public boolean beginWindow(StreamingWindow next){
        Objects.requireNonNull(next);if(next.equals(window))return false;
        if(filterRead>=0){
            // Compact any skipped filter gap in O(N) instead of finishing distance scoring and heapifying an abandoned window.
            int tail=size-filterRead;
            if(tail>0&&filterWrite!=filterRead)System.arraycopy(worstFirst,filterRead,worstFirst,filterWrite,tail);
            int compacted=filterWrite+tail;
            Arrays.fill(worstFirst,compacted,size,null);
            size=compacted;
            filterRead=-1;
        }
        heapCursor=-1;
        if(!deferred.isEmpty())deferred.removeIf(key->{if(next.includes(key))return false;keys.remove(key);return true;});
        window=next;bounds.clear();filterRead=filterWrite=0;return true;
    }
    /** Advances a pending window change until {@code deadline} ({@link System#nanoTime}); true once complete. */
    public boolean continueWindow(long deadline){
        while(filterRead>=0){
            int end=Math.min(size,filterRead+SLICE);
            for(int i=filterRead;i<end;i++){
                // Each score is evaluated once, rather than again at every heap edge.
                var key=worstFirst[i];
                if(window.includes(key)){worstFirst[filterWrite]=key;distances[filterWrite++]=distance(key);bounds.add(key);}
                else keys.remove(key);
            }
            filterRead=end;
            if(end==size){Arrays.fill(worstFirst,filterWrite,size,null);size=filterWrite;filterRead=-1;heapCursor=(size>>>1)-1;}
            if(reordering()&&System.nanoTime()>=deadline)return false;
        }
        while(heapCursor>=0){
            for(int stop=Math.max(-1,heapCursor-SLICE);heapCursor>stop;heapCursor--)down(heapCursor);
            if(heapCursor>=0&&System.nanoTime()>=deadline)return false;
        }
        if(!deferred.isEmpty()){
            var pending=List.copyOf(deferred);deferred.clear();
            for(var key:pending){keys.remove(key);add(key);}
        }
        return true;
    }
    public void addAll(Collection<LodNodeKey> incoming){for(var key:incoming)add(key);}
    public boolean add(LodNodeKey key){
        if(window==null||!window.includes(key)||keys.contains(key))return false;
        if(reordering()){keys.add(key);deferred.add(key);return true;}
        double distance=distance(key);
        if(size==worstFirst.length){
            if(compare(key,distance,worstFirst[0],distances[0])>=0)return false;
            keys.remove(worstFirst[0]);keys.add(key);bounds.add(key);worstFirst[0]=key;distances[0]=distance;down(0);return true;
        }
        keys.add(key);bounds.add(key);int child=size++;
        while(child>0){int parent=(child-1)>>>1;if(compare(worstFirst[parent],distances[parent],key,distance)>=0)break;
            worstFirst[child]=worstFirst[parent];distances[child]=distances[parent];child=parent;}
        worstFirst[child]=key;distances[child]=distance;return true;
    }
    private void down(int parent){
        var key=worstFirst[parent];double distance=distances[parent];int half=size>>>1;
        while(parent<half){int child=parent*2+1;
            if(child+1<size&&compare(worstFirst[child+1],distances[child+1],worstFirst[child],distances[child])>0)child++;
            if(compare(key,distance,worstFirst[child],distances[child])>=0)break;
            worstFirst[parent]=worstFirst[child];distances[parent]=distances[child];parent=child;
        }
        worstFirst[parent]=key;distances[parent]=distance;
    }
    /** Coarser levels first, then nearer: folding the level into the score keeps heap edges off the keys. */
    private double distance(LodNodeKey key){
        return (LodNodeKey.MAX_LEVEL-key.level())*LEVEL_SCORE+key.distanceSquaredTo(window.x(),window.y(),window.z());
    }
    // Squared distances inside a window stay far below this, and the sum stays an exact integer double.
    private static final double LEVEL_SCORE=0x1p40;
    private static int compare(LodNodeKey a,double ad,LodNodeKey b,double bd){
        int order=Double.compare(ad,bd);
        if(order==0)order=Integer.compare(a.x(),b.x());if(order==0)order=Integer.compare(a.y(),b.y());
        return order==0?Integer.compare(a.z(),b.z()):order;
    }
}
