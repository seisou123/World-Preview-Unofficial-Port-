package caeruleusTait.world.preview.client.gui.widgets;

import caeruleusTait.world.preview.backend.storage.PreviewSection;
import caeruleusTait.world.preview.backend.storage.PreviewStorage;
import caeruleusTait.world.preview.backend.color.ColorMap;
import caeruleusTait.world.preview.testing.TestBootstrap;
import com.mojang.blaze3d.platform.NativeImage;
import com.sun.management.ThreadMXBean;
import org.junit.jupiter.api.Test;

import java.lang.management.ManagementFactory;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.Locale;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** Opt in with WP_MINIMAP_AB=true; select each method separately for the two reports. */
class MinimapABBenchTest {
    private static final int Y = 0, Q = 64, OTHER_QUART_Y = 16;
    private static final int BG = 0xff0b0b12;

    @Test
    void storageBoundsSameSourceAB() throws Exception {
        requireBench();
        TestBootstrap.installWorldPreview();
        int warmups = Math.max(1, Integer.getInteger("worldpreview.minimapAB.warmups", 6));
        int repeats = Math.max(1, Integer.getInteger("worldpreview.minimapAB.repeats", 9));
        ThreadMXBean allocation = allocationBean();
        long thread = Thread.currentThread().threadId();
        for (int[] size : new int[][]{{4, 3}, {12, 9}, {24, 18}}) {
            for (Workload workload : Workload.values()) {
                measureBounds(size[0], size[1], workload, warmups, repeats, allocation, thread);
            }
        }
    }

    private enum Workload { COLD, CACHED_UNRELATED_WRITE, ONE_BIOME_SECTION, ALL_BIOME_SECTIONS }

    private static void measureBounds(int cols, int rows, Workload workload, int warmups, int repeats,
                                      ThreadMXBean allocation, long thread) {
        // Cold = a populated storage whose target minimap bounds have never been queried, not cold JVM.
        Fixture fixture = workload == Workload.COLD ? null : new Fixture(cols, rows);
        if (fixture != null) assertArrayEquals(fixture.oracleBounds(), fixture.storage.minimapBounds(Y));
        long[] nanos = new long[repeats], bytes = new long[repeats];
        long[] checksums = new long[warmups + repeats];
        for (int round = 0; round < checksums.length; round++) {
            Fixture current = fixture == null ? new Fixture(cols, rows) : fixture;
            boolean alternate = (round & 1) == 0;
            switch (workload) {
                case COLD -> { }
                case CACHED_UNRELATED_WRITE -> current.unrelatedHeight(alternate);
                case ONE_BIOME_SECTION -> current.changeSingle(alternate);
                case ALL_BIOME_SECTIONS -> current.changeAll(alternate);
            }
            int[] expected = current.oracleBounds(); // No storage or section reads by the oracle.
            // Also pin the intended boundary deltas analytically; an ineffective mutation
            // or a fixture whose other sections mask the moving edge must not benchmark green.
            boolean movedLeft = alternate && (workload == Workload.ONE_BIOME_SECTION || workload == Workload.ALL_BIOME_SECTIONS);
            boolean movedFarEdges = alternate && workload == Workload.ALL_BIOME_SECTIONS;
            assertArrayEquals(new int[]{
                    4 * (current.minQx + (movedLeft ? 5 : 1)),
                    4 * (current.minQz + 2),
                    4 * (current.minQx + (cols - 1) * Q + (movedFarEdges ? 58 : 62)),
                    4 * (current.minQz + (rows - 1) * Q + (movedFarEdges ? 55 : 61))
            }, expected, "fixture edges must exercise this workload");
            long before = allocated(allocation, thread);
            long start = System.nanoTime();
            int[] result = current.storage.minimapBounds(Y); // The entire timed operation, on either main.
            long elapsed = System.nanoTime() - start;
            long after = allocated(allocation, thread);
            assertArrayEquals(expected, result, workload + " " + cols + "x" + rows + " round=" + round);
            checksums[round] = Arrays.hashCode(result);
            if (round >= warmups) {
                nanos[round - warmups] = elapsed;
                bytes[round - warmups] = before < 0 || after < before ? -1 : after - before;
            }
        }
        Arrays.sort(nanos);
        Arrays.sort(bytes);
        System.out.printf(Locale.ROOT, "[minimap-bounds-ab] sections=%dx%d workload=%s warmups=%d repeats=%d "
                        + "minMs=%.6f medianMs=%.6f minThreadBytes=%s medianThreadBytes=%s roundChecksums=%s%n",
                cols, rows, workload, warmups, repeats, nanos[0] / 1_000_000.0, median(nanos) / 1_000_000.0,
                bytes[0] < 0 ? "n/a" : Long.toString(bytes[0]),
                bytes[0] < 0 ? "n/a" : String.format(Locale.ROOT, "%.1f", median(bytes)), Arrays.toString(checksums));
    }

    @Test
    void nativeRasterCountsNewSeamVersusOldScheduleModel() throws Exception {
        requireBench();
        // Reflect only here so this source still compiles against the old main without either seam.
        Class<?> type = Class.forName(getClass().getPackageName() + ".PreviewDataVisualizer");
        Method check = seam(type, "checkMinimapBounds", PreviewStorage.class, int.class, long.class);
        Method regenerate = seam(type, "regenerateMinimap", long.class, Runnable.class, Runnable.class);
        Constructor<?> ctor = type.getDeclaredConstructor(net.minecraft.client.Minecraft.class,
                caeruleusTait.world.preview.client.gui.PreviewDisplayDataProvider.class,
                caeruleusTait.world.preview.backend.WorkManager.class);
        ctor.setAccessible(true);
        Object visualizer = ctor.newInstance(null, null, null);
        TestBootstrap.installWorldPreview();
        Fixture baseline = new Fixture(4, 3), candidate = new Fixture(4, 3);
        int width = 359, height = 227, oldCalls = 0;
        int[] newCalls = {0};
        long oldPainted = 0, newPainted = 0, lastOldUpload = 0, oldCounter = -1;
        long cooldown = 250_000_000L;
        long[] checksums = new long[Event.values().length];
        try (NativeImage oldImage = new NativeImage(width, height, true);
             NativeImage newImage = new NativeImage(width, height, true)) {
            for (Event event : Event.values()) {
                long now = 1_000_000_000L + event.ordinal() * 300_000_000L;
                event.prepare.accept(baseline);
                event.prepare.accept(candidate);

                // Frozen scheduling MODEL (fixed Y/size), not execution of the old Visualizer.
                long counter = baseline.storage.writeCounter();
                boolean oldRan = counter != oldCounter && now - lastOldUpload >= cooldown;
                if (oldRan) {
                    raster(baseline.storage, baseline.storage.minimapBounds(Y), oldImage, width, height);
                    oldCalls++;
                    oldCounter = counter;
                    lastOldUpload = now;
                }
                int[] bounds = (int[]) check.invoke(visualizer, candidate.storage, Y, now);
                int beforeRaster = newCalls[0];
                boolean newRan = (boolean) regenerate.invoke(visualizer, now,
                        (Runnable) () -> {
                            raster(candidate.storage, bounds, newImage, width, height);
                            newCalls[0]++;
                        },
                        (Runnable) () -> { }); // Acknowledge the seam only; no GPU or timed mock submission.
                assertEquals(newRan ? 1 : 0, newCalls[0] - beforeRaster, event.name());
                assertEquals(event.oldRaster, oldRan, event.name());
                assertEquals(event.newRaster, newRan, event.name());
                int[] reference = candidate.oracleBounds();
                assertArrayEquals(reference, bounds, event.name());
                long checksum = 1;
                int painted = 0;
                for (int y = 0; y < height; y++) for (int x = 0; x < width; x++) {
                    int qx = pixelQuart(reference[0], reference[2], x, width);
                    int qz = pixelQuart(reference[1], reference[3], y, height);
                    int expected = ColorMap.argbToAbgr(color(candidate.modelValue(qx, qz)));
                    int actual = newImage.getPixelRGBA(x, y);
                    if (actual != expected || oldImage.getPixelRGBA(x, y) != expected) {
                        fail(event + " pixel " + x + "," + y + " expected=" + Integer.toHexString(expected));
                    }
                    if (actual != ColorMap.argbToAbgr(BG)) painted++;
                    checksum = checksum * 31 + actual;
                }
                int index = event.ordinal();
                checksums[index] = checksum;
                if (index > 0) {
                    assertEquals(event.newRaster, checksum != checksums[index - 1],
                            event + " must exercise the intended image change (or lack thereof)");
                }
                if (oldRan) oldPainted += painted;
                if (newRan) newPainted += painted;
            }
        }
        System.out.printf(Locale.ROOT, "[minimap-raster-counts] raster=%dx%d events=%s roundChecksums=%s%n",
                width, height, Arrays.toString(Event.values()), Arrays.toString(checksums));
        printRasterCounts("old-schedule-model/current-native-raster", oldCalls, oldPainted, width, height);
        printRasterCounts("new-visualizer-seam/current-native-raster", newCalls[0], newPainted, width, height);
    }

    private enum Event {
        FIRST(true, true, f -> { }),
        HEIGHT(true, false, f -> f.unrelatedHeight(true)),
        OTHER_Y(true, false, f -> f.unrelatedY()),
        INTERIOR_BIOME(true, true, f -> f.changeInterior()),
        IDLE(false, false, f -> { }),
        ONE_SECTION(true, true, f -> f.changeSingle(true)),
        ALL_SECTIONS(true, true, f -> f.changeAll(false)),
        HEIGHT_AGAIN(true, false, f -> f.unrelatedHeight(false));

        final boolean oldRaster, newRaster;
        final Consumer<Fixture> prepare;

        Event(boolean oldRaster, boolean newRaster, Consumer<Fixture> prepare) {
            this.oldRaster = oldRaster;
            this.newRaster = newRaster;
            this.prepare = prepare;
        }
    }

    private static void raster(PreviewStorage storage, int[] bounds, NativeImage image, int w, int h) {
        image.fillRect(0, 0, w, h, ColorMap.argbToAbgr(BG));
        storage.fillMinimapImage(Y, bounds[0], bounds[1], bounds[2] - bounds[0], bounds[3] - bounds[1],
                new int[]{color(0), color(1), color(2), color(3)}, image, w, h);
    }

    private static int pixelQuart(int min, int max, int index, int size) {
        return Math.floorDiv(min + (int) (((2L * index + 1) * (max - min)) / (2L * size)), 4);
    }

    private static int color(int id) {
        return switch (id) {
            case 0 -> 0x00000000;
            case 1 -> 0xff245790;
            case 2 -> 0xffa37a41;
            case 3 -> 0xff426d34;
            default -> BG;
        };
    }

    private static void printRasterCounts(String label, int calls, long painted, int w, int h) {
        System.out.printf(Locale.ROOT, "[minimap-raster-counts] variant=%s rasterCalls=%d canvasPixels=%d "
                        + "nonBackgroundPixels=%d gpuSubmissions=0 (counts only)%n",
                label, calls, (long) calls * w * h, painted);
    }

    private static final class Fixture {
        final PreviewStorage storage = new PreviewStorage(-64, 320);
        final int cols, rows, minQx, minQz;
        final PreviewSection[][] sections;
        final boolean[][] alternate;
        boolean interior;

        Fixture(int cols, int rows) {
            this.cols = cols;
            this.rows = rows;
            minQx = -(cols / 2) * Q;
            minQz = -(rows / 2) * Q;
            sections = new PreviewSection[cols][rows];
            alternate = new boolean[cols][rows];
            for (int sx = 0; sx < cols; sx++) for (int sz = 0; sz < rows; sz++) {
                sections[sx][sz] = storage.section4(minQx + sx * Q, 0, minQz + sz * Q, PreviewStorage.FLAG_BIOME);
                assertEquals(Q, sections[sx][sz].size(), "fixture requires one stored value per quart");
                write(sx, sz);
            }
            storage.notifyWrite();
        }

        void unrelatedHeight(boolean phase) {
            var section = storage.section4(minQx, 0, minQz, PreviewStorage.FLAG_HEIGHT);
            section.set(0, 0, (short) (phase ? 81 : 80));
            section.bumpWriteVersion();
            storage.notifyWrite();
        }

        void unrelatedY() {
            var section = storage.section4(minQx, OTHER_QUART_Y, minQz, PreviewStorage.FLAG_BIOME);
            section.set(0, 0, (short) 3);
            section.bumpWriteVersion();
            storage.notifyWrite();
        }

        void changeInterior() {
            interior = true;
            var section = sections[0][rows / 2];
            section.set(32, 32, (short) 3);
            section.bumpWriteVersion();
            storage.notifyWrite();
        }

        void changeSingle(boolean phase) {
            alternate[0][rows / 2] = phase;
            write(0, rows / 2);
            storage.notifyWrite();
        }

        void changeAll(boolean phase) {
            for (int sx = 0; sx < cols; sx++) for (int sz = 0; sz < rows; sz++) {
                alternate[sx][sz] = phase;
                write(sx, sz);
            }
            storage.notifyWrite();
        }

        private void write(int sx, int sz) {
            var section = sections[sx][sz];
            for (int x = 0; x < Q; x++) for (int z = 0; z < Q; z++) {
                section.set(x, z, modelValue(minQx + sx * Q + x, minQz + sz * Q + z));
            }
            section.bumpWriteVersion();
        }

        short modelValue(int qx, int qz) {
            int dx = qx - minQx, dz = qz - minQz;
            if (dx < 0 || dz < 0 || dx >= cols * Q || dz >= rows * Q) return Short.MIN_VALUE;
            int sx = dx / Q, sz = dz / Q, x = dx % Q, z = dz % Q;
            boolean phase = alternate[sx][sz];
            if (sx == 0 && sz == rows / 2 && x == 32 && z == 32) return (short) (interior ? 3 : 1);
            int left = sx == 0 ? (sz == rows / 2 ? (phase ? 5 : 1) : 10) : 0;
            int right = sx == cols - 1 ? (phase ? 57 : 61) : 63;
            int top = sz == 0 ? 2 : 0, bottom = sz == rows - 1 ? (phase ? 54 : 60) : 63;
            if ((sx == cols / 2 && sz == rows / 2) || x < left || x > right || z < top || z > bottom
                    || (x * 3 + z * 5 + sx + sz * 2) % 17 < 3) return Short.MIN_VALUE;
            return (short) ((x + z * 3 + sx + (phase ? 1 : 0)) & 3);
        }

        int[] oracleBounds() {
            int left = Integer.MAX_VALUE, top = Integer.MAX_VALUE;
            int right = Integer.MIN_VALUE, bottom = Integer.MIN_VALUE;
            for (int qz = minQz; qz < minQz + rows * Q; qz++) {
                for (int qx = minQx; qx < minQx + cols * Q; qx++) {
                    if (modelValue(qx, qz) < 0) continue;
                    left = Math.min(left, qx);
                    right = Math.max(right, qx);
                    top = Math.min(top, qz);
                    bottom = Math.max(bottom, qz);
                }
            }
            return left == Integer.MAX_VALUE ? null : new int[]{4 * left, 4 * top, 4 * (right + 1), 4 * (bottom + 1)};
        }
    }

    private static Method seam(Class<?> type, String name, Class<?>... args) {
        try {
            Method method = type.getDeclaredMethod(name, args);
            method.setAccessible(true);
            return method;
        } catch (NoSuchMethodException missing) {
            assumeTrue(false, "raster-count comparison requires the new Visualizer seam, not old main");
            throw new AssertionError(missing);
        }
    }

    private static void requireBench() {
        assumeTrue("true".equalsIgnoreCase(System.getenv("WP_MINIMAP_AB")), "set WP_MINIMAP_AB=true");
    }

    private static ThreadMXBean allocationBean() {
        try {
            if (ManagementFactory.getThreadMXBean() instanceof ThreadMXBean bean
                    && bean.isThreadAllocatedMemorySupported()) {
                if (!bean.isThreadAllocatedMemoryEnabled()) bean.setThreadAllocatedMemoryEnabled(true);
                return bean;
            }
        } catch (UnsupportedOperationException | SecurityException ignored) {
            // A/B timing and parity are still available without allocation accounting.
        }
        return null;
    }

    private static long allocated(ThreadMXBean bean, long thread) {
        return bean == null ? -1 : bean.getThreadAllocatedBytes(thread);
    }

    private static double median(long[] sorted) {
        int mid = sorted.length / 2;
        return sorted.length % 2 == 0 ? (sorted[mid - 1] / 2.0 + sorted[mid] / 2.0) : sorted[mid];
    }
}
