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
}
