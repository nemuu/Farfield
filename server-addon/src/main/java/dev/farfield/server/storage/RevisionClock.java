package dev.farfield.server.storage;

import dev.farfield.server.protocol.VersionedColumn;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Durable reservations outside the world save prevent revision reuse after a world rollback. Single I/O owner. */
public final class RevisionClock {
    private static final long STEP = 65_536L;
    private static final long PREFETCH_THRESHOLD = STEP / 4L;
    private static final ExecutorService PREFETCH = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "FarField-RevisionClock-IO");
        t.setDaemon(true);
        return t;
    });

    private final Path file;
    private final long bootFloor;
    private long next, limit;
    private boolean prefetchInFlight;

    public RevisionClock(Path config, SourceIdentity identity) throws IOException {
        file = config.resolve("farfield-revisions").resolve(identity.world() + "-" + identity.epoch() + ".txt");
        try { next = Files.exists(file) ? Long.parseLong(Files.readString(file).trim()) : 1; }
        catch (NumberFormatException bad) { throw new IOException("Invalid revision clock", bad); }
        if (next < 1 || next > VersionedColumn.MAX_REVISION - STEP) throw new IOException("Revision clock exhausted/corrupt");
        limit = next;
        bootFloor = next;
    }

    public long bootFloor() { return bootFloor; }

    public synchronized long next() throws IOException {
        if (next >= limit) {
            while (prefetchInFlight && next >= limit) {
                try {
                    wait();
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new IOException("Interrupted waiting for revision clock persistence", interrupted);
                }
            }
            if (next >= limit) {
                long reserved = Math.addExact(next, STEP);
                if (reserved > VersionedColumn.MAX_REVISION) throw new IOException("Revision clock exhausted");
                persist(reserved);
                limit = reserved;
            }
        }
        long value = next++;
        if (!prefetchInFlight && limit - next <= PREFETCH_THRESHOLD && limit <= VersionedColumn.MAX_REVISION - STEP) {
            long target = Math.addExact(limit, STEP);
            prefetchInFlight = true;
            try {
                PREFETCH.execute(() -> prefetchReserve(target));
            } catch (RuntimeException rejected) {
                prefetchInFlight = false;
                notifyAll();
            }
        }
        return value;
    }

    private void prefetchReserve(long target) {
        boolean persisted = false;
        try {
            persist(target);
            persisted = true;
        } catch (IOException ignored) {
            // Do not advance limit on async failure; next >= limit will retry synchronously and fail closed if persistent.
        } finally {
            synchronized (this) {
                if (persisted && target > limit) {
                    limit = target;
                }
                prefetchInFlight = false;
                notifyAll();
            }
        }
    }

    private void persist(long reserved) throws IOException {
        Files.createDirectories(file.getParent());
        Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
        try {
            Files.writeString(tmp, Long.toString(reserved), StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE);
            try (var channel = FileChannel.open(tmp, StandardOpenOption.WRITE)) {
                channel.force(true);
            }
            try {
                Files.move(tmp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException fallback) {
                Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(tmp);
        }
    }
}
