// Modified from original World Preview (https://modrinth.com/mod/world-preview).
// See CHANGES.md for details.
package caeruleusTait.world.preview.backend.terrain.plan;

import net.minecraft.SharedConstants;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.registries.Registries;
import net.minecraft.data.registries.VanillaRegistries;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.levelgen.DensityFunction;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.RandomState;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Checks that the flat schedule is a value-transparent lowering of the plan:
 * same slots, same scopes, same numbers. The plan itself is already pinned to
 * vanilla compute and to the real {@code NoiseChunk} scan, so equality here is
 * the gate for the scheduler (and for any future GPU emitter).
 */
class DensityScheduleTest {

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
                    .getOrThrow(NoiseGeneratorSettings.OVERWORLD)
                    .value();
            randomState = RandomState.create(overworld,
                    lookup.lookupOrThrow(Registries.NOISE), SEED);
            finalDensity = randomState.router().finalDensity();
        } catch (Throwable t) {
            org.junit.jupiter.api.Assumptions.abort(
                    "Worldgen bootstrap unavailable in this headless test env: " + t);
        }
    }

    private static DensityPlan plan(boolean interpolate) {
        return DensityPlan.of(finalDensity, new DensityPlan.Geometry(
                overworld.noiseSettings().getCellWidth(),
                overworld.noiseSettings().getCellHeight(),
                overworld.noiseSettings().minY(),
                interpolate));
    }

    @Test
    void scheduleMatchesPlan() {
        final DensityPlan plan = plan(true);
        final DensitySchedule schedule = DensitySchedule.of(plan);
        final Random random = new Random(SEED + 11);
        for (int i = 0; i < 240; i++) {
            final int x = random.nextInt(1024) - 512;
            final int z = random.nextInt(1024) - 512;
            final int y = i % 4 == 0
                    ? random.nextInt(384) - 64
                    : random.nextInt(96) + 40;
            assertEquals(plan.sample(x, y, z), schedule.sample(x, y, z), 0.0,
                    "schedule diverged at " + x + "," + y + "," + z);
        }
        System.out.println("SCHEDULE programs=" + schedule.programCount()
                + " rootSteps=" + schedule.rootStepCount()
                + " steps=" + schedule.stepCount()
                + " scopes=" + schedule.scopeCensus()
                + " ops=" + schedule.stepCensus());
    }

    @Test
    void scheduleMatchesPlanWithoutInterpolation() {
        final DensityPlan plan = plan(false);
        final DensitySchedule schedule = DensitySchedule.of(plan);
        final Random random = new Random(SEED + 12);
        for (int i = 0; i < 240; i++) {
            final int x = random.nextInt(1024) - 512;
            final int z = random.nextInt(1024) - 512;
            final int y = random.nextInt(200) + 20;
            // Two calls also exercise the scope memos.
            final double expected = plan.sample(x, y, z);
            assertEquals(expected, schedule.sample(x, y, z), 0.0,
                    "schedule diverged at " + x + "," + y + "," + z);
            assertEquals(expected, schedule.sample(x, y, z), 0.0,
                    "schedule memo drifted at " + x + "," + y + "," + z);
        }
    }

    @Test
    void scheduleHandlesColumnsAndCellBoundaries() {
        final DensityPlan plan = plan(true);
        final DensitySchedule schedule = DensitySchedule.of(plan);
        final int x = 37;
        final int z = -13;
        final int minY = overworld.noiseSettings().minY();
        // Walk a full column through several cell boundaries, then revisit the
        // first cell: the column/cell memos must not leak values across cells.
        for (int y = 20; y < 20 + 4 * overworld.noiseSettings().getCellHeight(); y++) {
            assertEquals(plan.sample(x, y, z), schedule.sample(x, y, z), 0.0,
                    "column sample diverged at y=" + y);
        }
        for (int y = minY + 64; y < minY + 96; y++) {
            assertEquals(plan.sample(x, y, z), schedule.sample(x, y, z), 0.0,
                    "revisiting cell diverged at y=" + y);
        }
    }

    @Test
    void printBuildTiming() {
        // A work unit would build a plan + schedule once; measure whether that
        // is cheap enough to repeat per unit instead of sharing across threads.
        final int builds = 20;
        for (int i = 0; i < 3; i++) {
            DensitySchedule.of(plan(true));
        }
        final long start = System.nanoTime();
        for (int i = 0; i < builds; i++) {
            DensitySchedule.of(plan(true));
        }
        final long end = System.nanoTime();
        System.out.printf("SCHEDULE build: %.2f ms per plan+schedule (%d builds)%n",
                (end - start) / 1e6 / builds, builds);
    }

    @Test
    void printColumnScanTiming() {
        // The real height pass walks one column at a time with consecutive y,
        // inside a single noise cell for cellHeight samples. This is where the
        // schedule's corner reuse and column/ cell scopes pay off; random
        // positions change the cell on every sample and measure the worst case.
        final DensityPlan plan = plan(true);
        final DensitySchedule schedule = DensitySchedule.of(plan);
        final int columns = 24;
        final int minY = 40;
        final int maxY = 104;
        final int[] xs = new int[columns];
        final int[] zs = new int[columns];
        for (int i = 0; i < columns; i++) {
            xs[i] = i * 37 - 200;
            zs[i] = i * 53 - 300;
        }
        // Warm up on a different column set.
        double sink = 0;
        for (int warm = 0; warm < 4; warm++) {
            for (int i = 0; i < columns; i++) {
                for (int y = minY; y < maxY; y++) {
                    sink += schedule.sample(xs[i], y, zs[i]);
                }
            }
        }
        final long scheduleStart = System.nanoTime();
        for (int i = 0; i < columns; i++) {
            for (int y = minY; y < maxY; y++) {
                sink += schedule.sample(xs[i], y, zs[i]);
            }
        }
        final long scheduleEnd = System.nanoTime();
        final long planStart = System.nanoTime();
        for (int i = 0; i < columns; i++) {
            for (int y = minY; y < maxY; y++) {
                sink += plan.sample(xs[i], y, zs[i]);
            }
        }
        final long planEnd = System.nanoTime();
        final int samples = columns * (maxY - minY);
        System.out.printf("SCHEDULE column scan: schedule %.2f us/sample, plan %.2f us/sample (%d samples), sink=%s%n",
                (scheduleEnd - scheduleStart) / 1e3 / samples,
                (planEnd - planStart) / 1e3 / samples,
                samples, sink);
    }

    @Test
    void printScheduleTiming() {
        final DensityPlan plan = plan(true);
        final DensitySchedule schedule = DensitySchedule.of(plan);
        final Random random = new Random(SEED + 13);
        final int samples = 20_000;
        final int[] xs = new int[samples];
        final int[] ys = new int[samples];
        final int[] zs = new int[samples];
        for (int i = 0; i < samples; i++) {
            xs[i] = random.nextInt(1024) - 512;
            zs[i] = random.nextInt(1024) - 512;
            ys[i] = random.nextInt(160) + 30;
        }
        double sink = 0;
        for (int i = 0; i < 2_000; i++) {
            sink += schedule.sample(xs[i], ys[i], zs[i]);
        }
        final long scheduleStart = System.nanoTime();
        for (int i = 0; i < samples; i++) {
            sink += schedule.sample(xs[i], ys[i], zs[i]);
        }
        final long scheduleEnd = System.nanoTime();
        final long planStart = System.nanoTime();
        for (int i = 0; i < samples; i++) {
            sink += plan.sample(xs[i], ys[i], zs[i]);
        }
        final long planEnd = System.nanoTime();
        System.out.printf("SCHEDULE timing: schedule %.2f us/sample, plan %.2f us/sample (%d samples), sink=%s%n",
                (scheduleEnd - scheduleStart) / 1e3 / samples,
                (planEnd - planStart) / 1e3 / samples,
                samples, sink);
    }
}
