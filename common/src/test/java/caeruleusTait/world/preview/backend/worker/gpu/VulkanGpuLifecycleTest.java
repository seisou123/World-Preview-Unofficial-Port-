// Modified from original World Preview (https://modrinth.com/mod/world-preview).
// See CHANGES.md for details.
package caeruleusTait.world.preview.backend.worker.gpu;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

import java.util.concurrent.CancellationException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class VulkanGpuLifecycleTest {
    private static final String CORNERS = """
            #version 450
            layout(local_size_x = 64) in;
            layout(std430, binding = 0) readonly buffer In { double pos[]; } inBuf;
            layout(std430, binding = 1) writeonly buffer Out { float vals[]; } outBuf;
            void main() {
                uint i = gl_GlobalInvocationID.x;
                if (i * 3u + 2u < uint(inBuf.pos.length())) outBuf.vals[i] = 7.0;
            }
            """;

    @Test
    void shaderFailureDoesNotLoseDeviceAndCloseIsTerminal() {
        final VulkanGpu gpu = VulkanGpu.createOrNull();
        Assumptions.assumeTrue(gpu != null, "Vulkan unavailable");
        try {
            Assumptions.assumeTrue(gpu.supportsFloat64(), "shaderFloat64 unavailable");
            assertThrows(IllegalStateException.class,
                    () -> gpu.dispatchF64("#version 450\ninvalid shader", new double[3], 1));
            assertTrue(gpu.isAvailable(), "shader compilation failure is recoverable");
            assertArrayEquals(new float[]{7.0F}, gpu.dispatchF64(CORNERS, new double[3], 1));
            gpu.close();
            gpu.close();
            assertFalse(gpu.isAvailable());
            assertThrows(IllegalStateException.class, () -> gpu.dispatchF64(CORNERS, new double[3], 1));
            assertThrows(IllegalStateException.class,
                    () -> gpu.dispatchScan("unused", new float[1], 1, new int[11]));
            assertThrows(IllegalStateException.class,
                    () -> gpu.dispatchStreaming("unused", new double[7], 1, new byte[4], () -> false));
        } finally {
            gpu.close();
        }
    }

    @Test
    void queuedDispatchRechecksCancellationAfterAcquiringMonitor() throws Exception {
        final VulkanGpu gpu = VulkanGpu.createOrNull();
        Assumptions.assumeTrue(gpu != null, "Vulkan unavailable");
        final var pool = Executors.newSingleThreadExecutor();
        try (gpu) {
            final AtomicBoolean canceled = new AtomicBoolean();
            final CountDownLatch started = new CountDownLatch(1);
            final Future<Boolean> result;
            synchronized (gpu) {
                result = pool.submit(() -> {
                    started.countDown();
                    assertThrows(CancellationException.class, () -> gpu.dispatchHeightScan(
                            "unused", "unused", new double[3], 1, new byte[4], new int[11], canceled::get));
                    assertThrows(CancellationException.class, () -> gpu.dispatchStreaming(
                            "unused", new double[7], 1, new byte[4], canceled::get));
                    return true;
                });
                assertTrue(started.await(5, TimeUnit.SECONDS));
                canceled.set(true);
            }
            assertTrue(result.get(10, TimeUnit.SECONDS));
            assertTrue(gpu.isAvailable(), "cancellation must not disable the device");
        } finally {
            pool.shutdownNow();
        }
    }
}
