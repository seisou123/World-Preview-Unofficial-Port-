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
import net.minecraft.world.level.levelgen.densityfunction.SamplerContext;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Measures band sizes against a complete scan, including every returned column. */
class GpuBandedScanTest {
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
            Assumptions.abort("Worldgen bootstrap unavailable in this headless test env: " + t);
        }
    }

    @Test
    void bandSizesMatchBulkAndMeasureProductionUnit() {
        final var state = RandomState.createForTesting(lookup.lookupOrThrow(Registries.NOISE), 10292992L, overworld);
        final var density = state.samplersWithContext(SamplerContext.builder().enableCaches().build())
                .get(overworld.noiseRouter().finalDensity());
        final var scanner = GpuHeightScan26.create(state, overworld, true, true, true, false);
        Assumptions.assumeTrue(scanner != null, "Vulkan unavailable");
        try (scanner) {
            assertTrue(scanner.usesGpuUpperGraph());
            assertNotNull(scanner.tryTopSolidHeightsWithBands(0, 0, 4, 4, -64, 319, 0));
            for (int maxY : new int[]{255, 319}) {
                final int[] expected = BulkDensityScan.topSolidHeights(density, 0, 0, 64, 4, -64, maxY);
                for (int cells : new int[]{0, 4, 8, 12, 16}) {
                    final double[] millis = new double[3];
                    for (int run = 0; run < millis.length; run++) {
                        final long start = System.nanoTime();
                        final int[] actual = scanner.tryTopSolidHeightsWithBands(
                                0, 0, 64, 4, -64, maxY, cells);
                        millis[run] = (System.nanoTime() - start) / 1e6;
                        assertNotNull(actual);
                        assertArrayEquals(expected, actual, "maxY=" + maxY + " cells=" + cells);
                        assertTrue(scanner.usesGpuUpperGraph(), "upper kernel must not silently fall back");
                    }
                    Arrays.sort(millis);
                    System.out.printf("BANDS maxY=%d cells=%d: median %.3f ms, min %.3f ms, corners=%d, bands=%d%n",
                            maxY, cells, millis[1], millis[0], scanner.lastCornerPositions, scanner.lastBands);
                }
                final long[] defaultNanos = new long[3];
                for (int run = 0; run < defaultNanos.length; run++) {
                    final long start = System.nanoTime();
                    assertArrayEquals(expected, scanner.tryTopSolidHeights(0, 0, 64, 4, -64, maxY));
                    defaultNanos[run] = System.nanoTime() - start;
                }
                Arrays.sort(defaultNanos);
                System.out.printf("BANDS DEFAULT maxY=%d: median %.3f ms corners=%d bands=%d%n",
                        maxY, defaultNanos[1] / 1e6, scanner.lastCornerPositions, scanner.lastBands);
            }
        }
    }

    @Test
    void bandingTradeoffAcrossOriginsAndUnitSizes() {
        final var state = RandomState.createForTesting(lookup.lookupOrThrow(Registries.NOISE), 42L, overworld);
        final var scanner = GpuHeightScan26.create(state, overworld, true, true, true, false);
        Assumptions.assumeTrue(scanner != null, "Vulkan unavailable");
        try (scanner) {
            assertNotNull(scanner.tryTopSolidHeightsWithBands(0, 0, 4, 4, -64, 255, 0));
            final int[][] origins = {{-512, 256}, {1232, -568}, {-14400, -52800}};
            for (int[] origin : origins) {
                for (int pts : new int[]{4, 16, 32, 64}) {
                    final int stride = Math.max(4, 256 / pts);
                    final int[] expected = scanner.tryTopSolidHeightsWithBands(
                            origin[0], origin[1], pts, stride, -64, 255, 0);
                    assertNotNull(expected);
                    for (int cells : new int[]{0, 8, 12, 16}) {
                        final double[] millis = new double[3];
                        for (int run = 0; run < millis.length; run++) {
                            final long start = System.nanoTime();
                            final int[] actual = scanner.tryTopSolidHeightsWithBands(
                                    origin[0], origin[1], pts, stride, -64, 255, cells);
                            millis[run] = (System.nanoTime() - start) / 1e6;
                            assertNotNull(actual);
                            assertArrayEquals(expected, actual);
                            assertTrue(scanner.usesGpuUpperGraph());
                        }
                        Arrays.sort(millis);
                        System.out.printf("BAND-SIZES origin=%d,%d pts=%d cells=%d median=%.3f ms corners=%d bands=%d%n",
                                origin[0], origin[1], pts, cells, millis[1],
                                scanner.lastCornerPositions, scanner.lastBands);
                    }
                }
            }
        }
    }

    @Test
    void canceledScanDoesNotDisableScannerAndCloseIsTerminal() {
        final var state = RandomState.createForTesting(lookup.lookupOrThrow(Registries.NOISE), 42L, overworld);
        final var scanner = GpuHeightScan26.create(state, overworld, true, true, true, false);
        Assumptions.assumeTrue(scanner != null, "Vulkan unavailable");
        try {
            assertNull(scanner.tryTopSolidHeights(0, 0, 64, 4, -64, 319, () -> true));
            assertNotNull(scanner.tryTopSolidHeights(0, 0, 4, 4, -64, 255));
            scanner.close();
            scanner.close();
            assertNull(scanner.tryTopSolidHeights(0, 0, 4, 4, -64, 255));
        } finally {
            scanner.close();
        }
    }

    @Test
    void bandsRespectPartialCellsAndEmptyHeightRanges() {
        final var state = RandomState.createForTesting(lookup.lookupOrThrow(Registries.NOISE), 42L, overworld);
        final var density = state.samplersWithContext(SamplerContext.builder().enableCaches().build())
                .get(overworld.noiseRouter().finalDensity());
        final var scanner = GpuHeightScan26.create(state, overworld, true, true, true, false);
        Assumptions.assumeTrue(scanner != null, "Vulkan unavailable");
        try (scanner) {
            final int[][] ranges = {{-61, 251}, {65, 145}, {-8, -1}, {200, 207}, {64, 64}, {-64, -64}};
            for (int[] range : ranges) {
                final int[] expected = BulkDensityScan.topSolidHeights(
                        density, -512, 256, 8, 8, range[0], range[1]);
                for (int cells : new int[]{1, 4, 12}) {
                    final int[] actual = scanner.tryTopSolidHeightsWithBands(
                            -512, 256, 8, 8, range[0], range[1], cells);
                    assertNotNull(actual);
                    assertArrayEquals(expected, actual,
                            "range=" + Arrays.toString(range) + " cells=" + cells);
                    assertTrue(scanner.usesGpuUpperGraph());
                }
            }
        }
    }
}
