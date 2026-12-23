package caeruleusTait.world.preview.client.gui.widgets;

import org.junit.jupiter.api.Test;

import java.math.BigInteger;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

class MeasureLineClipperTest {
    private record Pixel(int x, int y) {}
    private record Rect(int left, int top, int right, int bottom) {
        boolean contains(int x, int y) {
            return x >= left && x < right && y >= top && y < bottom;
        }
    }

    @Test
    void exhaustiveSmallLinesMatchTheOriginalFullRasterThenScissorOracle() {
        Rect viewport = new Rect(-2, -1, 4, 3);
        // All octants, reversed endpoints, zero-length lines and every edge/corner.
        for (int x0 = -6; x0 <= 6; x0++) for (int y0 = -6; y0 <= 6; y0++) {
            for (int x1 = -6; x1 <= 6; x1++) for (int y1 = -6; y1 <= 6; y1++) {
                assertEquals(originalOracle(x0, y0, x1, y1, viewport),
                        clipped(x0, y0, x1, y1, viewport),
                        "line (" + x0 + "," + y0 + ") -> (" + x1 + "," + y1 + ")");
            }
        }
    }

    @Test
    void randomizedTranslatedViewportsMatchTheOriginalPixelOrderAndMultiplicity() {
        Random random = new Random(0x4d454153555245L);
        for (int n = 0; n < 1200; n++) {
            int left = random.nextInt(401) - 200, top = random.nextInt(401) - 200;
            Rect viewport = new Rect(left, top, left + random.nextInt(80) + 1, top + random.nextInt(60) + 1);
            int x0 = random.nextInt(1001) - 500, y0 = random.nextInt(1001) - 500;
            int x1 = random.nextInt(1001) - 500, y1 = random.nextInt(1001) - 500;
            assertEquals(originalOracle(x0, y0, x1, y1, viewport), clipped(x0, y0, x1, y1, viewport));
        }
    }

    @Test
    void clippingDoesNotRestartTheMinorAxisRoundingPhase() {
        // Original at x=0 is y=0. Re-starting at that clipped endpoint would
        // incorrectly put x=1 at y=0 rather than the original sample's y=1.
        Rect viewport = new Rect(0, 0, 5, 4);
        assertEquals(List.of(new Pixel(0, 0), new Pixel(1, 1), new Pixel(2, 1),
                        new Pixel(3, 2), new Pixel(4, 2)),
                clipped(-3, -1, 5, 3, viewport));
    }

    @Test
    void halfOpenScissorEdgesEmptyViewportsAndPointMultiplicityStayUnchanged() {
        Rect viewport = new Rect(0, 0, 4, 3);
        assertEquals(List.of(new Pixel(0, 0), new Pixel(0, 0)), clipped(0, 0, 0, 0, viewport));
        assertTrue(clipped(4, 0, 4, 2, viewport).isEmpty());
        assertTrue(clipped(0, 3, 3, 3, viewport).isEmpty());
        assertEquals(originalOracle(-5, 0, 8, 0, viewport), clipped(-5, 0, 8, 0, viewport));
        assertEquals(originalOracle(0, 8, 0, -5, viewport), clipped(0, 8, 0, -5, viewport));
        assertTrue(clipped(-5, -5, 8, 8, new Rect(2, 2, 2, 8)).isEmpty());
        assertTrue(clipped(-5, -5, 8, 8, new Rect(2, 9, 8, 8)).isEmpty());
    }

    @Test
    void extremeIntEndpointsUseTheSameTruncationRuleWithoutMultiplicationOverflow() {
        Rect viewport = new Rect(-15, -10, 19, 13);
        int[][] lines = {
                {Integer.MIN_VALUE, -20, Integer.MAX_VALUE, 20},
                {Integer.MAX_VALUE, 20, Integer.MIN_VALUE, -20},
                {Integer.MIN_VALUE, 20, Integer.MAX_VALUE, -20},
                {-20, Integer.MIN_VALUE, 20, Integer.MAX_VALUE},
                {20, Integer.MAX_VALUE, -20, Integer.MIN_VALUE},
                {Integer.MIN_VALUE, Integer.MIN_VALUE, Integer.MAX_VALUE, Integer.MAX_VALUE},
                {Integer.MAX_VALUE, Integer.MIN_VALUE, Integer.MIN_VALUE, Integer.MAX_VALUE}
        };
        for (int[] line : lines) {
            assertEquals(bigIntegerOracleByMajorAxis(line, viewport),
                    clipped(line[0], line[1], line[2], line[3], viewport));
        }
    }

    @Test
    void traversalAndRejectionStayBoundedByTheViewportNotTheOffscreenLineLength() {
        Rect viewport = new Rect(11, 17, 865, 497);
        assertTimeoutPreemptively(Duration.ofSeconds(5), () -> {
            // Each line would require billions of iterations without index clipping.
            for (int repeat = 0; repeat < 100; repeat++) {
                checkBound(Integer.MIN_VALUE, 200, Integer.MAX_VALUE, 400, viewport);
                checkBound(Integer.MAX_VALUE, 400, Integer.MIN_VALUE, 200, viewport);
                checkBound(100, Integer.MIN_VALUE, 300, Integer.MAX_VALUE, viewport);
                checkBound(Integer.MIN_VALUE, Integer.MIN_VALUE, Integer.MAX_VALUE, Integer.MAX_VALUE, viewport);
                checkBound(Integer.MIN_VALUE, Integer.MAX_VALUE, Integer.MAX_VALUE, Integer.MIN_VALUE, viewport);
                assertEquals(0, MeasureLineClipper.forEachVisible(
                        Integer.MIN_VALUE, -100, Integer.MAX_VALUE, -10,
                        viewport.left, viewport.top, viewport.right, viewport.bottom,
                        (x, y) -> fail("A wholly off-screen line must submit no pixels")));
            }
        });
    }

    private static void checkBound(int x0, int y0, int x1, int y1, Rect viewport) {
        AtomicLong submissions = new AtomicLong();
        long count = MeasureLineClipper.forEachVisible(x0, y0, x1, y1,
                viewport.left, viewport.top, viewport.right, viewport.bottom, (x, y) -> {
                    assertTrue(viewport.contains(x, y));
                    submissions.incrementAndGet();
                });
        long dx = Math.abs((long) x1 - x0), dy = Math.abs((long) y1 - y0);
        int bound = dx >= dy ? viewport.right - viewport.left : viewport.bottom - viewport.top;
        assertTrue(count <= bound, "each major-axis pixel may be visited at most once");
        assertEquals(count, submissions.get());
    }

    private static List<Pixel> clipped(int x0, int y0, int x1, int y1, Rect viewport) {
        var result = new ArrayList<Pixel>();
        long count = MeasureLineClipper.forEachVisible(x0, y0, x1, y1,
                viewport.left, viewport.top, viewport.right, viewport.bottom,
                (x, y) -> result.add(new Pixel(x, y)));
        assertEquals(result.size(), count);
        return result;
    }

    /** Literal old algorithm; these small inputs never overflow its int multiplication. */
    private static List<Pixel> originalOracle(int x0, int y0, int x1, int y1, Rect viewport) {
        int dx = x1 - x0, dy = y1 - y0;
        int steps = Math.max(1, Math.max(Math.abs(dx), Math.abs(dy)));
        var result = new ArrayList<Pixel>();
        for (int i = 0; i <= steps; i++) {
            int x = x0 + dx * i / steps, y = y0 + dy * i / steps;
            if (viewport.contains(x, y)) result.add(new Pixel(x, y));
        }
        return result;
    }

    /** Independent wide-integer oracle: enumerate visible major coordinates, not the whole line. */
    private static List<Pixel> bigIntegerOracleByMajorAxis(int[] line, Rect viewport) {
        long dx = (long) line[2] - line[0], dy = (long) line[3] - line[1];
        boolean xMajor = Math.abs(dx) >= Math.abs(dy);
        long steps = Math.max(Math.abs(dx), Math.abs(dy));
        long delta = xMajor ? dx : dy;
        int start = xMajor ? line[0] : line[1];
        int min = xMajor ? viewport.left : viewport.top;
        int max = xMajor ? viewport.right : viewport.bottom;
        var result = new ArrayList<Pixel>();
        for (int offset = 0; offset < max - min; offset++) {
            int major = delta >= 0 ? min + offset : max - 1 - offset;
            long index = delta >= 0 ? (long) major - start : (long) start - major;
            if (index < 0 || index > steps) continue;
            BigInteger i = BigInteger.valueOf(index), divisor = BigInteger.valueOf(steps);
            int x = BigInteger.valueOf(dx).multiply(i).divide(divisor)
                    .add(BigInteger.valueOf(line[0])).intValueExact();
            int y = BigInteger.valueOf(dy).multiply(i).divide(divisor)
                    .add(BigInteger.valueOf(line[1])).intValueExact();
            if (viewport.contains(x, y)) result.add(new Pixel(x, y));
        }
        return result;
    }
}
