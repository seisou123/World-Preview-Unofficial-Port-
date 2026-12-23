// Modified from original World Preview (https://modrinth.com/mod/world-preview).
// See CHANGES.md for details.
package caeruleusTait.world.preview.backend;

import caeruleusTait.world.preview.RenderSettings;
import caeruleusTait.world.preview.WorldPreviewConfig;
import caeruleusTait.world.preview.backend.sampler.FullQuartSampler;
import caeruleusTait.world.preview.backend.storage.PreviewStorage;
import caeruleusTait.world.preview.backend.terrain.SurfaceEstimateField;
import caeruleusTait.world.preview.backend.worker.WorkBatch;
import caeruleusTait.world.preview.backend.worker.WorkUnit;
import caeruleusTait.world.preview.testing.TestBootstrap;
import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.ChunkPos;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.AbstractExecutorService;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Exercises real estimate filtering and batching without running world generation. */
class WorkManagerEstimateRegionBatchTest {
    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 2, 3, 4})
    void partialRegionsStayTogetherAfterCompletedAnchorsAreFiltered(int remaining) throws Exception {
        verifyRegions(0, remaining, true);
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 2, 3, 4})
    void negativeRegionBoundariesUseFloorDivision(int remaining) throws Exception {
        verifyRegions(-2, remaining, false);
    }

    private static void verifyRegions(int firstRegion, int remaining, boolean filterCompleted) throws Exception {
        TestBootstrap.installWorldPreview();
        WorkManager manager = new WorkManager(new RenderSettings(), WorldPreviewConfig.defaults());
        PreviewStorage storage = new PreviewStorage(-64, 320);
        set(manager, "previewStorage", storage);
        Class<?> tierType = Class.forName(WorkManager.class.getName() + "$SamplingTier");
        var constructor = tierType.getDeclaredConstructors()[0];
        constructor.setAccessible(true);
        set(manager, "samplingTier", constructor.newInstance(
                new FullQuartSampler(), null, null, FillLevel.FULL, true, 0L));
        HoldingExecutor executor = new HoldingExecutor();
        set(manager, "executorService", executor);
        set(manager, "queueChunksService", new HoldingExecutor());
        List<ChunkPos> chunks = new ArrayList<>();
        Set<Long> expected = new HashSet<>();
        int regionChunks = SurfaceEstimateField.REGION_QUARTS / 4;
        for (int region = 0; region < 3; region++) {
            for (int index = 0; index < 4; index++) {
                ChunkPos anchor = new ChunkPos((firstRegion + region) * regionChunks + (index & 1) * 16,
                        -regionChunks + (index >> 1) * 16);
                if (region == 0 && index >= remaining) {
                    if (filterCompleted) {
                        storage.section4(anchor, 0, PreviewStorage.FLAG_HEIGHT).markCompleted(anchor);
                        chunks.add(anchor);
                    }
                } else {
                    chunks.add(anchor);
                    expected.add(anchor.toLong());
                }
            }
        }
        try {
            assertEquals(expected.size(), manager.queueEstimateLevel(manager.new QueuePass(), chunks, 16));
            @SuppressWarnings("unchecked")
            List<WorkBatch> batches = (List<WorkBatch>) get(manager, "currentBatches");
            Set<Long> actual = new HashSet<>();
            Map<Long, Integer> regionBatchCounts = new HashMap<>();
            for (WorkBatch batch : batches) {
                assertTrue(!batch.workUnits.isEmpty() && batch.workUnits.size() <= 4);
                Set<Long> regions = new HashSet<>();
                for (WorkUnit unit : batch.workUnits) {
                    ChunkPos anchor = unit.chunk();
                    int rx = Math.floorDiv(anchor.x, regionChunks);
                    int rz = Math.floorDiv(anchor.z, regionChunks);
                    regions.add(((long) rx << 32) ^ (rz & 0xFFFFFFFFL));
                    assertTrue(actual.add(anchor.toLong()), "an anchor must be queued only once");
                }
                assertEquals(1, regions.size(), "one estimate batch must not cross field-region boundaries");
                regionBatchCounts.merge(regions.iterator().next(), 1, Integer::sum);
            }
            assertEquals(expected, actual, "batching must neither omit nor add anchors");
            assertEquals(3, regionBatchCounts.size());
            assertTrue(regionBatchCounts.values().stream().allMatch(count -> count == 1),
                    "the four anchors of each region must share a worker batch");
        } finally {
            manager.suspend();
            executor.shutdownNow();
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
        private final List<Runnable> tasks = new ArrayList<>();
        private boolean shutdown;

        @Override public void execute(Runnable command) { tasks.add(command); }
        @Override public void shutdown() { shutdown = true; }
        @Override public List<Runnable> shutdownNow() { shutdown = true; return new ArrayList<>(tasks); }
        @Override public boolean isShutdown() { return shutdown; }
        @Override public boolean isTerminated() { return shutdown; }
        @Override public boolean awaitTermination(long timeout, TimeUnit unit) { return shutdown; }
    }
}
