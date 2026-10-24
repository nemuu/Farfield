package dev.farfield.client.render;

/** Primitive insertion-ordered dictionary for a bounded geometry part; every long value is valid. */
final class AttributeDictionary {
    private final long[] keys,ordered;
    private final int[] slots;
    private int size;
    AttributeDictionary(int maximum) {
        if(maximum<1||maximum>1_048_576)throw new IllegalArgumentException("Invalid dictionary bound");
        int capacity=2;while(capacity<maximum*2)capacity<<=1;
        keys=new long[capacity];slots=new int[capacity];ordered=new long[maximum];
    }
    int intern(long key) {
        long hash=key;hash^=hash>>>33;hash*=0xff51afd7ed558ccdL;hash^=hash>>>33;
        int at=(int)hash&(slots.length-1);
        while(slots[at]!=0){if(keys[at]==key)return slots[at]-1;at=(at+1)&(slots.length-1);}
        if(size==ordered.length)throw new IllegalStateException("Geometry dictionary exceeded its part bound");
        keys[at]=key;ordered[size]=key;slots[at]=++size;return size-1;
    }
    int size(){return size;}
    long key(int index){if(index<0||index>=size)throw new IndexOutOfBoundsException(index);return ordered[index];}
}
