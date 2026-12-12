package caeruleusTait.world.preview.client.gui.widgets;

import caeruleusTait.world.preview.backend.terrain.TerrainPalette;
import com.mojang.blaze3d.platform.NativeImage;
import org.lwjgl.system.MemoryUtil;

import java.nio.ByteOrder;
import java.nio.IntBuffer;
import java.util.Arrays;

/** Row-contiguous transfer from the ARGB height field to an RGBA NativeImage. */
final class NativeImagePixelSink {
    private static final boolean LITTLE_ENDIAN = ByteOrder.nativeOrder() == ByteOrder.LITTLE_ENDIAN;
    private int[] row = new int[0];

    /**
     * Writes only nonzero field cells. Zero cells and the area outside the
     * field keep their existing pixels, including partial texture-edge strips.
     * A row buffer is reused; the native pointer is obtained anew for each
     * transfer and is never retained beyond this call.
     */
    void write(NativeImage image, int[] colors, int fieldWidth, int fieldHeight,
               int expand, boolean dither) {
        if (image.format() != NativeImage.Format.RGBA) {
            throw new IllegalArgumentException("Expected an RGBA image");
        }
        if (expand < 1 || fieldWidth < 0 || fieldHeight < 0
                || (long) fieldWidth * fieldHeight > colors.length) {
            throw new IllegalArgumentException("Invalid height field dimensions");
        }
        final long pointer = image.getPointer();
        if (pointer == 0L) {
            throw new IllegalStateException("Image is not allocated");
        }
        final int width = image.getWidth();
        final int height = image.getHeight();
        final int size = Math.toIntExact((long) width * height);
        final IntBuffer pixels = MemoryUtil.memIntBuffer(pointer, size);
        if (row.length < width) {
            row = new int[width];
        }
        final int columns = Math.min(fieldWidth, 1 + (width - 1) / expand);
        final int rows = Math.min(fieldHeight, 1 + (height - 1) / expand);
        for (int fy = 0; fy < rows; fy++) {
            final int py = fy * expand;
            final int cellHeight = Math.min(expand, height - py);
            final int fieldRow = fy * fieldWidth;
            // Ordered dither repeats every four texture rows; expanded cells
            // can copy the same generated row at that period. Solid cells only
            // generate it once, irrespective of their height.
            final int phases = dither ? Math.min(4, cellHeight) : 1;
            final int rowStep = dither ? 4 : 1;
            for (int phase = 0; phase < phases; phase++) {
                int runStart = -1;
                for (int fx = 0; fx <= columns; fx++) {
                    final int color = fx < columns ? colors[fieldRow + fx] : 0;
                    if (color == 0) {
                        if (runStart >= 0) {
                            final int end = (int) Math.min((long) fx * expand, width);
                            for (int y = phase; y < cellHeight; y += rowStep) {
                                pixels.put((py + y) * width + runStart, row, runStart, end - runStart);
                            }
                            runStart = -1;
                        }
                    } else {
                        final int px = fx * expand;
                        final int end = (int) Math.min((long) px + expand, width);
                        if (runStart < 0) {
                            runStart = px;
                        }
                        if (dither) {
                            for (int x = px; x < end; x++) {
                                row[x] = nativeRgba(TerrainPalette.dither(color, x, py + phase));
                            }
                        } else {
                            Arrays.fill(row, px, end, nativeRgba(color));
                        }
                    }
                }
            }
        }
    }

    /** RGBA bytes are ABGR int values on little-endian machines, RGBA on big-endian. */
    private static int nativeRgba(int argb) {
        return LITTLE_ENDIAN
                ? (argb & 0xFF00FF00) | ((argb >>> 16) & 0xFF) | ((argb & 0xFF) << 16)
                : Integer.rotateLeft(argb, 8);
    }
}
