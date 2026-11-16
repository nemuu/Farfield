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
        try (var zstd = new ZstdOutputStream(new BufferedOutputStream(Files.newOutputStream(tmp), 65536), 3);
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
            for (var e : worldData.noiseBiomes()) {
                out.writeInt(e.key().x());
                out.writeInt(e.key().y());
                out.writeInt(e.key().z());
                int[] n = e.noise();
                out.writeByte(n.length);
                for (int v : n) out.writeInt(v);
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
        try (var zstd = new ZstdInputStream(new BufferedInputStream(Files.newInputStream(path), 65536));
             var in = new DataInputStream(new BufferedInputStream(zstd, 65536))) {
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
            for (int i = 0; i < nc; i++) {
                int x = in.readInt(), y = in.readInt(), z = in.readInt();
                int len = in.readUnsignedByte();
                if (len != 1 && len != 64) return null;
                int[] arr = new int[len];
                for (int j = 0; j < len; j++) arr[j] = in.readInt();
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
            out.writeByte(e.key().level());
            out.writeInt(e.key().x());
            out.writeInt(e.key().y());
            out.writeInt(e.key().z());
            int need = e.node().encodedBytes();
            if (buf.capacity() < need) buf = ByteBuffer.allocate(need);
            buf.clear();
            e.node().write(buf);
            buf.flip();
            out.writeInt(need);
            out.write(buf.array(), 0, need);
        }
    }

    private static List<IdWorld.NodeEntry> readNodes(DataInputStream in) throws IOException {
        int count = in.readInt();
        if (count < 0) throw new IOException("Negative warm node count");
        var list = new ArrayList<IdWorld.NodeEntry>(count);
        for (int i = 0; i < count; i++) {
            int lvl = in.readUnsignedByte();
            int x = in.readInt(), y = in.readInt(), z = in.readInt();
            int len = in.readInt();
            if (len < 8 || len > 1024 * 1024) throw new IOException("Invalid warm node byte length");
            byte[] raw = in.readNBytes(len);
            if (raw.length != len) throw new IOException("Truncated warm node");
            list.add(new IdWorld.NodeEntry(new LodNodeKey(lvl, x, y, z), IdNode.read(ByteBuffer.wrap(raw))));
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
        for (long v : arr) out.writeLong(v);
    }

    private static long[] readLongs(DataInputStream in) throws IOException {
        int len = in.readInt();
        if (len < 0) throw new IOException("Negative warm table");
        long[] arr = new long[len];
        for (int i = 0; i < len; i++) arr[i] = in.readLong();
        return arr;
    }
}
