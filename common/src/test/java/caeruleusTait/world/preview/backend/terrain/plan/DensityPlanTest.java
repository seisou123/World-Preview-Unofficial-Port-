// Modified from original World Preview (https://modrinth.com/mod/world-preview).
// See CHANGES.md for details.
package caeruleusTait.world.preview.backend.terrain.plan;

import net.minecraft.SharedConstants;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.registries.Registries;
import net.minecraft.data.registries.VanillaRegistries;
import net.minecraft.server.Bootstrap;
import net.minecraft.util.Mth;
import net.minecraft.world.level.levelgen.DensityFunction;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.RandomState;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Headless checks for the density plan: does the extracted graph reproduce
 * vanilla values, are the cache markers visible, and is the interpolation
 * geometry consistent?
 *
 * <p>The value check deliberately runs with interpolation disabled: the plan
 * then has to equal a direct {@code DensityFunction.compute()} at the same
 * block position, which proves the child extraction and the cache semantics are
 * value-transparent. Interpolation has its own algebraic check here; the
 * compacted {@code NoiseChunk} grid comparison lives in
 * {@link DensityPlanNoiseChunkTest}.</p>
 */
class DensityPlanTest {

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
    void planMatchesDirectCompute() {
        final DensityPlan plan = plan(false);
        assertTrue(plan.nodeCount() > 100,
                "the overworld final-density plan should have hundreds of nodes, got " + plan.nodeCount());

        final Random random = new Random(SEED);
        for (int i = 0; i < 240; i++) {
            final int x = random.nextInt(1024) - 512;
            final int z = random.nextInt(1024) - 512;
            // Bias toward the surface band, where the plan is actually used.
            final int y = i % 4 == 0
                    ? random.nextInt(384) - 64
                    : random.nextInt(96) + 40;
            final double expected = finalDensity.compute(
                    new DensityFunction.SinglePointContext(x, y, z));
            final double actual = plan.sample(x, y, z);
            assertEquals(expected, actual, 1e-9,
                    "plan diverged at " + x + "," + y + "," + z);
        }
    }

    @Test
    void markerScopesAreVisible() {
        final DensityPlan plan = plan(false);
        final var markers = plan.markerCensus();
        System.out.println("PLAN nodes=" + plan.nodeCount()
                + " markers=" + markers
                + " classes=" + plan.nodeCensus());
        assertTrue(markers.getOrDefault("Interpolated", 0) > 0,
                "the vanilla tree must expose its interpolation markers");
        assertTrue(markers.getOrDefault("FlatCache", 0) > 0
                        || markers.getOrDefault("Cache2D", 0) > 0,
                "the vanilla tree must expose its 2D caches");
        assertTrue(markers.getOrDefault("CacheOnce", 0) > 0
                        || markers.getOrDefault("CacheAllInCell", 0) > 0,
                "the vanilla tree must expose its 3D caches");
    }

    @Test
    void interpolationCollapsesAtCellCorners() {
        final DensityPlan plan = plan(true);
        final DensityPlan.Node interpolated = findMarker(plan.root(), "Interpolated");
        assertNotNull(interpolated, "no interpolated node in the overworld tree");

        final int cw = plan.geometry().cellWidth();
        final int ch = plan.geometry().cellHeight();
        final int minY = plan.geometry().minY();
        final int x0 = 16;
        final int z0 = 16;
        final int y0 = minY + ((96 - minY) / ch) * ch;

        for (int dy = 0; dy <= ch; dy += ch) {
            for (int dz = 0; dz <= cw; dz += cw) {
                for (int dx = 0; dx <= cw; dx += cw) {
                    final int x = x0 + dx;
                    final int y = y0 + dy;
                    final int z = z0 + dz;
                    assertEquals(interpolated.evalPlain(x, y, z),
                            interpolated.eval(x, y, z), 0.0,
                            "a corner sample must not be interpolated");
                }
            }
        }

        // Interior: the value must be exactly the trilinear mix of the eight
        // corner evaluations (the same order Mth.lerp3 uses).
        final double v000 = interpolated.evalPlain(x0, y0, z0);
        final double v100 = interpolated.evalPlain(x0 + cw, y0, z0);
        final double v010 = interpolated.evalPlain(x0, y0 + ch, z0);
        final double v110 = interpolated.evalPlain(x0 + cw, y0 + ch, z0);
        final double v001 = interpolated.evalPlain(x0, y0, z0 + cw);
        final double v101 = interpolated.evalPlain(x0 + cw, y0, z0 + cw);
        final double v011 = interpolated.evalPlain(x0, y0 + ch, z0 + cw);
        final double v111 = interpolated.evalPlain(x0 + cw, y0 + ch, z0 + cw);
        final double fx = 0.25;
        final double fy = 0.5;
        final double fz = 0.75;
        final int x = x0 + (int) (fx * cw);
        final int y = y0 + (int) (fy * ch);
        final int z = z0 + (int) (fz * cw);
        assertEquals(Mth.lerp3(fx, fy, fz, v000, v100, v010, v110, v001, v101, v011, v111),
                interpolated.eval(x, y, z), 1e-9,
                "interior interpolation must be the trilinear mix of the corners");
    }

    @Test
    void cacheMarkersDoNotChangeValues() {
        final DensityPlan plan = plan(false);
        final Random random = new Random(SEED + 1);
        for (int i = 0; i < 120; i++) {
            final int x = random.nextInt(512);
            final int z = random.nextInt(512);
            final int y = random.nextInt(160) + 30;
            // Two evaluations at the same position exercise the caches; the
            // second must not drift.
            final double first = plan.sample(x, y, z);
            final double second = plan.sample(x, y, z);
            assertEquals(first, second, 0.0, "cached evaluation drifted at " + x + "," + y + "," + z);
            assertEquals(finalDensity.compute(new DensityFunction.SinglePointContext(x, y, z)),
                    second, 1e-9, "cached plan diverged at " + x + "," + y + "," + z);
        }
    }

    @Test
    void explicitOpsMatchVanillaCompute() {
        final DensityPlan plan = plan(true);
        final Random random = new Random(SEED + 3);
        int checked = 0;
        int host = 0;
        final java.util.Map<String, Integer> hostClasses = new java.util.TreeMap<>();
        for (DensityPlan.Node node : plan.nodes()) {
            final DensityPlan.Op op = node.op();
            if (op == null || op.kind == DensityPlan.OpKind.HOST) {
                host++;
                hostClasses.merge(node.source().getClass().getSimpleName(), 1, Integer::sum);
                continue;
            }
            for (int i = 0; i < 8; i++) {
                final int x = random.nextInt(512) - 256;
                final int z = random.nextInt(512) - 256;
                final int y = random.nextInt(200) + 20;
                final double nativeValue = node.evalPlain(x, y, z);
                final double hostValue = node.evalHost(x, y, z);
                assertEquals(hostValue, nativeValue, 1e-9,
                        "explicit op diverged for " + op + " at " + x + "," + y + "," + z);
            }
            checked++;
        }
        System.out.println("PLAN op census=" + plan.opCensus()
                + " checked=" + checked + " host=" + host + " hostClasses=" + hostClasses);
        assertTrue(checked > 0, "no explicit ops were exercised");
    }

    @Test
    void lerp3ArgumentOrder() {
        // f(x,y,z) = x + 10y + 100z sampled at the unit cube; the trilinear
        // mix at (0.5, 0.25, 0.75) must be 78 only when the deltas are (x,y,z).
        assertEquals(78.0, Mth.lerp3(0.5, 0.25, 0.75,
                0, 1, 10, 11, 100, 101, 110, 111), 1e-12,
                "Mth.lerp3 is expected to take (deltaX, deltaY, deltaZ)");
    }

    @Test
    void printPlanTiming() {
        final DensityPlan plan = plan(false);
        final Random random = new Random(SEED + 2);
        final int samples = 20_000;
        final int[] xs = new int[samples];
        final int[] ys = new int[samples];
        final int[] zs = new int[samples];
        for (int i = 0; i < samples; i++) {
            xs[i] = random.nextInt(1024) - 512;
            zs[i] = random.nextInt(1024) - 512;
            ys[i] = random.nextInt(160) + 30;
        }
        // Warm up both paths before timing.
        double sink = 0;
        for (int i = 0; i < 2_000; i++) {
            sink += plan.sample(xs[i], ys[i], zs[i]);
        }
        for (int i = 0; i < 2_000; i++) {
            sink += finalDensity.compute(new DensityFunction.SinglePointContext(xs[i], ys[i], zs[i]));
        }
        final long planStart = System.nanoTime();
        for (int i = 0; i < samples; i++) {
            sink += plan.sample(xs[i], ys[i], zs[i]);
        }
        final long planEnd = System.nanoTime();
        final long directStart = System.nanoTime();
        for (int i = 0; i < samples; i++) {
            sink += finalDensity.compute(new DensityFunction.SinglePointContext(xs[i], ys[i], zs[i]));
        }
        final long directEnd = System.nanoTime();
        System.out.printf("PLAN timing: plan %.2f us/sample, direct %.2f us/sample (%d samples), sink=%s%n",
                (planEnd - planStart) / 1e3 / samples,
                (directEnd - directStart) / 1e3 / samples,
                samples, sink);
    }

    private static DensityPlan.Node findMarker(DensityPlan.Node root, String marker) {
        final List<DensityPlan.Node> queue = new ArrayList<>();
        queue.add(root);
        for (int i = 0; i < queue.size(); i++) {
            final DensityPlan.Node node = queue.get(i);
            if (marker.equals(node.marker())) {
                return node;
            }
            queue.addAll(node.children());
        }
        return null;
    }
}
