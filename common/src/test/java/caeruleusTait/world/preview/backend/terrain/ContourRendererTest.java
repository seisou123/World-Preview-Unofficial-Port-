package caeruleusTait.world.preview.backend.terrain;

import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.Random;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Regression tests for contour rendering on short height fields.
 * <p>
 * Heights are world-block units; the fields below sit above 255, pinning the
 * removal of the old byte height field that flattened all high terrain
 * (contour lines vanished above the clamp).
 * </p>
 * <p>
 * The landing-point tests below assert <em>where</em> a contour is drawn, not
 * merely that some pixel changed. A contour of a fixed level on a height field
 * that varies only along X is a vertical line at one column, so the marked
 * column must be identical in every row and must equal the bilinearly
 * interpolated crossing. A wrong interpolation edge (or an unclamped
 * interpolation parameter) smears the line along Y and moves the landing
 * point, which the older "some pixel changed" assertion could not see.
 * </p>
 */
class ContourRendererTest {

    private static final int W = 48;
    private static final int H = 32;
    private static final int WHITE = 0xFFFFFFFF;
    private static final int MAJOR = 0xC08B4513;
    private static final int MINOR = 0x608B6914;

    private static final int INTERVAL = 10;

    @Test
    void optimizedRendererMatchesFloatReferenceWithUnsignedHeightsAndArgb() {
        Random random = new Random(4424351);
        int[] intervals = {1, 2, 3, 5, 10, 20, 255, 256, 257, 32767, 65535, 65536};
        int[] boundaries = {0, 1, 2, 255, 256, 32767, 32768, 65534, 65535};
        for (int sample = 0; sample < 72; sample++) {
            int width = 1 + random.nextInt(6);
            int height = 1 + random.nextInt(6);
            short[] heights = new short[width * height];
            int[] expected = new int[heights.length];
            for (int i = 0; i < heights.length; i++) {
                heights[i] = (short) (sample % 2 == 0
                        ? boundaries[random.nextInt(boundaries.length)] : random.nextInt(65536));
                expected[i] = random.nextInt();
            }
            int[] actual = expected.clone();
            short[] originalHeights = heights.clone();
            int interval = intervals[sample % intervals.length];
            int major = random.nextInt();
            int minor = random.nextInt();
            boolean drawMinor = (sample & 2) != 0;
            if (drawMinor) referencePass(heights, expected, width, height, Math.max(1, interval / 5), minor);
            referencePass(heights, expected, width, height, interval, major);
            new ContourRenderer(interval, drawMinor, major, minor).render(heights, actual, width, height);
            assertArrayEquals(expected, actual, "unsigned-height/ARGB sample=" + sample);
            assertArrayEquals(originalHeights, heights, "height field must remain read-only");
        }
    }

    @Test
    void midpointTiesOnAscendingAndDescendingEdgesUseTheSecondEndpoint() {
        short[][] fields = {{0, 2, 0, 2}, {2, 0, 2, 0}};
        int once = 0xFF8899AA;
        int twice = 0xFF4C667F;
        int[][] expected = {{WHITE, twice, WHITE, twice}, {once, once, once, once}};
        for (int i = 0; i < fields.length; i++) {
            int[] colors = {WHITE, WHITE, WHITE, WHITE};
            new ContourRenderer(1, false, 0x80123456, 0).render(fields[i], colors, 2, 2);
            assertArrayEquals(expected[i], colors,
                    "midpoint uses endpoint 1; translucent hits also preserve their multiplicity");
        }
    }

    @Test
    void lookupBlendMatchesFloatTruncationForEveryChannelValue() {
        for (int alpha : new int[]{0, 1, 96, 128, 192, 254, 255}) {
            int width = 256;
            short[] heights = new short[width * 2];
            Arrays.fill(heights, width, heights.length, (short) 2);
            int[] expected = new int[heights.length];
            for (int i = 0; i < expected.length; i++) {
                int value = i & 255;
                expected[i] = ((255 - value) << 24) | (value << 16) | (value << 8) | value;
            }
            int[] actual = expected.clone();
            int line = (alpha << 24) | 0x00D531A7;
            referencePass(heights, expected, width, 2, 1, line);
            new ContourRenderer(1, false, line, 0).render(heights, actual, width, 2);
            assertArrayEquals(expected, actual, "per-channel float truncation, alpha=" + alpha);
        }
    }

    /** Original floating-point interpolation and per-hit blending, including saddle edge order. */
    private static void referencePass(short[] heights, int[] colors, int width, int height,
                                      int interval, int line) {
        int[][] edges = {{}, {0, 3}, {0, 1}, {3, 1}, {1, 2}, {0, 3, 1, 2}, {0, 2}, {3, 2},
                {3, 2}, {0, 2}, {0, 1, 3, 2}, {1, 2}, {3, 1}, {0, 1}, {0, 3}, {}};
        float alpha = (line >>> 24) / 255f;
        float inverse = 1f - alpha;
        for (int y = 0; y < height - 1; y++) {
            for (int x = 0; x < width - 1; x++) {
                int a = heights[y * width + x] & 65535;
                int b = heights[y * width + x + 1] & 65535;
                int c = heights[(y + 1) * width + x] & 65535;
                int d = heights[(y + 1) * width + x + 1] & 65535;
                int min = Math.min(Math.min(a, b), Math.min(c, d));
                int max = Math.max(Math.max(a, b), Math.max(c, d));
                for (int level = (min / interval + 1) * interval; level <= max; level += interval) {
                    int mc = (a >= level ? 1 : 0) | (b >= level ? 2 : 0)
                            | (d >= level ? 4 : 0) | (c >= level ? 8 : 0);
                    for (int edge : edges[mc]) {
                        int h0 = edge == 0 || edge == 3 ? a : edge == 1 ? b : c;
                        int h1 = edge == 0 ? b : edge == 3 ? c : d;
                        float t = h0 == h1 ? 0.5f : (float) (level - h0) / (float) (h1 - h0);
                        t = Math.max(0f, Math.min(1f, t));
                        int endpoint = t < 0.5f ? 0 : 1;
                        int px = x + (edge == 1 ? 1 : edge == 0 || edge == 2 ? endpoint : 0);
                        int py = y + (edge == 2 ? 1 : edge == 1 || edge == 3 ? endpoint : 0);
                        int idx = py * width + px;
                        int base = colors[idx];
                        int blended = base & 0xFF000000;
                        for (int shift = 0; shift < 24; shift += 8) {
                            int channel = (int) (((base >>> shift) & 255) * inverse
                                    + ((line >>> shift) & 255) * alpha);
                            blended |= channel << shift;
                        }
                        colors[idx] = blended;
                    }
                }
            }
        }
    }

    @Test
    void flatFieldDrawsNoContours() {
        short[] heights = new short[W * H];
        Arrays.fill(heights, (short) 300);
        int[] colors = new int[W * H];
        Arrays.fill(colors, WHITE);

        new ContourRenderer(INTERVAL, false, MAJOR, MINOR).render(heights, colors, W, H);

        for (int i = 0; i < colors.length; i++) {
            assertEquals(WHITE, colors[i], "flat field must stay untouched at index " + i);
        }
    }

    @Test
    void contourLandsOnInterpolatedColumnInEveryRow() {
        // Height varies only along X: 240 -> 381, so levels 250..380 are
        // crossed, most of them above the old 255 clamp. Each contour level is
        // a vertical line at a single column, hence the same column in every
        // row.
        final int base = 240;
        final int slope = 3;
        short[] heights = new short[W * H];
        for (int y = 0; y < H; y++) {
            for (int x = 0; x < W; x++) {
                heights[y * W + x] = (short) (base + slope * x);
            }
        }
        int[] colors = new int[W * H];
        Arrays.fill(colors, WHITE);

        new ContourRenderer(INTERVAL, false, MAJOR, MINOR).render(heights, colors, W, H);

        final int maxHeight = base + slope * (W - 1);
        Set<Integer> expected = landingColumns(base, slope, maxHeight);

        // Every row must mark exactly the interpolated columns: constant along
        // Y, varying with X. The unclamped/wrong-edge version marks a
        // different, wider column set that also drifts from row to row.
        for (int y = 0; y < H; y++) {
            Set<Integer> marked = new LinkedHashSet<>();
            for (int x = 0; x < W; x++) {
                if (colors[y * W + x] != WHITE) {
                    marked.add(x);
                }
            }
            assertEquals(expected, marked,
                    "contour landing columns in row " + y + " must be the interpolated crossings");
        }

        // The ramp crosses levels above the legacy 255 byte range; those
        // crossings must be drawn too.
        assertTrue(expected.contains(47),
                "the highest contour column (height " + (base + slope * 47) + ") must land at x=47");
    }

    @Test
    void contourLandsOnInterpolatedRowInEveryColumn() {
        // Height varies only along Y: each contour level is a horizontal line
        // at one row, spanning the full width.
        final int base = 100;
        final int slope = 3;
        short[] heights = new short[W * H];
        for (int y = 0; y < H; y++) {
            for (int x = 0; x < W; x++) {
                heights[y * W + x] = (short) (base + slope * y);
            }
        }
        int[] colors = new int[W * H];
        Arrays.fill(colors, WHITE);

        new ContourRenderer(INTERVAL, false, MAJOR, MINOR).render(heights, colors, W, H);

        final int maxHeight = base + slope * (H - 1);
        Set<Integer> expectedRows = landingColumns(base, slope, maxHeight);

        for (int y = 0; y < H; y++) {
            boolean rowDrawn = colors[y * W] != WHITE;
            assertEquals(expectedRows.contains(y), rowDrawn,
                    "row " + y + " must be drawn iff a contour level lands there");
            if (rowDrawn) {
                for (int x = 0; x < W; x++) {
                    assertTrue(colors[y * W + x] != WHITE,
                            "a horizontal contour must span the full width (row " + y + ", x " + x + ")");
                }
            }
        }
    }

    /**
     * Columns (or rows, when the ramp runs along Y) at which each contour level
     * of the given linear ramp lands, using the same bilinear rounding as
     * {@code drawEdgePoint}: the crossing lands on the nearer of the two cell
     * corners.
     */
    private static Set<Integer> landingColumns(int base, int slope, int maxHeight) {
        Set<Integer> result = new LinkedHashSet<>();
        int level = ((base / INTERVAL) + 1) * INTERVAL;
        if (level < base) {
            level += INTERVAL;
        }
        for (; level <= maxHeight; level += INTERVAL) {
            double position = (level - base) / (double) slope;
            int floor = (int) position;
            result.add((position - floor) < 0.5 ? floor : floor + 1);
        }
        return result;
    }
}
