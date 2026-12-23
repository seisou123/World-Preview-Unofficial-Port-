package caeruleusTait.world.preview.backend.worker;

import caeruleusTait.world.preview.backend.sampler.FullQuartSampler;
import caeruleusTait.world.preview.backend.sampler.QuarterQuartSampler;
import caeruleusTait.world.preview.backend.storage.PreviewStorage;
import caeruleusTait.world.preview.backend.worker.gpu.GpuPolicy;
import com.mojang.serialization.MapCodec;
import net.minecraft.SharedConstants;
import net.minecraft.core.*;
import net.minecraft.data.registries.VanillaRegistries;
import net.minecraft.server.Bootstrap;
import net.minecraft.util.Interval;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.biome.*;
import net.minecraft.world.level.levelgen.*;
import net.minecraft.world.level.levelgen.densityfunction.*;
import net.minecraft.world.level.levelgen.densityfunction.generator.GradientFunction;
import net.minecraft.world.level.levelgen.densityfunction.op.BinaryFunction;
import net.minecraft.world.level.levelgen.densityfunction.op.SliceFunction;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.parallel.ResourceLock;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

import static caeruleusTait.world.preview.backend.worker.ClimateColumnPublicApiTest.*;
import static org.junit.jupiter.api.Assertions.*;

/** Exact float-table fixtures plus production Full/WorkBatch lifecycle and publication regressions. */
@ResourceLock("java.lang.System.properties")
class ColumnClimateTest {
    private String oldGpu;

    @BeforeAll static void bootstrap() {
        SharedConstants.tryDetectVersion(); Bootstrap.bootStrap();
        ClimateColumnPublicApiTest.lookup = VanillaRegistries.createWorldLookup();
    }
    @BeforeEach void before() {
        oldGpu = System.getProperty(GpuPolicy.PROPERTY);
        System.setProperty(GpuPolicy.PROPERTY, "false");
    }
    @AfterEach void after() {
        if (oldGpu == null) System.clearProperty(GpuPolicy.PROPERTY);
        else System.setProperty(GpuPolicy.PROPERTY, oldGpu);
    }

    @Test void vanillaCompilationProvesFivePlanesAndFixedYDepthOffsetCache() throws Exception {
        for (World world : World.values()) {
            Fixture f = new Fixture(world, 42, true);
            try (BatchClimate batch = f.utils.openBatchClimate()) {
                if (world != World.OVERWORLD && world != World.LARGE) { assertNull(batch); continue; }
                assertNotNull(batch);
                Climate.Sampler scalar = selected(f, new BlockPos(0, -64, 0));
                var router = f.utils.noiseGeneratorSettings().noiseRouter();
                var state = f.utils.randomState();
                var compiled = assertInstanceOf(BinaryFunction.AddSampler.class, scalar.depth().sampler());
                var depth = assertInstanceOf(DensityFunctions.HolderHolder.class, router.depth());
                var graph = assertInstanceOf(BinaryFunction.class, depth.function().value());
                var gradient = assertInstanceOf(GradientFunction.class, graph.left());
                assertEquals(Direction.Axis.Y, gradient.axis());
                assertEquals(state.getSampler(gradient), compiled.left(), "26.3 leaves the vanilla Y gradient unsliced");
                var offset = assertInstanceOf(SliceFunction.YSampler.class, compiled.right());
                assertEquals(0, offset.y());
                assertInstanceOf(CachingDensitySampler.class, offset.input());
                assertTrue(ColumnClimate.supports(router, state, scalar),
                        "real compiler shape must be admitted, not silently fall back");
                assertFalse(ColumnClimate.supports(router, state, state.createClimateSampler(SamplerContext.EMPTY_UNCACHED)),
                        "an uncached context must never stand in for an enabled batch context");
                assertFalse(ColumnClimate.supports(router, state(world.holder().value(), 43), scalar),
                        "the declared graph must belong to the bound sampler's RandomState");
            }
        }
    }

    @Test void candidateMatchesEveryFloatBitShortAndBiomeWithoutReorderingLookups() throws Exception {
        for (World world : new World[]{World.OVERWORLD, World.LARGE}) for (long seed : new long[]{0, -1, 20261220L}) {
            for (boolean raw : new boolean[]{false, true}) {
                Fixture f = new Fixture(world, seed, raw);
                // A persistent independent source/oracle consumes every pass in identical Y/X/Z order.
                for (int[] shape : new int[][]{{-2, 3, -64, 320, 8}, {17, -31, -128, -96, 4},
                        {0, 0, 0, 32, 16}, {1_999_999, -1_999_999, -2048, -2000, 8}}) {
                    ChunkPos chunk = new ChunkPos(shape[0], shape[1]);
                    try (BatchClimate batch = f.utils.openBatchClimate()) {
                        Climate.Sampler original = selected(f, new BlockPos(chunk.getMinBlockX(), shape[2], chunk.getMinBlockZ()));
                        Climate.Sampler escaped;
                        try (var scope = BatchClimate.openColumn(f.utils, new FullQuartSampler(), chunk,
                                shape[2], shape[3], shape[4], () -> false)) {
                            assertNotNull(scope);
                            escaped = selected(f, new BlockPos(chunk.getMinBlockX(), shape[2], chunk.getMinBlockZ()));
                            assertNotSame(original, escaped);
                            for (int y = shape[2]; y <= shape[3]; y += shape[4]) {
                                for (int ix = 0; ix < 4; ix++) for (int iz = 0; iz < 4; iz++) {
                                    BlockPos point = new BlockPos(chunk.getMinBlockX() + ix * 4, y, chunk.getMinBlockZ() + iz * 4);
                                    assertBits(f.oracle, escaped, point);
                                    var expected = f.oracleSource.createResolver(f.oracle).getNoiseBiome(
                                            point.getX() >> 2, point.getY() >> 2, point.getZ() >> 2);
                                    var actual = f.utils.doSample(point);
                                    assertSame(expected, actual.biome(), "independent RTree lookup order at " + point);
                                    if (raw) {
                                        float[] values = channels(f.oracle, point.getX(), point.getY(), point.getZ());
                                        for (int c = 0; c < 6; c++) assertEquals(encode(values[c], SCALE[c]), actual.noiseResult()[c]);
                                    } else assertNull(actual.noiseResult());
                                }
                            }
                            // Outside the table geometry, including off-lattice Y, no floored table read is allowed.
                            BlockPos outside = new BlockPos(chunk.getMinBlockX() + 1, shape[2] + 1, chunk.getMinBlockZ() - 1);
                            assertSame(original, selected(f, outside));
                            assertBits(f.oracle, escaped, outside);
                        }
                        assertSame(original, selected(f, new BlockPos(chunk.getMinBlockX(), shape[2], chunk.getMinBlockZ())));
                        assertThrows(IllegalStateException.class, () -> escaped.depth().sampleValue(0, -64, 0));
                    }
                }
            }
        }
    }

    @Test void completePublicUnitCanUseCandidateScopeWithoutChangingPublishedResults() throws Exception {
        for (World world : new World[]{World.OVERWORLD, World.LARGE}) for (boolean raw : new boolean[]{false, true}) {
            Fixture f = new Fixture(world, -1, raw);
            ChunkPos chunk = new ChunkPos(-3, 7);
            var unit = f.unit(new FullQuartSampler(), chunk, -64, 320, 8);
            try (BatchClimate batch = f.utils.openBatchClimate();
                 var column = BatchClimate.openColumn(f.utils, new FullQuartSampler(), chunk, -64, 320, 8, unit::isCanceled)) {
                assertNotNull(column);
                unit.work();
                f.verify(unit, chunk, -64, 320, 8);
                assertFalse(unit.wasInterrupted());
            }
        }
    }

    @Test void productionFullInstallsTableForBothModesAndReleasesItBeforeNextUnit() throws Exception {
        for (World world : new World[]{World.OVERWORLD, World.LARGE}) for (boolean raw : new boolean[]{false, true}) {
            ObservingUtils utils = allocate(ObservingUtils.class);
            Fixture f = new Fixture(world, world.holder(), 20261220L, raw, utils);
            utils.initialize(f);
            ChunkPos firstChunk = new ChunkPos(-3, 7), secondChunk = new ChunkPos(5, -9);
            var first = f.unit(new FullQuartSampler(), firstChunk, -64, 320, 8);
            var second = f.unit(new FullQuartSampler(), secondChunk, -64, 320, 8);
            utils.observer = point -> {
                assertTrue(utils.tables.getLast(), "production Full must use the table, not merely remain numerically correct");
                assertTrue(((Climate.Sampler) get(SampleUtils.class, utils, "climateSampler")) != utils.samplers.getLast());
            };
            var batch = new WorkBatch(List.of(first, second), new Object(), f.data);
            batch.process();
            assertEquals(784 * 2, utils.points.size());
            assertEquals(784 * 2, utils.rawBitsChecked);
            assertTrue(first.isCompleted()); assertTrue(second.isCompleted());
            assertFalse(first.wasInterrupted()); assertFalse(second.wasInterrupted());
            assertTrue(batch.isFinished()); assertEquals(1, f.storage.writeCounter());
            f.verify(first, firstChunk, -64, 320, 8);
            f.verify(second, secondChunk, -64, 320, 8);
            Climate.Sampler a = utils.samplers.getFirst(), b = utils.samplers.get(784);
            assertNotSame(a, b, "each unit owns its bounded float table");
            assertSame(a.depth().context(), b.depth().context(), "the existing batch context is reused");
            assertThrows(IllegalStateException.class, () -> a.depth().sampleValue(firstChunk.getMinBlockX(), -64, firstChunk.getMinBlockZ()));
            assertThrows(IllegalStateException.class, () -> b.depth().sampleValue(secondChunk.getMinBlockX(), -64, secondChunk.getMinBlockZ()));
            assertSame(get(SampleUtils.class, utils, "climateSampler"), selected(f, BlockPos.ZERO));
        }
    }

    @Test void productionFullOutsideBatchAndOffLatticeOrUnknownSamplerStayScalar() throws Exception {
        for (boolean raw : new boolean[]{false, true}) for (int route = 0; route < 3; route++) {
            ObservingUtils utils = allocate(ObservingUtils.class);
            Fixture f = new Fixture(World.OVERWORLD, World.OVERWORLD.holder(), 42, raw, utils);
            utils.initialize(f);
            ChunkPos chunk = new ChunkPos(-3, 7);
            int min = route == 1 ? -61 : -64, max = min + 16;
            var unit = f.unit(route == 2 ? new FullQuartSampler() {} : new FullQuartSampler(), chunk, min, max, 8);
            if (route == 0) unit.work();
            else f.process(unit);
            assertEquals(48, utils.points.size());
            assertTrue(utils.tables.stream().noneMatch(Boolean::booleanValue));
            f.verify(unit, chunk, min, max, 8);
            assertFalse(unit.wasInterrupted());
        }
    }

    @Test void productionCancelKeepsCompletedUnitAndExactPartialYxzPrefixInBothModes() throws Exception {
        for (boolean raw : new boolean[]{false, true}) {
            ObservingUtils utils = allocate(ObservingUtils.class);
            Fixture f = new Fixture(World.OVERWORLD, World.OVERWORLD.holder(), -1, raw, utils);
            utils.initialize(f);
            ChunkPos firstChunk = new ChunkPos(-2, 3), canceledChunk = new ChunkPos(4, -5);
            var first = f.unit(new FullQuartSampler(), firstChunk, -64, -48, 8);
            var interrupted = f.unit(new FullQuartSampler(), canceledChunk, -64, -48, 8);
            var unstarted = f.unit(new FullQuartSampler(), new ChunkPos(9, 11), -64, -48, 8);
            var batch = new WorkBatch(List.of(first, interrupted, unstarted), new Object(), f.data);
            utils.observer = point -> { if (utils.points.size() == 48 + 19) batch.cancel(); };
            batch.process();

            assertTrue(batch.isFinished()); assertTrue(batch.isCanceled());
            assertTrue(first.isCompleted(), "a later canceled prefetch/lookup cannot discard the completed prefix");
            assertFalse(first.wasInterrupted());
            assertTrue(interrupted.wasInterrupted()); assertFalse(interrupted.isCompleted());
            assertNull(unstarted.output, "no later unit may run after batch cancellation");
            assertEquals(48 + 19, utils.points.size());
            assertTrue(utils.tables.stream().allMatch(Boolean::booleanValue));
            assertEquals(1, f.storage.writeCounter());
            f.verify(first, firstChunk, -64, -48, 8);
            verifyPartialPrefix(f, interrupted, canceledChunk, -64, 8, 19);
            for (int i = 0; i < utils.points.size(); i++) {
                BlockPos expected = i < 48 ? point(firstChunk, -64, 8, i) : point(canceledChunk, -64, 8, i - 48);
                assertEquals(expected, utils.points.get(i), "biome lookup stream must remain Y/X/Z");
            }
            assertSame(get(SampleUtils.class, utils, "climateSampler"), selected(f, BlockPos.ZERO));
        }
    }

    @Test void productionConsumerFailureClosesItsTableAndRestoresTheBatchScalarSampler() throws Exception {
        for (boolean raw : new boolean[]{false, true}) {
            ObservingUtils utils = allocate(ObservingUtils.class);
            Fixture f = new Fixture(World.OVERWORLD, World.OVERWORLD.holder(), 42, raw, utils);
            utils.initialize(f);
            BlockPos point = new BlockPos(-32, -64, 48);
            var unit = f.unit(new FullQuartSampler(), new ChunkPos(-2, 3), -64, 320, 8);
            AssertionError sentinel = new AssertionError("synthetic consumer failure after a real table read");
            utils.observer = p -> { throw sentinel; };
            try (BatchClimate batch = f.utils.openBatchClimate()) {
                Climate.Sampler scalar = selected(f, point);
                assertSame(sentinel, assertThrows(AssertionError.class, unit::work));
                assertEquals(1, utils.points.size()); assertTrue(utils.tables.getFirst());
                Climate.Sampler escaped = utils.samplers.getFirst();
                assertNotSame(scalar, escaped);
                assertThrows(IllegalStateException.class, () -> escaped.depth().sampleValue(-32, -64, 48));
                assertSame(scalar, selected(f, point));
                assertNull(get(BatchClimate.class, batch, "column"));
                assertFalse(unit.isCompleted()); assertEquals(0, f.storage.writeCounter());
            }
        }
    }

    @Test void productionCancelDuringPrepassPublishesEarlierUnitButNoPartialTable() throws Exception {
        for (boolean raw : new boolean[]{false, true}) {
            ObservingUtils utils = allocate(ObservingUtils.class);
            Fixture f = new Fixture(World.OVERWORLD, World.OVERWORLD.holder(), 42, raw, utils);
            utils.initialize(f);
            ChunkPos firstChunk = new ChunkPos(-2, 3), secondChunk = new ChunkPos(4, -5);
            var first = f.unit(new FullQuartSampler(), firstChunk, -64, -48, 8);
            WorkBatch[] reference = new WorkBatch[1];
            AtomicInteger prepassPolls = new AtomicInteger();
            // Delegate the actual production Full logic; only its cancellation
            // predicate is controlled to interrupt the scalar prepass.
            var canceling = new FullChunkWorkUnit(f.manager, new FullQuartSampler(), secondChunk, utils, f.data, -64, -48, 8) {
                @Override public boolean isCanceled() {
                    if (prepassPolls.incrementAndGet() == 17) reference[0].cancel();
                    return super.isCanceled();
                }
            };
            var batch = new WorkBatch(List.of(first, canceling), new Object(), f.data);
            reference[0] = batch;
            batch.process();
            assertTrue(batch.isCanceled()); assertTrue(batch.isFinished());
            assertTrue(first.isCompleted()); assertFalse(canceling.isCompleted());
            assertTrue(canceling.wasInterrupted());
            assertEquals(48, utils.points.size(), "prepass must not perform any biome lookup");
            assertEquals(1, f.storage.writeCounter());
            f.verify(first, firstChunk, -64, -48, 8);
            assertSame(get(SampleUtils.class, utils, "climateSampler"), selected(f, BlockPos.ZERO));
        }
    }

    @Test void exactSamplerGeometryOwnerAndDimensionsMustAllPassAdmission() throws Exception {
        ChunkPos chunk = new ChunkPos(0, 0);
        Fixture f = new Fixture(World.OVERWORLD, 0, true), other = new Fixture(World.OVERWORLD, 1, true);
        assertNull(BatchClimate.openColumn(f.utils, new FullQuartSampler(), chunk, -64, 320, 8, () -> false));
        try (BatchClimate batch = f.utils.openBatchClimate()) {
            assertNull(BatchClimate.openColumn(other.utils, new FullQuartSampler(), chunk, -64, 320, 8, () -> false));
            assertNull(BatchClimate.openColumn(f.utils, new QuarterQuartSampler(), chunk, -64, 320, 8, () -> false));
            assertNull(BatchClimate.openColumn(f.utils, new FullQuartSampler() {}, chunk, -64, 320, 8, () -> false));
            for (int[] range : new int[][]{{-61, 320, 8}, {-64, 320, 3}, {-64, 320, 0},
                    {-64, 320, -8}, {0, -8, 8}, {0, 0, 8}, {-64, 328, 8}, {-2052, -2044, 4}, {2040, 2048, 4}}) {
                assertNull(BatchClimate.openColumn(f.utils, new FullQuartSampler(), chunk, range[0], range[1], range[2], () -> false),
                        Arrays.toString(range));
            }
            assertNull(BatchClimate.openColumn(f.utils, new FullQuartSampler(), new ChunkPos(2_097_152, 0), -64, 320, 8, () -> false));
            assertNull(BatchClimate.openColumn(f.utils, new FullQuartSampler(), new ChunkPos(0, -2_097_153), -64, 320, 8, () -> false));
        }
        for (World world : new World[]{World.NETHER, World.END, World.AMPLIFIED}) {
            Fixture unsupported = new Fixture(world, 0, true);
            try (BatchClimate batch = unsupported.utils.openBatchClimate()) {
                assertNull(batch);
                assertNull(BatchClimate.openColumn(unsupported.utils, new FullQuartSampler(), chunk, -64, 320, 8, () -> false));
            }
        }
    }

    @Test void yDependentOrUnknownReplacementGraphNeverGetsAPlaneTable() throws Exception {
        var settings = World.OVERWORLD.holder().value();
        DensityFunction y = new GradientFunction(Direction.Axis.Y, TilingMode.CLAMP_TO_EDGE,
                -64, 320, 1, -1);
        for (DensityFunction replacement : new DensityFunction[]{y, new Unknown(settings.noiseRouter().temperature())}) {
            NoiseRouter r = settings.noiseRouter();
            var graph = new NoiseRouter(replacement, r.vegetation(), r.continents(), r.erosion(), r.depth(), r.ridges(),
                    r.chunkSurfaceLevel(), r.finalDensity());
            var custom = withRouter(settings, graph);
            Fixture f = new Fixture(World.OVERWORLD, named(custom), 42, true);
            try (BatchClimate batch = f.utils.openBatchClimate()) {
                if (replacement instanceof Unknown) { assertNull(batch); continue; }
                assertNotNull(batch, "ordinary scalar batch caching itself is still safe");
                assertNull(BatchClimate.openColumn(f.utils, new FullQuartSampler(), new ChunkPos(0, 0), -64, 320, 8, () -> false));
            }
        }
    }

    @Test void staticColumnAdmissionIsMemoizedOnlyWithinItsOwnerBatch() throws Exception {
        Fixture f = new Fixture(World.OVERWORLD, 42, true);
        for (int pass = 0; pass < 2; pass++) try (BatchClimate batch = f.utils.openBatchClimate()) {
            assertNull(get(BatchClimate.class, batch, "columnSupported"), "a later batch must not inherit an admission decision");
            assertNull(get(BatchClimate.class, batch, "columnSettings"));
            for (int chunk = 0; chunk < 3; chunk++) {
                try (var column = BatchClimate.openColumn(f.utils, new FullQuartSampler(), new ChunkPos(chunk, -chunk), -64, -48, 8, () -> false)) {
                    assertNotNull(column);
                    assertEquals(Boolean.TRUE, get(BatchClimate.class, batch, "columnSupported"));
                    assertSame(f.utils.noiseGeneratorSettings(), get(BatchClimate.class, batch, "columnSettings"));
                }
            }
        }
        var s = World.OVERWORLD.holder().value(); var r = s.noiseRouter();
        var y = new GradientFunction(Direction.Axis.Y, TilingMode.CLAMP_TO_EDGE,
                -64, 320, 1, -1);
        var unsupported = withRouter(s, new NoiseRouter(y, r.vegetation(), r.continents(), r.erosion(), r.depth(), r.ridges(),
                r.chunkSurfaceLevel(), r.finalDensity()));
        Fixture rejected = new Fixture(World.OVERWORLD, named(unsupported), 42, true);
        try (BatchClimate batch = rejected.utils.openBatchClimate()) {
            for (int chunk = 0; chunk < 2; chunk++) {
                assertNull(BatchClimate.openColumn(rejected.utils, new FullQuartSampler(), new ChunkPos(chunk, 0), -64, -48, 8, () -> false));
                assertEquals(Boolean.FALSE, get(BatchClimate.class, batch, "columnSupported"), "negative admission is cached too");
            }
        }
    }

    @Test void canceledPrepassNeverInstallsPartialTableAndNextScopeWorks() throws Exception {
        Fixture f = new Fixture(World.OVERWORLD, 42, true);
        BlockPos point = new BlockPos(0, -64, 0);
        try (BatchClimate batch = f.utils.openBatchClimate()) {
            Climate.Sampler scalar = selected(f, point);
            AtomicInteger polls = new AtomicInteger();
            assertNull(BatchClimate.openColumn(f.utils, new FullQuartSampler(), new ChunkPos(0, 0), -64, 320, 8,
                    () -> polls.incrementAndGet() == 37));
            assertEquals(37, polls.get(), "prepass must stop at the first observed cancellation");
            assertSame(scalar, selected(f, point));
            try (var column = BatchClimate.openColumn(f.utils, new FullQuartSampler(), new ChunkPos(0, 0), -64, 320, 8, () -> false)) {
                assertNotNull(column);
                assertBits(f.oracle, selected(f, point), point);
            }
            Thread.currentThread().interrupt();
            try {
                assertNull(BatchClimate.openColumn(f.utils, new FullQuartSampler(), new ChunkPos(0, 0), -64, 320, 8, () -> false));
                assertTrue(Thread.currentThread().isInterrupted(), "sampling must not consume the interrupt flag");
            } finally { Thread.interrupted(); }
        }
    }

    @Test void cancellationAndSamplingFailureDoNotLeakTableScopes() throws Exception {
        Fixture f = new Fixture(World.OVERWORLD, 42, true);
        BlockPos point = new BlockPos(0, -64, 0);
        try (BatchClimate batch = f.utils.openBatchClimate()) {
            Climate.Sampler scalar = selected(f, point);
            RuntimeException sentinel = new RuntimeException("synthetic mid-prepass failure");
            AtomicInteger polls = new AtomicInteger();
            assertSame(sentinel, assertThrows(RuntimeException.class, () -> BatchClimate.openColumn(f.utils,
                    new FullQuartSampler(), new ChunkPos(0, 0), -64, 320, 8, () -> {
                        if (polls.incrementAndGet() == 37) throw sentinel;
                        return false;
                    })));
            assertEquals(37, polls.get());
            assertSame(scalar, selected(f, point));
            var unit = f.unit(new FullQuartSampler(), new ChunkPos(0, 0), -64, 320, 8);
            try (var column = BatchClimate.openColumn(f.utils, new FullQuartSampler(), new ChunkPos(0, 0), -64, 320, 8, () -> false)) {
                assertNotNull(column);
                unit.cancel();
                assertTrue(unit.work().isEmpty());
                assertTrue(unit.wasInterrupted());
            }
            assertSame(scalar, selected(f, point));
        }
    }

    @Test void nestedBatchesRestoreOuterTableAndCrossThreadUseIsRejected() throws Exception {
        Fixture f = new Fixture(World.OVERWORLD, 42, true);
        BlockPos point = new BlockPos(0, -64, 0);
        var pool = Executors.newSingleThreadExecutor();
        try (BatchClimate outer = f.utils.openBatchClimate();
             var column = BatchClimate.openColumn(f.utils, new FullQuartSampler(), new ChunkPos(0, 0), -64, 320, 8, () -> false)) {
            assertNotNull(column);
            Climate.Sampler selected = selected(f, point);
            try (BatchClimate inner = f.utils.openBatchClimate()) { assertNotSame(selected, selected(f, point)); }
            assertSame(selected, selected(f, point));
            pool.submit(() -> assertThrows(IllegalStateException.class, () -> selected.depth().sampleValue(0, -64, 0)))
                    .get(5, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
            assertTrue(pool.awaitTermination(5, TimeUnit.SECONDS));
        }
    }

    @Test void workersSharingAnOwnerUseIndependentMutableTablesAndContexts() throws Exception {
        Fixture shared = new Fixture(World.OVERWORLD, 42, true);
        var pool = Executors.newFixedThreadPool(2);
        CyclicBarrier overlap = new CyclicBarrier(2);
        try {
            List<Future<Climate.Sampler>> futures = new ArrayList<>();
            for (int worker = 0; worker < 2; worker++) {
                final int chunkX = worker * 2 - 1;
                futures.add(pool.submit(() -> {
                    try (BatchClimate batch = shared.utils.openBatchClimate();
                         var column = BatchClimate.openColumn(shared.utils, new FullQuartSampler(), new ChunkPos(chunkX, 0), -64, 320, 8, () -> false)) {
                        assertNotNull(column);
                        overlap.await(5, TimeUnit.SECONDS);
                        BlockPos point = new BlockPos(chunkX * 16, -64, 0);
                        var sampler = selected(shared, point);
                        assertBits(state(World.OVERWORLD.holder().value(), 42).createClimateSampler(SamplerContext.EMPTY_UNCACHED), sampler, point);
                        return sampler;
                    }
                }));
            }
            Climate.Sampler a = futures.get(0).get(15, TimeUnit.SECONDS), b = futures.get(1).get(15, TimeUnit.SECONDS);
            assertNotSame(a, b); assertNotSame(a.depth().context(), b.depth().context());
        } finally {
            pool.shutdownNow(); assertTrue(pool.awaitTermination(5, TimeUnit.SECONDS));
        }
    }

    @FunctionalInterface private interface Observer { void accept(BlockPos point) throws Exception; }

    private static final class ObservingUtils extends SampleUtils {
        Fixture fixture;
        List<BlockPos> points;
        List<Climate.Sampler> samplers;
        List<Boolean> tables;
        Observer observer;
        int rawBitsChecked;
        private ObservingUtils() throws java.io.IOException { super(null, null, null, null, null, null, null); }
        void initialize(Fixture fixture) {
            this.fixture = fixture;
            points = new ArrayList<>(); samplers = new ArrayList<>(); tables = new ArrayList<>();
        }
        @Override public BiomeResult doSample(BlockPos point) {
            try {
                Climate.Sampler selected = ColumnClimateTest.selected(fixture, point);
                @SuppressWarnings("unchecked") var current = (ThreadLocal<BatchClimate>) get(BatchClimate.class, null, "CURRENT");
                BatchClimate batch = current.get();
                tables.add(batch != null && get(BatchClimate.class, batch, "column") != null);
                samplers.add(selected);
                assertBits(fixture.oracle, selected, point);
                rawBitsChecked++;
                BiomeResult result = super.doSample(point);
                points.add(point);
                if (observer != null) observer.accept(point);
                return result;
            } catch (Exception failed) { throw new AssertionError(failed); }
        }
    }

    private static BlockPos point(ChunkPos chunk, int min, int stride, int index) {
        int column = index % 16;
        return new BlockPos(chunk.getMinBlockX() + column / 4 * 4, min + index / 16 * stride,
                chunk.getMinBlockZ() + column % 4 * 4);
    }

    private static void verifyPartialPrefix(Fixture f, CapturingUnit unit, ChunkPos chunk,
                                            int min, int stride, int count) {
        int channels = f.raw ? 7 : 1, layers = (count + 15) / 16;
        long[] flags = {PreviewStorage.FLAG_BIOME, PreviewStorage.FLAG_NOISE_TEMPERATURE,
                PreviewStorage.FLAG_NOISE_HUMIDITY, PreviewStorage.FLAG_NOISE_CONTINENTALNESS,
                PreviewStorage.FLAG_NOISE_EROSION, PreviewStorage.FLAG_NOISE_DEPTH, PreviewStorage.FLAG_NOISE_WEIRDNESS};
        assertNotNull(unit.output);
        assertEquals(layers * channels, unit.output.size());
        for (int layer = 0; layer < layers; layer++) for (int c = 0; c < channels; c++) {
            WorkResult result = unit.output.get(layer * channels + c);
            assertEquals((min + layer * stride) >> 2, result.quartY());
            assertEquals(Math.min(16, count - layer * 16), result.results().size());
        }
        for (int index = 0; index < count; index++) {
            BlockPos p = point(chunk, min, stride, index);
            Holder<Biome> biome = f.oracleSource.createResolver(f.oracle).getNoiseBiome(p.getX() >> 2, p.getY() >> 2, p.getZ() >> 2);
            float[] floats = channels(f.oracle, p.getX(), p.getY(), p.getZ());
            for (int c = 0; c < channels; c++) {
                short expected = c == 0 ? f.ids.get(biome) : encode(floats[c - 1], SCALE[c - 1]);
                WorkResult.BlockResult actual = unit.output.get(index / 16 * channels + c).results().get(index % 16);
                assertEquals(p.getX() >> 2, actual.quartX()); assertEquals(p.getZ() >> 2, actual.quartZ());
                assertEquals(expected, actual.value());
                assertEquals(expected, f.storage.getRawData4(p.getX() >> 2, p.getY() >> 2, p.getZ() >> 2, flags[c]),
                        "partial prefix must be published for channel=" + c + " point=" + p);
            }
        }
    }

    private static Climate.Sampler selected(Fixture f, BlockPos point) throws Exception {
        return BatchClimate.sampler(f.utils, point, (Climate.Sampler) get(SampleUtils.class, f.utils, "climateSampler"));
    }
    private static void assertBits(Climate.Sampler expected, Climate.Sampler actual, BlockPos point) {
        float[] e = channels(expected, point.getX(), point.getY(), point.getZ());
        float[] a = channels(actual, point.getX(), point.getY(), point.getZ());
        for (int c = 0; c < 6; c++) assertEquals(Float.floatToRawIntBits(e[c]), Float.floatToRawIntBits(a[c]),
                "rawbits channel=" + c + " point=" + point);
    }
    private static NoiseGeneratorSettings withRouter(NoiseGeneratorSettings s, NoiseRouter router) {
        return new NoiseGeneratorSettings(s.noiseSettings(), s.defaultBlock(), s.defaultFluid(), router, s.materialRule(), s.spawnTarget(),
                s.seaLevel(), s.disableMobGeneration(), s.aquifers(), s.useLegacyRandomSource(), s.debugFunctions());
    }
    private static Holder.Reference<NoiseGeneratorSettings> named(NoiseGeneratorSettings settings) throws Exception {
        var holder = Holder.Reference.createStandAlone(new HolderOwner<NoiseGeneratorSettings>() {}, NoiseGeneratorSettings.OVERWORLD);
        var bind = Holder.Reference.class.getDeclaredMethod("bindValue", Object.class);
        bind.setAccessible(true); bind.invoke(holder, settings); return holder;
    }
    private record Unknown(DensityFunction input) implements DensityFunction {
        @Override public DensitySampler compileSampler(CompileContext context) { return input.compileSampler(context); }
        @Override public DensityFunction rewriteChildren(DfRewriteRule rule) { return new Unknown(rule.rewrite(input)); }
        @Override public Interval range() { return input.range(); }
        @Override public int domainAxes() { return input.domainAxes(); }
        @Override public MapCodec<? extends DensityFunction> codec() { return MapCodec.unit(this); }
    }
}
