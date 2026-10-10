package dev.farfield.lod;

import java.util.Objects;

/**
 * Immutable 32-byte quad records; vertices retain their supplied winding.
 * Normal words 0..5 contain x0,y0,z0,...,z3 as twelve unsigned shorts in 1/16 blocks.
 * DETAIL uses signed-short base x/y in word 0 and base z in word 1; words 2..5
 * contain x/y/z in ten bits each, decoded as base + component/512 - 0.5.
 * Word 6 is material16 | light8<<16 | face3<<24 | layer2<<27 | DETAIL<<29.
 * Word 7 is shaded legacy/native ARGB, or unshaded normal-material tint ARGB.
 * All positions are relative to (chunkX*16, minY, chunkZ*16), independent of cell size.
 */
public final class QuadMesh {
    public static final int WORDS_PER_QUAD = 8;
    public static final int BYTES_PER_QUAD = 32;
    public static final int DETAIL_FLAG = 1 << 29;
    public static final int COARSE_LIGHT_FLAG = 1 << 30;
    public static final int MAX_QUADS = 16_777_212 / 6;
    /** Matches the classic-alpha part cap; smaller meshes gain nothing from spatial ordering. */
    public static final int TRANSLUCENT_SORT_THRESHOLD = 512;
    public static final float MAX_NORMAL_COORDINATE = 65535 / 16f;
    private static final int[] TRIANGLE_CORNERS = {0, 1, 2, 0, 2, 3};
    private static final QuadMesh EMPTY = new QuadMesh(new int[0], 0);
    private final int[] words;
    private final int quadCount;
    private final Bounds bounds;
    private final long contentHash;
    private final String[] materialKeys;
    /** Four ARGB colors and four packed light bytes, per quad when present. */
    public static final int CORNER_WORDS = 5;
    private final int[] cornerAttributes;

    public QuadMesh(int[] words, int quadCount) { this(words, quadCount, new String[]{""}); }
    public QuadMesh(int[] words, int quadCount, String[] materialKeys) {
        this(words, quadCount, materialKeys, new int[0]);
    }
    public QuadMesh(int[] words, int quadCount, String[] materialKeys, int[] cornerAttributes) {
        this(words, quadCount, materialKeys, cornerAttributes, false, null, 0);
    }
    private QuadMesh(int[] words, int quadCount, String[] materialKeys, int[] cornerAttributes, boolean ownsArrays) {
        this(words,quadCount,materialKeys,cornerAttributes,ownsArrays,null,0);
    }
    private QuadMesh(int[] words, int quadCount, String[] materialKeys, int[] cornerAttributes,
                     boolean ownsArrays, Bounds cachedBounds, long cachedHash) {
        Objects.requireNonNull(words, "words");
        if (quadCount < 0 || quadCount > MAX_QUADS || (long) quadCount * WORDS_PER_QUAD != words.length)
            throw new IllegalArgumentException("Quad mesh requires eight words per quad within its size limit");
        this.words = ownsArrays ? words : words.clone();
        this.quadCount = quadCount;
        this.materialKeys = VoxelTile.checkedMaterialKeys(materialKeys);
        Objects.requireNonNull(cornerAttributes, "cornerAttributes");
        if (cornerAttributes.length != 0 && cornerAttributes.length != quadCount * CORNER_WORDS)
            throw new IllegalArgumentException("Corner attributes require five words per quad");
        this.cornerAttributes = ownsArrays ? cornerAttributes : cornerAttributes.clone();
        this.bounds = cachedBounds == null ? validateAndMeasure(this.words, this.materialKeys.length,this.cornerAttributes.length!=0) : cachedBounds;
        this.contentHash = cachedBounds == null ? hashWords(this.words, this.materialKeys, this.cornerAttributes) : cachedHash;
    }

    /** The snapshot checksum covers these arrays and the saved validation result. */
    public static QuadMesh fromVerifiedSnapshot(int[] words, int quadCount, String[] materialKeys,
                                                int[] cornerAttributes, Bounds bounds, long contentHash) {
        return new QuadMesh(words,quadCount,materialKeys,cornerAttributes,true,Objects.requireNonNull(bounds),contentHash);
    }

    public static QuadMesh empty() { return EMPTY; }
    public int[] words() { return words.clone(); }
    int wordAt(int index) { return words[index]; }
    int materialKeyCount() { return materialKeys.length; }
    String materialKeyAt(int index) { return materialKeys[index]; }
    public String[] materialKeys() { return materialKeys.clone(); }
    /** Packed per-corner color/light words for persistent premeshed caches. */
    public int[] cornerAttributes() { return cornerAttributes.clone(); }
    public int quadCount() { return quadCount; }
    public int vertexCount() { return quadCount * 6; }
    public int byteSize() { return quadCount * BYTES_PER_QUAD + cornerAttributes.length * Integer.BYTES; }
    public boolean hasCornerAttributes() { return cornerAttributes.length != 0; }
    public int cornerColor(int quad, int corner) {
        if (corner < 0 || corner > 3) throw new IndexOutOfBoundsException("Corner outside quad");
        offset(quad);
        return cornerAttributes.length == 0 || !isDetail(quad) ? color(quad) : cornerAttributes[quad * CORNER_WORDS + corner];
    }
    public int cornerLight(int quad, int corner) {
        if (corner < 0 || corner > 3) throw new IndexOutOfBoundsException("Corner outside quad");
        offset(quad);
        return cornerAttributes.length == 0 || !hasCornerLights(quad) ? light(quad)
                : (cornerAttributes[quad * CORNER_WORDS + 4] >>> (corner * 8)) & 255;
    }
    public void copyCornerAttributes(int quad, int[] target, int targetQuad) {
        int packed = 0;
        for (int corner = 0; corner < 4; corner++) {
            target[targetQuad * CORNER_WORDS + corner] = cornerColor(quad, corner);
            packed |= cornerLight(quad, corner) << (corner * 8);
        }
        target[targetQuad * CORNER_WORDS + 4] = packed;
    }
    public Bounds bounds() { return bounds; }
    public long contentHash() { return contentHash; }
    public int materialId(int quad) { return words[offset(quad) + 6] & 65535; }
    public int light(int quad) { return (words[offset(quad) + 6] >>> 16) & 255; }
    public int face(int quad) { return (words[offset(quad) + 6] >>> 24) & 7; }
    public int layer(int quad) { return (words[offset(quad) + 6] >>> 27) & 3; }
    public boolean isDetail(int quad) { return (words[offset(quad) + 6] & DETAIL_FLAG) != 0; }
    public boolean hasCornerLights(int quad) { return (words[offset(quad) + 6] & (DETAIL_FLAG|COARSE_LIGHT_FLAG)) != 0; }
    public int color(int quad) { return words[offset(quad) + 7]; }

    /**
     * Keeps large transparent runs spatially local before fixed-size draw parts
     * are planned. This is a stable counting sort over 4³ Morton cells, performed
     * once on the mesh worker. It does not add quads or require per-frame uploads;
     * format boundaries can still affect the exact number of draw parts.
     */
    public QuadMesh spatiallyOrderTranslucent() {
        int translucent = 0;
        for (int quad = 0; quad < quadCount; quad++) if (layer(quad) == 2) translucent++;
        if (translucent <= TRANSLUCENT_SORT_THRESHOLD) return this;
        int[] buckets = new int[quadCount], counts = new int[128];
        int opaque = 0;
        int previousBucket = -1;
        boolean ordered = true;
        for (int quad = 0; quad < quadCount; quad++) {
            if (layer(quad) != 2) {
                buckets[quad] = -1; opaque++;
                ordered &= previousBucket == -1;
                continue;
            }
            float x = 0, y = 0, z = 0;
            for (int corner = 0; corner < 4; corner++) {
                x += position(quad, corner, 0); y += position(quad, corner, 1); z += position(quad, corner, 2);
            }
            int bx = spatialBucket(x * .25f, bounds.minX(), bounds.maxX());
            int by = spatialBucket(y * .25f, bounds.minY(), bounds.maxY());
            int bz = spatialBucket(z * .25f, bounds.minZ(), bounds.maxZ());
            int morton = (bx & 1) | (by & 1) << 1 | (bz & 1) << 2
                    | (bx & 2) << 2 | (by & 2) << 3 | (bz & 2) << 4;
            int bucket = (isDetail(quad) ? 64 : 0) | morton;
            buckets[quad] = bucket; counts[bucket]++;
            ordered &= bucket >= previousBucket;
            previousBucket = bucket;
        }
        if (ordered) return this;
        int[] next = new int[counts.length];
        int cursor = opaque;
        for (int bucket = 0; bucket < counts.length; bucket++) { next[bucket] = cursor; cursor += counts[bucket]; }
        int[] orderedWords = new int[words.length];
        int[] orderedAttributes = cornerAttributes.length == 0 ? new int[0] : new int[cornerAttributes.length];
        int nonTransparent = 0;
        for (int quad = 0; quad < quadCount; quad++) {
            int bucket = buckets[quad];
            int target = bucket < 0 ? nonTransparent++ : next[bucket]++;
            System.arraycopy(words, quad * WORDS_PER_QUAD, orderedWords, target * WORDS_PER_QUAD, WORDS_PER_QUAD);
            if (orderedAttributes.length != 0)
                System.arraycopy(cornerAttributes, quad * CORNER_WORDS, orderedAttributes, target * CORNER_WORDS, CORNER_WORDS);
        }
        return new QuadMesh(orderedWords, quadCount, materialKeys, orderedAttributes, true);
    }

    private static int spatialBucket(float value, float min, float max) {
        return max <= min ? 0 : Math.clamp((int) ((value - min) * 4.0f / (max - min)), 0, 3);
    }

    /** Reads exactly the quantized coordinate which either GPU mode must render. */
    public float position(int quad, int corner, int axis) {
        if (corner < 0 || corner > 3 || axis < 0 || axis > 2) throw new IndexOutOfBoundsException("Invalid quad corner/axis");
        return coordinate(words, offset(quad), corner, axis);
    }
    private int offset(int quad) {
        if (quad < 0 || quad >= quadCount) throw new IndexOutOfBoundsException("Quad outside mesh");
        return quad * WORDS_PER_QUAD;
    }

    /** quadIndex is a quad index, not a word offset. Failure leaves the target unchanged. */
    public static void writeQuad(int[] words, int quadIndex, float[] positions12,
                                 int material, int light, int face, int layer, int argb, boolean detail) {
        Objects.requireNonNull(words, "words");
        Objects.requireNonNull(positions12, "positions12");
        if (quadIndex < 0 || (long) quadIndex * WORDS_PER_QUAD + WORDS_PER_QUAD > words.length
                || positions12.length != 12 || material < 0 || material > 65535
                || light < 0 || light > 255 || face < 0 || face > 5 || layer < 0 || layer > 2)
            throw new IllegalArgumentException("Invalid quad target, positions or metadata");
        // Two bounded passes avoid allocating a temporary record for each face.
        int bx = 0, by = 0, bz = 0;
        if (detail) {
            bx = detailBase(positions12, 0); by = detailBase(positions12, 1); bz = detailBase(positions12, 2);
            for (int corner = 0; corner < 4; corner++) {
                detailComponent(positions12[corner * 3], bx);
                detailComponent(positions12[corner * 3 + 1], by);
                detailComponent(positions12[corner * 3 + 2], bz);
            }
        } else for (float coordinate : positions12) normalComponent(coordinate);
        int offset = quadIndex * WORDS_PER_QUAD;
        if (detail) {
            words[offset] = (bx & 65535) | (by << 16);
            words[offset + 1] = bz & 65535;
            for (int corner = 0; corner < 4; corner++) words[offset + 2 + corner] = detailComponent(positions12[corner * 3], bx)
                    | detailComponent(positions12[corner * 3 + 1], by) << 10
                    | detailComponent(positions12[corner * 3 + 2], bz) << 20;
        } else {
            for (int pair = 0; pair < 6; pair++) words[offset + pair] = normalComponent(positions12[pair * 2])
                    | normalComponent(positions12[pair * 2 + 1]) << 16;
        }
        words[offset + 6] = material | light << 16 | face << 24 | layer << 27 | (detail ? DETAIL_FLAG : 0);
        words[offset + 7] = argb;
    }

    private static int normalComponent(float value) {
        if (!Float.isFinite(value) || value < 0 || value > MAX_NORMAL_COORDINATE)
            throw new IllegalArgumentException("Normal coordinate outside unsigned 1/16-block range: " + value);
        return Math.round(value * 16);
    }
    private static int detailBase(float[] positions, int axis) {
        double min = Double.POSITIVE_INFINITY, max = Double.NEGATIVE_INFINITY;
        for (int corner = 0; corner < 4; corner++) {
            float value = positions[corner * 3 + axis];
            if (!Float.isFinite(value)) throw new IllegalArgumentException("Nonfinite detail coordinate");
            min = Math.min(min, value); max = Math.max(max, value);
        }
        double base = Math.floor((min + max) / 2);
        if (base < Short.MIN_VALUE || base > Short.MAX_VALUE) throw new IllegalArgumentException("Detail base exceeds signed-short range");
        return (int) base;
    }
    private static int detailComponent(float position, int base) {
        long quantized = Math.round(((double) position - base + 0.5) * 512);
        if (quantized < 0 || quantized > 1023) throw new IllegalArgumentException("Detail quad exceeds its local ten-bit coordinate range");
        return (int) quantized;
    }
    private static float coordinate(int[] words, int offset, int corner, int axis) {
        if ((words[offset + 6] & DETAIL_FLAG) != 0) {
            int base = switch (axis) {
                case 0 -> (short) words[offset];
                case 1 -> (short) (words[offset] >>> 16);
                default -> (short) words[offset + 1];
            };
            return base + ((words[offset + 2 + corner] >>> (axis * 10)) & 1023) / 512f - 0.5f;
        }
        int component = corner * 3 + axis;
        return ((words[offset + component / 2] >>> ((component & 1) * 16)) & 65535) / 16f;
    }

    /** Diagnostic expansion preserves supplied winding, color and quantized positions. */
    public LodMesh expand() {
        int vertices = vertexCount();
        float[] positions = new float[vertices * 3];
        int[] colors = new int[vertices];
        int vertex = 0;
        for (int quad = 0; quad < quadCount; quad++) {
            int offset = quad * WORDS_PER_QUAD;
            for (int corner : TRIANGLE_CORNERS) {
                for (int axis = 0; axis < 3; axis++) positions[vertex * 3 + axis] = coordinate(words, offset, corner, axis);
                colors[vertex++] = cornerColor(quad, corner);
            }
        }
        return new LodMesh(positions, colors, vertices);
    }

    private static Bounds validateAndMeasure(int[] words, int materialCount, boolean hasAttributes) {
        if (words.length == 0) return new Bounds(0, 0, 0, 0, 0, 0);
        float minX = Float.POSITIVE_INFINITY, minY = minX, minZ = minX;
        float maxX = Float.NEGATIVE_INFINITY, maxY = maxX, maxZ = maxX;
        for (int offset = 0; offset < words.length; offset += WORDS_PER_QUAD) {
            int metadata = words[offset + 6];
            if ((metadata & 0x80000000) != 0 || ((metadata >>> 24) & 7) >= 6
                    || (metadata & (DETAIL_FLAG|COARSE_LIGHT_FLAG)) == (DETAIL_FLAG|COARSE_LIGHT_FLAG)
                    || (metadata & COARSE_LIGHT_FLAG) != 0 && !hasAttributes
                    || (metadata & 65535) >= materialCount || ((metadata >>> 27) & 3) > 2)
                throw new IllegalArgumentException("Malformed quad metadata at word " + offset);
            if ((metadata & DETAIL_FLAG) != 0) {
                if ((words[offset + 1] & 0xffff0000) != 0) throw new IllegalArgumentException("Reserved detail base bits are nonzero");
                for (int i = 2; i < 6; i++) if ((words[offset + i] & 0xc0000000) != 0)
                    throw new IllegalArgumentException("Reserved detail corner bits are nonzero");
            }
            for (int corner = 0; corner < 4; corner++) {
                float x = coordinate(words, offset, corner, 0), y = coordinate(words, offset, corner, 1), z = coordinate(words, offset, corner, 2);
                minX = Math.min(minX, x); minY = Math.min(minY, y); minZ = Math.min(minZ, z);
                maxX = Math.max(maxX, x); maxY = Math.max(maxY, y); maxZ = Math.max(maxZ, z);
            }
        }
        return new Bounds(minX, minY, minZ, maxX, maxY, maxZ);
    }
    private static long hashWords(int[] words, String[] keys, int[] attributes) {
        long hash = 0xcbf29ce484222325L ^ words.length;
        for (int word : words) hash = (hash ^ Integer.toUnsignedLong(word)) * 0x100000001b3L;
        for (int quad = 0; quad < words.length / WORDS_PER_QUAD; quad++) {
            int base = quad * WORDS_PER_QUAD;
            if ((words[base + 6] & (DETAIL_FLAG|COARSE_LIGHT_FLAG)) == 0) continue;
            for (int corner = 0; corner < 4; corner++) {
                int color = attributes.length == 0 ? words[base + 7] : attributes[quad * CORNER_WORDS + corner];
                hash = (hash ^ Integer.toUnsignedLong(color)) * 0x100000001b3L;
            }
            int light = (words[base + 6] >>> 16) & 255;
            int lights = attributes.length == 0 ? light * 0x01010101 : attributes[quad * CORNER_WORDS + 4];
            hash = (hash ^ Integer.toUnsignedLong(lights)) * 0x100000001b3L;
        }
        for (String key : keys) {
            hash = (hash ^ key.length()) * 0x100000001b3L;
            for (int i = 0; i < key.length(); i++) hash = (hash ^ key.charAt(i)) * 0x100000001b3L;
        }
        hash = (hash ^ (hash >>> 33)) * 0xff51afd7ed558ccdL;
        hash = (hash ^ (hash >>> 33)) * 0xc4ceb9fe1a85ec53L;
        return hash ^ (hash >>> 33);
    }
    /** Bounds include all four actual corners, including native insets and model overhangs. */
    public record Bounds(float minX, float minY, float minZ, float maxX, float maxY, float maxZ) {
        public Bounds {
            if (!Float.isFinite(minX) || !Float.isFinite(minY) || !Float.isFinite(minZ)
                    || !Float.isFinite(maxX) || !Float.isFinite(maxY) || !Float.isFinite(maxZ)
                    || minX > maxX || minY > maxY || minZ > maxZ) throw new IllegalArgumentException("Bounds must be finite and ordered");
        }
    }
}
