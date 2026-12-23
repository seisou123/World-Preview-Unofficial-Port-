// Modified from original World Preview (https://modrinth.com/mod/world-preview).
// See CHANGES.md for details.
package caeruleusTait.world.preview.backend.worker;

import caeruleusTait.world.preview.WorldPreviewConfig;
import caeruleusTait.world.preview.backend.sampler.FullQuartSampler;
import caeruleusTait.world.preview.backend.storage.PreviewStorage;
import caeruleusTait.world.preview.backend.worker.gpu.GpuHeightScan26;
import caeruleusTait.world.preview.backend.worker.gpu.GpuPolicy;
import caeruleusTait.world.preview.backend.worker.gpu.VulkanGpu;
import caeruleusTait.world.preview.domain.task.TaskResult;
import caeruleusTait.world.preview.domain.task.TaskState;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.QuartPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.data.registries.VanillaRegistries;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.NoiseBiomeResolver;
import net.minecraft.world.level.biome.BiomeSource;
import net.minecraft.world.level.biome.Climate;
import net.minecraft.world.level.biome.MultiNoiseBiomeSource;
import net.minecraft.world.level.biome.MultiNoiseBiomeSourceParameterList;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.densityfunction.SamplerContext;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;

import java.lang.management.ManagementFactory;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/**
 * Opt-in ({@code -DWP_BENCH=true}) benchmark of the real climate work units.
 *
 * <p>Only the production sampling path is timed: {@link FullChunkWorkUnit#work()}
 * with a {@link FullQuartSampler} over the usual 49 layers (-64..320 step 8,
 * 784 points, i.e. above the production {@code doSampleAll} admission of 768)
 * and a single-layer {@link LayerChunkWorkUnit} (16 points, per-point fallback).
 * The world fixture is the same reflective one the existing batch tests use
 * ({@code SampleUtilsBatchTest}): a real {@link RandomState}/vanilla
 * {@link MultiNoiseBiomeSource} with no world, server or game launch.</p>
 *
 * <p>Three paired modes alternate per round:</p>
 * <ul>
 *   <li>{@code CPU_LEGACY} — test-local copy of the pre-optimisation
 *       {@code doSample} (six {@code sampleValue} calls, raw shorts, then
 *       {@code createResolver} lookup), with the GPU policy off;</li>
 *   <li>{@code CPU_OPT} — production {@code doSample} with the GPU policy off;</li>
 *   <li>{@code GPU} — production batch path ({@code doSampleAll}) with the GPU
 *       policy on.</li>
 * </ul>
 *
 * <p>Every timed run is verified outside the timers against the legacy result:
 * per-{@link WorkResult} count, quart Y, buffer size, each quart X/Z and each
 * short value (biome plus all six raw-noise channels). Thread allocation is
 * sampled for the calling thread only. The GPU modes are skipped with an
 * assumption when Vulkan float64 is unavailable, so a CPU run is never reported
 * as GPU performance.</p>
 */
@ResourceLock("worldpreview.gpuHeightScan")
@ResourceLock("java.lang.System.properties")
class ClimateWorkUnitBench {

    /** 49 layers from -64 through 320 inclusive, as the production fill uses. */
    private static final int Y_MIN = -64;
    private static final int Y_MAX = 320;
    private static final int Y_STRIDE = 8;
    private static final int FULL_POINTS = 16 * ((Y_MAX - Y_MIN) / Y_STRIDE + 1);
    private static final int LAYER_POINTS = 16;
    private static final int REPS = Integer.getInteger("wp.climateWorkUnitRepeats", 25);
    private static final int WARMUP = 3;

    private static HolderLookup.Provider lookup;
    private static NoiseGeneratorSettings settings;
    private static MultiNoiseBiomeSource biomeSource;

    private static final com.sun.management.ThreadMXBean THREAD_BEAN = threadBean();

    @BeforeAll
    static void bootstrap() {
        try {
            SharedConstants.tryDetectVersion();
            Bootstrap.bootStrap();
            lookup = VanillaRegistries.createWorldLookup();
            settings = lookup.lookupOrThrow(Registries.NOISE_SETTINGS)
                    .getOrThrow(NoiseGeneratorSettings.OVERWORLD).value();
            biomeSource = MultiNoiseBiomeSource.createFromList(
                    new MultiNoiseBiomeSourceParameterList(
                            MultiNoiseBiomeSourceParameterList.Preset.OVERWORLD,
                            lookup.lookupOrThrow(Registries.BIOME)).parameters());
        } catch (Throwable t) {
            Assumptions.abort("Worldgen bootstrap unavailable: " + t);
        }
    }

    @Test
    void fullAndLayerWorkUnitsAgreeAcrossCpuLegacyCpuOptAndGpu() throws Exception {
        Assumptions.assumeTrue(Boolean.getBoolean("WP_BENCH"),
                "opt-in benchmark: run with -DWP_BENCH=true");
        Assumptions.assumeTrue(REPS >= 15, "benchmark needs at least 15 repetitions");

        final String previousProperty = System.getProperty(GpuPolicy.PROPERTY);
        final boolean previousAllowed = GpuPolicy.enabled();
        final RandomState state = RandomState.createForTesting(
                lookup.lookupOrThrow(Registries.NOISE), 42L, settings);
        final Climate.Sampler reference = state.createClimateSampler(SamplerContext.EMPTY_UNCACHED);
        final NoiseBasedChunkGenerator generator = new NoiseBasedChunkGenerator(biomeSource,
                lookup.lookupOrThrow(Registries.NOISE_SETTINGS)
                        .getOrThrow(NoiseGeneratorSettings.OVERWORLD));

        final SampleUtils prod = allocate(SampleUtils.class);
        injectSampleUtils(prod, generator, state, reference, true);
        final LegacySampleUtils legacy = allocate(LegacySampleUtils.class);
        injectSampleUtils(legacy, generator, state, reference, true);
        final SampleUtils prodNonRaw = allocate(SampleUtils.class);
        injectSampleUtils(prodNonRaw, generator, state, reference, false);
        final LegacySampleUtils legacyNonRaw = allocate(LegacySampleUtils.class);
        injectSampleUtils(legacyNonRaw, generator, state, reference, false);

        // Establish the biome id map and the exact point list outside all timers.
        final ChunkPos chunk = new ChunkPos(0, 0);
        final FullQuartSampler sampler = new FullQuartSampler();
        final List<BlockPos> fullPoints = new ArrayList<>(FULL_POINTS);
        for (int y = Y_MIN; y <= Y_MAX; y += Y_STRIDE) {
            fullPoints.addAll(sampler.blocksForChunk(chunk, y));
        }
        assertEquals(FULL_POINTS, fullPoints.size(), "49 layers of 16 quart points");
        final Map<Holder<Biome>, Short> biomeIds = new LinkedHashMap<>();
        for (BlockPos p : fullPoints) {
            final Holder<Biome> biome = prod.doSample(p).biome();
            if (biome != null) {
                biomeIds.computeIfAbsent(biome, k -> (short) biomeIds.size());
            }
        }
        final List<BlockPos> layerPoints = sampler.blocksForChunk(chunk, Y_MIN);
        assertEquals(LAYER_POINTS, layerPoints.size());

        final GpuHeightScan26 scanner;
        try {
            setGpu(true);
            try (VulkanGpu probe = VulkanGpu.createOrNull()) {
                Assumptions.assumeTrue(probe != null && probe.supportsFloat64(),
                        "Vulkan float64 unavailable: benchmark skipped instead of reporting CPU as GPU");
                scanner = GpuHeightScan26.create(prod);
            }
        } finally {
            restoreGpu(previousProperty, previousAllowed);
        }
        Assumptions.assumeTrue(scanner != null,
                "GPU climate scanner unavailable: benchmark skipped instead of reporting CPU as GPU");

        final PreviewStorage storage = new PreviewStorage(Y_MIN, Y_MAX);
        try {
            injectField(SampleUtils.class, prod, "gpuHeightScan", scanner);
            injectField(SampleUtils.class, prod, "gpuHeightScanTried", true);

            // Prove the production admission really lets these 784 points reach
            // the batch path; otherwise the "GPU" rows would silently time the CPU.
            setGpu(true);
            assertNotNull(prod.doSampleAll(fullPoints, () -> false),
                    "production doSampleAll admission must accept 784 raw quart points");

            final BenchFullUnit fullLegacy = fullUnit(legacy, biomeIds, storage, chunk);
            final BenchFullUnit fullOpt = fullUnit(prod, biomeIds, storage, chunk);
            final BenchFullUnit fullGpu = fullUnit(prod, biomeIds, storage, chunk);
            final BenchLayerUnit layerLegacy = layerUnit(legacy, biomeIds, storage, chunk);
            final BenchLayerUnit layerOpt = layerUnit(prod, biomeIds, storage, chunk);
            final BenchLayerUnit layerGpu = layerUnit(prod, biomeIds, storage, chunk);
            final BenchLayerUnit layerLegacyNonRaw = layerUnit(legacyNonRaw, biomeIds, storage, chunk);
            final BenchLayerUnit layerOptNonRaw = layerUnit(prodNonRaw, biomeIds, storage, chunk);

            for (int i = 0; i < WARMUP; i++) {
                setGpu(false);
                final List<WorkResult> warmLegacy = fullLegacy.work();
                final List<WorkResult> warmOpt = fullOpt.work();
                setGpu(true);
                final List<WorkResult> warmGpu = fullGpu.work();
                assertSame(label("warm-full", i), warmLegacy, warmOpt);
                assertSame(label("warm-full", i), warmLegacy, warmGpu);
            }

            final long[] legacyNs = new long[REPS];
            final long[] optNs = new long[REPS];
            final long[] gpuNs = new long[REPS];
            final long[] legacyBytes = new long[REPS];
            final long[] optBytes = new long[REPS];
            final long[] gpuBytes = new long[REPS];
            int verifiedResults = 0, verifiedSamples = 0;
            for (int run = 0; run < REPS; run++) {
                final boolean reverse = (run & 1) == 1;
                final Timing first = reverse ? gpu(fullGpu) : legacy(fullLegacy);
                final Timing second = opt(fullOpt);
                final Timing third = reverse ? legacy(fullLegacy) : gpu(fullGpu);
                final Timing l = reverse ? third : first;
                final Timing g = reverse ? first : third;
                assertEquals(7 * ((Y_MAX - Y_MIN) / Y_STRIDE + 1), second.results.size(),
                        "one biome result plus six raw channels per layer");
                assertSame(label("full", run), l.results, second.results);
                assertSame(label("full", run), l.results, g.results);
                verifiedResults = l.results.size();
                verifiedSamples = countSamples(l.results);
                legacyNs[run] = l.ns;
                legacyBytes[run] = l.bytes;
                optNs[run] = second.ns;
                optBytes[run] = second.bytes;
                gpuNs[run] = g.ns;
                gpuBytes[run] = g.bytes;
            }
            report("full-raw", "CPU_LEGACY", FULL_POINTS, legacyNs, legacyBytes);
            report("full-raw", "CPU_OPT", FULL_POINTS, optNs, optBytes);
            report("full-raw", "GPU", FULL_POINTS, gpuNs, gpuBytes);

            final long[] llNs = new long[REPS], loNs = new long[REPS], lgNs = new long[REPS];
            final long[] llB = new long[REPS], loB = new long[REPS], lgB = new long[REPS];
            for (int run = 0; run < REPS; run++) {
                final boolean reverse = (run & 1) == 1;
                final Timing first = reverse ? gpu(layerGpu) : legacy(layerLegacy);
                final Timing second = opt(layerOpt);
                final Timing third = reverse ? legacy(layerLegacy) : gpu(layerGpu);
                final Timing l = reverse ? third : first;
                final Timing g = reverse ? first : third;
                assertSame(label("layer", run), l.results, second.results);
                assertSame(label("layer", run), l.results, g.results);
                llNs[run] = l.ns; llB[run] = l.bytes;
                loNs[run] = second.ns; loB[run] = second.bytes;
                lgNs[run] = g.ns; lgB[run] = g.bytes;
            }
            report("layer-raw-16pt-fallback", "CPU_LEGACY", LAYER_POINTS, llNs, llB);
            report("layer-raw-16pt-fallback", "CPU_OPT", LAYER_POINTS, loNs, loB);
            report("layer-raw-16pt-fallback", "GPU_16PT_FALLBACK", LAYER_POINTS, lgNs, lgB);

            final long[] nlNs = new long[REPS], noNs = new long[REPS];
            final long[] nlB = new long[REPS], noB = new long[REPS];
            for (int run = 0; run < REPS; run++) {
                final Timing legacyRun = legacy(layerLegacyNonRaw);
                final Timing optRun = opt(layerOptNonRaw);
                assertSame(label("layer-nonraw", run), legacyRun.results, optRun.results);
                nlNs[run] = legacyRun.ns; nlB[run] = legacyRun.bytes;
                noNs[run] = optRun.ns; noB[run] = optRun.bytes;
            }
            report("layer-nonraw-16pt", "CPU_LEGACY", LAYER_POINTS, nlNs, nlB);
            report("layer-nonraw-16pt", "CPU_OPT", LAYER_POINTS, noNs, noB);

            System.out.printf(Locale.ROOT,
                    "[CLIMATE-WU] verified scenario=full-raw,rounds=%d,results=%d,samples=%d,allChannelsEqual=true%n",
                    REPS, verifiedResults, verifiedSamples);
        } finally {
            try {
                scanner.close();
            } catch (Throwable ignored) {
                // The benchmark result is already collected; a close failure must not mask it.
            }
            injectField(SampleUtils.class, prod, "gpuHeightScan", null);
            if (previousProperty == null) {
                System.clearProperty(GpuPolicy.PROPERTY);
            } else {
                System.setProperty(GpuPolicy.PROPERTY, previousProperty);
            }
            GpuPolicy.configure(previousAllowed);
        }
    }

    // ---- timing ---------------------------------------------------------

    private record Timing(long ns, long bytes, List<WorkResult> results) {}

    private Timing legacy(BenchUnit unit) {
        setGpu(false);
        return time(unit);
    }

    private Timing opt(BenchUnit unit) {
        setGpu(false);
        return time(unit);
    }

    private Timing gpu(BenchUnit unit) {
        setGpu(true);
        return time(unit);
    }

    private static Timing time(BenchUnit unit) {
        final long bytesBefore = allocatedBytes();
        final long start = System.nanoTime();
        final List<WorkResult> results = unit.work();
        final long elapsed = System.nanoTime() - start;
        final long bytes = allocatedBytes() - bytesBefore;
        return new Timing(elapsed, bytes, results);
    }

    private static long allocatedBytes() {
        if (THREAD_BEAN == null) {
            return 0L;
        }
        try {
            return THREAD_BEAN.getThreadAllocatedBytes(Thread.currentThread().getId());
        } catch (Throwable t) {
            return 0L;
        }
    }

    private static com.sun.management.ThreadMXBean threadBean() {
        try {
            final java.lang.management.ThreadMXBean bean = ManagementFactory.getThreadMXBean();
            if (bean instanceof com.sun.management.ThreadMXBean extended) {
                return extended;
            }
        } catch (Throwable ignored) {
            // No allocation accounting available; bytes are reported as zero.
        }
        return null;
    }

    private static void report(String scenario, String mode, int points, long[] ns, long[] bytes) {
        final long[] sortedNs = ns.clone();
        final long[] sortedBytes = bytes.clone();
        Arrays.sort(sortedNs);
        Arrays.sort(sortedBytes);
        final long p50 = sortedNs[(int) Math.ceil(0.50 * sortedNs.length) - 1];
        final long p95 = sortedNs[(int) Math.ceil(0.95 * sortedNs.length) - 1];
        final long medianBytes = sortedBytes[sortedBytes.length / 2];
        System.out.printf(Locale.ROOT,
                "[CLIMATE-WU] row mode=%s,points=%d,ns=%d,bytes=%d,scenario=%s%n",
                mode, points, p50, medianBytes, scenario);
        System.out.printf(Locale.ROOT,
                "[CLIMATE-WU] stats scenario=%s,mode=%s,points=%d,rounds=%d,"
                        + "p50_ns=%d,p95_ns=%d,min_ns=%d,ns_per_point=%.3f,bytes=%d,scope=workunit%n",
                scenario, mode, points, ns.length, p50, p95, sortedNs[0],
                (double) p50 / points, medianBytes);
    }

    // ---- result verification --------------------------------------------

    private static String label(String scenario, int run) {
        return scenario + " run " + run;
    }

    private static int countSamples(List<WorkResult> results) {
        int count = 0;
        for (WorkResult result : results) {
            count += result.results().size();
        }
        return count;
    }

    /** Compares structure, count, coordinates and every value (biome + raw channels). */
    private static void assertSame(String label, List<WorkResult> expected, List<WorkResult> actual) {
        assertEquals(expected.size(), actual.size(), label + " result count");
        for (int i = 0; i < expected.size(); i++) {
            final WorkResult e = expected.get(i);
            final WorkResult a = actual.get(i);
            assertEquals(e.quartY(), a.quartY(), label + " quartY " + i);
            assertEquals(e.structures().size(), a.structures().size(), label + " structures " + i);
            assertEquals(e.results().size(), a.results().size(), label + " buffer size " + i);
            for (int j = 0; j < e.results().size(); j++) {
                final WorkResult.BlockResult eb = e.results().get(j);
                final WorkResult.BlockResult ab = a.results().get(j);
                assertEquals(eb.quartX(), ab.quartX(), label + " quartX " + i + "/" + j);
                assertEquals(eb.quartZ(), ab.quartZ(), label + " quartZ " + i + "/" + j);
                assertEquals(eb.value(), ab.value(), label + " value " + i + "/" + j);
            }
        }
    }

    // ---- production path fixtures ---------------------------------------

    private static BenchFullUnit fullUnit(SampleUtils utils, Map<Holder<Biome>, Short> ids,
                                          PreviewStorage storage, ChunkPos chunk) throws Exception {
        final BenchFullUnit unit = allocate(BenchFullUnit.class);
        injectField(FullChunkWorkUnit.class, unit, "sampler", new FullQuartSampler());
        injectField(FullChunkWorkUnit.class, unit, "yMin", Y_MIN);
        injectField(FullChunkWorkUnit.class, unit, "yMax", Y_MAX);
        injectField(FullChunkWorkUnit.class, unit, "yStride", Y_STRIDE);
        injectWorkUnit(unit, utils, storage, chunk, 0);
        unit.biomeIds = ids;
        return unit;
    }

    private static BenchLayerUnit layerUnit(SampleUtils utils, Map<Holder<Biome>, Short> ids,
                                            PreviewStorage storage, ChunkPos chunk) throws Exception {
        final BenchLayerUnit unit = allocate(BenchLayerUnit.class);
        injectField(LayerChunkWorkUnit.class, unit, "sampler", new FullQuartSampler());
        injectWorkUnit(unit, utils, storage, chunk, Y_MIN);
        unit.biomeIds = ids;
        return unit;
    }

    private static void injectWorkUnit(WorkUnit unit, SampleUtils utils, PreviewStorage storage,
                                       ChunkPos chunk, int y) throws Exception {
        injectField(WorkUnit.class, unit, "sampleUtils", utils);
        injectField(WorkUnit.class, unit, "chunkPos", chunk);
        injectField(WorkUnit.class, unit, "storage", storage);
        injectField(WorkUnit.class, unit, "y", y);
        injectField(WorkUnit.class, unit, "primarySection",
                storage.section4(chunk, y, PreviewStorage.FLAG_BIOME));
        injectField(WorkUnit.class, unit, "taskState", new AtomicReference<>(TaskState.QUEUED));
        injectField(WorkUnit.class, unit, "taskResult", new AtomicReference<TaskResult<?>>());
    }

    private static void injectSampleUtils(SampleUtils utils, NoiseBasedChunkGenerator generator,
                                          RandomState state, Climate.Sampler sampler,
                                          boolean raw) throws Exception {
        injectField(SampleUtils.class, utils, "biomeSource", biomeSource);
        injectField(SampleUtils.class, utils, "randomState", state);
        injectField(SampleUtils.class, utils, "noiseGeneratorSettings", settings);
        injectField(SampleUtils.class, utils, "climateSampler", sampler);
        injectField(SampleUtils.class, utils, "chunkGenerator", generator);
        final WorldPreviewConfig config = WorldPreviewConfig.defaults();
        config.storeNoiseSamples = raw;
        injectField(SampleUtils.class, utils, "cfg", config);
        if (utils instanceof LegacySampleUtils legacy) {
            legacy.legacySampler = sampler;
            legacy.legacySource = biomeSource;
        }
    }

    private static void setGpu(boolean enabled) {
        System.setProperty(GpuPolicy.PROPERTY, Boolean.toString(enabled));
        GpuPolicy.configure(enabled);
    }

    private static void restoreGpu(String previousProperty, boolean previousAllowed) {
        if (previousProperty == null) {
            System.clearProperty(GpuPolicy.PROPERTY);
        } else {
            System.setProperty(GpuPolicy.PROPERTY, previousProperty);
        }
        GpuPolicy.configure(previousAllowed);
    }

    // ---- minimal test subclasses ---------------------------------------

    private interface BenchUnit {
        List<WorkResult> work();
    }

    private static final class BenchFullUnit extends FullChunkWorkUnit implements BenchUnit {
        Map<Holder<Biome>, Short> biomeIds;

        private BenchFullUnit() {
            super(null, null, null, null, null, 0, 0, 1);
        }

        @Override
        public short biomeIdFrom(Holder<Biome> holder) {
            final Short id = biomeIds == null ? null : biomeIds.get(holder);
            return id == null ? (short) -1 : id;
        }
    }

    private static final class BenchLayerUnit extends LayerChunkWorkUnit implements BenchUnit {
        Map<Holder<Biome>, Short> biomeIds;

        private BenchLayerUnit() {
            super(null, null, null, null, null, 0);
        }

        @Override
        public short biomeIdFrom(Holder<Biome> holder) {
            final Short id = biomeIds == null ? null : biomeIds.get(holder);
            return id == null ? (short) -1 : id;
        }
    }

    /**
     * Test-local copy of the pre-optimisation per-point consumer: six
     * {@code sampleValue} calls, preview-short encoding, then a fresh
     * {@code createResolver} biome lookup. Never constructed (allocated like
     * the other minimal fixtures); it exists to time the old CPU path in the
     * same JVM.
     */
    private static final class LegacySampleUtils extends SampleUtils {
        Climate.Sampler legacySampler;
        BiomeSource legacySource;

        private LegacySampleUtils() throws java.io.IOException {
            super(null, null, null, null, null, null, null);
        }

        @Override
        public BiomeResult doSample(BlockPos pos) {
            final Climate.Sampler sampler = legacySampler;
            if (hasRawNoiseInfo()) {
                final int x = pos.getX();
                final int y = pos.getY();
                final int z = pos.getZ();
                final float temperature = sampler.temperature().sampleValue(x, y, z);
                final float humidity = sampler.humidity().sampleValue(x, y, z);
                final float continentalness = sampler.continentalness().sampleValue(x, y, z);
                final float erosion = sampler.erosion().sampleValue(x, y, z);
                final float depth = sampler.depth().sampleValue(x, y, z);
                final float weirdness = sampler.weirdness().sampleValue(x, y, z);
                final short[] noiseData = new short[]{
                        legacyDoubleToShort(temperature, 1),
                        legacyDoubleToShort(humidity, 1),
                        legacyDoubleToShort(continentalness, 0.5),
                        legacyDoubleToShort(erosion, 1),
                        legacyDoubleToShort(depth, 0.5),
                        legacyDoubleToShort(weirdness, 0.75),
                };
                final NoiseBiomeResolver resolver = legacySource.createResolver(sampler);
                final Holder<Biome> biome = resolver.getNoiseBiome(
                        QuartPos.fromBlock(x), QuartPos.fromBlock(y), QuartPos.fromBlock(z));
                return new BiomeResult(biome, noiseData);
            }
            final NoiseBiomeResolver resolver = legacySource.createResolver(sampler);
            return new BiomeResult(
                    resolver.getNoiseBiome(QuartPos.fromBlock(pos.getX()),
                            QuartPos.fromBlock(pos.getY()), QuartPos.fromBlock(pos.getZ())),
                    null);
        }

        private static short legacyDoubleToShort(double val, double factor) {
            final short encoded = (short) Math.min(Short.MAX_VALUE,
                    Math.max(Short.MIN_VALUE, (long) (val * factor * (double) Short.MAX_VALUE)));
            return encoded == Short.MIN_VALUE ? (short) (Short.MIN_VALUE + 1) : encoded;
        }
    }

    // ---- reflective fixture helpers (same shape as the batch tests) ------

    private static void injectField(Class<?> declaringClass, Object target, String name, Object value)
            throws Exception {
        final Field field = declaringClass.getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }

    private static <T> T allocate(Class<T> type) throws Exception {
        final Class<?> unsafeClass = Class.forName("sun.misc.Unsafe");
        final Field singleton = unsafeClass.getDeclaredField("theUnsafe");
        singleton.setAccessible(true);
        return type.cast(unsafeClass.getMethod("allocateInstance", Class.class)
                .invoke(singleton.get(null), type));
    }
}
