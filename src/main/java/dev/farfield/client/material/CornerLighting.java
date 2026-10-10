package dev.farfield.client.material;

import java.util.Arrays;

/** Four original quad corners; lights use independent four-bit block and sky channels. */
public final class CornerLighting {
    private final int[] colors, lights;
    public CornerLighting(int[] colors, int[] lights) {
        if (colors.length != 4 || lights.length != 4) throw new IllegalArgumentException("Four lighting corners are required");
        for (int light : lights) if (light < 0 || light > 255) throw new IllegalArgumentException("Invalid corner light");
        this.colors = colors.clone(); this.lights = lights.clone();
    }
    public int[] colors() { return colors.clone(); }
    public int[] lights() { return lights.clone(); }
    @Override public int hashCode() { return 31 * Arrays.hashCode(colors) + Arrays.hashCode(lights); }
    @Override public boolean equals(Object other) {
        return other instanceof CornerLighting value && Arrays.equals(colors, value.colors) && Arrays.equals(lights, value.lights);
    }
}
