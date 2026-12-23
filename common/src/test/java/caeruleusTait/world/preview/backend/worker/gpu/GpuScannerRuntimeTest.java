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
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.densityfunction.DensityFunction;
import net.minecraft.world.level.levelgen.densityfunction.DensitySampler;
import net.minecraft.world.level.levelgen.densityfunction.DensitySamplerSet;
import net.minecraft.world.level.levelgen.densityfunction.DensityVolume;
import net.minecraft.world.level.levelgen.densityfunction.ScopedDensityBuffer;
import net.minecraft.world.level.levelgen.densityfunction.SamplerContext;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Exercises the production {@link GpuHeightScan26} code path (unbounded shader
 * guard, corner dispatch, provider, upper evaluation) against BulkDensityScan.
 */
class GpuScannerRuntimeTest {

    private static final long SEED = 10292992L;
    private static HolderLookup.Provider lookup;
    private static NoiseGeneratorSettings overworld;

    @BeforeAll
    static void bootstrap() {
        try {
            SharedConstants.tryDetectVersion();
            Bootstrap.bootStrap();
            lookup = VanillaRegistries.createWorldLookup();
            overworld = lookup.lookupOrThrow(Registries.NOISE_SETTINGS)
                    .getOrThrow(NoiseGeneratorSettings.OVERWORLD)
                    .value();
        } catch (Throwable t) {
            Assumptions.abort("Worldgen bootstrap unavailable in this headless test env: " + t);
        }
    }

    @Test
    void compactCornerAxesRetainOnlyRequestedCellBoundaries() {
        for (int origin : new int[]{-14401, -31, -4, -1, 0, 1, 4, 1233}) {
            for (int count : new int[]{1, 2, 7, 64}) {
                for (int stride : new int[]{1, 2, 3, 4, 5, 8, 16, 32, 64}) {
                    final var axis = GpuHeightScan26.cornerAxis(origin, count, stride, 4);
                    final java.util.TreeSet<Integer> expected = new java.util.TreeSet<>();
                    for (int i = 0; i < count; i++) {
                        final int lower = Math.floorDiv(origin + i * stride, 4) * 4;
                        expected.add(lower);
                        expected.add(lower + 4);
                        final int index = axis.lowerIndices()[i];
                        assertEquals(lower, axis.coordinates()[index]);
                        assertEquals(lower + 4, axis.coordinates()[index + 1]);
                    }
                    assertArrayEquals(expected.stream().mapToInt(Integer::intValue).toArray(), axis.coordinates());
                }
            }
        }
        for (int origin : new int[]{Integer.MIN_VALUE + 8, Integer.MAX_VALUE - 136}) {
            final var axis = GpuHeightScan26.cornerAxis(origin, 3, 64, 4);
            assertEquals(6, axis.coordinates().length);
            for (int i = 0; i < 3; i++) {
                assertEquals(Math.floorDiv(origin + i * 64, 4) * 4,
                        axis.coordinates()[axis.lowerIndices()[i]]);
            }
        }
    }

    @Test
    void sparseOffGridTilesStayOnGpuAndMatchVanilla() {
        final var state = RandomState.createForTesting(lookup.lookupOrThrow(Registries.NOISE), SEED, overworld);
        final var density = state.samplersWithContext(SamplerContext.builder().enableCaches().build())
                .get(overworld.noiseRouter().finalDensity());
        final var scanner = GpuHeightScan26.create(state, overworld);
        Assumptions.assumeTrue(scanner != null, "Vulkan GPU scanner unavailable");
        try (scanner) {
            for (int[] grid : new int[][]{{-31, 17, 64, 64, 16}, {-31, 17, 32, 32, 32},
                    {-31, 17, 16, 16, 64}, {-14401, -52803, 19, 13, 17}, {1233, -567, 9, 5, 7},
                    {-1000000001, 17, 3, 1, 700000003}}) {
                for (int[] range : new int[][]{{-64, 319}, {-61, 251}}) {
                    final int[] expected = vanillaGrid(density, grid[0], grid[1], grid[2], grid[3],
                            grid[4], range[0], range[1]);
                    final int[] actual = scanner.tryTopSolidHeightGrid(grid[0], grid[1], grid[2],
                            grid[3], grid[4], range[0], range[1]);
                    assertNotNull(actual, "sparse grid must not expand its unsampled gaps");
                    assertTrue(scanner.lastOffGrid);
                    assertArrayEquals(expected, actual, "grid=" + java.util.Arrays.toString(grid)
                            + " range=" + java.util.Arrays.toString(range));
                    final long xCorners = GpuHeightScan26.cornerAxis(grid[0], grid[2], grid[4], 4).coordinates().length;
                    final long zCorners = GpuHeightScan26.cornerAxis(grid[1], grid[3], grid[4], 4).coordinates().length;
                    final int levels = Math.floorDiv(range[1], 8) - Math.floorDiv(range[0], 8) + 2;
                    assertEquals(xCorners * zCorners * levels, scanner.lastCornerPositions);
                }
            }
        }
    }

    @Test
    void rectangularAndOffGridHeightsMatchVanillaVolumeExactly() {
        for (var key : List.of(NoiseGeneratorSettings.OVERWORLD, NoiseGeneratorSettings.AMPLIFIED)) {
            final var settings = lookup.lookupOrThrow(Registries.NOISE_SETTINGS).getOrThrow(key).value();
            for (long seed : new long[]{SEED, 42L}) {
                final var state = RandomState.createForTesting(lookup.lookupOrThrow(Registries.NOISE), seed, settings);
                final var density = state.samplersWithContext(SamplerContext.builder().enableCaches().build())
                        .get(settings.noiseRouter().finalDensity());
                final var scanner = GpuHeightScan26.create(state, settings);
                Assumptions.assumeTrue(scanner != null, "Vulkan GPU scanner unavailable");
                try (scanner) {
                    for (int[] grid : new int[][]{{0, 0, 7, 3, 4}, {-32, 16, 1, 9, 8},
                            {1232, -568, 9, 1, 16}, {-31, 17, 7, 5, 1}, {-3, -7, 5, 9, 2},
                            {1233, -567, 9, 5, 3}, {-14401, -52803, 11, 7, 5}}) {
                        for (int[] range : new int[][]{{-64, 319}, {-61, 251}, {65, 145}, {-8, -1},
                                {64, 64}, {-64, -64}, {200, 207}, {8, 7}}) {
                            final int[] expected = vanillaGrid(density, grid[0], grid[1], grid[2],
                                    grid[3], grid[4], range[0], range[1]);
                            final int[] actual = scanner.tryTopSolidHeightGrid(grid[0], grid[1], grid[2],
                                    grid[3], grid[4], range[0], range[1], () -> false);
                            assertNotNull(actual, "rectangular scan must stay on GPU for " + java.util.Arrays.toString(grid));
                            assertArrayEquals(expected, actual, "settings=" + key + " seed=" + seed
                                    + " grid=" + java.util.Arrays.toString(grid)
                                    + " range=" + java.util.Arrays.toString(range));
                        }
                    }
                    final int[] square = scanner.tryTopSolidHeights(-32, 16, 8, 4, -64, 319);
                    final int[] rows = scanner.tryTopSolidHeightGrid(-32, 16, 8, 8, 4, -64, 319);
                    for (int z = 0; z < 8; z++) for (int x = 0; x < 8; x++) {
                        assertEquals(square[x * 8 + z], rows[z * 8 + x], "square API retains X-major order");
                    }
                }
            }
        }
    }

    @Test
    void invalidAndCanceledRectanglesDoNotDisableScanner() {
        final var state = RandomState.createForTesting(lookup.lookupOrThrow(Registries.NOISE), 42L, overworld);
        final var scanner = GpuHeightScan26.create(state, overworld);
        Assumptions.assumeTrue(scanner != null, "Vulkan GPU scanner unavailable");
        try (scanner) {
            assertNull(scanner.tryTopSolidHeightGrid(0, 0, 0, 8, 4, -64, 319));
            assertNull(scanner.tryTopSolidHeightGrid(0, 0, 8, -1, 4, -64, 319));
            assertNull(scanner.tryTopSolidHeightGrid(0, 0, 8, 8, 0, -64, 319));
            assertNull(scanner.tryTopSolidHeightGrid(Integer.MAX_VALUE - 2, 0, 8, 8, 4, -64, 319));
            assertNull(scanner.tryTopSolidHeightGrid(0, 0, 65536, 65536, 4, -64, 319));
            assertNull(scanner.tryTopSolidHeightGrid(0, 0, 8, 8, 4, -64, 319, () -> true));
            assertNull(scanner.tryTopSolidHeightGrid(-3, 7, 8, 8, 1, -64, 319, () -> true));
            assertNull(scanner.tryTopSolidHeights(-3, 7, 7, 1, -64, 319),
                    "unaligned square API preserves its CPU-fallback contract");
            assertNotNull(scanner.tryTopSolidHeightGrid(-3, 7, 7, 5, 1, -64, 319));
            assertTrue(scanner.lastOffGrid);
            assertNotNull(scanner.tryTopSolidHeightGrid(0, 0, 7, 5, 4, -64, 319));
            assertFalse(scanner.lastOffGrid);
        }
    }

    @Test
    void warmedRectangularExportKeepsGpuBenefit() {
        final var state = RandomState.createForTesting(lookup.lookupOrThrow(Registries.NOISE), SEED, overworld);
        final var density = state.samplersWithContext(SamplerContext.builder().enableCaches().build())
                .get(overworld.noiseRouter().finalDensity());
        final var scanner = GpuHeightScan26.create(state, overworld);
        Assumptions.assumeTrue(scanner != null, "Vulkan GPU scanner unavailable");
        try (scanner) {
            for (int[] grid : new int[][]{{0, 0, 64, 48, 4}, {-31, 17, 128, 64, 1}}) {
                final long cpuStart = System.nanoTime();
                final int[] expected = vanillaGrid(density, grid[0], grid[1], grid[2], grid[3], grid[4], -64, 319);
                final long cpuNanos = System.nanoTime() - cpuStart;
                assertArrayEquals(expected, scanner.tryTopSolidHeightGrid(grid[0], grid[1], grid[2], grid[3],
                        grid[4], -64, 319));
                final double[] times = new double[5];
                for (int run = 0; run < times.length; run++) {
                    final long start = System.nanoTime();
                    assertArrayEquals(expected, scanner.tryTopSolidHeightGrid(grid[0], grid[1], grid[2],
                            grid[3], grid[4], -64, 319));
                    times[run] = (System.nanoTime() - start) / 1e6;
                }
                java.util.Arrays.sort(times);
                System.out.printf("EXPORT-GRID %dx%d stride=%d cpu=%.3f ms gpu median=%.3f min=%.3f ms rechecked=%d correction=%.3f ms corners=%d offGrid=%s%n",
                        grid[2], grid[3], grid[4], cpuNanos / 1e6, times[2], times[0], scanner.lastRecheckedColumns,
                        scanner.lastRecheckNanos / 1e6, scanner.lastCornerPositions, scanner.lastOffGrid);
            }
        }
    }

    private static int[] vanillaGrid(DensitySampler.Bound density, int x, int z, int width, int height,
                                      int stride, int minY, int maxY) {
        final int[] heights = new int[width * height];
        java.util.Arrays.fill(heights, Integer.MIN_VALUE);
        // A single-column volume can use a different axis plan. Keep the real
        // export's 128-block tile boundaries without expanding sparse gaps.
        for (int row = 0; row < height;) {
            int tileZ = z + row * stride;
            int endRow = row + 1;
            while (endRow < height && Math.floorDiv(z + endRow * stride, 128) == Math.floorDiv(tileZ, 128)) endRow++;
            for (int column = 0; column < width;) {
                int tileX = x + column * stride;
                int endColumn = column + 1;
                while (endColumn < width && Math.floorDiv(x + endColumn * stride, 128) == Math.floorDiv(tileX, 128)) endColumn++;
                int remaining = (endRow - row) * (endColumn - column);
                for (int top = maxY; top >= minY && remaining > 0; top -= 32) {
                    final int bottom = Math.max(minY, top - 31);
                    final var volume = new DensityVolume(endColumn - column, top - bottom + 1, endRow - row,
                            tileX, bottom, tileZ, stride, 1, stride);
                    try (ScopedDensityBuffer buffer = density.sampleVolume(volume)) {
                        for (int iz = row; iz < endRow; iz++) {
                            for (int ix = column; ix < endColumn; ix++) {
                                final int index = iz * width + ix;
                                if (heights[index] != Integer.MIN_VALUE) continue;
                                for (int y = top; y >= bottom; y--) {
                                    if (buffer.get(volume.indexUnchecked(ix - column, y - bottom, iz - row)) > 0.0F) {
                                        heights[index] = y + 1;
                                        remaining--;
                                        break;
                                    }
                                }
                            }
                        }
                    }
                }
                column = endColumn;
            }
            row = endRow;
        }
        return heights;
    }

    @Test
    void runtimeScannerMatchesBulkScan() {
        final RandomState state = RandomState.createForTesting(
                lookup.lookupOrThrow(Registries.NOISE), SEED, overworld);
        final DensityFunction root = overworld.noiseRouter().finalDensity();
        final GpuHeightScan26 scanner = GpuHeightScan26.create(state, overworld);
        Assumptions.assumeTrue(scanner != null, "Vulkan GPU scanner unavailable");

        try {
            final DensitySamplerSet samplers = state.samplersWithContext(
                    SamplerContext.builder().enableCaches().build());
            final var density = samplers.get(root);
            final int minY = overworld.noiseSettings().minY();
            final int maxY = minY + overworld.noiseSettings().height() - 1;
            final int pts = 4;
            final int stride = 4;
            final int[][] origins = {{0, 0}, {-32, 16}, {1232, -568}};
            scanner.tryTopSolidHeights(origins[0][0], origins[0][1], pts, stride, minY, maxY);
            int total = 0;
            int mismatches = 0;
            long nanos = 0;
            for (int[] origin : origins) {
                final int[] expected = BulkDensityScan.topSolidHeights(
                        density, origin[0], origin[1], pts, stride, minY, maxY);
                final long start = System.nanoTime();
                final int[] actual = scanner.tryTopSolidHeights(
                        origin[0], origin[1], pts, stride, minY, maxY);
                final long end = System.nanoTime();
                assertNotNull(actual, "GPU scanner returned null");
                nanos += end - start;
                System.out.printf("SCANNER origin %d,%d: %.1f ms%n",
                        origin[0], origin[1], (end - start) / 1e6);
                for (int i = 0; i < expected.length; i++) {
                    total++;
                    if (expected[i] != actual[i]) {
                        mismatches++;
                        if (mismatches <= 12) {
                            System.out.println("SCANNER mismatch origin=" + origin[0] + "," + origin[1]
                                    + " column=" + (i / pts) + "," + (i % pts)
                                    + " expected=" + expected[i] + " actual=" + actual[i]);
                        }
                    }
                }
            }
            System.out.printf("SCANNER: %d columns, %d mismatches, %.1f ms%n",
                    total, mismatches, nanos / 1e6);
            assertEquals(0, mismatches, "production GPU scanner must match BulkDensityScan");
        } finally {
            scanner.close();
        }
    }
}
