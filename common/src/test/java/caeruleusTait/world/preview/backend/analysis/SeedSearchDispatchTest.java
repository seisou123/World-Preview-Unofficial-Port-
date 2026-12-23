package caeruleusTait.world.preview.backend.analysis;

import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceLocation;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

import static caeruleusTait.world.preview.backend.analysis.SeedSearchFixtures.*;
import static org.junit.jupiter.api.Assertions.*;

/** Main-queue ordering and winner short-circuit regressions; no timing sleeps. */
class SeedSearchDispatchTest {
    private static final class MainQueue implements Executor {
        final BlockingQueue<Runnable> events = new LinkedBlockingQueue<>();

        @Override
        public void execute(Runnable command) {
            events.add(command);
        }

        Runnable next() throws InterruptedException {
            Runnable event = events.poll(5, TimeUnit.SECONDS);
            assertNotNull(event, "search must dispatch its next event");
            return event;
        }

        void drain() {
            Runnable event;
            while ((event = events.poll()) != null) event.run();
        }
    }

    @Test
    void cancelledRunQueuedProgressCannotReachReplacement() throws Exception {
        MainQueue main = new MainQueue();
        CountDownLatch enteredA = new CountDownLatch(1);
        CountDownLatch enteredB = new CountDownLatch(1);
        CountDownLatch releaseA = new CountDownLatch(1);
        CountDownLatch releaseB = new CountDownLatch(1);
        List<Integer> progressA = new ArrayList<>();
        List<Integer> progressB = new ArrayList<>();
        AtomicInteger completedA = new AtomicInteger();
        AtomicReference<SeedSearchResult> resultB = new AtomicReference<>();
        try (var service = new SeedSearchService(1, main)) {
            try {
                assertTrue(service.startSearch(biomeRequest(PLAINS, 1, 1), seed -> {
                    enteredA.countDown();
                    assertTrue(releaseA.await(5, TimeUnit.SECONDS));
                    return (x, y, z, target) -> true;
                }, seed -> fail("old hit must be discarded"), result -> completedA.incrementAndGet(), progressA::add));
                assertTrue(enteredA.await(5, TimeUnit.SECONDS));
                service.cancel();
                assertTrue(service.startSearch(biomeRequest(RARE, 1, 1), seed -> {
                    enteredB.countDown();
                    assertTrue(releaseB.await(5, TimeUnit.SECONDS));
                    return (x, y, z, target) -> false;
                }, seed -> fail("replacement should miss"), resultB::set, progressB::add));
                assertTrue(enteredB.await(5, TimeUnit.SECONDS));
                main.drain();
                assertEquals(List.of(), progressA, "already queued old progress must be rejected at delivery");
                assertEquals(List.of(1), progressB);

                releaseA.countDown();
                releaseB.countDown();
                main.next().run();
                main.next().run();
                assertEquals(0, completedA.get(), "superseded completion must not target the new run");
                assertInstanceOf(SeedSearchResult.Miss.class, resultB.get());
            } finally {
                releaseA.countDown();
                releaseB.countDown();
            }
        }
    }

    @Test
    void progressDrainedAfterCompletionIsDiscarded() throws Exception {
        MainQueue main = new MainQueue();
        AtomicInteger progress = new AtomicInteger();
        AtomicInteger completed = new AtomicInteger();
        try (var service = new SeedSearchService(1, main)) {
            assertTrue(service.startSearch(biomeRequest(RARE, 1, 1),
                    seed -> (x, y, z, target) -> false, seed -> {},
                    result -> completed.incrementAndGet(), attempts -> progress.incrementAndGet()));
            Runnable oldProgress = main.next();
            main.next().run(); // Complete before the previously queued progress.
            oldProgress.run();
            assertEquals(1, completed.get());
            assertEquals(0, progress.get());
            assertFalse(service.isSearching());
        }
    }

    @Test
    void cancellationWhileHitIsQueuedDeliversOneCancelledAndNoHit() throws Exception {
        MainQueue main = new MainQueue();
        AtomicInteger hits = new AtomicInteger();
        List<SeedSearchResult> completed = new ArrayList<>();
        try (var service = new SeedSearchService(1, main)) {
            assertTrue(service.startSearch(biomeRequest(PLAINS, 1, 1),
                    seed -> (x, y, z, target) -> true, seed -> hits.incrementAndGet(),
                    completed::add, attempts -> {}));
            main.next().run(); // progress
            Runnable hit = main.next();
            service.cancel();
            hit.run();
            main.drain();
            assertEquals(0, hits.get());
            assertEquals(1, completed.size());
            assertInstanceOf(SeedSearchResult.Cancelled.class, completed.get(0));
            assertFalse(service.isSearching());
        }
    }

    @Test
    void cancellationWhileRankedResultIsQueuedAlsoDeliversCancelled() throws Exception {
        MainQueue main = new MainQueue();
        AtomicReference<SeedSearchResult> completed = new AtomicReference<>();
        try (var service = new SeedSearchService(1, main)) {
            assertTrue(service.startSearch(biomeRequest(PLAINS, 1, 2),
                    seed -> (x, y, z, target) -> true, seed -> {}, completed::set, attempts -> {}));
            main.next().run();
            Runnable result = main.next();
            service.cancel();
            result.run();
            assertInstanceOf(SeedSearchResult.Cancelled.class, completed.get());
        }
    }

    @Test
    void singleHitWinnerStopsLongProbeWithoutCancellingWinningRun() throws Exception {
        CountDownLatch loserEntered = new CountDownLatch(1);
        CountDownLatch completed = new CountDownLatch(1);
        AtomicInteger created = new AtomicInteger();
        AtomicInteger closed = new AtomicInteger();
        AtomicInteger hitCallbacks = new AtomicInteger();
        AtomicInteger completeCallbacks = new AtomicInteger();
        AtomicBoolean loserStopped = new AtomicBoolean();
        AtomicReference<SeedSearchResult> result = new AtomicReference<>();
        class Probe implements SeedSearchService.BiomeSampler, SeedSearchService.StructureProbe {
            final boolean loser;
            Probe(boolean loser) { this.loser = loser; }

            @Override
            public boolean sampleContains(int x, int y, int z, ResourceLocation biome) { return false; }

            @Override
            public BlockPos nearestStructure(Set<ResourceLocation> types, BlockPos anchor, int radius) {
                throw new AssertionError("must use the cancellable probe");
            }

            @Override
            public BlockPos nearestStructure(Set<ResourceLocation> types, BlockPos anchor, int radius,
                                             BooleanSupplier stopped) throws Exception {
                if (!loser) {
                    assertTrue(loserEntered.await(5, TimeUnit.SECONDS));
                    return anchor.offset(8, 0, 8);
                }
                loserEntered.countDown();
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                while (!stopped.getAsBoolean() && System.nanoTime() < deadline) {
                    Thread.onSpinWait();
                }
                loserStopped.set(stopped.getAsBoolean());
                if (loserStopped.get()) throw new CancellationException("winner made this probe redundant");
                return null;
            }

            @Override
            public void close() { closed.incrementAndGet(); }
        }
        var request = new SeedSearchRequest("minecraft:overworld", new BlockPos(0, 64, 0), 64,
                0, 16, 0, 16, 16, "test", 100,
                List.of(new SearchCriterion.Structure(ResourceLocation.parse("minecraft:village_plains"), 128)), 1);
        try (var service = new SeedSearchService(null, 2)) {
            assertTrue(service.startSearch(request, seed -> new Probe(created.incrementAndGet() == 1),
                    seed -> hitCallbacks.incrementAndGet(), value -> {
                        result.set(value);
                        completeCallbacks.incrementAndGet();
                        completed.countDown();
                    }, attempts -> {}));
            assertTrue(completed.await(8, TimeUnit.SECONDS));
            assertTrue(loserStopped.get(), "winner must propagate into another worker's long-running probe");
            assertInstanceOf(SeedSearchResult.Hit.class, result.get(), "internal stop is not user cancellation");
            assertEquals(1, hitCallbacks.get());
            assertEquals(1, completeCallbacks.get());
            assertEquals(2, created.get(), "winner must stop spending the remaining budget");
            assertEquals(created.get(), closed.get(), "both winner and interrupted loser must close");
        }
    }
}
