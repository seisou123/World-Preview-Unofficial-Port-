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
import net.minecraft.server.permissions.PermissionSet;
import net.minecraft.util.FileUtil;
import net.minecraft.util.Util;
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
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.stream.Stream;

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

    /** One built dummy runtime. Owned by the cache until replaced. */
    public static final class Entry implements AutoCloseable {
        private final String fingerprint;
        private final Path tempDir;
        private final LevelStorageSource.LevelStorageAccess levelStorageAccess;
        private final PackRepository packRepository;
        private final CloseableResourceManager resourceManager;
        private final ReloadableServerResources serverResources;
        private final ExecutorService loadExecutor;

        private Entry(
                String fingerprint,
                Path tempDir,
                LevelStorageSource.LevelStorageAccess levelStorageAccess,
                PackRepository packRepository,
                CloseableResourceManager resourceManager,
                ReloadableServerResources serverResources,
                ExecutorService loadExecutor
        ) {
            this.fingerprint = fingerprint;
            this.tempDir = tempDir;
            this.levelStorageAccess = levelStorageAccess;
            this.packRepository = packRepository;
            this.resourceManager = resourceManager;
            this.serverResources = serverResources;
            this.loadExecutor = loadExecutor;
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
            return String.join(",", packRepository.getSelectedIds());
        }

        @Override
        public void close() {
            loadExecutor.shutdownNow();
            try {
                resourceManager.close();
            } catch (Exception e) {
                LOGGER.warn("Failed to close cached preview resource manager", e);
            }
            try {
                levelStorageAccess.close();
            } catch (Exception e) {
                LOGGER.warn("Failed to close cached preview level storage", e);
            }
            SampleUtils.deleteDirectoryLegacyIO(tempDir.toFile());
        }
    }

    private static final PreviewRuntimeCache INSTANCE = new PreviewRuntimeCache();

    static {
        // The cached temp world and its session lock outlive the preview screen
        // by design; release them when the process ends so the directory does
        // not accumulate in the OS temp folder across game sessions.
        try {
            Runtime.getRuntime().addShutdownHook(new Thread(() -> {
                try {
                    INSTANCE.invalidate();
                } catch (Throwable ignored) {
                    // Shutdown must never fail because of cleanup.
                }
            }, "world-preview-runtime-cache-cleanup"));
        } catch (IllegalStateException ignored) {
            // Already shutting down; nothing to clean up.
        }
    }

    public static PreviewRuntimeCache get() {
        return INSTANCE;
    }

    private Entry current;

    private PreviewRuntimeCache() {
    }

    /**
     * Returns the runtime for {@code fingerprint}, building it with
     * {@code builder} when the cached one was built from different inputs.
     *
     * <p>Called from the background setup executor; the lock is held across a
     * build so parallel callers cannot build duplicates.</p>
     */
    public synchronized Entry acquire(String fingerprint, EntryBuilder builder) throws IOException {
        final Entry cached = current;
        if (cached != null && cached.fingerprint.equals(fingerprint)) {
            LOGGER.info("[WP-Cache] reusing preview runtime ({}), packs: {}", shortFingerprint(fingerprint), cached.describePacks());
            return cached;
        }

        final long startNanos = System.nanoTime();
        final Entry fresh = builder.build(fingerprint);
        current = fresh;
        LOGGER.info("[WP-Cache] built preview runtime in {} ms ({}), packs: {}",
                (System.nanoTime() - startNanos) / 1_000_000L, shortFingerprint(fingerprint), fresh.describePacks());
        if (cached != null) {
            cached.close();
        }
        return fresh;
    }

    /**
     * Whether {@link #acquire} would return an existing runtime for these
     * inputs.  Purely informational (the overlay stage label); the decision
     * that matters is made inside {@link #acquire}.
     */
    public synchronized boolean isCached(String fingerprint) {
        return current != null && current.fingerprint.equals(fingerprint);
    }

    /** Drops the cached runtime; the next acquire always rebuilds. */
    public synchronized void invalidate() {
        final Entry cached = current;
        current = null;
        if (cached != null) {
            cached.close();
        }
    }

    @FunctionalInterface
    public interface EntryBuilder {
        Entry build(String fingerprint) throws IOException;
    }

    // ------------------------------------------------------------------
    // Fingerprinting
    // ------------------------------------------------------------------

    /**
     * Fingerprint of everything the dummy runtime is built from: the datapack
     * files (relative path, size, modification time), the requested pack
     * selection, the enabled feature flags and the registry key set.
     *
     * <p>The seed, dimension and view settings are deliberately absent — they
     * do not change the loaded runtime, only what is sampled from it.</p>
     */
    public static String fingerprint(
            @Nullable Path dataPackDir,
            WorldDataConfiguration configuration,
            LayeredRegistryAccess<RegistryLayer> registryAccess
    ) {
        final MessageDigest digest = sha256();
        feedDataPacks(digest, dataPackDir);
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
        feed(digest, "registries");
        final List<String> registries = registryAccess.compositeAccess().listRegistryKeys()
                .map(key -> key.identifier().toString())
                .sorted()
                .toList();
        for (String registry : registries) {
            feed(digest, "r:" + registry);
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    private static void feedDataPacks(MessageDigest digest, @Nullable Path dataPackDir) {
        if (dataPackDir == null || !Files.isDirectory(dataPackDir)) {
            feed(digest, "<none>");
            return;
        }
        final List<String> entries = new ArrayList<>();
        try (Stream<Path> stream = Files.walk(dataPackDir)) {
            stream.filter(path -> !path.equals(dataPackDir)).forEach(path -> {
                final String relative = dataPackDir.relativize(path).toString().replace('\\', '/');
                try {
                    final BasicFileAttributes attributes = Files.readAttributes(path, BasicFileAttributes.class);
                    entries.add(relative + '\u0000' + attributes.size() + '\u0000'
                            + attributes.lastModifiedTime().toMillis());
                } catch (IOException e) {
                    entries.add(relative + "\u0000?");
                }
            });
        } catch (IOException e) {
            feed(digest, "<unreadable:" + dataPackDir + ">");
            return;
        }
        Collections.sort(entries);
        entries.forEach(entry -> feed(digest, entry));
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
        final Path tempDir = Files.createTempDirectory("world_preview");
        LevelStorageSource.LevelStorageAccess access = null;
        CloseableResourceManager resourceManager = null;
        final ExecutorService loadExecutor = Executors.newSingleThreadExecutor();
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
            if (sourceDataPacks != null) {
                try (Stream<Path> stream = Files.walk(sourceDataPacks)) {
                    stream.filter(path -> !path.equals(sourceDataPacks)).forEach(path -> {
                        try {
                            Util.copyBetweenDirs(sourceDataPacks, dataPackDir, path);
                        } catch (IOException e) {
                            LOGGER.error("Failed to copy datapack entry {} into the preview world", path, e);
                        }
                    });
                }
            }

            PreviewSetupProgress.stage(PreviewSetupProgress.Stage.RESOURCES);
            final PackRepository packRepository = ServerPacksSource.createPackRepository(access);
            resourceManager = new WorldLoader.PackConfig(packRepository, configuration, false, false)
                    .createResourceManager()
                    .getSecond();

            final ReloadableServerResources serverResources;
            try {
                serverResources = ReloadableServerResources.loadResources(
                        resourceManager,
                        layeredRegistryAccess,
                        List.of(),
                        configuration.enabledFeatures(),
                        Commands.CommandSelection.DEDICATED,
                        PermissionSet.NO_PERMISSIONS,
                        loadExecutor,
                        loadExecutor
                ).get();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("Interrupted while loading preview server resources", e);
            } catch (java.util.concurrent.ExecutionException e) {
                throw new IOException("Failed to load preview server resources", e.getCause() != null ? e.getCause() : e);
            }

            final Entry entry = new Entry(
                    fingerprint, tempDir, access, packRepository, resourceManager, serverResources, loadExecutor);
            success = true;
            return entry;
        } finally {
            if (!success) {
                loadExecutor.shutdownNow();
                if (resourceManager != null) {
                    try {
                        resourceManager.close();
                    } catch (Exception e) {
                        LOGGER.warn("Failed to close preview resource manager after failed build", e);
                    }
                }
                if (access != null) {
                    try {
                        access.close();
                    } catch (Exception e) {
                        LOGGER.warn("Failed to close preview level storage after failed build", e);
                    }
                }
                SampleUtils.deleteDirectoryLegacyIO(tempDir.toFile());
            }
        }
    }
}
