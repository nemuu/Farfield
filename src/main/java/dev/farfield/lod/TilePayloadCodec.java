package dev.farfield.lod;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;

/** Version 11 payload permits bounded surface replacement cells in coarse bricks. */
final class TilePayloadCodec {
    private static final int MESH_BUFFER_BYTES = 16 * 1024;
    private TilePayloadCodec() {}

    static void write(DataOutputStream out, VoxelTile tile) throws IOException {
        out.writeInt(TileStorage.MAGIC); out.writeInt(TileStorage.VERSION);
        out.writeInt(tile.chunkX()); out.writeInt(tile.chunkZ()); out.writeInt(tile.minY());
        out.writeInt(tile.width()); out.writeInt(tile.height()); out.writeInt(tile.depth()); out.writeInt(tile.cellSize());
        int count = tile.width() * tile.height() * tile.depth();
        out.writeInt(count);
        var palette = new MaterialPaletteCodec.Writer();
        palette.addPalette(tile.materialKeyCount(), tile::materialKeyAt);
        var detail = tile.detailMesh();
        palette.addPalette(detail.materialKeyCount(), detail::materialKeyAt);
        if (tile.hasFluid()) palette.addPalette(tile.fluid().materialKeyCount(), tile.fluid()::materialKeyAt);
        palette.writeDictionary(out);
        writeChannel(out, palette, tile, count);
        out.writeInt(tile.detailCellCount());
        int previous = -1;
        for (int index = 0; index < tile.detailCellCount(); index++) {
            int cell = tile.detailCellAt(index);
            IntVectorCodec.writeVarInt(out, cell - previous - 1); previous = cell;
        }
        out.writeInt(detail.quadCount());
        palette.writePalette(out, detail.materialKeyCount(), detail::materialKeyAt);
        writeMesh(out, detail);
        out.writeByte(tile.hasFluid() ? 1 : 0);
        if (tile.hasFluid()) writeChannel(out, palette, tile.fluid(), count);
        // Version 12: optional boundary cover of a 16³ leaf.
        long[] cover = tile.boundaryCoverWords();
        out.writeBoolean(cover != null);
        if (cover != null) for (long word : cover) out.writeLong(word);
    }

    private static final ThreadLocal<int[]> CHANNEL_SCRATCH = ThreadLocal.withInitial(() -> new int[4096]);
    private static final ThreadLocal<long[]> FACE_SCRATCH = ThreadLocal.withInitial(() -> new long[4096]);
    static void writeChannel(DataOutputStream out, MaterialPaletteCodec.Writer palette, VoxelTile tile, int count) throws IOException {
        palette.writePalette(out, tile.materialKeyCount(), tile::materialKeyAt);
        // Each vector is filled in one direct loop (no callback per element); the bytes are those of IntVectorCodec.write.
        int[] values = CHANNEL_SCRATCH.get();
        if (values.length < count) { values = new int[count]; if (count <= 4096 * 8) CHANNEL_SCRATCH.set(values); }
        for (int i = 0; i < count; i++) values[i] = tile.colorAt(i);
        IntVectorCodec.writeValues(out, values, count, 32);
        for (int i = 0; i < count; i++) values[i] = tile.materialIdAt(i);
        IntVectorCodec.writeValues(out, values, count, IntVectorCodec.bits(tile.materialKeyCount() - 1));
        for (int i = 0; i < count; i++) values[i] = tile.tintAt(i);
        IntVectorCodec.writeValues(out, values, count, 32);
        for (int i = 0; i < count; i++) values[i] = tile.lightAt(i) | tile.layerAt(i) << 8 | tile.occlusionAt(i) << 10;
        IntVectorCodec.writeValues(out, values, count, 16);
        out.writeBoolean(tile.hasFaceLights());
        if (tile.hasFaceLights()) {
            // One unpack per cell for all six faces.
            long[] packed = FACE_SCRATCH.get();
            if (packed.length < count) { packed = new long[count]; if (count <= 4096 * 8) FACE_SCRATCH.set(packed); }
            for (int i = 0; i < count; i++) packed[i] = tile.packedFaceLights(i);
            for (int face = 0; face < 6; face++) {
                int shift = face * 8;
                for (int i = 0; i < count; i++) values[i] = (int) (packed[i] >>> shift) & 255;
                IntVectorCodec.writeValues(out, values, count, 8);
            }
        }
        for(float error:tile.lodErrors())out.writeFloat(error);
    }

    static VoxelTile read(DataInputStream in, int chunkX, int chunkZ, String source) throws IOException {
        if (in.readInt() != TileStorage.MAGIC) throw new IOException("Unrecognized tile format: " + source);
        int version = in.readInt();
        if (version != TileStorage.VERSION && version != 11 && version != 10 && version != 9) throw new IOException("Unsupported tile version: " + version + "; expected "
                + TileStorage.VERSION + ". Recapture or reimport this cache.");
        int storedX = in.readInt(), storedZ = in.readInt();
        if (storedX != chunkX || storedZ != chunkZ) throw new IOException("Tile coordinates do not match filename: " + source);
        int minY = in.readInt(), width = in.readInt(), height = in.readInt(), depth = in.readInt(), cellSize = in.readInt();
        int count;
        try { count = VoxelTile.checkedCellCount(width, height, depth, cellSize); }
        catch (IllegalArgumentException error) { throw new IOException("Invalid tile dimensions: " + source, error); }
        if (in.readInt() != count) throw new IOException("Invalid tile cell count: " + source);
        var palette = new MaterialPaletteCodec.Reader(in);
        var solid = readChannel(in, palette, count, version);
        int detailCount = in.readInt();
        if (detailCount < 0 || detailCount > count || (version<11&&detailCount>0&&cellSize!=1))
            throw new IOException("Invalid detail replacement cell count");
        int[] detailCells = new int[detailCount];
        int previous = -1;
        for (int index = 0; index < detailCount; index++) {
            long cell = (long) previous + 1 + IntVectorCodec.readVarInt(in);
            if (cell >= count) throw new IOException("Detail replacement cell outside grid");
            detailCells[index] = (int) cell; previous = (int) cell;
        }
        int quadCount = in.readInt();
        if (quadCount < 0 || quadCount > (cellSize==1?VoxelTile.MAX_DETAIL_QUADS:VoxelTile.MAX_COARSE_DETAIL_QUADS) || (detailCount == 0 && quadCount != 0))
            throw new IOException("Invalid detail quad count");
        String[] detailKeys = palette.readPalette(in);
        int[] words = new int[quadCount * QuadMesh.WORDS_PER_QUAD];
        int[] attributes = new int[quadCount * QuadMesh.CORNER_WORDS];
        readMesh(in, words, attributes);
        try {
            // Fresh decoder arrays are never exposed or reused. Keep full validation,
            // bounds and canonical hashing, but avoid copying the entire mesh again.
            var details = QuadMesh.takeOwnership(words, quadCount, detailKeys, attributes);
            var tile = solid.tile(storedX, storedZ, minY, width, height, depth, cellSize, detailCells, details);
            int fluidPresent = in.readUnsignedByte();
            if (fluidPresent > 1) throw new IOException("Invalid fluid channel flag");
            if (fluidPresent == 1) tile = tile.withFluid(readChannel(in, palette, count, version)
                    .tile(storedX, storedZ, minY, width, height, depth, cellSize, new int[0], QuadMesh.empty()));
            if (version >= 12 && in.readBoolean()) {
                long[] cover = new long[VoxelTile.BOUNDARY_COVER_WORDS];
                for (int i = 0; i < cover.length; i++) cover[i] = in.readLong();
                tile = tile.withBoundaryCover(cover);
            }
            // Reaching EOF also validates GZIP checksum/trailer. Extra members with
            // nonempty decompressed payload are rejected like any other trailing bytes.
            if (in.read() != -1) throw new IOException("Unexpected trailing tile data: " + source);
            return tile;
        } catch (IllegalArgumentException error) { throw new IOException("Invalid material or detail voxel data: " + source, error); }
    }

    private static void writeMesh(DataOutputStream out, QuadMesh mesh) throws IOException {
        int words = mesh.quadCount() * QuadMesh.WORDS_PER_QUAD;
        if (words == 0) return;
        var buffer = ByteBuffer.allocate(Math.min(MESH_BUFFER_BYTES, words * Integer.BYTES));
        for (int from = 0; from < words;) {
            buffer.clear();
            int count = Math.min(words - from, buffer.capacity() / Integer.BYTES);
            for (int i = 0; i < count; i++) buffer.putInt(mesh.wordAt(from++));
            out.write(buffer.array(), 0, buffer.position());
        }
        for (int from = 0; from < mesh.quadCount();) {
            buffer.clear();
            int count = Math.min(mesh.quadCount() - from, buffer.capacity() / 20);
            for (int i = 0; i < count; i++, from++) {
                for (int corner = 0; corner < 4; corner++) buffer.putInt(mesh.cornerColor(from, corner));
                for (int corner = 0; corner < 4; corner++) buffer.put((byte) mesh.cornerLight(from, corner));
            }
            out.write(buffer.array(), 0, buffer.position());
        }
    }

    private static void readMesh(DataInputStream in, int[] words, int[] attributes) throws IOException {
        if (words.length == 0) return;
        var buffer = ByteBuffer.allocate(Math.min(MESH_BUFFER_BYTES, words.length * Integer.BYTES));
        var ints = buffer.asIntBuffer();
        for (int from = 0; from < words.length;) {
            int count = Math.min(words.length - from, ints.capacity());
            in.readFully(buffer.array(), 0, count * Integer.BYTES);
            ints.clear(); ints.get(words, from, count); from += count;
        }
        int quads = attributes.length / QuadMesh.CORNER_WORDS;
        for (int from = 0; from < quads;) {
            int count = Math.min(quads - from, buffer.capacity() / 20);
            in.readFully(buffer.array(), 0, count * 20);
            ints.clear(); ints.get(attributes, from * QuadMesh.CORNER_WORDS, count * QuadMesh.CORNER_WORDS);
            // Four colors are big endian; the following four light bytes are
            // stored in corner order and packed little endian in the mesh.
            for (int i = 0; i < count; i++, from++) {
                int light = from * QuadMesh.CORNER_WORDS + 4;
                attributes[light] = Integer.reverseBytes(attributes[light]);
            }
        }
    }

    private static Channel readChannel(DataInputStream in, MaterialPaletteCodec.Reader palette, int count,int version) throws IOException {
        String[] keys = palette.readPalette(in);
        var cells=new PackedVoxelCells(count);int[] scratch=new int[count];
        IntVectorCodec.read(in,scratch,32);
        for(int index=0;index<count;index++)cells.appearance[index]=Integer.toUnsignedLong(scratch[index]);
        IntVectorCodec.read(in,cells.metadata,IntVectorCodec.bits(keys.length-1));
        for(int id:cells.metadata)if(id<0||id>=keys.length)throw new IOException("Material index outside palette");
        IntVectorCodec.read(in,scratch,32);
        for(int index=0;index<count;index++)cells.appearance[index]|=(long)scratch[index]<<32;
        IntVectorCodec.read(in,scratch,16);
        for (int index = 0; index < count; index++) {
            int value=scratch[index],layer=(value>>>8)&3;
            if(layer==3)throw new IOException("Invalid voxel render layer");
            cells.metadata[index]|=((value&255)<<16)|(layer<<24)|((value>>>10)<<26);
        }
        int present = in.readUnsignedByte();
        if (present > 1) throw new IOException("Invalid directional light flag");
        long[] faceLights = present == 0 ? null : new long[count];
        if (faceLights != null) for (int face = 0; face < 6; face++) {
            IntVectorCodec.read(in, scratch, 8);
            for (int index = 0; index < count; index++) faceLights[index] |= (long) scratch[index] << (face * 8);
        }
        float[] errors=new float[8];
        for(int i=0;i<8;i++){
            errors[i]=version>=10?in.readFloat():-1;
            if(!dev.farfield.lod.selection.ContentLod.validError(errors[i]))throw new IOException("Invalid reduction error");
        }
        return new Channel(keys,cells,faceLights,errors);
    }
    private record Channel(String[] keys,PackedVoxelCells packed,long[] faceLights,float[] errors) {
        VoxelTile tile(int x, int z, int minY, int width, int height, int depth, int cellSize, int[] cells, QuadMesh mesh) {
            return VoxelTile.takeDecodedOwnership(x,z,minY,width,height,depth,cellSize,packed,keys,cells,mesh,faceLights,errors);
        }
    }
}
