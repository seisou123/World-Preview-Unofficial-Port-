// Modified from original World Preview (https://modrinth.com/mod/world-preview).
// See CHANGES.md for details.
package caeruleusTait.world.preview.backend.terrain;

/**
 * Height-based terrain palette for the biome-view terrain mode.
 *
 * <p>Sea depth and altitude select a water/sand/grass/forest/rock/snow ramp.
 * Water is coloured by bathymetry alone; the beach band sits on the land side
 * of the shoreline, so shallow rivers and shelves stay blue instead of turning
 * sandy.  {@link #dither} adds a fixed 4x4 ordered offset so large flat colour
 * bands break up instead of reading as smooth airbrush.  Colours are ARGB
 * ({@code 0xAARRGGBB}); the modern line stores {@code NativeImage} pixels that
 * way.</p>
 *
 * <p>The altitude bands need real surface heights.  The router estimate used
 * for the fast prefill is a lower bound on the surface, so feeding it to this
 * ramp turns most lowland into "sea" and merges forests with rivers; the
 * renderer only draws the palette from the exact height pass.</p>
 */
public final class TerrainPalette {

    private static final int SHORE_WATER = 0xFF6FC0DC;
    private static final int DEEP_WATER = 0xFF12305A;
    private static final int SAND = 0xFFD9C98F;
    private static final int GRASS = 0xFF5E9B4A;
    private static final int FOREST = 0xFF3F7A3A;
    private static final int ROCK = 0xFF8C8C90;
    private static final int SNOW = 0xFFF4F8FC;

    /** Exact integer offsets of the 4x4 Bayer matrix: (value - 8) * 3 / 8. */
    private static final int[] DITHER_OFFSETS = {
            -3, 0, -2, 0,
            1, -1, 2, 0,
            -1, 1, -2, 0,
            2, 0, 1, -1
    };

    private TerrainPalette() {
    }

    /**
     * Palette colour for a surface sample.
     *
     * @param worldY  surface height in world blocks
     * @param slope   surface gradient in blocks per block (0 = flat)
     * @param seaLevel sea level of the dimension
     */
    public static int color(int worldY, float slope, int seaLevel) {
        if (worldY < seaLevel) {
            // Bathymetry only.  Depth starts at 2 so the first couple of
            // blocks (river beds, coastal shelf) stay full shore blue; the
            // sand band belongs to the land side below.
            return blend(SHORE_WATER, DEEP_WATER, smoothstep(2f, 42f, seaLevel - worldY));
        }
        final float h = worldY - seaLevel;
        int color = blend(GRASS, FOREST, smoothstep(0f, 35f, h));
        color = blend(color, SAND, 1f - smoothstep(0f, 4f, h));
        color = blend(color, ROCK, smoothstep(35f, 70f, h));
        color = blend(color, ROCK, smoothstep(0.7f, 1.3f, slope) * 0.55f);
        color = blend(color, SNOW, smoothstep(65f, 105f, h));
        return color;
    }

    /** Ordered-dither one colour by about +-3 levels. */
    public static int dither(int color, int x, int y) {
        final int offset = DITHER_OFFSETS[(y & 3) * 4 + (x & 3)];
        if (offset == 0) {
            return color;
        }
        final int a = (color >>> 24) & 0xFF;
        final int r = clamp((color >>> 16 & 0xFF) + offset);
        final int g = clamp((color >>> 8 & 0xFF) + offset);
        final int b = clamp((color & 0xFF) + offset);
        return (a << 24) | (r << 16) | (g << 8) | b;
    }

    private static int blend(int from, int to, float t) {
        if (t <= 0f) {
            return from;
        }
        final float k = Math.min(1f, t);
        final int a = (from >>> 24) & 0xFF;
        final int r = (int) (((from >>> 16) & 0xFF) + (((to >>> 16) & 0xFF) - ((from >>> 16) & 0xFF)) * k);
        final int g = (int) (((from >>> 8) & 0xFF) + (((to >>> 8) & 0xFF) - ((from >>> 8) & 0xFF)) * k);
        final int b = (int) ((from & 0xFF) + ((to & 0xFF) - (from & 0xFF)) * k);
        return (a << 24) | (r << 16) | (g << 8) | b;
    }

    private static int clamp(int value) {
        return Math.max(0, Math.min(255, value));
    }

    private static float smoothstep(float edge0, float edge1, float x) {
        final float t = Math.max(0f, Math.min(1f, (x - edge0) / (edge1 - edge0)));
        return t * t * (3f - 2f * t);
    }

    /**
     * Precomputed {@link TerrainPalette#color(int, float, int)} for a fixed
     * world-Y window and sea level.
     *
     * <p>Four of the five land blends depend on the height alone, and the two
     * smoothstep factors are height-only as well; the per-cell loop then pays
     * one slope smoothstep and two blends instead of five smoothsteps and five
     * blends.  The tables store exactly the values the static method computes,
     * so the result is bit-identical for every height inside the window;
     * heights outside it fall back to the static computation.</p>
     */
    public static final class Lut {
        private final int minY;
        private final int maxY;
        private final int seaLevel;
        /** Land colour after the grass/forest, sand and rock(height) blends. */
        private final int[] base;
        /** Snow blend factor for the same height. */
        private final float[] snowT;
        /** Water depth blend factor for the same height. */
        private final float[] waterT;

        public Lut(int minY, int maxY, int seaLevel) {
            final int size = Math.max(0, maxY - minY + 1);
            this.minY = minY;
            this.maxY = maxY;
            this.seaLevel = seaLevel;
            this.base = new int[size];
            this.snowT = new float[size];
            this.waterT = new float[size];
            for (int i = 0; i < size; i++) {
                final int worldY = minY + i;
                final float h = worldY - seaLevel;
                waterT[i] = smoothstep(2f, 42f, seaLevel - worldY);
                int color = blend(GRASS, FOREST, smoothstep(0f, 35f, h));
                color = blend(color, SAND, 1f - smoothstep(0f, 4f, h));
                color = blend(color, ROCK, smoothstep(35f, 70f, h));
                base[i] = color;
                snowT[i] = smoothstep(65f, 105f, h);
            }
        }

        /** Same contract as {@link TerrainPalette#color(int, float, int)}. */
        public int color(int worldY, float slope) {
            if (worldY < minY || worldY > maxY) {
                return TerrainPalette.color(worldY, slope, seaLevel);
            }
            final int i = worldY - minY;
            if (worldY < seaLevel) {
                return blend(SHORE_WATER, DEEP_WATER, waterT[i]);
            }
            int color = base[i];
            color = blend(color, ROCK, smoothstep(0.7f, 1.3f, slope) * 0.55f);
            return blend(color, SNOW, snowT[i]);
        }
    }
}
