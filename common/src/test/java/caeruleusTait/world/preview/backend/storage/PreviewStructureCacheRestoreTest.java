package caeruleusTait.world.preview.backend.storage;

import net.minecraft.world.level.ChunkPos;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.util.Arrays;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;

/** Reads the same hand-encoded format-5 fixture against either compiled decoder. */
class PreviewStructureCacheRestoreTest {
    private static final int QUART_X = -64;
    private static final int QUART_Z = 64;
    private static final long FLAGS = PreviewStorage.FLAG_STRUCT_START;
    private static final int RECORD_BYTES = 9 * Integer.BYTES + Short.BYTES;
    private static volatile PreviewStorage sink;

    @Test
    void restoresOrderedDuplicatesCompletionAndImmutableSnapshot() throws IOException {
        byte[] bytes = payload(4, 6, 2, 6, 0);
        PreviewStorage storage = read(bytes);
        var section = section(storage);
        var snapshot = section.structures();
        assertEquals(4, section.size());
        assertEquals(-250, snapshot.get(0).center().getX());
        assertEquals(-254, snapshot.get(1).center().getX());
        assertEquals(-250, snapshot.get(2).center().getX());
        assertEquals(-256, snapshot.get(3).center().getX());
        assertTrue(section.isCompletedFine(new ChunkPos(-16, 19)));
        assertFalse(section.isCompleted(new ChunkPos(-16, 18)));
        assertArrayEquals(bytes, write(storage), "records, bounding boxes and completion bytes must round-trip exactly");
        assertThrows(UnsupportedOperationException.class, () -> snapshot.add(snapshot.getFirst()));
        section.addStructure(snapshot.getFirst());
        assertEquals(4, snapshot.size(), "a live append must not mutate the loaded snapshot");
        assertEquals(5, section.structures().size());
    }

    @Test
    void zeroRecordsStillRestoreCompletionBits() throws IOException {
        byte[] bytes = payload(0);
        PreviewStorage storage = read(bytes);
        var section = section(storage);
        assertTrue(section.structures().isEmpty());
        assertTrue(section.isCompletedFine(new ChunkPos(-16, 19)));
        assertArrayEquals(bytes, write(storage));
    }

    @Test
    void recordCountLimitsAndTruncatedValidCountDoNotReturnStorage() throws IOException {
        for (int invalid : new int[]{-1, 1_000_001}) {
            byte[] bytes = payload(invalid);
            IOException failure = assertThrows(IOException.class, () -> read(bytes));
            assertEquals("Invalid structure count: " + invalid, failure.getMessage());
        }
        byte[] maxCountWithoutRecords = payload(1_000_000);
        assertThrows(EOFException.class, () -> read(maxCountWithoutRecords));
    }

    @Test
    void truncationAfterCompleteRecordsNeverReplacesPublishedStorage() throws IOException {
        byte[] complete = payload(4, 6, 2, 6, 0);
        int recordStart = complete.length - 4 * RECORD_BYTES;
        PreviewStorage previous = read(payload(1, 12));
        var published = new AtomicReference<>(previous);
        var previousSnapshot = section(previous).structures();
        // Fail inside record two with one complete record, then one byte before record four finishes.
        for (int cut : new int[]{recordStart + RECORD_BYTES + 19, complete.length - 1}) {
            byte[] truncated = Arrays.copyOf(complete, cut);
            assertThrows(EOFException.class, () -> published.set(read(truncated)));
            assertSame(previous, published.get());
            assertSame(previousSnapshot, section(published.get()).structures());
        }
        published.set(read(complete));
        assertEquals(4, section(published.get()).size());
    }

    @Test
    void benchmarkFormat5StructureRestore() throws IOException {
        Assumptions.assumeTrue(Boolean.getBoolean("worldpreview.structureRestoreBench"), "explicit restore benchmark only");
        String label = System.getProperty("worldpreview.structureRestoreBench.label", "unspecified");
        var bean = ManagementFactory.getPlatformMXBean(com.sun.management.ThreadMXBean.class);
        boolean allocation = bean != null && bean.isThreadAllocatedMemorySupported();
        if (allocation && !bean.isThreadAllocatedMemoryEnabled()) bean.setThreadAllocatedMemoryEnabled(true);
        long thread = Thread.currentThread().threadId();
        // Bounded synthetic load cases, not claims about counts in a player's cache.
        for (int count : new int[]{32, 128, 512}) {
            byte[] bytes = payload(count, IntStream.range(0, count).toArray());
            long[] nanos = new long[20], allocated = new long[nanos.length];
            for (int run = -8; run < nanos.length; run++) {
                long before = allocation ? bean.getThreadAllocatedBytes(thread) : -1;
                long start = System.nanoTime();
                PreviewStorage restored = read(bytes);
                long elapsed = System.nanoTime() - start;
                long after = allocation ? bean.getThreadAllocatedBytes(thread) : -1;
                sink = restored;
                assertEquals(count, section(restored).size());
                if (run >= 0) {
                    nanos[run] = elapsed;
                    allocated[run] = before >= 0 && after >= before ? after - before : -1;
                }
            }
            assertArrayEquals(bytes, write(sink));
            Arrays.sort(nanos);
            Arrays.sort(allocated);
            System.out.printf(Locale.ROOT,
                    "structureRestore label=%s records=%d payloadBytes=%d minNs=%d medianNs=%d medianJavaBytes=%d%n",
                    label, count, bytes.length, nanos[0], nanos[nanos.length / 2], allocated[allocated.length / 2]);
        }
    }

    private static PreviewSectionStructure section(PreviewStorage storage) {
        return assertInstanceOf(PreviewSectionStructure.class, storage.getSectionIfExists(QUART_X, 0, QUART_Z, FLAGS));
    }

    private static PreviewStorage read(byte[] bytes) throws IOException {
        try (var in = new DataInputStream(new ByteArrayInputStream(bytes))) {
            PreviewStorage storage = PreviewStorage.readBinary(in, 0, 0);
            assertEquals(-1, in.read());
            return storage;
        }
    }

    private static byte[] write(PreviewStorage storage) throws IOException {
        var bytes = new ByteArrayOutputStream();
        try (var out = new DataOutputStream(bytes)) {
            storage.writeBinary(out);
        }
        return bytes.toByteArray();
    }

    private static byte[] payload(int declaredCount, int... records) throws IOException {
        var bytes = new ByteArrayOutputStream();
        try (var out = new DataOutputStream(bytes)) {
            out.writeInt(0x57507632); // WPv2 magic, followed by cache format version
            out.writeInt(5);
            out.writeInt(0); // min Y
            out.writeInt(0); // max Y
            out.writeInt(1); // layer count
            out.writeInt(0); // layer index
            out.writeInt(1); // block count
            out.writeLong(PreviewStorage.quartPosToSectionLong(QUART_X, QUART_Z, FLAGS));
            out.writeInt(1); // section count
            out.writeInt(31 * 32 + 1); // local section slot (-1, 1) within a 32x32 block
            out.writeByte(5); // structure section type
            out.writeInt(QUART_X);
            out.writeInt(QUART_Z);
            out.writeInt(1); // completed bitset byte count
            out.writeByte(1 << 3); // local chunk (0, 3)
            out.writeInt(declaredCount);
            for (int record : records) {
                int x = -256 + record % 256, y = 64 + record % 16, z = 256 + record / 2;
                out.writeInt(x);
                out.writeInt(y);
                out.writeInt(z);
                out.writeShort(record % 31);
                out.writeInt(x - 1);
                out.writeInt(y - 2);
                out.writeInt(z - 3);
                out.writeInt(x + 1);
                out.writeInt(y + 2);
                out.writeInt(z + 3);
            }
        }
        return bytes.toByteArray();
    }
}
