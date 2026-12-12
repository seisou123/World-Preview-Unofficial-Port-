package caeruleusTait.world.preview.backend.storage;

import caeruleusTait.world.preview.backend.color.ColorMap;
import com.mojang.blaze3d.platform.NativeImage;

/**
 * Scratch buffer for the minimap.
 *
 * <p>The minimap is sampled once per output pixel (the nearest biome sample to
 * the pixel centre), so this is a plain single-write buffer rather than the
 * ordered paint log it used to be.  Two consequences matter:
 *
 * <ul>
 *   <li>Every pixel has exactly one owner.  The old painter let every section
 *       that projected onto a pixel overwrite the previous one in hash-map
 *       iteration order, which is what made the map speckle at biome borders
 *       and shift while data was still loading.</li>
 *   <li>A written flag is kept next to the colour, because ARGB {@code 0} is a
 *       real colour and must not be mistaken for "never painted".</li>
 * </ul>
 *
 * <p>On flush, horizontal runs of equal colour become a single {@code fillRect}
 * so large uniform areas do not pay one native call per pixel.
 */
final class MinimapRaster {
    private final int width;
    private final int height;
    private final int[] argb;
    private final boolean[] written;

    MinimapRaster(int width, int height) {
        this.width = width;
        this.height = height;
        this.argb = new int[Math.multiplyExact(width, height)];
        this.written = new boolean[this.argb.length];
    }

    void set(int x, int y, int color) {
        if (x < 0 || x >= width || y < 0 || y >= height) {
            return;
        }
        final int index = y * width + x;
        written[index] = true;
        argb[index] = color;
    }

    void writeTo(NativeImage image) {
        for (int y = 0; y < height; y++) {
            final int row = y * width;
            int x = 0;
            while (x < width) {
                if (!written[row + x]) {
                    x++;
                    continue;
                }
                final int color = argb[row + x];
                int end = x + 1;
                while (end < width && written[row + end] && argb[row + end] == color) {
                    end++;
                }
                image.fillRect(x, y, end - x, 1, ColorMap.argbToAbgr(color));
                x = end;
            }
        }
    }
}
