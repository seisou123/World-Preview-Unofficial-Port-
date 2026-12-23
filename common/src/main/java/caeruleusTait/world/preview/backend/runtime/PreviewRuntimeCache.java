// Modified from original World Preview (https://modrinth.com/mod/world-preview).
// See CHANGES.md for details.
package caeruleusTait.world.preview.backend.runtime;

import caeruleusTait.world.preview.backend.PreviewSetupProgress;
import caeruleusTait.world.preview.backend.worker.SampleUtils;
import com.mojang.datafixers.DataFixer;
import net.minecraft.commands.Commands;
import net.minecraft.core.LayeredRegistryAccess;
import net.minecraft.server.ReloadableServerResources;
import net.minecraft.server.RegistryLayer;
import net.minecraft.server.WorldLoader;
import net.minecraft.server.packs.repository.PackRepository;
import net.minecraft.server.packs.repository.ServerPacksSource;
import net.minecraft.server.packs.resources.CloseableResourceManager;
import net.minecraft.server.packs.resources.MultiPackResourceManager;
import net.minecraft.server.packs.PackResources;
import net.minecraft.server.packs.PackType;
import net.minecraft.server.packs.repository.Pack;
import net.minecraft.FileUtil;
import net.minecraft.Util;
import net.minecraft.world.flag.FeatureFlags;
import net.minecraft.world.level.WorldDataConfiguration;
import net.minecraft.world.level.storage.LevelResource;
import net.minecraft.world.level.storage.LevelStorageSource;
import net.minecraft.world.level.validation.DirectoryValidator;
import net.minecraft.world.level.validation.PathAllowList;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.LinkOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static caeruleusTait.world.preview.WorldPreview.LOGGER;

/**
 * Reuses the expensive half of the dummy preview runtime across setups.
 *
 * <p>Every preview setup used to build the whole dummy server stack from
 * scratch: copy the selected world datapacks into a fresh temp world, open a
 * pack repository for them, create a resource manager and run the full server
 * resource reload (recipes, loot tables, tags, functions).  That reload is the
 * multi-second part of opening the map, and none of it depends on the seed,
 * the dimension or any other per-view input — it only depends on the datapack
 * contents, the selected pack configuration and the enabled feature flags.</p>
 *
 * <p>This cache keeps one built runtime (temp world, level storage, pack
 * repository, resource manager, loaded server resources) keyed by a
 * fingerprint of exactly those inputs.  A setup with an unchanged fingerprint
 * reuses it and skips the copy and the reload; only the dummy server, the
 * levels and the seed-dependent samplers are still rebuilt.  A changed
 * fingerprint tears the old runtime down and builds a new one.  Ownership
 * stays here, so a {@link SampleUtils} that borrows an entry must not close
 * its resource manager or level storage.</p>
 *
 * <p>The cache is process-wide and single-entry on purpose: the last-used
 * datapack set is the one a user reopens, and keeping more than one copy would
 * pin several full reload results in memory.</p>
 */
public final class PreviewRuntimeCache {

    /** One built dummy runtime. A private candidate or the cache owns its initial reference. */
    public static final class Entry implements AutoCloseable {
        private final String fingerprint;
        private final Path tempDir;
        private final LevelStorageSource.LevelStorageAccess levelStorageAccess;
        private final PackRepository packRepository;
        private final CloseableResourceManager resourceManager;
        private final ReloadableServerResources serverResources;
        private final Runnable disposal;
        private int references = 1; // candidate/cache owner plus sampler borrowers
        private boolean retired;

        private Entry(
                String fingerprint,
                Path tempDir,
                LevelStorageSource.LevelStorageAccess levelStorageAccess,
                PackRepository packRepository,
                CloseableResourceManager resourceManager,
                ReloadableServerResources serverResources
        ) {
            this.fingerprint = fingerprint;
            this.tempDir = tempDir;
            this.levelStorageAccess = levelStorageAccess;
            this.packRepository = packRepository;
            this.resourceManager = resourceManager;
            this.serverResources = serverResources;
            this.disposal = () -> disposeBuild(tempDir, levelStorageAccess, resourceManager);
        }

        // Headless lifecycle seam: no Minecraft instance or temp-world I/O.
        Entry(String fingerprint, Runnable disposal) {
            this.fingerprint = fingerprint;
            this.tempDir = null;
            this.levelStorageAccess = null;
            this.packRepository = null;
            this.resourceManager = null;
            this.serverResources = null;
            this.disposal = disposal;
        }

        synchronized Entry retain() {
            if (references == 0) throw new IllegalStateException("Preview runtime is closed");
            references++;
            return this;
        }

        public void release() {
            if (dropReference()) disposal.run();
        }

        private synchronized boolean dropReference() {
            if (references == 0) throw new IllegalStateException("Preview runtime already released");
            return --references == 0;
        }

        public Path tempDir() {
            return tempDir;
        }

        public LevelStorageSource.LevelStorageAccess levelStorageAccess() {
            return levelStorageAccess;
        }

        public PackRepository packRepository() {
            return packRepository;
        }

        public CloseableResourceManager resourceManager() {
            return resourceManager;
        }

        public ReloadableServerResources serverResources() {
            return serverResources;
        }

        /** Selected pack ids, for the log line. */
        String describePacks() {
            return packRepository == null ? "" : String.join(",", packRepository.getSelectedIds());
        }

        @Override
        public void close() {
            synchronized (this) { if (retired) return; retired = true; }
            release();
        }

    }

    private static final ExecutorService RETIREMENT = Executors.newSingleThreadExecutor(work -> {
        Thread thread = new Thread(work, "world-preview-runtime-retirement");
        thread.setDaemon(true);
        return thread;
    });
    private static final PreviewRuntimeCache INSTANCE = new PreviewRuntimeCache(RETIREMENT);

    static {
        try {
            Runtime.getRuntime().addShutdownHook(new Thread(() -> {
                try { INSTANCE.invalidate(); }
                finally {
                    RETIREMENT.shutdown();
                    try { RETIREMENT.awaitTermination(5, TimeUnit.SECONDS); }
                    catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                }
            }, "world-preview-runtime-cache-cleanup"));
        } catch (IllegalStateException ignored) {
            // Already shutting down.
        }
    }

    public static PreviewRuntimeCache get() { return INSTANCE; }

    // No builds or disposal in this critical section: acceptance runs on EDT.
    private final Object stateLock = new Object();
    private final Object legacyBuildLock = new Object();
    private final Executor retirement;
    private Entry current;

    PreviewRuntimeCache(Executor retirement) { this.retirement = retirement; }

    /** Standalone callers keep immediate publication and legacy build serialization. */
    public Entry acquire(String fingerprint, EntryBuilder builder) throws IOException {
        return acquireImmediate(fingerprint, builder, false);
    }

    public Entry acquireBorrowed(String fingerprint, EntryBuilder builder) throws IOException {
        return acquireImmediate(fingerprint, builder, true);
    }

    private Entry acquireImmediate(String fingerprint, EntryBuilder builder, boolean borrowed) throws IOException {
        synchronized (legacyBuildLock) {
            Entry hit = cached(fingerprint, borrowed);
            if (hit != null) return hit;
            Entry fresh = buildEntry(fingerprint, builder);
            Entry result;
            Entry retired;
            synchronized (stateLock) {
                if (matches(current, fingerprint)) {
                    result = current;
                    retired = fresh;
                } else {
                    retired = current;
                    current = result = fresh;
                }
                if (borrowed) result.retain();
            }
            if (retired != null) retireLater(retired::close);
            return result;
        }
    }

    private static Entry buildEntry(String fingerprint, EntryBuilder builder) throws IOException {
        long start = System.nanoTime();
        Entry fresh = builder.build(fingerprint);
        LOGGER.info("[WP-Cache] built preview runtime in {} ms ({}), packs: {}",
                (System.nanoTime() - start) / 1_000_000L, shortFingerprint(fingerprint), fresh.describePacks());
        return fresh;
    }

    private @Nullable Entry cached(String fingerprint, boolean borrowed) {
        synchronized (stateLock) {
            return matches(current, fingerprint) ? (borrowed ? current.retain() : current) : null;
        }
    }

    private static boolean matches(@Nullable Entry entry, String fingerprint) {
        return entry != null && entry.fingerprint.equals(fingerprint);
    }

    public boolean isCached(String fingerprint) { return cached(fingerprint, false) != null; }

    public void invalidate() {
        Entry retired;
        synchronized (stateLock) { retired = current; current = null; }
        if (retired != null) retired.close();
    }

    /** Last-reference I/O is asynchronous, even if the sampler is closed on EDT. */
    public void releaseBorrowed(Entry entry) {
        if (entry.dropReference()) retireLater(entry.disposal);
    }

    private void retireLater(Runnable disposal) {
        try { retirement.execute(disposal); }
        catch (java.util.concurrent.RejectedExecutionException shuttingDown) {
            Thread fallback = new Thread(disposal, "world-preview-runtime-retirement-fallback");
            fallback.setDaemon(true);
            fallback.start();
        }
    }

    public Setup beginSetup() { return new Setup(); }

    /** One UI setup owns a private miss. The sampler takes a separate borrow. */
    public final class Setup implements AutoCloseable {
        private Entry candidate;
        private boolean started;
        private boolean finished;

        private Setup() {}

        public Entry borrow(String fingerprint, EntryBuilder builder, boolean cacheEnabled) throws IOException {
            synchronized (this) {
                if (finished || started) throw new IllegalStateException("Preview runtime setup already used");
                started = true;
                Entry hit = cacheEnabled ? cached(fingerprint, true) : null;
                if (hit != null) return hit;
            }
            Entry fresh = buildEntry(fingerprint, builder);
            synchronized (this) {
                if (!finished) {
                    if (cacheEnabled) candidate = fresh;
                    Entry borrower = fresh.retain();
                    if (!cacheEnabled) retireLater(fresh::close);
                    return borrower;
                }
            }
            retireLater(fresh::close);
            throw new java.util.concurrent.CancellationException("Preview runtime setup closed during build");
        }

        /** Called only under the winning revision/close gate. No file I/O. */
        public synchronized void accept() {
            if (finished) return;
            finished = true;
            Entry fresh = candidate;
            candidate = null;
            if (fresh == null) return; // Do not republish a hit or an uncached borrow.
            Entry retired;
            synchronized (stateLock) {
                if (matches(current, fresh.fingerprint)) retired = fresh;
                else {
                    retired = current;
                    current = fresh;
                }
            }
            if (retired != null) retireLater(retired::close);
        }

        @Override public synchronized void close() {
            if (finished) return;
            finished = true;
            Entry abandoned = candidate;
            candidate = null;
            if (abandoned != null) retireLater(abandoned::close);
        }
    }

    @FunctionalInterface
    public interface EntryBuilder {
        Entry build(String fingerprint) throws IOException;
    }

    // ------------------------------------------------------------------
    // Fingerprinting
    // ------------------------------------------------------------------

    /** Compatibility entry point. Prepared production callers already have a frozen revision. */
    public static String fingerprint(
            @Nullable Path dataPackDir,
            WorldDataConfiguration configuration,
            LayeredRegistryAccess<RegistryLayer> registryAccess
    ) {
        try (UserPackSnapshot snapshot = UserPackSnapshot.capture(dataPackDir)) {
            return fingerprintForRevision(snapshot.revision(), configuration, registryAccess);
        } catch (IOException e) {
            throw new java.io.UncheckedIOException("Unable to fingerprint source user packs", e);
        }
    }

    /** Seed, dimension and display settings deliberately do not enter the runtime key. */
    public static String fingerprintForRevision(UserPackRevision revision,
            WorldDataConfiguration configuration, LayeredRegistryAccess<RegistryLayer> registryAccess) {
        return fingerprint(revision, null, configuration, registryAccess);
    }

    public static String fingerprintForInputs(PreviewRuntimeInputs inputs, WorldDataConfiguration configuration,
            LayeredRegistryAccess<RegistryLayer> registryAccess) {
        return fingerprint(inputs.revision(), inputs.selectedPackIds(), configuration, registryAccess);
    }

    private static String fingerprint(UserPackRevision revision, @Nullable List<String> selected,
            WorldDataConfiguration configuration, LayeredRegistryAccess<RegistryLayer> registryAccess) {
        final MessageDigest digest = sha256();
        feed(digest, "runtime-user-packs-v1");
        feed(digest, revision.canonicalSourceRoot());
        feed(digest, revision.contentDigest());
        feed(digest, "config");
        for (String enabled : configuration.dataPacks().getEnabled()) {
            feed(digest, "e:" + enabled);
        }
        for (String disabled : configuration.dataPacks().getDisabled()) {
            feed(digest, "d:" + disabled);
        }
        final List<String> flags = new ArrayList<>(FeatureFlags.REGISTRY.toNames(configuration.enabledFeatures())
                .stream().map(Object::toString).toList());
        Collections.sort(flags);
        for (String flag : flags) {
            feed(digest, "f:" + flag);
        }
        feed(digest, selected == null ? "legacy-selection" : "prepared-selection");
        if (selected != null) selected.forEach(id -> feed(digest, "s:" + id));
        feed(digest, "registries");
        final List<String> registries = registryAccess.compositeAccess().registries()
                .map(entry -> entry.key().location().toString())
                .sorted()
                .toList();
        for (String registry : registries) {
            feed(digest, "r:" + registry);
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    private static void feed(MessageDigest digest, String value) {
        digest.update(value.getBytes(StandardCharsets.UTF_8));
        digest.update((byte) 0);
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    private static String shortFingerprint(String fingerprint) {
        return fingerprint.length() <= 12 ? fingerprint : fingerprint.substring(0, 12);
    }

    // ------------------------------------------------------------------
    // Building (mirrors the dummy half of SampleUtils)
    // ------------------------------------------------------------------

    /**
     * Builds a fresh runtime.  On failure everything already created is torn
     * down again, so a failed setup leaves no temp world behind.
     */
    public static Entry build(
            String fingerprint,
            @Nullable Path sourceDataPacks,
            WorldDataConfiguration configuration,
            DataFixer dataFixer,
            LayeredRegistryAccess<RegistryLayer> layeredRegistryAccess
    ) throws IOException {
        try (UserPackSnapshot snapshot = UserPackSnapshot.capture(sourceDataPacks)) {
            return buildPrepared(fingerprint, new PreviewRuntimeInputs(snapshot), configuration, dataFixer, layeredRegistryAccess);
        }
    }

    public static Entry buildPrepared(String fingerprint, PreviewRuntimeInputs inputs,
            WorldDataConfiguration configuration, DataFixer dataFixer,
            LayeredRegistryAccess<RegistryLayer> layeredRegistryAccess) throws IOException {
        // The build owns its copied files independently of the source snapshot.

        final Path tempDir = Files.createTempDirectory("world_preview");
        LevelStorageSource.LevelStorageAccess access = null;
        CloseableResourceManager resourceManager = null;
        final ExecutorService loadExecutor = Executors.newSingleThreadExecutor();
        final var reloadTasks = new PreviewReloadTasks();
        boolean observing = false;
        boolean success = false;
        try {
            final LevelStorageSource levelStorageSource = new LevelStorageSource(
                    tempDir,
                    tempDir.resolve("backups"),
                    new DirectoryValidator(new PathAllowList(List.of())),
                    dataFixer
            );
            access = levelStorageSource.createAccess("world_preview");

            PreviewSetupProgress.stage(PreviewSetupProgress.Stage.DATAPACKS);
            final Path dataPackDir = access.getLevelPath(LevelResource.DATAPACK_DIR);
            FileUtil.createDirectoriesSafe(dataPackDir);
            try (var lease = inputs.retain()) {
                copyFrozenPacks(inputs.sourceDirectory(), dataPackDir);
            }

            PreviewSetupProgress.stage(PreviewSetupProgress.Stage.RESOURCES);
            List<Pack> builtins = inputs.builtins();
            if (builtins.isEmpty() && inputs.selectedPackIds() == null) {
                PackRepository normal = ServerPacksSource.createPackRepository(access);
                normal.reload();
                builtins = PreviewPackRepository.builtinPacks(normal);
            }
            final PackRepository packRepository = PreviewPackRepository.create(dataPackDir, builtins, null);
            if (inputs.selectedPackIds() == null) {
                resourceManager = new WorldLoader.PackConfig(packRepository, configuration, false, false)
                        .createResourceManager().getSecond();
            } else {
                // Replay the sandbox's effective selection. Re-running PackConfig with
                // initMode=false could otherwise choose a different feature/pack stack.
                packRepository.reload();
                packRepository.setSelected(configuration.dataPacks().getEnabled());
                var selected = packRepository.getSelectedPacks().stream().map(Pack::getId).toList();
                if (!selected.equals(inputs.selectedPackIds())) {
                    throw new IOException("Frozen preview pack selection differs from sandbox: expected "
                            + inputs.selectedPackIds() + ", got " + selected);
                }
                List<PackResources> packs = packRepository.openAllSelected();
                try { resourceManager = new MultiPackResourceManager(PackType.SERVER_DATA, packs); }
                catch (RuntimeException | Error failed) {
                    for (PackResources pack : packs) {
                        try { pack.close(); }
                        catch (RuntimeException cleanup) { failed.addSuppressed(cleanup); }
                    }
                    throw failed;
                }
            }

            final ReloadableServerResources serverResources;
            try {
                Executor reloadExecutor = reloadTasks.wrap(Util.backgroundExecutor());
                Executor applyExecutor = reloadTasks.wrap(loadExecutor);
                var loading = reloadTasks.observeResult(ReloadableServerResources.loadResources(
                        resourceManager,
                        layeredRegistryAccess.compositeAccess(),
                        configuration.enabledFeatures(),
                        Commands.CommandSelection.DEDICATED,
                        0,
                        reloadExecutor,
                        applyExecutor
                ));
                observing = true;
                serverResources = loading.get();
                // A returned Entry may immediately be retired. Don't transfer it
                // until its last reload command has stopped using the manager.
                reloadTasks.drained().toCompletableFuture().get();
                loadExecutor.shutdown();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("Interrupted while loading preview server resources", e);
            } catch (ExecutionException e) {
                throw new IOException("Failed to load preview server resources", e.getCause() != null ? e.getCause() : e);
            }

            final Entry entry = new Entry(fingerprint, tempDir, access, packRepository, resourceManager, serverResources);
            success = true;
            return entry;
        } finally {
            if (!success) {
                if (!observing) reloadTasks.finishRegistration();
                var manager = resourceManager;
                var storage = access;
                // The public result can fail while another listener is still using
                // the manager or waiting in our executor. Never drop its commands.
                reloadTasks.drained().thenRun(() -> INSTANCE.retireLater(() -> {
                    loadExecutor.shutdown();
                    disposeBuild(tempDir, storage, manager);
                }));
            }
        }
    }

    private static void disposeBuild(Path tempDir, @Nullable LevelStorageSource.LevelStorageAccess access,
            @Nullable CloseableResourceManager resources) {
        if (resources != null) {
            try { resources.close(); }
            catch (Exception e) { LOGGER.warn("Failed to close preview resource manager", e); }
        }
        if (access != null) {
            try { access.close(); }
            catch (Exception e) { LOGGER.warn("Failed to close preview level storage", e); }
        }
        SampleUtils.deleteDirectoryLegacyIO(tempDir.toFile());
    }

    /** Copy only our frozen tree. Any I/O failure aborts the whole runtime build. */
    static void copyFrozenPacks(Path source, Path target) throws IOException {
        try (var paths = Files.walk(source)) {
            var entries = paths.iterator();
            while (entries.hasNext()) {
                if (Thread.currentThread().isInterrupted()) throw new IOException("Interrupted copying preview user packs");
                Path path = entries.next();
                Path destination = target.resolve(source.relativize(path));
                if (Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) Files.createDirectories(destination);
                else if (Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) Files.copy(path, destination);
                else throw new IOException("Unexpected entry in frozen user packs: " + path);
            }
        } catch (java.io.UncheckedIOException e) {
            throw e.getCause();
        }
    }
}