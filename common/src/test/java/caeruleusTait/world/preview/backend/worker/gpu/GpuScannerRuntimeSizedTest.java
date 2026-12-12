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

import java.util.ArrayList;
import java.util.List;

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
        final RandomState state = RandomState.create(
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
}
