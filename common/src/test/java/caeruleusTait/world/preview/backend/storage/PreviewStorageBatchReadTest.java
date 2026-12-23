package caeruleusTait.world.preview.backend.storage;

import net.minecraft.core.QuartPos;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

class PreviewStorageBatchReadTest {
    @Test
    void batchReadPreservesChannelOrderAcrossDifferentLayers() {
        PreviewStorage storage = new PreviewStorage(-64, 320);
        int quartX = -67;
        int quartZ = 131;
        int biomeQuartY = QuartPos.fromBlock(64);

        long[] flags = {
                PreviewStorage.FLAG_BIOME,
                PreviewStorage.FLAG_HEIGHT,
                PreviewStorage.FLAG_NOISE_TEMPERATURE,
                PreviewStorage.FLAG_NOISE_HUMIDITY,
                PreviewStorage.FLAG_NOISE_CONTINENTALNESS,
                PreviewStorage.FLAG_NOISE_EROSION,
                PreviewStorage.FLAG_NOISE_DEPTH,
                PreviewStorage.FLAG_NOISE_WEIRDNESS
        };
        short[] expected = {17, 23, 31, 37, 41, 43, 47, 53};

        for (int i = 0; i < flags.length; i++) {
            int quartY = i == 1 ? 0 : biomeQuartY;
            PreviewSection section = storage.section4(quartX, quartY, quartZ, flags[i]);
            section.set(quartX - section.quartX(), quartZ - section.quartZ(), expected[i]);
        }

        assertArrayEquals(expected, storage.getBatchRawData4(quartX, biomeQuartY, quartZ));
    }

    @Test
    void batchReadLeavesMissingChannelsUnwrittenAndKeepsLegacyNoiseValues() {
        PreviewStorage storage = new PreviewStorage(-64, 320);
        int quartX = 12;
        int quartY = QuartPos.fromBlock(64);
        int quartZ = -9;

        PreviewSection biome = storage.section4(quartX, quartY, quartZ, PreviewStorage.FLAG_BIOME);
        biome.set(quartX - biome.quartX(), quartZ - biome.quartZ(), (short) 5);
        PreviewSection height = storage.section4(quartX, 0, quartZ, PreviewStorage.FLAG_HEIGHT);
        height.set(quartX - height.quartX(), quartZ - height.quartZ(), (short) 71);

        short[] batch = storage.getBatchRawData4(quartX, quartY, quartZ);
        assertEquals((short) 5, batch[0]);
        assertEquals((short) 71, batch[1]);
        for (int i = 2; i < batch.length; i++) {
            assertEquals(Short.MIN_VALUE, batch[i], "missing noise channel " + i);
        }
        assertEquals(0, storage.sampledCount(64, PreviewStorage.FLAG_NOISE_TEMPERATURE));
        assertEquals(0, storage.sampledCount(64, PreviewStorage.FLAG_NOISE_WEIRDNESS));
    }

    @Test
    void batchReadOmitsStoredNoiseWhenNotRequestedAndCombinesSameLayer() {
        PreviewStorage storage = new PreviewStorage(-64, 320);
        int quartX = -12;
        int quartY = 0;
        int quartZ = 20;
        PreviewSection biome = storage.section4(quartX, quartY, quartZ, PreviewStorage.FLAG_BIOME);
        biome.set(quartX - biome.quartX(), quartZ - biome.quartZ(), (short) 9);
        PreviewSection height = storage.section4(quartX, quartY, quartZ, PreviewStorage.FLAG_HEIGHT);
        height.set(quartX - height.quartX(), quartZ - height.quartZ(), (short) 61);
        PreviewSection noise = storage.section4(quartX, quartY, quartZ, PreviewStorage.FLAG_NOISE_TEMPERATURE);
        noise.set(quartX - noise.quartX(), quartZ - noise.quartZ(), (short) 73);

        short[] batch = storage.getBatchRawData4(quartX, quartY, quartZ, false);
        assertEquals((short) 9, batch[0]);
        assertEquals((short) 61, batch[1]);
        for (int i = 2; i < batch.length; i++) {
            assertEquals(Short.MIN_VALUE, batch[i], "disabled noise channel " + i);
        }
    }

    @Test
    void reusableBatchBufferIsResetAndLegacyResultsStayIndependent() {
        PreviewStorage storage = new PreviewStorage(-64, 320);
        int quartX = 8;
        int quartY = 0;
        int quartZ = -16;
        PreviewSection biome = storage.section4(quartX, quartY, quartZ, PreviewStorage.FLAG_BIOME);
        biome.set(quartX - biome.quartX(), quartZ - biome.quartZ(), (short) 19);
        PreviewSection noise = storage.section4(quartX, quartY, quartZ, PreviewStorage.FLAG_NOISE_TEMPERATURE);
        noise.set(quartX - noise.quartX(), quartZ - noise.quartZ(), (short) 25);
        short[] buffer = new short[10];
        java.util.Arrays.fill(buffer, (short) 7);

        short[] reusable = storage.getBatchRawData4(quartX, quartY, quartZ, false, buffer);
        assertSame(buffer, reusable);
        assertEquals((short) 19, reusable[0]);
        assertEquals(Short.MIN_VALUE, reusable[2]);
        assertEquals((short) 7, reusable[8]);

        reusable = storage.getBatchRawData4(quartX, quartY, quartZ, true, buffer);
        assertSame(buffer, reusable);
        assertEquals((short) 19, reusable[0]);
        assertEquals((short) 25, reusable[2]);
        assertEquals(Short.MIN_VALUE, reusable[3]);

        short[] independent = storage.getBatchRawData4(quartX, quartY, quartZ, false);
        assertNotSame(buffer, independent);
        independent[0] = (short) 99;
        assertEquals((short) 19, buffer[0]);
    }

    @Test
    void reusableBatchBufferRejectsInsufficientCapacity() {
        PreviewStorage storage = new PreviewStorage(-64, 320);
        assertThrows(IllegalArgumentException.class,
                () -> storage.getBatchRawData4(0, 0, 0, false, new short[7]));
    }

    @Test
    void singlePositionHeightReadDoesNotDependOnBiomeLayer() {
        PreviewStorage storage = new PreviewStorage(-64, 320);
        int quartX = -24;
        int quartZ = 48;
        PreviewSection height = storage.section4(quartX, 0, quartZ, PreviewStorage.FLAG_HEIGHT);
        height.set(quartX - height.quartX(), quartZ - height.quartZ(), (short) 83);

        assertEquals((short) 83,
                storage.getRawData4(quartX, 0, quartZ, PreviewStorage.FLAG_HEIGHT));
        assertEquals(Short.MIN_VALUE,
                storage.getRawData4(quartX, 0, quartZ, PreviewStorage.FLAG_BIOME));
    }
}
