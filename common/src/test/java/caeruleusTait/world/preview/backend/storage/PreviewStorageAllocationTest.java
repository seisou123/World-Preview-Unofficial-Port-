package caeruleusTait.world.preview.backend.storage;

import caeruleusTait.world.preview.testing.TestBootstrap;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.lang.management.ManagementFactory;
import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.*;

class PreviewStorageAllocationTest {
    private static volatile Object sink;

    @BeforeAll
    static void initializeWorldPreview() throws Exception {
        TestBootstrap.installWorldPreview();
    }

    @Test
    void initiallyEmptyLayersStillGrowAndRoundTripDistantBlocks() throws Exception {
        PreviewStorage storage = new PreviewStorage(-64, 320);
        for (int y = -64; y <= 320; y += 8) {
            assertNull(storage.getSectionIfExists(0, y / 4, 0, PreviewStorage.FLAG_BIOME));
            assertEquals(0, storage.sampledCount(y));
        }
        for (int i = -64; i <= 64; i++) {
            int qx = i * 2048;
            int qz = -i * 2048;
            var section = storage.section4(qx, 16, qz, PreviewStorage.FLAG_BIOME);
            section.set(qx - section.quartX(), qz - section.quartZ(), (short) (i + 64));
        }
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (DataOutputStream output = new DataOutputStream(bytes)) {
            storage.writeBinary(output);
        }
        PreviewStorage restored;
        try (DataInputStream input = new DataInputStream(new ByteArrayInputStream(bytes.toByteArray()))) {
            restored = PreviewStorage.readBinary(input, -64, 320);
            assertEquals(-1, input.read());
        }
        for (int i = -64; i <= 64; i++) {
            assertEquals((short) (i + 64), restored.getRawData4(i * 2048, 16, -i * 2048, PreviewStorage.FLAG_BIOME));
        }
        assertEquals(Short.MIN_VALUE, restored.getRawData4(0, 0, 0, PreviewStorage.FLAG_BIOME));
        assertEquals(Short.MIN_VALUE, restored.getRawData4(0, 16, 0, PreviewStorage.FLAG_HEIGHT));
    }

    @Test
    void benchmarkEmptyAndGrowingStorageAllocationUsingPublicApi() {
        Assumptions.assumeTrue(Boolean.getBoolean("worldpreview.storageAllocationBench"), "explicit storage allocation A/B");
        var allocation = ManagementFactory.getPlatformMXBean(com.sun.management.ThreadMXBean.class);
        assertTrue(allocation.isThreadAllocatedMemorySupported());
        allocation.setThreadAllocatedMemoryEnabled(true);
        long thread = Thread.currentThread().threadId();
        for (int blocks : new int[]{0, 4, 129}) {
            int repeats = 101;
            long[] nanos = new long[repeats];
            long[] bytes = new long[repeats];
            for (int run = -15; run < repeats; run++) {
                long before = allocation.getThreadAllocatedBytes(thread);
                long started = System.nanoTime();
                PreviewStorage storage = new PreviewStorage(-64, 320);
                for (int i = 0; i < blocks; i++) {
                    int qx = (i - blocks / 2) * 2048;
                    var section = storage.section4(qx, 16, qx, PreviewStorage.FLAG_BIOME);
                    section.set(qx - section.quartX(), qx - section.quartZ(), (short) i);
                }
                long elapsed = System.nanoTime() - started;
                long allocated = allocation.getThreadAllocatedBytes(thread) - before;
                sink = storage;
                if (blocks > 0) {
                    int first = -(blocks / 2) * 2048;
                    assertEquals((short) 0, storage.getRawData4(first, 16, first, PreviewStorage.FLAG_BIOME));
                }
                if (run >= 0) {
                    nanos[run] = elapsed;
                    bytes[run] = allocated;
                }
            }
            Arrays.sort(nanos);
            Arrays.sort(bytes);
            System.out.printf("STORAGE-ALLOCATION-AB layers=49 distantBlocks=%d repeats=%d minBytes=%d medianBytes=%d minMicros=%.3f medianMicros=%.3f%n",
                    blocks, repeats, bytes[0], bytes[repeats / 2], nanos[0] / 1e3, nanos[repeats / 2] / 1e3);
        }
    }
}
