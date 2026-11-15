package dev.farfield.lod.facts;

/**
 * farfield.fastAppearance (default on, false restores exact vanilla colours):
 * approximate biome colours. A cell's
 * biome is the quart cell it lies in (no vanilla zoom) and its tint is that biome's colour at the cell (no blend radius),
 * as Voxy draws them. Geometry, materials and light are unchanged; colours differ only near biome borders.
 */
public final class FastAppearance {
    private FastAppearance(){}
    public static final boolean ENABLED=!"false".equalsIgnoreCase(System.getProperty("farfield.fastAppearance","true").trim());
}
