package dev.farfield.lod.ids;

import com.github.luben.zstd.ZstdInputStream;
import com.github.luben.zstd.ZstdOutputStream;
import dev.farfield.lod.facts.WorldFactsStorage;
import dev.farfield.lod.hierarchy.LodNodeKey;
import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;

/**
 * Resource-independent persistent warm snapshot of {@link IdWorld} ancestors, noise biomes, and in-memory
 * {@link WorldFactsStorage} stamps/air-proofs (used when {@code idOnlyStorage} skips per-L0 WorldDatabase writes),
 * allowing restart in milliseconds without re-scanning facts or rebuilding L1..TOP from stored L0 sections.
 */
public final class IdWorldWarmSnapshot {
    public static final String FILENAME = "id-world-warm.bin.zst";
    private static final int MAGIC = 0x46464957; // FFIW
    private static final int VERSION = 2;

    public record Loaded(long insertCount, IdWorld.WarmData worldData, WorldFactsStorage.WarmState factsState) {}

    private IdWorldWarmSnapshot() {}

    public static void writeAtomic(Path path, long idStoreGeneration, long initialDiskEpoch, int minY, int height, long insertCount,
            IdPalette palette, IdWorld.WarmData worldData, WorldFactsStorage.WarmState factsState) throws IOException {
        Files.createDirectories(path.getParent());
        Path tmp = path.resolveSibling(FILENAME + ".tmp");
        List<String> states;
        List<String> biomes;
        synchronized (palette) {
            int sc = palette.states(), bc = palette.biomes();
            states = new ArrayList<>(sc);
            for (int i = 0; i < sc; i++) states.add(palette.stateName(i));
            biomes = new ArrayList<>(bc);
            for (int i = 0; i < bc; i++) biomes.add(palette.biomeName(i));
        }
        try (var zstd = new ZstdOutputStream(new BufferedOutputStream(Files.newOutputStream(tmp), 65536), 1);
             var out = new DataOutputStream(new BufferedOutputStream(zstd, 65536))) {
            out.writeInt(MAGIC);
            out.writeInt(VERSION);
            out.writeLong(idStoreGeneration);
            out.writeLong(initialDiskEpoch);
            out.writeInt(minY);
            out.writeInt(height);
            out.writeLong(insertCount);
            out.writeInt(states.size());
            for (String s : states) writeString(out, s);
            out.writeInt(biomes.size());
            for (String b : biomes) writeString(out, b);

            out.writeBoolean(factsState != null);
            if (factsState != null) {
                out.writeLong(factsState.epoch());
                out.writeLong(factsState.initialDiskEpoch());
                out.writeLong(factsState.coreSections());
                out.writeLong(factsState.coreCompleteColumns());
                writeLongs(out, factsState.revisions());
                writeLongs(out, factsState.airProofs());
                writeLongs(out, factsState.nodeStamps());
                writeLongs(out, factsState.coreHashes());
            }

            out.writeInt(worldData.noiseBiomes().size());
            ByteBuffer nbuf = ByteBuffer.allocate(13 + 64 * 4);
            for (var e : worldData.noiseBiomes()) {
                int[] n = e.noise();
                int bytesNeeded = 13 + n.length * 4;
                if (nbuf.capacity() < bytesNeeded) nbuf = ByteBuffer.allocate(bytesNeeded);
                nbuf.clear();
                nbuf.putInt(e.key().x()).putInt(e.key().y()).putInt(e.key().z()).put((byte) n.length);
                for (int v : n) nbuf.putInt(v);
                out.write(nbuf.array(), 0, bytesNeeded);
            }

            writeNodes(out, worldData.solidNodes());
            writeNodes(out, worldData.fluidNodes());

            out.writeInt(worldData.fluidDrops().size());
            for (var d : worldData.fluidDrops()) {
                out.writeByte(d.key().level());
                out.writeInt(d.key().x());
                out.writeInt(d.key().y());
                out.writeInt(d.key().z());
                out.writeInt(d.drops().length);
                out.write(d.drops());
            }
            out.flush();
        } catch (IOException | RuntimeException err) {
            Files.deleteIfExists(tmp);
            throw err;
        }
        try {
            Files.move(tmp, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (AtomicMoveNotSupportedException fallback) {
            Files.move(tmp, path, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    public static Loaded readIfValid(Path path, int minY, int height, long idStoreGeneration, long currentDiskEpoch,
            IdPalette palette) throws IOException {
        if (!Files.isRegularFile(path)) return null;
        try (var zstd = new ZstdInputStream(new BufferedInputStream(Files.newInputStream(path), 262144));
             var in = new DataInputStream(new BufferedInputStream(zstd, 262144))) {
            if (in.readInt() != MAGIC || in.readInt() != VERSION) return null;
            if (in.readLong() != idStoreGeneration) return null;
            long savedDiskEpoch = in.readLong();
            if (currentDiskEpoch != savedDiskEpoch) return null;
            if (in.readInt() != minY || in.readInt() != height) return null;
            long insertCount = in.readLong();

            int sc = in.readInt();
            if (sc < 0 || sc > 1_000_000) return null;
            for (int i = 0; i < sc; i++) if (palette.state(readString(in)) != i) return null;
            int bc = in.readInt();
            if (bc < 0 || bc > 100_000) return null;
            for (int i = 0; i < bc; i++) if (palette.biome(readString(in)) != i) return null;

            WorldFactsStorage.WarmState factsState = null;
            if (in.readBoolean()) {
                long ep = in.readLong();
                long diskEp = in.readLong();
                long cs = in.readLong();
                long cc = in.readLong();
                long[] rev = readLongs(in);
                long[] air = readLongs(in);
                long[] stamps = readLongs(in);
                long[] hashes = readLongs(in);
                factsState = new WorldFactsStorage.WarmState(ep, diskEp, cs, cc, rev, air, stamps, hashes);
            }

            int nc = in.readInt();
            if (nc < 0) return null;
            var noise = new ArrayList<IdWorld.NoiseEntry>(nc);
            byte[] nbuf = new byte[256];
            ByteBuffer nhdr = ByteBuffer.wrap(nbuf, 0, 13);
            for (int i = 0; i < nc; i++) {
                in.readFully(nbuf, 0, 13);
                nhdr.position(0);
                int x = nhdr.getInt(), y = nhdr.getInt(), z = nhdr.getInt();
                int len = nhdr.get() & 255;
                if (len != 1 && len != 64) return null;
                in.readFully(nbuf, 0, len * 4);
                int[] arr = new int[len];
                if (len == 1) {
                    arr[0] = ((nbuf[0] & 255) << 24) | ((nbuf[1] & 255) << 16) | ((nbuf[2] & 255) << 8) | (nbuf[3] & 255);
                } else {
                    ByteBuffer.wrap(nbuf, 0, 256).asIntBuffer().get(arr);
                }
                noise.add(new IdWorld.NoiseEntry(new LodNodeKey(0, x, y, z), arr));
            }

            var solid = readNodes(in);
            var fluid = readNodes(in);

            int dc = in.readInt();
            if (dc < 0) return null;
            var drops = new ArrayList<IdWorld.DropEntry>(dc);
            for (int i = 0; i < dc; i++) {
                int lvl = in.readUnsignedByte();
                int x = in.readInt(), y = in.readInt(), z = in.readInt();
                int len = in.readInt();
                if (len < 0 || len > 16384) return null;
                byte[] d = in.readNBytes(len);
                if (d.length != len) return null;
                drops.add(new IdWorld.DropEntry(new LodNodeKey(lvl, x, y, z), d));
            }
            return new Loaded(insertCount, new IdWorld.WarmData(noise, solid, fluid, drops), factsState);
        } catch (IOException | RuntimeException corrupt) {
            return null;
        }
    }

    private static void writeNodes(DataOutputStream out, List<IdWorld.NodeEntry> nodes) throws IOException {
        out.writeInt(nodes.size());
        ByteBuffer buf = ByteBuffer.allocate(32768);
        for (var e : nodes) {
            int need = e.node().encodedBytes();
            int total = 17 + need;
            if (buf.capacity() < total) buf = ByteBuffer.allocate(total);
            buf.clear();
            buf.put((byte) e.key().level())
               .putInt(e.key().x())
               .putInt(e.key().y())
               .putInt(e.key().z())
               .putInt(need);
            e.node().write(buf);
            out.write(buf.array(), 0, total);
        }
    }

    private static List<IdWorld.NodeEntry> readNodes(DataInputStream in) throws IOException {
        int count = in.readInt();
        if (count < 0) throw new IOException("Negative warm node count");
        var list = new ArrayList<IdWorld.NodeEntry>(count);
        byte[] hdr = new byte[17];
        ByteBuffer hb = ByteBuffer.wrap(hdr);
        byte[] scratch = new byte[16384];
        for (int i = 0; i < count; i++) {
            in.readFully(hdr, 0, 17);
            hb.position(0);
            int lvl = hb.get() & 255;
            int x = hb.getInt(), y = hb.getInt(), z = hb.getInt();
            int len = hb.getInt();
            if (len < 8 || len > 1024 * 1024) throw new IOException("Invalid warm node byte length");
            if (len > scratch.length) scratch = new byte[len];
            in.readFully(scratch, 0, len);
            list.add(new IdWorld.NodeEntry(new LodNodeKey(lvl, x, y, z), IdNode.read(ByteBuffer.wrap(scratch, 0, len))));
        }
        return list;
    }

    private static void writeString(DataOutputStream out, String s) throws IOException {
        byte[] b = s.getBytes(StandardCharsets.UTF_8);
        out.writeShort(b.length);
        out.write(b);
    }

    private static String readString(DataInputStream in) throws IOException {
        int len = in.readUnsignedShort();
        byte[] b = in.readNBytes(len);
        if (b.length != len) throw new IOException("Truncated string");
        return new String(b, StandardCharsets.UTF_8);
    }

    private static void writeLongs(DataOutputStream out, long[] arr) throws IOException {
        out.writeInt(arr.length);
        int len = arr.length;
        if (len == 0) return;
        byte[] chunk = new byte[Math.min(len, 8192) * 8];
        ByteBuffer buf = ByteBuffer.wrap(chunk);
        int off = 0;
        while (off < len) {
            int batch = Math.min(8192, len - off);
            buf.clear();
            buf.asLongBuffer().put(arr, off, batch);
            out.write(chunk, 0, batch * 8);
            off += batch;
        }
    }

    private static long[] readLongs(DataInputStream in) throws IOException {
        int len = in.readInt();
        if (len < 0) throw new IOException("Negative warm table");
        long[] arr = new long[len];
        byte[] chunk = new byte[Math.min(len, 8192) * 8];
        int off = 0;
        while (off < len) {
            int batch = Math.min(8192, len - off);
            in.readFully(chunk, 0, batch * 8);
            ByteBuffer.wrap(chunk, 0, batch * 8).asLongBuffer().get(arr, off, batch);
            off += batch;
        }
        return arr;
    }
}
