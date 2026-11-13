package dev.farfield.lod;

import java.io.ByteArrayInputStream;
import java.util.Objects;

/**
 * {@link ByteArrayInputStream} without its per-call monitor, for decoders confined to one thread. A DataInputStream
 * reads scalars and varints one byte at a time; each synchronized read() cost a lock round trip on the serial
 * terrain owner. Results are identical to the JDK stream.
 */
public final class UnsyncByteInput extends ByteArrayInputStream {
    public UnsyncByteInput(byte[] buf){super(buf);}
    public UnsyncByteInput(byte[] buf,int offset,int length){super(buf,offset,length);}
    @Override public int read(){return pos<count?(buf[pos++]&0xff):-1;}
    @Override public int read(byte[] b,int off,int len){
        Objects.checkFromIndexSize(off,len,b.length);
        if(pos>=count)return -1;
        int avail=count-pos;if(len>avail)len=avail;if(len<=0)return 0;
        System.arraycopy(buf,pos,b,off,len);pos+=len;return len;
    }
    @Override public long skip(long n){long k=count-pos;if(n<k)k=n<0?0:n;pos+=(int)k;return k;}
    @Override public int available(){return count-pos;}
}
