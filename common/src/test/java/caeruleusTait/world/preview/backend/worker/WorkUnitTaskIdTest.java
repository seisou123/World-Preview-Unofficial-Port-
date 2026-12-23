// Modified from original World Preview (https://modrinth.com/mod/world-preview).
// See CHANGES.md for details.
package caeruleusTait.world.preview.backend.worker;

import caeruleusTait.world.preview.backend.WorkManager;
import caeruleusTait.world.preview.backend.storage.PreviewStorage;
import caeruleusTait.world.preview.domain.task.TaskId;
import caeruleusTait.world.preview.domain.task.TaskState;
import caeruleusTait.world.preview.testing.MinecraftBootstrapExtension;
import caeruleusTait.world.preview.testing.TestBootstrap;
import net.minecraft.world.level.ChunkPos;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Focused regression coverage for the lazy {@code TaskId} allocation of
 * {@link WorkUnit}: the UUID is only created on the first {@link WorkUnit#id()}
 * call, the creation timestamp is captured at construction time (not at first
 * read), concurrent first reads converge on one instance, and separate units
 * never share a UUID.
 *
 * <p>The tests use a real minimal {@link WorkUnit} subclass fed by a real
 * {@link WorkManager} with an injected {@link PreviewStorage}; no world
 * generation is involved.</p>
 */
class WorkUnitTaskIdTest {

    private static final int CONCURRENT_READERS = 4;
    private static final int CONCURRENT_ROUNDS = 8;

    private PreviewStorage storage;
    private WorkManager manager;

    @BeforeAll
    static void bootstrap() {
        // 1.20.1 needs the vanilla registry bootstrap; the extension also
        // swallows the Forge-only NetworkHooks.init failure at the end of
        // Bootstrap.bootStrap() in headless test JVMs.
        new MinecraftBootstrapExtension().beforeAll(null);
    }

    @BeforeEach
    void setUp() throws Exception {
        TestBootstrap.installWorldPreview();
        storage = new PreviewStorage(0, 0);
        manager = new WorkManager(null, null) {
            @Override
            public PreviewStorage previewStorage() {
                return storage;
            }
        };
    }

    @Test
    void privateTaskIdIsNullBeforeTheFirstRead() throws Exception {
        TestUnit unit = new TestUnit(0);

        assertNull(rawTaskId(unit), "the private taskId must stay null until id() is called");

        // The rest of the Task surface must not allocate the trace id either.
        assertEquals(TaskState.QUEUED, unit.state());
        assertNotNull(unit.progress());
        assertTrue(unit.result().isEmpty());
        assertEquals(false, unit.isCancelled());
        assertEquals(false, unit.isPaused());
        assertEquals(new ChunkPos(0, 0), unit.chunk());
        assertEquals(0, unit.y());

        assertNull(rawTaskId(unit), "read-only Task probes must not allocate the trace id");
    }

    @Test
    void workAndCancelDoNotForceTaskIdAllocation() throws Exception {
        TestUnit worked = new TestUnit(0);
        assertNull(rawTaskId(worked));

        List<WorkResult> results = worked.work();
        assertTrue(results.isEmpty());
        assertEquals(1, worked.doWorkCalls);
        assertEquals(TaskState.COMPLETED, worked.state());
        assertTrue(worked.result().isPresent());
        assertNull(rawTaskId(worked), "work() must not allocate the trace id");

        TestUnit canceled = new TestUnit(1);
        canceled.cancel();
        assertTrue(canceled.isCanceled());
        assertNull(rawTaskId(canceled), "cancel() must not allocate the trace id");

        assertTrue(canceled.work().isEmpty());
        assertEquals(TaskState.CANCELLED, canceled.state());
        assertEquals(0, canceled.doWorkCalls);
        assertNull(rawTaskId(canceled), "a canceled work() pass must not allocate the trace id");
    }

    @Test
    void firstReadReturnsTheSameInstanceOnEveryFollowingCall() throws Exception {
        TestUnit unit = new TestUnit(0);

        TaskId first = unit.id();
        assertNotNull(first);
        assertNotNull(rawTaskId(unit));

        assertSame(first, unit.id());
        assertSame(first, unit.id());
        assertSame(first, rawTaskId(unit));
        assertEquals(first.uuid(), unit.id().uuid());
        assertEquals(first.createdAtNanos(), unit.id().createdAtNanos());
    }

    @Test
    void createdAtNanosIsCapturedAtConstructionNotAtFirstRead() throws Exception {
        long beforeConstruction = System.nanoTime();
        TestUnit unit = new TestUnit(0);
        long afterConstruction = System.nanoTime();

        Thread.sleep(20L);

        long beforeFirstRead = System.nanoTime();
        TaskId id = unit.id();
        long afterFirstRead = System.nanoTime();

        assertTrue(id.createdAtNanos() >= beforeConstruction,
                "timestamp must not precede construction");
        assertTrue(id.createdAtNanos() <= afterConstruction,
                "timestamp must fall inside the construction window");
        assertTrue(id.createdAtNanos() < beforeFirstRead,
                "timestamp must predate the first read, so it cannot be the read time");
        assertTrue(id.createdAtNanos() < afterFirstRead);
    }

    @Test
    void concurrentFirstReadsOfOneInstanceReturnASingleTaskId() throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(CONCURRENT_READERS);
        try {
            for (int round = 0; round < CONCURRENT_ROUNDS; round++) {
                final TestUnit unit = new TestUnit(round);
                final CountDownLatch ready = new CountDownLatch(CONCURRENT_READERS);
                final CountDownLatch start = new CountDownLatch(1);
                List<Future<TaskId>> futures = new ArrayList<>();
                for (int i = 0; i < CONCURRENT_READERS; i++) {
                    futures.add(pool.submit(() -> {
                        ready.countDown();
                        start.await();
                        return unit.id();
                    }));
                }

                assertTrue(ready.await(5, TimeUnit.SECONDS), "readers must reach the starting gate");
                start.countDown();

                TaskId first = futures.get(0).get(5, TimeUnit.SECONDS);
                assertNotNull(first);
                for (Future<TaskId> future : futures) {
                    assertSame(first, future.get(5, TimeUnit.SECONDS),
                            "all concurrent first reads must observe the same TaskId instance");
                }
                assertSame(first, unit.id());
            }
        } finally {
            pool.shutdownNow();
            assertTrue(pool.awaitTermination(5, TimeUnit.SECONDS));
        }
    }

    @Test
    void distinctUnitsReceiveDistinctTaskIdsAndUuids() {
        List<TestUnit> units = new ArrayList<>();
        for (int i = 0; i < 16; i++) {
            units.add(new TestUnit(i));
        }

        Set<UUID> uuids = new HashSet<>();
        TaskId previous = null;
        for (TestUnit unit : units) {
            TaskId id = unit.id();
            assertNotNull(id);
            assertTrue(uuids.add(id.uuid()), "every unit must get a fresh UUID");
            if (previous != null) {
                assertNotSame(previous, id);
            }
            previous = id;
        }
        assertEquals(units.size(), uuids.size());
    }

    /**
     * Reads the private {@code taskId} field without going through
     * {@link WorkUnit#id()}, so "was the id allocated yet?" can be observed.
     */
    private static TaskId rawTaskId(WorkUnit unit) throws ReflectiveOperationException {
        Field field = WorkUnit.class.getDeclaredField("taskId");
        field.setAccessible(true);
        return (TaskId) field.get(unit);
    }

    /** Minimal real work unit: no sampling, no world generation, one empty result list. */
    private final class TestUnit extends WorkUnit {
        private int doWorkCalls;

        TestUnit(int chunkX) {
            super(manager, null, new ChunkPos(chunkX, 0), null, 0);
        }

        @Override
        protected List<WorkResult> doWork() {
            doWorkCalls++;
            return List.of();
        }

        @Override
        public long flags() {
            return PreviewStorage.FLAG_HEIGHT;
        }
    }
}
