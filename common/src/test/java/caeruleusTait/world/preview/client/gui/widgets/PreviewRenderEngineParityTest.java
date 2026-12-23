package caeruleusTait.world.preview.client.gui.widgets;

import com.mojang.blaze3d.platform.NativeImage;
import org.junit.jupiter.api.Test;

import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PreviewRenderEngineParityTest {
    @Test
    void basePaintRequiresANonzeroFinalColorAndExactPostProcessCoverage() {
        for (int alpha = 0; alpha < 256; alpha++) {
            assertEquals(alpha != 0, PreviewRenderEngine.canDeferBasePaint(
                    (alpha << 24) | 0x123456, 4, 8, 4, 3, 3));
        }
        assertTrue(PreviewRenderEngine.canDeferBasePaint(0x01000000, 0, 0, 1, 2, 2));
        for (int[] cell : new int[][]{
                {-1, 0, 4, 3, 3}, {0, -1, 4, 3, 3},
                {1, 0, 4, 3, 3}, {0, 1, 4, 3, 3},
                {12, 0, 4, 3, 3}, {0, 12, 4, 3, 3},
                {0, 0, 4, 1, 3}, {0, 0, 4, 3, 1},
                {0, 0, 4, 0, 0}, {0, 0, 0, 3, 3}
        }) {
            assertFalse(PreviewRenderEngine.canDeferBasePaint(0xFFFFFFFF,
                    cell[0], cell[1], cell[2], cell[3], cell[4]));
        }
    }

    @Test
    void omittedBasePaintMatchesOriginalForUnknownHeightsAlphaZeroAndPartialEdges() {
        final Random random = new Random(0x5041494E54L);
        for (int[] size : new int[][]{{1, 1}, {1, 9}, {9, 1}, {3, 5}, {17, 19}, {81, 53}}) {
            for (int expand : new int[]{1, 2, 3, 4, 7, 8}) {
                final int width = size[0];
                final int height = size[1];
                final int fw = width / expand;
                final int fh = height / expand;
                final int[] finalColors = new int[fw * fh];
                try (NativeImage expected = new NativeImage(width, height, true);
                     NativeImage actual = new NativeImage(width, height, true)) {
                    expected.fillRect(0, 0, width, height, 0x7F2468AC);
                    actual.fillRect(0, 0, width, height, 0x7F2468AC);
                    for (int py = 0; py < height; py += expand) {
                        for (int px = 0; px < width; px += expand) {
                            final int value = random.nextInt();
                            final int selector = (px / expand + py / expand) % 5;
                            // Includes zero, alpha-zero RGB, unknown cells, and
                            // alpha-bearing cells which shade to black.
                            final int color = selector == 0 ? 0
                                    : selector == 1 ? value & 0xFFFFFF
                                    : selector == 2 ? 0xFF000000 : value | 0x01000000;
                            final int w = Math.min(expand, width - px);
                            final int h = Math.min(expand, height - py);
                            expected.fillRect(px, py, w, h, color);
                            if (!PreviewRenderEngine.canDeferBasePaint(color, px, py, expand, fw, fh)) {
                                actual.fillRect(px, py, w, h, color);
                            }
                            if (px / expand < fw && py / expand < fh) {
                                final boolean unknown = selector == 2;
                                finalColors[(py / expand) * fw + px / expand] = unknown
                                        ? color : color & 0xFF000000;
                            }
                        }
                    }
                    if (fw >= 2 && fh >= 2) {
                        // Original final pass: zero cells leave the base write
                        // untouched; all remaining cells overwrite the full cell.
                        for (int fy = 0; fy < fh; fy++) {
                            for (int fx = 0; fx < fw; fx++) {
                                final int color = finalColors[fy * fw + fx];
                                if (color != 0) {
                                    expected.fillRect(fx * expand, fy * expand, expand, expand, color);
                                }
                            }
                        }
                        new NativeImagePixelSink().write(actual, finalColors, fw, fh, expand, false);
                    }
                    for (int y = 0; y < height; y++) {
                        for (int x = 0; x < width; x++) {
                            assertEquals(expected.getPixel(x, y), actual.getPixel(x, y),
                                    "texture=" + width + "x" + height + ", expand=" + expand
                                            + ", pixel=" + x + "," + y);
                        }
                    }
                }
            }
        }
    }

    /**
     * The preloaded overlay grid must reproduce the coordinate-window
     * neighbour rule of the section-reading implementation, for every edge,
     * stride and window size (including windows whose span is not a multiple
     * of the stride).
     */
    @Test
    void overlayGridMatchesTheCoordinateWindowEverywhere() {
        final Random random = new Random(0x47524944);
        final int[] world = {0xFF102030, 0x00000000, 0xFFFFFFFF};
        for (int stride = 1; stride <= 3; stride++) {
            for (int cols = 1; cols <= 7; cols++) {
                for (int rows = 1; rows <= 5; rows++) {
                    // Spans in ((cols-1)*stride, cols*stride] produce exactly
                    // cols sample points.
                    for (int spanX = (cols - 1) * stride + 1; spanX <= cols * stride; spanX++)
                        for (int spanZ = (rows - 1) * stride + 1; spanZ <= rows * stride; spanZ++) {
                        final short[] grid = new short[cols * rows];
                        for (int i = 0; i < grid.length; i++) {
                            final int sel = random.nextInt(10);
                            grid[i] = sel == 0 ? Short.MIN_VALUE
                                    : sel < 4 ? (short) (60 + random.nextInt(10))
                                    : (short) (40 + random.nextInt(70));
                        }
                        final int seaLevel = 63;
                        for (int gj = 0; gj < rows; gj++) {
                            for (int gi = 0; gi < cols; gi++) {
                                final int x = gi * stride;
                                final int z = gj * stride;
                                for (int color : world) {
                                    assertEquals(
                                            referenceOverlay(color, grid, cols, rows, gi, gj,
                                                    stride, spanX, spanZ, 0, 0, seaLevel),
                                            PreviewRenderEngine.applyNoiseOverlayFromGrid(
                                                    color, grid, gi, gj, cols, rows, seaLevel),
                                            "noise overlay gi=" + gi + ", gj=" + gj
                                                    + ", cols=" + cols + ", rows=" + rows
                                                    + ", stride=" + stride + ", span="
                                                    + spanX + "x" + spanZ);
                                    assertEquals(
                                            referenceIsolines(color, grid, cols, gi, gj,
                                                    stride, spanX, spanZ, 0, 0),
                                            PreviewRenderEngine.applyIsolinesFromGrid(
                                                    color, grid, gi, gj, cols, rows, 3),
                                            "isolines gi=" + gi + ", gj=" + gj
                                                    + ", cols=" + cols + ", rows=" + rows
                                                    + ", stride=" + stride + ", spanX=" + spanX);
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    /** Original overlay semantics: neighbours only inside the loaded access window. */
    private static int referenceOverlay(int color, short[] grid, int cols, int rows,
                                        int gi, int gj, int stride, int maxX, int maxZ,
                                        int minX, int minZ, int seaLevel) {
        final int x = gi * stride;
        final int z = gj * stride;
        final int height = grid[gj * cols + gi];
        if (height == Short.MIN_VALUE) {
            return color;
        }
        final boolean eastIn = x + stride < maxX;
        final boolean westIn = x - stride >= minX;
        final boolean southIn = z + stride < maxZ;
        final boolean northIn = z - stride >= minZ;
        final int east = eastIn ? grid[gj * cols + gi + 1] : Short.MIN_VALUE;
        final int west = westIn ? grid[gj * cols + gi - 1] : Short.MIN_VALUE;
        final int south = southIn ? grid[(gj + 1) * cols + gi] : Short.MIN_VALUE;
        final int north = northIn ? grid[(gj - 1) * cols + gi] : Short.MIN_VALUE;
        if (height >= seaLevel) {
            return caeruleusTait.world.preview.backend.terrain.NoiseTerrainOverlay.apply(
                    color, height, east, west, south, north,
                    Short.MIN_VALUE, Short.MIN_VALUE, Short.MIN_VALUE, Short.MIN_VALUE, seaLevel);
        }
        final int northEast = eastIn && northIn ? grid[(gj - 1) * cols + gi + 1] : Short.MIN_VALUE;
        final int northWest = westIn && northIn ? grid[(gj - 1) * cols + gi - 1] : Short.MIN_VALUE;
        final int southEast = eastIn && southIn ? grid[(gj + 1) * cols + gi + 1] : Short.MIN_VALUE;
        final int southWest = westIn && southIn ? grid[(gj + 1) * cols + gi - 1] : Short.MIN_VALUE;
        return caeruleusTait.world.preview.backend.terrain.NoiseTerrainOverlay.apply(
                color, height, east, west, south, north,
                northEast, northWest, southEast, southWest, seaLevel);
    }

    private static int referenceIsolines(int color, short[] grid, int cols, int gi, int gj,
                                         int stride, int maxX, int maxZ, int minX, int minZ) {
        final int x = gi * stride;
        final int z = gj * stride;
        final short value = grid[gj * cols + gi];
        if (value == caeruleusTait.world.preview.backend.terrain.NoiseIsolines.UNKNOWN) {
            return color;
        }
        final int east = x + stride < maxX ? grid[gj * cols + gi + 1]
                : caeruleusTait.world.preview.backend.terrain.NoiseIsolines.UNKNOWN;
        final int south = z + stride < maxZ ? grid[(gj + 1) * cols + gi]
                : caeruleusTait.world.preview.backend.terrain.NoiseIsolines.UNKNOWN;
        return caeruleusTait.world.preview.backend.terrain.NoiseIsolines.apply(
                color, value, east, south, 3);
    }
}
