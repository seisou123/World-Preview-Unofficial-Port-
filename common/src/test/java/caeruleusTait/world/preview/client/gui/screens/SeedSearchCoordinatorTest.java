package caeruleusTait.world.preview.client.gui.screens;

import caeruleusTait.world.preview.backend.analysis.SearchCriterion;
import caeruleusTait.world.preview.backend.analysis.SeedSearchHistory;
import caeruleusTait.world.preview.backend.analysis.SeedSearchRequest;
import caeruleusTait.world.preview.backend.analysis.SeedSearchResult;
import caeruleusTait.world.preview.backend.analysis.SeedSearchService;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceLocation;
import org.junit.jupiter.api.Test;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;

/** Deterministic UI handoff tests: queued events are delivered only when explicitly drained. */
class SeedSearchCoordinatorTest {
    private static final SeedSearchService.SeedContextFactory FACTORY =
            seed -> (x, y, z, target) -> false;

    private static SeedSearchRequest request(int attempts) {
        return new SeedSearchRequest("minecraft:overworld", new BlockPos(0, 64, 0), 64,
                0, 16, 0, 16, 16, "context", attempts,
                List.of(new SearchCriterion.Biome(ResourceLocation.parse("minecraft:plains"), 0, 0)), 1);
    }

    private static class ControlledService extends SeedSearchService {
        final Queue<Runnable> mainQueue = new ArrayDeque<>();
        final List<Callbacks> runs = new ArrayList<>();
        boolean running;

        ControlledService() { super(null, 1); }

        @Override
        public synchronized boolean startSearch(SeedSearchRequest request, SeedContextFactory factory,
                                                 Consumer<Long> hit, Consumer<SeedSearchResult> complete,
                                                 Consumer<Integer> progress) {
            if (running) return false;
            running = true;
            runs.add(new Callbacks(complete, progress));
            return true;
        }

        @Override
        public boolean isSearching() { return running; }

        @Override
        public void cancel() { running = false; }

        void progress(int run, int attempts) {
            mainQueue.add(() -> runs.get(run).progress.accept(attempts));
        }

        void complete(int run, SeedSearchResult result) {
            mainQueue.add(() -> {
                if (run == runs.size() - 1) running = false;
                runs.get(run).complete.accept(result);
            });
        }

        void drain() {
            while (!mainQueue.isEmpty()) mainQueue.remove().run();
        }

        private record Callbacks(Consumer<SeedSearchResult> complete, Consumer<Integer> progress) { }
    }

    @Test
    void reattachChangesObserversButKeepsRequestLabelAndOnceOnlyEffects() {
        try (var service = new ControlledService()) {
            var coordinator = new SeedSearchCoordinator(service);
            coordinator.setFactory(FACTORY);
            var request = request(17);
            AtomicInteger originalScreen = new AtomicInteger();
            AtomicInteger newScreen = new AtomicInteger();
            AtomicInteger historyWrites = new AtomicInteger();
            AtomicInteger quickApply = new AtomicInteger();
            AtomicInteger hud = new AtomicInteger();
            List<Integer> progress = new ArrayList<>();
            SeedSearchHistory history = new SeedSearchHistory(null) {
                @Override
                public void record(String seed, String label) {
                    historyWrites.incrementAndGet();
                    super.record(seed, label);
                }
            };
            assertTrue(coordinator.start(request, "original plains", result -> {
                SeedSearchScreen.recordHits(history, result, "original plains");
                quickApply.incrementAndGet();
                hud.incrementAndGet();
            }, result -> originalScreen.incrementAndGet(), attempts -> fail("replaced progress observer")));
            assertSame(request, coordinator.metadata().request());
            service.progress(0, 2);
            coordinator.reattach(result -> newScreen.incrementAndGet(), progress::add);
            var hit = new SeedSearchResult.Hit(42L, 100, request, null);
            service.complete(0, hit);
            service.complete(0, hit); // duplicate delivery must not replay any terminal effect
            service.progress(0, 4);  // nor update a finished screen
            service.drain();

            assertEquals(0, originalScreen.get());
            assertEquals(1, newScreen.get());
            assertEquals(List.of(2), progress);
            assertSame(hit, coordinator.lastResult());
            assertEquals("original plains", coordinator.lastCriteria());
            assertEquals(17, coordinator.metadata().request().maxAttempts());
            assertEquals("original plains", history.byRecency().get(0).label);
            assertEquals(1, historyWrites.get());
            assertEquals(1, quickApply.get(), "quick-search intent survives a different observing screen");
            assertEquals(1, hud.get());

            coordinator.reattach(result -> fail("finished result is redisplayed, not completed again"), attempts -> {});
            service.complete(0, hit);
            service.drain();
            assertEquals(1, historyWrites.get());
            assertEquals(1, hud.get());
        }
    }

    @Test
    void cancelledRunEventsCannotReplaceNewRunMetadataOrInvokeItsObservers() {
        try (var service = new ControlledService()) {
            var coordinator = new SeedSearchCoordinator(service);
            coordinator.setFactory(FACTORY);
            AtomicInteger oldEffects = new AtomicInteger();
            AtomicInteger newEffects = new AtomicInteger();
            List<Integer> newProgress = new ArrayList<>();
            List<SeedSearchResult> results = new ArrayList<>();
            assertTrue(coordinator.start(request(10), "A", result -> oldEffects.incrementAndGet(),
                    result -> fail("superseded A completion"), attempts -> fail("superseded A progress")));
            service.progress(0, 2);
            service.complete(0, new SeedSearchResult.Cancelled());
            coordinator.cancel();
            var next = request(23);
            assertTrue(coordinator.start(next, "B", result -> newEffects.incrementAndGet(), results::add, newProgress::add));
            service.progress(1, 1);
            var miss = new SeedSearchResult.Miss();
            service.complete(1, miss);
            service.drain();

            assertEquals(0, oldEffects.get());
            assertEquals(1, newEffects.get());
            assertEquals(List.of(1), newProgress);
            assertEquals(List.of(miss), results);
            assertSame(miss, coordinator.lastResult());
            assertSame(next, coordinator.metadata().request());
            assertEquals("B", coordinator.lastCriteria());
        }
    }

    @Test
    void rejectedStartDoesNotReplaceAcceptedRunOrItsCompletionEffects() {
        try (var service = new ControlledService()) {
            var coordinator = new SeedSearchCoordinator(service);
            coordinator.setFactory(FACTORY);
            var accepted = request(10);
            AtomicInteger effects = new AtomicInteger();
            assertTrue(coordinator.start(accepted, "accepted", result -> effects.incrementAndGet(), result -> {}, attempts -> {}));
            assertFalse(coordinator.start(request(99), "rejected", result -> fail("rejected completion effect"),
                    result -> fail("rejected observer"), attempts -> fail("rejected progress")));
            assertSame(accepted, coordinator.metadata().request());
            service.complete(0, new SeedSearchResult.Miss());
            service.drain();
            assertEquals(1, effects.get());
            assertEquals("accepted", coordinator.lastCriteria());
        }
    }

    @Test
    void observerFailureStillRunsCompletionEffectsExactlyOnce() {
        try (var service = new ControlledService()) {
            var coordinator = new SeedSearchCoordinator(service);
            coordinator.setFactory(FACTORY);
            AtomicInteger effects = new AtomicInteger();
            assertTrue(coordinator.start(request(1), "label", result -> effects.incrementAndGet(),
                    result -> { throw new IllegalStateException("broken observer"); }, attempts -> {}));
            var result = new SeedSearchResult.Cancelled();
            service.complete(0, result);
            assertThrows(IllegalStateException.class, service::drain);
            assertSame(result, coordinator.lastResult());
            assertEquals(1, effects.get());
            service.complete(0, result);
            service.drain();
            assertEquals(1, effects.get());
        }
    }

    @Test
    void inlineProgressAndCompletionAreRecordedBeforeStartReturns() {
        var request = request(7);
        var miss = new SeedSearchResult.Miss();
        try (var service = new ControlledService() {
            @Override
            public synchronized boolean startSearch(SeedSearchRequest request, SeedContextFactory factory,
                                                     Consumer<Long> hit, Consumer<SeedSearchResult> complete,
                                                     Consumer<Integer> progress) {
                progress.accept(1);
                complete.accept(miss);
                return true;
            }
        }) {
            var coordinator = new SeedSearchCoordinator(service);
            coordinator.setFactory(FACTORY);
            List<String> events = new ArrayList<>();
            assertTrue(coordinator.start(request, "inline", result -> events.add("effect"),
                    result -> events.add("complete"), attempts -> events.add("progress:" + attempts)));
            assertEquals(List.of("progress:1", "effect", "complete"), events);
            assertSame(miss, coordinator.lastResult());
            assertSame(request, coordinator.metadata().request());
            assertEquals("inline", coordinator.lastCriteria());
        }
    }

    @Test
    void inlineCompletionStartingAnotherRunDoesNotGetOverwrittenWhenOuterStartReturns() {
        assertInlineReentrantStartPreservesNewRun(false);
    }

    @Test
    void inlineCompletionStartingAnotherRunDoesNotGetRolledBackWhenOuterStartThrows() {
        assertInlineReentrantStartPreservesNewRun(true);
    }

    private static void assertInlineReentrantStartPreservesNewRun(boolean throwAfterCompletion) {
        var root = new IllegalStateException("start failed after inline dispatch");
        try (var service = new ControlledService() {
            int starts;
            @Override
            public synchronized boolean startSearch(SeedSearchRequest request, SeedContextFactory factory,
                                                     Consumer<Long> hit, Consumer<SeedSearchResult> complete,
                                                     Consumer<Integer> progress) {
                if (starts++ == 0) {
                    complete.accept(new SeedSearchResult.Miss());
                    if (throwAfterCompletion) throw root;
                    return true;
                }
                return super.startSearch(request, factory, hit, complete, progress);
            }
        }) {
            var coordinator = new SeedSearchCoordinator(service);
            coordinator.setFactory(FACTORY);
            var first = request(1);
            var next = request(9);
            List<String> events = new ArrayList<>();
            java.util.function.BooleanSupplier start = () -> coordinator.start(first, "first", result -> {
                events.add("first-effect");
                assertTrue(coordinator.start(next, "next", second -> events.add("next-effect"),
                        second -> events.add("next-complete"), attempts -> events.add("next-progress")));
            }, result -> events.add("first-complete"), attempts -> fail("no first progress"));
            if (throwAfterCompletion) assertSame(root, assertThrows(IllegalStateException.class, start::getAsBoolean));
            else assertTrue(start.getAsBoolean());
            assertSame(next, coordinator.metadata().request(), "outer run must not overwrite or restore over reentrant run");
            assertNull(coordinator.lastResult());
            assertNull(coordinator.lastCriteria());
            assertTrue(coordinator.isRunning());
            service.progress(0, 1);
            var hit = new SeedSearchResult.Hit(5L, 100, next, null);
            service.complete(0, hit);
            service.drain();
            assertEquals(List.of("first-effect", "first-complete", "next-progress", "next-effect", "next-complete"), events);
            assertSame(hit, coordinator.lastResult());
            assertEquals("next", coordinator.lastCriteria());
        }
    }

    @Test
    void inlineCompletionObserverCanStartAnotherRunWithoutOuterCleanupRemovingIt() {
        try (var service = new ControlledService() {
            int starts;
            @Override
            public synchronized boolean startSearch(SeedSearchRequest request, SeedContextFactory factory,
                                                     Consumer<Long> hit, Consumer<SeedSearchResult> complete,
                                                     Consumer<Integer> progress) {
                if (starts++ == 0) {
                    complete.accept(new SeedSearchResult.Miss());
                    return true;
                }
                return super.startSearch(request, factory, hit, complete, progress);
            }
        }) {
            var coordinator = new SeedSearchCoordinator(service);
            coordinator.setFactory(FACTORY);
            var next = request(5);
            AtomicInteger secondCompleted = new AtomicInteger();
            assertTrue(coordinator.start(request(1), "first", result -> {}, result -> {
                assertTrue(coordinator.start(next, "observer-started", value -> {},
                        value -> secondCompleted.incrementAndGet(), attempts -> {}));
            }, attempts -> {}));
            assertSame(next, coordinator.metadata().request());
            service.complete(0, new SeedSearchResult.Miss());
            service.drain();
            assertEquals(1, secondCompleted.get());
            assertEquals("observer-started", coordinator.lastCriteria());
        }
    }

    @Test
    void startThrowRestoresPreviousRunningObserversAndMetadata() {
        var root = new IllegalStateException("start rejected with exception");
        try (var service = new ControlledService() {
            boolean first = true;
            @Override
            public synchronized boolean startSearch(SeedSearchRequest request, SeedContextFactory factory,
                                                     Consumer<Long> hit, Consumer<SeedSearchResult> complete,
                                                     Consumer<Integer> progress) {
                if (!first) throw root;
                first = false;
                return super.startSearch(request, factory, hit, complete, progress);
            }
        }) {
            var coordinator = new SeedSearchCoordinator(service);
            coordinator.setFactory(FACTORY);
            var accepted = request(10);
            List<String> events = new ArrayList<>();
            assertTrue(coordinator.start(accepted, "accepted", result -> events.add("effect"),
                    result -> events.add("complete"), attempts -> events.add("progress")));
            assertSame(root, assertThrows(IllegalStateException.class, () -> coordinator.start(request(99), "thrown",
                    result -> fail("thrown effects"), result -> fail("thrown completion"), attempts -> fail("thrown progress"))));
            assertSame(accepted, coordinator.metadata().request());
            service.progress(0, 2);
            service.complete(0, new SeedSearchResult.Miss());
            service.drain();
            assertEquals(List.of("progress", "effect", "complete"), events);
            assertEquals("accepted", coordinator.lastCriteria());
        }
    }

    @Test
    void rejectedOrThrowingStartRestoresPreviouslyCompletedResult() {
        for (boolean throwing : new boolean[]{false, true}) {
            var root = new IllegalStateException("start exception");
            try (var service = new ControlledService() {
                int calls;
                @Override
                public synchronized boolean startSearch(SeedSearchRequest request, SeedContextFactory factory,
                                                         Consumer<Long> hit, Consumer<SeedSearchResult> complete,
                                                         Consumer<Integer> progress) {
                    if (calls++ == 0) return super.startSearch(request, factory, hit, complete, progress);
                    if (throwing) throw root;
                    return false;
                }
            }) {
                var coordinator = new SeedSearchCoordinator(service);
                coordinator.setFactory(FACTORY);
                var accepted = request(3);
                assertTrue(coordinator.start(accepted, "completed", result -> {}, result -> {}, attempts -> {}));
                var hit = new SeedSearchResult.Hit(11L, 100, accepted, null);
                service.complete(0, hit);
                service.drain();
                java.util.function.BooleanSupplier rejected = () -> coordinator.start(request(8), "rejected",
                        result -> fail("rejected effects"), result -> fail("rejected completion"), attempts -> fail("rejected progress"));
                if (throwing) assertSame(root, assertThrows(IllegalStateException.class, rejected::getAsBoolean));
                else assertFalse(rejected.getAsBoolean());
                assertSame(hit, coordinator.lastResult());
                assertSame(accepted, coordinator.metadata().request());
                assertEquals("completed", coordinator.lastCriteria());
            }
        }
    }

    @Test
    void exceptionAfterInlineCompletionDoesNotEraseCompletedResult() {
        var root = new IllegalStateException("post-completion failure");
        var result = new SeedSearchResult.Miss();
        try (var service = new ControlledService() {
            @Override
            public synchronized boolean startSearch(SeedSearchRequest request, SeedContextFactory factory,
                                                     Consumer<Long> hit, Consumer<SeedSearchResult> complete,
                                                     Consumer<Integer> progress) {
                complete.accept(result);
                throw root;
            }
        }) {
            var coordinator = new SeedSearchCoordinator(service);
            coordinator.setFactory(FACTORY);
            var request = request(1);
            AtomicInteger completed = new AtomicInteger();
            assertSame(root, assertThrows(IllegalStateException.class, () -> coordinator.start(request, "inline done",
                    value -> completed.incrementAndGet(), value -> completed.incrementAndGet(), attempts -> {})));
            assertEquals(2, completed.get());
            assertSame(result, coordinator.lastResult());
            assertSame(request, coordinator.metadata().request());
            assertEquals("inline done", coordinator.lastCriteria());
        }
    }

    @Test
    void screenHistoryHelperKeepsRankedResultLabelsAndDoesNotRecordMisses() {
        SeedSearchHistory history = new SeedSearchHistory(null);
        SeedSearchScreen.recordHits(history, new SeedSearchResult.Multiple(List.of(
                new SeedSearchResult.Ranked(10L, 100), new SeedSearchResult.Ranked(20L, 90))), "captured criteria");
        SeedSearchScreen.recordHits(history, new SeedSearchResult.Miss(), "other UI criteria");
        SeedSearchScreen.recordHits(history, new SeedSearchResult.Cancelled(), "other UI criteria");
        assertEquals(2, history.byRecency().size());
        assertTrue(history.byRecency().stream().allMatch(entry -> entry.label.equals("captured criteria")));
    }
}
