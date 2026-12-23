package caeruleusTait.world.preview.backend.terrain;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class TerrainPaletteParityTest {
    private static final int[] BAYER = {
            0, 8, 2, 10,
            12, 4, 14, 6,
            3, 11, 1, 9,
            15, 7, 13, 5
    };

    @Test
    void ditherRetainsEveryChannelAlphaAndTexturePhase() {
        for (int channel = 0; channel < 256; channel++) {
            final int color = (channel << 24) | (channel << 16)
                    | (((channel + 67) & 255) << 8) | ((channel + 151) & 255);
            for (int y = -4; y < 8; y++) {
                for (int x = -4; x < 8; x++) {
                    assertEquals(scalarDither(color, x, y), TerrainPalette.dither(color, x, y),
                            "channel=" + channel + ", x=" + x + ", y=" + y);
                }
            }
        }
        for (int coordinate : new int[]{Integer.MIN_VALUE, Integer.MAX_VALUE}) {
            assertEquals(scalarDither(0x0100FF80, coordinate, coordinate),
                    TerrainPalette.dither(0x0100FF80, coordinate, coordinate));
        }
    }

    private static int scalarDither(int color, int x, int y) {
        final int offset = (BAYER[(y & 3) * 4 + (x & 3)] - 8) * 3 / 8;
        int result = color & 0xFF000000;
        for (int shift = 0; shift <= 16; shift += 8) {
            final int channel = (color >>> shift) & 255;
            result |= Math.max(0, Math.min(255, channel + offset)) << shift;
        }
        return result;
    }

    /**
     * The height-only precomputation must reproduce the static per-pixel chain
     * for every height in the window and every slope, including the water
     * branch and heights outside the window.
     */
    @Test
    void heightChainLutMatchesTheStaticColourEverywhere() {
        final float[] slopes = {0f, -1f, 0.1f, 0.55f, 0.7f, 1f, 1.3f, 2.5f, 100f,
                Float.NaN, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY};
        for (int[] window : new int[][]{
                {-64, 320, 63}, {-64, 1983, 63}, {0, 255, 0}, {0, 255, 255},
                {-128, 384, 128}, {300, 700, 62}, {-64, 320, 400}
        }) {
            final int minY = window[0];
            final int maxY = window[1];
            final int seaLevel = window[2];
            final TerrainPalette.Lut lut = new TerrainPalette.Lut(minY, maxY, seaLevel);
            for (int y = minY - 8; y <= maxY + 8; y++) {
                for (float slope : slopes) {
                    assertEquals(TerrainPalette.color(y, slope, seaLevel), lut.color(y, slope),
                            "minY=" + minY + ", maxY=" + maxY + ", sea=" + seaLevel
                                    + ", y=" + y + ", slope=" + slope);
                }
            }
        }
    }
}
