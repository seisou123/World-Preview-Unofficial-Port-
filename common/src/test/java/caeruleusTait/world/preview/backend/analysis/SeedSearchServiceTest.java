package caeruleusTait.world.preview.backend.analysis;

import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceLocation;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import static caeruleusTait.world.preview.backend.analysis.SeedSearchFixtures.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Tests the core logic of SeedSearchService.
 * Fake implementations are injected through the SeedSearchService.SeedContextFactory
 * and BiomeSampler interfaces, so no real Minecraft world generation is involved.
 */
class SeedSearchServiceTest {

    private static final long TIMEOUT_SECONDS = 10;

    private SeedSearchService service;
    private CompletableFuture<SeedSearchResult> completion;
    private AtomicReference<Throwable> workerFailure;

    @BeforeEach
    void setUp() {
        completion = new CompletableFuture<>();
        workerFailure = new AtomicReference<>();
        service = new SeedSearchService(1, callback -> {
            try {
                callback.run();
            } catch (Throwable failure) {
                recordWorkerFailure(failure);
                throw failure;
            }
        });
    }

    @AfterEach
    void tearDown() {
        // Only the test thread closes the service; callbacks run on its worker.
        service.close();
        var failure = workerFailure.get();
        if (failure != null) {
            fail("Unexpected seed-search worker failure", failure);
        }
    }

    @Test
    @DisplayName("hit stops the search: the first hit ends it")
    void hitStopsFurtherSearch() throws Exception {
        var request = legacyRequest(PLAINS, 100);

        // Every seed resolves to the target biome, so the first candidate hits
        var factory = new FakeSamplerFactory(seed -> "minecraft:plains");

        assertTrue(startSearch(request, factory, seed -> {}));
        var result = awaitResult();

        assertNotNull(result);
        assertInstanceOf(SeedSearchResult.Hit.class, result);
        // A seed can be any long value, positive or negative
        assertNotEquals(0, ((SeedSearchResult.Hit) result).seed());
    }

    @Test
    @DisplayName("reports a Miss once the attempt limit is reached")
    void missAfterMaxAttempts() throws Exception {
        var request = legacyRequest(RARE, 10);

        var factory = new FakeSamplerFactory(seed -> "minecraft:desert");

        assertTrue(startSearch(request, factory, seed -> {}));
        var result = awaitResult();

        assertNotNull(result);
        assertInstanceOf(SeedSearchResult.Miss.class, result);
    }

    @Test
    @DisplayName("cancel stops the search without injecting a seed")
    void cancelStopsSearch() throws Exception {
        var request = legacyRequest(RARE, 100);

        var hitRef = new AtomicLong(-1);
        var factory = new FakeSamplerFactory(seed -> {
            service.cancel();
            return "minecraft:desert";
        });

        assertTrue(startSearch(request, factory, hitRef::set));
        var result = awaitResult();

        assertNotNull(result);
        assertInstanceOf(SeedSearchResult.Cancelled.class, result);
        assertEquals(-1, hitRef.get());
    }

    @Test
    @DisplayName("a duplicate request is rejected")
    void rejectsDuplicateRequest() throws Exception {
        var request = legacyRequest(PLAINS, 100);
        var samplerEntered = new CountDownLatch(1);
        var releaseSampler = new CountDownLatch(1);
        SeedSearchService.SeedContextFactory factory = seed -> (x, y, z, target) -> {
            samplerEntered.countDown();
            assertTrue(releaseSampler.await(TIMEOUT_SECONDS, TimeUnit.SECONDS),
                    "Timed out waiting for the test to release the sampler");
            return false;
        };

        try {
            assertTrue(startSearch(request, factory, seed -> {}));
            assertTrue(samplerEntered.await(TIMEOUT_SECONDS, TimeUnit.SECONDS),
                    "The first request never entered its sampler");
            assertFalse(startSearch(request, factory, seed -> {}));
        } finally {
            service.cancel();
            // Always unblock the worker before @AfterEach calls service.close().
            releaseSampler.countDown();
        }
        awaitResult();
    }

    @Test
    @DisplayName("aborts early once consecutive failures exceed the threshold")
    void consecutiveFailuresEarlyAbort() throws Exception {
        var request = legacyRequest(RARE, 100);

        var factory = new FailingSamplerFactory();

        assertTrue(startSearch(request, factory, seed -> {}));
        var result = awaitResult();

        assertNotNull(result);
        assertInstanceOf(SeedSearchResult.Miss.class, result);
        // Should abort early after 10 consecutive failures
        assertTrue(factory.callCount.get() >= 10 && factory.callCount.get() <= 15);
    }

    @Test
    @DisplayName("BiomeSampler.close() is called")
    void samplerCloseIsCalled() throws Exception {
        var request = legacyRequest(RARE, 3);

        var factory = new CloseTrackingSamplerFactory();

        assertTrue(startSearch(request, factory, seed -> {}));
        var result = awaitResult();

        assertNotNull(result);
        // Every candidate seed must close its sampler
        assertTrue(factory.closeCount.get() >= 1, "BiomeSampler.close() must be called");
    }

    // ========== Test helpers ==========

    private boolean startSearch(SeedSearchRequest request, SeedSearchService.SeedContextFactory factory,
                                Consumer<Long> onHit) {
        // These fakes use identifier sampling only. Observe creation, sampling and
        // resource cleanup so production's failure-budget handling cannot hide a test bug.
        return service.startSearch(request, seed -> {
            var sampler = onWorker(() -> factory.createSampler(seed));
            return new SeedSearchService.BiomeSampler() {
                @Override
                public boolean sampleContains(int x, int y, int z, ResourceLocation target) throws Exception {
                    return onWorker(() -> sampler.sampleContains(x, y, z, target));
                }

                @Override
                public void close() throws Exception {
                    onWorker(() -> {
                        sampler.close();
                        return null;
                    });
                }
            };
        }, onHit, completion::complete, attempts -> {});
    }

    private SeedSearchResult awaitResult() throws Exception {
        // TimeoutException fails the test; no assumptions, polling or timing delay.
        return completion.get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
    }

    private <T> T onWorker(Callable<T> action) throws Exception {
        try {
            return action.call();
        } catch (SimulatedSamplingException expected) {
            // Only the failure-budget fixture deliberately throws this exact type.
            throw expected;
        } catch (Throwable failure) {
            recordWorkerFailure(failure);
            throw failure;
        }
    }

    private void recordWorkerFailure(Throwable failure) {
        workerFailure.compareAndSet(null, failure);
        completion.completeExceptionally(failure);
    }

    /** Fake seed-context factory that injects results through the BiomeSampler interface. */
    private static class FakeSamplerFactory implements SeedSearchService.SeedContextFactory {
        private final java.util.function.LongFunction<String> biomeFn;
        FakeSamplerFactory(java.util.function.LongFunction<String> biomeFn) {
            this.biomeFn = biomeFn;
        }
        @Override
        public SeedSearchService.BiomeSampler createSampler(long seed) {
            var targetBiome = ResourceLocation.parse(biomeFn.apply(seed));
            return (x, y, z, target) -> target.equals(targetBiome);
        }
    }

    private static final class SimulatedSamplingException extends RuntimeException {
        SimulatedSamplingException() {
            super("simulated error");
        }
    }

    // Helper: a factory whose samplers always throw
    private static class FailingSamplerFactory implements SeedSearchService.SeedContextFactory {
        final AtomicInteger callCount = new AtomicInteger(0);
        @Override
        public SeedSearchService.BiomeSampler createSampler(long seed) {
            callCount.incrementAndGet();
            return (x, y, z, target) -> { throw new SimulatedSamplingException(); };
        }
    }

    // Helper: a factory that tracks close() calls
    private static class CloseTrackingSamplerFactory implements SeedSearchService.SeedContextFactory {
        final AtomicInteger closeCount = new AtomicInteger(0);
        @Override
        public SeedSearchService.BiomeSampler createSampler(long seed) {
            return new SeedSearchService.BiomeSampler() {
                @Override
                public boolean sampleContains(int x, int y, int z, ResourceLocation target) {
                    return false; // never matches
                }
                @Override
                public void close() {
                    closeCount.incrementAndGet();
                }
            };
        }
    }

    @Test
    @DisplayName("seeds do not repeat within one search")
    void seedsAreUniqueWithinSearch() throws Exception {
        var request = legacyRequest(RARE, 20);

        var seedsSeen = new java.util.concurrent.ConcurrentHashMap<Long, Boolean>();
        var factory = new SeedSearchService.SeedContextFactory() {
            @Override
            public SeedSearchService.BiomeSampler createSampler(long seed) {
                seedsSeen.put(seed, true);
                return (x, y, z, target) -> false; // never match
            }
        };

        assertTrue(startSearch(request, factory, seed -> {}));
        var result = awaitResult();

        assertNotNull(result);
        // Each seed appears once, so the deduplicated set size equals the seed count
        assertEquals(20, seedsSeen.size());
    }

    @Test
    @DisplayName("SeedSearchRequest rejects an invalid viewport")
    void requestRejectsInvalidViewport() {
        assertThrows(IllegalArgumentException.class, () -> new SeedSearchRequest(
                ResourceLocation.parse("minecraft:plains"), "minecraft:overworld",
                new BlockPos(0, 64, 0), 64,
                100, -100, -100, 100, 4, "test", 100, 0, 0 // viewMinX > viewMaxX
        ));
        assertThrows(IllegalArgumentException.class, () -> new SeedSearchRequest(
                ResourceLocation.parse("minecraft:plains"), "minecraft:overworld",
                new BlockPos(0, 64, 0), 64,
                -100, 100, 100, -100, 4, "test", 100, 0, 0 // viewMinZ > viewMaxZ
        ));
    }
}
