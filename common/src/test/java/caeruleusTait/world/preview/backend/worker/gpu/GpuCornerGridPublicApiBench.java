// Modified from original World Preview (https://modrinth.com/mod/world-preview).
// See CHANGES.md for details.
package caeruleusTait.world.preview.backend.worker.gpu;

import caeruleusTait.world.preview.backend.worker.SampleUtils;
import net.minecraft.SharedConstants;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.registries.Registries;
import net.minecraft.data.registries.VanillaRegistries;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.densityfunction.DensityBuffer;
import net.minecraft.world.level.levelgen.densityfunction.DensitySampler;
import net.minecraft.world.level.levelgen.densityfunction.DensityVolume;
import net.minecraft.world.level.levelgen.densityfunction.SamplerContext;
import net.minecraft.world.level.levelgen.densityfunction.ScopedDensityBuffer;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

import java.lang.management.ManagementFactory;
import java.lang.reflect.Field;
import java.util.Arrays;
import java.util.IdentityHashMap;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Can be compiled/run unchanged against the old compiled baseline: sampling uses only the public
 * create(SampleUtils), rectangular scan and close APIs. No metadata-specific class/method is linked.
 * Run this source alone against each baseline in separate JVMs, with identical production settings.
 * Enable with -Dworldpreview.cornerGridBench=true (at least 9 repeats).
 * Use -Dworldpreview.cornerGridRetentionOnly=true instead for one untimed, serial pass of the
 * same shapes plus large-to-small transitions. Both modes report per-thread exact-cache snapshots.
 * Old packed coordinate payload is derived from existing cornerPositions/cachedBands counters.
 */
class GpuCornerGridPublicApiBench {
    private enum Route { STAGED, BANDED, OFF_GRID }
    private record Workload(String name, int x, int z, int width, int height, int stride, int minY, int maxY,
                            Route route, boolean cachedPass) {}
    private static final Workload[] WORKLOADS = {
            new Workload("aligned-staged-partial", -512, 256, 32, 24, 8, -61, -9, Route.STAGED, false),
            new Workload("aligned-banded-active", -512, 256, 64, 48, 4, -61, 251, Route.BANDED, true),
            new Workload("offgrid-dense-partial", -31, 17, 64, 48, 1, -61, 251, Route.OFF_GRID, false),
            new Workload("offgrid-sparse", -31, 17, 64, 32, 17, -61, 251, Route.OFF_GRID, false)
    };
    // After the original sparse workload, shrink at shifted coordinates, then do the same for dense.
    // All transitions reuse the scanner/context and stay outside the timed groups.
    private static final Workload[] RETENTION_TAIL = {
            new Workload("offgrid-sparse-small-shifted", -30, 18, 16, 8, 17, -61, 251, Route.OFF_GRID, false),
            WORKLOADS[2],
            new Workload("offgrid-dense-small-shifted", -29, 19, 16, 12, 1, -61, 251, Route.OFF_GRID, false)
    };

    /** All diagnostics are discovered reflectively: no metadata-only member is linked into this test. */
    private record Diagnostics(Boolean gpuUpper, Boolean gridUpper, Boolean cacheAvailable,
                               Boolean streaming, Boolean offGrid, long corners, long bands, long cachedBands,
                               long recheckedColumns, long recheckNanos, long gpuNanos) {
        static Diagnostics read(GpuHeightScan26 scanner) throws IllegalAccessException {
            return new Diagnostics(optionalKernelPresent(scanner, "upperKernel"),
                    optionalKernelPresent(scanner, "gridUpperKernel"),
                    optionalKernelPresent(scanner, "columnKernel"), optionalBoolean(scanner, "lastStreaming"),
                    optionalBoolean(scanner, "lastOffGrid"), counter(scanner, "lastCornerPositions"),
                    counter(scanner, "lastBands"), counter(scanner, "lastCachedBands"),
                    counter(scanner, "lastRecheckedColumns"), counter(scanner, "lastRecheckNanos"),
                    counter(scanner, "lastGpuNanos"));
        }

        String upperPath() { return Boolean.TRUE.equals(gpuUpper) ? "gpu" : "cpu-or-unverified"; }
        String cornerPath() { return cachedBands > 0 ? "gpu-column-cached" : "gpu-independent"; }
    }

    @Test
    void benchmarkPublicHeightGridAgainstOldCompiledBaseline() throws Exception {
        final boolean retentionOnly = Boolean.getBoolean("worldpreview.cornerGridRetentionOnly");
        Assumptions.assumeTrue(retentionOnly || Boolean.getBoolean("worldpreview.cornerGridBench"),
                "explicit coordinate-input A/B or cache-retention probe only");
        final int repeats = retentionOnly ? 0 : Integer.getInteger("worldpreview.cornerGridBenchRepeats", 9);
        if (!retentionOnly && repeats < 9) throw new IllegalArgumentException("coordinate-input benchmark requires at least 9 repeats");
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        final HolderLookup.Provider lookup = VanillaRegistries.createWorldLookup();
        final var settings = lookup.lookupOrThrow(Registries.NOISE_SETTINGS)
                .getOrThrow(NoiseGeneratorSettings.OVERWORLD).value();
        final var state = RandomState.create(lookup.lookupOrThrow(Registries.NOISE), 10292992L, settings);
        final var density = state.samplersWithContext(SamplerContext.builder().enableCaches().build())
                .get(settings.noiseRouter().finalDensity());
        final SampleUtils utils = worldState(settings, state);
        final var bean = retentionOnly ? null : ManagementFactory.getPlatformMXBean(com.sun.management.ThreadMXBean.class);
        final boolean allocationAvailable = bean != null && bean.isThreadAllocatedMemorySupported();
        if (allocationAvailable) bean.setThreadAllocatedMemoryEnabled(true);
        try (GpuHeightScan26 scanner = GpuHeightScan26.create(utils)) {
            assertNotNull(scanner, "GPU must actually be available for an A/B result");
            final Field metadataBytes = optionalField("lastCornerInputBytes");
            System.out.printf("CORNER-GRID-AB label=%s input=%s jvm=%s repeats=%d allocation=%s mode=%s%n",
                    System.getProperty("worldpreview.cornerGridBenchLabel", "unspecified"),
                    metadataBytes == null ? "packed-baseline" : "metadata", System.getProperty("java.version"),
                    repeats, allocationAvailable, retentionOnly ? "retention-only" : "timed");
            boolean observedRecheck = false;
            String previous = "none";
            for (Workload w : WORKLOADS) {
                if (retentionOnly) {
                    observedRecheck = probeUntimed(scanner, density, w, previous, observedRecheck);
                    previous = w.name;
                    continue;
                }
                final int[] expected = vanillaGrid(density, w);
                final long coldStart = System.nanoTime();
                final int[] cold = sample(scanner, w);
                final long coldNanos = System.nanoTime() - coldStart;
                assertNotNull(cold, w.name);
                assertArrayEquals(expected, cold, w.name + " cold");
                final long expectedChecksum = checksum(expected);
                assertEquals(expectedChecksum, checksum(cold));
                assertPath(w, Diagnostics.read(scanner));
                for (int warm = 0; warm < 3; warm++) {
                    assertArrayEquals(expected, sample(scanner, w), w.name);
                    assertPath(w, Diagnostics.read(scanner));
                }
                final Diagnostics warmed = Diagnostics.read(scanner);
                final long[] nanos = new long[repeats];
                final long[] allocated = new long[repeats];
                final long[] gpuNanos = new long[repeats];
                final long[] recheckNanos = new long[repeats];
                final long[] otherNanos = new long[repeats];
                long coordinateBytes = -1;
                for (int run = 0; run < repeats; run++) {
                    final long startAllocation = allocationAvailable ? bean.getThreadAllocatedBytes(Thread.currentThread().threadId()) : -1;
                    final long start = System.nanoTime();
                    final int[] actual = sample(scanner, w);
                    nanos[run] = System.nanoTime() - start;
                    allocated[run] = allocationAvailable
                            ? bean.getThreadAllocatedBytes(Thread.currentThread().threadId()) - startAllocation : -1;
                    assertNotNull(actual, w.name + " must not silently fall back");
                    assertArrayEquals(expected, actual, w.name + " run=" + run);
                    final long actualChecksum = checksum(actual);
                    assertEquals(expectedChecksum, actualChecksum, w.name + " result checksum");
                    final Diagnostics d = Diagnostics.read(scanner);
                    assertPath(w, d);
                    // Compare the same warmed request, not a hard-coded terrain-dependent count.
                    assertEquals(warmed.corners, d.corners, "corner path changed after warmup");
                    assertEquals(warmed.bands, d.bands, "band count changed after warmup");
                    assertEquals(warmed.cachedBands, d.cachedBands, "cache path changed after warmup");
                    assertEquals(warmed.recheckedColumns, d.recheckedColumns, "CPU precision rechecks changed after warmup");
                    gpuNanos[run] = d.gpuNanos;
                    recheckNanos[run] = d.recheckNanos;
                    otherNanos[run] = nanos[run] - d.gpuNanos - d.recheckNanos;
                    final long bytes = metadataBytes == null
                            ? d.corners * 3 * Double.BYTES + d.cachedBands * 3 * Double.BYTES
                            : metadataBytes.getLong(scanner);
                    if (coordinateBytes >= 0) assertEquals(coordinateBytes, bytes, "stable request must upload the same coordinate payload");
                    coordinateBytes = bytes;
                    System.out.printf("CORNER-GRID-AB-SAMPLE workload=%s run=%d scanNs=%d gpuDispatchNs=%d"
                                    + " cpuRecheckNs=%d otherNs=%d recheckedColumns=%d upper=%s cornerPath=%s"
                                    + " bands=%d cachedBands=%d offGrid=%s streaming=%s checksum=%016x%n",
                            w.name, run, nanos[run], d.gpuNanos, d.recheckNanos, otherNanos[run],
                            d.recheckedColumns, d.upperPath(), d.cornerPath(), d.bands, d.cachedBands,
                            d.offGrid, d.streaming, actualChecksum);
                }
                Arrays.sort(nanos);
                Arrays.sort(allocated);
                Arrays.sort(gpuNanos);
                Arrays.sort(recheckNanos);
                Arrays.sort(otherNanos);
                System.out.printf("CORNER-GRID-AB workload=%s size=%dx%d stride=%d y=%d..%d coldMs=%.3f"
                                + " minMs=%.3f medianMs=%.3f javaBytesPerScan=%d coordinateUploadPayloadBytes=%d"
                                + " byteSource=%s upper=%s gridUpper=%s cornerPath=%s cacheAvailable=%s"
                                + " corners=%d bands=%d cachedBands=%d recheckedColumns=%d"
                                + " gpuMinMs=%.3f gpuMedianMs=%.3f recheckMinMs=%.3f recheckMedianMs=%.3f"
                                + " otherMedianMs=%.3f offGrid=%s streaming=%s checksum=%016x parity=all%n",
                        w.name, w.width, w.height, w.stride, w.minY, w.maxY, coldNanos / 1e6,
                        nanos[0] / 1e6, nanos[repeats / 2] / 1e6, allocated[repeats / 2], coordinateBytes,
                        metadataBytes == null ? "old-packed-layout-model" : "submission-payload-counter",
                        warmed.upperPath(), warmed.gridUpper, warmed.cornerPath(), warmed.cacheAvailable,
                        warmed.corners, warmed.bands, warmed.cachedBands, warmed.recheckedColumns,
                        gpuNanos[0] / 1e6, gpuNanos[repeats / 2] / 1e6,
                        recheckNanos[0] / 1e6, recheckNanos[repeats / 2] / 1e6,
                        otherNanos[repeats / 2] / 1e6, warmed.offGrid, warmed.streaming, expectedChecksum);
                observedRecheck |= warmed.recheckedColumns > 0;
                reportRetention(scanner, w, previous, "after-timed-group", observedRecheck, warmed, expectedChecksum);
                previous = w.name;
            }
            for (Workload w : RETENTION_TAIL) {
                observedRecheck = probeUntimed(scanner, density, w, previous, observedRecheck);
                previous = w.name;
            }
        }
    }

    private static boolean probeUntimed(GpuHeightScan26 scanner, DensitySampler.Bound density,
                                        Workload w, String previous, boolean observedRecheck) throws Exception {
        final int[] expected = vanillaGrid(density, w);
        final int[] actual = sample(scanner, w);
        assertNotNull(actual, w.name + " must not silently fall back");
        assertArrayEquals(expected, actual, w.name);
        final long actualChecksum = checksum(actual);
        assertEquals(checksum(expected), actualChecksum, w.name);
        final Diagnostics d = Diagnostics.read(scanner);
        assertPath(w, d);
        final boolean hasRecheck = observedRecheck || d.recheckedColumns > 0;
        reportRetention(scanner, w, previous, "after-untimed-scan", hasRecheck, d, actualChecksum);
        return hasRecheck;
    }

    private static int[] sample(GpuHeightScan26 scanner, Workload w) {
        return scanner.tryTopSolidHeightGrid(w.x, w.z, w.width, w.height, w.stride, w.minY, w.maxY, () -> false);
    }

    private static void assertPath(Workload w, Diagnostics d) {
        assertEquals(Boolean.TRUE, d.gpuUpper, w.name + " must retain GPU upper; null/positions alone cannot prove it");
        assertEquals(Boolean.FALSE, d.streaming, w.name + " must exercise staged corners rather than streaming");
        assertTrue(d.corners > 0, w.name + " corner diagnostic missing or no corner dispatch");
        assertTrue(d.gpuNanos > 0, w.name + " GPU dispatch timer missing or inactive");
        assertTrue(d.recheckedColumns >= 0 && d.recheckedColumns <= (long) w.width * w.height,
                w.name + " missing/invalid recheck count; nonzero CPU precision corrections are allowed");
        assertTrue(d.recheckNanos >= 0, w.name + " missing CPU recheck timer");
        assertEquals(w.route == Route.OFF_GRID ? Boolean.TRUE : Boolean.FALSE, d.offGrid,
                w.name + " unexpected off-grid path or missing diagnostic");
        if (w.route == Route.BANDED) {
            assertTrue(d.bands > 1, w.name + " must actually run multiple bands");
        } else {
            assertEquals(1, d.bands, w.name + " must run one staged/grid submission");
        }
        if (w.cachedPass) {
            assertEquals(Boolean.TRUE, d.cacheAvailable, w.name + " column cache must remain available");
            assertTrue(d.cachedBands > 0, w.name + " must actually dispatch the column-cache prepass");
        } else {
            assertEquals(0, d.cachedBands, w.name + " must use independent corners");
        }
        if (w.route == Route.OFF_GRID) {
            assertEquals(Boolean.TRUE, d.gridUpper, w.name + " must actually create the GPU off-grid upper kernel");
        }
    }

    private static long checksum(int[] heights) {
        long value = 1;
        for (int height : heights) value = 31 * value + height;
        return value;
    }

    private static Boolean optionalKernelPresent(GpuHeightScan26 scanner, String name) throws IllegalAccessException {
        final Field field = optionalField(name);
        return field == null ? null : field.get(scanner) != null;
    }

    private static Boolean optionalBoolean(GpuHeightScan26 scanner, String name) throws IllegalAccessException {
        final Field field = optionalField(name);
        return field == null ? null : field.getBoolean(scanner);
    }

    private static Field optionalField(String name) {
        try {
            final Field field = GpuHeightScan26.class.getDeclaredField(name);
            field.setAccessible(true);
            return field;
        } catch (NoSuchFieldException e) {
            return null;
        }
    }

    private static long counter(GpuHeightScan26 scanner, String name) throws IllegalAccessException {
        final Field field = optionalField(name);
        return field == null ? -1 : field.getLong(scanner);
    }

    /** A post-scan snapshot of borrowed float[] payloads in one context, not process or peak memory. */
    private record ExactCacheRetention(String layout, int bufferedCells, int uniqueArrays,
                                       long retainedPayloadBytes, long logicalBytes) {
        static ExactCacheRetention read(GpuHeightScan26 scanner) throws ReflectiveOperationException {
            final var local = (ThreadLocal<?>) readField(scanner, "exactDensity");
            if (local == null) throw new IllegalStateException("exactDensity ThreadLocal missing");
            // Caller has observed a recheck on this same synchronous scanning thread.
            final Object value = local.get();
            if (value == null) throw new IllegalStateException("exactDensity value missing on scanning thread");
            final boolean direct = value instanceof DensitySampler.Bound;
            final var bound = (DensitySampler.Bound) (direct ? value : readField(value, "bound"));
            if (bound == null) throw new IllegalStateException("exactDensity Bound missing");
            final var cells = (Object[]) readField(bound.context(), "cacheCells");
            if (cells == null) throw new IllegalStateException("exactDensity cache cells unavailable");
            final var logicalByBacking = new IdentityHashMap<float[], Integer>();
            int bufferedCells = 0;
            for (Object cell : cells) {
                if (cell == null) continue;
                final var buffer = (ScopedDensityBuffer) readField(cell, "buffer");
                if (buffer == null) continue;
                final float[] backing = backingArray(buffer);
                final int size = buffer.size();
                if (backing.length != buffer.capacity() || size < 0 || size > backing.length) {
                    throw new IllegalStateException("invalid cache buffer size/capacity");
                }
                bufferedCells++;
                // If logical prefix views ever share a backing, count the longest prefix only.
                logicalByBacking.merge(backing, size, Math::max);
            }
            long retained = 0;
            long logical = 0;
            for (var entry : logicalByBacking.entrySet()) {
                retained += (long) entry.getKey().length * Float.BYTES;
                logical += (long) entry.getValue() * Float.BYTES;
            }
            return new ExactCacheRetention(direct ? "Bound" : value.getClass().getSimpleName(), bufferedCells,
                    logicalByBacking.size(), retained, logical);
        }
    }

    /** 26.3 exposes no backing accessor; the retention snapshot reads the protected payload. */
    private static float[] backingArray(DensityBuffer buffer) throws ReflectiveOperationException {
        final Field field = DensityBuffer.class.getDeclaredField("values");
        field.setAccessible(true);
        return (float[]) field.get(buffer);
    }

    private static Object readField(Object target, String name) throws ReflectiveOperationException {
        final Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        return field.get(target);
    }

    private static void reportRetention(GpuHeightScan26 scanner, Workload w, String previous, String phase,
                                        boolean observedRecheck, Diagnostics d, long checksum) {
        // No reflection, map allocations or snapshots run inside timed scans or allocation windows.
        final String prefix = String.format("CORNER-GRID-RETENTION label=%s phase=%s previous=%s workload=%s"
                        + " x=%d z=%d size=%dx%d stride=%d y=%d..%d recheckedColumns=%d upper=%s cornerPath=%s"
                        + " offGrid=%s streaming=%s checksum=%016x scope=current-scan-thread-exact-cache-float-payload-only",
                System.getProperty("worldpreview.cornerGridBenchLabel", "unspecified"), phase, previous, w.name,
                w.x, w.z, w.width, w.height, w.stride, w.minY, w.maxY, d.recheckedColumns, d.upperPath(),
                d.cornerPath(), d.offGrid, d.streaming, checksum);
        if (!observedRecheck) {
            // Do not initialize a lazy ThreadLocal solely to measure it.
            System.out.println(prefix + " status=unavailable reason=no-confirmed-recheck-on-current-thread");
            return;
        }
        try {
            final var r = ExactCacheRetention.read(scanner);
            System.out.printf("%s status=available layout=%s bufferedCells=%d uniqueArrays=%d"
                            + " retainedPayloadBytes=%d logicalBytes=%d capacitySlackBytes=%d%n",
                    prefix, r.layout, r.bufferedCells, r.uniqueArrays, r.retainedPayloadBytes, r.logicalBytes,
                    r.retainedPayloadBytes - r.logicalBytes);
        } catch (ReflectiveOperationException | RuntimeException e) {
            System.out.printf("%s status=unavailable reason=%s%n", prefix, e);
        }
    }

    /** Keep original 128-block tile axes and 32-block Y slabs, including truncated export cells. */
    private static int[] vanillaGrid(DensitySampler.Bound density, Workload w) {
        final int[] heights = new int[w.width * w.height];
        Arrays.fill(heights, Integer.MIN_VALUE);
        for (int row = 0; row < w.height;) {
            final int z = w.z + row * w.stride;
            int endRow = row + 1;
            while (endRow < w.height && Math.floorDiv(w.z + endRow * w.stride, 128) == Math.floorDiv(z, 128)) endRow++;
            for (int column = 0; column < w.width;) {
                final int x = w.x + column * w.stride;
                int endColumn = column + 1;
                while (endColumn < w.width && Math.floorDiv(w.x + endColumn * w.stride, 128) == Math.floorDiv(x, 128)) endColumn++;
                int remaining = (endRow - row) * (endColumn - column);
                for (int top = w.maxY; top >= w.minY && remaining > 0; top -= 32) {
                    final int bottom = Math.max(w.minY, top - 31);
                    // Match the legal production copy plan: singleton axes have step 1,
                    // even when neighbouring requested points use a sparse stride.
                    final var volume = new DensityVolume(endColumn - column, top - bottom + 1, endRow - row,
                            x, bottom, z, endColumn - column == 1 ? 1 : w.stride,
                            1, endRow - row == 1 ? 1 : w.stride);
                    try (ScopedDensityBuffer buffer = density.sampleVolume(volume)) {
                        for (int iz = row; iz < endRow; iz++) for (int ix = column; ix < endColumn; ix++) {
                            final int index = iz * w.width + ix;
                            if (heights[index] != Integer.MIN_VALUE) continue;
                            for (int y = top; y >= bottom; y--) {
                                if (buffer.get(volume.indexUnchecked(ix - column, y - bottom, iz - row)) > 0.0F) {
                                    heights[index] = y + 1;
                                    remaining--;
                                    break;
                                }
                            }
                        }
                    }
                }
                column = endColumn;
            }
            row = endRow;
        }
        return heights;
    }

    /** Avoid starting server/executor infrastructure: both versions expose the same public factory. */
    private static SampleUtils worldState(NoiseGeneratorSettings settings, RandomState state) throws Exception {
        final Class<?> unsafeClass = Class.forName("sun.misc.Unsafe");
        final Field singleton = unsafeClass.getDeclaredField("theUnsafe");
        singleton.setAccessible(true);
        final Object unsafe = singleton.get(null);
        final SampleUtils utils = (SampleUtils) unsafeClass.getMethod("allocateInstance", Class.class).invoke(unsafe, SampleUtils.class);
        final Field settingsField = SampleUtils.class.getDeclaredField("noiseGeneratorSettings");
        settingsField.setAccessible(true);
        settingsField.set(utils, settings);
        final Field stateField = SampleUtils.class.getDeclaredField("randomState");
        stateField.setAccessible(true);
        stateField.set(utils, state);
        return utils;
    }
}
