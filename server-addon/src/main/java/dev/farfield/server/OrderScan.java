package dev.farfield.server;

import java.util.List;
import java.util.function.LongPredicate;

/**
 * One lane's walk over a stream's column order. Finished columns (sent, outside, or another lane's) at the front are
 * passed for good; within one tick a scan resumes where the previous one stopped, because eligibility only shrinks
 * inside a tick. Scanning the whole order from its start on every request cost 72% of the server thread.
 */
final class OrderScan {
    private int cursor, resume, resumeWaiting;
    private long resumeTick = Long.MIN_VALUE;

    /** The order was rebuilt or a finished column may have become unfinished. */
    void reset() { cursor = 0; resumeTick = Long.MIN_VALUE; }
    int cursor() { return cursor; }

    Long next(List<Long> order, long tick, LongPredicate finished, LongPredicate eligible) {
        return next(order, tick, finished, eligible, key -> true, Integer.MAX_VALUE);
    }

    /**
     * The first unfinished, eligible and settled column. Eligible columns that are not settled yet count against
     * {@code lookahead}; past that many the scan stops, so it waits for the nearest columns instead of starting the
     * settle wait of (or sending) columns far down the order.
     */
    Long next(List<Long> order, long tick, LongPredicate finished, LongPredicate eligible, LongPredicate settled, int lookahead) {
        int index = cursor, waiting = 0;
        if (resumeTick == tick) { index = Math.max(cursor, resume); waiting = resumeWaiting; }
        boolean front = index == cursor;
        for (; index < order.size() && waiting < lookahead; index++) {
            long key = order.get(index);
            if (finished.test(key)) { if (front) cursor = index + 1; continue; }
            front = false;
            if (!eligible.test(key)) continue;
            if (settled.test(key)) { remember(tick, index + 1, waiting); return key; }
            waiting++;
        }
        remember(tick, index, waiting);
        return null;
    }

    private void remember(long tick, int index, int waiting) { resumeTick = tick; resume = index; resumeWaiting = waiting; }
}
