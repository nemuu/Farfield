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
    private static final ThreadLocal<int[]> SLOT_KEYS=ThreadLocal.withInitial(()->new int[SLOTS]),SLOT_VALUES=ThreadLocal.withInitial(()->new int[SLOTS]),
            INDEX=ThreadLocal.withInitial(()->new int[CELLS]);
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
        // States: first-use palette; UNKNOWN keeps its own palette entry and reads back as UNKNOWN.
        int[] palette=new int[16];int size=0;int[] index=INDEX.get(); // every entry is written below
        // Open-addressed state → palette index (at most 4096 states, so 8192 slots never fill).
        int[] slotKeys=SLOT_KEYS.get(),slotValues=SLOT_VALUES.get();Arrays.fill(slotKeys,Integer.MIN_VALUE);
        int lastValue=Integer.MIN_VALUE,lastIndex=-1;
        for(int i=0;i<CELLS;i++){
            int state=cells[i]==UNKNOWN?UNKNOWN:cells[i]>>>8;
            if(state!=lastValue){
                int slot=(state*0x9E3779B1>>>19)&(SLOTS-1);
                while(slotKeys[slot]!=Integer.MIN_VALUE&&slotKeys[slot]!=state)slot=(slot+1)&(SLOTS-1);
                int found;
                if(slotKeys[slot]==state)found=slotValues[slot];
                else{
                    if(size==palette.length)palette=Arrays.copyOf(palette,size*2);
                    palette[size]=state;found=size++;slotKeys[slot]=state;slotValues[slot]=found;
                }
                lastValue=state;lastIndex=found;
            }
            index[i]=lastIndex;
        }
        int bits=size<=1?0:32-Integer.numberOfLeadingZeros(size-1);
        long[] packed=new long[bits==0?0:(CELLS*bits+63)/64];
        if(bits>0)for(int i=0;i<CELLS;i++){
            long at=(long)i*bits;int word=(int)(at>>>6),offset=(int)(at&63);
            packed[word]|=(long)index[i]<<offset;
            if(offset+bits>64)packed[word+1]|=(long)index[i]>>>(64-offset);
        }
        boolean blockSame=true,skySame=true;
        int firstBlock=cells[0]==UNKNOWN?0:cells[0]&15,firstSky=cells[0]==UNKNOWN?0:(cells[0]>>>4)&15;
        for(int i=0;i<CELLS&&(blockSame||skySame);i++){
            int b=cells[i]==UNKNOWN?0:cells[i]&15,s=cells[i]==UNKNOWN?0:(cells[i]>>>4)&15;
            blockSame&=b==firstBlock;skySame&=s==firstSky;
        }
        // Nibble arrays only for light that varies (most nodes have constant sky or block light).
        byte[] block=blockSame?null:new byte[CELLS/2],sky=skySame?null:new byte[CELLS/2];
        if(block!=null||sky!=null)for(int i=0;i<CELLS;i++){
            int b=cells[i]==UNKNOWN?0:cells[i]&15,s=cells[i]==UNKNOWN?0:(cells[i]>>>4)&15;
            if(block!=null)block[i>>1]|=(byte)(b<<((i&1)*4));
            if(sky!=null)sky[i>>1]|=(byte)(s<<((i&1)*4));
        }
        return new IdNode(Arrays.copyOf(palette,size),packed,bits,block,(byte)firstBlock,sky,(byte)firstSky);
    }
    /** All cells the same value (one state and light, or all UNKNOWN). */
    public static IdNode uniform(int value){
        int[] cells=new int[CELLS];Arrays.fill(cells,value);return of(cells);
    }

    public int state(int i){
        int p=bits==0?0:paletteIndex(i);return palette[p];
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
    public int[] cells(){return cellsInto(new int[CELLS]);}
    /** {@link #cells} into {@code out} (4096 entries), which is returned. */
    public int[] cellsInto(int[] out){
        if(out.length!=CELLS)throw new IllegalArgumentException("An ID node has 4096 cells");
        for(int i=0;i<CELLS;i++)out[i]=cell(i);return out;
    }
    /** Whether any cell is unknown (no source below it yet). */
    public boolean hasUnknown(){for(int state:palette)if(state==UNKNOWN)return true;return false;}
    public boolean uniformValue(){return bits==0&&blockLight==null&&skyLight==null;}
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
        out.putInt(palette.length);for(int state:palette)out.putInt(state);
        out.put((byte)bits);for(long word:packed)out.putLong(word);
        lightTo(out,blockLight,constantBlock);lightTo(out,skyLight,constantSky);
    }
    private static void lightTo(java.nio.ByteBuffer out,byte[] nibbles,byte constant){
        if(nibbles==null){out.put((byte)(constant&15));}else{out.put((byte)0x80);out.put(nibbles);}
    }
    public static IdNode read(java.nio.ByteBuffer in){
        int size=in.getInt();if(size<1||size>CELLS)throw new IllegalArgumentException("Bad ID node palette");
        int[] palette=new int[size];for(int i=0;i<size;i++)palette[i]=in.getInt();
        int bits=in.get();if(bits<0||bits>12||(bits==0)!=(size==1))throw new IllegalArgumentException("Bad ID node bits");
        long[] packed=new long[bits==0?0:(CELLS*bits+63)/64];for(int i=0;i<packed.length;i++)packed[i]=in.getLong();
        int blockFlag=in.get()&255;byte[] block=null;byte constantBlock=0;
        if(blockFlag==0x80){block=new byte[CELLS/2];in.get(block);}else constantBlock=(byte)blockFlag;
        int skyFlag=in.get()&255;byte[] sky=null;byte constantSky=0;
        if(skyFlag==0x80){sky=new byte[CELLS/2];in.get(sky);}else constantSky=(byte)skyFlag;
        return new IdNode(palette,packed,bits,block,constantBlock,sky,constantSky);
    }
    public boolean sameCells(IdNode other){
        if(other==this)return true;
        for(int i=0;i<CELLS;i++)if(cell(i)!=other.cell(i))return false;
        return true;
    }
}
