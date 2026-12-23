package caeruleusTait.world.preview.backend.worker;

import caeruleusTait.world.preview.WorldPreviewConfig;
import caeruleusTait.world.preview.backend.WorkManager;
import caeruleusTait.world.preview.backend.color.PreviewData;
import caeruleusTait.world.preview.backend.sampler.ChunkSampler;
import caeruleusTait.world.preview.backend.sampler.FullQuartSampler;
import caeruleusTait.world.preview.backend.storage.PreviewStorage;
import caeruleusTait.world.preview.backend.worker.gpu.GpuPolicy;
import it.unimi.dsi.fastutil.objects.Object2ShortOpenHashMap;
import net.minecraft.SharedConstants;
import net.minecraft.core.*;
import net.minecraft.core.registries.Registries;
import net.minecraft.data.registries.VanillaRegistries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.biome.*;
import net.minecraft.world.level.levelgen.*;
import net.minecraft.world.level.levelgen.densityfunction.SamplerContext;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.parallel.ResourceLock;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.management.ManagementFactory;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.zip.CRC32C;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Production sampling uses only FullChunkWorkUnit/WorkBatch public APIs. This source can run unchanged
 * against the old compiled main in a separate JVM: it never links ColumnClimate or a new batch API.
 * Fixture field injection only avoids constructing a server/resource manager. Oracle RTrees are independent.
 * Timed passes use exactly SampleUtils, without per-point diagnostic work. Separate untimed fixtures
 * before/after each benchmark group prove the actual selected candidate/fallback and all six float bits
 * (including a separately labelled normal-mode rawbits diagnostic; normal WorkResults contain no floats).
 * Proof and timed fixtures never share a source/RTree or mutable sampler context. Every timed result is
 * independently verified afterward and fingerprinted from ACTUAL WorkResult coordinates, decoded biome
 * registry keys and raw shorts, not from JVM-local numeric biome ids or oracle-derived output.
 * Old mains without ColumnClimate are labelled legacy-baseline-no-candidate, never a candidate hit.
 * Opt-in: -Dwp.bench.climateColumn=true, .repeats=20|40, .label=old|new. No device is initialized.
 */
@ResourceLock("java.lang.System.properties")
class ClimateColumnPublicApiTest {
    static HolderLookup.Provider lookup;
    static final double[] SCALE = {1, 1, .5, 1, .5, .75};
    private static final String[] CLIMATE_CHANNELS = {"temperature", "humidity", "continentalness", "erosion", "depth", "weirdness"};
    private String oldGpu;

    @BeforeAll static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        lookup = VanillaRegistries.createWorldLookup();
    }

    @BeforeEach void before() {
        oldGpu = System.getProperty(GpuPolicy.PROPERTY);
        System.setProperty(GpuPolicy.PROPERTY, "false");
        // Resolve reflective handles before any timed work, on both main versions.
        assertNotNull(CandidateAccess.INSTANCE.mode());
    }
    @AfterEach void after() {
        if (oldGpu == null) System.clearProperty(GpuPolicy.PROPERTY);
        else System.setProperty(GpuPolicy.PROPERTY, oldGpu);
    }

    enum World {
        OVERWORLD(NoiseGeneratorSettings.OVERWORLD), LARGE(NoiseGeneratorSettings.LARGE_BIOMES),
        NETHER(NoiseGeneratorSettings.NETHER), END(NoiseGeneratorSettings.END), AMPLIFIED(NoiseGeneratorSettings.AMPLIFIED);
        final ResourceKey<NoiseGeneratorSettings> key;
        World(ResourceKey<NoiseGeneratorSettings> key) { this.key = key; }
        Holder.Reference<NoiseGeneratorSettings> holder() {
            return lookup.lookupOrThrow(Registries.NOISE_SETTINGS).getOrThrow(key);
        }
        BiomeSource source() {
            var biomes = lookup.lookupOrThrow(Registries.BIOME);
            if (this == END) return TheEndBiomeSource.create(biomes);
            var preset = this == NETHER ? MultiNoiseBiomeSourceParameterList.Preset.NETHER
                    : MultiNoiseBiomeSourceParameterList.Preset.OVERWORLD;
            var entries = new MultiNoiseBiomeSourceParameterList(preset, biomes).parameters().values();
            return MultiNoiseBiomeSource.createFromList(new Climate.ParameterList<>(new ArrayList<>(entries)));
        }
    }

    /** Fixed-width big-endian numbers, and UTF-8 strings prefixed by their 32-bit byte length. */
    private static final class Fingerprint {
        private final CRC32C crc = new CRC32C();

        Fingerprint(String schema, Fixture f, ChunkPos chunk, int min, int max, int stride,
                    int points, boolean biome, boolean climate) {
            text(schema);
            text(f.world.name());
            text(f.settingsKey);
            int32((int) (f.seed >>> 32));
            int32((int) f.seed);
            crc.update(f.raw ? 1 : 0);
            int32(chunk.x());
            int32(chunk.z());
            int32(min);
            int32(max);
            int32(stride);
            int32(points);
            int32((biome ? 1 : 0) + (climate ? CLIMATE_CHANNELS.length : 0));
            if (biome) text("biome");
            if (climate) for (String channel : CLIMATE_CHANNELS) text(channel);
        }
        void shortBits(short n) {
            crc.update(n >>> 8);
            crc.update(n);
        }
        void int32(int n) {
            crc.update(n >>> 24);
            crc.update(n >>> 16);
            crc.update(n >>> 8);
            crc.update(n);
        }
        void point(int x, int y, int z) {
            int32(x);
            int32(y);
            int32(z);
        }
        void text(String s) {
            byte[] bytes = s.getBytes(StandardCharsets.UTF_8);
            int32(bytes.length);
            crc.update(bytes, 0, bytes.length);
        }
        long value() { return crc.getValue(); }
    }

    static final class Fixture {
        final SampleUtils utils;
        final Climate.Sampler oracle;
        final BiomeSource oracleSource;
        final PreviewStorage storage = new PreviewStorage(-2048, 2040);
        final WorkManager manager = new WorkManager(null, null) {
            @Override public PreviewStorage previewStorage() { return storage; }
        };
        final PreviewData data;
        final Map<Holder<Biome>, Short> ids = new HashMap<>();
        private final Map<Short, String> biomeKeys = new HashMap<>();
        final World world;
        final String settingsKey;
        final long seed;
        final boolean raw;
        Fixture(World world, long seed, boolean raw) throws Exception { this(world, world.holder(), seed, raw); }
        Fixture(World world, Holder<NoiseGeneratorSettings> holder, long seed, boolean raw) throws Exception {
            this(world, holder, seed, raw, allocate(SampleUtils.class));
        }
        Fixture(World world, Holder<NoiseGeneratorSettings> holder, long seed, boolean raw, SampleUtils utils) throws Exception {
            this.world = world;
            this.seed = seed;
            this.raw = raw;
            this.settingsKey = holder.unwrapKey().orElseThrow().identifier().toString();
            var settings = holder.value();
            var state = state(settings, seed);
            var source = world.source();
            this.utils = utils;
            put(SampleUtils.class, utils, "biomeSource", source);
            put(SampleUtils.class, utils, "chunkGenerator", new NoiseBasedChunkGenerator(source, holder));
            put(SampleUtils.class, utils, "noiseGeneratorSettings", settings);
            put(SampleUtils.class, utils, "randomState", state);
            put(SampleUtils.class, utils, "climateSampler", state.createClimateSampler(SamplerContext.EMPTY_UNCACHED));
            var cfg = WorldPreviewConfig.defaults(); cfg.storeNoiseSamples = raw;
            put(SampleUtils.class, utils, "cfg", cfg);
            oracle = state(settings, seed).createClimateSampler(SamplerContext.EMPTY_UNCACHED);
            oracleSource = world.source();
            var byName = new Object2ShortOpenHashMap<String>();
            lookup.lookupOrThrow(Registries.BIOME).listElements().forEach(h -> {
                int next = ids.size() + 1;
                assertTrue(next <= Short.MAX_VALUE, "fixture biome ID overflow");
                short id = (short) next;
                String key = h.key().identifier().toString();
                assertFalse(byName.containsKey(key), "duplicate biome registry key: " + key);
                assertNull(ids.put(h, id), "duplicate biome holder");
                assertNull(biomeKeys.put(id, key), "duplicate biome short ID");
                byName.put(key, id);
            });
            data = new PreviewData(null, null, byName, new Object2ShortOpenHashMap<>(), List.of(), Map.of());
        }
        CapturingUnit unit(ChunkSampler sampler, ChunkPos pos, int min, int max, int stride) {
            return new CapturingUnit(this, sampler, pos, min, max, stride);
        }
        void process(CapturingUnit unit) { new WorkBatch(List.of(unit), new Object(), data).process(); }
        long verify(CapturingUnit unit, ChunkPos chunk, int min, int max, int stride) {
            assertFalse(unit.wasInterrupted());
            List<WorkResult> results = unit.output;
            assertNotNull(results, "production unit must actually run");
            int layers = layers(min, max, stride), channelCount = raw ? 7 : 1;
            assertEquals(layers * channelCount, results.size());
            var fingerprint = new Fingerprint("work-result-quart-v1", this, chunk, min, max, stride,
                    layers * 16, true, raw);
            var resolver = oracleSource.createResolver(oracle);
            for (int y = min, layer = 0; layer < layers; y += stride, layer++) {
                int first = layer * channelCount, point = 0;
                int qy = QuartPos.fromBlock(y);
                for (int c = 0; c < channelCount; c++) {
                    WorkResult result = results.get(first + c);
                    assertEquals(qy, result.quartY());
                    assertEquals(16, result.results().size());
                }
                WorkResult biomes = results.get(first);
                for (int ix = 0; ix < 4; ix++) for (int iz = 0; iz < 4; iz++, point++) {
                    int x = chunk.getMinBlockX() + ix * 4, z = chunk.getMinBlockZ() + iz * 4;
                    int qx = QuartPos.fromBlock(x), qz = QuartPos.fromBlock(z);
                    var actualBiome = biomes.results().get(point);
                    assertEquals(qx, actualBiome.quartX());
                    assertEquals(qz, actualBiome.quartZ());
                    String actualKey = biomeKeys.get(actualBiome.value());
                    assertNotNull(actualKey, () -> "unmapped actual biome short " + actualBiome.value());
                    String expectedKey = resolver.getNoiseBiome(qx, qy, qz).unwrapKey().orElseThrow().identifier().toString();
                    assertEquals(expectedKey, actualKey, () -> "biome at quart " + qx + "," + qy + "," + qz);
                    fingerprint.point(actualBiome.quartX(), biomes.quartY(), actualBiome.quartZ());
                    fingerprint.text(actualKey);
                    if (raw) {
                        float[] floats = channels(oracle, x, y, z);
                        for (int c = 0; c < CLIMATE_CHANNELS.length; c++) {
                            // All channels have the same verified quart coordinates as the biome point.
                            var actual = results.get(first + c + 1).results().get(point);
                            assertEquals(qx, actual.quartX());
                            assertEquals(qz, actual.quartZ());
                            assertEquals(encode(floats[c], SCALE[c]), actual.value(),
                                    CLIMATE_CHANNELS[c] + " at quart " + qx + "," + qy + "," + qz);
                            fingerprint.shortBits(actual.value());
                        }
                    }
                }
            }
            return fingerprint.value();
        }
    }

    /** Optional diagnostics discover the candidate by name, never by a new-main symbolic reference. */
    private static final class CandidateAccess {
        static final CandidateAccess INSTANCE = discover();
        final ThreadLocal<?> current;
        final Field cached, column, fallback;
        final MethodHandle select, view;
        final boolean available;

        private CandidateAccess(ThreadLocal<?> current, Field cached, Field column, Field fallback,
                                MethodHandle select, MethodHandle view, boolean available) {
            this.current = current; this.cached = cached; this.column = column; this.fallback = fallback;
            this.select = select; this.view = view; this.available = available;
        }

        private static CandidateAccess discover() {
            try {
                ClassLoader loader = SampleUtils.class.getClassLoader();
                Field fallback = accessible(SampleUtils.class, "climateSampler");
                Class<?> table;
                try { table = Class.forName("caeruleusTait.world.preview.backend.worker.ColumnClimate", false, loader); }
                catch (ClassNotFoundException oldMain) { table = null; }
                Class<?> batch;
                try { batch = Class.forName("caeruleusTait.world.preview.backend.worker.BatchClimate", false, loader); }
                catch (ClassNotFoundException oldMain) {
                    if (table != null) throw new AssertionError("candidate main is missing BatchClimate", oldMain);
                    return new CandidateAccess(null, null, null, fallback, null, null, false);
                }
                Field current = accessible(batch, "CURRENT"), cached = accessible(batch, "cached");
                var select = batch.getDeclaredMethod("sampler", SampleUtils.class, BlockPos.class, Climate.Sampler.class);
                select.setAccessible(true);
                Field column = table == null ? null : accessible(batch, "column");
                MethodHandle view = null;
                if (table != null) {
                    var method = table.getDeclaredMethod("sampler"); method.setAccessible(true);
                    view = MethodHandles.lookup().unreflect(method);
                }
                return new CandidateAccess((ThreadLocal<?>) current.get(null), cached, column, fallback,
                        MethodHandles.lookup().unreflect(select), view, table != null);
            } catch (ReflectiveOperationException failed) {
                // Existing candidate APIs must be observable; never relabel a
                // broken/new diagnostic as a successful legacy baseline.
                throw new AssertionError("cannot inspect climate candidate selection", failed);
            }
        }
        private static Field accessible(Class<?> type, String name) throws ReflectiveOperationException {
            Field field = type.getDeclaredField(name); field.setAccessible(true); return field;
        }
        String mode() { return available ? "candidate-main" : "legacy-baseline-no-candidate"; }
    }

    /** Untimed only: observe the production-selected Bound in its live scope, not supports/openColumn. */
    private static final class HitProbeUtils extends SampleUtils {
        private Fixture fixture;
        private ChunkPos chunk;
        private int min, stride, points, calls, candidateHits;
        private Fingerprint rawbits;

        private HitProbeUtils() throws java.io.IOException { super(null, null, null, null, null, null, null); }
        void prepare(Fixture f, ChunkPos chunk, int min, int max, int stride) {
            this.fixture = f;
            this.chunk = chunk;
            this.min = min;
            this.stride = stride;
            points = layers(min, max, stride) * 16;
            calls = candidateHits = 0;
            rawbits = new Fingerprint("selected-block-rawbits-v1", f, chunk, min, max, stride, points, false, true);
        }
        @Override public BiomeResult doSample(BlockPos point) {
            assertTrue(calls < points, "unexpected point in diagnostic pass");
            assertEquals(chunk.getMinBlockX() + (calls % 16) / 4 * 4, point.getX());
            assertEquals(min + (calls / 16) * stride, point.getY());
            assertEquals(chunk.getMinBlockZ() + (calls % 4) * 4, point.getZ());
            BiomeResult result = super.doSample(point);
            // Let production perform its own selection and lookup first. The scope is still active.
            // These additional scalar reads are diagnostic only; they do not touch either biome RTree.
            try {
                CandidateAccess access = CandidateAccess.INSTANCE;
                Climate.Sampler fallback = (Climate.Sampler) access.fallback.get(this);
                Climate.Sampler selected = access.select == null ? fallback
                        : (Climate.Sampler) access.select.invokeExact((SampleUtils) this, point, fallback);
                Object batch = access.current == null ? null : access.current.get();
                Object table = batch == null || access.column == null ? null : access.column.get(batch);
                Climate.Sampler cached = batch == null ? null : (Climate.Sampler) access.cached.get(batch);
                if (table != null) {
                    Climate.Sampler view = (Climate.Sampler) access.view.invoke(table);
                    assertNotNull(cached, "an active column must have a bound scalar sampler");
                    assertSame(view, selected, "active table did not supply the selected sampler");
                    assertNotSame(fallback, selected);
                    assertNotSame(cached, selected);
                    assertNotSame(cached.depth().sampler(), selected.depth().sampler());
                    assertSame(cached.depth().context(), selected.depth().context());
                    candidateHits++;
                } else {
                    assertTrue(selected == fallback || (cached != null && selected == cached),
                            "selection must use one of the scalar fallbacks without a table");
                }
                // Raw uses original block coordinates. The separate normal diagnostic reads the
                // selected density sampler at the resolver's quart origin, even for The End (whose
                // resolver need not read these six channels). Neither diagnostic decodes shorts.
                int x = fixture.raw ? point.getX() : point.getX() & ~3;
                int y = fixture.raw ? point.getY() : point.getY() & ~3;
                int z = fixture.raw ? point.getZ() : point.getZ() & ~3;
                float[] actual = channels(selected, x, y, z);
                float[] expected = channels(fixture.oracle, x, y, z);
                rawbits.point(x, y, z);
                for (int c = 0; c < CLIMATE_CHANNELS.length; c++) {
                    int got = Float.floatToRawIntBits(actual[c]), want = Float.floatToRawIntBits(expected[c]);
                    if (got != want) {
                        fail(CLIMATE_CHANNELS[c] + " rawbits at block " + x + "," + y + "," + z
                                + " expected=0x" + Integer.toHexString(want) + " actual=0x" + Integer.toHexString(got));
                    }
                    rawbits.int32(got);
                }
                calls++;
            } catch (Throwable failed) {
                if (failed instanceof Error error) throw error;
                throw new AssertionError("candidate selection/rawbits probe failed", failed);
            }
            return result;
        }
    }

    private static int layers(int min, int max, int stride) { return (int) (((long) max - min) / stride + 1); }

    private record Proof(int calls, int candidateHits, long rawbitsFingerprint) {}

    private static Proof prove(Fixture f, String phase, ChunkPos chunk, int min, int max, int stride) {
        HitProbeUtils probe = (HitProbeUtils) f.utils;
        probe.prepare(f, chunk, min, max, stride);
        var unit = f.unit(new FullQuartSampler(), chunk, min, max, stride);
        f.process(unit);
        CandidateAccess access = CandidateAccess.INSTANCE;
        int layers = layers(min, max, stride), points = layers * 16;
        boolean expected = access.available && (f.world == World.OVERWORLD || f.world == World.LARGE)
                && (min & 3) == 0 && (stride & 3) == 0 && layers >= 2 && layers <= 49;
        assertEquals(points, probe.calls, "every production point must pass the six-channel rawbits proof");
        assertEquals(expected ? points : 0, probe.candidateHits,
                access.mode() + " expected candidate hits world=" + f.world + " y=" + min + ".." + max);
        long fingerprint = f.verify(unit, chunk, min, max, stride);
        var proof = new Proof(probe.calls, probe.candidateHits, probe.rawbits.value());
        System.out.printf(Locale.ROOT, "CLIMATE-COLUMN-PATH phase=%s mode=%s world=%s raw=%s seed=%d chunk=%d,%d y=%d..%d stride=%d calls=%d candidateHits=%d fallbackCalls=%d rawbitsDiagnostic=%s rawbitsPoints=%d rawbitsCrc32c=%08x fingerprintCrc32c=%08x%n",
                phase, access.mode(), f.world, f.raw, f.seed, chunk.x(), chunk.z(), min, max, stride,
                proof.calls(), proof.candidateHits(), proof.calls() - proof.candidateHits(),
                f.raw ? "raw-block" : "normal-quart-origin", proof.calls(), proof.rawbitsFingerprint(), fingerprint);
        return proof;
    }

    private static Fixture diagnosticFixture(World world, long seed, boolean raw) throws Exception {
        return new Fixture(world, world.holder(), seed, raw, allocate(HitProbeUtils.class));
    }

    static final class CapturingUnit extends FullChunkWorkUnit {
        List<WorkResult> output;
        CapturingUnit(Fixture f, ChunkSampler sampler, ChunkPos chunk, int min, int max, int stride) {
            super(f.manager, sampler, chunk, f.utils, f.data, min, max, stride);
        }
        @Override protected List<WorkResult> doWork() { return output = super.doWork(); }
    }

    @Test void publicUnitsMatchIndependentVanillaAcrossDimensionsSeedsAndNegativeY() throws Exception {
        for (World world : World.values()) for (long seed : new long[]{0, -1, 20261220L}) {
            for (boolean raw : new boolean[]{false, true}) {
                Fixture f = diagnosticFixture(world, seed, raw);
                for (int[] shape : new int[][]{{-2, 3, -64, -48, 8}, {17, -31, -61, -45, 8}, {0, 0, 0, 32, 8}}) {
                    prove(f, "ordinary", new ChunkPos(shape[0], shape[1]), shape[2], shape[3], shape[4]);
                }
            }
        }
    }

    @Test void benchmarkPublicUnitsAgainstOldCompiledMain() throws Exception {
        Assumptions.assumeTrue(Boolean.getBoolean("wp.bench.climateColumn"), "explicit CPU-only old/new public unit A/B");
        int repeats = Integer.getInteger("wp.bench.climateColumn.repeats", 20);
        if (repeats != 20 && repeats != 40) throw new IllegalArgumentException("repeats must be 20 or 40");
        String label = System.getProperty("wp.bench.climateColumn.label", "unspecified");
        CandidateAccess access = CandidateAccess.INSTANCE;
        if ("old".equals(label)) assertFalse(access.available, "old baseline loaded the candidate");
        if ("new".equals(label)) assertTrue(access.available, "new main did not load the candidate");
        var bean = ManagementFactory.getPlatformMXBean(com.sun.management.ThreadMXBean.class);
        boolean allocation = bean != null && bean.isThreadAllocatedMemorySupported();
        if (allocation) bean.setThreadAllocatedMemoryEnabled(true);
        long threadId = Thread.currentThread().threadId();
        long seed = 20261220L;
        ChunkPos chunk = new ChunkPos(-17, 31);
        int min = -64, max = 320, stride = 8;
        for (World world : World.values()) for (boolean raw : new boolean[]{false, true}) {
            Proof pre = prove(diagnosticFixture(world, seed, raw), "pre", chunk, min, max, stride);
            Fixture f = new Fixture(world, seed, raw);
            assertSame(SampleUtils.class, f.utils.getClass(), "timing fixture must not include a probe");
            for (int warm = 0; warm < 8; warm++) {
                var unit = f.unit(new FullQuartSampler(), chunk, min, max, stride);
                f.process(unit);
                long fingerprint = f.verify(unit, chunk, min, max, stride);
                System.out.printf(Locale.ROOT, "CLIMATE-COLUMN-WARMUP label=%s mode=%s world=%s raw=%s run=%d fingerprintCrc32c=%08x%n",
                        label, access.mode(), world, raw, warm, fingerprint);
            }
            long[] times = new long[repeats], bytes = new long[repeats];
            long fingerprint = 0;
            for (int run = 0; run < repeats; run++) {
                var unit = f.unit(new FullQuartSampler(), chunk, min, max, stride);
                var batch = new WorkBatch(List.of(unit), new Object(), f.data);
                long beforeBytes = allocation ? bean.getThreadAllocatedBytes(threadId) : -1;
                long start = System.nanoTime();
                batch.process();
                times[run] = System.nanoTime() - start;
                bytes[run] = allocation ? bean.getThreadAllocatedBytes(threadId) - beforeBytes : -1;
                // Match lookup histories on this fixture after every pass, including warmup.
                fingerprint = f.verify(unit, chunk, min, max, stride);
                System.out.printf(Locale.ROOT, "CLIMATE-COLUMN-SAMPLE label=%s mode=%s world=%s raw=%s run=%d ns=%d bytes=%d fingerprintCrc32c=%08x%n",
                        label, access.mode(), world, raw, run, times[run], bytes[run], fingerprint);
            }
            Proof post = prove(diagnosticFixture(world, seed, raw), "post", chunk, min, max, stride);
            assertEquals(pre.rawbitsFingerprint(), post.rawbitsFingerprint(), "pre/post diagnostic rawbits fingerprint");
            Arrays.sort(times); Arrays.sort(bytes);
            System.out.printf(Locale.ROOT, "CLIMATE-COLUMN-AB label=%s mode=%s world=%s raw=%s points=%d repeats=%d minNs=%d medianNs=%d medianJavaBytes=%d timedScope=WorkBatch.process probeIncluded=false preCandidateHits=%d postCandidateHits=%d lastFingerprintCrc32c=%08x%n",
                    label, access.mode(), world, raw, pre.calls(), repeats, times[0], times[repeats / 2], bytes[repeats / 2],
                    pre.candidateHits(), post.candidateHits(), fingerprint);
        }
    }

    static RandomState state(NoiseGeneratorSettings settings, long seed) {
        return RandomState.createForTesting(lookup.lookupOrThrow(Registries.NOISE), seed, settings);
    }
    static float[] channels(Climate.Sampler s, int x, int y, int z) {
        return new float[]{s.temperature().sampleValue(x, y, z), s.humidity().sampleValue(x, y, z),
                s.continentalness().sampleValue(x, y, z), s.erosion().sampleValue(x, y, z),
                s.depth().sampleValue(x, y, z), s.weirdness().sampleValue(x, y, z)};
    }
    static short encode(float value, double scale) { return (short) Math.clamp((long) (value * scale * Short.MAX_VALUE), -32767L, 32767L); }
    static Object get(Class<?> type, Object target, String name) throws Exception {
        Field f = type.getDeclaredField(name); f.setAccessible(true); return f.get(target);
    }
    static void put(Class<?> type, Object target, String name, Object value) throws Exception {
        Field f = type.getDeclaredField(name); f.setAccessible(true); f.set(target, value);
    }
    static <T> T allocate(Class<T> type) throws Exception {
        Class<?> unsafe = Class.forName("sun.misc.Unsafe");
        Field singleton = unsafe.getDeclaredField("theUnsafe"); singleton.setAccessible(true);
        return type.cast(unsafe.getMethod("allocateInstance", Class.class).invoke(singleton.get(null), type));
    }
}
