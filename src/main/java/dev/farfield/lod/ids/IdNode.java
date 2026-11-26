package dev.farfield.lod.ids;

import java.util.Arrays;

/**
 * Direct ID path: one node's 16³ cells as state IDs and light, stored compactly.
 * <p>
 * A cell value is {@code state << 8 | light}, light being {@code block | sky << 4} as in NumericFactRegistry samples;
 * {@link #UNKNOWN} (all ones) marks a cell with no source, never air. States are a node-local palette plus bit-packed
 * indices; block and sky light are each one constant or a nibble array. Immutable.
 */
public final class IdNode {
    public static final int CELLS=4096,UNKNOWN=-1;
    private static final int SLOTS=8192;
    private static final long[] EMPTY_PACKED=new long[0];
    private static final java.lang.invoke.VarHandle BE_INT_ARRAY=java.lang.invoke.MethodHandles.byteArrayViewVarHandle(int[].class,java.nio.ByteOrder.BIG_ENDIAN);
    private static final java.lang.invoke.VarHandle BE_LONG_ARRAY=java.lang.invoke.MethodHandles.byteArrayViewVarHandle(long[].class,java.nio.ByteOrder.BIG_ENDIAN);
    private static final ThreadLocal<int[]> SPAL_SCRATCH=ThreadLocal.withInitial(()->new int[64]);
    private static int[] spalScratch(int len){
        int[] s=SPAL_SCRATCH.get();
        if(s.length<len){s=new int[Math.max(len,s.length*2)];SPAL_SCRATCH.set(s);}
        return s;
    }
    private static final class PackScratch{
        final int[] slotKeys=new int[SLOTS],slotValues=new int[SLOTS],index=new int[CELLS],used=new int[CELLS];
        PackScratch(){Arrays.fill(slotKeys,Integer.MIN_VALUE);}
    }
    private static final ThreadLocal<PackScratch> PACK_SCRATCH=ThreadLocal.withInitial(PackScratch::new);
    private final int[] palette;
    private final long[] packed;
    private final int bits;
    private final byte[] blockLight,skyLight;
    private final byte constantBlock,constantSky;

    private IdNode(int[] palette,long[] packed,int bits,byte[] blockLight,byte constantBlock,byte[] skyLight,byte constantSky){
        this.palette=palette;this.packed=packed;this.bits=bits;
        this.blockLight=blockLight;this.constantBlock=constantBlock;this.skyLight=skyLight;this.constantSky=constantSky;
    }

    /** Packs 4096 cell values ({@code state << 8 | light}, or UNKNOWN). */
    public static IdNode of(int[] cells){
        if(cells.length!=CELLS)throw new IllegalArgumentException("An ID node has 4096 cells");
        int first=cells[0];
        // Quick probe before full scan: avoids an extra 4096-element pass on non-uniform nodes.
        if(cells[CELLS-1]==first&&cells[CELLS/2]==first&&cells[1]==first){
            boolean uniform=true;
            for(int i=1;i<CELLS;i++)if(cells[i]!=first){uniform=false;break;}
            if(uniform)return uniform(first);
        }
        // States: first-use palette; UNKNOWN keeps its own palette entry and reads back as UNKNOWN.
        var s=PACK_SCRATCH.get();
        int[] palette=new int[16];int size=0;int[] index=s.index; // every entry is written below
        // Open-addressed state -> palette index (at most 4096 states, so 8192 slots never fill).
        int[] slotKeys=s.slotKeys,slotValues=s.slotValues,used=s.used;
        int lastValue=Integer.MIN_VALUE,lastIndex=-1;
        int prevValue=Integer.MIN_VALUE,prevIndex=-1;
        int firstLight=first==UNKNOWN?0:(first&255),lightDiff=0;
        for(int i=0;i<CELLS;i++){
            int v=cells[i];
            int state;
            if(v==UNKNOWN){
                state=UNKNOWN;
                lightDiff|=firstLight;
            }else{
                state=v>>>8;
                lightDiff|=(v&255)^firstLight;
            }
            if(state!=lastValue){
                if(state==prevValue){
                    int tv=lastValue,ti=lastIndex;
                    lastValue=prevValue;lastIndex=prevIndex;
                    prevValue=tv;prevIndex=ti;
                }else{
                    int slot=(state*0x9E3779B1>>>19)&(SLOTS-1);
                    while(slotKeys[slot]!=Integer.MIN_VALUE&&slotKeys[slot]!=state)slot=(slot+1)&(SLOTS-1);
                    int found;
                    if(slotKeys[slot]==state)found=slotValues[slot];
                    else{
                        if(size==palette.length)palette=Arrays.copyOf(palette,size*2);
                        palette[size]=state;used[size]=slot;found=size++;slotKeys[slot]=state;slotValues[slot]=found;
                    }
                    prevValue=lastValue;prevIndex=lastIndex;
                    lastValue=state;lastIndex=found;
                }
            }
            index[i]=lastIndex;
        }
        for(int u=0;u<size;u++)slotKeys[used[u]]=Integer.MIN_VALUE;
        if(size==1&&lightDiff==0)return uniform(first);
        boolean blockSame=(lightDiff&15)==0,skySame=(lightDiff&0xF0)==0;
        int firstBlock=firstLight&15,firstSky=firstLight>>>4;
        int bits=size<=1?0:32-Integer.numberOfLeadingZeros(size-1);
        long[] packed=bits==0?EMPTY_PACKED:new long[(CELLS*bits+63)/64];
        if(bits==4){
            for(int w=0,i=0;w<256;w++,i+=16){
                packed[w]=((long)index[i])
                        |((long)index[i+1]<<4)|((long)index[i+2]<<8)|((long)index[i+3]<<12)
                        |((long)index[i+4]<<16)|((long)index[i+5]<<20)|((long)index[i+6]<<24)|((long)index[i+7]<<28)
                        |((long)index[i+8]<<32)|((long)index[i+9]<<36)|((long)index[i+10]<<40)|((long)index[i+11]<<44)
                        |((long)index[i+12]<<48)|((long)index[i+13]<<52)|((long)index[i+14]<<56)|((long)index[i+15]<<60);
            }
        }else if(bits>0&&(bits&(bits-1))==0){
            int per=64/bits;
            for(int w=0,i=0;w<packed.length;w++){
                long cur=0L;
                for(int k=0,sh=0;k<per;k++,sh+=bits,i++)cur|=(long)index[i]<<sh;
                packed[w]=cur;
            }
        }else if(bits>0){
            long cur=0L;int shift=0,w=0;
            for(int i=0;i<CELLS;i++){
                long idx=index[i];
                cur|=idx<<shift;
                shift+=bits;
                if(shift>=64){
                    packed[w++]=cur;
                    shift-=64;
                    cur=shift==0?0L:(idx>>>(bits-shift));
                }
            }
            if(shift>0)packed[w]=cur;
        }
        // Nibble arrays only for light that varies (most nodes have constant sky or block light).
        byte[] block=blockSame?null:new byte[CELLS/2],sky=skySame?null:new byte[CELLS/2];
        if(block!=null&&sky!=null){
            for(int j=0,i=0;j<CELLS/2;j++,i+=2){
                int c0=cells[i],c1=cells[i+1];
                int l0=c0==UNKNOWN?0:c0&255,l1=c1==UNKNOWN?0:c1&255;
                block[j]=(byte)((l0&15)|((l1&15)<<4));
                sky[j]=(byte)(((l0>>>4)&15)|(l1&0xf0));
            }
        }else if(block!=null){
            for(int j=0,i=0;j<CELLS/2;j++,i+=2){
                int c0=cells[i],c1=cells[i+1];
                int b0=c0==UNKNOWN?0:c0&15,b1=c1==UNKNOWN?0:c1&15;
                block[j]=(byte)(b0|(b1<<4));
            }
        }else if(sky!=null){
            for(int j=0,i=0;j<CELLS/2;j++,i+=2){
                int c0=cells[i],c1=cells[i+1];
                int s0=c0==UNKNOWN?0:(c0>>>4)&15,s1=c1==UNKNOWN?0:(c1>>>4)&15;
                sky[j]=(byte)(s0|(s1<<4));
            }
        }
        return new IdNode(Arrays.copyOf(palette,size),packed,bits,block,(byte)firstBlock,sky,(byte)firstSky);
    }
    /** All cells the same value (one state and light, or all UNKNOWN). */
    public static IdNode uniform(int value){
        int state=value==UNKNOWN?UNKNOWN:value>>>8;
        byte b=(byte)(value==UNKNOWN?0:value&15),s=(byte)(value==UNKNOWN?0:(value>>>4)&15);
        return new IdNode(new int[]{state},EMPTY_PACKED,0,null,b,null,s);
    }
    /** Builds an IdNode directly from already-mapped palette IDs, bit-packed indices and light layers. */
    public static IdNode ofDirect(int[] palette,int bits,long[] packed,byte[] blockLight,byte constantBlock,byte[] skyLight,byte constantSky){
        if(palette.length==1)return ofUniformState(palette[0],blockLight,constantBlock,skyLight,constantSky);
        return new IdNode(palette,packed,bits,blockLight,constantBlock,skyLight,constantSky);
    }
    /** Re-packs power-of-two aligned block indices directly to minimal IdNode bits without unpacking/hashing 4096 cells. */
    public static IdNode repackLocal(int[] palette,int srcBits,long[] srcStorage,byte[] blockLight,byte constantBlock,byte[] skyLight,byte constantSky){
        if(palette.length==1)return ofUniformState(palette[0],blockLight,constantBlock,skyLight,constantSky);
        int targetBits=32-Integer.numberOfLeadingZeros(palette.length-1);
        long[] packed=new long[(CELLS*targetBits+63)/64];
        int per=64/srcBits;
        long srcMask=(1L<<srcBits)-1;
        int i=0;
        // Word-aligned only when targetBits divides 64 (a power of two); 3, 5, 6, 7 ... bits straddle words.
        if((targetBits&(targetBits-1))==0){
            int outWordIdx=0,outShift=0;long outWord=0;
            for(int w=0;w<srcStorage.length;w++){
                long v=srcStorage[w];
                int end=Math.min(CELLS,i+per);
                while(i<end){
                    int idx=(int)(v&srcMask);
                    if(idx>=palette.length)throw new IllegalArgumentException("Missing copied block palette entry");
                    v>>>=srcBits;
                    outWord|=(long)idx<<outShift;
                    outShift+=targetBits;
                    if(outShift==64){packed[outWordIdx++]=outWord;outWord=0;outShift=0;}
                    i++;
                }
            }
        }else{
            long outWord=0L;int outShift=0,outWordIdx=0;
            for(int w=0;w<srcStorage.length;w++){
                long v=srcStorage[w];
                int end=Math.min(CELLS,i+per);
                while(i<end){
                    int idx=(int)(v&srcMask);
                    if(idx>=palette.length)throw new IllegalArgumentException("Missing copied block palette entry");
                    v>>>=srcBits;
                    outWord|=(long)idx<<outShift;
                    outShift+=targetBits;
                    if(outShift>=64){
                        packed[outWordIdx++]=outWord;
                        outShift-=64;
                        outWord=outShift==0?0L:((long)idx>>>(targetBits-outShift));
                    }
                    i++;
                }
            }
            if(outShift>0)packed[outWordIdx]=outWord;
        }
        return new IdNode(palette,packed,targetBits,blockLight,constantBlock,skyLight,constantSky);
    }
    /** One uniform state across all 4096 cells with prebuilt nibble layers (null means constant nibble). */
    public static IdNode ofUniformState(int state,byte[] blockLight,byte constantBlock,byte[] skyLight,byte constantSky){
        if(state==UNKNOWN)return uniform(UNKNOWN);
        if(blockLight==null&&skyLight==null)return uniform((state<<8)|(constantBlock&15)|((constantSky&15)<<4));
        return new IdNode(new int[]{state},EMPTY_PACKED,0,blockLight,constantBlock,skyLight,constantSky);
    }

    public int state(int i){
        int p=bits==0?0:paletteIndex(i);return palette[p];
    }
    /** True when the node's local palette contains {@code state} (O(palette.length), no unpacking). */
    public boolean paletteContains(int state){
        for(int s:palette)if(s==state)return true;
        return false;
    }
    /** True when every state in the node's local palette satisfies {@code fullOpaqueFlag} (O(palette.length)). */
    public boolean allFullOpaque(int[] stateFlags,int fullOpaqueFlag){
        if(stateFlags==null||fullOpaqueFlag==0)return false;
        int n=stateFlags.length;
        for(int s:palette)if(s<0||s>=n||(stateFlags[s]&fullOpaqueFlag)==0)return false;
        return true;
    }
    /**
     * True when every cell on the touching 16x16 boundary face of a neighbour node has {@code fullOpaqueFlag}.
     * Uses the same face index convention as {@link #copyFaceIntoWindow(int, int[], int, int, int, int, int)}:
     * 0=-X neighbour (srcX=15), 1=+X (srcX=0), 2=-Y (srcY=15), 3=+Y (srcY=0), 4=-Z (srcZ=15), 5=+Z (srcZ=0).
     */
    public boolean boundaryFaceAllFullOpaque(int neighborFace,int[] stateFlags,int fullOpaqueFlag){
        if(stateFlags==null||fullOpaqueFlag==0)return false;
        if(allFullOpaque(stateFlags,fullOpaqueFlag))return true;
        if(bits==0)return false;
        int n=stateFlags.length;
        switch(neighborFace){
            case 0,1->{
                int srcX=neighborFace==0?15:0;
                for(int y=0;y<16;y++){
                    int ySrc=(y<<8)|srcX;
                    for(int z=0;z<16;z++){
                        int s=state(ySrc|(z<<4));
                        if(s<0||s>=n||(stateFlags[s]&fullOpaqueFlag)==0)return false;
                    }
                }
                return true;
            }
            case 2,3->{
                int yBase=(neighborFace==2?15:0)<<8;
                for(int i=0;i<256;i++){
                    int s=state(yBase|i);
                    if(s<0||s>=n||(stateFlags[s]&fullOpaqueFlag)==0)return false;
                }
                return true;
            }
            default->{
                int zBase=(neighborFace==4?15:0)<<4;
                for(int y=0;y<16;y++){
                    int yzBase=(y<<8)|zBase;
                    for(int x=0;x<16;x++){
                        int s=state(yzBase|x);
                        if(s<0||s>=n||(stateFlags[s]&fullOpaqueFlag)==0)return false;
                    }
                }
                return true;
            }
        }
    }
    private int paletteIndex(int i){
        long at=(long)i*bits;int word=(int)(at>>>6),offset=(int)(at&63);
        long value=packed[word]>>>offset;
        if(offset+bits>64)value|=packed[word+1]<<(64-offset);
        return (int)(value&((1L<<bits)-1));
    }
    public int light(int i){
        int b=blockLight==null?constantBlock:(blockLight[i>>1]>>((i&1)*4))&15;
        int s=skyLight==null?constantSky:(skyLight[i>>1]>>((i&1)*4))&15;
        return b|s<<4;
    }
    /** The cell value: {@code state << 8 | light}, or UNKNOWN. */
    public int cell(int i){
        int state=state(i);return state==UNKNOWN?UNKNOWN:state<<8|light(i);
    }
    public int[] cells(){return cellsInto(new int[CELLS],0);}
    /** {@link #cells} into {@code out} (4096 entries), which is returned. */
    public int[] cellsInto(int[] out){
        if(out.length!=CELLS)throw new IllegalArgumentException("An ID node has 4096 cells");
        return cellsInto(out,0);
    }
    /** Unpacks all 4096 cells into {@code out[outOffset .. outOffset + 4096)} and returns {@code out}. */
    public int[] cellsInto(int[] out,int outOffset){
        if(outOffset<0||outOffset+CELLS>out.length)throw new IllegalArgumentException("ID node destination range out of bounds");
        int cb=constantBlock&15,cs=constantSky&15,cl=cb|(cs<<4);
        if(bits==0){
            int st=palette[0];
            if(st==UNKNOWN){Arrays.fill(out,outOffset,outOffset+CELLS,UNKNOWN);return out;}
            int hi=st<<8;
            byte[] bl=this.blockLight,sl=this.skyLight;
            if(bl==null&&sl==null){Arrays.fill(out,outOffset,outOffset+CELLS,hi|cl);return out;}
            if(bl!=null&&sl!=null){
                for(int j=0,i=outOffset;j<CELLS/2;j++,i+=2){
                    int bb=bl[j]&255,sb=sl[j]&255;
                    out[i]=hi|(bb&15)|((sb&15)<<4);
                    out[i+1]=hi|(bb>>>4)|(sb&0xf0);
                }
            }else if(bl!=null){
                int hcs=hi|(cs<<4);
                for(int j=0,i=outOffset;j<CELLS/2;j++,i+=2){
                    int bb=bl[j]&255;
                    out[i]=hcs|(bb&15);
                    out[i+1]=hcs|(bb>>>4);
                }
            }else{
                int hcb=hi|cb;
                for(int j=0,i=outOffset;j<CELLS/2;j++,i+=2){
                    int sb=sl[j]&255;
                    out[i]=hcb|((sb&15)<<4);
                    out[i+1]=hcb|(sb&0xf0);
                }
            }
            return out;
        }
        int bBits=this.bits,mask=(1<<bBits)-1;long[] pWords=this.packed;int[] pal=this.palette;
        byte[] bl=this.blockLight,sl=this.skyLight;
        int palLen=pal.length;
        int[] spal=spalScratch(palLen);
        if(bl==null&&sl==null){
            for(int k=0;k<palLen;k++){int s=pal[k];spal[k]=s==UNKNOWN?UNKNOWN:((s<<8)|cl);}
            if((bBits&(bBits-1))==0){
                int per=64/bBits;
                for(int w=0,i=outOffset;w<pWords.length;w++){
                    long word=pWords[w];
                    for(int k=0;k<per;k++,i++){
                        out[i]=spal[(int)(word&mask)];
                        word>>>=bBits;
                    }
                }
            }else{
                long word=pWords[0];int avail=64,wIdx=1;
                for(int i=outOffset,end=outOffset+CELLS;i<end;i++){
                    int idx;
                    if(avail>=bBits){idx=(int)(word&mask);word>>>=bBits;avail-=bBits;}
                    else{long next=wIdx<pWords.length?pWords[wIdx++]:0L;idx=(int)((word|(next<<avail))&mask);word=next>>>(bBits-avail);avail+=64-bBits;}
                    out[i]=spal[idx];
                }
            }
            return out;
        }
        int baseLight=(bl==null?cb:0)|(sl==null?(cs<<4):0);
        // UNKNOWN == -1 (0xFFFFFFFF), so (UNKNOWN | lightByte) == UNKNOWN branchlessly.
        for(int k=0;k<palLen;k++){
            int s=pal[k];
            spal[k]=s==UNKNOWN?UNKNOWN:((s<<8)|baseLight);
        }
        if((bBits&(bBits-1))==0){
            int pairs=32/bBits,bBits2=bBits<<1;
            if(bl!=null&&sl!=null){
                for(int w=0,j=0,i=outOffset;w<pWords.length;w++){
                    long word=pWords[w];
                    for(int p=0;p<pairs;p++,j++,i+=2){
                        int bb=bl[j]&255,sb=sl[j]&255;
                        out[i]=spal[(int)(word&mask)]|(bb&15)|((sb&15)<<4);
                        out[i+1]=spal[(int)((word>>>bBits)&mask)]|(bb>>>4)|(sb&0xf0);
                        word>>>=bBits2;
                    }
                }
            }else if(bl!=null){
                for(int w=0,j=0,i=outOffset;w<pWords.length;w++){
                    long word=pWords[w];
                    for(int p=0;p<pairs;p++,j++,i+=2){
                        int bb=bl[j]&255;
                        out[i]=spal[(int)(word&mask)]|(bb&15);
                        out[i+1]=spal[(int)((word>>>bBits)&mask)]|(bb>>>4);
                        word>>>=bBits2;
                    }
                }
            }else{
                for(int w=0,j=0,i=outOffset;w<pWords.length;w++){
                    long word=pWords[w];
                    for(int p=0;p<pairs;p++,j++,i+=2){
                        int sb=sl[j]&255;
                        out[i]=spal[(int)(word&mask)]|((sb&15)<<4);
                        out[i+1]=spal[(int)((word>>>bBits)&mask)]|(sb&0xf0);
                        word>>>=bBits2;
                    }
                }
            }
            return out;
        }
        long word=pWords[0];int avail=64,wIdx=1;
        if(bl!=null&&sl!=null){
            for(int j=0,i=outOffset;j<CELLS/2;j++,i+=2){
                int idx0,idx1;
                if(avail>=bBits){idx0=(int)(word&mask);word>>>=bBits;avail-=bBits;}
                else{long next=wIdx<pWords.length?pWords[wIdx++]:0L;idx0=(int)((word|(next<<avail))&mask);word=next>>>(bBits-avail);avail+=64-bBits;}
                if(avail>=bBits){idx1=(int)(word&mask);word>>>=bBits;avail-=bBits;}
                else{long next=wIdx<pWords.length?pWords[wIdx++]:0L;idx1=(int)((word|(next<<avail))&mask);word=next>>>(bBits-avail);avail+=64-bBits;}
                int bb=bl[j]&255,sb=sl[j]&255;
                out[i]=spal[idx0]|(bb&15)|((sb&15)<<4);
                out[i+1]=spal[idx1]|(bb>>>4)|(sb&0xf0);
            }
        }else if(bl!=null){
            for(int j=0,i=outOffset;j<CELLS/2;j++,i+=2){
                int idx0,idx1;
                if(avail>=bBits){idx0=(int)(word&mask);word>>>=bBits;avail-=bBits;}
                else{long next=wIdx<pWords.length?pWords[wIdx++]:0L;idx0=(int)((word|(next<<avail))&mask);word=next>>>(bBits-avail);avail+=64-bBits;}
                if(avail>=bBits){idx1=(int)(word&mask);word>>>=bBits;avail-=bBits;}
                else{long next=wIdx<pWords.length?pWords[wIdx++]:0L;idx1=(int)((word|(next<<avail))&mask);word=next>>>(bBits-avail);avail+=64-bBits;}
                int bb=bl[j]&255;
                out[i]=spal[idx0]|(bb&15);
                out[i+1]=spal[idx1]|(bb>>>4);
            }
        }else{
            for(int j=0,i=outOffset;j<CELLS/2;j++,i+=2){
                int idx0,idx1;
                if(avail>=bBits){idx0=(int)(word&mask);word>>>=bBits;avail-=bBits;}
                else{long next=wIdx<pWords.length?pWords[wIdx++]:0L;idx0=(int)((word|(next<<avail))&mask);word=next>>>(bBits-avail);avail+=64-bBits;}
                if(avail>=bBits){idx1=(int)(word&mask);word>>>=bBits;avail-=bBits;}
                else{long next=wIdx<pWords.length?pWords[wIdx++]:0L;idx1=(int)((word|(next<<avail))&mask);word=next>>>(bBits-avail);avail+=64-bBits;}
                int sb=sl[j]&255;
                out[i]=spal[idx0]|((sb&15)<<4);
                out[i+1]=spal[idx1]|(sb&0xf0);
            }
        }
        return out;
    }

    /**
     * Unpacks all 4096 cells directly into a 3D padded window {@code out} at {@code (xOff, yOff, zOff)} with
     * Z-stride {@code strideW} and Y-stride {@code strideP}, avoiding intermediate {@code int[4096]} buffers.
     */
    public void cellsIntoWindow(int[] out,int xOff,int yOff,int zOff,int strideW,int strideP){
        if(uniformValue()){
            int uniformCell=uniformCell();
            for(int y=0;y<16;y++){
                int yBase=(yOff+y)*strideP+xOff;
                for(int z=0;z<16;z++){
                    int row=yBase+(zOff+z)*strideW;
                    Arrays.fill(out,row,row+16,uniformCell);
                }
            }
            return;
        }
        int cb=constantBlock&15,cs=constantSky&15,cl=cb|(cs<<4);
        byte[] bl=this.blockLight,sl=this.skyLight;
        if(bits==0){
            int st=palette[0];
            int hi=st<<8;
            for(int y=0,j=0;y<16;y++){
                int yBase=(yOff+y)*strideP+xOff;
                for(int z=0;z<16;z++){
                    int row=yBase+(zOff+z)*strideW;
                    for(int x=0;x<16;x+=2,j++){
                        int b0=bl==null?cb:(bl[j]&15),b1=bl==null?cb:((bl[j]>>>4)&15);
                        int s0=sl==null?cs:(sl[j]&15),s1=sl==null?cs:((sl[j]>>>4)&15);
                        out[row+x]=hi|b0|(s0<<4);
                        out[row+x+1]=hi|b1|(s1<<4);
                    }
                }
            }
            return;
        }
        int bBits=this.bits,mask=(1<<bBits)-1;long[] pWords=this.packed;int[] pal=this.palette;
        int palLen=pal.length;
        int[] spal=spalScratch(palLen);
        if(bl==null&&sl==null){
            for(int k=0;k<palLen;k++){int s=pal[k];spal[k]=s==UNKNOWN?UNKNOWN:((s<<8)|cl);}
            if(bBits==4){
                int wIdx=0;
                for(int y=0;y<16;y++){
                    int yBase=(yOff+y)*strideP+xOff;
                    for(int z=0;z<16;z++){
                        int row=yBase+(zOff+z)*strideW;
                        long word=pWords[wIdx++];
                        out[row]=spal[(int)(word&15)];
                        out[row+1]=spal[(int)((word>>>4)&15)];
                        out[row+2]=spal[(int)((word>>>8)&15)];
                        out[row+3]=spal[(int)((word>>>12)&15)];
                        out[row+4]=spal[(int)((word>>>16)&15)];
                        out[row+5]=spal[(int)((word>>>20)&15)];
                        out[row+6]=spal[(int)((word>>>24)&15)];
                        out[row+7]=spal[(int)((word>>>28)&15)];
                        out[row+8]=spal[(int)((word>>>32)&15)];
                        out[row+9]=spal[(int)((word>>>36)&15)];
                        out[row+10]=spal[(int)((word>>>40)&15)];
                        out[row+11]=spal[(int)((word>>>44)&15)];
                        out[row+12]=spal[(int)((word>>>48)&15)];
                        out[row+13]=spal[(int)((word>>>52)&15)];
                        out[row+14]=spal[(int)((word>>>56)&15)];
                        out[row+15]=spal[(int)(word>>>60)];
                    }
                }
            }else if((bBits&(bBits-1))==0){
                int wIdx=0,rem=0,per=64/bBits;long word=0;
                for(int y=0;y<16;y++){
                    int yBase=(yOff+y)*strideP+xOff;
                    for(int z=0;z<16;z++){
                        int row=yBase+(zOff+z)*strideW;
                        for(int x=0;x<16;x++){
                            if(rem==0){word=pWords[wIdx++];rem=per;}
                            out[row+x]=spal[(int)(word&mask)];
                            word>>>=bBits;rem--;
                        }
                    }
                }
            }else{
                long word=pWords[0];int avail=64,wIdx=1;
                for(int y=0;y<16;y++){
                    int yBase=(yOff+y)*strideP+xOff;
                    for(int z=0;z<16;z++){
                        int row=yBase+(zOff+z)*strideW;
                        for(int x=0;x<16;x++){
                            int idx;
                            if(avail>=bBits){idx=(int)(word&mask);word>>>=bBits;avail-=bBits;}
                            else{long next=wIdx<pWords.length?pWords[wIdx++]:0L;idx=(int)((word|(next<<avail))&mask);word=next>>>(bBits-avail);avail+=64-bBits;}
                            out[row+x]=spal[idx];
                        }
                    }
                }
            }
            return;
        }
        int baseLight=(bl==null?cb:0)|(sl==null?(cs<<4):0);
        // UNKNOWN == -1 (0xFFFFFFFF), so (UNKNOWN | lightByte) == UNKNOWN branchlessly.
        for(int k=0;k<palLen;k++){
            int s=pal[k];
            spal[k]=s==UNKNOWN?UNKNOWN:((s<<8)|baseLight);
        }
        if(bBits==4){
            int wIdx=0;
            if(bl!=null&&sl!=null){
                for(int y=0,j=0;y<16;y++){
                    int yBase=(yOff+y)*strideP+xOff;
                    for(int z=0;z<16;z++){
                        int row=yBase+(zOff+z)*strideW;
                        long word=pWords[wIdx++];
                        for(int x=0;x<16;x+=2,j++){
                            int bb=bl[j]&255,sb=sl[j]&255;
                            out[row+x]=spal[(int)(word&15)]|(bb&15)|((sb&15)<<4);
                            out[row+x+1]=spal[(int)((word>>>4)&15)]|(bb>>>4)|(sb&0xf0);
                            word>>>=8;
                        }
                    }
                }
            }else if(bl!=null){
                for(int y=0,j=0;y<16;y++){
                    int yBase=(yOff+y)*strideP+xOff;
                    for(int z=0;z<16;z++){
                        int row=yBase+(zOff+z)*strideW;
                        long word=pWords[wIdx++];
                        for(int x=0;x<16;x+=2,j++){
                            int bb=bl[j]&255;
                            out[row+x]=spal[(int)(word&15)]|(bb&15);
                            out[row+x+1]=spal[(int)((word>>>4)&15)]|(bb>>>4);
                            word>>>=8;
                        }
                    }
                }
            }else{
                for(int y=0,j=0;y<16;y++){
                    int yBase=(yOff+y)*strideP+xOff;
                    for(int z=0;z<16;z++){
                        int row=yBase+(zOff+z)*strideW;
                        long word=pWords[wIdx++];
                        for(int x=0;x<16;x+=2,j++){
                            int sb=sl[j]&255;
                            out[row+x]=spal[(int)(word&15)]|((sb&15)<<4);
                            out[row+x+1]=spal[(int)((word>>>4)&15)]|(sb&0xf0);
                            word>>>=8;
                        }
                    }
                }
            }
            return;
        }
        if((bBits&(bBits-1))==0){
            int wIdx=0,remPairs=0,pairs=32/bBits,bBits2=bBits<<1;long word=0;
            if(bl!=null&&sl!=null){
                for(int y=0,j=0;y<16;y++){
                    int yBase=(yOff+y)*strideP+xOff;
                    for(int z=0;z<16;z++){
                        int row=yBase+(zOff+z)*strideW;
                        for(int x=0;x<16;x+=2,j++){
                            if(remPairs==0){word=pWords[wIdx++];remPairs=pairs;}
                            int bb=bl[j]&255,sb=sl[j]&255;
                            out[row+x]=spal[(int)(word&mask)]|(bb&15)|((sb&15)<<4);
                            out[row+x+1]=spal[(int)((word>>>bBits)&mask)]|(bb>>>4)|(sb&0xf0);
                            word>>>=bBits2;remPairs--;
                        }
                    }
                }
            }else if(bl!=null){
                for(int y=0,j=0;y<16;y++){
                    int yBase=(yOff+y)*strideP+xOff;
                    for(int z=0;z<16;z++){
                        int row=yBase+(zOff+z)*strideW;
                        for(int x=0;x<16;x+=2,j++){
                            if(remPairs==0){word=pWords[wIdx++];remPairs=pairs;}
                            int bb=bl[j]&255;
                            out[row+x]=spal[(int)(word&mask)]|(bb&15);
                            out[row+x+1]=spal[(int)((word>>>bBits)&mask)]|(bb>>>4);
                            word>>>=bBits2;remPairs--;
                        }
                    }
                }
            }else{
                for(int y=0,j=0;y<16;y++){
                    int yBase=(yOff+y)*strideP+xOff;
                    for(int z=0;z<16;z++){
                        int row=yBase+(zOff+z)*strideW;
                        for(int x=0;x<16;x+=2,j++){
                            if(remPairs==0){word=pWords[wIdx++];remPairs=pairs;}
                            int sb=sl[j]&255;
                            out[row+x]=spal[(int)(word&mask)]|((sb&15)<<4);
                            out[row+x+1]=spal[(int)((word>>>bBits)&mask)]|(sb&0xf0);
                            word>>>=bBits2;remPairs--;
                        }
                    }
                }
            }
            return;
        }
        long word=pWords[0];int avail=64,wIdx=1;
        if(bl!=null&&sl!=null){
            for(int y=0,j=0;y<16;y++){
                int yBase=(yOff+y)*strideP+xOff;
                for(int z=0;z<16;z++){
                    int row=yBase+(zOff+z)*strideW;
                    for(int x=0;x<16;x+=2,j++){
                        int idx0,idx1;
                        if(avail>=bBits){idx0=(int)(word&mask);word>>>=bBits;avail-=bBits;}
                        else{long next=wIdx<pWords.length?pWords[wIdx++]:0L;idx0=(int)((word|(next<<avail))&mask);word=next>>>(bBits-avail);avail+=64-bBits;}
                        if(avail>=bBits){idx1=(int)(word&mask);word>>>=bBits;avail-=bBits;}
                        else{long next=wIdx<pWords.length?pWords[wIdx++]:0L;idx1=(int)((word|(next<<avail))&mask);word=next>>>(bBits-avail);avail+=64-bBits;}
                        int bb=bl[j]&255,sb=sl[j]&255;
                        out[row+x]=spal[idx0]|(bb&15)|((sb&15)<<4);
                        out[row+x+1]=spal[idx1]|(bb>>>4)|(sb&0xf0);
                    }
                }
            }
        }else if(bl!=null){
            for(int y=0,j=0;y<16;y++){
                int yBase=(yOff+y)*strideP+xOff;
                for(int z=0;z<16;z++){
                    int row=yBase+(zOff+z)*strideW;
                    for(int x=0;x<16;x+=2,j++){
                        int idx0,idx1;
                        if(avail>=bBits){idx0=(int)(word&mask);word>>>=bBits;avail-=bBits;}
                        else{long next=wIdx<pWords.length?pWords[wIdx++]:0L;idx0=(int)((word|(next<<avail))&mask);word=next>>>(bBits-avail);avail+=64-bBits;}
                        if(avail>=bBits){idx1=(int)(word&mask);word>>>=bBits;avail-=bBits;}
                        else{long next=wIdx<pWords.length?pWords[wIdx++]:0L;idx1=(int)((word|(next<<avail))&mask);word=next>>>(bBits-avail);avail+=64-bBits;}
                        int bb=bl[j]&255;
                        out[row+x]=spal[idx0]|(bb&15);
                        out[row+x+1]=spal[idx1]|(bb>>>4);
                    }
                }
            }
        }else{
            for(int y=0,j=0;y<16;y++){
                int yBase=(yOff+y)*strideP+xOff;
                for(int z=0;z<16;z++){
                    int row=yBase+(zOff+z)*strideW;
                    for(int x=0;x<16;x+=2,j++){
                        int idx0,idx1;
                        if(avail>=bBits){idx0=(int)(word&mask);word>>>=bBits;avail-=bBits;}
                        else{long next=wIdx<pWords.length?pWords[wIdx++]:0L;idx0=(int)((word|(next<<avail))&mask);word=next>>>(bBits-avail);avail+=64-bBits;}
                        if(avail>=bBits){idx1=(int)(word&mask);word>>>=bBits;avail-=bBits;}
                        else{long next=wIdx<pWords.length?pWords[wIdx++]:0L;idx1=(int)((word|(next<<avail))&mask);word=next>>>(bBits-avail);avail+=64-bBits;}
                        int sb=sl[j]&255;
                        out[row+x]=spal[idx0]|((sb&15)<<4);
                        out[row+x+1]=spal[idx1]|(sb&0xf0);
                    }
                }
            }
        }
    }

    private static int lightNibbleAt(int src,byte[] bl,byte[] sl){
        int j=src>>>1;
        int shift=(src&1)<<2;
        int l=bl==null?0:((bl[j]>>>shift)&15);
        if(sl!=null)l|=((sl[j]>>>shift)&15)<<4;
        return l;
    }

    /**
     * Unpacks one 16×16 boundary face of this node linearly into {@code dst[dstOffset .. dstOffset + 256)}
     * matching {@code VulkanIdMesher.packCoarseAroundFace} coordinate order.
     */
    public void copyFaceLinear(int face,int[] dst,int dstOffset){
        if(uniformValue()){
            Arrays.fill(dst,dstOffset,dstOffset+256,uniformCell());
            return;
        }
        int strideW=face<2?1:(face<4?16:0);
        int strideP=face<2||face>=4?16:0;
        copyFaceIntoWindow(face,dst,dstOffset,0,0,strideW,strideP);
    }

    /**
     * Unpacks one 16×16 boundary face of this node directly into a 3D padded window {@code out} at
     * {@code (xOff, yOff, zOff)} with Z-stride {@code strideW} and Y-stride {@code strideP}.
     * Face index: 0=-X neighbour (srcX=15), 1=+X neighbour (srcX=0), 2=-Y neighbour (srcY=15),
     * 3=+Y neighbour (srcY=0), 4=-Z neighbour (srcZ=15), 5=+Z neighbour (srcZ=0).
     */
    public void copyFaceIntoWindow(int face,int[] out,int xOff,int yOff,int zOff,int strideW,int strideP){
        if(uniformValue()){
            int u=uniformCell();
            switch(face){
                case 0,1->{
                    int at=yOff*strideP+zOff*strideW+xOff;
                    for(int y=0;y<16;y++,at+=strideP)for(int z=0,p=at;z<16;z++,p+=strideW)out[p]=u;
                }
                case 2,3->{
                    int row=yOff*strideP+zOff*strideW+xOff;
                    for(int z=0;z<16;z++,row+=strideW)Arrays.fill(out,row,row+16,u);
                }
                default->{
                    int row=yOff*strideP+zOff*strideW+xOff;
                    for(int y=0;y<16;y++,row+=strideP)Arrays.fill(out,row,row+16,u);
                }
            }
            return;
        }
        int cb=constantBlock&15,cs=constantSky&15;
        byte[] bl=this.blockLight,sl=this.skyLight;
        boolean constantLight=bl==null&&sl==null;
        int[] pal=this.palette;
        int palLen=pal.length;
        int[] spal=spalScratch(palLen);
        int baseLight=(bl==null?cb:0)|(sl==null?(cs<<4):0);
        for(int k=0;k<palLen;k++){
            int s=pal[k];
            spal[k]=s==UNKNOWN?UNKNOWN:((s<<8)|baseLight);
        }
        int bBits=this.bits,mask=(1<<bBits)-1;
        long[] pWords=this.packed;
        switch(face){
            case 0,1->{
                int srcX=face==0?15:0;
                int at=yOff*strideP+zOff*strideW+xOff;
                if(constantLight){
                    if(bBits==4){
                        int shift=srcX<<2;
                        for(int y=0;y<16;y++,at+=strideP){
                            int wBase=y<<4;
                            for(int z=0,p=at;z<16;z++,p+=strideW)out[p]=spal[(int)((pWords[wBase+z]>>>shift)&15)];
                        }
                    }else{
                        for(int y=0;y<16;y++,at+=strideP){
                            int ySrc=(y<<8)|srcX;
                            for(int z=0,p=at;z<16;z++,p+=strideW){
                                int src=ySrc|(z<<4);
                                long bitPos=(long)src*bBits;int wIdx=(int)(bitPos>>>6),off=(int)(bitPos&63);
                                long val=pWords[wIdx]>>>off;
                                if(off+bBits>64)val|=pWords[wIdx+1]<<(64-off);
                                out[p]=spal[(int)(val&mask)];
                            }
                        }
                    }
                    return;
                }
                if(bBits==0){
                    int s0=spal[0];
                    for(int y=0;y<16;y++,at+=strideP){
                        int ySrc=(y<<8)|srcX;
                        for(int z=0,p=at;z<16;z++,p+=strideW){
                            out[p]=s0|lightNibbleAt(ySrc|(z<<4),bl,sl);
                        }
                    }
                }else if(bBits==4){
                    int shift=srcX<<2;
                    for(int y=0;y<16;y++,at+=strideP){
                        int ySrc=(y<<8)|srcX,wBase=y<<4;
                        for(int z=0,p=at;z<16;z++,p+=strideW){
                            int pIdx=(int)((pWords[wBase+z]>>>shift)&15);
                            out[p]=spal[pIdx]|lightNibbleAt(ySrc|(z<<4),bl,sl);
                        }
                    }
                }else{
                    for(int y=0;y<16;y++,at+=strideP){
                        int ySrc=(y<<8)|srcX;
                        for(int z=0,p=at;z<16;z++,p+=strideW){
                            int src=ySrc|(z<<4);
                            long bitPos=(long)src*bBits;int wIdx=(int)(bitPos>>>6),off=(int)(bitPos&63);
                            long val=pWords[wIdx]>>>off;
                            if(off+bBits>64)val|=pWords[wIdx+1]<<(64-off);
                            out[p]=spal[(int)(val&mask)]|lightNibbleAt(src,bl,sl);
                        }
                    }
                }
            }
            case 2,3->{
                int srcBase=(face==2?15:0)<<8;
                int dstBase=yOff*strideP+zOff*strideW+xOff;
                if(constantLight){
                    if(bBits==4){
                        int wIdx=srcBase>>>4;
                        for(int z=0;z<16;z++,dstBase+=strideW){
                            long word=pWords[wIdx++];
                            for(int x=0;x<16;x+=2,word>>>=8){
                                out[dstBase+x]=spal[(int)(word&15)];
                                out[dstBase+x+1]=spal[(int)((word>>>4)&15)];
                            }
                        }
                    }else{
                        long bitPos=(long)srcBase*bBits;
                        int wIdx=(int)(bitPos>>>6),off=(int)(bitPos&63);
                        long word=pWords[wIdx++]>>>off;int avail=64-off;
                        for(int z=0;z<16;z++,dstBase+=strideW){
                            for(int x=0;x<16;x++){
                                int idx;
                                if(avail>=bBits){idx=(int)(word&mask);word>>>=bBits;avail-=bBits;}
                                else{long next=wIdx<pWords.length?pWords[wIdx++]:0L;idx=(int)((word|(next<<avail))&mask);word=next>>>(bBits-avail);avail+=64-bBits;}
                                out[dstBase+x]=spal[idx];
                            }
                        }
                    }
                    return;
                }
                int j=srcBase>>>1;
                if(bBits==0){
                    int s0=spal[0];
                    for(int z=0;z<16;z++,dstBase+=strideW){
                        for(int x=0;x<16;x+=2,j++){
                            int b=bl==null?0:(bl[j]&255),s=sl==null?0:(sl[j]&255);
                            out[dstBase+x]=s0|(b&15)|((s&15)<<4);
                            out[dstBase+x+1]=s0|(b>>>4)|(s&0xf0);
                        }
                    }
                }else if(bBits==4){
                    int wIdx=srcBase>>>4;
                    for(int z=0;z<16;z++,dstBase+=strideW){
                        long word=pWords[wIdx++];
                        for(int x=0;x<16;x+=2,j++,word>>>=8){
                            int p0=(int)(word&15),p1=(int)((word>>>4)&15);
                            int b=bl==null?0:(bl[j]&255),s=sl==null?0:(sl[j]&255);
                            out[dstBase+x]=spal[p0]|(b&15)|((s&15)<<4);
                            out[dstBase+x+1]=spal[p1]|(b>>>4)|(s&0xf0);
                        }
                    }
                }else{
                    long bitPos=(long)srcBase*bBits;
                    int wIdx=(int)(bitPos>>>6),off=(int)(bitPos&63);
                    long word=pWords[wIdx++]>>>off;int avail=64-off;
                    for(int z=0;z<16;z++,dstBase+=strideW){
                        for(int x=0;x<16;x+=2,j++){
                            int idx0,idx1;
                            if(avail>=bBits){idx0=(int)(word&mask);word>>>=bBits;avail-=bBits;}
                            else{long next=wIdx<pWords.length?pWords[wIdx++]:0L;idx0=(int)((word|(next<<avail))&mask);word=next>>>(bBits-avail);avail+=64-bBits;}
                            if(avail>=bBits){idx1=(int)(word&mask);word>>>=bBits;avail-=bBits;}
                            else{long next=wIdx<pWords.length?pWords[wIdx++]:0L;idx1=(int)((word|(next<<avail))&mask);word=next>>>(bBits-avail);avail+=64-bBits;}
                            int b=bl==null?0:(bl[j]&255),s=sl==null?0:(sl[j]&255);
                            out[dstBase+x]=spal[idx0]|(b&15)|((s&15)<<4);
                            out[dstBase+x+1]=spal[idx1]|(b>>>4)|(s&0xf0);
                        }
                    }
                }
            }
            default->{
                int srcZ=(face==4?15:0)<<4;
                int dstBase=yOff*strideP+zOff*strideW+xOff;
                if(constantLight){
                    if(bBits==4){
                        for(int y=0;y<16;y++,dstBase+=strideP){
                            long word=pWords[((y<<8)|srcZ)>>>4];
                            for(int x=0;x<16;x+=2,word>>>=8){
                                out[dstBase+x]=spal[(int)(word&15)];
                                out[dstBase+x+1]=spal[(int)((word>>>4)&15)];
                            }
                        }
                    }else{
                        for(int y=0;y<16;y++,dstBase+=strideP){
                            int src=(y<<8)|srcZ;
                            long bitPos=(long)src*bBits;
                            int wIdx=(int)(bitPos>>>6),off=(int)(bitPos&63);
                            long word=pWords[wIdx++]>>>off;int avail=64-off;
                            for(int x=0;x<16;x++){
                                int idx;
                                if(avail>=bBits){idx=(int)(word&mask);word>>>=bBits;avail-=bBits;}
                                else{long next=wIdx<pWords.length?pWords[wIdx++]:0L;idx=(int)((word|(next<<avail))&mask);word=next>>>(bBits-avail);avail+=64-bBits;}
                                out[dstBase+x]=spal[idx];
                            }
                        }
                    }
                    return;
                }
                if(bBits==0){
                    int s0=spal[0];
                    for(int y=0;y<16;y++,dstBase+=strideP){
                        int j=((y<<8)|srcZ)>>>1;
                        for(int x=0;x<16;x+=2,j++){
                            int b=bl==null?0:(bl[j]&255),s=sl==null?0:(sl[j]&255);
                            out[dstBase+x]=s0|(b&15)|((s&15)<<4);
                            out[dstBase+x+1]=s0|(b>>>4)|(s&0xf0);
                        }
                    }
                }else if(bBits==4){
                    for(int y=0;y<16;y++,dstBase+=strideP){
                        int src=(y<<8)|srcZ;
                        long word=pWords[src>>>4];
                        int j=src>>>1;
                        for(int x=0;x<16;x+=2,j++,word>>>=8){
                            int p0=(int)(word&15),p1=(int)((word>>>4)&15);
                            int b=bl==null?0:(bl[j]&255),s=sl==null?0:(sl[j]&255);
                            out[dstBase+x]=spal[p0]|(b&15)|((s&15)<<4);
                            out[dstBase+x+1]=spal[p1]|(b>>>4)|(s&0xf0);
                        }
                    }
                }else{
                    for(int y=0;y<16;y++,dstBase+=strideP){
                        int src=(y<<8)|srcZ;
                        long bitPos=(long)src*bBits;
                        int wIdx=(int)(bitPos>>>6),off=(int)(bitPos&63);
                        long word=pWords[wIdx++]>>>off;int avail=64-off;
                        int j=src>>>1;
                        for(int x=0;x<16;x+=2,j++){
                            int idx0,idx1;
                            if(avail>=bBits){idx0=(int)(word&mask);word>>>=bBits;avail-=bBits;}
                            else{long next=wIdx<pWords.length?pWords[wIdx++]:0L;idx0=(int)((word|(next<<avail))&mask);word=next>>>(bBits-avail);avail+=64-bBits;}
                            if(avail>=bBits){idx1=(int)(word&mask);word>>>=bBits;avail-=bBits;}
                            else{long next=wIdx<pWords.length?pWords[wIdx++]:0L;idx1=(int)((word|(next<<avail))&mask);word=next>>>(bBits-avail);avail+=64-bBits;}
                            int b=bl==null?0:(bl[j]&255),s=sl==null?0:(sl[j]&255);
                            out[dstBase+x]=spal[idx0]|(b&15)|((s&15)<<4);
                            out[dstBase+x+1]=spal[idx1]|(b>>>4)|(s&0xf0);
                        }
                    }
                }
            }
        }
    }
    /** Number of distinct states in this node's palette. */
    public int paletteSize(){return palette.length;}
    /** State ID at palette index {@code i} (may be {@link #UNKNOWN}). */
    public int paletteState(int i){return palette[i];}
    /** Whether any cell is unknown (no source below it yet). */
    public boolean hasUnknown(){for(int state:palette)if(state==UNKNOWN)return true;return false;}
    /** Whether any cell in Y layers {@code [yStart, yEnd)} (0..16) is {@link #UNKNOWN}, without unpacking light. */
    public boolean hasUnknownInYRange(int yStart,int yEnd){
        if(yStart>=yEnd)return false;
        int unkIdx=-1;
        for(int k=0;k<palette.length;k++)if(palette[k]==UNKNOWN){unkIdx=k;break;}
        if(unkIdx<0)return false;
        if(bits==0)return true;
        int start=yStart<<8,end=yEnd<<8,bBits=this.bits,mask=(1<<bBits)-1;
        long[] pWords=this.packed;
        long bitPos=(long)start*bBits;
        int wIdx=(int)(bitPos>>>6),offset=(int)(bitPos&63);
        long word=pWords[wIdx++]>>>offset;
        int avail=64-offset;
        for(int i=start;i<end;i++){
            int idx;
            if(avail>=bBits){idx=(int)(word&mask);word>>>=bBits;avail-=bBits;}
            else{long next=wIdx<pWords.length?pWords[wIdx++]:0L;idx=(int)((word|(next<<avail))&mask);word=next>>>(bBits-avail);avail+=64-bBits;}
            if(idx==unkIdx)return true;
        }
        return false;
    }
    /** Whether every cell holds the given state (even if light varies). */
    public boolean uniformState(int state){return bits==0&&palette[0]==state;}
    /** Whether the node palette contains only {@code emptyState} and/or {@link #UNKNOWN}. */
    public boolean onlyEmptyOrUnknown(int emptyState){for(int state:palette)if(state!=emptyState&&state!=UNKNOWN)return false;return true;}
    /** Whether all 4096 cells share the same light (UNKNOWN cells carry 0 light). */
    public boolean lightSame(){return blockLight==null&&skyLight==null;}
    public int firstLight(){return (constantBlock&15)|((constantSky&15)<<4);}
    public int stateMask(IdPalette pal){int mask=0;for(int s:palette)if(s!=UNKNOWN)mask|=pal.flags(s);return mask;}
    /** Same UNKNOWN mask and cell light, with all non-UNKNOWN states replaced by {@code emptyState}. */
    public IdNode asEmptyChannel(int emptyState){
        if(!hasUnknown())return ofUniformState(emptyState,blockLight,constantBlock,skyLight,constantSky);
        if(bits==0)return this;
        int[] emptyPalette=palette.clone();
        for(int i=0;i<emptyPalette.length;i++)if(emptyPalette[i]!=UNKNOWN)emptyPalette[i]=emptyState;
        return new IdNode(emptyPalette,packed,bits,blockLight,constantBlock,skyLight,constantSky);
    }
    public boolean uniformValue(){return bits==0&&blockLight==null&&skyLight==null;}
    /** Packed cell value when {@link #uniformValue()} is true. */
    public int uniformCell(){return palette[0]==UNKNOWN?UNKNOWN:(palette[0]<<8)|firstLight();}
    /** Retained bytes, for budgets. */
    public long bytes(){
        return 64L+palette.length*4L+packed.length*8L+(blockLight==null?0:blockLight.length)+(skyLight==null?0:skyLight.length);
    }
    /** Encoded size of {@link #write}. */
    public int encodedBytes(){
        return 4+palette.length*4+1+packed.length*8+2+(blockLight==null?0:blockLight.length)+(skyLight==null?0:skyLight.length);
    }
    /**
     * The compact form as stored (IdSectionStore): palette size and states, bits, packed words, then per light channel a
     * flag byte (0 constant with its value, 1 nibble array follows). Little work: no re-packing.
     */
    public void write(java.nio.ByteBuffer out){
        if(out.hasArray()&&out.order()==java.nio.ByteOrder.BIG_ENDIAN){
            int need=encodedBytes();
            if(out.remaining()<need)throw new java.nio.BufferOverflowException();
            byte[] dst=out.array();
            int pos=out.arrayOffset()+out.position();
            BE_INT_ARRAY.set(dst,pos,palette.length);pos+=4;
            for(int state:palette){BE_INT_ARRAY.set(dst,pos,state);pos+=4;}
            dst[pos++]=(byte)bits;
            for(long word:packed){BE_LONG_ARRAY.set(dst,pos,word);pos+=8;}
            if(blockLight==null)dst[pos++]=(byte)(constantBlock&15);
            else{dst[pos++]=(byte)0x80;System.arraycopy(blockLight,0,dst,pos,blockLight.length);pos+=blockLight.length;}
            if(skyLight==null)dst[pos++]=(byte)(constantSky&15);
            else{dst[pos++]=(byte)0x80;System.arraycopy(skyLight,0,dst,pos,skyLight.length);pos+=skyLight.length;}
            out.position(pos-out.arrayOffset());
            return;
        }
        out.putInt(palette.length);for(int state:palette)out.putInt(state);
        out.put((byte)bits);for(long word:packed)out.putLong(word);
        lightTo(out,blockLight,constantBlock);lightTo(out,skyLight,constantSky);
    }
    private static void lightTo(java.nio.ByteBuffer out,byte[] nibbles,byte constant){
        if(nibbles==null){out.put((byte)(constant&15));}else{out.put((byte)0x80);out.put(nibbles);}
    }
    public static final int MIN_ENCODED_BYTES=4+4+1+2;
    public static final int MAX_ENCODED_BYTES=4+CELLS*4+1+((CELLS*12+63)/64)*8+2*(1+CELLS/2);
    public static IdNode read(java.nio.ByteBuffer in){
        if(in.remaining()<MIN_ENCODED_BYTES)throw new IllegalArgumentException("Truncated ID node");
        boolean arrayFast=in.hasArray()&&in.order()==java.nio.ByteOrder.BIG_ENDIAN;
        byte[] src=arrayFast?in.array():null;
        int pos=arrayFast?in.arrayOffset()+in.position():0;
        int rem=in.remaining();
        int size=arrayFast?(int)BE_INT_ARRAY.get(src,pos):in.getInt();
        pos+=4;rem-=4;
        if(size<1||size>CELLS)throw new IllegalArgumentException("Bad ID node palette");
        if(rem<size*4L+1L)throw new IllegalArgumentException("Truncated ID node palette");
        int[] palette=new int[size];
        if(arrayFast){
            for(int i=0;i<size;i++,pos+=4)palette[i]=(int)BE_INT_ARRAY.get(src,pos);
        }else{
            for(int i=0;i<size;i++)palette[i]=in.getInt();
        }
        int bits=arrayFast?src[pos++]:in.get();
        rem-=size*4+1;
        if(bits<0||bits>12||(bits==0)!=(size==1)||(bits>0&&size>(1<<bits)))throw new IllegalArgumentException("Bad ID node bits");
        int packedLen=bits==0?0:(CELLS*bits+63)/64;
        if(rem<packedLen*8L+2L)throw new IllegalArgumentException("Truncated ID node packed data");
        long[] packed=packedLen==0?EMPTY_PACKED:new long[packedLen];
        if(arrayFast){
            for(int i=0;i<packedLen;i++,pos+=8)packed[i]=(long)BE_LONG_ARRAY.get(src,pos);
            in.position(pos-in.arrayOffset());
        }else{
            for(int i=0;i<packedLen;i++)packed[i]=in.getLong();
        }
        if(bits>0&&size<(1<<bits)){
            if(bits==2&&size==3){
                for(int w=0;w<packedLen;w++){
                    long word=packed[w];
                    if(((word&(word>>>1))&0x5555555555555555L)!=0L)
                        throw new IllegalArgumentException("ID node palette index out of range");
                }
            }else if(bits==4&&size>=8){
                for(int w=0;w<packedLen;w++){
                    long word=packed[w];
                    if((word&0x8888888888888888L)==0L)continue;
                    for(int k=0;k<16;k++){
                        if((int)(word&15)>=size)throw new IllegalArgumentException("ID node palette index out of range");
                        word>>>=4;
                    }
                }
            }else{
                long mask=(1L<<bits)-1L;
                if((bits&(bits-1))==0){
                    int per=64/bits;
                    for(int w=0;w<packed.length;w++){
                        long word=packed[w];
                        for(int k=0;k<per;k++){
                            if((int)(word&mask)>=size)throw new IllegalArgumentException("ID node palette index out of range");
                            word>>>=bits;
                        }
                    }
                }else{
                    long word=packed[0];int avail=64,wIdx=1;
                    for(int i=0;i<CELLS;i++){
                        int idx;
                        if(avail>=bits){idx=(int)(word&mask);word>>>=bits;avail-=bits;}
                        else{long next=wIdx<packed.length?packed[wIdx++]:0L;idx=(int)((word|(next<<avail))&mask);word=next>>>(bits-avail);avail+=64-bits;}
                        if(idx>=size)throw new IllegalArgumentException("ID node palette index out of range");
                    }
                }
            }
        }
        if(in.remaining()<2)throw new IllegalArgumentException("Truncated ID node light headers");
        int blockFlag=in.get()&255;byte[] block=null;byte constantBlock=0;
        if(blockFlag==0x80){if(in.remaining()<CELLS/2+1)throw new IllegalArgumentException("Truncated ID node block light");block=new byte[CELLS/2];in.get(block);}
        else if((blockFlag&~15)!=0)throw new IllegalArgumentException("Bad ID node block light flag");
        else constantBlock=(byte)blockFlag;
        if(in.remaining()<1)throw new IllegalArgumentException("Truncated ID node sky light header");
        int skyFlag=in.get()&255;byte[] sky=null;byte constantSky=0;
        if(skyFlag==0x80){if(in.remaining()<CELLS/2)throw new IllegalArgumentException("Truncated ID node sky light");sky=new byte[CELLS/2];in.get(sky);}
        else if((skyFlag&~15)!=0)throw new IllegalArgumentException("Bad ID node sky light flag");
        else constantSky=(byte)skyFlag;
        if(in.hasRemaining())throw new IllegalArgumentException("Trailing bytes in ID node");
        return new IdNode(palette,packed,bits,block,constantBlock,sky,constantSky);
    }
    static final int COLD_HAS_UNKNOWN=1,COLD_ONLY_EMPTY_OR_UNKNOWN=2,COLD_UNIFORM=4,COLD_RAW=8;
    private static final int MAX_ENCODED_SCRATCH=32_768;
    private static final ThreadLocal<byte[]> COLD_RAW_SCRATCH=ThreadLocal.withInitial(()->new byte[MAX_ENCODED_SCRATCH]);
    private static final ThreadLocal<byte[]> COLD_ZSTD_SCRATCH=ThreadLocal.withInitial(()->new byte[(int)com.github.luben.zstd.Zstd.compressBound(MAX_ENCODED_SCRATCH)]);

    /**
     * Serializes and Zstd-compresses this ancestor node into a single self-describing byte array, storing
     * completeness/empty flags in {@code blob[0]} so cold queries avoid decompressing.
     */
    public byte[] encodeCold(int emptyState){
        int flags=0;
        if(hasUnknown())flags|=COLD_HAS_UNKNOWN;
        if(onlyEmptyOrUnknown(emptyState))flags|=COLD_ONLY_EMPTY_OR_UNKNOWN;
        if(uniformValue()){
            flags|=COLD_UNIFORM;
            int st=palette[0];
            byte[] out=new byte[7];
            out[0]=(byte)flags;
            out[1]=(byte)(st>>>24);
            out[2]=(byte)(st>>>16);
            out[3]=(byte)(st>>>8);
            out[4]=(byte)st;
            out[5]=constantBlock;
            out[6]=constantSky;
            return out;
        }
        int rawLen=encodedBytes();
        byte[] raw=rawLen<=MAX_ENCODED_SCRATCH?COLD_RAW_SCRATCH.get():new byte[rawLen];
        write(java.nio.ByteBuffer.wrap(raw,0,rawLen));
        long bound=com.github.luben.zstd.Zstd.compressBound(rawLen);
        byte[] zOut=bound<=COLD_ZSTD_SCRATCH.get().length?COLD_ZSTD_SCRATCH.get():new byte[(int)bound];
        long zLen=com.github.luben.zstd.Zstd.compressByteArray(zOut,0,zOut.length,raw,0,rawLen,1);
        if(!com.github.luben.zstd.Zstd.isError(zLen)&&zLen>0&&5L+zLen<1L+rawLen){
            byte[] blob=new byte[5+(int)zLen];
            blob[0]=(byte)flags;
            blob[1]=(byte)(rawLen>>>24);
            blob[2]=(byte)(rawLen>>>16);
            blob[3]=(byte)(rawLen>>>8);
            blob[4]=(byte)rawLen;
            System.arraycopy(zOut,0,blob,5,(int)zLen);
            return blob;
        }
        byte[] blob=new byte[1+rawLen];
        blob[0]=(byte)(flags|COLD_RAW);
        System.arraycopy(raw,0,blob,1,rawLen);
        return blob;
    }

    public static boolean coldHasUnknown(byte[] blob){return (blob[0]&COLD_HAS_UNKNOWN)!=0;}
    public static boolean coldOnlyEmptyOrUnknown(byte[] blob){return (blob[0]&COLD_ONLY_EMPTY_OR_UNKNOWN)!=0;}
    static int coldUniformState(byte[] blob){
        if(blob==null||blob.length!=7||(blob[0]&COLD_UNIFORM)==0)return UNKNOWN;
        return ((blob[1]&255)<<24)|((blob[2]&255)<<16)|((blob[3]&255)<<8)|(blob[4]&255);
    }
    static boolean coldHasUnknown(int flags){return (flags&COLD_HAS_UNKNOWN)!=0;}
    static boolean coldOnlyEmptyOrUnknown(int flags){return (flags&COLD_ONLY_EMPTY_OR_UNKNOWN)!=0;}

    public static IdNode decodeCold(byte[] blob){
        if(blob==null||blob.length<1)throw new IllegalArgumentException("Empty cold IdNode payload");
        int flags=blob[0]&255;
        if((flags&COLD_UNIFORM)!=0){
            if(blob.length!=7||(blob[5]&~15)!=0||(blob[6]&~15)!=0)throw new IllegalArgumentException("Invalid uniform cold IdNode payload");
            int st=((blob[1]&255)<<24)|((blob[2]&255)<<16)|((blob[3]&255)<<8)|(blob[4]&255);
            return new IdNode(new int[]{st},EMPTY_PACKED,0,null,blob[5],null,blob[6]);
        }
        if((flags&COLD_RAW)!=0){
            if(blob.length<1+MIN_ENCODED_BYTES||blob.length>1+MAX_ENCODED_BYTES)throw new IllegalArgumentException("Invalid raw cold IdNode length");
            return read(java.nio.ByteBuffer.wrap(blob,1,blob.length-1));
        }
        if(blob.length<6)throw new IllegalArgumentException("Truncated compressed cold IdNode payload");
        int rawLen=((blob[1]&255)<<24)|((blob[2]&255)<<16)|((blob[3]&255)<<8)|(blob[4]&255);
        if(rawLen<MIN_ENCODED_BYTES||rawLen>MAX_ENCODED_BYTES)throw new IllegalArgumentException("Invalid cold IdNode decoded length: "+rawLen);
        byte[] raw=rawLen<=MAX_ENCODED_SCRATCH?COLD_RAW_SCRATCH.get():new byte[rawLen];
        long got=com.github.luben.zstd.Zstd.decompressByteArray(raw,0,rawLen,blob,5,blob.length-5);
        if(com.github.luben.zstd.Zstd.isError(got)||got!=rawLen)
            throw new IllegalStateException("Corrupt cold IdNode payload: "+com.github.luben.zstd.Zstd.getErrorName(got));
        return read(java.nio.ByteBuffer.wrap(raw,0,rawLen));
    }

    public boolean sameCells(IdNode other){
        if(other==this)return true;
        for(int i=0;i<CELLS;i++)if(cell(i)!=other.cell(i))return false;
        return true;
    }
}
