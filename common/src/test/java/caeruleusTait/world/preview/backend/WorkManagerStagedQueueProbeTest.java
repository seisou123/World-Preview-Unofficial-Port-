// Modified from original World Preview (https://modrinth.com/mod/world-preview).
// See CHANGES.md for details.
package caeruleusTait.world.preview.backend;

import caeruleusTait.world.preview.RenderSettings;
import caeruleusTait.world.preview.WorldPreviewConfig;
import caeruleusTait.world.preview.backend.sampler.FullQuartSampler;
import caeruleusTait.world.preview.backend.storage.PreviewSection;
import caeruleusTait.world.preview.backend.storage.PreviewStorage;
import caeruleusTait.world.preview.backend.worker.WorkResult;
import caeruleusTait.world.preview.backend.worker.WorkUnit;
import caeruleusTait.world.preview.testing.TestBootstrap;
import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.ChunkPos;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.util.List;
import java.util.concurrent.AbstractExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiFunction;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * The staged biome queue probe has to demand the completion level of the
 * current tier.  The broad {@code isChunkSampled} probe treats any coarse or
 * quarter mark as "done" and would suppress the refinement unit the pass
 * exists for; only an at-least probe keeps the stage moving.
 */
class WorkManagerStagedQueueProbeTest {
    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void coarseMarkDoesNotSuppressTheQuarterPass() throws Exception {
        TestBootstrap.installWorldPreview();
        final PreviewStorage storage = new PreviewStorage(0, 0);
        final WorkManager manager = managerAt(FillLevel.QUARTER, storage);
        section(storage).markCompletedCoarse(new ChunkPos(0, 0));
        final AtomicInteger probes = new AtomicInteger();

        assertEquals(1, queue(manager, probes), "a coarse mark must not suppress the quarter-resolution pass");
        assertEquals(1, probes.get(), "the queue probe must construct the finer unit");
    }

    @Test
    void quarterMarkSuppressesTheQuarterPass() throws Exception {
        TestBootstrap.installWorldPreview();
        final PreviewStorage storage = new PreviewStorage(0, 0);
        final WorkManager manager = managerAt(FillLevel.QUARTER, storage);
        section(storage).markCompletedQuarter(new ChunkPos(0, 0));
        final AtomicInteger probes = new AtomicInteger();

        assertEquals(0, queue(manager, probes), "a completed quarter mark satisfies the quarter pass");
        assertEquals(0, probes.get(), "the queue probe must skip the chunk without constructing a unit");
    }

    private static PreviewSection section(PreviewStorage storage) {
        return storage.section4(0, 0, 0, PreviewStorage.FLAG_BIOME);
    }

    /** WorkManager with a non-final QUARTER tier and an executor that records submissions. */
    private static WorkManager managerAt(FillLevel level, PreviewStorage storage) throws Exception {
        TestBootstrap.installWorldPreview();
        final WorkManager manager = new WorkManager(new RenderSettings(), WorldPreviewConfig.defaults());
        set(manager, "previewStorage", storage);
        set(manager, "executorService", new RecordingExecutor());
        final Class<?> tierClass = Class.forName(WorkManager.class.getName() + "$SamplingTier");
        final var ctor = tierClass.getDeclaredConstructors()[0];
        ctor.setAccessible(true);
        set(manager, "samplingTier", ctor.newInstance(new FullQuartSampler(), null, null, level, false, 0L));
        return manager;
    }

    private static int queue(WorkManager manager, AtomicInteger probes) throws Exception {
        return manager.queueForLevel(manager.new QueuePass(), List.of(new ChunkPos(0, 0)), 0, 16,
                PreviewStorage.FLAG_BIOME,
                (BiFunction<ChunkPos, Integer, WorkUnit>) (pos, y) -> {
                    probes.incrementAndGet();
                    return new QueueWorkUnit(manager, pos, y);
                },
                FillLevel.QUARTER);
    }

    private static void set(Object target, String name, Object value) throws Exception {
        final Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }

    private static final class QueueWorkUnit extends WorkUnit {
        QueueWorkUnit(WorkManager manager, ChunkPos pos, int y) {
            super(manager, null, pos, null, y);
        }

        @Override
        protected List<WorkResult> doWork() {
            return List.of();
        }

        @Override
        public long flags() {
            return PreviewStorage.FLAG_BIOME;
        }
    }

    /** Accepts and records submissions but never runs them. */
    private static final class RecordingExecutor extends AbstractExecutorService {
        private volatile boolean shutdown;

        @Override
        public void shutdown() {
            shutdown = true;
        }

        @Override
        public List<Runnable> shutdownNow() {
            shutdown = true;
            return List.of();
        }

        @Override
        public boolean isShutdown() {
            return shutdown;
        }

        @Override
        public boolean isTerminated() {
            return shutdown;
        }

        @Override
        public boolean awaitTermination(long timeout, TimeUnit unit) {
            return true;
        }

        @Override
        public void execute(Runnable command) {
        }

        @Override
        public Future<?> submit(Runnable task) {
            return new FutureTask<>(task, null);
        }
    }
}
