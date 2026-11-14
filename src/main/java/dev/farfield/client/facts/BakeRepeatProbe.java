package dev.farfield.client.facts;

import dev.farfield.lod.LongLongMap;
import dev.farfield.lod.hierarchy.LodNodeKey;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * farfield.bakeRepeat (default off): counts how often each L0 key is baked in a session, to measure repeated work while
 * neighbours arrive. Diagnostics only; nothing reads it back.
 */
public final class BakeRepeatProbe {
    public static final boolean ENABLED = Boolean.getBoolean("farfield.bakeRepeat");
    private static final int BUCKET_SECONDS = 20, BUCKETS = 30;
    private static final LongLongMap COUNTS = new LongLongMap(), REVISIONS = new LongLongMap(), LIVE = new LongLongMap();
    /** Repeats by [previous path][this path] (0 saved, 1 live), and those with an unchanged neighbourhood revision. */
    private static final long[][] PATHS = new long[2][2], SAME_PATHS = new long[2][2];
    private static final long[] HISTOGRAM = new long[8];
    private static final long[] BAKES_BY_TIME = new long[BUCKETS], REPEATS_BY_TIME = new long[BUCKETS];
    private static long started, bakes, air, repeats, sameRevision, liveBakes, liveRepeats, preview, unpacked;

    private static final LongLongMap DROPPED = new LongLongMap();
    private static long afterDrop;

    private BakeRepeatProbe() {}

    /** A baked result was discarded before it was stored (the next bake of the same revision is the cost). */
    public static synchronized void dropped(LodNodeKey key, long revision) {
        long packed = key.packed(); if (packed != LodNodeKey.UNPACKED) DROPPED.put(packed, revision);
    }

    public static synchronized void record(LodNodeKey key, long revision, boolean live, boolean airTile, boolean previewOnly) {
        long now = System.nanoTime();
        if (started == 0) started = now;
        if (previewOnly) { preview++; return; }
        if (airTile) { air++; return; }
        long packed = key.packed();
        if (packed == LodNodeKey.UNPACKED) { unpacked++; return; }
        int bucket = (int) Math.min(BUCKETS - 1, (now - started) / 1_000_000_000L / BUCKET_SECONDS);
        bakes++; BAKES_BY_TIME[bucket]++;
        if (live) liveBakes++;
        long count = COUNTS.get(packed);
        if (count > 0) {
            repeats++; REPEATS_BY_TIME[bucket]++;
            if (live) liveRepeats++;
            int before = (int) LIVE.get(packed), now2 = live ? 1 : 0;
            PATHS[before][now2]++;
            if (DROPPED.get(packed) == revision) afterDrop++;
            if (REVISIONS.get(packed) == revision) { sameRevision++; SAME_PATHS[before][now2]++; }
            HISTOGRAM[(int) Math.min(HISTOGRAM.length - 1, count - 1)]--;
        }
        count = count < 0 ? 1 : count + 1;
        COUNTS.put(packed, count); REVISIONS.put(packed, revision); LIVE.put(packed, live ? 1 : 0);
        HISTOGRAM[(int) Math.min(HISTOGRAM.length - 1, count - 1)]++;
    }

    public static synchronized Map<String, Object> stats() {
        var out = new LinkedHashMap<String, Object>();
        out.put("bakes", bakes); out.put("uniqueKeys", COUNTS.size()); out.put("repeats", repeats);
        out.put("sameRevisionRepeats", sameRevision); out.put("repeatsAfterDroppedResult", afterDrop); out.put("liveBakes", liveBakes); out.put("liveRepeats", liveRepeats);
        out.put("repeatsSavedToSaved,SavedToLive,LiveToSaved,LiveToLive", PATHS[0][0] + "," + PATHS[0][1] + "," + PATHS[1][0] + "," + PATHS[1][1]);
        out.put("sameRevisionSavedToSaved,SavedToLive,LiveToSaved,LiveToLive", SAME_PATHS[0][0] + "," + SAME_PATHS[0][1] + "," + SAME_PATHS[1][0] + "," + SAME_PATHS[1][1]);
        out.put("airHandoffs", air); out.put("previewOnly", preview); out.put("unpacked", unpacked);
        out.put("keysByBakeCount(1..8+)", java.util.Arrays.toString(HISTOGRAM));
        out.put("bakesPer20s", java.util.Arrays.toString(BAKES_BY_TIME));
        out.put("repeatsPer20s", java.util.Arrays.toString(REPEATS_BY_TIME));
        return out;
    }
}
