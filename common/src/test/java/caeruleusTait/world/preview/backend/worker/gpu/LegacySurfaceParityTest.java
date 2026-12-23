// Modified from original World Preview (https://modrinth.com/mod/world-preview).
// See CHANGES.md for details.
package caeruleusTait.world.preview.backend.worker.gpu;

import caeruleusTait.world.preview.backend.terrain.SurfaceEstimateField;
import net.minecraft.SharedConstants;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.registries.Registries;
import net.minecraft.data.registries.VanillaRegistries;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.levelgen.*;
import net.minecraft.world.level.levelgen.blending.Blender;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;

/** CPU-only tests: no compute context or GPU driver is opened. */
class LegacySurfaceParityTest {
    private static HolderLookup.Provider lookup;
    @BeforeAll static void bootstrap() {
        SharedConstants.tryDetectVersion();
        new caeruleusTait.world.preview.testing.MinecraftBootstrapExtension().beforeAll(null);
        lookup = VanillaRegistries.createLookup();
    }

    @Test void pointGraphAndCpuScanMatchRealNoiseChunkIncludingNegativeQuartSnap() {
        for (var key : List.of(NoiseGeneratorSettings.OVERWORLD, NoiseGeneratorSettings.AMPLIFIED,
                NoiseGeneratorSettings.LARGE_BIOMES, NoiseGeneratorSettings.NETHER, NoiseGeneratorSettings.END)) {
            var settings = lookup.lookupOrThrow(Registries.NOISE_SETTINGS).getOrThrow(key).value();
            for (long seed : new long[]{42, 10292992}) {
                var state = RandomState.create(settings, lookup.lookupOrThrow(Registries.NOISE), seed);
                var density = state.router().initialDensityWithoutJaggedness();
                var reference = SurfaceEstimateField.wrapLegacyDensity(density);
                final DensityGraph graph;
                if (key.equals(NoiseGeneratorSettings.END)) {
                    assertThrows(IllegalStateException.class,
                            () -> DensityGraph.buildLegacySurface(density, settings.noiseSettings()),
                            "EndIslandDensityFunction is not supported by the existing GPU graph");
                    graph = null;
                } else {
                    graph = DensityGraph.buildLegacySurface(density, settings.noiseSettings());
                    assertTrue(graph.gpuRenderable());
                    assertTrue(graph.nodes().stream().noneMatch(n -> n.kind == DensityGraph.Kind.INTERPOLATED));
                }
                for (int[] origin : new int[][]{{0, 0}, {-512, 256}, {1232, -568}}) {
                    var noise = settings.noiseSettings();
                    NoiseChunk chunk = new NoiseChunk(16 / noise.getCellWidth(), state, origin[0], origin[1], noise,
                            DensityFunctions.BeardifierMarker.INSTANCE, settings,
                            (x, y, z) -> new Aquifer.FluidStatus(Integer.MIN_VALUE, Blocks.AIR.defaultBlockState()), Blender.empty());
                    for (int dx : new int[]{0, 3, 4, 15}) {
                        int x = origin[0] + dx, z = origin[1] + 3;
                        int expected = chunk.preliminarySurfaceLevel(x, z);
                        assertEquals(expected, SurfaceEstimateField.legacySurfaceLevel(reference, noise, x, z, () -> false),
                                "CPU " + key + " seed=" + seed + " at " + x + "," + z);
                        if (graph == null) continue; // CPU/vanilla parity above still covers unsupported presets.
                        int actual = Integer.MAX_VALUE;
                        for (int y = noise.minY() + noise.height(); y >= noise.minY(); y -= noise.getCellHeight()) {
                            if (DensityGraph.evalNode(graph.root(), x & ~3, y, z & ~3) > 0.390625) { actual = y; break; }
                        }
                        assertEquals(expected, actual, "point graph " + key + " seed=" + seed);
                    }
                }
            }
        }
    }

    @Test void generatedKernelKeepsThresholdInclusiveBoundsAndAmbiguityFlag() {
        var noise = NoiseSettings.create(-64, 384, 1, 2);
        var graph = DensityGraph.buildLegacySurface(DensityFunctions.yClampedGradient(-64, 320, 1, 0), noise);
        String glsl = GlslGenerator.generateLegacySurfaceGrid(graph.root()).glsl();
        assertTrue(glsl.contains("density > 0.390625"));
        assertTrue(glsl.contains("abs(density - 0.390625) < 0.0001"));
        assertTrue(glsl.contains("y >= int(inBuf.pos[5])"));
        assertTrue(glsl.contains("x &= ~3; z &= ~3"));
    }

    @Test void uncertainAndNonfiniteGpuValuesUseCpuThresholdNotZero() {
        var noise = NoiseSettings.create(-64, 384, 1, 2);
        var density = SurfaceEstimateField.wrapLegacyDensity(DensityFunctions.constant(0.390625));
        assertTrue(Float.isNaN(GpuSurfaceSampler.correctedValue(density, noise, -1, -1, 320, 1, () -> false)));
        assertTrue(Float.isNaN(GpuSurfaceSampler.correctedValue(density, noise, 0, 0, Float.NaN, 0, () -> false)));
        assertEquals(64, GpuSurfaceSampler.correctedValue(density, noise, 0, 0, 64, 0, () -> false));
        var hit = SurfaceEstimateField.wrapLegacyDensity(DensityFunctions.constant(Math.nextUp(0.390625)));
        assertEquals(320, GpuSurfaceSampler.correctedValue(hit, noise, 0, 0, Float.POSITIVE_INFINITY, 0, () -> false));
    }
}
