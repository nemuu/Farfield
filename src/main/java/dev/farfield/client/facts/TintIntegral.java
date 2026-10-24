package dev.farfield.client.facts;

import java.util.function.IntToLongFunction;

/** Exact RGB box averages with a separate unknown count; all 32-bit colors remain valid. */
final class TintIntegral {
    private final int side,stride;
    private final int[][] sums;
    TintIntegral(int side,IntToLongFunction source){
        if(side<1||side>32)throw new IllegalArgumentException("Invalid tint plane");
        this.side=side;stride=side+1;sums=new int[4][stride*stride];fill(source);
    }
    void fill(IntToLongFunction source){
        for(int z=0;z<side;z++)for(int x=0;x<side;x++){
            long color=source.applyAsLong(x+z*side);int at=x+1+(z+1)*stride;
            for(int c=0;c<4;c++){
                int value=c==3?(color<0?1:0):color<0?0:(int)(color>>>(16-c*8))&255;
                sums[c][at]=value+sums[c][at-1]+sums[c][at-stride]-sums[c][at-stride-1];
            }
        }
    }
    private int sum(int channel,int x0,int z0,int x1,int z1){
        int[] s=sums[channel];return s[x1+z1*stride]-s[x0+z1*stride]-s[x1+z0*stride]+s[x0+z0*stride];
    }
    /** Half-open rectangle; -1 means at least one unknown sample or an unsupported window. */
    long tint(int x0,int z0,int x1,int z1){
        if(x0<0||z0<0||x1>side||z1>side||x1<=x0||z1<=z0||sum(3,x0,z0,x1,z1)!=0)return -1;
        int count=(x1-x0)*(z1-z0);
        return Integer.toUnsignedLong(0xff000000|sum(0,x0,z0,x1,z1)/count<<16|sum(1,x0,z0,x1,z1)/count<<8|sum(2,x0,z0,x1,z1)/count);
    }
}
