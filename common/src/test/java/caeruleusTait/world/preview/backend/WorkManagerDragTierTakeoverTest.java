package caeruleusTait.world.preview.backend;

import caeruleusTait.world.preview.RenderSettings;
import caeruleusTait.world.preview.WorldPreviewConfig;
import caeruleusTait.world.preview.backend.sampler.FullQuartSampler;
import caeruleusTait.world.preview.backend.sampler.RefineFullSampler;
import caeruleusTait.world.preview.backend.sampler.RefineQuarterSampler;
import caeruleusTait.world.preview.backend.sampler.SingleQuartSampler;
import caeruleusTait.world.preview.backend.storage.PreviewSection;
import caeruleusTait.world.preview.backend.storage.PreviewStorage;
import caeruleusTait.world.preview.testing.TestBootstrap;
import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.ChunkPos;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.List;
import java.util.concurrent.AbstractExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

class WorkManagerDragTierTakeoverTest {
    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void quarterRefinementCanBeTakenOverAndReleasedIntoTheStagedChain() throws Exception {
        final WorkManager manager = manager();
        assertTrue(manager.enterInitialFill(FillLevel.SINGLE));
        assertTrue(manager.advanceInitialFill());
        assertTier(manager, FillLevel.QUARTER, RefineQuarterSampler.class, true, false, FillLevel.SINGLE);

        final PreviewStorage storage = new PreviewStorage(0, 0);
        final ChunkPos chunk = new ChunkPos(0, 0);
        final PreviewSection section = storage.section4(chunk, 0, PreviewStorage.FLAG_BIOME);
        section.markCompletedCoarse(chunk);
        set(manager, "previewStorage", storage);
        final long epochBeforeTakeover = tierEpoch(manager);

        manager.ensureDragTierWhileDragging();
        assertTier(manager, FillLevel.SINGLE, SingleQuartSampler.class, false, false, null);
        assertEquals(epochBeforeTakeover + 1, tierEpoch(manager));
        assertTrue(section.isCompletedAtLeast(chunk, FillLevel.SINGLE),
                "drag takeover must retain reusable coarse completion data");

        final Object singleTier = currentTier(manager);
        final long epochAfterTakeover = tierEpoch(manager);
        manager.ensureDragTierWhileDragging();
        assertSame(singleTier, currentTier(manager), "repeated takeover of SINGLE is idempotent");
        assertEquals(epochAfterTakeover, tierEpoch(manager));

        assertTrue(manager.enterDragReleaseFill(FillLevel.SINGLE));
        assertTier(manager, FillLevel.QUARTER, RefineQuarterSampler.class, true, false, FillLevel.SINGLE);
        assertTrue(manager.advanceInitialFill());
        assertTier(manager, FillLevel.FULL, RefineFullSampler.class, true, true, FillLevel.QUARTER);
        assertFalse(manager.advanceInitialFill(), "the final refinement stage cannot advance further");
        manager.finishInitialFill();
        assertTier(manager, FillLevel.FULL, FullQuartSampler.class, false, true, null);
    }

    @Test
    void fullRefinementCanBeTakenOverEvenWhenItIsTheFinalStage() throws Exception {
        final WorkManager manager = manager();
        assertTrue(manager.enterInitialFill(FillLevel.SINGLE));
        assertTrue(manager.advanceInitialFill());
        assertTrue(manager.advanceInitialFill());
        assertTier(manager, FillLevel.FULL, RefineFullSampler.class, true, true, FillLevel.QUARTER);

        final long epochBeforeTakeover = tierEpoch(manager);
        manager.ensureDragTierWhileDragging();

        assertTier(manager, FillLevel.SINGLE, SingleQuartSampler.class, false, false, null);
        assertEquals(epochBeforeTakeover + 1, tierEpoch(manager));
        assertTrue(manager.enterDragReleaseFill(FillLevel.SINGLE));
        assertTier(manager, FillLevel.QUARTER, RefineQuarterSampler.class, true, false, FillLevel.SINGLE);
    }

    @Test
    void anExistingSingleTierIsNotRestarted() throws Exception {
        final WorkManager manager = manager();
        assertTrue(manager.enterInitialFill(FillLevel.SINGLE));
        assertTier(manager, FillLevel.SINGLE, SingleQuartSampler.class, false, false, null);

        final Object singleTier = currentTier(manager);
        final long epochBeforeTakeover = tierEpoch(manager);
        manager.ensureDragTierWhileDragging();

        assertSame(singleTier, currentTier(manager));
        assertEquals(epochBeforeTakeover, tierEpoch(manager));
    }

    private static WorkManager manager() throws Exception {
        TestBootstrap.installWorldPreview();
        final RenderSettings settings = new RenderSettings();
        settings.samplerType = RenderSettings.SamplerType.FULL;
        final WorldPreviewConfig config = WorldPreviewConfig.defaults();
        config.dragDownsamples = true;
        final WorkManager manager = new WorkManager(settings, config);
        set(manager, "executorService", new RecordingExecutor());
        return manager;
    }

    private static void assertTier(WorkManager manager, FillLevel level, Class<?> sampler,
                                   boolean refinement, boolean finalStage, FillLevel prerequisite) throws Exception {
        final Object tier = currentTier(manager);
        assertEquals(level, component(tier, "level"));
        assertEquals(sampler, component(tier, "sampler").getClass());
        assertEquals(refinement, component(tier, "isRefinement"));
        assertEquals(finalStage, component(tier, "finalStage"));
        assertEquals(prerequisite, component(tier, "prerequisite"));
    }

    private static Object currentTier(WorkManager manager) throws Exception {
        return get(manager, "samplingTier");
    }

    private static long tierEpoch(WorkManager manager) throws Exception {
        return ((AtomicLong) get(manager, "dragTierEpoch")).get();
    }

    private static Object component(Object target, String name) throws Exception {
        final Method method = target.getClass().getDeclaredMethod(name);
        method.setAccessible(true);
        return method.invoke(target);
    }

    private static Object get(Object target, String name) throws Exception {
        final Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        return field.get(target);
    }

    private static void set(Object target, String name, Object value) throws Exception {
        final Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }

    private static final class RecordingExecutor extends AbstractExecutorService {
        private volatile boolean shutdown;

        @Override public void shutdown() { shutdown = true; }
        @Override public List<Runnable> shutdownNow() { shutdown = true; return List.of(); }
        @Override public boolean isShutdown() { return shutdown; }
        @Override public boolean isTerminated() { return shutdown; }
        @Override public boolean awaitTermination(long timeout, TimeUnit unit) { return true; }
        @Override public void execute(Runnable command) { }
    }
}
