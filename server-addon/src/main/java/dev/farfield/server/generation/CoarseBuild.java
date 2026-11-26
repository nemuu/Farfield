package dev.farfield.server.generation;

import dev.farfield.server.protocol.*;
import java.io.IOException;
import java.util.*;

/** A resumable depth-first reduction. Stack entries hold keys/stamps, never a whole source subtree. */
public final class CoarseBuild {
    public static final class RetryException extends IOException{public RetryException(String reason){super(reason);}}
    /** A leaf source is still being produced elsewhere; retry the same step once it completes. */
    public static final class NotReadyException extends IOException{
        public final java.util.concurrent.CompletableFuture<?> pending;
        public NotReadyException(java.util.concurrent.CompletableFuture<?> pending){super("Source not ready");this.pending=pending;}
        /** A routine wait, not a failure: no stack trace to capture. */
        @Override public synchronized Throwable fillInStackTrace(){return this;}
    }
    public record Node(int level,int x,int z){
        public Node{if(level<0||level>7)throw new IllegalArgumentException("Invalid level");}
        public Node child(int slot){if(level==0||slot<0||slot>3)throw new IllegalArgumentException();return new Node(level-1,x*2+(slot&1),z*2+(slot>>1));}
    }
    /** complete=false carries exactly which child quadrants contain saved input, not empty terrain. */
    public record Result(boolean complete,int knownChildren,VersionedColumn column){
        public Result{if(knownChildren<0||knownChildren>15||complete!=(column!=null))throw new IllegalArgumentException();}
    }
    public interface Source {
        String stamp(Node key)throws IOException;
        boolean anySaved(Node key)throws IOException;
        NativeColumn read(int x,int z)throws IOException;
        VersionedColumn cached(Node key,String stamp)throws IOException;
        default CoarseColumn decoded(Node key,String stamp)throws IOException {
            var saved=cached(key,stamp);return saved==null?null:CoarseCodec.decode(saved.data());
        }
        default CoarseColumn emptyColumn(Node key){return null;}
        default boolean directLeaves(){return false;}
        default void rememberDecoded(Node key,String stamp,CoarseColumn column){}
        /** False means bounded reclamation is still in progress. */
        boolean save(Node key,String stamp,VersionedColumn column)throws IOException;
        long revision()throws IOException;
    }
    private static final class Frame {
        final Node key;String stamp;int next,known,completeMask;boolean missing,checked;VersionedColumn saving;
        final String[] childStamps=new String[4];
        Frame(Node key){this.key=key;}
    }
    private final Source source;private final boolean allowPartial;private final ArrayDeque<Frame> stack=new ArrayDeque<>();
    private Result result;private long nativeReads,reductions;
    public CoarseBuild(Node root,Source source){this(root,source,false);}
    public CoarseBuild(Node root,Source source,boolean allowPartial){this.source=source;this.allowPartial=allowPartial;stack.push(new Frame(root));}
    public Result result(){return result;}
    public long nativeReads(){return nativeReads;}public long reductions(){return reductions;}
    /** At most operations atomic work items, with a soft CPU deadline between items. */
    public boolean step(int operations,long nanos)throws IOException{
        if(operations<1||operations>64||nanos<1)throw new IllegalArgumentException();
        long deadline=System.nanoTime()+nanos;
        for(int i=0;i<operations&&!stack.isEmpty();i++){
            Frame f=stack.peek();
            if(f.saving!=null){
                if(!source.stamp(f.key).equals(f.stamp))throw new RetryException("Source changed during coarse reduction");
                if(source.save(f.key,f.stamp,f.saving))finish(f,new Result(true,f.key.level==0?15:f.known,f.saving));
            }else if(!f.checked){
                // The frame is checked only once its leaf is read: a NotReadyException leaves it to be retried.
                f.stamp=source.stamp(f.key);
                VersionedColumn cached=source.cached(f.key,f.stamp);
                if(cached!=null){f.checked=true;finish(f,new Result(true,15,cached));}
                else if(!source.anySaved(f.key)){f.checked=true;finish(f,new Result(false,0,null));}
                else if(f.key.level!=0)f.checked=true;
                else{
                    var nativeColumn=source.read(f.key.x,f.key.z);f.checked=true;nativeReads++;
                    if(nativeColumn==null)finish(f,new Result(false,0,null));
                    else{
                        if(nativeColumn.bytes()>12L*1024*1024)throw new IOException("Saved source exceeds coarse working budget");
                        var leaf=CoarseColumn.nativeColumn(nativeColumn);
                        source.rememberDecoded(f.key,f.stamp,leaf);
                        if(stack.size()>1&&source.directLeaves()){
                            stack.pop();
                            recordChild(f,true,15);
                        }else{
                            f.saving=new VersionedColumn(source.revision(),CoarseCodec.encode(leaf));
                        }
                    }
                }
            }else if(f.next<4){stack.push(new Frame(f.key.child(f.next++)));}
            else if(f.missing&&(!allowPartial||f.completeMask==0))finish(f,new Result(false,f.known,null));
            else{
                var children=new ArrayList<CoarseColumn>(4);long bytes=0;
                boolean abortPartial=false;
                for(int slot=0;slot<4;slot++){
                    Node child=f.key.child(slot);
                    CoarseColumn value;
                    if(allowPartial&&(f.completeMask&(1<<slot))==0){
                        value=source.emptyColumn(child);
                        if(value==null){abortPartial=true;break;}
                    }else{
                        String stamp=source.stamp(child);
                        if(!stamp.equals(f.childStamps[slot]))throw new RetryException("Child changed during reduction");
                        value=source.decoded(child,stamp);
                        if(value==null)throw new RetryException("Coarse child evicted before reduction");
                    }
                    bytes+=value.bytes();
                    if(bytes>48L*1024*1024)throw new IOException("Coarse working set exceeds 64 MiB reservation");
                    children.add(value);
                }
                if(abortPartial){finish(f,new Result(false,f.known,null));}
                else{
                    var reduced=CoarseColumn.aggregate(f.key.level,f.key.x,f.key.z,children);reductions++;
                    source.rememberDecoded(f.key,f.stamp,reduced);
                    f.saving=new VersionedColumn(source.revision(),CoarseCodec.encode(reduced));
                }
            }
            if(System.nanoTime()>=deadline)break;
        }
        return stack.isEmpty();
    }
    private void finish(Frame frame,Result value){
        stack.pop();
        if(stack.isEmpty()){result=value;return;}
        recordChild(frame,value.complete,value.knownChildren);
    }
    private void recordChild(Frame frame,boolean complete,int knownChildren){
        Frame parent=stack.peek();int slot=parent.next-1;
        parent.childStamps[slot]=frame.stamp;
        if(complete)parent.completeMask|=1<<slot;
        if(complete||knownChildren!=0)parent.known|=1<<slot;
        if(!complete)parent.missing=true;
    }
}
