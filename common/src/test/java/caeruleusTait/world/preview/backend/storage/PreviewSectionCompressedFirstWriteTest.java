package caeruleusTait.world.preview.backend.storage;

import caeruleusTait.world.preview.backend.worker.BlockResultBuffer;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;

import static org.junit.jupiter.api.Assertions.assertEquals;

class PreviewSectionCompressedFirstWriteTest {
    private static final short UNSAMPLED = Short.MIN_VALUE;

    @Test
    void firstEffectiveWritePreservesUnwrittenCellsAtEveryCompressedStride() {
        PreviewSectionCompressed[] sections = {
                new PreviewSectionCompressed.Full(0, 0),
                new PreviewSectionCompressed.Half(0, 0),
                new PreviewSectionCompressed.Quarter(0, 0)
        };
        for (PreviewSectionCompressed section : sections) {
            int stride = PreviewSection.SIZE / section.size();
            int sample = stride;
            section.set(sample, sample, (short) 37);

            assertEquals((short) 37, section.get(sample, sample), "written sample at stride " + stride);
            assertEquals(UNSAMPLED, section.get(0, 0), "unwritten origin at stride " + stride);
            assertEquals(UNSAMPLED, section.get(sample + stride, sample),
                    "next compressed cell at stride " + stride);
        }
    }

    @Test
    void explicitUniformValueRemainsUniformUntilAnotherCellDiffers() {
        PreviewSectionCompressed.Full section = new PreviewSectionCompressed.Full(0, 0);
        BlockResultBuffer samples = new BlockResultBuffer(PreviewSection.SIZE * PreviewSection.SIZE);
        for (int x = 0; x < PreviewSection.SIZE; x++) {
            for (int z = 0; z < PreviewSection.SIZE; z++) {
                samples.add(x, z, (short) 11);
            }
        }
        section.setAll(samples, false);
        assertEquals((short) 11, section.get(63, 63), "all cells were explicitly sampled with one value");

        section.set(1, 1, (short) 29);
        assertEquals((short) 11, section.get(0, 0));
        assertEquals((short) 29, section.get(1, 1));
        assertEquals((short) 11, section.get(63, 63));
    }

    @Test
    void explicitSentinelBeforeFirstEffectiveValueStaysUnwritten() {
        PreviewSectionCompressed.Full section = new PreviewSectionCompressed.Full(0, 0);
        section.set(0, 0, UNSAMPLED);
        assertEquals(UNSAMPLED, section.get(0, 0));
        assertEquals(UNSAMPLED, section.get(7, 9));

        section.set(7, 9, (short) 53);
        assertEquals(UNSAMPLED, section.get(0, 0));
        assertEquals((short) 53, section.get(7, 9));
        assertEquals(UNSAMPLED, section.get(8, 9));
    }

    @Test
    void reservedSentinelSurvivesAllCompressionUpgrades() {
        PreviewSectionCompressed.Full section = new PreviewSectionCompressed.Full(0, 0);
        section.set(0, 0, (short) 10);
        section.set(1, 1, UNSAMPLED);

        for (int index = 1; index <= 260; index++) {
            if (index == 65) continue; // Keep the explicit sentinel cell untouched.
            int x = index / PreviewSection.SIZE;
            int z = index % PreviewSection.SIZE;
            section.set(x, z, (short) (100 + index));
        }

        assertEquals((short) 10, section.get(0, 0));
        assertEquals(UNSAMPLED, section.get(1, 1));
        assertEquals((short) 360, section.get(4, 4));
        assertEquals((short) 100 + 64, section.get(1, 0));
    }

    @Test
    void sentinelFirstWriteRoundTripsThroughExistingBinaryFormat() throws IOException {
        PreviewSectionCompressed.Full section = new PreviewSectionCompressed.Full(0, 0);
        section.set(0, 0, (short) 42);
        section.set(1, 1, UNSAMPLED);
        section.set(2, 3, (short) 73);

        byte[] bytes;
        try (ByteArrayOutputStream output = new ByteArrayOutputStream();
             DataOutputStream data = new DataOutputStream(output)) {
            section.writeBinary(data);
            bytes = output.toByteArray();
        }
        try (DataInputStream data = new DataInputStream(new ByteArrayInputStream(bytes))) {
            PreviewSection restored = PreviewSection.readBinary(data);
            assertEquals((short) 42, restored.get(0, 0));
            assertEquals(UNSAMPLED, restored.get(1, 1));
            assertEquals((short) 73, restored.get(2, 3));
            assertEquals(UNSAMPLED, restored.get(63, 63));
        }
    }
}
