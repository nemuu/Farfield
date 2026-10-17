package dev.farfield.server.protocol;

/** Monotonic-time token bucket, including wire headers. No catch-up burst greater than one second. */
public final class ByteBudget {
    private final long rate;private double remaining;private long updated;
    public ByteBudget(long rate,long now){if(rate<ColumnCodec.FRAGMENT_BYTES+128)throw new IllegalArgumentException();this.rate=rate;remaining=rate;updated=now;}
    public boolean available(int bytes,long now){remaining=Math.min(rate,remaining+Math.max(0,now-updated)*(rate/1e9));updated=now;return bytes<=remaining;}
    public void take(int bytes){if(bytes>remaining)throw new IllegalStateException("Budget exceeded");remaining-=bytes;}
}
