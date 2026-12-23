package caeruleusTait.world.preview.backend.storage;

import java.util.Arrays;
import java.util.BitSet;
import java.util.function.BooleanSupplier;

/** Exact squared distance to the nearest water sample on a quart-coordinate grid. */
final class SiteWaterDistances {
    private static final int INF = 1_000_000_000;

    private final int minQuartX;
    private final int minQuartZ;
    private final int width;
    private final int depth;
    private BitSet waterSeeds;
    private int[] distances;

    SiteWaterDistances(int minQuartX, int minQuartZ, int width, int depth) {
        if (width <= 0 || depth <= 0) throw new IllegalArgumentException("dimensions must be positive");
        long size = (long) width * depth;
        if (size > Integer.MAX_VALUE) throw new IllegalArgumentException("rectangle is too large");
        this.minQuartX = minQuartX;
        this.minQuartZ = minQuartZ;
        this.width = width;
        this.depth = depth;
        this.waterSeeds = new BitSet((int) size);
    }

    void add(int quartX, int quartZ) {
        if (distances != null) throw new IllegalStateException("already computed");
        waterSeeds.set(index(quartX, quartZ));
    }

    boolean compute(BooleanSupplier cancelled) {
        if (distances != null) throw new IllegalStateException("already computed");
        // Freeze the seeds before invoking user code. Seeds added by the
        // callback stay available for a retry, but not for this attempt.
        long[] seeds = waterSeeds.toLongArray();
        int[] working = new int[width * depth];
        int lineLength = Math.max(width, depth);
        int[] f = new int[lineLength];
        int[] d = new int[lineLength];
        int[] sites = new int[lineLength];
        long[] starts = new long[lineLength];

        for (int z = 0; z < depth; z++) {
            if (cancelled.getAsBoolean()) return false;
            int offset = z * width;
            readSeedRow(seeds, offset, f, width);
            transform(f, d, sites, starts, width);
            System.arraycopy(d, 0, working, offset, width);
        }
        for (int x = 0; x < width; x++) {
            if (cancelled.getAsBoolean()) return false;
            for (int z = 0; z < depth; z++) f[z] = working[z * width + x];
            transform(f, d, sites, starts, depth);
            for (int z = 0; z < depth; z++) working[z * width + x] = d[z];
        }
        distances = working;
        waterSeeds = null;
        return true;
    }

    int squaredBlocks(int quartX, int quartZ) {
        if (distances == null) throw new IllegalStateException("not computed");
        int value = distances[index(quartX, quartZ)];
        return value == INF ? Integer.MAX_VALUE : value * 16;
    }

    private int index(int quartX, int quartZ) {
        long x = (long) quartX - minQuartX;
        long z = (long) quartZ - minQuartZ;
        if (x < 0 || x >= width || z < 0 || z >= depth) {
            throw new IndexOutOfBoundsException("quart coordinate outside rectangle");
        }
        return (int) z * width + (int) x;
    }

    /** Decode the immutable word snapshot directly into the existing row workspace. */
    private static void readSeedRow(long[] seeds, int offset, int[] row, int width) {
        for (int x = 0; x < width; ) {
            int index = offset + x;
            int word = index >>> 6, bit = index & 63;
            int count = Math.min(width - x, 64 - bit);
            int end = x + count;
            long mask = -1L >>> (64 - count);
            long bits = word < seeds.length ? (seeds[word] >>> bit) & mask : 0;
            if (bits == 0 || bits == mask) {
                Arrays.fill(row, x, end, bits == 0 ? INF : 0);
            } else {
                for (int i = x; i < end; i++, bits >>>= 1) row[i] = (bits & 1L) != 0 ? 0 : INF;
            }
            x = end;
        }
    }

    /** One-dimensional lower envelope of equal-curvature parabolas. */
    private static void transform(int[] f, int[] d, int[] sites, long[] starts, int length) {
        int k = -1;
        for (int q = 0; q < length; q++) {
            if (f[q] == INF) continue;
            long start = Long.MIN_VALUE;
            while (k >= 0) {
                int p = sites[k];
                long numerator = (long) f[q] + (long) q * q - f[p] - (long) p * p;
                start = Math.floorDiv(numerator, 2L * (q - p)) + 1;
                if (start > starts[k]) break;
                k--;
            }
            k++;
            sites[k] = q;
            starts[k] = k == 0 ? Long.MIN_VALUE : start;
        }
        if (k < 0) {
            Arrays.fill(d, 0, length, INF);
            return;
        }
        int envelope = 0;
        for (int x = 0; x < length; x++) {
            while (envelope < k && starts[envelope + 1] <= x) envelope++;
            long delta = (long) x - sites[envelope];
            long value = (long) f[sites[envelope]] + delta * delta;
            d[x] = value >= INF ? INF : (int) value;
        }
    }
}
