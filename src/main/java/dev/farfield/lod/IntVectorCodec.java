package dev.farfield.lod;

import java.io.DataInput;
import java.io.DataOutput;
import java.io.IOException;
import java.util.Arrays;
import java.util.HashSet;
import java.util.function.IntUnaryOperator;

/** Bounded unsigned bit streams with zero, constant, palette and sparse alternatives. */
final class IntVectorCodec {
    static final int ZERO = 0, CONSTANT = 1, PACKED = 2, PALETTE = 3, SPARSE = 4;
    private static final int MAX_PALETTE = 256;
    private IntVectorCodec() {}

    static int bits(int maximum) { return maximum == 0 ? 0 : 32 - Integer.numberOfLeadingZeros(maximum); }

    static void write(DataOutput out, int count, int bits, IntUnaryOperator source) throws IOException {
        if (count < 1 || count > VoxelTile.MAX_CELLS || bits < 0 || bits > 32) throw new IOException("Invalid vector shape");
        Palette palette = null;
        boolean constant = true, paletteFits = true;
        int first = source.applyAsInt(0), nonzero = 0, previous = -1;
        long sparseBytes = 0;
        for (int index = 0; index < count; index++) {
            int value = source.applyAsInt(index);
            checkScalar(value, bits);
            constant &= value == first;
            if (value != 0) {
                nonzero++;
                sparseBytes += varSize(index - previous - 1) + scalarBytes(bits);
                previous = index;
            }
            if(paletteFits&&value!=first&&palette==null){palette=new Palette();palette.add(first);}
            if (paletteFits && palette!=null && palette.find(value)<0) {
                if (palette.size == MAX_PALETTE) { paletteFits = false; palette=null; }
                else palette.add(value);
            }
        }
        if (nonzero == 0) { out.writeByte(ZERO); return; }
        if (constant) { out.writeByte(CONSTANT); writeScalar(out, first, bits); return; }
        long packedBytes = packedBytes(count, bits);
        sparseBytes += varSize(nonzero);
        long paletteBytes = paletteFits ? varSize(palette.size) + (long) palette.size * scalarBytes(bits)
                + packedBytes(count, bits(palette.size - 1)) : Long.MAX_VALUE;
        if (sparseBytes < packedBytes && sparseBytes < paletteBytes) {
            out.writeByte(SPARSE); writeVarInt(out, nonzero); previous = -1;
            for (int index = 0; index < count; index++) {
                int value = source.applyAsInt(index);
                if (value != 0) {
                    writeVarInt(out, index - previous - 1); writeScalar(out, value, bits); previous = index;
                }
            }
        } else if (paletteBytes < packedBytes) {
            out.writeByte(PALETTE); writeVarInt(out, palette.size);
            for (int i=0;i<palette.size;i++) writeScalar(out, palette.values[i], bits);
            Palette selected=palette;
            writePacked(out, count, bits(palette.size - 1), index -> selected.find(source.applyAsInt(index)));
        } else {
            out.writeByte(PACKED); writePacked(out, count, bits, source);
        }
    }

    /** Small primitive first-use dictionary. No boxing per voxel and no allocation for constant channels. */
    private static final class Palette {
        final int[] values=new int[MAX_PALETTE];
        final short[] slots=new short[512];
        int size;
        private int bucket(int value){int hash=value*0x9e3779b9;return (hash^(hash>>>16))&511;}
        int find(int value){
            for(int slot=bucket(value);;slot=(slot+1)&511){int encoded=slots[slot];if(encoded==0)return -1;if(values[encoded-1]==value)return encoded-1;}
        }
        void add(int value){int slot=bucket(value);while(slots[slot]!=0)slot=(slot+1)&511;values[size]=value;slots[slot]=(short)++size;}
    }

    static int[] read(DataInput in, int count, int bits) throws IOException {
        if (count < 1 || count > VoxelTile.MAX_CELLS || bits < 0 || bits > 32) throw new IOException("Invalid vector shape");
        int[] result = new int[count];read(in,result,bits);return result;
    }
    /** Scratch destinations must not retain values from a preceding sparse/zero channel. */
    static void read(DataInput in,int[] result,int bits)throws IOException {
        int count=result.length;
        if (count < 1 || count > VoxelTile.MAX_CELLS || bits < 0 || bits > 32) throw new IOException("Invalid vector shape");
        int mode = in.readUnsignedByte();
        if (mode < ZERO || mode > SPARSE) throw new IOException("Unknown vector encoding");
        switch (mode) {
            case ZERO -> Arrays.fill(result,0);
            case CONSTANT -> Arrays.fill(result, readScalar(in, bits));
            case PACKED -> readPacked(in, result, bits);
            case PALETTE -> {
                int size = readVarInt(in);
                if (size < 2 || size > MAX_PALETTE || size > count) throw new IOException("Invalid vector palette size");
                int[] values = new int[size];
                var unique = new HashSet<Integer>();
                for (int index = 0; index < size; index++) {
                    values[index] = readScalar(in, bits);
                    if (!unique.add(values[index])) throw new IOException("Duplicate vector palette entry");
                }
                readPacked(in, result, bits(size - 1));
                for (int index = 0; index < count; index++) {
                    if (result[index] >= size) throw new IOException("Vector palette index outside palette");
                    result[index] = values[result[index]];
                }
            }
            case SPARSE -> {
                Arrays.fill(result,0);
                int size = readVarInt(in), previous = -1;
                if (size < 1 || size > count) throw new IOException("Invalid sparse vector size");
                for (int item = 0; item < size; item++) {
                    long index = (long) previous + 1 + readVarInt(in);
                    if (index >= count) throw new IOException("Sparse vector position outside grid");
                    int value = readScalar(in, bits);
                    if (value == 0) throw new IOException("Sparse vector contains zero");
                    result[(int) index] = value; previous = (int) index;
                }
            }
            default -> throw new AssertionError();
        }
    }

    private static void writePacked(DataOutput out, int count, int bits, IntUnaryOperator source) throws IOException {
        if (bits == 0) return;
        byte[] bytes = new byte[(int)Math.min(8192, packedBytes(count, bits))];
        int cursor = 0;
        long buffer = 0;
        int buffered = 0;
        for (int index = 0; index < count; index++) {
            buffer |= Integer.toUnsignedLong(source.applyAsInt(index)) << buffered;
            buffered += bits;
            while (buffered >= 8) {
                bytes[cursor++] = (byte) buffer; buffer >>>= 8; buffered -= 8;
                if (cursor == bytes.length) { out.write(bytes); cursor = 0; }
            }
        }
        if (buffered > 0) bytes[cursor++] = (byte) buffer;
        if (cursor != 0) out.write(bytes, 0, cursor);
    }

    private static void readPacked(DataInput in, int[] values, int bits) throws IOException {
        if (bits == 0) { Arrays.fill(values, 0); return; }
        long remaining = packedBytes(values.length, bits);
        byte[] bytes = new byte[(int)Math.min(8192, remaining)];
        int cursor = 0, available = 0;
        long buffer = 0, mask = bits == 32 ? 0xffffffffL : (1L << bits) - 1;
        int buffered = 0;
        for (int index = 0; index < values.length; index++) {
            while (buffered < bits) {
                if (cursor == available) {
                    available = (int)Math.min(bytes.length, remaining);
                    in.readFully(bytes, 0, available); remaining -= available; cursor = 0;
                }
                buffer |= (long) Byte.toUnsignedInt(bytes[cursor++]) << buffered; buffered += 8;
            }
            values[index] = (int) (buffer & mask); buffer >>>= bits; buffered -= bits;
        }
        if (buffer != 0) throw new IOException("Nonzero packed vector padding");
    }

    private static void checkScalar(int value, int bits) throws IOException {
        if (bits < 32 && (value < 0 || (Integer.toUnsignedLong(value) >>> bits) != 0))
            throw new IOException("Vector value outside bit width");
    }
    private static int scalarBytes(int bits) { return (bits + 7) / 8; }
    private static long packedBytes(int count, int bits) { return ((long) count * bits + 7) / 8; }
    private static void writeScalar(DataOutput out, int value, int bits) throws IOException {
        for (int index = 0; index < scalarBytes(bits); index++) out.writeByte(value >>> (index * 8));
    }
    private static int readScalar(DataInput in, int bits) throws IOException {
        int value = 0;
        for (int index = 0; index < scalarBytes(bits); index++) value |= in.readUnsignedByte() << (index * 8);
        checkScalar(value, bits); return value;
    }
    static void writeVarInt(DataOutput out, int value) throws IOException {
        if (value < 0) throw new IOException("Negative unsigned integer");
        while (value >= 128) { out.writeByte((value & 127) | 128); value >>>= 7; }
        out.writeByte(value);
    }
    static int readVarInt(DataInput in) throws IOException {
        int value = 0;
        for (int group = 0; group < 5; group++) {
            int next = in.readUnsignedByte();
            if (group == 4 && (next & 0xf8) != 0) throw new IOException("Unsigned integer overflow");
            value |= (next & 127) << (group * 7);
            if ((next & 128) == 0) {
                if (group > 0 && (next & 127) == 0) throw new IOException("Noncanonical unsigned integer");
                return value;
            }
        }
        throw new IOException("Unsigned integer overflow");
    }
    private static int varSize(int value) {
        int size = 1;
        while (value >= 128) { size++; value >>>= 7; }
        return size;
    }
}
