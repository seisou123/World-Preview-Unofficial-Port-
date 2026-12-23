// Modified from original World Preview (https://modrinth.com/mod/world-preview).
// See CHANGES.md for details.
package caeruleusTait.world.preview.backend.worker.gpu;

import net.minecraft.SharedConstants;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.registries.Registries;
import net.minecraft.data.registries.VanillaRegistries;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.RandomState;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Validates the banded two-pass scan against the streaming scan and the real
 * {@code NoiseChunk} path. The banded scan reuses the streaming kernel's float
 * ramp and packed height/uncertainty word, so both must agree exactly.
 */
class GpuBandedScan262Test {
    private static HolderLookup.Provider lookup;
    private static NoiseGeneratorSettings overworld;

    @BeforeAll
    static void bootstrap() {
        try {
            SharedConstants.tryDetectVersion();
            Bootstrap.bootStrap();
            lookup = VanillaRegistries.createLookup();
            overworld = lookup.lookupOrThrow(Registries.NOISE_SETTINGS)
                    .getOrThrow(NoiseGeneratorSettings.OVERWORLD).value();
        } catch (Throwable t) {
            Assumptions.abort("Worldgen bootstrap unavailable in this headless test env: " + t);
        }
    }

    private static RandomState state(long seed) {
        return RandomState.create(overworld, lookup.lookupOrThrow(Registries.NOISE), seed);
    }

    private static GpuHeightScan262 scanner(RandomState state) {
        return GpuHeightScan262.create(state, overworld);
    }

    @Test
    void bandedHeightsMatchVanillaAndStreaming() throws Exception {
        final RandomState state = state(42L);
        final GpuHeightScan262 scanner = scanner(state);
        Assumptions.assumeTrue(scanner != null, "Vulkan unavailable");
        try (scanner) {
            Assumptions.assumeTrue(scanner.hasBandedScan(), "banded kernels unavailable");
            // The streaming scan is the reference the existing tests already
            // validate against NoiseChunk bit for bit.
            final int[] streamed = scanner.tryTopSolidHeightsWithBands(
                    0, 0, 64, 4, -64, 255, 0);
            assertNotNull(streamed);
            for (int cells : new int[]{4, 12}) {
                final int[] banded = scanner.tryTopSolidHeightsWithBands(
                        0, 0, 64, 4, -64, 255, cells);
                assertNotNull(banded);
                assertTrue(scanner.lastBands > 0, "banded scan must run");
                assertArrayEquals(streamed, banded, "cells=" + cells);
            }
            // One full vanilla comparison at the production unit size.
            final int[] vanilla = DensityGraph262Test.noiseChunkHeights(
                    overworld, state, 0, 0, 16, 64, 4, -64, 255);
            assertArrayEquals(vanilla, scanner.tryTopSolidHeightsWithBands(
                    0, 0, 64, 4, -64, 255, 12));
        }
    }

    @Test
    void bandedMatchesStreamingAcrossRangesAndOrigins() {
        final GpuHeightScan262 scanner = scanner(state(42L));
        Assumptions.assumeTrue(scanner != null, "Vulkan unavailable");
        try (scanner) {
            Assumptions.assumeTrue(scanner.hasBandedScan(), "banded kernels unavailable");
            final int[][] origins = {{0, 0}, {-512, 256}, {1232, -568}};
            final int[][] ranges = {{-64, 319}, {-64, 255}, {-61, 251}, {200, 319},
                    {-64, -1}, {-8, 20}, {64, 64}, {-64, -64}};
            for (int[] origin : origins) {
                for (int[] range : ranges) {
                    final int[] expected = scanner.tryTopSolidHeightsWithBands(
                            origin[0], origin[1], 64, 4, range[0], range[1], 0);
                    assertNotNull(expected, "streaming origin=" + Arrays.toString(origin)
                            + " range=" + Arrays.toString(range));
                    for (int cells : new int[]{1, 8, 12}) {
                        final int[] actual = scanner.tryTopSolidHeightsWithBands(
                                origin[0], origin[1], 64, 4, range[0], range[1], cells);
                        assertNotNull(actual);
                        assertArrayEquals(expected, actual,
                                "origin=" + Arrays.toString(origin)
                                        + " range=" + Arrays.toString(range)
                                        + " cells=" + cells);
                    }
                }
            }
        }
    }

    @Test
    void bandedMatchesStreamingOnRectangularExports() {
        final GpuHeightScan262 scanner = scanner(state(42L));
        Assumptions.assumeTrue(scanner != null, "Vulkan unavailable");
        try (scanner) {
            Assumptions.assumeTrue(scanner.hasBandedScan(), "banded kernels unavailable");
            final int[][] shapes = {{2048, 1}, {128, 32}, {4096, 1}};
            for (int[] shape : shapes) {
                for (int[] origin : new int[][]{{0, 0}, {1232, -568}}) {
                    final int width = shape[0];
                    final int height = shape[1];
                    final int[] expected = scanner.tryTopSolidHeightGridWithBands(
                            origin[0], origin[1], width, height, 4, -64, 255, 0);
                    assertNotNull(expected);
                    final int[] actual = scanner.tryTopSolidHeightGridWithBands(
                            origin[0], origin[1], width, height, 4, -64, 255, 12);
                    assertNotNull(actual);
                    assertTrue(scanner.lastBands > 0,
                            "shape=" + Arrays.toString(shape));
                    assertArrayEquals(expected, actual,
                            "shape=" + Arrays.toString(shape)
                                    + " origin=" + Arrays.toString(origin));
                }
            }
        }
    }

    @Test
    void bandOnlyScannerMatchesStreamingAndVanilla() throws Exception {
        final RandomState state = state(42L);
        final GpuHeightScan262 streaming = scanner(state);
        final GpuHeightScan262 banded = GpuHeightScan262.create(state, overworld, false);
        Assumptions.assumeTrue(streaming != null, "Vulkan unavailable");
        Assumptions.assumeTrue(banded != null, "banded kernels unavailable");
        try (streaming; banded) {
            assertTrue(streaming.hasStreamingScan());
            assertTrue(banded.hasBandedScan());
            assertTrue(!banded.hasStreamingScan(), "streaming must be disabled");
            for (int pts : new int[]{16, 64}) {
                final int[] expected = streaming.tryTopSolidHeights(0, 0, pts, 4, -64, 255);
                final int[] actual = banded.tryTopSolidHeights(0, 0, pts, 4, -64, 255);
                assertNotNull(expected);
                assertNotNull(actual, "pts=" + pts);
                assertTrue(banded.lastBands > 0, "banded fallback must run for pts=" + pts);
                assertArrayEquals(expected, actual, "pts=" + pts);
            }
            final int[] vanilla = DensityGraph262Test.noiseChunkHeights(
                    overworld, state, -512, 256, 16, 64, 4, -64, 319);
            assertArrayEquals(vanilla,
                    banded.tryTopSolidHeights(-512, 256, 64, 4, -64, 319));
        }
    }

    @Test
    void bandedCanceledScanDoesNotDisableScanner() {
        final GpuHeightScan262 scanner = scanner(state(42L));
        Assumptions.assumeTrue(scanner != null, "Vulkan unavailable");
        try (scanner) {
            Assumptions.assumeTrue(scanner.hasBandedScan(), "banded kernels unavailable");
            assertNull(scanner.tryTopSolidHeights(0, 0, 64, 4, -64, 255, () -> true));
            assertNotNull(scanner.tryTopSolidHeightsWithBands(0, 0, 64, 4, -64, 255, 12));
        }
    }

    @Test
    void benchmarkBanding() {
        final GpuHeightScan262 scanner = scanner(state(42L));
        Assumptions.assumeTrue(scanner != null, "Vulkan unavailable");
        try (scanner) {
            Assumptions.assumeTrue(scanner.hasBandedScan(), "banded kernels unavailable");
            final List<Integer> cellsList = List.of(4, 8, 12, 16);
            for (int maxY : new int[]{255, 319}) {
                final double[] streamMillis = new double[5];
                for (int run = 0; run < streamMillis.length; run++) {
                    final long start = System.nanoTime();
                    assertNotNull(scanner.tryTopSolidHeightsWithBands(
                            0, 0, 64, 4, -64, maxY, 0));
                    streamMillis[run] = (System.nanoTime() - start) / 1e6;
                }
                Arrays.sort(streamMillis);
                System.out.printf("BANDS262 maxY=%d streaming median=%.3f ms min=%.3f ms%n",
                        maxY, streamMillis[2], streamMillis[0]);
                for (int cells : cellsList) {
                    final double[] millis = new double[5];
                    for (int run = 0; run < millis.length; run++) {
                        final long start = System.nanoTime();
                        assertNotNull(scanner.tryTopSolidHeightsWithBands(
                                0, 0, 64, 4, -64, maxY, cells));
                        millis[run] = (System.nanoTime() - start) / 1e6;
                    }
                    Arrays.sort(millis);
                    System.out.printf("BANDS262 maxY=%d cells=%d median=%.3f ms min=%.3f ms"
                                    + " bands=%d columns=%d gpuNanos=%d%n",
                            maxY, cells, millis[2], millis[0], scanner.lastBands,
                            scanner.lastBandColumns, scanner.lastGpuNanos);
                }
            }
            // The default policy only reaches the banded scan for 2048..4095
            // columns and for rectangular exports; measure those directly.
            for (int pts : new int[]{46, 48, 64}) {
                final double[] streamMillis = new double[5];
                final double[] bandMillis = new double[5];
                for (int run = 0; run < streamMillis.length; run++) {
                    final long start = System.nanoTime();
                    assertNotNull(scanner.tryTopSolidHeightsWithBands(
                            0, 0, pts, 4, -64, 255, 0));
                    streamMillis[run] = (System.nanoTime() - start) / 1e6;
                    final long bandStart = System.nanoTime();
                    assertNotNull(scanner.tryTopSolidHeightsWithBands(
                            0, 0, pts, 4, -64, 255, 12));
                    bandMillis[run] = (System.nanoTime() - bandStart) / 1e6;
                }
                Arrays.sort(streamMillis);
                Arrays.sort(bandMillis);
                System.out.printf("BANDS262 pts=%d streaming median=%.3f ms banded median=%.3f ms%n",
                        pts, streamMillis[2], bandMillis[2]);
            }
            for (int[] shape : new int[][]{{2048, 1}, {4096, 1}, {8192, 1}, {512, 32}}) {
                for (int maxY : new int[]{255, 319}) {
                    final double[] streamMillis = new double[3];
                    final double[] bandMillis = new double[3];
                    for (int run = 0; run < streamMillis.length; run++) {
                        final long start = System.nanoTime();
                        assertNotNull(scanner.tryTopSolidHeightGridWithBands(
                                0, 0, shape[0], shape[1], 4, -64, maxY, 0));
                        streamMillis[run] = (System.nanoTime() - start) / 1e6;
                        final long bandStart = System.nanoTime();
                        assertNotNull(scanner.tryTopSolidHeightGridWithBands(
                                0, 0, shape[0], shape[1], 4, -64, maxY, 12));
                        bandMillis[run] = (System.nanoTime() - bandStart) / 1e6;
                    }
                    Arrays.sort(streamMillis);
                    Arrays.sort(bandMillis);
                    System.out.printf("BANDS262 export=%sx%d maxY=%d streaming median=%.3f ms"
                                    + " banded median=%.3f ms bands=%d%n",
                            shape[0], shape[1], maxY, streamMillis[1], bandMillis[1],
                            scanner.lastBands);
                }
            }
        }
    }
}
