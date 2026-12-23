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
import net.minecraft.world.level.levelgen.densityfunction.DensitySamplerSet;
import net.minecraft.world.level.levelgen.densityfunction.SamplerContext;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/**
 * Timings and correctness for a production-sized heightmap unit: 16 chunks =
 * 256x256 blocks, FullQuart stride 4 = 64x64 columns.
 */
class GpuScannerRuntimeSizedTest {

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
    void productionSizedUnit() {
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
            final int pts = 64;
            final int stride = 4;

            // Warm up JIT and the Vulkan pipeline with a 16-column scan.
            scanner.tryTopSolidHeights(0, 0, 4, stride, minY, maxY);

            final long expectedStart = System.nanoTime();
            final int[] expected = BulkDensityScan.topSolidHeights(
                    density, 0, 0, pts, stride, minY, maxY);
            final long expectedEnd = System.nanoTime();

            final long actualStart = System.nanoTime();
            final int[] actual = scanner.tryTopSolidHeights(0, 0, pts, stride, minY, maxY);
            final long actualEnd = System.nanoTime();
            assertNotNull(actual, "GPU scanner returned null");

            int mismatches = 0;
            for (int i = 0; i < expected.length; i++) {
                if (expected[i] != actual[i]) {
                    mismatches++;
                    if (mismatches <= 12) {
                        System.out.println("SIZED mismatch column=" + (i / pts) + "," + (i % pts)
                                + " expected=" + expected[i] + " actual=" + actual[i]);
                    }
                }
            }
            System.out.printf(
                    "SIZED unit: %d columns, %d mismatches; CPU bulk %.1f ms, GPU+upper %.1f ms"
                            + " (GPU %.1f ms, stagedCorners=%d, bands=%d, streaming=%s, upper=%s)%n",
                    expected.length, mismatches, (expectedEnd - expectedStart) / 1e6,
                    (actualEnd - actualStart) / 1e6,
                    scanner.lastGpuNanos / 1e6, scanner.lastCornerPositions, scanner.lastBands,
                    scanner.lastStreaming, scanner.usesGpuUpperGraph() ? "gpu" : "cpu");
            assertEquals(0, mismatches, "production-sized GPU scan must match BulkDensityScan");
        } finally {
            scanner.close();
        }
    }

    @Test
    void benchmarkProductionSizedScanAbba() {
        Assumptions.assumeTrue(Boolean.getBoolean("worldpreview.heightScanBench"),
                "explicit height scan benchmark only");
        final int repeats = Integer.getInteger("worldpreview.heightScanBenchRepeats", 15);
        if (repeats < 15) {
            throw new IllegalArgumentException("height scan benchmark requires at least 15 ABBA blocks");
        }

        final RandomState state = RandomState.createForTesting(
                lookup.lookupOrThrow(Registries.NOISE), SEED, overworld);
        final long createStart = System.nanoTime();
        final GpuHeightScan26 scanner = GpuHeightScan26.create(state, overworld);
        final long scannerCreateNanos = System.nanoTime() - createStart;
        Assumptions.assumeTrue(scanner != null, "Vulkan GPU scanner unavailable");

        try {
            final DensitySamplerSet samplers = state.samplersWithContext(
                    SamplerContext.builder().enableCaches().build());
            final var density = samplers.get(overworld.noiseRouter().finalDensity());
            final int minY = overworld.noiseSettings().minY();
            final int maxY = minY + overworld.noiseSettings().height() - 1;
            final int pts = 64;
            final int stride = 4;
            final int columns = pts * pts;
            final int[] expected = BulkDensityScan.topSolidHeights(
                    density, 0, 0, pts, stride, minY, maxY);

            // This first full-size call observes a cold application pipeline in this JVM.
            final long coldStart = System.nanoTime();
            final int[] cold = scanner.tryTopSolidHeights(0, 0, pts, stride, minY, maxY);
            final long coldNanos = System.nanoTime() - coldStart;
            assertNotNull(cold, "GPU scanner returned null");
            assertArrayEquals(expected, cold, "cold production-sized GPU scan must match CPU");
            System.out.printf("HEIGHTSCAN-BENCH mode=cold points=%d scannerCreateNs=%d scanNs=%d"
                            + " gpuDispatchNs=%d path=%s parity=true%n",
                    columns, scannerCreateNanos, coldNanos, scanner.lastGpuNanos, scanPath(scanner));

            // Warm both CPU and the exact 64x64 GPU route before interleaved measurements.
            final int[] cpuWarmup = BulkDensityScan.topSolidHeights(
                    density, 0, 0, pts, stride, minY, maxY);
            assertArrayEquals(expected, cpuWarmup, "CPU warmup must match reference");
            final int[] gpuWarmup = scanner.tryTopSolidHeights(0, 0, pts, stride, minY, maxY);
            assertNotNull(gpuWarmup, "GPU warmup returned null");
            assertArrayEquals(expected, gpuWarmup, "GPU warmup must match CPU");

            final long[] cpuTimes = new long[repeats * 2];
            final long[] gpuTimes = new long[repeats * 2];
            final long[] gpuDispatchTimes = new long[repeats * 2];
            final String measuredPath = scanPath(scanner);
            System.out.printf("HEIGHTSCAN-BENCH workload seed=%d minX=0 minZ=0 pointsPerAxis=%d"
                            + " stride=%d minY=%d maxY=%d warmupPath=%s%n",
                    SEED, pts, stride, minY, maxY, measuredPath);
            for (int block = 0; block < repeats; block++) {
                final boolean cpuFirst = (block & 1) == 0;
                for (int position = 0; position < 4; position++) {
                    final boolean runCpu = cpuFirst ? position == 0 || position == 3
                            : position == 1 || position == 2;
                    if (runCpu) {
                        final long start = System.nanoTime();
                        final int[] actual = BulkDensityScan.topSolidHeights(
                                density, 0, 0, pts, stride, minY, maxY);
                        final long elapsed = System.nanoTime() - start;
                        assertArrayEquals(expected, actual, "CPU ABBA scan must match reference");
                        final int sample = block * 2 + (position == 0 || position == 1 ? 0 : 1);
                        cpuTimes[sample] = elapsed;
                        System.out.printf("HEIGHTSCAN-BENCH mode=warm block=%d order=%s sample=CPU"
                                        + " scanNs=%d parity=true%n",
                                block, positionName(position), elapsed);
                    } else {
                        final long start = System.nanoTime();
                        final int[] actual = scanner.tryTopSolidHeights(
                                0, 0, pts, stride, minY, maxY);
                        final long elapsed = System.nanoTime() - start;
                        assertNotNull(actual, "GPU ABBA scan returned null");
                        assertArrayEquals(expected, actual, "GPU ABBA scan must match CPU");
                        final int sample = block * 2 + (position == 0 || position == 1 ? 0 : 1);
                        gpuTimes[sample] = elapsed;
                        gpuDispatchTimes[sample] = scanner.lastGpuNanos;
                        final String actualPath = scanPath(scanner);
                        assertEquals(measuredPath, actualPath, "GPU benchmark route changed after warmup");
                        System.out.printf("HEIGHTSCAN-BENCH mode=warm block=%d order=%s sample=GPU"
                                        + " scanNs=%d gpuDispatchNs=%d path=%s parity=true%n",
                                block, positionName(position), elapsed, scanner.lastGpuNanos, actualPath);
                    }
                }
            }

            final double cpuMedianMs = medianNanos(cpuTimes) / 1e6;
            final double gpuMedianMs = medianNanos(gpuTimes) / 1e6;
            final double dispatchMedianMs = medianNanos(gpuDispatchTimes) / 1e6;
            System.out.printf("HEIGHTSCAN-BENCH mode=warm-summary points=%d abbaBlocks=%d"
                            + " cpuP50=%.3fms gpuP50=%.3fms gpuDispatchP50=%.3fms"
                            + " ratio=%.3f path=%s parity=all%n",
                    columns, repeats, cpuMedianMs, gpuMedianMs, dispatchMedianMs,
                    gpuMedianMs / cpuMedianMs, measuredPath);
        } finally {
            scanner.close();
        }
    }

    private static String positionName(int position) {
        return switch (position) {
            case 0 -> "A";
            case 1 -> "B";
            case 2 -> "B";
            default -> "A";
        };
    }

    private static String scanPath(GpuHeightScan26 scanner) {
        if (scanner.lastStreaming) {
            return "streaming-lanes-" + scanner.lastStreamingLanes;
        }
        if (scanner.lastBands > 0) {
            return "banded-" + scanner.lastBands;
        }
        return "staged";
    }

    private static long medianNanos(long[] values) {
        final long[] sorted = values.clone();
        java.util.Arrays.sort(sorted);
        return (sorted[(sorted.length - 1) / 2] + sorted[sorted.length / 2]) / 2;
    }
}
