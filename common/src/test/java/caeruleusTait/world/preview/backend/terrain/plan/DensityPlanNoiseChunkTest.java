// Modified from original World Preview (https://modrinth.com/mod/world-preview).
// See CHANGES.md for details.
package caeruleusTait.world.preview.backend.terrain.plan;

import net.minecraft.SharedConstants;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.registries.Registries;
import net.minecraft.data.registries.VanillaRegistries;
import net.minecraft.server.Bootstrap;
import net.minecraft.util.Mth;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.Aquifer;
import net.minecraft.world.level.levelgen.DensityFunction;
import net.minecraft.world.level.levelgen.DensityFunctions;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.levelgen.NoiseChunk;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.blending.Blender;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;
import java.util.function.Predicate;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Compares the plan's interpolated heights with the real {@link NoiseChunk}
 * scan used by {@code HeightmapWorkUnit}: disabled aquifer, empty blender,
 * OCEAN_FLOOR opacity. This is the "does it reproduce the exact scan" gate.
 *
 * <p>NoiseChunk's state getter is protected in vanilla and the mod reaches it
 * through an accessor mixin; a plain unit test has no mixins, so this test uses
 * reflection for that single call. The traversal itself uses only public API
 * and follows the same cell order as {@code HeightmapWorkUnit}.</p>
 */
class DensityPlanNoiseChunkTest {

    private static final long SEED = 10292992L;
    private static HolderLookup.Provider lookup;
    private static NoiseGeneratorSettings overworld;
    private static RandomState randomState;
    private static DensityFunction finalDensity;

    @BeforeAll
    static void bootstrap() {
        try {
            SharedConstants.tryDetectVersion();
            Bootstrap.bootStrap();
            lookup = VanillaRegistries.createLookup();
            overworld = lookup.lookupOrThrow(Registries.NOISE_SETTINGS)
                    .getOrThrow(NoiseGeneratorSettings.OVERWORLD).value();
            randomState = RandomState.create(overworld,
                    lookup.lookupOrThrow(Registries.NOISE), SEED);
            finalDensity = randomState.router().finalDensity();
        } catch (Throwable t) {
            org.junit.jupiter.api.Assumptions.abort(
                    "Worldgen bootstrap unavailable in this headless test env: " + t);
        }
    }

    @Test
    void planHeightsMatchNoiseChunk() throws Exception {
        final var settings = overworld.noiseSettings();
        // Several seeds and two chunk origins per seed; the negative origin
        // exercises the floorDiv cell index.
        final long[] seeds = {SEED, 1L, -12345L};
        final int[][] origins = {{0, 0}, {-32, 16}};
        int total = 0;
        int mismatches = 0;
        int scheduleMismatches = 0;
        for (long seed : seeds) {
            final RandomState rs = RandomState.create(overworld,
                    lookup.lookupOrThrow(Registries.NOISE), seed);
            final DensityFunction density = rs.router().finalDensity();
            final DensityPlan plan = DensityPlan.of(density,
                    new DensityPlan.Geometry(settings.getCellWidth(), settings.getCellHeight(),
                            settings.minY(), true));
            final DensitySchedule schedule = DensitySchedule.of(plan);
            for (int[] origin : origins) {
            final HeightScan scan = scanNoiseHeights(rs, settings, origin[0], origin[1]);
            total += scan.heights().length;
            for (int column = 0; column < scan.heights().length; column++) {
                final int x = scan.xs()[column];
                final int z = scan.zs()[column];
                int planHeight = Integer.MIN_VALUE;
                int scheduleHeight = Integer.MIN_VALUE;
                for (int y = scan.maxY() - 1; y >= scan.minY(); y--) {
                    if (planHeight == Integer.MIN_VALUE && plan.sample(x, y, z) > 0.0) {
                        planHeight = y + 1;
                    }
                    if (scheduleHeight == Integer.MIN_VALUE && schedule.sample(x, y, z) > 0.0) {
                        scheduleHeight = y + 1;
                    }
                    if (planHeight != Integer.MIN_VALUE && scheduleHeight != Integer.MIN_VALUE) {
                        break;
                    }
                }
                if (planHeight != scan.heights()[column]) {
                    mismatches++;
                    if (mismatches <= 8) {
                        System.out.println("PLAN height mismatch at seed=" + seed
                                + " " + x + "," + z
                                + ": plan=" + planHeight + " noiseChunk=" + scan.heights()[column]);
                    }
                }
                if (scheduleHeight != scan.heights()[column]) {
                    scheduleMismatches++;
                    if (scheduleMismatches <= 8) {
                        System.out.println("SCHEDULE height mismatch at seed=" + seed
                                + " " + x + "," + z
                                + ": schedule=" + scheduleHeight
                                + " noiseChunk=" + scan.heights()[column]);
                    }
                }
            }
            }
        }
        System.out.println("PLAN height check: " + total + " columns, " + mismatches + " mismatches");
        System.out.println("SCHEDULE height check: " + total + " columns, "
                + scheduleMismatches + " mismatches");
        org.junit.jupiter.api.Assertions.assertEquals(0, mismatches,
                "the interpolated plan must reproduce the NoiseChunk height scan");
        org.junit.jupiter.api.Assertions.assertEquals(0, scheduleMismatches,
                "the flat schedule must reproduce the NoiseChunk height scan");
    }

    @Test
    void printScanTiming() throws Exception {
        final var settings = overworld.noiseSettings();
        final RandomState rs = RandomState.create(overworld,
                lookup.lookupOrThrow(Registries.NOISE), SEED);
        final DensityPlan plan = DensityPlan.of(rs.router().finalDensity(),
                new DensityPlan.Geometry(settings.getCellWidth(), settings.getCellHeight(),
                        settings.minY(), true));
        final DensitySchedule schedule = DensitySchedule.of(plan);

        // Same lattice as scanNoiseHeights: one block per 4x4 cell, 4x4 cells.
        final int cellWidth = settings.getCellWidth();
        final int cellCountXZ = 4;
        final int[] xs = new int[cellCountXZ * cellCountXZ];
        final int[] zs = new int[cellCountXZ * cellCountXZ];
        int index = 0;
        for (int cellX = 0; cellX < cellCountXZ; cellX++) {
            for (int cellZ = 0; cellZ < cellCountXZ; cellZ++) {
                xs[index] = cellX * cellWidth + 1;
                zs[index] = cellZ * cellWidth + 1;
                index++;
            }
        }
        final int minY = settings.minY();
        final int maxY = minY + settings.height();

        // Warm up all three paths.
        for (int warm = 0; warm < 3; warm++) {
            scanNoiseHeights(rs, settings, 0, 0);
            scanSchedule(schedule, xs, zs, minY, maxY);
            scanRegion(schedule.prepareGrid(0, 0, cellCountXZ, cellCountXZ, minY, maxY),
                    xs, zs, minY, maxY);
        }

        final long noiseStart = System.nanoTime();
        final HeightScan noiseScan = scanNoiseHeights(rs, settings, 0, 0);
        final long noiseEnd = System.nanoTime();
        final long scheduleStart = System.nanoTime();
        final HeightScan scheduleScan = scanSchedule(schedule, xs, zs, minY, maxY);
        final long scheduleEnd = System.nanoTime();
        final long batchStart = System.nanoTime();
        final DensitySchedule.BatchRegion region =
                schedule.prepareGrid(0, 0, cellCountXZ, cellCountXZ, minY, maxY);
        final HeightScan batchScan = scanRegion(region, xs, zs, minY, maxY);
        final long batchEnd = System.nanoTime();

        int mismatches = 0;
        int batchMismatches = 0;
        for (int i = 0; i < noiseScan.heights().length; i++) {
            if (noiseScan.heights()[i] != scheduleScan.heights()[i]) {
                mismatches++;
            }
            if (noiseScan.heights()[i] != batchScan.heights()[i]) {
                batchMismatches++;
            }
        }
        System.out.printf("SCAN timing: noiseChunk %.3f ms, schedule %.3f ms, batch %.3f ms, %d columns, %d/%d mismatches%n",
                (noiseEnd - noiseStart) / 1e6, (scheduleEnd - scheduleStart) / 1e6,
                (batchEnd - batchStart) / 1e6, noiseScan.heights().length,
                mismatches, batchMismatches);
        org.junit.jupiter.api.Assertions.assertEquals(0, mismatches,
                "schedule and NoiseChunk scans must agree");
        org.junit.jupiter.api.Assertions.assertEquals(0, batchMismatches,
                "batched grid and NoiseChunk scans must agree");
    }

    private static HeightScan scanRegion(DensitySchedule.BatchRegion region, int[] xs, int[] zs,
                                         int minY, int maxY) {
        final int[] heights = new int[xs.length];
        for (int i = 0; i < xs.length; i++) {
            heights[i] = Integer.MIN_VALUE;
            for (int y = maxY - 1; y >= minY; y--) {
                if (region.sample(xs[i], y, zs[i]) > 0.0) {
                    heights[i] = y + 1;
                    break;
                }
            }
        }
        return new HeightScan(xs, zs, heights, minY, maxY);
    }

    private static HeightScan scanSchedule(DensitySchedule schedule, int[] xs, int[] zs,
                                           int minY, int maxY) {
        final int[] heights = new int[xs.length];
        for (int i = 0; i < xs.length; i++) {
            heights[i] = Integer.MIN_VALUE;
            for (int y = maxY - 1; y >= minY; y--) {
                if (schedule.sample(xs[i], y, zs[i]) > 0.0) {
                    heights[i] = y + 1;
                    break;
                }
            }
        }
        return new HeightScan(xs, zs, heights, minY, maxY);
    }

    private record HeightScan(int[] xs, int[] zs, int[] heights, int minY, int maxY) {
    }

    /**
     * Runs the exact {@code HeightmapWorkUnit} traversal for one 16x16 chunk
     * region and returns the topmost opaque column heights.
     */
    private static HeightScan scanNoiseHeights(RandomState randomState,
                                               net.minecraft.world.level.levelgen.NoiseSettings settings,
                                               int startX, int startZ) throws Exception {
        final int cellWidth = settings.getCellWidth();
        final int cellHeight = settings.getCellHeight();
        final int minY = settings.minY();
        final int maxY = minY + settings.height();
        final int cellCountXZ = 16 / cellWidth;
        final int cellCountY = Mth.floorDiv(settings.height(), cellHeight);
        final int cellNoiseMinY = Mth.floorDiv(minY, cellHeight);

        // The mod's height pass runs with an empty aquifer and an empty
        // blender; a disabled-aquifer settings copy plus an air fluid picker is
        // exactly that configuration.
        final NoiseGeneratorSettings noAquifer = new NoiseGeneratorSettings(
                settings, overworld.defaultBlock(), overworld.defaultFluid(),
                overworld.noiseRouter(), overworld.surfaceRule(), overworld.spawnTarget(),
                overworld.seaLevel(), overworld.disableMobGeneration(), false,
                overworld.oreVeinsEnabled(), overworld.useLegacyRandomSource());
        final Aquifer.FluidPicker air = (x, y, z) ->
                new Aquifer.FluidStatus(Integer.MIN_VALUE, Blocks.AIR.defaultBlockState());
        final NoiseChunk chunk = new NoiseChunk(cellCountXZ, randomState, startX, startZ, settings,
                DensityFunctions.BeardifierMarker.INSTANCE, noAquifer, air, Blender.empty());
        final Method stateGetter = NoiseChunk.class.getDeclaredMethod("getInterpolatedState");
        stateGetter.setAccessible(true);
        final Predicate<BlockState> opaque = Heightmap.Types.OCEAN_FLOOR_WG.isOpaque();

        final int[] noiseHeights = new int[cellCountXZ * cellCountXZ];
        final int[] xs = new int[cellCountXZ * cellCountXZ];
        final int[] zs = new int[cellCountXZ * cellCountXZ];

        chunk.initializeForFirstCellX();
        try {
            for (int cellX = 0; cellX < cellCountXZ; cellX++) {
                chunk.advanceCellX(cellX);
                final int cellMinX = startX + cellX * cellWidth;
                for (int cellZ = 0; cellZ < cellCountXZ; cellZ++) {
                    final int cellMinZ = startZ + cellZ * cellWidth;
                    final int column = cellX * cellCountXZ + cellZ;
                    final int x = cellMinX + 1;
                    final int z = cellMinZ + 1;
                    xs[column] = x;
                    zs[column] = z;
                    noiseHeights[column] = Integer.MIN_VALUE;

                    for (int cellY = cellCountY - 1; cellY >= 0 && noiseHeights[column] == Integer.MIN_VALUE; cellY--) {
                        chunk.selectCellYZ(cellY, cellZ);
                        final int cellBase = (cellNoiseMinY + cellY) * cellHeight;
                        for (int yInCell = cellHeight - 1; yInCell >= 0; yInCell--) {
                            final int y = cellBase + yInCell;
                            if (y < minY || y >= maxY) {
                                continue;
                            }
                            chunk.updateForY(y, (double) yInCell / (double) cellHeight);
                            chunk.updateForX(x, (double) (x - cellMinX) / (double) cellWidth);
                            chunk.updateForZ(z, (double) (z - cellMinZ) / (double) cellWidth);
                            BlockState state = (BlockState) stateGetter.invoke(chunk);
                            if (state == null) {
                                state = overworld.defaultBlock();
                            }
                            if (opaque.test(state)) {
                                noiseHeights[column] = y + 1;
                                break;
                            }
                        }
                    }
                }
                chunk.swapSlices();
            }
        } finally {
            chunk.stopInterpolation();
        }
        return new HeightScan(xs, zs, noiseHeights, minY, maxY);
    }
}
