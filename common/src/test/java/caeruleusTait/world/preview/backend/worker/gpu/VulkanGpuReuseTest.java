// Modified from original World Preview (https://modrinth.com/mod/world-preview).
// See CHANGES.md for details.
package caeruleusTait.world.preview.backend.worker.gpu;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

import java.lang.management.ManagementFactory;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class VulkanGpuReuseTest {
    private static final String POINTS = """
            #version 450
            layout(local_size_x = 64) in;
            layout(std430, binding = 0) readonly buffer In { double pos[]; } inBuf;
            layout(std430, binding = 1) writeonly buffer Out { float vals[]; } outBuf;
            layout(std430, binding = 2) readonly buffer Layers { uint words[]; } layerBuf;
            void main() {
                uint i = gl_GlobalInvocationID.x;
                if (i * 3u + 2u >= uint(inBuf.pos.length()) || i >= uint(outBuf.vals.length())) return;
                outBuf.vals[i] = float(inBuf.pos[i * 3u]) + float(inBuf.pos.length())
                    + float(outBuf.vals.length()) + float(layerBuf.words[0])
                    + float(layerBuf.words.length() * 4096);
            }
            """;

    @Test
    void alternatingPointSizesAndChangedLayersStayExact() {
        final VulkanGpu gpu = availableGpu();
        try (gpu) {
            final byte[] mutableLayers = layers(4, 7);
            for (int round = 0; round < 3; round++) {
                for (int count : new int[]{4113, 1, 65, 17, 4096, 2}) {
                    final double[] input = points(count, round);
                    final byte[] layer = count % 2 == 0 ? layers(1, 3 + round) : mutableLayers;
                    assertArrayEquals(expected(count, round, layer),
                            gpu.dispatchF64WithLayers(POINTS, input, count, layer));
                    ByteBuffer.wrap(mutableLayers).order(ByteOrder.nativeOrder()).putInt(7 + round + count);
                }
            }
        }
    }

    private static final String GRID = """
            #version 450
            layout(local_size_x = 64) in;
            layout(std430, binding = 0) readonly buffer Params { double p[]; } inBuf;
            layout(std430, binding = 1) writeonly buffer Out { float vals[]; } outBuf;
            layout(std430, binding = 2) readonly buffer Layers { uint words[]; } layerBuf;
            void main() {
                uint i = gl_GlobalInvocationID.x;
                if (i >= uint(inBuf.p[0])) return;
                float base = float(inBuf.p[1]) + float(i) + float(layerBuf.words[0]);
                outBuf.vals[i * 2u] = base;
                outBuf.vals[i * 2u + 1u] = base + float(inBuf.p.length() + outBuf.vals.length());
            }
            """;
    private static final String SCAN_LAYOUT = """
            #version 450
            layout(local_size_x = 64) in;
            layout(std430, binding = 0) readonly buffer In { float vals[]; } inBuf;
            layout(std430, binding = 1) writeonly buffer Out { int vals[]; } outBuf;
            layout(std430, binding = 2) readonly buffer Params { int p[]; } paramBuf;
            void main() {
                uint i = gl_GlobalInvocationID.x;
                if (i >= uint(paramBuf.p[10])) return;
                int column = paramBuf.p.length() > 11 ? paramBuf.p[11 + int(i)] : int(i);
                outBuf.vals[i] = column + inBuf.vals.length() * 100 + outBuf.vals.length() * 10000;
            }
            """;

    private static final String INT_GRID = """
            #version 450
            layout(local_size_x = 64) in;
            layout(std430, binding = 0) readonly buffer Params { double p[]; } inBuf;
            layout(std430, binding = 1) writeonly buffer Out { uint vals[]; } outBuf;
            layout(std430, binding = 2) readonly buffer Layers { uint words[]; } layerBuf;
            void main() {
                uint i = gl_GlobalInvocationID.x;
                if (i >= uint(inBuf.p[0])) return;
                outBuf.vals[i] = layerBuf.words[i] ^ 0x80000101u;
            }
            """;
    private static final String STREAM_LAYOUT = """
            #version 450
            layout(local_size_x = 64) in;
            layout(std430, binding = 0) readonly buffer Params { double p[]; } inBuf;
            layout(std430, binding = 1) writeonly buffer Out { int vals[]; } outBuf;
            layout(std430, binding = 2) readonly buffer Layers { uint words[]; } layerBuf;
            void main() {
                uint column = gl_GlobalInvocationID.x / uint(layerBuf.words[0]);
                if (gl_GlobalInvocationID.x % uint(layerBuf.words[0]) != 0u || column >= uint(inBuf.p[6])) return;
                int width = int(inBuf.p[2]);
                bool rowMajor = inBuf.p.length() > 7 && inBuf.p[7] != 0.0;
                int x = int(inBuf.p[0]) + (rowMajor ? int(column) % width : int(column) / width) * int(inBuf.p[3]);
                int z = int(inBuf.p[1]) + (rowMajor ? int(column) / width : int(column) % width) * int(inBuf.p[3]);
                outBuf.vals[column] = x * 10000 + z;
            }
            """;

    @Test
    void integerGridReadbackPreservesRawColorAndHeightBits() {
        try (VulkanGpu gpu = availableGpu()) {
            for (int count : new int[]{4097, 1, 67, 4096}) {
                final byte[] layer = new byte[count * Integer.BYTES];
                final ByteBuffer words = ByteBuffer.wrap(layer).order(ByteOrder.nativeOrder());
                final int[] expected = new int[count];
                for (int i = 0; i < count; i++) {
                    final int word = 0xff000000 | (i * 0x01070d);
                    words.putInt(word);
                    expected[i] = word ^ 0x80000101;
                }
                assertArrayEquals(expected, gpu.dispatchIntGridWithLayers(
                        INT_GRID, new double[]{count}, count, count, layer, () -> false));
                words.putInt((count - 1) * Integer.BYTES, 0x7fc00001);
                expected[count - 1] = 0x7fc00001 ^ 0x80000101;
                assertArrayEquals(expected, gpu.dispatchIntGridWithLayers(
                        INT_GRID, new double[]{count}, count, count, layer, () -> false));
            }
        }
    }

    @Test
    void streamingAcceptsLegacySquareAndRectangularMetadata() {
        try (VulkanGpu gpu = availableGpu()) {
            for (double[] params : new double[][]{
                    {10, -20, 4, 4, -64, 319, 16},
                    {10, -20, 3, 4, -64, 319, 15, 1},
                    {10, -20, 7, 8, -64, 319, 21, 0},
                    {10, -20, 1, 4, -64, 319, 1}}) {
                final int count = (int) params[6];
                final int width = (int) params[2];
                final boolean rowMajor = params.length == 8 && params[7] == 1;
                final int[] expected = new int[count];
                for (int i = 0; i < count; i++) {
                    final int x = (int) params[0] + (rowMajor ? i % width : i / width) * (int) params[3];
                    final int z = (int) params[1] + (rowMajor ? i / width : i % width) * (int) params[3];
                    expected[i] = x * 10000 + z;
                }
                assertArrayEquals(expected, gpu.dispatchStreaming(STREAM_LAYOUT, params,
                        count, layers(1, 1), () -> false));
                for (int lanes : new int[]{4, 8}) {
                    assertArrayEquals(expected, gpu.dispatchStreamingLanes(STREAM_LAYOUT, params,
                            count, lanes, layers(1, lanes), () -> false));
                }
            }
            assertThrows(IllegalArgumentException.class, () -> gpu.dispatchStreaming(
                    STREAM_LAYOUT, new double[]{0, 0, 3, 4, -64, 319, 10, 1}, 10, layers(1, 1), () -> false));
            assertThrows(IllegalArgumentException.class, () -> gpu.dispatchStreaming(
                    STREAM_LAYOUT, new double[]{0, 0, 3, 4, -64, 319, 15}, 15, layers(1, 1), () -> false));
        }
    }

    @Test
    void metadataDispatchUsesExplicitInvocationsAndOutputCount() {
        try (VulkanGpu gpu = availableGpu()) {
            for (int count : new int[]{4097, 1, 65, 7, 512}) {
                final double[] params = {count, 31, 400, 500, 600, 700, 800, 900};
                final byte[] layer = layers(2, 13);
                final float[] actual = gpu.dispatchGridWithLayers(GRID, params, count,
                        count * 2, layer, () -> false);
                assertArrayEquals(gridExpected(count, 31, 13, params.length), actual);
            }
        }
    }

    @Test
    void parameterLayoutsStayExactAfterMappedAndPlainScans() {
        try (VulkanGpu gpu = availableGpu()) {
            for (int round = 0; round < 3; round++) {
                for (int count : new int[]{130, 1, 65, 3}) {
                    final float[] corners = new float[count * 7];
                    for (boolean mapped : new boolean[]{true, false, true, false}) {
                        final int[] params = new int[11 + (mapped ? count : 0)];
                        params[10] = count;
                        final int[] expected = new int[count];
                        for (int i = 0; i < count; i++) {
                            if (mapped) params[11 + i] = count - i + round;
                            expected[i] = (mapped ? params[11 + i] : i)
                                    + corners.length * 100 + count * 10000;
                        }
                        assertArrayEquals(expected, gpu.dispatchScan(SCAN_LAYOUT, corners, count, params));
                    }
                }
            }
        }
    }

    @Test
    void warmCallsRetainBoundedNativeResourcesAndOnlyUploadChangedLayers() {
        final VulkanGpu gpu = availableGpu();
        try (gpu) {
            final byte[] layer = layers(1000, 7);
            final double[] large = points(4113, 0);
            final float[] expectedLarge = expected(4113, 0, layer);
            assertArrayEquals(expectedLarge, gpu.dispatchF64WithLayers(POINTS, large, 4113, layer));
            final VulkanGpu.ResourceStats warmed = gpu.resourceStats();
            assertEquals(3, warmed.retainedBuffers());
            assertEquals(1, warmed.layerUploads());
            for (int run = 0; run < 25; run++) {
                final int count = run % 2 == 0 ? 1 : 4113;
                final byte[] data = run % 3 == 0 ? layer.clone() : layer;
                assertArrayEquals(expected(count, 0, data), gpu.dispatchF64WithLayers(
                        POINTS, count == 4113 ? large : points(count, 0), count, data));
            }
            final VulkanGpu.ResourceStats reused = gpu.resourceStats();
            assertEquals(warmed.bufferAllocations(), reused.bufferAllocations());
            assertEquals(warmed.retainedBufferBytes(), reused.retainedBufferBytes());
            assertEquals(warmed.layerUploads(), reused.layerUploads());
            assertEquals(1, reused.commandBufferAllocations());
            assertEquals(1, reused.descriptorPoolCreations());
            ByteBuffer.wrap(layer).order(ByteOrder.nativeOrder()).putInt(19);
            assertArrayEquals(expected(1, 0, layer), gpu.dispatchF64WithLayers(POINTS, points(1, 0), 1, layer));
            assertEquals(warmed.layerUploads() + 1, gpu.resourceStats().layerUploads());
            assertEquals((long) layer.length * 2, gpu.resourceStats().layerUploadBytes());
            gpu.close();
            gpu.close();
            assertEquals(0, gpu.resourceStats().retainedBuffers());
            assertEquals(0, gpu.resourceStats().retainedPipelines());
            assertFalse(gpu.isAvailable());
            assertThrows(IllegalStateException.class, () -> gpu.dispatchGridWithLayers(
                    GRID, new double[]{1, 0}, 1, 2, layer, () -> false));
        }
    }

    @Test
    void queuedCancellationAndMixedConcurrentDispatchesKeepBuffersIsolated() throws Exception {
        final VulkanGpu gpu = availableGpu();
        final var pool = Executors.newFixedThreadPool(4);
        try (gpu) {
            final AtomicBoolean canceled = new AtomicBoolean();
            final CountDownLatch entered = new CountDownLatch(1);
            final Future<?> canceledCall;
            synchronized (gpu) {
                canceledCall = pool.submit(() -> {
                    entered.countDown();
                    assertThrows(CancellationException.class, () -> gpu.dispatchGridWithLayers(
                            "unused", new double[]{1, 0}, 1, 2, layers(1, 0), canceled::get));
                });
                assertTrue(entered.await(5, TimeUnit.SECONDS));
                canceled.set(true);
            }
            canceledCall.get(10, TimeUnit.SECONDS);
            assertEquals(0, gpu.resourceStats().bufferAllocations());
            final List<Future<?>> results = new ArrayList<>();
            for (int task = 0; task < 32; task++) {
                final int id = task;
                results.add(pool.submit(() -> {
                    final int count = id % 3 == 0 ? 4097 : id + 1;
                    final byte[] layer = layers(id % 4 + 1, id * 7);
                    if ((id & 1) == 0) {
                        assertArrayEquals(expected(count, id, layer), gpu.dispatchF64WithLayers(
                                POINTS, points(count, id), count, layer));
                    } else {
                        final double[] params = {count, id, 10, 20, 30};
                        assertArrayEquals(gridExpected(count, id, id * 7, params.length),
                                gpu.dispatchGridWithLayers(GRID, params, count, count * 2, layer, () -> false));
                    }
                }));
            }
            for (Future<?> result : results) result.get(30, TimeUnit.SECONDS);
            assertTrue(gpu.isAvailable());
            assertEquals(3, gpu.resourceStats().retainedBuffers());
            assertEquals(1, gpu.resourceStats().commandBufferAllocations());
            assertEquals(1, gpu.resourceStats().descriptorPoolCreations());
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void queuedCallRechecksTerminalCloseBeforeTouchingMappedBuffers() throws Exception {
        final VulkanGpu gpu = availableGpu();
        final var pool = Executors.newSingleThreadExecutor();
        try (gpu) {
            final CountDownLatch entered = new CountDownLatch(1);
            final Future<?> queued;
            synchronized (gpu) {
                queued = pool.submit(() -> {
                    entered.countDown();
                    assertThrows(IllegalStateException.class, () -> gpu.dispatchIntGridWithLayers(
                            INT_GRID, new double[]{1}, 1, 1, layers(1, 7), () -> false));
                });
                assertTrue(entered.await(5, TimeUnit.SECONDS));
                gpu.close();
            }
            queued.get(10, TimeUnit.SECONDS);
            assertEquals(0, gpu.resourceStats().retainedBuffers());
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void pipelineVariantsStayBoundedAndEvictedShadersCanBeRecreated() {
        try (VulkanGpu gpu = availableGpu()) {
            final byte[] layer = layers(1, 7);
            final double[] input = points(1, 3);
            final float[] expected = expected(1, 3, layer);
            for (int variant = 0; variant < 40; variant++) {
                final String source = POINTS + "\n// variant " + variant;
                assertArrayEquals(expected, gpu.dispatchF64WithLayers(source, input, 1, layer));
                assertTrue(gpu.resourceStats().retainedPipelines() <= 32);
            }
            assertArrayEquals(expected, gpu.dispatchF64WithLayers(POINTS, input, 1, layer));
            assertEquals(3, gpu.resourceStats().bufferAllocations());
        }
    }

    @Test
    void failedCompileAndPreSubmitCancellationLeaveReusableStateValid() {
        try (VulkanGpu gpu = availableGpu()) {
            final byte[] layer = layers(1, 11);
            assertThrows(IllegalStateException.class, () -> gpu.dispatchGridWithLayers(
                    "#version 450\ninvalid shader", new double[]{1, 0}, 1, 2, layer, () -> false));
            final var before = gpu.resourceStats();
            final int[] checks = {0};
            assertThrows(CancellationException.class, () -> gpu.dispatchGridWithLayers(
                    GRID, new double[]{1, 10}, 1, 2, layer, () -> ++checks[0] >= 4));
            assertTrue(gpu.isAvailable());
            assertEquals(before.bufferAllocations(), gpu.resourceStats().bufferAllocations());
            assertArrayEquals(gridExpected(1, 10, 11, 2), gpu.dispatchGridWithLayers(
                    GRID, new double[]{1, 10}, 1, 2, layer, () -> false));
            assertThrows(IllegalArgumentException.class, () -> gpu.dispatchGridWithLayers(
                    GRID, new double[]{1, 0}, 0, 2, layer, () -> false));
            assertThrows(IllegalArgumentException.class, () -> gpu.dispatchGridWithLayers(
                    GRID, new double[]{1, 0}, -1, 2, layer, () -> false));
        }
    }

    private static float[] gridExpected(int count, int offset, int layerValue, int paramCount) {
        final float[] expected = new float[count * 2];
        for (int i = 0; i < count; i++) {
            expected[i * 2] = offset + i + layerValue;
            expected[i * 2 + 1] = offset + i + layerValue + paramCount + expected.length;
        }
        return expected;
    }

    @Test
    void warmDispatchBenchmark() {
        final VulkanGpu gpu = availableGpu();
        try (gpu) {
            final byte[] layer = layers(49_140, 7);
            final com.sun.management.ThreadMXBean allocationBean = ManagementFactory.getPlatformMXBean(
                    com.sun.management.ThreadMXBean.class);
            if (allocationBean != null && allocationBean.isThreadAllocatedMemorySupported()) {
                allocationBean.setThreadAllocatedMemoryEnabled(true);
            }
            for (int count : new int[]{1, 64, 4096}) {
                final double[] input = points(count, 0);
                final float[] expected = expected(count, 0, layer);
                final long coldStart = System.nanoTime();
                assertArrayEquals(expected, gpu.dispatchF64WithLayers(POINTS, input, count, layer));
                final double coldMillis = (System.nanoTime() - coldStart) / 1e6;
                for (int warm = 0; warm < 20; warm++) {
                    gpu.dispatchF64WithLayers(POINTS, input, count, layer);
                }
                final double[] micros = new double[9];
                final long allocatedStart = allocatedBytes(allocationBean);
                for (int run = 0; run < micros.length; run++) {
                    final long start = System.nanoTime();
                    float[] actual = null;
                    for (int batch = 0; batch < 16; batch++) {
                        actual = gpu.dispatchF64WithLayers(POINTS, input, count, layer);
                    }
                    micros[run] = (System.nanoTime() - start) / 16e3;
                    assertArrayEquals(expected, actual);
                }
                final long allocatedEnd = allocatedBytes(allocationBean);
                Arrays.sort(micros);
                System.out.printf("VULKAN-REUSE device=%s points=%d cold=%.3f ms warm min=%.3f median=%.3f us javaBytes=%.1f/dispatch%n",
                        gpu.deviceName(), count, coldMillis, micros[0], micros[4],
                        allocatedStart < 0 ? -1.0 : (allocatedEnd - allocatedStart) / 144.0);
            }
        }
    }

    private static long allocatedBytes(com.sun.management.ThreadMXBean bean) {
        return bean != null && bean.isThreadAllocatedMemorySupported()
                ? bean.getThreadAllocatedBytes(Thread.currentThread().threadId()) : -1;
    }

    private static VulkanGpu availableGpu() {
        final VulkanGpu gpu = VulkanGpu.createOrNull();
        Assumptions.assumeTrue(gpu != null, "Vulkan unavailable");
        if (!gpu.supportsFloat64()) {
            gpu.close();
            Assumptions.abort("shaderFloat64 unavailable");
        }
        assertNotNull(gpu);
        return gpu;
    }

    private static double[] points(int count, int offset) {
        final double[] input = new double[count * 3];
        for (int i = 0; i < count; i++) input[i * 3] = i + offset;
        return input;
    }

    private static byte[] layers(int words, int first) {
        final byte[] bytes = new byte[words * Integer.BYTES];
        ByteBuffer.wrap(bytes).order(ByteOrder.nativeOrder()).putInt(first);
        return bytes;
    }

    private static float[] expected(int count, int offset, byte[] layer) {
        final int first = ByteBuffer.wrap(layer).order(ByteOrder.nativeOrder()).getInt();
        final float[] expected = new float[count];
        for (int i = 0; i < count; i++) expected[i] = i + offset + count * 4 + first
                + (layer.length / Integer.BYTES) * 4096;
        return expected;
    }
}
