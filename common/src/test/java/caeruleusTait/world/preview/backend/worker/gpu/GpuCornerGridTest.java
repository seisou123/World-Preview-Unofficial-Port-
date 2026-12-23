// Modified from original World Preview (https://modrinth.com/mod/world-preview).
// See CHANGES.md for details.
package caeruleusTait.world.preview.backend.worker.gpu;

import caeruleusTait.world.preview.backend.worker.BulkDensityScan;
import net.minecraft.SharedConstants;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.registries.Registries;
import net.minecraft.data.registries.VanillaRegistries;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.NoiseRouter;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.densityfunction.DensityFunctions;
import net.minecraft.world.level.levelgen.densityfunction.SamplerContext;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CancellationException;

import static org.junit.jupiter.api.Assertions.*;

/** Metadata-only tests; the public-API A/B benchmark lives in a separate source file. */
class GpuCornerGridTest {
    private static HolderLookup.Provider lookup;
    private static NoiseGeneratorSettings overworld;

    @BeforeAll
    static void bootstrap() {
        try {
            SharedConstants.tryDetectVersion();
            Bootstrap.bootStrap();
            lookup = VanillaRegistries.createWorldLookup();
            overworld = lookup.lookupOrThrow(Registries.NOISE_SETTINGS)
                    .getOrThrow(NoiseGeneratorSettings.OVERWORLD).value();
        } catch (Throwable t) {
            Assumptions.abort("Worldgen bootstrap unavailable: " + t);
        }
    }

    private record Fixture(String name, GpuHeightScan26.CornerGrid grid, double[] packed) {}

    @Test
    void regularMappedAndSparseCornersPreserveEveryPackedFloatBit() {
        try (var gpu = VulkanGpu.createOrNull()) {
            Assumptions.assumeTrue(gpu != null && gpu.supportsFloat64(), "Vulkan float64 unavailable");
            for (long seed : new long[]{10292992L, 42L}) {
                final var state = RandomState.createForTesting(lookup.lookupOrThrow(Registries.NOISE), seed, overworld);
                final var graph = DensityGraph26.build(state, overworld.noiseRouter().finalDensity());
                final var roots = GpuHeightScan26.outermostInterpolations(graph).stream().map(n -> n.in.getFirst()).toList();
                final var fixtures = fixtures();
                for (boolean lazy : new boolean[]{false, true}) {
                    final var packed = lazy ? GlslGenerator26.generateMultiLazyUnbounded(roots)
                            : GlslGenerator26.generateMultiFastUnbounded(roots);
                    final var metadata = GlslGenerator26.generateCornerGrid(roots, lazy);
                    assertArrayEquals(packed.layerBytes(), metadata.layerBytes(), "layer order must not change");
                    for (var fixture : fixtures) {
                        int count = fixture.grid.positions() * roots.size();
                        final float[] expected = gpu.dispatchF64WithLayers(packed.glsl(), fixture.packed, count, packed.layerBytes());
                        final float[] actual = gpu.dispatchGridWithLayers(metadata.glsl(), fixture.grid.input(),
                                fixture.grid.positions(), count, metadata.layerBytes(), () -> false);
                        assertBits(expected, actual, fixture.name + " lazy=" + lazy + " seed=" + seed);
                    }
                }
                final var independent = GlslGenerator26.generateMultiLazyUnbounded(roots);
                final var invariant = GlslGenerator26.yInvariantNodes(independent.nodes());
                final var oldCache = GlslGenerator26.generateColumnCached(roots, invariant);
                final var newCache = GlslGenerator26.generateColumnCachedGrid(roots, invariant);
                assertNotNull(oldCache);
                assertNotNull(newCache);
                assertEquals(oldCache.valuesPerColumn(), newCache.valuesPerColumn());
                assertArrayEquals(oldCache.layerBytes(), newCache.layerBytes());
                for (var fixture : fixtures) {
                    final int count = fixture.grid.positions() * roots.size();
                    final double[] prefixed = new double[fixture.packed.length + 3];
                    prefixed[0] = fixture.grid.levels();
                    prefixed[1] = fixture.grid.positions();
                    prefixed[2] = fixture.grid.columns();
                    System.arraycopy(fixture.packed, 0, prefixed, 3, fixture.packed.length);
                    final float[] expected = gpu.dispatchColumnCached(oldCache.columnGlsl(), oldCache.cornerGlsl(),
                            prefixed, count, oldCache.valuesPerColumn(), oldCache.layerBytes());
                    final float[] actual = gpu.dispatchColumnCachedGrid(newCache.columnGlsl(), newCache.cornerGlsl(),
                            fixture.grid.input(), count, newCache.valuesPerColumn(), newCache.layerBytes());
                    assertBits(expected, actual, fixture.name + " cached seed=" + seed);
                    assertBits(gpu.dispatchF64WithLayers(independent.glsl(), fixture.packed, count,
                            independent.layerBytes()), actual, fixture.name + " independent seed=" + seed);
                }
            }
        }
    }

    private static List<Fixture> fixtures() {
        final List<Fixture> fixtures = new ArrayList<>();
        for (var grid : List.of(new GpuHeightScan26.Grid(-512, 256, 7, 3, 8, true),
                new GpuHeightScan26.Grid(1232, -568, 5, 9, 4, false),
                new GpuHeightScan26.Grid(-32, -64, 1, 9, 16, true),
                new GpuHeightScan26.Grid(-32, -64, 9, 1, 16, true))) {
            for (int levels : new int[]{1, 2, 13, 41}) {
                fixtures.add(aligned("regular " + grid + " levels=" + levels, grid, -64, levels, null, grid.columns()));
                // Nonmonotonic, sparse active columns exercise order, not just a rectangular prefix.
                final int[] active = {grid.columns() - 1, 0, grid.columns() / 2, 1};
                fixtures.add(aligned("active " + grid + " levels=" + levels, grid, -56, levels, active, active.length));
            }
        }
        for (int[] grid : new int[][]{{-31, 17, 19, 13, 17}, {-3, -7, 9, 5, 1},
                {-1000000001, 17, 3, 1, 700000003}}) {
            final var xs = GpuHeightScan26.cornerAxis(grid[0], grid[2], grid[4], 4);
            final var zs = GpuHeightScan26.cornerAxis(grid[1], grid[3], grid[4], 4);
            final var metadata = GpuHeightScan26.CornerGrid.sparse(xs, zs, -64, 41);
            final double[] packed = new double[metadata.positions() * 3];
            int p = 0;
            for (int z : zs.coordinates()) for (int x : xs.coordinates()) for (int level = 0; level < 41; level++) {
                packed[p++] = x;
                packed[p++] = -64 + level * 8;
                packed[p++] = z;
            }
            fixtures.add(new Fixture("sparse " + Arrays.toString(grid), metadata, packed));
        }
        return fixtures;
    }

    private static Fixture aligned(String name, GpuHeightScan26.Grid grid, int yStart, int levels,
                                   int[] active, int columns) {
        final var metadata = GpuHeightScan26.CornerGrid.aligned(grid, yStart, levels, active, columns);
        final double[] packed = new double[columns * levels * 3];
        int p = 0;
        for (int a = 0; a < columns; a++) {
            final int column = active == null ? a : active[a];
            for (int level = 0; level < levels; level++) {
                packed[p++] = grid.x(column);
                packed[p++] = yStart + level * 8;
                packed[p++] = grid.z(column);
            }
        }
        return new Fixture(name, metadata, packed);
    }

    @Test
    void compactedBandsAndPartialCellsMatchVanillaWithoutChangingRechecks() {
        // Sloped terrain resolves only part of the columns in the first band.
        final var root = DensityFunctions.linearUpscale(
                DensityFunctions.yClampedGradient(-64, 320, 1.0F, -1.0F)
                        .add(DensityFunctions.gradient(net.minecraft.core.Direction.Axis.X,
                                net.minecraft.world.level.levelgen.densityfunction.TilingMode.CLAMP_TO_EDGE,
                                -256, 256, -0.8F, 0.8F)), 4, 8);
        final var router = overworld.noiseRouter();
        final var settings = new NoiseGeneratorSettings(overworld.noiseSettings(), overworld.defaultFluid(),
                new NoiseRouter(router.temperature(), router.vegetation(), router.continents(), router.erosion(),
                        router.depth(), router.ridges(), router.chunkSurfaceLevel(), root),
                overworld.materialRule(), overworld.spawnTarget(), overworld.seaLevel(), overworld.disableMobGeneration(),
                overworld.aquifers(), overworld.useLegacyRandomSource(), overworld.debugFunctions());
        final var state = RandomState.createForTesting(lookup.lookupOrThrow(Registries.NOISE), 42L, settings);
        final var bound = state.samplersWithContext(SamplerContext.builder().enableCaches().build()).get(root);
        try (var scanner = GpuHeightScan26.create(state, settings, true, true, true, false);
             var reference = GpuHeightScan26.create(state, settings, true, true, false, false)) {
            Assumptions.assumeTrue(scanner != null && reference != null, "Vulkan scanner unavailable");
            final int[] expected = BulkDensityScan.topSolidHeights(bound, -128, -64, 64, 4, -61, 251);
            assertArrayEquals(expected, reference.tryTopSolidHeightsWithBands(-128, -64, 64, 4, -61, 251, 0));
            final ScanDiagnostics squareReference = ScanDiagnostics.read(reference);
            assertScanPath(squareReference, false, false, 64 * 64);
            assertArrayEquals(expected, scanner.tryTopSolidHeightsWithBands(-128, -64, 64, 4, -61, 251, 12));
            final ScanDiagnostics square = ScanDiagnostics.read(scanner);
            assertScanPath(square, true, true, 64 * 64);
            assertEquals(squareReference.recheckedColumns, square.recheckedColumns,
                    "band compaction/cache must preserve the unbanded independent-corner precision rechecks");
            assertTrue(square.corners < squareReference.corners, "resolved columns must disappear");
            final long inputBytes = optionalCounter(scanner, "lastCornerInputBytes");
            if (inputBytes >= 0) assertTrue(inputBytes < square.corners * 3 * Double.BYTES);
            printDiagnostics("square-unbanded-independent", squareReference, expected);
            printDiagnostics("square-banded-cached", square, expected);

            final int[] expectedRectangle = reference.tryTopSolidHeightGrid(-128, -64, 64, 32, 4, -61, 251);
            assertNotNull(expectedRectangle);
            final ScanDiagnostics rectangleReference = ScanDiagnostics.read(reference);
            assertScanPath(rectangleReference, true, false, 64 * 32);
            final int[] rectangle = scanner.tryTopSolidHeightGrid(-128, -64, 64, 32, 4, -61, 251);
            assertNotNull(rectangle);
            assertArrayEquals(expectedRectangle, rectangle);
            final ScanDiagnostics rectangular = ScanDiagnostics.read(scanner);
            assertScanPath(rectangular, true, true, 64 * 32);
            assertEquals(rectangleReference.recheckedColumns, rectangular.recheckedColumns,
                    "rectangular cache must preserve independent-corner precision rechecks");
            for (int z = 0; z < 32; z++) for (int x = 0; x < 64; x++) {
                assertEquals(expected[x * 64 + z], rectangle[z * 64 + x]);
            }
            printDiagnostics("rectangle-banded-independent", rectangleReference, expectedRectangle);
            printDiagnostics("rectangle-banded-cached", rectangular, rectangle);
        }
    }

    @Test
    void legalIntBoundaryCoordinatesReachGpuAndPreserveDistinguishableAxisBits() {
        final List<Fixture> cases = new ArrayList<>();
        for (int yStart : new int[]{Integer.MIN_VALUE + 8, Integer.MAX_VALUE - 71}) {
            for (var grid : List.of(
                    new GpuHeightScan26.Grid(Integer.MIN_VALUE + 8, Integer.MAX_VALUE - 139, 3, 2, 64, true),
                    new GpuHeightScan26.Grid(Integer.MAX_VALUE - 139, Integer.MIN_VALUE + 8, 2, 3, 64, false))) {
                assertTrue(grid.valid());
                assertEquals(0, Math.floorMod(grid.minX(), 4));
                assertEquals(0, Math.floorMod(grid.minZ(), 4));
                cases.add(aligned("int-boundary regular " + grid + " y=" + yStart,
                        grid, yStart, 8, null, grid.columns()));
                final int[] active = {grid.columns() - 1, 0, grid.columns() / 2, 1};
                cases.add(aligned("int-boundary active " + grid + " y=" + yStart,
                        grid, yStart, 8, active, active.length));
            }
            final var xs = GpuHeightScan26.cornerAxis(Integer.MIN_VALUE + 9, 3, 64, 4);
            final var zs = GpuHeightScan26.cornerAxis(Integer.MAX_VALUE - 137, 2, 64, 4);
            final var metadata = GpuHeightScan26.CornerGrid.sparse(xs, zs, yStart, 8);
            final double[] packed = new double[metadata.positions() * 3];
            int p = 0;
            for (int z : zs.coordinates()) for (int x : xs.coordinates()) for (int level = 0; level < 8; level++) {
                packed[p++] = x;
                packed[p++] = (long) yStart + level * 8;
                packed[p++] = z;
            }
            cases.add(new Fixture("int-boundary sparse y=" + yStart, metadata, packed));
        }
        try (var gpu = VulkanGpu.createOrNull()) {
            Assumptions.assumeTrue(gpu != null && gpu.supportsFloat64(), "Vulkan float64 unavailable");
            for (var fixture : cases) {
                final List<DensityGraph26.Node> roots = new ArrayList<>();
                final int[] origins = new int[3];
                for (int axis = 0; axis < 3; axis++) {
                    int lower = Integer.MAX_VALUE, upper = Integer.MIN_VALUE;
                    for (int p = axis; p < fixture.packed.length; p += 3) {
                        lower = Math.min(lower, (int) fixture.packed[p]);
                        upper = Math.max(upper, (int) fixture.packed[p]);
                    }
                    origins[axis] = lower;
                    assertTrue((long) upper - lower <= 256, "local subtraction stays safely in GLSL int range");
                    final var node = new DensityGraph26.Node();
                    node.kind = DensityGraph26.Kind.GRADIENT;
                    node.i0 = axis;
                    node.i1 = lower;
                    node.i2 = upper;
                    node.i3 = lower;
                    node.f1 = 1.0F;
                    roots.add(node);
                }
                final float[] oracle = new float[fixture.grid.positions() * roots.size()];
                for (int p = 0; p < fixture.grid.positions(); p++) for (int axis = 0; axis < 3; axis++) {
                    oracle[p * 3 + axis] = (float) ((long) fixture.packed[p * 3 + axis] - origins[axis]);
                }
                for (int axis = 0; axis < 3; axis++) {
                    boolean varied = false;
                    for (int p = axis + 3; p < oracle.length; p += 3) varied |= oracle[p] != oracle[axis];
                    assertTrue(varied, "boundary fixture must distinguish axis " + axis);
                }
                for (boolean lazy : new boolean[]{false, true}) {
                    final var old = lazy ? GlslGenerator26.generateMultiLazyUnbounded(roots)
                            : GlslGenerator26.generateMultiFastUnbounded(roots);
                    final var metadata = GlslGenerator26.generateCornerGrid(roots, lazy);
                    final float[] expected = gpu.dispatchF64WithLayers(old.glsl(), fixture.packed,
                            oracle.length, old.layerBytes());
                    final float[] actual = gpu.dispatchGridWithLayers(metadata.glsl(), fixture.grid.input(),
                            fixture.grid.positions(), oracle.length, metadata.layerBytes(), () -> false);
                    assertBits(oracle, expected, fixture.name + " packed distinguishable axes");
                    assertBits(expected, actual, fixture.name + " lazy=" + lazy);
                }
                final var independent = GlslGenerator26.generateMultiLazyUnbounded(roots);
                final var cached = GlslGenerator26.generateColumnCachedGrid(roots,
                        GlslGenerator26.yInvariantNodes(independent.nodes()));
                assertNotNull(cached);
                assertBits(oracle, gpu.dispatchColumnCachedGrid(cached.columnGlsl(), cached.cornerGlsl(),
                        fixture.grid.input(), oracle.length, cached.valuesPerColumn(), cached.layerBytes()),
                        fixture.name + " cached distinguishable axes");
            }
        }
    }

    @Test
    void cachedThreePassPreSubmitCancellationAtEveryProbeLeavesSameGpuReusableAndCloses() {
        final var state = RandomState.createForTesting(lookup.lookupOrThrow(Registries.NOISE), 42L, overworld);
        final var graph = DensityGraph26.build(state, overworld.noiseRouter().finalDensity());
        final var interpolations = GpuHeightScan26.outermostInterpolations(graph);
        for (int i = 0; i < interpolations.size(); i++) interpolations.get(i).gpuRootIndex = i;
        final var roots = interpolations.stream().map(n -> n.in.getFirst()).toList();
        final var independent = GlslGenerator26.generateCornerGrid(roots, true);
        final var cached = GlslGenerator26.generateColumnCachedGrid(roots,
                GlslGenerator26.yInvariantNodes(independent.nodes()));
        final var upper = GlslGenerator26.generateUpperScan(interpolations, graph.root());
        assertNotNull(cached);
        final var fixture = aligned("cached cancel", new GpuHeightScan26.Grid(-512, 256, 3, 5, 8, true),
                -64, 8, null, 15);
        final int[] params = {-512, 256, -3, 8, -64, -61, -9, 8, 8, roots.size(), 15};
        final int count = fixture.grid.positions() * roots.size();
        final String[] probes = {"entry", "after-input-fill", "execute-entry", "before-column-pipeline",
                "before-corner-pipeline", "before-upper-pipeline", "after-command-end-before-submit"};
        // Verified against dispatchHeightColumnCached/execute: all seven checks precede vkQueueSubmit.
        // These are NOT pending-GPU cancellations; no new native synchronization is tested here.
        final var gpu = VulkanGpu.createOrNull();
        try (gpu) {
            Assumptions.assumeTrue(gpu != null && gpu.supportsFloat64(), "Vulkan float64 unavailable");
            final int[] expected = gpu.dispatchHeightGrid(independent.glsl(), upper.glsl(), fixture.grid.input(),
                    fixture.grid.positions(), count, independent.layerBytes(), params, () -> false);
            for (int target = 1; target <= probes.length; target++) {
                final int stopAt = target;
                final int[] calls = {0};
                assertThrows(CancellationException.class, () -> gpu.dispatchHeightGridColumnCached(
                        cached.columnGlsl(), cached.cornerGlsl(), upper.glsl(), fixture.grid.input(), count,
                        cached.valuesPerColumn(), cached.layerBytes(), params, () -> ++calls[0] == stopAt),
                        probes[target - 1]);
                assertEquals(target, calls[0], "cancellation must reach exactly the intended pre-submit probe");
                assertTrue(gpu.isAvailable(), probes[target - 1]);
                assertNoPendingSubmission(gpu);
                assertArrayEquals(expected, gpu.dispatchHeightGridColumnCached(cached.columnGlsl(), cached.cornerGlsl(),
                        upper.glsl(), fixture.grid.input(), count, cached.valuesPerColumn(), cached.layerBytes(),
                        params, () -> false), "same GPU must successfully execute all three passes after " + probes[target - 1]);
                assertNoPendingSubmission(gpu);
                System.out.printf("CORNER-GRID-CANCEL probe=%d stage=%s scope=pre-submit reused=true%n", target, probes[target - 1]);
            }
            gpu.close();
            gpu.close();
            assertFalse(gpu.isAvailable());
            assertEquals(0, gpu.resourceStats().retainedBuffers());
            assertEquals(0, gpu.resourceStats().retainedPipelines());
            assertThrows(IllegalStateException.class, () -> gpu.dispatchHeightGridColumnCached(
                    cached.columnGlsl(), cached.cornerGlsl(), upper.glsl(), fixture.grid.input(), count,
                    cached.valuesPerColumn(), cached.layerBytes(), params, () -> false));
        }
    }

    private static void assertNoPendingSubmission(VulkanGpu gpu) {
        try {
            final Field field = VulkanGpu.class.getDeclaredField("submissionPending");
            field.setAccessible(true);
            assertFalse(field.getBoolean(gpu), "pre-submit cancellation/completed dispatch must not leave pending work");
        } catch (ReflectiveOperationException e) {
            throw new AssertionError("cannot verify pending state", e);
        }
    }

    @Test
    void metadataSizesDoNotScaleWithYAndInvalidCacheMetadataIsRejectedBeforeNativeWork() {
        final var grid = new GpuHeightScan26.Grid(-512, 256, 64, 48, 4, true);
        assertEquals(10, GpuHeightScan26.CornerGrid.aligned(grid, -64, 49, null, grid.columns()).input().length);
        final int[] active = {1000, 7, 5};
        final var mapped = GpuHeightScan26.CornerGrid.aligned(grid, -64, 49, active, active.length);
        active[0] = 999;
        assertEquals(1000, mapped.input()[10], "active mapping is a snapshot, not a mutable worker array");
        final var xs = GpuHeightScan26.cornerAxis(-31, 64, 16, 4);
        final var zs = GpuHeightScan26.cornerAxis(17, 64, 16, 4);
        final var sparse = GpuHeightScan26.CornerGrid.sparse(xs, zs, -64, 49);
        assertEquals(802816, sparse.positions());
        assertEquals(266, sparse.input().length);
        try (var gpu = VulkanGpu.createOrNull()) {
            Assumptions.assumeTrue(gpu != null, "Vulkan unavailable");
            final double[] invalid = mapped.input().clone();
            invalid[1]++;
            assertThrows(IllegalArgumentException.class, () -> gpu.dispatchColumnCachedGrid(
                    "unused", "unused", invalid, mapped.positions(), 1, new byte[4]));
            final double[] missingAxis = Arrays.copyOf(sparse.input(), sparse.input().length - 1);
            assertThrows(IllegalArgumentException.class, () -> gpu.dispatchColumnCachedGrid(
                    "unused", "unused", missingAxis, sparse.positions(), 1, new byte[4]));
            assertThrows(CancellationException.class, () -> gpu.dispatchHeightGridColumnCached(
                    "unused", "unused", "unused", mapped.input(), mapped.positions(), 1,
                    new byte[4], new int[11], () -> true));
            assertEquals(0, gpu.resourceStats().bufferAllocations());
        }
    }

    private record ScanDiagnostics(Boolean gpuUpper, Boolean cacheAvailable, Boolean streaming, Boolean offGrid,
                                   long corners, long bands, long cachedBands, long recheckedColumns,
                                   long recheckNanos, long gpuNanos) {
        static ScanDiagnostics read(GpuHeightScan26 scanner) {
            return new ScanDiagnostics(optionalKernelPresent(scanner, "upperKernel"),
                    optionalKernelPresent(scanner, "columnKernel"), optionalBoolean(scanner, "lastStreaming"),
                    optionalBoolean(scanner, "lastOffGrid"), optionalCounter(scanner, "lastCornerPositions"),
                    optionalCounter(scanner, "lastBands"), optionalCounter(scanner, "lastCachedBands"),
                    optionalCounter(scanner, "lastRecheckedColumns"), optionalCounter(scanner, "lastRecheckNanos"),
                    optionalCounter(scanner, "lastGpuNanos"));
        }
    }

    private static void assertScanPath(ScanDiagnostics d, boolean banded, boolean cached, int columns) {
        assertEquals(Boolean.TRUE, d.gpuUpper, "GPU upper must remain active, not CPU-upper fallback");
        assertEquals(Boolean.FALSE, d.streaming, "this test must execute staged corners");
        assertEquals(Boolean.FALSE, d.offGrid, "this test must execute the aligned lattice");
        assertTrue(d.corners > 0 && d.gpuNanos > 0, "GPU corner dispatch must run");
        if (banded) assertTrue(d.bands > 1, "must compact active columns across multiple bands");
        else assertEquals(1, d.bands, "unbanded reference must use a single staged submission");
        if (cached) {
            assertEquals(Boolean.TRUE, d.cacheAvailable);
            assertTrue(d.cachedBands > 0, "column cache prepass must actually run");
        } else {
            assertEquals(Boolean.FALSE, d.cacheAvailable);
            assertEquals(0, d.cachedBands);
        }
        assertTrue(d.recheckedColumns >= 0 && d.recheckedColumns <= columns,
                "missing/invalid recheck diagnostic; CPU precision corrections need not be zero");
        assertTrue(d.recheckNanos >= 0);
    }

    private static void printDiagnostics(String name, ScanDiagnostics d, int[] heights) {
        long checksum = 1;
        for (int height : heights) checksum = 31 * checksum + height;
        System.out.printf("CORNER-GRID-PATH fixture=%s upper=%s corners=%d bands=%d cachedBands=%d"
                        + " cacheAvailable=%s streaming=%s offGrid=%s recheckedColumns=%d"
                        + " gpuDispatchNs=%d cpuRecheckNs=%d checksum=%016x%n",
                name, d.gpuUpper, d.corners, d.bands, d.cachedBands, d.cacheAvailable,
                d.streaming, d.offGrid, d.recheckedColumns, d.gpuNanos, d.recheckNanos, checksum);
    }

    private static Field optionalField(String name) {
        try {
            final Field field = GpuHeightScan26.class.getDeclaredField(name);
            field.setAccessible(true);
            return field;
        } catch (NoSuchFieldException e) {
            return null;
        }
    }

    private static long optionalCounter(GpuHeightScan26 scanner, String name) {
        final Field field = optionalField(name);
        try {
            return field == null ? -1 : field.getLong(scanner);
        } catch (IllegalAccessException e) {
            throw new AssertionError("cannot read diagnostic " + name, e);
        }
    }

    private static Boolean optionalKernelPresent(GpuHeightScan26 scanner, String name) {
        final Field field = optionalField(name);
        try {
            return field == null ? null : field.get(scanner) != null;
        } catch (IllegalAccessException e) {
            throw new AssertionError("cannot read diagnostic " + name, e);
        }
    }

    private static Boolean optionalBoolean(GpuHeightScan26 scanner, String name) {
        final Field field = optionalField(name);
        try {
            return field == null ? null : field.getBoolean(scanner);
        } catch (IllegalAccessException e) {
            throw new AssertionError("cannot read diagnostic " + name, e);
        }
    }

    private static void assertBits(float[] expected, float[] actual, String message) {
        assertEquals(expected.length, actual.length, message);
        for (int i = 0; i < expected.length; i++) {
            assertEquals(Float.floatToRawIntBits(expected[i]), Float.floatToRawIntBits(actual[i]), message + " index=" + i);
        }
    }
}
