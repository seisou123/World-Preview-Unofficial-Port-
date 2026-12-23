package caeruleusTait.world.preview.backend.storage;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class SiteWaterDistancesTest {
    @Test
    void emptyGridReturnsMaximumDistance() {
        SiteWaterDistances distances = new SiteWaterDistances(-3, -2, 5, 4);
        assertTrue(distances.compute(() -> false));
        for (int z = -2; z < 2; z++) {
            for (int x = -3; x < 2; x++) {
                assertEquals(Integer.MAX_VALUE, distances.squaredBlocks(x, z));
            }
        }
    }

    @Test
    void denseGridAndNegativeCoordinatesAreExact() {
        SiteWaterDistances distances = new SiteWaterDistances(-2, -1, 4, 3);
        for (int z = -1; z <= 1; z++) for (int x = -2; x <= 1; x++) distances.add(x, z);
        assertTrue(distances.compute(() -> false));
        for (int z = -1; z <= 1; z++) for (int x = -2; x <= 1; x++) {
            assertEquals(0, distances.squaredBlocks(x, z));
        }
    }

    @Test
    void randomGridsMatchBruteForce() {
        Random random = new Random(0x517E5L);
        for (int iteration = 0; iteration < 100; iteration++) {
            int width = 1 + random.nextInt(13);
            int depth = 1 + random.nextInt(11);
            int minX = -20 + random.nextInt(10);
            int minZ = -20 + random.nextInt(10);
            SiteWaterDistances distances = new SiteWaterDistances(minX, minZ, width, depth);
            List<int[]> water = new ArrayList<>();
            for (int z = 0; z < depth; z++) for (int x = 0; x < width; x++) {
                if (random.nextInt(5) == 0) {
                    distances.add(minX + x, minZ + z);
                    water.add(new int[]{minX + x, minZ + z});
                }
            }
            assertTrue(distances.compute(() -> false));
            for (int z = 0; z < depth; z++) for (int x = 0; x < width; x++) {
                int expected = Integer.MAX_VALUE;
                for (int[] point : water) {
                    long dx = (long) minX + x - point[0];
                    long dz = (long) minZ + z - point[1];
                    expected = Math.min(expected, (int) ((dx * dx + dz * dz) * 16));
                }
                assertEquals(expected, distances.squaredBlocks(minX + x, minZ + z));
            }
        }
    }

    @Test
    void cancellationReturnsFalseAndCanBeRetried() {
        SiteWaterDistances distances = new SiteWaterDistances(0, 0, 8, 7);
        distances.add(3, 4);
        AtomicInteger checks = new AtomicInteger();
        assertFalse(distances.compute(() -> checks.incrementAndGet() > 2));
        assertTrue(distances.compute(() -> false));
        assertEquals(16 * (9 + 1), distances.squaredBlocks(0, 3));
    }

    @Test
    void callbackAddAfterSeveralRowsIsExcludedOnSuccessButKeptOnCancellation() {
        for (boolean cancel : new boolean[]{false, true}) {
            SiteWaterDistances distances = new SiteWaterDistances(-19, -7, 67, 4);
            distances.add(-19, -7);
            int lateX = 47, lateZ = -4;
            AtomicInteger checks = new AtomicInteger();
            assertEquals(!cancel, distances.compute(() -> {
                assertThrows(IllegalStateException.class, () -> distances.squaredBlocks(lateX, lateZ));
                if (checks.incrementAndGet() != 4) return false;
                distances.add(lateX, lateZ); // Last row has not been decoded yet.
                return cancel;
            }));
            assertEquals(cancel ? 4 : 71, checks.get(), "polls remain one per visited row or column");
            if (cancel) {
                assertThrows(IllegalStateException.class, () -> distances.squaredBlocks(lateX, lateZ));
                distances.add(-18, -7);
                assertTrue(distances.compute(() -> false));
                assertEquals(0, distances.squaredBlocks(lateX, lateZ));
                assertEquals(0, distances.squaredBlocks(-18, -7));
            } else {
                assertEquals(16 * (66 * 66 + 3 * 3), distances.squaredBlocks(lateX, lateZ));
                assertThrows(IllegalStateException.class, () -> distances.add(lateX, lateZ));
            }
        }
    }

    @Test
    void reentrantComputeKeepsTheOuterAttemptsOriginalSeedSnapshot() {
        SiteWaterDistances distances = new SiteWaterDistances(0, 0, 67, 3);
        distances.add(0, 0);
        AtomicInteger polls = new AtomicInteger();
        assertTrue(distances.compute(() -> {
            if (polls.getAndIncrement() == 0) {
                distances.add(66, 2);
                assertTrue(distances.compute(() -> false));
                assertEquals(0, distances.squaredBlocks(66, 2));
            }
            return false;
        }));
        assertEquals(16 * (66 * 66 + 2 * 2), distances.squaredBlocks(66, 2));
    }

    @Test
    void unalignedWordAndRowBoundariesDoNotLeakSeeds() {
        int[] widths = {63, 64, 65, 67, 1153};
        for (int width : widths) {
            int minX = Integer.MAX_VALUE - width + 1, minZ = Integer.MIN_VALUE;
            SiteWaterDistances distances = new SiteWaterDistances(minX, minZ, width, 5);
            int[][] water = {{0, 0}, {width - 1, 1}, {0, 2}, {width / 2, 2}, {width - 2, 3}};
            for (int[] seed : water) distances.add(minX + seed[0], minZ + seed[1]);
            assertTrue(distances.compute(() -> false));
            for (int z = 0; z < 5; z++) for (int x = 0; x < width; x++) {
                int expected = Integer.MAX_VALUE;
                for (int[] seed : water) {
                    int dx = x - seed[0], dz = z - seed[1];
                    expected = Math.min(expected, 16 * (dx * dx + dz * dz));
                }
                assertEquals(expected, distances.squaredBlocks(minX + x, minZ + z));
            }
        }
    }

    @Test
    void sentinelAndExistingIntBlockConversionStayExactAtTheDistanceCutoff() {
        SiteWaterDistances distances = new SiteWaterDistances(0, 0, 31624, 1);
        distances.add(0, 0);
        assertTrue(distances.compute(() -> false));
        assertEquals((int) (16L * 31622 * 31622), distances.squaredBlocks(31622, 0));
        assertEquals(Integer.MAX_VALUE, distances.squaredBlocks(31623, 0));
    }

    @Test
    void rejectsCoordinatesOutsideRectangleAndRepeatCompute() {
        SiteWaterDistances distances = new SiteWaterDistances(-1, 4, 2, 2);
        assertThrows(IndexOutOfBoundsException.class, () -> distances.add(1, 4));
        assertTrue(distances.compute(() -> false));
        assertThrows(IllegalStateException.class, () -> distances.compute(() -> false));
        assertThrows(IndexOutOfBoundsException.class, () -> distances.squaredBlocks(-2, 4));
    }
}
