package caeruleusTait.world.preview.client.gui.screens;

import caeruleusTait.world.preview.backend.analysis.SearchCriterion;
import caeruleusTait.world.preview.backend.analysis.SeedSearchRequest;
import caeruleusTait.world.preview.backend.analysis.SeedSearchResult;
import caeruleusTait.world.preview.backend.analysis.SeedSearchService;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceLocation;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.SplittableRandom;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Opt-in production service/coordinator stress, with no worldgen, sleeps or timeout skips.
 * Enable worldpreview.seedSearchStress=true; worldpreview.seedSearchStress.rounds defaults
 * to 1000 and accepts 1000..20000. The fixed driver seed reproduces every main-queue order;
 * candidate seeds themselves are intentionally opaque and do not affect fake sampling.
 */
@EnabledIfSystemProperty(named = "worldpreview.seedSearchStress", matches = "true")
class SeedSearchLifecycleStressTest {
    private static final long DRIVER_SEED = 0x5EED_2641L;
    private static final long WAIT_SECONDS = 10;
    private static final ResourceLocation PLAINS = ResourceLocation.parse("minecraft:plains");
    private static final ResourceLocation VILLAGE = ResourceLocation.parse("minecraft:village_plains");

    @Test
    void controlledLifecycleInterleavingsLeaveNoCrossRunEventsOrWorkers() throws Exception {
        int rounds = Integer.getInteger("worldpreview.seedSearchStress.rounds", 1000);
        assertTrue(rounds >= 1000 && rounds <= 20000, "stress rounds must be in 1000..20000");
        SplittableRandom random = new SplittableRandom(DRIVER_SEED);
        for (int round = 0; round < rounds; round++) {
            try (Harness harness = new Harness(round, random)) {
                switch (round % 5) {
                    case 0 -> restartWithOldEventsQueued(harness);
                    case 1 -> winnerStopsLosingProbe(harness);
                    case 2 -> inFlightHitSurvivesFailureAbort(harness);
                    case 3 -> closeWhileProbesAreRunning(harness);
                    case 4 -> cancelOrCompleteAlreadyQueuedResult(harness);
                    default -> throw new AssertionError();
                }
            } catch (Throwable failure) {
                throw new AssertionError("seed-search stress round=" + round + ", driverSeed=" + DRIVER_SEED, failure);
            }
        }
    }

    @Test
    void releasedHelperGateIsNotAnExitFenceButOrderlyCleanupWaitsForItsExit() throws Exception {
        try (Harness h = new Harness(-1, new SplittableRandom(DRIVER_SEED))) {
            CountDownLatch release = h.gate();
            CountDownLatch passedRelease = new CountDownLatch(1);
            CountDownLatch tail = h.gate();
            CountDownLatch exited = h.executeHelper("release/exit regression", false, () -> {
                await(release, "first helper gate");
                passedRelease.countDown();
                await(tail, "helper still active after first gate is released");
            });
            release.countDown();
            await(passedRelease, "helper has passed the released gate");
            assertEquals(1L, exited.getCount(), "release alone does not prove a helper has exited");
            h.close(); // release tail, await helper exit, then close production service
            assertEquals(0L, exited.getCount());
            assertEquals(0, h.expectedCloseInterrupts.get());
            assertNull(h.workerFailure.get());
        }
    }

    @Test
    void productionCloseInterruptIsExpectedOnlyForAnExplicitShutdownHelper() throws Exception {
        try (Harness h = new Harness(-2, new SplittableRandom(DRIVER_SEED))) {
            CountDownLatch entered = new CountDownLatch(1);
            CountDownLatch exited = h.executeHelper("intentional shutdownNow probe", true, () -> {
                entered.countDown();
                await(new CountDownLatch(1), "must be interrupted by production close, not time out");
            });
            await(entered, "shutdown helper is in flight");
            h.closeService();
            await(exited, "close interrupted and terminated the declared helper");
            assertEquals(1, h.expectedCloseInterrupts.get());
            assertNull(h.workerFailure.get());
        }
    }

    @Test
    void interruptionBeforeCloseIsStillRecordedAsARealWorkerFailure() throws Exception {
        try (Harness h = new Harness(-3, new SplittableRandom(DRIVER_SEED))) {
            CountDownLatch entered = new CountDownLatch(1);
            AtomicReference<Thread> helper = new AtomicReference<>();
            CountDownLatch exited = h.executeHelper("unexpected interrupt regression", true, () -> {
                helper.set(Thread.currentThread());
                entered.countDown();
                await(new CountDownLatch(1), "must be interrupted explicitly, not time out");
            });
            await(entered, "helper entered before explicit unexpected interrupt");
            helper.get().interrupt();
            await(exited, "unexpectedly interrupted helper exited");
            Throwable failure = h.workerFailure.getAndSet(null); // consume the exact failure this regression intentionally injected
            assertInstanceOf(AssertionError.class, failure);
            assertInstanceOf(InterruptedException.class, failure.getCause());
            assertEquals(0, h.expectedCloseInterrupts.get());
        }
    }

    private static void restartWithOldEventsQueued(Harness h) throws Exception {
        CountDownLatch enteredA = new CountDownLatch(2);
        CountDownLatch releaseA = h.gate();
        Ledger a = h.start(false, 1, 2, seed -> h.sampler(() -> {
            enteredA.countDown();
            await(releaseA, "release old candidate");
            return true;
        }));
        await(enteredA, "both old workers entered");
        h.reattach(a);
        a.superseded = true;
        h.cancel(a);

        CountDownLatch enteredB = new CountDownLatch(1);
        CountDownLatch releaseB = h.gate();
        Ledger b = h.start(false, 1, 1, seed -> h.sampler(() -> {
            enteredB.countDown();
            await(releaseB, "release replacement candidate");
            return false;
        }));
        await(enteredB, "replacement starts while cancelled workers remain parked");
        h.reattach(b);
        // Both old progress events have been enqueued, but none may now mutate B.
        h.main.drainShuffled(h.random);
        assertEquals(0, a.progress);
        assertEquals(1, b.progress);
        releaseA.countDown();
        releaseB.countDown();
        List<Runnable> terminals = h.main.take(2);
        Collections.reverse(terminals);
        terminals.forEach(Runnable::run);
        assertInstanceOf(SeedSearchResult.Miss.class, b.result);
        assertEquals(0, a.effects, "superseded runs are deliberately silent, not re-completed onto B");
        assertEquals(1, b.effects);
        h.assertMetadata(b);
    }

    private static void winnerStopsLosingProbe(Harness h) throws Exception {
        CountDownLatch loserEntered = new CountDownLatch(1);
        AtomicInteger ordinal = new AtomicInteger();
        AtomicBoolean loserStopped = new AtomicBoolean();
        Ledger run = h.start(true, 1, 100, seed -> h.probe((anchor, stopped) -> {
            if (ordinal.incrementAndGet() == 1) {
                loserEntered.countDown();
                awaitSignal(stopped, "published winner must reach losing structure probe");
                loserStopped.set(true);
                throw new CancellationException("winning candidate short-circuits loser");
            }
            await(loserEntered, "loser entered before winner");
            return anchor.offset(8, 0, 8);
        }));
        h.reattach(run);
        // Attempts 1/2 dispatch two progress events; only one terminal follows.
        List<Runnable> events = h.main.take(3);
        if (h.random.nextBoolean()) {
            events.get(2).run(); // late progress after terminal must be rejected
            events.get(1).run();
            events.get(0).run();
        } else {
            events.forEach(Runnable::run);
        }
        assertTrue(loserStopped.get());
        assertInstanceOf(SeedSearchResult.Hit.class, run.result, "winner-stop is not user cancellation");
        assertEquals(2, h.created.get(), "winner must not spend another attempt");
        assertEquals(1, run.effects);
        h.assertMetadata(run);
    }

    private static void inFlightHitSurvivesFailureAbort(Harness h) throws Exception {
        // Reserve the spare and worker pool slots before starting. This pins the
        // slow successful candidate to the coordinator, so a queued sentinel can
        // release it only after the failure worker has published its abort.
        CountDownLatch reserved = new CountDownLatch(2);
        CountDownLatch spare = h.gate();
        CountDownLatch worker = h.gate();
        h.executeHelper("reserved spare", false, () -> {
            reserved.countDown();
            await(spare, "release spare executor slot");
        });
        h.executeHelper("reserved worker", false, () -> {
            reserved.countDown();
            await(worker, "release worker executor slot");
        });
        await(reserved, "reserve executor slots");
        CountDownLatch hitEntered = new CountDownLatch(1);
        CountDownLatch workerExited = h.gate();
        CountDownLatch failuresReached = new CountDownLatch(1);
        AtomicInteger factories = new AtomicInteger();
        boolean ranked = h.random.nextBoolean();
        Ledger run = h.start(false, ranked ? 3 : 1, 30, seed -> {
            int n = factories.incrementAndGet();
            if (n == 1) {
                return h.sampler(() -> {
                    hitEntered.countDown();
                    await(workerExited, "failure abort must not cancel the pending hit");
                    return true;
                });
            }
            if (n == 11) failuresReached.countDown();
            throw new ExpectedFailure();
        });
        await(hitEntered, "coordinator enters its slow hit");
        h.reattach(run);
        worker.countDown();
        await(failuresReached, "ten consecutive failures consumed");
        h.executor.execute(workerExited::countDown);
        h.main.take(7).forEach(Runnable::run); // progress 1/2/4/6/8/10 + terminal
        assertEquals(11, factories.get());
        assertEquals(1, h.created.get());
        if (ranked) {
            var multiple = assertInstanceOf(SeedSearchResult.Multiple.class, run.result);
            assertEquals(1, multiple.hits().size());
        } else {
            assertInstanceOf(SeedSearchResult.Hit.class, run.result);
        }
        assertEquals(1, run.effects);
        spare.countDown();
        h.assertMetadata(run);
    }

    private static void closeWhileProbesAreRunning(Harness h) throws Exception {
        CountDownLatch entered = new CountDownLatch(2);
        Ledger run = h.start(true, 1, 100, seed -> h.probe((anchor, stopped) -> {
            entered.countDown();
            awaitSignal(stopped, "close must cancel every running probe");
            throw new CancellationException("preview closed");
        }));
        await(entered, "both probes entered before close");
        h.reattach(run);
        if (h.random.nextBoolean()) h.main.drainShuffled(h.random);
        // close owns cancellation: do not call cancel first in this scenario.
        run.cancelled = true;
        h.closeService();
        h.main.take(3 - run.progress).forEach(Runnable::run);
        assertInstanceOf(SeedSearchResult.Cancelled.class, run.result);
        assertEquals(1, run.effects);
        h.assertMetadata(run);
    }

    private static void cancelOrCompleteAlreadyQueuedResult(Harness h) throws Exception {
        boolean ranked = h.random.nextBoolean();
        Ledger run = h.start(false, ranked ? 3 : 1, 1, seed -> h.sampler(() -> true));
        List<Runnable> events = h.main.take(2); // progress + terminal, workers have finished
        h.reattach(run);
        boolean cancel = h.random.nextBoolean();
        if (cancel) h.cancel(run);
        if (h.random.nextBoolean()) Collections.reverse(events);
        events.forEach(Runnable::run);
        if (cancel) {
            assertInstanceOf(SeedSearchResult.Cancelled.class, run.result);
        } else if (ranked) {
            assertInstanceOf(SeedSearchResult.Multiple.class, run.result);
        } else {
            assertInstanceOf(SeedSearchResult.Hit.class, run.result);
        }
        assertEquals(1, run.effects);
        h.assertMetadata(run);
    }

    private static final class MainQueue implements Executor {
        private final BlockingQueue<Runnable> events = new LinkedBlockingQueue<>();

        @Override
        public void execute(Runnable event) { events.add(event); }

        List<Runnable> take(int count) throws InterruptedException {
            List<Runnable> batch = new ArrayList<>();
            for (int i = 0; i < count; i++) {
                Runnable event = events.poll(WAIT_SECONDS, TimeUnit.SECONDS);
                assertNotNull(event, "timed out awaiting a real main-queue event; never skip this round");
                batch.add(event);
            }
            return batch;
        }

        void drainShuffled(SplittableRandom random) {
            List<Runnable> batch = new ArrayList<>();
            events.drainTo(batch);
            for (int i = batch.size() - 1; i > 0; i--) {
                Collections.swap(batch, i, random.nextInt(i + 1));
            }
            batch.forEach(Runnable::run);
        }
    }

    private static final class Ledger {
        final SeedSearchRequest request;
        final String label;
        int observer;
        int effects;
        int completions;
        int progress;
        boolean superseded;
        boolean cancelled;
        SeedSearchResult result;

        Ledger(SeedSearchRequest request, String label) {
            this.request = request;
            this.label = label;
        }
    }

    private static final class Harness implements AutoCloseable {
        final int round;
        final SplittableRandom random;
        final MainQueue main = new MainQueue();
        final SeedSearchService service;
        final SeedSearchCoordinator coordinator;
        final ExecutorService executor;
        final List<Ledger> runs = new ArrayList<>();
        final List<CountDownLatch> gates = new ArrayList<>();
        final List<CountDownLatch> orderlyHelpers = new ArrayList<>();
        final AtomicBoolean closing = new AtomicBoolean();
        final AtomicInteger expectedCloseInterrupts = new AtomicInteger();
        final Set<Thread> workerThreads = java.util.concurrent.ConcurrentHashMap.newKeySet();
        final AtomicReference<Throwable> workerFailure = new AtomicReference<>();
        final AtomicInteger created = new AtomicInteger();
        final AtomicInteger closed = new AtomicInteger();
        Ledger active;
        boolean serviceClosed;

        Harness(int round, SplittableRandom random) throws Exception {
            this.round = round;
            this.random = random;
            // Use the production executor seam without widening either class's API.
            Constructor<SeedSearchService> constructor = SeedSearchService.class
                    .getDeclaredConstructor(int.class, Executor.class);
            constructor.setAccessible(true);
            service = constructor.newInstance(2, main);
            coordinator = new SeedSearchCoordinator(service);
            Field field = SeedSearchService.class.getDeclaredField("executor");
            field.setAccessible(true);
            executor = (ExecutorService) field.get(service);
        }

        CountDownLatch gate() {
            CountDownLatch gate = new CountDownLatch(1);
            gates.add(gate);
            return gate;
        }

        Ledger start(boolean structures, int maxHits, int attempts,
                     SeedSearchService.SeedContextFactory factory) {
            String label = "round-" + round + "-run-" + runs.size();
            var request = new SeedSearchRequest("minecraft:overworld", new BlockPos(0, 64, 0), 64,
                    0, 0, 0, 0, 16, label, attempts,
                    structures ? List.of(new SearchCriterion.Structure(VILLAGE, 128))
                            : List.of(new SearchCriterion.Biome(PLAINS, 0, 0)), maxHits);
            Ledger ledger = new Ledger(request, label);
            coordinator.setFactory(seed -> {
                workerThreads.add(Thread.currentThread());
                return factory.createSampler(seed);
            });
            assertTrue(coordinator.start(request, label, result -> {
                assertSame(ledger, active, "old terminal side effect must not belong to replacement");
                assertFalse(ledger.superseded);
                assertEquals(0, ledger.effects++, "exactly-once completion side effects");
            }, result -> complete(ledger, 0, result), attemptsDone -> progress(ledger, 0)));
            active = ledger;
            runs.add(ledger);
            // Rejecting a duplicate must not replace listeners/metadata, even
            // when its fast background work has already finished but is queued.
            assertFalse(coordinator.start(request, "rejected", result -> fail("rejected side effect"),
                    result -> fail("rejected completion"), value -> fail("rejected progress")));
            return ledger;
        }

        void reattach(Ledger ledger) {
            int hops = 1 + random.nextInt(4);
            for (int i = 0; i < hops; i++) {
                int observer = ++ledger.observer;
                coordinator.reattach(result -> complete(ledger, observer, result),
                        attempts -> progress(ledger, observer));
            }
        }

        void complete(Ledger ledger, int observer, SeedSearchResult result) {
            assertSame(ledger, active, "stale run must never complete on the latest screen");
            assertEquals(ledger.observer, observer, "only the latest observer receives completion");
            assertEquals(0, ledger.completions++, "exactly-once terminal observer");
            assertEquals(1, ledger.effects, "per-run side effects precede UI refresh");
            ledger.result = result;
        }

        void progress(Ledger ledger, int observer) {
            assertSame(ledger, active, "old progress must not contaminate replacement");
            assertFalse(ledger.superseded || ledger.cancelled, "cancelled/superseded progress must be discarded");
            assertEquals(ledger.observer, observer, "progress targets the latest observer");
            assertEquals(0, ledger.completions, "queued progress must not overwrite terminal UI");
            ledger.progress++;
        }

        void cancel(Ledger ledger) {
            ledger.cancelled = true;
            coordinator.cancel();
        }

        void assertMetadata(Ledger ledger) {
            assertSame(ledger.request, coordinator.metadata().request());
            assertEquals(ledger.label, coordinator.lastCriteria());
            assertSame(ledger.result, coordinator.lastResult());
            assertFalse(coordinator.isRunning());
        }

        SeedSearchService.BiomeSampler sampler(CheckedBoolean matches) {
            created.incrementAndGet();
            AtomicBoolean wasClosed = new AtomicBoolean();
            return new SeedSearchService.BiomeSampler() {
                @Override
                public boolean sampleContains(int x, int y, int z, ResourceLocation target) throws Exception {
                    return checked(matches::get);
                }
                @Override
                public void close() {
                    if (!wasClosed.compareAndSet(false, true)) {
                        workerFailure.compareAndSet(null, new AssertionError("sampler closed twice"));
                    }
                    closed.incrementAndGet();
                }
            };
        }

        SeedSearchService.BiomeSampler probe(CheckedProbe action) {
            created.incrementAndGet();
            final class Probe implements SeedSearchService.BiomeSampler, SeedSearchService.StructureProbe {
                final AtomicBoolean wasClosed = new AtomicBoolean();
                @Override
                public boolean sampleContains(int x, int y, int z, ResourceLocation target) { return false; }
                @Override
                public BlockPos nearestStructure(Set<ResourceLocation> types, BlockPos anchor, int radius) {
                    throw new AssertionError("must pass the cancellable supplier");
                }
                @Override
                public BlockPos nearestStructure(Set<ResourceLocation> types, BlockPos anchor, int radius,
                                                 BooleanSupplier stopped) throws Exception {
                    return checked(() -> action.run(anchor, stopped));
                }
                @Override
                public void close() {
                    if (!wasClosed.compareAndSet(false, true)) {
                        workerFailure.compareAndSet(null, new AssertionError("probe closed twice"));
                    }
                    closed.incrementAndGet();
                }
            }
            return new Probe();
        }

        <T> T checked(CheckedValue<T> action) throws Exception {
            try {
                return action.get();
            } catch (AssertionError failure) {
                workerFailure.compareAndSet(null, failure);
                throw failure;
            }
        }

        CountDownLatch executeHelper(String label, boolean interruptOnClose, CheckedAction action) {
            CountDownLatch exited = new CountDownLatch(1);
            if (!interruptOnClose) orderlyHelpers.add(exited);
            executor.execute(() -> {
                workerThreads.add(Thread.currentThread());
                try {
                    action.run();
                } catch (InterruptedException interrupted) {
                    // Only a helper explicitly testing shutdown interruption may
                    // expect it, and only after close began. Reserved test slots
                    // must exit normally before shutdownNow can interrupt them.
                    if (interruptOnClose && closing.get()) {
                        expectedCloseInterrupts.incrementAndGet();
                        Thread.currentThread().interrupt();
                    } else {
                        workerFailure.compareAndSet(null,
                                new AssertionError("unexpected helper interruption: " + label, interrupted));
                    }
                } catch (Throwable failure) {
                    workerFailure.compareAndSet(null, failure);
                } finally {
                    exited.countDown();
                }
            });
            return exited;
        }

        void closeService() {
            if (serviceClosed) return;
            serviceClosed = true;
            closing.set(true);
            coordinator.close();
            assertTrue(executor.isTerminated(), "close must terminate the actual service executor");
        }

        @Override
        public void close() throws Exception {
            gates.forEach(CountDownLatch::countDown);
            // A countDown only unparks a helper; it does not prove the helper
            // returned from await. Do not race that return with shutdownNow.
            try {
                for (CountDownLatch exited : orderlyHelpers) {
                    await(exited, "reserved test helper must exit normally before service close");
                }
            } finally {
                closeService();
            }
            main.drainShuffled(random);
            assertNull(workerFailure.get(), () -> "worker failed: " + workerFailure.get());
            assertEquals(created.get(), closed.get(), "every successfully created sampler must close");
            for (Thread worker : workerThreads) {
                worker.join(TimeUnit.SECONDS.toMillis(WAIT_SECONDS));
                assertFalse(worker.isAlive(), "no tracked service/helper worker may survive close");
            }
            for (Ledger run : runs) {
                assertEquals(run.superseded ? 0 : 1, run.effects, "per-run completion effects");
                assertEquals(run.superseded ? 0 : 1, run.completions, "per-run terminal observer");
            }
        }
    }

    private static void await(CountDownLatch latch, String description) throws InterruptedException {
        assertTrue(latch.await(WAIT_SECONDS, TimeUnit.SECONDS), description);
    }

    private static void awaitSignal(BooleanSupplier signal, String description) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_SECONDS);
        while (!signal.getAsBoolean() && System.nanoTime() < deadline) Thread.onSpinWait();
        assertTrue(signal.getAsBoolean(), description);
    }

    private static final class ExpectedFailure extends Exception {
        ExpectedFailure() { super("expected stress failure-budget abort", null, false, false); }
    }

    @FunctionalInterface private interface CheckedBoolean { boolean get() throws Exception; }
    @FunctionalInterface private interface CheckedProbe {
        BlockPos run(BlockPos anchor, BooleanSupplier stopped) throws Exception;
    }
    @FunctionalInterface private interface CheckedValue<T> { T get() throws Exception; }
    @FunctionalInterface private interface CheckedAction { void run() throws Exception; }
}
