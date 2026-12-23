package caeruleusTait.world.preview.backend.analysis;

import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceLocation;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static caeruleusTait.world.preview.backend.analysis.SeedSearchRankedHitsTest.oldGatherSort;
import static org.junit.jupiter.api.Assertions.*;

/** Service integration for bounded ranking only; fake samplers, queued callbacks, no sleeps/worldgen. */
@Timeout(30)
class SeedSearchRankedServiceTest {
    private static final ResourceLocation PLAINS = ResourceLocation.parse("minecraft:plains");
    private static final ResourceLocation VILLAGE = ResourceLocation.parse("minecraft:village_plains");

    @Test
    void serialRankingUsesWholeBudgetAndPreservesLineageTiesAndUncappedCount() throws Exception {
        int attempts = 97, limit = 5, radius = 256;
        BlockingQueue<Runnable> callbacks = new LinkedBlockingQueue<>();
        AtomicReference<SeedSearchResult> result = new AtomicReference<>();
        AtomicInteger created = new AtomicInteger(), closed = new AtomicInteger(), onHit = new AtomicInteger();
        List<SeedSearchResult.Ranked> gathered = new ArrayList<>();
        Set<Long> seeds = ConcurrentHashMap.newKeySet();
        var request = request(attempts, limit, true);
        try (var service = new SeedSearchService(1, callbacks::add)) {
            assertEquals(-1, service.hitCount());
            assertTrue(service.startSearch(request, seed -> {
                int ordinal = created.getAndIncrement();
                assertTrue(seeds.add(seed));
                // Later candidates include higher scores; ties cross the K boundary.
                BlockPos position = new BlockPos(((attempts - 1 - ordinal) % 9) * 16, 64, 0);
                double score = 50.0 + 50.0 * (1.0 - Math.abs((double) position.getX()) / radius);
                gathered.add(new SeedSearchResult.Ranked(seed, score, position));
                return new FixedProbe(position, closed);
            }, seed -> onHit.incrementAndGet(), result::set, null));
            Runnable complete = next(callbacks);
            assertEquals(attempts, created.get(), "retaining K must not stop the candidate budget");
            assertEquals(attempts, service.attemptCount());
            assertEquals(attempts, service.hitCount(), "count includes hits discarded from the retained K");
            assertEquals(attempts, closed.get());
            assertTrue(service.isSearching(), "queued completion still owns the handle");
            assertNull(result.get());
            complete.run();
            var multiple = assertInstanceOf(SeedSearchResult.Multiple.class, result.get());
            assertSame(request, multiple.request());
            assertEquals(oldGatherSort(gathered, limit), multiple.hits());
            assertThrows(UnsupportedOperationException.class, () -> multiple.hits().clear());
            assertEquals(0, onHit.get());
            assertEquals(-1, service.hitCount());
            assertFalse(service.isSearching());
            assertTrue(callbacks.isEmpty());
        }
    }

    @Test
    void parallelAllHitSearchKeepsFullBudgetAndCountsBeyondKUntilQueuedDelivery() throws Exception {
        int attempts = 101, writers = 4, limit = 3;
        CountDownLatch entered = new CountDownLatch(writers), release = new CountDownLatch(1);
        BlockingQueue<Runnable> callbacks = new LinkedBlockingQueue<>();
        AtomicInteger created = new AtomicInteger(), closed = new AtomicInteger(), onHit = new AtomicInteger();
        AtomicReference<SeedSearchResult> result = new AtomicReference<>();
        Set<Long> seeds = ConcurrentHashMap.newKeySet(), threads = ConcurrentHashMap.newKeySet();
        try (var service = new SeedSearchService(writers, callbacks::add)) {
            try {
                assertTrue(service.startSearch(request(attempts, limit, false), seed -> {
                    int ordinal = created.getAndIncrement();
                    assertTrue(seeds.add(seed));
                    threads.add(Thread.currentThread().threadId());
                    return new SeedSearchService.BiomeSampler() {
                        @Override
                        public boolean sampleContains(int x, int y, int z, ResourceLocation target) throws Exception {
                            if (ordinal < writers) {
                                entered.countDown();
                                assertTrue(release.await(5, TimeUnit.SECONDS));
                            }
                            return true;
                        }
                        @Override
                        public void close() { closed.incrementAndGet(); }
                    };
                }, seed -> onHit.incrementAndGet(), result::set, null));
                assertTrue(entered.await(5, TimeUnit.SECONDS), "all real evaluation writers must enter");
                assertEquals(0, service.hitCount());
                release.countDown();
                Runnable complete = next(callbacks);
                assertEquals(writers, threads.size());
                assertEquals(attempts, seeds.size());
                assertEquals(attempts, created.get());
                assertEquals(attempts, closed.get());
                assertEquals(attempts, service.attemptCount());
                assertEquals(attempts, service.hitCount());
                complete.run();
                var multiple = assertInstanceOf(SeedSearchResult.Multiple.class, result.get());
                assertEquals(limit, multiple.hits().size());
                assertEquals(limit, multiple.hits().stream().map(SeedSearchResult.Ranked::seed).distinct().count());
                assertTrue(multiple.hits().stream().allMatch(hit -> hit.score() == 100.0 && seeds.contains(hit.seed())));
                assertEquals(0, onHit.get());
            } finally {
                release.countDown();
            }
        }
    }

    @Test
    void failureBudgetStopStillAdmitsLateBetterHitIntoAlreadyFullHeap() throws Exception {
        CountDownLatch reserved = new CountDownLatch(2), releaseSpare = new CountDownLatch(1);
        CountDownLatch releaseWorker = new CountDownLatch(1), hitEntered = new CountDownLatch(1);
        CountDownLatch workerExited = new CountDownLatch(1), failuresReached = new CountDownLatch(1);
        BlockingQueue<Runnable> callbacks = new LinkedBlockingQueue<>();
        AtomicInteger created = new AtomicInteger(), closed = new AtomicInteger();
        AtomicReference<SeedSearchResult> result = new AtomicReference<>();
        AtomicReference<Long> lateSeed = new AtomicReference<>();
        try (var service = new SeedSearchService(2, callbacks::add)) {
            var field = SeedSearchService.class.getDeclaredField("executor");
            field.setAccessible(true);
            var executor = (ExecutorService) field.get(service);
            try {
                // Keep the spare and future worker reserved until the coordinator
                // has filled K and parked inside its slow, highest-scoring probe.
                executor.execute(() -> awaitReserved(reserved, releaseSpare));
                executor.execute(() -> awaitReserved(reserved, releaseWorker));
                assertTrue(reserved.await(5, TimeUnit.SECONDS));
                assertTrue(service.startSearch(request(100, 2, true), seed -> {
                    int ordinal = created.incrementAndGet();
                    if (ordinal <= 2) return new FixedProbe(new BlockPos(128, 64, 0), closed);
                    if (ordinal == 3) {
                        lateSeed.set(seed);
                        return new FixedProbe(new BlockPos(0, 64, 0), closed) {
                            @Override
                            public BlockPos nearestStructure(Set<ResourceLocation> types, BlockPos anchor, int radius) throws Exception {
                                hitEntered.countDown();
                                assertTrue(workerExited.await(5, TimeUnit.SECONDS));
                                return super.nearestStructure(types, anchor, radius);
                            }
                        };
                    }
                    if (ordinal == 13) failuresReached.countDown();
                    throw new IllegalStateException("intentional failure-budget candidate");
                }, seed -> fail("multi-hit must not call onHit"), result::set, null));
                assertTrue(hitEntered.await(5, TimeUnit.SECONDS));
                assertEquals(2, service.hitCount());
                releaseWorker.countDown();
                assertTrue(failuresReached.await(5, TimeUnit.SECONDS));
                // Only the aborting worker can run this sentinel. Its execution
                // proves stop was published before the slow result is released.
                executor.execute(workerExited::countDown);
                Runnable complete = next(callbacks);
                assertEquals(13, created.get(), "K did not stop the search; failure budget did");
                assertEquals(13, service.attemptCount());
                assertEquals(3, service.hitCount(), "late in-flight hit is counted even after stop");
                assertEquals(3, closed.get());
                complete.run();
                var multiple = assertInstanceOf(SeedSearchResult.Multiple.class, result.get());
                assertEquals(2, multiple.hits().size());
                assertEquals(lateSeed.get().longValue(), multiple.hits().getFirst().seed());
                assertEquals(100.0, multiple.hits().getFirst().score());
            } finally {
                releaseSpare.countDown();
                releaseWorker.countDown();
                workerExited.countDown();
            }
        }
    }

    @Test
    void singleHitStillUsesWinnerCallbackWithoutRecordingRankedHits() throws Exception {
        BlockingQueue<Runnable> callbacks = new LinkedBlockingQueue<>();
        AtomicInteger created = new AtomicInteger(), hitCallbacks = new AtomicInteger();
        AtomicReference<SeedSearchResult> result = new AtomicReference<>();
        try (var service = new SeedSearchService(1, callbacks::add)) {
            assertTrue(service.startSearch(request(99, 1, false), seed -> {
                created.incrementAndGet();
                return (x, y, z, target) -> true;
            }, seed -> hitCallbacks.incrementAndGet(), result::set, null));
            Runnable complete = next(callbacks);
            assertEquals(1, created.get());
            assertEquals(1, service.attemptCount());
            assertEquals(0, service.hitCount(), "single-hit winner never enters ranked accumulation");
            complete.run();
            assertInstanceOf(SeedSearchResult.Hit.class, result.get());
            assertEquals(1, hitCallbacks.get());
            assertTrue(callbacks.isEmpty());
        }
    }

    @Test
    void zeroRankedHitsStillReportsMiss() throws Exception {
        BlockingQueue<Runnable> callbacks = new LinkedBlockingQueue<>();
        AtomicReference<SeedSearchResult> result = new AtomicReference<>();
        try (var service = new SeedSearchService(1, callbacks::add)) {
            assertTrue(service.startSearch(request(11, 5, false), seed -> (x, y, z, target) -> false,
                    seed -> fail("no hit expected"), result::set, null));
            Runnable complete = next(callbacks);
            assertEquals(11, service.attemptCount());
            assertEquals(0, service.hitCount());
            complete.run();
            assertInstanceOf(SeedSearchResult.Miss.class, result.get());
        }
    }

    private static SeedSearchRequest request(int attempts, int hits, boolean structure) {
        SearchCriterion criterion = structure ? new SearchCriterion.Structure(VILLAGE, 256)
                : new SearchCriterion.Biome(PLAINS, 0, 0);
        return new SeedSearchRequest("minecraft:overworld", new BlockPos(0, 64, 0), 64,
                0, 0, 0, 0, 4, "ranked-service", attempts, List.of(criterion), hits);
    }

    private static Runnable next(BlockingQueue<Runnable> callbacks) throws InterruptedException {
        Runnable callback = callbacks.poll(5, TimeUnit.SECONDS);
        assertNotNull(callback, "terminal dispatch must be queued within the deadline");
        return callback;
    }

    private static void awaitReserved(CountDownLatch entered, CountDownLatch release) {
        entered.countDown();
        try {
            assertTrue(release.await(10, TimeUnit.SECONDS));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError(e);
        }
    }

    private static class FixedProbe implements SeedSearchService.BiomeSampler, SeedSearchService.StructureProbe {
        private final BlockPos position;
        private final AtomicInteger closed;
        FixedProbe(BlockPos position, AtomicInteger closed) { this.position = position; this.closed = closed; }
        @Override
        public boolean sampleContains(int x, int y, int z, ResourceLocation target) { return false; }
        @Override
        public BlockPos nearestStructure(Set<ResourceLocation> types, BlockPos anchor, int radius) throws Exception { return position; }
        @Override
        public void close() { closed.incrementAndGet(); }
    }
}
