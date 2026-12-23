// Modified from original World Preview (https://modrinth.com/mod/world-preview).
// See CHANGES.md for details.
package caeruleusTait.world.preview.backend.worker;

import caeruleusTait.world.preview.backend.WorkManager;
import caeruleusTait.world.preview.backend.storage.PreviewStorage;
import caeruleusTait.world.preview.testing.TestBootstrap;
import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.ChunkPos;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Exercises the real batch/unit cancellation and publication path without world generation. */
class WorkBatchCancellationTest {
    private PreviewStorage storage;
    private WorkManager manager;

    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @BeforeEach
    void setUp() throws Exception {
        TestBootstrap.installWorldPreview();
        storage = new PreviewStorage(0, 0);
        manager = new WorkManager(null, null) {
            @Override
            public PreviewStorage previewStorage() {
                return storage;
            }
        };
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void cancelReachesRunningAndQueuedUnits(boolean addAfterConstruction) throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch canceled = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        TestUnit active = new TestUnit(0, unit -> {
            entered.countDown();
            await(release);
        }) {
            @Override
            public void cancel() {
                super.cancel();
                canceled.countDown();
            }
        };
        TestUnit queued = new TestUnit(1, unit -> {});
        List<WorkUnit> units = new ArrayList<>();
        if (!addAfterConstruction) {
            units.add(active);
            units.add(queued);
        }
        WorkBatch batch = new WorkBatch(units, new Object(), null);
        if (addAfterConstruction) {
            units.add(active);
            units.add(queued);
        }
        ExecutorService worker = Executors.newSingleThreadExecutor();
        Future<?> running = worker.submit(batch::process);
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS), "first unit must be running");
            batch.cancel();
            assertTrue(canceled.await(1, TimeUnit.SECONDS), "cancel must reach the active unit");
            assertTrue(active.isCanceled());
            assertTrue(queued.isCanceled(), "cancel must reach units appended after construction");
            release.countDown();
            running.get(5, TimeUnit.SECONDS);
            assertTrue(active.wasInterrupted(), "a canceled sampler cannot receive a completion bit");
            assertFalse(active.isCompleted());
            assertEquals(0, queued.workCalls);
            assertTrue(batch.isFinished());
        } finally {
            release.countDown();
            running.cancel(true);
            worker.shutdownNow();
            assertTrue(worker.awaitTermination(5, TimeUnit.SECONDS));
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void cancelBeforeProcessPreventsWorkEvenWhenUnitsAreAddedLater(boolean addAfterCancel) {
        List<WorkUnit> units = new ArrayList<>();
        WorkBatch batch = new WorkBatch(units, new Object(), null);
        TestUnit unit = new TestUnit(0, ignored -> {});
        if (!addAfterCancel) {
            units.add(unit);
        }
        batch.cancel();
        if (addAfterCancel) {
            units.add(unit);
        } else {
            assertTrue(unit.isCanceled());
        }
        batch.process();
        assertEquals(0, unit.workCalls);
        assertEquals(0, unit.doWorkCalls);
        assertFalse(unit.isCompleted());
        assertTrue(batch.isCanceled());
        assertTrue(batch.isFinished());
        assertEquals(0, storage.writeCounter());
    }

    @Test
    void groupSnapshotsInitialMembershipButCancelAlsoReachesLaterAdditions() {
        TestUnit first = new TestUnit(0, ignored -> {});
        TestUnit second = new TestUnit(1, ignored -> {});
        TestUnit later = new TestUnit(2, ignored -> {});
        List<WorkUnit> units = new ArrayList<>(List.of(first, second));
        WorkBatch batch = new WorkBatch(units, new Object(), null);
        units.add(later);
        assertEquals(List.of(first, second), batch.taskGroup().tasks());
        batch.cancel();
        assertTrue(units.stream().allMatch(WorkUnit::isCanceled));
        units.add(null);
        org.junit.jupiter.api.Assertions.assertThrows(NullPointerException.class,
                () -> new WorkBatch(units, new Object(), null));
    }

    @Test
    void cancellationBetweenUnitsDoesNotEnterNextUnitAndPublishesCompletedWork() {
        TestUnit completed = new TestUnit(0, ignored -> {});
        TestUnit next = new TestUnit(1, ignored -> {});
        AtomicBoolean processing = new AtomicBoolean();
        AtomicReference<WorkBatch> batchRef = new AtomicReference<>();
        List<WorkUnit> units = new ArrayList<>() {
            @Override
            public Iterator<WorkUnit> iterator() {
                Iterator<WorkUnit> delegate = super.iterator();
                if (!processing.get()) {
                    return delegate;
                }
                return new Iterator<>() {
                    private int index;

                    @Override
                    public boolean hasNext() {
                        return delegate.hasNext();
                    }

                    @Override
                    public WorkUnit next() {
                        WorkUnit unit = delegate.next();
                        // Force cancel after the previous post-unit check but
                        // before the next unit's work() is entered.
                        if (index++ == 1) {
                            processing.set(false);
                            batchRef.get().cancel();
                        }
                        return unit;
                    }
                };
            }
        };
        WorkBatch batch = new WorkBatch(units, new Object(), null);
        batchRef.set(batch);
        units.add(completed);
        units.add(next);
        processing.set(true);
        batch.process();
        assertTrue(batch.isCanceled());
        assertTrue(completed.isCompleted(), "finished units must retain completion after cancellation");
        assertEquals(1, completed.doWorkCalls);
        assertEquals(0, next.workCalls, "batch cancellation must gate entry into every unit");
        assertFalse(next.isCompleted());
        assertEquals(100, storage.getRawData4(0, 0, 0, PreviewStorage.FLAG_HEIGHT));
        assertEquals(Short.MIN_VALUE, storage.getRawData4(4, 0, 0, PreviewStorage.FLAG_HEIGHT));
        assertEquals(1, storage.writeCounter());
        assertTrue(batch.isFinished());
    }

    @Test
    void completedResultsSurviveCancellationDuringALaterUnit() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        TestUnit completed = new TestUnit(0, ignored -> {});
        TestUnit interrupted = new TestUnit(1, ignored -> {
            entered.countDown();
            await(release);
        });
        TestUnit queued = new TestUnit(2, ignored -> {});
        List<WorkUnit> units = new ArrayList<>();
        WorkBatch batch = new WorkBatch(units, new Object(), null);
        units.add(completed);
        units.add(interrupted);
        units.add(queued);
        ExecutorService worker = Executors.newSingleThreadExecutor();
        Future<?> running = worker.submit(batch::process);
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            batch.cancel();
            release.countDown();
            running.get(5, TimeUnit.SECONDS);
            assertTrue(completed.isCompleted(), "cancellation must not discard prior complete results");
            assertFalse(completed.wasInterrupted());
            assertTrue(interrupted.wasInterrupted());
            assertFalse(interrupted.isCompleted());
            assertEquals(0, queued.workCalls);
            assertEquals(100, storage.getRawData4(0, 0, 0, PreviewStorage.FLAG_HEIGHT));
            assertEquals(101, storage.getRawData4(4, 0, 0, PreviewStorage.FLAG_HEIGHT),
                    "partial results are retained without a completion bit");
            assertEquals(1, storage.writeCounter());
            assertTrue(batch.isFinished());
        } finally {
            release.countDown();
            running.cancel(true);
            worker.shutdownNow();
            assertTrue(worker.awaitTermination(5, TimeUnit.SECONDS));
        }
    }

    private static void await(CountDownLatch latch) {
        try {
            assertTrue(latch.await(5, TimeUnit.SECONDS), "test worker must be released");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError(e);
        }
    }

    private class TestUnit extends WorkUnit {
        private final int quartX;
        private final Consumer<TestUnit> action;
        private int workCalls;
        private int doWorkCalls;

        TestUnit(int chunkX, Consumer<TestUnit> action) {
            super(manager, null, new ChunkPos(chunkX, 0), null, 0);
            this.quartX = chunkX * 4;
            this.action = action;
        }

        @Override
        public List<WorkResult> work() {
            workCalls++;
            return super.work();
        }

        @Override
        protected List<WorkResult> doWork() {
            doWorkCalls++;
            action.accept(this);
            return List.of(new WorkResult(this, 0, primarySection,
                    List.of(new WorkResult.BlockResult(quartX, 0, (short) (100 + quartX / 4))),
                    List.of()));
        }

        @Override
        public long flags() {
            return PreviewStorage.FLAG_HEIGHT;
        }
    }
}
