package caeruleusTait.world.preview.backend;

import caeruleusTait.world.preview.RenderSettings;
import caeruleusTait.world.preview.WorldPreviewConfig;
import caeruleusTait.world.preview.backend.storage.PreviewStorage;
import caeruleusTait.world.preview.backend.worker.BlockResultBuffer;
import caeruleusTait.world.preview.backend.worker.WorkBatch;
import caeruleusTait.world.preview.backend.worker.WorkResult;
import caeruleusTait.world.preview.backend.worker.WorkUnit;
import caeruleusTait.world.preview.testing.TestBootstrap;
import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.ChunkPos;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;

import static org.junit.jupiter.api.Assertions.*;

class WorkManagerCompletedTrackingTest {
    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @BeforeEach
    void initializeWorldPreview() throws Exception {
        TestBootstrap.installWorldPreview();
    }

    @Test
    void idleViewportReleasesCompletedTrackingWithoutInvalidatingExternalTaskResults() throws Exception {
        Fixture fixture = new Fixture();
        WorkUnit unit = fixture.unit(0);
        WorkBatch batch = fixture.batch(unit);
        CompletableFuture<Void> submitted = new CompletableFuture<>();
        fixture.futures.add(submitted);
        batch.process();
        submitted.complete(null);
        assertEquals(1, fixture.batches.size());
        assertTrue(unit.result().isPresent(), "the completed unit really retains its result buffer");
        Object result = unit.result().orElseThrow();
        assertEquals(0, fixture.manager.activeBatchCount(), "done work must not count as queued or running");
        assertEquals(0, fixture.manager.activeWorkUnitCount());
        assertTrue(fixture.manager.isIdle());
        assertTrue(fixture.batches.isEmpty(), "stationary views need no new queue pass to release units");
        assertTrue(fixture.futures.isEmpty());
        assertSame(result, unit.result().orElseThrow(), "do not clear the public Task result as a shortcut");
        assertEquals((short) 7, fixture.storage.getRawData4(0, 16, 0, PreviewStorage.FLAG_BIOME));
        assertTrue(fixture.storage.isChunkSampled(0, 16, 0, PreviewStorage.FLAG_BIOME));
        assertTrue(fixture.manager.isIdle(), "repeated idle polls are harmless");
    }

    @Test
    void busyPollStillDropsFinishedBatchesButKeepsUnfinishedWorkAndFutures() throws Exception {
        Fixture fixture = new Fixture();
        WorkBatch completed = fixture.batch(fixture.unit(0));
        WorkBatch pending = fixture.batch(fixture.unit(1));
        FutureTask<Void> future = new FutureTask<>(() -> null);
        fixture.futures.add(CompletableFuture.completedFuture(null));
        fixture.futures.add(future);
        completed.process();
        assertFalse(fixture.manager.isIdle());
        assertEquals(List.of(pending), fixture.batches);
        assertEquals(List.of(future), fixture.futures);
        assertEquals(1, fixture.manager.activeBatchCount());
        assertEquals(1, fixture.manager.activeWorkUnitCount());
        pending.process();
        assertFalse(fixture.manager.isIdle(), "process exit must not stand in for Future completion");
        assertTrue(fixture.batches.isEmpty());
        assertEquals(List.of(future), fixture.futures);
        future.run();
        assertTrue(fixture.manager.isIdle());
        assertTrue(fixture.futures.isEmpty());
    }

    @Test
    void cancelledFutureDoesNotDropAnUnfinishedBatchBeforeItsProcessReturns() throws Exception {
        Fixture fixture = new Fixture();
        WorkBatch pending = fixture.batch(fixture.unit(0));
        pending.cancel();
        FutureTask<Void> future = new FutureTask<>(() -> null);
        future.cancel(false);
        fixture.futures.add(future);
        // Preserve the established terminal-Future definition of isIdle. A
        // cancelled Future alone is not proof that a sampling resource drained.
        assertTrue(fixture.manager.isIdle());
        assertEquals(List.of(pending), fixture.batches);
        assertEquals(0, fixture.manager.activeBatchCount());
        pending.process();
        assertTrue(pending.isFinished());
        assertTrue(fixture.manager.isIdle());
        assertTrue(fixture.batches.isEmpty());
    }

    @Test
    void idleCleanupNeverNestsTheFutureAndBatchMonitors() throws Exception {
        Fixture fixture = new Fixture();
        Object futuresMonitor = fixture.futures;
        List<WorkBatch> checking = new java.util.ArrayList<>() {
            @Override
            public boolean removeIf(java.util.function.Predicate<? super WorkBatch> predicate) {
                assertFalse(Thread.holdsLock(futuresMonitor), "submission uses separate monitor phases too");
                assertTrue(Thread.holdsLock(this));
                return super.removeIf(predicate);
            }
        };
        set(fixture.manager, "currentBatches", checking);
        assertTrue(fixture.manager.isIdle());
    }

    private static final class Fixture {
        final WorkManager manager = new WorkManager(new RenderSettings(), WorldPreviewConfig.defaults());
        final PreviewStorage storage = new PreviewStorage(0, 128);
        final List<WorkBatch> batches;
        final List<Future<?>> futures;

        @SuppressWarnings("unchecked")
        Fixture() throws Exception {
            set(manager, "previewStorage", storage);
            batches = (List<WorkBatch>) get(manager, "currentBatches");
            futures = (List<Future<?>>) get(manager, "futures");
        }

        WorkUnit unit(int chunkX) {
            return new WorkUnit(manager, null, new ChunkPos(chunkX, 0), null, 64) {
                @Override
                protected List<WorkResult> doWork() {
                    BlockResultBuffer buffer = new BlockResultBuffer(65_536);
                    buffer.add(chunkX * 4, 0, (short) 7);
                    return List.of(new WorkResult(this, 16, primarySection, buffer, List.of()));
                }

                @Override
                public long flags() {
                    return PreviewStorage.FLAG_BIOME;
                }
            };
        }

        WorkBatch batch(WorkUnit unit) {
            WorkBatch batch = new WorkBatch(List.of(unit), new Object(), null);
            batches.add(batch);
            return batch;
        }
    }

    private static Object get(Object target, String name) throws Exception {
        Field field = WorkManager.class.getDeclaredField(name);
        field.setAccessible(true);
        return field.get(target);
    }

    private static void set(Object target, String name, Object value) throws Exception {
        Field field = WorkManager.class.getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }
}
