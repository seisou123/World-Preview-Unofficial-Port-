package caeruleusTait.world.preview.backend.analysis;

import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.QuartPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.data.registries.VanillaRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.NoiseBiomeResolver;
import net.minecraft.world.level.biome.BiomeSource;
import net.minecraft.world.level.biome.Climate;
import net.minecraft.world.level.biome.MultiNoiseBiomeSource;
import net.minecraft.world.level.biome.MultiNoiseBiomeSourceParameterList;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.densityfunction.SamplerContext;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Checks cached resolver sampling against an independent vanilla resolver. */
class LightweightSeedSamplerResolverCacheTest {

    private static HolderLookup.Provider lookup;
    private static NoiseGeneratorSettings overworld;
    private static MultiNoiseBiomeSource biomeSource;
    private static volatile long sink;

    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        lookup = VanillaRegistries.createWorldLookup();
        overworld = lookup.lookupOrThrow(Registries.NOISE_SETTINGS)
                .getOrThrow(NoiseGeneratorSettings.OVERWORLD).value();
        biomeSource = MultiNoiseBiomeSource.createFromList(
                new MultiNoiseBiomeSourceParameterList(
                        MultiNoiseBiomeSourceParameterList.Preset.OVERWORLD,
                        lookup.lookupOrThrow(Registries.BIOME)).parameters());
    }

    private static LightweightSeedSampler sampler(long seed) {
        return sampler(seed, biomeSource);
    }

    private static LightweightSeedSampler sampler(long seed, BiomeSource source) {
        final RandomState state = RandomState.createForTesting(
                lookup.lookupOrThrow(Registries.NOISE), seed, overworld);
        final NoiseBasedChunkGenerator generator = new NoiseBasedChunkGenerator(source,
                Holder.direct(overworld));
        return new LightweightSeedSampler(
                source,
                generator,
                new LightweightSeedSampler.RegistryAccessBundle(
                        RegistryAccess.EMPTY,
                        lookup.lookupOrThrow(Registries.STRUCTURE),
                        lookup.lookupOrThrow(Registries.STRUCTURE_SET)),
                state,
                seed,
                LevelHeightAccessor.create(overworld.noiseSettings().minY(),
                        overworld.noiseSettings().height()),
                null);
    }

    @Test
    void benchmarkResolverReuse() {
        Assumptions.assumeTrue(Boolean.getBoolean("worldpreview.resolverBench"),
                "set -Dworldpreview.resolverBench=true to run the resolver benchmark");
        final RandomState state = RandomState.createForTesting(
                lookup.lookupOrThrow(Registries.NOISE), 20261216L, overworld);
        final Climate.Sampler freshClimate = state.createClimateSampler(
                SamplerContext.builder().enableCaches().build());
        final BiomeSource source = biomeSource;
        final NoiseBiomeResolver fresh = (x, y, z) -> source.createResolver(freshClimate).getNoiseBiome(x, y, z);
        final BlockPos[] points = new BlockPos[4096];
        for (int i = 0; i < points.length; i++) {
            points[i] = new BlockPos(-511 + (i & 63) * 17,
                    -61 + (i >> 6) * 5, -977 + (i * 13 & 63) * 19);
        }
        @SuppressWarnings("unchecked")
        final Holder<Biome>[][] results = new Holder[2][points.length];
        final long[][] elapsed = new long[2][];
        final long[][] allocated = new long[2][];
        final int warmups = 16;
        final int repeats = Math.max(20, Integer.getInteger("worldpreview.resolverBenchRepeats", 40));
        for (int path = 0; path < 2; path++) {
            elapsed[path] = new long[repeats];
            allocated[path] = new long[repeats];
        }
        final var bean = java.lang.management.ManagementFactory.getThreadMXBean();
        final com.sun.management.ThreadMXBean allocation = bean instanceof com.sun.management.ThreadMXBean mx
                && mx.isThreadAllocatedMemorySupported() ? mx : null;
        if (allocation != null) allocation.setThreadAllocatedMemoryEnabled(true);
        final long thread = Thread.currentThread().threadId();

        try (var cached = sampler(20261216L)) {
            for (int round = 0; round < warmups + repeats; round++) {
                final int[] order = (round & 1) == 0 ? new int[]{0, 1, 1, 0} : new int[]{1, 0, 0, 1};
                for (int path : order) {
                    final long before = allocation == null ? -1 : allocation.getThreadAllocatedBytes(thread);
                    final long start = System.nanoTime();
                    if (path == 0) {
                        for (int i = 0; i < points.length; i++) {
                            final BlockPos point = points[i];
                            results[path][i] = fresh.getNoiseBiome(QuartPos.fromBlock(point.getX()),
                                    QuartPos.fromBlock(point.getY()), QuartPos.fromBlock(point.getZ()));
                        }
                    } else {
                        for (int i = 0; i < points.length; i++) {
                            final BlockPos point = points[i];
                            results[path][i] = cached.biomeHolderAt(point.getX(), point.getY(), point.getZ());
                        }
                    }
                    final long duration = System.nanoTime() - start;
                    final long after = allocation == null ? -1 : allocation.getThreadAllocatedBytes(thread);
                    long checksum = 0;
                    for (Holder<Biome> value : results[path]) checksum += System.identityHashCode(value);
                    sink = checksum;
                    if (round >= warmups) {
                        final int repeat = round - warmups;
                        elapsed[path][repeat] += duration;
                        if (before < 0 || after < before) allocated[path][repeat] = -1;
                        else if (allocated[path][repeat] >= 0) allocated[path][repeat] += after - before;
                    }
                }
                for (int i = 0; i < points.length; i++) {
                    assertSame(results[0][i], results[1][i], "resolver benchmark parity at " + points[i]);
                }
                if (round >= warmups) {
                    final int repeat = round - warmups;
                    System.out.printf("RESOLVER-RAW repeat=%d points=%d calls=2 fresh_ns=%d cached_ns=%d"
                                    + " fresh_bytes=%d cached_bytes=%d%n", repeat, points.length,
                            elapsed[0][repeat], elapsed[1][repeat], allocated[0][repeat], allocated[1][repeat]);
                }
            }
        }
        for (int path = 0; path < 2; path++) {
            final long[] sorted = elapsed[path].clone();
            java.util.Arrays.sort(sorted);
            final long[] head = java.util.Arrays.copyOfRange(elapsed[path], 0, repeats / 2);
            final long[] tail = java.util.Arrays.copyOfRange(elapsed[path], repeats - repeats / 2, repeats);
            java.util.Arrays.sort(head);
            java.util.Arrays.sort(tail);
            System.out.printf("RESOLVER-SUMMARY path=%s points=%d calls=2 repeats=%d median_ns=%d min_ns=%d"
                            + " trend_pct=%.3f%n", path == 0 ? "fresh" : "cached", points.length,
                    repeats, sorted[repeats / 2], sorted[0],
                    100.0 * (tail[tail.length / 2] / (double) head[head.length / 2] - 1.0));
        }
    }

    @Test
    void wrappedSourcesKeepPerCallResolverCreationForEveryQueryEntryPoint() {
        final AtomicInteger creations = new AtomicInteger();
        final BiomeSource wrapper = new BiomeSource() {
            @Override
            protected com.mojang.serialization.MapCodec<? extends BiomeSource> codec() {
                throw new UnsupportedOperationException("test source is not serializable");
            }

            @Override
            protected java.util.stream.Stream<Holder<Biome>> collectPossibleBiomes() {
                return biomeSource.possibleBiomes().stream();
            }

            @Override
            public NoiseBiomeResolver createResolver(Climate.Sampler climate) {
                creations.incrementAndGet();
                return biomeSource.createResolver(climate);
            }
        };
        final BlockPos point = new BlockPos(-17, 65, 23);
        try (var wrapped = sampler(42L, wrapper); var reference = sampler(42L)) {
            assertEquals(0, creations.get(), "construction must not eagerly create a wrapper resolver");
            final Holder<Biome> expected = reference.biomeHolderAt(point.getX(), point.getY(), point.getZ());
            final Identifier id = expected.unwrapKey().orElseThrow().identifier();
            for (int repeat = 0; repeat < 2; repeat++) {
                assertSame(expected, wrapped.biomeHolderAt(point.getX(), point.getY(), point.getZ()));
                assertTrue(wrapped.sampleContains(point.getX(), point.getY(), point.getZ(), id));
                assertTrue(wrapped.sampleContainsAny(point.getX(), point.getY(), point.getZ(), Set.of(id)));
                assertEquals(id, wrapped.biomeAt(point.getX(), point.getY(), point.getZ()));
                assertEquals((repeat + 1) * 4, creations.get(), "every wrapper query keeps its factory call");
            }
        }
    }

    @Test
    void cachedResolverMatchesIndependentVanillaResolverAcrossSeedsAndCoordinates() {
        final List<BlockPos> points = List.of(
                new BlockPos(-511, -17, -255),
                new BlockPos(-17, 65, 23),
                new BlockPos(7, 72, -9),
                new BlockPos(0, 0, 0),
                new BlockPos(129, -5, 511));

        for (long seed : new long[]{0L, -1L, 42L, 20261216L}) {
            final RandomState referenceState = RandomState.createForTesting(
                    lookup.lookupOrThrow(Registries.NOISE), seed, overworld);
            final var referenceResolver = biomeSource.createResolver(
                    referenceState.createClimateSampler(SamplerContext.EMPTY_UNCACHED));

            try (var sampler = sampler(seed)) {
                for (BlockPos pos : points) {
                    final int x = pos.getX();
                    final int y = pos.getY();
                    final int z = pos.getZ();
                    final Holder<Biome> expected = referenceResolver.getNoiseBiome(
                            QuartPos.fromBlock(x), QuartPos.fromBlock(y), QuartPos.fromBlock(z));
                    final Holder<Biome> actual = sampler.biomeHolderAt(x, y, z);
                    final String context = "seed=" + seed + ", pos=" + pos;

                    assertSame(expected, actual, "holder identity: " + context);
                    final Identifier expectedId = expected.unwrapKey().orElseThrow().identifier();
                    assertTrue(sampler.sampleContains(x, y, z, expectedId), "sampleContains: " + context);
                    assertTrue(sampler.sampleContainsAny(x, y, z, Set.of(expectedId)),
                            "sampleContainsAny: " + context);
                    assertEquals(expectedId, sampler.biomeAt(x, y, z), "biomeAt: " + context);
                }
            }
        }
    }
}
