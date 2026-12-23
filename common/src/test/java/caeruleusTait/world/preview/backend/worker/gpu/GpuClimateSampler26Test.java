// Modified from original World Preview (https://modrinth.com/mod/world-preview).
// See CHANGES.md for details.
package caeruleusTait.world.preview.backend.worker.gpu;

import net.minecraft.SharedConstants;
import net.minecraft.core.Direction;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.registries.Registries;
import net.minecraft.data.registries.VanillaRegistries;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.biome.Climate;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.densityfunction.DensityFunction;
import net.minecraft.world.level.levelgen.densityfunction.DensityFunctions;
import net.minecraft.world.level.levelgen.densityfunction.SamplerContext;
import net.minecraft.world.level.levelgen.densityfunction.op.SliceFunction;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Equivalence and lifecycle tests for the batched climate sampler.
 *
 * <p>The reference is the real 26.3 {@code Climate.Sampler} bound to an
 * uncached context (exactly what {@code SampleUtils} holds): every channel is
 * compared bit-for-bit at the same block position, and the consumer path
 * ({@code Climate.target} + {@code MultiNoiseBiomeSource.getNoiseBiome}) is
 * checked against {@code Climate.Sampler.sample}.</p>
 */
class GpuClimateSampler26Test {

    private static HolderLookup.Provider lookup;

    @BeforeAll
    static void bootstrap() {
        try {
            SharedConstants.tryDetectVersion();
            Bootstrap.bootStrap();
            lookup = VanillaRegistries.createWorldLookup();
        } catch (Throwable t) {
            Assumptions.abort("Worldgen bootstrap unavailable: " + t);
        }
    }

    /** Grid points: near origin, random negatives/positives, and block-coordinate extremes. */
    private static List<int[]> samplePoints() {
        final List<int[]> points = new ArrayList<>();
        for (int x = -8; x <= 8; x += 4) {
            for (int z = -8; z <= 8; z += 4) {
                for (int y : new int[]{-64, 0, 64, 200}) {
                    points.add(new int[]{x, y, z});
                }
            }
        }
        final Random random = new Random(20261213L);
        for (int i = 0; i < 256; i++) {
            final int x = (random.nextInt(1 << 20) - (1 << 19)) & ~3;
            final int y = (random.nextInt(96) - 32) * 4;
            final int z = (random.nextInt(1 << 20) - (1 << 19)) & ~3;
            points.add(new int[]{x, y, z});
        }
        // 30M is the block-coordinate limit; keep Y inside the vanilla quart range.
        for (int extreme : new int[]{1_000_000, -1_000_000, 16_777_216, -16_777_216,
                29_999_984, -29_999_984}) {
            points.add(new int[]{extreme, 0, extreme});
            points.add(new int[]{extreme, -64, -extreme});
        }
        return points;
    }

    private static double[] pack(List<int[]> points) {
        final double[] packed = new double[points.size() * 3];
        int index = 0;
        for (int[] point : points) {
            packed[index++] = point[0];
            packed[index++] = point[1];
            packed[index++] = point[2];
        }
        return packed;
    }

    private static void assertChannel(String channel, float expected, float actual, int[] point) {
        assertEquals(Float.floatToRawIntBits(expected), Float.floatToRawIntBits(actual),
                channel + " at " + point[0] + "," + point[1] + "," + point[2]);
    }

    @Test
    void climateMatchesCompiledSamplerBitForBit() {
        try (VulkanGpu gpu = VulkanGpu.createOrNull()) {
            Assumptions.assumeTrue(gpu != null && gpu.supportsFloat64(), "Vulkan float64 unavailable");
            final List<int[]> points = samplePoints();
            final double[] packed = pack(points);
            for (var key : List.of(NoiseGeneratorSettings.OVERWORLD, NoiseGeneratorSettings.AMPLIFIED,
                    NoiseGeneratorSettings.LARGE_BIOMES)) {
                final NoiseGeneratorSettings settings =
                        lookup.lookupOrThrow(Registries.NOISE_SETTINGS).getOrThrow(key).value();
                for (long seed : new long[]{42L, -1234567890123L, 0L}) {
                    final RandomState state = RandomState.createForTesting(
                            lookup.lookupOrThrow(Registries.NOISE), seed, settings);
                    final Climate.Sampler reference =
                            state.createClimateSampler(SamplerContext.EMPTY_UNCACHED);
                    final GpuClimateSampler26 sampler =
                            GpuClimateSampler26.create(gpu, state, settings.noiseRouter());
                    assertNotNull(sampler, "supported overworld router " + key + " seed=" + seed);
                    final float[] climate = sampler.trySample(packed, points.size(), () -> false);
                    assertNotNull(climate);
                    assertEquals(points.size() * GpuClimateSampler26.CHANNELS, climate.length);
                    for (int i = 0; i < points.size(); i++) {
                        final int[] point = points.get(i);
                        final int x = point[0];
                        final int y = point[1];
                        final int z = point[2];
                        final int c = i * GpuClimateSampler26.CHANNELS;
                        assertChannel("temperature", reference.temperature().sampleValue(x, y, z),
                                climate[c], point);
                        assertChannel("humidity", reference.humidity().sampleValue(x, y, z),
                                climate[c + 1], point);
                        assertChannel("continentalness", reference.continentalness().sampleValue(x, y, z),
                                climate[c + 2], point);
                        assertChannel("erosion", reference.erosion().sampleValue(x, y, z),
                                climate[c + 3], point);
                        assertChannel("depth", reference.depth().sampleValue(x, y, z),
                                climate[c + 4], point);
                        assertChannel("weirdness", reference.weirdness().sampleValue(x, y, z),
                                climate[c + 5], point);
                        // The consumer path must produce the identical target point.
                        assertEquals(reference.sample(x >> 2, y >> 2, z >> 2),
                                Climate.target(climate[c], climate[c + 1], climate[c + 2],
                                        climate[c + 3], climate[c + 4], climate[c + 5]),
                                "target point at " + x + "," + y + "," + z);
                    }
                }
            }
        }
    }

    @Test
    void degenerateRoutersStayOnCpu() {
        try (VulkanGpu gpu = VulkanGpu.createOrNull()) {
            Assumptions.assumeTrue(gpu != null, "Vulkan unavailable");
            for (var key : List.of(NoiseGeneratorSettings.NETHER, NoiseGeneratorSettings.END,
                    NoiseGeneratorSettings.CAVES)) {
                final NoiseGeneratorSettings settings =
                        lookup.lookupOrThrow(Registries.NOISE_SETTINGS).getOrThrow(key).value();
                final RandomState state = RandomState.createForTesting(
                        lookup.lookupOrThrow(Registries.NOISE), 42L, settings);
                assertNull(GpuClimateSampler26.create(gpu, state, settings.noiseRouter()),
                        "constant-dominated preset must stay on the CPU: " + key);
            }
        }
    }

    @Test
    void publicApiOwnsItsDeviceAndRejectsCanceledBatches() {
        final NoiseGeneratorSettings settings = lookup.lookupOrThrow(Registries.NOISE_SETTINGS)
                .getOrThrow(NoiseGeneratorSettings.OVERWORLD).value();
        final RandomState state = RandomState.createForTesting(
                lookup.lookupOrThrow(Registries.NOISE), 42L, settings);
        final GpuClimateSampler26 sampler = GpuClimateSampler26.create(state, settings.noiseRouter());
        Assumptions.assumeTrue(sampler != null, "Vulkan float64 unavailable");
        try {
            final List<int[]> points = List.of(new int[]{0, 0, 0}, new int[]{-4, 0, 4},
                    new int[]{1024, 64, -2048});
            final float[] expected = sampler.trySample(pack(points), points.size(), () -> false);
            assertNotNull(expected);
            assertNull(sampler.trySample(pack(points), points.size(), () -> true),
                    "a canceled batch must not start a dispatch");
            assertNotNull(sampler.trySample(pack(points), points.size(), () -> false),
                    "cancellation must not disable the sampler");
            final double[] wrongLength = new double[]{0, 0, 0, 4, 4};
            assertNull(sampler.trySample(wrongLength, 2, () -> false));
            assertNull(sampler.trySample(new double[0], 0, () -> false));
        } finally {
            sampler.close();
        }
        assertNull(sampler.trySample(new double[]{0, 0, 0}, 1, () -> false),
                "closed sampler must keep the caller on the CPU");
    }

    @Test
    void concurrentBatchesStayExact() throws Exception {
        try (VulkanGpu gpu = VulkanGpu.createOrNull()) {
            Assumptions.assumeTrue(gpu != null && gpu.supportsFloat64(), "Vulkan float64 unavailable");
            final NoiseGeneratorSettings settings = lookup.lookupOrThrow(Registries.NOISE_SETTINGS)
                    .getOrThrow(NoiseGeneratorSettings.OVERWORLD).value();
            final RandomState state = RandomState.createForTesting(
                    lookup.lookupOrThrow(Registries.NOISE), 10292992L, settings);
            final Climate.Sampler reference = state.createClimateSampler(SamplerContext.EMPTY_UNCACHED);
            final GpuClimateSampler26 sampler =
                    GpuClimateSampler26.create(gpu, state, settings.noiseRouter());
            assertNotNull(sampler);
            try {
                final int tasks = 8;
                final int pointsPerTask = 97;
                final double[][] packed = new double[tasks][];
                final float[][] expected = new float[tasks][];
                for (int task = 0; task < tasks; task++) {
                    final List<int[]> points = new ArrayList<>(pointsPerTask);
                    for (int i = 0; i < pointsPerTask; i++) {
                        points.add(new int[]{task * 4096 + i * 12 - 2048, (i % 32) * 8 - 64,
                                i * 8 - task * 1024});
                    }
                    packed[task] = pack(points);
                    expected[task] = new float[pointsPerTask * GpuClimateSampler26.CHANNELS];
                    for (int i = 0; i < pointsPerTask; i++) {
                        final int[] point = points.get(i);
                        final int c = i * GpuClimateSampler26.CHANNELS;
                        expected[task][c] = reference.temperature().sampleValue(point[0], point[1], point[2]);
                        expected[task][c + 1] = reference.humidity().sampleValue(point[0], point[1], point[2]);
                        expected[task][c + 2] = reference.continentalness().sampleValue(point[0], point[1], point[2]);
                        expected[task][c + 3] = reference.erosion().sampleValue(point[0], point[1], point[2]);
                        expected[task][c + 4] = reference.depth().sampleValue(point[0], point[1], point[2]);
                        expected[task][c + 5] = reference.weirdness().sampleValue(point[0], point[1], point[2]);
                    }
                }
                final ExecutorService pool = Executors.newFixedThreadPool(4);
                try {
                    final List<Future<float[]>> futures = new ArrayList<>();
                    for (int round = 0; round < 4; round++) {
                        for (int task = 0; task < tasks; task++) {
                            final int index = task;
                            futures.add(pool.submit(() ->
                                    sampler.trySample(packed[index], pointsPerTask, () -> false)));
                        }
                    }
                    for (int i = 0; i < futures.size(); i++) {
                        final float[] actual = futures.get(i).get(120, TimeUnit.SECONDS);
                        assertNotNull(actual, "concurrent climate batch returned null (device lost?)");
                        assertArrayEquals(expected[i % tasks], actual,
                                "task " + (i % tasks));
                    }
                } finally {
                    pool.shutdownNow();
                }
            } finally {
                sampler.close();
            }
        }
    }

    @Test
    void heightScannerSharesItsDeviceWithClimateBatches() {
        final NoiseGeneratorSettings settings = lookup.lookupOrThrow(Registries.NOISE_SETTINGS)
                .getOrThrow(NoiseGeneratorSettings.OVERWORLD).value();
        final RandomState state = RandomState.createForTesting(
                lookup.lookupOrThrow(Registries.NOISE), 42L, settings);
        final Climate.Sampler reference = state.createClimateSampler(SamplerContext.EMPTY_UNCACHED);
        final GpuHeightScan26 scanner = GpuHeightScan26.create(state, settings);
        Assumptions.assumeTrue(scanner != null, "Vulkan GPU scanner unavailable");
        final List<int[]> points = samplePoints();
        final double[] packed = pack(points);
        try {
            final int[] heights = scanner.tryTopSolidHeights(0, 0, 4, 4, -64, 319);
            assertNotNull(heights);
            final float[] surface = scanner.trySurfaceEstimateGrid(-17, 15, 9, 7, 4, () -> false);
            assertNotNull(surface);
            final float[] climate = scanner.tryClimateBatch(packed, points.size(), () -> false);
            assertNotNull(climate);
            for (int i = 0; i < points.size(); i++) {
                final int[] point = points.get(i);
                final int c = i * GpuClimateSampler26.CHANNELS;
                assertChannel("temperature", reference.temperature().sampleValue(point[0], point[1], point[2]),
                        climate[c], point);
                assertChannel("weirdness", reference.weirdness().sampleValue(point[0], point[1], point[2]),
                        climate[c + 5], point);
            }
            assertNull(scanner.tryClimateBatch(packed, points.size(), () -> true));
        } finally {
            scanner.close();
        }
        assertNull(scanner.tryClimateBatch(packed, points.size(), () -> false),
                "a closed scanner must fall back to the CPU");
    }

    @Test
    void nestedSlicesUseCompiledPointSemanticsAndLocalCoordinates() {
        var settings = lookup.lookupOrThrow(Registries.NOISE_SETTINGS)
                .getOrThrow(NoiseGeneratorSettings.OVERWORLD).value();
        var state = RandomState.createForTesting(lookup.lookupOrThrow(Registries.NOISE), 42L, settings);
        DensityFunction depth = settings.noiseRouter().depth();
        List<DensityFunction> functions = List.of(depth,
                new SliceFunction(Direction.Axis.Y, 0, depth),
                new SliceFunction(Direction.Axis.X, 16, new SliceFunction(Direction.Axis.Z, -32, depth)),
                new SliceFunction(Direction.Axis.Z, -32, new SliceFunction(Direction.Axis.X, 16, depth)),
                new SliceFunction(Direction.Axis.Y, 48, new SliceFunction(Direction.Axis.Y, 96, depth)),
                new SliceFunction(Direction.Axis.X, -24, new SliceFunction(Direction.Axis.Y, 20,
                        new SliceFunction(Direction.Axis.Z, 36, depth))));
        List<DensityGraph26.Node> roots = functions.stream()
                .map(f -> DensityGraph26.buildPoint(state, f).root()).toList();
        final List<int[]> points = List.of(new int[]{32, 0, 0}, new int[]{121820, 8, 65900},
                new int[]{-513, 63, 257}, new int[]{29999984, -64, -29999984});
        try (var gpu = VulkanGpu.createOrNull()) {
            Assumptions.assumeTrue(gpu != null && gpu.supportsFloat64(), "Vulkan fp64 unavailable");
            // Keep each real deep spline tree in a separate pipeline. Fusing
            // six duplicate trees tests driver compiler limits, not Slice.
            for (int f = 0; f < functions.size(); f++) {
                var kernel = GlslGenerator26.generateMultiLazyExactUnbounded(List.of(roots.get(f)));
                float[] values = gpu.dispatchGridWithLayers(kernel.glsl(), pack(points), points.size(),
                        points.size(), kernel.layerBytes(), () -> false);
                assertNotNull(values);
                for (int p = 0; p < points.size(); p++) {
                    int[] xyz = points.get(p);
                    float expected = state.getSampler(functions.get(f)).sampleValue(
                            SamplerContext.EMPTY_UNCACHED, xyz[0], xyz[1], xyz[2]);
                    assertChannel("slice " + f, expected, values[p], xyz);
                    assertChannel("CPU slice " + f, expected,
                            DensityGraph26.evalNode(roots.get(f), xyz[0], xyz[1], xyz[2]), xyz);
                }
            }
        }
    }

    @Test
    void sharedDagChildIsEvaluatedInsideEachSliceCoordinateScope() {
        var settings = lookup.lookupOrThrow(Registries.NOISE_SETTINGS)
                .getOrThrow(NoiseGeneratorSettings.OVERWORLD).value();
        var state = RandomState.createForTesting(lookup.lookupOrThrow(Registries.NOISE), 42L, settings);
        // A bounded linear child has distinct, exactly representable values
        // in the outer scope and in each Y slice. Build it only once, then use
        // that SAME node in every scope (not merely equal duplicate subtrees).
        DensityFunction sharedFunction = DensityFunctions.yClampedGradient(-128, 128, -1.0F, 1.0F);
        DensityGraph26.Node shared = DensityGraph26.buildPoint(state, sharedFunction).root();
        var atNegativeY = new DensityGraph26.Node();
        atNegativeY.kind = DensityGraph26.Kind.SLICE;
        atNegativeY.i0 = 1; atNegativeY.i1 = -64; atNegativeY.in.add(shared);
        var atPositiveY = new DensityGraph26.Node();
        atPositiveY.kind = DensityGraph26.Kind.SLICE;
        atPositiveY.i0 = 1; atPositiveY.i1 = 96; atPositiveY.in.add(shared);
        var nested = new DensityGraph26.Node();
        nested.kind = DensityGraph26.Kind.SLICE;
        nested.i0 = 1; nested.i1 = 32; nested.in.add(atNegativeY);
        var difference = new DensityGraph26.Node();
        difference.kind = DensityGraph26.Kind.SUB;
        difference.in.add(atNegativeY); difference.in.add(atPositiveY);
        assertSame(shared, atNegativeY.in.get(0));
        assertSame(shared, atPositiveY.in.get(0));
        assertSame(shared, nested.in.get(0).in.get(0));
        var roots = List.of(shared, atNegativeY, atPositiveY, nested, difference);
        List<DensityFunction> references = List.of(sharedFunction,
                new SliceFunction(Direction.Axis.Y, -64, sharedFunction),
                new SliceFunction(Direction.Axis.Y, 96, sharedFunction),
                new SliceFunction(Direction.Axis.Y, 32,
                        new SliceFunction(Direction.Axis.Y, -64, sharedFunction)));
        final List<int[]> points = List.of(new int[]{-17, -120, 31}, new int[]{32, 0, -513},
                new int[]{29_999_984, 64, -29_999_984}, new int[]{-513, 120, 257});
        var kernel = GlslGenerator26.generateMultiLazyExactUnbounded(roots);
        try (var gpu = VulkanGpu.createOrNull()) {
            Assumptions.assumeTrue(gpu != null && gpu.supportsFloat64(), "Vulkan fp64 unavailable");
            float[] values = gpu.dispatchGridWithLayers(kernel.glsl(), pack(points), points.size(),
                    points.size() * roots.size(), new byte[1080], () -> false);
            assertNotNull(values);
            for (int p = 0; p < points.size(); p++) {
                int[] xyz = points.get(p);
                float[] expected = new float[roots.size()];
                for (int r = 0; r < references.size(); r++) {
                    expected[r] = state.getSampler(references.get(r)).sampleValue(
                            SamplerContext.EMPTY_UNCACHED, xyz[0], xyz[1], xyz[2]);
                }
                expected[4] = expected[1] - expected[2];
                assertEquals(Float.floatToRawIntBits(-0.5F), Float.floatToRawIntBits(expected[1]));
                assertEquals(Float.floatToRawIntBits(0.75F), Float.floatToRawIntBits(expected[2]));
                assertEquals(Float.floatToRawIntBits(-0.5F), Float.floatToRawIntBits(expected[3]),
                        "the inner Y slice must override the outer Y slice");
                for (int r = 0; r < roots.size(); r++) {
                    assertChannel("shared scope GPU " + r, expected[r], values[p * roots.size() + r], xyz);
                    assertChannel("shared scope CPU " + r, expected[r],
                            DensityGraph26.evalNode(roots.get(r), xyz[0], xyz[1], xyz[2]), xyz);
                }
            }
        }
    }

    @Test
    void climateCreationOutcomeKeepsPolicySkipRetryableAcrossOffOn() throws Exception {
        String previous = System.getProperty(GpuPolicy.PROPERTY);
        final GpuHeightScan26 scanner = new GpuHeightScan26(null, null, List.of(), null, null);
        var tried = GpuHeightScan26.class.getDeclaredField("climateSamplerTried");
        tried.setAccessible(true);
        final java.util.concurrent.atomic.AtomicInteger calls = new java.util.concurrent.atomic.AtomicInteger();
        try (var session = GpuClimateSampler26.openSession()) {
            System.setProperty(GpuPolicy.PROPERTY, "true");
            assertNull(scanner.climateSampler(() -> {
                calls.incrementAndGet();
                // Policy switches off after the consumer gate, then on again
                // before it consumes the factory result. No native device runs.
                System.setProperty(GpuPolicy.PROPERTY, "false");
                var outcome = GpuClimateSampler26.tryCreate((VulkanGpu) null, null, null);
                assertFalse(outcome.attempted());
                assertNull(outcome.sampler());
                assertFalse(GpuClimateSampler26.tryCreate((RandomState) null, null).attempted());
                assertFalse(GpuClimateSampler26.tryCreate(session, null, null).attempted());
                System.setProperty(GpuPolicy.PROPERTY, "true");
                return outcome;
            }));
            assertFalse(tried.getBoolean(scanner), "policy skip must not latch after on");
            assertNull(scanner.climateSampler(() -> {
                calls.incrementAndGet();
                var outcome = GpuClimateSampler26.tryCreate((VulkanGpu) null, null, null);
                assertTrue(outcome.attempted(), "missing device is an actual unavailable result");
                // A subsequent off state must not erase that actual outcome.
                System.setProperty(GpuPolicy.PROPERTY, "false");
                return outcome;
            }));
            assertTrue(tried.getBoolean(scanner), "actual unavailability is latched independently of policy");
            System.setProperty(GpuPolicy.PROPERTY, "true");
            assertNull(scanner.climateSampler(() -> { throw new AssertionError("actual attempt was already latched"); }));
            assertEquals(2, calls.get());
        } finally {
            if (previous == null) System.clearProperty(GpuPolicy.PROPERTY);
            else System.setProperty(GpuPolicy.PROPERTY, previous);
        }
    }

    @Test
    void policyOffOnDoesNotLatchAndClosedSessionsCannotReopen() {
        String previous = System.getProperty(GpuPolicy.PROPERTY);
        try {
            var settings = lookup.lookupOrThrow(Registries.NOISE_SETTINGS)
                    .getOrThrow(NoiseGeneratorSettings.OVERWORLD).value();
            var state = RandomState.createForTesting(lookup.lookupOrThrow(Registries.NOISE), 42L, settings);
            try (var session = GpuClimateSampler26.openSession()) {
                System.setProperty(GpuPolicy.PROPERTY, "false");
                assertNull(GpuClimateSampler26.create(state, settings.noiseRouter()));
                assertNull(GpuClimateSampler26.create(session, state, settings.noiseRouter()));
                System.setProperty(GpuPolicy.PROPERTY, "true");
                var sampler = GpuClimateSampler26.create(session, state, settings.noiseRouter());
                Assumptions.assumeTrue(sampler != null, "Vulkan fp64 unavailable");
                try (sampler) {
                    double[] pos = {32, 0, 0};
                    float[] first = sampler.trySample(pos, 1, () -> false);
                    assertNotNull(first);
                    System.setProperty(GpuPolicy.PROPERTY, "false");
                    assertNull(sampler.trySample(pos, 1, () -> false));
                    System.setProperty(GpuPolicy.PROPERTY, "true");
                    assertArrayEquals(first, sampler.trySample(pos, 1, () -> false));
                    session.close();
                    assertNull(sampler.trySample(pos, 1, () -> false));
                    assertNull(GpuClimateSampler26.create(session, state, settings.noiseRouter()));
                }
            }
        } finally {
            if (previous == null) System.clearProperty(GpuPolicy.PROPERTY);
            else System.setProperty(GpuPolicy.PROPERTY, previous);
        }
    }

    @Test
    void benchmarkBatchAgainstCompiledPointSampler() {
        Assumptions.assumeTrue(Boolean.getBoolean("worldpreview.climateBench"), "explicit benchmark only");
        final NoiseGeneratorSettings settings = lookup.lookupOrThrow(Registries.NOISE_SETTINGS)
                .getOrThrow(NoiseGeneratorSettings.OVERWORLD).value();
        final RandomState state = RandomState.createForTesting(
                lookup.lookupOrThrow(Registries.NOISE), 42L, settings);
        final Climate.Sampler reference = state.createClimateSampler(SamplerContext.EMPTY_UNCACHED);
        try (VulkanGpu gpu = VulkanGpu.createOrNull()) {
            Assumptions.assumeTrue(gpu != null && gpu.supportsFloat64(), "Vulkan float64 unavailable");
            final GpuClimateSampler26 sampler = GpuClimateSampler26.create(gpu, state, settings.noiseRouter());
            assertNotNull(sampler);
            final int width = 64;
            final int count = width * width;
            final double[] packed = new double[count * 3];
            final float[] expected = new float[count * GpuClimateSampler26.CHANNELS];
            int index = 0;
            for (int i = 0; i < count; i++) {
                final int x = (i % width) * 4;
                final int z = (i / width) * 4;
                packed[index++] = x;
                packed[index++] = 0;
                packed[index++] = z;
                final int c = i * GpuClimateSampler26.CHANNELS;
                expected[c] = reference.temperature().sampleValue(x, 0, z);
                expected[c + 1] = reference.humidity().sampleValue(x, 0, z);
                expected[c + 2] = reference.continentalness().sampleValue(x, 0, z);
                expected[c + 3] = reference.erosion().sampleValue(x, 0, z);
                expected[c + 4] = reference.depth().sampleValue(x, 0, z);
                expected[c + 5] = reference.weirdness().sampleValue(x, 0, z);
            }
            assertArrayEquals(expected, sampler.trySample(packed, count, () -> false));
            final double[] gpuTimes = new double[7];
            final double[] cpuTimes = new double[7];
            for (int run = 0; run < gpuTimes.length; run++) {
                long start = System.nanoTime();
                final float[] actual = sampler.trySample(packed, count, () -> false);
                gpuTimes[run] = (System.nanoTime() - start) / 1e6;
                assertArrayEquals(expected, actual);
                start = System.nanoTime();
                for (int i = 0; i < count; i++) {
                    final int x = (i % width) * 4;
                    final int z = (i / width) * 4;
                    reference.temperature().sampleValue(x, 0, z);
                    reference.humidity().sampleValue(x, 0, z);
                    reference.continentalness().sampleValue(x, 0, z);
                    reference.erosion().sampleValue(x, 0, z);
                    reference.depth().sampleValue(x, 0, z);
                    reference.weirdness().sampleValue(x, 0, z);
                }
                cpuTimes[run] = (System.nanoTime() - start) / 1e6;
            }
            Arrays.sort(gpuTimes);
            Arrays.sort(cpuTimes);
            System.out.printf("GPU263-CLIMATE points=%d gpu=%.3f/%.3fms cpu=%.3f/%.3fms%n",
                    count, gpuTimes[0], gpuTimes[gpuTimes.length / 2],
                    cpuTimes[0], cpuTimes[cpuTimes.length / 2]);
        }
    }
}
