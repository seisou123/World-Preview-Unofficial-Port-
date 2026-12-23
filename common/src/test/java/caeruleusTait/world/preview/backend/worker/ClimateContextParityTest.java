package caeruleusTait.world.preview.backend.worker;

import com.mojang.datafixers.util.Pair;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.QuartPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.data.registries.VanillaRegistries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.biome.Biome;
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

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Standalone 26.3 CPU experiment, not a production change or a GPU benchmark.
 *
 * A = EMPTY_UNCACHED; B = a fresh enableCaches context per arm/worker/world.
 * Both use exactly the same scalar consumer and per-call resolver creation.
 * The raw quart fast path is already present in SampleUtils: this experiment
 * MUST NOT attribute its benefit to enabling the context cache.
 *
 * Every arm and oracle owns a freshly built ParameterList/RTree, but reuses
 * the same biome Holders from the bootstrap lookup. Never share an RTree
 * between A/B: its ThreadLocal lastResult can change equidistant tie results.
 * Validation preserves EVERY lookup in the same order, including warmups and
 * both calls per balanced round; it never sorts/subsamples the lookup stream.
 *
 * No SampleUtils constructor, server, device, world folder, Unsafe, reflection,
 * executor-per-point or production instrumentation is needed. This measures
 * scalar climate consumption, not WorkResult/storage/queue overhead or a new
 * cache's lifecycle/close implementation. The runner supplies JUnit/MC classes.
 *
 * Benchmark opt-in properties (forward these to the TEST JVM):
 *   -Dwp.bench.climateContext=true
 *   -Dwp.bench.climateContext.rounds=20  (20 or 40; default 40)
 *   -Dwp.bench.climateContext.warmup=12  (per arm, minimum 4)
 *   -Dwp.bench.climateContext.world=overworld  (large_biomes, nether)
 *   -Dwp.bench.climateContext.seed=20261217
 *   -Dwp.bench.climateContext.shape=all (large, medium, single, vertical)
 *   -Dwp.bench.climateContext.raw=both  (true, false)
 *
 * Memory is O(points): ONE reusable output-reference array, not a result
 * matrix per round/arm. The timed consumer still allocates the same result
 * record and (raw only) short[6] on both arms. Oracle allocations/assertions,
 * fixture construction, float-bit probes, warmup and printing are NOT timed.
 */
@ResourceLock("java.lang.System.properties")
class ClimateContextParityTest {
    private static final String PREFIX = "wp.bench.climateContext";
    private static final long[] SEEDS = {0L, -1L, 20261217L};
    private static final double[] FACTORS = {1, 1, 0.5, 1, 0.5, 0.75};
    private static HolderLookup.Provider lookup;
    private static volatile long sink;

    private enum World {
        OVERWORLD(NoiseGeneratorSettings.OVERWORLD, MultiNoiseBiomeSourceParameterList.Preset.OVERWORLD),
        LARGE_BIOMES(NoiseGeneratorSettings.LARGE_BIOMES, MultiNoiseBiomeSourceParameterList.Preset.OVERWORLD),
        NETHER(NoiseGeneratorSettings.NETHER, MultiNoiseBiomeSourceParameterList.Preset.NETHER);

        final ResourceKey<NoiseGeneratorSettings> settingsKey;
        final MultiNoiseBiomeSourceParameterList.Preset preset;
        World(ResourceKey<NoiseGeneratorSettings> key, MultiNoiseBiomeSourceParameterList.Preset preset) {
            this.settingsKey = key;
            this.preset = preset;
        }
        NoiseGeneratorSettings settings() {
            return lookup.lookupOrThrow(Registries.NOISE_SETTINGS).getOrThrow(settingsKey).value();
        }
        RandomState state(long seed) {
            return RandomState.createForTesting(lookup.lookupOrThrow(Registries.NOISE), seed, settings());
        }
        List<Pair<Climate.ParameterPoint, Holder<Biome>>> entries() {
            return new MultiNoiseBiomeSourceParameterList(preset,
                    lookup.lookupOrThrow(Registries.BIOME)).parameters().values();
        }
    }

    @BeforeAll
    static void bootstrap() {
        // Fail rather than silently skip parity if the 26.3 fixture is broken.
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        lookup = VanillaRegistries.createWorldLookup();
    }

    private record Result(Holder<Biome> biome, short[] noise) {}
    private record Shape(String name, BlockPos[] points) {}

    private static final class Arm {
        final Climate.ParameterList<Holder<Biome>> parameters;
        final MultiNoiseBiomeSource source;
        final Climate.Sampler climate;
        final SamplerContext context;
        final NoiseBasedChunkGenerator generator;

        Arm(World world, RandomState state, boolean cached) {
            this(world.entries(), state, cached, world);
        }

        Arm(List<Pair<Climate.ParameterPoint, Holder<Biome>>> entries,
            RandomState state, boolean cached, World world) {
            // New list AND new ParameterList => a new RTree/lastResult.
            parameters = new Climate.ParameterList<>(new ArrayList<>(entries));
            source = MultiNoiseBiomeSource.createFromList(parameters);
            context = cached ? SamplerContext.builder().enableCaches().build()
                    : SamplerContext.EMPTY_UNCACHED;
            climate = state.createClimateSampler(context);
            generator = new NoiseBasedChunkGenerator(source,
                    lookup.lookupOrThrow(Registries.NOISE_SETTINGS).getOrThrow(world.settingsKey));
            assertEquals(MultiNoiseBiomeSource.class, source.getClass());
            assertEquals(NoiseBasedChunkGenerator.class, generator.getClass());
        }

        Result sample(BlockPos pos, boolean raw) {
            // Same scalar body for A and B; no cached flag in the timed body.
            // This deliberately keeps resolver allocation identical on both arms.
            if (!raw) {
                return new Result(source.createResolver(climate).getNoiseBiome(
                        QuartPos.fromBlock(pos.getX()), QuartPos.fromBlock(pos.getY()),
                        QuartPos.fromBlock(pos.getZ())), null);
            }
            int x = pos.getX(), y = pos.getY(), z = pos.getZ();
            float t = climate.temperature().sampleValue(x, y, z);
            float h = climate.humidity().sampleValue(x, y, z);
            float c = climate.continentalness().sampleValue(x, y, z);
            float e = climate.erosion().sampleValue(x, y, z);
            float d = climate.depth().sampleValue(x, y, z);
            float w = climate.weirdness().sampleValue(x, y, z);
            short[] shorts = {encode(t, 1), encode(h, 1), encode(c, 0.5),
                    encode(e, 1), encode(d, 0.5), encode(w, 0.75)};
            Holder<Biome> biome;
            if ((x & 3) == 0 && (y & 3) == 0 && (z & 3) == 0) {
                biome = source.getNoiseBiome(Climate.target(t, h, c, e, d, w));
            } else {
                biome = source.createResolver(climate).getNoiseBiome(
                        QuartPos.fromBlock(x), QuartPos.fromBlock(y), QuartPos.fromBlock(z));
            }
            return new Result(biome, shorts);
        }
    }

    private static short encode(float value, double factor) {
        short encoded = (short) Math.min(Short.MAX_VALUE, Math.max(Short.MIN_VALUE,
                (long) (value * factor * (double) Short.MAX_VALUE)));
        return encoded == Short.MIN_VALUE ? (short) (Short.MIN_VALUE + 1) : encoded;
    }

    /** Exactly the same timed method for both arms; no assertions/checksum here. */
    private static void consume(Arm arm, BlockPos[] points, boolean raw, Result[] out) {
        for (int i = 0; i < points.length; i++) out[i] = arm.sample(points[i], raw);
    }

    /** Independent vanilla resolver reference; never uses the direct-target shortcut. */
    private static final class Oracle {
        final Arm fixture;
        Oracle(World world, RandomState state) { fixture = new Arm(world, state, false); }
        Result sample(BlockPos point, boolean raw) {
            short[] data = null;
            if (raw) {
                float[] values = channels(fixture.climate, point.getX(), point.getY(), point.getZ());
                data = new short[6];
                for (int c = 0; c < 6; c++) data[c] = encode(values[c], FACTORS[c]);
            }
            // Even the aligned/raw case uses the actual vanilla resolver. Its
            // extra uncached density calls do NOT perform extra RTree lookups.
            Holder<Biome> biome = fixture.source.createResolver(fixture.climate).getNoiseBiome(
                    QuartPos.fromBlock(point.getX()), QuartPos.fromBlock(point.getY()),
                    QuartPos.fromBlock(point.getZ()));
            return new Result(biome, data);
        }
    }

    /** Outside timers: oracle advances once for EVERY actual visit, in order. */
    private static void verifyPass(Oracle oracle, BlockPos[] points, boolean raw, Result[] actual) {
        long checksum = 1;
        for (int i = 0; i < points.length; i++) {
            Result expected = oracle.sample(points[i], raw);
            Result value = actual[i];
            assertSame(expected.biome(), value.biome(), "holder identity point " + i + " " + points[i]);
            assertArrayEquals(expected.noise(), value.noise(), "raw shorts point " + i + " " + points[i]);
            checksum = checksum * 31 + System.identityHashCode(value.biome());
            if (value.noise() != null) for (short channel : value.noise()) checksum = checksum * 31 + channel;
        }
        sink = checksum;
    }

    private static void assertIsolated(Arm a, Arm b) {
        assertNotSame(a.parameters, b.parameters, "independent parameter tables/RTrees required");
        assertNotSame(a.source, b.source);
        assertNotSame(a.climate, b.climate);
        assertNotSame(a.context, b.context);
    }

    private static float[] channels(Climate.Sampler s, int x, int y, int z) {
        return new float[]{s.temperature().sampleValue(x, y, z), s.humidity().sampleValue(x, y, z),
                s.continentalness().sampleValue(x, y, z), s.erosion().sampleValue(x, y, z),
                s.depth().sampleValue(x, y, z), s.weirdness().sampleValue(x, y, z)};
    }

    private static void assertBits(float[] expected, float[] actual, String where) {
        for (int c = 0; c < 6; c++) {
            assertEquals(Float.floatToRawIntBits(expected[c]), Float.floatToRawIntBits(actual[c]),
                    where + " channel=" + c + " expected=" + Float.toHexString(expected[c])
                            + " actual=" + Float.toHexString(actual[c]));
            assertEquals(encode(expected[c], FACTORS[c]), encode(actual[c], FACTORS[c]),
                    where + " encoded channel=" + c);
        }
    }

    /**
     * Separate probes: inspecting raw bits must not mutate timed sampler caches
     * or perform extra lookups on timed/oracle RTrees. Replays the six-channel
     * access stream: raw point first, then quart-rounded resolver point when
     * required. Non-raw probes sample ONLY the resolver's quart-rounded point.
     */
    private static void verifyFloatBits(World world, long seed, BlockPos[] points, boolean raw) {
        RandomState reference = world.state(seed);
        RandomState candidate = world.state(seed);
        Climate.Sampler a = reference.createClimateSampler(SamplerContext.EMPTY_UNCACHED);
        Climate.Sampler b = candidate.createClimateSampler(SamplerContext.builder().enableCaches().build());
        verifyFloatStream(a, b, points, raw);
    }

    private static void verifyFloatStream(Climate.Sampler a, Climate.Sampler b,
                                          BlockPos[] points, boolean raw) {
        for (int pass = 0; pass < 2; pass++) {
            for (BlockPos point : points) {
                int x = point.getX(), y = point.getY(), z = point.getZ();
                if (raw) assertBits(channels(a, x, y, z), channels(b, x, y, z), "raw " + point);
                if (!raw || (x & 3) != 0 || (y & 3) != 0 || (z & 3) != 0) {
                    int qx = QuartPos.toBlock(QuartPos.fromBlock(x));
                    int qy = QuartPos.toBlock(QuartPos.fromBlock(y));
                    int qz = QuartPos.toBlock(QuartPos.fromBlock(z));
                    assertBits(channels(a, qx, qy, qz), channels(b, qx, qy, qz), "quart " + point);
                }
            }
        }
    }

    @Test
    void independentWorldsSeedsRawOffLatticeGroupFullSingleAndVertical() {
        List<Shape> ordinary = List.of(
                layer("GROUP_FULL", 2, 2, false, false, -64),
                layer("OFF_LATTICE_FULL", 2, 2, false, true, 65),
                layer("SINGLE", 4, 2, true, false, 72),
                new Shape("QUART_FLOOR_AND_FAR", new BlockPos[]{
                        new BlockPos(0, 0, 0), new BlockPos(1, -1, 2),
                        new BlockPos(-1, -1, -1), new BlockPos(-4, -64, 4),
                        new BlockPos(4, 64, -4), new BlockPos(7, 65, -9),
                        new BlockPos(29_999_984, 312, -29_999_984),
                        new BlockPos(-29_999_983, -61, 29_999_986)}),
                vertical(1, 1));
        for (World world : World.values()) {
            for (long seed : SEEDS) {
                // Repeated coordinates across independent epochs catch any
                // accidental static/thread-only cache keyed without state.
                RandomState sharedState = world.state(seed);
                RandomState independentReference = world.state(seed);
                for (Shape shape : ordinary) {
                    for (boolean raw : new boolean[]{false, true}) {
                        Arm a = new Arm(world, sharedState, false);
                        Arm b = new Arm(world, sharedState, true);
                        Oracle oracleA = new Oracle(world, independentReference);
                        Oracle oracleB = new Oracle(world, independentReference);
                        assertIsolated(a, b);
                        assertNotSame(a.parameters, oracleA.fixture.parameters);
                        assertNotSame(b.parameters, oracleB.fixture.parameters);
                        assertNotSame(oracleA.fixture.parameters, oracleB.fixture.parameters);
                        Result[] output = new Result[shape.points().length];
                        for (int pass = 0; pass < 2; pass++) {
                            // All four RTrees see precisely the same full
                            // ordered lookup history, not a filtered oracle.
                            consume(a, shape.points(), raw, output);
                            verifyPass(oracleA, shape.points(), raw, output);
                            consume(b, shape.points(), raw, output);
                            verifyPass(oracleB, shape.points(), raw, output);
                        }
                        verifyFloatBits(world, seed, shape.points(), raw);
                    }
                }
            }
        }
    }

    @Test
    void interleavedWorldAndSeedEpochsNeverReuseMutableContext() {
        World[] worlds = {World.OVERWORLD, World.OVERWORLD, World.NETHER, World.LARGE_BIOMES};
        long[] seeds = {42L, -1L, 42L, 42L};
        Arm[] arms = new Arm[worlds.length];
        Oracle[] oracles = new Oracle[worlds.length];
        for (int i = 0; i < worlds.length; i++) {
            arms[i] = new Arm(worlds[i], worlds[i].state(seeds[i]), true);
            oracles[i] = new Oracle(worlds[i], worlds[i].state(seeds[i]));
            for (int j = 0; j < i; j++) assertNotSame(arms[j].context, arms[i].context);
        }
        BlockPos[] points = layer("epoch-revisit", 2, 1, false, true, -1).points();
        Result[] out = new Result[points.length];
        // Return to a prior world after other seeds/dimensions; coordinates
        // repeat deliberately, while each world's complete history stays local.
        for (int epoch : new int[]{0, 1, 2, 0, 3, 1, 2, 3, 0}) {
            consume(arms[epoch], points, true, out);
            verifyPass(oracles[epoch], points, true, out);
        }
    }

    @Test
    void concurrentWorkersUseDistinctContextsOnTheSameRandomState() throws Exception {
        final int workers = 4;
        ExecutorService pool = Executors.newFixedThreadPool(workers);
        try {
            for (World world : World.values()) {
                final long seed = 42L;
                final RandomState sameState = world.state(seed);
                final CyclicBarrier start = new CyclicBarrier(workers);
                final List<Future<SamplerContext>> futures = new ArrayList<>(workers);
                for (int worker = 0; worker < workers; worker++) {
                    final int id = worker;
                    futures.add(pool.submit(() -> {
                        // Creation AND use happen on this worker, never shared.
                        Arm a = new Arm(world, sameState, false);
                        Arm b = new Arm(world, sameState, true);
                        RandomState referenceState = world.state(seed);
                        Oracle oa = new Oracle(world, referenceState);
                        Oracle ob = new Oracle(world, referenceState);
                        assertIsolated(a, b);
                        BlockPos[] points = layer("worker-" + id, 2, 2,
                                id == 3, (id & 1) != 0, -61 + id * 8).points();
                        boolean raw = (id & 2) != 0;
                        Result[] out = new Result[points.length];
                        start.await(60, TimeUnit.SECONDS);
                        for (int pass = 0; pass < 3; pass++) {
                            consume(a, points, raw, out);
                            verifyPass(oa, points, raw, out);
                            consume(b, points, raw, out);
                            verifyPass(ob, points, raw, out);
                        }
                        // Probe bits on this worker too, without touching its
                        // consumer/source history. No thread per sample.
                        verifyFloatBits(world, seed, points, raw);
                        // Also validate strict bits concurrently on the SAME
                        // shared RandomState used by all four workers. A new
                        // context is still local to this worker/probe only.
                        Climate.Sampler sharedReference = sameState.createClimateSampler(SamplerContext.EMPTY_UNCACHED);
                        Climate.Sampler sharedCached = sameState.createClimateSampler(
                                SamplerContext.builder().enableCaches().build());
                        verifyFloatStream(sharedReference, sharedCached, points, raw);
                        return b.context;
                    }));
                }
                List<SamplerContext> contexts = new ArrayList<>(workers);
                for (Future<SamplerContext> future : futures) contexts.add(future.get(120, TimeUnit.SECONDS));
                for (int i = 0; i < workers; i++) for (int j = i + 1; j < workers; j++) {
                    assertNotSame(contexts.get(i), contexts.get(j), "workers must not share mutable cache cells");
                }
            }
        } finally {
            pool.shutdownNow();
            assertTrue(pool.awaitTermination(60, TimeUnit.SECONDS), "bounded worker pool must terminate");
        }
    }

    @Test
    void equidistantVanillaLookupUsesIndependentTreesAndIdenticalCompleteHistory() {
        List<Pair<Climate.ParameterPoint, Holder<Biome>>> vanilla = World.OVERWORLD.entries();
        Holder<Biome> left = vanilla.getFirst().getSecond();
        Holder<Biome> right = vanilla.stream().map(Pair::getSecond)
                .filter(holder -> holder != left).findFirst().orElseThrow();
        // The upper interval bound is exclusive in 26.4, so a candidate on
        // the positive side must be one quantization step farther from zero.
        float rightTemperature = 1.0001F;
        Climate.TargetPoint centre = Climate.target(0, 0, 0, 0, 0, 0);
        List<Pair<Climate.ParameterPoint, Holder<Biome>>> ties = List.of(
                Pair.of(Climate.parameters(-1, 0, 0, 0, 0, 0, 0), left),
                Pair.of(Climate.parameters(rightTemperature, 0, 0, 0, 0, 0, 0), right));
        assertEquals(ties.getFirst().getFirst().fitness(centre), ties.getLast().getFirst().fitness(centre));
        Climate.ParameterList<Holder<Biome>> pa = new Climate.ParameterList<>(new ArrayList<>(ties));
        Climate.ParameterList<Holder<Biome>> pb = new Climate.ParameterList<>(new ArrayList<>(ties));
        assertNotSame(pa, pb);
        MultiNoiseBiomeSource a = MultiNoiseBiomeSource.createFromList(pa);
        MultiNoiseBiomeSource b = MultiNoiseBiomeSource.createFromList(pb);
        float[] fullHistory = {-1, 0, 0, 1, 0, -1, 0, 1, 0, 0};
        for (int pass = 0; pass < 3; pass++) {
            for (float temperature : fullHistory) {
                Climate.TargetPoint target = Climate.target(temperature, 0, 0, 0, 0, 0);
                assertSame(a.getNoiseBiome(target), b.getNoiseBiome(target));
            }
        }
        assertSame(left, a.getNoiseBiome(Climate.target(-1, 0, 0, 0, 0, 0)));
        assertSame(left, a.getNoiseBiome(Climate.target(0, 0, 0, 0, 0, 0)));
        assertSame(right, b.getNoiseBiome(Climate.target(1, 0, 0, 0, 0, 0)));
        assertSame(right, b.getNoiseBiome(Climate.target(0, 0, 0, 0, 0, 0)),
                "different history can change a tie; sharing/seeding oracle history would mask this");
    }

    @Test
    void benchmarkBalancedScalarCacheContexts() {
        Assumptions.assumeTrue(Boolean.getBoolean(PREFIX), "explicit CPU benchmark only");
        int rounds = Integer.getInteger(PREFIX + ".rounds", 40);
        int warmup = Integer.getInteger(PREFIX + ".warmup", 12);
        if (rounds != 20 && rounds != 40) throw new IllegalArgumentException("rounds must be 20 or 40");
        if (warmup < 4 || warmup > 100) throw new IllegalArgumentException("warmup must be 4..100 per arm");
        World world = World.valueOf(System.getProperty(PREFIX + ".world", "overworld").toUpperCase(Locale.ROOT));
        long seed = Long.getLong(PREFIX + ".seed", 20261217L);
        String selected = System.getProperty(PREFIX + ".shape", "all").toLowerCase(Locale.ROOT);
        String rawChoice = System.getProperty(PREFIX + ".raw", "both").toLowerCase(Locale.ROOT);
        if (!List.of("true", "false", "both").contains(rawChoice)) throw new IllegalArgumentException("raw=true|false|both");
        List<Shape> shapes = List.of(
                layer("large", 32, 32, false, false, 64),
                layer("medium", 8, 8, false, false, 64),
                layer("single", 32, 32, true, false, 64),
                vertical(4, 4));
        if (!selected.equals("all") && shapes.stream().noneMatch(s -> s.name().equals(selected))) {
            throw new IllegalArgumentException("shape=all|large|medium|single|vertical");
        }
        for (Shape shape : shapes) {
            if (!selected.equals("all") && !shape.name().equals(selected)) continue;
            for (boolean raw : new boolean[]{false, true}) {
                if (!rawChoice.equals("both") && raw != Boolean.parseBoolean(rawChoice)) continue;
                benchmark(world, seed, shape, raw, warmup, rounds);
            }
        }
    }

    private static void benchmark(World world, long seed, Shape shape, boolean raw, int warmup, int rounds) {
        // Shared compiled graph; different mutable contexts; independent RTrees.
        RandomState state = world.state(seed);
        RandomState oracleState = world.state(seed);
        Arm[] arms = {new Arm(world, state, false), new Arm(world, state, true)};
        Oracle[] oracles = {new Oracle(world, oracleState), new Oracle(world, oracleState)};
        assertIsolated(arms[0], arms[1]);
        assertNotSame(oracles[0].fixture.parameters, oracles[1].fixture.parameters);
        for (Arm arm : arms) for (Oracle oracle : oracles) {
            assertNotSame(arm.parameters, oracle.fixture.parameters);
        }
        BlockPos[] points = shape.points();
        verifyFloatBits(world, seed, points, raw);
        Result[] out = new Result[points.length];
        // Independent warmup: both get exactly warmup full traversals. Do not
        // interleave/look up a timed source while validating the other source.
        for (int path = 0; path < 2; path++) {
            for (int pass = 0; pass < warmup; pass++) {
                consume(arms[path], points, raw, out);
                verifyPass(oracles[path], points, raw, out);
            }
        }
        long[][] totals = new long[2][rounds];
        System.out.printf(Locale.ROOT,
                "CLIMATE-CONTEXT-CONFIG world=%s seed=%d shape=%s raw=%s points=%d warmupPerArm=%d rounds=%d callsPerArm=2 scalarOnly=true%n",
                world, seed, shape.name(), raw, points.length, warmup, rounds);
        for (int round = 0; round < rounds; round++) {
            int[] order = (round & 1) == 0 ? new int[]{0, 1, 1, 0} : new int[]{1, 0, 0, 1};
            long[] slots = new long[4];
            for (int slot = 0; slot < 4; slot++) {
                int path = order[slot];
                long start = System.nanoTime();
                consume(arms[path], points, raw, out);
                long elapsed = System.nanoTime() - start;
                slots[slot] = elapsed;
                totals[path][round] += elapsed;
                // Each oracle has exactly the same number of completed passes
                // as its arm, including the two B calls in ABBA (or A in BAAB).
                verifyPass(oracles[path], points, raw, out);
            }
            System.out.printf(Locale.ROOT,
                    "CLIMATE-CONTEXT-RAW world=%s shape=%s raw=%s round=%d order=%s slot_ns=%d,%d,%d,%d A_ns=%d B_ns=%d ratio_B_A=%.6f%n",
                    world, shape.name(), raw, round, (round & 1) == 0 ? "ABBA" : "BAAB",
                    slots[0], slots[1], slots[2], slots[3], totals[0][round], totals[1][round],
                    totals[1][round] / (double) totals[0][round]);
        }
        for (int path = 0; path < 2; path++) {
            long[] values = totals[path];
            double median = median(values, 0, rounds);
            double head = median(values, 0, rounds / 2);
            double tail = median(values, rounds / 2, rounds);
            System.out.printf(Locale.ROOT,
                    "CLIMATE-CONTEXT-SUMMARY world=%s shape=%s raw=%s path=%s rounds=%d min_ns=%d median_ns=%.1f head_ns=%.1f tail_ns=%.1f trend_pct=%.3f%n",
                    world, shape.name(), raw, path == 0 ? "A_EMPTY_UNCACHED" : "B_WORKER_CACHED", rounds,
                    Arrays.stream(values).min().orElseThrow(), median, head, tail, 100 * (tail / head - 1));
        }
        double[] ratios = new double[rounds];
        for (int i = 0; i < rounds; i++) ratios[i] = totals[1][i] / (double) totals[0][i];
        Arrays.sort(ratios);
        System.out.printf(Locale.ROOT,
                "CLIMATE-CONTEXT-PAIRED world=%s shape=%s raw=%s median_B_A=%.6f note=no_performance_assertion%n",
                world, shape.name(), raw, (ratios[rounds / 2 - 1] + ratios[rounds / 2]) * 0.5);
    }

    private static double median(long[] input, int from, int to) {
        long[] copy = Arrays.copyOfRange(input, from, to);
        Arrays.sort(copy);
        int middle = copy.length / 2;
        return (copy.length & 1) == 0 ? copy[middle - 1] / 2.0 + copy[middle] / 2.0 : copy[middle];
    }

    /** GROUP FULL: chunk X/Z then local X/Z, matching FullQuartSampler. */
    private static Shape layer(String name, int chunksX, int chunksZ, boolean single, boolean offLattice, int y) {
        List<BlockPos> points = new ArrayList<>(chunksX * chunksZ * (single ? 1 : 16));
        for (int cx = 0; cx < chunksX; cx++) {
            for (int cz = 0; cz < chunksZ; cz++) {
                int x0 = (-17 + cx) * 16, z0 = (-31 + cz) * 16;
                for (int x = 0; x < (single ? 1 : 16); x += 4) {
                    for (int z = 0; z < (single ? 1 : 16); z += 4) {
                        points.add(new BlockPos(x0 + x + (offLattice ? 1 : 0),
                                y, z0 + z + (offLattice ? 2 : 0)));
                    }
                }
            }
        }
        return new Shape(name, points.toArray(BlockPos[]::new));
    }

    /** Per chunk, full Y layer then local X/Z, NOT a cache-friendly column reorder. */
    private static Shape vertical(int chunksX, int chunksZ) {
        List<BlockPos> points = new ArrayList<>(chunksX * chunksZ * 49 * 16);
        for (int cx = 0; cx < chunksX; cx++) {
            for (int cz = 0; cz < chunksZ; cz++) {
                for (int y = -64; y <= 320; y += 8) {
                    for (int x = 0; x < 16; x += 4) {
                        for (int z = 0; z < 16; z += 4) {
                            points.add(new BlockPos((-17 + cx) * 16 + x, y, (-31 + cz) * 16 + z));
                        }
                    }
                }
            }
        }
        return new Shape("vertical", points.toArray(BlockPos[]::new));
    }
}
