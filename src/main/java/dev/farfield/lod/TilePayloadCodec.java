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
    }

    static void writeChannel(DataOutputStream out, MaterialPaletteCodec.Writer palette, VoxelTile tile, int count) throws IOException {
        palette.writePalette(out, tile.materialKeyCount(), tile::materialKeyAt);
        IntVectorCodec.write(out, count, 32, tile::colorAt);
        IntVectorCodec.write(out, count, IntVectorCodec.bits(tile.materialKeyCount() - 1), tile::materialIdAt);
        IntVectorCodec.write(out, count, 32, tile::tintAt);
        IntVectorCodec.write(out, count, 16, index -> tile.lightAt(index) | tile.layerAt(index) << 8 | tile.occlusionAt(index) << 10);
        out.writeBoolean(tile.hasFaceLights());
        if (tile.hasFaceLights()) for (int face = 0; face < 6; face++) {
            final int direction = face;
            IntVectorCodec.write(out, count, 8, index -> tile.faceLight(index, direction));
        }
        for(float error:tile.lodErrors())out.writeFloat(error);
    }

    static VoxelTile read(DataInputStream in, int chunkX, int chunkZ, String source) throws IOException {
        if (in.readInt() != TileStorage.MAGIC) throw new IOException("Unrecognized tile format: " + source);
        int version = in.readInt();
        if (version != TileStorage.VERSION && version != 10 && version != 9) throw new IOException("Unsupported tile version: " + version + "; expected "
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
        int[] colors = IntVectorCodec.read(in, count, 32);
        int[] ids = IntVectorCodec.read(in, count, IntVectorCodec.bits(keys.length - 1));
        for (int id : ids) if (id >= keys.length) throw new IOException("Material index outside palette");
        int[] tints = IntVectorCodec.read(in, count, 32);
        int[] properties = IntVectorCodec.read(in, count, 16);
        byte[] lights = new byte[count], layers = new byte[count], occlusion = new byte[count];
        for (int index = 0; index < count; index++) {
            lights[index] = (byte) properties[index]; layers[index] = (byte) ((properties[index] >>> 8) & 3);
            occlusion[index] = (byte) (properties[index] >>> 10);
            if (layers[index] == 3) throw new IOException("Invalid voxel render layer");
        }
        int present = in.readUnsignedByte();
        if (present > 1) throw new IOException("Invalid directional light flag");
        long[] faceLights = present == 0 ? null : new long[count];
        if (faceLights != null) for (int face = 0; face < 6; face++) {
            IntVectorCodec.read(in, properties, 8);
            for (int index = 0; index < count; index++) faceLights[index] |= (long) properties[index] << (face * 8);
        }
        float[] errors=new float[8];
        for(int i=0;i<8;i++){
            errors[i]=version>=10?in.readFloat():-1;
            if(!dev.farfield.lod.selection.ContentLod.validError(errors[i]))throw new IOException("Invalid reduction error");
        }
        return new Channel(keys, colors, ids, tints, lights, layers, occlusion, faceLights,errors);
    }
    private record Channel(String[] keys, int[] colors, int[] ids, int[] tints, byte[] lights, byte[] layers, byte[] occlusion, long[] faceLights,float[] errors) {
        VoxelTile tile(int x, int z, int minY, int width, int height, int depth, int cellSize, int[] cells, QuadMesh mesh) {
            return new VoxelTile(x, z, minY, width, height, depth, cellSize, colors, keys, ids, tints, lights, layers, cells, mesh, occlusion).withFaceLights(faceLights).withLodErrors(errors);
        }
    }
}
