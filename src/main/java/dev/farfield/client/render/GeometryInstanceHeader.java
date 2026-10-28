package dev.farfield.client.render;

/** Session-only decoding constants in the existing 32-bit instance format attribute. */
final class GeometryInstanceHeader {
    private static final boolean ENABLED = !"false".equalsIgnoreCase(System.getProperty("farfield.instanceGeometryHeader"));
    private static final int SINGLE_OPAQUE_TINT = 128;

    private GeometryInstanceHeader() {}

    static int encode(PackedGeometry.Part part) {
        int format = part.format();
        if (!ENABLED || format != PagedGeometryCodec.INLINE_TINT && format != PagedGeometryCodec.DICTIONARY)
            return format;
        // Both validated formats have a 16-byte header followed by two words per quad.
        // Keep the original shader path for any future part too large for the spare bits.
        long paletteWords = 4L + part.quadCount() * 2L;
        if (paletteWords > 0xffffffL) return format;
        if (format == PagedGeometryCodec.INLINE_TINT) {
            var bytes = part.readOnlyData();
            if (bytes.getInt(4) == 1) {
                int color = bytes.getInt((int) paletteWords * 4);
                if (color >>> 24 == 255) return format | SINGLE_OPAQUE_TINT | (color << 8);
            }
        }
        return format | ((int) paletteWords << 8);
    }
}
