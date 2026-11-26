package dev.farfield.server;

import it.unimi.dsi.fastutil.longs.LongLinkedOpenHashSet;
import it.unimi.dsi.fastutil.longs.LongSet;
import java.util.*;
import net.minecraft.world.level.ChunkPos;

/** Complete small neighborhoods first: a single isolated column cannot produce remote facts. */
final class ColumnOrder {
    private ColumnOrder() {}

    static List<Long> around(int x, int z, int radius, int nativeRadius, float yaw) {
        if (radius < 1 || radius > StreamRadius.MAX + 1) throw new IllegalArgumentException("Invalid radius");
        double angle = Math.toRadians(Float.isFinite(yaw) ? yaw : 0);
        double forwardX = -Math.sin(angle), forwardZ = Math.cos(angle);
        int distance = Math.min(radius - 1, Math.max(1, nativeRadius + 3));
        // A square-ring point keeps the whole first halo outside the native square when space permits.
        double scale = distance / Math.max(Math.abs(forwardX), Math.abs(forwardZ));
        int firstX = (int) Math.round(forwardX * scale), firstZ = (int) Math.round(forwardZ * scale);
        var result = new LongLinkedOpenHashSet();
        addHalo(result, x, z, radius, firstX, firstZ);
        var centers = new ArrayList<int[]>();
        for (int dz = -radius; dz <= radius; dz += 3)
            for (int dx = -radius; dx <= radius; dx += 3) centers.add(new int[]{dx + 1, dz + 1});
        centers.sort(Comparator.<int[]>comparingLong(c -> (long)c[0]*c[0] + (long)c[1]*c[1])
                .thenComparingDouble(c -> -(c[0]*forwardX + c[1]*forwardZ)));
        for (var center : centers) addHalo(result, x, z, radius, center[0], center[1]);
        return List.copyOf(result);
    }

    private static void addHalo(LongSet result, int x, int z, int radius, int cx, int cz) {
        add(result, x, z, radius, cx, cz);
        for (int dz = -1; dz <= 1; dz++) for (int dx = -1; dx <= 1; dx++)
            add(result, x, z, radius, cx + dx, cz + dz);
    }

    private static void add(LongSet result, int x, int z, int radius, int dx, int dz) {
        if (Math.abs(dx) <= radius && Math.abs(dz) <= radius) result.add(ChunkPos.pack(x + dx, z + dz));
    }

    /** The columns of {@code order} within {@code halfAngle} degrees of the facing, or within {@code near} chunks. */
    static List<Long> inView(List<Long> order, int x, int z, float yaw, double halfAngle, int near) {
        double angle = Math.toRadians(Float.isFinite(yaw) ? yaw : 0);
        double forwardX = -Math.sin(angle), forwardZ = Math.cos(angle), cos = Math.cos(Math.toRadians(halfAngle));
        var result = new ArrayList<Long>(order.size());
        for (long key : order) {
            int dx = ChunkPos.getX(key) - x, dz = ChunkPos.getZ(key) - z;
            double length = Math.sqrt((double) dx * dx + (double) dz * dz);
            if (Math.max(Math.abs(dx), Math.abs(dz)) <= near || length > 0 && (dx * forwardX + dz * forwardZ) / length >= cos) result.add(key);
        }
        return List.copyOf(result);
    }

    static int direction(float yaw) {
        return Float.isFinite(yaw) ? Math.floorMod((int)Math.floor((yaw + 22.5) / 45), 8) : 0;
    }
}
