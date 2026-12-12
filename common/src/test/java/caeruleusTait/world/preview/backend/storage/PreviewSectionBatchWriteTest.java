// Modified from original World Preview (https://modrinth.com/mod/world-preview).
// See CHANGES.md for details.
package caeruleusTait.world.preview.backend.storage;

import caeruleusTait.world.preview.backend.worker.BlockResultBuffer;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Random;
import java.util.function.BiFunction;

import static org.junit.jupiter.api.Assertions.assertEquals;

class PreviewSectionBatchWriteTest {
    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    private static final List<BiFunction<Integer, Integer, PreviewSection>> FACTORIES = List.of(
            PreviewSectionFull::new, PreviewSectionHalf::new, PreviewSectionQuarter::new,
            PreviewSectionCompressed.Full::new, PreviewSectionCompressed.Half::new,
            PreviewSectionCompressed.Quarter::new);

    @Test
    void batchWritesMatchIndividualWritesThroughAllCompressionLevels() {
        for (var factory : FACTORIES) {
            for (int origin : new int[]{-128, -64, 0, 64}) {
                PreviewSection reference = factory.apply(origin, -origin - 64);
                PreviewSection batched = factory.apply(origin, -origin - 64);
                Random random = new Random(0x1585EC710L);
                for (int phase = 0; phase < 7; phase++) {
                    BlockResultBuffer buffer = new BlockResultBuffer(0);
                    int unique = switch (phase) {
                        case 0 -> 1;
                        case 1 -> 3;
                        case 2 -> 15;
                        case 3 -> 255;
                        default -> 2048;
                    };
                    for (int i = 0; i < PreviewSection.SIZE * PreviewSection.SIZE; i++) {
                        int x = random.nextInt(PreviewSection.SIZE);
                        int z = random.nextInt(PreviewSection.SIZE);
                        short value = i % 17 == 0 ? Short.MIN_VALUE : (short) (random.nextInt(unique) - 64);
                        buffer.add(reference.quartX() + x, reference.quartZ() + z, value);
                        reference.set(x, z, value);
                    }
                    batched.setAll(buffer, false);
                    assertSameValues(reference, batched, phase);
                }
            }
        }
    }

    @Test
    void provisionalBatchSkipsOnlyExactCompletionsAtPositiveAndNegativeCoordinates() {
        for (var factory : FACTORIES) {
            for (int origin : new int[]{-64, 0}) {
                PreviewSection reference = factory.apply(origin, origin);
                PreviewSection batched = factory.apply(origin, origin);
                int chunkOrigin = origin >> PreviewSection.QUART_TO_SECTION_SHIFT;
                for (int x = 0; x < PreviewSection.SECTION_SIZE; x++) {
                    for (int z = 0; z < PreviewSection.SECTION_SIZE; z++) {
                        ChunkPos chunk = new ChunkPos(chunkOrigin + x, chunkOrigin + z);
                        switch ((x + z) % 4) {
                            case 0 -> {
                                reference.markCompleted(chunk);
                                batched.markCompleted(chunk);
                            }
                            case 1 -> {
                                reference.markCompletedQuarter(chunk);
                                batched.markCompletedQuarter(chunk);
                            }
                            case 2 -> {
                                reference.markCompletedCoarse(chunk);
                                batched.markCompletedCoarse(chunk);
                            }
                        }
                    }
                }
                BlockResultBuffer buffer = new BlockResultBuffer(4096);
                for (int x = 0; x < PreviewSection.SIZE; x++) {
                    for (int z = 0; z < PreviewSection.SIZE; z++) {
                        short value = (short) (x * 71 + z - 64);
                        buffer.add(origin + x, origin + z, value);
                        if ((x / 4 + z / 4) % 4 != 0) reference.set(x, z, value);
                    }
                }
                batched.setAll(buffer, true);
                assertSameValues(reference, batched, -1);
            }
        }
    }

    private static void assertSameValues(PreviewSection reference, PreviewSection batched, int phase) {
        for (int x = 0; x < PreviewSection.SIZE; x++) {
            for (int z = 0; z < PreviewSection.SIZE; z++) {
                assertEquals(reference.get(x, z), batched.get(x, z),
                        reference.getClass().getSimpleName() + " phase=" + phase + " at " + x + "," + z);
            }
        }
    }
}
