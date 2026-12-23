// Modified from original World Preview (https://modrinth.com/mod/world-preview).
// See CHANGES.md for details.
package caeruleusTait.world.preview.client.gui.screens;

import caeruleusTait.world.preview.RenderSettings;
import caeruleusTait.world.preview.WorldPreview;
import caeruleusTait.world.preview.WorldPreviewConfig;
import caeruleusTait.world.preview.backend.PreviewSetupProgress;
import caeruleusTait.world.preview.backend.WorkManager;
import caeruleusTait.world.preview.backend.runtime.PreviewRuntimeCache;
import caeruleusTait.world.preview.backend.analysis.AnalysisSession;
import caeruleusTait.world.preview.backend.analysis.Region;
import caeruleusTait.world.preview.backend.analysis.AnalysisRequest;
import caeruleusTait.world.preview.backend.analysis.LightweightSeedSampler;
import caeruleusTait.world.preview.backend.analysis.SeedSearchRequest;
import caeruleusTait.world.preview.backend.analysis.SeedSearchResult;
import caeruleusTait.world.preview.backend.analysis.SeedSearchService;
import caeruleusTait.world.preview.backend.analysis.WorldgenContext;
import caeruleusTait.world.preview.client.gui.widgets.RegionSelector;
import caeruleusTait.world.preview.client.WorldPreviewComponents;
import caeruleusTait.world.preview.backend.color.ColorMap;
import caeruleusTait.world.preview.backend.color.NoiseColorProvider;
import caeruleusTait.world.preview.backend.color.PreviewData;
import caeruleusTait.world.preview.backend.color.PreviewMappingData;
import caeruleusTait.world.preview.client.gui.PreviewContainerDataProvider;
import caeruleusTait.world.preview.client.gui.PreparedPreviewContext;
import caeruleusTait.world.preview.client.gui.PreviewDisplayDataProvider;
import caeruleusTait.world.preview.client.gui.widgets.OldStyleImageButton;
import caeruleusTait.world.preview.client.gui.widgets.PreviewDisplay;
import caeruleusTait.world.preview.client.gui.widgets.ToggleButton;
import caeruleusTait.world.preview.client.gui.widgets.TranslucentButton;
import caeruleusTait.world.preview.client.gui.widgets.lists.BiomesList;
import caeruleusTait.world.preview.client.gui.widgets.lists.StructuresList;
import caeruleusTait.world.preview.mixin.client.ScreenAccessor;
import com.mojang.blaze3d.platform.NativeImage;
import it.unimi.dsi.fastutil.shorts.Short2LongMap;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.CycleButton;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.client.gui.navigation.ScreenRectangle;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.worldselection.WorldCreationContext;
import net.minecraft.core.BlockPos;
import net.minecraft.core.LayeredRegistryAccess;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.RegistryLayer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.tags.TagKey;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.WorldDataConfiguration;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.dimension.LevelStem;
import net.minecraft.world.level.levelgen.WorldOptions;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.structure.Structure;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplateManager;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.net.Proxy;
import java.nio.ByteBuffer;
import java.nio.file.Path;
import caeruleusTait.world.preview.backend.export.TerrainExportController;
import caeruleusTait.world.preview.backend.export.TerrainExportSpec;
import caeruleusTait.world.preview.backend.export.TerrainMapExporter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.stream.Collectors;
import java.util.stream.StreamSupport;

import static caeruleusTait.world.preview.RenderSettings.RenderMode.BIOMES;
import static caeruleusTait.world.preview.RenderSettings.RenderMode.HEIGHTMAP;
import static caeruleusTait.world.preview.RenderSettings.RenderMode.INTERSECTIONS;
import static caeruleusTait.world.preview.RenderSettings.RenderMode.NOISE_CONTINENTALNESS;
import static caeruleusTait.world.preview.RenderSettings.RenderMode.NOISE_DEPTH;
import static caeruleusTait.world.preview.RenderSettings.RenderMode.NOISE_EROSION;
import static caeruleusTait.world.preview.RenderSettings.RenderMode.NOISE_HUMIDITY;
import static caeruleusTait.world.preview.RenderSettings.RenderMode.NOISE_PEAKS_AND_VALLEYS;
import static caeruleusTait.world.preview.RenderSettings.RenderMode.NOISE_TEMPERATURE;
import static caeruleusTait.world.preview.RenderSettings.RenderMode.NOISE_WEIRDNESS;
import static caeruleusTait.world.preview.WorldPreview.LOGGER;
import static caeruleusTait.world.preview.client.WorldPreviewComponents.BTN_CAVES;
import static caeruleusTait.world.preview.client.WorldPreviewComponents.BTN_CYCLE_NOISE;
import static caeruleusTait.world.preview.client.WorldPreviewComponents.BTN_HOME;
import static caeruleusTait.world.preview.client.WorldPreviewComponents.BTN_RANDOM;
import static caeruleusTait.world.preview.client.WorldPreviewComponents.BTN_RESET_STRUCTURES;
import static caeruleusTait.world.preview.client.WorldPreviewComponents.BTN_RESET_STRUCTURES_TOOLTIP;
import static caeruleusTait.world.preview.client.WorldPreviewComponents.BTN_SAVE_SEED;
import static caeruleusTait.world.preview.client.WorldPreviewComponents.BTN_SET_SPAWN;
import static caeruleusTait.world.preview.client.WorldPreviewComponents.BTN_SET_SPAWN_PLACED;
import static caeruleusTait.world.preview.client.WorldPreviewComponents.BTN_SET_SPAWN_TOOLTIP;
import static caeruleusTait.world.preview.client.WorldPreviewComponents.BTN_SETTINGS;
import static caeruleusTait.world.preview.client.WorldPreviewComponents.BTN_TOGGLE_BIOMES;
import static caeruleusTait.world.preview.client.WorldPreviewComponents.BTN_TOGGLE_EXPAND;
import static caeruleusTait.world.preview.client.WorldPreviewComponents.BTN_TOGGLE_HEIGHTMAP;
import static caeruleusTait.world.preview.client.WorldPreviewComponents.BTN_TOGGLE_HEIGHTMAP_DISABLED;
import static caeruleusTait.world.preview.client.WorldPreviewComponents.BTN_TOGGLE_INTERSECT;
import static caeruleusTait.world.preview.client.WorldPreviewComponents.BTN_TOGGLE_INTERSECT_DISABLED;
import static caeruleusTait.world.preview.client.WorldPreviewComponents.BTN_TOGGLE_NOISE;
import static caeruleusTait.world.preview.client.WorldPreviewComponents.BTN_TOGGLE_NOISE_DISABLED;
import static caeruleusTait.world.preview.client.WorldPreviewComponents.BTN_TOGGLE_STRUCTURES;
import static caeruleusTait.world.preview.client.WorldPreviewComponents.BTN_TOGGLE_STRUCTURES_DISABLED;
import static caeruleusTait.world.preview.client.WorldPreviewComponents.SEED_FIELD;
import static caeruleusTait.world.preview.client.WorldPreviewComponents.SEED_LABEL;
import static caeruleusTait.world.preview.client.WorldPreviewComponents.TITLE;

public class PreviewContainer implements AutoCloseable, PreviewDisplayDataProvider {

    public static final TagKey<Structure> DISPLAY_BY_DEFAULT = TagKey.create(Registries.STRUCTURE, new ResourceLocation("c", "display_on_map_by_default"));

    public static final ResourceLocation BUTTONS_TEXTURE = new ResourceLocation("world_preview:textures/gui/buttons.png");
    public static final int BUTTONS_TEX_WIDTH = 400;
    public static final int BUTTONS_TEX_HEIGHT = 60;

    public static final int LINE_HEIGHT = 20;
    public static final int LINE_VSPACE = 2;

    private final PreviewContainerDataProvider dataProvider;
    private final Screen parentScreen;
    private final Minecraft minecraft;
    private final WorldPreview worldPreview;
    private final WorldPreviewConfig cfg;
    private final WorkManager workManager;
    private final RenderSettings renderSettings;
    private final PreviewMappingData previewMappingData;
    private PreviewData previewData;
    private SeedSearchCoordinator seedSearch;
    private TerrainExportGateway terrainExport;
    /** Worldgen epoch the current terrain-export probes/seed-search factory were built for. */
    private volatile long samplerContextEpoch = -1;
    // Analysis session lifecycle: the container owns the session so closing the
    // WorldAnalysisScreen only detaches the view — a running analysis keeps
    // going and is re-attached when the screen is reopened for the same world.
    @Nullable private AnalysisSession activeAnalysisSession;
    private long activeAnalysisSessionEpoch = -1;
    // Analytic structure probe (see probeNearestStructures): lazy, cached
    // per worldgen epoch, dropped on world switches.
    private StructureProbeService structureProbes;
    /** Session-level advanced search options (anchor/distances/attempts/hits); survives screen round-trips, not persisted. */
    private final SeedSearchOptions seedSearchOptions;
    private final NoiseColorProvider noiseColorProvider = new NoiseColorProvider();

    /**
     * Get WorldPreview instance
     */
    public WorldPreview worldPreview() {
        return worldPreview;
    }

    private List<ResourceLocation> levelStemKeys;
    private Registry<LevelStem> levelStemRegistry;

    private EditBox seedEdit;
    private Button randomSeedButton;
    private Button saveSeed;
    private TranslucentButton openAnalysis;
    private TranslucentButton seedSearchButton;
    private TranslucentButton findTarget;
    private Button settings;
    private Button resetToZeroZero;
    private ToggleButton toggleCaves;
    private ToggleButton toggleShowStructures;
    private ToggleButton toggleBiomes;
    private ToggleButton toggleNoise;
    private ToggleButton toggleHeightmap;
    private ToggleButton toggleIntersections;
    private ToggleButton toggleExpand;
    private CycleButton<RenderSettings.RenderMode> noiseCycleButton;
    private Button resetDefaultStructureVisibility;
    private Button switchBiomes;
    private Button switchStructures;
    private Button toggleSetSpawn;
    private boolean spawnPinActive = false;
    private Button toggleWaypoints;
    private Button toggleMeasure;
    private caeruleusTait.world.preview.client.gui.widgets.WaypointOverlayRenderer waypointOverlay;

    // === Slide-out rail system ===
    // When true, the sidebar collapses to a narrow 28px icon rail and the map
    // expands to fill the freed space.  Clicking a rail icon slides out a
    // floating semi-transparent panel that overlays the map.
    private boolean sidebarCollapsed = true;  // collapsed by default for max map area
    // Which floating panel is currently shown over the map:
    // -1 = none, 0 = biomes, 1 = structures
    private int floatingPanel = -1;
    // Width of the floating panel when collapsed
    private static final int RAIL_WIDTH = 28;
    private static final int RAIL_STEP = LINE_HEIGHT - 2 + 4;
    private static final int FLOATING_PANEL_WIDTH = 180;
    /** Lower bound for the content-adapted floating panel width. */
    static final int MIN_FLOATING_PANEL_WIDTH = 96;
    /**
     * Right-aligned ×count badge reserve (sign + ~6 digits) so live counter
     * growth between layouts never pushes the badge into the name column.
     */
    static final int BIOME_COUNTS_RESERVE = 38;

    /** Grid step (px) used to lay out the 20x20 toolbar buttons with 2px gaps. */
    private static final int BUTTON_GRID_STEP = 22;

    private final PreviewDisplay previewDisplay;
    private BiomesList biomesList;
    private StructuresList structuresList;
    private PreviewContainerTabManager tabManager;
    private BiomesList.BiomeEntry[] allBiomes;
    private StructuresList.StructureEntry[] allStructures;
    private final ContainerIcons icons = new ContainerIcons();
    private ScreenRectangle lastScreenRectangle;

    private boolean inhibitUpdates = true;
    private volatile boolean isUpdating = false;
    private volatile boolean setupFailed = false;
    private volatile boolean cacheLoading = false;
    private volatile boolean closed = false;
    private final ScheduledExecutorService reloadExecutor = Executors.newSingleThreadScheduledExecutor();
    private final Executor serverThreadPoolExecutor;
    private final AtomicInteger reloadRevision = new AtomicInteger(0);

    // === A5: settings-round-trip suspend/resume ===
    // Snapshot of the structural (worldgen-shaping) settings taken when the
    // settings screen suspends sampling.  On close, the snapshot is compared
    // against the live settings: unchanged means the retained preview storage
    // and worldgen context can be resumed as-is (cheap), changed means a full
    // rebuild is required.  The zoom scale only matters here through its
    // sampling stride: quartExpand-only changes (e.g. 4->16 px/chunk) are
    // pure re-scales of already-sampled quarts and must NOT force a rebuild;
    // only crossing into/out of the 2/1 px levels (stride 2/4) resamples.
    // structuralStrideSnapshot == -1 means "no snapshot".
    private boolean structuralFullVertSnapshot;
    private boolean structuralCompressionSnapshot;
    private int structuralStrideSnapshot = -1;

    /**
     * Setup inputs of the last completed setup (see
     * computeSetupInputs).  null until the first setup completes; only
     * accessed from the render thread (the setup starts there).
     */
    private Object lastSetupInputs;
    private Object preparedSamplingInputs;
    // Event coalescing only, not an mtime/TTL cache: every consumed check reads source bytes.
    private ScheduledFuture<?> pendingSourcePackCheck;
    private long requestedSourceCheck;
    private long consumedSourceCheck;
    private long lastAttemptedSourceCheck;
    private final Object runtimeBuildGuard = new Object();
    private boolean runtimeBuilding;
    private RenderSettings.SamplerType structuralSamplerSnapshot;
    private ResourceLocation structuralDimensionSnapshot;

    // Sampling inputs that change what gets written per chunk. They are part
    // of the setup-input identity (computeSetupInputs) and are snapshotted here
    // as well: a suspend/resume only takes the cheap path when they are
    // unchanged, and a changed value must rebuild - a completed chunk is
    // skipped by the storage probe, so enabling noise storage or widening the
    // height range after the fact would leave permanent holes.
    private int structuralThreadCountSnapshot = -1;
    private int structuralHeightmapMinSnapshot = Integer.MIN_VALUE;
    private int structuralHeightmapMaxSnapshot = Integer.MIN_VALUE;
    private boolean structuralStoreNoiseSnapshot;
    private boolean structuralOnlyVisualSnapshot;
    private boolean structuralNoiseOverlaySnapshot;
    private String structuralColorMapSnapshot;

    // Per-queue estimate demand is not part of the worldgen setup identity.
    private boolean samplingFeaturesApplied;
    private boolean appliedSurfaceEstimateFill;
    private boolean appliedSurfaceEstimateBiomeView;

    // Seed edits trigger a full world reload; debounce them so typing (or a
    // randomize+edit burst) starts exactly one reload after the input pauses.
    private static final long SEED_EDIT_DEBOUNCE_MS = 300;
    private ScheduledFuture<?> pendingSeedEditCommit;
    /** Newest seed awaiting the debounced commit; consumed by commitSeedEdit. */
    private String pendingSeedEditValue;

    // The sidebar biome list is re-sorted and rebuilt on every visible-count
    // change; while sampling runs this used to fire per heavy render (dozens
    // of times per second). Coalesce it to at most ~4 Hz with a trailing
    // flush so the final counts are never dropped.
    private static final long BIOMES_LIST_MIN_INTERVAL_NANOS = 250_000_000L;
    private long lastBiomesListUpdateNanos = 0;
    private volatile Short2LongMap pendingVisibleBiomes;
    private ScheduledFuture<?> pendingBiomesListFlush;

    private final List<AbstractWidget> toRender = new ArrayList<>();

    public PreviewContainer(Screen screen, PreviewContainerDataProvider previewContainerDataProvider) {
        final Font font = ((ScreenAccessor) screen).getFont();
        dataProvider = previewContainerDataProvider;
        parentScreen = screen;
        minecraft = Minecraft.getInstance();
        allBiomes = new BiomesList.BiomeEntry[0];
        worldPreview = WorldPreview.get();
        cfg = worldPreview.cfg();
        seedSearchOptions = SeedSearchOptions.fromConfig(cfg);
        workManager = worldPreview.workManager();
        previewMappingData = worldPreview.biomeColorMap();
        renderSettings = worldPreview.renderSettings();
        serverThreadPoolExecutor = worldPreview.serverThreadPoolExecutor();

        createServices();
        createSeedBar(font);
        // CRITICAL: previewDisplay must be the FIRST widget in toRender.
        // In MC 1.21.11+/26.x, ContainerEventHandler dispatches mouse events in
        // FORWARD order (first-to-last).  By placing previewDisplay first, every
        // other widget (buttons, floating panels, edit boxes) gets event priority
        // over the map.  This prevents clicks on buttons and panels that overlap
        // the map from being intercepted by the map widget.
        //
        // Rendering also follows this order: previewDisplay is rendered first
        // (behind), and all other widgets render on top.
        previewDisplay = new PreviewDisplay(minecraft, this, TITLE);
        toRender.add(previewDisplay);
        // Waypoint overlay: draws markers for the current seed+dimension.
        waypointOverlay = new caeruleusTait.world.preview.client.gui.widgets.WaypointOverlayRenderer(
                previewDisplay,
                worldPreview.waypointStore(),
                () -> {
                    var ctx = workManager.worldgenContext();
                    return ctx != null ? ctx.seed() : null;
                },
                () -> {
                    var ctx = workManager.worldgenContext();
                    return ctx != null ? ctx.dimension() : null;
                });
        previewDisplay.setWaypointRenderer(waypointOverlay);
        // Seed bar widgets join right after the map so they keep event priority.
        toRender.add(seedEdit);
        toRender.add(randomSeedButton);
        toRender.add(saveSeed);

        createTopActionButtons(screen);
        createRailButtons(font);
        createListsAndTabs();
        createViewToggles();
        createSpawnControls();
        createMapToolButtons();

        wireCallbacks();

        tabManager.resetTabs();
        selectViewMode(BIOMES);

        // Initialize settings to trigger data generation
        // Note: inhibitUpdates is initially true, so we need to set it to false before calling updateSettings
        // Register the listener AFTER setting inhibitUpdates to false to avoid race conditions
        inhibitUpdates = false;
        dataProvider.registerSettingsChangeListener(this::updateSettings);
    }

    private void createServices() {
        this.seedSearch = new SeedSearchCoordinator(minecraft, workManager.threadCount());
        this.structureProbes = new StructureProbeService(workManager);
        this.terrainExport = new TerrainExportGateway(workManager, workManager.threadCount());
    }

    /** Creates the seed edit box plus the randomize/save buttons (not yet added to {@code toRender}). */
    private void createSeedBar(Font font) {
        seedEdit = new EditBox(font, 0, 0, 100, LINE_HEIGHT - 2, SEED_FIELD);
        seedEdit.setHint(SEED_FIELD);
        seedEdit.setValue(dataProvider.seed());
        seedEdit.setResponder(this::setSeed);
        seedEdit.setTooltip(Tooltip.create(SEED_LABEL));
        seedEdit.active = dataProvider.seedIsEditable();

        randomSeedButton = iconButton(0, 20, this::randomizeSeed);
        randomSeedButton.setTooltip(Tooltip.create(BTN_RANDOM));
        randomSeedButton.active = dataProvider.seedIsEditable();

        saveSeed = iconButton(20, 20, this::saveCurrentSeed);
        saveSeed.setTooltip(Tooltip.create(BTN_SAVE_SEED));
        saveSeed.active = false;
    }

    /** Creates the top action buttons (analysis, settings, home, structure reset). */
    private void createTopActionButtons(Screen screen) {
        // Analysis and seed search buttons: built like the sidebar rail
        // buttons (same translucent style) so they match Biomes/Structures.
        openAnalysis = new TranslucentButton(
                ((ScreenAccessor) screen).getFont(), 0, 0, RAIL_WIDTH - 2, LINE_HEIGHT - 2,
                WorldPreviewComponents.ANALYSIS_OPEN, ignored -> openAnalysisScreen());
        openAnalysis.setTooltip(Tooltip.create(WorldPreviewComponents.ANALYSIS_OPEN_TOOLTIP));
        openAnalysis.active = false;
        openAnalysis.visible = cfg.showAnalysisButton;
        toRender.add(openAnalysis);

        seedSearchButton = new TranslucentButton(
                ((ScreenAccessor) screen).getFont(), 0, 0, RAIL_WIDTH - 2, LINE_HEIGHT - 2,
                WorldPreviewComponents.SEARCH_OPEN, x -> openSeedSearchScreen(null, null, false));
        seedSearchButton.setTooltip(Tooltip.create(WorldPreviewComponents.SEARCH_OPEN_TOOLTIP));
        seedSearchButton.visible = cfg.showSeedSearchButton;
        toRender.add(seedSearchButton);

        Font font = ((ScreenAccessor) screen).getFont();
        findTarget = new TranslucentButton(font, 0, 0, 36, LINE_HEIGHT - 2,
                Component.translatable("world_preview.navigation.find"), ignored -> openMapTargets());
        findTarget.setTooltip(Tooltip.create(Component.translatable("world_preview.navigation.find.tooltip")));
        toRender.add(findTarget);

        settings = iconButton(60, 20, x -> {
            suspendForSettings();
            minecraft.setScreen(new caeruleusTait.world.preview.client.gui.screens.settings.SettingsScreen(screen, this));
        });
        settings.setTooltip(Tooltip.create(BTN_SETTINGS));
        settings.active = false; // Do not allow clicking away until we loaded levelStemKeys
        toRender.add(settings);

        resetToZeroZero = iconButton(120, 20, x -> previewDisplay.resetMapCenter());
        resetToZeroZero.setTooltip(Tooltip.create(BTN_HOME));
        toRender.add(resetToZeroZero);

        resetDefaultStructureVisibility = Button
                .builder(BTN_RESET_STRUCTURES, x -> Arrays.stream(allStructures).forEach(StructuresList.StructureEntry::reset))
                .build();
        resetDefaultStructureVisibility.setTooltip(Tooltip.create(BTN_RESET_STRUCTURES_TOOLTIP));
        resetDefaultStructureVisibility.visible = false;
        toRender.add(resetDefaultStructureVisibility);
    }

    /** Creates the two sidebar rail buttons (biomes / structures). The seeds
     *  surface lives in {@link SeedSearchScreen}, which also manages saved seeds. */
    private void createRailButtons(Font font) {
        switchBiomes = railButton(font, PreviewContainerTabManager.DisplayType.BIOMES, 0,
                x -> tabManager.onTabButtonChange(x, PreviewContainerTabManager.DisplayType.BIOMES));
        switchStructures = railButton(font, PreviewContainerTabManager.DisplayType.STRUCTURES, 1,
                x -> tabManager.onTabButtonChange(x, PreviewContainerTabManager.DisplayType.STRUCTURES));

        toRender.add(switchBiomes);
        toRender.add(switchStructures);
    }

    /**
     * Rail button behavior shared by all three sidebar tabs: while the sidebar
     * is collapsed the button toggles the floating panel; otherwise it switches tabs.
     */
    private TranslucentButton railButton(Font font, PreviewContainerTabManager.DisplayType type,
                                         int panelIndex, java.util.function.Consumer<Button> tabSwitch) {
        return new TranslucentButton(
                font, 0, 0, RAIL_WIDTH - 2, LINE_HEIGHT - 2,
                type.component(),
                x -> {
                    if (sidebarCollapsed) {
                        // Guarded here as well as via active=false: the
                        // collapsed rail bypasses the tab manager, so nothing
                        // else would stop an always-empty structures panel.
                        if (type == PreviewContainerTabManager.DisplayType.STRUCTURES
                                && !cfg.sampleStructures) {
                            return;
                        }
                        floatingPanel = (floatingPanel == panelIndex) ? -1 : panelIndex;
                        doLayout(lastScreenRectangle);
                    } else {
                        tabSwitch.accept(x);
                    }
                });
    }

    /** Creates the three sidebar lists and the tab manager that drives them. */
    private void createListsAndTabs() {
        biomesList = new BiomesList(this, minecraft, 200, 300, 4, 100, true);
        biomesList.setRightClickListener(this::onBiomeRightClick);

        structuresList = new StructuresList(minecraft, 200, 300, 4, 100);
        structuresList.setRightClickListener(entry -> openSeedSearchScreen(null, entry, true));

        tabManager = new PreviewContainerTabManager(
                cfg,
                biomesList,
                structuresList,
                switchBiomes,
                switchStructures,
                resetDefaultStructureVisibility
        );

        // Lists are added after previewDisplay (which is now at index 0 in
        // toRender).  In forward-order event dispatch, this gives the lists
        // priority over the map.  They also render on top of the map.
        toRender.add(biomesList.asWidget());
        toRender.add(structuresList.asWidget());
    }

    /** Creates the view-mode toggles (caves, structures, biomes/noise/heightmap/intersections, expand). */
    private void createViewToggles() {
        toggleCaves = new ToggleButton(
                0, 0, 20, 20, /* x, y, width, height */
                80, 20, 20, 20, /* xTexStart, yTexStart, xDiffTex, yDiffTex */
                BUTTONS_TEXTURE, BUTTONS_TEX_WIDTH, BUTTONS_TEX_HEIGHT, /* ResourceLocation, textureWidth, textureHeight*/
                x -> {
                    biomesList.setSelected(null);
                    previewDisplay.setSelectedBiomeId((short) -1);
                    previewDisplay.setHighlightCaves(((ToggleButton) x).selected);
                }
        );
        toggleCaves.setTooltip(Tooltip.create(BTN_CAVES));
        toRender.add(toggleCaves);

        toggleShowStructures = new ToggleButton(
                0, 0, 20, 20,
                140, 20, 20, 20,
                BUTTONS_TEXTURE, BUTTONS_TEX_WIDTH, BUTTONS_TEX_HEIGHT,
                x -> renderSettings.hideAllStructures = !((ToggleButton) x).selected
        );
        toggleShowStructures.selected = !renderSettings.hideAllStructures;
        toggleShowStructures.active = false; // Deactivate first in case sampleStructures is off
        toRender.add(toggleShowStructures);

        toggleBiomes = new ToggleButton(
                0, 0, 20, 20,
                360, 20, 20, 20,
                BUTTONS_TEXTURE, BUTTONS_TEX_WIDTH, BUTTONS_TEX_HEIGHT,
                x -> selectViewMode(BIOMES)
        );
        toggleBiomes.visible = false;
        toggleBiomes.active = true;
        toggleBiomes.setTooltip(Tooltip.create(BTN_TOGGLE_BIOMES));
        toRender.add(toggleBiomes);

        toggleNoise = new ToggleButton(
                0, 0, 20, 20,
                280, 20, 20, 20,
                BUTTONS_TEXTURE, BUTTONS_TEX_WIDTH, BUTTONS_TEX_HEIGHT,
                x -> selectViewMode(renderSettings.lastNoise)
        );
        toggleNoise.visible = false;
        toggleNoise.active = false;
        toggleNoise.setTooltip(Tooltip.create(BTN_TOGGLE_NOISE));
        toRender.add(toggleNoise);

        toggleHeightmap = new ToggleButton(
                0, 0, 20, 20,
                200, 20, 20, 20,
                BUTTONS_TEXTURE, BUTTONS_TEX_WIDTH, BUTTONS_TEX_HEIGHT,
                x -> selectViewMode(HEIGHTMAP)
        );
        toggleHeightmap.visible = false;
        toggleHeightmap.active = false;
        toRender.add(toggleHeightmap);

        toggleIntersections = new ToggleButton(
                0, 0, 20, 20,
                240, 20, 20, 20,
                BUTTONS_TEXTURE, BUTTONS_TEX_WIDTH, BUTTONS_TEX_HEIGHT,
                x -> selectViewMode(INTERSECTIONS)
        );
        toggleIntersections.active = false;
        toggleIntersections.visible = false;
        toRender.add(toggleIntersections);

        noiseCycleButton = CycleButton
                .builder(RenderSettings.RenderMode::toComponent)
                .withInitialValue(renderSettings.lastNoise)
                .withValues(List.of(NOISE_TEMPERATURE, NOISE_HUMIDITY, NOISE_DEPTH, NOISE_CONTINENTALNESS, NOISE_WEIRDNESS, NOISE_EROSION, NOISE_PEAKS_AND_VALLEYS))
                .create(0, 0, 200, 20, BTN_CYCLE_NOISE, (btn, val) -> selectViewMode(val));
        noiseCycleButton.active = false;
        noiseCycleButton.visible = false;
        toRender.add(noiseCycleButton);

        toggleExpand = new ToggleButton(
                0, 0, 20, 20,
                320, 20, 20, 20,
                BUTTONS_TEXTURE, BUTTONS_TEX_WIDTH, BUTTONS_TEX_HEIGHT,
                x -> {
                    // Show/hide view toggle buttons.
                    // In collapsed mode, they appear in the rail below this button.
                    // In expanded mode, they appear at the top of the preview area.
                    doLayout(lastScreenRectangle);
                }
        );
        toggleExpand.setTooltip(Tooltip.create(BTN_TOGGLE_EXPAND));
        toRender.add(toggleExpand);
    }

    /** Creates the spawn-pin toggle button and wires its config round-trip. */
    private void createSpawnControls() {
        // Spawn pin text button -- shows spawn text, toggles spawn pin mode.
        toggleSetSpawn = Button.builder(BTN_SET_SPAWN, btn -> {
            spawnPinActive = !spawnPinActive;
            previewDisplay.setSpawnPinMode(spawnPinActive);
            if (spawnPinActive) {
                if (cfg.spawnOverrideEnabled) {
                    previewDisplay.setSpawnPinPos(new BlockPos(cfg.spawnOverrideX, 0, cfg.spawnOverrideZ));
                }
            } else {
                previewDisplay.setSpawnPinPos(null);
            }
        }).size(20, 20).build();
        toggleSetSpawn.setTooltip(Tooltip.create(BTN_SET_SPAWN_TOOLTIP));
        toRender.add(toggleSetSpawn);

        // Wire up the spawn pin callback to update config
        previewDisplay.setSpawnPinCallback(pos -> {
            if (pos != null) {
                cfg.spawnOverrideEnabled = true;
                cfg.spawnOverrideX = pos.getX();
                cfg.spawnOverrideZ = pos.getZ();
                toggleSetSpawn.setMessage(BTN_SET_SPAWN_PLACED);
            } else {
                cfg.spawnOverrideEnabled = false;
                toggleSetSpawn.setMessage(BTN_SET_SPAWN);
            }
        });
    }

    /** Creates the waypoint and measure-tool buttons plus their map callbacks. */
    private void createMapToolButtons() {
        toggleWaypoints = Button.builder(WorldPreviewComponents.BTN_WAYPOINTS, btn -> {
            boolean enable = !previewDisplay.isWaypointMode();
            previewDisplay.setWaypointMode(enable);
            if (enable) {
                previewDisplay.setMeasureMode(false);
            }
        }).size(44, LINE_HEIGHT).build();
        toggleWaypoints.setTooltip(Tooltip.create(WorldPreviewComponents.BTN_WAYPOINTS_TOOLTIP));
        toRender.add(toggleWaypoints);

        toggleMeasure = Button.builder(WorldPreviewComponents.BTN_MEASURE, btn -> {
            boolean enable = !previewDisplay.isMeasureMode();
            previewDisplay.setMeasureMode(enable);
            if (enable) {
                previewDisplay.setWaypointMode(false);
            }
        }).size(44, LINE_HEIGHT).build();
        toggleMeasure.setTooltip(Tooltip.create(WorldPreviewComponents.BTN_MEASURE_TOOLTIP));
        toRender.add(toggleMeasure);

        previewDisplay.setWaypointPlaceCallback(pos -> {
            if (workManager.worldgenContext() == null) {
                return;
            }
            minecraft.setScreen(new WaypointNameScreen(parentScreen, this, pos));
        });
        previewDisplay.setWaypointEditCallback(waypoint ->
            // Editing an existing waypoint: the callback hands us the exact
            // stored object, so the dialog can pre-fill values and offer delete.
            minecraft.setScreen(new WaypointNameScreen(parentScreen, this, waypoint)));

        // Double-click a structure entry to center the map on its nearest
        // rendered instance.
        structuresList.setDoubleClickListener(entry -> {
            if (!previewDisplay.locateStructure(entry.id())) {
                previewDisplay.showHud(Component.translatable("world_preview.preview.locate_not_visible"));
            }
        });
    }

    boolean mapReady() {
        return !closed && !isUpdating && !setupFailed && workManager.isSetup()
                && workManager.worldgenContext() != null && workManager.previewStorage() != null
                && pendingSeedEditValue == null;
    }

    private void openMapTargets() {
        if (!mapReady()) {
            previewDisplay.showHud(Component.translatable("world_preview.navigation.busy"));
            return;
        }
        minecraft.setScreen(new MapTargetScreen(parentScreen, this));
    }

    /** Shared by the finder and analysis. Only the horizontal position travels. */
    public void navigateToTarget(int x, int z) {
        if (!mapReady()) return;
        BlockPos current = previewDisplay.center();
        BlockPos destination = new BlockPos(x, current.getY(), z);
        showMapTarget(destination);
    }

    private void showMapTarget(BlockPos pos) {
        previewDisplay.locateTo(pos);
        previewDisplay.showHud(Component.translatable("world_preview.navigation.target", pos.getX(), pos.getZ()));
    }

    private void layoutMapTools(int x, int y, int width, boolean visible) {
        findTarget.setWidth(width);
        findTarget.visible = visible;
        findTarget.active = visible;
        findTarget.setPosition(x, y);
    }

    /** Stores a newly placed waypoint for the current seed+dimension. */
    public void addWaypoint(String name, BlockPos pos, int color) {
        var ctx = workManager.worldgenContext();
        if (ctx == null) {
            return;
        }
        worldPreview.waypointStore().add(caeruleusTait.world.preview.domain.waypoint.Waypoint.create(
                name, pos.getX(), pos.getY(), pos.getZ(), ctx.dimension(), color, ctx.seed()));
    }

    /** Updates an existing waypoint's label and color, keeping its position and identity scope. */
    public void updateWaypoint(caeruleusTait.world.preview.domain.waypoint.Waypoint existing, String name, int color) {
        worldPreview.waypointStore().remove(existing.id());
        worldPreview.waypointStore().add(caeruleusTait.world.preview.domain.waypoint.Waypoint.create(
                name, existing.x(), existing.y(), existing.z(), existing.dimension(), color, existing.seed()));
    }

    /** Removes an existing waypoint by its stable id. */
    public void deleteWaypoint(caeruleusTait.world.preview.domain.waypoint.Waypoint waypoint) {
        worldPreview.waypointStore().remove(waypoint.id());
    }

    /** Wires cross-widget callbacks that depend on several groups being built. */
    private void wireCallbacks() {        biomesList.setBiomeChangeListener(x -> {
            previewDisplay.setSelectedBiomeId(x == null ? -1 : x.id());
            toggleCaves.selected = x == null && toggleCaves.selected;
            previewDisplay.setHighlightCaves(x == null && toggleCaves.selected);
        });

        // Wire up the occluding-widgets supplier so PreviewDisplay yields mouse
        // priority to buttons and panels that overlap the map area.
        previewDisplay.setOccludingWidgetsSupplier(() -> toRender);
    }

    /**
     * Re-arms the display's occluder-yield list for the main preview screen.
     * Screens that reuse the display (the analysis screen) swap the list for
     * their own widgets while open; this restores the main list on close.
     */
    public void rearmDisplayOccluders() {
        previewDisplay.setOccludingWidgetsSupplier(() -> toRender);
    }

    /** Factory for the standard 20x20 icon button used across the toolbar. */
    private static OldStyleImageButton iconButton(int texX, int texY, Button.OnPress onPress) {
        return new OldStyleImageButton(
                0, 0, 20, 20, /* x, y, width, height */
                texX, texY, 20, /* xTexStart, yTexStart, yDiffTex */
                BUTTONS_TEXTURE, BUTTONS_TEX_WIDTH, BUTTONS_TEX_HEIGHT, /* ResourceLocation, textureWidth, textureHeight*/
                onPress
        );
    }


    public void patchColorData() {
        Map<ResourceLocation, PreviewMappingData.ColorEntry> configured = Arrays.stream(allBiomes)
                .filter(x -> x.dataSource() == PreviewData.DataSource.CONFIG)
                .collect(
                        Collectors.toMap(
                                x -> x.entry().key().location(),
                                x -> new PreviewMappingData.ColorEntry(PreviewData.DataSource.MISSING, x.color(), x.isCave(), x.name())
                        )
                );

        Map<ResourceLocation, PreviewMappingData.ColorEntry> defaults = Arrays.stream(allBiomes)
                .filter(x -> x.dataSource() == PreviewData.DataSource.RESOURCE)
                .collect(
                        Collectors.toMap(
                                x -> x.entry().key().location(),
                                x -> new PreviewMappingData.ColorEntry(PreviewData.DataSource.RESOURCE, x.color(), x.isCave(), x.name())
                        )
                );

        Map<ResourceLocation, PreviewMappingData.ColorEntry> missing = Arrays.stream(allBiomes)
                .filter(x -> x.dataSource() == PreviewData.DataSource.MISSING)
                .collect(
                        Collectors.toMap(
                                x -> x.entry().key().location(),
                                x -> new PreviewMappingData.ColorEntry(PreviewData.DataSource.CONFIG, x.color(), x.isCave(), x.name())
                        )
                );

        previewMappingData.update(missing);
        previewMappingData.update(defaults);
        previewMappingData.update(configured);
        updateSettings();
    }

    private void selectViewMode(RenderSettings.RenderMode mode) {
        toggleBiomes.selected = false;
        toggleHeightmap.selected = false;
        toggleIntersections.selected = false;
        toggleNoise.selected = false;
        noiseCycleButton.active = false;

        synchronized (renderSettings) {
            switch (mode) {
                case BIOMES -> toggleBiomes.selected = true;
                case HEIGHTMAP -> toggleHeightmap.selected = true;
                case INTERSECTIONS -> toggleIntersections.selected = true;
                case NOISE_TEMPERATURE, NOISE_HUMIDITY, NOISE_CONTINENTALNESS, NOISE_EROSION, NOISE_DEPTH,
                     NOISE_WEIRDNESS, NOISE_PEAKS_AND_VALLEYS -> {
                    renderSettings.lastNoise = mode;
                    toggleNoise.selected = true;
                    noiseCycleButton.active = true;
                }
            }
            renderSettings.mode = mode;
        }
        // Invalidate the render cache so the preview re-renders with the new mode.
        // Without this, the render-skip optimization sees an unchanged center and
        // write counter, so it reuses stale cached data from the previous mode.
        previewDisplay.invalidateRenderCache();
        // The new mode reads a different storage flag (e.g. FLAG_INTERSECT for the
        // y-intersections view), and that layer is only written while a range pass
        // runs with its feature toggle enabled.  Clear the WorkManager dedup guard
        // so the next frame re-issues the viewport even though its range is
        // unchanged; queueForLevel skips completed chunks, so only the missing
        // layer gets sampled.  Without this, a view whose layer was never sampled
        // here renders permanently black: the empty sections render as 0xFF000000
        // and the frozen write counter keeps re-drawing that black frame.
        workManager.resetQueuedRange();
    }

    /** Explicit or lifecycle source check; never called by tick or rendering. */
    public synchronized void requestSourcePackReload() {
        if (closed || inhibitUpdates || !dataProvider.checksSourcePacks()) return;
        requestedSourceCheck++;
        scheduleSourcePackCheck();
    }

    private synchronized void scheduleSourcePackCheck() {
        if (closed || inhibitUpdates || requestedSourceCheck == lastAttemptedSourceCheck
                || pendingSourcePackCheck != null || isUpdating) return;
        pendingSourcePackCheck = reloadExecutor.schedule(() -> minecraft.execute(() -> {
            synchronized (PreviewContainer.this) {
                pendingSourcePackCheck = null;
                if (!closed && !inhibitUpdates && !isUpdating && requestedSourceCheck != lastAttemptedSourceCheck) {
                    updateSettings();
                }
            }
        }), 50, TimeUnit.MILLISECONDS);
    }

    synchronized void updateSettings() {
        if (inhibitUpdates || closed) {
            return;
        }
        inhibitUpdates = true;
        try {
            final int revision;
            synchronized (reloadRevision) {
                if (closed) return;
                revision = reloadRevision.incrementAndGet();
                isUpdating = true;
                PreviewSetupProgress.begin();
            }
            long sourceCheck = requestedSourceCheck;
            boolean checkSource = sourceCheck != consumedSourceCheck;
            try {
                preparedSamplingInputs = samplingInputs();
                var preparation = dataProvider.previewPreparation(checkSource,
                        () -> !closed && reloadRevision.get() == revision);
                submitSetup(reloadExecutor, () -> {
                    if (reloadRevision.get() != revision || closed) return null;
                    return preparation.get();
                }).thenCompose(prepared -> {
                    if (prepared == null) return CompletableFuture.completedFuture(null);
                    // Attach cleanup outside the render continuation: executor rejection,
                    // supersession and a synchronous setup failure must all release the lease.
                    return submitSetup(minecraft, () -> beginSettingsUpdate(prepared, revision))
                            .thenCompose(setup -> setup)
                            .whenComplete((ignored, failure) -> closePrepared(prepared, failure));
                }).whenComplete((ignored, failure) -> finishReload(revision, sourceCheck, failure));
            } catch (RuntimeException | Error failed) {
                finishReload(revision, sourceCheck, failed);
                if (failed instanceof Error error) throw error;
            }
        } finally {
            inhibitUpdates = false;
        }
    }

    private static void closePrepared(PreparedPreviewContext prepared, @Nullable Throwable failure) {
        try { prepared.close(); }
        catch (RuntimeException cleanup) {
            if (failure == null) throw cleanup;
            failure.addSuppressed(cleanup);
        }
    }

    private void finishReload(int revision, long sourceCheck, @Nullable Throwable failure) {
        synchronized (reloadRevision) {
            if (closed || reloadRevision.get() != revision) return;
            setupFailed = failure != null;
            isUpdating = false;
            PreviewSetupProgress.end();
        }
        if (failure != null) LOGGER.error("Preview setup failed", failure);
        minecraft.execute(() -> {
            synchronized (PreviewContainer.this) {
                if (closed || reloadRevision.get() != revision) return;
                // Keep a failed check pending for the next real update, but do not
                // schedule immediate retries. A superseded chain consumes nothing.
                lastAttemptedSourceCheck = sourceCheck;
                if (failure == null) consumedSourceCheck = sourceCheck;
                scheduleSourcePackCheck();
            }
        });
    }

    /** Codec includes legacy_custom_options, not just seed and the two booleans. */
    static Object setupWorldOptionsToken(WorldOptions options) {
        return WorldOptions.CODEC.codec().encodeStart(com.mojang.serialization.JsonOps.INSTANCE, options).getOrThrow(false, LOGGER::error);
    }

    /**
     * Everything a setup rebuild consumes: the worldgen context content (seed,
     * datapacks, feature flags, world preset — via the provider's structural
     * fingerprint and the data configuration), the selected dimension, the
     * sampling stride, and the config fields that define the sampled data's
     * identity.  Pure render options deliberately stay out — they change
     * without touching the sampling infrastructure; per-queue sampling toggles
     * (structures/heightmap/intersections) are covered by
     * applySamplingFeatureToggles and need no rebuild.  Both the skip check
     * and the post-setup store call this, so values the setup normalizes
     * (colorMap fallback, height-range validation, dimension auto-select) are
     * captured as stored.
     *
     * <p>The noise terrain overlay widens height sampling to the noise floor.
     */
    private Object computeSetupInputs(PreparedPreviewContext prepared) {
        WorldCreationContext wcContext = prepared.context();
        return java.util.Arrays.asList(
                setupWorldOptionsToken(dataProvider.worldOptions(wcContext)),
                prepared.structuralFingerprint(),
                prepared.runtimeInputs() == null ? null : prepared.runtimeInputs().selectedPackIds(),
                dataConfigurationToken(dataProvider.worldDataConfiguration(wcContext)),
                samplingInputs()
        );
    }

    private Object samplingInputs() {
        return Arrays.asList(
                renderSettings.dimension,
                renderSettings.quartStride(),
                renderSettings.samplerType,
                cfg.enableCompression,
                cfg.colorMap,
                cfg.heightmapMinY,
                cfg.heightmapMaxY,
                cfg.numThreads(),
                cfg.buildFullVertChunk,
                cfg.storeNoiseSamples,
                cfg.onlySampleInVisualRange,
                cfg.noiseTerrainOverlay
        );
    }

    private static Object dataConfigurationToken(WorldDataConfiguration config) {
        return List.of(List.copyOf(config.dataPacks().getEnabled()), List.copyOf(config.dataPacks().getDisabled()),
                config.enabledFeatures());
    }

    /**
     * Snapshot of everything the background worldgen build needs, captured on
     * the render thread so the background task never has to touch client-only
     * providers.
     */
    private record PendingSetup(
            PreparedPreviewContext prepared,
            PreviewData data,
            WorldOptions worldOptions,
            WorldDataConfiguration dataConfiguration,
            Registry<Biome> biomeRegistry,
            Registry<Structure> structureRegistry,
            LevelStem levelStem,
            LayeredRegistryAccess<RegistryLayer> registryAccess,
            Proxy proxy,
            @Nullable Path tempDataPackDir,
            @Nullable MinecraftServer server,
            int revision
    ) {
    }

    /**
     * Render-thread half of a setup: the cheap preparation, then the expensive
     * runtime build handed to {@link #startWorldgenSetup(PendingSetup)}.
     *
     * <p>Returns the future of the <b>whole</b> sequence, including the final
     * render-thread continuation.  Building the preview runtime takes seconds
     * on a modded instance (datapack copy + resource reload + dummy server),
     * so it must not run on the render thread: doing so froze the window on a
     * black frame with a static "initializing" label.  Off-thread, the overlay
     * keeps drawing and can show the current stage and elapsed time.</p>
     */
    private CompletableFuture<Void> beginSettingsUpdate(PreparedPreviewContext prepared, int revision) {
        WorldCreationContext wcContext = prepared.context();
        if (reloadRevision.get() > revision || closed) {
            return CompletableFuture.completedFuture(null);
        }
        LOGGER.info("[WP-Update] beginSettingsUpdate start: wcContext={}", wcContext != null ? "non-null" : "null");
        updateSeedAndConfigUI();

        // Fingerprint gate: when nothing a setup consumes has changed since the
        // last completed one (a config save or a listener firing right after
        // startup), re-running the rebuild would cancel the WorkManager,
        // discard every completed work result and recreate the sampling
        // infrastructure for nothing.  The liveness check keeps the
        // conservative full path for torn-down states (cancel/suspend), where
        // a rebuild is exactly what the caller needs.  The toggles are
        // re-applied because they are not part of the fingerprint: they are
        // per-queue decisions, not data identity.
        final Object setupInputs = computeSetupInputs(prepared);
        if (setupInputs.equals(lastSetupInputs)
                && workManager.isSetup() && workManager.previewStorage() != null) {
            LOGGER.info("[WP-Update] updateSettings skipped: setup inputs unchanged");
            applySamplingFeatureToggles();
            return CompletableFuture.completedFuture(null);
        }

        PreviewSetupProgress.stage(PreviewSetupProgress.Stage.PREPARING);
        WorldDataConfiguration worldDataConfiguration = dataProvider.worldDataConfiguration(wcContext);
        Registry<Biome> biomeRegistry = dataProvider.registryAccess(wcContext).registryOrThrow(Registries.BIOME);
        Registry<Structure> strucutreRegistry = dataProvider.registryAccess(wcContext).registryOrThrow(Registries.STRUCTURE);
        levelStemRegistry = dataProvider.levelStemRegistry(wcContext);
        levelStemKeys = levelStemRegistry.keySet().stream().sorted(Comparator.comparing(Object::toString)).toList();

        // Now that the level stem keys are loaded, allow the user to go into properties!
        settings.active = true;
        openAnalysis.active = true;
        if (renderSettings.dimension == null || !levelStemRegistry.containsKey(renderSettings.dimension)) {
            if (levelStemRegistry.containsKey(LevelStem.OVERWORLD)) {
                renderSettings.dimension = LevelStem.OVERWORLD.location();
            } else {
                renderSettings.dimension = levelStemRegistry.keySet().iterator().next();
            }
        }
        LevelStem levelStem = levelStemRegistry.get(renderSettings.dimension);

        Set<ResourceLocation> caveBiomes = SidebarEntryFactory.collectCaveBiomes(biomeRegistry);
        Set<ResourceLocation> allKnownBiomes = SidebarEntryFactory.collectKnownBiomes(biomeRegistry, levelStem);

        previewData = previewMappingData.generateMapData(
                allKnownBiomes,
                caveBiomes,
                strucutreRegistry.keySet(),
                StreamSupport.stream(strucutreRegistry.getTagOrEmpty(DISPLAY_BY_DEFAULT).spliterator(), false)
                        .map(x -> x.unwrapKey().orElseThrow().location())
                        .collect(Collectors.toSet())
        );

        // Check whether we have a valid colormap stored
        ColorMap colorMap = previewData.colorMaps().get(cfg.colorMap);
        if (colorMap == null) {
            cfg.colorMap = "world_preview:inferno";
        }

        LayeredRegistryAccess<RegistryLayer> layeredRegistryAccess = dataProvider.layeredRegistryAccess(wcContext);
        final PendingSetup pending = new PendingSetup(
                prepared,
                previewData,
                dataProvider.worldOptions(wcContext),
                worldDataConfiguration,
                biomeRegistry,
                strucutreRegistry,
                levelStem,
                layeredRegistryAccess,
                minecraft.getProxy(),
                prepared.runtimeInputs() == null ? dataProvider.tempDataPackDir() : null,
                dataProvider.minecraftServer(),
                revision
        );
        preparedSamplingInputs = samplingInputs();
        return startWorldgenSetup(pending);
    }

    /**
     * Background half: tears down the old worldgen state and builds the new
     * runtime, then hops back to the render thread for the parts that touch
     * the UI ({@code postChangeWorldGenState} may change screens) and the
     * remaining widget/list updates.
     *
     * <p>The executor is the server pool when the loader provides one — some
     * Forge mods require server setup to run there so {@code EffectiveSide}
     * reports the server side — and the reload executor otherwise.</p>
     */
    private CompletableFuture<Void> startWorldgenSetup(PendingSetup pending) {
        // World-scoped background tasks and their captured context snapshots
        // are about to be invalidated: cancel exports/searches and detach the
        // analysis session BEFORE the old worldgen context is torn down, so
        // stale work can neither run on nor write into the new world.
        lastSetupInputs = null; // a partially installed world must never satisfy a later reuse check
        invalidateWorldScopedTasks();
        cancelIdleWorldgen();

        final Executor executor = serverThreadPoolExecutor != null
                ? serverThreadPoolExecutor
                : reloadExecutor;
        var runtimeSetup = PreviewRuntimeCache.get().beginSetup();
        var accepted = submitSetup(executor, () -> {
            synchronized (workManager) {
                synchronized (runtimeBuildGuard) {
                    if (closed || reloadRevision.get() != pending.revision() || runtimeBuilding) return false;
                    runtimeBuilding = true;
                }
                Throwable buildFailure = null;
                try {
                    workManager.changeWorldGenState(pending.levelStem(), pending.registryAccess(), pending.data(),
                            pending.worldOptions(), pending.dataConfiguration(), dataProvider, pending.proxy(),
                            pending.tempDataPackDir(), pending.server(), pending.prepared().runtimeInputs(), runtimeSetup);
                    return true;
                } catch (RuntimeException | Error e) {
                    buildFailure = e;
                    throw e;
                } finally {
                    boolean drainOnClose;
                    synchronized (runtimeBuildGuard) {
                        drainOnClose = closed;
                        if (!drainOnClose) runtimeBuilding = false;
                    }
                    if (drainOnClose) {
                        try { workManager.cancel(); }
                        catch (RuntimeException cleanup) {
                            if (buildFailure == null) throw cleanup;
                            buildFailure.addSuppressed(cleanup);
                        } finally {
                            synchronized (runtimeBuildGuard) {
                                runtimeBuilding = false;
                            }
                        }
                    }
                }
            }
        }).thenCompose(built -> {
            if (!built) return CompletableFuture.completedFuture(false);
            return submitSetup(minecraft, () -> {
                if (closed || reloadRevision.get() != pending.revision() || !workManager.hasRuntimeSetup(runtimeSetup)) return false;
                workManager.postChangeWorldGenState();
                if (closed || reloadRevision.get() != pending.revision() || !workManager.hasRuntimeSetup(runtimeSetup)) return false;
                finishSettingsUpdate(pending);
                Object successfulInputs = computeSetupInputs(pending.prepared());
                return acceptRuntimeSetup(reloadRevision, pending.revision(), () -> closed, () -> {
                    if (!workManager.acceptRuntimeSetup(runtimeSetup)) return false;
                    lastSetupInputs = successfulInputs;
                    return true;
                });
            });
        });
        return accepted.handle((committed, failure) -> {
            runtimeSetup.close(); // noop after acceptance; otherwise retires only the private owner
            if (Boolean.TRUE.equals(committed)) return CompletableFuture.<Void>completedFuture(null);
            return discardRuntimeSetup(executor, runtimeSetup).handle((ignored, cleanup) -> {
                if (failure != null) {
                    if (cleanup != null && cleanup != failure) failure.addSuppressed(cleanup);
                    throw new java.util.concurrent.CompletionException(failure);
                }
                if (cleanup != null) throw new java.util.concurrent.CompletionException(cleanup);
                return (Void) null;
            });
        }).thenCompose(done -> done);
    }

    /** Close and revision advancement use this same monitor. No loading or teardown under it. */
    static boolean acceptRuntimeSetup(AtomicInteger current, int revision, java.util.function.BooleanSupplier closed,
                                      java.util.function.BooleanSupplier accept) {
        synchronized (current) {
            if (closed.getAsBoolean() || current.get() != revision) return false;
            return accept.getAsBoolean();
        }
    }

    /** A stale completion may release its own sampler, never one installed by its successor. */
    private CompletableFuture<Void> discardRuntimeSetup(Executor executor, PreviewRuntimeCache.Setup setup) {
        if (closed) return CompletableFuture.completedFuture(null);
        return submitSetup(executor, () -> {
            synchronized (workManager) {
                synchronized (runtimeBuildGuard) {
                    if (closed || runtimeBuilding || !workManager.hasRuntimeSetup(setup)) return (Void) null;
                    runtimeBuilding = true;
                }
                try { workManager.cancel(); }
                finally { synchronized (runtimeBuildGuard) { runtimeBuilding = false; } }
                return (Void) null;
            }
        });
    }

    /** A running setup cleans up after its actual drain; do not tear it down concurrently. */
    private void cancelIdleWorldgen() {
        synchronized (runtimeBuildGuard) {
            if (runtimeBuilding) return;
            runtimeBuilding = true;
        }
        try { workManager.cancel(); }
        finally { synchronized (runtimeBuildGuard) { runtimeBuilding = false; } }
    }

    /** Render-thread tail of a setup: everything that touches widgets or lists. */
    private void finishSettingsUpdate(PendingSetup pending) {
        setupSearchContext();
        queueEarlyPreviewRange();
        // Run biome entry building and icon loading in parallel to reduce
        // total initialization time.  buildBiomeEntries() must run on the
        // main thread (it updates UI lists), but loadAllIcons() is I/O-bound
        // and safe to run on a virtual thread.  We then wait for icons to
        // finish before buildStructureEntries() which needs them.
        java.util.concurrent.Future<?> iconFuture;
        java.util.concurrent.ExecutorService vthreadExecutor = java.util.concurrent.Executors.newCachedThreadPool();
        try {
            iconFuture = vthreadExecutor.submit(() ->
                    icons.loadAll(minecraft.getResourceManager(), workManager.sampleResourceManager(), previewData));
            // buildBiomeEntries runs on the current (main) thread while icons
            // load in parallel.
            buildBiomeEntries(pending.biomeRegistry());
        } finally {
            vthreadExecutor.shutdown();
        }
        // Wait for icon loading to complete
        try {
            iconFuture.get();
        } catch (Exception e) {
            LOGGER.warn("Parallel icon loading failed, falling back", e);
            // Ensure icons are at least initialized even if parallel load failed
            if (icons.structureIcons() == null) {
                icons.loadAll(minecraft.getResourceManager(), workManager.sampleResourceManager(), previewData);
            }
        }
        buildStructureEntries(pending.structureRegistry(), pending.registryAccess());
        applySamplingFeatureToggles();

        previewDisplay.reloadData();
        previewDisplay.invalidateRenderCache();
        previewDisplay.setSelectedBiomeId((short) -1);
        previewDisplay.setHighlightCaves(false);
        previewDisplay.resetGenerationTimer();
        toggleCaves.selected = false;
        LOGGER.info("[WP-Update] setup UI prepared: previewStorage={}", workManager.previewStorage() != null);
    }

    private void updateSeedAndConfigUI() {
        saveSeed.active = !dataProvider.seed().isEmpty() && !cfg.savedSeeds.contains(dataProvider.seed());
        seedEdit.setValue(dataProvider.seed());
        if (!seedEdit.isFocused()) {
            seedEdit.setCursorPosition(0);
            // 1.20.1: setCursorPosition leaves highlightPos at the old end of
            // text, which paints the entire value as selected; collapse it.
            seedEdit.setHighlightPos(0);
        }

        // Range validation
        if (cfg.heightmapMinY == cfg.heightmapMaxY) {
            cfg.heightmapMaxY++;
        } else if (cfg.heightmapMaxY < cfg.heightmapMinY) {
            int tmp = cfg.heightmapMaxY;
            cfg.heightmapMaxY = cfg.heightmapMinY;
            cfg.heightmapMinY = tmp;
        }
    }



    /**
     * Cancels every background task bound to the outgoing worldgen context and
     * drops its captured snapshots (sampler factories). Called on every world
     * identity change, before the old context is cancelled.
     */
    private void invalidateWorldScopedTasks() {
        previewDisplay.clearLocationMarker();
        // Drop the stale factories first so no new task can capture them.
        terrainExport.invalidate();
        seedSearch.clearFactory();
        samplerContextEpoch = -1;
        structureProbes.invalidate();
        seedSearch.cancel();
        closeActiveAnalysisSession();
        lastAnalysisRegion = null;
    }

    /**
     * Region selected on the analysis screen, kept after that screen closes so
     * the terrain export it hands off (and any later export) still knows where
     * the user was working. Derived from the worldgen, so cleared on switches.
     */
    @Nullable
    private Region lastAnalysisRegion;

    public @Nullable Region lastAnalysisRegion() {
        return lastAnalysisRegion;
    }

    public void setLastAnalysisRegion(@Nullable Region region) {
        this.lastAnalysisRegion = region;
    }

    /**
     * Analytic nearest-structure probe for the current preview seed: pure
     * worldgen math (the vanilla /locate placement pipeline), no storage and
     * no server infrastructure, so it is safe to call on the render thread
     * when the analysis screen opens. The backing sampler is built lazily,
     * cached per worldgen epoch, and dropped on world switches.
     *
     * @return found structure id to its located position (ids that could not
     *         be located within the distance cap are simply omitted), or
     *         {@code null} when probing is unavailable — no live worldgen
     *         context, or the probe sampler could not be built
     */
    public @Nullable Map<ResourceLocation, BlockPos> probeNearestStructures(Set<ResourceLocation> types, BlockPos anchor, int maxDistanceBlocks) {
        return structureProbes.probeNearest(types, anchor, maxDistanceBlocks);
    }

    /** Closes and forgets the currently owned analysis session, if any. */
    private void closeActiveAnalysisSession() {
        AnalysisSession session = activeAnalysisSession;
        activeAnalysisSession = null;
        activeAnalysisSessionEpoch = -1;
        if (session != null) {
            try {
                session.close();
            } catch (Throwable ignored) {
                // Never block world switches on session cleanup.
            }
        }
    }

    /**
     * Closes the current analysis session and opens a fresh one for the given
     * request, stamping the worldgen epoch of the new session so later screen
     * opens can re-attach to it.
     *
     * @return the new session, or {@code null} when the work manager is not
     *         set up or the session could not be opened
     */
    public @Nullable AnalysisSession restartAnalysisSession(AnalysisRequest request) {
        if (!workManager.isSetup()) return null;
        try {
            closeActiveAnalysisSession();
            AnalysisSession session = workManager.openAnalysisSession(request);
            activeAnalysisSession = session;
            activeAnalysisSessionEpoch = workManager.epoch();
            return session;
        } catch (RuntimeException e) {
            LOGGER.warn("Failed to restart analysis session for region {}", request.region(), e);
            closeActiveAnalysisSession();
            return null;
        }
    }

    /**
     * Sea level of the current worldgen context, for reference lines in the
     * analysis screen. {@code null} when there is no live worldgen context or
     * the sea level cannot be derived (e.g. non-noise generators).
     */
    public @Nullable Integer analysisSeaLevel() {
        WorldgenContext context = workManager.worldgenContext();
        return context != null ? AnalysisSession.deriveSeaLevel(context) : null;
    }

    private void setupSearchContext() {
        if (workManager.worldgenContext() == null) return;
        var worldgenContext = workManager.worldgenContext();

        // Extract shared components to avoid full server infra per seed
        final var biomeSource = worldgenContext.biomeSource();
        final var chunkGenerator = worldgenContext.chunkGenerator();
        // compositeAccess() returns RegistryAccess.Frozen, supports lookupOrThrow
        final var compositeRegistryAccess = worldgenContext.registryAccess().compositeAccess();

        // Structure probing (vanilla /locate core) is optional infrastructure:
        // when the template manager cannot be built, structure criteria fail cleanly.
        final var probeRegistries = new caeruleusTait.world.preview.backend.analysis.LightweightSeedSampler.RegistryAccessBundle(
                compositeRegistryAccess,
                compositeRegistryAccess.lookupOrThrow(net.minecraft.core.registries.Registries.STRUCTURE),
                compositeRegistryAccess.lookupOrThrow(net.minecraft.core.registries.Registries.STRUCTURE_SET));
        net.minecraft.world.level.LevelHeightAccessor probeHeight;
        net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplateManager probeTemplates;
        try {
            // Reuse the WorkManager-owned SampleUtils: it already carries the
            // template manager and height accessor for this worldgen context.
            var sampleUtils = worldgenContext.createSampleUtils();
            probeHeight = sampleUtils.levelHeightAccessor();
            probeTemplates = sampleUtils.structureTemplateManager();
        } catch (Exception e) {
            LOGGER.warn("Structure probing disabled: failed to obtain structure template manager", e);
            probeHeight = net.minecraft.world.level.LevelHeightAccessor.create(
                    worldgenContext.dimensionType().minY(), worldgenContext.dimensionType().height());
            probeTemplates = null;
        }
        final var probeRegistriesFinal = probeRegistries;
        final var probeHeightFinal = probeHeight;
        final var probeTemplatesFinal = probeTemplates;

        seedSearch.setFactory(seed -> {
            // Create lightweight RandomState per seed, no DummyMinecraftServer needed
            net.minecraft.world.level.levelgen.RandomState randomState;
            if (chunkGenerator instanceof net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator noiseBasedChunkGenerator) {
                randomState = net.minecraft.world.level.levelgen.RandomState.create(
                    noiseBasedChunkGenerator.generatorSettings().value(),
                    compositeRegistryAccess.lookupOrThrow(net.minecraft.core.registries.Registries.NOISE),
                    seed
                );
            } else {
                randomState = net.minecraft.world.level.levelgen.RandomState.create(
                    net.minecraft.world.level.levelgen.NoiseGeneratorSettings.dummy(),
                    compositeRegistryAccess.lookupOrThrow(net.minecraft.core.registries.Registries.NOISE),
                    seed
                );
            }

            return new caeruleusTait.world.preview.backend.analysis.LightweightSeedSampler(
                    biomeSource, chunkGenerator, probeRegistriesFinal, randomState, seed, probeHeightFinal, probeTemplatesFinal);
        });

        final var exportSampleUtils = workManager.sampleUtils();
        final var terrainRandomState = exportSampleUtils.randomState();
        final var terrainSampler = terrainRandomState.sampler();
        // The export layer is chosen per export (the preview center's Y at
        // start time, spec.exportY), so only the quart-space resolver query
        // is captured here.
        final TerrainExportGateway.NoiseBiomeQuery terrainExportNoise = (quartX, quartY, quartZ) ->
            biomeSource.getNoiseBiome(
                quartX,
                quartY,
                quartZ,
                terrainSampler);

        // Live height sampler for the same seed. Only a noise-based generator
        // exposes the settings and fluid picker the noise chunk needs; other
        // generators keep the storage-backed probe (and the estimate beyond it).
        final TerrainMapExporter.HeightProbe terrainExportHeight;
        if (chunkGenerator instanceof net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator noiseGenerator) {
            terrainExportHeight = new caeruleusTait.world.preview.backend.export.NoiseHeightSampler(
                    noiseGenerator.generatorSettings().value(),
                    terrainRandomState,
                    noiseGenerator,
                    worldgenContext.dimensionType().minY(),
                    worldgenContext.dimensionType().minY() + worldgenContext.dimensionType().height() - 1,
                    () -> exportSampleUtils == null ? null : exportSampleUtils.gpuHeightScan());
        } else {
            terrainExportHeight = null;
        }
        terrainExport.updateContext(terrainExportNoise, terrainExportHeight);

        // Remember which worldgen epoch these snapshots belong to; background
        // tasks started later verify this before they run or publish.
        samplerContextEpoch = workManager.epoch();
    }

    public void onBiomeRightClick(BiomesList.BiomeEntry entry) {
        if (seedSearch.isRunning()) {
            seedSearch.cancel();
        }
        openSeedSearchScreen(entry, null, true);
    }

    /** Immutable snapshot of the current viewport sampling parameters. */
    public record SeedSearchViewport(
            String dimension,
            BlockPos center,
            int viewMinX,
            int viewMaxX,
            int viewMinZ,
            int viewMaxZ,
            int sampleStep,
            String contextFingerprint
    ) {}

    /** Captures the current viewport so search requests survive camera moves. */
    public SeedSearchViewport currentSearchViewport() {
        var center = previewDisplay.center();
        var blockScale = renderSettings.toScaleSpec().blockScale();
        int halfW = (int) (previewDisplay.getTexWidth() * blockScale / 2.0);
        int halfH = (int) (previewDisplay.getTexHeight() * blockScale / 2.0);
        var worldgenContext = workManager.worldgenContext();
        return new SeedSearchViewport(
                worldgenContext != null ? worldgenContext.dimension() : "",
                center,
                center.getX() - halfW, center.getX() + halfW,
                center.getZ() - halfH, center.getZ() + halfH,
                renderSettings.quartStride() * 4,
                worldgenContext != null ? worldgenContext.fingerprint() : ""
        );
    }

    /** Whether a seed search is currently running. */
    public boolean isSeedSearchRunning() {
        return seedSearch.isRunning();
    }

    /** Cancels the running seed search, if any. */
    public void cancelSeedSearch() {
        seedSearch.cancel();
    }

    /**
     * Starts an advanced (multi-criteria) seed search. The search runs in the
     * background; its callbacks can be re-targeted to another screen later via
     * {@link #reattachSeedSearchListener(Consumer, Consumer)}.
     *
     * @param criteriaLabel label stored alongside the latest result so a
     *                      reopened screen can display it
     * @return false when the search context is missing or a search is running
     */
    public boolean startSeedSearch(
            SeedSearchRequest request,
            String criteriaLabel,
            java.util.function.Consumer<SeedSearchResult> onComplete,
            java.util.function.Consumer<Integer> onProgress
    ) {
        return startSeedSearch(request, criteriaLabel, result -> { }, onComplete, onProgress);
    }

    /** Completion effects are run-owned; reattaching replaces only the UI observers. */
    boolean startSeedSearch(
            SeedSearchRequest request,
            String criteriaLabel,
            Consumer<SeedSearchResult> onFinished,
            Consumer<SeedSearchResult> onComplete,
            Consumer<Integer> onProgress
    ) {
        return seedSearch.start(request, criteriaLabel,
                result -> {
                    try {
                        onFinished.accept(result);
                    } finally {
                        announceSeedSearchResult(result);
                    }
                }, onComplete, onProgress);
    }

    /** Immutable parameters of the latest accepted run, including an in-progress search. */
    @Nullable
    SeedSearchCoordinator.SearchMetadata seedSearchMetadata() {
        return seedSearch.metadata();
    }

    /**
     * Mirrors a finished background seed search onto the map.
     *
     * <p>A manual search returns to the preview immediately, so the screen that
     * registered the callback is closed by the time the result arrives: without
     * this the player never learns that a result landed until they reopen the
     * screen. Failures stay silent because the search screen reports them.
     */
    private void announceSeedSearchResult(SeedSearchResult result) {
        final PreviewDisplay display = previewDisplay();
        if (display == null) {
            return;
        }
        if (result instanceof SeedSearchResult.Hit hit) {
            display.showHud(Component.translatable("world_preview.search.found", hit.seed()));
        } else if (result instanceof SeedSearchResult.Multiple multiple && !multiple.isEmpty()) {
            display.showHud(Component.translatable("world_preview.search.found",
                    multiple.hits().get(0).seed()));
        }
    }

    /** Makes the given listener the target of the running search's progress/completion callbacks. */
    public void reattachSeedSearchListener(
            java.util.function.Consumer<SeedSearchResult> onComplete,
            java.util.function.Consumer<Integer> onProgress
    ) {
        seedSearch.reattach(onComplete, onProgress);
    }

    /** The most recent completed seed search result, or null before the first completion. */
    @Nullable
    public SeedSearchResult lastSeedSearchResult() {
        return seedSearch.lastResult();
    }

    /** The criteria label stored alongside {@link #lastSeedSearchResult()}, or null. */
    @Nullable
    public String lastSeedSearchCriteria() {
        return seedSearch.lastCriteria();
    }

    /** Player-anchored initial center for the next open, set by the in-game preview screen (opt-in). */
    @Nullable
    private BlockPos initialCenterOverride;

    /** Anchors the preview's initial center on the given position for the next open ("open at player"). */
    public void setInitialCenterOverride(@Nullable BlockPos pos) {
        initialCenterOverride = pos;
    }

    /** The session-level advanced search options edited by the seed search screens. */
    public SeedSearchOptions seedSearchOptions() {
        return seedSearchOptions;
    }

    private void queueEarlyPreviewRange() {
        // Early queue: start sampling the center region immediately so the
        // worker threads are busy while we set up the rest of the GUI. The
        // center itself only resets when it was never placed: a persisted
        // position (or the opt-in player anchor) survives reopening.
        if (initialCenterOverride != null) {
            renderSettings.centerOn(initialCenterOverride);
            initialCenterOverride = null;
        } else if (!renderSettings.centerInitialized) {
            renderSettings.resetCenter();
        }
        // Invalidate the render cache and queued-range guard so the next
        // render frame sees a genuinely fresh center and re-uploads new data.
        // Without this, lastQueuedRange still holds the previous drag range,
        // causing queueGeneration() to return early and the preview stays black.
        previewDisplay.invalidateRenderCache();
        // Fill the first viewport through the coarse tier (one biome sample per
        // chunk) so the map appears at ~1/16 of the full-resolution cost; the
        // display switches back to full resolution as soon as that pass drains.
        previewDisplay.beginInitialCoarseFill();
        if (lastScreenRectangle == null) {
            // Display not laid out yet (tab never opened): texWidth/texHeight
            // are still the 100x100 constructor defaults, so a range computed
            // now would be the wrong size and get cancelled wholesale by the
            // real viewport's first queue pass.  The first render frame queues
            // the actual viewport instead (throttle.needsInitialQueue).
            return;
        }
        final BlockPos earlyCenter = renderSettings.center();
        final double earlyScale = renderSettings.toScaleSpec().blockScale();
        // Use getTexWidth()/getTexHeight() so the early-queue range matches
        // the range computed by queueGeneration() (which uses texWidth/texHeight
        // via currentMapping()).  Previously this used getWidth()*guiScale,
        // which differed from texWidth before setSize() was called, causing
        // a range mismatch that triggered unnecessary batch cancellation.
        final int earlyW = previewDisplay.getTexWidth();
        final int earlyH = previewDisplay.getTexHeight();
        final BlockPos earlyTopLeft = new BlockPos(
                earlyCenter.getX() - (int)(earlyW * earlyScale / 2.0) - 1,
                earlyCenter.getY(),
                earlyCenter.getZ() - (int)(earlyH * earlyScale / 2.0) - 1
        );
        final BlockPos earlyBotRight = new BlockPos(
                earlyCenter.getX() + (int)(earlyW * earlyScale / 2.0) + 1,
                earlyCenter.getY(),
                earlyCenter.getZ() + (int)(earlyH * earlyScale / 2.0) + 1
        );
        workManager.queueRange(earlyTopLeft, earlyBotRight);
    }

    private void buildBiomeEntries(Registry<Biome> biomeRegistry) {
        allBiomes = SidebarEntryFactory.buildBiomeEntries(biomesList, worldPreview, previewData, biomeRegistry);
        biomesList.replaceEntries(Arrays.asList(allBiomes));
        biomesList.setSelected(null);
    }

    private void buildStructureEntries(Registry<Structure> strucutreRegistry,
                                       LayeredRegistryAccess<RegistryLayer> layeredRegistryAccess) {
        final var oldEntries = allStructures;
        allStructures = SidebarEntryFactory.buildStructureEntries(structuresList, worldPreview, previewData,
                icons.structureIcons(), strucutreRegistry, layeredRegistryAccess);
        structuresList.replaceEntries(new ArrayList<>());
        closeStructureEntryTextures(oldEntries);
    }

    private static void closeStructureEntryTextures(@Nullable StructuresList.StructureEntry[] entries) {
        if (entries != null) {
            caeruleusTait.world.preview.client.gui.ResourceCleanup.forEach(
                    entries, StructuresList.StructureEntry::closeIconTexture);
        }
    }

    private void applySamplingFeatureToggles() {
        // These toggles only change provisional sampling demand. Requeue the
        // retained storage rather than rebuilding the worldgen runtime, even
        // when this is reached via the unchanged-setup fingerprint fast path.
        final boolean estimateTogglesChanged = samplingFeaturesApplied
                && (appliedSurfaceEstimateFill != cfg.surfaceEstimateFill
                || appliedSurfaceEstimateBiomeView != cfg.surfaceEstimateBiomeView);
        samplingFeaturesApplied = true;
        appliedSurfaceEstimateFill = cfg.surfaceEstimateFill;
        appliedSurfaceEstimateBiomeView = cfg.surfaceEstimateBiomeView;
        if (estimateTogglesChanged) {
            workManager.resetQueuedRange();
            previewDisplay.invalidateRenderCache();
        }

        // Finalize the GUI
        // (renderSettings.resetCenter() already called earlier for early queue)

        if (cfg.sampleStructures) {
            toggleShowStructures.active = true;
            toggleShowStructures.setTooltip(Tooltip.create(BTN_TOGGLE_STRUCTURES));
        } else {
            toggleShowStructures.active = false;
            toggleShowStructures.setTooltip(Tooltip.create(BTN_TOGGLE_STRUCTURES_DISABLED));
        }

        // noiseTerrainOverlay forces height sampling on its own (the overlay
        // needs a terrain reference), so the heightmap view must follow it --
        // otherwise the paid-for height data is sampled but unreachable.
        if (cfg.sampleHeightmap || cfg.noiseTerrainOverlay) {
            toggleHeightmap.active = true;
            toggleHeightmap.setTooltip(Tooltip.create(BTN_TOGGLE_HEIGHTMAP));
        } else {
            toggleHeightmap.active = false;
            toggleHeightmap.setTooltip(Tooltip.create(BTN_TOGGLE_HEIGHTMAP_DISABLED));
            renderSettings.mode = renderSettings.mode == HEIGHTMAP ? BIOMES : renderSettings.mode;
        }

        if (cfg.sampleIntersections) {
            toggleIntersections.active = true;
            toggleIntersections.setTooltip(Tooltip.create(BTN_TOGGLE_INTERSECT));
        } else {
            toggleIntersections.active = false;
            toggleIntersections.setTooltip(Tooltip.create(BTN_TOGGLE_INTERSECT_DISABLED));
            renderSettings.mode = renderSettings.mode == INTERSECTIONS ? BIOMES : renderSettings.mode;
        }

        if (cfg.storeNoiseSamples) {
            toggleNoise.active = true;
            toggleNoise.setTooltip(Tooltip.create(BTN_TOGGLE_NOISE));
        } else {
            toggleNoise.active = false;
            toggleNoise.setTooltip(Tooltip.create(BTN_TOGGLE_NOISE_DISABLED));
            renderSettings.mode = renderSettings.mode.isNoise() ? BIOMES : renderSettings.mode;
        }

        selectViewMode(renderSettings.mode);
    }

    @Override
    public void onVisibleBiomesChanged(Short2LongMap visibleBiomes) {
        long now = System.nanoTime();
        long elapsed = now - lastBiomesListUpdateNanos;
        if (elapsed >= BIOMES_LIST_MIN_INTERVAL_NANOS) {
            applyVisibleBiomes(visibleBiomes);
            return;
        }
        // Inside the coalesce window: remember the newest counts and schedule
        // one trailing flush so the final state is never dropped.
        if (closed) {
            return;
        }
        pendingVisibleBiomes = visibleBiomes;
        if (pendingBiomesListFlush == null || pendingBiomesListFlush.isDone()) {
            long delayMs = Math.max(1, (BIOMES_LIST_MIN_INTERVAL_NANOS - elapsed) / 1_000_000L);
            pendingBiomesListFlush = reloadExecutor.schedule(() -> minecraft.execute(() -> {
                // close() only cancels the outer schedule; an inner lambda
                // already queued on the main thread still runs. Guard at the
                // point of effect (same thread that runs close()).
                if (closed) {
                    return;
                }
                Short2LongMap pending = pendingVisibleBiomes;
                pendingVisibleBiomes = null;
                if (pending != null) {
                    applyVisibleBiomes(pending);
                }
            }), delayMs, TimeUnit.MILLISECONDS);
        }
    }

    private void applyVisibleBiomes(Short2LongMap visibleBiomes) {
        lastBiomesListUpdateNanos = System.nanoTime();
        pendingVisibleBiomes = null;
        // Update visible count for all biomes
        for (BiomesList.BiomeEntry biome : allBiomes) {
            long count = visibleBiomes.getOrDefault(biome.id(), 0L);
            biome.setVisibleCount(count);
        }
        // Show all biomes: visible by count desc, invisible by name asc
        List<BiomesList.BiomeEntry> res = Arrays.stream(allBiomes)
                .sorted(Comparator.<BiomesList.BiomeEntry, Boolean>comparing(b -> b.visibleCount() == 0)
                        .thenComparing((b1, b2) -> {
                            if (b1.visibleCount() == 0 && b2.visibleCount() == 0) {
                                // Invisible biomes sorted by name
                                return b1.name().compareToIgnoreCase(b2.name());
                            } else {
                                // Visible biomes by count desc
                                return Long.compare(b2.visibleCount(), b1.visibleCount());
                            }
                        }))
                .toList();
        biomesList.replaceEntries(res);
    }

    @Override
    public void onVisibleStructuresChanged(Short2LongMap visibleStructures) {
        List<StructuresList.StructureEntry> res = visibleStructures.short2LongEntrySet()
                .stream()
                .sorted(Comparator.comparing(Short2LongMap.Entry::getLongValue))
                .map(Short2LongMap.Entry::getShortKey)
                .map(x -> allStructures[x])
                .toList();

        structuresList.replaceEntries(res);
    }

    /**
     * Applies a seed change. Called on every keystroke of the seed edit box
     * and by the randomize/apply flows; the (expensive) world reload is
     * debounced so a burst of calls starts exactly one reload.
     */
    public void setSeed(String seed) {
        if (closed || !dataProvider.seedIsEditable()) return;
        if (pendingSeedEditCommit != null) {
            pendingSeedEditCommit.cancel(false);
            pendingSeedEditCommit = null;
        }
        // Typing back to the live seed also cancels the pending change. A task
        // already handed to the client thread must not commit an older edit.
        pendingSeedEditValue = Objects.equals(dataProvider.seed(), seed) ? null : seed;
        if (pendingSeedEditValue == null) return;
        pendingSeedEditCommit = reloadExecutor.schedule(
                () -> minecraft.execute(() -> {
                    if (Objects.equals(seed, pendingSeedEditValue)) commitSeedEdit();
                }),
                SEED_EDIT_DEBOUNCE_MS, TimeUnit.MILLISECONDS);
    }

    /**
     * Generates a fresh random string seed, applies it to the preview and
     * returns it so callers can sync their own seed edit boxes immediately
     * (the debounced commit only updates dataProvider.seed() ~300ms later).
     */
    public String randomizeSeed(Button btn) {
        String seed = randomSeedText();
        setSeed(seed);
        return seed;
    }

    static String randomSeedText() {
        UUID uuid = UUID.randomUUID();
        ByteBuffer bb = ByteBuffer.allocate(Long.BYTES * 2);
        bb.putLong(uuid.getMostSignificantBits());
        bb.putLong(uuid.getLeastSignificantBits());
        return Base64.getEncoder().encodeToString(bb.array()).substring(0, 16);
    }

    /**
     * Applies a pending debounced seed edit immediately instead of waiting out
     * the debounce window.  Used by the seed screen's save flow so the saved
     * seed is the one currently typed, not the previously applied one.
     */
    public void commitSeedEdit() {
        if (pendingSeedEditCommit != null) {
            pendingSeedEditCommit.cancel(false);
            pendingSeedEditCommit = null;
        }
        if (pendingSeedEditValue != null) {
            String seed = pendingSeedEditValue;
            pendingSeedEditValue = null;
            setSeedImmediate(seed);
        }
    }

    /** Saves the current seed into the config's savedSeeds list (deduplicated). */
    public void saveCurrentSeed(Button btn) {
        if (dataProvider.seed().isEmpty()) {
            return;
        }
        if (!cfg.savedSeeds.contains(dataProvider.seed())) {
            cfg.savedSeeds.add(dataProvider.seed());
            saveSeed.active = false;
            // Persist immediately: a crash before the host screen closes must
            // not lose the just-saved seed.
            worldPreview().saveConfig();
        }
    }

    public void deleteSeed(String seed) {
        if (cfg.savedSeeds.remove(seed)) {
            worldPreview().saveConfig();
        }
        // Deleting the current seed re-enables the seed bar's save button.
        saveSeed.active = !dataProvider.seed().isEmpty() && !cfg.savedSeeds.contains(dataProvider.seed());
    }

    private void setSeedImmediate(String seed) {
        if (closed || Objects.equals(dataProvider.seed(), seed) || !dataProvider.seedIsEditable()) {
            return;
        }

        boolean initialInhibitUpdates = inhibitUpdates;
        inhibitUpdates = true;
        try {
            dataProvider.updateSeed(seed);
        } finally {
            inhibitUpdates = initialInhibitUpdates;
        }
        updateSettings();
    }

    public void resetTabs() {
        tabManager.resetTabs();
    }

    // === A5: settings-round-trip suspend/resume ===

    /** Refreshes the structural snapshot from the current live settings. */
    public synchronized void markStructuralRebuildApplied() {
        structuralFullVertSnapshot = cfg.buildFullVertChunk;
        structuralStrideSnapshot = renderSettings.quartStride();
        structuralSamplerSnapshot = renderSettings.samplerType;
        structuralDimensionSnapshot = renderSettings.dimension;
        captureSamplingSnapshot();
    }

    /** Records the sampling inputs that force a rebuild when they change. */
    private void captureSamplingSnapshot() {
        structuralCompressionSnapshot = cfg.enableCompression;
        structuralThreadCountSnapshot = cfg.numThreads();
        structuralHeightmapMinSnapshot = cfg.heightmapMinY;
        structuralHeightmapMaxSnapshot = cfg.heightmapMaxY;
        structuralStoreNoiseSnapshot = cfg.storeNoiseSamples;
        structuralOnlyVisualSnapshot = cfg.onlySampleInVisualRange;
        structuralNoiseOverlaySnapshot = cfg.noiseTerrainOverlay;
        structuralColorMapSnapshot = cfg.colorMap;
    }

    /** True when the live structural settings differ from the snapshot taken at suspend time. */
    private boolean structuralSnapshotDiffers() {
        return structuralStrideSnapshot == -1
                || structuralFullVertSnapshot != cfg.buildFullVertChunk
                || structuralCompressionSnapshot != cfg.enableCompression
                || structuralThreadCountSnapshot != cfg.numThreads()
                || structuralStrideSnapshot != renderSettings.quartStride()
                || structuralSamplerSnapshot != renderSettings.samplerType
                || !Objects.equals(structuralDimensionSnapshot, renderSettings.dimension)
                // Sampling inputs: the storage probe skips chunks that already
                // hold a completion bit, so changes here would never be
                // back-filled without a full rebuild.
                || structuralHeightmapMinSnapshot != cfg.heightmapMinY
                || structuralHeightmapMaxSnapshot != cfg.heightmapMaxY
                || structuralStoreNoiseSnapshot != cfg.storeNoiseSamples
                || structuralOnlyVisualSnapshot != cfg.onlySampleInVisualRange
                || structuralNoiseOverlaySnapshot != cfg.noiseTerrainOverlay
                || !Objects.equals(structuralColorMapSnapshot, cfg.colorMap);
    }

    /**
     * Kills any in-flight updateSettings chain by bumping the reload revision
     * (the async chain aborts at its revision checks) and clearing the
     * isUpdating flag.  Prevents a stale chain from reviving the worker pools
     * while sampling is suspended.
     */
    private void invalidatePendingUpdates() {
        synchronized (reloadRevision) {
            reloadRevision.incrementAndGet();
            isUpdating = false;
            PreviewSetupProgress.end();
        }
    }

    /**
     * Opens the settings screen: suspends sampling without destroying the
     * worldgen state, remembering the structural settings so the close path
     * can decide between a cheap resume and a full rebuild.
     */
    private void suspendForSettings() {
        invalidatePendingUpdates();
        structuralFullVertSnapshot = cfg.buildFullVertChunk;
        structuralStrideSnapshot = renderSettings.quartStride();
        structuralSamplerSnapshot = renderSettings.samplerType;
        structuralDimensionSnapshot = renderSettings.dimension;
        captureSamplingSnapshot();
        workManager.suspend();
    }

    /**
     * Settings screen closed (Done or Cancel).  Routes between a cheap resume
     * (nothing structural changed, no biome color edits), a full rebuild
     * (structural settings changed and/or color edits must be pushed) and the
     * legacy full-apply path when a settings-page rebuild already resumed the
     * WorkManager.
     *
     * @param colorsChanged true when biome entries were edited in the settings
     *                      session (they must be pushed into the color mapping)
     */
    public synchronized void onSettingsClosed(boolean colorsChanged) {
        requestSourcePackReload();
        workManager.applyGpuPolicy();
        if (!workManager.isSuspended()) {
            // A lifecycle transition may already have resumed the preview.
            // Apply any remaining structural or color changes without resuming
            // it again; resolution controls only edit their draft until Done.
            if (colorsChanged) {
                patchColorData();
            } else if (structuralSnapshotDiffers()) {
                updateSettings();
            } else {
                applySamplingFeatureToggles();
            }
            return;
        }
        boolean structural = structuralSnapshotDiffers();
        if (structural || colorsChanged) {
            resumeForRebuild(colorsChanged);
        } else {
            resumeLight();
        }
    }

    /** Resumes sampling on the retained worldgen state without a rebuild. */
    private void resumeLight() {
        if (!workManager.resumeAfterSuspend()) {
            resumeForRebuild(false);
            return;
        }
        if (isUpdating) {
            return;
        }
        applySamplingFeatureToggles();
        // Clear the WorkManager-side dedup guard so the next viewport queue
        // pass re-issues its range; the display's 250ms unsampled-viewport
        // probe fills in any areas whose batches were killed at suspend time.
        workManager.resetQueuedRange();
        previewDisplay.invalidateRenderCache();
    }

    /** Resumes the WorkManager and then runs the existing full rebuild path. */
    private void resumeForRebuild(boolean colorsChanged) {
        // Clear the suspended flag (and rebuild the pools); the old preview
        // storage is disposed by cancel() inside the updateSettings chain.
        workManager.resumeAfterSuspend();
        invalidatePendingUpdates();
        if (colorsChanged) {
            patchColorData();   // ends with updateSettings()
        } else {
            updateSettings();
        }
        // Refresh the snapshot so a same-frame re-entry (e.g. the tab manager
        // re-registering the preview tab right after Done) does not trigger a
        // second full rebuild for changes already being applied.
        markStructuralRebuildApplied();
    }

/**
* Called when the parent screen is re-entered from a sub-screen
     * (e.g. WorldAnalysisScreen, SettingsScreen).
*
* <p>Invalidates the preview display's render cache so the preview
* is fully re-rendered on the next frame instead of reusing stale
* cached data from the sub-screen.  Without this, the preview
* appears transparent until the user clicks on it.
*
* <p>Also re-applies the current sidebar tab state so that the
* correct list (biomes / structures / seeds) is visible and
* properly positioned after the screen is re-initialised.
*/
public void onScreenReentry() {
    LOGGER.info("[WP-Reentry] onScreenReentry called: previewStorage={}, isUpdating={}, setupFailed={}, workManager.isSetup={}, suspended={}",
            workManager.previewStorage() != null,
            isUpdating,
            setupFailed,
            workManager.isSetup(),
            workManager.isSuspended());
    previewDisplay.invalidateRenderCache();
    // A5 fallback: if the WorkManager is still suspended when the screen comes
    // back (e.g. an unusual screen chain that bypassed the SettingsScreen
    // Done/Cancel handlers), resume here instead of falling through to the
    // previewStorage==null probe, which would tear down the preserved state.
    if (workManager.isSuspended()) {
        if (structuralSnapshotDiffers()) {
            resumeForRebuild(false);
        } else {
            resumeLight();
        }
        tabManager.reapplyCurrentTab();
        return;
    }
    // CRITICAL FIX: After returning from a sub-screen (e.g. TerrainExportScreen),
    // the WorkManager's previewStorage may be null because cancel() was called
    // when the Settings button was pressed.  Without previewStorage, the map
    // won't re-render during drag (needRerender=false when storage==null) and
    // tooltips won't work (shouldShowHoverData returns false when storage==null).
    // Detect this and re-trigger updateSettings() to rebuild the storage.
    if (workManager.previewStorage() == null && !isUpdating) {
        LOGGER.info("[WP-Reentry] previewStorage is null, re-triggering updateSettings()");
        updateSettings();
    } else if (workManager.previewStorage() == null && isUpdating) {
        LOGGER.warn("[WP-Reentry] previewStorage is null but isUpdating=true, skipping updateSettings (already in progress)");
    }
    // Re-apply the current tab so list visibility/active states are correct.
    tabManager.reapplyCurrentTab();
}

    // Sidebar lists share the same layout slot; visibility/active alone hide inactive
    // tabs. The old +/-4096 off-screen moveList hack is no longer used (P2).

    /**
     * Rebuilds the preview after a zoom step crossed the sampling stride
     * (into/out of the 2/1 px levels): the cached quarts were collected at a
     * different density, so the sampler and storage sections are recreated via
     * cancel + start. When a sub-screen (analysis, settings) is on top of the
     * preview, the rebuild is skipped — it would cancel world-scoped tasks and
     * kill a running analysis session mid-view — and the map falls back to a
     * render-only rescale that self-corrects on the next real rebuild.
     */
    public void requestZoomRebuild() {
        if (minecraft.screen != null && minecraft.screen != parentScreen) {
            previewDisplay.applyIncrementalZoom();
            return;
        }
        previewDisplay().invalidateRenderCache();
        if (workManager.rebuildSamplerAndStorage()) {
            // Stride-only rebuild: the worldgen context, color data and worker
            // pools are still valid — only the sampler and storage were
            // swapped in place.  reloadData (not just invalidateRenderCache)
            // drops the display's queue dedup guards and throttle state so the
            // render loop re-queues the viewport against the fresh storage.
            previewDisplay.reloadData();
        } else {
            workManager.cancel();
            start();
        }
        markStructuralRebuildApplied();
    }

    /**
     * Start generating the biome data
     */
    public synchronized void start() {
        LOGGER.info("Start generating biome data...");
        if (closed) return;
        // Activating a blank seed notifies the create-world listeners synchronously.
        // Decide once below whether to keep the preload or launch a replacement.
        final String previousSeed = dataProvider.seed();
        final boolean matches;
        inhibitUpdates = true;
        try {
            matches = dataProvider.activatePreview();
        } finally {
            inhibitUpdates = false;
        }
        if (!Objects.equals(previousSeed, dataProvider.seed())) updateSeedAndConfigUI();
        // Source packs are revalidated, but the still-current preload is allowed
        // to finish first instead of being cancelled by this notification.
        requestSourcePackReload();
        if (workManager.isSuspended()) {
            if ((!dataProvider.seedIsEditable() && !structuralSnapshotDiffers())
                    || (matches && Objects.equals(preparedSamplingInputs, samplingInputs()))) {
                resumeLight();
            } else {
                // Settings changed while listeners were inhibited; the next setup
                // must consume the provider's current state.
                resumeForRebuild(false);
            }
            return;
        }
        if (matches && Objects.equals(preparedSamplingInputs, samplingInputs())) {
            if (isUpdating) return; // The current revision will finish the UI and queue the map.
            if (!setupFailed && lastSetupInputs != null && workManager.isSetup() && workManager.previewStorage() != null) {
                applySamplingFeatureToggles();
                return;
            }
        }
        updateSettings();
    }

    /**
     * Stop processing
     */
    public synchronized void stop() {
        LOGGER.info("Stop generating biome data...");
        // Prevent an in-flight updateSettings chain from reviving the worker
        // pools while sampling is suspended.
        invalidatePendingUpdates();
        inhibitUpdates = true;
        workManager.suspend();
    }

    public void doLayout(ScreenRectangle screenRectangle) {
        if (screenRectangle == null) {
            screenRectangle = minecraft.screen.getRectangle();
        }
        lastScreenRectangle = screenRectangle;

        if (sidebarCollapsed) {
            doLayoutCollapsed(screenRectangle);
        } else {
            doLayoutExpanded(screenRectangle);
        }
    }

    /**
     * Preferred floating-panel width for the biome legend: the row text starts
     * at +16 (10px colour swatch + 6px gap) and the scrollbar occupies the last
     * 6px of the list; with counts enabled the badge hangs 10px+badgeWidth from
     * the right edge.  2px clearance in both cases.
     */
    public static int biomesPanelWidth(int maxNameWidth, boolean showCounts) {
        return showCounts ? 16 + maxNameWidth + BIOME_COUNTS_RESERVE + 12
                          : 16 + maxNameWidth + 8;
    }

    /**
     * Preferred floating-panel width for the structure list: text starts at
     * +20 (2px inset + 18px icon slot) and the 20px eye toggle ends 2px before
     * the 6px scrollbar column.
     */
    public static int structuresPanelWidth(int maxNameWidth) {
        return 20 + maxNameWidth + 2 + 22 + 8;
    }

    /** Clamps a content-derived panel width to the hard bounds. */
    static int clampFloatingPanelWidth(int preferredWidth) {
        return Math.min(FLOATING_PANEL_WIDTH, Math.max(MIN_FLOATING_PANEL_WIDTH, preferredWidth));
    }

    /** Lays out the optional rail buttons and returns the next free row for Find. */
    static int layoutRailActions(int x, int y, int width, Button seedSearch, Button analysis,
                                 boolean showSeedSearch, boolean showAnalysis) {
        y = layoutRailAction(seedSearch, x, y, width, showSeedSearch);
        return layoutRailAction(analysis, x, y, width, showAnalysis);
    }

    private static int layoutRailAction(Button button, int x, int y, int width, boolean visible) {
        button.setPosition(x, y);
        button.setWidth(width);
        button.visible = visible;
        button.active = visible;
        return visible ? y + RAIL_STEP : y;
    }

    /**
     * Collapsed layout: narrow 28px icon rail on the left edge.
     * The map fills the rest of the screen.  Clicking a rail icon
     * slides out a floating semi-transparent panel over the map.
     */
    private void doLayoutCollapsed(ScreenRectangle screenRectangle) {
        final int left = screenRectangle.left() + 2;
        final int railLeft = left;
        // Issue 6: Expand map left boundary to cover rail buttons
        final int mapLeft = left;
        final int top = screenRectangle.top() + 2;
        // Bug 4: reduced bottom margin from 28 to BUTTON_GRID_STEP to use more vertical space
        final int bottom = screenRectangle.bottom() - BUTTON_GRID_STEP;
        final int mapWidth = screenRectangle.right() - mapLeft - 4;
        // Stop 2px short of the seed row: the border occupies the last two
        // rows (yMax..yMax+1) and the buttons start at bottom + 2, so without
        // this the frame visually fuses with the button tops.
        final int mapHeight = bottom - top - 2;

        // --- Preview display: extends from left edge to right edge ---
        previewDisplay.setPosition(mapLeft, top);
        previewDisplay.setSize(mapWidth, mapHeight);

        // Bug 2 fix: explicitly set all control buttons visible and active
        settings.visible = true;
        resetToZeroZero.visible = true;
        toggleShowStructures.visible = true;
        toggleCaves.visible = true;
        toggleExpand.visible = true;
        toggleSetSpawn.visible = (dataProvider.minecraftServer() == null);

        // --- Top control buttons (right-aligned over the map) ---
        int ctrlRight = screenRectangle.right() - 4;
        toggleExpand.setPosition(ctrlRight - BUTTON_GRID_STEP, top);
        resetToZeroZero.setPosition(ctrlRight - BUTTON_GRID_STEP * 2, top);
        toggleCaves.setPosition(ctrlRight - BUTTON_GRID_STEP * 3, top);
        toggleShowStructures.setPosition(ctrlRight - BUTTON_GRID_STEP * 4, top);
        settings.setPosition(ctrlRight - BUTTON_GRID_STEP * 5, top);

        // View toggle buttons: positioned to the left of the settings button
        // (visible when toggleExpand is selected).  The noiseCycleButton width is
        // reduced by 2x settings-button width (44px) so the entire toggle group
        // fits between the map left edge and the settings button.
        final int noiseBtnWidth = 200 - BUTTON_GRID_STEP * 2;
        noiseCycleButton.setWidth(noiseBtnWidth);
        final int toggleGroupWidth = BUTTON_GRID_STEP * 4 + noiseBtnWidth;
        int viewBtnX = settings.getX() - toggleGroupWidth - 2;
        if (viewBtnX < mapLeft) {
            viewBtnX = mapLeft;
        }
        if (toggleExpand.selected) {
            int vi = 0;
            toggleBiomes.setPosition(viewBtnX + BUTTON_GRID_STEP * vi++, top);
            toggleIntersections.setPosition(viewBtnX + BUTTON_GRID_STEP * vi++, top);
            toggleHeightmap.setPosition(viewBtnX + BUTTON_GRID_STEP * vi++, top);
            toggleNoise.setPosition(viewBtnX + BUTTON_GRID_STEP * vi++, top);
            noiseCycleButton.setPosition(viewBtnX + BUTTON_GRID_STEP * vi++, top);
            toggleBiomes.visible = true;
            toggleIntersections.visible = true;
            toggleHeightmap.visible = true;
            toggleNoise.visible = true;
            noiseCycleButton.visible = true;
        } else {
            toggleBiomes.visible = false;
            toggleIntersections.visible = false;
            toggleHeightmap.visible = false;
            toggleNoise.visible = false;
            noiseCycleButton.visible = false;
        }

        // --- Rail icons (vertical stack, rendered ON TOP of the map) ---
        int railY = top + 2;
        int maxSwitchWidth = RAIL_WIDTH - 2;
        // The seed search and analysis buttons share the rail, so their labels
        // count toward the shared auto width (computed before the setWidth calls).
        seedSearchButton.updateAutoWidth();
        maxSwitchWidth = Math.max(maxSwitchWidth, seedSearchButton.getWidth());
        findTarget.updateAutoWidth();
        maxSwitchWidth = Math.max(maxSwitchWidth, findTarget.getWidth());
        openAnalysis.updateAutoWidth();
        maxSwitchWidth = Math.max(maxSwitchWidth, openAnalysis.getWidth());
        if (switchBiomes instanceof TranslucentButton tb) { tb.updateAutoWidth(); maxSwitchWidth = Math.max(maxSwitchWidth, tb.getWidth()); }
        if (switchStructures instanceof TranslucentButton ts) { ts.updateAutoWidth(); maxSwitchWidth = Math.max(maxSwitchWidth, ts.getWidth()); }
        switchBiomes.setWidth(maxSwitchWidth);
        switchStructures.setWidth(maxSwitchWidth);
        findTarget.setWidth(maxSwitchWidth);
        switchBiomes.setPosition(railLeft, railY);
        switchBiomes.active = true;
        railY += RAIL_STEP;
        switchStructures.setPosition(railLeft, railY);
        // Structures require the structure layer: with sampling off the list is
        // permanently empty, so the rail button must not open it.
        switchStructures.active = cfg.sampleStructures;
        switchStructures.setTooltip(cfg.sampleStructures
                ? null
                : Tooltip.create(BTN_TOGGLE_STRUCTURES_DISABLED));
        final int actionY = railY + RAIL_STEP;

        // Reset structures visibility (compact, at bottom of rail)
        resetDefaultStructureVisibility.setPosition(railLeft, bottom - BUTTON_GRID_STEP);
        resetDefaultStructureVisibility.setWidth(RAIL_WIDTH - 2);

        // Bug 5: Seed bar layout restructuring
        // Seed input shortened by 1.5 button widths (~33px), left-aligned
        int seedBarY = bottom + 2;
        int btnW = BUTTON_GRID_STEP;
        int spawnW = (int)(btnW * 2.5);  // 2.5x button width
        // Waypoint/measure buttons widen to their fixed lang labels: the
        // previous fixed 2-cell width overflowed ("Waypoints" needs 47px),
        // which trips the vanilla scrolling-label marquee and clips glyphs.
        int waypointsW = Math.max(btnW * 2, minecraft.font.width(WorldPreviewComponents.BTN_WAYPOINTS) + 8);
        int measureW = Math.max(btnW * 2, minecraft.font.width(WorldPreviewComponents.BTN_MEASURE) + 8);
        int toolsW = waypointsW + measureW;
        int seedEditWidth = (screenRectangle.right() - left - 4) - btnW * 2 - spawnW - toolsW - 8;
        if (seedEditWidth < 60) seedEditWidth = 60;
        seedEdit.setWidth(seedEditWidth);
        seedEdit.setX(left);
        seedEdit.setY(seedBarY);

        int btnX = left + seedEditWidth + 2;
        randomSeedButton.setX(btnX);
        randomSeedButton.setY(seedBarY);
        btnX += btnW;
        saveSeed.setX(btnX);
        saveSeed.setY(seedBarY);
        btnX += btnW;

        // Waypoint + measure buttons (label-fitted widths, see toolsW above)
        toggleWaypoints.setWidth(waypointsW);
        toggleWaypoints.setX(btnX);
        toggleWaypoints.setY(seedBarY);
        btnX += waypointsW + 2;
        toggleMeasure.setWidth(measureW);
        toggleMeasure.setX(btnX);
        toggleMeasure.setY(seedBarY);
        btnX += measureW + 2;

        // toggleSetSpawn: 2.5x width, right of the tool buttons
        toggleSetSpawn.setWidth(spawnW);
        toggleSetSpawn.setX(btnX);
        toggleSetSpawn.setY(seedBarY);

        // --- Floating panel overlay ---
        boolean showBiomesList = (floatingPanel == 0);
        boolean showStructuresList = (floatingPanel == 1);

        // Anchor the panel directly below the rail button that opened it.
        // The list background is deliberately translucent, so every rail
        // button the panel covers is hidden: anything left underneath bleeds
        // through and reads as garbled text over the map.  The active button
        // stays visible above the panel (re-click closes).  The panel bottom
        // keeps clear of the in-map scale bar / zoom slider (its hit zone
        // spans bottom-21 .. bottom-6) and of the structure reset button at
        // bottom - BUTTON_GRID_STEP.
        int panelTop = showBiomesList
                ? switchBiomes.getY() + switchBiomes.getHeight() + 2
                : switchStructures.getY() + switchStructures.getHeight() + 2;
        int panelBottom = bottom - BUTTON_GRID_STEP;
        int panelHeight = Math.max(16, panelBottom - panelTop);
        int panelX = mapLeft + 4;

        // Seed search / analysis always sit below either anchor button; the
        // structures switch is additionally covered by the biomes panel.
        boolean panelOpen = showBiomesList || showStructuresList;
        int findY = layoutRailActions(railLeft, actionY, maxSwitchWidth, seedSearchButton, openAnalysis,
                cfg.showSeedSearchButton && !panelOpen, cfg.showAnalysisButton && !panelOpen);
        switchStructures.visible = !showBiomesList;
        switchStructures.active = switchStructures.visible && cfg.sampleStructures;

        // Keep Find off the scale slider and reset button. In a short
        // viewport it moves beside the rail; if that slot cannot fit above
        // the scale bar, hide it so the map control cannot steal clicks.
        int findHeight = findTarget.getHeight();
        int scaleTop = previewDisplay.getY() + previewDisplay.getHeight();
        if (previewDisplay.getWidth() >= 120) {
            scaleTop -= 19; // top of the scale-bar / zoom-slider hit region
        }
        if (resetDefaultStructureVisibility.visible) {
            scaleTop = Math.min(scaleTop, resetDefaultStructureVisibility.getY());
        }
        int findX = railLeft;
        boolean showFind = !panelOpen;
        if (showFind && findY + findHeight > scaleTop) {
            int minSideY = top + BUTTON_GRID_STEP;
            int maxSideY = scaleTop - findHeight;
            if (maxSideY >= minSideY) {
                findX = railLeft + maxSwitchWidth + 2;
                findY = Math.min(Math.max(actionY, minSideY), maxSideY);
            } else {
                showFind = false;
            }
        }
        layoutMapTools(findX, findY, maxSwitchWidth, showFind);

        if (showBiomesList) {
            biomesList.setX(panelX);
            biomesList.setY(panelTop);
            biomesList.setWidth(clampFloatingPanelWidth(
                    biomesList.preferredContentWidth(minecraft.font, cfg.showBiomeCounts)));
            biomesList.setHeight(panelHeight);
            biomesList.visible = true;
            biomesList.active = true;
            structuresList.visible = false;
            structuresList.active = false;
        } else if (showStructuresList) {
            structuresList.setX(panelX);
            structuresList.setY(panelTop);
            structuresList.setWidth(clampFloatingPanelWidth(
                    structuresList.preferredContentWidth(minecraft.font)));
            structuresList.setHeight(panelHeight);
            structuresList.visible = true;
            structuresList.active = true;
            biomesList.visible = false;
            biomesList.active = false;
        } else {
            biomesList.visible = false;
            biomesList.active = false;
            structuresList.visible = false;
            structuresList.active = false;
        }
    }

    /**
     * Expanded layout: original sidebar layout.
     */
    private void doLayoutExpanded(ScreenRectangle screenRectangle) {
        // Restore list visibility managed by tabManager
        if (tabManager != null) {
            tabManager.reapplyCurrentTab();
        }
        int leftWidth = Math.max(130, Math.min(180, screenRectangle.width() / 3));
        int left = screenRectangle.left() + 3;
        int previewLeft = left + leftWidth + 3;
        int top = screenRectangle.top() + 2;
        int bottom = screenRectangle.bottom() - 32;

        // Preview
        final int expand = toggleExpand.selected ? BUTTON_GRID_STEP + 2 : 0;

        // The seed row (buttons at `bottom` = screenBottom - 32, 20px tall)
        // must sit fully below the map: stop the display 34px above the screen
        // bottom so its border (yMax..yMax+1) clears the button tops by 1px.
        previewDisplay.setPosition(previewLeft, top + expand + 1);
        previewDisplay.setSize(screenRectangle.right() - previewDisplay.getX() - 4, screenRectangle.bottom() - previewDisplay.getY() - 34);

        // BOTTOM

        seedEdit.setWidth(leftWidth - 1 - BUTTON_GRID_STEP * 2);
        seedEdit.setX(left);
        seedEdit.setY(bottom + 1);

        randomSeedButton.setX((left + leftWidth) - 20);
        randomSeedButton.setY(bottom);

        saveSeed.setX((left + leftWidth) - BUTTON_GRID_STEP - 20);
        saveSeed.setY(bottom);

        // TOP
        int cycleWith = leftWidth - BUTTON_GRID_STEP * 4;

                int btnStart = left + cycleWith + 2;
        settings.setPosition(left, top);
        int spawnStretch = Math.max(60, btnStart - 2 - (left + BUTTON_GRID_STEP));
        int thirdWidth = Math.max(20, (spawnStretch - 4) / 3);
        toggleWaypoints.setPosition(left + BUTTON_GRID_STEP, top);
        toggleWaypoints.setWidth(thirdWidth);
        toggleMeasure.setPosition(left + BUTTON_GRID_STEP + thirdWidth + 2, top);
        toggleMeasure.setWidth(thirdWidth);
        toggleSetSpawn.setPosition(left + BUTTON_GRID_STEP + thirdWidth * 2 + 4, top);
        toggleSetSpawn.setWidth(Math.max(20, spawnStretch - thirdWidth * 2 - 4));
        toggleSetSpawn.visible = (dataProvider.minecraftServer() == null);

        int i = 0;
        toggleShowStructures.setPosition(btnStart + BUTTON_GRID_STEP * i++, top);
        toggleCaves.setPosition(btnStart + BUTTON_GRID_STEP * i++, top);
        resetToZeroZero.setPosition(btnStart + BUTTON_GRID_STEP * i++, top);
        toggleExpand.setPosition(btnStart + BUTTON_GRID_STEP * i++, top);

        // TOP - hidden buttons
        // Reduce noiseCycleButton width by 2x settings-button width for consistency
        // with the collapsed layout.
        noiseCycleButton.setWidth(200 - BUTTON_GRID_STEP * 2);
        i = 0;
        toggleBiomes.setPosition(previewLeft + BUTTON_GRID_STEP * i++, top);
        toggleIntersections.setPosition(previewLeft + BUTTON_GRID_STEP * i++, top);
        toggleHeightmap.setPosition(previewLeft + BUTTON_GRID_STEP * i++, top);
        toggleNoise.setPosition(previewLeft + BUTTON_GRID_STEP * i++, top);
        noiseCycleButton.setPosition(previewLeft + BUTTON_GRID_STEP * i++, top);

        //  - new row
        // Advance top past the TOP control row so the switch buttons and the
        // list below do not overlap.  (The analysis button now lives below
        // the seed search button, so the TOP section is always one row.)
        top += LINE_HEIGHT + LINE_VSPACE;
        int switchBiomesWidth = 45;
        int switchStructuresWidth = leftWidth - switchBiomesWidth - 4;
        switchBiomes.setPosition(left, top);
        switchStructures.setPosition(left + switchBiomesWidth + 2, top);

        switchBiomes.setWidth(switchBiomesWidth);
        switchStructures.setWidth(switchStructuresWidth);

        // Seed search button directly below the switch row, the analysis
        // button below it; the lists start below whichever rows are shown.
        seedSearchButton.setPosition(left, top + LINE_HEIGHT + LINE_VSPACE);
        seedSearchButton.setWidth(leftWidth);
        seedSearchButton.visible = cfg.showSeedSearchButton;
        openAnalysis.setPosition(left, top + (cfg.showSeedSearchButton ? 2 : 1) * (LINE_HEIGHT + LINE_VSPACE));
        openAnalysis.setWidth(leftWidth);
        openAnalysis.visible = cfg.showAnalysisButton;

        //  - new row
        top += ((cfg.showSeedSearchButton ? 2 : 1) + (cfg.showAnalysisButton ? 1 : 0)) * (LINE_HEIGHT + LINE_VSPACE);

        // Find shares the left action-column width. Keep a little room for
        // the list on short windows instead of covering its first rows.
        int findY = top;
        boolean showFind = findY + findTarget.getHeight()
                <= bottom - 2 * (LINE_HEIGHT + LINE_VSPACE);
        layoutMapTools(left, findY, leftWidth, showFind);
        if (showFind) {
            top += LINE_HEIGHT + LINE_VSPACE;
        }

        biomesList.setX(left);
        biomesList.setY(top);
        biomesList.setWidth(leftWidth);
        biomesList.setHeight(bottom - top - LINE_VSPACE);

        // BOTTOM
        //  - new row
        bottom -= LINE_HEIGHT + LINE_VSPACE;

        resetDefaultStructureVisibility.setPosition(left, bottom);
        resetDefaultStructureVisibility.setWidth(leftWidth);

        structuresList.setX(left);
        structuresList.setY(top);
        structuresList.setWidth(leftWidth);
        structuresList.setHeight(bottom - top - LINE_VSPACE);
    }

    @Override
    public void close() {
        synchronized (reloadRevision) {
            if (closed) return;
            closed = true;
            // Linearize close against both revision advancement and cache acceptance.
            invalidatePendingUpdates();
        }
        if (pendingSourcePackCheck != null) pendingSourcePackCheck.cancel(false);
        queuedSetupTasks.forEach(QueuedSetupTask::cancelQueued);
        RuntimeException closeError = null;
        try {
            if (pendingSeedEditCommit != null) {
                pendingSeedEditCommit.cancel(false);
            }
            if (pendingBiomesListFlush != null) {
                pendingBiomesListFlush.cancel(false);
            }
            try {
                seedSearch.close();
                terrainExport.close();
                closeActiveAnalysisSession();
            } catch (RuntimeException e) {
                // Keep going: workManager.cancel() below must still run.
                closeError = e;
            }
            cancelIdleWorldgen();
        } catch (RuntimeException e) {
            if (closeError == null) {
                closeError = e;
            } else {
                closeError.addSuppressed(e);
            }
        } finally {
            // Each release step is isolated: a throw from one must not skip
            // the others, and the original closeError is rethrown even when
            // a release step throws (attached as a suppressed exception).
            RuntimeException releaseError = null;
            try {
                previewDisplay.close();
            } catch (RuntimeException e) {
                releaseError = e;
            }
            try {
                closeStructureEntryTextures(allStructures);
            } catch (RuntimeException e) {
                if (releaseError == null) {
                    releaseError = e;
                } else {
                    releaseError.addSuppressed(e);
                }
            }
            try {
                icons.freeStructureIcons();
                icons.freePlayerAndSpawnIcons();
            } catch (RuntimeException e) {
                if (releaseError == null) {
                    releaseError = e;
                }
            }
            try {
                closeReloadExecutor();
            } catch (RuntimeException e) {
                if (releaseError == null) {
                    releaseError = e;
                }
            }
            if (releaseError != null) {
                if (closeError != null) {
                    releaseError.addSuppressed(closeError);
                }
                closeError = releaseError;
            }
        }
        if (closeError != null) {
            throw closeError;
        }
    }

    // Executor shutdown may silently remove queued work. Complete only tasks
    // that never started; a claimed task releases its lease after actual drain.
    private final Set<QueuedSetupTask> queuedSetupTasks = java.util.concurrent.ConcurrentHashMap.newKeySet();

    private <T> CompletableFuture<T> submitSetup(Executor executor, java.util.function.Supplier<T> supplier) {
        var future = new CompletableFuture<T>();
        var task = new QueuedSetupTask(queuedSetupTasks, () -> {
            try { future.complete(supplier.get()); }
            catch (Throwable failure) { future.completeExceptionally(failure); }
        }, () -> future.completeExceptionally(new java.util.concurrent.CancellationException("Preview setup closed")));
        queuedSetupTasks.add(task);
        if (closed) task.cancelQueued();
        else {
            try { executor.execute(task); }
            catch (RuntimeException | Error failure) {
                queuedSetupTasks.remove(task);
                future.completeExceptionally(failure);
            }
        }
        return future;
    }

    static final class QueuedSetupTask implements Runnable {
        private final Set<QueuedSetupTask> queue;
        private final java.util.concurrent.atomic.AtomicBoolean claimed = new java.util.concurrent.atomic.AtomicBoolean();
        private final Runnable work;
        private final Runnable cancelled;
        QueuedSetupTask(Set<QueuedSetupTask> queue, Runnable work, Runnable cancelled) {
            this.queue = queue;
            this.work = work;
            this.cancelled = cancelled;
        }
        @Override public void run() {
            if (!claimed.compareAndSet(false, true)) return;
            queue.remove(this);
            work.run();
        }
        void cancelQueued() {
            if (!claimed.compareAndSet(false, true)) return;
            queue.remove(this);
            cancelled.run();
        }
    }

    /** Shuts the reload executor down and awaits its termination. */
    private void closeReloadExecutor() {
        if (reloadExecutor != null) {
            reloadExecutor.shutdownNow();
            boolean interrupted = false;
            try {
                if (!reloadExecutor.awaitTermination(5, TimeUnit.SECONDS)) {
                    WorldPreview.LOGGER.warn("reloadExecutor did not terminate within 5s");
                }
            } catch (InterruptedException e) {
                interrupted = true;
                WorldPreview.LOGGER.warn("Interrupted while awaiting reloadExecutor termination");
            } finally {
                if (interrupted) {
                    Thread.currentThread().interrupt();
                }
            }
        }
    }

    public List<BiomesList.BiomeEntry> allBiomes() {
        return Arrays.stream(allBiomes).sorted(Comparator.comparing(BiomesList.BiomeEntry::name)).toList();
    }

    public List<ResourceLocation> levelStemKeys() {
        return levelStemKeys;
    }

    public Registry<LevelStem> levelStemRegistry() {
        return levelStemRegistry;
    }

    @Override
    public BiomesList.BiomeEntry biome4Id(int id) {
        if (id < 0 || id >= allBiomes.length) return null;
        return allBiomes[id];
    }

    @Override
    public StructuresList.StructureEntry structure4Id(int id) {
        if (id < 0 || id >= allStructures.length) return null;
        return allStructures[id];
    }

    @Override
    public NativeImage[] structureIcons() {
        return icons.structureIcons();
    }

    @Override
    public NativeImage playerIcon() {
        return icons.playerIcon();
    }

    @Override
    public NativeImage spawnIcon() {
        return icons.spawnIcon();
    }

    @Override
    public ItemStack[] structureItems() {
        return Arrays.stream(allStructures).map(StructuresList.StructureEntry::itemStack).toArray(ItemStack[]::new);
    }

    @Override
    public void onBiomeVisuallySelected(BiomesList.BiomeEntry entry) {
        biomesList.setSelected(entry, true);
        toggleCaves.selected = false;
        previewDisplay.setHighlightCaves(false);
    }

    @Override
    public PreviewData previewData() {
        return previewData;
    }

    public static int analysisYForDimension(int minY, int height) {
        return minY + height;
    }

    public void openAnalysisScreen() {
        if (!workManager.isSetup()) return;
        try {
            // Re-attach to the running/paused session when it still belongs to
            // this exact worldgen state (same epoch, seed and dimension).
            AnalysisSession existing = activeAnalysisSession;
            if (existing != null) {
                AnalysisRequest existingRequest = existing.request();
                var currentContext = workManager.worldgenContext();
                boolean sameWorld = activeAnalysisSessionEpoch == workManager.epoch()
                        && currentContext != null
                        && existingRequest.seed() == currentContext.seed()
                        && existingRequest.dimension().equals(currentContext.dimension());
                if (sameWorld) {
                    minecraft.setScreen(new WorldAnalysisScreen(parentScreen, existing, this, existingRequest.region()));
                    return;
                }
                closeActiveAnalysisSession();
            }
            BlockPos center = previewDisplay.center();
            int radius = Math.max(1, Math.min(RegionSelector.MAX_DIMENSION / 2, previewDisplay.getWidth() * 4));
            AnalysisRequest request = workManager.analysisRequest(
                    new BlockPos(center.getX() - radius, center.getY(), center.getZ() - radius),
                    new BlockPos(center.getX() + radius, center.getY(), center.getZ() + radius));
            AnalysisSession session = workManager.openAnalysisSession(request);
            activeAnalysisSession = session;
            activeAnalysisSessionEpoch = workManager.epoch();
            minecraft.setScreen(new WorldAnalysisScreen(parentScreen, session, this, request.region()));
        } catch (RuntimeException error) {
            // Never swallow silently: a throw here means the analysis screen
            // (or its session) failed to build while the button already lost
            // its press, which is undebuggable without the stack trace.
            LOGGER.error("Failed to open the analysis screen", error);
            openAnalysis.active = false;
        }
    }

    /**
     * Opens the seed screen, defaulting to the saved-seeds view when no search
     * is running or has results — the sidebar "Seeds" button's old behavior of
     * opening the saved-seed list directly.
     *
     * @param biome biome pre-selected in the search screen's picker (nullable)
     * @param structure structure pre-selected as search criterion (nullable)
     * @param autoStart whether to start searching immediately after opening
     */
    public void openSeedSearchScreen(@Nullable BiomesList.BiomeEntry biome,
                                     @Nullable StructuresList.StructureEntry structure,
                                     boolean autoStart) {
        SeedSearchScreen.View initialView =
                (isSeedSearchRunning() || lastSeedSearchResult() != null)
                        ? SeedSearchScreen.View.RESULTS
                        : SeedSearchScreen.View.SAVED;
        openSeedSearchScreen(biome, structure, autoStart, initialView);
    }

    public void openSeedSearchScreen(@Nullable BiomesList.BiomeEntry biome,
                                     @Nullable StructuresList.StructureEntry structure,
                                     boolean autoStart, SeedSearchScreen.View initialView) {
        if (!workManager.isSetup()) return;
        minecraft.setScreen(new caeruleusTait.world.preview.client.gui.screens.SeedSearchScreen(
                parentScreen, this, biome, structure, autoStart, initialView));
    }

    public WorkManager workManager() {
        return workManager;
    }

    public boolean isCacheLoading() {
        return cacheLoading;
    }

    public void setCacheLoading(boolean v) {
        cacheLoading = v;
    }

    public void openTerrainExportScreen() {
        openTerrainExportScreen(parentScreen);
    }

    /**
     * Opens the terrain export screen, returning to {@code returnTo} when it is
     * closed. Callers that open it from another screen (the settings screen)
     * must pass themselves: the default path returns to the map host, which
     * silently dropped the settings session's pending edits.
     */
    public void openTerrainExportScreen(Screen returnTo) {
        if (!terrainExport.isReady()) return;
        final Region region = lastAnalysisRegion;
        if (region == null) {
            minecraft.setScreen(new TerrainExportScreen(returnTo, this));
        } else {
            // Reuse the region the analysis screen left behind so an export
            // started from the settings screen still covers the analyzed area.
            final int radius = Math.max(region.maxX() - region.minX(), region.maxZ() - region.minZ()) / 2;
            final int centerX = (region.minX() + region.maxX()) / 2;
            final int centerZ = (region.minZ() + region.maxZ()) / 2;
            minecraft.setScreen(new TerrainExportScreen(returnTo, this, centerX, centerZ, radius));
        }
    }

    /** The screen that hosted this container (map parent), for sibling screens. */
    public Screen parentScreen() {
        return parentScreen;
    }

    /** @return false when the export was not started (busy, no sampler, or stale worldgen context). */
    public boolean startTerrainExport(TerrainExportSpec spec) {
        return terrainExport.start(spec, cfg, previewData,
                worldPreview.configDir().resolve("terrain_exports"), samplerContextEpoch);
    }

    /**
     * Per-id biome color table for the export's biome color mode; the batch
     * export path (no storage facts) uses it directly. Returns {@code null}
     * when the table cannot be built; callers fall back to the category
     * color source.
     */
    @Nullable
    public TerrainMapExporter.BiomeColorTable buildTerrainExportBiomeColors() {
        return terrainExport.buildBiomeColors(previewData);
    }

    public void cancelTerrainExport() {
        terrainExport.cancel();
    }

    public TerrainExportController.Status terrainExportStatus() {
        return terrainExport.status();
    }

    public PreviewDisplay previewDisplay() {
        return previewDisplay;
    }

    @Override
    public PreviewDisplayDataProvider.StructureRenderInfo[] renderStructureMap() {
        return allStructures;
    }

    @Override
    public int[] heightColorMap() {
        ColorMap colorMap = previewData.colorMaps().get(cfg.colorMap);
        if (colorMap == null) {
            int[] black = new int[workManager.yMax() - workManager.yMin()];
            Arrays.fill(black, 0xFF000000);
            return black;
        }
        return colorMap.bake(workManager.yMin(), workManager.yMax(), cfg.heightmapMinY, cfg.heightmapMaxY);
    }

    @Override
    public int[] noiseColorMap() {
        ColorMap colorMap = previewData.colorMaps().get(cfg.colorMap);
        if (colorMap == null) {
            int[] black = new int[256];
            Arrays.fill(black, 0xFF000000);
            return black;
        }
        return colorMap.bake(1024);
    }

    @Override
    public int[] noiseColorMapFor(final RenderSettings.RenderMode mode) {
        return noiseColorProvider.tableFor(mode);
    }

    @Override
    public int yMin() {
        return workManager.yMin();
    }

    @Override
    public int yMax() {
        return workManager.yMax();
    }

    @Override
    public boolean isUpdating() {
        return isUpdating;
    }

    @Override
    public long updateElapsedMillis() {
        return PreviewSetupProgress.elapsedMillis();
    }

    @Override
    public @Nullable String updateStageKey() {
        final PreviewSetupProgress.Stage stage = PreviewSetupProgress.stage();
        return stage == null ? null : stage.translationKey();
    }

    @Override
    public boolean setupFailed() {
        return setupFailed;
    }

    @Override
    public @NotNull PlayerData getPlayerData(UUID playerId) {
        if (workManager == null || workManager.sampleUtils() == null) {
            return new PlayerData(null, null);
        }
        ServerPlayer player = workManager.sampleUtils().getPlayers(playerId);
        if (player == null) {
            return new PlayerData(null, null);
        }
        ResourceKey<Level> playerDimension = player.level().dimension();
        BlockPos respawnPos = player.getRespawnPosition();
        ResourceKey<Level> respawnDimension = respawnPos != null ? player.getRespawnDimension() : null;
        ResourceKey<Level> currentDimension = workManager.sampleUtils().dimension();

        return new PlayerData(
                currentDimension.equals(playerDimension) ? player.blockPosition() : null,
                currentDimension.equals(respawnDimension) ? respawnPos : null
        );
    }

    public ToggleButton toggleCaves() {
        return toggleCaves;
    }

    public ToggleButton toggleShowStructures() {
        return toggleShowStructures;
    }

    public ToggleButton toggleHeightmap() {
        return toggleHeightmap;
    }

    public ToggleButton toggleIntersections() {
        return toggleIntersections;
    }

    public PreviewContainerDataProvider dataProvider() {
        return dataProvider;
    }

    /** All known structure entries (for the seed search criteria UI). */
    public StructuresList.StructureEntry[] structureEntries() {
        return allStructures;
    }

    /** Whether the current screen allows changing the seed. */
    public boolean seedIsEditable() {
        return dataProvider.seedIsEditable();
    }

    /**
     * Fingerprint of the live worldgen context, or null before setup. Result
     * lineage checks (search hits, waypoints) compare against this value.
     */
    @Nullable
    public String currentContextFingerprint() {
        var ctx = workManager.worldgenContext();
        return ctx != null ? ctx.fingerprint() : null;
    }

    /**
     * Factory for lightweight per-seed samplers (biome + structure probing)
     * built for the current worldgen context, or {@code null} before the
     * context is set up. Callers must close the created samplers.
     */
    @Nullable
    public SeedSearchService.SeedContextFactory seedSearchFactory() {
        return seedSearch.factory();
    }

    public List<AbstractWidget> widgets() {
        return toRender;
    }

    /**
     * Starts a middle-press autoscroll on whichever sidebar list is visible.
     * Returns false when no visible list can scroll, so the press falls
     * through to normal dispatch.
     */
    public boolean beginListScrollPan(double mouseX, double mouseY) {
        if (biomesList.visible && biomesList.isMouseOver(mouseX, mouseY)) {
            return biomesList.beginScrollPan(mouseY);
        }
        if (structuresList.visible && structuresList.isMouseOver(mouseX, mouseY)) {
            return structuresList.beginScrollPan(mouseY);
        }
        return false;
    }

    /** Ends any middle-press autoscroll started by {@link #beginListScrollPan}. */
    public void endListScrollPan() {
        biomesList.endScrollPan();
        structuresList.endScrollPan();
    }
}
