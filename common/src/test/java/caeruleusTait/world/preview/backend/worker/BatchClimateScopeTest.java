package caeruleusTait.world.preview.backend.worker;

import com.mojang.serialization.MapCodec;
import caeruleusTait.world.preview.WorldPreviewConfig;
import caeruleusTait.world.preview.backend.WorkManager;
import caeruleusTait.world.preview.backend.color.PreviewData;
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
import net.minecraft.util.Interval;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.biome.*;
import net.minecraft.world.level.levelgen.*;
import net.minecraft.world.level.levelgen.densityfunction.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import org.junit.jupiter.api.parallel.ResourceLock;

import java.io.IOException;
import java.lang.reflect.Field;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Consumer;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Exercises batch-local climate sampling through real work units and storage.
 * Each oracle owns a separate vanilla ParameterList/RTree and uncached state;
 * it consumes every lookup in the same order, including equal-distance ties.
 */
@Execution(ExecutionMode.SAME_THREAD)
@ResourceLock("java.lang.System.properties")
class BatchClimateScopeTest {
    private static HolderLookup.Provider lookup;
    private String oldGpu;
    private static final BlockPos P = new BlockPos(12, 65, -9);
    private static final double[] SCALE = {1, 1, .5, 1, .5, .75};

    @BeforeAll static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        lookup = VanillaRegistries.createWorldLookup();
    }

    @BeforeEach void before() throws Exception {
        oldGpu = System.getProperty(GpuPolicy.PROPERTY);
        System.setProperty(GpuPolicy.PROPERTY, "false");
        assertNull(current().get(), "previous test leaked a scope");
    }

    @AfterEach void after() throws Exception {
        try { assertNull(current().get(), "scope leaked on the test thread"); }
        finally {
            current().remove();
            if (oldGpu == null) System.clearProperty(GpuPolicy.PROPERTY);
            else System.setProperty(GpuPolicy.PROPERTY, oldGpu);
        }
    }

    private enum World {
        OVERWORLD(NoiseGeneratorSettings.OVERWORLD),
        LARGE(NoiseGeneratorSettings.LARGE_BIOMES),
        NETHER(NoiseGeneratorSettings.NETHER);
        final ResourceKey<NoiseGeneratorSettings> key;
        World(ResourceKey<NoiseGeneratorSettings> key) { this.key = key; }
        Holder.Reference<NoiseGeneratorSettings> holder() {
            return lookup.lookupOrThrow(Registries.NOISE_SETTINGS).getOrThrow(key);
        }
        MultiNoiseBiomeSource source() {
            var preset = this == NETHER ? MultiNoiseBiomeSourceParameterList.Preset.NETHER
                    : MultiNoiseBiomeSourceParameterList.Preset.OVERWORLD;
            var entries = new MultiNoiseBiomeSourceParameterList(preset,
                    lookup.lookupOrThrow(Registries.BIOME)).parameters().values();
            return MultiNoiseBiomeSource.createFromList(new Climate.ParameterList<>(new ArrayList<>(entries)));
        }
    }

    private record Fixture(Probe utils, Oracle oracle, PreviewStorage storage,
                           WorkManager manager, PreviewData data) {
        LayerChunkWorkUnit layer(int chunk, int y) {
            return new LayerChunkWorkUnit(manager, new FullQuartSampler(), new ChunkPos(chunk, -1), utils, data, y);
        }
        FullChunkWorkUnit full(int chunk) {
            // Non-aligned original Y must survive the entire real full-unit path.
            return new FullChunkWorkUnit(manager, new FullQuartSampler(), new ChunkPos(chunk, -1),
                    utils, data, -61, -45, 8);
        }
        WorkBatch batch(WorkUnit... units) { return new WorkBatch(List.of(units), new Object(), data); }
    }

    private static Fixture fixture(World world, long seed, boolean raw) throws Exception {
        return fixture(world, world.holder(), seed, raw, false);
    }

    private static Fixture fixture(World world, Holder<NoiseGeneratorSettings> holder,
                                   long seed, boolean raw, boolean wrapped) throws Exception {
        NoiseGeneratorSettings settings = holder.value();
        BiomeSource source = world.source();
        if (wrapped) source = new WrappedSource(source);
        RandomState state = state(settings, seed);
        Probe u = allocate(Probe.class);
        put(SampleUtils.class, u, "biomeSource", source);
        put(SampleUtils.class, u, "chunkGenerator", new NoiseBasedChunkGenerator(source, holder));
        put(SampleUtils.class, u, "noiseGeneratorSettings", settings);
        put(SampleUtils.class, u, "randomState", state);
        put(SampleUtils.class, u, "climateSampler", state.createClimateSampler(SamplerContext.EMPTY_UNCACHED));
        var cfg = WorldPreviewConfig.defaults();
        cfg.storeNoiseSamples = raw;
        put(SampleUtils.class, u, "cfg", cfg);
        var oracle = new Oracle(world.source(), state(settings, seed).createClimateSampler(SamplerContext.EMPTY_UNCACHED), raw);
        u.oracle = oracle;
        u.samplers = new ArrayList<>();
        u.expectCached = world != World.NETHER && !wrapped;
        var storage = new PreviewStorage(-64, 320);
        var manager = new WorkManager(null, null) {
            @Override public PreviewStorage previewStorage() { return storage; }
        };
        var ids = new Object2ShortOpenHashMap<String>();
        lookup.lookupOrThrow(Registries.BIOME).listElements().forEach(h ->
                ids.put(h.key().identifier().toString(), (short) 1));
        var data = new PreviewData(null, null, ids, new Object2ShortOpenHashMap<>(), List.of(), Map.of());
        return new Fixture(u, oracle, storage, manager, data);
    }

    private static RandomState state(NoiseGeneratorSettings settings, long seed) {
        return RandomState.create(lookup.lookupOrThrow(Registries.NOISE), seed, settings);
    }

    /** Observes selection at the real consumer boundary, never replaces sampling. */
    private static final class Probe extends SampleUtils {
        Oracle oracle;
        List<Climate.Sampler> samplers;
        Consumer<BlockPos> hook;
        ThreadLocal<Oracle> threadOracle;
        ThreadLocal<List<Climate.Sampler>> threadSamplers;
        boolean expectCached;
        int calls;
        private Probe() throws IOException { super(null, null, null, null, null, null, null); }
        @Override public BiomeResult doSample(BlockPos pos) {
            Climate.Sampler selected = BatchClimate.sampler(this, pos, fallback(this));
            if (expectCached) assertNotSame(fallback(this), selected, "real batch failed to enable cache");
            else assertSame(fallback(this), selected, "unsupported/out-of-scope call acquired a cache");
            (threadSamplers == null ? samplers : threadSamplers.get()).add(selected);
            BiomeResult actual = super.doSample(pos);
            (threadOracle == null ? oracle : threadOracle.get()).verify(pos, actual);
            if (threadOracle == null) calls++;
            if (hook != null) hook.accept(pos);
            return actual;
        }
    }

    /** Vanilla resolver oracle, including quart-flooring; no direct-target clone. */
    private record Oracle(BiomeSource source, Climate.Sampler sampler, boolean raw) {
        void verify(BlockPos pos, SampleUtils.BiomeResult actual) {
            var expected = source.createResolver(sampler).getNoiseBiome(
                    QuartPos.fromBlock(pos.getX()), QuartPos.fromBlock(pos.getY()), QuartPos.fromBlock(pos.getZ()));
            assertSame(expected, actual.biome(), "independent resolver at " + pos);
            if (!raw) { assertNull(actual.noiseResult()); return; }
            float[] values = channels(sampler, pos);
            assertNotNull(actual.noiseResult());
            assertEquals(6, actual.noiseResult().length);
            for (int i = 0; i < 6; i++) {
                // Specification-level encoding, not a second doSample implementation.
                long quantized = (long) (values[i] * SCALE[i] * Short.MAX_VALUE);
                short encoded = (short) Math.clamp(quantized, -32767L, 32767L);
                assertEquals(encoded, actual.noiseResult()[i], "raw original XYZ " + pos + " channel=" + i);
            }
        }
    }

    @Test void realLayerAndFullBatchesEnableOnlyOverworldAndLargeBiomes() throws Exception {
        for (World world : World.values()) for (boolean raw : new boolean[]{false, true}) {
            for (boolean full : new boolean[]{false, true}) {
                Fixture f = fixture(world, 20261217L, raw);
                WorkUnit a = full ? f.full(-2) : f.layer(-2, 65);
                WorkUnit b = full ? f.full(1) : f.layer(1, -1);
                WorkBatch batch = f.batch(a, b);
                batch.process();
                assertEquals(full ? 96 : 32, f.utils.calls, "must actually execute all production samples");
                assertTrue(a.isCompleted()); assertTrue(b.isCompleted());
                assertTrue(batch.isFinished()); assertEquals(1, f.storage.writeCounter());
                Climate.Sampler first = f.utils.samplers.getFirst();
                f.utils.samplers.forEach(s -> assertSame(first, s, "one sampler across both real units"));
                assertNull(current().get());
                assertSame(fallback(f.utils), selected(f.utils, P));
                if (world != World.NETHER) {
                    assertNotSame(SamplerContext.EMPTY_UNCACHED, first.depth().context());
                    assertNotNull(get(SamplerContext.class, first.depth().context(), "cacheCells"),
                            "fresh sampler identity alone does not prove caches were enabled");
                }
            }
        }
    }

    @Test void normalFullColumnsDoNotPackOrProbeGpuWhenTheBatchHasACachedSampler() throws Exception {
        System.setProperty(GpuPolicy.PROPERTY, "true");
        for (World world : new World[]{World.OVERWORLD, World.LARGE}) {
            for (int maxY : new int[]{312, 320}) {
                Fixture f = fixture(world, 42, true);
                var unit = new FullChunkWorkUnit(f.manager, new FullQuartSampler(), new ChunkPos(0, 0),
                        f.utils, f.data, -64, maxY, 8);
                f.batch(unit).process();
                assertEquals(16 * ((maxY + 64) / 8 + 1), f.utils.calls);
                assertTrue(unit.isCompleted());
                assertEquals(1, f.storage.writeCounter());
                assertEquals(false, get(SampleUtils.class, f.utils, "gpuHeightScanTried"));
                assertNull(current().get());
            }
        }
    }

    @Test void wrappedSourcesUnknownGraphsAndAdmissionMismatchesFallBack() throws Exception {
        Fixture wrapped = fixture(World.OVERWORLD, World.OVERWORLD.holder(), 42, true, true);
        var unit = wrapped.layer(0, 65);
        wrapped.batch(unit).process();
        assertEquals(16, wrapped.utils.calls); assertTrue(unit.isCompleted());
        assertTrue(((WrappedSource) source(wrapped.utils)).resolverCalls > 0, "wrapper must not be bypassed");
        assertNull(wrapped.utils.openBatchClimate());

        var gradient = DensityFunctions.cache(DensityFunctions.yClampedGradient(-8192, 8192, -1, 1));
        for (DensityFunction graph : List.of(new Unknown(gradient),
                DensityFunctions.cache(new Unknown(gradient)), DensityFunctions.interpolated(gradient, 4, 8),
                new net.minecraft.world.level.levelgen.densityfunction.op.SliceFunction(Direction.Axis.Y, 4096, gradient),
                DensityFunctions.constant(.25f))) {
            var holder = namedSettings(withGraph(graph));
            Fixture f = fixture(World.OVERWORLD, holder, 42, true, false);
            f.utils.expectCached = false;
            assertFalse(BatchClimate.supports(holder.value().noiseRouter()));
            assertFalse(BatchClimate.supports(source(f.utils), generator(f.utils), holder.value()));
            assertNull(f.utils.openBatchClimate(), "preset name alone must not enable unknown/unsafe/no-cache graph");
            var layer = f.layer(0, 65);
            f.batch(layer).process();
            assertEquals(16, f.utils.calls); assertTrue(layer.isCompleted());
            assertNull(current().get());
        }
        Fixture f = fixture(World.OVERWORLD, 42, false);
        BiomeSource s = source(f.utils);
        assertTrue(BatchClimate.supports(s, generator(f.utils), World.OVERWORLD.holder().value()));
        assertFalse(BatchClimate.supports(World.OVERWORLD.source(), generator(f.utils), World.OVERWORLD.holder().value()));
        assertFalse(BatchClimate.supports(s, generator(f.utils), World.LARGE.holder().value()));
        assertFalse(BatchClimate.supports(s, new NoiseBasedChunkGenerator(s, Holder.direct(World.OVERWORLD.holder().value())),
                World.OVERWORLD.holder().value()), "unkeyed settings must not masquerade as a preset");
        assertFalse(BatchClimate.supports(null, generator(f.utils), World.OVERWORLD.holder().value()));
        assertFalse(BatchClimate.supports(s, null, World.OVERWORLD.holder().value()));
        assertFalse(BatchClimate.supports(s, generator(f.utils), null));
    }

    @Test void packingBoundariesAndRealAliasesNeverPoisonTheCachedPoint() throws Exception {
        for (BlockPos safe : List.of(new BlockPos(-33554432, -2048, -33554432),
                new BlockPos(33554431, 2047, 33554431), BlockPos.ZERO)) {
            assertTrue(BatchClimate.packable(safe)); assertEquals(safe, BlockPos.of(safe.asLong()));
        }
        var unsafe = List.of(new BlockPos(33554432, 0, 0), new BlockPos(-33554433, 0, 0),
                new BlockPos(0, 2048, 0), new BlockPos(0, -2049, 0),
                new BlockPos(0, 0, 33554432), new BlockPos(0, 0, -33554433),
                new BlockPos(Integer.MAX_VALUE, 0, Integer.MIN_VALUE));
        for (BlockPos p : unsafe) assertFalse(BatchClimate.packable(p), p.toString());
        var graph = DensityFunctions.cache(DensityFunctions.yClampedGradient(-8192, 8192, -.75f, .75f)
                .add(DensityFunctions.gradient(net.minecraft.core.Direction.Axis.X,
                        TilingMode.CLAMP_TO_EDGE,
                        -100000000, 100000000, -.125f, .125f))
                .add(DensityFunctions.gradient(net.minecraft.core.Direction.Axis.Z,
                        TilingMode.CLAMP_TO_EDGE,
                        -100000000, 100000000, -.125f, .125f)));
        for (boolean raw : new boolean[]{false, true}) {
            Fixture f = fixture(World.OVERWORLD, namedSettings(withGraph(graph)), 42, raw, false);
            try (BatchClimate scope = f.utils.openBatchClimate()) {
                assertNotNull(scope);
                // An out-of-range first use must not even allocate the mutable context.
                assertSame(fallback(f.utils), selected(f.utils, unsafe.getFirst()));
                assertNull(get(BatchClimate.class, scope, "cached"));
                Climate.Sampler cached = selected(f.utils, BlockPos.ZERO);
                for (BlockPos p : unsafe) assertSame(fallback(f.utils), selected(f.utils, p));
                for (BlockPos alias : List.of(new BlockPos(67108864, 0, 0), new BlockPos(0, 4096, 0),
                        new BlockPos(0, 0, 67108864), new BlockPos(-67108864, 0, 0), new BlockPos(0, -4096, 0))) {
                    assertNotEquals(BlockPos.ZERO, alias);
                    assertEquals(BlockPos.ZERO.asLong(), alias.asLong(), "must be an ACTUAL packed-key alias");
                    assertNotEquals(Float.floatToRawIntBits(f.oracle.sampler.depth().sampleValue(0, 0, 0)),
                            Float.floatToRawIntBits(f.oracle.sampler.depth().sampleValue(alias.getX(), alias.getY(), alias.getZ())),
                            "alias fixture must distinguish the true density values");
                    for (BlockPos p : List.of(alias, BlockPos.ZERO, alias, BlockPos.ZERO)) {
                        f.utils.expectCached = BatchClimate.packable(p);
                        f.utils.doSample(p);
                        assertSame(f.utils.expectCached ? cached : fallback(f.utils), selected(f.utils, p));
                    }
                }
            }
            assertNull(current().get());
        }
    }

    @Test void rawYAndOffLatticeCoordinatesMatchIndependentVanillaStreams() throws Exception {
        var settings = namedSettings(withGraph(DensityFunctions.cache(
                DensityFunctions.yClampedGradient(-8192, 8192, -1, 1))));
        for (World world : new World[]{World.OVERWORLD, World.LARGE}) for (boolean raw : new boolean[]{false, true}) {
            for (Holder<NoiseGeneratorSettings> holder : List.of(world.holder(), settings)) {
                Fixture f = fixture(world, holder, -1, raw, false);
                f.utils.expectCached = false;
                f.utils.doSample(P); // exercise the real out-of-scope fallback as well
                try (var scope = f.utils.openBatchClimate()) {
                    assertNotNull(scope); f.utils.expectCached = true;
                    for (int pass = 0; pass < 2; pass++) for (BlockPos p : List.of(
                            new BlockPos(0, 64, 0), new BlockPos(0, 65, 0), new BlockPos(0, -1, 0),
                            new BlockPos(1, -61, 2), new BlockPos(-1, -1, -1), new BlockPos(7, 65, -9))) {
                        f.utils.doSample(p);
                        Climate.Sampler selected = selected(f.utils, p);
                        assertBits(f.oracle.sampler, selected, p);
                        assertBits(f.oracle.sampler, selected, new BlockPos((p.getX() >> 2) << 2,
                                (p.getY() >> 2) << 2, (p.getZ() >> 2) << 2));
                    }
                    if (raw && holder == settings) {
                        short[] a = f.utils.doSample(new BlockPos(0, 64, 0)).noiseResult();
                        short[] b = f.utils.doSample(new BlockPos(0, 65, 0)).noiseResult();
                        assertFalse(Arrays.equals(a, b), "raw Y must NOT be quart-rounded or forced to zero");
                    }
                }
            }
        }
    }

    @Test void failedBindingKeepsTheExistingSamplerForThisBatchAndRetriesInTheNext() throws Exception {
        Fixture f = fixture(World.OVERWORLD, 42, true);
        // Only the optional binding is broken; the world's existing sampler is valid.
        RandomState unbound = allocate(RandomState.class);
        assertThrows(RuntimeException.class,
                () -> unbound.createClimateSampler(SamplerContext.builder().enableCaches().build()));
        f.utils.expectCached = false;
        try (var scope = new BatchClimate(f.utils, unbound)) {
            f.utils.doSample(P);
            assertSame(fallback(f.utils), get(BatchClimate.class, scope, "cached"));
            f.utils.doSample(BlockPos.ZERO);
            assertSame(fallback(f.utils), selected(f.utils, BlockPos.ZERO));
        }
        assertNull(current().get());
        f.utils.expectCached = true;
        WorkUnit next = f.layer(0, 64);
        f.batch(next).process();
        assertTrue(next.isCompleted());
        assertEquals(18, f.utils.calls);
        assertNull(current().get());
    }

    @Test void lazyNestedScopesRestoreTheExactOwnerAndNeverShareMutableContexts() throws Exception {
        Fixture a = fixture(World.OVERWORLD, 0, true), b = fixture(World.LARGE, -1, true);
        assertSame(fallback(a.utils), selected(a.utils, P));
        Climate.Sampler outerSampler;
        try (var outer = a.utils.openBatchClimate()) {
            assertNotNull(outer); assertSame(outer, current().get());
            assertNull(get(BatchClimate.class, outer, "cached"));
            assertSame(fallback(b.utils), selected(b.utils, P));
            assertNull(get(BatchClimate.class, outer, "cached"), "wrong owner must not initialize cache");
            outerSampler = selected(a.utils, P);
            a.utils.doSample(P);
            try (var inner = a.utils.openBatchClimate()) {
                assertNotSame(outerSampler, selected(a.utils, P), "same-owner nested scopes still own different contexts");
                a.utils.doSample(P);
            }
            assertSame(outer, current().get()); assertSame(outerSampler, selected(a.utils, P));
            try (var inner = b.utils.openBatchClimate()) {
                assertNotNull(inner); assertNotSame(outerSampler, selected(b.utils, P));
                assertSame(fallback(a.utils), selected(a.utils, P), "do not search/reuse a hidden outer scope");
                a.utils.expectCached = false; a.utils.doSample(P);
                b.utils.doSample(P);
            }
            a.utils.expectCached = true; a.utils.doSample(P);
            assertSame(outerSampler, selected(a.utils, P));
            RuntimeException sentinel = new RuntimeException("nested exit");
            assertSame(sentinel, assertThrows(RuntimeException.class, () -> {
                try (var inner = b.utils.openBatchClimate()) { throw sentinel; }
            }));
            assertSame(outer, current().get());
        }
        assertNull(current().get());
        try (var next = a.utils.openBatchClimate()) {
            assertNotNull(next); assertNotSame(outerSampler, selected(a.utils, P), "next batch must start fresh");
        }
    }

    @Test void nestedRealBatchRestoresAnOuterScopeFromAnotherInstance() throws Exception {
        Fixture outer = fixture(World.OVERWORLD, 0, true), inner = fixture(World.LARGE, -1, true);
        try (var scope = outer.utils.openBatchClimate()) {
            assertNotNull(scope);
            Climate.Sampler saved = selected(outer.utils, P);
            outer.utils.doSample(P);
            inner.utils.hook = p -> {
                assertSame(fallback(outer.utils), selected(outer.utils, p));
                assertNotSame(saved, selected(inner.utils, p));
            };
            var unit = inner.layer(0, 65); inner.batch(unit).process();
            assertTrue(unit.isCompleted()); assertEquals(16, inner.utils.calls);
            assertSame(scope, current().get()); assertSame(saved, selected(outer.utils, P));
            outer.utils.doSample(P);
        }
        assertNull(current().get());
    }

    @Test void realBatchGatesEmptyCanceledAndNonBiomeFirstUnits() throws Exception {
        Fixture f = fixture(World.OVERWORLD, 42, false);
        WorkBatch empty = f.batch(); empty.process(); assertTrue(empty.isFinished());
        WorkBatch canceled = f.batch(f.layer(0, 0)); canceled.cancel(); canceled.process();
        assertTrue(canceled.isFinished()); assertEquals(0, f.utils.calls);
        // Current production gate inspects ONLY the first unit: document this
        // conservative fallback rather than inventing a per-unit auto-scope.
        WorkUnit first = new WorkUnit(f.manager, f.utils, new ChunkPos(2, -1), f.data, 0) {
            @Override public long flags() { return PreviewStorage.FLAG_HEIGHT; }
            @Override protected List<WorkResult> doWork() {
                assertNull(uncheckedCurrent()); return List.of();
            }
        };
        f.utils.expectCached = false;
        var layer = f.layer(0, 0);
        f.batch(first, layer).process();
        assertEquals(16, f.utils.calls); assertTrue(layer.isCompleted());
    }

    @Test void realBatchExceptionIsolationAndErrorExitCloseTheScope() throws Exception {
        Fixture f = fixture(World.OVERWORLD, 42, true);
        f.utils.hook = p -> { if (f.utils.calls == 1) throw new IllegalStateException("expected unit failure"); };
        var failed = f.layer(0, 65); var next = f.layer(1, 65);
        WorkBatch batch = f.batch(failed, next);
        batch.process();
        assertTrue(batch.isFinished()); assertFalse(failed.isCompleted()); assertTrue(next.isCompleted());
        assertEquals(17, f.utils.calls); assertNull(current().get());
        Climate.Sampler prior = f.utils.samplers.getFirst();
        f.utils.samplers.forEach(s -> assertSame(prior, s));
        Error sentinel = new AssertionError("expected fatal unit exit");
        f.utils.hook = p -> { throw sentinel; };
        WorkBatch fatal = f.batch(f.layer(3, 65));
        assertSame(sentinel, assertThrows(Error.class, fatal::process));
        assertTrue(fatal.isFinished()); assertNull(current().get());
        assertNotSame(prior, f.utils.samplers.getLast());
        assertSame(fallback(f.utils), selected(f.utils, P));
    }

    @Test void concurrentRealBatchesOnOneOwnerUseIndependentWorkerLocalContexts() throws Exception {
        Fixture f = fixture(World.OVERWORLD, 42, true);
        // Same owner/source/RandomState, separate independent lookup history per
        // worker. Probe still calls the real SampleUtils.doSample on EVERY visit.
        Probe shared = f.utils;
        shared.threadOracle = new ThreadLocal<>();
        shared.threadSamplers = new ThreadLocal<>();
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CyclicBarrier barrier = new CyclicBarrier(2);
        try {
            List<Future<Climate.Sampler>> runs = new ArrayList<>();
            for (int worker = 0; worker < 2; worker++) {
                int id = worker;
                runs.add(pool.submit(() -> {
                    Fixture local = fixture(World.OVERWORLD, 42, true);
                    List<Climate.Sampler> seen = new ArrayList<>();
                    shared.threadOracle.set(local.oracle); shared.threadSamplers.set(seen);
                    try {
                        var sampler = new FullQuartSampler() {
                            @Override public List<BlockPos> blocksForChunk(ChunkPos chunk, int y) {
                                assertNotNull(uncheckedCurrent());
                                try { barrier.await(15, TimeUnit.SECONDS); }
                                catch (Exception e) { throw new AssertionError(e); }
                                return super.blocksForChunk(chunk, y);
                            }
                        };
                        var unit = new LayerChunkWorkUnit(local.manager, sampler, new ChunkPos(id, -1), shared, local.data, 65);
                        WorkBatch batch = local.batch(unit); batch.process();
                        assertTrue(batch.isFinished()); assertTrue(unit.isCompleted()); assertEquals(16, seen.size());
                        seen.forEach(s -> assertSame(seen.getFirst(), s));
                        assertNull(current().get(), "worker thread must be clean after process");
                        assertSame(fallback(shared), selected(shared, P));
                        return seen.getFirst();
                    } finally {
                        shared.threadOracle.remove(); shared.threadSamplers.remove();
                    }
                }));
            }
            Climate.Sampler a = runs.get(0).get(30, TimeUnit.SECONDS), b = runs.get(1).get(30, TimeUnit.SECONDS);
            assertNotSame(a, b); assertNotSame(a.depth().context(), b.depth().context());
            assertNull(current().get(), "worker scope must never appear on submitting thread");
        } finally {
            pool.shutdownNow(); assertTrue(pool.awaitTermination(20, TimeUnit.SECONDS));
        }
    }

    @Test void crossThreadCancelClosesOnTheWorkerAndItsNextTaskStartsClean() throws Exception {
        Fixture f = fixture(World.OVERWORLD, 42, true);
        CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
        f.utils.hook = p -> {
            if (f.utils.calls != 1) return;
            assertNotNull(uncheckedCurrent()); entered.countDown();
            try { assertTrue(release.await(15, TimeUnit.SECONDS)); }
            catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new AssertionError(e); }
        };
        var active = f.full(0); var queued = f.layer(1, 65);
        WorkBatch batch = f.batch(active, queued);
        ExecutorService worker = Executors.newSingleThreadExecutor();
        Future<?> running = worker.submit(() -> {
            batch.process();
            assertNull(uncheckedCurrent(), "cancel cleanup must occur on the worker, not cancel caller");
            assertSame(fallback(f.utils), selected(f.utils, P));
        });
        try {
            assertTrue(entered.await(15, TimeUnit.SECONDS)); assertNull(current().get());
            batch.cancel(); release.countDown(); running.get(30, TimeUnit.SECONDS);
            assertEquals(1, f.utils.calls); assertTrue(active.wasInterrupted());
            assertFalse(active.isCompleted()); assertFalse(queued.isCompleted()); assertTrue(batch.isFinished());
            Climate.Sampler canceledSampler = f.utils.samplers.getFirst();
            worker.submit(() -> {
                assertNull(uncheckedCurrent()); f.utils.hook = null;
                var next = f.layer(3, 65); f.batch(next).process();
                assertTrue(next.isCompleted()); assertNull(uncheckedCurrent());
                assertNotSame(canceledSampler, f.utils.samplers.getLast());
            }).get(30, TimeUnit.SECONDS);
        } finally {
            release.countDown(); running.cancel(true); worker.shutdownNow();
            assertTrue(worker.awaitTermination(20, TimeUnit.SECONDS));
        }
    }

    private static final class WrappedSource extends BiomeSource {
        private final BiomeSource delegate;
        int resolverCalls;
        WrappedSource(BiomeSource delegate) { this.delegate = delegate; }
        @Override protected MapCodec<? extends BiomeSource> codec() { return MapCodec.unit(this); }
        @Override protected Stream<Holder<Biome>> collectPossibleBiomes() { return delegate.possibleBiomes().stream(); }
        @Override public BiomeResolver createResolver(Climate.Sampler sampler) {
            resolverCalls++; return delegate.createResolver(sampler);
        }
    }

    /** Executable custom node: fallback must work, not merely reject a mock. */
    private record Unknown(DensityFunction input) implements DensityFunction {
        @Override public DensitySampler compileSampler(CompileContext context) { return input.compileSampler(context); }
        @Override public DensityFunction rewriteChildren(DfRewriteRule rule) {
            var child = rule.rewrite(input); return child == input ? this : new Unknown(child);
        }
        @Override public Interval range() { return input.range(); }
        @Override public int domainAxes() { return input.domainAxes(); }
        @Override public MapCodec<? extends DensityFunction> codec() { return MapCodec.unit(this); }
    }

    private static NoiseGeneratorSettings withGraph(DensityFunction graph) {
        var s = World.OVERWORLD.holder().value(); var r = s.noiseRouter();
        return new NoiseGeneratorSettings(s.noiseSettings(), s.defaultBlock(), s.defaultFluid(),
                new NoiseRouter(graph, graph, graph, graph, graph, graph, r.chunkSurfaceLevel(), r.finalDensity()),
                s.materialRule(), s.spawnTarget(), s.seaLevel(), s.disableMobGeneration(), s.aquifers(),
                s.useLegacyRandomSource(), s.debugFunctions());
    }

    /** Keyed replacement preset without mutating vanilla's registry or holders. */
    private static Holder.Reference<NoiseGeneratorSettings> namedSettings(NoiseGeneratorSettings settings) throws Exception {
        var holder = Holder.Reference.createStandAlone(new HolderOwner<NoiseGeneratorSettings>() {}, NoiseGeneratorSettings.OVERWORLD);
        var bind = Holder.Reference.class.getDeclaredMethod("bindValue", Object.class);
        bind.setAccessible(true); bind.invoke(holder, settings); return holder;
    }

    private static float[] channels(Climate.Sampler s, BlockPos p) {
        int x = p.getX(), y = p.getY(), z = p.getZ();
        return new float[]{s.temperature().sampleValue(x, y, z), s.humidity().sampleValue(x, y, z),
                s.continentalness().sampleValue(x, y, z), s.erosion().sampleValue(x, y, z),
                s.depth().sampleValue(x, y, z), s.weirdness().sampleValue(x, y, z)};
    }
    private static void assertBits(Climate.Sampler a, Climate.Sampler b, BlockPos p) {
        float[] expected = channels(a, p), actual = channels(b, p);
        for (int i = 0; i < 6; i++) assertEquals(Float.floatToRawIntBits(expected[i]),
                Float.floatToRawIntBits(actual[i]), "float bits " + p + " channel=" + i);
    }
    private static Climate.Sampler selected(SampleUtils u, BlockPos p) {
        return BatchClimate.sampler(u, p, fallback(u));
    }
    private static Climate.Sampler fallback(SampleUtils u) { return (Climate.Sampler) get(SampleUtils.class, u, "climateSampler"); }
    private static BiomeSource source(SampleUtils u) { return (BiomeSource) get(SampleUtils.class, u, "biomeSource"); }
    private static NoiseBasedChunkGenerator generator(SampleUtils u) {
        return (NoiseBasedChunkGenerator) get(SampleUtils.class, u, "chunkGenerator");
    }
    @SuppressWarnings("unchecked") private static ThreadLocal<BatchClimate> current() throws Exception {
        Field field = BatchClimate.class.getDeclaredField("CURRENT"); field.setAccessible(true);
        return (ThreadLocal<BatchClimate>) field.get(null);
    }
    private static BatchClimate uncheckedCurrent() {
        try { return current().get(); } catch (Exception e) { throw new AssertionError(e); }
    }
    private static Object get(Class<?> type, Object target, String name) {
        try { Field f = type.getDeclaredField(name); f.setAccessible(true); return f.get(target); }
        catch (ReflectiveOperationException e) { throw new AssertionError(e); }
    }
    private static void put(Class<?> type, Object target, String name, Object value) throws Exception {
        Field f = type.getDeclaredField(name); f.setAccessible(true); f.set(target, value);
    }
    private static <T> T allocate(Class<T> type) throws Exception {
        Class<?> unsafe = Class.forName("sun.misc.Unsafe");
        Field singleton = unsafe.getDeclaredField("theUnsafe"); singleton.setAccessible(true);
        return type.cast(unsafe.getMethod("allocateInstance", Class.class).invoke(singleton.get(null), type));
    }
}
