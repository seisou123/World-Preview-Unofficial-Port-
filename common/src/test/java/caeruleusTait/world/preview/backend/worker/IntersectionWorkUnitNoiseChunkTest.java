// Modified from original World Preview (https://modrinth.com/mod/world-preview).
// See CHANGES.md for details.
package caeruleusTait.world.preview.backend.worker;

import net.minecraft.SharedConstants;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.data.registries.VanillaRegistries;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.Aquifer;
import net.minecraft.world.level.levelgen.DensityFunctions;
import net.minecraft.world.level.levelgen.NoiseChunk;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.NoiseSettings;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.blending.Blender;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Sparse intersection slices must sample the same cells as a contiguous vanilla traversal. */
class IntersectionWorkUnitNoiseChunkTest {
    private static HolderLookup.Provider lookup;
    private static Method stateGetter;

    @BeforeAll
    static void bootstrap() throws Exception {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        for (var block : BuiltInRegistries.BLOCK) {
            block.getStateDefinition().getPossibleStates().forEach(BlockState::initCache);
        }
        lookup = VanillaRegistries.createLookup();
        stateGetter = NoiseChunk.class.getDeclaredMethod("getInterpolatedState");
        stateGetter.setAccessible(true);
    }

    @ParameterizedTest
    @ValueSource(ints = {4, 8, 16})
    void sparseIntersectionColorsMatchContiguousTraversal(int stride) throws Exception {
        int legacyDifferences = 0;
        int sampleCount = 0;
        for (var key : List.of(NoiseGeneratorSettings.OVERWORLD, NoiseGeneratorSettings.AMPLIFIED)) {
            NoiseGeneratorSettings original = lookup.lookupOrThrow(Registries.NOISE_SETTINGS).getOrThrow(key).value();
            NoiseGeneratorSettings settings = new NoiseGeneratorSettings(original.noiseSettings(), original.defaultBlock(),
                    original.defaultFluid(), original.noiseRouter(), original.surfaceRule(), original.spawnTarget(),
                    original.seaLevel(), original.disableMobGeneration(), false,
                    original.oreVeinsEnabled(), original.useLegacyRandomSource());
            for (long seed : new long[]{42L, 10292992L}) {
                RandomState state = RandomState.create(settings, lookup.lookupOrThrow(Registries.NOISE), seed);
                for (int[] origin : new int[][]{{1232, 272}, {-512, -288}}) {
                    short[] expected = scan(settings, state, origin[0], origin[1], stride, 0);
                    short[] legacy = scan(settings, state, origin[0], origin[1], stride, 1);
                    short[] actual = scan(settings, state, origin[0], origin[1], stride, 2);
                    assertArrayEquals(expected, actual,
                            key + " seed=" + seed + " origin=" + Arrays.toString(origin) + " stride=" + stride);
                    for (int i = 0; i < expected.length; i++) {
                        if (legacy[i] != expected[i]) legacyDifferences++;
                    }
                    sampleCount += expected.length;
                }
            }
        }
        if (stride == 4) assertEquals(0, legacyDifferences);
        else assertTrue(legacyDifferences > 0, "fixture must reproduce skipped-X-slice colors");
        System.out.printf("INTERSECTION stride=%d samples=%d legacyDifferences=%d fixedDifferences=0%n",
                stride, sampleCount, legacyDifferences);
    }

    private static short[] scan(NoiseGeneratorSettings settings, RandomState state,
                                int minX, int minZ, int stride, int traversal) throws Exception {
        NoiseSettings noise = settings.noiseSettings();
        int width = 32;
        int cellWidth = noise.getCellWidth();
        int cellHeight = noise.getCellHeight();
        int cellCount = width / cellWidth;
        int cellStride = Math.max(1, stride / cellWidth);
        int points = width / stride;
        int layers = noise.height() / 8 + 1;
        short[] result = new short[points * points * layers];
        Aquifer.FluidStatus water = new Aquifer.FluidStatus(settings.seaLevel(), settings.defaultFluid());
        NoiseChunk chunk = new NoiseChunk(cellCount, state, minX, minZ, noise,
                DensityFunctions.BeardifierMarker.INSTANCE, settings, (x, y, z) -> water, Blender.empty());
        chunk.initializeForFirstCellX();
        try {
            for (int cellX = 0; cellX < cellCount; cellX += traversal == 0 ? 1 : cellStride) {
                if (traversal == 2) HeightmapWorkUnit.advanceCellX(chunk, cellX, cellStride);
                else chunk.advanceCellX(cellX);
                if (cellX % cellStride == 0) {
                    for (int cellZ = 0; cellZ < cellCount; cellZ += cellStride) {
                        for (int xInCell = 0; xInCell < cellWidth; xInCell += stride) {
                            for (int zInCell = 0; zInCell < cellWidth; zInCell += stride) {
                                int x = minX + cellX * cellWidth + xInCell;
                                int z = minZ + cellZ * cellWidth + zInCell;
                                int column = (x - minX) / stride * points + (z - minZ) / stride;
                                short last = 0;
                                for (int layer = 0; layer < layers; layer++) {
                                    int y = Math.min(noise.minY() + layer * 8, noise.minY() + noise.height() - 1);
                                    int cellY = Math.min(Math.floorDiv(y - noise.minY(), cellHeight), noise.height() / cellHeight - 1);
                                    chunk.selectCellYZ(cellY, cellZ);
                                    chunk.updateForY(y, (double) Math.floorMod(y, cellHeight) / cellHeight);
                                    chunk.updateForX(x, (double) xInCell / cellWidth);
                                    chunk.updateForZ(z, (double) zInCell / cellWidth);
                                    BlockState block = (BlockState) stateGetter.invoke(chunk);
                                    if (block == null) block = settings.defaultBlock();
                                    short color = (short) block.getMapColor(null, null).id;
                                    result[column * layers + layer] = color == 0 && last > 0 ? (short) -last : color;
                                    last = color;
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
        return result;
    }
}
