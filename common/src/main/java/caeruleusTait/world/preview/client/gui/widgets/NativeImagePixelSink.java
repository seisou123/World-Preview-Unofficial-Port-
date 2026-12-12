package caeruleusTait.world.preview.client.gui.widgets;

import caeruleusTait.world.preview.backend.color.ColorMap;
import com.mojang.blaze3d.platform.NativeImage;

/** Writes the ARGB height field through the legacy NativeImage ABGR API. */
final class NativeImagePixelSink {
    void write(NativeImage image, int[] colors, int fieldWidth, int fieldHeight, int expand) {
        if (image.format() != NativeImage.Format.RGBA) {
            throw new IllegalArgumentException("Expected an RGBA image");
        }
        if (expand < 1 || fieldWidth < 0 || fieldHeight < 0
                || (long) fieldWidth * fieldHeight > colors.length) {
            throw new IllegalArgumentException("Invalid height field dimensions");
        }
        // This API has no public pixel pointer. Keep its allocation check and
        // ABGR conversion at the sink, with all intermediate colours in ARGB.
        image.getPixelRGBA(0, 0);
        final int width = image.getWidth();
        final int height = image.getHeight();
        final int columns = Math.min(fieldWidth, 1 + (width - 1) / expand);
        final int rows = Math.min(fieldHeight, 1 + (height - 1) / expand);
        for (int fy = 0; fy < rows; fy++) {
            final int py = fy * expand;
            final int cellHeight = Math.min(expand, height - py);
            final int fieldRow = fy * fieldWidth;
            int runStart = -1;
            int runColor = 0;
            for (int fx = 0; fx <= columns; fx++) {
                final int color = fx < columns ? colors[fieldRow + fx] : 0;
                if (fx == columns || color == 0 || color != runColor) {
                    if (runStart >= 0) {
                        final int px = runStart * expand;
                        final int end = (int) Math.min((long) fx * expand, width);
                        image.fillRect(px, py, end - px, cellHeight, ColorMap.argbToAbgr(runColor));
                    }
                    runStart = fx < columns && color != 0 ? fx : -1;
                    runColor = color;
                }
            }
        }
    }
}
