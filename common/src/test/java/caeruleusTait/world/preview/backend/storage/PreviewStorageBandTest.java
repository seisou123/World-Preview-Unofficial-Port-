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
import static org.junit.jupiter.api.Assertions.assertTrue;

class PreviewStorageBandTest {
    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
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
