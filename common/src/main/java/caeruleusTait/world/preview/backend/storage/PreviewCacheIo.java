package caeruleusTait.world.preview.backend.storage;

import caeruleusTait.world.preview.WorldPreview;
import caeruleusTait.world.preview.util.AtomicFiles;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.locks.ReentrantLock;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

/** Pure disk I/O: queued work never retains a screen/cache-manager instance.
 * Metadata is bounded to pending/active work and currently clearing roots. */
final class PreviewCacheIo {
    static final int MAX_PENDING_WRITES = 4;
    private final int maxPending;
    private final Executor executor;
    private final Decoder decoder;
    private final ReentrantLock lock = new ReentrantLock();
    private final LinkedHashMap<Path, WriteJob> pending = new LinkedHashMap<>();
    private final Set<WriteJob> active = new HashSet<>();
    private final Map<Path, Integer> clearing = new HashMap<>();
    private boolean drainScheduled;
    private long generation;
    private long revision;

    static PreviewCacheIo background() {
        return new PreviewCacheIo(MAX_PENDING_WRITES, Executors.newSingleThreadExecutor(r -> {
            Thread thread = new Thread(r, "world-preview-cache-io");
            thread.setDaemon(true);
            thread.setPriority(Thread.MIN_PRIORITY);
            return thread;
        }));
    }

    PreviewCacheIo(int maxPending, Executor executor) {
        this(maxPending, executor, PreviewCacheIo::decode);
    }

    PreviewCacheIo(int maxPending, Executor executor, Decoder decoder) {
        if (maxPending < 1) throw new IllegalArgumentException("maxPending");
        this.maxPending = maxPending;
        this.executor = java.util.Objects.requireNonNull(executor);
        this.decoder = java.util.Objects.requireNonNull(decoder);
    }

    @FunctionalInterface
    interface Decoder {
        PreviewStorage decode(int yMin, int yMax, Path path) throws IOException;
    }

    private static Path normalized(Path path) {
        return path.toAbsolutePath().normalize();
    }

    /** Never waits for queue capacity, serialization or a publication lock.
     * Capacity is an object-count bound (four pending plus one async active),
     * not a claimed byte budget: storage has no constant-time size estimate. */
    boolean submit(PreviewStorage storage, Path target) {
        Path path = normalized(target);
        if (!lock.tryLock()) return false;
        try {
            if (isClearing(path) || (!pending.containsKey(path) && pending.size() >= maxPending)) return false;
            pending.put(path, new WriteJob(storage, path, generation));
            revision++;
            scheduleLocked();
            return true;
        } finally {
            lock.unlock();
        }
    }

    private void scheduleLocked() {
        if (drainScheduled || pending.isEmpty()) return;
        drainScheduled = true;
        try {
            // At most one drain is submitted/running, not one executor task per
            // storage. Replaced pending jobs immediately release their storage.
            executor.execute(this::drainOne);
        } catch (RuntimeException rejected) {
            drainScheduled = false;
            pending.clear();
            revision++;
            WorldPreview.LOGGER.warn("Preview cache writer unavailable; keeping storage dirty", rejected);
        }
    }

    private void drainOne() {
        WriteJob job;
        lock.lock();
        try {
            if (pending.isEmpty()) {
                drainScheduled = false;
                return;
            }
            var first = pending.entrySet().iterator();
            job = null;
            while (first.hasNext()) {
                WriteJob candidate = first.next().getValue();
                if (activeAt(candidate.path)) continue; // synchronous compatibility writer owns this path
                job = candidate;
                first.remove();
                break;
            }
            if (job == null) {
                drainScheduled = false; // writeNow's finally re-arms the drain
                return;
            }
            active.add(job);
        } finally {
            lock.unlock();
        }
        try {
            write(job);
        } catch (RuntimeException failed) {
            WorldPreview.LOGGER.error("Failed to write preview disk cache {}", job.path, failed);
        } finally {
            lock.lock();
            try {
                active.remove(job);
                drainScheduled = false;
                scheduleLocked();
            } finally {
                lock.unlock();
            }
        }
    }

    /** Existing synchronous API, sharing clear/read guards and unique temp files.
     * Production screen stores use submit(), never this blocking compatibility API. */
    void writeNow(PreviewStorage storage, Path target) {
        WriteJob job;
        lock.lock();
        try {
            Path path = normalized(target);
            if (busy(path)) return;
            job = new WriteJob(storage, path, generation);
            active.add(job);
            revision++;
        } finally {
            lock.unlock();
        }
        try {
            write(job);
        } finally {
            lock.lock();
            try {
                active.remove(job);
                scheduleLocked();
            } finally { lock.unlock(); }
        }
    }

    private void write(WriteJob job) {
        Path tmp = null;
        try {
            Path parent = job.path.getParent();
            Files.createDirectories(parent);
            tmp = Files.createTempFile(parent, "wp-" + job.path.getFileName() + "-", ".tmp");
            // Snapshot before the first byte. Concurrent storage writes must
            // remain dirty even when this particular publication succeeds.
            long snapshot = job.storage.writeCounter();
            try (var fos = Files.newOutputStream(tmp);
                 var bos = new BufferedOutputStream(fos);
                 var zip = new ZipOutputStream(bos);
                 var output = new DataOutputStream(new BufferedOutputStream(zip))) {
                zip.putNextEntry(new ZipEntry(PreviewStorageCacheManager.CACHE_ZIP_ENTRY));
                job.storage.writeBinary(output);
                output.flush();
                zip.closeEntry();
            }
            lock.lock();
            try {
                // clear() invalidates jobs under this same publication lock,
                // including an active writer that finishes after deletion.
                if (job.submittedGeneration != job.validGeneration || isClearing(job.path)) return;
                AtomicFiles.moveReplace(tmp, job.path);
                job.storage.markSaved(snapshot);
                WorldPreview.LOGGER.debug("Wrote preview disk cache {}", job.path);
            } finally {
                lock.unlock();
            }
        } catch (IOException failed) {
            WorldPreview.LOGGER.error("Failed to write preview disk cache {}", job.path, failed);
        } finally {
            if (tmp != null) {
                try { Files.deleteIfExists(tmp); }
                catch (IOException ignored) { /* best effort, also after clear */ }
            }
        }
    }

    /** A clear never waits for serialization. Old jobs cannot republish after
     * it returns, even when the directory did not exist when clear began. */
    void clear(Path directory) {
        if (directory == null) return;
        Path root = normalized(directory);
        lock.lock();
        try {
            generation++;
            revision++;
            clearing.merge(root, 1, Integer::sum);
            pending.entrySet().removeIf(entry -> entry.getKey().startsWith(root));
            for (WriteJob job : active) {
                if (job.path.startsWith(root)) job.validGeneration = generation;
            }
        } finally {
            lock.unlock();
        }
        try {
            if (!Files.exists(root)) return;
            try (var paths = Files.walk(root)) {
                paths.sorted(Comparator.reverseOrder()).filter(path -> !path.equals(root))
                        .map(Path::toFile).forEach(File::delete);
            } catch (IOException failed) {
                throw new RuntimeException("Failed to clear preview cache: " + root, failed);
            }
        } finally {
            lock.lock();
            try {
                clearing.computeIfPresent(root, (path, count) -> count == 1 ? null : count - 1);
                revision++;
            } finally {
                lock.unlock();
            }
        }
    }

    /** Safe miss while a newer write/clear is outstanding; never hand mutable
     * in-flight storage to another world. Ordinary disk decoding remains
     * synchronous. A revision recheck discards reads raced by submit/clear. */
    PreviewStorage read(int yMin, int yMax, Path target) {
        return read(yMin, yMax, target, null);
    }

    PreviewStorage read(int yMin, int yMax, PreviewStorageCacheManager.CacheTarget target) {
        return read(yMin, yMax, target.path(), target);
    }

    private PreviewStorage read(int yMin, int yMax, Path target, PreviewStorageCacheManager.CacheTarget binding) {
        Path path = normalized(target);
        long ticket;
        if (!lock.tryLock()) return new PreviewStorage(yMin, yMax, binding);
        try {
            if (busy(path)) return new PreviewStorage(yMin, yMax, binding);
            ticket = revision;
        } finally {
            lock.unlock();
        }
        if (!Files.exists(path)) return new PreviewStorage(yMin, yMax, binding);
        try {
            PreviewStorage decoded = binding == null ? decoder.decode(yMin, yMax, path)
                    : decode(yMin, yMax, path, binding);
            if (!lock.tryLock()) return new PreviewStorage(yMin, yMax, binding);
            try {
                return ticket == revision && !busy(path) ? decoded : new PreviewStorage(yMin, yMax, binding);
            } finally {
                lock.unlock();
            }
        } catch (IOException failed) {
            WorldPreview.LOGGER.warn("Ignoring corrupt or incompatible preview cache at {} (recompute): {}",
                    path, failed.toString());
            // A failed old read must not rename a newer file published during it.
            if (lock.tryLock()) {
                try {
                    if (ticket == revision && !busy(path)) {
                        Path corrupt = path.resolveSibling(path.getFileName() + ".corrupt");
                        try { Files.move(path, corrupt, StandardCopyOption.REPLACE_EXISTING); }
                        catch (IOException ignored) { /* another miss is safe */ }
                    }
                } finally {
                    lock.unlock();
                }
            }
            return new PreviewStorage(yMin, yMax, binding);
        }
    }

    private static PreviewStorage decode(int yMin, int yMax, Path path) throws IOException {
        return decode(yMin, yMax, path, null);
    }

    private static PreviewStorage decode(int yMin, int yMax, Path path,
                                         PreviewStorageCacheManager.CacheTarget binding) throws IOException {
        try (var input = new BufferedInputStream(Files.newInputStream(path));
             var zip = new ZipInputStream(input)) {
            ZipEntry entry;
            while ((entry = zip.getNextEntry()) != null) {
                if (PreviewStorageCacheManager.CACHE_ZIP_ENTRY.equals(entry.getName())) {
                    try (var data = new DataInputStream(new BufferedInputStream(zip))) {
                        PreviewStorage storage = PreviewStorage.readBinary(data, yMin, yMax, binding);
                        // Check the same buffered stream: closeEntry alone can hide
                        // trailing records covered by a valid CRC.
                        if (data.read() != -1) throw new IOException("Unexpected data after preview cache payload");
                        zip.closeEntry();
                        return storage;
                    }
                }
            }
            throw new IOException("Missing zip entry '" + PreviewStorageCacheManager.CACHE_ZIP_ENTRY + "'");
        }
    }

    /** Nonblocking diagnostic/test seam; does not retain completed path metadata. */
    boolean isIdle() {
        if (!lock.tryLock()) return false;
        try { return !drainScheduled && pending.isEmpty() && active.isEmpty() && clearing.isEmpty(); }
        finally { lock.unlock(); }
    }

    private boolean busy(Path path) {
        return isClearing(path) || pending.containsKey(path) || activeAt(path);
    }

    private boolean activeAt(Path path) {
        for (WriteJob job : active) if (job.path.equals(path)) return true;
        return false;
    }

    private boolean isClearing(Path path) {
        for (Path root : clearing.keySet()) if (path.startsWith(root)) return true;
        return false;
    }

    private static final class WriteJob {
        final PreviewStorage storage;
        final Path path;
        final long submittedGeneration;
        long validGeneration;
        WriteJob(PreviewStorage storage, Path path, long generation) {
            this.storage = java.util.Objects.requireNonNull(storage);
            this.path = path;
            submittedGeneration = validGeneration = generation;
        }
    }
}
