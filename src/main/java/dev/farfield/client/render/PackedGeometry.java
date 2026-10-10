package dev.farfield.client.render;

import dev.farfield.lod.QuadMesh;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Compact GPU bytes saved with a verified hot terrain snapshot. Material IDs remain local. */
public final class PackedGeometry {
    public record Part(int quadCount, int bytes, boolean rectangle, boolean detailAttributes,
                       int layerMask, float centerX, float centerY, float centerZ, byte[] data) {
        public Part {
            int stride = rectangle ? 16 : detailAttributes ? 64 : 32;
            if (quadCount <= 0 || bytes <= 0 || (bytes & 63) != 0
                    || (long) quadCount * stride > bytes || bytes - (long) quadCount * stride >= 64
                    || rectangle && detailAttributes || (layerMask & ~3) != 0 || layerMask == 0
                    || !Float.isFinite(centerX) || !Float.isFinite(centerY) || !Float.isFinite(centerZ)
                    || data == null || data.length != bytes)
                throw new IllegalArgumentException("Invalid packed geometry part");
        }
        public int metadataOffset() { return rectangle ? 8 : 24; }
        public int stride() { return rectangle ? 16 : detailAttributes ? 64 : 32; }
    }

    /** token = local material ID << 3 | face; encoded layer is the original baked layer. */
    public record Material(int token, int layer) {
        public Material {
            if (token < 0 || token >= 65536 * 8 || layer < 0 || layer > 2)
                throw new IllegalArgumentException("Invalid packed material");
        }
    }

    private final List<Part> parts;
    private final List<Material> usedMaterials;
    private final long bytes;
    private final int quads, texturedQuads, detailQuads, cutoutQuads, translucentQuads;

    public PackedGeometry(List<Part> parts, List<Material> usedMaterials, int quads,
                          int texturedQuads, int detailQuads, int cutoutQuads, int translucentQuads) {
        this.parts = List.copyOf(parts);
        this.usedMaterials = List.copyOf(usedMaterials);
        this.bytes = this.parts.stream().mapToLong(Part::bytes).sum();
        this.quads = quads;
        this.texturedQuads = texturedQuads;
        this.detailQuads = detailQuads;
        this.cutoutQuads = cutoutQuads;
        this.translucentQuads = translucentQuads;
        if (quads < 0 || this.parts.stream().mapToLong(Part::quadCount).sum() != quads
                || texturedQuads < 0 || texturedQuads > quads || detailQuads < 0 || detailQuads > quads
                || cutoutQuads < 0 || translucentQuads < 0 || cutoutQuads + translucentQuads > quads)
            throw new IllegalArgumentException("Packed geometry counts do not match");
    }

    public static PackedGeometry pack(QuadMesh mesh) {
        int[] words = mesh.words();
        var plan = GeometryPlanCache.plan(words, GeometryMode.COMPACT);
        int[] order = plan.order();
        var parts = new ArrayList<Part>(plan.parts().size());
        for (var planned : plan.parts()) {
            byte[] bytes = new byte[planned.bytes()];
            ByteBuffer out = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
            int end = planned.sourceQuad() + planned.quadCount();
            for (int quad = planned.sourceQuad(); quad < end; quad++)
                GeometryEncoder.putCompact(out, words, order[quad], planned.rectangle(), mesh);
            int[] maskOrder = order;
            int layerMask = GeometryEncoder.layerMask(words, maskOrder, planned.sourceQuad(), planned.quadCount());
            float[] center = GeometryEncoder.partCenter(mesh, planned, order);
            parts.add(new Part(planned.quadCount(), planned.bytes(), planned.rectangle(),
                    planned.detailAttributes(), layerMask, center[0], center[1], center[2], bytes));
        }
        int textured = 0, detail = 0, cutout = 0, translucent = 0;
        Map<Integer,Integer> used = new HashMap<>();
        for (int i = 6; i < words.length; i += QuadMesh.WORDS_PER_QUAD) {
            int metadata = words[i], local = metadata & 65535, face = (metadata >>> 24) & 7;
            int layer = (metadata >>> 27) & 3;
            if (local != 0) { textured++; used.put((local << 3) | face, layer); }
            if ((metadata & QuadMesh.DETAIL_FLAG) != 0) detail++;
            if (layer == 1) cutout++;
            if (layer == 2) translucent++;
        }
        var materials = used.entrySet().stream().map(entry -> new Material(entry.getKey(), entry.getValue())).toList();
        return new PackedGeometry(parts, materials, mesh.quadCount(), textured, detail, cutout, translucent);
    }

    public List<Part> parts() { return parts; }
    public List<Material> usedMaterials() { return usedMaterials; }
    public long bytes() { return bytes; }
    public int quads() { return quads; }
    public int texturedQuads() { return texturedQuads; }
    public int detailQuads() { return detailQuads; }
    public int cutoutQuads() { return cutoutQuads; }
    public int translucentQuads() { return translucentQuads; }
}
