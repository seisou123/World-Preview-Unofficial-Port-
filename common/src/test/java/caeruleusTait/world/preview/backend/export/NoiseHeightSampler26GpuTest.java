// Modified from original World Preview (https://modrinth.com/mod/world-preview).
// See CHANGES.md for details.
package caeruleusTait.world.preview.backend.export;

import caeruleusTait.world.preview.backend.worker.SampleUtils;
import caeruleusTait.world.preview.backend.worker.gpu.GpuHeightScan26;
import it.unimi.dsi.fastutil.objects.ReferenceOpenHashSet;
import net.minecraft.SharedConstants;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderLookup;
import net.minecraft.tags.BlockTags;
import net.minecraft.tags.TagKey;
import net.minecraft.world.level.block.Block;
import net.minecraft.core.registries.Registries;
import net.minecraft.data.registries.VanillaRegistries;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.RandomState;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.util.Arrays;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** Exercises the real export probe with a lightweight world-state fixture. */
class NoiseHeightSampler26GpuTest {
    private static HolderLookup.Provider lookup;
    private static NoiseGeneratorSettings settings;

    @BeforeAll
    static void bootstrap() {
        try {
            SharedConstants.tryDetectVersion();
            Bootstrap.bootStrap();
            lookup = VanillaRegistries.createWorldLookup();
            settings = lookup.lookupOrThrow(Registries.NOISE_SETTINGS)
                    .getOrThrow(NoiseGeneratorSettings.OVERWORLD).value();
        } catch (Throwable t) {
            Assumptions.abort("Worldgen bootstrap unavailable: " + t);
        }
    }

    @Test
    void exportGpuGridMatchesCpuProbeIncludingFallbackAndPartialCells() throws Exception {
        final SampleUtils utils = worldState(10292992L);
        final GpuHeightScan26 scanner = utils.gpuHeightScan();
        Assumptions.assumeTrue(scanner != null, "Vulkan unavailable");
        final AtomicInteger requests = new AtomicInteger();
        final Holder.Reference<Block> block = SampleUtils.previewSolidBlock(settings).getBlock().builtInRegistryHolder();
        final Field tagField = Holder.Reference.class.getDeclaredField("tags");
        tagField.setAccessible(true);
        @SuppressWarnings("unchecked") final java.util.Set<TagKey<Block>> originalTags =
                (java.util.Set<TagKey<Block>>) tagField.get(block);
        final ReferenceOpenHashSet<TagKey<Block>> heightmapTags = new ReferenceOpenHashSet<>(originalTags);
        heightmapTags.add(BlockTags.BLOCKS_MOTION_IN_HEIGHTMAP);
        tagField.set(block, heightmapTags);
        try (scanner) {
            for (int[] range : new int[][]{{-64, 319}, {-61, 251}, {64, 64}, {200, 207}}) {
                final var cpu = new NoiseHeightSampler26(utils, range[0], range[1]);
                final var accelerated = new NoiseHeightSampler26(utils, range[0], range[1], () -> {
                    requests.incrementAndGet();
                    return scanner;
                });
                assertEquals(0, requests.get() % 8, "constructor must not initialize Vulkan");
                for (int[] grid : new int[][]{{0, 0, 7, 3, 4}, {-31, 17, 9, 7, 1},
                        {-3, -7, 7, 5, 2}, {1233, -567, 9, 5, 3}, {-137, -129, 17, 9, 5},
                        {-14401, -52803, 11, 7, 7}, {127, -129, 1, 13, 1}, {-129, 127, 13, 1, 4}}) {
                    final int[] expected = new int[grid[2] * grid[3]];
                    Arrays.fill(expected, Integer.MIN_VALUE);
                    final int[] actual = expected.clone();
                    cpu.fillGrid(grid[0], grid[1], grid[4], grid[2], grid[3], expected, () -> false);
                    accelerated.fillGrid(grid[0], grid[1], grid[4], grid[2], grid[3], actual, () -> false);
                    assertArrayEquals(expected, actual, "grid=" + Arrays.toString(grid)
                            + " range=" + Arrays.toString(range));
                }
            }
            assertEquals(32, requests.get());
            scanner.close();
            final var fallback = new NoiseHeightSampler26(utils, -64, 319, () -> scanner);
            final var cpu = new NoiseHeightSampler26(utils, -64, 319);
            final int[] expected = new int[35];
            final int[] actual = new int[35];
            Arrays.fill(expected, Integer.MIN_VALUE);
            Arrays.fill(actual, Integer.MIN_VALUE);
            cpu.fillGrid(-31, 17, 1, 7, 5, expected, () -> false);
            fallback.fillGrid(-31, 17, 1, 7, 5, actual, () -> false);
            assertArrayEquals(expected, actual, "closed GPU retains exact CPU fallback");
        } finally {
            tagField.set(block, originalTags);
        }
    }

    @Test
    void canceledExportDoesNotRequestGpuOrPublishPartialHeights() throws Exception {
        final SampleUtils utils = worldState(42L);
        final AtomicInteger requests = new AtomicInteger();
        final var probe = new NoiseHeightSampler26(utils, -64, 319, () -> {
            requests.incrementAndGet();
            return null;
        });
        final int[] out = new int[35];
        Arrays.fill(out, -777);
        final int[] before = out.clone();
        assertThrows(CancellationException.class, () -> probe.fillGrid(-3, 7, 1, 7, 5, out, () -> true));
        assertArrayEquals(before, out);
        assertEquals(0, requests.get());
        assertThrows(IllegalArgumentException.class, () -> probe.fillGrid(0, 0, 0, 7, 5, out, () -> false));
        assertThrows(IllegalArgumentException.class, () -> probe.fillGrid(0, 0, 1, 7, 6, out, () -> false));
        assertThrows(IllegalArgumentException.class, () -> probe.fillGrid(Integer.MAX_VALUE - 1, 0,
                4, 7, 5, out, () -> false));
        assertThrows(IllegalArgumentException.class, () -> probe.fillGrid(Integer.MIN_VALUE + 1, 0,
                1_000_000_000, 7, 5, out, () -> false));
        assertEquals(0, requests.get());
    }

    /** Constructors also create server infrastructure; these tests need only the immutable world state. */
    private static SampleUtils worldState(long seed) throws Exception {
        final Class<?> unsafeClass = Class.forName("sun.misc.Unsafe");
        final Field singleton = unsafeClass.getDeclaredField("theUnsafe");
        singleton.setAccessible(true);
        final Object unsafe = singleton.get(null);
        final SampleUtils utils = (SampleUtils) unsafeClass.getMethod("allocateInstance", Class.class)
                .invoke(unsafe, SampleUtils.class);
        final Field settingsField = SampleUtils.class.getDeclaredField("noiseGeneratorSettings");
        settingsField.setAccessible(true);
        settingsField.set(utils, settings);
        final Field stateField = SampleUtils.class.getDeclaredField("randomState");
        stateField.setAccessible(true);
        stateField.set(utils, RandomState.createForTesting(lookup.lookupOrThrow(Registries.NOISE), seed, settings));
        return utils;
    }
}
