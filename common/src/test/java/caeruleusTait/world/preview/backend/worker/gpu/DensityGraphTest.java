// Modified from original World Preview (https://modrinth.com/mod/world-preview).
// See CHANGES.md for details.
package caeruleusTait.world.preview.backend.worker.gpu;

import net.minecraft.SharedConstants;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.registries.Registries;
import net.minecraft.data.registries.VanillaRegistries;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.Aquifer;
import net.minecraft.world.level.levelgen.DensityFunctions;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.levelgen.NoiseChunk;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.NoiseSettings;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.blending.Blender;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.Predicate;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Validates the 26.1.2 explicit op graph against the real {@link NoiseChunk}
 * height path: same cell loop, same empty-aquifer block rule, top solid block
 * per column. Runs before any GPU work so a graph bug is not hidden behind
 * float rounding.
 */
class DensityGraphTest {
    private static HolderLookup.Provider lookup;

    @BeforeAll
    static void bootstrap() {
        try {
            SharedConstants.tryDetectVersion();
            Bootstrap.bootStrap();
            lookup = VanillaRegistries.createLookup();
        } catch (Throwable t) {
            Assumptions.abort("Worldgen bootstrap unavailable in this headless test env: " + t);
        }
    }

    @Test
    void graphHeightsMatchNoiseChunk() throws Exception {
        for (var key : List.of(NoiseGeneratorSettings.OVERWORLD, NoiseGeneratorSettings.AMPLIFIED,
                NoiseGeneratorSettings.LARGE_BIOMES)) {
            final var settings = lookup.lookupOrThrow(Registries.NOISE_SETTINGS).getOrThrow(key).value();
            for (long seed : new long[]{10292992L, 42L}) {
                final var state = RandomState.create(settings, lookup.lookupOrThrow(Registries.NOISE), seed);
                final var graph = DensityGraph.build(
                        state.router().finalDensity(), settings.noiseSettings());
                System.out.printf("GRAPH261 settings=%s seed=%d nodes=%d kinds=%s gpu=%s%n",
                        key, seed, graph.nodes().size(), census(graph), graph.gpuRenderable());
                final int pts = 16;
                final int stride = 4;
                final int numChunks = (pts * stride) / 16;
                for (int[] origin : new int[][]{{0, 0}, {-512, 256}, {1232, -568}}) {
                    for (int[] range : new int[][]{{-64, 319}, {-61, 251}, {200, 319}, {-64, -1}}) {
                        final int[] expected = noiseChunkHeights(settings, state, origin[0], origin[1],
                                numChunks, pts, stride, range[0], range[1]);
                        final int[] actual = graphHeights(graph, origin[0], origin[1], pts, stride,
                                range[0], range[1]);
                        assertArrayEquals(expected, actual,
                                "settings=" + key + " seed=" + seed
                                        + " origin=" + Arrays.toString(origin)
                                        + " range=" + Arrays.toString(range));
                    }
                }
            }
        }
    }

    /**
     * 26.1.2 keeps {@code BlendDensity} as a class; the graph treats its single
     * density-function field as the identity (the preview always runs with an
     * empty blender, where vanilla's transform is a no-op).
     */
    @Test
    void blendDensityWrapperIsTransparent() {
        final var settings = lookup.lookupOrThrow(Registries.NOISE_SETTINGS)
                .getOrThrow(NoiseGeneratorSettings.OVERWORLD).value();
        final var reference = DensityFunctions.blendDensity(DensityFunctions.constant(0.25));
        final var graph = DensityGraph.buildPoint(reference, settings.noiseSettings());
        for (int[] point : new int[][]{{0, 0, 0}, {7, -13, 21}, {-100, 64, 97}}) {
            assertEquals(reference.compute(new net.minecraft.world.level.levelgen.DensityFunction
                            .SinglePointContext(point[0], point[1], point[2])),
                    graph.evalNode(graph.root(), point[0], point[1], point[2]), 0.0,
                    "blend density point " + Arrays.toString(point));
        }
    }

    /**
     * The caves preset uses a different height span than the overworld; the
     * graph builder must still accept its router (no WeirdScaledSampler there).
     */
    @Test
    void cavesPresetBuilds() {
        final var settings = lookup.lookupOrThrow(Registries.NOISE_SETTINGS)
                .getOrThrow(NoiseGeneratorSettings.CAVES).value();
        final var state = RandomState.create(settings, lookup.lookupOrThrow(Registries.NOISE), 42L);
        final var graph = DensityGraph.build(state.router().finalDensity(), settings.noiseSettings());
        org.junit.jupiter.api.Assertions.assertTrue(graph.gpuRenderable());
    }

    /**
     * The overworld router carries a {@code WeirdScaledSampler}, a node the
     * 26.2 stack never had; a graph that silently ignored it would produce
     * wrong heights, so the census must show it classified as WEIRD_SCALED.
     */
    @Test
    void weirdScaledSamplersAreClassified() {
        final var settings = lookup.lookupOrThrow(Registries.NOISE_SETTINGS)
                .getOrThrow(NoiseGeneratorSettings.OVERWORLD).value();
        final var state = RandomState.create(settings, lookup.lookupOrThrow(Registries.NOISE), 42L);
        final var graph = DensityGraph.build(state.router().finalDensity(), settings.noiseSettings());
        long count = graph.nodes().stream().filter(n -> n.kind == DensityGraph.Kind.WEIRD_SCALED).count();
        org.junit.jupiter.api.Assertions.assertTrue(count > 0, "expected weird_scaled_sampler nodes");
        for (DensityGraph.Node node : graph.nodes()) {
            if (node.kind == DensityGraph.Kind.WEIRD_SCALED) {
                org.junit.jupiter.api.Assertions.assertTrue(
                        "type_1".equals(node.mode) || "type_2".equals(node.mode), node.mode);
            }
        }
    }

    static int[] graphHeights(DensityGraph graph, int minX, int minZ, int pts, int stride,
                              int minY, int maxY) {
        final int[] heights = new int[pts * pts];
        Arrays.fill(heights, Integer.MIN_VALUE);
        int index = 0;
        final var evaluator = new DensityGraph.Evaluator();
        for (int ix = 0; ix < pts; ix++) {
            for (int iz = 0; iz < pts; iz++) {
                final int x = minX + ix * stride;
                final int z = minZ + iz * stride;
                for (int y = maxY; y >= minY; y--) {
                    if (evaluator.eval(graph.root(), x, y, z) > 0.0) {
                        heights[index] = y + 1;
                        break;
                    }
                }
                index++;
            }
        }
        return heights;
    }

    /**
     * The CPU reference: {@code NoiseChunk}'s own cell loop with the empty
     * aquifer, exactly as {@code HeightmapWorkUnit} drives it.
     */
    static int[] noiseChunkHeights(NoiseGeneratorSettings settings, RandomState state,
                                   int minBlockX, int minBlockZ, int numChunks, int pts, int stride,
                                   int minY, int maxY) throws Exception {
        final NoiseSettings noiseSettings = settings.noiseSettings();
        final int cellWidth = noiseSettings.getCellWidth();
        final int cellHeight = noiseSettings.getCellHeight();
        // The mod's height pass runs with an empty aquifer and an empty
        // blender; a disabled-aquifer settings copy plus an air fluid picker is
        // exactly that configuration.
        final NoiseGeneratorSettings noAquifer = new NoiseGeneratorSettings(
                noiseSettings, settings.defaultBlock(), settings.defaultFluid(),
                settings.noiseRouter(), settings.surfaceRule(), settings.spawnTarget(),
                settings.seaLevel(), settings.disableMobGeneration(), false,
                settings.oreVeinsEnabled(), settings.useLegacyRandomSource());
        final Aquifer.FluidPicker air = (x, y, z) ->
                new Aquifer.FluidStatus(Integer.MIN_VALUE, Blocks.AIR.defaultBlockState());
        final NoiseChunk noiseChunk = new NoiseChunk(
                (numChunks * 16) / cellWidth,
                state,
                minBlockX,
                minBlockZ,
                noiseSettings,
                DensityFunctions.BeardifierMarker.INSTANCE,
                noAquifer,
                air,
                Blender.empty());
        final Method stateGetter = NoiseChunk.class.getDeclaredMethod("getInterpolatedState");
        stateGetter.setAccessible(true);
        final int cellCountXZ = (16 * numChunks) / cellWidth;
        final int cellStrideXZ = Math.max(1, stride / cellWidth);
        final int gridCellStartY = Math.floorDiv(noiseSettings.minY(), cellHeight);
        final int cellStartY = Math.floorDiv(minY, cellHeight);
        final int cellEndY = Math.floorDiv(maxY, cellHeight);
        final int cellOffsetY = cellStartY - gridCellStartY;
        final int cellSpanY = cellEndY - cellStartY + 1;
        final Predicate<BlockState> opaque = Heightmap.Types.OCEAN_FLOOR_WG.isOpaque();
        final int[] heights = new int[pts * pts];
        Arrays.fill(heights, Integer.MIN_VALUE);
        int index = 0;
        noiseChunk.initializeForFirstCellX();
        try {
            for (int cellX = 0; cellX < cellCountXZ; cellX += cellStrideXZ) {
                if (cellX > 0 && cellStrideXZ > 1) {
                    noiseChunk.advanceCellX(cellX - 1);
                    noiseChunk.swapSlices();
                }
                noiseChunk.advanceCellX(cellX);
                for (int cellZ = 0; cellZ < cellCountXZ; cellZ += cellStrideXZ) {
                    for (int cellYi = cellSpanY - 1; cellYi >= 0; cellYi--) {
                        noiseChunk.selectCellYZ(cellYi + cellOffsetY, cellZ);
                        for (int yInCell = cellHeight - 1; yInCell >= 0; yInCell--) {
                            final int y = (cellStartY + cellYi) * cellHeight + yInCell;
                            if (y < minY || y > maxY) {
                                continue;
                            }
                            noiseChunk.updateForY(y, (double) yInCell / (double) cellHeight);
                            for (int xInCell = 0; xInCell < cellWidth; xInCell += stride) {
                                for (int zInCell = 0; zInCell < cellWidth; zInCell += stride) {
                                    final int x = minBlockX + cellX * cellWidth + xInCell;
                                    final int z = minBlockZ + cellZ * cellWidth + zInCell;
                                    noiseChunk.updateForX(x, (double) xInCell / (double) cellWidth);
                                    noiseChunk.updateForZ(z, (double) zInCell / (double) cellWidth);
                                    BlockState blockState =
                                            (BlockState) stateGetter.invoke(noiseChunk);
                                    if (blockState == null) {
                                        blockState = settings.defaultBlock();
                                    }
                                    if (opaque.test(blockState)) {
                                        final int column = (x - minBlockX) / stride * pts
                                                + (z - minBlockZ) / stride;
                                        if (heights[column] == Integer.MIN_VALUE) {
                                            heights[column] = y + 1;
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
                noiseChunk.swapSlices();
            }
        } finally {
            noiseChunk.stopInterpolation();
        }
        return heights;
    }

    private static Map<String, Integer> census(DensityGraph graph) {
        final Map<String, Integer> census = new TreeMap<>();
        for (DensityGraph.Node node : graph.nodes()) {
            census.merge(node.kind + (node.mode == null ? "" : "[" + node.mode + "]"), 1, Integer::sum);
        }
        return census;
    }
}
