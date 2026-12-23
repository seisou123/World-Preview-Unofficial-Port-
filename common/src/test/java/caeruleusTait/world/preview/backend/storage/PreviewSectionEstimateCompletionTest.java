// Modified from original World Preview (https://modrinth.com/mod/world-preview).
// See CHANGES.md for details.
package caeruleusTait.world.preview.backend.storage;

import caeruleusTait.world.preview.backend.FillLevel;
import net.minecraft.world.level.ChunkPos;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Surface-estimate completion marks: an estimated height column is visible to
 * the renderer but must stay invisible to the queue probe, otherwise the exact
 * height scan would skip the chunk and the estimate would become permanent.
 */
class PreviewSectionEstimateCompletionTest {

    @BeforeEach
    void requireChunkPos() {
        try {
            new ChunkPos(0, 0);
        } catch (Throwable t) {
            org.junit.jupiter.api.Assumptions.abort(
                    "ChunkPos requires worldgen bootstrap; unavailable in this headless test env");
        }
    }

    @Test
    void estimateMarkIsNotACompletion() {
        PreviewSection section = new PreviewSectionFull(0, 0);
        ChunkPos chunk = new ChunkPos(0, 0);
        section.markCompletedEstimate(chunk);

        // The exact scan must still run for this chunk.
        assertFalse(section.isCompleted(chunk), "estimate must not satisfy the queue probe");
        assertFalse(section.isCompletedAtLeast(chunk, caeruleusTait.world.preview.backend.FillLevel.SINGLE));
        assertFalse(section.isCompletedFine(chunk));
        // But the renderer can tell it apart from an unsampled column.
        assertTrue(section.isCompletedEstimate(chunk));
        assertEquals(1, section.estimatedChunkCount());
        assertEquals(0, section.completedChunkCount());
    }

    @Test
    void exactCompletionSupersedesEstimate() {
        PreviewSection section = new PreviewSectionFull(0, 0);
        ChunkPos chunk = new ChunkPos(1, 2);
        section.markCompletedEstimate(chunk);
        section.markCompleted(chunk);

        assertTrue(section.isCompleted(chunk));
        assertFalse(section.isCompletedEstimate(chunk), "an exactly scanned chunk is no longer estimated");
        assertEquals(0, section.estimatedChunkCount());
    }

    @Test
    void supersededEstimatesAreDroppedButPendingOnesSurvive() {
        PreviewSection section = new PreviewSectionFull(0, 0);
        ChunkPos scanned = new ChunkPos(0, 0);
        ChunkPos pending = new ChunkPos(1, 0);
        section.markCompletedEstimate(scanned);
        section.markCompletedEstimate(pending);
        section.markCompleted(scanned);

        assertEquals(1, section.clearSupersededEstimates());
        assertFalse(section.isCompletedEstimate(scanned));
        assertTrue(section.isCompletedEstimate(pending));
        assertEquals(1, section.estimatedChunkCount());

        // A second sweep finds nothing left to drop.
        assertEquals(0, section.clearSupersededEstimates());
    }

    @Test
    void coarserEstimateDoesNotSatisfyFinerEstimateProbe() {
        PreviewSection section = new PreviewSectionFull(0, 0);
        ChunkPos chunk = new ChunkPos(2, 3);
        section.markCompletedEstimate(chunk, FillLevel.SINGLE);

        assertTrue(section.isCompletedEstimateAt(chunk, FillLevel.SINGLE));
        assertFalse(section.isCompletedEstimateAt(chunk, FillLevel.QUARTER),
                "a drag-tier single estimate must be redone at the quarter lattice");
        assertFalse(section.isCompletedEstimateAt(chunk, FillLevel.FULL),
                "a drag-tier single estimate must be redone at the full lattice");

        section.markCompletedEstimate(chunk, FillLevel.FULL);
        assertTrue(section.isCompletedEstimateAt(chunk, FillLevel.QUARTER));
        assertTrue(section.isCompletedEstimateAt(chunk, FillLevel.FULL));
    }
}