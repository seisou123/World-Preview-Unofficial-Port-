package caeruleusTait.world.preview.backend.analysis;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

import java.lang.management.ManagementFactory;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Opt-in, single-thread allocation/time comparison of the pure accumulation +
 * finish stage. No Service, sampling, worldgen, cache, rendering or end-to-end
 * speedup claim. Enable explicitly with worldpreview.seedRankedHitsBench=true
 * in the test JVM; optional worldpreview.seedRankedHitsBench.repeats=20 or 40.
 */
class SeedSearchRankedHitsBenchTest {
    private static volatile long blackhole;

    @Test
    void benchmarkPureAggregatorAllocationAndTimeAgainstOldCopyOnWriteGatherSort() {
        Assumptions.assumeTrue(Boolean.getBoolean("worldpreview.seedRankedHitsBench"),
                "opt-in pure aggregator allocation/time comparison; not worldgen");
        int repeats = Integer.getInteger("worldpreview.seedRankedHitsBench.repeats", 40);
        assertTrue(repeats == 20 || repeats == 40);
        var bean = ManagementFactory.getPlatformMXBean(com.sun.management.ThreadMXBean.class);
        Assumptions.assumeTrue(bean != null && bean.isThreadAllocatedMemorySupported(),
                "thread allocation measurement requires a supporting JVM");
        boolean wasEnabled = bean.isThreadAllocatedMemoryEnabled();
        if (!wasEnabled) bean.setThreadAllocatedMemoryEnabled(true);
        try {
            for (int attempts : new int[]{100, 500, 4096}) {
                for (int limit : new int[]{5, 32}) {
                    benchmark(bean, attempts, limit, "mixed", repeats);
                }
            }
            // The replacement-heavy and reject-heavy extremes at the UI budget.
            benchmark(bean, 500, 5, "ascending", repeats);
            benchmark(bean, 500, 5, "ties", repeats);
        } finally {
            if (!wasEnabled) bean.setThreadAllocatedMemoryEnabled(false);
        }
    }

    private static void benchmark(com.sun.management.ThreadMXBean bean, int attempts, int limit,
                                  String distribution, int repeats) {
        double[] scores = new double[attempts];
        for (int i = 0; i < attempts; i++) {
            scores[i] = switch (distribution) {
                case "ascending" -> i;
                case "ties" -> 1.0;
                default -> switch (i % 53) {
                    case 0 -> Double.NaN;
                    case 1 -> Double.POSITIVE_INFINITY;
                    case 2 -> Double.NEGATIVE_INFINITY;
                    case 3 -> -0.0;
                    case 4 -> 0.0;
                    default -> (i * 37) % 101;
                };
            };
        }
        List<SeedSearchResult.Ranked> expected = oldCopyOnWriteGatherSort(scores, limit);
        long[][] times = new long[2][repeats], bytes = new long[2][repeats];
        for (int run = -8; run < repeats; run++) {
            // Alternate execution order so one implementation is not always first.
            for (int turn = 0; turn < 2; turn++) {
                int implementation = (run + 8 + turn) & 1;
                long beforeBytes = bean.getThreadAllocatedBytes(Thread.currentThread().getId());
                long started = System.nanoTime();
                List<SeedSearchResult.Ranked> actual = implementation == 0
                        ? oldCopyOnWriteGatherSort(scores, limit) : boundedGatherSort(scores, limit);
                long elapsed = System.nanoTime() - started;
                long allocated = bean.getThreadAllocatedBytes(Thread.currentThread().getId()) - beforeBytes;
                assertEquals(expected, actual, "every measured result must match the old stable sort");
                assertTrue(allocated >= 0);
                long checksum = 1;
                for (var hit : actual) {
                    checksum = checksum * 31 + hit.seed();
                    checksum = checksum * 31 + Double.doubleToRawLongBits(hit.score());
                }
                blackhole = checksum;
                if (run >= 0) {
                    times[implementation][run] = elapsed;
                    bytes[implementation][run] = allocated;
                }
            }
        }
        for (int implementation = 0; implementation < 2; implementation++) {
            Arrays.sort(times[implementation]);
            Arrays.sort(bytes[implementation]);
            System.out.printf("SEED-RANKED-HITS implementation=%s hits=%d k=%d scores=%s repeats=%d minNs=%d medianNs=%d minBytes=%d medianBytes=%d checksum=%016x scope=pure-single-thread-aggregator-not-worldgen%n",
                    implementation == 0 ? "old-cow-gather-sort" : "bounded-ranked-heap",
                    attempts, limit, distribution, repeats,
                    times[implementation][0], times[implementation][repeats / 2],
                    bytes[implementation][0], bytes[implementation][repeats / 2], blackhole);
        }
    }

    /** The old allocation pattern, including one Ranked and one COW array copy per hit. */
    private static List<SeedSearchResult.Ranked> oldCopyOnWriteGatherSort(double[] scores, int limit) {
        List<SeedSearchResult.Ranked> gathered = new CopyOnWriteArrayList<>();
        for (int i = 0; i < scores.length; i++) {
            gathered.add(new SeedSearchResult.Ranked(i, scores[i], null));
        }
        List<SeedSearchResult.Ranked> sorted = new ArrayList<>(gathered);
        sorted.sort(Comparator.comparingDouble(SeedSearchResult.Ranked::score).reversed());
        return List.copyOf(sorted.subList(0, Math.min(sorted.size(), limit)));
    }

    private static List<SeedSearchResult.Ranked> boundedGatherSort(double[] scores, int limit) {
        var hits = new SeedSearchRankedHits(limit);
        for (int i = 0; i < scores.length; i++) {
            hits.add(i, scores[i], null);
        }
        return hits.snapshot();
    }
}
