package dev.farfield.client.render;

/** Stable, far-to-near Double.compare order using eight linear byte passes. */
final class DepthOrder {
    private DepthOrder() {}

    static int[] farToNear(double[] depths) {
        int size=depths.length;
        int[] order=new int[size],scratch=new int[size];
        long[] keys=new long[size];
        for(int i=0;i<size;i++) {
            long bits=Double.doubleToLongBits(depths[i]);
            // Canonical NaNs, signed zero, and infinities follow Double.compare.
            // Complement the unsigned ascending key to obtain far-to-near order.
            keys[i]=~(bits^((bits>>63)|Long.MIN_VALUE));
            order[i]=i;
        }
        if(size<2)return order;
        int[] offsets=new int[256];
        for(int shift=0;shift<64;shift+=8) {
            java.util.Arrays.fill(offsets,0);
            for(int index:order)offsets[(int)(keys[index]>>>shift)&255]++;
            int sum=0;
            for(int bucket=0;bucket<256;bucket++){int count=offsets[bucket];offsets[bucket]=sum;sum+=count;}
            for(int index:order)scratch[offsets[(int)(keys[index]>>>shift)&255]++]=index;
            int[] swap=order;order=scratch;scratch=swap;
        }
        return order;
    }
}
