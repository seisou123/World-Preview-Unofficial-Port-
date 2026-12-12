// Modified from original World Preview (https://modrinth.com/mod/world-preview).
// See CHANGES.md for details.
package caeruleusTait.world.preview.backend.worker;

import net.minecraft.SharedConstants;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.data.registries.VanillaRegistries;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.biome.Biomes;
import net.minecraft.world.level.biome.FixedBiomeSource;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.Aquifer;
import net.minecraft.world.level.levelgen.DensityFunctions;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.NoiseChunk;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.NoiseSettings;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.blending.Blender;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.List;
import java.util.function.Predicate;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Drives real vanilla NoiseChunks with the production slice-advance method.
 * The reference advances every X cell, including cells with no requested sample;
 * full-range heights are also checked against vanilla getBaseHeight.
 * No mixins run in this JVM, so only the protected state getter uses reflection.
 */
class HeightmapWorkUnitNoiseChunkTest {
    private static final int WIDTH = 32;
    private static HolderLookup.Provider lookup;
    private static Method stateGetter;

    @BeforeAll
    static void bootstrap() throws Exception {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        if (!Heightmap.Types.OCEAN_FLOOR_WG.isOpaque().test(Blocks.STONE.defaultBlockState())) {
            // Forge normally initializes these caches during loader startup;
            // plain headless bootstrap leaves blocksMotion false without them.
            for (var block : BuiltInRegistries.BLOCK) {
                block.getStateDefinition().getPossibleStates().forEach(BlockState::initCache);
            }
        }
        assertTrue(Heightmap.Types.OCEAN_FLOOR_WG.isOpaque().test(Blocks.STONE.defaultBlockState()),
                "worldgen opacity must be initialized before sampling");
        lookup = VanillaRegistries.createLookup();
        stateGetter = NoiseChunk.class.getDeclaredMethod("getInterpolatedState");
        stateGetter.setAccessible(true);
    }

    @ParameterizedTest
    @ValueSource(ints = {4, 8, 16})
    void sampledHeightsMatchVanilla(int stride) throws Exception {
        int columns = 0;
        int hitColumns = 0;
        int legacyDifferences = 0;
        final long[] nanos = new long[Traversal.values().length];
        for (var key : List.of(NoiseGeneratorSettings.OVERWORLD, NoiseGeneratorSettings.AMPLIFIED)) {
            final NoiseGeneratorSettings settings = withoutAquifer(
                    lookup.lookupOrThrow(Registries.NOISE_SETTINGS).getOrThrow(key).value());
            final NoiseSettings noise = settings.noiseSettings();
            final NoiseBasedChunkGenerator generator = new NoiseBasedChunkGenerator(
                    new FixedBiomeSource(lookup.lookupOrThrow(Registries.BIOME).getOrThrow(Biomes.PLAINS)),
                    Holder.direct(settings));
            final LevelHeightAccessor height = LevelHeightAccessor.create(noise.minY(), noise.height());
            for (long seed : new long[]{10292992L, 42L}) {
                final RandomState state = RandomState.create(settings,
                        lookup.lookupOrThrow(Registries.NOISE), seed);
                for (int[] origin : new int[][]{{1232, 272}, {-512, -288}}) {
                    for (int[] range : new int[][]{{noise.minY(), noise.minY() + noise.height() - 1},
                            {-61, 251}}) {
                        final String context = "settings=" + key + " seed=" + seed + " stride=" + stride
                                + " origin=" + Arrays.toString(origin) + " range=" + Arrays.toString(range);
                        final int[][] heights = new int[Traversal.values().length][];
                        for (Traversal traversal : Traversal.values()) {
                            final long start = System.nanoTime();
                            heights[traversal.ordinal()] = scan(settings, state, origin[0], origin[1],
                                    WIDTH, stride, range[0], range[1], traversal);
                            nanos[traversal.ordinal()] += System.nanoTime() - start;
                        }
                        final int[] expected = heights[Traversal.VANILLA.ordinal()];
                        final int[] actual = heights[Traversal.PRODUCTION.ordinal()];
                        assertArrayEquals(expected, actual, context);
                        if (range[0] == noise.minY()) {
                            int index = 0;
                            for (int x = origin[0]; x < origin[0] + WIDTH; x += stride) {
                                for (int z = origin[1]; z < origin[1] + WIDTH; z += stride) {
                                    // Vanilla reports the dimension floor when no opaque
                                    // block is found; the preview retains an unsampled sentinel.
                                    final int sampled = expected[index++];
                                    assertEquals(generator.getBaseHeight(x, z,
                                                    Heightmap.Types.OCEAN_FLOOR_WG, height, state),
                                            sampled == Short.MIN_VALUE ? noise.minY() : sampled,
                                            context + " column=" + x + "," + z);
                                }
                            }
                        }
                        columns += expected.length;
                        for (int sampled : expected) {
                            if (sampled != Short.MIN_VALUE) {
                                hitColumns++;
                            }
                        }
                        legacyDifferences += differences(expected, heights[Traversal.LEGACY.ordinal()]);
                    }
                }
            }
        }
        System.out.printf("HEIGHTMAP stride=%d columns=%d hitColumns=%d legacyDifferences=%d fixedDifferences=0 "
                        + "vanilla=%.3fms legacy=%.3fms fixed=%.3fms%n",
                stride, columns, hitColumns, legacyDifferences, nanos[0] / 1e6, nanos[1] / 1e6, nanos[2] / 1e6);
        assertTrue(hitColumns > 0, "the real terrain fixture must contain opaque columns");
        if (stride == 4) {
            assertEquals(0, legacyDifferences, "contiguous cells must retain their original heights");
        } else {
            assertTrue(legacyDifferences > 0, "the old skipped-slice traversal must reproduce the bug");
        }
    }

    @Test
    void compareSliceTraversalTiming() throws Exception {
        final NoiseGeneratorSettings settings = withoutAquifer(
                lookup.lookupOrThrow(Registries.NOISE_SETTINGS).getOrThrow(NoiseGeneratorSettings.AMPLIFIED).value());
        final RandomState state = RandomState.create(settings,
                lookup.lookupOrThrow(Registries.NOISE), 42L);
        final NoiseSettings noise = settings.noiseSettings();
        for (int stride : new int[]{8, 16}) {
            final long[][] nanos = new long[2][9];
            for (int iteration = -3; iteration < 9; iteration++) {
                final int[][] heights = new int[2][];
                // Alternate order so one traversal does not always receive the warmer JVM.
                for (int pass = 0; pass < 2; pass++) {
                    final int mode = (iteration + 4 + pass) % 2;
                    final long start = System.nanoTime();
                    heights[mode] = scan(settings, state, -512, -288, 64, stride,
                            noise.minY(), noise.minY() + noise.height() - 1,
                            mode == 0 ? Traversal.VANILLA : Traversal.PRODUCTION);
                    if (iteration >= 0) {
                        nanos[mode][iteration] = System.nanoTime() - start;
                    }
                }
                assertArrayEquals(heights[0], heights[1]);
            }
            Arrays.sort(nanos[0]);
            Arrays.sort(nanos[1]);
            System.out.printf("HEIGHTMAP timing stride=%d columns=%d repeats=9 "
                            + "allCellsMedian=%.3fms repairedMedian=%.3fms%n",
                    stride, (64 / stride) * (64 / stride), nanos[0][4] / 1e6, nanos[1][4] / 1e6);
        }
    }

    private static NoiseGeneratorSettings withoutAquifer(NoiseGeneratorSettings settings) {
        return new NoiseGeneratorSettings(settings.noiseSettings(), settings.defaultBlock(),
                settings.defaultFluid(), settings.noiseRouter(), settings.surfaceRule(), settings.spawnTarget(),
                settings.seaLevel(), settings.disableMobGeneration(), false,
                settings.oreVeinsEnabled(), settings.useLegacyRandomSource());
    }

    private enum Traversal { VANILLA, LEGACY, PRODUCTION }

    private static int[] scan(NoiseGeneratorSettings settings, RandomState state,
                              int minX, int minZ, int width, int stride, int minY, int maxY,
                              Traversal traversal) throws Exception {
        final NoiseSettings noise = settings.noiseSettings();
        final int cellWidth = noise.getCellWidth();
        final int cellHeight = noise.getCellHeight();
        final int cellCountXZ = width / cellWidth;
        final int cellStride = Math.max(1, stride / cellWidth);
        final Aquifer.FluidStatus empty = new Aquifer.FluidStatus(Integer.MIN_VALUE, Blocks.AIR.defaultBlockState());
        final NoiseChunk chunk = new NoiseChunk(cellCountXZ, state, minX, minZ, noise,
                DensityFunctions.BeardifierMarker.INSTANCE, settings, (x, y, z) -> empty, Blender.empty());
        final Predicate<BlockState> opaque = Heightmap.Types.OCEAN_FLOOR_WG.isOpaque();
        final HeightmapWorkUnit.CellScan scan = HeightmapWorkUnit.cellScan(
                minY, maxY, true, noise.minY(), noise.height(), cellHeight);
        final int points = width / stride;
        final int[] heights = new int[points * points];
        Arrays.fill(heights, Short.MIN_VALUE);
        chunk.initializeForFirstCellX();
        try {
            for (int cellX = 0; cellX < cellCountXZ;
                 cellX += traversal == Traversal.VANILLA ? 1 : cellStride) {
                if (traversal == Traversal.PRODUCTION) {
                    HeightmapWorkUnit.advanceCellX(chunk, cellX, cellStride);
                } else {
                    chunk.advanceCellX(cellX);
                }
                if (cellX % cellStride == 0) {
                    for (int cellZ = 0; cellZ < cellCountXZ; cellZ += cellStride) {
                        for (int xInCell = 0; xInCell < cellWidth; xInCell += stride) {
                            for (int zInCell = 0; zInCell < cellWidth; zInCell += stride) {
                                final int x = minX + cellX * cellWidth + xInCell;
                                final int z = minZ + cellZ * cellWidth + zInCell;
                                final int column = (x - minX) / stride * points + (z - minZ) / stride;
                                column:
                                for (int cellY = scan.cellCount() - 1; cellY >= 0; cellY--) {
                                    chunk.selectCellYZ(cellY + scan.cellOffset(), cellZ);
                                    for (int yInCell = cellHeight - 1; yInCell >= 0; yInCell--) {
                                        final int y = (scan.cellStart() + cellY) * cellHeight + yInCell;
                                        if (y < scan.effMinY() || y > scan.effMaxY()) {
                                            continue;
                                        }
                                        chunk.updateForY(y, (double) yInCell / cellHeight);
                                        chunk.updateForX(x, (double) xInCell / cellWidth);
                                        chunk.updateForZ(z, (double) zInCell / cellWidth);
                                        BlockState block = (BlockState) stateGetter.invoke(chunk);
                                        if (block == null) {
                                            block = settings.defaultBlock();
                                        }
                                        if (opaque.test(block)) {
                                            heights[column] = y + 1;
                                            break column;
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
                chunk.swapSlices();
            }
        } finally {
            chunk.stopInterpolation();
        }
        return heights;
    }

    private static int differences(int[] expected, int[] actual) {
        int count = 0;
        for (int i = 0; i < expected.length; i++) {
            if (expected[i] != actual[i]) {
                count++;
            }
        }
        return count;
    }
}
