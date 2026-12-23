package caeruleusTait.world.preview.backend.storage;

import com.sun.management.ThreadMXBean;
import org.junit.jupiter.api.Test;

import java.lang.management.ManagementFactory;
import java.util.Arrays;
import java.util.Locale;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** Same source against either main; opt in with WP_SITE_WATER_AB=true. No Minecraft/GPU bootstrap. */
class SiteWaterDistancesABBenchTest {
    private static final BooleanSupplier NOT_CANCELLED = () -> false;
    private static final int MIN_X = -577, MIN_Z = -641;
    private enum Density { SPARSE, DENSE_WITH_HOLES, ALL_WATER }

    @Test
    void exactDistanceFieldTimeAndAllocation() {
        assumeTrue("true".equalsIgnoreCase(System.getenv("WP_SITE_WATER_AB")), "set WP_SITE_WATER_AB=true");
        int warmups = Math.max(1, Integer.getInteger("worldpreview.siteWaterAB.warmups", 6));
        int repeats = Math.max(1, Integer.getInteger("worldpreview.siteWaterAB.repeats", 9));
        ThreadMXBean bean = allocationBean();
        long thread = Thread.currentThread().threadId();
        // 1153 = 1024 quart span at radius 2048 + two 64-quart water margins + 1.
        for (int[] size : new int[][]{{257, 193}, {1153, 1153}}) {
            for (Density density : Density.values()) {
                measure(size[0], size[1], density, warmups, repeats, bean, thread);
            }
        }
    }

    private static void measure(int width, int depth, Density density, int warmups, int repeats,
                                ThreadMXBean bean, long thread) {
        int[] seeds = seedIndices(width, depth, density);
        boolean[] occupied = new boolean[width * depth];
        for (int seed : seeds) occupied[seed] = true;
        int[] expected = oracle(width, depth, density, seeds, occupied);
        long expectedChecksum = 1;
        for (int value : expected) expectedChecksum = 31 * expectedChecksum + value;

        long[] setupTime = new long[repeats], computeTime = new long[repeats];
        long[] setupBytes = new long[repeats], computeBytes = new long[repeats];
        long[] checksums = new long[warmups + repeats];
        for (int round = 0; round < checksums.length; round++) {
            long beforeSetup = allocated(bean, thread);
            long start = System.nanoTime();
            SiteWaterDistances field = new SiteWaterDistances(MIN_X, MIN_Z, width, depth);
            for (int seed : seeds) field.add(MIN_X + seed % width, MIN_Z + seed / width);
            long setupElapsed = System.nanoTime() - start;
            long afterSetup = allocated(bean, thread);

            start = System.nanoTime();
            boolean complete = field.compute(NOT_CANCELLED);
            long computeElapsed = System.nanoTime() - start;
            long afterCompute = allocated(bean, thread);

            assertTrue(complete);
            long checksum = 1;
            for (int z = 0; z < depth; z++) for (int x = 0; x < width; x++) {
                int actual = field.squaredBlocks(MIN_X + x, MIN_Z + z);
                int wanted = expected[z * width + x];
                if (wanted != actual) fail(density + " round=" + round + " cell=" + x + "," + z
                        + " expected=" + wanted + " actual=" + actual);
                checksum = 31 * checksum + actual;
            }
            assertEquals(expectedChecksum, checksum);
            checksums[round] = checksum;
            if (round >= warmups) {
                int i = round - warmups;
                setupTime[i] = setupElapsed;
                computeTime[i] = computeElapsed;
                setupBytes[i] = delta(beforeSetup, afterSetup);
                computeBytes[i] = delta(afterSetup, afterCompute);
            }
        }
        System.out.printf(Locale.ROOT, "[site-water-ab] size=%dx%d density=%s seeds=%d warmups=%d repeats=%d "
                        + "setup[construct+add]=%s compute=%s roundChecksums=%s%n",
                width, depth, density, seeds.length, warmups, repeats,
                stats(setupTime, setupBytes), stats(computeTime, computeBytes), Arrays.toString(checksums));
    }

    private static int[] seedIndices(int width, int depth, Density density) {
        if (density == Density.SPARSE) {
            // Intermittent rows and tail bits, non-uniform spacing, and both outer edges.
            int[] seeds = new int[17];
            for (int i = 0; i < 16; i++) {
                int x = (i * 293) % width, z = (i * 157) % depth;
                seeds[i] = z * width + x;
            }
            seeds[16] = width * depth - 1;
            return seeds;
        }
        int[] seeds = new int[width * depth];
        int used = 0;
        for (int z = 0; z < depth; z++) for (int x = 0; x < width; x++) {
            if (density == Density.DENSE_WITH_HOLES && ((x + z * 3) & 7) == 0) continue;
            seeds[used++] = z * width + x;
        }
        return used == seeds.length ? seeds : Arrays.copyOf(seeds, used);
    }

    private static int[] oracle(int width, int depth, Density density, int[] seeds, boolean[] occupied) {
        int[] result = new int[width * depth];
        for (int z = 0; z < depth; z++) for (int x = 0; x < width; x++) {
            int i = z * width + x;
            if (occupied[i]) continue;
            if (density == Density.DENSE_WITH_HOLES) {
                // A wet cardinal neighbour proves distance exactly one quart:
                // zero is impossible at a dry cell and no positive distance is smaller.
                assertTrue((x > 0 && occupied[i - 1]) || (x + 1 < width && occupied[i + 1])
                        || (z > 0 && occupied[i - width]) || (z + 1 < depth && occupied[i + width]),
                        "dense fixture must certify an adjacent seed for every hole");
                result[i] = 16;
            } else {
                int best = Integer.MAX_VALUE;
                for (int seed : seeds) {
                    int dx = x - seed % width, dz = z - seed / width;
                    best = Math.min(best, 16 * (dx * dx + dz * dz));
                }
                result[i] = best;
            }
        }
        return result;
    }

    private static ThreadMXBean allocationBean() {
        try {
            if (ManagementFactory.getThreadMXBean() instanceof ThreadMXBean bean
                    && bean.isThreadAllocatedMemorySupported()) {
                if (!bean.isThreadAllocatedMemoryEnabled()) bean.setThreadAllocatedMemoryEnabled(true);
                return bean;
            }
        } catch (UnsupportedOperationException | SecurityException ignored) {
            // Time and exact parity are available without allocation accounting.
        }
        return null;
    }

    private static long allocated(ThreadMXBean bean, long thread) {
        return bean == null ? -1 : bean.getThreadAllocatedBytes(thread);
    }

    private static long delta(long before, long after) {
        return before < 0 || after < before ? -1 : after - before;
    }

    private static String stats(long[] nanos, long[] bytes) {
        Arrays.sort(nanos);
        Arrays.sort(bytes);
        return String.format(Locale.ROOT, "minMs=%.6f,medianMs=%.6f,minThreadBytes=%s,medianThreadBytes=%s",
                nanos[0] / 1_000_000.0, median(nanos) / 1_000_000.0,
                bytes[0] < 0 ? "n/a" : Long.toString(bytes[0]),
                bytes[0] < 0 ? "n/a" : String.format(Locale.ROOT, "%.1f", median(bytes)));
    }

    private static double median(long[] sorted) {
        int mid = sorted.length / 2;
        return sorted.length % 2 == 0 ? sorted[mid - 1] / 2.0 + sorted[mid] / 2.0 : sorted[mid];
    }
}
