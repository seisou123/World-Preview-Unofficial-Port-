// Modified from original World Preview (https://modrinth.com/mod/world-preview).
// See CHANGES.md for details.
package caeruleusTait.world.preview.backend.terrain;

import net.minecraft.world.level.levelgen.DensityFunctions;
import net.minecraft.world.level.levelgen.NoiseSettings;
import org.junit.jupiter.api.Test;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.jupiter.api.Assertions.*;

class SurfaceEstimateFieldTest {
    private static NoiseSettings NOISE;

    @org.junit.jupiter.api.BeforeAll static void bootstrap() {
        net.minecraft.SharedConstants.tryDetectVersion();
        net.minecraft.server.Bootstrap.bootStrap();
        NOISE = NoiseSettings.create(-64, 384, 1, 2);
    }

    @Test void strictThresholdAndInclusiveEndpoints() {
        assertEquals(Integer.MAX_VALUE, scan(DensityFunctions.constant(0.390625), NOISE));
        assertEquals(320, scan(DensityFunctions.constant(Math.nextUp(0.390625)), NOISE));
        assertEquals(-64, scan(DensityFunctions.yClampedGradient(-64, -56, 1, 0), NOISE));
    }

    @Test void flatCacheUsesQuartLatticeAndYZeroAndInterpolationDelegates() {
        var density = DensityFunctions.flatCache(DensityFunctions.yClampedGradient(-64, 320, 1, 0));
        assertEquals(320, scan(density, NOISE));
        var interpolated = DensityFunctions.interpolated(DensityFunctions.yClampedGradient(-64, 320, 1, 0));
        assertEquals(168, scan(interpolated, NOISE));
    }

    @Test void negativeRegionAndZeroHeightAreNotMistakenForUnavailable() {
        var noise = NoiseSettings.create(-64, 128, 1, 2);
        var field = new SurfaceEstimateField(DensityFunctions.yClampedGradient(-64, 64, 1, 0), noise, 4, null);
        assertEquals(8, field.sampleBlock(-1, -513));
        var zero = new SurfaceEstimateField(DensityFunctions.constant(1), NoiseSettings.create(-64, 64, 1, 2), 4, null);
        assertEquals(0, zero.sampleBlock(0, 0));
    }

    @Test void noHitStaysUnknownWithoutPoisoningNeighbouringRegions() {
        var field = new SurfaceEstimateField(DensityFunctions.constant(0), NOISE, 4, null);
        assertTrue(Float.isNaN(field.sampleBlock(0, 0)));
        assertTrue(Float.isNaN(field.sampleBlock(-513, 1)));
        assertFalse(field.isUnavailable());
    }

    @Test void canceledRefillInvalidatesOldRegionAndRetriesRatherThanReusingPartialData() {
        AtomicInteger calls = new AtomicInteger();
        AtomicBoolean cancel = new AtomicBoolean();
        SurfaceEstimateField.GridSampler grid = (x, z, w, h, stride, canceled) -> {
            int call = calls.incrementAndGet();
            if (call == 2) { cancel.set(true); return null; }
            float[] values = new float[w * h];
            java.util.Arrays.fill(values, call * 10);
            return values;
        };
        var field = new SurfaceEstimateField(DensityFunctions.constant(1), NOISE, 4, grid);
        assertEquals(10, field.sampleBlock(0, 0, cancel::get));
        assertTrue(Float.isNaN(field.sampleBlock(512, 0, cancel::get)));
        cancel.set(false);
        assertEquals(30, field.sampleBlock(0, 0, cancel::get));
        assertEquals(3, calls.get());
    }

    @Test void regionReuseAndBilinearInterpolation() {
        AtomicInteger calls = new AtomicInteger();
        var field = new SurfaceEstimateField(DensityFunctions.constant(1), NOISE, 4,
                (x, z, width, height, stride, canceled) -> {
                    calls.incrementAndGet();
                    float[] grid = new float[width * height];
                    for (int i = 0; i < grid.length; i++) grid[i] = x + (i % width) * stride;
                    return grid;
                });
        assertEquals(4, field.sampleBlock(4, 8));
        assertEquals(8, field.sampleBlock(8, 12));
        assertEquals(1, calls.get());
    }

    @Test void nanNeighboursDoNotPoisonExactLatticePointsOrUnusedInterpolationEdges() {
        var field = new SurfaceEstimateField(DensityFunctions.constant(1), NOISE, 4,
                (x, z, width, height, stride, canceled) -> {
                    float[] grid = new float[width * height];
                    java.util.Arrays.fill(grid, Float.NaN);
                    grid[0] = 10;
                    grid[1] = 20;
                    grid[width] = 30;
                    return grid;
                });
        assertEquals(10, field.sampleBlock(0, 0));
        assertEquals(15, field.sampleBlock(8, 0), "unused NaN row must not affect horizontal edge");
        assertEquals(20, field.sampleBlock(0, 8), "unused NaN column must not affect vertical edge");
        assertEquals(20, field.sampleBlock(16, 0), "zero interpolation weight must not multiply NaN");
        assertEquals(30, field.sampleBlock(0, 16));
        assertTrue(Float.isNaN(field.sampleBlock(8, 8)), "unknown needed corner cannot fabricate a height");
        assertTrue(Float.isNaN(field.sampleBlock(16, 16)));
    }

    private static int scan(net.minecraft.world.level.levelgen.DensityFunction density, NoiseSettings noise) {
        return SurfaceEstimateField.legacySurfaceLevel(SurfaceEstimateField.wrapLegacyDensity(density), noise, -1, -9, () -> false);
    }
}
