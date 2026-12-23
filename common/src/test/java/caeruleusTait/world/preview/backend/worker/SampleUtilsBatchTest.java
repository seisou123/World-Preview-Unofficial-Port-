// Modified from original World Preview (https://modrinth.com/mod/world-preview).
// See CHANGES.md for details.
package caeruleusTait.world.preview.backend.worker;

import caeruleusTait.world.preview.WorldPreviewConfig;
import caeruleusTait.world.preview.backend.FillLevel;
import caeruleusTait.world.preview.backend.sampler.ChunkSampler;
import caeruleusTait.world.preview.backend.sampler.FullQuartSampler;
import caeruleusTait.world.preview.backend.sampler.QuarterQuartSampler;
import caeruleusTait.world.preview.backend.sampler.RefineFullSampler;
import caeruleusTait.world.preview.backend.sampler.RefineQuarterSampler;
import caeruleusTait.world.preview.backend.sampler.SingleQuartSampler;
import caeruleusTait.world.preview.backend.storage.PreviewStorage;
import caeruleusTait.world.preview.backend.worker.gpu.GpuHeightScan26;
import net.minecraft.SharedConstants;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.QuartPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.data.registries.VanillaRegistries;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.biome.MultiNoiseBiomeSource;
import net.minecraft.world.level.biome.MultiNoiseBiomeSourceParameterList;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.densityfunction.SamplerContext;
import net.minecraft.world.level.biome.Climate;
import net.minecraft.core.BlockPos;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * End-to-end check of {@link SampleUtils#doSampleAll}: one GPU climate batch
 * followed by the CPU biome lookup must produce exactly what the per-point
 * {@link SampleUtils#doSample(BlockPos)} path produces, including the raw-noise
 * short channels.
 *
 * <p>No worldgen context is created: the sampler's world fields are injected
 * reflectively, the same approach the export tests use.</p>
 */
class SampleUtilsBatchTest {

    private static HolderLookup.Provider lookup;
    private static NoiseGeneratorSettings settings;
    private static MultiNoiseBiomeSource biomeSource;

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
    void batchMatchesPerPointSamplingIncludingRawNoiseChannels() throws Exception {
        try (var probe = caeruleusTait.world.preview.backend.worker.gpu.VulkanGpu.createOrNull()) {
            Assumptions.assumeTrue(probe != null && probe.supportsFloat64(), "Vulkan fp64 unavailable");
        }
        final SampleUtils utils = allocate(SampleUtils.class);
        final RandomState state = RandomState.createForTesting(
                lookup.lookupOrThrow(Registries.NOISE), 42L, settings);
        inject(utils, "biomeSource", biomeSource);
        inject(utils, "randomState", state);
        inject(utils, "noiseGeneratorSettings", settings);
        inject(utils, "climateSampler", state.createClimateSampler(SamplerContext.EMPTY_UNCACHED));
        inject(utils, "chunkGenerator",
                new NoiseBasedChunkGenerator(biomeSource,
                        lookup.lookupOrThrow(Registries.NOISE_SETTINGS)
                                .getOrThrow(NoiseGeneratorSettings.OVERWORLD)));
        final WorldPreviewConfig config = WorldPreviewConfig.defaults();
        config.storeNoiseSamples = true;
        inject(utils, "cfg", config);

        final GpuHeightScan26 scanner = GpuHeightScan26.create(utils);
        Assumptions.assumeTrue(scanner != null, "Vulkan GPU scanner unavailable");
        inject(utils, "gpuHeightScan", scanner);
        inject(utils, "gpuHeightScanTried", true);
        try {
            final List<BlockPos> points = new ArrayList<>();
            for (int layer = 0; layer < 24; layer++) {
                for (int x = 0; x < 16; x += 4) {
                    for (int z = 0; z < 16; z += 4) {
                        points.add(new BlockPos(1232 + x, -64 + layer * 8, -568 + z));
                        points.add(new BlockPos(-516 + x, layer * 8, 256 + z));
                    }
                }
            }
            assertEquals(768, points.size());
            final SampleUtils.BiomeResult[] batch = utils.doSampleAll(points, () -> false);
            assertNotNull(batch, "GPU climate batch must be available for the overworld");
            for (int i = 0; i < points.size(); i++) {
                final SampleUtils.BiomeResult expected = utils.doSample(points.get(i));
                assertEquals(expected.biome(), batch[i].biome(),
                        "biome holder at " + points.get(i));
                assertArrayEquals(expected.noiseResult(), batch[i].noiseResult(),
                        "raw noise channels at " + points.get(i));
            }
            // Non-quart-aligned points must fall back: the resolver rounds the
            // coordinate down while the raw channel samples would not.
            assertNull(utils.doSampleAll(java.util.Collections.nCopies(768, new BlockPos(1, 0, 0)), () -> false));
            // Cancellation before the dispatch.
            assertNull(utils.doSampleAll(points, () -> true));
        } finally {
            scanner.close();
        }
        assertNull(utils.doSampleAll(java.util.Collections.nCopies(768, BlockPos.ZERO), () -> false),
                "a closed scanner must fall back to the per-point path");
    }

    @Test
    void netherBatchStaysOnTheCpu() throws Exception {
        try (var probe = caeruleusTait.world.preview.backend.worker.gpu.VulkanGpu.createOrNull()) {
            Assumptions.assumeTrue(probe != null && probe.supportsFloat64(), "Vulkan fp64 unavailable");
        }
        final NoiseGeneratorSettings nether = lookup.lookupOrThrow(Registries.NOISE_SETTINGS)
                .getOrThrow(NoiseGeneratorSettings.NETHER).value();
        final RandomState state = RandomState.createForTesting(
                lookup.lookupOrThrow(Registries.NOISE), 42L, nether);
        final MultiNoiseBiomeSource netherSource = MultiNoiseBiomeSource.createFromList(
                new MultiNoiseBiomeSourceParameterList(
                        MultiNoiseBiomeSourceParameterList.Preset.NETHER,
                        lookup.lookupOrThrow(Registries.BIOME)).parameters());
        final SampleUtils utils = allocate(SampleUtils.class);
        inject(utils, "biomeSource", netherSource);
        inject(utils, "randomState", state);
        inject(utils, "noiseGeneratorSettings", nether);
        inject(utils, "climateSampler", state.createClimateSampler(SamplerContext.EMPTY_UNCACHED));
        inject(utils, "chunkGenerator",
                new NoiseBasedChunkGenerator(netherSource,
                        lookup.lookupOrThrow(Registries.NOISE_SETTINGS)
                                .getOrThrow(NoiseGeneratorSettings.NETHER)));
        inject(utils, "cfg", WorldPreviewConfig.defaults());
        final GpuHeightScan26 scanner = GpuHeightScan26.create(utils);
        if (scanner != null) {
            inject(utils, "gpuHeightScan", scanner);
            inject(utils, "gpuHeightScanTried", true);
        }
        final List<BlockPos> points = List.of(new BlockPos(0, 0, 0),
                new BlockPos(4, 0, 4), new BlockPos(-8, 8, 12));
        try {
            assertNull(utils.doSampleAllUnselected(points, () -> false),
                    "the nether router is constant-dominated and must stay on the CPU");
        } finally {
            if (scanner != null) {
                scanner.close();
            }
        }
    }

    @Test
    void exactOverworldQuartAlignedDirectTargetMatchesVanillaResolverAndRawChannels() throws Exception {
        final RandomState state = RandomState.createForTesting(
                lookup.lookupOrThrow(Registries.NOISE), 42L, settings);
        final Climate.Sampler sampler = state.createClimateSampler(SamplerContext.EMPTY_UNCACHED);
        final var oldResolver = biomeSource.createResolver(sampler);
        final SampleUtils utils = allocate(SampleUtils.class);
        inject(utils, "biomeSource", biomeSource);
        inject(utils, "climateSampler", sampler);
        inject(utils, "chunkGenerator", new NoiseBasedChunkGenerator(biomeSource,
                lookup.lookupOrThrow(Registries.NOISE_SETTINGS).getOrThrow(NoiseGeneratorSettings.OVERWORLD)));
        final WorldPreviewConfig config = WorldPreviewConfig.defaults();
        config.storeNoiseSamples = true;
        inject(utils, "cfg", config);
        assertEquals(MultiNoiseBiomeSource.class, biomeSource.getClass(), "fixture must use the exact vanilla source");
        assertEquals(true, utils.hasRawNoiseInfo(), "raw noise channels must be enabled");

        for (int x : new int[]{-8, -4, 0, 4, 8}) {
            for (int y : new int[]{-8, -4, 0, 4, 8}) {
                for (int z : new int[]{-8, -4, 0, 4, 8}) {
                    final BlockPos pos = new BlockPos(x, y, z);
                    final SampleUtils.BiomeResult actual = utils.doSample(pos);
                    assertEquals(oldResolver.getNoiseBiome(QuartPos.fromBlock(x), QuartPos.fromBlock(y),
                                    QuartPos.fromBlock(z)),
                            actual.biome(), "quart-aligned biome at " + pos);
                    assertArrayEquals(expectedRawNoise(sampler, pos), actual.noiseResult(),
                            "quart-aligned raw short channels at " + pos);
                }
            }
        }

        // Deliberately compare only with the old resolver here: the block point
        // is not quart-aligned, so the direct Climate.target path is not expected.
        final BlockPos offLattice = new BlockPos(1, -1, 2);
        final SampleUtils.BiomeResult fallback = utils.doSample(offLattice);
        assertEquals(oldResolver.getNoiseBiome(QuartPos.fromBlock(offLattice.getX()),
                        QuartPos.fromBlock(offLattice.getY()), QuartPos.fromBlock(offLattice.getZ())),
                fallback.biome(), "non-quart-aligned resolver fallback at " + offLattice);
        assertArrayEquals(expectedRawNoise(sampler, offLattice), fallback.noiseResult(),
                "non-quart-aligned raw short channels at " + offLattice);
    }

    private static short[] expectedRawNoise(Climate.Sampler sampler, BlockPos pos) {
        final int x = pos.getX(), y = pos.getY(), z = pos.getZ();
        final float[] values = {
                sampler.temperature().sampleValue(x, y, z),
                sampler.humidity().sampleValue(x, y, z),
                sampler.continentalness().sampleValue(x, y, z),
                sampler.erosion().sampleValue(x, y, z),
                sampler.depth().sampleValue(x, y, z),
                sampler.weirdness().sampleValue(x, y, z),
        };
        final double[] factors = {1, 1, 0.5, 1, 0.5, 0.75};
        final short[] result = new short[6];
        for (int i = 0; i < result.length; i++) {
            final long scaled = (long) (values[i] * factors[i] * (double) Short.MAX_VALUE);
            result[i] = (short) Math.min(Short.MAX_VALUE, Math.max(Short.MIN_VALUE, scaled));
            if (result[i] == Short.MIN_VALUE) result[i] = (short) (Short.MIN_VALUE + 1);
        }
        return result;
    }

    /** Verifies the consumer half against the real resolver without a GPU. */
    @Test
    void biomeResultsMatchTheVanillaResolver() {
        final RandomState state = RandomState.createForTesting(
                lookup.lookupOrThrow(Registries.NOISE), 42L, settings);
        final Climate.Sampler reference = state.createClimateSampler(SamplerContext.EMPTY_UNCACHED);
        final List<BlockPos> points = new ArrayList<>();
        for (int x = -64; x <= 64; x += 8) {
            for (int z = -64; z <= 64; z += 8) {
                points.add(new BlockPos(x, 0, z));
            }
        }
        final float[] climate = new float[points.size() * 6];
        for (int i = 0; i < points.size(); i++) {
            final BlockPos pos = points.get(i);
            final int c = i * 6;
            climate[c] = reference.temperature().sampleValue(pos.getX(), pos.getY(), pos.getZ());
            climate[c + 1] = reference.humidity().sampleValue(pos.getX(), pos.getY(), pos.getZ());
            climate[c + 2] = reference.continentalness().sampleValue(pos.getX(), pos.getY(), pos.getZ());
            climate[c + 3] = reference.erosion().sampleValue(pos.getX(), pos.getY(), pos.getZ());
            climate[c + 4] = reference.depth().sampleValue(pos.getX(), pos.getY(), pos.getZ());
            climate[c + 5] = reference.weirdness().sampleValue(pos.getX(), pos.getY(), pos.getZ());
        }
        final SampleUtils.BiomeResult[] batch =
                SampleUtils.biomeResults(biomeSource, climate, points.size(), false, () -> false);
        assertNotNull(batch);
        final var resolver = biomeSource.createResolver(reference);
        for (int i = 0; i < points.size(); i++) {
            final BlockPos pos = points.get(i);
            assertEquals(resolver.getNoiseBiome(pos.getX() >> 2, pos.getY() >> 2, pos.getZ() >> 2),
                    batch[i].biome(), "biome at " + pos);
            assertNull(batch[i].noiseResult());
        }
    }

    @Test
    void quantizationAndRawShortBoundariesMatchActualPerPointCpuConsumer() throws Exception {
        // Construct constant compiled channels exactly at and one float either
        // side of climate integers and preview-short integers. The comparison
        // is against doSample(), not a copied doubleToShort formula.
        var template = RandomState.createForTesting(lookup.lookupOrThrow(Registries.NOISE), 42L, settings)
                .createClimateSampler(SamplerContext.EMPTY_UNCACHED);
        var samplers = RandomState.createForTesting(lookup.lookupOrThrow(Registries.NOISE), 42L, settings);
        double[] factors = {1, 1, 0.5, 1, 0.5, 0.75};
        List<Float> candidates = new ArrayList<>();
        for (int k : new int[]{-10001, -10000, -9999, -2, -1, 0, 1, 2, 9999, 10000, 10001}) {
            float value = k / 10000.0f;
            candidates.add(Math.nextDown(value)); candidates.add(value); candidates.add(Math.nextUp(value));
        }
        candidates.add(0.0f); candidates.add(-0.0f);
        candidates.add(-Float.MAX_VALUE); candidates.add(Float.MAX_VALUE);
        for (double factor : factors) for (int k : new int[]{-32768, -32767, -1, 0, 1, 32766, 32767}) {
            float value = (float) (k / (factor * Short.MAX_VALUE));
            candidates.add(Math.nextDown(value)); candidates.add(value); candidates.add(Math.nextUp(value));
        }
        final SampleUtils utils = allocate(SampleUtils.class);
        inject(utils, "biomeSource", biomeSource);
        inject(utils, "chunkGenerator", new NoiseBasedChunkGenerator(biomeSource,
                lookup.lookupOrThrow(Registries.NOISE_SETTINGS).getOrThrow(NoiseGeneratorSettings.OVERWORLD)));
        WorldPreviewConfig config = WorldPreviewConfig.defaults(); config.storeNoiseSamples = true;
        inject(utils, "cfg", config);
        for (float value : candidates) {
            var bound = samplers.samplersWithContext(SamplerContext.EMPTY_UNCACHED).get(
                    new net.minecraft.world.level.levelgen.densityfunction.generator.ConstantFunction(value));
            Climate.Sampler constant = new Climate.Sampler(bound, bound, bound, bound, bound, bound);
            inject(utils, "climateSampler", constant);
            float[] channels = {value, value, value, value, value, value};
            var actual = SampleUtils.biomeResults(biomeSource, channels, 1, true, () -> false);
            assertNotNull(actual);
            var expected = utils.doSample(new BlockPos(0, 0, 0));
            assertEquals(expected.biome(), actual[0].biome(), "biome boundary " + Float.toHexString(value));
            assertArrayEquals(expected.noiseResult(), actual[0].noiseResult(), "short boundary " + Float.toHexString(value));
            assertEquals(constant.sample(0, 0, 0), Climate.target(value, value, value, value, value, value));
        }
    }

    @Test
    void offAndInvalidInputsReturnBeforeDeviceCreation() throws Exception {
        final SampleUtils utils = allocate(SampleUtils.class);
        String previous = System.getProperty(caeruleusTait.world.preview.backend.worker.gpu.GpuPolicy.PROPERTY);
        try {
            System.setProperty(caeruleusTait.world.preview.backend.worker.gpu.GpuPolicy.PROPERTY, "false");
            assertNull(utils.doSampleAll(List.of(new BlockPos(0, 0, 0)), () -> false));
            Field tried = SampleUtils.class.getDeclaredField("gpuHeightScanTried"); tried.setAccessible(true);
            assertEquals(false, tried.getBoolean(utils), "off must not latch creation attempt");
            System.setProperty(caeruleusTait.world.preview.backend.worker.gpu.GpuPolicy.PROPERTY, "true");
            inject(utils, "biomeSource", biomeSource);
            inject(utils, "chunkGenerator", new NoiseBasedChunkGenerator(biomeSource,
                    lookup.lookupOrThrow(Registries.NOISE_SETTINGS).getOrThrow(NoiseGeneratorSettings.OVERWORLD)));
            assertNull(utils.doSampleAll(List.of(new BlockPos(1, 0, 0)), () -> false));
            assertNull(utils.doSampleAll(List.of(new BlockPos(0, 0, 0)), () -> true));
            assertEquals(false, tried.getBoolean(utils));
            final java.util.concurrent.atomic.AtomicInteger calls = new java.util.concurrent.atomic.AtomicInteger();
            assertNull(utils.gpuHeightScan(() -> {
                calls.incrementAndGet();
                // Deterministically flip off after SampleUtils' outer gate,
                // then restore on before it consumes the factory outcome.
                System.setProperty(caeruleusTait.world.preview.backend.worker.gpu.GpuPolicy.PROPERTY, "false");
                var outcome = GpuHeightScan26.tryCreate(utils);
                System.setProperty(caeruleusTait.world.preview.backend.worker.gpu.GpuPolicy.PROPERTY, "true");
                assertEquals(false, outcome.attempted());
                return outcome;
            }));
            assertEquals(false, tried.getBoolean(utils), "a policy-skipped factory must not latch even after on");
            assertNull(utils.gpuHeightScan(() -> {
                calls.incrementAndGet();
                return new GpuHeightScan26.Creation(true, null); // real unsupported/device attempt
            }));
            assertEquals(true, tried.getBoolean(utils), "a real attempt is latched independently of policy state");
            assertNull(utils.gpuHeightScan(() -> { throw new AssertionError("actual failure should be latched"); }));
            assertEquals(2, calls.get());
        } finally {
            if (previous == null) System.clearProperty(caeruleusTait.world.preview.backend.worker.gpu.GpuPolicy.PROPERTY);
            else System.setProperty(caeruleusTait.world.preview.backend.worker.gpu.GpuPolicy.PROPERTY, previous);
        }
    }

    @Test
    void performanceAdmissionDeclinesUnmeasuredAndLosingWorkBeforeCreation() throws Exception {
        final SampleUtils utils = allocate(SampleUtils.class);
        String previous = System.getProperty(caeruleusTait.world.preview.backend.worker.gpu.GpuPolicy.PROPERTY);
        try {
            System.setProperty(caeruleusTait.world.preview.backend.worker.gpu.GpuPolicy.PROPERTY, "true");
            var tried = SampleUtils.class.getDeclaredField("gpuHeightScanTried"); tried.setAccessible(true);
            // No world fields are present: touching config/device/graph for
            // these losing sizes would fail rather than silently pass.
            for (int count : new int[]{16, 256, 767}) {
                assertNull(utils.doSampleAll(java.util.Collections.nCopies(count, BlockPos.ZERO), () -> false));
                assertEquals(false, tried.getBoolean(utils));
            }
            var config = WorldPreviewConfig.defaults(); config.storeNoiseSamples = false;
            inject(utils, "cfg", config);
            assertNull(utils.doSampleAll(java.util.Collections.nCopies(768, BlockPos.ZERO), () -> false),
                    "the unmeasured non-raw consumer stays on CPU");
            assertEquals(false, tried.getBoolean(utils));
        } finally {
            if (previous == null) System.clearProperty(caeruleusTait.world.preview.backend.worker.gpu.GpuPolicy.PROPERTY);
            else System.setProperty(caeruleusTait.world.preview.backend.worker.gpu.GpuPolicy.PROPERTY, previous);
        }
    }

    @Test
    void nonRawWorkUnitsStayScalarWithoutBatchOrAllLayerAggregation() throws Exception {
        final CountingSampleUtils utils = allocate(CountingSampleUtils.class);
        utils.raw = false;
        final CountingChunkSampler sampler = new CountingChunkSampler(utils);
        var full = fullUnit(utils, sampler, 0, 16, 8);
        final var fullResults = full.doWork();
        assertEquals(3, sampler.listCalls);
        assertEquals(6, utils.pointCalls);
        assertEquals(3, fullResults.size());
        assertEquals(6, sampler.expansions);
        assertEquals(0, utils.batchCalls);
        assertEquals(0, utils.deviceCalls);

        utils.pointCalls = 0;
        sampler.listCalls = 0; sampler.expansions = 0;
        var layer = layerUnit(utils, sampler, 8);
        assertEquals(1, layer.doWork().size());
        assertEquals(1, sampler.listCalls);
        assertEquals(2, utils.pointCalls);
        assertEquals(2, sampler.expansions);
        assertEquals(0, utils.batchCalls);
        assertEquals(0, utils.deviceCalls);
    }

    @Test
    void rawSmallWorkUnitsSkipBatchForKnownPointCounts() throws Exception {
        final CountingSampleUtils utils = allocate(CountingSampleUtils.class);
        utils.raw = true;
        final List<ChunkSampler> samplers = List.of(new FullQuartSampler(), new QuarterQuartSampler(),
                new SingleQuartSampler(), new RefineFullSampler(), new RefineQuarterSampler());
        int[] counts = {16, 4, 1, 12, 3};
        for (int i = 0; i < samplers.size(); i++) {
            utils.pointCalls = 0;
            assertEquals(21, fullUnit(utils, samplers.get(i), 0, 16, 8).doWork().size());
            assertEquals(3 * counts[i], utils.pointCalls);
            assertEquals(0, utils.batchCalls);
            assertEquals(0, utils.deviceCalls);
            utils.pointCalls = 0;
            assertEquals(7, layerUnit(utils, samplers.get(i), 8).doWork().size());
            assertEquals(counts[i], utils.pointCalls);
            assertEquals(0, utils.batchCalls);
            assertEquals(0, utils.deviceCalls);
        }
    }

    @Test
    void rawKnownFullChunkAtThresholdUsesOneBatch() throws Exception {
        final CountingSampleUtils utils = allocate(CountingSampleUtils.class);
        utils.raw = true;
        utils.allowedBatchPoints = SampleUtils.MIN_CLIMATE_BATCH_POINTS;
        String previous = System.getProperty(caeruleusTait.world.preview.backend.worker.gpu.GpuPolicy.PROPERTY);
        try {
            System.setProperty(caeruleusTait.world.preview.backend.worker.gpu.GpuPolicy.PROPERTY, "true");
            assertEquals(48 * 7, fullUnit(utils, new FullQuartSampler(), -64, 312, 8).doWork().size());
            assertEquals(1, utils.batchCalls);
            assertEquals(0, utils.pointCalls);
            assertEquals(0, utils.deviceCalls);
        } finally {
            if (previous == null) System.clearProperty(caeruleusTait.world.preview.backend.worker.gpu.GpuPolicy.PROPERTY);
            else System.setProperty(caeruleusTait.world.preview.backend.worker.gpu.GpuPolicy.PROPERTY, previous);
        }
    }

    private static CountingFullUnit fullUnit(CountingSampleUtils utils, ChunkSampler sampler,
                                             int yMin, int yMax, int yStride) throws Exception {
        var unit = allocate(CountingFullUnit.class);
        injectField(FullChunkWorkUnit.class, unit, "sampler", sampler);
        injectField(FullChunkWorkUnit.class, unit, "yMin", yMin);
        injectField(FullChunkWorkUnit.class, unit, "yMax", yMax);
        injectField(FullChunkWorkUnit.class, unit, "yStride", yStride);
        injectWorkUnit(unit, utils, 0);
        return unit;
    }

    private static CountingLayerUnit layerUnit(CountingSampleUtils utils, ChunkSampler sampler, int y) throws Exception {
        var unit = allocate(CountingLayerUnit.class);
        injectField(LayerChunkWorkUnit.class, unit, "sampler", sampler);
        injectWorkUnit(unit, utils, y);
        return unit;
    }

    private static void injectWorkUnit(WorkUnit unit, SampleUtils utils, int y) throws Exception {
        injectField(WorkUnit.class, unit, "sampleUtils", utils);
        injectField(WorkUnit.class, unit, "chunkPos", new net.minecraft.world.level.ChunkPos(0, 0));
        injectField(WorkUnit.class, unit, "storage", new PreviewStorage(-64, 320));
        injectField(WorkUnit.class, unit, "y", y);
    }

    private static void injectField(Class<?> declaringClass, Object target, String name, Object value) throws Exception {
        var field = declaringClass.getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }

    /** Constructors are bypassed like the existing minimal SampleUtils fixtures. */
    private static final class CountingSampleUtils extends SampleUtils {
        boolean raw;
        int pointCalls, batchCalls, deviceCalls, allowedBatchPoints;
        private CountingSampleUtils() throws java.io.IOException { super(null, null, null, null, null, null, null); }
        @Override public boolean hasRawNoiseInfo() { return raw; }
        @Override public BiomeResult doSample(BlockPos pos) {
            pointCalls++;
            return new BiomeResult(null, raw ? new short[6] : null);
        }
        @Override public BiomeResult[] doSampleAll(List<BlockPos> points, java.util.function.BooleanSupplier canceled) {
            batchCalls++;
            if (allowedBatchPoints > 0) {
                assertEquals(allowedBatchPoints, points.size());
                BiomeResult[] results = new BiomeResult[points.size()];
                java.util.Arrays.fill(results, new BiomeResult(null, new short[6]));
                return results;
            }
            throw new AssertionError("scalar-only work must not call the batch API");
        }
        @Override public synchronized GpuHeightScan26 gpuHeightScan() {
            deviceCalls++;
            throw new AssertionError("scalar-only work must not touch a device");
        }
    }

    private static final class CountingChunkSampler implements ChunkSampler {
        private final CountingSampleUtils utils;
        int listCalls, expansions;
        private CountingChunkSampler(CountingSampleUtils utils) { this.utils = utils; }
        @Override public List<BlockPos> blocksForChunk(net.minecraft.world.level.ChunkPos chunk, int y) {
            // Reject pre-collecting the next Y layer before sampling this one.
            assertEquals(listCalls * 2, utils.pointCalls, "layers must be produced and consumed one at a time");
            listCalls++;
            return List.of(new BlockPos(0, y, 0), new BlockPos(4, y, 4));
        }
        @Override public void expandRaw(BlockPos pos, short raw, WorkResult result) { expansions++; }
        @Override public int blockStride() { return 4; }
        @Override public FillLevel level() { return FillLevel.FULL; }
    }

    private static final class CountingFullUnit extends FullChunkWorkUnit {
        private CountingFullUnit() { super(null, null, null, null, null, 0, 0, 1); }
        @Override public short biomeIdFrom(net.minecraft.core.Holder<net.minecraft.world.level.biome.Biome> biome) { return 3; }
    }

    private static final class CountingLayerUnit extends LayerChunkWorkUnit {
        private CountingLayerUnit() { super(null, null, null, null, null, 0); }
        @Override public short biomeIdFrom(net.minecraft.core.Holder<net.minecraft.world.level.biome.Biome> biome) { return 3; }
    }

    /** Explicit benchmark: one point count per fresh JVM to separate cold pipelines. */
    @Test
    void benchmarkPreviewEndToEnd() throws Exception {
        Assumptions.assumeTrue(Boolean.getBoolean("worldpreview.climateBench"), "explicit benchmark only");
        final int count = Integer.getInteger("worldpreview.climateBenchPoints", 768);
        if (!List.of(16, 256, 768, 4096).contains(count)) throw new IllegalArgumentException("benchmark batch " + count);
        final RandomState state = RandomState.createForTesting(lookup.lookupOrThrow(Registries.NOISE), 42L, settings);
        final Climate.Sampler reference = state.createClimateSampler(SamplerContext.EMPTY_UNCACHED);
        final SampleUtils utils = allocate(SampleUtils.class);
        inject(utils, "biomeSource", biomeSource);
        inject(utils, "randomState", state);
        inject(utils, "noiseGeneratorSettings", settings);
        inject(utils, "climateSampler", reference);
        inject(utils, "chunkGenerator", new NoiseBasedChunkGenerator(biomeSource,
                lookup.lookupOrThrow(Registries.NOISE_SETTINGS).getOrThrow(NoiseGeneratorSettings.OVERWORLD)));
        final WorldPreviewConfig config = WorldPreviewConfig.defaults(); config.storeNoiseSamples = true;
        inject(utils, "cfg", config);
        final List<BlockPos> points = new ArrayList<>(count);
        // FullChunkWorkUnit order: sixteen quart points per layer, eight-block
        // Y stride and 48 layers. The largest batch spans adjacent chunks.
        for (int i = 0; i < count; i++) {
            int local = i & 15, layer = (i / 16) % 48, chunk = i / 768;
            points.add(new BlockPos(1232 + chunk * 16 + (local / 4) * 4,
                    -64 + layer * 8, -576 + (local % 4) * 4));
        }
        try {
            long start = System.nanoTime();
            final var firstGpu = utils.doSampleAllUnselected(points, () -> false);
            final double coldGpu = (System.nanoTime() - start) / 1e6;
            assertNotNull(firstGpu, "supported normal overworld must execute the batch");
            start = System.nanoTime();
            final var firstCpu = perPoint(utils, points);
            final double coldCpu = (System.nanoTime() - start) / 1e6;
            assertSameResults(firstCpu, firstGpu);
            System.out.printf("CLIMATE263-PREVIEW-COLD points=%d gpu=%.3fms cpu=%.3fms%n", count, coldGpu, coldCpu);

            // Verify all six raw bit patterns separately from the timed complete
            // consumers; short encoding alone could conceal a low-bit error.
            double[] packed = new double[count * 3];
            for (int i = 0; i < count; i++) {
                var pos = points.get(i);
                packed[i * 3] = pos.getX(); packed[i * 3 + 1] = pos.getY(); packed[i * 3 + 2] = pos.getZ();
            }
            var raw = utils.gpuHeightScan().tryClimateBatch(packed, count, () -> false);
            assertNotNull(raw);
            for (int i = 0; i < count; i++) {
                var pos = points.get(i); int x = pos.getX(), y = pos.getY(), z = pos.getZ();
                float[] expected = {reference.temperature().sampleValue(x, y, z),
                        reference.humidity().sampleValue(x, y, z), reference.continentalness().sampleValue(x, y, z),
                        reference.erosion().sampleValue(x, y, z), reference.depth().sampleValue(x, y, z),
                        reference.weirdness().sampleValue(x, y, z)};
                for (int c = 0; c < 6; c++) assertEquals(Float.floatToRawIntBits(expected[c]),
                        Float.floatToRawIntBits(raw[i * 6 + c]), "raw point " + i + " channel " + c);
            }

            double[] gpuTimes = new double[9], cpuTimes = new double[9];
            for (int run = 0; run < 9; run++) {
                SampleUtils.BiomeResult[] gpu, cpu;
                if ((run & 1) == 0) {
                    start = System.nanoTime(); gpu = utils.doSampleAllUnselected(points, () -> false);
                    gpuTimes[run] = (System.nanoTime() - start) / 1e6;
                    start = System.nanoTime(); cpu = perPoint(utils, points);
                    cpuTimes[run] = (System.nanoTime() - start) / 1e6;
                } else {
                    start = System.nanoTime(); cpu = perPoint(utils, points);
                    cpuTimes[run] = (System.nanoTime() - start) / 1e6;
                    start = System.nanoTime(); gpu = utils.doSampleAllUnselected(points, () -> false);
                    gpuTimes[run] = (System.nanoTime() - start) / 1e6;
                }
                assertSameResults(cpu, gpu);
                System.out.printf("CLIMATE263-PREVIEW-RUN points=%d run=%d gpu=%.3fms cpu=%.3fms%n",
                        count, run, gpuTimes[run], cpuTimes[run]);
            }
            java.util.Arrays.sort(gpuTimes); java.util.Arrays.sort(cpuTimes);
            System.out.printf("CLIMATE263-PREVIEW-WARM points=%d repeats=9 gpu=%.3f/%.3fms cpu=%.3f/%.3fms ratio=%.3f%n",
                    count, gpuTimes[0], gpuTimes[4], cpuTimes[0], cpuTimes[4], gpuTimes[4] / cpuTimes[4]);
        } finally {
            var scanner = utils.gpuHeightScan();
            if (scanner != null) scanner.close();
        }
    }

    private static SampleUtils.BiomeResult[] perPoint(SampleUtils utils, List<BlockPos> positions) {
        var results = new SampleUtils.BiomeResult[positions.size()];
        for (int i = 0; i < results.length; i++) results[i] = utils.doSample(positions.get(i));
        return results;
    }

    private static void assertSameResults(SampleUtils.BiomeResult[] expected, SampleUtils.BiomeResult[] actual) {
        assertNotNull(actual);
        assertEquals(expected.length, actual.length);
        for (int i = 0; i < expected.length; i++) {
            assertEquals(expected[i].biome(), actual[i].biome(), "biome point " + i);
            assertArrayEquals(expected[i].noiseResult(), actual[i].noiseResult(), "short point " + i);
        }
    }

    private static void inject(Object target, String name, Object value) throws Exception {
        final Field field = SampleUtils.class.getDeclaredField(name);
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
