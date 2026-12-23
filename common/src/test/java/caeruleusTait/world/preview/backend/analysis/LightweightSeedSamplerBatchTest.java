// Modified from original World Preview (https://modrinth.com/mod/world-preview).
// See CHANGES.md for details.
package caeruleusTait.world.preview.backend.analysis;

import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.Registries;
import net.minecraft.data.registries.VanillaRegistries;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.Climate;
import net.minecraft.world.level.biome.MultiNoiseBiomeSource;
import net.minecraft.world.level.biome.MultiNoiseBiomeSourceParameterList;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.densityfunction.SamplerContext;
import net.minecraft.world.level.levelgen.structure.StructureSet;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * Checks the default CPU admission and the explicit unselected climate batch.
 * The latter must return exactly the holders the vanilla resolver returns for
 * every point; the default hook declines before graph/device/session creation
 * because complete per-candidate measurements did not establish a GPU win.
 */
class LightweightSeedSamplerBatchTest {

    private static HolderLookup.Provider lookup;
    private static NoiseGeneratorSettings overworld;
    private static MultiNoiseBiomeSource biomeSource;

    @BeforeAll
    static void bootstrap() {
        try {
            SharedConstants.tryDetectVersion();
            Bootstrap.bootStrap();
            lookup = VanillaRegistries.createWorldLookup();
            overworld = lookup.lookupOrThrow(Registries.NOISE_SETTINGS)
                    .getOrThrow(NoiseGeneratorSettings.OVERWORLD).value();
            biomeSource = MultiNoiseBiomeSource.createFromList(
                    new MultiNoiseBiomeSourceParameterList(
                            MultiNoiseBiomeSourceParameterList.Preset.OVERWORLD,
                            lookup.lookupOrThrow(Registries.BIOME)).parameters());
        } catch (Throwable t) {
            Assumptions.abort("Worldgen bootstrap unavailable: " + t);
        }
    }

    private static LightweightSeedSampler sampler(MultiNoiseBiomeSource source,
                                                  NoiseGeneratorSettings settings) {
        return sampler(source, settings, 42L);
    }

    private static LightweightSeedSampler sampler(MultiNoiseBiomeSource source,
                                                  NoiseGeneratorSettings settings, long seed) {
        final RandomState state = RandomState.createForTesting(
                lookup.lookupOrThrow(Registries.NOISE), seed, settings);
        final NoiseBasedChunkGenerator generator = new NoiseBasedChunkGenerator(source,
                Holder.direct(settings));
        return new LightweightSeedSampler(
                source,
                generator,
                new LightweightSeedSampler.RegistryAccessBundle(
                        RegistryAccess.EMPTY,
                        lookup.lookupOrThrow(Registries.STRUCTURE),
                        lookup.lookupOrThrow(Registries.STRUCTURE_SET)),
                state,
                seed,
                LevelHeightAccessor.create(settings.noiseSettings().minY(),
                        settings.noiseSettings().height()),
                null);
    }

    @Test
    void batchMatchesTheVanillaResolverForEveryPoint() {
        try (var probe = caeruleusTait.world.preview.backend.worker.gpu.VulkanGpu.createOrNull()) {
            Assumptions.assumeTrue(probe != null && probe.supportsFloat64(), "Vulkan fp64 unavailable");
        }
        final RandomState state = RandomState.createForTesting(
                lookup.lookupOrThrow(Registries.NOISE), 42L, overworld);
        final Climate.Sampler reference = state.createClimateSampler(SamplerContext.EMPTY_UNCACHED);
        final LightweightSeedSampler sampler = sampler(biomeSource, overworld);
        try {
            // Arbitrary unaligned coordinates must round to the same quart.
            final List<BlockPos> points = new ArrayList<>();
            for (int x = -511; x < 512; x += 12) {
                for (int z = -255; z < 128; z += 12) {
                    points.add(new BlockPos(x, 64, z));
                }
            }
            final BlockPos[] array = points.toArray(new BlockPos[0]);
            final Holder<Biome>[] batch = sampler.biomeHoldersAtUnselected(array, () -> false);
            assertNotNull(batch, "GPU climate batch must be available for the overworld");
            final var resolver = biomeSource.createResolver(reference);
            for (int i = 0; i < array.length; i++) {
                final BlockPos pos = array[i];
                assertEquals(resolver.getNoiseBiome(pos.getX() >> 2, pos.getY() >> 2, pos.getZ() >> 2),
                        batch[i], "biome at " + pos);
            }
            assertNull(sampler.biomeHoldersAtUnselected(array, () -> true), "cancellation must fall back");
            assertNotNull(sampler.biomeHoldersAtUnselected(
                    new BlockPos[]{new BlockPos(0, 0, 0), new BlockPos(4, 0, 4)}, () -> false),
                    "the low-level batch API remains exact independently of the measured selection threshold");
        } finally {
            sampler.close();
        }
    }

    @Test
    void defaultSeedBatchDeclinesBeforeGpuCreationAndKeepsCpuResolverExact() throws Exception {
        String previous = System.getProperty(caeruleusTait.world.preview.backend.worker.gpu.GpuPolicy.PROPERTY);
        var tried = LightweightSeedSampler.class.getDeclaredField("gpuClimateTried"); tried.setAccessible(true);
        var gpu = LightweightSeedSampler.class.getDeclaredField("gpuClimate"); gpu.setAccessible(true);
        var sessions = LightweightSeedSampler.class.getDeclaredField("GPU_SESSION"); sessions.setAccessible(true);
        var referenceState = RandomState.createForTesting(lookup.lookupOrThrow(Registries.NOISE), 42L, overworld);
        var resolver = biomeSource.createResolver(referenceState.createClimateSampler(SamplerContext.EMPTY_UNCACHED));
        try (var sampler = sampler(biomeSource, overworld)) {
            System.setProperty(caeruleusTait.world.preview.backend.worker.gpu.GpuPolicy.PROPERTY, "true");
            assertNull(((ThreadLocal<?>) sessions.get(null)).get(), "default workers have no GPU session");
            for (int count : new int[]{16, 256, 768, 4096}) {
                BlockPos[] points = new BlockPos[count];
                for (int i = 0; i < count; i++) points[i] = new BlockPos(-511 + (i % 64) * 12, 65,
                        -255 + (i / 64) * 12);
                assertNull(sampler.biomeHoldersAt(points, () -> false), "losing candidate workload " + count);
                assertEquals(false, tried.getBoolean(sampler), "no climate graph/device attempt");
                assertNull(gpu.get(sampler));
                for (BlockPos pos : points) assertEquals(
                        resolver.getNoiseBiome(pos.getX() >> 2, pos.getY() >> 2, pos.getZ() >> 2),
                        sampler.biomeHolderAt(pos.getX(), pos.getY(), pos.getZ()));
            }
            assertNull(((ThreadLocal<?>) sessions.get(null)).get());
        } finally {
            if (previous == null) System.clearProperty(caeruleusTait.world.preview.backend.worker.gpu.GpuPolicy.PROPERTY);
            else System.setProperty(caeruleusTait.world.preview.backend.worker.gpu.GpuPolicy.PROPERTY, previous);
        }
    }

    @Test
    void climateCreationOutcomeKeepsPolicySkipRetryableAcrossOffOn() throws Exception {
        String previous = System.getProperty(caeruleusTait.world.preview.backend.worker.gpu.GpuPolicy.PROPERTY);
        var tried = LightweightSeedSampler.class.getDeclaredField("gpuClimateTried");
        tried.setAccessible(true);
        final java.util.concurrent.atomic.AtomicInteger calls = new java.util.concurrent.atomic.AtomicInteger();
        try (var sampler = sampler(biomeSource, overworld)) {
            System.setProperty(caeruleusTait.world.preview.backend.worker.gpu.GpuPolicy.PROPERTY, "true");
            assertNull(sampler.gpuClimateSampler(() -> {
                calls.incrementAndGet();
                System.setProperty(caeruleusTait.world.preview.backend.worker.gpu.GpuPolicy.PROPERTY, "false");
                var outcome = caeruleusTait.world.preview.backend.worker.gpu.GpuClimateSampler26.tryCreate(
                        (RandomState) null, null);
                assertEquals(false, outcome.attempted());
                assertNull(outcome.sampler());
                System.setProperty(caeruleusTait.world.preview.backend.worker.gpu.GpuPolicy.PROPERTY, "true");
                return outcome;
            }));
            assertEquals(false, tried.getBoolean(sampler), "policy skip must stay retryable after on");
            assertNull(sampler.gpuClimateSampler(() -> {
                calls.incrementAndGet();
                var outcome = caeruleusTait.world.preview.backend.worker.gpu.GpuClimateSampler26.tryCreate(
                        (RandomState) null, null);
                assertEquals(true, outcome.attempted(), "invalid graph is an actual unsupported result");
                System.setProperty(caeruleusTait.world.preview.backend.worker.gpu.GpuPolicy.PROPERTY, "false");
                return outcome;
            }));
            assertEquals(true, tried.getBoolean(sampler), "actual failure must remain latched even after off");
            System.setProperty(caeruleusTait.world.preview.backend.worker.gpu.GpuPolicy.PROPERTY, "true");
            assertNull(sampler.gpuClimateSampler(() -> { throw new AssertionError("actual attempt was already latched"); }));
            assertEquals(2, calls.get());
        } finally {
            if (previous == null) System.clearProperty(caeruleusTait.world.preview.backend.worker.gpu.GpuPolicy.PROPERTY);
            else System.setProperty(caeruleusTait.world.preview.backend.worker.gpu.GpuPolicy.PROPERTY, previous);
        }
    }

    /** One selected batch size per fresh JVM; includes per-candidate construction. */
    @Test
    void benchmarkSeedSearchEndToEnd() throws Exception {
        Assumptions.assumeTrue(Boolean.getBoolean("worldpreview.climateBench"), "explicit benchmark only");
        int count = Integer.getInteger("worldpreview.climateBenchPoints", 768);
        if (!List.of(16, 256, 768, 4096, 8192, 16384, 32768).contains(count)) throw new IllegalArgumentException("benchmark batch " + count);
        final BlockPos[] points = new BlockPos[count];
        int width = (int) Math.ceil(Math.sqrt(count));
        for (int i = 0; i < count; i++) {
            points[i] = new BlockPos(-511 + (i % width) * 12, 65, -255 + (i / width) * 12);
        }
        // Explicit comparison scope: reuse a device/pipeline across hypothetical
        // worker candidates. The default service no longer creates this scope;
        // its measured losing candidates remain on the CPU.
        try (var session = caeruleusTait.world.preview.backend.worker.gpu.GpuClimateSampler26.openSession();
             var ignored = LightweightSeedSampler.useGpuSession(session)) {
            long start = System.nanoTime();
            Holder<Biome>[] firstGpu = candidateBatch(points, 42L);
            double coldGpu = (System.nanoTime() - start) / 1e6;
            start = System.nanoTime();
            Holder<Biome>[] firstCpu = candidatePoints(points, 42L);
            double coldCpu = (System.nanoTime() - start) / 1e6;
            org.junit.jupiter.api.Assertions.assertArrayEquals(firstCpu, firstGpu);
            assertCandidateRawMatches(points, 42L, session, firstGpu);
            System.out.printf("CLIMATE263-SEED-COLD points=%d gpu=%.3fms cpu=%.3fms%n", count, coldGpu, coldCpu);
            double[] gpuTimes = new double[9], cpuTimes = new double[9];
            for (int run = 0; run < 9; run++) {
                long seed = 20261213L + 104729L * run;
                Holder<Biome>[] gpu, cpu;
                if ((run & 1) == 0) {
                    start = System.nanoTime(); gpu = candidateBatch(points, seed);
                    gpuTimes[run] = (System.nanoTime() - start) / 1e6;
                    start = System.nanoTime(); cpu = candidatePoints(points, seed);
                    cpuTimes[run] = (System.nanoTime() - start) / 1e6;
                } else {
                    start = System.nanoTime(); cpu = candidatePoints(points, seed);
                    cpuTimes[run] = (System.nanoTime() - start) / 1e6;
                    start = System.nanoTime(); gpu = candidateBatch(points, seed);
                    gpuTimes[run] = (System.nanoTime() - start) / 1e6;
                }
                org.junit.jupiter.api.Assertions.assertArrayEquals(cpu, gpu, "candidate seed " + seed);
                assertCandidateRawMatches(points, seed, session, gpu);
                System.out.printf("CLIMATE263-SEED-RUN points=%d run=%d seed=%d gpu=%.3fms cpu=%.3fms%n",
                        count, run, seed, gpuTimes[run], cpuTimes[run]);
            }
            java.util.Arrays.sort(gpuTimes); java.util.Arrays.sort(cpuTimes);
            System.out.printf("CLIMATE263-SEED-WARM points=%d repeats=9 gpu=%.3f/%.3fms cpu=%.3f/%.3fms ratio=%.3f%n",
                    count, gpuTimes[0], gpuTimes[4], cpuTimes[0], cpuTimes[4], gpuTimes[4] / cpuTimes[4]);
        }
    }

    /** Untimed raw check at the exact quart coordinates used by the holder consumer. */
    private static void assertCandidateRawMatches(BlockPos[] points, long seed,
            caeruleusTait.world.preview.backend.worker.gpu.GpuClimateSampler26.Session session,
            Holder<Biome>[] holders) {
        var state = RandomState.createForTesting(lookup.lookupOrThrow(Registries.NOISE), seed, overworld);
        var reference = state.createClimateSampler(SamplerContext.EMPTY_UNCACHED);
        double[] packed = new double[points.length * 3];
        for (int i = 0; i < points.length; i++) {
            packed[i * 3] = (points[i].getX() >> 2) << 2;
            packed[i * 3 + 1] = (points[i].getY() >> 2) << 2;
            packed[i * 3 + 2] = (points[i].getZ() >> 2) << 2;
        }
        try (var sampler = caeruleusTait.world.preview.backend.worker.gpu.GpuClimateSampler26.create(
                session, state, overworld.noiseRouter())) {
            assertNotNull(sampler);
            var raw = sampler.trySample(packed, points.length, () -> false);
            assertNotNull(raw);
            for (int i = 0; i < points.length; i++) {
                int x = (int) packed[i * 3], y = (int) packed[i * 3 + 1], z = (int) packed[i * 3 + 2];
                float[] expected = {reference.temperature().sampleValue(x, y, z),
                        reference.humidity().sampleValue(x, y, z), reference.continentalness().sampleValue(x, y, z),
                        reference.erosion().sampleValue(x, y, z), reference.depth().sampleValue(x, y, z),
                        reference.weirdness().sampleValue(x, y, z)};
                for (int c = 0; c < 6; c++) assertEquals(Float.floatToRawIntBits(expected[c]),
                        Float.floatToRawIntBits(raw[i * 6 + c]), "raw seed " + seed + " point " + i + " channel " + c);
                assertEquals(holders[i], biomeSource.getNoiseBiome(Climate.target(raw[i * 6], raw[i * 6 + 1],
                        raw[i * 6 + 2], raw[i * 6 + 3], raw[i * 6 + 4], raw[i * 6 + 5])));
            }
        }
    }

    private static Holder<Biome>[] candidateBatch(BlockPos[] points, long seed) {
        try (var sampler = sampler(biomeSource, overworld, seed)) {
            Holder<Biome>[] holders = sampler.biomeHoldersAtUnselected(points, () -> false);
            assertNotNull(holders, "ordinary overworld batch must run on the GPU");
            return holders;
        }
    }

    @SuppressWarnings("unchecked")
    private static Holder<Biome>[] candidatePoints(BlockPos[] points, long seed) {
        try (var sampler = sampler(biomeSource, overworld, seed)) {
            Holder<Biome>[] holders = new Holder[points.length];
            for (int i = 0; i < points.length; i++) {
                var pos = points[i];
                holders[i] = sampler.biomeHolderAt(pos.getX(), pos.getY(), pos.getZ());
            }
            return holders;
        }
    }

    @Test
    void netherPresetStaysOnTheCpu() {
        try (var probe = caeruleusTait.world.preview.backend.worker.gpu.VulkanGpu.createOrNull()) {
            Assumptions.assumeTrue(probe != null && probe.supportsFloat64(), "Vulkan fp64 unavailable");
        }
        final NoiseGeneratorSettings nether = lookup.lookupOrThrow(Registries.NOISE_SETTINGS)
                .getOrThrow(NoiseGeneratorSettings.NETHER).value();
        final MultiNoiseBiomeSource netherSource = MultiNoiseBiomeSource.createFromList(
                new MultiNoiseBiomeSourceParameterList(
                        MultiNoiseBiomeSourceParameterList.Preset.NETHER,
                        lookup.lookupOrThrow(Registries.BIOME)).parameters());
        final LightweightSeedSampler sampler = sampler(netherSource, nether);
        try {
            final BlockPos[] points = new BlockPos[300];
            for (int i = 0; i < points.length; i++) {
                points[i] = new BlockPos((i % 20) * 12, 64, (i / 20) * 12);
            }
            assertNull(sampler.biomeHoldersAtUnselected(points, () -> false),
                    "the nether climate router must stay on the CPU");
        } finally {
            sampler.close();
        }
    }
}
