package dev.farfield.server;

import java.util.List;
import java.util.function.LongPredicate;

/**
 * Walks one stream's column order and offers real-generation work ahead of the stream (farfield.server.aheadInFlight).
 * Constant work per call; restarts from the nearest columns whenever the stream rebuilds its order.
 */
final class AheadFeed {
    enum Result { COVERED, QUEUED, FULL }
    @FunctionalInterface interface Offer { Result offer(long key); }
    private int cursor;

    void reset() { cursor = 0; }
    int cursor() { return cursor; }
    boolean done(List<Long> order) { return cursor >= order.size(); }

    /**
     * Examine at most scan entries and queue at most limit of them. Skipped and covered columns are passed; a full
     * queue stops without advancing, so the same column is offered again on the next call.
     */
    int feed(List<Long> order, LongPredicate skip, Offer offer, int limit, int scan) {
        if (limit < 0 || scan < 0) throw new IllegalArgumentException("Invalid feed bounds");
        int queued = 0;
        for (int examined = 0; cursor < order.size() && examined < scan && queued < limit; examined++) {
            long key = order.get(cursor);
            if (!skip.test(key)) {
                var result = offer.offer(key);
                if (result == Result.FULL) break;
                if (result == Result.QUEUED) queued++;
            }
            cursor++;
        }
        return queued;
    }
}
