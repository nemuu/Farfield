package dev.farfield.client;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.LockSupport;

/**
 * Coordinates cooperative work-stealing between idle Sodium ChunkBuilder worker threads and
 * FarField's {@link BoundedCpuExecutor} without altering Sodium's {@code ChunkJobQueue.semaphore}.
 *
 * <p>Uses LIFO waiter ordering so hot Sodium threads are reused first while remaining Sodium threads
 * stay cold, and per-park {@link WaiterNode} instances for O(1), ABA-free cancellation.
 *
 * <p>Opt-out via {@code -Dfarfield.sodiumBorrow=false} (default {@code true}).
 */
public final class SodiumBorrowBridge {
    static { dev.farfield.PipelineOptions.apply(); }
    private SodiumBorrowBridge() {}

    public static final class WaiterNode {
        final Thread thread;
        final AtomicBoolean queued = new AtomicBoolean(true);

        WaiterNode(Thread thread) {
            this.thread = thread;
        }
    }

    public static final class WaiterQueue {
        private final ConcurrentLinkedDeque<WaiterNode> deque = new ConcurrentLinkedDeque<>();

        public WaiterNode push(Thread thread) {
            var node = new WaiterNode(thread);
            deque.addFirst(node);
            return node;
        }

        public void remove(WaiterNode node) {
            if (node != null && node.queued.compareAndSet(true, false)) {
                deque.remove(node);
            }
        }

        public boolean wakeOne() {
            for (;;) {
                WaiterNode node = deque.pollFirst();
                if (node == null) return false;
                if (node.queued.compareAndSet(true, false)) {
                    LockSupport.unpark(node.thread);
                    return true;
                }
            }
        }

        void wakeAll() {
            WaiterNode node;
            while ((node = deque.pollFirst()) != null) {
                if (node.queued.compareAndSet(true, false)) {
                    LockSupport.unpark(node.thread);
                }
            }
        }
    }

    private static volatile boolean borrowEnabled = dev.farfield.PipelineOptions.enabledByDefault("farfield.sodiumBorrow");
    private static volatile BoundedCpuExecutor pool;
    private static volatile int sodiumBuilderThreads;
    private static volatile WaiterQueue primaryQueue;
    private static final ConcurrentHashMap<Object, Integer> BUILDERS = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<Object, WaiterQueue> QUEUES = new ConcurrentHashMap<>();

    public static void attachPool(BoundedCpuExecutor executor) {
        pool = executor;
        if (executor != null) {
            executor.setBorrowedCapacity(borrowEnabled ? sodiumBuilderThreads : 0);
        }
    }

    public static boolean isBorrowEnabled() {
        return borrowEnabled && pool != null;
    }

    static void setBorrowEnabledForTest(boolean enabled) {
        borrowEnabled = enabled;
        BoundedCpuExecutor current = pool;
        if (current != null) {
            current.setBorrowedCapacity(enabled ? sodiumBuilderThreads : 0);
        }
    }

    public static void registerBuilder(Object builder, int count) {
        if (builder == null) return;
        BUILDERS.put(builder, Math.max(0, count));
        recomputeBuilderThreads();
    }

    public static void unregisterBuilder(Object builder) {
        if (builder == null) return;
        BUILDERS.remove(builder);
        recomputeBuilderThreads();
    }

    private static void recomputeBuilderThreads() {
        int sum = 0;
        for (int count : BUILDERS.values()) sum += count;
        setBuilderThreads(sum);
    }

    public static WaiterQueue registerQueue(Object queue) {
        if (queue == null) return null;
        var waiters = QUEUES.computeIfAbsent(queue, ignored -> new WaiterQueue());
        primaryQueue = waiters;
        return waiters;
    }

    public static void unregisterQueue(Object queue) {
        if (queue == null) return;
        var waiters = QUEUES.remove(queue);
        if (primaryQueue == waiters) {
            WaiterQueue next = null;
            for (var candidate : QUEUES.values()) {
                next = candidate;
                break;
            }
            primaryQueue = next;
        }
        if (waiters != null) {
            waiters.wakeAll();
        }
    }

    public static void setBuilderThreads(int count) {
        int normalized = Math.max(0, count);
        sodiumBuilderThreads = normalized;
        BoundedCpuExecutor current = pool;
        if (current != null) {
            current.setBorrowedCapacity(borrowEnabled ? normalized : 0);
        }
    }

    public static int builderThreads() {
        return sodiumBuilderThreads;
    }

    public static WaiterNode pushWaiter(Object queue, Thread thread) {
        var waiters = QUEUES.get(queue);
        return waiters == null ? null : waiters.push(thread);
    }

    public static void removeWaiter(Object queue, WaiterNode node) {
        if (node == null) return;
        var waiters = QUEUES.get(queue);
        if (waiters != null) {
            waiters.remove(node);
        }
    }

    public static void wakeOneWaiter(Object queue) {
        var waiters = QUEUES.get(queue);
        if (waiters != null) {
            waiters.wakeOne();
        }
    }

    public static boolean wakeAnyBorrower() {
        if (!isBorrowEnabled()) return false;
        WaiterQueue primary = primaryQueue;
        if (primary != null && primary.wakeOne()) {
            return true;
        }
        if (QUEUES.size() <= 1) return false;
        for (var waiters : QUEUES.values()) {
            if (waiters != primary && waiters.wakeOne()) {
                return true;
            }
        }
        return false;
    }

    public static boolean tryRunBorrowedJob() {
        BoundedCpuExecutor current = pool;
        return borrowEnabled && current != null && current.tryRunOneBorrowedJob();
    }

    public static boolean hasBorrowableWork() {
        BoundedCpuExecutor current = pool;
        return borrowEnabled && current != null && current.hasBorrowableWork();
    }

    static BoundedCpuExecutor poolForTest() {
        return pool;
    }

    static int activeQueueCountForTest() {
        return QUEUES.size();
    }
}
