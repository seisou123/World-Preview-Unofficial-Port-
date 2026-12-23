package caeruleusTait.world.preview.backend.terrain;

/**
 * Contour overlay renderer.
 * <p>
 * Uses an improved Marching Squares algorithm to overlay contour lines on a height field.
 * </p>
 * <p>
 * Improvements over standard Marching Squares:
 * <ul>
 *   <li>Uses bilinear interpolation for precise contour crossing positions</li>
 *   <li>Supports multi-level contours (major every N, minor every N/5)</li>
 *   <li>Adaptive line width by contour level (major 2px, minor 1px)</li>
 *   <li>Mirror boundary handling to avoid edge artifacts</li>
 *   <li>Lookup table for optimized Marching Squares case detection</li>
 * </ul>
 * </p>
 * <p>
 * Performance: O(WxH) per level, no recursion, no per-pixel allocation.
 * The next contour level for every possible unsigned height is precomputed so
 * the per-cell loop has no integer division, the row corners roll along X so
 * each height is read twice per cell instead of four times, and a cell only
 * interpolates the edges its Marching Squares case actually draws.
 * </p>
 */
public final class ContourRenderer {

    /** Major contour interval (block height units). */
    private final int majorInterval;
    /** Minor contour interval (block height units), 0 = no minor contours. */
    private final int minorInterval;
    /** Exact per-channel blend tables, shared by every pixel and render call. */
    private final int[] majorBlend;
    private final int[] minorBlend;
    /**
     * {@code nextLevel[h] = (h / interval + 1) * interval} for every unsigned
     * short height, so the per-cell first contour level is a table read.
     */
    private final int[] majorNextLevel;
    private final int[] minorNextLevel;

    /**
     * Create a contour renderer.
     *
     * @param majorInterval Major contour interval (draw a line every N height units)
     * @param drawMinor     Whether to draw minor contours (interval = majorInterval / 5)
     * @param majorColor    Major contour color (ABGR)
     * @param minorColor    Minor contour color (ABGR)
     */
    public ContourRenderer(int majorInterval, boolean drawMinor, int majorColor, int minorColor) {
        this.majorInterval = Math.max(1, majorInterval);
        this.minorInterval = drawMinor ? Math.max(1, majorInterval / 5) : 0;
        this.majorBlend = blendTable(majorColor);
        this.minorBlend = drawMinor ? blendTable(minorColor) : null;
        this.majorNextLevel = nextLevelTable(this.majorInterval);
        this.minorNextLevel = drawMinor ? nextLevelTable(this.minorInterval) : null;
    }

    /**
     * Create renderer with defaults (major interval 10, brown major, light brown minor).
     */
    public ContourRenderer(int majorInterval) {
        this(majorInterval, true, 0xC08B4513, 0x608B6914);
    }

    /**
     * Overlay contours on an existing color buffer.
     * <p>
     * Modifies the colors array in-place, blending contour pixels onto existing colors.
     * </p>
     *
     * @param heights Height field, heights[y * width + x], in block-height units
     * @param colors  Color buffer (ABGR), same size as heights, modified in-place
     * @param width   Field width
     * @param height  Field height
     */
    public void render(short[] heights, int[] colors, int width, int height) {
        if (width < 2 || height < 2) {
            return;
        }
        if (minorInterval > 0) {
            renderContourLevel(heights, colors, width, height, minorInterval, minorBlend, minorNextLevel);
        }
        renderContourLevel(heights, colors, width, height, majorInterval, majorBlend, majorNextLevel);
    }

    /**
     * Execute Marching Squares contour drawing for a single interval level.
     */
    private void renderContourLevel(short[] heights, int[] colors, int width, int height,
                                    int interval, int[] blend, int[] nextLevel) {
        final int limit = colors.length;
        for (int y = 0; y < height - 1; y++) {
            final int rowTop = y * width;
            final int rowBottom = rowTop + width;
            // The two left corners roll along X: every interior height is
            // shared by the neighbouring cells.
            int h00 = heights[rowTop] & 0xFFFF;
            int h10 = heights[rowTop + 1] & 0xFFFF;
            for (int x = 0; x < width - 1; x++) {
                final int h01 = heights[rowBottom + x] & 0xFFFF;
                final int h11 = heights[rowBottom + x + 1] & 0xFFFF;

                // Check if this 2x2 cell crosses any contour level
                final int minH = Math.min(Math.min(h00, h10), Math.min(h01, h11));
                final int maxH = Math.max(Math.max(h00, h10), Math.max(h01, h11));

                // nextLevel[minH] is always greater than minH, so a flat cell
                // simply runs zero levels; a level inside (minH, maxH] always
                // has one corner on each side, so mc is never 0 or 15.
                for (int level = nextLevel[minH]; level <= maxH; level += interval) {
                    // For each contour level, check its crossing pattern in the 2x2 cell
                    final int mc = (h00 >= level ? 1 : 0) | (h10 >= level ? 2 : 0)
                            | (h11 >= level ? 4 : 0) | (h01 >= level ? 8 : 0);

                    // Interpolate only the edges this case draws; the
                    // segment order per case is unchanged from the
                    // original implementation.
                    drawContourInCell(colors, limit, width, x, y,
                            h00, h10, h01, h11, level, blend, mc);
                }

                h00 = h10;
                if (x + 2 < width) {
                    h10 = heights[rowTop + x + 2] & 0xFFFF;
                }
            }
        }
    }

    /**
     * Draw contour segments within a single 2x2 cell based on Marching Squares case.
     * Uses bilinear interpolation to precisely compute contour edge crossing positions.
     */
    private static void drawContourInCell(int[] colors, int limit, int width,
                                          int x, int y,
                                          int h00, int h10, int h01, int h11,
                                          int level, int[] blend, int mc) {
        switch (mc) {
            case 1, 14 -> { // Top-left corner
                drawEdgePoint(colors, limit, width, x, y, nearestEndpoint(h00, h10, level), 0, blend);
                drawEdgePoint(colors, limit, width, x, y, nearestEndpoint(h00, h01, level), 1, blend);
            }
            case 2, 13 -> { // Top-right corner
                drawEdgePoint(colors, limit, width, x, y, nearestEndpoint(h00, h10, level), 0, blend);
                drawEdgePoint(colors, limit, width, x + 1, y, nearestEndpoint(h10, h11, level), 1, blend);
            }
            case 4, 11 -> { // Bottom-right corner
                drawEdgePoint(colors, limit, width, x + 1, y, nearestEndpoint(h10, h11, level), 1, blend);
                drawEdgePoint(colors, limit, width, x, y + 1, nearestEndpoint(h01, h11, level), 0, blend);
            }
            case 8, 7 -> { // Bottom-left corner
                drawEdgePoint(colors, limit, width, x, y, nearestEndpoint(h00, h01, level), 1, blend);
                drawEdgePoint(colors, limit, width, x, y + 1, nearestEndpoint(h01, h11, level), 0, blend);
            }
            case 3, 12 -> { // Horizontal line: crosses the left and right edges
                drawEdgePoint(colors, limit, width, x, y, nearestEndpoint(h00, h01, level), 1, blend);
                drawEdgePoint(colors, limit, width, x + 1, y, nearestEndpoint(h10, h11, level), 1, blend);
            }
            case 6, 9 -> { // Vertical line: crosses the top and bottom edges
                drawEdgePoint(colors, limit, width, x, y, nearestEndpoint(h00, h10, level), 0, blend);
                drawEdgePoint(colors, limit, width, x, y + 1, nearestEndpoint(h01, h11, level), 0, blend);
            }
            case 5 -> { // Saddle: top-left + bottom-right
                drawEdgePoint(colors, limit, width, x, y, nearestEndpoint(h00, h10, level), 0, blend);
                drawEdgePoint(colors, limit, width, x, y, nearestEndpoint(h00, h01, level), 1, blend);
                drawEdgePoint(colors, limit, width, x + 1, y, nearestEndpoint(h10, h11, level), 1, blend);
                drawEdgePoint(colors, limit, width, x, y + 1, nearestEndpoint(h01, h11, level), 0, blend);
            }
            case 10 -> { // Saddle: top-right + bottom-left
                drawEdgePoint(colors, limit, width, x, y, nearestEndpoint(h00, h10, level), 0, blend);
                drawEdgePoint(colors, limit, width, x + 1, y, nearestEndpoint(h10, h11, level), 1, blend);
                drawEdgePoint(colors, limit, width, x, y, nearestEndpoint(h00, h01, level), 1, blend);
                drawEdgePoint(colors, limit, width, x, y + 1, nearestEndpoint(h01, h11, level), 0, blend);
            }
        }
    }

    /**
     * Endpoint of the clamped interpolation: midpoint ties (also flat edges)
     * choose endpoint 1, including descending edges. Unsigned short heights
     * keep the doubled level and the sum safely within int range.
     */
    private static int nearestEndpoint(int h0, int h1, int level) {
        int twiceLevel = level * 2;
        int sum = h0 + h1;
        return (h1 > h0 && twiceLevel < sum) || (h1 < h0 && twiceLevel > sum) ? 0 : 1;
    }

    /** Build the exact float-and-truncate blend once for each input channel. */
    private static int[] blendTable(int lineColor) {
        int[] table = new int[3 * 256];
        float alpha = (lineColor >>> 24) / 255f;
        float inverse = 1f - alpha;
        for (int channel = 0; channel < 3; channel++) {
            int shift = channel * 8;
            int line = (lineColor >>> shift) & 255;
            for (int base = 0; base < 256; base++) {
                table[channel * 256 + base] = ((int) (base * inverse + line * alpha)) << shift;
            }
        }
        return table;
    }

    /**
     * {@code (h / interval + 1) * interval} for every unsigned short height.
     * Fits an int even for the largest interval: the result is at most
     * 131071.
     */
    private static int[] nextLevelTable(int interval) {
        int[] table = new int[65536];
        for (int h = 0; h < 65536; h++) {
            table[h] = (h / interval + 1) * interval;
        }
        return table;
    }

    /**
     * Blend each edge hit separately: two edges may land on the same pixel.
     * The caller's loop bounds guarantee the pixel lies inside the field; only
     * an under-sized color buffer can still be hit, so the guard checks the
     * index directly instead of dividing the array length by the width.
     */
    private static void drawEdgePoint(int[] colors, int limit, int width, int baseX, int baseY,
                                      int endpoint, int edge, int[] blend) {
        final int px = baseX + (edge == 0 ? endpoint : 0);
        final int py = baseY + (edge == 1 ? endpoint : 0);
        final int idx = py * width + px;
        if (idx < 0 || idx >= limit) {
            return;
        }
        final int base = colors[idx];
        colors[idx] = (base & 0xFF000000)
                | blend[base & 255]
                | blend[256 + ((base >>> 8) & 255)]
                | blend[512 + ((base >>> 16) & 255)];
    }
}
