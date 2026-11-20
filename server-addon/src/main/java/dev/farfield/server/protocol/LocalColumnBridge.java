package dev.farfield.server.protocol;

import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * In-JVM singleplayer column handoff (farfield.server.localDirect): avoids Zlib compression, SHA-256,
 * Netty fragment copies, duplicate .ffc disk writes, and client Zlib decompression + re-validation when only
 * in-memory singleplayer sessions are connected. Active columns stay reference-counted cleanly across caches
 * and transfers so remote/multiplayer sessions keep the wire codec path unchanged.
 */
public final class LocalColumnBridge {
    public static final boolean ENABLED = dev.farfield.server.FastDefaults.enabled("farfield.server.localDirect");
    private static final String TOKEN_PREFIX = "ff010c0a0000000000000000000000000000000000000000";
    private static final byte[] PLACEHOLDER_BYTES = {1};
    private static final AtomicLong NEXT_ID = new AtomicLong();
    private static final Set<UUID> LOCAL_SESSIONS = ConcurrentHashMap.newKeySet();
    private static final Set<UUID> REMOTE_SESSIONS = ConcurrentHashMap.newKeySet();
    private static final ConcurrentHashMap<String, Entry> COLUMNS = new ConcurrentHashMap<>();
    private static final AtomicLong BYTES = new AtomicLong();

    private static final class Entry {
        final NativeColumn column;
        final long bytes;
        final AtomicInteger refs = new AtomicInteger(1);
        Entry(NativeColumn column, long bytes) { this.column = column; this.bytes = bytes; }
    }

    private LocalColumnBridge() {}

    public static void registerSession(UUID nonce, boolean local) {
        registerSession(nonce, local, ENABLED);
    }

    static void registerSession(UUID nonce, boolean local, boolean enabled) {
        if (nonce == null) return;
        if (local && enabled) LOCAL_SESSIONS.add(nonce);
        else REMOTE_SESSIONS.add(nonce);
    }

    public static void unregisterSession(UUID nonce) {
        if (nonce == null) return;
        boolean removedLocal = LOCAL_SESSIONS.remove(nonce);
        REMOTE_SESSIONS.remove(nonce);
        if (removedLocal && LOCAL_SESSIONS.isEmpty()) {
            COLUMNS.clear();
            BYTES.set(0L);
        }
    }

    public static boolean isLocalSession(UUID nonce) {
        return isLocalSession(nonce, ENABLED);
    }

    static boolean isLocalSession(UUID nonce, boolean enabled) {
        return enabled && nonce != null && LOCAL_SESSIONS.contains(nonce);
    }

    public static boolean canBypassEncode() {
        return canBypassEncode(ENABLED);
    }

    static boolean canBypassEncode(boolean enabled) {
        return enabled && !LOCAL_SESSIONS.isEmpty() && REMOTE_SESSIONS.isEmpty();
    }

    public static boolean isLocalToken(String hash) {
        return hash != null && hash.length() == 64 && hash.startsWith(TOKEN_PREFIX);
    }

    public static ColumnCodec.Encoded park(NativeColumn column) {
        long id = NEXT_ID.incrementAndGet();
        StringBuilder sb = new StringBuilder(64);
        sb.append(TOKEN_PREFIX);
        String hex = Long.toHexString(id);
        for (int i = hex.length(); i < 16; i++) sb.append('0');
        sb.append(hex);
        String token = sb.toString();
        Entry added = new Entry(column, column.estimatedBytes());
        COLUMNS.put(token, added);
        BYTES.addAndGet(added.bytes);
        return new ColumnCodec.Encoded(token, 1, PLACEHOLDER_BYTES);
    }

    public static void retain(String hash) {
        if (!isLocalToken(hash)) return;
        COLUMNS.computeIfPresent(hash, (k, entry) -> {
            entry.refs.incrementAndGet();
            return entry;
        });
    }

    public static void release(String hash) {
        if (!isLocalToken(hash)) return;
        COLUMNS.computeIfPresent(hash, (k, entry) -> {
            if (entry.refs.decrementAndGet() <= 0) {
                BYTES.addAndGet(-entry.bytes);
                return null;
            }
            return entry;
        });
    }

    public static long bytes() {
        return Math.max(0L, BYTES.get());
    }

    public static NativeColumn get(String hash) {
        if (!isLocalToken(hash)) return null;
        Entry entry = COLUMNS.get(hash);
        return entry == null ? null : entry.column;
    }
}
