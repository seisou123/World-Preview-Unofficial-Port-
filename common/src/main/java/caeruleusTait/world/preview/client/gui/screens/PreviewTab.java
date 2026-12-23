// Modified from original World Preview (https://modrinth.com/mod/world-preview).
// See CHANGES.md for details.
package caeruleusTait.world.preview.client.gui.screens;

import caeruleusTait.world.preview.WorldPreview;
import caeruleusTait.world.preview.backend.runtime.UserPackRevision;
import caeruleusTait.world.preview.backend.runtime.UserPackSnapshot;
import caeruleusTait.world.preview.backend.runtime.PreviewRuntimeInputs;
import caeruleusTait.world.preview.backend.runtime.PreviewPackRepository;
import caeruleusTait.world.preview.backend.runtime.PreviewReloadTasks;
import caeruleusTait.world.preview.client.gui.PreparedPreviewContext;
import caeruleusTait.world.preview.backend.storage.PreviewStorage;
import caeruleusTait.world.preview.client.gui.PreviewContainerDataProvider;
import caeruleusTait.world.preview.compat.LithostitchedCompat;
import caeruleusTait.world.preview.mixin.client.CreateWorldScreenAccessor;
import net.minecraft.util.Util;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.components.tabs.Tab;
import net.minecraft.client.gui.navigation.ScreenRectangle;
import net.minecraft.client.gui.screens.worldselection.CreateWorldScreen;
import net.minecraft.client.gui.screens.worldselection.WorldCreationContext;
import net.minecraft.client.gui.screens.worldselection.WorldCreationUiState;
import net.minecraft.commands.Commands;
import net.minecraft.core.LayeredRegistryAccess;
import net.minecraft.core.Registry;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.RegistryLayer;
import net.minecraft.server.WorldLoader;
import net.minecraft.server.packs.repository.ServerPacksSource;
import net.minecraft.world.level.validation.DirectoryValidator;
import net.minecraft.world.level.DataPackConfig;
import net.minecraft.world.flag.FeatureFlagSet;
import net.minecraft.world.level.WorldDataConfiguration;
import net.minecraft.world.level.dimension.LevelStem;
import net.minecraft.world.level.levelgen.WorldDimensions;
import net.minecraft.world.level.levelgen.WorldGenSettings;
import net.minecraft.world.level.levelgen.WorldOptions;
import net.minecraft.server.permissions.PermissionSet;
import net.minecraft.world.level.levelgen.presets.WorldPreset;
import net.minecraft.core.Holder;
import net.minecraft.world.level.levelgen.presets.WorldPresets;
import org.jetbrains.annotations.NotNull;

import org.jetbrains.annotations.Nullable;
import java.nio.file.Path;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.function.Consumer;

import static caeruleusTait.world.preview.client.WorldPreviewComponents.LOADING_PREVIEW;
import static caeruleusTait.world.preview.client.WorldPreviewComponents.TITLE;

public class PreviewTab implements Tab, AutoCloseable, PreviewContainerDataProvider {

    private final CreateWorldScreen createWorldScreen;
    private final WorldCreationUiState uiState;
    private final PreviewContainer previewContainer;
    private final PreviewWarmup warmup = new PreviewWarmup();
    private final WorldPreview worldPreview = WorldPreview.get();

    @Override
    public net.minecraft.client.gui.layouts.Layout getLayout() {
        // PreviewTab uses its own layout system via PreviewContainer; return an empty layout
        return new net.minecraft.client.gui.layouts.Layout() {
            @Override
            public void visitChildren(java.util.function.Consumer<net.minecraft.client.gui.layouts.LayoutElement> consumer) {
            }
            @Override
            public void removeChildren() {
            }
            @Override
            public int getX() { return 0; }
            @Override
            public int getY() { return 0; }
            @Override
            public void setX(int x) {}
            @Override
            public void setY(int y) {}
            @Override
            public int getWidth() { return 0; }
            @Override
            public int getHeight() { return 0; }
        };
    }
    private final Minecraft minecraft;

    // Cached sandbox world-creation context and its fingerprint.
    // See previewWorldCreationContext() for the caching/lifecycle contract.
    private record CachedSandbox(WorldCreationContext context, SandboxFingerprint fingerprint,
                                 @Nullable Path source, PreviewRuntimeInputs inputs) {}
    private volatile CachedSandbox cachedSandbox;
    private volatile boolean closed;
    private final java.util.concurrent.atomic.AtomicLong preparationSequence = new java.util.concurrent.atomic.AtomicLong();

    public PreviewTab(CreateWorldScreen screen, Minecraft _minecraft) {
        createWorldScreen = screen;
        uiState = screen.getUiState();
        minecraft = _minecraft;
        previewContainer = new PreviewContainer(screen, this);
        previewContainer.updateSettings(); // Start loading before the tab is selected.
    }

    /** Title supplied separately when the create-world navigation bar adds this tab. */
    public @NotNull Component getTabTitle() {
        return TITLE;
    }

    @Override
    public void visitChildren(Consumer<AbstractWidget> consumer) {
        previewContainer.widgets().forEach(consumer);
    }

    @Override
    public void doLayout(ScreenRectangle screenRectangle) {
        // When the layout is redone (e.g. after returning from a sub-screen),
        // invalidate the render cache so the preview re-renders properly.
        previewContainer.onScreenReentry();
        previewContainer.doLayout(screenRectangle);
    }

    @Override
    public void close() {
        CachedSandbox old;
        synchronized (this) {
            if (closed) return;
            closed = true;
            preparationSequence.incrementAndGet();
            old = cachedSandbox;
            cachedSandbox = null;
        }
        try { previewContainer.close(); }
        finally { if (old != null) old.inputs().snapshot().close(); }
    }

    /**
     * Clears the preview cache files (default behavior) and additionally the
     * process-wide decoded-icon cache.
     */
    @Override
    public void clearCache() {
        PreviewContainerDataProvider.super.clearCache();
        IconCache.invalidate();
    }

    /**
     * Cache key for the sandbox {@link WorldCreationContext}: everything the
     * full {@link WorldLoader#load} result depends on besides the options
     * (seed) component. Per-element {@link List} equality is used because
     * {@link net.minecraft.world.level.DataPackConfig} does not implement
     * value equality.
     */
    private record SandboxFingerprint(List<String> enabledPacks, List<String> disabledPacks,
                                      FeatureFlagSet enabledFeatures, String presetId, @Nullable UserPackRevision userPacks) {
        SandboxFingerprint withRevision(@Nullable UserPackRevision revision) {
            return new SandboxFingerprint(enabledPacks, disabledPacks, enabledFeatures, presetId, revision);
        }
    }

    private record WarmupStructure(SandboxFingerprint fingerprint, @Nullable Path source) {}

    private SandboxFingerprint currentFingerprint(WorldDataConfiguration dataConfig, UserPackRevision revision) {
        String presetId;
        try {
            presetId = uiState.getWorldType().preset().unwrapKey()
                    .map(key -> key.identifier().toString()).orElse("<fallback>");
        } catch (RuntimeException e) {
            presetId = "<fallback>";
        }
        return new SandboxFingerprint(
                List.copyOf(dataConfig.dataPacks().getEnabled()),     // order-sensitive: pack priority affects the registries
                List.copyOf(dataConfig.dataPacks().getDisabled()),
                dataConfig.enabledFeatures(),
                presetId, revision);
    }

    /**
     * Create a playground for mods to do their thing while minimizing the risk
     * to the real world creation stuff.
     *
     * <p>The expensive datapack/registry reload result is cached per
     * {@link PreviewTab} instance (i.e. per CreateWorldScreen instance, held
     * by the mixin). The cache key is a {@link SandboxFingerprint} of
     * everything the loaded context actually depends on: the enabled/disabled
     * datapack lists (order-sensitive, pack priority affects the registries),
     * the enabled feature flags and the selected world preset. A fingerprint
     * mismatch (e.g. the user toggled datapacks or changed the world type)
     * automatically misses and triggers a full reload. The seed lives only in
     * the options component, so seed changes are served from the cache via
     * {@link WorldCreationContext#withOptions(WorldCreationContext.OptionsModifier)}
     * with zero reloads. The cache dies with this PreviewTab instance (nulled
     * in {@link #close()}); the InGamePreviewScreen path is unaffected (its
     * previewWorldCreationContext() is a separate null-returning implementation
     * in that class).
     */
    @Override
    public @Nullable WorldCreationContext previewWorldCreationContext() {
        try (PreparedPreviewContext prepared = previewPreparation(true).get()) {
            return prepared.context(); // compatibility: the provider cache retains its owner
        }
    }

    @Override public boolean checksSourcePacks() { return true; }

    @Override
    public boolean activatePreview() {
        warmup.activate(seed(), this::updateSeed);
        var settings = uiState.getSettings();
        Path source = ((CreateWorldScreenAccessor) createWorldScreen).worldPreviewSourcePackDirectory();
        return warmup.matches(settings.options(), new WarmupStructure(
                currentFingerprint(settings.dataConfiguration(), null), source));
    }



    @Override
    public java.util.function.Supplier<PreparedPreviewContext> previewPreparation(boolean checkSource) {
        return previewPreparation(checkSource, () -> true);
    }

    @Override
    public java.util.function.Supplier<PreparedPreviewContext> previewPreparation(boolean checkSource,
            java.util.function.BooleanSupplier stillCurrent) {
        // This method is called on the render thread, before scheduling the byte pass.
        WorldCreationContext settings = uiState.getSettings();
        WorldDataConfiguration current = settings.dataConfiguration();
        // NeoForge may augment the requested DataPackConfig during repository configuration.
        WorldDataConfiguration config = new WorldDataConfiguration(new DataPackConfig(
                List.copyOf(current.dataPacks().getEnabled()), List.copyOf(current.dataPacks().getDisabled())),
                current.enabledFeatures());
        SandboxFingerprint base = currentFingerprint(config, null);
        Path source = ((CreateWorldScreenAccessor) createWorldScreen).worldPreviewSourcePackDirectory();
        long sequence;
        synchronized (this) { sequence = preparationSequence.incrementAndGet(); }
        WorldOptions options = warmup.prepare(settings.options(), seed(), new WarmupStructure(base, source));
        return () -> prepareSandbox(options, config, base, source, checkSource, sequence, stillCurrent);
    }

    private PreparedPreviewContext prepareSandbox(WorldOptions options, WorldDataConfiguration config,
            SandboxFingerprint base, @Nullable Path source, boolean checkSource, long sequence,
            java.util.function.BooleanSupplier stillCurrent) {
        UserPackSnapshot candidate = null;
        UserPackSnapshot.Lease cacheLease = null;
        try {
            CachedSandbox old;
            synchronized (this) {
                requireCurrent(sequence, stillCurrent);
                old = cachedSandbox;
                if (old != null) cacheLease = old.inputs().retain();
            }
            boolean sameBase = old != null && java.util.Objects.equals(source, old.source())
                    && base.equals(old.fingerprint().withRevision(null));
            if (checkSource || !sameBase) candidate = UserPackSnapshot.capture(source);
            UserPackRevision revision = candidate == null
                    ? java.util.Objects.requireNonNull(old).inputs().revision() : candidate.revision();
            SandboxFingerprint fingerprint = base.withRevision(revision);
            if (old != null && fingerprint.equals(old.fingerprint())) {
                WorldCreationContext context = withModCompat(old.context().withOptions(o -> options));
                synchronized (this) {
                    requireCurrent(sequence, stillCurrent);
                    return PreparedPreviewContext.borrowed(context, fingerprint, old.inputs());
                }
            }
            requireCurrent(sequence, stillCurrent);
            // Use the loader-patched factory on the private tree; never reload, mutate,
            // or close the CreateWorldScreen's shared pack-selection repository.
            var discovered = ServerPacksSource.createPackRepository(java.util.Objects.requireNonNull(candidate).directory(),
                    new DirectoryValidator(path -> false));
            discovered.reload();
            var inputs = new PreviewRuntimeInputs(candidate, PreviewPackRepository.builtinPacks(discovered));
            var loaded = loadSandboxContext(config, options, base.presetId(), inputs);
            var selectedInputs = inputs.withSelection(loaded.selectedPackIds());
            WorldCreationContext fresh = loaded.context();
            WorldCreationContext context = withModCompat(fresh);
            PreparedPreviewContext result;
            synchronized (this) {
                requireCurrent(sequence, stillCurrent);
                result = PreparedPreviewContext.borrowed(context, fingerprint, selectedInputs);
                cachedSandbox = new CachedSandbox(fresh, fingerprint, source, selectedInputs);
                candidate = null; // ownership transferred to cachedSandbox
            }
            if (old != null) old.inputs().snapshot().close();
            return result;
        } catch (java.io.IOException e) {
            throw new java.io.UncheckedIOException("Unable to prepare source datapacks", e);
        } finally {
            if (cacheLease != null) cacheLease.close();
            if (candidate != null) candidate.close();
        }
    }

    private void requireCurrent(long sequence, java.util.function.BooleanSupplier stillCurrent) {
        if (closed || preparationSequence.get() != sequence || !stillCurrent.getAsBoolean()) {
            throw new java.util.concurrent.CancellationException("Preview sandbox request superseded");
        }
    }

    /**
     * Prepares the create-world sandbox dimensions for Lithostitched's biome
     * injection.
     *
     * <p>Lithostitched only applies its biome injectors when a server starts.
     * The in-game preview runs against a real server whose dimensions already
     * went through that hook; the create-world preview never starts a server,
     * so the injection is replayed on the preview's dummy server by
     * {@link LithostitchedCompat#applyServerBiomeInjectors}. This method only
     * supplies fresh dimension copies (with inlined multi-noise presets), so
     * repeated seed changes cannot stack injections on the cached sandbox
     * context.
     *
     * <p>Returns the context unchanged when Lithostitched is absent or the
     * compatibility fails.
     */
    private WorldCreationContext withModCompat(WorldCreationContext context) {
        final Registry<LevelStem> baked = context.selectedDimensions()
                .bake(context.datapackDimensions())
                .dimensions();
        final Registry<LevelStem> copies = LithostitchedCompat.copyDimensions(
                context.worldgenLoadContext(), baked);
        if (copies == null) {
            return context;
        }
        return new WorldCreationContext(
                context.options(),
                copies,
                new WorldDimensions(copies),
                context.worldgenRegistries(),
                context.dataPackResources(),
                context.dataConfiguration(),
                context.initialWorldCreationOptions()
        );
    }

    /**
     * Structural inputs this tab contributes to the preview setup (datapack
     * lists, feature flags, world preset).  Exposed for the container's
     * setup-fingerprint gate so a redundant updateSettings chain can skip the
     * rebuild instead of tearing down a healthy WorkManager.
     */
    @Override
    public Object worldgenStructuralFingerprint() {
        try {
            CachedSandbox cached = cachedSandbox;
            return currentFingerprint(uiState.getSettings().dataConfiguration(), cached == null ? null : cached.inputs().revision());
        } catch (RuntimeException e) {
            // UI state not fingerprintable yet: differ on purpose so the
            // container takes the conservative full-rebuild path.
            return new Object();
        }
    }

    /** Preserve the actual loader-selected order in addition to effective feature flags. */
    private record LoadedSandbox(WorldCreationContext context, List<String> selectedPackIds) {}

    private LoadedSandbox loadSandboxContext(WorldDataConfiguration worldDataConfiguration,
            WorldOptions options, String presetId, PreviewRuntimeInputs inputs) {
        record Cookie(WorldGenSettings worldGenSettings, WorldDataConfiguration effectiveConfig) {}

        var packRepository = PreviewPackRepository.create(inputs, inputs.builtins());
        WorldLoader.PackConfig packConfig = new WorldLoader.PackConfig(packRepository, worldDataConfiguration, false, true);
        WorldLoader.InitConfig initConfig = new WorldLoader.InitConfig(packConfig, Commands.CommandSelection.INTEGRATED, PermissionSet.NO_PERMISSIONS);
        var reloadTasks = new PreviewReloadTasks();
        UserPackSnapshot.Lease loading = inputs.retain();
        // WorldLoader can fail before the remaining listeners stop reading the
        // private packs. Keep a lease until they exit, without closing either executor.
        reloadTasks.drained().thenRunAsync(loading::close).exceptionally(failure -> {
            WorldPreview.LOGGER.warn("Failed to release preview sandbox reload resources", failure);
            return null;
        });
        CompletableFuture<LoadedSandbox> completableFuture;
        try {
            completableFuture = reloadTasks.observeResult(WorldLoader.load(
                initConfig,
                dataLoadContext -> {
                    WorldDimensions worldDimensions;
                    try {
                        // If a WorldPreset is available, use it to generate the dimensions
                        if (presetId.equals("<fallback>")) throw new NoSuchElementException();
                        ResourceKey<WorldPreset> worldPresetKey = ResourceKey.create(Registries.WORLD_PRESET, net.minecraft.resources.Identifier.parse(presetId));
                        Holder<WorldPreset> holder = dataLoadContext.datapackDimensions().lookupOrThrow(Registries.WORLD_PRESET).getOrThrow(worldPresetKey);
                        WorldPreset worldPreset = holder.value();
                        worldDimensions = worldPreset.createWorldDimensions();
                    } catch(NullPointerException | NoSuchElementException | IllegalStateException ex) {
                        // Otherwise, create the dimensions using the world data (necessary if re-creating a world)
                        worldDimensions = WorldPresets.createNormalWorldDimensions(dataLoadContext.datapackWorldRegistries());
                    }
                    WorldGenSettings worldGenSettings = new WorldGenSettings(options, worldDimensions);
                    return new WorldLoader.DataLoadOutput<>(
                            new Cookie(worldGenSettings, dataLoadContext.dataConfiguration()),
                            dataLoadContext.datapackDimensions()
                    );
                }
                ,
                (closeableResourceManager, reloadableServerResources, layeredRegistryAccess, cookie) -> {
                    // Pack views never close borrowed vanilla/mod resources. Private
                    // user resources close only after the snapshot's last lease.
                    inputs.snapshot().own(closeableResourceManager);
                    var context = new WorldCreationContext(cookie.worldGenSettings(), layeredRegistryAccess,
                            reloadableServerResources, cookie.effectiveConfig());
                    return new LoadedSandbox(context, packRepository.getSelectedPacks().stream()
                            .map(net.minecraft.server.packs.repository.Pack::getId).toList());
                },
                reloadTasks.wrap(Util.backgroundExecutor()),
                reloadTasks.wrap(minecraft)
            ));
        } catch (RuntimeException | Error e) {
            reloadTasks.finishRegistration();
            throw e;
        }
        try {
            return completableFuture.get();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RuntimeException(e);
        } catch (ExecutionException e) {
            throw new RuntimeException(e.getCause());
        }
    }

    @Override
    public Path cacheDir() {
        final Path previewDir = worldPreview.configDir().resolve("world-preview");
        previewDir.toFile().mkdirs();
        return previewDir;
    }

    @Override
    public Component getTabExtraNarration() {
        return Component.empty();
    }

    @Override
    public void storePreviewStorage(long seed, PreviewStorage storage) {
        if (!worldPreview.cfg().cacheInNew) {
            return;
        }
        storeBoundPreviewStorage(seed, storage);
    }

    @Override
    public PreviewStorage loadPreviewStorage(long seed, int yMin, int yMax) {
        if (!worldPreview.cfg().cacheInNew) {
            return new PreviewStorage(yMin, yMax);
        }
        final var target = cacheTarget(seed);
        if (target == null) {
            return new PreviewStorage(yMin, yMax);
        }

        // When called from within the setup (isUpdating == true),
        // do NOT switch screens.  The screen change triggers a nested
        // CreateWorldScreen.init() which calls doLayout() → setSize() →
        // resizeImage(), creating a new black texture that overwrites the
        // one already prepared by the outer init().  The nested init() also
        // calls onScreenReentry() → invalidateRenderCache() at an unexpected
        // time, leaving the render-skip optimisation in a state where the
        // first full render produces a black texture (empty storage) and
        // subsequent frames reuse it indefinitely — the "black screen until
        // drag" bug.  Loading the cache file without a screen change avoids
        // this entirely; the user already sees "Loading…" text from the
        // isUpdating render branch.
        if (previewContainer.isUpdating()) {
            return readBoundPreviewStorage(yMin, yMax, target);
        }

        previewContainer.setCacheLoading(true);
        minecraft.gui.setScreen(new PreviewCacheLoadingScreen(LOADING_PREVIEW));
        try {
            return readBoundPreviewStorage(yMin, yMax, target);
        } finally {
            minecraft.gui.setScreen(createWorldScreen);
            previewContainer.setCacheLoading(false);
        }
    }

    public void openAnalysisScreen() {
        previewContainer.openAnalysisScreen();
    }

    public PreviewContainer mainScreenWidget() {
        return previewContainer;
    }

    @Override
    public void registerSettingsChangeListener(Runnable listener) {
        uiState.addListener(x -> listener.run());
    }

    @Override
    public String seed() {
        return uiState.getSeed();
    }

    @Override
    public void updateSeed(String newSeed) {
        uiState.setSeed(newSeed);
    }

    @Override
    public boolean seedIsEditable() {
        return true;
    }

    @Override
    public @Nullable Path tempDataPackDir() {
        return ((CreateWorldScreenAccessor) createWorldScreen).invokeGetOrCreateTempDataPackDir();
    }

    @Override
    public @Nullable MinecraftServer minecraftServer() {
        return null;
    }

    @Override
    public WorldOptions worldOptions(@Nullable WorldCreationContext wcContext) {
        if (wcContext == null) throw new AssertionError();
        return wcContext.options();
    }

    @Override
    public WorldDataConfiguration worldDataConfiguration(@Nullable WorldCreationContext wcContext) {
        if (wcContext == null) throw new AssertionError();
        return wcContext.dataConfiguration();
    }

    @Override
    public RegistryAccess.Frozen registryAccess(@Nullable WorldCreationContext wcContext) {
        if (wcContext == null) throw new AssertionError();
        return wcContext.worldgenLoadContext();
    }

    @Override
    public Registry<LevelStem> levelStemRegistry(@Nullable WorldCreationContext wcContext) {
        if (wcContext == null) throw new AssertionError();
        WorldDimensions.Complete worldDimensions = wcContext.selectedDimensions().bake(wcContext.datapackDimensions());
        return worldDimensions.dimensions();
    }

    @Override
    public LayeredRegistryAccess<RegistryLayer> layeredRegistryAccess(@Nullable WorldCreationContext wcContext) {
        if (wcContext == null) throw new AssertionError();
        WorldDimensions.Complete worldDimensions = wcContext.selectedDimensions().bake(wcContext.datapackDimensions());
        return wcContext
                .worldgenRegistries()
                .replaceFrom(RegistryLayer.DIMENSIONS, worldDimensions.dimensionsRegistryAccess());
    }
}
