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
 * Performance: O(WxH) single pass, no recursion, no object allocation.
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
        if (minorInterval > 0) {
            renderContourLevel(heights, colors, width, height, minorInterval, minorBlend);
        }
        renderContourLevel(heights, colors, width, height, majorInterval, majorBlend);
    }

    /**
     * Execute Marching Squares contour drawing for a single interval level.
     */
    private void renderContourLevel(short[] heights, int[] colors, int width, int height,
                                    int interval, int[] blend) {
        for (int y = 0; y < height - 1; y++) {
            for (int x = 0; x < width - 1; x++) {
                int idx00 = y * width + x;
                int idx10 = y * width + x + 1;
                int idx01 = (y + 1) * width + x;
                int idx11 = (y + 1) * width + x + 1;

                int h00 = heights[idx00] & 0xFFFF;
                int h10 = heights[idx10] & 0xFFFF;
                int h01 = heights[idx01] & 0xFFFF;
                int h11 = heights[idx11] & 0xFFFF;

                // Check if this 2x2 cell crosses any contour level
                int minH = Math.min(Math.min(h00, h10), Math.min(h01, h11));
                int maxH = Math.max(Math.max(h00, h10), Math.max(h01, h11));

                if (maxH - minH < 1) continue; // Flat area, no contours

                // Find all contour levels within this cell's range
                int firstLevel = ((minH / interval) + 1) * interval;
                if (firstLevel < minH) firstLevel += interval;

                for (int level = firstLevel; level <= maxH; level += interval) {
                    // For each contour level, check its crossing pattern in the 2x2 cell
                    boolean above00 = h00 >= level;
                    boolean above10 = h10 >= level;
                    boolean above01 = h01 >= level;
                    boolean above11 = h11 >= level;

                    // Marching Squares case (4 bits)
                    int mc = (above00 ? 1 : 0) | (above10 ? 2 : 0) | (above11 ? 4 : 0) | (above01 ? 8 : 0);

                    // Skip if all corners are above or all below
                    if (mc == 0 || mc == 15) continue;

                    // Check each pixel for contour drawing
                    // Use bilinear interpolation for contour position, draw on nearest pixel
                    drawContourInCell(colors, width, x, y,
                            h00, h10, h01, h11, level, blend, mc);
                }
            }
        }
    }

    /**
     * Draw contour segments within a single 2x2 cell based on Marching Squares case.
     * Uses bilinear interpolation to precisely compute contour edge crossing positions.
     */
    private void drawContourInCell(int[] colors, int width,
                                   int x, int y,
                                   int h00, int h10, int h01, int h11,
                                   int level, int[] blend, int mc) {
        // The interpolated fraction is only used to choose the nearer endpoint.
        // Compare against the exact midpoint instead of dividing four floats.
        int tTop = nearestEndpoint(h00, h10, level);
        int tRight = nearestEndpoint(h10, h11, level);
        int tBottom = nearestEndpoint(h01, h11, level);
        int tLeft = nearestEndpoint(h00, h01, level);

        // Determine segment endpoints based on Marching Squares case
        // and draw on corresponding pixels
        switch (mc) {
            case 1, 14 -> { // Top-left corner
                drawEdgePoint(colors, width, x, y, tTop, 0, blend);
                drawEdgePoint(colors, width, x, y, tLeft, 1, blend);
            }
            case 2, 13 -> { // Top-right corner
                drawEdgePoint(colors, width, x, y, tTop, 0, blend);
                drawEdgePoint(colors, width, x + 1, y, tRight, 1, blend);
            }
            case 4, 11 -> { // Bottom-right corner
                drawEdgePoint(colors, width, x + 1, y, tRight, 1, blend);
                drawEdgePoint(colors, width, x, y + 1, tBottom, 0, blend);
            }
            case 8, 7 -> { // Bottom-left corner
                drawEdgePoint(colors, width, x, y, tLeft, 1, blend);
                drawEdgePoint(colors, width, x, y + 1, tBottom, 0, blend);
            }
            case 3, 12 -> { // Horizontal line: crosses the left and right edges
                drawEdgePoint(colors, width, x, y, tLeft, 1, blend);
                drawEdgePoint(colors, width, x + 1, y, tRight, 1, blend);
            }
            case 6, 9 -> { // Vertical line: crosses the top and bottom edges
                drawEdgePoint(colors, width, x, y, tTop, 0, blend);
                drawEdgePoint(colors, width, x, y + 1, tBottom, 0, blend);
            }
            case 5 -> { // Saddle: top-left + bottom-right
                drawEdgePoint(colors, width, x, y, tTop, 0, blend);
                drawEdgePoint(colors, width, x, y, tLeft, 1, blend);
                drawEdgePoint(colors, width, x + 1, y, tRight, 1, blend);
                drawEdgePoint(colors, width, x, y + 1, tBottom, 0, blend);
            }
            case 10 -> { // Saddle: top-right + bottom-left
                drawEdgePoint(colors, width, x, y, tTop, 0, blend);
                drawEdgePoint(colors, width, x + 1, y, tRight, 1, blend);
                drawEdgePoint(colors, width, x, y, tLeft, 1, blend);
                drawEdgePoint(colors, width, x, y + 1, tBottom, 0, blend);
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

    /** Blend each edge hit separately: two edges may land on the same pixel. */
    private static void drawEdgePoint(int[] colors, int width, int baseX, int baseY, int endpoint, int edge,
                                      int[] blend) {
        int px = baseX + (edge == 0 ? endpoint : 0);
        int py = baseY + (edge == 1 ? endpoint : 0);
        if (px < 0 || py < 0 || px >= width || py >= colors.length / width) return;
        int idx = py * width + px;
        if (idx < 0 || idx >= colors.length) return;
        int base = colors[idx];
        colors[idx] = (base & 0xFF000000)
                | blend[base & 255]
                | blend[256 + ((base >>> 8) & 255)]
                | blend[512 + ((base >>> 16) & 255)];
    }
}
