// Low seven bits retain the cache format. The remaining bits are session-only
// constants in the existing instance attribute; zero keeps the legacy header read.
uint lodGeometryPaletteBase() {
    uint offset = GeometryInfo.y >> 8u;
    return GeometryInfo.x + (offset != 0u ? offset : geometryWord(GeometryInfo.x));
}

uint lodGeometryInlineTint(uvec2 record) {
    if ((GeometryInfo.y & 128u) != 0u) return 0xff000000u | (GeometryInfo.y >> 8u);
    return geometryWord(lodGeometryPaletteBase() + (record.y >> 29u));
}
