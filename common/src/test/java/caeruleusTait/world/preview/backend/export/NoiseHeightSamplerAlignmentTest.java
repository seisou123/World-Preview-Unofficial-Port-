// Modified from original World Preview (https://modrinth.com/mod/world-preview).
// See CHANGES.md for details.
package caeruleusTait.world.preview.backend.export;

import caeruleusTait.world.preview.mixin.NoiseChunkAccessor;
import net.minecraft.SharedConstants;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.registries.Registries;
import net.minecraft.data.registries.VanillaRegistries;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.biome.Biomes;
import net.minecraft.world.level.biome.FixedBiomeSource;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.Aquifer;
import net.minecraft.world.level.levelgen.DensityFunctions;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.NoiseChunk;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.blending.Blender;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.junit.jupiter.api.MethodOrderer;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.*;

/** Real vanilla worldgen driven by the production CPU group/cell loops. */
@TestMethodOrder(MethodOrderer.MethodName.class)
class NoiseHeightSamplerAlignmentTest {
    private static HolderLookup.Provider lookup;

    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        lookup = VanillaRegistries.createLookup();
    }

    @Test
    void offsetAndAlignedGridsMatchVanillaIncludingAmplifiedHighSurfaces() {
        int columns = 0;
        int mismatches = 0;
        long cpuNanos = 0;
        long referenceNanos = 0;
        for (var key : List.of(NoiseGeneratorSettings.OVERWORLD, NoiseGeneratorSettings.AMPLIFIED)) {
            Fixture fixture = new Fixture(lookup.lookupOrThrow(Registries.NOISE_SETTINGS).getOrThrow(key).value());
            for (int[] origin : new int[][]{{-19, 11}, {1231, -567}, {-20, 8}}) {
                for (int step : new int[]{1, 2, 3, 4, 8}) {
                    long start = System.nanoTime();
                    int[] actual = fixture.scan(origin[0], origin[1], step, 5, 6, -64, 255, () -> false);
                    cpuNanos += System.nanoTime() - start;
                    start = System.nanoTime();
                    int[] expected = fixture.reference(origin[0], origin[1], step, 5, 6, -64, 255);
                    referenceNanos += System.nanoTime() - start;
                    mismatches += differences(expected, actual);
                    columns += actual.length;
                    assertArrayEquals(expected, actual,
                            "preset=" + key + " origin=" + Arrays.toString(origin) + " step=" + step);
                }
            }
        }
        System.out.printf("EXPORT_EXACT columns=%d mismatches=%d cpu=%.3fms vanillaAPI=%.3fms%n",
                columns, mismatches, cpuNanos / 1e6, referenceNanos / 1e6);
    }

    @Test
    void multipleGroupsAndClippedCellsMatchVanilla() {
        Fixture fixture = amplified();
        int columns = 0;
        long start = System.nanoTime();
        long cpuNanos = 0;
        for (int[] grid : new int[][]{{-19, 11, 8, 19, 18}, {1231, -567, 3, 46, 4},
                {-149, -131, 33, 6, 5}}) {
            for (int[] range : new int[][]{{-64, 255}, {-61, 251}}) {
                long cpuStart = System.nanoTime();
                int[] actual = fixture.scan(grid[0], grid[1], grid[2], grid[3], grid[4],
                        range[0], range[1], () -> false);
                cpuNanos += System.nanoTime() - cpuStart;
                int[] expected = fixture.reference(grid[0], grid[1], grid[2], grid[3], grid[4],
                        range[0], range[1]);
                assertArrayEquals(expected, actual, "grid=" + Arrays.toString(grid)
                        + " range=" + Arrays.toString(range));
                columns += actual.length;
            }
        }
        System.out.printf("EXPORT_GROUPS columns=%d mismatches=0 cpu=%.3fms elapsed=%.3fms%n",
                columns, cpuNanos / 1e6, (System.nanoTime() - start) / 1e6);
    }

    @Test
    void emptyAndAirOnlyRangesWriteUnsampledWithoutBuildingEmptyChunks() {
        Fixture fixture = amplified();
        NoiseHeightSampler sampler = fixture.sampler(10, 9);
        int[] out = new int[]{123, 456};
        AtomicInteger chunks = new AtomicInteger();
        sampler.fillGridCpu(-19, 11, 3, 2, 1, out, () -> false, (x, z, count) -> {
            chunks.incrementAndGet();
            throw new AssertionError("Empty range must not construct a chunk");
        }, ReflectionAccess::new);
        assertArrayEquals(new int[]{Integer.MIN_VALUE, Integer.MIN_VALUE}, out);
        assertEquals(0, chunks.get());
        int[] above = fixture.scan(-19, 11, 3, 2, 1, 1000, 1100, () -> false);
        assertArrayEquals(new int[]{Integer.MIN_VALUE, Integer.MIN_VALUE}, above);
        assertArrayEquals(new int[]{Integer.MIN_VALUE, Integer.MIN_VALUE},
                fixture.scan(-19, 11, 1, 2, 1, 319, 319, () -> false));
        sampler.fillGridCpu(Integer.MAX_VALUE, 0, 1, 0, 3, new int[0], () -> false,
                (x, z, count) -> { throw new AssertionError("Empty grid constructed a chunk"); },
                ReflectionAccess::new);
    }

    @Test
    void cancellationBeforeAndDuringAGroupStopsInterpolation() {
        Fixture fixture = amplified();
        NoiseHeightSampler sampler = fixture.sampler(-64, 255);
        assertThrows(CancellationException.class, () -> sampler.fillGridCpu(-19, 11, 1, 5, 6,
                new int[30], () -> true, (x, z, count) -> {
                    throw new AssertionError("Cancelled request constructed a chunk");
                }, ReflectionAccess::new));
        AtomicInteger checks = new AtomicInteger();
        NoiseChunk[] chunk = new NoiseChunk[1];
        assertThrows(CancellationException.class, () -> sampler.fillGridCpu(-19, 11, 1, 5, 6,
                new int[30], () -> checks.incrementAndGet() >= 4, (x, z, count) -> {
                    chunk[0] = fixture.chunk(x, z, count);
                    return chunk[0];
                }, ReflectionAccess::new));
        assertNotNull(chunk[0]);
        assertFalse((Boolean) ReflectionAccess.get(chunk[0], "interpolating"));
        assertArrayEquals(fixture.reference(-19, 11, 1, 5, 6, -64, 255),
                fixture.scan(-19, 11, 1, 5, 6, -64, 255, () -> false));
    }

    @Test
    void invalidGridArgumentsFailBeforeConstruction() {
        NoiseHeightSampler sampler = amplified().sampler(-64, 255);
        int[][] cases = {{0, 0, 0, 1, 1}, {0, 0, -1, 1, 1}, {0, 0, 1, -1, 1},
                {0, 0, 1, 1, -1}, {0, 0, 1, 2, 2}, {0, 0, Integer.MAX_VALUE, 3, 1},
                {Integer.MAX_VALUE, 0, 1, 2, 1}, {0, Integer.MAX_VALUE, 1, 1, 2},
                {Integer.MIN_VALUE, 0, Integer.MAX_VALUE, 3, 1}, {0, 0, 1, 65536, 65536}};
        for (int[] grid : cases) {
            assertThrows(IllegalArgumentException.class,
                    () -> sampler.fillGrid(grid[0], grid[1], grid[2], grid[3], grid[4],
                            new int[3], () -> false), Arrays.toString(grid));
        }
        assertThrows(IllegalArgumentException.class,
                () -> sampler.fillGrid(0, 0, 1, 1, 1, null, () -> false));
    }

    @Test
    void collectorHandlesIntegerEdgesWithoutWrapping() {
        int[] xs = new int[16], zs = new int[16], indices = new int[16];
        double[] dx = new double[16], dz = new double[16];
        int count = NoiseHeightSampler.collectCellColumns(Integer.MAX_VALUE - 3, Integer.MAX_VALUE - 3,
                4, 1, Integer.MAX_VALUE, Integer.MAX_VALUE, Integer.MAX_VALUE, Integer.MAX_VALUE,
                1, xs, zs, dx, dz, indices);
        assertEquals(1, count);
        assertEquals(Integer.MAX_VALUE, xs[0]);
        assertEquals(Integer.MAX_VALUE, zs[0]);
        assertEquals(0, indices[0]);
        assertEquals(0.75, dx[0]);
        count = NoiseHeightSampler.collectCellColumns(-4, 0, 4, Integer.MAX_VALUE,
                Integer.MIN_VALUE, 0, -1, 0, 2, xs, zs, dx, dz, indices);
        assertEquals(1, count);
        assertEquals(-1, xs[0]);
        assertEquals(1, indices[0]);
    }

    @Test
    void zCpuTimingAfterCorrectness() {
        Fixture fixture = amplified();
        long[] elapsed = new long[5];
        int[] expected = fixture.reference(-19, 11, 4, 17, 18, -64, 255);
        for (int i = -2; i < elapsed.length; i++) {
            long start = System.nanoTime();
            int[] actual = fixture.scan(-19, 11, 4, 17, 18, -64, 255, () -> false);
            long nanos = System.nanoTime() - start;
            assertArrayEquals(expected, actual);
            if (i >= 0) {
                elapsed[i] = nanos;
            }
        }
        Arrays.sort(elapsed);
        System.out.printf("EXPORT_CPU_BENCH preset=amplified columns=306 stride=4 repeats=5 "
                        + "min=%.3fms median=%.3fms max=%.3fms%n",
                elapsed[0] / 1e6, elapsed[2] / 1e6, elapsed[4] / 1e6);
    }

    private static Fixture amplified() {
        return new Fixture(lookup.lookupOrThrow(Registries.NOISE_SETTINGS)
                .getOrThrow(NoiseGeneratorSettings.AMPLIFIED).value());
    }

    private static int differences(int[] expected, int[] actual) {
        int count = 0;
        for (int i = 0; i < expected.length; i++) {
            if (expected[i] != actual[i]) {
                count++;
            }
        }
        return count;
    }

    private static final class Fixture {
        final NoiseGeneratorSettings settings;
        final RandomState state;
        final NoiseBasedChunkGenerator generator;

        Fixture(NoiseGeneratorSettings settings) {
            this.settings = settings;
            state = RandomState.create(settings, lookup.lookupOrThrow(Registries.NOISE), 42L);
            generator = new NoiseBasedChunkGenerator(new FixedBiomeSource(lookup
                    .lookupOrThrow(Registries.BIOME).getOrThrow(Biomes.PLAINS)), Holder.direct(settings));
        }

        NoiseHeightSampler sampler(int minY, int maxY) {
            return new NoiseHeightSampler(settings, state, generator, minY, maxY);
        }

        NoiseChunk chunk(int minX, int minZ, int cells) {
            Aquifer.FluidStatus air = new Aquifer.FluidStatus(Integer.MIN_VALUE, Blocks.AIR.defaultBlockState());
            NoiseChunk chunk = new NoiseChunk(cells, state, minX, minZ, settings.noiseSettings(),
                    DensityFunctions.BeardifierMarker.INSTANCE, NoiseHeightSampler.samplingOnly(settings),
                    (x, y, z) -> air, Blender.empty());
            NoiseHeightSampler.configureNoiseChunk(new ReflectionAccess(chunk));
            return chunk;
        }

        int[] scan(int x, int z, int step, int width, int height, int minY, int maxY,
                   BooleanSupplier cancelled) {
            int[] out = new int[width * height];
            // Deliberately do not prefill the sentinel: the production entry owns it.
            sampler(minY, maxY).fillGridCpu(x, z, step, width, height, out, cancelled,
                    this::chunk, ReflectionAccess::new);
            return out;
        }

        int[] reference(int x, int z, int step, int width, int height, int minY, int maxY) {
            int[] out = new int[width * height];
            int cellHeight = settings.noiseSettings().getCellHeight();
            int bottom = Math.floorDiv(minY, cellHeight) * cellHeight;
            int topExclusive = (Math.floorDiv(maxY, cellHeight) + 1) * cellHeight;
            LevelHeightAccessor fullRange = LevelHeightAccessor.create(bottom, topExclusive - bottom);
            for (int iz = 0; iz < height; iz++) {
                for (int ix = 0; ix < width; ix++) {
                    int bx = x + ix * step, bz = z + iz * step;
                    int top = generator.getBaseHeight(bx, bz,
                            Heightmap.Types.OCEAN_FLOOR_WG, fullRange, state);
                    if (top - 1 > maxY) {
                        // For a partial top cell, ask vanilla for the entire column
                        // and apply the exact inclusive bounds without interpolation copies.
                        var column = generator.getBaseColumn(bx, bz, fullRange, state);
                        top = Integer.MIN_VALUE;
                        for (int y = maxY; y >= minY; y--) {
                            if (Heightmap.Types.OCEAN_FLOOR_WG.isOpaque().test(column.getBlock(y))) {
                                top = y + 1;
                                break;
                            }
                        }
                    }
                    out[iz * width + ix] = top == Integer.MIN_VALUE || top - 1 < minY
                            ? Integer.MIN_VALUE : top;
                }
            }
            return out;
        }
    }

    /** Only substitutes Mixin field/method access; worldgen and scanning stay real. */
    private static final class ReflectionAccess implements NoiseChunkAccessor {
        private static final Method STATE = method("getInterpolatedState");
        private final NoiseChunk chunk;

        ReflectionAccess(NoiseChunk chunk) {
            this.chunk = chunk;
        }

        private static Method method(String name) {
            try {
                Method method = NoiseChunk.class.getDeclaredMethod(name);
                method.setAccessible(true);
                return method;
            } catch (ReflectiveOperationException e) {
                throw new AssertionError(e);
            }
        }

        static Object get(NoiseChunk chunk, String name) {
            try {
                Field field = NoiseChunk.class.getDeclaredField(name);
                field.setAccessible(true);
                return field.get(chunk);
            } catch (ReflectiveOperationException e) {
                throw new AssertionError(e);
            }
        }

        private void set(String name, Object value) {
            try {
                Field field = NoiseChunk.class.getDeclaredField(name);
                field.setAccessible(true);
                field.set(chunk, value);
            } catch (ReflectiveOperationException e) {
                throw new AssertionError(e);
            }
        }

        public BlockState invokeGetInterpolatedState() {
            try {
                return (BlockState) STATE.invoke(chunk);
            } catch (ReflectiveOperationException e) {
                throw new AssertionError(e);
            }
        }

        public void setAquifer(Aquifer value) { set("aquifer", value); }
        public Aquifer getAquifer() { return (Aquifer) get(chunk, "aquifer"); }
        public int getCellCountXZ() { return (Integer) get(chunk, "cellCountXZ"); }
        public int getCellWidth() { return (Integer) get(chunk, "cellWidth"); }
        public List<?> getCellCaches() { return (List<?>) get(chunk, "cellCaches"); }
        public List<?> getInterpolators() { return (List<?>) get(chunk, "interpolators"); }
        public void setBlockStateRule(NoiseChunk.BlockStateFiller rule) { set("blockStateRule", rule); }
    }
}
