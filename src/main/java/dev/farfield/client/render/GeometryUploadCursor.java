package dev.farfield.client.render;

import dev.farfield.lod.hierarchy.LodNodeKey;
import java.util.List;

/** One-shot traversal of worker-ranked plans. Ordinary publications cannot starve the tail. */
final class GeometryUploadCursor {
    private List<LodNodeKey> current, latest;
    private int offset;

    void update(List<LodNodeKey> order, boolean reset) {
        if (!reset && latest == order) return;
        latest = order;
        if (reset || current == null) { current = order; offset = 0; }
    }

    LodNodeKey next() {
        if (current == null) return null;
        if (offset == current.size()) {
            current = current == latest ? null : latest;
            offset = 0;
            if (current == null || current.isEmpty()) { current = null; return null; }
        }
        return current.get(offset++);
    }

    boolean pending() { return current != null && (offset < current.size() || current != latest && !latest.isEmpty()); }
    void clear() { current = latest = null; offset = 0; }
}
