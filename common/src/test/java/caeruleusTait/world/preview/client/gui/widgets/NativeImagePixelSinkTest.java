package caeruleusTait.world.preview.client.gui.widgets;

import caeruleusTait.world.preview.backend.color.ColorMap;
import com.mojang.blaze3d.platform.NativeImage;
import org.junit.jupiter.api.Test;

import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class NativeImagePixelSinkTest {
    @Test
    void apiTransferMatchesNativeImageForOddSizesPartialCellsAndUnknownColors() {
        final NativeImagePixelSink sink = new NativeImagePixelSink();
        final Random random = new Random(0x52474241L);
        for (int[] size : new int[][]{{1, 1}, {3, 5}, {17, 19}, {81, 53}}) {
            for (int expand : new int[]{1, 2, 3, 4, 7, 8}) {
                for (boolean partial : new boolean[]{false, true}) {
                    final int fw = size[0] / expand + (partial ? 1 : 0);
                    final int fh = size[1] / expand + (partial ? 1 : 0);
                    final int[] colors = new int[fw * fh];
                    for (int i = 0; i < colors.length; i++) {
                        colors[i] = i % 7 == 0 ? 0 : random.nextInt();
                    }
                    compare(sink, colors, fw, fh, size[0], size[1], expand);
                }
            }
        }
    }

    @Test
    void apiTransferRetainsZeroCellsButWritesAllOtherAlphaAndChannelValues() {
        final int[] colors = new int[256 * 4];
        for (int channel = 0; channel < 256; channel++) {
            colors[channel] = (channel << 24) | 0x00336699;
            colors[256 + channel] = 0x7F000000 | (channel << 16);
            colors[512 + channel] = 0x01000000 | (channel << 8);
            colors[768 + channel] = channel;
        }
        colors[0] = 0;
        compare(new NativeImagePixelSink(), colors, 256, 4, 1023, 15, 4);
    }

    @Test
    void transferValidatesFormatLifetimeAndDimensions() {
        final NativeImagePixelSink sink = new NativeImagePixelSink();
        try (NativeImage rgb = new NativeImage(NativeImage.Format.RGB, 3, 2, true)) {
            assertThrows(IllegalArgumentException.class, () -> sink.write(rgb, new int[6], 3, 2, 1));
        }
        final NativeImage closed = new NativeImage(3, 2, true);
        closed.close();
        assertThrows(IllegalStateException.class, () -> sink.write(closed, new int[6], 3, 2, 1));
        try (NativeImage image = new NativeImage(3, 2, true)) {
            assertThrows(IllegalArgumentException.class, () -> sink.write(image, new int[5], 3, 2, 1));
            assertThrows(IllegalArgumentException.class, () -> sink.write(image, new int[6], 3, 2, 0));
            assertThrows(IllegalArgumentException.class, () -> sink.write(image, new int[6], -1, 2, 1));
        }
    }

    private static void compare(NativeImagePixelSink sink, int[] colors, int fw, int fh,
                                int width, int height, int expand) {
        try (NativeImage expected = new NativeImage(width, height, true);
             NativeImage actual = new NativeImage(width, height, true)) {
            for (int y = 0; y < height; y++) {
                for (int x = 0; x < width; x++) {
                    final int background = ColorMap.argbToAbgr(0x7F000000 | ((x * 73 + y * 193) & 0xFFFFFF));
                    expected.setPixelRGBA(x, y, background);
                    actual.setPixelRGBA(x, y, background);
                }
            }
            for (int fy = 0; fy < fh; fy++) {
                for (int fx = 0; fx < fw; fx++) {
                    final int color = colors[fy * fw + fx];
                    if (color == 0) continue;
                    for (int y = fy * expand; y < Math.min((fy + 1) * expand, height); y++) {
                        for (int x = fx * expand; x < Math.min((fx + 1) * expand, width); x++) {
                            expected.setPixelRGBA(x, y, ColorMap.argbToAbgr(color));
                        }
                    }
                }
            }
            sink.write(actual, colors, fw, fh, expand);
            for (int y = 0; y < height; y++) {
                for (int x = 0; x < width; x++) {
                    final int expectedColor = expected.getPixelRGBA(x, y);
                    final int actualColor = actual.getPixelRGBA(x, y);
                    if (expectedColor != actualColor) {
                        assertEquals(expectedColor, actualColor, "pixel=" + x + "," + y
                                + ", texture=" + width + "x" + height + ", expand=" + expand);
                    }
                }
            }
        }
    }
}
