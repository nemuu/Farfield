package dev.farfield.lod.ids;

import com.github.luben.zstd.ZstdInputStream;
import com.github.luben.zstd.ZstdOutputStream;
import dev.farfield.lod.facts.WorldFactsStorage;
import dev.farfield.lod.hierarchy.LodNodeKey;
import it.unimi.dsi.fastutil.ints.IntArrayList;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;

/**
 * Resource-independent persistent warm snapshot of {@link IdWorld} ancestors, noise biomes, and in-memory
 * {@link WorldFactsStorage} stamps/air-proofs (used when {@code idOnlyStorage} skips per-L0 WorldDatabase writes).
 * <p>
 * V3 stores a small Zstd-compressed prefix (palette + {@link WorldFactsStorage.WarmState}) before the heavy
 * {@link IdWorld.WarmData} Zstd stream, so session restore can validate stamps in tens of milliseconds and load
 * ancestors asynchronously off the serial I/O worker.
 */
public final class IdWorldWarmSnapshot {
    public static final String FILENAME = "id-world-warm.bin.zst";
    private static final int FILE_MAGIC_V3 = 0x46465733; // FFW3
    private static final int FILE_MAGIC_V4 = 0x46465734; // FFW4
    private static final int FILE_MAGIC_V5 = 0x46465735; // FFW5
    private static final int FILE_MAGIC_V6 = 0x46465736; // FFW6
    private static final int MAGIC = 0x46464957; // FFIW
    private static final int VERSION_V2 = 2;
    private static final int VERSION_V3 = 3;
    private static final int VERSION_V4 = 4;
    private static final int VERSION_V5 = 5;
    private static final int VERSION_V6 = 6;

    public record Loaded(long insertCount, IdWorld.WarmData worldData, WorldFactsStorage.WarmState factsState) {}

    public record RestoreStats(int noiseCount, int solidCount, int fluidCount) {}

    public static final class PendingRestore {
        private final Path path;
        private final long worldOffset;
        private final int version;
        private final long insertCount;
        private final WorldFactsStorage.WarmState factsState;
        private final IdWorld.WarmData preloadedWorld;

        PendingRestore(Path path, long worldOffset, int version, long insertCount, WorldFactsStorage.WarmState factsState,
                       IdWorld.WarmData preloadedWorld) {
            this.path = path;
            this.worldOffset = worldOffset;
            this.version = version;
            this.insertCount = insertCount;
            this.factsState = factsState;
            this.preloadedWorld = preloadedWorld;
        }

        public long insertCount() { return insertCount; }
        public WorldFactsStorage.WarmState factsState() { return factsState; }

        /** Restores warm Zstd payload and streamed cold off-heap payload directly into {@code world} concurrently. */
        public RestoreStats restoreInto(IdWorld world) throws IOException {
            return restoreInto(world, null);
        }

        /**
         * Restores warm Zstd payload and streamed cold off-heap payload directly into {@code world} concurrently.
         * Invokes {@code onRenderDataReady} as soon as noise biomes, ancestors, fluid drops, and cold blobs are
         * ready (before restoring {@code levelZeroHashes} in V6).
         */
        public RestoreStats restoreInto(IdWorld world, Runnable onRenderDataReady) throws IOException {
            if (preloadedWorld != null || (version != VERSION_V4 && version != VERSION_V5 && version != VERSION_V6)) {
                var wd = loadWorldData();
                world.restoreWarmData(wd);
                if (onRenderDataReady != null) onRenderDataReady.run();
                return new RestoreStats(wd.noiseCount(), wd.solidCount(), wd.fluidCount());
            }
            try (var ch = FileChannel.open(path, StandardOpenOption.READ)) {
                ch.position(worldOffset);
                byte[] lenBuf = new byte[4];
                readChannelFully(ch, lenBuf);
                int warmLen = ByteBuffer.wrap(lenBuf).getInt();
                if (warmLen <= 0 || (long) warmLen > MAX_COMPRESSED_WORLD_BYTES) {
                    throw new IOException("Invalid FFW4/V5/V6 warm payload length: " + warmLen);
                }
                final long coldOffset = worldOffset + 4L + warmLen;
                var coldFuture = java.util.concurrent.CompletableFuture.supplyAsync(() -> {
                    try (var coldCh = FileChannel.open(path, StandardOpenOption.READ)) {
                        coldCh.position(coldOffset);
                        var in = new DataInputStream(new BufferedInputStream(Channels.newInputStream(coldCh), 1_048_576));
                        int coldSolid = world.restoreColdChannelStream(IdWorld.SOLID, in, MAX_NODE_COUNT);
                        int coldFluid = world.restoreColdChannelStream(IdWorld.FLUID, in, MAX_NODE_COUNT);
                        return new int[]{coldSolid, coldFluid};
                    } catch (IOException e) {
                        throw new java.io.UncheckedIOException(e);
                    }
                });
                java.util.concurrent.CompletableFuture<Void> noiseFuture = null;
                try {
                    try (var warmRange = new FixedRangeChannelInputStream(ch, worldOffset + 4L, warmLen);
                         var warmBuffered = new BufferedInputStream(warmRange, 524_288);
                         var zstd = new ZstdInputStream(warmBuffered);
                         var warmIn = new DataInputStream(new BufferedInputStream(new BoundedInputStream(zstd, MAX_WORLD_BYTES), 262_144))) {
                        if (version == VERSION_V5 || version == VERSION_V6) {
                            IdWorld.PackedNoise packedNoise = readPackedNoiseV5(warmIn);
                            noiseFuture = java.util.concurrent.CompletableFuture.runAsync(() -> world.restorePackedNoise(packedNoise));
                            WarmAncestors anc = readWarmAncestors(warmIn);
                            world.restoreWarmAncestors(anc.solid(), anc.fluid(), anc.drops(), List.of(), List.of());
                            awaitFuture(noiseFuture, "Warm snapshot noise restore failed");
                            int[] coldCounts = awaitFuture(coldFuture, "Warm snapshot cold stream restore failed");
                            if (onRenderDataReady != null) onRenderDataReady.run();
                            if (version == VERSION_V6) {
                                long[] hashKeys = readLongs(warmIn);
                                long[] hashes = readLongs(warmIn);
                                if (hashKeys.length != hashes.length) throw new IOException("Mismatched FFW6 L0 hash lengths");
                                world.restoreL0Hashes(hashKeys, hashes);
                            }
                            return new RestoreStats(packedNoise.size(), anc.solid().size() + coldCounts[0], anc.fluid().size() + coldCounts[1]);
                        }
                        IdWorld.WarmData warm = readWorldData(warmIn);
                        world.restoreWarmData(warm);
                        int[] coldCounts = awaitFuture(coldFuture, "Warm snapshot cold stream restore failed");
                        if (onRenderDataReady != null) onRenderDataReady.run();
                        return new RestoreStats(warm.noiseCount(), warm.solidCount() + coldCounts[0], warm.fluidCount() + coldCounts[1]);
                    }
                } finally {
                    if (noiseFuture != null) noiseFuture.handle((r, e) -> null).join();
                    coldFuture.handle((r, e) -> null).join();
                }
            }
        }

        private static <T> T awaitFuture(java.util.concurrent.CompletableFuture<T> future, String message) throws IOException {
            try {
                return future.join();
            } catch (java.util.concurrent.CompletionException ce) {
                if (ce.getCause() instanceof java.io.UncheckedIOException uio) throw uio.getCause();
                if (ce.getCause() instanceof RuntimeException rt) throw rt;
                throw new IOException(message, ce.getCause());
            }
        }

        public IdWorld.WarmData loadWorldData() throws IOException {
            if (preloadedWorld != null) return preloadedWorld;
            try (var ch = FileChannel.open(path, StandardOpenOption.READ)) {
                ch.position(worldOffset);
                if (version == VERSION_V4 || version == VERSION_V5 || version == VERSION_V6) {
                    byte[] lenBuf = new byte[4];
                    readChannelFully(ch, lenBuf);
                    int warmLen = ByteBuffer.wrap(lenBuf).getInt();
                    if (warmLen <= 0 || (long) warmLen > MAX_COMPRESSED_WORLD_BYTES) {
                        throw new IOException("Invalid FFW4/V5/V6 warm payload length: " + warmLen);
                    }
                    long coldOffset = worldOffset + 4L + warmLen;
                    IdWorld.WarmData warm;
                    try (var warmRange = new FixedRangeChannelInputStream(ch, worldOffset + 4L, warmLen);
                         var warmBuffered = new BufferedInputStream(warmRange, 262144);
                         var zstd = new ZstdInputStream(warmBuffered);
                         var warmIn = new DataInputStream(new BufferedInputStream(new BoundedInputStream(zstd, MAX_WORLD_BYTES), 131072))) {
                        warm = version == VERSION_V6 ? readWorldDataV6(warmIn)
                                : (version == VERSION_V5 ? readWorldDataV5(warmIn) : readWorldData(warmIn));
                    }
                    ch.position(coldOffset);
                    var in = new DataInputStream(new BufferedInputStream(Channels.newInputStream(ch), 524288));
                    var coldSolid = readColdNodes(in);
                    var coldFluid = readColdNodes(in);
                    return new IdWorld.WarmData(warm.noiseBiomes(), warm.solidNodes(), warm.fluidNodes(),
                            warm.fluidDrops(), coldSolid, coldFluid, warm.packedNoise(), warm.l0HashKeys(), warm.l0Hashes());
                }
                try (var zstd = new ZstdInputStream(new BufferedInputStream(Channels.newInputStream(ch), 262144));
                     var in = new DataInputStream(new BufferedInputStream(new BoundedInputStream(zstd, MAX_WORLD_BYTES), 262144))) {
                    return readWorldData(in);
                }
            }
        }
    }

    private static void readChannelFully(FileChannel ch, byte[] dst) throws IOException {
        ByteBuffer buf = ByteBuffer.wrap(dst);
        while (buf.hasRemaining()) {
            if (ch.read(buf) < 0) throw new IOException("Truncated FFW warm payload");
        }
    }

    private static void writeChannelFully(FileChannel ch, ByteBuffer src) throws IOException {
        while (src.hasRemaining()) {
            ch.write(src);
        }
    }

    private static final class FixedRangeChannelInputStream extends java.io.InputStream {
        private final FileChannel channel;
        private long position;
        private long remaining;
        private final byte[] single = new byte[1];

        FixedRangeChannelInputStream(FileChannel channel, long startOffset, long length) {
            this.channel = channel;
            this.position = startOffset;
            this.remaining = length;
        }

        @Override
        public int read() throws IOException {
            int n = read(single, 0, 1);
            return n < 0 ? -1 : (single[0] & 0xFF);
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            java.util.Objects.checkFromIndexSize(off, len, b.length);
            if (len == 0) return 0;
            if (remaining <= 0) return -1;
            int toRead = (int) Math.min(len, remaining);
            int n = channel.read(ByteBuffer.wrap(b, off, toRead), position);
            if (n <= 0) return -1;
            position += n;
            remaining -= n;
            return n;
        }
    }

    private static final class NonClosingChannelOutputStream extends java.io.OutputStream {
        private final FileChannel channel;
        private final byte[] single = new byte[1];

        NonClosingChannelOutputStream(FileChannel channel) {
            this.channel = channel;
        }

        @Override
        public void write(int b) throws IOException {
            single[0] = (byte) b;
            writeChannelFully(channel, ByteBuffer.wrap(single, 0, 1));
        }

        @Override
        public void write(byte[] b, int off, int len) throws IOException {
            java.util.Objects.checkFromIndexSize(off, len, b.length);
            if (len > 0) writeChannelFully(channel, ByteBuffer.wrap(b, off, len));
        }
    }

    private static final int MAX_COMPRESSED_PREFIX_BYTES = 256 * 1024 * 1024;
    private static final long MAX_COMPRESSED_WORLD_BYTES = 1536L * 1024L * 1024L;
    private static final long MAX_PREFIX_BYTES = 2048L << 20;
    private static final long MAX_WORLD_BYTES = 8192L << 20;
    private static final int MAX_LONG_TABLE = 64_000_000;
    private static final int MAX_NODE_COUNT = 8_000_000;

    private static final class BoundedInputStream extends java.io.FilterInputStream {
        private long remaining;

        BoundedInputStream(java.io.InputStream in, long maxBytes) {
            super(in);
            this.remaining = maxBytes;
        }

        @Override
        public int read() throws IOException {
            if (remaining <= 0) throw new IOException("Warm snapshot compressed payload exceeds limit");
            int b = in.read();
            if (b >= 0) remaining--;
            return b;
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            if (len == 0) return 0;
            if (remaining <= 0) throw new IOException("Warm snapshot compressed payload exceeds limit");
            int allowed = (int) Math.min(len, remaining);
            int n = in.read(b, off, allowed);
            if (n > 0) remaining -= n;
            return n;
        }

        @Override
        public long skip(long n) throws IOException {
            if (n <= 0) return 0;
            if (remaining <= 0) throw new IOException("Warm snapshot compressed payload exceeds limit");
            long skipped = in.skip(Math.min(n, remaining));
            remaining -= skipped;
            return skipped;
        }
    }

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

        byte[] prefixCompressed;
        var prefixRaw = new ByteArrayOutputStream(65536);
        try (var zstd = new ZstdOutputStream(prefixRaw, 1);
             var out = new DataOutputStream(new BufferedOutputStream(zstd, 16384))) {
            out.writeInt(MAGIC);
            out.writeInt(VERSION_V6);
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
            out.flush();
        }
        prefixCompressed = prefixRaw.toByteArray();

        try {
            try (FileChannel outCh = FileChannel.open(tmp,
                    StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING,
                    StandardOpenOption.WRITE, StandardOpenOption.READ)) {
                ByteBuffer hdr = ByteBuffer.allocate(8);
                hdr.putInt(FILE_MAGIC_V6).putInt(prefixCompressed.length).flip();
                writeChannelFully(outCh, hdr);
                writeChannelFully(outCh, ByteBuffer.wrap(prefixCompressed));

                long warmLenPos = outCh.position();
                ByteBuffer lenBuf = ByteBuffer.allocate(4);
                lenBuf.putInt(0).flip();
                writeChannelFully(outCh, lenBuf);

                long warmStartPos = outCh.position();
                var channelOut = new NonClosingChannelOutputStream(outCh);
                try (var bufferedCompressed = new BufferedOutputStream(channelOut, 262144);
                     var zstd = new ZstdOutputStream(bufferedCompressed, 1);
                     var out = new DataOutputStream(new BufferedOutputStream(zstd, 65536))) {
                    writeWorldDataV6(out, worldData);
                    out.flush();
                }
                long warmEndPos = outCh.position();
                long warmLenLong = warmEndPos - warmStartPos;
                if (warmLenLong <= 0 || warmLenLong > MAX_COMPRESSED_WORLD_BYTES) {
                    throw new IOException("Warm snapshot compressed payload exceeds limit: " + warmLenLong);
                }
                lenBuf.clear();
                lenBuf.putInt((int) warmLenLong).flip();
                outCh.position(warmLenPos);
                writeChannelFully(outCh, lenBuf);
                outCh.position(warmEndPos);

                try (var coldOut = new DataOutputStream(new BufferedOutputStream(channelOut, 262144))) {
                    writeColdNodes(coldOut, worldData.coldSolidNodes());
                    writeColdNodes(coldOut, worldData.coldFluidNodes());
                    coldOut.flush();
                }
            }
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

    /** Quickly validates the V3/V4/V5 header + palette + facts block without decompressing {@link IdWorld.WarmData}. */
    public static PendingRestore beginRestore(Path path, int minY, int height, long idStoreGeneration, long currentDiskEpoch,
            IdPalette palette) {
        if (!Files.isRegularFile(path)) return null;
        try (var raw = Files.newInputStream(path)) {
            byte[] hdr = raw.readNBytes(8);
            if (hdr.length < 8) return null;
            ByteBuffer hb = ByteBuffer.wrap(hdr);
            int fileMagic = hb.getInt();
            if (fileMagic != FILE_MAGIC_V3 && fileMagic != FILE_MAGIC_V4 && fileMagic != FILE_MAGIC_V5 && fileMagic != FILE_MAGIC_V6) {
                raw.close();
                var legacy = readLegacyV2(path, minY, height, idStoreGeneration, currentDiskEpoch, palette);
                return legacy == null ? null : new PendingRestore(path, -1L, VERSION_V2, legacy.insertCount(), legacy.factsState(), legacy.worldData());
            }
            int prefixLen = hb.getInt();
            if (prefixLen <= 0 || prefixLen > MAX_COMPRESSED_PREFIX_BYTES) return null;
            byte[] prefixCompressed = raw.readNBytes(prefixLen);
            if (prefixCompressed.length != prefixLen) return null;
            try (var zstd = new ZstdInputStream(new ByteArrayInputStream(prefixCompressed));
                 var in = new DataInputStream(new BufferedInputStream(new BoundedInputStream(zstd, MAX_PREFIX_BYTES), 16384))) {
                if (in.readInt() != MAGIC) return null;
                int ver = in.readInt();
                int expectedVer = switch (fileMagic) {
                    case FILE_MAGIC_V3 -> VERSION_V3;
                    case FILE_MAGIC_V4 -> VERSION_V4;
                    case FILE_MAGIC_V5 -> VERSION_V5;
                    default -> VERSION_V6;
                };
                if (ver != expectedVer) return null;
                var header = readValidatedHeaderAndFacts(in, minY, height, idStoreGeneration, currentDiskEpoch, palette);
                if (header == null) return null;
                return new PendingRestore(path, 8L + prefixLen, ver, header.insertCount(), header.factsState(), null);
            }
        } catch (IOException | RuntimeException corrupt) {
            return null;
        }
    }

    public static Loaded readIfValid(Path path, int minY, int height, long idStoreGeneration, long currentDiskEpoch,
            IdPalette palette) {
        var pending = beginRestore(path, minY, height, idStoreGeneration, currentDiskEpoch, palette);
        if (pending == null) return null;
        try {
            return new Loaded(pending.insertCount(), pending.loadWorldData(), pending.factsState());
        } catch (IOException | RuntimeException corrupt) {
            return null;
        }
    }

    private record HeaderPrefix(long insertCount, WorldFactsStorage.WarmState factsState) {}

    private static HeaderPrefix readValidatedHeaderAndFacts(DataInputStream in, int minY, int height,
            long idStoreGeneration, long currentDiskEpoch, IdPalette palette) throws IOException {
        if (in.readLong() != idStoreGeneration) return null;
        long savedDiskEpoch = in.readLong();
        if (currentDiskEpoch != savedDiskEpoch) return null;
        if (in.readInt() != minY || in.readInt() != height) return null;
        long insertCount = in.readLong();

        int sc = in.readInt();
        if (sc < 0 || sc > 1_000_000) return null;
        var stateNames = new ArrayList<String>(Math.min(sc, 65_536));
        for (int i = 0; i < sc; i++) stateNames.add(readString(in));
        int bc = in.readInt();
        if (bc < 0 || bc > 100_000) return null;
        var biomeNames = new ArrayList<String>(Math.min(bc, 65_536));
        for (int i = 0; i < bc; i++) biomeNames.add(readString(in));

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
            if ((rev.length & 1) != 0 || (air.length & 1) != 0 || (stamps.length & 1) != 0 || (hashes.length & 1) != 0) {
                return null;
            }
            factsState = new WorldFactsStorage.WarmState(ep, diskEp, cs, cc, rev, air, stamps, hashes);
        }
        if (!palette.bindOrdered(stateNames, biomeNames)) return null;
        return new HeaderPrefix(insertCount, factsState);
    }

    private static Loaded readLegacyV2(Path path, int minY, int height, long idStoreGeneration, long currentDiskEpoch,
            IdPalette palette) {
        try (var zstd = new ZstdInputStream(new BufferedInputStream(Files.newInputStream(path), 262144));
             var in = new DataInputStream(new BufferedInputStream(new BoundedInputStream(zstd, MAX_WORLD_BYTES), 262144))) {
            if (in.readInt() != MAGIC || in.readInt() != VERSION_V2) return null;
            var header = readValidatedHeaderAndFacts(in, minY, height, idStoreGeneration, currentDiskEpoch, palette);
            if (header == null) return null;
            return new Loaded(header.insertCount(), readWorldData(in), header.factsState());
        } catch (IOException | RuntimeException corrupt) {
            return null;
        }
    }

    private static IdWorld.PackedNoise toPackedNoise(List<IdWorld.NoiseEntry> entries) {
        if (entries.isEmpty()) return IdWorld.PackedNoise.EMPTY;
        var keys = new LongArrayList(entries.size());
        var vals = new IntArrayList(entries.size());
        var varied = new ArrayList<int[]>();
        var overflow = new ArrayList<IdWorld.NoiseEntry>();
        for (var e : entries) {
            long pk = e.key().packed();
            if (pk == LodNodeKey.UNPACKED) {
                overflow.add(e);
                continue;
            }
            int[] n = e.noise();
            boolean uniform = n.length > 0;
            for (int i = 1; i < n.length; i++) if (n[i] != n[0]) { uniform = false; break; }
            if (uniform && n.length > 0 && n[0] >= 0) {
                keys.add(pk);
                vals.add(n[0]);
            } else {
                int idx = varied.size();
                varied.add(n);
                keys.add(pk);
                vals.add(-1 - idx);
            }
        }
        return new IdWorld.PackedNoise(keys.toLongArray(), vals.toIntArray(), varied, overflow);
    }

    private static void writeWorldDataV5(DataOutputStream out, IdWorld.WarmData worldData) throws IOException {
        IdWorld.PackedNoise pn = (worldData.packedNoise() != null && worldData.packedNoise().size() > 0) || worldData.noiseBiomes().isEmpty()
                ? (worldData.packedNoise() == null ? IdWorld.PackedNoise.EMPTY : worldData.packedNoise())
                : toPackedNoise(worldData.noiseBiomes());
        writeLongs(out, pn.packedKeys());
        writeInts(out, pn.inlineOrVaried());
        out.writeInt(pn.variedNodes().size());
        ByteBuffer vbuf = ByteBuffer.allocate(64 * 4);
        for (int[] arr : pn.variedNodes()) {
            int need = 4 + arr.length * 4;
            if (vbuf.capacity() < need) vbuf = ByteBuffer.allocate(need);
            vbuf.clear();
            vbuf.putInt(arr.length);
            for (int v : arr) vbuf.putInt(v);
            out.write(vbuf.array(), 0, need);
        }
        out.writeInt(pn.overflow().size());
        if (!pn.overflow().isEmpty()) {
            ByteBuffer nbuf = ByteBuffer.allocate(13 + 64 * 4);
            for (var e : pn.overflow()) writeNoiseEntry(out, e, nbuf);
        }
        writeNodes(out, worldData.solidNodes());
        writeNodes(out, worldData.fluidNodes());
        writeDrops(out, worldData.fluidDrops());
    }

    private static void writeWorldDataV6(DataOutputStream out, IdWorld.WarmData worldData) throws IOException {
        writeWorldDataV5(out, worldData);
        long[] hashKeys = worldData.l0HashKeys();
        long[] hashes = worldData.l0Hashes();
        int hlen = hashKeys != null && hashes != null ? Math.min(hashKeys.length, hashes.length) : 0;
        if (hlen == 0) {
            out.writeInt(0);
            out.writeInt(0);
        } else {
            long[] kOut = hashKeys.length == hlen ? hashKeys : java.util.Arrays.copyOf(hashKeys, hlen);
            long[] vOut = hashes.length == hlen ? hashes : java.util.Arrays.copyOf(hashes, hlen);
            writeLongs(out, kOut);
            writeLongs(out, vOut);
        }
    }

    private static void writeNoiseEntry(DataOutputStream out, IdWorld.NoiseEntry e, ByteBuffer nbuf) throws IOException {
        int[] n = e.noise();
        nbuf.clear();
        nbuf.putInt(e.key().x()).putInt(e.key().y()).putInt(e.key().z()).put((byte) n.length);
        for (int v : n) nbuf.putInt(v);
        out.write(nbuf.array(), 0, 13 + n.length * 4);
    }

    private static IdWorld.NoiseEntry readNoiseEntry(DataInputStream in, byte[] nbuf, ByteBuffer nhdr, java.nio.IntBuffer nintView) throws IOException {
        in.readFully(nbuf, 0, 13);
        nhdr.position(0);
        int x = nhdr.getInt(), y = nhdr.getInt(), z = nhdr.getInt();
        int len = nhdr.get() & 255;
        if (len != 1 && len != 64) throw new IOException("Invalid warm noise length");
        in.readFully(nbuf, 0, len * 4);
        int[] arr = new int[len];
        if (len == 1) {
            arr[0] = ((nbuf[0] & 255) << 24) | ((nbuf[1] & 255) << 16) | ((nbuf[2] & 255) << 8) | (nbuf[3] & 255);
        } else {
            nintView.position(0).limit(len);
            nintView.get(arr);
        }
        return new IdWorld.NoiseEntry(new LodNodeKey(0, x, y, z), arr);
    }

    private static void writeDrops(DataOutputStream out, List<IdWorld.DropEntry> drops) throws IOException {
        out.writeInt(drops.size());
        ByteBuffer dropHdr = ByteBuffer.allocate(17);
        for (var d : drops) {
            dropHdr.clear();
            dropHdr.put((byte) d.key().level()).putInt(d.key().x()).putInt(d.key().y()).putInt(d.key().z())
                   .putInt(d.drops().length);
            out.write(dropHdr.array(), 0, 17);
            out.write(d.drops());
        }
    }

    private static List<IdWorld.DropEntry> readDrops(DataInputStream in) throws IOException {
        int dc = in.readInt();
        if (dc < 0 || dc > MAX_NODE_COUNT) throw new IOException("Invalid warm drop count: " + dc);
        var drops = new ArrayList<IdWorld.DropEntry>(Math.min(dc, 65_536));
        byte[] dhdr = new byte[17];
        ByteBuffer dhb = ByteBuffer.wrap(dhdr);
        for (int i = 0; i < dc; i++) {
            in.readFully(dhdr, 0, 17);
            dhb.position(0);
            int lvl = dhb.get() & 255;
            int x = dhb.getInt(), y = dhb.getInt(), z = dhb.getInt();
            int len = dhb.getInt();
            if (len < 0 || len > 16384) throw new IOException("Invalid warm drop length");
            byte[] d = new byte[len];
            in.readFully(d);
            drops.add(new IdWorld.DropEntry(new LodNodeKey(lvl, x, y, z), d));
        }
        return drops;
    }

    private record WarmAncestors(List<IdWorld.NodeEntry> solid, List<IdWorld.NodeEntry> fluid, List<IdWorld.DropEntry> drops) {}

    private static IdWorld.PackedNoise readPackedNoiseV5(DataInputStream in) throws IOException {
        long[] packedKeys = readLongs(in);
        int[] inlineOrVaried = readInts(in);
        if (packedKeys.length != inlineOrVaried.length) throw new IOException("Mismatched FFW5 packed noise lengths");
        int vc = in.readInt();
        if (vc < 0 || vc > MAX_NODE_COUNT) throw new IOException("Invalid varied noise count: " + vc);
        var varied = new ArrayList<int[]>(Math.min(vc, 65_536));
        byte[] vbuf = new byte[256];
        ByteBuffer vints = ByteBuffer.wrap(vbuf);
        var vintView = vints.asIntBuffer();
        for (int i = 0; i < vc; i++) {
            int len = in.readInt();
            if (len < 1 || len > 64) throw new IOException("Invalid varied noise length: " + len);
            in.readFully(vbuf, 0, len * 4);
            int[] arr = new int[len];
            vintView.position(0).limit(len);
            vintView.get(arr);
            varied.add(arr);
        }
        for (int v : inlineOrVaried) {
            if (v < 0 && (-1 - v < 0 || -1 - v >= vc)) throw new IOException("Invalid varied noise index: " + v);
        }
        int oc = in.readInt();
        if (oc < 0 || oc > MAX_NODE_COUNT) throw new IOException("Invalid overflow noise count: " + oc);
        var overflow = new ArrayList<IdWorld.NoiseEntry>(Math.min(oc, 65_536));
        if (oc > 0) {
            byte[] nbuf = new byte[256];
            ByteBuffer nhdr = ByteBuffer.wrap(nbuf, 0, 13);
            var nintView = ByteBuffer.wrap(nbuf, 0, 256).asIntBuffer();
            for (int i = 0; i < oc; i++) overflow.add(readNoiseEntry(in, nbuf, nhdr, nintView));
        }
        return new IdWorld.PackedNoise(packedKeys, inlineOrVaried, varied, overflow);
    }

    private static WarmAncestors readWarmAncestors(DataInputStream in) throws IOException {
        var solid = readNodes(in);
        var fluid = readNodes(in);
        var drops = readDrops(in);
        return new WarmAncestors(solid, fluid, drops);
    }

    private static IdWorld.WarmData readWorldDataV5(DataInputStream in) throws IOException {
        IdWorld.PackedNoise packedNoise = readPackedNoiseV5(in);
        WarmAncestors anc = readWarmAncestors(in);
        return new IdWorld.WarmData(List.of(), anc.solid(), anc.fluid(), anc.drops(), List.of(), List.of(), packedNoise);
    }

    private static IdWorld.WarmData readWorldDataV6(DataInputStream in) throws IOException {
        IdWorld.WarmData base = readWorldDataV5(in);
        long[] hashKeys = readLongs(in);
        long[] hashes = readLongs(in);
        if (hashKeys.length != hashes.length) throw new IOException("Mismatched FFW6 L0 hash lengths");
        return new IdWorld.WarmData(base.noiseBiomes(), base.solidNodes(), base.fluidNodes(), base.fluidDrops(),
                base.coldSolidNodes(), base.coldFluidNodes(), base.packedNoise(), hashKeys, hashes);
    }

    private static IdWorld.WarmData readWorldData(DataInputStream in) throws IOException {
        int nc = in.readInt();
        if (nc < 0 || nc > MAX_NODE_COUNT) throw new IOException("Invalid warm noise count: " + nc);
        var noise = new ArrayList<IdWorld.NoiseEntry>(Math.min(nc, 65_536));
        byte[] nbuf = new byte[256];
        ByteBuffer nhdr = ByteBuffer.wrap(nbuf, 0, 13);
        var nintView = ByteBuffer.wrap(nbuf, 0, 256).asIntBuffer();
        for (int i = 0; i < nc; i++) noise.add(readNoiseEntry(in, nbuf, nhdr, nintView));
        var solid = readNodes(in);
        var fluid = readNodes(in);
        var drops = readDrops(in);
        return new IdWorld.WarmData(noise, solid, fluid, drops);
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
        if (count < 0 || count > MAX_NODE_COUNT) throw new IOException("Invalid warm node count: " + count);
        var list = new ArrayList<IdWorld.NodeEntry>(Math.min(count, 65_536));
        byte[] hdr = new byte[17];
        ByteBuffer hb = ByteBuffer.wrap(hdr);
        byte[] scratch = new byte[16384];
        ByteBuffer sb = ByteBuffer.wrap(scratch);
        for (int i = 0; i < count; i++) {
            in.readFully(hdr, 0, 17);
            hb.position(0);
            int lvl = hb.get() & 255;
            int x = hb.getInt(), y = hb.getInt(), z = hb.getInt();
            int len = hb.getInt();
            if (len < IdNode.MIN_ENCODED_BYTES || len > IdNode.MAX_ENCODED_BYTES + 64) {
                throw new IOException("Invalid warm node byte length: " + len);
            }
            if (len > scratch.length) {
                scratch = new byte[len];
                sb = ByteBuffer.wrap(scratch);
            }
            in.readFully(scratch, 0, len);
            sb.position(0).limit(len);
            list.add(new IdWorld.NodeEntry(new LodNodeKey(lvl, x, y, z), IdNode.read(sb)));
        }
        return list;
    }

    private static void writeColdNodes(DataOutputStream out, List<IdWorld.ColdEntry> nodes) throws IOException {
        out.writeInt(nodes.size());
        if (nodes.isEmpty()) return;
        ByteBuffer hdr = ByteBuffer.allocate(17);
        for (var e : nodes) {
            byte[] blob = e.blob();
            hdr.clear();
            hdr.put((byte) e.key().level())
               .putInt(e.key().x())
               .putInt(e.key().y())
               .putInt(e.key().z())
               .putInt(blob.length);
            out.write(hdr.array(), 0, 17);
            out.write(blob);
        }
    }

    private static List<IdWorld.ColdEntry> readColdNodes(DataInputStream in) throws IOException {
        int count = in.readInt();
        if (count < 0 || count > MAX_NODE_COUNT) throw new IOException("Invalid warm cold-node count: " + count);
        var list = new ArrayList<IdWorld.ColdEntry>(Math.min(count, 65_536));
        byte[] hdr = new byte[17];
        ByteBuffer hb = ByteBuffer.wrap(hdr);
        for (int i = 0; i < count; i++) {
            in.readFully(hdr, 0, 17);
            hb.position(0);
            int lvl = hb.get() & 255;
            int x = hb.getInt(), y = hb.getInt(), z = hb.getInt();
            int len = hb.getInt();
            if (len < 1 || len > IdNode.MAX_ENCODED_BYTES + 64) {
                throw new IOException("Invalid warm cold-node byte length: " + len);
            }
            byte[] blob = new byte[len];
            in.readFully(blob);
            list.add(new IdWorld.ColdEntry(new LodNodeKey(lvl, x, y, z), blob));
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
        if (len < 0 || len > MAX_LONG_TABLE) throw new IOException("Invalid warm table length: " + len);
        if (len == 0) return new long[0];
        long[] arr = new long[Math.min(len, 1_048_576)];
        byte[] chunk = new byte[Math.min(len, 8192) * 8];
        ByteBuffer buf = ByteBuffer.wrap(chunk);
        var lview = buf.asLongBuffer();
        int off = 0;
        while (off < len) {
            int batch = Math.min(8192, len - off);
            in.readFully(chunk, 0, batch * 8);
            if (off + batch > arr.length) {
                arr = java.util.Arrays.copyOf(arr, len);
            }
            lview.position(0).limit(batch);
            lview.get(arr, off, batch);
            off += batch;
        }
        return arr;
    }

    private static void writeInts(DataOutputStream out, int[] arr) throws IOException {
        out.writeInt(arr.length);
        int len = arr.length;
        if (len == 0) return;
        byte[] chunk = new byte[Math.min(len, 16384) * 4];
        ByteBuffer buf = ByteBuffer.wrap(chunk);
        int off = 0;
        while (off < len) {
            int batch = Math.min(16384, len - off);
            buf.clear();
            buf.asIntBuffer().put(arr, off, batch);
            out.write(chunk, 0, batch * 4);
            off += batch;
        }
    }

    private static int[] readInts(DataInputStream in) throws IOException {
        int len = in.readInt();
        if (len < 0 || len > MAX_LONG_TABLE) throw new IOException("Invalid warm int table length: " + len);
        if (len == 0) return new int[0];
        int[] arr = new int[Math.min(len, 1_048_576)];
        byte[] chunk = new byte[Math.min(len, 16384) * 4];
        ByteBuffer buf = ByteBuffer.wrap(chunk);
        var iview = buf.asIntBuffer();
        int off = 0;
        while (off < len) {
            int batch = Math.min(16384, len - off);
            in.readFully(chunk, 0, batch * 4);
            if (off + batch > arr.length) {
                arr = java.util.Arrays.copyOf(arr, len);
            }
            iview.position(0).limit(batch);
            iview.get(arr, off, batch);
            off += batch;
        }
        return arr;
    }
}
