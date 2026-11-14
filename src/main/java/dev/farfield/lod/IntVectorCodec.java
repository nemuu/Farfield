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

    /** Per-thread value scratch; vectors above the retention bound use a temporary array. */
    private static final ThreadLocal<int[]> SCRATCH = ThreadLocal.withInitial(() -> new int[4096]);
    private static final int RETAINED_SCRATCH = 1 << 18;

    /**
     * The source is evaluated once per element (it was evaluated two or three times), and the encoded vector is
     * assembled in one array instead of byte-at-a-time stream calls. The bytes written are unchanged.
     */
    static void write(DataOutput out, int count, int bits, IntUnaryOperator source) throws IOException {
        if (count < 1 || count > VoxelTile.MAX_CELLS || bits < 0 || bits > 32) throw new IOException("Invalid vector shape");
        int[] values = SCRATCH.get();
        if (values.length < count) {
            values = new int[count > RETAINED_SCRATCH ? count : Math.min(RETAINED_SCRATCH, Math.max(count, values.length * 2))];
            if (values.length <= RETAINED_SCRATCH) SCRATCH.set(values);
        }
        for (int index = 0; index < count; index++) values[index] = source.applyAsInt(index);
        writeValues(out, values, count, bits);
    }

    /**
     * As {@link #write(DataOutput,int,int,IntUnaryOperator)} for values already in {@code values[0..count)}, which this
     * call may overwrite (palette indices). Callers filling whole channels in one loop avoid a callback per element.
     */
    static void writeValues(DataOutput out, int[] values, int count, int bits) throws IOException {
        if (count < 1 || count > values.length || count > VoxelTile.MAX_CELLS || bits < 0 || bits > 32) throw new IOException("Invalid vector shape");
        // Constant vectors (all-zero face lights, tints, fluids) skip the size statistics: same bytes as below.
        int head = values[0], run = 1;
        while (run < count && values[run] == head) run++;
        if (run == count) {
            checkScalar(head, bits);
            if (head == 0) out.writeByte(ZERO); else { out.writeByte(CONSTANT); writeScalar(out, head, bits); }
            return;
        }
        Palette palette = null;
        boolean constant = true, paletteFits = true;
        int first = values[0], nonzero = 0, previous = -1;
        long sparseBytes = 0;
        int scalarSize = scalarBytes(bits), last = 0; boolean seen = false;
        // Sparse is chosen only below the packed size, and its size only grows: once it reaches the packed size the
        // per-element sparse accounting stops (the chosen form and the bytes are unchanged).
        long packedBytes = packedBytes(count, bits);boolean sparseAlive = true;
        for (int index = 0; index < count; index++) {
            int value = values[index];
            if (value != 0) {
                nonzero++;
                if (sparseAlive) {
                    sparseBytes += varSize(index - previous - 1) + scalarSize;
                    previous = index;
                    if (sparseBytes >= packedBytes) sparseAlive = false;
                }
            }
            // A value equal to the previous element was checked already, and is in the palette (or none exists yet).
            if (seen && value == last) continue;
            seen = true; last = value;
            checkScalar(value, bits);
            constant &= value == first;
            if(paletteFits&&value!=first&&palette==null){palette=new Palette();palette.add(first);}
            if (paletteFits && palette!=null && palette.find(value)<0) {
                if (palette.size == MAX_PALETTE) { paletteFits = false; palette=null; }
                else palette.add(value);
            }
        }
        if (nonzero == 0) { out.writeByte(ZERO); return; }
        if (constant) { out.writeByte(CONSTANT); writeScalar(out, first, bits); return; }
        if (sparseAlive) sparseBytes += varSize(nonzero);
        long paletteBytes = paletteFits ? varSize(palette.size) + (long) palette.size * scalarBytes(bits)
                + packedBytes(count, bits(palette.size - 1)) : Long.MAX_VALUE;
        int scalar = scalarBytes(bits);
        if (sparseAlive && sparseBytes < packedBytes && sparseBytes < paletteBytes) {
            var bytes = new Bytes((int) Math.min(Integer.MAX_VALUE - 16, sparseBytes + 1));
            bytes.put(SPARSE); bytes.varInt(nonzero); previous = -1;
            for (int index = 0; index < count; index++) {
                int value = values[index];
                if (value != 0) { bytes.varInt(index - previous - 1); bytes.scalar(value, scalar); previous = index; }
            }
            bytes.flush(out);
        } else if (paletteBytes < packedBytes) {
            var bytes = new Bytes((int) Math.min(Integer.MAX_VALUE - 16, paletteBytes + 1));
            bytes.put(PALETTE); bytes.varInt(palette.size);
            for (int i = 0; i < palette.size; i++) bytes.scalar(palette.values[i], scalar);
            int indexBits = bits(palette.size - 1);
            int lastValue = values[0], lastIndex = palette.find(lastValue);
            for (int index = 0; index < count; index++) {
                int value = values[index];
                if (value != lastValue) { lastValue = value; lastIndex = palette.find(value); }
                values[index] = lastIndex;
            }
            bytes.packed(values, count, indexBits);
            bytes.flush(out);
        } else {
            var bytes = new Bytes((int) Math.min(Integer.MAX_VALUE - 16, packedBytes + 1));
            bytes.put(PACKED); bytes.packed(values, count, bits);
            bytes.flush(out);
        }
    }

    /** Unsynchronized byte assembly with the stream encodings used above. */
    private static final class Bytes {
        private byte[] data; private int size;
        Bytes(int capacity) { data = new byte[Math.max(16, capacity)]; }
        private void ensure(int more) { if (size + more > data.length) data = Arrays.copyOf(data, Math.max(size + more, data.length * 2)); }
        void put(int value) { ensure(1); data[size++] = (byte) value; }
        void scalar(int value, int bytes) { ensure(bytes); for (int index = 0; index < bytes; index++) data[size++] = (byte) (value >>> (index * 8)); }
        void varInt(int value) throws IOException {
            if (value < 0) throw new IOException("Negative unsigned integer");
            ensure(5); while (value >= 128) { data[size++] = (byte) ((value & 127) | 128); value >>>= 7; } data[size++] = (byte) value;
        }
        /** Same little-endian bit order as writePacked. */
        void packed(int[] values, int count, int bits) {
            if (bits == 0) return;
            ensure((int) packedBytes(count, bits));
            long buffer = 0; int buffered = 0;
            for (int index = 0; index < count; index++) {
                buffer |= Integer.toUnsignedLong(values[index]) << buffered; buffered += bits;
                while (buffered >= 8) { data[size++] = (byte) buffer; buffer >>>= 8; buffered -= 8; }
            }
            if (buffered > 0) data[size++] = (byte) buffer;
        }
        void flush(DataOutput out) throws IOException { out.write(data, 0, size); }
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
