package dev.farfield.lod;

import java.util.Objects;

/** Independent, counterclockwise triangles. Positions are local to the tile's minimum corner. */
public record LodMesh(float[] positions, int[] colors, int vertexCount) {
    public LodMesh {
        Objects.requireNonNull(positions, "positions");
        Objects.requireNonNull(colors, "colors");
        if (vertexCount < 0 || vertexCount % 3 != 0
                || (long) vertexCount * 3 != positions.length || vertexCount != colors.length) {
            throw new IllegalArgumentException("Mesh requires xyz and one color per triangle vertex");
        }
        for (float coordinate : positions) {
            if (!Float.isFinite(coordinate)) {
                throw new IllegalArgumentException("Mesh positions must be finite");
            }
        }
        positions = positions.clone();
        colors = colors.clone();
    }

    public LodMesh(float[] positions, int[] colors) {
        this(positions, colors, colors.length);
    }

    @Override
    public float[] positions() { return positions.clone(); }

    @Override
    public int[] colors() { return colors.clone(); }
}
