package dev.farfield.client.material;

/** Pure affine UV projection for the six canonical QuadMesh face corner orders. */
public final class FaceUv {
    private FaceUv() {}

    public static float s(int face, float x, float y, float z) {
        return switch (face) {
            case 0, 3 -> z;
            case 1, 2 -> 1 - z;
            case 4 -> 1 - x;
            case 5 -> x;
            default -> throw new IllegalArgumentException("Invalid face: " + face);
        };
    }

    public static float t(int face, float x, float y, float z) {
        return switch (face) {
            case 0, 1, 4, 5 -> y;
            case 2, 3 -> x;
            default -> throw new IllegalArgumentException("Invalid face: " + face);
        };
    }

    /** Input rows are s,t,u,v. Returns UV pairs at canonical corners 00,10,11,01. */
    public static float[] project(float[][] vertices) {
        return project(vertices, false);
    }

    /** A clipped projected plane still uses whole-cell coordinates, so partial faces need extrapolated UVs. */
    public static float[] projectWholeCell(float[][] vertices) {
        return project(vertices, true);
    }

    private static float[] project(float[][] vertices, boolean wholeCell) {
        if (vertices.length != 4) throw new IllegalArgumentException("Expected four vertices");
        float minS = Float.POSITIVE_INFINITY, minT = minS;
        float maxS = Float.NEGATIVE_INFINITY, maxT = maxS;
        for (float[] vertex : vertices) {
            if (vertex.length != 4) throw new IllegalArgumentException("Expected s,t,u,v");
            minS = Math.min(minS, vertex[0]); maxS = Math.max(maxS, vertex[0]);
            minT = Math.min(minT, vertex[1]); maxT = Math.max(maxT, vertex[1]);
        }
        // A partial model face is stretched over its coarse voxel proxy, never beyond its sprite UVs.
        for (int b = 1; b < 3; b++) {
            for (int c = b + 1; c < 4; c++) {
                float[] a = vertices[0], v = vertices[b], w = vertices[c];
                float ds1 = v[0] - a[0], dt1 = v[1] - a[1];
                float ds2 = w[0] - a[0], dt2 = w[1] - a[1];
                float determinant = ds1 * dt2 - ds2 * dt1;
                if (Math.abs(determinant) < 0.000001f) continue;
                float[] result = new float[8];
                for (int channel = 2; channel < 4; channel++) {
                    float d1 = v[channel] - a[channel], d2 = w[channel] - a[channel];
                    float slopeS = (d1 * dt2 - d2 * dt1) / determinant;
                    float slopeT = (ds1 * d2 - ds2 * d1) / determinant;
                    for (int corner = 0; corner < 4; corner++) {
                        float s = corner == 1 || corner == 2 ? (wholeCell ? 1 : maxS) : (wholeCell ? 0 : minS);
                        float t = corner >= 2 ? (wholeCell ? 1 : maxT) : (wholeCell ? 0 : minT);
                        result[corner * 2 + channel - 2] = a[channel]
                                + slopeS * (s - a[0]) + slopeT * (t - a[1]);
                    }
                }
                return result;
            }
        }
        throw new IllegalArgumentException("Degenerate projected face");
    }
}
