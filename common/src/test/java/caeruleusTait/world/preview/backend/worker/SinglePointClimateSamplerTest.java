// Modified from original World Preview (https://modrinth.com/mod/world-preview).
// See CHANGES.md for details.
package caeruleusTait.world.preview.backend.worker;

import caeruleusTait.world.preview.WorldPreviewConfig;
import com.mojang.serialization.MapCodec;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.QuartPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.data.registries.VanillaRegistries;
import net.minecraft.server.Bootstrap;
import net.minecraft.util.KeyDispatchDataCodec;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeSource;
import net.minecraft.world.level.biome.Climate;
import net.minecraft.world.level.biome.MultiNoiseBiomeSource;
import net.minecraft.world.level.biome.MultiNoiseBiomeSourceParameterLists;
import net.minecraft.world.level.levelgen.DensityFunction;
import net.minecraft.world.level.levelgen.DensityFunctions;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.RandomState;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.ToDoubleFunction;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

class SinglePointClimateSamplerTest {
    private static HolderLookup.Provider lookup;
    private static Climate.Sampler vanilla;
    private static MultiNoiseBiomeSource source;

    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        lookup = VanillaRegistries.createLookup();
        vanilla = randomState(10292992L).sampler();
        source = MultiNoiseBiomeSource.createFromPreset(lookup
                .lookupOrThrow(Registries.MULTI_NOISE_BIOME_SOURCE_PARAMETER_LIST)
                .getOrThrow(MultiNoiseBiomeSourceParameterLists.OVERWORLD));
    }

    private static RandomState randomState(long seed) {
        return RandomState.create(lookup.lookupOrThrow(Registries.NOISE_SETTINGS)
                        .getOrThrow(NoiseGeneratorSettings.OVERWORLD).value(),
                lookup.lookupOrThrow(Registries.NOISE), seed);
    }

    @Test
    void samePointRawAndRealBiomeComputeEachRootOnce() {
        CountingFunction[] roots = countingRoots(vanilla);
        Climate.Sampler original = sampler(roots, vanilla);
        BlockPos pos = new BlockPos(-132, -12, 248);
        DensityFunction.SinglePointContext point = point(pos);
        double[] raw = raw(original, point);
        assertSame(biome(source, vanilla, pos), biome(source, memo(original, point, raw), pos));
        for (CountingFunction root : roots) {
            assertEquals(1, root.calls.get(), "raw + actual MultiNoiseBiomeSource must share the computation");
        }
        biome(source, original, pos);
        for (CountingFunction root : roots) {
            assertEquals(2, root.calls.get(), "uncached biome evaluates the same root again");
        }
    }

    @Test
    void realOverworldBiomesAndCanonicalHoldersMatchAcrossSeedsAndCoordinates() {
        for (long seed : new long[] {10292992L, 0L, -12345L}) {
            Climate.Sampler original = randomState(seed).sampler();
            for (int i = 0; i < 784; i++) {
                // Includes negative coordinates, every possible blockY remainder,
                // and points whose X/Z are also not aligned to quart blocks.
                BlockPos pos = new BlockPos((i % 28 - 14) * 68 + i % 4,
                        (i % 65) - 33, (i / 28 - 14) * 100 - i % 3);
                DensityFunction.SinglePointContext point = point(pos);
                double[] raw = raw(original, point);
                Climate.Sampler cached = memo(original, point, raw);
                assertSame(biome(source, original, pos), biome(source, cached, pos));
                assertEquals(original.sample(QuartPos.fromBlock(pos.getX()), QuartPos.fromBlock(pos.getY()),
                                QuartPos.fromBlock(pos.getZ())),
                        cached.sample(QuartPos.fromBlock(pos.getX()), QuartPos.fromBlock(pos.getY()),
                                QuartPos.fromBlock(pos.getZ())));
                assertArrayEquals(raw, raw(cached, point), 0.0);
                assertSame(original.spawnTarget(), cached.spawnTarget());
            }
        }
    }

    @Test
    void wrappedBiomeSourceReceivesAccurateSamplerForItsAdditionalQueries() throws Exception {
        BlockPos pos = new BlockPos(-132, -12, 248);
        DensityFunction.SinglePointContext point = point(pos);
        Climate.Sampler cached = memo(vanilla, point, raw(vanilla, point));
        AtomicInteger calls = new AtomicInteger();
        BiomeSource wrapper = new BiomeSource() {
            @Override
            protected MapCodec<? extends BiomeSource> codec() {
                return MultiNoiseBiomeSource.CODEC;
            }

            @Override
            protected Stream<Holder<Biome>> collectPossibleBiomes() {
                return source.possibleBiomes().stream();
            }

            @Override
            public Holder<Biome> getNoiseBiome(int x, int y, int z, Climate.Sampler received) {
                calls.incrementAndGet();
                assertNotSame(vanilla, received);
                for (int[] offset : new int[][] {{0, 0, 0}, {1, 0, 0}, {-1, -1, 2}, {0, 5, -1}}) {
                    assertEquals(vanilla.sample(x + offset[0], y + offset[1], z + offset[2]),
                            received.sample(x + offset[0], y + offset[1], z + offset[2]));
                }
                // Wrappers may inspect individual roots at arbitrary block points.
                assertArrayEquals(raw(vanilla, new DensityFunction.SinglePointContext(-131, -11, 247)),
                        raw(received, new DensityFunction.SinglePointContext(-131, -11, 247)), 0.0);
                return source.getNoiseBiome(x, y, z, received);
            }
        };
        assertSame(biome(source, vanilla, pos), biome(wrapper, cached, pos));
        SampleUtils utils = sampleUtils(randomState(10292992L), wrapper, true);
        assertTrue(utils.hasRawNoiseInfo());
        SampleUtils.BiomeResult integrated = utils.doSample(pos);
        assertNotNull(integrated.noiseResult());
        assertSame(biome(source, vanilla, pos), integrated.biome());
        assertEquals(2, calls.get());
    }

    @Test
    void nonAlignedNegativeYUsesQuartFloorAndDelegatesAllDifferentCoordinates() {
        CountingFunction[] roots = new CountingFunction[6];
        for (int i = 0; i < roots.length; i++) {
            final int axis = i;
            roots[i] = new CountingFunction(context -> axis + context.blockX() * 0.001
                    + context.blockY() * 0.01 + context.blockZ() * 0.0001);
        }
        Climate.Sampler original = sampler(roots, vanilla);
        DensityFunction.SinglePointContext point = new DensityFunction.SinglePointContext(-4, -1, -8);
        double[] raw = raw(original, point);
        Climate.Sampler cached = memo(original, point, raw);
        Climate.TargetPoint expected = original.sample(-1, -1, -2); // blockY=-4, not -1
        for (CountingFunction root : roots) {
            root.calls.set(0);
        }
        assertEquals(expected, cached.sample(-1, -1, -2));
        assertNotEquals(Climate.target((float) raw[0], (float) raw[1], (float) raw[2],
                (float) raw[3], (float) raw[4], (float) raw[5]), expected);
        for (CountingFunction root : roots) {
            assertEquals(1, root.calls.get(), "different Y must delegate");
        }
        assertArrayEquals(raw, raw(cached, point), 0.0);
        for (CountingFunction root : roots) {
            assertEquals(1, root.calls.get(), "the exact raw point is still reusable");
        }
        for (DensityFunction.SinglePointContext other : List.of(
                new DensityFunction.SinglePointContext(0, -1, -8),
                new DensityFunction.SinglePointContext(-4, -1, -4))) {
            assertArrayEquals(raw(original, other), raw(cached, other), 0.0);
        }
    }

    @Test
    void customContextAndBulkEvaluationKeepOriginalSemantics() {
        AtomicInteger bulkCalls = new AtomicInteger();
        DensityFunction function = new CountingFunction(context ->
                context instanceof DensityFunction.SinglePointContext ? 12.25 : -31.5) {
            @Override
            public void fillArray(double[] values, ContextProvider provider) {
                bulkCalls.incrementAndGet();
                Arrays.fill(values, 19.0);
            }
        };
        Climate.Sampler original = new Climate.Sampler(function, function, function, function, function, function,
                vanilla.spawnTarget());
        DensityFunction.SinglePointContext point = new DensityFunction.SinglePointContext(4, 8, -12);
        Climate.Sampler cached = memo(original, point, raw(original, point));
        DensityFunction.FunctionContext custom = new DensityFunction.FunctionContext() {
            public int blockX() { return 4; }
            public int blockY() { return 8; }
            public int blockZ() { return -12; }
        };
        assertEquals(-31.5, cached.temperature().compute(custom));
        double[] bulk = new double[3];
        cached.temperature().fillArray(bulk, null);
        assertArrayEquals(new double[] {19.0, 19.0, 19.0}, bulk, 0.0);
        assertEquals(1, bulkCalls.get());
        assertEquals(function.minValue(), cached.temperature().minValue());
        assertEquals(function.maxValue(), cached.temperature().maxValue());
        assertSame(function.codec(), cached.temperature().codec());
        DensityFunction transformed = cached.temperature().mapAll(ignored -> DensityFunctions.constant(7.0));
        assertEquals(7.0, transformed.compute(point));
    }

    @Test
    void exactDoubleBitsArePreservedBeforeTheVanillaFloatConversion() {
        double[] values = {-0.0, 0.123456789012345, -0.98765432109876, 1.234567890123,
                Double.longBitsToDouble(0x3fd23456789abcdeL), -3.141592653589793};
        DensityFunction[] functions = Arrays.stream(values).mapToObj(DensityFunctions::constant)
                .toArray(DensityFunction[]::new);
        Climate.Sampler original = sampler(functions, vanilla);
        DensityFunction.SinglePointContext point = new DensityFunction.SinglePointContext(-4, 8, 12);
        Climate.Sampler cached = memo(original, point, values);
        double[] actual = raw(cached, point);
        for (int i = 0; i < values.length; i++) {
            assertEquals(Double.doubleToRawLongBits(values[i]), Double.doubleToRawLongBits(actual[i]));
        }
        assertEquals(original.sample(-1, 2, 3), cached.sample(-1, 2, 3));
    }

    @Test
    void requestLocalValuesSurviveInterleavingAndParallelWorldSeeds() throws Exception {
        List<Climate.Sampler> originals = List.of(vanilla, randomState(42L).sampler(), randomState(-919L).sampler());
        var executor = Executors.newFixedThreadPool(4);
        try {
            List<Callable<Void>> tasks = new ArrayList<>();
            for (int task = 0; task < 24; task++) {
                final int index = task;
                tasks.add(() -> {
                    Climate.Sampler original = originals.get(index % originals.size());
                    for (int i = 0; i < 60; i++) {
                        BlockPos pos = new BlockPos((i - 31) * 4, (i % 32) * 4 - 64, (index - 12) * 4);
                        DensityFunction.SinglePointContext point = point(pos);
                        Climate.Sampler first = memo(original, point, raw(original, point));
                        DensityFunction.SinglePointContext other = new DensityFunction.SinglePointContext(
                                point.blockX() - 4, point.blockY() + 1, point.blockZ() + 12);
                        Climate.Sampler second = memo(original, other, raw(original, other));
                        assertArrayEquals(raw(original, point), raw(first, point), 0.0);
                        assertArrayEquals(raw(original, other), raw(second, other), 0.0);
                        assertSame(biome(source, original, pos), biome(source, first, pos));
                    }
                    return null;
                });
            }
            for (var future : executor.invokeAll(tasks)) {
                future.get();
            }
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void exceptionsAreNotCachedAndTheNextRequestRetries() {
        AtomicInteger calls = new AtomicInteger();
        CountingFunction flaky = new CountingFunction(context -> {
            if (calls.incrementAndGet() == 1) {
                throw new IllegalStateException("first raw evaluation");
            }
            return context.blockY() * 0.01;
        });
        Climate.Sampler original = new Climate.Sampler(flaky, flaky, flaky, flaky, flaky, flaky,
                vanilla.spawnTarget());
        DensityFunction.SinglePointContext point = new DensityFunction.SinglePointContext(-4, -8, 12);
        assertThrows(IllegalStateException.class, () -> raw(original, point));
        double[] retried = raw(original, point);
        Climate.Sampler cached = memo(original, point, retried);
        assertArrayEquals(retried, raw(cached, point), 0.0);
        assertEquals(7, calls.get());
        assertEquals(original.sample(-1, -2, 3), cached.sample(-1, -2, 3));

        AtomicInteger attempts = new AtomicInteger();
        BiomeSource throwingSource = new BiomeSource() {
            protected MapCodec<? extends BiomeSource> codec() { return MultiNoiseBiomeSource.CODEC; }
            protected Stream<Holder<Biome>> collectPossibleBiomes() { return source.possibleBiomes().stream(); }
            public Holder<Biome> getNoiseBiome(int x, int y, int z, Climate.Sampler received) {
                if (attempts.incrementAndGet() == 1) {
                    received.sample(x + 1, y - 1, z);
                    throw new IllegalStateException("wrapped source failed");
                }
                return source.getNoiseBiome(x, y, z, received);
            }
        };
        BlockPos pos = new BlockPos(-4, -8, 12);
        assertThrows(IllegalStateException.class,
                () -> biome(throwingSource, memo(vanilla, point, raw(vanilla, point)), pos));
        assertSame(biome(source, vanilla, pos),
                biome(throwingSource, memo(vanilla, point, raw(vanilla, point)), pos));
        assertEquals(2, attempts.get());
    }

    @Test
    void actualDoSampleKeepsRawShortEncodingAndTheNoRawPath() throws Exception {
        SampleUtils utils = sampleUtils(randomState(10292992L), source, true);
        for (int i = 0; i < 784; i++) {
            BlockPos pos = new BlockPos((i % 28 - 14) * 4, i % 67 - 33, (i / 28 - 14) * 4);
            double[] values = raw(vanilla, point(pos));
            short[] expected = new short[6];
            double[] factors = {1, 1, 0.5, 1, 0.5, 0.75};
            for (int axis = 0; axis < expected.length; axis++) {
                short encoded = (short) Math.min(Short.MAX_VALUE, Math.max(Short.MIN_VALUE,
                        (long) (values[axis] * factors[axis] * (double) Short.MAX_VALUE)));
                expected[axis] = encoded == Short.MIN_VALUE ? (short) (Short.MIN_VALUE + 1) : encoded;
            }
            SampleUtils.BiomeResult actual = utils.doSample(pos);
            assertSame(biome(source, vanilla, pos), actual.biome());
            assertArrayEquals(expected, actual.noiseResult());
        }
        SampleUtils noRaw = sampleUtils(randomState(10292992L), source, false);
        BlockPos pos = new BlockPos(-3, -1, 5);
        assertNull(noRaw.doSample(pos).noiseResult());
        assertSame(biome(source, vanilla, pos), noRaw.doSample(pos).biome());
    }

    static SampleUtils sampleUtils(RandomState state, BiomeSource biomeSource, boolean storeRaw) throws Exception {
        // Avoid constructing a fake server or touching SampleUtils' unrelated GPU lifecycle.
        var field = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
        field.setAccessible(true);
        sun.misc.Unsafe unsafe = (sun.misc.Unsafe) field.get(null);
        SampleUtils utils = (SampleUtils) unsafe.allocateInstance(SampleUtils.class);
        WorldPreviewConfig config = new WorldPreviewConfig();
        config.storeNoiseSamples = storeRaw;
        setField(utils, "cfg", config);
        setField(utils, "randomState", state);
        setField(utils, "biomeSource", biomeSource);
        setField(utils, "chunkGenerator", new NoiseBasedChunkGenerator(biomeSource,
                lookup.lookupOrThrow(Registries.NOISE_SETTINGS).getOrThrow(NoiseGeneratorSettings.OVERWORLD)));
        return utils;
    }

    private static void setField(Object object, String name, Object value) throws Exception {
        var field = SampleUtils.class.getDeclaredField(name);
        field.setAccessible(true);
        field.set(object, value);
    }

    static DensityFunction.SinglePointContext point(BlockPos pos) {
        return new DensityFunction.SinglePointContext(pos.getX(), pos.getY(), pos.getZ());
    }

    static double[] raw(Climate.Sampler sampler, DensityFunction.FunctionContext point) {
        return new double[] {sampler.temperature().compute(point), sampler.humidity().compute(point),
                sampler.continentalness().compute(point), sampler.erosion().compute(point),
                sampler.depth().compute(point), sampler.weirdness().compute(point)};
    }

    static Climate.Sampler memo(Climate.Sampler original, DensityFunction.SinglePointContext point, double[] raw) {
        return SinglePointClimateSampler.memoize(original, point,
                raw[0], raw[1], raw[2], raw[3], raw[4], raw[5]);
    }

    static Holder<Biome> biome(BiomeSource source, Climate.Sampler sampler, BlockPos pos) {
        return source.getNoiseBiome(QuartPos.fromBlock(pos.getX()), QuartPos.fromBlock(pos.getY()),
                QuartPos.fromBlock(pos.getZ()), sampler);
    }

    private static CountingFunction[] countingRoots(Climate.Sampler sampler) {
        return new CountingFunction[] {new CountingFunction(sampler.temperature()::compute),
                new CountingFunction(sampler.humidity()::compute),
                new CountingFunction(sampler.continentalness()::compute),
                new CountingFunction(sampler.erosion()::compute),
                new CountingFunction(sampler.depth()::compute),
                new CountingFunction(sampler.weirdness()::compute)};
    }

    private static Climate.Sampler sampler(DensityFunction[] functions, Climate.Sampler original) {
        return new Climate.Sampler(functions[0], functions[1], functions[2], functions[3], functions[4], functions[5],
                original.spawnTarget());
    }

    private static class CountingFunction implements DensityFunction.SimpleFunction {
        final AtomicInteger calls = new AtomicInteger();
        private final ToDoubleFunction<FunctionContext> function;

        CountingFunction(ToDoubleFunction<FunctionContext> function) {
            this.function = function;
        }

        public double compute(FunctionContext context) {
            calls.incrementAndGet();
            return function.applyAsDouble(context);
        }

        public double minValue() { return -10; }
        public double maxValue() { return 10; }
        public KeyDispatchDataCodec<? extends DensityFunction> codec() { return DensityFunctions.constant(0).codec(); }
    }
}
