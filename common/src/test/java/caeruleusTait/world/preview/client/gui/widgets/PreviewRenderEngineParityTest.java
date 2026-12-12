package caeruleusTait.world.preview.client.gui.widgets;

import caeruleusTait.world.preview.backend.color.ColorMap;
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
                    expected.fillRect(0, 0, width, height, ColorMap.argbToAbgr(0x7F2468AC));
                    actual.fillRect(0, 0, width, height, ColorMap.argbToAbgr(0x7F2468AC));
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
                            expected.fillRect(px, py, w, h, ColorMap.argbToAbgr(color));
                            if (!PreviewRenderEngine.canDeferBasePaint(color, px, py, expand, fw, fh)) {
                                actual.fillRect(px, py, w, h, ColorMap.argbToAbgr(color));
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
                                    expected.fillRect(fx * expand, fy * expand, expand, expand, ColorMap.argbToAbgr(color));
                                }
                            }
                        }
                        new NativeImagePixelSink().write(actual, finalColors, fw, fh, expand);
                    }
                    for (int y = 0; y < height; y++) {
                        for (int x = 0; x < width; x++) {
                            assertEquals(expected.getPixelRGBA(x, y), actual.getPixelRGBA(x, y),
                                    "texture=" + width + "x" + height + ", expand=" + expand
                                            + ", pixel=" + x + "," + y);
                        }
                    }
                }
            }
        }
    }
}
