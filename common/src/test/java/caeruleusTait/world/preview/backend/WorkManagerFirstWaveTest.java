package caeruleusTait.world.preview.backend;

import caeruleusTait.world.preview.RenderSettings;
import caeruleusTait.world.preview.WorldPreviewConfig;
import caeruleusTait.world.preview.backend.sampler.FullQuartSampler;
import caeruleusTait.world.preview.backend.storage.PreviewStorage;
import caeruleusTait.world.preview.backend.worker.WorkBatch;
import caeruleusTait.world.preview.backend.worker.WorkResult;
import caeruleusTait.world.preview.backend.worker.WorkUnit;
import caeruleusTait.world.preview.testing.TestBootstrap;
import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.ChunkPos;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.concurrent.AbstractExecutorService;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Calls the real queueForLevel; the executor holds tasks and never samples.
 */
class WorkManagerFirstWaveTest {
    private static final int FIRST_SIZE = 16;
    private static final int BIOME_MAX = 4096;

    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void visibleBiomesStartWithSmallCenterBatchesForOneOrSeveralWorkers() throws Exception {
        for (int threads : new int[] {1, 4}) {
            try (Fixture f = new Fixture(threads)) {
                List<ChunkPos> chunks = chunks(1025);
                List<WorkBatch> batches = f.queue(chunks, 0, BIOME_MAX,
                        PreviewStorage.FLAG_BIOME, FillLevel.FULL, true);
                verify(batches, chunks, BIOME_MAX);
                assertShortFirstWave(batches, threads);
                assertTrue(batches.stream().anyMatch(b -> b.workUnits.size() > FIRST_SIZE),
                        "only the first wave is small; do not globally cap biome batches at 16");
            }
        }
    }

    @Test
    void largeViewportNeverExceeds4096UnitsPerBatch() throws Exception {
        // Above the old single-worker 4096 cap; do not pin tail count or formula.
        try (Fixture f = new Fixture(1)) {
            List<ChunkPos> chunks = chunks(9001);
            List<WorkBatch> batches = f.queue(chunks, 0, BIOME_MAX,
                    PreviewStorage.FLAG_BIOME, FillLevel.FULL, true);
            verify(batches, chunks, BIOME_MAX);
            assertShortFirstWave(batches, 1);
        }
    }

    @Test
    void filteringPrecedesBatchingAndSortingAndDoesNotLoseRefinementWork() throws Exception {
        try (Fixture f = new Fixture(4)) {
            List<ChunkPos> chunks = chunks(1025);
            ChunkPos complete = chunks.get(0);
            ChunkPos quarter = chunks.get(1);
            ChunkPos coarse = chunks.get(2);
            ChunkPos raced = chunks.get(3);
            List<ChunkPos> inflight = new ArrayList<>(chunks.subList(4, 7));
            f.storage.section4(complete, 0, PreviewStorage.FLAG_BIOME).markCompleted(complete);
            f.storage.section4(quarter, 0, PreviewStorage.FLAG_BIOME).markCompletedQuarter(quarter);
            f.storage.section4(coarse, 0, PreviewStorage.FLAG_BIOME).markCompletedCoarse(coarse);
            f.queue(inflight, 0, BIOME_MAX, PreviewStorage.FLAG_BIOME, FillLevel.QUARTER, false);
            f.completeAtConstruction = raced;

            List<ChunkPos> expected = new ArrayList<>(chunks);
            expected.removeAll(inflight);
            expected.remove(complete);
            expected.remove(quarter);
            expected.remove(raced);
            List<WorkBatch> batches = f.queue(chunks, 0, BIOME_MAX,
                    PreviewStorage.FLAG_BIOME, FillLevel.QUARTER, true);
            verify(batches, expected, BIOME_MAX);
            assertShortFirstWave(batches, 4);
            List<ChunkPos> constructed = new ArrayList<>(expected);
            constructed.add(raced);
            assertEquals(new HashSet<>(constructed), new HashSet<>(f.constructed),
                    "completed and in-flight chunks must be skipped before construction");
            assertEquals(constructed.size(), f.constructed.size());
            assertTrue(flatten(batches).contains(coarse), "coarse completion must not suppress quarter refinement");
            for (WorkBatch batch : batches) {
                for (WorkUnit unit : batch.workUnits) {
                    assertTrue(unit.isStagedSampling());
                    assertFalse(unit.isCompleted());
                }
            }
        }
    }

    @Test
    void filteringEverythingReturnsZeroAndSubmitsNothing() throws Exception {
        try (Fixture f = new Fixture(1)) {
            List<ChunkPos> chunks = chunks(65);
            for (ChunkPos chunk : chunks) {
                f.storage.section4(chunk, 0, PreviewStorage.FLAG_BIOME).markCompleted(chunk);
            }
            verify(f.queue(chunks, 0, BIOME_MAX, PreviewStorage.FLAG_BIOME,
                    FillLevel.FULL, true), List.of(), BIOME_MAX);
            assertTrue(f.constructed.isEmpty());
        }
    }

    @Test
    void smallAndThresholdQueuesKeepLegacyBatching() throws Exception {
        for (int threads : new int[] {1, 4}) {
            // floor(size / (2*T)) stays <= 16 through 34*T - 1.
            for (int size : new int[] {0, 1, 2, 15, 16, 17, 31, 32, 33, 32 * threads, 34 * threads - 1}) {
                try (Fixture f = new Fixture(threads)) {
                    List<ChunkPos> chunks = chunks(size);
                    List<WorkBatch> batches = f.queue(chunks, 0, BIOME_MAX,
                            PreviewStorage.FLAG_BIOME, FillLevel.FULL, true);
                    verify(batches, chunks, BIOME_MAX);
                    assertEquals(legacySizes(size, threads, BIOME_MAX), sizes(batches),
                            "no first-wave split at/below the old 16-unit threshold; T=" + threads + ", n=" + size);
                }
            }
        }
    }

    @Test
    void firstQueueAboveTheThresholdStartsWithAShortWorkerWave() throws Exception {
        for (int threads : new int[] {1, 4}) {
            try (Fixture f = new Fixture(threads)) {
                List<ChunkPos> chunks = chunks(34 * threads);
                List<WorkBatch> batches = f.queue(chunks, 0, BIOME_MAX,
                        PreviewStorage.FLAG_BIOME, FillLevel.FULL, true);
                verify(batches, chunks, BIOME_MAX);
                assertShortFirstWave(batches, threads);
            }
        }
    }

    @Test
    void adjacentYAndExactHeightAndStructuresKeepLegacyBatching() throws Exception {
        for (int threads : new int[] {1, 4}) {
            assertLegacy(threads, 16, BIOME_MAX, PreviewStorage.FLAG_BIOME);
            assertLegacy(threads, 0, 1, PreviewStorage.FLAG_HEIGHT);
            assertLegacy(threads, 0, 64, PreviewStorage.FLAG_HEIGHT);
            assertLegacy(threads, 0, 256, PreviewStorage.FLAG_STRUCT_START);
        }
    }

    private static void assertLegacy(int threads, int y, int max, long flag) throws Exception {
        try (Fixture f = new Fixture(threads)) {
            List<ChunkPos> chunks = chunks(1025);
            List<WorkBatch> batches = f.queue(chunks, y, max, flag, FillLevel.FULL, false);
            verify(batches, chunks, max);
            assertEquals(legacySizes(chunks.size(), threads, max), sizes(batches));
            for (WorkBatch batch : batches) {
                for (WorkUnit unit : batch.workUnits) {
                    assertEquals(y, unit.y());
                    assertEquals(flag, unit.flags());
                    assertFalse(unit.isStagedSampling());
                }
            }
        }
    }

    private static void assertShortFirstWave(List<WorkBatch> batches, int threads) {
        assertTrue(batches.size() > threads, "a large queue must retain work beyond the first worker wave");
        for (int i = 0; i < threads; i++) {
            assertEquals(FIRST_SIZE, batches.get(i).workUnits.size(), "short first wave for every worker");
        }
        // Deliberately no assertion about additional waves, tail count or tail sizes.
    }

    private static void verify(List<WorkBatch> batches, List<ChunkPos> expected, int max) {
        for (WorkBatch batch : batches) {
            assertFalse(batch.workUnits.isEmpty(), "never submit an empty batch");
            assertTrue(batch.workUnits.size() <= max, "respect the caller's maximum batch size");
            assertFalse(batch.isCanceled());
            assertFalse(batch.isFinished());
        }
        List<ChunkPos> actual = flatten(batches);
        assertEquals(expected.size(), actual.size(), "no missing or extra units");
        assertEquals(actual.size(), new HashSet<>(actual).size(), "no duplicate chunks");
        assertEquals(new HashSet<>(expected), new HashSet<>(actual));
        List<ChunkPos> ordered = new ArrayList<>(expected);
        if (ordered.size() > 2) {
            long sumX = 0, sumZ = 0;
            for (ChunkPos chunk : ordered) {
                sumX += chunk.x();
                sumZ += chunk.z();
            }
            final int cx = (int) (sumX / ordered.size());
            final int cz = (int) (sumZ / ordered.size());
            ordered.sort(Comparator.comparingInt((ChunkPos c) ->
                    Math.max(Math.abs(c.x() - cx), Math.abs(c.z() - cz)))
                    .thenComparingInt(c -> c.x()).thenComparingInt(c -> c.z()));
        }
        assertEquals(ordered, actual, "ascending center distance, then X/Z; preserve order across batch boundaries");
    }

    private static List<ChunkPos> flatten(List<WorkBatch> batches) {
        List<ChunkPos> chunks = new ArrayList<>();
        for (WorkBatch batch : batches) {
            for (WorkUnit unit : batch.workUnits) chunks.add(unit.chunk());
        }
        return chunks;
    }

    private static List<Integer> sizes(List<WorkBatch> batches) {
        List<Integer> sizes = new ArrayList<>();
        for (WorkBatch batch : batches) sizes.add(batch.workUnits.size());
        return sizes;
    }

    /** Only unchanged/non-first-wave paths are compared to this legacy contract. */
    private static List<Integer> legacySizes(int count, int threads, int max) {
        int size = max == 1 ? 1 : Math.max(16, Math.min(max, count / (threads * 2)));
        List<Integer> result = new ArrayList<>();
        for (int left = count; left > 0; left -= size) result.add(Math.min(left, size));
        return result;
    }

    private static List<ChunkPos> chunks(int count) {
        List<ChunkPos> chunks = new ArrayList<>();
        for (int i = 0; i < count; i++) chunks.add(new ChunkPos(i % 101 - 50, i / 101 - 50));
        Collections.reverse(chunks); // Input is deliberately not center-first, including negative coordinates.
        return chunks;
    }

    private static final class Fixture implements AutoCloseable {
        final PreviewStorage storage = new PreviewStorage(-64, 320);
        final HoldingExecutor executor = new HoldingExecutor();
        final WorkManager manager;
        final List<ChunkPos> constructed = new ArrayList<>();
        ChunkPos completeAtConstruction;

        Fixture(int threads) throws Exception {
            TestBootstrap.installWorldPreview();
            WorldPreviewConfig config = WorldPreviewConfig.defaults();
            // Bypass the host-CPU clamp: these tests start zero worker threads.
            set(config, "numThreads", threads);
            config.buildFullVertChunk = false;
            manager = new WorkManager(new RenderSettings(), config);
            set(manager, "previewStorage", storage);
            set(manager, "executorService", executor);
            Class<?> tier = Class.forName(WorkManager.class.getName() + "$SamplingTier");
            var ctor = tier.getDeclaredConstructors()[0];
            ctor.setAccessible(true);
            set(manager, "samplingTier", ctor.newInstance(
                    new FullQuartSampler(), null, null, FillLevel.FULL, true, 0L));
        }

        List<WorkBatch> queue(List<ChunkPos> chunks, int y, int max, long flag,
                              FillLevel required, boolean visible) throws Exception {
            int before = batches().size();
            int tasksBefore = executor.tasks.size();
            constructed.clear();
            int queued = manager.queueForLevel(manager.new QueuePass(), chunks, y, max, flag, (pos, levelY) -> {
                constructed.add(pos);
                WorkUnit unit = new WorkUnit(manager, null, pos, null, levelY) {
                    @Override protected List<WorkResult> doWork() {
                        throw new AssertionError("holding executor must never sample");
                    }
                    @Override public long flags() { return flag; }
                };
                unit.setFillStage(required, required == FillLevel.FULL, 0L);
                if (pos.equals(completeAtConstruction)) unit.markCompleted();
                return unit;
            }, required, visible);
            List<WorkBatch> added = new ArrayList<>(batches().subList(before, batches().size()));
            assertEquals(flatten(added).size(), queued, "return unit count, not input or batch count");
            assertEquals(added.size(), executor.tasks.size() - tasksBefore, "submit every registered batch once");
            assertEquals(0L, storage.writeCounter(), "queueing must not publish");
            return added;
        }

        @SuppressWarnings("unchecked")
        private List<WorkBatch> batches() throws Exception {
            return (List<WorkBatch>) get(manager, "currentBatches");
        }

        @Override public void close() {
            executor.shutdownNow(); // No manager lifecycle calls, background executors or worldgen resources.
        }
    }

    private static Object get(Object target, String name) throws Exception {
        Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        return field.get(target);
    }

    private static void set(Object target, String name, Object value) throws Exception {
        Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }

    private static final class HoldingExecutor extends AbstractExecutorService {
        final List<Runnable> tasks = new ArrayList<>();
        private boolean shutdown;
        @Override public void execute(Runnable task) { tasks.add(task); }
        @Override public void shutdown() { shutdown = true; }
        @Override public List<Runnable> shutdownNow() {
            shutdown = true;
            List<Runnable> held = new ArrayList<>(tasks);
            tasks.clear();
            return held;
        }
        @Override public boolean isShutdown() { return shutdown; }
        @Override public boolean isTerminated() { return shutdown; }
        @Override public boolean awaitTermination(long timeout, TimeUnit unit) { return shutdown; }
    }
}
