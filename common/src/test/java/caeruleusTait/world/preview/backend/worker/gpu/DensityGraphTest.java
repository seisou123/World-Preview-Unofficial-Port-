// Modified from original World Preview (https://modrinth.com/mod/world-preview).
// See CHANGES.md for details.
package caeruleusTait.world.preview.backend.worker.gpu;

import net.minecraft.SharedConstants;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.data.registries.VanillaRegistries;
import net.minecraft.server.Bootstrap;
import net.minecraft.util.CubicSpline;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.Aquifer;
import net.minecraft.world.level.levelgen.DensityFunction;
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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Validates the 1.20.1 explicit op graph against the real {@link NoiseChunk}
 * height path: same cell loop, same empty-aquifer block rule, top solid block
 * per column. Runs before any GPU work so a graph bug is not hidden behind
 * float rounding.
 *
 * <p>1.20.1-specific nodes are covered separately: {@code BlendDensity} is a
 * record rather than a marker, {@code TwoArgumentSimpleFunction} is
 * package-private (its {@code Ap2}/{@code MulOrAdd} records are classified by
 * field shape), the spline coordinate is holder-backed, and
 * {@code Mth.clampedLerp} takes its delta last.</p>
 */
class DensityGraphTest {
    private static HolderLookup.Provider lookup;

    @BeforeAll
    static void bootstrap() throws Exception {
        try {
            SharedConstants.tryDetectVersion();
            Bootstrap.bootStrap();
            if (!Heightmap.Types.OCEAN_FLOOR_WG.isOpaque().test(Blocks.STONE.defaultBlockState())) {
                // Forge normally initializes these caches during loader startup;
                // plain headless bootstrap leaves blocksMotion false without them.
                for (var block : BuiltInRegistries.BLOCK) {
                    block.getStateDefinition().getPossibleStates().forEach(BlockState::initCache);
                }
            }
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
                System.out.printf("DENSITYGRAPH settings=%s seed=%d nodes=%d kinds=%s gpu=%s%n",
                        key, seed, graph.nodes().size(), census(graph), graph.gpuRenderable());
                assertTrue(graph.gpuRenderable(), "the overworld-style presets must stay GPU-renderable");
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

    /**
     * 1.20.1 only: {@code MulOrAdd} (a folded constant first argument) has no
     * public type enum; both directions must classify and evaluate exactly.
     */
    @Test
    void foldedMulOrAddNodesMatchVanilla() {
        final NoiseSettings settings = NoiseSettings.create(-64, 384, 1, 2);
        final DensityFunction gradient = DensityFunctions.yClampedGradient(-64, 320, 0.0, 1.0);
        final DensityFunction mul = DensityFunctions.mul(DensityFunctions.constant(1.5), gradient);
        final DensityFunction add = DensityFunctions.add(DensityFunctions.constant(2.5), gradient);
        assertEquals("mul_plain", DensityGraph.build(mul, settings).root().mode);
        assertEquals("add", DensityGraph.build(add, settings).root().mode);
        assertNodeMatchesVanilla(DensityGraph.build(mul, settings), mul);
        assertNodeMatchesVanilla(DensityGraph.build(add, settings), add);
    }

    /** 1.20.1 only: two non-constant operands stay {@code Ap2} (shape EFFDD). */
    @Test
    void plainTwoArgumentNodesMatchVanilla() {
        final NoiseSettings settings = NoiseSettings.create(-64, 384, 1, 2);
        final DensityFunction gradient = DensityFunctions.yClampedGradient(-64, 320, -2.0, 3.0);
        final DensityFunction other = DensityFunctions.yClampedGradient(-64, 320, 1.5, -1.0);
        final DensityFunction mul = DensityFunctions.mul(gradient, other);
        final DensityFunction add = DensityFunctions.add(gradient, other);
        assertEquals("mul", DensityGraph.build(mul, settings).root().mode);
        assertEquals("add", DensityGraph.build(add, settings).root().mode);
        assertNodeMatchesVanilla(DensityGraph.build(mul, settings), mul);
        assertNodeMatchesVanilla(DensityGraph.build(add, settings), add);
    }

    /**
     * 1.20.1 only: {@code BlendDensity} is a record with a single density
     * input (shape F); with the preview's empty blender it must act as the
     * identity, like 26.2's {@code blend_density} marker.
     */
    @Test
    void blendDensityIsIdentity() {
        final NoiseSettings settings = NoiseSettings.create(-64, 384, 1, 2);
        final DensityFunction gradient = DensityFunctions.yClampedGradient(-64, 320, 0.25, 2.0);
        final DensityFunction blended = DensityFunctions.blendDensity(gradient);
        final DensityGraph graph = DensityGraph.build(blended, settings);
        assertEquals(DensityGraph.Kind.IDENTITY, graph.root().kind);
        for (int[] p : new int[][]{{0, -64, 0}, {1232, 7, -568}, {-19, 319, 11}}) {
            assertEquals(gradient.compute(context(p[0], p[1], p[2])),
                    DensityGraph.evalNode(graph.root(), p[0], p[1], p[2]), "at " + Arrays.toString(p));
        }
    }

    /**
     * 1.20.1 only: the spline coordinate is holder-backed
     * ({@code Spline.Coordinate.function()} returns {@code Holder}) and
     * {@code CubicSpline} keeps the two-parameter generic form.
     */
    @Test
    void splineNodesMatchVanilla() {
        final NoiseSettings settings = NoiseSettings.create(-64, 384, 1, 2);
        final DensityFunction gradient = DensityFunctions.yClampedGradient(-64, 320, 0.0, 1.0);
        final DensityFunctions.Spline.Coordinate coordinate =
                new DensityFunctions.Spline.Coordinate(Holder.direct(gradient));
        final CubicSpline<DensityFunctions.Spline.Point, DensityFunctions.Spline.Coordinate> spline =
                CubicSpline.builder(coordinate)
                        .addPoint(0.0F, 1.0F)
                        .addPoint(0.25F, 3.0F, 2.0F)
                        .addPoint(0.75F, -2.0F)
                        .build();
        final DensityFunction function = DensityFunctions.spline(spline);
        final DensityGraph graph = DensityGraph.build(function, settings);
        assertEquals(DensityGraph.Kind.SPLINE, graph.root().kind);
        assertNodeMatchesVanilla(graph, function);
    }

    /**
     * Presets whose cell layout is not the 4x8 overworld geometry (End, floating
     * islands) must keep the CPU scan: the kernels replay a 4x8 Y ramp. The End
     * router also carries {@code EndIslandDensityFunction}, which the builder
     * rejects outright, so the layout rule is checked on a synthetic 8x4 graph.
     */
    @Test
    void unsupportedCellLayoutIsRejected() {
        final NoiseSettings endLike = NoiseSettings.create(-64, 384, 2, 1);
        final DensityFunction gradient = DensityFunctions.yClampedGradient(-64, 320, 0.0, 1.0);
        final DensityGraph graph = DensityGraph.build(DensityFunctions.interpolated(gradient), endLike);
        assertFalse(graph.gpuRenderable(), "the 8x4 lattice must not claim to be GPU-renderable");
        final DensityGraph overworldLike = DensityGraph.build(
                DensityFunctions.interpolated(gradient), NoiseSettings.create(-64, 384, 1, 2));
        assertTrue(overworldLike.gpuRenderable());
    }

    /**
     * 1.20.1's overworld router carries a {@code WeirdScaledSampler} inside the
     * noodle-cave term; a graph that ignored it would produce wrong heights, so
     * the census must show it classified as WEIRD_SCALED with a known rarity.
     */
    @Test
    void weirdScaledSamplersAreClassified() {
        final var settings = lookup.lookupOrThrow(Registries.NOISE_SETTINGS)
                .getOrThrow(NoiseGeneratorSettings.OVERWORLD).value();
        final var state = RandomState.create(settings, lookup.lookupOrThrow(Registries.NOISE), 42L);
        final var graph = DensityGraph.build(
                state.router().finalDensity(), settings.noiseSettings());
        long count = graph.nodes().stream()
                .filter(n -> n.kind == DensityGraph.Kind.WEIRD_SCALED).count();
        assertTrue(count > 0, "expected weird_scaled_sampler nodes");
        for (DensityGraph.Node node : graph.nodes()) {
            if (node.kind == DensityGraph.Kind.WEIRD_SCALED) {
                assertTrue("type_1".equals(node.mode) || "type_2".equals(node.mode), node.mode);
            }
        }
    }

    private static void assertNodeMatchesVanilla(DensityGraph graph, DensityFunction function) {
        assertTrue(graph.nodes().size() > 0);
        for (int[] p : new int[][]{{0, -64, 0}, {4, -61, 8}, {1232, 7, -568}, {-19, 319, 11},
                {512, 200, -1024}}) {
            assertEquals(function.compute(context(p[0], p[1], p[2])),
                    DensityGraph.evalNode(graph.root(), p[0], p[1], p[2]),
                    "at " + Arrays.toString(p));
        }
    }

    private static DensityFunction.FunctionContext context(int x, int y, int z) {
        return new DensityFunction.FunctionContext() {
            @Override
            public int blockX() {
                return x;
            }

            @Override
            public int blockY() {
                return y;
            }

            @Override
            public int blockZ() {
                return z;
            }
        };
    }

    private static Map<String, Integer> census(DensityGraph graph) {
        final Map<String, Integer> census = new TreeMap<>();
        for (DensityGraph.Node node : graph.nodes()) {
            census.merge(node.kind + (node.mode == null ? "" : "[" + node.mode + "]"), 1, Integer::sum);
        }
        return census;
    }
}
