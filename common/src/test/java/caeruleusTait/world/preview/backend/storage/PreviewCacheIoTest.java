package caeruleusTait.world.preview.backend.storage;

import caeruleusTait.world.preview.testing.TestBootstrap;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/** Queue/clear regression fixtures write only under their JUnit temporary root. */
class PreviewCacheIoTest {
    @TempDir Path directory;

    @BeforeEach void initialize() throws Exception {
        TestBootstrap.installWorldPreview();
    }

    @Test void normalizedPendingPathsCoalesceAndOnlyLatestStorageIsSaved() {
        ManualExecutor tasks = new ManualExecutor();
        PreviewCacheIo io = new PreviewCacheIo(2, tasks);
        Path path = directory.resolve("cache.zip");
        PreviewStorage old = storage(11), latest = storage(22), second = storage(33);
        assertTrue(io.submit(old, path));
        assertTrue(io.submit(latest, directory.resolve("unused/../cache.zip")));
        assertTrue(io.submit(second, directory.resolve("second.zip")));
        assertEquals(1, tasks.size(), "executor receives one drain, not one closure per storage");
        tasks.runAll();
        assertEquals(22, value(io.read(0, 0, path)));
        assertEquals(33, value(io.read(0, 0, directory.resolve("second.zip"))));
        assertTrue(old.isDirtySinceSaved(), "replaced pending storage was never published");
        assertFalse(latest.isDirtySinceSaved());
        assertFalse(second.isDirtySinceSaved());
        assertEquals(0, tasks.size());
        assertNoTemps();
    }

    @Test void fullQueueReturnsImmediatelyWithoutCallerSerializationAndStillAllowsReplacement() {
        ManualExecutor tasks = new ManualExecutor();
        PreviewCacheIo io = new PreviewCacheIo(2, tasks);
        AtomicInteger writes = new AtomicInteger();
        PreviewStorage rejected = new PreviewStorage(0, 0) {
            @Override public void writeBinary(DataOutputStream output) {
                writes.incrementAndGet();
                throw new AssertionError("a rejected submission must never serialize");
            }
        };
        rejected.notifyWrite();
        assertTrue(io.submit(storage(1), directory.resolve("a.zip")));
        assertTrue(io.submit(storage(2), directory.resolve("b.zip")));
        assertFalse(io.submit(rejected, directory.resolve("c.zip")));
        assertTrue(io.submit(storage(4), directory.resolve("a.zip")), "coalescing does not need another slot");
        assertEquals(1, tasks.size());
        tasks.runAll();
        assertEquals(0, writes.get());
        assertTrue(rejected.isDirtySinceSaved());
        assertFalse(Files.exists(directory.resolve("c.zip")));
        assertEquals(4, value(io.read(0, 0, directory.resolve("a.zip"))));
    }

    @Test void pendingReadIsAnIndependentSafeMissRatherThanOldDiskOrQueuedStorage() {
        ManualExecutor tasks = new ManualExecutor();
        PreviewCacheIo io = new PreviewCacheIo(2, tasks);
        Path path = directory.resolve("cache.zip");
        io.writeNow(storage(11), path);
        PreviewStorage queued = storage(22);
        assertTrue(io.submit(queued, path));
        PreviewStorage miss = io.read(0, 0, path);
        assertEquals(Short.MIN_VALUE, value(miss), "old disk payload must not be returned while newer data is pending");
        assertNotSame(queued, miss);
        miss.section4(0, 0, 0, PreviewStorage.FLAG_BIOME).set(0, 0, (short) 99);
        assertEquals(22, value(queued), "a new world cannot mutate storage still owned by the writer");
        tasks.runAll();
        PreviewStorage loaded = io.read(0, 0, path);
        assertEquals(22, value(loaded));
        assertNotSame(queued, loaded);
        loaded.section4(0, 0, 0, PreviewStorage.FLAG_BIOME).set(0, 0, (short) 88);
        assertEquals(22, value(io.read(0, 0, path)), "disk hits are independent decoded objects too");
    }

    @Test void clearInvalidatesPendingWithoutTouchingAnUnrelatedRootAndCanBeFollowedByANewWrite() {
        ManualExecutor tasks = new ManualExecutor();
        PreviewCacheIo io = new PreviewCacheIo(4, tasks);
        Path root = directory.resolve("cleared"), other = directory.resolve("other/cache.zip");
        PreviewStorage canceled = storage(1), kept = storage(2), replacement = storage(3);
        assertTrue(io.submit(canceled, root.resolve("cache.zip")));
        assertTrue(io.submit(kept, other));
        io.clear(root); // directory is not created yet: invalidation must still run
        assertTrue(io.submit(replacement, root.resolve("new.zip")));
        tasks.runAll();
        assertFalse(Files.exists(root.resolve("cache.zip")), "a queued write must not resurrect the cleared file");
        assertTrue(canceled.isDirtySinceSaved());
        assertFalse(kept.isDirtySinceSaved());
        assertFalse(replacement.isDirtySinceSaved());
        assertEquals(2, value(io.read(0, 0, other)));
        assertEquals(3, value(io.read(0, 0, root.resolve("new.zip"))));
        assertNoTemps();
    }

    @Test void activeWriteCannotPublishAfterClearAndReadDoesNotWaitForIt() throws Exception {
        var pool = Executors.newSingleThreadExecutor();
        try {
            PreviewCacheIo io = new PreviewCacheIo(2, pool);
            Path root = directory.resolve("cache"), path = root.resolve("one.zip");
            io.writeNow(storage(10), path);
            BlockingStorage active = new BlockingStorage();
            assertTrue(io.submit(active, path));
            assertTrue(active.entered.await(5, TimeUnit.SECONDS));
            PreviewStorage replacement = storage(30);
            try {
                // Both calls finish while serialization is deliberately blocked.
                assertEquals(Short.MIN_VALUE, value(io.read(0, 0, path)));
                io.clear(root);
                assertFalse(Files.exists(path));
                assertTrue(active.isDirtySinceSaved());
                assertTrue(io.submit(replacement, root.resolve("new.zip")));
            } finally {
                active.release.countDown();
            }
            awaitSaved(pool, replacement);
            pool.shutdown();
            assertTrue(pool.awaitTermination(10, TimeUnit.SECONDS));
            assertEquals(30, value(io.read(0, 0, root.resolve("new.zip"))));
            assertFalse(Files.exists(path), "an invalidated active write must never republish");
            assertTrue(active.isDirtySinceSaved());
            assertNoTemps();
        } finally {
            shutdownBounded(pool);
        }
    }

    @Test void clearingOneRootDoesNotInvalidateAnActiveWriterUnderAnotherRoot() throws Exception {
        var pool = Executors.newSingleThreadExecutor();
        PreviewCacheIo io = new PreviewCacheIo(2, pool);
        Path clearedRoot = directory.resolve("cleared-active-neighbor");
        Path clearedPath = clearedRoot.resolve("old.zip");
        Path activePath = directory.resolve("kept-active/cache.zip");
        BlockingStorage kept = new BlockingStorage();
        kept.section4(0, 0, 0, PreviewStorage.FLAG_BIOME).set(0, 0, (short) 41);
        try {
            io.writeNow(storage(7), clearedPath);
            assertTrue(io.submit(kept, activePath));
            assertTrue(kept.entered.await(5, TimeUnit.SECONDS));

            io.clear(clearedRoot);

            assertFalse(Files.exists(clearedPath));
            assertTrue(kept.isDirtySinceSaved(), "the unrelated writer is still serializing");
            kept.release.countDown();
            awaitSaved(pool, kept);
            assertFalse(kept.isDirtySinceSaved(), "clear must not invalidate another root's active generation");
            assertEquals(41, value(io.read(0, 0, activePath)));
            assertTrue(io.isIdle());
            assertNoTemps();
        } finally {
            kept.release.countDown();
            shutdownBounded(pool);
        }
    }

    @Test void activeSerializationAllowsOnlyBoundedPendingAndSamePathLatestWins() throws Exception {
        var pool = Executors.newSingleThreadExecutor();
        try {
            PreviewCacheIo io = new PreviewCacheIo(2, pool);
            Path path = directory.resolve("active.zip");
            BlockingStorage active = new BlockingStorage();
            assertTrue(io.submit(active, path));
            assertTrue(active.entered.await(5, TimeUnit.SECONDS));
            PreviewStorage discarded = storage(20), latest = storage(30), other = storage(40), rejected = storage(50);
            try {
                assertTrue(io.submit(discarded, path));
                assertTrue(io.submit(latest, path));
                assertTrue(io.submit(other, directory.resolve("other.zip")));
                assertFalse(io.submit(rejected, directory.resolve("overflow.zip")));
            } finally { active.release.countDown(); }
            // Barrier is queued behind the first drain; it need not wait for
            // subsequent drains. A recording storage signals the final publish
            // through the manual executor coverage above; here drain until idle
            // by waiting for storage serialization and then a pool barrier.
            awaitSaved(pool, latest, other);
            assertEquals(30, value(io.read(0, 0, path)));
            assertTrue(discarded.isDirtySinceSaved());
            assertTrue(rejected.isDirtySinceSaved());
            assertFalse(Files.exists(directory.resolve("overflow.zip")));
            assertNoTemps();
        } finally {
            shutdownBounded(pool);
        }
    }

    @Test void synchronousActivePathLetsOtherAsyncPathsDrainAndRestartsItsPendingWrite() throws Exception {
        ManualExecutor tasks = new ManualExecutor();
        PreviewCacheIo io = new PreviewCacheIo(2, tasks);
        Path path = directory.resolve("sync.zip"), otherPath = directory.resolve("async.zip");
        BlockingStorage synchronous = new BlockingStorage();
        PreviewStorage samePath = storage(21), other = storage(31);
        var caller = Executors.newSingleThreadExecutor();
        try {
            var writing = caller.submit(() -> io.writeNow(synchronous, path));
            assertTrue(synchronous.entered.await(5, TimeUnit.SECONDS));
            assertTrue(io.submit(samePath, path));
            assertTrue(io.submit(other, otherPath));
            assertEquals(1, tasks.size());

            // Skip the first pending path because writeNow owns it, publish q,
            // then leave p pending without spinning/scheduling unbounded drains.
            tasks.runAll();
            assertEquals(0, tasks.size());
            assertFalse(Files.exists(path));
            assertTrue(samePath.isDirtySinceSaved());
            assertFalse(other.isDirtySinceSaved());
            assertEquals(31, value(io.read(0, 0, otherPath)));
            assertFalse(io.isIdle());

            synchronous.release.countDown();
            writing.get(5, TimeUnit.SECONDS); // writeNow finally must re-arm p
            assertFalse(synchronous.isDirtySinceSaved());
            assertEquals(1, tasks.size(), "sync completion must restart the blocked same-path write");
            tasks.runAll();
            assertFalse(samePath.isDirtySinceSaved());
            assertEquals(21, value(io.read(0, 0, path)), "queued p must replace the older sync publication");
            assertTrue(io.isIdle());
            assertNoTemps();
        } finally {
            synchronous.release.countDown();
            shutdownBounded(caller);
            tasks.runAll();
        }
    }

    @Test void diskReadRacedBySubmitOrClearDiscardsDecodedStorage() {
        for (boolean clear : new boolean[]{false, true}) {
            ManualExecutor tasks = new ManualExecutor();
            PreviewCacheIo[] reference = new PreviewCacheIo[1];
            Path path = directory.resolve(clear ? "read-clear/cache.zip" : "read-submit/cache.zip");
            PreviewStorage decoded = storage(10);
            PreviewCacheIo io = new PreviewCacheIo(2, tasks, (min, max, file) -> {
                if (clear) reference[0].clear(file.getParent());
                else assertTrue(reference[0].submit(storage(20), file));
                return decoded;
            });
            reference[0] = io;
            io.writeNow(storage(1), path);
            PreviewStorage actual = io.read(0, 0, path);
            assertNotSame(decoded, actual);
            assertEquals(Short.MIN_VALUE, value(actual), "a raced read must become a safe miss");
            tasks.runAll();
        }
    }

    @Test void completedPublicationDuringDecodeStillInvalidatesTheReadRevision() {
        ManualExecutor tasks = new ManualExecutor();
        PreviewCacheIo[] reference = new PreviewCacheIo[1];
        Path path = directory.resolve("read-completed-publication.zip");
        PreviewStorage decoded = storage(10), newer = storage(20);
        AtomicInteger decodes = new AtomicInteger();
        PreviewCacheIo io = new PreviewCacheIo(2, tasks, (min, max, file) -> {
            decodes.incrementAndGet();
            assertTrue(reference[0].submit(newer, file));
            tasks.runAll();
            assertFalse(newer.isDirtySinceSaved());
            assertTrue(reference[0].isIdle(), "pending and active guards must both be clear before decode returns");
            return decoded;
        });
        reference[0] = io;
        io.writeNow(storage(1), path);

        PreviewStorage result = io.read(0, 0, path);

        assertEquals(1, decodes.get());
        assertNotSame(decoded, result);
        assertEquals(Short.MIN_VALUE, value(result), "revision alone must reject a stale decode after the writer is idle");
        PreviewCacheIo independentReader = new PreviewCacheIo(2, tasks);
        assertEquals(20, value(independentReader.read(0, 0, path)));
        assertNoTemps();
    }

    @Test void failedOldReadCannotRenameANewerPublicationAsCorrupt() throws Exception {
        ManualExecutor tasks = new ManualExecutor();
        PreviewCacheIo[] reference = new PreviewCacheIo[1];
        Path path = directory.resolve("read-replace.zip");
        PreviewCacheIo io = new PreviewCacheIo(2, tasks, (min, max, file) -> {
            reference[0].writeNow(storage(20), file);
            throw new IOException("old read failed after a newer file was published");
        });
        reference[0] = io;
        io.writeNow(storage(1), path);
        assertEquals(Short.MIN_VALUE, value(io.read(0, 0, path)));
        assertTrue(Files.exists(path), "a failed old read cannot quarantine the new file");
        assertFalse(Files.exists(path.resolveSibling(path.getFileName() + ".corrupt")));
        PreviewCacheIo independentReader = new PreviewCacheIo(2, tasks);
        assertEquals(20, value(independentReader.read(0, 0, path)));
    }

    @Test void validZipCrcDoesNotMakeAnUnconsumedPayloadValid() throws Exception {
        Path path = directory.resolve("valid-crc-trailing-payload.zip");
        try (var zip = new java.util.zip.ZipOutputStream(Files.newOutputStream(path))) {
            zip.putNextEntry(new java.util.zip.ZipEntry(PreviewStorageCacheManager.CACHE_ZIP_ENTRY));
            var output = new DataOutputStream(zip);
            storage(23).writeBinary(output);
            output.writeByte(42);
            zip.closeEntry();
        }
        // The writer generated a sound ZIP, including the CRC of the extra data.
        try (var zip = new java.util.zip.ZipInputStream(Files.newInputStream(path))) {
            assertEquals(PreviewStorageCacheManager.CACHE_ZIP_ENTRY, zip.getNextEntry().getName());
            zip.closeEntry();
        }
        var io = new PreviewCacheIo(2, new ManualExecutor());
        assertEquals(Short.MIN_VALUE, value(io.read(0, 0, path)));
        assertFalse(Files.exists(path));
        assertTrue(Files.isRegularFile(path.resolveSibling(path.getFileName() + ".corrupt")));
    }

    @Test void failedOrRejectedWritesStayDirtyAndDoNotReplacePreviousPayload() throws Exception {
        ManualExecutor tasks = new ManualExecutor();
        PreviewCacheIo io = new PreviewCacheIo(2, tasks);
        Path path = directory.resolve("failure.zip");
        io.writeNow(storage(7), path);
        PreviewStorage failed = new PreviewStorage(0, 0) {
            @Override public void writeBinary(DataOutputStream output) throws IOException {
                output.writeInt(17);
                throw new IOException("synthetic cache failure");
            }
        };
        failed.notifyWrite();
        assertTrue(io.submit(failed, path));
        tasks.runAll();
        assertTrue(failed.isDirtySinceSaved());
        assertEquals(7, value(io.read(0, 0, path)));
        PreviewCacheIo unavailable = new PreviewCacheIo(2, task -> { throw new java.util.concurrent.RejectedExecutionException(); });
        PreviewStorage rejected = storage(8);
        unavailable.submit(rejected, directory.resolve("rejected.zip"));
        assertTrue(rejected.isDirtySinceSaved());
        assertFalse(Files.exists(directory.resolve("rejected.zip")));
        assertNoTemps();
    }

    @Test void moveFailureAfterCompleteSerializationKeepsDirtyAndDeletesTheTempFile() throws Exception {
        ManualExecutor tasks = new ManualExecutor();
        PreviewCacheIo io = new PreviewCacheIo(2, tasks);
        Path target = directory.resolve("nonempty-target.zip");
        Files.createDirectories(target);
        Path marker = target.resolve("keep.bin");
        byte[] existing = {7, 3, 1};
        Files.write(marker, existing);
        AtomicInteger serialized = new AtomicInteger();
        PreviewStorage failed = new PreviewStorage(0, 0) {
            @Override public void writeBinary(DataOutputStream output) throws IOException {
                super.writeBinary(output);
                serialized.incrementAndGet();
            }
        };
        failed.notifyWrite();

        assertTrue(io.submit(failed, target));
        tasks.runAll();

        assertEquals(1, serialized.get(), "the failure must occur after the complete payload, not during serialization");
        assertTrue(failed.isDirtySinceSaved(), "a failed move must not call markSaved");
        assertTrue(Files.isDirectory(target), "the nonempty destination must survive failed publication");
        assertArrayEquals(existing, Files.readAllBytes(marker));
        assertTrue(io.isIdle());
        assertNoTemps();
    }

    @Test void writesAfterSerializationSnapshotRemainDirtyEvenWhenPublicationSucceeds() {
        ManualExecutor tasks = new ManualExecutor();
        PreviewCacheIo io = new PreviewCacheIo(2, tasks);
        PreviewStorage changing = new PreviewStorage(0, 0) {
            @Override public void writeBinary(DataOutputStream output) throws IOException {
                super.writeBinary(output);
                notifyWrite();
            }
        };
        changing.notifyWrite();
        Path path = directory.resolve("changing.zip");
        assertTrue(io.submit(changing, path));
        tasks.runAll();
        assertTrue(Files.exists(path));
        assertEquals(2, changing.writeCounter());
        assertTrue(changing.isDirtySinceSaved(), "only the serialization-start counter is saved");
        assertTrue(io.isIdle());
    }

    @Test void contendedMetadataLockDoesNotBlockRenderSideSubmitOrRead() throws Exception {
        ManualExecutor tasks = new ManualExecutor();
        PreviewCacheIo io = new PreviewCacheIo(2, tasks);
        var field = PreviewCacheIo.class.getDeclaredField("lock");
        field.setAccessible(true);
        var lock = (java.util.concurrent.locks.ReentrantLock) field.get(io);
        var caller = Executors.newSingleThreadExecutor();
        lock.lock();
        try {
            var result = caller.submit(() -> {
                assertFalse(io.submit(storage(1), directory.resolve("contended.zip")));
                assertEquals(Short.MIN_VALUE, value(io.read(0, 0, directory.resolve("contended.zip"))));
            });
            result.get(5, TimeUnit.SECONDS); // completes while the lock remains held
        } finally {
            // If submit/read regresses to lock(), the timed get must fail rather
            // than executor.close() waiting forever for this still-owned lock.
            lock.unlock();
            shutdownBounded(caller);
        }
        assertEquals(0, tasks.size());
    }

    @Test void completedDistinctPathsDoNotLeaveRetainedQueueOrPathMetadata() throws Exception {
        ManualExecutor tasks = new ManualExecutor();
        PreviewCacheIo io = new PreviewCacheIo(2, tasks);
        for (int index = 0; index < 24; index++) {
            assertTrue(io.submit(storage(index), directory.resolve("history-" + index + ".zip")));
            tasks.runAll();
            assertTrue(io.isIdle());
        }
        for (var field : PreviewCacheIo.class.getDeclaredFields()) {
            field.setAccessible(true);
            Object value = field.get(io);
            if (value instanceof java.util.Map<?, ?> map) assertTrue(map.isEmpty(), field.getName());
            if (value instanceof java.util.Set<?> set) assertTrue(set.isEmpty(), field.getName());
        }
    }

    @Test void productionAsyncEntryDoesNotCallOrCaptureManagerWriteOverride() throws Exception {
        CountDownLatch serialized = new CountDownLatch(1);
        AtomicBoolean override = new AtomicBoolean();
        PreviewStorage storage = new PreviewStorage(0, 0) {
            @Override public void writeBinary(DataOutputStream out) throws IOException {
                super.writeBinary(out);
                serialized.countDown();
            }
        };
        storage.notifyWrite();
        PreviewStorageCacheManager manager = new PreviewStorageCacheManager() {
            @Override public PreviewStorage loadPreviewStorage(long seed, int min, int max) { throw new UnsupportedOperationException(); }
            @Override public void storePreviewStorage(long seed, PreviewStorage value) { throw new UnsupportedOperationException(); }
            @Override public Path cacheDir() { return directory; }
            @Override public void writeCacheFile(PreviewStorage value, Path path) {
                override.set(true);
                throw new AssertionError("the queued job must not retain/use the screen manager");
            }
        };
        PreviewStorageCacheManager.writeCacheAsync(manager, storage, directory.resolve("manager.zip"));
        assertTrue(serialized.await(5, TimeUnit.SECONDS));
        // Invalidate any just-finishing publication before JUnit removes this temp root.
        manager.clearCache();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!PreviewStorageCacheManager.CACHE_IO.isIdle()) {
            assertTrue(System.nanoTime() < deadline, "shared writer did not release its temporary path");
            Thread.yield();
        }
        assertFalse(override.get());
        assertNoTemps();
    }

    private static void shutdownBounded(java.util.concurrent.ExecutorService pool) throws InterruptedException {
        pool.shutdown();
        try {
            if (!pool.awaitTermination(5, TimeUnit.SECONDS)) {
                pool.shutdownNow();
                assertTrue(pool.awaitTermination(5, TimeUnit.SECONDS), "test worker did not terminate after shutdownNow");
            }
        } catch (InterruptedException interrupted) {
            pool.shutdownNow();
            Thread.currentThread().interrupt();
            throw interrupted;
        }
    }

    private static void awaitSaved(java.util.concurrent.ExecutorService pool, PreviewStorage... storages) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (true) {
            pool.submit(() -> {}).get(5, TimeUnit.SECONDS);
            boolean saved = true;
            for (PreviewStorage storage : storages) saved &= !storage.isDirtySinceSaved();
            if (saved) {
                // markSaved happens just before the writer releases its active
                // token; a final barrier also waits for that cleanup.
                pool.submit(() -> {}).get(5, TimeUnit.SECONDS);
                return;
            }
            assertTrue(System.nanoTime() < deadline, "cache writer did not drain");
            Thread.yield();
        }
    }

    private static PreviewStorage storage(int value) {
        PreviewStorage storage = new PreviewStorage(0, 0);
        storage.section4(0, 0, 0, PreviewStorage.FLAG_BIOME).set(0, 0, (short) value);
        storage.notifyWrite();
        return storage;
    }

    private static short value(PreviewStorage storage) {
        return storage.getRawData4(0, 0, 0, PreviewStorage.FLAG_BIOME);
    }

    private void assertNoTemps() {
        try (var paths = Files.walk(directory)) {
            assertTrue(paths.noneMatch(path -> path.getFileName().toString().endsWith(".tmp")), "temporary files must be cleaned up");
        } catch (IOException failed) { throw new AssertionError(failed); }
    }

    private static final class BlockingStorage extends PreviewStorage {
        final CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
        BlockingStorage() { super(0, 0); notifyWrite(); }
        @Override public void writeBinary(DataOutputStream output) throws IOException {
            entered.countDown();
            try {
                if (!release.await(5, TimeUnit.SECONDS)) throw new IOException("writer release timed out");
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IOException(interrupted);
            }
            super.writeBinary(output);
        }
    }

    private static final class ManualExecutor implements Executor {
        private final ArrayDeque<Runnable> tasks = new ArrayDeque<>();
        @Override public void execute(Runnable task) { tasks.addLast(task); }
        int size() { return tasks.size(); }
        void runAll() { while (!tasks.isEmpty()) tasks.removeFirst().run(); }
    }
}
