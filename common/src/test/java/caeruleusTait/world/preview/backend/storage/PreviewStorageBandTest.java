// Modified from original World Preview (https://modrinth.com/mod/world-preview).
// See CHANGES.md for details.
package caeruleusTait.world.preview.backend.storage;

import net.minecraft.SharedConstants;
import net.minecraft.core.QuartPos;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.ChunkPos;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.HashSet;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PreviewStorageBandTest {
    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void emptyCompletionLayerLeavesOutputAndStorageUntouched() {
        PreviewStorage storage = new PreviewStorage(-64, 320);
        int minBlockX = -1301;
        int minBlockZ = -977;
        int stepBlock = 3;
        int width = 19;
        int height = 17;
        int dataQuartY = QuartPos.fromBlock(64);
        int completionQuartY = QuartPos.fromBlock(0);
        long flags = PreviewStorage.FLAG_BIOME;
        short sentinel = (short) 0x5A5A;
        short value = (short) 1234;
        short[] out = new short[width * height];
        java.util.Arrays.fill(out, sentinel);
        int qx = QuartPos.fromBlock(minBlockX);
        int qz = QuartPos.fromBlock(minBlockZ);
        PreviewSection dataSection = storage.section4(qx, dataQuartY, qz, flags);
        dataSection.set(qx - dataSection.quartX(), qz - dataSection.quartZ(), value);
        int beforeCompletion = storage.sampledCount(0, flags);
        int beforeData = storage.sampledCount(64, flags);
        assertEquals(0, beforeCompletion);

        storage.getRawData4BandBlocks(minBlockX, minBlockZ, stepBlock, width, height,
                dataQuartY, completionQuartY, flags, out);

        short[] expected = new short[out.length];
        java.util.Arrays.fill(expected, sentinel);
        assertArrayEquals(expected, out);
        assertEquals(beforeCompletion, storage.sampledCount(0, flags));
        assertEquals(beforeData, storage.sampledCount(64, flags));

        PreviewSection completionSection = storage.section4(qx, completionQuartY, qz, flags);
        completionSection.markCompleted(new ChunkPos(qx >> 2, qz >> 2));
        int afterCompletionMark = storage.sampledCount(0, flags);
        int afterDataWrite = storage.sampledCount(64, flags);
        java.util.Arrays.fill(out, sentinel);
        storage.getRawData4BandBlocks(minBlockX, minBlockZ, stepBlock, width, height,
                dataQuartY, completionQuartY, flags, out);

        assertEquals(value, out[0]);
        assertEquals(afterCompletionMark, storage.sampledCount(0, flags));
        assertEquals(afterDataWrite, storage.sampledCount(64, flags));
    }

    @Test
    void partialCompletionReadsOnlyFineCompletedCells() {
        PreviewStorage storage = new PreviewStorage(-64, 320);
        int minBlockX = -1301;
        int minBlockZ = -977;
        int stepBlock = 3;
        int width = 19;
        int height = 17;
        int dataQuartY = QuartPos.fromBlock(64);
        int completionQuartY = QuartPos.fromBlock(0);
        long flags = PreviewStorage.FLAG_BIOME;
        short sentinel = (short) 0x5A5A;
        short[] band = new short[width * height];
        java.util.Arrays.fill(band, sentinel);
        short[] expected = band.clone();
        int hits = 0;
        int misses = 0;
        for (int row = 0; row < height; row++) {
            for (int col = 0; col < width; col++) {
                int qx = QuartPos.fromBlock(minBlockX + col * stepBlock);
                int qz = QuartPos.fromBlock(minBlockZ + row * stepBlock);
                int chunkX = qx >> 2;
                int chunkZ = qz >> 2;
                boolean completed = ((chunkX + chunkZ) & 1) == 0;
                PreviewSection dataSection = storage.section4(qx, dataQuartY, qz, flags);
                short value = (short) (1 + ((qx * 31 + qz * 17) & 0x7FFE));
                dataSection.set(qx - dataSection.quartX(), qz - dataSection.quartZ(), value);
                if (completed) {
                    storage.section4(qx, completionQuartY, qz, flags)
                            .markCompleted(new ChunkPos(chunkX, chunkZ));
                    expected[row * width + col] = value;
                    hits++;
                } else {
                    misses++;
                }
            }
        }

        storage.getRawData4BandBlocks(minBlockX, minBlockZ, stepBlock, width, height,
                dataQuartY, completionQuartY, flags, band);

        assertArrayEquals(expected, band);
        assertTrue(hits > 0, "band must include completed chunks");
        assertTrue(misses > 0, "band must include incomplete chunks");
    }

    @Test
    void blockBandMatchesPerPixelReadsAcrossNegativeQuartAndChunkBoundaries() {
        PreviewStorage storage = new PreviewStorage(-64, 320);
        int minBlockX = -1301;
        int minBlockZ = -977;
        int stepBlock = 3;
        int width = 19;
        int height = 17;
        int dataQuartY = QuartPos.fromBlock(64);
        int completionQuartY = QuartPos.fromBlock(0);
        long flags = PreviewStorage.FLAG_BIOME;
        short[] band = new short[width * height];

        for (int row = 0; row < height; row++) {
            for (int col = 0; col < width; col++) {
                int quartX = QuartPos.fromBlock(minBlockX + col * stepBlock);
                int quartZ = QuartPos.fromBlock(minBlockZ + row * stepBlock);
                ChunkPos chunk = new ChunkPos(quartX >> 2, quartZ >> 2);
                storage.section4(quartX, completionQuartY, quartZ, flags).markCompleted(chunk);

                PreviewSection section = storage.section4(quartX, dataQuartY, quartZ, flags);
                short value = (short) (1 + ((quartX * 31 + quartZ * 17) & 0x7FFE));
                section.set(quartX - section.quartX(), quartZ - section.quartZ(), value);
            }
        }

        storage.getRawData4BandBlocks(minBlockX, minBlockZ, stepBlock, width, height,
                dataQuartY, completionQuartY, flags, band);
        short[] perPixel = new short[band.length];
        HashSet<Short> distinct = new HashSet<>();
        for (int row = 0; row < height; row++) {
            for (int col = 0; col < width; col++) {
                int index = row * width + col;
                int quartX = QuartPos.fromBlock(minBlockX + col * stepBlock);
                int quartZ = QuartPos.fromBlock(minBlockZ + row * stepBlock);
                perPixel[index] = storage.getRawData4(quartX, dataQuartY, quartZ, flags);
                distinct.add(band[index]);
            }
        }

        assertArrayEquals(perPixel, band);
        assertTrue(distinct.size() > 8, "3-block samples must not collapse to one quart per tile");
    }
}
