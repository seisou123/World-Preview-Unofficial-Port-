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
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Validates the 1.21.1 explicit op graph against the real {@link NoiseChunk}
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
                System.out.printf("GRAPH1211 settings=%s seed=%d nodes=%d kinds=%s gpu=%s%n",
                        key, seed, graph.nodes().size(), census(graph), graph.gpuRenderable());
                assertTrue(graph.gpuRenderable(),
                        "1.21.1 vanilla graph must stay renderable: " + census(graph));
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
     * 1.21.1-only nodes: {@code BlendDensity} (a plain wrapper here, not a
     * marker) must classify as identity, and {@code WeirdScaledSampler} must
     * carry a rarity table that reproduces the enum's exact step function.
     */
    @Test
    void generationSpecificNodesClassifyExactly() {
        final var settings = lookup.lookupOrThrow(Registries.NOISE_SETTINGS)
                .getOrThrow(NoiseGeneratorSettings.OVERWORLD).value();
        final var state = RandomState.create(settings, lookup.lookupOrThrow(Registries.NOISE), 42L);
        final var graph = DensityGraph.build(state.router().finalDensity(), settings.noiseSettings());
        int weird = 0;
        int identity = 0;
        for (DensityGraph.Node node : graph.nodes()) {
            if (node.kind == DensityGraph.Kind.WEIRD_SCALED) {
                weird++;
                assertNotNull(node.rarity, "weird scaled sampler without rarity mapper");
                assertNotNull(node.rarityTable, "weird scaled sampler without rarity table");
                assertNotNull(node.noise, "weird scaled sampler without noise");
                for (double probe : new double[]{-3, -1.5, -0.75, -0.5, -0.25, 0, 0.25, 0.5, 0.75, 1.5, 3}) {
                    assertEquals(node.rarity.applyAsDouble(probe),
                            DensityGraph.rarityValue(node.rarityTable, probe),
                            "rarity mismatch at " + probe);
                }
            } else if (node.kind == DensityGraph.Kind.IDENTITY) {
                identity++;
            }
        }
        assertEquals(3, weird, "expected the three vanilla weird_scaled_sampler nodes");
        assertTrue(identity > 0, "expected BlendDensity/cache identity wrappers");
        // The four 1.21.1 rarity outputs used by the overworld are 0.5..3.
        final double[] type1 = {-0.5, 0.0, 0.5, 0.75, 1.0, 1.5, 2.0};
        assertEquals(0.75, DensityGraph.rarityValue(type1, -0.75), 0.0);
        assertEquals(1.0, DensityGraph.rarityValue(type1, -0.25), 0.0);
        assertEquals(1.5, DensityGraph.rarityValue(type1, 0.25), 0.0);
        assertEquals(2.0, DensityGraph.rarityValue(type1, 1.0), 0.0);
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
