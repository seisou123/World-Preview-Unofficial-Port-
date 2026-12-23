package caeruleusTait.world.preview.backend.storage;

import caeruleusTait.world.preview.backend.FillLevel;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.QuartPos;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.ChunkPos;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.lang.management.ManagementFactory;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;

import static caeruleusTait.world.preview.backend.storage.PreviewStorage.FLAG_BIOME;
import static caeruleusTait.world.preview.backend.storage.PreviewStorage.FLAG_HEIGHT;
import static org.junit.jupiter.api.Assertions.*;

class PreviewStorageStagedSectionsTest {
    private static final int WAIT_SECONDS = 5;

    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void localAndGlobalKindClearsKeepTheOtherKindTrackedInEitherOrder() throws Exception {
        for (boolean coarseFirst : new boolean[]{true, false}) {
            PreviewStorage storage = new PreviewStorage(0, 8);
            StagedSections tracker = tracker(storage);
            ChunkPos first = new ChunkPos(0, 0);
            ChunkPos second = new ChunkPos(1, 0);
            ChunkPos both = new ChunkPos(2, 0);
            ChunkPos untouched = new ChunkPos(3, 0);
            ChunkPos otherFirst = new ChunkPos(32, 0);
            ChunkPos otherSecond = new ChunkPos(33, 0);
            PreviewSection local = storage.section4(first, 0, FLAG_BIOME);
            PreviewSection other = storage.section4(otherFirst, 0, FLAG_BIOME);
            assertNotSame(local, other);

            for (ChunkPos chunk : new ChunkPos[]{first, second, both, untouched}) local.markCompleted(chunk);
            other.markCompleted(otherFirst);
            other.markCompleted(otherSecond);
            assertTracked(tracker);
            mark(local, first, coarseFirst);
            mark(local, first, coarseFirst); // An already-set bit must not add another entry.
            mark(local, second, !coarseFirst);
            mark(local, both, coarseFirst);
            mark(local, both, !coarseFirst);
            mark(other, otherFirst, coarseFirst);
            mark(other, otherSecond, !coarseFirst);
            assertTracked(tracker, local, other);

            if (coarseFirst) local.clearCoarseCompletions();
            else local.clearQuarterCompletions();
            assertFalse(local.isCompleted(first));
            assertTrue(local.isCompletedAtLeast(second, FillLevel.FULL), "only the cleared kind may demote fine");
            assertFalse(local.isCompletedFine(second), "the other staged kind still masks fine");
            assertOnlyStaged(local, both, !coarseFirst);
            assertTrue(local.isCompletedFine(untouched));
            assertTracked(tracker, local, other);

            if (coarseFirst) storage.clearQuarterCompletions();
            else storage.clearCoarseCompletions();
            assertFalse(local.isCompleted(second));
            assertFalse(local.isCompleted(both));
            assertFalse(other.isCompleted(otherSecond));
            assertTrue(other.isCompletedAtLeast(otherFirst, FillLevel.FULL));
            assertFalse(other.isCompletedFine(otherFirst));
            assertTracked(tracker, other);

            storage.clearStagedMarks();
            assertTrue(other.isCompletedFine(otherFirst), "successful finish must not demote fine");
            assertTracked(tracker);

            // Re-registration after an empty index, and both combined clear paths.
            mark(local, untouched, coarseFirst);
            mark(other, otherFirst, !coarseFirst);
            assertTracked(tracker, local, other);
            local.clearStagedMarks();
            assertTrue(local.isCompletedFine(untouched));
            assertTracked(tracker, other);
            other.clearStagedCompletions();
            assertFalse(other.isCompleted(otherFirst));
            assertTracked(tracker);
            mark(other, otherFirst, coarseFirst);
            storage.clearStagedCompletions();
            assertFalse(other.isCompleted(otherFirst));
            assertTrue(local.isCompletedFine(untouched));
            assertTracked(tracker);
        }
    }

    @Test
    void sameCoordinatesDoNotAliasAcrossStorageChannelOrY() throws Exception {
        PreviewStorage one = new PreviewStorage(0, 8);
        PreviewStorage two = new PreviewStorage(0, 8);
        ChunkPos at = new ChunkPos(-1, -17);
        PreviewSection base = one.section4(at, 0, FLAG_BIOME);
        PreviewSection upper = one.section4(QuartPos.fromSection(at.x()), QuartPos.fromBlock(8),
                QuartPos.fromSection(at.z()), FLAG_BIOME);
        PreviewSection channel = one.section4(new BlockPos(at.x() * 16, 0, at.z() * 16), FLAG_HEIGHT);
        PreviewSection foreign = two.section4(at, 0, FLAG_BIOME);
        for (PreviewSection section : new PreviewSection[]{base, upper, channel, foreign}) section.markCompleted(at);
        base.markCompletedCoarse(at);
        upper.markCompletedQuarter(at);
        channel.markCompletedCoarse(at);
        channel.markCompletedQuarter(at);
        foreign.markCompletedCoarse(at);
        StagedSections firstTracker = tracker(one);
        StagedSections secondTracker = tracker(two);
        assertNotSame(firstTracker, secondTracker);
        assertTracked(firstTracker, base, upper, channel);
        assertTracked(secondTracker, foreign);

        one.clearCoarseCompletions();
        assertFalse(base.isCompleted(at));
        assertOnlyStaged(channel, at, false);
        assertTrue(upper.isCompletedAtLeast(at, FillLevel.FULL));
        assertFalse(upper.isCompletedFine(at));
        assertTrue(foreign.isCompletedAtLeast(at, FillLevel.FULL));
        assertFalse(foreign.isCompletedFine(at));
        assertTracked(firstTracker, upper, channel);
        assertTracked(secondTracker, foreign);

        one.clearStagedMarks();
        assertTrue(upper.isCompletedFine(at));
        assertFalse(channel.isCompleted(at));
        assertTracked(firstTracker);
        assertTracked(secondTracker, foreign);
        two.clearStagedCompletions();
        assertFalse(foreign.isCompleted(at));
        assertTrue(upper.isCompletedFine(at));
        assertTracked(secondTracker);
    }

    @Test
    void loadedSectionsStartUntrackedButReadOnlyLookupSupportsDirectMarking() throws Exception {
        PreviewStorage original = new PreviewStorage(0, 8);
        ChunkPos mixed = new ChunkPos(-1, 0);
        ChunkPos unrelated = new ChunkPos(-2, 0);
        ChunkPos stagedOnly = new ChunkPos(32, 0);
        PreviewSection oldMixed = original.section4(mixed, 0, FLAG_BIOME);
        PreviewSection oldStagedOnly = original.section4(stagedOnly, 8, FLAG_HEIGHT);
        oldMixed.markCompleted(mixed);
        oldMixed.markCompleted(unrelated);
        oldMixed.markCompletedCoarse(mixed);
        oldMixed.markCompletedQuarter(mixed);
        oldStagedOnly.markCompletedQuarter(stagedOnly);

        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (DataOutputStream out = new DataOutputStream(bytes)) {
            original.writeBinary(out);
        }
        PreviewStorage restored;
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(bytes.toByteArray()))) {
            restored = PreviewStorage.readBinary(in, 0, 8);
        }
        StagedSections restoredTracker = tracker(restored);
        assertTracked(restoredTracker);
        PreviewSection readMixed = lookup(restored, mixed, 0, FLAG_BIOME);
        PreviewSection readStagedOnly = lookup(restored, stagedOnly, 8, FLAG_HEIGHT);
        assertTrue(readMixed.isCompletedFine(mixed), "only the original fine bit survives serialization");
        assertFalse(readStagedOnly.isCompleted(stagedOnly));
        readMixed.markCompletedQuarter(mixed);
        readStagedOnly.markCompletedCoarse(stagedOnly);
        assertTracked(restoredTracker, readMixed, readStagedOnly);
        restored.clearStagedCompletions();
        assertFalse(readMixed.isCompleted(mixed));
        assertTrue(readMixed.isCompletedFine(unrelated));
        assertFalse(readStagedOnly.isCompleted(stagedOnly));
        assertTracked(restoredTracker);
        assertTracked(tracker(original), oldMixed, oldStagedOnly);
        assertFalse(oldMixed.isCompletedFine(mixed));
        assertOnlyStaged(oldStagedOnly, stagedOnly, false);
    }

    @Test
    void sweepClearsNewMarksOnAnIncludedSectionButLeavesNewMembersForNextSweep() throws Exception {
        PreviewStorage storage = new PreviewStorage(0, 8);
        ChunkPos original = new ChunkPos(0, 0);
        ChunkPos sameSection = new ChunkPos(1, 0);
        ChunkPos newMember = new ChunkPos(32, 0);
        PreviewSection included = storage.section4(original, 0, FLAG_BIOME);
        PreviewSection excluded = storage.section4(newMember, 0, FLAG_BIOME);
        included.markCompletedCoarse(original);
        StagedSections tracker = tracker(storage);
        assertTracked(tracker, included);

        FutureTask<Void> sweep = new FutureTask<>(storage::clearStagedCompletions, null);
        Thread sweeper = Thread.ofPlatform().daemon().name("staged-section-sweeper").unstarted(sweep);
        synchronized (included) {
            sweeper.start();
            // A was the only member. Blocking on A's monitor proves the sweep has
            // already copied membership but has not yet cleared the included section.
            awaitBlockedOn(sweeper, included);
            FutureTask<Void> markOther = new FutureTask<>(() -> excluded.markCompletedQuarter(newMember), null);
            Thread.ofPlatform().daemon().name("staged-section-marker").start(markOther);
            // A separate timed task detects tracker -> section lock inversion without
            // blocking this test on the tracker while it owns A's monitor.
            markOther.get(WAIT_SECONDS, TimeUnit.SECONDS);
            included.markCompletedQuarter(sameSection);
        }
        sweep.get(WAIT_SECONDS, TimeUnit.SECONDS);
        assertFalse(included.isCompleted(original));
        assertFalse(included.isCompleted(sameSection), "included section clears its current bits, not a bit snapshot");
        assertOnlyStaged(excluded, newMember, false);
        assertTracked(tracker, excluded);
        storage.clearStagedCompletions();
        assertFalse(excluded.isCompleted(newMember));
        assertTracked(tracker);
    }

    private static void awaitBlockedOn(Thread thread, Object monitor) {
        var threads = ManagementFactory.getThreadMXBean();
        long owner = Thread.currentThread().threadId();
        int identity = System.identityHashCode(monitor);
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_SECONDS);
        do {
            var info = threads.getThreadInfo(thread.threadId());
            assertNotNull(info, "sweep exited instead of reaching the gated section");
            if (info.getThreadState() == Thread.State.BLOCKED && info.getLockOwnerId() == owner
                    && info.getLockInfo() != null && info.getLockInfo().getIdentityHashCode() == identity) {
                return;
            }
            LockSupport.parkNanos(100_000L);
        } while (System.nanoTime() - deadline < 0);
        fail("sweep never blocked on the included section");
    }

    private static PreviewSection lookup(PreviewStorage storage, ChunkPos chunk, int y, long flag) {
        PreviewSection section = storage.getSectionIfExists(QuartPos.fromSection(chunk.x()), QuartPos.fromBlock(y),
                QuartPos.fromSection(chunk.z()), flag);
        assertNotNull(section, "must use the decoded section without calling section4");
        return section;
    }

    private static void mark(PreviewSection section, ChunkPos chunk, boolean coarse) {
        if (coarse) section.markCompletedCoarse(chunk);
        else section.markCompletedQuarter(chunk);
    }

    private static void assertOnlyStaged(PreviewSection section, ChunkPos chunk, boolean coarse) {
        assertTrue(section.isCompletedAtLeast(chunk, FillLevel.SINGLE));
        assertEquals(!coarse, section.isCompletedAtLeast(chunk, FillLevel.QUARTER));
        assertFalse(section.isCompletedAtLeast(chunk, FillLevel.FULL));
    }

    private static StagedSections tracker(PreviewStorage storage) throws ReflectiveOperationException {
        var field = PreviewStorage.class.getDeclaredField("stagedSections");
        field.setAccessible(true);
        return (StagedSections) field.get(storage);
    }

    private static void assertTracked(StagedSections tracker, PreviewSection... expected) {
        PreviewSection[] actual = tracker.snapshot();
        assertEquals(expected.length, actual.length, "tracked section count");
        for (PreviewSection section : expected) {
            assertTrue(java.util.Arrays.stream(actual).anyMatch(entry -> entry == section),
                    "missing expected section identity");
        }
    }
}
