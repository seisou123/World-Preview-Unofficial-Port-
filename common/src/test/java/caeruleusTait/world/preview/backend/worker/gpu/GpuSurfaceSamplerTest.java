// Modified from original World Preview (https://modrinth.com/mod/world-preview).
// See CHANGES.md for details.
package caeruleusTait.world.preview.backend.worker.gpu;

import net.minecraft.SharedConstants;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.data.registries.VanillaRegistries;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.*;
import net.minecraft.world.level.levelgen.blending.Blender;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.parallel.ResourceLock;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;

/** Real device dispatch, compared with legacy vanilla NoiseChunk rather than the port's own evaluator. */
@ResourceLock("worldpreview.gpuHeightScan")
class GpuSurfaceSamplerTest {
    private static HolderLookup.Provider lookup;
    private String previousProperty;
    private boolean previousSetting;

    @BeforeAll static void bootstrap() {
        SharedConstants.tryDetectVersion();
        new caeruleusTait.world.preview.testing.MinecraftBootstrapExtension().beforeAll(null);
        if (!Heightmap.Types.OCEAN_FLOOR_WG.isOpaque().test(Blocks.STONE.defaultBlockState())) {
            // Forge's headless bootstrap leaves BlockState opacity caches uninitialized.
            for (var block : BuiltInRegistries.BLOCK) {
                block.getStateDefinition().getPossibleStates().forEach(BlockState::initCache);
            }
        }
        lookup = VanillaRegistries.createLookup();
    }

    @BeforeEach void enableGpu() {
        previousProperty = System.getProperty(GpuPolicy.PROPERTY);
        System.clearProperty(GpuPolicy.PROPERTY);
        previousSetting = GpuPolicy.enabled();
        GpuPolicy.configure(true);
    }

    @AfterEach void restorePolicy() {
        GpuPolicy.configure(previousSetting);
        if (previousProperty == null) System.clearProperty(GpuPolicy.PROPERTY);
        else System.setProperty(GpuPolicy.PROPERTY, previousProperty);
    }

    @Test void actualGpuGridsMatchVanillaForSeedsPresetsNegativeAndUnsnappedCoordinates() {
        try (Device gpu = Device.open()) {
            int passes = 0;
            for (var key : List.of(NoiseGeneratorSettings.OVERWORLD, NoiseGeneratorSettings.AMPLIFIED,
                    NoiseGeneratorSettings.LARGE_BIOMES, NoiseGeneratorSettings.NETHER)) {
                var settings = lookup.lookupOrThrow(Registries.NOISE_SETTINGS).getOrThrow(key).value();
                for (long seed : new long[]{42, 10292992}) {
                    var state = RandomState.create(settings, lookup.lookupOrThrow(Registries.NOISE), seed);
                    var sampler = GpuSurfaceSampler.create(gpu.tracked,
                            state.router().initialDensityWithoutJaggedness(), settings.noiseSettings());
                    assertNotNull(sampler, key + " seed=" + seed);
                    for (int[] origin : new int[][]{{0, 0}, {-513, 257}, {-19, -11}}) {
                        for (int stride : new int[]{3, 16}) {
                            String label = key + " seed=" + seed + " origin=" + Arrays.toString(origin) + " stride=" + stride;
                            int before = gpu.dispatches;
                            float[] actual = sampler.tryGrid(origin[0], origin[1], 5, 3, stride, () -> false);
                            assertNotNull(actual, "GPU fallback must not satisfy parity: " + label);
                            assertEquals(before + 1, gpu.dispatches, "real driver dispatch required: " + label);
                            assertArrayEquals(vanillaGrid(settings, state, origin[0], origin[1], 5, 3, stride), actual, label);
                            assertEquals(30, gpu.raw.length, "two raw outputs per invocation");
                            passes++;
                        }
                    }
                }
            }
            assertEquals(48, passes);
            var end = lookup.lookupOrThrow(Registries.NOISE_SETTINGS).getOrThrow(NoiseGeneratorSettings.END).value();
            var endState = RandomState.create(end, lookup.lookupOrThrow(Registries.NOISE), 42);
            int beforeUnsupported = gpu.dispatches;
            assertNull(GpuSurfaceSampler.create(gpu.tracked,
                    endState.router().initialDensityWithoutJaggedness(), end.noiseSettings()),
                    "existing unsupported EndIslandDensityFunction must be rejected, not silently dispatched");
            assertEquals(beforeUnsupported, gpu.dispatches);
            assertTrue(gpu.unambiguousFinite > 0, "some real device values must be accepted without CPU correction");
        }
    }

    @Test void gpuUsesInclusiveTopAndBottomAndKeepsNoHitAndNegativeBoundsDistinct() {
        var noise = NoiseSettings.create(-64, 384, 1, 2);
        var template = lookup.lookupOrThrow(Registries.NOISE_SETTINGS).getOrThrow(NoiseGeneratorSettings.OVERWORLD).value();
        var gradient = DensityFunctions.yClampedGradient(-64, 320, 1, 0);
        List<DensityFunction> densities = List.of(
                DensityFunctions.constant(1),
                DensityFunctions.yClampedGradient(-64, -56, 1, 0),
                DensityFunctions.yClampedGradient(-32, -24, 1, 0),
                DensityFunctions.constant(0),
                DensityFunctions.constant(Math.nextDown(0.390625)),
                DensityFunctions.constant(0.390625),
                DensityFunctions.constant(Math.nextUp(0.390625)),
                DensityFunctions.interpolated(gradient),
                DensityFunctions.flatCache(gradient));
        int[] expectedHeights = {320, -64, -32, Integer.MAX_VALUE, Integer.MAX_VALUE,
                Integer.MAX_VALUE, 320, 168, 320};
        try (Device gpu = Device.open()) {
            for (int n = 0; n < densities.size(); n++) {
                var settings = withDensity(template, noise, densities.get(n));
                var state = RandomState.create(settings, lookup.lookupOrThrow(Registries.NOISE), 42);
                var sampler = GpuSurfaceSampler.create(gpu.tracked,
                        state.router().initialDensityWithoutJaggedness(), noise);
                assertNotNull(sampler);
                int before = gpu.dispatches;
                float[] actual = sampler.tryGrid(-11, -7, 1, 1, 3, () -> false);
                assertNotNull(actual, "synthetic case " + n + " must run on the device");
                assertEquals(before + 1, gpu.dispatches);
                NoiseChunk oracle = oracle(settings, state, -11, -7);
                assertEquals(expectedHeights[n], oracle.preliminarySurfaceLevel(-11, -7), "vanilla fixture " + n);
                assertArrayEquals(vanillaGrid(settings, state, -11, -7, 1, 1, 3), actual, "synthetic case " + n);
                if (n == 4 || n == 5 || n == 6) {
                    assertEquals(1, gpu.raw[1], "float ambiguity near 0.390625 must request CPU correction");
                }
                if (n == 0 || n == 1 || n == 2 || n == 7 || n == 8) {
                    assertEquals(0, gpu.raw[1], "fixture is far from threshold and must not fall back");
                    assertEquals(actual[0], gpu.raw[0], "accepted height must come from the device");
                }
            }
        }
    }

    @Test void canceledAndDisabledPassesDoNotDispatchAndOffToOnDoesNotLatchSampler() {
        var template = lookup.lookupOrThrow(Registries.NOISE_SETTINGS).getOrThrow(NoiseGeneratorSettings.OVERWORLD).value();
        var settings = withDensity(template, NoiseSettings.create(-64, 384, 1, 2), DensityFunctions.constant(1));
        var state = RandomState.create(settings, lookup.lookupOrThrow(Registries.NOISE), 42);
        try (Device gpu = Device.open()) {
            GpuPolicy.configure(false);
            assertNull(GpuSurfaceSampler.create(gpu.tracked, state.router().initialDensityWithoutJaggedness(), settings.noiseSettings()));
            assertEquals(0, gpu.dispatches);
            GpuPolicy.configure(true);
            var sampler = GpuSurfaceSampler.create(gpu.tracked,
                    state.router().initialDensityWithoutJaggedness(), settings.noiseSettings());
            assertNotNull(sampler);
            assertNull(sampler.tryGrid(0, 0, 3, 3, 4, () -> true));
            assertEquals(0, gpu.dispatches);
            GpuPolicy.configure(false);
            assertNull(sampler.tryGrid(0, 0, 3, 3, 4, () -> false));
            assertEquals(0, gpu.dispatches);
            GpuPolicy.configure(true);
            assertArrayEquals(vanillaGrid(settings, state, 0, 0, 3, 3, 4),
                    sampler.tryGrid(0, 0, 3, 3, 4, () -> false));
            assertEquals(1, gpu.dispatches, "off must not latch a valid sampler off");
            System.setProperty(GpuPolicy.PROPERTY, "false");
            assertNull(sampler.tryGrid(0, 0, 1, 1, 4, () -> false));
            assertEquals(1, gpu.dispatches);
            System.setProperty(GpuPolicy.PROPERTY, "true");
            assertNotNull(sampler.tryGrid(0, 0, 1, 1, 4, () -> false));
            assertEquals(2, gpu.dispatches);
        }
    }

    @Test void cancellationOrPolicyChangeAfterRealDispatchDiscardsGridWithoutPoisoningNextPass() {
        var settings = lookup.lookupOrThrow(Registries.NOISE_SETTINGS).getOrThrow(NoiseGeneratorSettings.OVERWORLD).value();
        var state = RandomState.create(settings, lookup.lookupOrThrow(Registries.NOISE), 42);
        try (Device gpu = Device.open()) {
            var sampler = GpuSurfaceSampler.create(gpu.tracked,
                    state.router().initialDensityWithoutJaggedness(), settings.noiseSettings());
            assertNotNull(sampler);
            AtomicBoolean canceled = new AtomicBoolean();
            gpu.afterDispatch = () -> canceled.set(true);
            assertNull(sampler.tryGrid(-17, 5, 3, 3, 4, canceled::get));
            assertEquals(1, gpu.dispatches, "cancellation is injected after an actual GPU pass");
            canceled.set(false);
            gpu.afterDispatch = () -> GpuPolicy.configure(false);
            assertNull(sampler.tryGrid(-17, 5, 3, 3, 4, () -> false));
            assertEquals(2, gpu.dispatches);
            gpu.afterDispatch = () -> { };
            GpuPolicy.configure(true);
            assertArrayEquals(vanillaGrid(settings, state, -17, 5, 3, 3, 4),
                    sampler.tryGrid(-17, 5, 3, 3, 4, () -> false));
            assertEquals(3, gpu.dispatches);
        }
    }

    @Test void sameBorrowedDeviceAlternatesExactHeightsAndSurfacePasses() throws Exception {
        var settings = lookup.lookupOrThrow(Registries.NOISE_SETTINGS).getOrThrow(NoiseGeneratorSettings.OVERWORLD).value();
        var state = RandomState.create(settings, lookup.lookupOrThrow(Registries.NOISE), 42);
        try (Device gpu = Device.open()) {
            var scanner = GpuHeightScan.create(state, settings, gpu.tracked, true);
            assertNotNull(scanner, "supported real compute device must create scanner");
            try (scanner) {
                int[] expectedHeights = DensityGraphTest.noiseChunkHeights(settings, state, 0, 0, 1, 4, 4, -64, 319);
                for (int[] point : new int[][]{{0, 0}, {-129, 127}, {7, -11}}) {
                    assertArrayEquals(expectedHeights, scanner.tryTopSolidHeights(0, 0, 4, 4, -64, 319));
                    int before = gpu.dispatches;
                    assertArrayEquals(vanillaGrid(settings, state, point[0], point[1], 1, 1, 4),
                            scanner.trySurfaceEstimateGrid(point[0], point[1], 1, 1, 4, () -> false));
                    assertEquals(before + 1, gpu.dispatches, "scanner must borrow the same tracked compute device");
                }
            }
        }
    }

    private static NoiseGeneratorSettings withDensity(NoiseGeneratorSettings template, NoiseSettings noise,
                                                       DensityFunction density) {
        DensityFunction zero = DensityFunctions.constant(0);
        NoiseRouter router = new NoiseRouter(zero, zero, zero, zero, zero, zero, zero, zero, zero, zero,
                density, DensityFunctions.interpolated(DensityFunctions.constant(1)), zero, zero, zero);
        return new NoiseGeneratorSettings(noise, template.defaultBlock(), template.defaultFluid(), router,
                template.surfaceRule(), template.spawnTarget(), template.seaLevel(),
                template.disableMobGeneration(), false, false, template.useLegacyRandomSource());
    }

    private static NoiseChunk oracle(NoiseGeneratorSettings settings, RandomState state, int x, int z) {
        NoiseSettings noise = settings.noiseSettings();
        return new NoiseChunk(16 / noise.getCellWidth(), state, Math.floorDiv(x, 16) * 16,
                Math.floorDiv(z, 16) * 16, noise, DensityFunctions.BeardifierMarker.INSTANCE, settings,
                (bx, by, bz) -> new Aquifer.FluidStatus(Integer.MIN_VALUE, Blocks.AIR.defaultBlockState()), Blender.empty());
    }

    private static float[] vanillaGrid(NoiseGeneratorSettings settings, RandomState state,
                                       int minX, int minZ, int width, int height, int stride) {
        float[] expected = new float[width * height];
        for (int i = 0; i < expected.length; i++) {
            int x = minX + (i % width) * stride;
            int z = minZ + (i / width) * stride;
            int value = oracle(settings, state, x, z).preliminarySurfaceLevel(x, z);
            expected[i] = value == Integer.MAX_VALUE ? Float.NaN : value;
        }
        return expected;
    }

    /** Tracking proxy invokes the real GlCompute for every dispatch; it never supplies fake GPU output. */
    private static final class Device implements AutoCloseable {
        final GlCompute real;
        final GpuCompute tracked;
        int dispatches;
        int unambiguousFinite;
        float[] raw;
        Runnable afterDispatch = () -> { };

        private Device(GlCompute real) {
            this.real = real;
            this.tracked = (GpuCompute) Proxy.newProxyInstance(GpuCompute.class.getClassLoader(),
                    new Class<?>[]{GpuCompute.class}, (proxy, method, args) -> {
                        final Object result;
                        try { result = method.invoke(real, args); }
                        catch (InvocationTargetException e) { throw e.getCause(); }
                        if (method.getName().equals("dispatchGridWithLayers")) {
                            dispatches++;
                            raw = ((float[]) result).clone();
                            for (int i = 0; i < raw.length; i += 2) {
                                if (Float.isFinite(raw[i]) && raw[i + 1] == 0) unambiguousFinite++;
                            }
                            afterDispatch.run();
                        }
                        return result;
                    });
        }

        static Device open() {
            GlCompute real = GlCompute.createOrNull();
            Assumptions.assumeTrue(real != null, "OpenGL compute device unavailable");
            if (!real.supportsFloat64()) {
                real.close();
                Assumptions.abort("compute device has no shaderFloat64");
            }
            real.buildInBackground(false);
            return new Device(real);
        }

        @Override public void close() { real.close(); }
    }
}
