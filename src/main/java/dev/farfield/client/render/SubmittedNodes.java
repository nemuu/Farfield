package dev.farfield.client.render;

import dev.farfield.diagnostics.SourceTimeline;
import dev.farfield.lod.hierarchy.LodNodeKey;
import java.util.Arrays;
import java.util.Objects;

/** Frame-slot identities. The owning slot may update only after consuming its GPU fence. */
final class SubmittedNodes {
    private LodNodeKey[] keys=new LodNodeKey[0];
    private SourceTimeline.Receipt[] receipts=new SourceTimeline.Receipt[0];
    private int size;
    void resize(int next){
        if(next<0||next>1<<21)throw new IllegalArgumentException("GPU node identity capacity");
        if(next>keys.length){
            int capacity=Math.max(64,Integer.highestOneBit(Math.max(1,next-1))<<1);
            keys=Arrays.copyOf(keys,capacity);receipts=Arrays.copyOf(receipts,capacity);
        }
        if(next<size){Arrays.fill(keys,next,size,null);Arrays.fill(receipts,next,size,null);}
        size=next;
    }
    void key(int index,LodNodeKey key){
        check(index);if(!Objects.equals(keys[index],key))receipts[index]=null;keys[index]=key;
    }
    void receipt(int index,SourceTimeline.Receipt receipt){check(index);receipts[index]=receipt;}
    /** Copies keys and receipts for [start,end) from another map of at least that size. */
    void copyFrom(SubmittedNodes source,int start,int end){
        if(start<0||end>size||end>source.size||start>end)throw new IndexOutOfBoundsException(start+".."+end);
        System.arraycopy(source.keys,start,keys,start,end-start);System.arraycopy(source.receipts,start,receipts,start,end-start);
    }
    LodNodeKey key(int index){return index>=0&&index<size?keys[index]:null;}
    SourceTimeline.Receipt receipt(int index){return index>=0&&index<size?receipts[index]:null;}
    private void check(int index){if(index<0||index>=size)throw new IndexOutOfBoundsException(index);}
    int capacity(){return keys.length;}
}
