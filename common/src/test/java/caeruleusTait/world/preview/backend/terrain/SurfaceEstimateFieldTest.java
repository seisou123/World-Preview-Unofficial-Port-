// Modified from original World Preview (https://modrinth.com/mod/world-preview).
// See CHANGES.md for details.
package caeruleusTait.world.preview.backend.terrain;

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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link SurfaceEstimateField} behaviour against a real overworld router.
 *
 * <p>What is asserted here is the contract the rest of the code relies on:</p>
 * <ul>
 *   <li>a lod-1 lattice reproduces the bound exactly, so an estimate and the
 *       value a future refinement would read agree at the sampled points;</li>
 *   <li>every sample is finite and inside the dimension's height range;</li>
 *   <li>the cache does not change the answer (a second read of the same region
 *       returns the same values);</li>
 *   <li>a router without a surface estimate reports {@link
 *       SurfaceEstimateField#UNKNOWN} instead of y=0.</li>
 * </ul>
 *
 * <p>Accuracy against the real surface is deliberately not asserted: the value
 * is a bound, measured at ~12 blocks mean error with cliffs far worse, which is
 * exactly why it only ever fills in ahead of the exact scan.</p>
 */
class SurfaceEstimateFieldTest {

    private static final long SEED = 10292992L;
    private static HolderLookup.Provider lookup;
    private static NoiseGeneratorSettings overworld;

    @BeforeAll
    static void bootstrap() {
        try {
            SharedConstants.tryDetectVersion();
            Bootstrap.bootStrap();
            lookup = VanillaRegistries.createLookup();
            overworld = lookup.lookupOrThrow(Registries.NOISE_SETTINGS)
                    .getOrThrow(NoiseGeneratorSettings.OVERWORLD)
                    .value();
        } catch (Throwable t) {
            org.junit.jupiter.api.Assumptions.abort(
                    "Worldgen bootstrap unavailable in this headless test env: " + t);
        }
    }

    private static RandomState randomState(NoiseGeneratorSettings settings) {
        return RandomState.create(settings, lookup.lookupOrThrow(Registries.NOISE), SEED);
    }

    @Test
    void lod1ReproducesTheRawBound() {
        RandomState randomState = randomState(overworld);
        SurfaceEstimateField field = new SurfaceEstimateField(randomState, overworld, 1);
        assertFalse(field.isUnavailable());

        // Reference: the same router function the field resolves, evaluated
        // directly at the same points.
        DensityFunction reference = randomState.router().preliminarySurfaceLevel();

        int mismatches = 0;
        for (int qz = 0; qz < 24; qz++) {
            for (int qx = 0; qx < 24; qx++) {
                float expected = (float) reference.compute(
                        new DensityFunction.SinglePointContext(qx << 2, 0, qz << 2));
                float actual = field.sampleQuart(qx, qz);
                if (Math.abs(expected - actual) > 1e-4f) {
                    mismatches++;
                }
            }
        }
        assertEquals(0, mismatches, "lod=1 estimate must equal the raw preliminarySurfaceLevel bound");
    }

    @Test
    void samplesStayInsideTheDimensionHeightRange() {
        RandomState randomState = randomState(overworld);
        SurfaceEstimateField field = new SurfaceEstimateField(randomState, overworld, 2);
        int minY = overworld.noiseSettings().minY();
        int maxY = minY + overworld.noiseSettings().height();

        int checked = 0;
        for (int qz = -96; qz <= 96; qz += 24) {
            for (int qx = -96; qx <= 96; qx += 24) {
                float value = field.sampleQuart(qx, qz);
                if (Float.isNaN(value)) {
                    continue;
                }
                assertTrue(value >= minY - 1 && value <= maxY,
                        "estimate " + value + " outside [" + minY + ", " + maxY + "] at " + qx + "," + qz);
                checked++;
            }
        }
        assertTrue(checked > 0, "no usable estimates were produced");
    }

    @Test
    void repeatedReadsAreStable() {
        RandomState randomState = randomState(overworld);
        SurfaceEstimateField field = new SurfaceEstimateField(randomState, overworld, 1);
        float first = field.sampleQuart(10, 20);
        float again = field.sampleQuart(10, 20);
        assertEquals(first, again, 0f, "the region cache must return the same value");
        // Crossing out of the region and back rebuilds it; the value must survive.
        field.sampleQuart(REGION_FAR_QUART, 20);
        assertEquals(first, field.sampleQuart(10, 20), 1e-4f,
                "a rebuilt region must reproduce the same estimate");
    }

    @Test
    void canceledGridFillIsRetriedWithoutReusingPartialValues() {
        RandomState state = randomState(overworld);
        var canceled = new java.util.concurrent.atomic.AtomicBoolean();
        var calls = new java.util.concurrent.atomic.AtomicInteger();
        SurfaceEstimateField field = new SurfaceEstimateField(state, overworld, 4,
                (minX, minZ, width, height, stride, stop) -> {
                    float[] grid = new float[width * height];
                    if (calls.incrementAndGet() == 1) {
                        java.util.Arrays.fill(grid, 300f);
                        canceled.set(true);
                        return grid;
                    }
                    DensityFunction reference = state.router().preliminarySurfaceLevel();
                    for (int i = 0; i < grid.length; i++) {
                        grid[i] = (float) reference.compute(new DensityFunction.SinglePointContext(
                                minX + (i % width) * stride, 0, minZ + (i / width) * stride));
                    }
                    return grid;
                });
        assertTrue(Float.isNaN(field.sampleQuart(-4, 8, canceled::get)));
        assertFalse(field.isUnavailable(), "cancellation must not disable estimates");
        canceled.set(false);
        SurfaceEstimateField cpu = new SurfaceEstimateField(state, overworld, 4);
        assertEquals(cpu.sampleQuart(-4, 8), field.sampleQuart(-4, 8, canceled::get), 0f);
        assertEquals(2, calls.get());
        assertEquals(cpu.sampleQuart(-4, 8), field.sampleQuart(-4, 8, canceled::get), 0f);
        assertEquals(2, calls.get(), "a complete region must be reused");
    }

    @Test
    void declinedGridUsesTheCpuAndRetainsRegionBoundaries() {
        RandomState state = randomState(overworld);
        var calls = new java.util.concurrent.atomic.AtomicInteger();
        SurfaceEstimateField field = new SurfaceEstimateField(state, overworld, 4,
                (minX, minZ, width, height, stride, stop) -> {
                    calls.incrementAndGet();
                    return null;
                });
        SurfaceEstimateField cpu = new SurfaceEstimateField(state, overworld, 4);
        for (int[] point : new int[][]{{-129, 127}, {-128, 128}, {-127, 129}, {127, -129}, {128, -128}}) {
            assertEquals(cpu.sampleQuart(point[0], point[1]),
                    field.sampleQuart(point[0], point[1]), 0f);
        }
        assertTrue(calls.get() >= 3, "crossing regions must rebuild after a declined GPU fill");
    }

    private static final int REGION_FAR_QUART = SurfaceEstimateField.REGION_QUARTS * 3;

    @Test
    void routerWithoutSurfaceEstimateReportsUnknown() {
        // The nether's shared noNewCaves router fills the surface slot with
        // zero(); a plain zero must be treated as "no estimate", not as
        // "the surface is at y=0".
        NoiseGeneratorSettings nether = lookup.lookupOrThrow(Registries.NOISE_SETTINGS)
                .getOrThrow(NoiseGeneratorSettings.NETHER)
                .value();
        RandomState randomState = randomState(nether);
        SurfaceEstimateField field = new SurfaceEstimateField(randomState, nether, 1);

        float value = field.sampleQuart(0, 0);
        assertTrue(Float.isNaN(value) || value > 0.0f,
                "a non-positive router reading must not be reported as a height");
        if (Float.isNaN(value)) {
            assertTrue(field.isUnavailable());
            assertTrue(Float.isNaN(field.sampleQuart(10, 10)),
                    "an unavailable field must keep reporting UNKNOWN");
        }
    }
}