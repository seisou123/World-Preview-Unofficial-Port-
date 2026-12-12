// Modified from original World Preview (https://modrinth.com/mod/world-preview).
// See CHANGES.md for details.
package caeruleusTait.world.preview.backend.worker;

import caeruleusTait.world.preview.backend.sampler.ChunkSampler;
import caeruleusTait.world.preview.backend.sampler.FullQuartSampler;
import caeruleusTait.world.preview.backend.sampler.QuarterQuartSampler;
import caeruleusTait.world.preview.backend.sampler.RefineFullSampler;
import caeruleusTait.world.preview.backend.sampler.RefineQuarterSampler;
import caeruleusTait.world.preview.backend.sampler.SingleQuartSampler;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class BlockResultBufferTest {
    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void primitiveStoragePreservesAllCoordinateAndValueBitsWhenGrowing() {
        BlockResultBuffer buffer = new BlockResultBuffer(0);
        List<WorkResult.BlockResult> reference = new ArrayList<>();
        int[] edges = {Integer.MIN_VALUE, Integer.MAX_VALUE, -1, 0, 1, -64, 63};
        short[] values = {Short.MIN_VALUE, Short.MAX_VALUE, -1, 0, 1};
        for (int x : edges) {
            for (int z : edges) {
                for (short value : values) {
                    buffer.add(x, z, value);
                    reference.add(new WorkResult.BlockResult(x, z, value));
                }
            }
        }
        Random random = new Random(0x158B0FFEL);
        for (int i = 0; i < 10_000; i++) {
            WorkResult.BlockResult sample = new WorkResult.BlockResult(
                    random.nextInt(), random.nextInt(), (short) random.nextInt());
            buffer.add(sample);
            reference.add(sample);
        }
        assertEquals(reference, buffer);
        assertEquals(reference.hashCode(), buffer.hashCode());
        for (int i = 0; i < reference.size(); i++) {
            assertEquals(reference.get(i).quartX(), buffer.quartX(i));
            assertEquals(reference.get(i).quartZ(), buffer.quartZ(i));
            assertEquals(reference.get(i).value(), buffer.value(i));
        }
    }

    @Test
    void samplerExpansionMatchesTheListPathInOrderIncludingRepeatedSamples() {
        List<ChunkSampler> samplers = List.of(new FullQuartSampler(), new QuarterQuartSampler(),
                new SingleQuartSampler(), new RefineFullSampler(), new RefineQuarterSampler());
        for (ChunkSampler sampler : samplers) {
            for (int chunkX : new int[]{-17, -16, -1, 0, 15, 16}) {
                ChunkPos chunk = new ChunkPos(chunkX, -chunkX - 1);
                WorkResult reference = new WorkResult(null, 0, null, new ArrayList<>(), List.of());
                WorkResult packed = new WorkResult(null, 0, null, new BlockResultBuffer(1), List.of());
                for (short value : new short[]{Short.MIN_VALUE, -1, 0, 127, Short.MAX_VALUE}) {
                    for (BlockPos point : sampler.blocksForChunk(chunk, -12)) {
                        sampler.expandRaw(point, value, reference);
                        sampler.expandRaw(point, value, packed);
                    }
                }
                assertEquals(reference.results(), packed.results(),
                        sampler.getClass().getSimpleName() + " at " + chunkX);
            }
        }
    }

    @Test
    void rejectsInvalidCapacityNullAndIndexes() {
        assertThrows(IllegalArgumentException.class, () -> new BlockResultBuffer(-1));
        BlockResultBuffer buffer = new BlockResultBuffer(0);
        assertThrows(NullPointerException.class, () -> buffer.add(null));
        assertThrows(IndexOutOfBoundsException.class, () -> buffer.get(0));
        buffer.add(-1, Integer.MIN_VALUE, Short.MIN_VALUE);
        assertThrows(IndexOutOfBoundsException.class, () -> buffer.quartX(-1));
        assertThrows(IndexOutOfBoundsException.class, () -> buffer.quartZ(1));
        assertThrows(IndexOutOfBoundsException.class, () -> buffer.value(1));
    }
}
