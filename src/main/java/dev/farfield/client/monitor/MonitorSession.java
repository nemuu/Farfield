package dev.farfield.client.monitor;

import java.util.function.Supplier;

/** Owned by an active screen or HUD. No executor, event registration, or static sample buffers. */
public final class MonitorSession implements AutoCloseable {
    public static final int CAPACITY = 120;
    public enum Mode { PANEL, HUD, OFF }
    private Mode mode;
    private MonitorSnapshot snapshot;
    private long nextSample, epoch = Long.MIN_VALUE;
    private long[] times;
    private float[] cpu, gpu;
    private int size, cursor;
    private long samples;
    private WorkTrend trend=new WorkTrend();

    public MonitorSession(Mode mode) {
        this.mode = mode;
        if (mode == Mode.PANEL) { times = new long[CAPACITY]; cpu = new float[CAPACITY]; gpu = new float[CAPACITY]; }
    }
    public boolean sample(long now, boolean visible, Supplier<MonitorSnapshot> source) {
        if (mode == Mode.OFF || !visible || now < nextSample) return false;
        MonitorSnapshot next = source.get();
        nextSample = now + (mode == Mode.PANEL ? 500_000_000L : 1_000_000_000L);
        if (next.epoch() != epoch) { size = cursor = 0; epoch = next.epoch();trend.clear(); }
        snapshot = next; samples++;
        trend.sample(now,next.work());
        if (mode == Mode.PANEL && next.terrain().inWorld()) {
            times[cursor] = now;
            cpu[cursor] = ratio(next.terrain().bytes(), next.terrain().budget());
            gpu[cursor] = ratio(next.geometry().bytes(), next.geometry().budget());
            cursor = (cursor + 1) % CAPACITY; size = Math.min(CAPACITY, size + 1);
        }
        return true;
    }
    private static float ratio(long used, long budget) { return budget <= 0 ? 0 : (float) used / budget; }
    public void invalidate() { nextSample = 0; }
    public MonitorSnapshot snapshot() { return snapshot; }
    public Mode mode() { return mode; }
    public long samples() { return samples; }
    public int size() { return size; }
    WorkTrend.Rate workRate(int seconds){return trend==null?new WorkTrend.Rate(false,0,0,0,0):trend.rate(seconds);}
    private int at(int index) {
        if (index < 0 || index >= size) throw new IndexOutOfBoundsException(index);
        return (cursor - size + index + CAPACITY) % CAPACITY;
    }
    public long time(int index) { return times[at(index)]; }
    public float cpu(int index) { return cpu[at(index)]; }
    public float gpu(int index) { return gpu[at(index)]; }
    @Override public void close() { mode = Mode.OFF; snapshot = null; times = null; cpu = gpu = null;trend=null; size = cursor = 0; }
}
