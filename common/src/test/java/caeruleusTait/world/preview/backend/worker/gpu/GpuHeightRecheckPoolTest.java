// Modified from original World Preview (https://modrinth.com/mod/world-preview).
// See CHANGES.md for details.
package caeruleusTait.world.preview.backend.worker.gpu;

import net.minecraft.SharedConstants;
import net.minecraft.core.Direction;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.registries.Registries;
import net.minecraft.data.registries.VanillaRegistries;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.NoiseRouter;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.densityfunction.CachingDensitySampler;
import net.minecraft.world.level.levelgen.densityfunction.DensityBuffer;
import net.minecraft.world.level.levelgen.densityfunction.DensityBufferPool;
import net.minecraft.world.level.levelgen.densityfunction.DensityFunctions;
import net.minecraft.world.level.levelgen.densityfunction.DensitySampler;
import net.minecraft.world.level.levelgen.densityfunction.DensityVolume;
import net.minecraft.world.level.levelgen.densityfunction.SamplerContext;
import net.minecraft.world.level.levelgen.densityfunction.ScopedDensityBuffer;
import net.minecraft.world.level.levelgen.densityfunction.TilingMode;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.*;

/** CPU-only tests of the GPU precision-recheck path; no Vulkan device or policy bypass is needed. */
class GpuHeightRecheckPoolTest {
    private static final int NONE = Integer.MIN_VALUE;
    private static HolderLookup.Provider lookup;
    private static NoiseGeneratorSettings overworld;
    private static NoiseGeneratorSettings synthetic;
    private static Field exactDensity;
    private static Method correctHeights;

    @BeforeAll
    static void bootstrap() throws Exception {
        // These deterministic tests must fail, not skip, if the headless fixture breaks.
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        lookup = VanillaRegistries.createWorldLookup();
        overworld = lookup.lookupOrThrow(Registries.NOISE_SETTINGS)
                .getOrThrow(NoiseGeneratorSettings.OVERWORLD).value();
        final var root = DensityFunctions.cache(DensityFunctions.linearUpscale(DensityFunctions.cache(
                DensityFunctions.yClampedGradient(-64, 320, 1.0F, -1.0F)
                        .add(DensityFunctions.gradient(Direction.Axis.X, TilingMode.CLAMP_TO_EDGE,
                                -256, 256, -0.8F, 0.8F))), 4, 8));
        final var r = overworld.noiseRouter();
        synthetic = new NoiseGeneratorSettings(overworld.noiseSettings(), overworld.defaultFluid(),
                new NoiseRouter(r.temperature(), r.vegetation(), r.continents(), r.erosion(), r.depth(), r.ridges(),
                        r.chunkSurfaceLevel(), root), overworld.materialRule(), overworld.spawnTarget(),
                overworld.seaLevel(), overworld.disableMobGeneration(), overworld.aquifers(),
                overworld.useLegacyRandomSource(), overworld.debugFunctions());
        exactDensity = GpuHeightScan26.class.getDeclaredField("exactDensity");
        exactDensity.setAccessible(true);
        correctHeights = GpuHeightScan26.class.getDeclaredMethod("correctHeights", int[].class,
                GpuHeightScan26.Grid.class, int.class, int.class, int[].class, boolean.class, BooleanSupplier.class);
        correctHeights.setAccessible(true);
    }

    private record Fixture(GpuHeightScan26.Grid grid, int minY, int maxY, boolean offGrid) {
        int[] heights() {
            final int[] result = new int[grid.columns()];
            Arrays.fill(result, NONE);
            // Include a known column and a watermark that must be discarded without sampling it.
            if (result.length > 3) {
                result[0] = 80;
                result[1] = 80;
            }
            return result;
        }
        int[] uncertain() {
            final int[] result = new int[grid.columns()];
            Arrays.fill(result, maxY);
            if (result.length > 3) {
                result[0] = NONE;
                result[1] = 0;
                result[2] = minY; // Retain the original, potentially unread intermediate slabs.
            }
            return result;
        }
    }

    private record VolumeSample(DensityVolume volume, int[] bits) {}
    private record Outcome(int[] heights, int[] uncertain, int rechecked) {}

    @Test
    void sameVolumesRawBitsHeightsAndRechecksAsUnpooledOriginalAcrossRepeatedScans() throws Exception {
        final var fixtures = List.of(
                new Fixture(new GpuHeightScan26.Grid(-128, -64, 5, 3, 4, true), -61, 251, false),
                new Fixture(new GpuHeightScan26.Grid(-128, -64, 3, 5, 8, false), -61, 123, false),
                new Fixture(new GpuHeightScan26.Grid(-3, -7, 9, 5, 1, true), -61, 123, true),
                new Fixture(new GpuHeightScan26.Grid(-31, 17, 11, 9, 17, true), -61, 251, true),
                new Fixture(new GpuHeightScan26.Grid(-31, -7, 1, 5, 17, true), -61, 123, true));
        for (var settings : List.of(synthetic, overworld)) {
            final var state = state(settings);
            try (var expected = new Trace(state.samplersWithContext(SamplerContext.builder().enableCaches().build())
                    .get(settings.noiseRouter().finalDensity()));
                 var actual = new Harness(state, settings)) {
                final var scanner = scanner(ThreadLocal.withInitial(() -> actual.recheck));
                for (int repeat = 0; repeat < 2; repeat++) for (var fixture : fixtures) {
                    expected.samples.clear();
                    actual.trace.samples.clear();
                    final Outcome reference = originalCorrection(expected.bound, fixture);
                    final Outcome pooled = run(scanner, fixture, () -> false);
                    assertOutcome(reference, pooled);
                    assertTrace(expected.samples, actual.trace.samples);
                    assertTrue(pooled.rechecked > 0);
                    assertFalse(actual.trace.samples.isEmpty());
                    assertEquals(0, actual.pool.idle.size(), "scan must leave no added idle scratch");
                    assertTrue(actual.pool.isEmpty(), "official pool itself must be empty");
                    assertSame(actual.recheck, exactLocal(scanner).get(), "normal scans preserve the cached Bound");
                    // An earlier outer buffer may since have been reused by a cache; the last cannot.
                    assertFalse(actual.pool.live.contains(actual.trace.outerBuffers.getLast()),
                            "last outer sample buffer must be returned");
                    actual.trace.outerBuffers.clear();
                }
                assertTrue(actual.pool.reuses > 0, "must exercise real official-pool buffer reuse");
                assertTrue(actual.pool.clearsWithIdle > 0, "must actually discard returned scratch");
                assertTrue(actual.pool.acquires > actual.pool.seen.size(), "allocation reuse is observed, not inferred");
                assertTrue(actual.pool.live.size() > 0, "normal cleanup must not close vanilla cache buffers");
            }
        }
    }

    @Test
    void returnCancellationClosesOuterAndClearsIdleButKeepsBoundAndCaches() throws Exception {
        final var fixture = new Fixture(new GpuHeightScan26.Grid(1, 17, 3, 2, 17, true), -61, 251, true);
        final AtomicBoolean sampled = new AtomicBoolean();
        final AtomicInteger readChecks = new AtomicInteger();
        try (var h = new Harness(state(synthetic), synthetic)) {
            h.trace.afterSample = () -> sampled.set(true);
            final var scanner = scanner(ThreadLocal.withInitial(() -> h.recheck));
            final Outcome canceled = run(scanner, fixture,
                    () -> sampled.get() && readChecks.incrementAndGet() == 2);
            assertNull(canceled.heights, "cancel during reading the sampled volume");
            assertEquals(2, readChecks.get());
            assertEquals(1, h.trace.samples.size());
            assertTrue(h.pool.isEmpty());
            assertEquals(1, h.pool.clears);
            assertTrue(h.pool.live.size() > 0, "return cancellation preserves vanilla cache cells");
            assertFalse(h.pool.live.contains(h.trace.outerBuffers.getFirst()));
            assertSame(h.recheck, exactLocal(scanner).get());
            h.trace.afterSample = () -> {};
            try (var reference = new Trace(state(synthetic).samplersWithContext(
                    SamplerContext.builder().enableCaches().build()).get(synthetic.noiseRouter().finalDensity()))) {
                assertOutcome(originalCorrection(reference.bound, fixture), run(scanner, fixture, () -> false));
            }
            assertTrue(h.pool.isEmpty());
            assertEquals(2, h.pool.clears);
        }
    }

    @Test
    void samplingExceptionOrErrorClosesOuterDiscardsOnlyCurrentStateAndPreservesCause() throws Exception {
        final var fixture = new Fixture(new GpuHeightScan26.Grid(1, 17, 3, 2, 17, true), -61, 251, true);
        for (Throwable cause : List.of(new IllegalStateException("sampling failure"),
                new AssertionError("sampling error"), new CancellationException("sampling canceled"))) {
            final List<Harness> states = new ArrayList<>();
            final var local = ThreadLocal.withInitial(() -> {
                final var h = new Harness(state(synthetic), synthetic);
                states.add(h);
                return h.recheck;
            });
            try {
                final var scanner = scanner(local);
                final var old = local.get();
                final var h = states.getFirst();
                h.trace.afterSample = () -> {
                    // Model a sampler that throws after having touched outer/cache storage.
                    h.pool.live.forEach(b -> b.set(0, Float.NaN));
                    throwUnchecked(cause);
                };
                assertSame(cause, assertThrows(cause.getClass(), () -> run(scanner, fixture, () -> false)));
                assertTrue(h.pool.live.isEmpty(), "failed Bound's caches and outer buffer must all close");
                assertTrue(h.pool.isEmpty());
                assertEquals(1, h.pool.clears);
                assertNotSame(old, local.get(), "only the throwing thread's state is removed");
                assertEquals(2, states.size());
                assertNotNull(run(scanner, fixture, () -> false).heights, "fresh state remains usable");
            } finally {
                for (var h : states) h.close();
                local.remove();
            }
        }
    }

    @Test
    void cacheCleanupFailureIsSuppressedAndDoesNotMaskSamplingFailure() throws Exception {
        final var fixture = new Fixture(new GpuHeightScan26.Grid(1, 17, 3, 2, 17, true), -61, 251, true);
        final var failure = new IllegalStateException("original sample");
        final var cleanup = new IllegalStateException("injected release failure");
        try (var h = new Harness(state(synthetic), synthetic)) {
            final AtomicInteger creations = new AtomicInteger();
            final var local = ThreadLocal.withInitial(() -> {
                creations.incrementAndGet();
                return h.recheck;
            });
            final var scanner = scanner(local);
            h.trace.afterSample = () -> {
                h.pool.releaseFailure = cleanup;
                throw failure;
            };
            assertSame(failure, assertThrows(IllegalStateException.class, () -> run(scanner, fixture, () -> false)));
            assertArrayEquals(new Throwable[]{cleanup}, failure.getSuppressed());
            assertTrue(h.pool.isEmpty());
            local.get();
            assertEquals(2, creations.get(), "even cleanup failure removes the affected state");
            local.remove();
        }
    }

    @Test
    void cancellationSupplierFailureDoesNotInvalidateOtherwiseHealthyBound() throws Exception {
        final var fixture = new Fixture(new GpuHeightScan26.Grid(1, 17, 3, 2, 17, true), -61, 251, true);
        final AtomicBoolean sampled = new AtomicBoolean();
        final var failure = new CancellationException("caller supplier");
        try (var h = new Harness(state(synthetic), synthetic)) {
            h.trace.afterSample = () -> sampled.set(true);
            final var scanner = scanner(ThreadLocal.withInitial(() -> h.recheck));
            assertSame(failure, assertThrows(CancellationException.class, () -> run(scanner, fixture, () -> {
                if (sampled.get()) throw failure;
                return false;
            })));
            assertSame(h.recheck, exactLocal(scanner).get());
            assertTrue(h.pool.live.size() > 0);
            assertTrue(h.pool.isEmpty());
            assertFalse(h.pool.live.contains(h.trace.outerBuffers.getFirst()));
        }
    }

    @Test
    void productionFactoryKeepsBorrowedCacheBuffersAcrossNormalScanBoundaries() throws Exception {
        final var fixture = new Fixture(new GpuHeightScan26.Grid(0, 0, 1, 1, 4, true), -61, -9, false);
        final var state = state(synthetic);
        final var production = GpuHeightScan26.RecheckState.create(state, synthetic);
        assertSame(production.pool(), arena(production.bound().context()));
        try (var trace = new Trace(production.bound());
             var reference = new Trace(state.samplersWithContext(SamplerContext.builder().enableCaches().build())
                     .get(synthetic.noiseRouter().finalDensity()))) {
            final var observed = new GpuHeightScan26.RecheckState(trace.bound, production.pool());
            final var scanner = scanner(ThreadLocal.withInitial(() -> observed));
            List<ScopedDensityBuffer> previousCacheBuffers = null;
            for (int repeat = 0; repeat < 2; repeat++) {
                trace.samples.clear();
                reference.samples.clear();
                assertOutcome(originalCorrection(reference.bound, fixture), run(scanner, fixture, () -> false));
                assertTrace(reference.samples, trace.samples);
                assertEquals(1, trace.samples.size(), "identical single volume exercises vanilla cache hits");
                assertTrue(production.pool().isEmpty());
                final List<ScopedDensityBuffer> cacheBuffers = cacheBuffers(production.bound().context());
                assertFalse(cacheBuffers.isEmpty(), "production factory must retain enableCaches");
                if (previousCacheBuffers != null) assertEquals(previousCacheBuffers, cacheBuffers,
                        "normal pool.clear must neither close nor replace checked-out cache buffers");
                previousCacheBuffers = cacheBuffers;
            }
        } finally {
            production.pool().clear();
        }
    }

    @Test
    void officialCacheCanRetain128PointBackingFor64LogicalPointsAcrossPoolClears() throws Exception {
        final var gradient = state(synthetic).getSampler(DensityFunctions.gradient(Direction.Axis.X,
                TilingMode.CLAMP_TO_EDGE, -256, 256, -1.0F, 1.0F));
        // Wrap after compilation so the compiler cannot slice the cache itself to the X domain.
        // The vanilla cache now receives the full volume, while its compiled input needs no scratch.
        final var cache = new CachingDensitySampler(0, gradient);
        final var pool = new DensityBufferPool(0);
        final var pooled = cache.bind(SamplerContext.builder().useBufferArena(pool).enableCaches().build());
        final var global = cache.bind(SamplerContext.builder().enableCaches().build());
        final var large = new DensityVolume(16, 4, 2, -32, -61, 17);
        final var small = new DensityVolume(8, 4, 2, 32, -61, -17);
        try {
            assertIndependentOutputBits(global, pooled, large);
            final var pooledLarge = onlyCacheBuffer(pooled);
            final var globalLarge = onlyCacheBuffer(global);
            final BufferSize largePooledSize = BufferSize.read(pooledLarge);
            final BufferSize largeGlobalSize = BufferSize.read(globalLarge);
            assertEquals(new BufferSize(128, 128), largePooledSize);
            assertEquals(new BufferSize(128, 128), largeGlobalSize);
            final float[] largeBacking = pooledLarge.asArrayUnsafe();

            pool.clear(); // Scan boundary: the old cache stays borrowed, not idle.
            assertTrue(pool.isEmpty());
            assertSame(pooledLarge, onlyCacheBuffer(pooled));
            assertIndependentOutputBits(global, pooled, small);
            final var pooledSmall = onlyCacheBuffer(pooled);
            final var globalSmall = onlyCacheBuffer(global);
            final BufferSize smallPooledSize = BufferSize.read(pooledSmall);
            final BufferSize smallGlobalSize = BufferSize.read(globalSmall);
            assertSame(pooledLarge, pooledSmall, "a cache miss closes its previous loan before acquiring the new one");
            assertSame(largeBacking, pooledSmall.asArrayUnsafe(), "restore changes size, not backing");
            assertNotSame(globalLarge.asArrayUnsafe(), globalSmall.asArrayUnsafe());
            assertEquals(new BufferSize(64, 128), smallPooledSize);
            assertEquals(new BufferSize(64, 64), smallGlobalSize);
            pool.clear();
            assertTrue(pool.isEmpty());
            assertSame(largeBacking, onlyCacheBuffer(pooled).asArrayUnsafe(), "checked-out backing survives pool.clear");
            System.out.printf("RECHECK-CACHE-CAPACITY points=128->64 global=%s->%s pooled=%s->%s idleEmpty=%s%n",
                    largeGlobalSize, smallGlobalSize, largePooledSize, smallPooledSize, pool.isEmpty());
        } finally {
            pooled.context().clearCaches();
            global.context().clearCaches();
            pool.clear();
        }
    }

    private record BufferSize(int size, int capacity) {
        static BufferSize read(DensityBuffer buffer) {
            assertEquals(buffer.capacity(), buffer.asArrayUnsafe().length);
            return new BufferSize(buffer.size(), buffer.capacity());
        }
    }

    private static ScopedDensityBuffer onlyCacheBuffer(DensitySampler.Bound bound) throws Exception {
        final var buffers = cacheBuffers(bound.context());
        assertEquals(1, buffers.size());
        return buffers.getFirst();
    }

    private static void assertIndependentOutputBits(DensitySampler.Bound expected, DensitySampler.Bound actual,
                                                     DensityVolume volume) {
        // Outer outputs never borrow from the arena, so they cannot consume a reuse candidate.
        final var unpooled = DensityBuffer.createUnpooled(volume.size());
        final var pooled = DensityBuffer.createUnpooled(volume.size());
        pooled.fill(Float.intBitsToFloat(0x7fc01234));
        expected.sampleVolume(unpooled, volume);
        actual.sampleVolume(pooled, volume);
        assertTrue(Float.isFinite(unpooled.get(0)));
        assertNotEquals(unpooled.get(0), unpooled.get(volume.indexUnchecked(1, 0, 0)), "gradient must vary");
        for (int i = 0; i < volume.size(); i++) {
            assertEquals(Float.floatToRawIntBits(unpooled.get(i)), Float.floatToRawIntBits(pooled.get(i)),
                    "density raw bits, volume=" + volume + " index=" + i);
        }
    }

    @Test
    void noRechecksNeverInitializeTheThreadLocal() throws Exception {
        final var scanner = scanner(ThreadLocal.withInitial(() -> {
            fail("no exact sampling requested");
            return null;
        }));
        final var grid = new GpuHeightScan26.Grid(0, 0, 2, 2, 4, true);
        final int[] heights = {5, 6, 7, 8};
        final int[] uncertain = {NONE, NONE, NONE, NONE};
        assertSame(heights, invoke(scanner, heights, grid, -61, 251, uncertain, false, () -> false));
        assertSame(heights, invoke(scanner, heights, grid, -61, 251, null, false, () -> false));
        assertNull(invoke(scanner, heights, grid, -61, 251, uncertain, false, () -> true));
        assertNull(invoke(scanner, null, grid, -61, 251, uncertain, false, () -> false));
    }

    @Test
    void parallelWorkerBoundsContextsPoolsAndBorrowedBuffersAreIsolated() throws Exception {
        final var fixture = new Fixture(new GpuHeightScan26.Grid(-31, 17, 9, 5, 17, true), -61, 123, true);
        final var state = state(synthetic);
        final var local = ThreadLocal.withInitial(() -> new Harness(state, synthetic));
        final var scanner = scanner(ThreadLocal.withInitial(() -> local.get().recheck));
        final var barrier = new CyclicBarrier(2);
        try (var executor = Executors.newFixedThreadPool(2)) {
            final java.util.concurrent.Callable<Harness> task = () -> {
                final var h = local.get();
                final AtomicBoolean first = new AtomicBoolean(true);
                h.trace.afterSample = () -> {
                    if (first.getAndSet(false)) {
                        try {
                            barrier.await(20, TimeUnit.SECONDS);
                        } catch (Exception e) {
                            throw new IllegalStateException(e);
                        }
                    }
                };
                try {
                    final Outcome result = run(scanner, fixture, () -> false);
                    assertNotNull(result.heights);
                    assertTrue(h.pool.isEmpty());
                    assertSame(h.recheck, exactLocal(scanner).get());
                    try (var reference = new Trace(state.samplersWithContext(SamplerContext.builder().enableCaches()
                            .build()).get(synthetic.noiseRouter().finalDensity()))) {
                        // Shared scanner diagnostics are not per-thread; compare independent results/trace instead.
                        final Outcome expected = originalCorrection(reference.bound, fixture);
                        assertArrayEquals(expected.heights, result.heights);
                        assertArrayEquals(expected.uncertain, result.uncertain);
                        assertTrace(reference.samples, h.trace.samples);
                    }
                    // Exercise the production factory as well as the instrumented equivalent context wiring.
                    final var production = GpuHeightScan26.RecheckState.create(state, synthetic);
                    assertNotSame(h.recheck.bound().context(), production.bound().context());
                    assertSame(production.pool(), arena(production.bound().context()));
                    production.bound().context().clearCaches();
                    production.pool().clear();
                    return h;
                } finally {
                    h.close();
                    exactLocal(scanner).remove();
                    local.remove();
                }
            };
            final var first = executor.submit(task);
            final var second = executor.submit(task);
            final var a = first.get(40, TimeUnit.SECONDS);
            final var b = second.get(40, TimeUnit.SECONDS);
            assertNotSame(a.recheck, b.recheck);
            assertNotSame(a.recheck.bound(), b.recheck.bound());
            assertNotSame(a.recheck.bound().context(), b.recheck.bound().context());
            assertNotSame(a.pool, b.pool);
            assertNotEquals(a.pool.owner, b.pool.owner);
            for (var buffer : a.pool.seen) assertFalse(b.pool.seen.contains(buffer));
        }
    }

    private static RandomState state(NoiseGeneratorSettings settings) {
        return RandomState.createForTesting(lookup.lookupOrThrow(Registries.NOISE), 42L, settings);
    }

    private static List<ScopedDensityBuffer> cacheBuffers(SamplerContext context) throws Exception {
        final Field cells = SamplerContext.class.getDeclaredField("cacheCells");
        cells.setAccessible(true);
        final List<ScopedDensityBuffer> buffers = new ArrayList<>();
        for (Object cell : (Object[]) cells.get(context)) {
            final Field buffer = cell.getClass().getDeclaredField("buffer");
            buffer.setAccessible(true);
            final var value = (ScopedDensityBuffer) buffer.get(cell);
            if (value != null) buffers.add(value);
        }
        return buffers;
    }

    private static Object arena(SamplerContext context) throws Exception {
        final Field field = SamplerContext.class.getDeclaredField("bufferArena");
        field.setAccessible(true);
        return field.get(context);
    }

    private static GpuHeightScan26 scanner(ThreadLocal<GpuHeightScan26.RecheckState> local) throws Exception {
        // correctHeights is CPU-only. No device is constructed or native method invoked.
        final var scanner = new GpuHeightScan26(null, null, List.of(), null, null);
        exactDensity.set(scanner, local);
        return scanner;
    }

    @SuppressWarnings("unchecked")
    private static ThreadLocal<GpuHeightScan26.RecheckState> exactLocal(GpuHeightScan26 scanner)
            throws IllegalAccessException {
        return (ThreadLocal<GpuHeightScan26.RecheckState>) exactDensity.get(scanner);
    }

    private static Outcome run(GpuHeightScan26 scanner, Fixture f, BooleanSupplier canceled) {
        final int[] heights = f.heights();
        final int[] uncertain = f.uncertain();
        scanner.lastRecheckedColumns = 0;
        return new Outcome(invoke(scanner, heights, f.grid, f.minY, f.maxY, uncertain, f.offGrid, canceled),
                uncertain, scanner.lastRecheckedColumns);
    }

    private static int[] invoke(GpuHeightScan26 scanner, int[] heights, GpuHeightScan26.Grid grid,
                                int minY, int maxY, int[] uncertain, boolean offGrid, BooleanSupplier canceled) {
        try {
            return (int[]) correctHeights.invoke(scanner, heights, grid, minY, maxY, uncertain, offGrid, canceled);
        } catch (InvocationTargetException e) {
            throwUnchecked(e.getCause());
            throw new AssertionError("unreachable");
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }

    private static void throwUnchecked(Throwable cause) {
        if (cause instanceof RuntimeException e) throw e;
        if (cause instanceof Error e) throw e;
        throw new AssertionError(cause);
    }

    private static void assertOutcome(Outcome expected, Outcome actual) {
        assertArrayEquals(expected.heights, actual.heights);
        assertArrayEquals(expected.uncertain, actual.uncertain);
        assertEquals(expected.rechecked, actual.rechecked);
        assertEquals(checksum(expected.heights), checksum(actual.heights));
    }

    private static long checksum(int[] heights) {
        long value = 1;
        for (int height : heights) value = value * 31 + height;
        return value;
    }

    private static void assertTrace(List<VolumeSample> expected, List<VolumeSample> actual) {
        assertEquals(expected.size(), actual.size(), "sampleVolume call count/order must not change");
        for (int i = 0; i < expected.size(); i++) {
            assertEquals(expected.get(i).volume, actual.get(i).volume, "volume " + i);
            assertArrayEquals(expected.get(i).bits, actual.get(i).bits, "every density raw bit in volume " + i);
        }
    }

    private static final class Trace implements AutoCloseable {
        final DensitySampler.Bound bound;
        final List<VolumeSample> samples = new ArrayList<>();
        final List<ScopedDensityBuffer> outerBuffers = new ArrayList<>();
        Runnable afterSample = () -> {};

        Trace(DensitySampler.Bound formal) {
            bound = new DensitySampler.Bound(new DensitySampler() {
                @Override
                public void sampleVolume(SamplerContext context, DensityBuffer buffer, DensityVolume volume) {
                    outerBuffers.add((ScopedDensityBuffer) buffer);
                    formal.sampler().sampleVolume(context, buffer, volume);
                    final int[] bits = new int[volume.size()];
                    for (int i = 0; i < bits.length; i++) bits[i] = Float.floatToRawIntBits(buffer.get(i));
                    samples.add(new VolumeSample(volume, bits));
                    afterSample.run();
                }

                @Override
                public float sampleValue(SamplerContext context, int x, int y, int z) {
                    return formal.sampler().sampleValue(context, x, y, z);
                }
            }, formal.context());
        }

        @Override
        public void close() {
            bound.context().clearCaches();
        }
    }

    private static final class Harness implements AutoCloseable {
        final TrackingPool pool = new TrackingPool();
        final Trace trace;
        final GpuHeightScan26.RecheckState recheck;

        Harness(RandomState state, NoiseGeneratorSettings settings) {
            trace = new Trace(state.samplersWithContext(SamplerContext.builder().useBufferArena(pool).enableCaches()
                    .build()).get(settings.noiseRouter().finalDensity()));
            recheck = new GpuHeightScan26.RecheckState(trace.bound, pool);
        }

        @Override
        public void close() {
            trace.close();
            pool.clear();
            assertTrue(pool.live.isEmpty(), "all cache and scratch loans must be returned on fixture disposal");
            assertEquals(pool.acquires, pool.releases);
        }
    }

    /** Uses the real official best-fit implementation; instrumentation does not substitute an arena algorithm. */
    private static final class TrackingPool extends DensityBufferPool {
        final Thread owner = Thread.currentThread();
        final Set<ScopedDensityBuffer> live = Collections.newSetFromMap(new IdentityHashMap<>());
        final Set<ScopedDensityBuffer> idle = Collections.newSetFromMap(new IdentityHashMap<>());
        final Set<ScopedDensityBuffer> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        int acquires;
        int releases;
        int reuses;
        int clears;
        int clearsWithIdle;
        RuntimeException releaseFailure;

        TrackingPool() {
            super(0);
        }

        @Override
        public ScopedDensityBuffer acquire(int size) {
            assertSame(owner, Thread.currentThread(), "official pool is not thread safe");
            final var buffer = super.acquire(size);
            assertTrue(live.add(buffer), "no overlapping loans of one buffer");
            idle.remove(buffer);
            if (!seen.add(buffer)) reuses++;
            acquires++;
            assertEquals(size, buffer.size());
            // Official restore does not zero memory. Poison every fresh/reused capacity to expose stale reads.
            Arrays.fill(buffer.asArrayUnsafe(), Float.intBitsToFloat(0x7fc01234));
            return buffer;
        }

        @Override
        public void release(ScopedDensityBuffer buffer) {
            assertSame(owner, Thread.currentThread());
            assertTrue(live.remove(buffer), "every release must match one outstanding loan");
            assertTrue(idle.add(buffer));
            releases++;
            super.release(buffer);
            if (releaseFailure != null) {
                final var failure = releaseFailure;
                releaseFailure = null;
                throw failure;
            }
        }

        @Override
        public void clear() {
            assertSame(owner, Thread.currentThread());
            assertEquals(idle.isEmpty(), isEmpty(), "instrumentation matches official idle storage");
            clears++;
            if (!idle.isEmpty()) clearsWithIdle++;
            super.clear();
            idle.clear();
            assertTrue(isEmpty());
        }
    }

    /** Independent frozen pre-pool correction oracle, using GLOBAL and the original Bound allocating overload. */
    private static Outcome originalCorrection(DensitySampler.Bound bound, Fixture f) {
        final var g = f.grid;
        final int[] heights = f.heights();
        final int[] uncertain = f.uncertain();
        int rechecked = 0;
        for (int zi = 0; zi < g.height();) {
            final int z = g.minZ() + zi * g.stride();
            final int sz = f.offGrid ? originalTileSize(z, g.height() - zi, g.stride()) : 1;
            for (int xi = 0; xi < g.width();) {
                final int x = g.minX() + xi * g.stride();
                final int sx = f.offGrid ? originalTileSize(x, g.width() - xi, g.stride()) : 1;
                int highest = NONE;
                int remaining = 0;
                for (int ix = 0; ix < sx; ix++) for (int iz = 0; iz < sz; iz++) {
                    final int i = g.column(xi + ix, zi + iz);
                    if (uncertain[i] == NONE) continue;
                    if (heights[i] != NONE && uncertain[i] < heights[i] - 1) {
                        uncertain[i] = NONE;
                        continue;
                    }
                    highest = Math.max(highest, uncertain[i]);
                    heights[i] = NONE;
                    remaining++;
                }
                if (remaining > 0) {
                    rechecked += remaining;
                    final int firstTop = f.maxY - ((f.maxY - highest) / 32) * 32;
                    for (int top = firstTop; remaining > 0 && top >= f.minY; top -= 32) {
                        final int bottom = Math.max(f.minY, top - 31);
                        final var volume = new DensityVolume(sx, top - bottom + 1, sz, x, bottom, z,
                                sx == 1 ? 1 : g.stride(), 1, sz == 1 ? 1 : g.stride());
                        try (var buffer = bound.sampleVolume(volume)) {
                            for (int ix = 0; ix < sx; ix++) for (int iz = 0; iz < sz; iz++) {
                                final int i = g.column(xi + ix, zi + iz);
                                for (int y = Math.min(top, uncertain[i]); y >= bottom; y--) {
                                    if (buffer.get(volume.indexUnchecked(ix, y - bottom, iz)) > 0.0F) {
                                        heights[i] = y + 1;
                                        uncertain[i] = NONE;
                                        remaining--;
                                        break;
                                    }
                                }
                            }
                        }
                    }
                }
                xi += sx;
            }
            zi += sz;
        }
        return new Outcome(heights, uncertain, rechecked);
    }

    private static int originalTileSize(int origin, int count, int stride) {
        return Math.min(count, (127 - Math.floorMod(origin, 128)) / stride + 1);
    }
}
