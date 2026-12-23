// Modified from original World Preview (https://modrinth.com/mod/world-preview).
// See CHANGES.md for details.
package caeruleusTait.world.preview.backend.worker;

import caeruleusTait.world.preview.backend.FillLevel;
import caeruleusTait.world.preview.backend.WorkManager;
import caeruleusTait.world.preview.backend.sampler.ChunkSampler;
import caeruleusTait.world.preview.backend.sampler.FullQuartSampler;
import caeruleusTait.world.preview.backend.sampler.QuarterQuartSampler;
import caeruleusTait.world.preview.backend.sampler.SingleQuartSampler;
import caeruleusTait.world.preview.backend.storage.PreviewSection;
import caeruleusTait.world.preview.backend.storage.PreviewStorage;
import caeruleusTait.world.preview.testing.TestBootstrap;
import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.ChunkPos;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Uses real height-unit completion semantics with synthetic sampling, including 16x16 regions. */
class WorkBatchEstimatePublishTest {
    private final Object completedSynchro = new Object();
    private PreviewStorage storage;
    private WorkManager manager;

    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        new caeruleusTait.world.preview.testing.MinecraftBootstrapExtension().beforeAll(null);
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

    @Test
    void exactPassReplacesAnEarlierEstimate() {
        WorkUnit estimate = estimate(0, 0, FillLevel.FULL, (short) 42);
        process(estimate);
        PreviewSection section = section(0, 0);
        assertTrue(section.isCompletedEstimate(new ChunkPos(0, 0)));
        assertFalse(section.isCompleted(new ChunkPos(0, 0)));
        assertRegion(0, 0, (short) 42);

        process(exact(0, 0, 16, FillLevel.FULL, true, (short) 81));
        assertRegion(0, 0, (short) 81);
        assertTrue(section.isCompletedAtLeast(new ChunkPos(0, 0), FillLevel.FULL));
        assertFalse(section.isCompletedEstimate(new ChunkPos(0, 0)));
    }

    @Test
    void lateEstimateCannotReplaceAnExactlyCompletedRegion() {
        process(exact(0, 0, 16, FillLevel.FULL, true, (short) 81));
        PreviewSection section = section(0, 0);
        assertTrue(section.isCompletedAtLeast(new ChunkPos(0, 0), FillLevel.FULL));
        // Real region units only mark their shared anchor. Checking each cell
        // alone would leave the other 255 chunks exposed to late estimates.
        assertFalse(section.isCompletedAtLeast(new ChunkPos(15, 15), FillLevel.FULL));

        process(estimate(0, 0, FillLevel.FULL, (short) 42));
        assertRegion(0, 0, (short) 81);
        assertTrue(section.isCompletedAtLeast(new ChunkPos(0, 0), FillLevel.FULL));
        assertFalse(section.isCompletedEstimate(new ChunkPos(0, 0)));
    }

    @Test
    void estimateWaitingForPublishRechecksExactCompletionUnderTheLock() throws Exception {
        WorkBatch estimateBatch = batch(estimate(0, 0, FillLevel.FULL, (short) 42));
        WorkBatch exactBatch = batch(exact(0, 0, 16, FillLevel.FULL, true, (short) 81));
        CountDownLatch sampled = new CountDownLatch(1);
        estimateBatch.attachEpochGuard(() -> {
            sampled.countDown();
            return 0;
        }, 0);
        AtomicReference<Throwable> failure = new AtomicReference<>();
        Thread worker = new Thread(() -> {
            try {
                estimateBatch.process();
            } catch (Throwable t) {
                failure.set(t);
            }
        }, "work-batch-estimate-publish-test");
        worker.setDaemon(true);
        try {
            synchronized (completedSynchro) {
                worker.start();
                assertTrue(sampled.await(5, TimeUnit.SECONDS), "estimate must finish sampling first");
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                while (worker.getState() != Thread.State.BLOCKED && worker.isAlive()
                        && System.nanoTime() < deadline) {
                    Thread.sleep(1);
                }
                assertEquals(Thread.State.BLOCKED, worker.getState(),
                        "estimate must be waiting to enter the publish lock");
                // This thread already owns the common lock, so the exact batch
                // can publish before the waiting estimate enters it.
                exactBatch.process();
                assertTrue(exactBatch.isFinished());
                assertRegion(0, 0, (short) 81);
            }
            worker.join(5_000);
            assertFalse(worker.isAlive());
            assertNull(failure.get());
            assertTrue(estimateBatch.isFinished());
            assertRegion(0, 0, (short) 81);
        } finally {
            estimateBatch.cancel();
            worker.interrupt();
            worker.join(5_000);
            assertFalse(worker.isAlive(), "test worker must terminate");
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {0, -16})
    void estimateOnlyFillsUnfinishedChunksWithinItsRegion(int anchor) {
        int exactX = anchor + 5;
        int exactZ = anchor + 7;
        process(exact(exactX, exactZ, 1, FillLevel.FULL, true, (short) 81));
        PreviewSection section = section(anchor, anchor);
        assertFalse(section.isCompletedAtLeast(new ChunkPos(anchor, anchor), FillLevel.FULL));
        assertTrue(section.isCompletedAtLeast(new ChunkPos(exactX, exactZ), FillLevel.FULL));

        process(estimate(anchor, anchor, FillLevel.FULL, (short) 42));
        for (int x = 0; x < PreviewSection.SIZE; x++) {
            for (int z = 0; z < PreviewSection.SIZE; z++) {
                short expected = x / 4 == 5 && z / 4 == 7 ? (short) 81 : (short) 42;
                assertEquals(expected, section.get(x, z), "cell " + x + "," + z);
            }
        }
        assertTrue(section.isCompletedEstimate(new ChunkPos(anchor, anchor)));
        assertTrue(section.isCompletedAtLeast(new ChunkPos(exactX, exactZ), FillLevel.FULL));
        assertFalse(section.isCompletedEstimate(new ChunkPos(exactX, exactZ)));
    }

    @ParameterizedTest
    @EnumSource(value = FillLevel.class, names = {"SINGLE", "QUARTER"})
    void stagedExactCompletionStillAllowsAFinerEstimate(FillLevel stage) {
        process(exact(0, 0, 16, stage, false, (short) 81));
        PreviewSection section = section(0, 0);
        assertTrue(section.isCompleted(new ChunkPos(0, 0)));
        assertFalse(section.isCompletedAtLeast(new ChunkPos(0, 0), FillLevel.FULL));

        process(estimate(0, 0, FillLevel.FULL, (short) 42));
        assertRegion(0, 0, (short) 42);
        assertTrue(section.isCompletedEstimateAt(new ChunkPos(0, 0), FillLevel.FULL));
        assertFalse(section.isCompletedAtLeast(new ChunkPos(0, 0), FillLevel.FULL));
    }

    @ParameterizedTest
    @EnumSource(value = FillLevel.class, names = {"SINGLE", "QUARTER"})
    void finalExactCompletionWinsWhileOldStagedMarksRemain(FillLevel stage) {
        process(exact(0, 0, 16, stage, false, (short) 70));
        process(exact(0, 0, 16, FillLevel.FULL, true, (short) 81));
        PreviewSection section = section(0, 0);
        assertTrue(section.isCompletedAtLeast(new ChunkPos(0, 0), FillLevel.FULL));
        assertFalse(section.isCompletedFine(new ChunkPos(0, 0)),
                "staged marks remain until the refinement chain finishes");

        process(estimate(0, 0, FillLevel.FULL, (short) 42));
        assertRegion(0, 0, (short) 81);
    }

    @ParameterizedTest
    @EnumSource(FillLevel.class)
    void configuredTargetCompletionWinsAtEverySamplerDensity(FillLevel target) {
        process(exact(0, 0, 16, target, true, (short) 81));
        process(estimate(0, 0, FillLevel.FULL, (short) 42));
        assertRegion(0, 0, (short) 81);
        assertTrue(section(0, 0).isCompletedAtLeast(new ChunkPos(0, 0), FillLevel.FULL));
    }

    @Test
    void staleTierAndWorldEpochDiscardEstimateWithoutMarks() {
        for (boolean tier : new boolean[]{false, true}) {
            WorkBatch batch = batch(estimate(0, 0, FillLevel.SINGLE, (short) 42));
            if (tier) batch.attachTierGuard(() -> 2, 1);
            else batch.attachEpochGuard(() -> 2, 1);
            batch.process();
            assertTrue(batch.isFinished());
            assertEquals(Short.MIN_VALUE, section(0, 0).get(0, 0));
            assertFalse(section(0, 0).isCompletedEstimate(new ChunkPos(0, 0)));
            assertFalse(section(0, 0).isCompleted(new ChunkPos(0, 0)));
        }
    }

    @Test
    void canceledEstimatePublishesNeitherValuesNorMarks() {
        WorkUnit unit = new SurfaceEstimateWorkUnit(manager, new FullQuartSampler(), null,
                new ChunkPos(0, 0), 16, null) {
            @Override protected List<WorkResult> doWork() {
                cancel();
                markInterrupted();
                return List.of();
            }
        };
        WorkBatch batch = batch(unit);
        batch.process();
        assertTrue(unit.wasInterrupted());
        assertFalse(section(0, 0).isCompletedEstimate(new ChunkPos(0, 0)));
        assertEquals(Short.MIN_VALUE, section(0, 0).get(0, 0));
    }

    private WorkUnit exact(int chunkX, int chunkZ, int span, FillLevel level,
                           boolean finalStage, short value) {
        HeightmapWorkUnit unit = new HeightmapWorkUnit(manager, sampler(level), null,
                new ChunkPos(chunkX, chunkZ), span, null) {
            @Override
            protected List<WorkResult> doWork() {
                return sampleResults(this, primarySection, chunkX, chunkZ, span, value);
            }
        };
        unit.setFillStage(level, finalStage, 0);
        return unit;
    }

    private WorkUnit estimate(int chunkX, int chunkZ, FillLevel level, short value) {
        return new SurfaceEstimateWorkUnit(manager, sampler(level), null,
                new ChunkPos(chunkX, chunkZ), 16, null) {
            @Override
            protected List<WorkResult> doWork() {
                return sampleResults(this, primarySection, chunkX, chunkZ, 16, value);
            }
        };
    }

    private static List<WorkResult> sampleResults(WorkUnit unit, PreviewSection section,
                                           int chunkX, int chunkZ, int span, short value) {
        List<WorkResult.BlockResult> cells = new BlockResultBuffer(span * span * 16);
        for (int x = 0; x < span * 4; x++) {
            for (int z = 0; z < span * 4; z++) {
                cells.add(new WorkResult.BlockResult(chunkX * 4 + x, chunkZ * 4 + z, value));
            }
        }
        return List.of(new WorkResult(unit, 0, section, cells, List.of()));
    }

    private static ChunkSampler sampler(FillLevel level) {
        return switch (level) {
            case SINGLE -> new SingleQuartSampler();
            case QUARTER -> new QuarterQuartSampler();
            case FULL -> new FullQuartSampler();
        };
    }

    private PreviewSection section(int chunkX, int chunkZ) {
        return storage.section4(new ChunkPos(chunkX, chunkZ), 0, PreviewStorage.FLAG_HEIGHT);
    }

    private WorkBatch batch(WorkUnit unit) {
        return new WorkBatch(List.of(unit), completedSynchro, null);
    }

    private void process(WorkUnit unit) {
        WorkBatch batch = batch(unit);
        batch.process();
        assertTrue(batch.isFinished());
        assertFalse(unit.wasInterrupted());
    }

    private void assertRegion(int chunkX, int chunkZ, short value) {
        PreviewSection section = section(chunkX, chunkZ);
        for (int x = 0; x < PreviewSection.SIZE; x++) {
            for (int z = 0; z < PreviewSection.SIZE; z++) {
                assertEquals(value, section.get(x, z), "cell " + x + "," + z);
            }
        }
    }
}
