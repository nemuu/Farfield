package dev.farfield.client.render;

/** Session-only decoding constants in the existing 32-bit instance format attribute. */
final class GeometryInstanceHeader {
    static final boolean ENABLED = !"false".equalsIgnoreCase(System.getProperty("farfield.instanceGeometryHeader"));
    private static final int SINGLE_OPAQUE_TINT = 128;

    private GeometryInstanceHeader() {}

    private static int encodeDirect8bFormat(int baseFormat, int quadCount, int tintCount, int exponent) {
        if (!ENABLED) return baseFormat;
        long tintWords = quadCount * 2L + 1L;
        if (tintWords > 0xfffffL) return baseFormat;
        return baseFormat
                | (tintCount == 0 ? SINGLE_OPAQUE_TINT : 0)
                | ((exponent & 15) << 8)
                | ((int) tintWords << 12);
    }

    static int encodeDirect8b(int quadCount, int tintCount, int exponent) {
        return encodeDirect8bFormat(PagedGeometryCodec.DIRECT_8B, quadCount, tintCount, exponent);
    }

    static int encodeDirect8bCell(int quadCount, int tintCount, int exponent) {
        return encodeDirect8bFormat(PagedGeometryCodec.DIRECT_8B_CELL, quadCount, tintCount, exponent);
    }

    static int encode(PackedGeometry.Part part) {
        int format = part.format();
        if (!ENABLED) return format;
        if (format == PagedGeometryCodec.DIRECT_8B || format == PagedGeometryCodec.DIRECT_8B_CELL) {
            int ctrl = part.readOnlyData().getInt(part.quadCount() * 8);
            return encodeDirect8bFormat(format, part.quadCount(), ctrl & 0x7ff, (ctrl >>> 16) & 15);
        }
        if (format != PagedGeometryCodec.INLINE_TINT && format != PagedGeometryCodec.DICTIONARY)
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
