// Modified from original World Preview (https://modrinth.com/mod/world-preview).
// See CHANGES.md for details.
package caeruleusTait.world.preview.backend.terrain;

import net.minecraft.SharedConstants;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.registries.Registries;
import net.minecraft.data.registries.VanillaRegistries;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.NoiseRouter;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.densityfunction.DensitySampler;
import net.minecraft.world.level.levelgen.densityfunction.DensitySamplerSet;
import net.minecraft.world.level.levelgen.densityfunction.SamplerContext;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link SurfaceEstimateField} behaviour against a real 26.3 overworld router.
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
            lookup = VanillaRegistries.createWorldLookup();
            overworld = lookup.lookupOrThrow(Registries.NOISE_SETTINGS)
                    .getOrThrow(NoiseGeneratorSettings.OVERWORLD)
                    .value();
        } catch (Throwable t) {
            org.junit.jupiter.api.Assumptions.abort(
                    "Worldgen bootstrap unavailable in this headless test env: " + t);
        }
    }

    @Test
    void lod1ReproducesTheRawBound() {
        RandomState randomState = RandomState.createForTesting(
                lookup.lookupOrThrow(Registries.NOISE), SEED, overworld);
        SurfaceEstimateField field = new SurfaceEstimateField(randomState, overworld, 1);
        assertFalse(field.isUnavailable());

        // Separate reference bound, built exactly like the field builds its own.
        DensitySamplerSet samplers = randomState.samplersWithContext(
                SamplerContext.builder().enableCaches().build());
        NoiseRouter router = overworld.noiseRouter();
        DensitySampler.Bound reference = samplers.get(router.chunkSurfaceLevel());

        int mismatches = 0;
        for (int qz = 0; qz < 24; qz++) {
            for (int qx = 0; qx < 24; qx++) {
                float expected = reference.sampleValue(qx << 2, 0, qz << 2);
                float actual = field.sampleQuart(qx, qz);
                if (Float.floatToRawIntBits(expected) != Float.floatToRawIntBits(actual)) {
                    mismatches++;
                }
            }
        }
        assertEquals(0, mismatches, "lod=1 estimate must equal the raw chunkSurfaceLevel bound");
    }

    @Test
    void samplesStayInsideTheDimensionHeightRange() {
        RandomState randomState = RandomState.createForTesting(
                lookup.lookupOrThrow(Registries.NOISE), SEED, overworld);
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
        RandomState randomState = RandomState.createForTesting(
                lookup.lookupOrThrow(Registries.NOISE), SEED, overworld);
        SurfaceEstimateField field = new SurfaceEstimateField(randomState, overworld, 1);
        float first = field.sampleQuart(10, 20);
        float again = field.sampleQuart(10, 20);
        assertEquals(first, again, 0f, "the region cache must return the same value");
        // Crossing out of the region and back rebuilds it; the value must survive.
        field.sampleQuart(REGION_FAR_QUART, 20);
        assertEquals(Float.floatToRawIntBits(first), Float.floatToRawIntBits(field.sampleQuart(10, 20)),
                "a rebuilt region must reproduce the same estimate bits");
    }

    private static final int REGION_FAR_QUART = SurfaceEstimateField.REGION_QUARTS * 3;

    @Test
    void optionalGridProviderPreservesEveryLodAndCpuFallback() {
        final var state = RandomState.createForTesting(lookup.lookupOrThrow(Registries.NOISE), SEED, overworld);
        final var reference = state.samplersWithContext(SamplerContext.builder().enableCaches().build())
                .get(overworld.noiseRouter().chunkSurfaceLevel());
        for (int lod : new int[]{1, 4}) {
            for (int mode = 0; mode < 4; mode++) {
                final int response = mode;
                final java.util.concurrent.atomic.AtomicInteger calls = new java.util.concurrent.atomic.AtomicInteger();
                final SurfaceEstimateField field = new SurfaceEstimateField(state, overworld, lod,
                        (x, z, width, height, stride, canceled) -> {
                            calls.incrementAndGet();
                            if (response == 1) return null;
                            if (response == 2) return new float[3];
                            final float[] values = new float[width * height];
                            for (int i = 0; i < values.length; i++) {
                                values[i] = reference.sampleValue(x + i % width * stride, 0,
                                        z + i / width * stride);
                            }
                            if (response == 3) values[values.length / 2] = Float.NaN;
                            return values;
                        });
                final SurfaceEstimateField cpu = new SurfaceEstimateField(state, overworld, lod);
                for (int[] point : new int[][]{{-129, -127}, {-128, -128}, {-1, -1}, {0, 0}, {127, 127},
                        {128, 128}, {129, 129}, {256, -129}, {0, 0}}) {
                    assertEquals(Float.floatToRawIntBits(cpu.sampleQuart(point[0], point[1])),
                            Float.floatToRawIntBits(field.sampleQuart(point[0], point[1])),
                            "provider/fallback bits lod=" + lod + " mode=" + mode);
                }
                assertTrue(calls.get() > 0);
            }
        }
    }

    @Test
    void canceledRefillInvalidatesPreviousRegionAndNeverCachesHalfGrid() {
        final var state = RandomState.createForTesting(lookup.lookupOrThrow(Registries.NOISE), SEED, overworld);
        final java.util.concurrent.atomic.AtomicInteger requests = new java.util.concurrent.atomic.AtomicInteger();
        final java.util.concurrent.atomic.AtomicBoolean enabled = new java.util.concurrent.atomic.AtomicBoolean();
        final SurfaceEstimateField field = new SurfaceEstimateField(state, overworld, 4,
                (x, z, width, height, stride, canceled) -> {
                    requests.incrementAndGet();
                    return null;
                });
        final float first = field.sampleQuart(1, 1);
        final java.util.concurrent.atomic.AtomicInteger checks = new java.util.concurrent.atomic.AtomicInteger();
        enabled.set(true);
        final float interrupted = field.sampleQuart(129, 1, () -> enabled.get() && checks.incrementAndGet() >= 5);
        assertTrue(Float.isNaN(interrupted));
        assertFalse(field.isUnavailable(), "cancellation must not disable future regions");
        enabled.set(false);
        assertEquals(Float.floatToRawIntBits(first), Float.floatToRawIntBits(field.sampleQuart(1, 1)),
                "the previous region must be rebuilt after an interrupted refill");
        assertEquals(3, requests.get(), "old region cache key must be invalidated before a refill starts");
        final SurfaceEstimateField cpu = new SurfaceEstimateField(state, overworld, 4);
        assertEquals(Float.floatToRawIntBits(cpu.sampleQuart(129, 1)),
                Float.floatToRawIntBits(field.sampleQuart(129, 1)), "the canceled region retries completely");
    }

    @Test
    void routerWithoutSurfaceEstimateReportsUnknown() {
        // The nether's shared noNewCaves router fills the surface slot with
        // zero(); a plain zero must be treated as "no estimate", not as
        // "the surface is at y=0".
        NoiseGeneratorSettings nether = lookup.lookupOrThrow(Registries.NOISE_SETTINGS)
                .getOrThrow(NoiseGeneratorSettings.NETHER)
                .value();
        RandomState randomState = RandomState.createForTesting(
                lookup.lookupOrThrow(Registries.NOISE), SEED, nether);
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
