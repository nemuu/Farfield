package dev.farfield.client.render;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import dev.farfield.lod.QuadMesh;

/** Lossless 16/32-byte GPU packing and the expanded reference decoder. Matches lod_compact.vsh. */
final class GeometryEncoder {
    private static final int MAX_TRANSLUCENT_PART_QUADS = QuadMesh.TRANSLUCENT_SORT_THRESHOLD;
    private static final int[] TRIANGLES = {0, 1, 2, 0, 2, 3};
    static final int RECTANGLE_FLAG = 1 << 31;
    static final int DETAIL_ATTRIBUTES_FLAG = 1 << 30;
    private static final int[][] CORNER_BITS = {
            {0, 4, 6, 2}, {4, 0, 2, 6}, {4, 0, 1, 5},
            {0, 4, 5, 1}, {1, 0, 2, 3}, {0, 1, 3, 2}
    };
    private GeometryEncoder() {}

    /** A homogeneous range allows vertex indexing without an extra per-quad address table. */
    record PackedPart(int sourceQuad, int quadCount, int bytes, boolean rectangle, boolean detailAttributes, int format) {
        PackedPart(int sourceQuad,int quadCount,int bytes,boolean rectangle,boolean detailAttributes) {
            this(sourceQuad,quadCount,bytes,rectangle,detailAttributes,rectangle?1:detailAttributes?3:0);
        }
    }

    /** GPU-only order. Opaque/cutout quads may be regrouped; translucent quads keep their spatial order. */
    record GroupedPlan(int[] order, List<PackedPart> parts) {}

    static GroupedPlan groupedPlan(int[] words, GeometryMode mode) {
        return groupedPlan(words, mode, mode.pageBytes);
    }

    static GroupedPlan groupedPlan(int[] words, GeometryMode mode, int pageBytes) {
        if (mode != GeometryMode.COMPACT) return new GroupedPlan(null, plan(words, mode));
        if (pageBytes < mode.pageBytes || (pageBytes & (pageBytes - 1)) != 0)
            throw new IllegalArgumentException("Compact geometry page must be a power of two above the portable minimum");
        if (words.length % QuadMesh.WORDS_PER_QUAD != 0) throw new IllegalArgumentException("Incomplete quad records");
        int count = words.length / QuadMesh.WORDS_PER_QUAD;
        int[] order = new int[count];
        byte[] encoding = new byte[count];
        int[] opaqueCounts = new int[3];
        for (int quad = 0; quad < count; quad++) {
            int metadata = words[quad * QuadMesh.WORDS_PER_QUAD + 6];
            boolean detail = (metadata & (QuadMesh.DETAIL_FLAG | QuadMesh.COARSE_LIGHT_FLAG)) != 0;
            encoding[quad] = (byte) (detail ? 2 : rectangleBits(words, quad) >= 0 ? 0 : 1);
            if (((metadata >>> 27) & 3) != 2) opaqueCounts[encoding[quad]]++;
        }
        int[] next = {0, opaqueCounts[0], opaqueCounts[0] + opaqueCounts[1]};
        int transparent = next[2] + opaqueCounts[2];
        for (int quad = 0; quad < count; quad++) {
            int layer = (words[quad * QuadMesh.WORDS_PER_QUAD + 6] >>> 27) & 3;
            order[layer == 2 ? transparent++ : next[encoding[quad]]++] = quad;
        }
        List<PackedPart> parts = new ArrayList<>();
        for (int start = 0; start < count;) {
            int quad = order[start];
            int kind = encoding[quad];
            boolean translucent = ((words[quad * QuadMesh.WORDS_PER_QUAD + 6] >>> 27) & 3) == 2;
            int stride = kind == 0 ? 16 : kind == 1 ? 32 : 64;
            int limit = Math.min(count, start + pageBytes / stride);
            if (translucent) limit = Math.min(limit, start + MAX_TRANSLUCENT_PART_QUADS);
            int end = start + 1;
            while (end < limit && encoding[order[end]] == kind
                    && (((words[order[end] * QuadMesh.WORDS_PER_QUAD + 6] >>> 27) & 3) == 2) == translucent) end++;
            int bytes = Math.addExact((end - start) * stride, 63) & ~63;
            parts.add(new PackedPart(start, end - start, bytes, kind == 0, kind == 2));
            start = end;
        }
        return new GroupedPlan(order, List.copyOf(parts));
    }

    static List<PackedPart> plan(int[] words, GeometryMode mode) {
        if (words.length % 8 != 0) throw new IllegalArgumentException("Incomplete quad records");
        List<PackedPart> result = new ArrayList<>();
        int count = words.length / 8;
        for (int start = 0; start < count;) {
            boolean rectangle = mode == GeometryMode.COMPACT && rectangleBits(words, start) >= 0;
            boolean detail = mode == GeometryMode.COMPACT
                    && (words[start * 8 + 6] & (QuadMesh.DETAIL_FLAG|QuadMesh.COARSE_LIGHT_FLAG)) != 0;
            boolean translucent = ((words[start * 8 + 6] >>> 27) & 3) == 2;
            int stride = mode == GeometryMode.EXPANDED ? 192 : rectangle ? 16 : detail ? 64 : 32;
            int limit = Math.min(count, start + mode.pageBytes / stride);
            if (translucent) limit=Math.min(limit,start+MAX_TRANSLUCENT_PART_QUADS);
            int end = start + 1;
            while (end < limit && (mode != GeometryMode.COMPACT
                    || ((rectangleBits(words, end) >= 0) == rectangle
                    && ((words[end * 8 + 6] & (QuadMesh.DETAIL_FLAG|QuadMesh.COARSE_LIGHT_FLAG)) != 0) == detail))
                    && (((words[end * 8 + 6] >>> 27) & 3) == 2) == translucent) end++;
            // Every arena start remains aligned for 16/32/64-byte records.
            int bytes = Math.addExact((end - start) * stride, 63) & ~63;
            result.add(new PackedPart(start, end - start, bytes, rectangle, detail));
            start = end;
        }
        return List.copyOf(result);
    }

    /** Local center of a bounded part, used for camera-depth sorting in classic alpha blending. */
    static float[] partCenter(QuadMesh mesh,PackedPart part){
        return partCenter(mesh, part, null);
    }
    static float[] partCenter(QuadMesh mesh, PackedPart part, int[] order) {
        float[] min={Float.POSITIVE_INFINITY,Float.POSITIVE_INFINITY,Float.POSITIVE_INFINITY};
        float[] max={Float.NEGATIVE_INFINITY,Float.NEGATIVE_INFINITY,Float.NEGATIVE_INFINITY};
        for(int quad=part.sourceQuad();quad<part.sourceQuad()+part.quadCount();quad++)
            for(int corner=0;corner<4;corner++)for(int axis=0;axis<3;axis++){
                float value=mesh.position(order == null ? quad : order[quad],corner,axis);
                min[axis]=Math.min(min[axis],value);max[axis]=Math.max(max[axis],value);
            }
        return new float[]{(min[0]+max[0])*.5f,(min[1]+max[1])*.5f,(min[2]+max[2])*.5f};
    }

    static long encodedBytes(int[] words, GeometryMode mode) {
        return plan(words, mode).stream().mapToLong(PackedPart::bytes).sum();
    }

    /** Opaque/cutout and translucent coverage in one already-remapped part. */
    static int layerMask(int[] words, int sourceQuad, int quadCount) {
        return layerMask(words, null, sourceQuad, quadCount);
    }
    static int layerMask(int[] words, int[] order, int sourceQuad, int quadCount) {
        int mask = 0;
        for (int quad = sourceQuad; quad < sourceQuad + quadCount; quad++) {
            int source = order == null ? quad : order[quad];
            int layer = (words[source * QuadMesh.WORDS_PER_QUAD + 6] >>> 27) & 3;
            if (layer > 2) throw new IllegalArgumentException("Invalid geometry render layer");
            mask |= layer == 2 ? 2 : 1;
        }
        return mask;
    }

    static void putCompact(ByteBuffer out, int[] words, int quad, boolean rectangle) {
        putCompact(out, words, quad, rectangle, null);
    }
    static void putCompact(ByteBuffer out, int[] words, int quad, boolean rectangle, QuadMesh mesh) {
        int base = quad * 8;
        if (rectangle) {
            long geometry = rectangleBits(words, quad);
            if (geometry < 0) throw new IllegalArgumentException("Quad cannot be losslessly packed as a rectangle");
            out.putInt((int) geometry).putInt((int) (geometry >>> 32));
            out.putInt(words[base + 6]).putInt(words[base + 7]);
        } else {
            for (int word = 0; word < 8; word++) out.putInt(words[base + word]);
            if ((words[base + 6] & (QuadMesh.DETAIL_FLAG|QuadMesh.COARSE_LIGHT_FLAG)) != 0) {
                int lights = 0;
                for (int corner = 0; corner < 4; corner++) {
                    out.putInt(mesh == null ? words[base + 7] : mesh.cornerColor(quad, corner));
                    int light = mesh == null ? (words[base + 6] >>> 16) & 255 : mesh.cornerLight(quad, corner);
                    lights |= light << (corner * 8);
                }
                out.putInt(lights).putInt(0).putInt(0).putInt(0);
            }
        }
    }

    /**
     * Five ten-bit values (minimum XYZ, extents on the face axes), followed by a
     * shared power-of-two scale in 1/16-block units. Compression is exact or rejected;
     * DETAIL, nonrectangular and noncanonical records retain the full 32-byte format.
     */
    static long rectangleBits(int[] words, int quad) {
        return rectangleBits(words,quad,false);
    }
    static long rectangleBits(int[] words, int quad, boolean allowCornerLight) {
        int base = quad * 8, metadata = words[base + 6];
        if ((metadata & (QuadMesh.DETAIL_FLAG|(allowCornerLight?0:QuadMesh.COARSE_LIGHT_FLAG))) != 0) return -1;
        int face = (metadata >>> 24) & 7;
        if (face > 5) return -1;
        int minX = 65535, minY = 65535, minZ = 65535, maxX = 0, maxY = 0, maxZ = 0;
        for (int corner = 0; corner < 4; corner++) {
            int x = normalFixed(words, base, corner, 0), y = normalFixed(words, base, corner, 1), z = normalFixed(words, base, corner, 2);
            minX = Math.min(minX, x); maxX = Math.max(maxX, x);
            minY = Math.min(minY, y); maxY = Math.max(maxY, y);
            minZ = Math.min(minZ, z); maxZ = Math.max(maxZ, z);
        }
        int dx = maxX - minX, dy = maxY - minY, dz = maxZ - minZ;
        int axis = face / 2;
        if ((axis == 0 ? dx : axis == 1 ? dy : dz) != 0) return -1;
        int u = axis == 0 ? dy : axis == 1 ? dz : dx;
        int v = axis == 0 ? dz : axis == 1 ? dx : dy;
        if (u == 0 || v == 0) return -1;
        for (int corner = 0; corner < 4; corner++) {
            int bits = CORNER_BITS[face][corner];
            if (normalFixed(words, base, corner, 0) != minX + ((bits & 1) != 0 ? dx : 0)
                    || normalFixed(words, base, corner, 1) != minY + ((bits & 2) != 0 ? dy : 0)
                    || normalFixed(words, base, corner, 2) != minZ + ((bits & 4) != 0 ? dz : 0)) return -1;
        }
        int max = Math.max(Math.max(Math.max(minX, minY), minZ), Math.max(u, v));
        int shift = max <= 1023 ? 0 : Integer.SIZE - Integer.numberOfLeadingZeros(max) - 10;
        if (((minX | minY | minZ | u | v) & ((1 << shift) - 1)) != 0) return -1;
        return (long) (minX >>> shift) | (long) (minY >>> shift) << 10 | (long) (minZ >>> shift) << 20
                | (long) (u >>> shift) << 30 | (long) (v >>> shift) << 40 | (long) shift << 50;
    }

    private static int normalFixed(int[] words, int base, int corner, int axis) {
        int component = corner * 3 + axis;
        return (words[base + component / 2] >>> ((component & 1) * 16)) & 65535;
    }

    static float rectanglePosition(long geometry, int face, int corner, int axis) {
        int min = (int) ((geometry >>> (axis * 10)) & 1023);
        int normal = face / 2, uAxis = (normal + 1) % 3, vAxis = (normal + 2) % 3;
        int extent = axis == uAxis ? (int) ((geometry >>> 30) & 1023)
                : axis == vAxis ? (int) ((geometry >>> 40) & 1023) : 0;
        int bit = CORNER_BITS[face][corner] >>> axis & 1;
        return (min + bit * extent) * (1 << (int) (geometry >>> 50)) / 16f;
    }

    static void putExpanded(ByteBuffer out, int[] words, int quad) {
        putExpanded(out, words, quad, null);
    }
    static void putExpanded(ByteBuffer out, int[] words, int quad, QuadMesh mesh) {
        int start = quad * 8;
        int metadata = words[start + 6], argb = words[start + 7];
        for (int corner : TRIANGLES) {
            int color = mesh == null ? argb : mesh.cornerColor(quad, corner);
            int light = mesh == null ? (metadata >>> 16) & 255 : mesh.cornerLight(quad, corner);
            for (int coordinate = 0; coordinate < 3; coordinate++) {
                out.putFloat(position(words, quad, corner, coordinate));
            }
            out.put((byte)(color >>> 16)).put((byte)(color >>> 8)).put((byte)color).put((byte)(color >>> 24));
            // Corner is explicit: expanded vertices need not infer it from an
            // arena address, and DETAIL UVs use the original quad's ordering.
            out.putInt(metadata).putInt(color).putInt(corner).putInt(light);
        }
    }

    static float position(int[] words, int quad, int corner, int axis) {
        int start = quad * 8;
        if ((words[start + 6] & (1 << 29)) != 0) {
            int base = switch (axis) {
                case 0 -> (short) words[start];
                case 1 -> (short) (words[start] >>> 16);
                case 2 -> (short) words[start + 1];
                default -> throw new IllegalArgumentException("Invalid coordinate axis");
            };
            int fixed = (words[start + 2 + corner] >>> (axis * 10)) & 1023;
            return base + fixed / 512.0f - .5f;
        }
        int coordinate = corner * 3 + axis;
        int fixed = (words[start + coordinate / 2] >>> ((coordinate & 1) * 16)) & 65535;
        return fixed / 16.0f;
    }
}
