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


import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Lane splitting targets under-occupied small work units. */
class GpuStreamingSmallUnitTest {
    private static HolderLookup.Provider lookup;
    private static NoiseGeneratorSettings settings;

    @BeforeAll
    static void bootstrap() {
        try {
            SharedConstants.tryDetectVersion();
            Bootstrap.bootStrap();
            lookup = VanillaRegistries.createWorldLookup();
            settings = lookup.lookupOrThrow(Registries.NOISE_SETTINGS)
                    .getOrThrow(NoiseGeneratorSettings.OVERWORLD).value();
        } catch (Throwable t) {
            Assumptions.abort("Worldgen bootstrap unavailable in this headless test env: " + t);
        }
    }

    @Test
    void scannerPolicyUsesLanesOnlyForSmallUnits() {
        final var state = RandomState.createForTesting(lookup.lookupOrThrow(Registries.NOISE), 10292992L, settings);
        final var staged = GpuHeightScan26.create(state, settings, true, true, true, false);
        final var scanner = GpuHeightScan26.create(state, settings, true, true, true, true);
        Assumptions.assumeTrue(staged != null, "Vulkan unavailable");
        try (staged; scanner) {
            assertNotNull(scanner);
            assertTrue(scanner.hasStreamingScan());
            for (int pts : new int[]{16, 32, 64}) {
                for (int[] range : new int[][]{{-64, 255}, {200, 319}}) {
                    final int[] expected = staged.tryTopSolidHeights(0, 0, pts, 4, range[0], range[1]);
                    final int[] actual = scanner.tryTopSolidHeights(0, 0, pts, 4, range[0], range[1]);
                    assertArrayEquals(expected, actual, "pts=" + pts + " range="
                            + range[0] + ".." + range[1]);
                    assertTrue(scanner.lastStreaming, "fusion must run");
                    final int expectedLanes = pts <= 16 ? 8 : (pts <= 32 ? 4 : 1);
                    org.junit.jupiter.api.Assertions.assertEquals(expectedLanes,
                            scanner.lastStreamingLanes, "pts=" + pts);
                }
            }
            final int[] singleStaged = staged.tryTopSolidHeights(0, 0, 16, 4, 64, 64);
            final int[] singleActual = scanner.tryTopSolidHeights(0, 0, 16, 4, 64, 64);
            assertArrayEquals(singleStaged, singleActual);
            assertFalse(scanner.lastStreaming, "single-cell ranges keep staged parallelism");
        }
    }

    @Test
    void failedLaneCompilationFallsBackToStaged() {
        final var state = RandomState.createForTesting(lookup.lookupOrThrow(Registries.NOISE), 42L, settings);
        final var graph = DensityGraph26.build(state, settings.noiseRouter().finalDensity());
        final var interpolations = GpuHeightScan26.outermostInterpolations(graph);
        for (int i = 0; i < interpolations.size(); i++) interpolations.get(i).gpuRootIndex = i;
        final var fillers = interpolations.stream().map(n -> n.in.get(0)).toList();
        final var kernel = GlslGenerator26.generateCornerGrid(fillers, true);
        final var upper = GlslGenerator26.generateUpperScan(interpolations, graph.root());
        final var columnCache = GlslGenerator26.generateColumnCachedGrid(
                fillers, GlslGenerator26.yInvariantNodes(kernel.nodes()));
        final var invalid = new GlslGenerator26.Kernel(
                "#version 450\n#error lane scan test failure\nvoid main() {}\n",
                kernel.layerBytes(), kernel.layerCount(), kernel.nodeCount(), kernel.nodes());
        final var gpu = VulkanGpu.createOrNull();
        Assumptions.assumeTrue(gpu != null, "Vulkan unavailable");
        final var staged = GpuHeightScan26.create(state, settings, true, true, true, false);
        Assumptions.assumeTrue(staged != null, "Vulkan unavailable");
        try (gpu; staged;
             var scanner = new GpuHeightScan26(gpu, graph, interpolations, kernel, upper,
                     columnCache, null, invalid, null)) {
            final int[] expected = staged.tryTopSolidHeights(0, 0, 16, 4, -64, 319);
            final int[] actual = scanner.tryTopSolidHeights(0, 0, 16, 4, -64, 319);
            assertArrayEquals(expected, actual);
            assertFalse(scanner.lastStreaming);
            assertTrue(scanner.hasColumnCache());
            assertTrue(scanner.usesGpuUpperGraph());
            assertTrue(gpu.isAvailable());
        }
    }
}
