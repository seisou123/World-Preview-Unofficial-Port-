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
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/**
 * Regression test for concurrent heightmap workers sharing one scanner.
 *
 * <p>Pass 1 and pass 2 share a single {@code VkQueue} and command pool. Before
 * {@code VulkanGpu.dispatchScan} used the same monitor as the pass-1 dispatch,
 * two workers could reset the command pool and submit on the queue at the same
 * time; the driver reported {@code VK_ERROR_DEVICE_LOST} in game.</p>
 */
class GpuScannerConcurrencyTest {

    private static final long SEED = 10292992L;
    private static final int THREADS = 8;
    private static final int ROUNDS = 3;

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
    void concurrentScansStayExact() throws Exception {
        final RandomState state = RandomState.createForTesting(
                lookup.lookupOrThrow(Registries.NOISE), SEED, overworld);
        final DensityFunction root = overworld.noiseRouter().finalDensity();
        final GpuHeightScan26 scanner = GpuHeightScan26.create(state, overworld, true);
        Assumptions.assumeTrue(scanner != null, "Vulkan GPU scanner unavailable");

        try {
            final DensitySamplerSet samplers = state.samplersWithContext(
                    SamplerContext.builder().enableCaches().build());
            final var density = samplers.get(root);
            final int minY = overworld.noiseSettings().minY();
            final int maxY = minY + overworld.noiseSettings().height() - 1;
            final int pts = 8;
            final int stride = 8;
            final int[][] origins = {
                    {0, 0}, {-64, 32}, {128, -128}, {-512, 256},
                    {256, 512}, {-32, -32}, {64, 64}, {1024, -1024}
            };

            scanner.tryTopSolidHeights(0, 0, 4, 4, minY, maxY);

            final int[][] expected = new int[origins.length][];
            for (int i = 0; i < origins.length; i++) {
                expected[i] = BulkDensityScan.topSolidHeights(
                        density, origins[i][0], origins[i][1], pts, stride, minY, maxY);
            }

            final ExecutorService pool = Executors.newFixedThreadPool(THREADS);
            try {
                final List<Future<int[]>> futures = new ArrayList<>();
                for (int round = 0; round < ROUNDS; round++) {
                    final int bandCells = round % 2 == 0 ? 4 : 0;
                    for (int i = 0; i < origins.length; i++) {
                        final int originIndex = i;
                        futures.add(pool.submit(() -> scanner.tryTopSolidHeightsWithBands(
                                origins[originIndex][0], origins[originIndex][1],
                                pts, stride, minY, maxY, bandCells)));
                    }
                }
                int checked = 0;
                for (int i = 0; i < futures.size(); i++) {
                    final int originIndex = i % origins.length;
                    final int[] actual = futures.get(i).get(120, TimeUnit.SECONDS);
                    assertNotNull(actual, "concurrent GPU scan returned null (device lost?)");
                    assertEquals(expected[originIndex].length, actual.length);
                    assertArrayEquals(expected[originIndex], actual,
                            "origin " + origins[originIndex][0] + "," + origins[originIndex][1]);
                    checked += actual.length;
                }
                System.out.printf("CONCURRENT: %d scans, %d columns, 0 mismatches%n",
                        futures.size(), checked);
            } finally {
                pool.shutdownNow();
            }
        } finally {
            scanner.close();
        }
    }
}