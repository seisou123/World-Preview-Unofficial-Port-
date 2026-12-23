package caeruleusTait.world.preview.client.gui.widgets;

/** Clips the measure overlay's integer DDA samples, not its geometric endpoints. */
final class MeasureLineClipper {
    @FunctionalInterface
    interface PixelConsumer {
        void accept(int x, int y);
    }

    private MeasureLineClipper() {}

    /**
     * Visits exactly the original line's samples inside [left,right) x [top,bottom),
     * in their original order (including the two identical samples of a point).
     *
     * <p>The original rule is start + trunc(delta * i / steps), with
     * steps=max(1,abs(dx),abs(dy)) and i=0..steps. Re-clipping endpoints and
     * restarting that rule changes the minor-axis rounding. Instead, each axis
     * is monotone, so four binary searches find the intersection of its sample
     * index intervals. The major axis advances one pixel per sample: traversal
     * is bounded by the viewport's major-axis size, plus O(log steps) probes,
     * even when both endpoints are millions of pixels off screen.</p>
     *
     * @return number of visited samples; no per-sample objects are allocated
     */
    static long forEachVisible(int x0, int y0, int x1, int y1,
                               int left, int top, int right, int bottom, PixelConsumer consumer) {
        if (left >= right || top >= bottom
                || Math.max(x0, x1) < left || Math.min(x0, x1) >= right
                || Math.max(y0, y1) < top || Math.min(y0, y1) >= bottom) {
            return 0;
        }
        final long dx = (long) x1 - x0;
        final long dy = (long) y1 - y0;
        final long steps = Math.max(1L, Math.max(Math.abs(dx), Math.abs(dy)));
        // Negating a decreasing axis makes it increasing without changing its
        // truncation rule: -(start - floor(d*i/steps)) = -start + floor(d*i/steps).
        final long firstX = dx >= 0
                ? lowerBound(x0, dx, steps, left)
                : lowerBound(-(long) x0, -dx, steps, 1L - right);
        final long afterX = dx >= 0
                ? lowerBound(x0, dx, steps, right)
                : lowerBound(-(long) x0, -dx, steps, 1L - left);
        final long firstY = dy >= 0
                ? lowerBound(y0, dy, steps, top)
                : lowerBound(-(long) y0, -dy, steps, 1L - bottom);
        final long afterY = dy >= 0
                ? lowerBound(y0, dy, steps, bottom)
                : lowerBound(-(long) y0, -dy, steps, 1L - top);
        final long first = Math.max(firstX, firstY);
        final long after = Math.min(afterX, afterY);
        if (first >= after) return 0;
        for (long i = first; i < after; i++) {
            consumer.accept(coordinate(x0, dx, steps, i), coordinate(y0, dy, steps, i));
        }
        return after - first;
    }

    /** First index whose increasing-axis coordinate is >= target; steps+1 means none. */
    private static long lowerBound(long start, long delta, long steps, long target) {
        if (start >= target) return 0;
        if (start + delta < target) return steps + 1;
        long low = 0;
        long high = steps; // The endpoint is known to meet the target.
        while (low < high) {
            long middle = (low + high) >>> 1;
            if (start + scaledOffset(delta, middle, steps) < target) {
                low = middle + 1;
            } else {
                high = middle;
            }
        }
        return low;
    }

    private static int coordinate(int start, long delta, long steps, long index) {
        long offset = scaledOffset(Math.abs(delta), index, steps);
        return (int) (delta >= 0 ? start + offset : start - offset);
    }

    private static long scaledOffset(long magnitude, long index, long steps) {
        // Int endpoints allow deltas/indices up to 2^32-1. Their product fits
        // unsigned 64 bits, not necessarily signed long. Unsigned division
        // preserves the original truncation rule without int/long wrap artifacts.
        return Long.divideUnsigned(magnitude * index, steps);
    }
}
