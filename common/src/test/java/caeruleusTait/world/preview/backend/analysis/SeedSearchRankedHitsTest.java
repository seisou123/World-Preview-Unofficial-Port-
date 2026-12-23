package caeruleusTait.world.preview.backend.analysis;

import net.minecraft.core.BlockPos;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.SplittableRandom;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/** Pure ranking tests: the oracle gathers everything and uses the old stable sort. */
class SeedSearchRankedHitsTest {
    private static final double[] SPECIAL_SCORES = {
            Double.NEGATIVE_INFINITY, -Double.MAX_VALUE, -1.0, -Double.MIN_VALUE,
            -0.0, 0.0, Double.MIN_VALUE, 1.0, Double.MAX_VALUE, Double.POSITIVE_INFINITY,
            Double.NaN, Double.longBitsToDouble(0x7ff0000000000001L),
            Double.longBitsToDouble(0xfff8000000000001L)
    };

    @Test
    void validatesLimitAndStartsEmpty() {
        for (int limit : new int[]{Integer.MIN_VALUE, -1, 0, 33, Integer.MAX_VALUE}) {
            assertThrows(IllegalArgumentException.class, () -> new SeedSearchRankedHits(limit));
        }
        for (int limit : new int[]{1, 2, 5, 10, 32}) {
            var hits = new SeedSearchRankedHits(limit);
            assertEquals(0, hits.totalCount());
            assertEquals(List.of(), hits.snapshot());
            assertThrows(UnsupportedOperationException.class,
                    () -> hits.snapshot().add(new SeedSearchResult.Ranked(1, 1)));
        }
    }

    @Test
    void everyPrefixMatchesIndependentGatherSortIncludingSpecialDoubles() {
        double[] ascending = new double[96], descending = new double[96], tied = new double[96];
        double[] random = new double[384];
        Arrays.fill(tied, 7.0);
        SplittableRandom rng = new SplittableRandom(0x72616e6bL);
        for (int i = 0; i < ascending.length; i++) {
            ascending[i] = i - 48;
            descending[i] = 48 - i;
        }
        for (int i = 0; i < random.length; i++) {
            random[i] = i % 3 == 0 ? SPECIAL_SCORES[i % SPECIAL_SCORES.length]
                    : Double.longBitsToDouble(rng.nextLong());
        }
        for (int limit : new int[]{1, 2, 5, 10, 32}) {
            for (double[] scores : new double[][]{ascending, descending, tied, SPECIAL_SCORES, random}) {
                var hits = new SeedSearchRankedHits(limit);
                List<SeedSearchResult.Ranked> gathered = new ArrayList<>();
                for (int i = 0; i < scores.length; i++) {
                    BlockPos position = i % 2 == 0 ? new BlockPos(i, 64, -i) : null;
                    var hit = new SeedSearchResult.Ranked(i, scores[i], position);
                    assertEquals(i, hits.add(hit.seed(), hit.score(), hit.structurePos()));
                    gathered.add(hit);
                    assertEquals(i + 1, hits.totalCount());
                    assertEquals(oldGatherSort(gathered, limit), hits.snapshot());
                    for (var retained : hits.snapshot()) {
                        var original = gathered.get((int) retained.seed());
                        assertSame(original.structurePos(), retained.structurePos());
                        assertEquals(Double.doubleToRawLongBits(original.score()),
                                Double.doubleToRawLongBits(retained.score()));
                    }
                }
            }
        }
    }

    @Test
    void tiesKeepOriginalRecordOrderAcrossEvictionsAndDoNotDeduplicateSeeds() {
        var hits = new SeedSearchRankedHits(3);
        List<SeedSearchResult.Ranked> gathered = new ArrayList<>();
        double[] scores = {4, 4, 4, 4, 9, 4, 8, 8, 9, 9, 9, 10};
        for (int i = 0; i < scores.length; i++) {
            var hit = new SeedSearchResult.Ranked(42, scores[i], new BlockPos(i, 0, 0));
            gathered.add(hit);
            hits.add(hit.seed(), hit.score(), hit.structurePos());
            assertEquals(oldGatherSort(gathered, 3), hits.snapshot());
        }
        assertEquals(scores.length, hits.totalCount(), "duplicate removal belongs to the seed source");
    }

    @Test
    void snapshotsAreImmutableDetachedAndDoNotSealTheAccumulator() {
        var hits = new SeedSearchRankedHits(2);
        hits.add(1, 1, null);
        hits.add(2, 2, null);
        List<SeedSearchResult.Ranked> before = hits.snapshot();
        assertThrows(UnsupportedOperationException.class, () -> before.remove(0));
        assertThrows(UnsupportedOperationException.class,
                () -> before.set(0, new SeedSearchResult.Ranked(9, 9)));
        hits.add(3, 0, null); // Counted even though it cannot enter the heap.
        hits.add(4, 3, null); // Recording after a snapshot is still allowed.
        assertEquals(List.of(new SeedSearchResult.Ranked(2, 2), new SeedSearchResult.Ranked(1, 1)), before);
        assertEquals(List.of(new SeedSearchResult.Ranked(4, 3), new SeedSearchResult.Ranked(2, 2)), hits.snapshot());
        assertEquals(4, hits.totalCount());
    }

    @Test
    void largeHitCountIsIndependentOfRetainedCapacity() throws ReflectiveOperationException {
        var hits = new SeedSearchRankedHits(32);
        List<SeedSearchResult.Ranked> gathered = new ArrayList<>();
        for (int i = 0; i < 50_000; i++) {
            double score = i % 97;
            gathered.add(new SeedSearchResult.Ranked(i, score));
            hits.add(i, score, null);
        }
        assertEquals(50_000, hits.totalCount());
        assertEquals(32, hits.snapshot().size());
        assertEquals(oldGatherSort(gathered, 32), hits.snapshot());
        // Inspect retained storage as well as output size: truncating only at
        // snapshot time would otherwise satisfy this test while keeping all H.
        var storage = SeedSearchRankedHits.class.getDeclaredField("worstFirst");
        storage.setAccessible(true);
        assertEquals(32, ((java.util.Collection<?>) storage.get(hits)).size());
    }

    @Test
    @Timeout(30)
    void concurrentWritersMatchOldStableSortInActualRecordOrder() throws Exception {
        int writers = 4, perWriter = 257;
        for (boolean allTied : new boolean[]{true, false}) {
            for (int limit : new int[]{5, 32}) {
                var hits = new SeedSearchRankedHits(limit);
                var recorded = new SeedSearchResult.Ranked[writers * perWriter];
                CountDownLatch ready = new CountDownLatch(writers), start = new CountDownLatch(1);
                Set<Long> writerThreads = ConcurrentHashMap.newKeySet();
                var pool = Executors.newFixedThreadPool(writers);
                List<Future<?>> tasks = new ArrayList<>();
                try {
                    for (int writer = 0; writer < writers; writer++) {
                        final int id = writer;
                        tasks.add(pool.submit(() -> {
                            writerThreads.add(Thread.currentThread().threadId());
                            ready.countDown();
                            assertTrue(start.await(5, TimeUnit.SECONDS));
                            for (int i = 0; i < perWriter; i++) {
                                long seed = (long) id * perWriter + i;
                                double score = allTied ? 1.0 : SPECIAL_SCORES[(i + id) % SPECIAL_SCORES.length];
                                var hit = new SeedSearchResult.Ranked(seed, score, new BlockPos(id, 64, i));
                                // No external serialization: this returned ticket witnesses
                                // the aggregator's actual add linearization, not call-start order.
                                int order = hits.add(hit.seed(), hit.score(), hit.structurePos());
                                recorded[order] = hit;
                                if (i % 16 == 0) {
                                    List<SeedSearchResult.Ranked> snapshot = hits.snapshot();
                                    assertTrue(snapshot.size() <= limit);
                                    for (int j = 1; j < snapshot.size(); j++) {
                                        assertTrue(Double.compare(snapshot.get(j - 1).score(), snapshot.get(j).score()) >= 0);
                                    }
                                }
                            }
                            return null;
                        }));
                    }
                    assertTrue(ready.await(5, TimeUnit.SECONDS));
                    start.countDown();
                    for (Future<?> task : tasks) task.get(5, TimeUnit.SECONDS);
                    assertEquals(writers, writerThreads.size());
                    assertTrue(Arrays.stream(recorded).allMatch(java.util.Objects::nonNull));
                    assertEquals(recorded.length, hits.totalCount());
                    assertEquals(oldGatherSort(Arrays.asList(recorded), limit), hits.snapshot());
                } finally {
                    start.countDown();
                    pool.shutdownNow();
                    assertTrue(pool.awaitTermination(5, TimeUnit.SECONDS), "writers must shut down within the deadline");
                }
            }
        }
    }

    /** Deliberately no heap/selection logic: the exact old gather, stable sort, truncate algorithm. */
    static List<SeedSearchResult.Ranked> oldGatherSort(List<SeedSearchResult.Ranked> gathered, int limit) {
        List<SeedSearchResult.Ranked> sorted = new ArrayList<>(gathered);
        sorted.sort(Comparator.comparingDouble(SeedSearchResult.Ranked::score).reversed());
        return List.copyOf(sorted.subList(0, Math.min(sorted.size(), limit)));
    }
}
