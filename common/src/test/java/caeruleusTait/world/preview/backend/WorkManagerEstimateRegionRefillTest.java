// Modified from original World Preview (https://modrinth.com/mod/world-preview).
// See CHANGES.md for details.
package caeruleusTait.world.preview.backend;

import caeruleusTait.world.preview.RenderSettings;
import caeruleusTait.world.preview.WorldPreview;
import caeruleusTait.world.preview.WorldPreviewConfig;
import caeruleusTait.world.preview.backend.sampler.FullQuartSampler;
import caeruleusTait.world.preview.backend.storage.PreviewStorage;
import caeruleusTait.world.preview.backend.terrain.SurfaceEstimateField;
import caeruleusTait.world.preview.backend.worker.SurfaceEstimateWorkUnit;
import caeruleusTait.world.preview.backend.worker.WorkBatch;
import caeruleusTait.world.preview.backend.worker.WorkUnit;
import caeruleusTait.world.preview.testing.TestBootstrap;
import net.minecraft.SharedConstants;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.registries.Registries;
import net.minecraft.data.registries.VanillaRegistries;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.RandomState;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.parallel.Isolated;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.AbstractExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Deterministic worst-case COLD-WORKER REPLAY, not an end-to-end timing or an
 * estimate of a real game's percentage speedup. Production queueEstimateLevel
 * supplies every anchor and the new batch boundaries. The old comparison keeps
 * exactly that filtered, sorted anchor order but slices it every four units.
 * A separate real SurfaceEstimateField per batch models each batch landing on
 * a worker with no reusable field. No executor actually samples work here.
 *
 * <p>The GridSampler hook counts real fillRegion calls and returns null, forcing
 * the actual compiled CPU bound to populate the entire 33x33 regionGrid at LOD 4.
 * Only four representative quart probes per 16x16-chunk unit are requested: grid
 * corner, fractional interpolation, interior and the last in-unit quart (including
 * the region's far edge). This avoids traversing all 4096 quarts per unit; it does
 * NOT replace the full-region CPU fill with an artificial counter/grid.</p>
 *
 * <p>All returned float bits must equal the unfiltered twelve-anchor reference.
 * Positive and negative regions cover 1/2/3/4 surviving anchors in the FIRST
 * SORTED region. Expected actual refills: old 5 vs new 3 for 1/2/3; both 3 for 4.
 * Direct vanilla bootstrap failures are failures, never GPU/assumption skips.
 * No GPU policy, factory, probe or shared SurfaceEstimateWorkUnit ThreadLocal is used.</p>
 */
@Isolated("Owns the WorldPreview singleton during reflective queue fixtures")
class WorkManagerEstimateRegionRefillTest {
    private static final int REGION_CHUNKS = SurfaceEstimateField.REGION_QUARTS / 4;
    private static final int UNIT_CHUNKS = 16;
    private static final int LOD = 4;
    private static final int[][] PROBES = {{0, 0}, {1, 3}, {32, 32}, {63, 63}};
    private static NoiseGeneratorSettings settings;
    private static RandomState randomState;
    private WorldPreview previousPreview;

    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        final HolderLookup.Provider lookup = VanillaRegistries.createWorldLookup();
        settings = lookup.lookupOrThrow(Registries.NOISE_SETTINGS)
                .getOrThrow(NoiseGeneratorSettings.OVERWORLD).value();
        randomState = RandomState.createForTesting(lookup.lookupOrThrow(Registries.NOISE), 42L, settings);
    }

    @BeforeEach
    void installPreview() throws Exception {
        previousPreview = WorldPreview.get();
        TestBootstrap.installWorldPreview(false);
    }

    @AfterEach
    void restorePreview() throws Exception {
        final Field instance = WorldPreview.class.getDeclaredField("INSTANCE");
        instance.setAccessible(true);
        instance.set(null, previousPreview);
    }

    @ParameterizedTest(name = "firstRegionX={0}, firstSortedRegionSurvivors={1}")
    @CsvSource({"1,1", "1,2", "1,3", "1,4", "-3,1", "-3,2", "-3,3", "-3,4"})
    void regionBatchesReduceRealCpuRefillsWithoutChangingAnyReturnedFloatBits(
            int firstRegionX, int remaining) throws Exception {
        final int regionZ = firstRegionX > 0 ? 1 : -1;
        final QueuePlan full = queue(firstRegionX, regionZ, 4);
        final QueuePlan filtered = queue(firstRegionX, regionZ, remaining);
        assertEquals(12, full.anchors().size(), "full-anchor reference must cover all three regions");
        assertEquals(8 + remaining, filtered.anchors().size());
        assertTrue(full.anchors().containsAll(filtered.anchors()));
        assertEquals(firstRegionX + 1, Math.floorDiv(filtered.ordered().getFirst().x(), REGION_CHUNKS),
                "the filtered center region must be first in the production order");
        assertEquals(remaining, filtered.batches().getFirst().size());

        final List<List<ChunkPos>> oldFixedFour = new ArrayList<>();
        for (int i = 0; i < filtered.ordered().size(); i += 4) {
            oldFixedFour.add(List.copyOf(filtered.ordered().subList(i, Math.min(i + 4, filtered.ordered().size()))));
        }
        final Replay reference = replay(full.batches());
        final Replay old = replay(oldFixedFour);
        final Replay region = replay(filtered.batches());
        assertEquals(3, reference.refills());
        assertEquals(remaining == 4 ? 3 : 5, old.refills(), "measured real CPU fills, not inferred region counts");
        assertEquals(3, region.refills());
        assertEquals(12 * PROBES.length, reference.bits().size());
        assertEquals((8 + remaining) * PROBES.length, region.bits().size());
        assertEquals(old.bits(), region.bits(), "every probe must preserve raw float bits across batch boundaries");
        for (var result : region.bits().entrySet()) {
            assertEquals(reference.bits().get(result.getKey()), result.getValue(),
                    "filtered anchor differs from the full-anchor reference at " + result.getKey());
        }
        System.out.printf(Locale.ROOT,
                "[WP-ESTIMATE-REFILL] scope=worst-case-cold-worker-replay,seed=42,cpu_bound=true,"
                        + "first_region_x=%d,region_z=%d,first_survivors=%d,anchors=%d,probes=%d,"
                        + "old_fixed4_batches=%d,new_region_batches=%d,old_refills=%d,new_refills=%d,"
                        + "full_reference_refills=%d,all_float_bits_equal=true,game_percentage=not_measured%n",
                firstRegionX, regionZ, remaining, filtered.anchors().size(), region.bits().size(),
                oldFixedFour.size(), filtered.batches().size(), old.refills(), region.refills(), reference.refills());
    }

    /** Real queue filtering and real WorkBatch anchors; submitted tasks never execute. */
    private static QueuePlan queue(int firstRegionX, int regionZ, int remaining) throws Exception {
        final WorldPreviewConfig config = WorldPreviewConfig.defaults();
        config.gpuAcceleration = false;
        final WorkManager manager = new WorkManager(new RenderSettings(), config);
        final PreviewStorage storage = new PreviewStorage(-64, 320);
        set(manager, "previewStorage", storage);
        final Class<?> tier = Class.forName(WorkManager.class.getName() + "$SamplingTier");
        final var ctor = tier.getDeclaredConstructors()[0];
        ctor.setAccessible(true);
        set(manager, "samplingTier", ctor.newInstance(new FullQuartSampler(), null, null, FillLevel.FULL, true, 0L));
        final HoldingExecutor worker = new HoldingExecutor();
        final HoldingExecutor producer = new HoldingExecutor();
        set(manager, "executorService", worker);
        set(manager, "queueChunksService", producer);
        try {
            final List<ChunkPos> input = new ArrayList<>();
            final Set<Long> expected = new HashSet<>();
            for (int region = 0; region < 3; region++) {
                for (int index = 0; index < 4; index++) {
                    final ChunkPos anchor = new ChunkPos((firstRegionX + region) * REGION_CHUNKS + (index & 1) * UNIT_CHUNKS,
                            regionZ * REGION_CHUNKS + (index >> 1) * UNIT_CHUNKS);
                    input.add(anchor); // Include filtered anchors: the production probe must actually exclude them.
                    if (region == 1 && index >= remaining) {
                        storage.section4(anchor, 0, PreviewStorage.FLAG_HEIGHT).markCompleted(anchor);
                    } else {
                        expected.add(anchor.pack());
                    }
                }
            }
            assertEquals(expected.size(), manager.queueEstimateLevel(manager.new QueuePass(), input, UNIT_CHUNKS));
            @SuppressWarnings("unchecked")
            final List<WorkBatch> actual = (List<WorkBatch>) get(manager, "currentBatches");
            assertEquals(3, actual.size(), "one batch per real field region, including the partial region");
            assertEquals(actual.size(), worker.tasks.size(), "every real batch must have a worker submission");
            final List<List<ChunkPos>> groups = new ArrayList<>();
            final List<ChunkPos> ordered = new ArrayList<>();
            final Set<Long> anchors = new HashSet<>();
            final Set<RegionKey> regions = new HashSet<>();
            for (WorkBatch batch : actual) {
                assertTrue(!batch.workUnits.isEmpty() && batch.workUnits.size() <= 4);
                final List<ChunkPos> group = new ArrayList<>();
                final Set<RegionKey> batchRegions = new HashSet<>();
                for (WorkUnit unit : batch.workUnits) {
                    assertInstanceOf(SurfaceEstimateWorkUnit.class, unit);
                    assertEquals(UNIT_CHUNKS, unit.coverageChunks());
                    assertEquals(PreviewStorage.FLAG_HEIGHT, unit.flags());
                    final ChunkPos anchor = unit.chunk();
                    assertTrue(anchors.add(anchor.pack()), "duplicate queued anchor " + anchor);
                    group.add(anchor);
                    batchRegions.add(new RegionKey(Math.floorDiv(anchor.x(), REGION_CHUNKS),
                            Math.floorDiv(anchor.z(), REGION_CHUNKS)));
                }
                assertEquals(1, batchRegions.size(), "new batch cannot cross a SurfaceEstimateField region");
                assertTrue(regions.add(batchRegions.iterator().next()), "a region cannot be split across worker batches");
                groups.add(List.copyOf(group));
                ordered.addAll(group);
            }
            assertEquals(expected, anchors, "all and only surviving anchors must be queued");
            assertEquals(0, storage.writeCounter(), "queue fixture must not run WorkBatch.process");
            return new QueuePlan(List.copyOf(groups), List.copyOf(ordered), Set.copyOf(anchors));
        } finally {
            manager.suspend();
            worker.shutdownNow();
            producer.shutdownNow();
        }
    }

    private static Replay replay(List<List<ChunkPos>> batches) {
        final AtomicInteger refills = new AtomicInteger();
        final Map<Probe, Integer> bits = new HashMap<>();
        for (List<ChunkPos> batch : batches) {
            final SurfaceEstimateField field = new SurfaceEstimateField(randomState, settings, LOD,
                    (x, z, width, height, stride, canceled) -> {
                        refills.incrementAndGet();
                        assertEquals(33, width);
                        assertEquals(33, height);
                        assertEquals(16, stride);
                        assertEquals(0, Math.floorMod(x, SurfaceEstimateField.REGION_QUARTS * 4));
                        assertEquals(0, Math.floorMod(z, SurfaceEstimateField.REGION_QUARTS * 4));
                        assertFalse(canceled.getAsBoolean());
                        return null; // Real fillRegion MUST fall back to its compiled CPU bound.
                    });
            for (ChunkPos anchor : batch) {
                for (int[] offset : PROBES) {
                    final Probe probe = new Probe(anchor.x() * 4 + offset[0], anchor.z() * 4 + offset[1]);
                    final float value = field.sampleQuart(probe.x(), probe.z());
                    assertFalse(field.isUnavailable(), "overworld CPU surface bound must be available");
                    assertTrue(Float.isFinite(value), "real CPU grid must return a finite estimate at " + probe);
                    assertNull(bits.put(probe, Float.floatToRawIntBits(value)), "every anchor probe must occur once");
                }
            }
        }
        return new Replay(refills.get(), Map.copyOf(bits));
    }

    private record QueuePlan(List<List<ChunkPos>> batches, List<ChunkPos> ordered, Set<Long> anchors) {}
    private record RegionKey(int x, int z) {}
    private record Probe(int x, int z) {}
    private record Replay(int refills, Map<Probe, Integer> bits) {}

    private static Object get(Object target, String name) throws Exception {
        final Field field = WorkManager.class.getDeclaredField(name);
        field.setAccessible(true);
        return field.get(target);
    }

    private static void set(Object target, String name, Object value) throws Exception {
        final Field field = WorkManager.class.getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }

    private static final class HoldingExecutor extends AbstractExecutorService {
        final List<Runnable> tasks = new ArrayList<>();
        boolean shutdown;
        @Override public void execute(Runnable command) { tasks.add(command); }
        @Override public void shutdown() { shutdown = true; }
        @Override public List<Runnable> shutdownNow() { shutdown = true; return List.copyOf(tasks); }
        @Override public boolean isShutdown() { return shutdown; }
        @Override public boolean isTerminated() { return shutdown; }
        @Override public boolean awaitTermination(long timeout, TimeUnit unit) { return shutdown; }
    }
}
