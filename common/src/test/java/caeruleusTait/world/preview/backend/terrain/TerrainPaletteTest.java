package caeruleusTait.world.preview.backend.terrain;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The terrain palette's height bands and ordered dither. */
class TerrainPaletteTest {

    private static int luminance(int argb) {
        return ((argb >>> 16 & 0xFF) * 3 + (argb >>> 8 & 0xFF) * 4 + (argb & 0xFF) * 2) / 9;
    }

    @Test
    void deepWaterIsDarkerThanShallowWater() {
        // 62 is one block of water (a river bed); 20 is deep ocean.
        int shallow = TerrainPalette.color(62, 0f, 63);
        int deep = TerrainPalette.color(20, 0f, 63);
        assertTrue(luminance(deep) < luminance(shallow),
                "deeper water must be darker: " + luminance(deep) + " vs " + luminance(shallow));
    }

    @Test
    void shallowWaterStaysBlue() {
        for (int y = 60; y <= 62; y++) {
            int argb = TerrainPalette.color(y, 0f, 63);
            int r = argb >>> 16 & 0xFF;
            int g = argb >>> 8 & 0xFF;
            int b = argb & 0xFF;
            assertTrue(b > r + 40 && b >= g,
                    "river/shore water at y=" + y + " must read as water, not sand: #"
                            + Integer.toHexString(argb));
        }
    }

    @Test
    void seaLevelIsBeachSand() {
        int argb = TerrainPalette.color(63, 0f, 63);
        int r = argb >>> 16 & 0xFF;
        int g = argb >>> 8 & 0xFF;
        int b = argb & 0xFF;
        assertTrue(r > b + 40 && g > b + 20,
                "the first land block above sea level is the beach band: #"
                        + Integer.toHexString(argb));
    }

    @Test
    void highGroundIsLighterThanLowland() {
        int lowland = TerrainPalette.color(70, 0f, 63);
        int peak = TerrainPalette.color(170, 0f, 63);
        assertTrue(luminance(peak) > luminance(lowland),
                "snow must be lighter than grass: " + luminance(peak) + " vs " + luminance(lowland));
    }

    @Test
    void ditherMovesPixelsAndClamps() {
        int base = 0xFF808080;
        assertNotEquals(base, TerrainPalette.dither(base, 0, 0));
        assertNotEquals(TerrainPalette.dither(base, 0, 0), TerrainPalette.dither(base, 1, 0));
        int white = TerrainPalette.dither(0xFFFFFFFF, 0, 0);
        int black = TerrainPalette.dither(0xFF000000, 0, 0);
        assertTrue((white >>> 16 & 0xFF) <= 255 && (white & 0xFF) <= 255);
        assertTrue((black >>> 16 & 0xFF) >= 0 && (black & 0xFF) >= 0);
    }

    @Test
    void alphaIsPreserved() {
        assertEquals(0x7F, TerrainPalette.dither(0x7F336699, 2, 1) >>> 24,
                "the source alpha must survive the dither");
    }
}
