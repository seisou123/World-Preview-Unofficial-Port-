package caeruleusTait.world.preview.backend.export;

import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TerrainExportSpecGridTest {

    private static void referenceGrid(int[] colors, TerrainExportSpec spec, int width, int height) {
        int bpp = spec.blocksPerPixel();
        int interval = spec.gridIntervalBlocks();
        int inverseAlpha = 255 - 0x59;
        for (int y = 0; y < height; y++) {
            boolean horizontal = Math.floorMod(spec.minBlockZ() + y * bpp, interval) < bpp;
            for (int x = 0; x < width; x++) {
                if (horizontal || Math.floorMod(spec.minBlockX() + x * bpp, interval) < bpp) {
                    int color = colors[y * width + x];
                    int r = ((color >>> 16) & 255) * inverseAlpha / 255;
                    int g = ((color >>> 8) & 255) * inverseAlpha / 255;
                    int b = (color & 255) * inverseAlpha / 255;
                    colors[y * width + x] = 0xFF000000 | (r << 16) | (g << 8) | b;
                }
            }
        }
    }

    @Test
    void precomputedGridMatchesPixelReferenceAtNegativeAndOverflowingCoordinates() {
        Random random = new Random(23143);
        for (int sample = 0; sample < 144; sample++) {
            int width = 1 + random.nextInt(101);
            int height = 1 + random.nextInt(97);
            int bpp = 1 + sample % 16;
            int centerX = sample % 3 == 0 ? Integer.MIN_VALUE + sample
                    : sample % 3 == 1 ? Integer.MAX_VALUE - sample : random.nextInt();
            int centerZ = sample % 2 == 0 ? -257 - sample : random.nextInt();
            int interval = new int[]{16, 17, 256, 4096}[sample % 4];
            TerrainExportSpec spec = new TerrainExportSpec(256, bpp, centerX, centerZ,
                    false, 10, interval, false);
            int[] expected = new int[width * height];
            for (int i = 0; i < expected.length; i++) expected[i] = random.nextInt();
            int[] actual = expected.clone();
            referenceGrid(expected, spec, width, height);
            TerrainMapExporter.drawGridOverlay(actual, spec, width, height, () -> false);
            assertArrayEquals(expected, actual, "grid sample=" + sample);
        }
    }

    @Test
    void gridIntersectionIsBlendedOnlyOnce() {
        TerrainExportSpec spec = new TerrainExportSpec(256, 1, 0, 0, false, 10, 16, false);
        int[] colors = new int[17 * 17];
        Arrays.fill(colors, 0xFF804020);
        TerrainMapExporter.drawGridOverlay(colors, spec, 17, 17, () -> false);
        int once = 0xFF532914;
        assertEquals(once, colors[0], "horizontal/vertical intersection is one blend");
        assertEquals(once, colors[1]);
        assertEquals(once, colors[17]);
        assertEquals(0xFF804020, colors[18], "off-grid pixel stays untouched");
    }

    @Test
    void gridDisabledIsAccepted() {
        TerrainExportSpec spec = new TerrainExportSpec(4096, 4, 0, 0, true, 10, 0, false);
        assertEquals(0, spec.gridIntervalBlocks());
    }

    @Test
    void minimumGridIntervalIsAccepted() {
        TerrainExportSpec spec = new TerrainExportSpec(4096, 4, 0, 0, true, 10,
                TerrainExportSpec.MIN_GRID_INTERVAL_BLOCKS, false);
        assertEquals(16, spec.gridIntervalBlocks());
    }

    @Test
    void maximumGridIntervalIsAccepted() {
        TerrainExportSpec spec = new TerrainExportSpec(4096, 4, 0, 0, true, 10,
                TerrainExportSpec.MAX_GRID_INTERVAL_BLOCKS, false);
        assertEquals(4096, spec.gridIntervalBlocks());
    }

    @Test
    void gridIntervalBelowMinimumIsRejected() {
        assertThrows(IllegalArgumentException.class,
                () -> new TerrainExportSpec(4096, 4, 0, 0, true, 10, 8, false));
        assertThrows(IllegalArgumentException.class,
                () -> new TerrainExportSpec(4096, 4, 0, 0, true, 10, -16, false));
    }

    @Test
    void gridIntervalAboveMaximumIsRejected() {
        assertThrows(IllegalArgumentException.class,
                () -> new TerrainExportSpec(4096, 4, 0, 0, true, 10, 5000, false));
    }

    @Test
    void sixArgumentCompatConstructorDefaultsGridToZero() {
        TerrainExportSpec spec = new TerrainExportSpec(4096, 4, 100, -200, true, 10);
        assertEquals(0, spec.gridIntervalBlocks());
        assertEquals(100, spec.centerX());
        assertEquals(-200, spec.centerZ());
        assertTrue(spec.exportContours());
        assertEquals(10, spec.contourInterval());
    }

    @Test
    void imageWidthMathUnchangedByGridComponent() {
        TerrainExportSpec withoutGrid = new TerrainExportSpec(4096, 4, 0, 0);
        TerrainExportSpec withGrid = new TerrainExportSpec(4096, 4, 0, 0, true, 10, 256, false);
        assertEquals(2048, withoutGrid.imageWidth());
        assertEquals(withoutGrid.imageWidth(), withGrid.imageWidth());
        assertEquals(withoutGrid.imageHeight(), withGrid.imageHeight());
        assertEquals(withoutGrid.totalWork(), withGrid.totalWork());
        assertEquals(withoutGrid.minBlockX(), withGrid.minBlockX());
        assertEquals(withoutGrid.maxBlockZ(), withGrid.maxBlockZ());
    }
}
