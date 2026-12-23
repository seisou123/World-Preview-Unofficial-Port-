package caeruleusTait.world.preview.client.gui.screens;

import caeruleusTait.world.preview.WorldPreview;
import caeruleusTait.world.preview.client.gui.input.KeyEvent;
import caeruleusTait.world.preview.client.gui.input.MouseButtonEvent;
import caeruleusTait.world.preview.backend.analysis.AnalysisDataState;
import caeruleusTait.world.preview.backend.analysis.AnalysisProgress;
import caeruleusTait.world.preview.backend.analysis.AnalysisRequest;
import caeruleusTait.world.preview.backend.analysis.AnalysisSession;
import caeruleusTait.world.preview.backend.analysis.AnalysisStatus;
import caeruleusTait.world.preview.backend.analysis.BiomeRarity;
import caeruleusTait.world.preview.backend.analysis.ProfileRequest;
import caeruleusTait.world.preview.backend.analysis.ProfilePoint;
import caeruleusTait.world.preview.backend.analysis.ProfileResult;
import caeruleusTait.world.preview.backend.analysis.Region;
import caeruleusTait.world.preview.domain.waypoint.WaypointStore;
import net.minecraft.client.gui.components.Tooltip;
import caeruleusTait.world.preview.backend.analysis.RegionAnalyzer;
import caeruleusTait.world.preview.backend.analysis.RegionInsights;
import caeruleusTait.world.preview.backend.analysis.RegionMetrics;
import caeruleusTait.world.preview.backend.analysis.SpawnAdvisor;
import caeruleusTait.world.preview.backend.export.AnalysisReportExporter;
import caeruleusTait.world.preview.backend.export.AnalysisReportExporter.ReportInput;
import caeruleusTait.world.preview.backend.export.TerrainCategory;
import caeruleusTait.world.preview.client.WorldPreviewComponents;
import caeruleusTait.world.preview.client.gui.PanelRenderer;
import caeruleusTait.world.preview.client.gui.widgets.AnalysisOverviewPanel;
import caeruleusTait.world.preview.client.gui.widgets.BiomeSharePanel;
import caeruleusTait.world.preview.client.gui.widgets.HeightHistogramChart;
import caeruleusTait.world.preview.client.gui.widgets.ProfileChart;
import caeruleusTait.world.preview.client.gui.widgets.RegionSelector;
import caeruleusTait.world.preview.client.gui.widgets.TranslucentButton;
import caeruleusTait.world.preview.client.gui.widgets.lists.BiomesList;
import caeruleusTait.world.preview.util.FileNames;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.mojang.blaze3d.platform.InputConstants;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.navigation.ScreenRectangle;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.CommonComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import org.jetbrains.annotations.Nullable;

import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static caeruleusTait.world.preview.WorldPreview.LOGGER;

/**
 * Panelized region analysis screen: region selector + action toolbar on top,
 * the {@link AnalysisOverviewPanel} on the left, and a tabbed right column
 * (map / profile / heights / biomes) whose pages share one content area.
 *
 * <p>Session semantics are unchanged from the pre-redesign screen: stale
 * detection on worldgen-context replacement (lock controls + error line),
 * detach-on-close with background re-attach, and the export lineage gate.</p>
 */
public final class WorldAnalysisScreen extends Screen {
    private static final long STATUS_MILLIS = 6000L;
    /** Toolbar top (the region selector label row). */
    private static final int TOOLBAR_TOP = 24;
    private static final DateTimeFormatter EXPORT_TIMESTAMP_FORMAT =
            DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss");
    private static final Gson REPORT_GSON = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();

    /** Shared status bar colors (info yellow matches PanelRenderer.statusBar's text color). */
    private static final int STATUS_INFO = 0xFFFFFF55;
    private static final int STATUS_GOOD = 0xFF55FF55;
    private static final int STATUS_BAD = 0xFFFF5555;

    /** Region side presets cycled by the size button, in blocks. */
    private static final int[] REGION_PRESETS = {256, 512, 1024, 2048, 4096};
    /** Gap between adjacent tab buttons, in the panel row and in the overlay band. */
    private static final int TAB_GAP = 4;

    /** Right-panel tabs; the enum order is the tab row order (map first). */
    private enum ChartTab { MAP, PROFILE, HEIGHT, BIOMES }

    /**
     * Structure types probed for the "nearest structures" section. A
     * LinkedHashSet keeps the probe request (and thus result insertion) order
     * stable. Pure worldgen-math probe, safe on the render thread.
     */
    private static final Set<ResourceLocation> ANALYSIS_STRUCTURES = new LinkedHashSet<>(List.of(
            ResourceLocation.parse("minecraft:village"),
            ResourceLocation.parse("minecraft:pillager_outpost"),
            ResourceLocation.parse("minecraft:ancient_city"),
            ResourceLocation.parse("minecraft:trial_chambers"),
            ResourceLocation.parse("minecraft:ocean_monument"),
            ResourceLocation.parse("minecraft:woodland_mansion"),
            ResourceLocation.parse("minecraft:desert_pyramid"),
            ResourceLocation.parse("minecraft:jungle_pyramid"),
            ResourceLocation.parse("minecraft:igloo"),
            ResourceLocation.parse("minecraft:swamp_hut")));

    private final Screen parent;
    private final PreviewContainer previewContainer;
    private final RegionSelector regionSelector;
    private final AnalysisOverviewPanel overviewPanel;
    private final ProfileChart profileChart;
    private final HeightHistogramChart histogramChart;
    private final BiomeSharePanel sharePanel;
    private final List<AbstractWidget> selectorFields;
    /** The four tab buttons (map + three charts) in the right column's top band. */
    private final TranslucentButton tabMapButton;
    private final TranslucentButton tabProfileButton;
    private final TranslucentButton tabHeightButton;
    private final TranslucentButton tabBiomesButton;
    /**
     * Non-final: starting the analysis on a changed region swaps in a fresh
     * session (the old one is closed by the container's restart).
     */
    private AnalysisSession session;
    private Region region;

    private final TranslucentButton startButton;
    private final TranslucentButton pauseButton;
    private final TranslucentButton cancelButton;
    private final TranslucentButton alignViewportButton;
    private final TranslucentButton presetButton;
    private final TranslucentButton boxSelectButton;
    private final TranslucentButton locateButton;
    private final TranslucentButton directionButton;
    private final TranslucentButton exportReportButton;
    private final TranslucentButton terrainExportButton;
    private final TranslucentButton structureWaypointsButton;
    private final TranslucentButton saveProfileWaypointButton;
    @Nullable private ProfilePoint selectedProfilePoint;
    /** The single overlay trigger: Expand in the toolbar row, Collapse in the overlay band. */
    private final TranslucentButton overlayButton;
    private TranslucentButton closeButton;

    /** Profile line preset cycled by {@link #directionButton} (label shows the current one). */
    private ProfileChart.Direction profileDirection = ProfileChart.Direction.DIAGONAL;

    /** Visible right-panel content; initial tab is the map. */
    private ChartTab activeTab = ChartTab.MAP;
    /**
     * True while the fullscreen overlay (the map or a chart blown up over the
     * whole window) is open; {@link #layoutWidgets()} switches to the overlay
     * geometry whenever this is set.
     */
    private boolean overlayOpen;
    /** True between a middle-press pan start on the share panel and its release. */
    private boolean sharePanActive;
    /** True between a middle-press pan start on the overview panel and its release. */
    private boolean overviewPanActive;
    /** Terrain/biome-diversity insights for the share panel, at most 1s stale while its tab is visible. */
    @Nullable private RegionInsights shareInsights;
    private long lastInsightsMillis;
    /** Last metrics snapshot pushed to the chart tabs (input for on-demand insights). */
    @Nullable private RegionMetrics lastMetrics;

    private boolean closed;
    /** True once the worldgen context this session belongs to has been replaced. */
    private boolean stale;
    private int profileRefreshCooldown;
    private boolean lastRunning;
    /**
     * Running state as of the previous tick. Transition detection must use
     * this, not {@link #lastRunning}: updateControlState() (also invoked
     * directly by the start/cancel/pause handlers between ticks) syncs
     * lastRunning eagerly, which would swallow the running→terminal
     * transition and leave the panel on its last in-flight snapshot.
     */
    private boolean prevTickRunning;

    /** Shared status line (validation / clamping / export), expires after {@link #STATUS_MILLIS}. */
    @Nullable private Component statusMessage;
    private int statusColor = STATUS_INFO;
    private long statusUntil;
    private int footerRowY;

    /** Preset index shown on the size button; pressing applies it and advances. */
    private int presetIndex;

    /** Nearest structure per probe type; null = analytic probing unavailable. */
    @Nullable private Map<ResourceLocation, BlockPos> nearestStructures;
    /**
     * True once a structure probe was attempted for the current screen-open /
     * run ({@link #refreshStructures} marks it even when the probe returns
     * null — an unavailable context must not be retried every refresh).
     */
    private boolean structuresProbed;
    /** Number of distinct structure types the last probe found (spawn bonus input). */
    private int structuresNearby;
    /** Top-5 biome rarity rows, kept for the upcoming share panel (chart task). */
    private List<BiomeRarity.RarityRow> topBiomes = List.of();
    /** Lazily built short-id → biome entry lookup for insights / top biomes. */
    @Nullable private Map<Short, BiomesList.BiomeEntry> biomeIdLookup;

    public WorldAnalysisScreen(Screen parent, AnalysisSession session,
                               PreviewContainer previewContainer, Region initialRegion) {
        super(WorldPreviewComponents.ANALYSIS_TITLE);
        this.parent = parent;
        this.session = session;
        this.previewContainer = previewContainer;
        this.region = initialRegion;
        // Publish the opening region too: without it the "last analysed area"
        // only exists after the player edits the fields or starts a run.
        previewContainer.setLastAnalysisRegion(initialRegion);
        this.regionSelector = new RegionSelector(Minecraft.getInstance().font, 0, 0, 300, 45,
                initialRegion, this::setRegion);
        this.overviewPanel = new AnalysisOverviewPanel(0, 0, 260, 140);
        this.profileChart = new ProfileChart(0, 0, 360, 170);
        this.histogramChart = new HeightHistogramChart(0, 0, 360, 170);
        this.sharePanel = new BiomeSharePanel(0, 0, 360, 170);
        this.sharePanel.setRowAction(this::onShareRowClick);
        this.selectorFields = new ArrayList<>(regionSelector.fields());
        Font font = Minecraft.getInstance().font;
        this.startButton = new TranslucentButton(font, 0, 0, 78, 20,
                WorldPreviewComponents.ANALYSIS_START, ignored -> startAnalysis());
        this.pauseButton = new TranslucentButton(font, 0, 0, 66, 20,
                WorldPreviewComponents.ANALYSIS_ACTION_PAUSE, ignored -> togglePause());
        this.cancelButton = new TranslucentButton(font, 0, 0, 66, 20,
                WorldPreviewComponents.ANALYSIS_CANCEL, ignored -> cancelAnalysis());
        this.alignViewportButton = new TranslucentButton(font, 0, 0, 80, 20,
                WorldPreviewComponents.ANALYSIS_ACTION_ALIGN, ignored -> alignViewport());
        this.presetButton = new TranslucentButton(font, 0, 0, 82, 20,
                presetLabel(), ignored -> cyclePreset());
        this.boxSelectButton = new TranslucentButton(font, 0, 0, 90, 20,
                WorldPreviewComponents.ANALYSIS_ACTION_BOXSELECT, ignored -> toggleBoxSelect());
        this.locateButton = new TranslucentButton(font, 0, 0, 90, 20,
                WorldPreviewComponents.ANALYSIS_ACTION_LOCATE, ignored -> locateCenter());
        this.directionButton = new TranslucentButton(font, 0, 0, 90, 20,
                profileDirectionLabel(), ignored -> cycleProfileDirection());
        this.tabMapButton = new TranslucentButton(font, 0, 0, 60, 20,
                Component.translatable("world_preview.analysis.tab.map"),
                ignored -> switchToTab(ChartTab.MAP));
        this.tabProfileButton = new TranslucentButton(font, 0, 0, 60, 20,
                Component.translatable("world_preview.analysis.tab.profile"),
                ignored -> switchToTab(ChartTab.PROFILE));
        this.tabHeightButton = new TranslucentButton(font, 0, 0, 60, 20,
                Component.translatable("world_preview.analysis.tab.height"),
                ignored -> switchToTab(ChartTab.HEIGHT));
        this.tabBiomesButton = new TranslucentButton(font, 0, 0, 60, 20,
                Component.translatable("world_preview.analysis.tab.biomes"),
                ignored -> switchToTab(ChartTab.BIOMES));
        this.exportReportButton = new TranslucentButton(font, 0, 0, 90, 20,
                WorldPreviewComponents.ANALYSIS_EXPORT_REPORT, ignored -> exportReport());
        this.exportReportButton.active = false;
        this.exportReportButton.setTooltip(Tooltip.create(WorldPreviewComponents.ANALYSIS_EXPORT_REPORT));
        this.terrainExportButton = new TranslucentButton(font, 0, 0, 90, 20,
                WorldPreviewComponents.TERRAIN_EXPORT_FROM_ANALYSIS, ignored -> openTerrainExport());
        this.terrainExportButton.setTooltip(Tooltip.create(WorldPreviewComponents.TERRAIN_EXPORT_FROM_ANALYSIS));
        this.structureWaypointsButton = new TranslucentButton(font, 0, 0, 90, 20,
                WorldPreviewComponents.ANALYSIS_SAVE_STRUCTURE_WAYPOINTS, ignored -> saveStructureWaypoints());
        this.structureWaypointsButton.setTooltip(Tooltip.create(WorldPreviewComponents.ANALYSIS_SAVE_STRUCTURE_WAYPOINTS_TOOLTIP));
        this.saveProfileWaypointButton = new TranslucentButton(font, 0, 0, 90, 20,
                Component.translatable("world_preview.analysis.profile.save_waypoint"), ignored -> saveProfileWaypoint());
        this.saveProfileWaypointButton.active = false;
        this.saveProfileWaypointButton.setTooltip(Tooltip.create(Component.translatable("world_preview.analysis.profile.save_waypoint")));
        this.overlayButton = new TranslucentButton(font, 0, 0, 56, 20,
                WorldPreviewComponents.ANALYSIS_ACTION_EXPAND, ignored -> toggleOverlay());
    }

    public AnalysisSession session() {
        return session;
    }

    public RegionSelector regionSelector() {
        return regionSelector;
    }

    public AnalysisOverviewPanel overviewPanel() {
        return overviewPanel;
    }

    public ProfileChart profileChart() {
        return profileChart;
    }

    private Component presetLabel() {
        return Component.translatable("world_preview.analysis.action.preset", REGION_PRESETS[presetIndex]);
    }

    private void setRegion(Region region) {
        this.region = region;
        // Keep the region on the container: the export screen and anything
        // opened after this screen closes must still know the analyzed area.
        previewContainer.setLastAnalysisRegion(region);
        // Live map feedback: glue the analysis-region rectangle to the pending
        // region immediately (box-select, viewport align, size presets and
        // manual coordinate edits), instead of only refreshing it when an
        // analysis starts. The profile is deliberately NOT rebuilt here:
        // clearing while the user is still typing wiped the chart on every
        // keystroke; it only rebuilds on startAnalysis / direction switch /
        // the running-throttle re-poll.
        previewContainer.previewDisplay().setAnalysisRegionOverlay(region);
    }

    /** Aligns the analysis region to the preview viewport (same recipe as the container's open). */
    private void alignViewport() {
        var display = previewContainer.previewDisplay();
        BlockPos center = display.center();
        // Symmetric ±radius gives 2*radius+1 wide, so cap at 2047 to stay
        // within RegionSelector.MAX_DIMENSION (4096).
        int radius = Math.max(1, Math.min(2047, display.getWidth() * 4));
        Region next = Region.of(center.getX() - radius, center.getZ() - radius,
                center.getX() + radius, center.getZ() + radius);
        regionSelector.setRegion(next);
        setRegion(next);
    }

    /** Applies the current region-size preset centered on the region, then advances the preset. */
    private void cyclePreset() {
        int size = REGION_PRESETS[presetIndex];
        Region base = regionSelector.currentRegion().orElse(region);
        int cx = (base.minX() + base.maxX()) / 2;
        int cz = (base.minZ() + base.maxZ()) / 2;
        int minX = cx - (size - 1) / 2;
        int minZ = cz - (size - 1) / 2;
        Region next = Region.of(minX, minZ, minX + size - 1, minZ + size - 1);
        regionSelector.setRegion(next);
        setRegion(next);
        presetIndex = (presetIndex + 1) % REGION_PRESETS.length;
        presetButton.setMessage(presetLabel());
    }

    // ===== Map box-select / locate (Task 10) =====

    /** Toggles the map box-select mode; the button highlight follows the live mode flag. */
    private void toggleBoxSelect() {
        // The drag events and the hint bar only exist on the map, so the map
        // tab is the correct place to enter the mode from.
        switchToTab(ChartTab.MAP);
        var display = previewContainer.previewDisplay();
        display.setRegionSelectMode(!display.isRegionSelectMode());
        syncBoxSelectState();
    }

    /** Keeps the box-select button highlight in sync with the display's live mode flag. */
    private void syncBoxSelectState() {
        boxSelectButton.setSelected(previewContainer.previewDisplay().isRegionSelectMode());
    }

    /**
     * Box-select completion: fill the region fields, exit the mode and unlight
     * the button. Runs on the mouse-release path (render thread).
     */
    private void onRegionBoxSelected(Region region) {
        regionSelector.setRegion(region);
        setRegion(region);
        previewContainer.previewDisplay().setRegionSelectMode(false);
        syncBoxSelectState();
    }

    /** Centers the map on the region without changing the displayed Y layer. */
    private void locateCenter() {
        Region target = regionSelector.currentRegion().orElse(region);
        navigateToTarget((target.minX() + target.maxX()) / 2,
                (target.minZ() + target.maxZ()) / 2);
    }

    private void navigateToTarget(int x, int z) {
        if (stale || session.isStale(previewContainer.workManager().epoch())) return;
        selectedProfilePoint = null;
        previewContainer.navigateToTarget(x, z);
        switchToTab(ChartTab.MAP);
        refreshTargetActions();
    }

    private void startAnalysis() {
        if (stale) {
            return;
        }
        Region target = regionSelector.currentRegion().orElse(regionSelector.lastValidRegion());
        if (regionSelector.hasError()) {
            showStatus(WorldPreviewComponents.ANALYSIS_REGION_INVALID, STATUS_BAD);
        }
        target = clampToMaxBlocks(target);
        Region started = restartTo(target);
        if (started == null) {
            return;
        }
        try {
            session.start();
        } catch (RuntimeException e) {
            // Belt-and-suspenders: no uncaught exception may escape a button
            // press (start() throws on a closed session and can fail in the
            // scheduler); show the restart-failed status instead of crashing.
            LOGGER.warn("Failed to start analysis session", e);
            showStatus(WorldPreviewComponents.ANALYSIS_RESTART_FAILED, STATUS_BAD);
            return;
        }
        selectedProfilePoint = null;
        // Show the analyzed region as a green rectangle on the map.
        previewContainer.previewDisplay().setAnalysisRegionOverlay(session.request().region());
        // Overwrite whatever the field callback last stored: the session's
        // region is the clamped one that actually runs.
        previewContainer.setLastAnalysisRegion(session.request().region());
        // A fresh run invalidates the previously computed spawn/top-biome data.
        overviewPanel.setSpawn(null, null, List.of());
        topBiomes = List.of();
        // Switch to the profile page so its streaming refresh is visible.
        switchToTab(ChartTab.PROFILE);
        clearChartTabs();
        rebuildProfile();
        refreshStructures();
        profileRefreshCooldown = 0;
        updateControlState();
    }

    /**
     * Swaps in a fresh session when the target region differs from the
     * running/finished session's region; the container closes and replaces the
     * owned session. Also rebuilds when the current session is closed (a
     * failed restart left it unstartable) even if the region matches, so the
     * caller never starts a closed session. Returns the session's (normalized)
     * region, or null when the restart failed (status shown, old session left
     * untouched unless it was closed).
     */
    private @Nullable Region restartTo(Region target) {
        // A closed session must never be started again (start() throws), so it
        // always falls through to the rebuild below; closing it again in the
        // container is a no-op.
        if (target.equals(session.request().region()) && !session.isClosed()) {
            return session.request().region();
        }
        AnalysisRequest old = session.request();
        AnalysisRequest fresh = new AnalysisRequest(old.seed(), old.dimension(), target,
                old.y(), old.sampleStep(), old.includeHeight(), old.includeIntersections(), old.includeNoise());
        AnalysisSession restarted = previewContainer.restartAnalysisSession(fresh);
        if (restarted == null) {
            showStatus(WorldPreviewComponents.ANALYSIS_RESTART_FAILED, STATUS_BAD);
            return null;
        }
        selectedProfilePoint = null;
        session = restarted;
        stale = false;
        profileChart.setResult(null);
        return restarted.request().region();
    }

    /** Wires the overview panel's structure-row clicks to map navigation. */
    private void wireStructureRowClicks() {
        overviewPanel.setStructureClickCallback(pos -> navigateToTarget(pos.getX(), pos.getZ()));
    }

    private void saveProfileWaypoint() {
        ProfilePoint point = selectedProfilePoint;
        if (point == null || point.state() != AnalysisDataState.SAMPLED || stale || !previewContainer.mapReady()
                || session.isStale(previewContainer.workManager().epoch())) {
            showStatus(Component.translatable("world_preview.analysis.profile.waypoint_invalid"), STATUS_BAD);
            return;
        }
        selectedProfilePoint = null;
        saveProfileWaypointButton.active = false;
        minecraft.setScreen(new WaypointNameScreen(this, previewContainer,
                new BlockPos(point.x(), point.y(), point.z())));
    }

    /** Records every probed structure as a waypoint for the current seed+dimension. */
    private void saveStructureWaypoints() {
        if (stale || session.isStale(previewContainer.workManager().epoch()) || !previewContainer.mapReady()
                || nearestStructures == null || nearestStructures.isEmpty()) {
            return;
        }
        int[] palette = WaypointStore.PALETTE;
        int i = 0;
        for (Map.Entry<ResourceLocation, BlockPos> entry : nearestStructures.entrySet()) {
            previewContainer.addWaypoint(AnalysisOverviewPanel.structureDisplayName(entry.getKey()).getString(),
                    entry.getValue(), palette[i % palette.length]);
            i++;
        }
    }

    /** Opens the terrain export screen prefilled with the analyzed region. */
    private void openTerrainExport() {
        Region target = regionSelector.currentRegion().orElse(regionSelector.lastValidRegion());
        int radius = Math.max(target.maxX() - target.minX(), target.maxZ() - target.minZ()) / 2;
        int centerX = (target.minX() + target.maxX()) / 2;
        int centerZ = (target.minZ() + target.maxZ()) / 2;
        previewContainer.setLastAnalysisRegion(target);
        minecraft.setScreen(new TerrainExportScreen(this, previewContainer, centerX, centerZ, radius));
    }

    /**
     * Region cap for the restart path: {@code WorkManager.analysisRequest()}
     * clamps against {@code analysisMaxRegionBlocks}, but a restarted session
     * bypasses it — clamp here (same formula) and tell the user. Applied
     * before the restart so exactly one session swap happens per start.
     */
    private Region clampToMaxBlocks(Region target) {
        long maxSide = (long) Math.floor(Math.sqrt(Math.max(1.0,
                (double) WorldPreview.get().cfg().analysisMaxRegionBlocks)));
        long w = (long) target.maxX() - target.minX() + 1;
        long d = (long) target.maxZ() - target.minZ() + 1;
        if (w <= maxSide && d <= maxSide) {
            return target;
        }
        int half = (int) Math.min(maxSide / 2L, Integer.MAX_VALUE / 4L);
        int cx = (target.minX() + target.maxX()) / 2;
        int cz = (target.minZ() + target.maxZ()) / 2;
        Region clamped = Region.of(cx - half, cz - half, cx + half, cz + half);
        showStatus(Component.translatable("world_preview.analysis.region.clamped",
                (long) clamped.maxX() - clamped.minX() + 1,
                (long) clamped.maxZ() - clamped.minZ() + 1,
                session.request().sampleStep()), STATUS_INFO);
        return clamped;
    }

    /**
     * Rebuilds the profile chart from the session's current request along the
     * selected direction: diagonal = region diagonal, E-W / N-S = the
     * horizontal / vertical region center lines (at the fixed analysis Y).
     */
    private void rebuildProfile() {
        AnalysisRequest request = session.request();
        Region r = request.region();
        int y = request.y();
        int step = Math.max(1, request.sampleStep());
        ProfileRequest profile = switch (profileDirection) {
            case DIAGONAL -> new ProfileRequest(r.minX(), r.minZ(), r.maxX(), r.maxZ(), y, y, step, false);
            case EAST_WEST -> new ProfileRequest(r.minX(), (r.minZ() + r.maxZ()) / 2, r.maxX(),
                    (r.minZ() + r.maxZ()) / 2, y, y, step, false);
            case NORTH_SOUTH -> new ProfileRequest((r.minX() + r.maxX()) / 2, r.minZ(),
                    (r.minX() + r.maxX()) / 2, r.maxZ(), y, y, step, false);
        };
        profileChart.setResult(session.profile(profile));
    }

    private Component profileDirectionLabel() {
        return switch (profileDirection) {
            case DIAGONAL -> WorldPreviewComponents.ANALYSIS_DIR_DIAGONAL;
            case EAST_WEST -> WorldPreviewComponents.ANALYSIS_DIR_EASTWEST;
            case NORTH_SOUTH -> WorldPreviewComponents.ANALYSIS_DIR_NORTHSOUTH;
        };
    }

    /** Cycles diagonal, east-west, north-south and rebuilds the profile along the new line. */
    private void cycleProfileDirection() {
        selectedProfilePoint = null;
        profileDirection = switch (profileDirection) {
            case DIAGONAL -> ProfileChart.Direction.EAST_WEST;
            case EAST_WEST -> ProfileChart.Direction.NORTH_SOUTH;
            case NORTH_SOUTH -> ProfileChart.Direction.DIAGONAL;
        };
        directionButton.setMessage(profileDirectionLabel());
        rebuildProfile();
    }

    /**
     * One-shot analytic structure probe around the region center; feeds the
     * overview panel and the spawn score's structure bonus.
     */
    private void refreshStructures() {
        Region r = session.request().region();
        int cx = (r.minX() + r.maxX()) / 2;
        int cz = (r.minZ() + r.maxZ()) / 2;
        int radius = Math.max((r.maxX() - r.minX()) / 2, (r.maxZ() - r.minZ()) / 2);
        int maxDistance = Math.min(4096, Math.max(1024, radius * 2));
        Map<ResourceLocation, BlockPos> found = previewContainer.probeNearestStructures(
                ANALYSIS_STRUCTURES, new BlockPos(cx, session.request().y(), cz), maxDistance);
        nearestStructures = found;
        structuresNearby = found == null ? 0 : found.size();
        overviewPanel.setStructures(found, cx, cz);
        wireStructureRowClicks();
        structuresProbed = true;
    }

    private void togglePause() {
        if (stale) {
            return;
        }
        if (session.progress().status() == AnalysisStatus.PAUSED) {
            session.resume();
        } else {
            session.pause();
        }
        updateControlState();
    }

    private void cancelAnalysis() {
        session.cancel();
        updateControlState();
    }

    private void updateControlState() {
        boolean running = session.isRunning();
        boolean paused = session.progress().status() == AnalysisStatus.PAUSED;
        startButton.active = !running && !stale;
        pauseButton.active = running && !stale;
        pauseButton.setMessage(paused
                ? WorldPreviewComponents.ANALYSIS_ACTION_RESUME
                : WorldPreviewComponents.ANALYSIS_ACTION_PAUSE);
        cancelButton.active = running && !stale;
        directionButton.active = !stale;
        refreshExportButton(running);
        if (closeButton != null) {
            // Closing must always remain possible.
            closeButton.active = true;
        }
        lastRunning = running;
    }

    private void refreshExportButton(boolean running) {
        // Only finished analyses have non-partial metrics worth reporting.
        // hasExportableData() is an O(1) check; session.result() would
        // rebuild (and, while running, re-sort) the full metrics snapshot
        // every tick on the client thread.
        exportReportButton.active = !stale && !running && session.hasExportableData();
        structureWaypointsButton.active = !stale && nearestStructures != null && !nearestStructures.isEmpty();
    }

    private void exportReport() {
        RegionMetrics metrics = session.result();
        if (metrics.presentSamples() <= 0 || metrics.biomeCounts().isEmpty()) {
            return;
        }
        // Lineage gate: reports may only be produced from metrics that were
        // computed under the currently active worldgen context.
        if (stale || session.isStale(previewContainer.workManager().epoch())) {
            LOGGER.warn("Analysis report export rejected: session belongs to a replaced worldgen context");
            showStatus(Component.translatable("world_preview.analysis.export.stale"), STATUS_BAD);
            return;
        }
        try {
            ReportInput input = buildReportInput(metrics);
            Path outputDir = WorldPreview.get().configDir().resolve("reports");
            List<Path> written = new AnalysisReportExporter()
                    .write(input, outputDir, buildReportBaseName(session.request().region()), REPORT_GSON);
            showStatus(Component.translatable("world_preview.analysis.export.done",
                    written.get(0).getFileName().toString(), written.get(1).getFileName().toString()), STATUS_GOOD);
        } catch (Exception e) {
            LOGGER.error("Analysis report export failed", e);
            showStatus(Component.translatable("world_preview.analysis.export.failed",
                    e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName()), STATUS_BAD);
        }
    }

    private ReportInput buildReportInput(RegionMetrics metrics) {
        // Map biome ids to display names once; unknown ids fall back to "biome_<id>".
        Map<Short, String> biomeNames = new HashMap<>();
        for (BiomesList.BiomeEntry entry : previewContainer.allBiomes()) {
            biomeNames.put(entry.id(), entry.name());
        }
        LinkedHashMap<String, long[]> biomeTable = new LinkedHashMap<>();
        metrics.biomeCounts().entrySet().stream()
                .sorted(Map.Entry.<Short, Long>comparingByValue().reversed())
                .forEach(e -> biomeTable.merge(
                        biomeNames.getOrDefault(e.getKey(), "biome_" + e.getKey()),
                        new long[]{e.getValue()},
                        (summed, counts) -> {
                            summed[0] += counts[0];
                            return summed;
                        }));

        // Diversity + terrain insights; the holder resolver maps short biome
        // ids back to their registry holders via the lazily built lookup.
        RegionInsights insights = RegionAnalyzer.fromBiomeCounts(metrics.biomeCounts(),
                id -> {
                    BiomesList.BiomeEntry entry = biomeIdLookup().get((short) id);
                    return entry != null ? entry.entry() : null;
                });
        LinkedHashMap<String, Long> terrainTable = new LinkedHashMap<>();
        for (Map.Entry<TerrainCategory, Long> e : insights.terrainCounts().entrySet()) {
            terrainTable.put(e.getKey().name(), e.getValue());
        }

        // Nearest-structure distances in blocks (Manhattan, from the region center).
        LinkedHashMap<String, Long> structureTable = new LinkedHashMap<>();
        LinkedHashMap<String, String> structureIds = new LinkedHashMap<>();
        if (nearestStructures != null) {
            Region r = session.request().region();
            int cx = (r.minX() + r.maxX()) / 2;
            int cz = (r.minZ() + r.maxZ()) / 2;
            for (Map.Entry<ResourceLocation, BlockPos> e : nearestStructures.entrySet()) {
                int distance = Math.abs(e.getValue().getX() - cx) + Math.abs(e.getValue().getZ() - cz);
                final String label = structureDisplayName(e.getKey());
                structureTable.put(label, (long) distance);
                structureIds.put(label, e.getKey().toString());
            }
        }

        Region region = session.request().region();
        String regionDescription = region.minX() + "," + region.minZ()
                + " -> " + region.maxX() + "," + region.maxZ();

        // Lineage: report the seed/dimension/context the analysis itself was
        // created with. Reading the live context here would mislabel metrics
        // when the world changed after the analysis ran.
        String seed = Long.toString(session.request().seed());
        String dimension = session.request().dimension();
        String contextId = session.originIdentityKey() != null ? session.originIdentityKey() : "unknown";

        return new ReportInput(seed, dimension, regionDescription,
                metrics.expectedSamples(), metrics.presentSamples(), metrics.coverage(),
                biomeTable, metrics.minHeight(), metrics.maxHeight(), metrics.meanHeight(),
                metrics.medianHeight(), metrics.standardDeviation(), metrics.meanSlope(),
                metrics.maxSlope(), metrics.flatRatio(), contextId,
                metrics.waterShare(), insights.shannonDiversity(), insights.effectiveBiomeCount(),
                terrainTable, structureTable, structureIds,
                metrics.heightHistogram(), metrics.histogramMinY());
    }

    /** Structure label; delegates so every screen agrees on the name. */
    private static String structureDisplayName(ResourceLocation id) {
        return caeruleusTait.world.preview.client.gui.StructureNames.displayString(id, null);
    }

    /** Report file name with seed/dimension and the analyzed region's corner tokens. */
    private String buildReportBaseName(Region region) {
        return "analysis_" + FileNames.sanitizeFileToken(Long.toString(session.request().seed()))
                + "_" + FileNames.sanitizeFileToken(session.request().dimension())
                + "_" + region.minX() + "_" + region.minZ()
                + "_" + region.maxX() + "_" + region.maxZ()
                + "_" + LocalDateTime.now().format(EXPORT_TIMESTAMP_FORMAT);
    }

    /** Replaces ':' and other path-illegal characters so the token is safe as a filename part. */
    private void showStatus(Component message, int color) {
        statusMessage = message;
        statusColor = color;
        statusUntil = System.currentTimeMillis() + STATUS_MILLIS;
    }

    // ===== Spawn score & top biomes =====

    /**
     * Computes the spawn score (with its four part scores) and top-biome
     * rarity for the current metrics and pushes both to the overview panel.
     * Called once per metrics refresh — including the mid-run 0.5s cadence,
     * so the score now moves while the analysis runs.
     */
    private void refreshSpawnAndBiomePanels(RegionMetrics metrics) {
        if (metrics == null || metrics.biomeCounts().isEmpty() || metrics.presentSamples() <= 0) {
            overviewPanel.setSpawn(null, null, List.of());
            topBiomes = List.of();
            return;
        }
        double waterShare = metrics.waterShare();
        // Slope must be normalized per sample step for the spawn score (the
        // old code fed the per-block slope in, double-normalizing it against
        // SpawnAdvisor's per-step threshold).
        Double meanSlopePerStep = metrics.meanSlope().isPresent()
                ? metrics.meanSlope().getAsDouble() * session.request().sampleStep()
                : null;
        int spawnStructures = Math.min(2, structuresNearby);
        SpawnAdvisor.SpawnResult spawn = SpawnAdvisor.evaluate(
                new SpawnAdvisor.SpawnInput(waterShare, metrics.flatRatio(), meanSlopePerStep, spawnStructures));

        // SpawnResult has no part accessor, so the screen computes the four
        // part scores itself with the same formula and public constants.
        int flatPart = (int) Math.round(SpawnAdvisor.FLAT_WEIGHT * metrics.flatRatio());
        int slopePart = meanSlopePerStep == null
                ? SpawnAdvisor.SLOPE_WEIGHT / 2
                : (int) Math.round(SpawnAdvisor.SLOPE_WEIGHT
                        * (1.0 - Math.min(1.0, Math.max(0.0, meanSlopePerStep / SpawnAdvisor.STEEP_SLOPE))));
        int waterPart = (int) Math.round(SpawnAdvisor.WATER_WEIGHT * (1.0 - waterShare));
        int structurePart = (int) Math.min(SpawnAdvisor.STRUCTURE_WEIGHT,
                (double) structuresNearby * SpawnAdvisor.STRUCTURE_POINTS_EACH);
        int[] parts = {flatPart, slopePart, waterPart, structurePart};

        List<Component> reasons = new ArrayList<>(spawn.reasons().size());
        for (SpawnAdvisor.Reason reason : spawn.reasons()) {
            reasons.add(Component.translatable(reason.key(), reason.args()));
        }
        overviewPanel.setSpawn(spawn.score(), parts, reasons);

        // Kept for the biome share panel (chart task).
        topBiomes = BiomeRarity.topBiomes(metrics.biomeCounts(),
                id -> {
                    BiomesList.BiomeEntry biome = biomeIdLookup().get((short) id);
                    return biome != null ? biome.name() : null;
                },
                metrics.presentSamples(), 5);
    }

    /** Lazily built (main thread) short-id → biome entry lookup. */
    private Map<Short, BiomesList.BiomeEntry> biomeIdLookup() {
        Map<Short, BiomesList.BiomeEntry> lookup = biomeIdLookup;
        if (lookup == null) {
            lookup = new HashMap<>();
            for (BiomesList.BiomeEntry entry : previewContainer.allBiomes()) {
                lookup.put(entry.id(), entry);
            }
            biomeIdLookup = lookup;
        }
        return lookup;
    }

    /** Biome entry for an int-biome-id callback (share panel data wiring). */
    private BiomesList.BiomeEntry biomeEntryFor(int id) {
        return biomeIdLookup().get((short) id);
    }

    // ===== Chart tabs (profile / heights / biomes) =====

    /** Row click on the share panel: highlight the biome on the map and keep the table in sync. */
    private void onShareRowClick(@Nullable Short biomeId) {
        previewContainer.previewDisplay().setSelectedBiomeId(
                biomeId == null ? (short) -1 : biomeId);
        sharePanel.setSelected(biomeId);
    }

    /** Shows the active tab's right-column content and hides the rest. */
    private void applyTabVisibility() {
        previewContainer.previewDisplay().visible = activeTab == ChartTab.MAP;
        profileChart.visible = activeTab == ChartTab.PROFILE;
        histogramChart.visible = activeTab == ChartTab.HEIGHT;
        sharePanel.visible = activeTab == ChartTab.BIOMES;
        directionButton.visible = activeTab == ChartTab.PROFILE;
        refreshTargetActions();
    }

    private void refreshTargetActions() {
        boolean baseVisible = !overlayOpen && !stale;
        saveProfileWaypointButton.visible = baseVisible && selectedProfilePoint != null
                && (activeTab == ChartTab.PROFILE || activeTab == ChartTab.MAP);
        saveProfileWaypointButton.active = saveProfileWaypointButton.visible && previewContainer.mapReady();
    }

    private void toggleOverlay() {
        if (overlayOpen) {
            closeOverlay();
        } else {
            openOverlay();
        }
    }

    /**
     * Opens the fullscreen overlay. The relayout moves the tab row into the
     * overlay band, hides the base widgets and rebuilds the display texture
     * for the larger rectangle; dropping the render cache also clears any
     * in-progress interaction and makes the new viewport queue sampling
     * immediately.
     */
    private void openOverlay() {
        overlayOpen = true;
        // A coordinate field left focused would keep eating keyboard input
        // while its widget is hidden.
        setFocused(null);
        layoutWidgets();
        previewContainer.previewDisplay().invalidateRenderCache();
    }

    /** Closes the overlay and restores the normal panel layout. */
    private void closeOverlay() {
        overlayOpen = false;
        layoutWidgets();
        previewContainer.previewDisplay().invalidateRenderCache();
    }

    private TranslucentButton activeTabButton() {
        return switch (activeTab) {
            case MAP -> tabMapButton;
            case PROFILE -> tabProfileButton;
            case HEIGHT -> tabHeightButton;
            case BIOMES -> tabBiomesButton;
        };
    }

    private void switchToTab(ChartTab tab) {
        if (activeTab == tab) {
            return;
        }
        activeTab = tab;
        applyTabVisibility();
        if (tab == ChartTab.BIOMES) {
            // Compute the insights for the data already on screen instead of
            // waiting for the next throttled metrics refresh.
            refreshShareInsights();
            sharePanel.setData(lastMetrics, this::biomeEntryFor, shareInsights);
        }
    }

    /** Pushes a metrics snapshot into the visible chart widgets. */
    private void refreshChartTabs(RegionMetrics metrics) {
        lastMetrics = metrics;
        histogramChart.setData(metrics);
        // The RegionAnalyzer pass (biome id → holder resolution + terrain
        // classification) runs only while its tab is visible, at most 1/s.
        if (activeTab == ChartTab.BIOMES) {
            refreshShareInsights();
        }
        sharePanel.setData(metrics, this::biomeEntryFor, shareInsights);
    }

    /** Recomputes {@link #shareInsights} from the last metrics, throttled to one call per second. */
    private void refreshShareInsights() {
        RegionMetrics metrics = lastMetrics;
        if (metrics == null || metrics.biomeCounts().isEmpty() || metrics.presentSamples() <= 0) {
            shareInsights = null;
            return;
        }
        long now = System.currentTimeMillis();
        if (now - lastInsightsMillis < 1000L) {
            return;
        }
        lastInsightsMillis = now;
        shareInsights = RegionAnalyzer.fromBiomeCounts(metrics.biomeCounts(),
                id -> {
                    BiomesList.BiomeEntry entry = biomeIdLookup().get((short) id);
                    return entry != null ? entry.entry() : null;
                });
    }

    /** Clears the tab charts and the map's biome highlight (fresh analysis run). */
    private void clearChartTabs() {
        lastMetrics = null;
        shareInsights = null;
        lastInsightsMillis = 0L;
        histogramChart.setData(null);
        sharePanel.setData(null, this::biomeEntryFor, null);
        sharePanel.setSelected(null);
        previewContainer.previewDisplay().setSelectedBiomeId((short) -1);
    }

    @Override
    protected void init() {
        // Clear and rebuild so buttons are always at the end of the click order.
        clearWidgets();
        sharePanActive = false;
        overviewPanActive = false;
        addRenderableWidget(regionSelector);
        selectorFields.forEach(this::addRenderableWidget);
        addRenderableWidget(overviewPanel);
        addRenderableWidget(profileChart);
        addRenderableWidget(histogramChart);
        addRenderableWidget(sharePanel);
        addRenderableWidget(previewContainer.previewDisplay());
        addRenderableWidget(startButton);
        addRenderableWidget(pauseButton);
        addRenderableWidget(cancelButton);
        addRenderableWidget(boxSelectButton);
        addRenderableWidget(locateButton);
        addRenderableWidget(alignViewportButton);
        addRenderableWidget(presetButton);
        addRenderableWidget(directionButton);
        addRenderableWidget(tabMapButton);
        addRenderableWidget(tabProfileButton);
        addRenderableWidget(tabHeightButton);
        addRenderableWidget(tabBiomesButton);
        addRenderableWidget(exportReportButton);
        addRenderableWidget(terrainExportButton);
        addRenderableWidget(structureWaypointsButton);
        addRenderableWidget(saveProfileWaypointButton);
        addRenderableWidget(overlayButton);
        closeButton = new TranslucentButton(Minecraft.getInstance().font, 0, 0, 90, 20,
                CommonComponents.GUI_BACK, ignored -> onClose());
        addRenderableWidget(closeButton);
        // The display is shared: while this screen is open, its
        // occluder-yield list must name this screen's widgets. The
        // main screen's list is stale here, and a stale visible entry
        // would make the map yield clicks into whatever widget follows
        // it. Rebuilt on every init() (resize rebuilds the children);
        // restored in onClose().
        List<AbstractWidget> displayOccluders = new ArrayList<>();
        for (var child : children()) {
            if (child instanceof AbstractWidget widget && widget != previewContainer.previewDisplay()) {
                displayOccluders.add(widget);
            }
        }
        previewContainer.previewDisplay().setOccludingWidgetsSupplier(() -> displayOccluders);
        layoutWidgets();
        applyTabVisibility();
        updateControlState();
        // Biome colors/names for the profile bands + tooltip come from the
        // biome list lookup (built lazily, main thread); unknown ids fall back
        // inside ProfileChart (gray band / "biome_<id>").
        profileChart.setPalette(this::profileBiomeColor, this::profileBiomeName);
        Integer seaLevel = previewContainer.analysisSeaLevel();
        profileChart.setSeaLevel(seaLevel != null ? seaLevel : -1);
        // Force the preview display to re-render on this screen instead of
        // reusing stale cached render data from the previous screen.
        previewContainer.previewDisplay().invalidateRenderCache();
        // The preview display is a shared widget: reset box-select state that
        // may have leaked from a previous screen visit, (re)register the
        // region callback and show this session's region on the map.
        var display = previewContainer.previewDisplay();
        display.setRegionSelectMode(false);
        boxSelectButton.setSelected(false);
        display.setRegionSelectCallback(this::onRegionBoxSelected);
        display.setAnalysisRegionOverlay(session.request().region());
    }

    /** ARGB band color for a short biome id; null (chart falls back to gray) when unknown. */
    private @Nullable Integer profileBiomeColor(int id) {
        BiomesList.BiomeEntry entry = biomeIdLookup().get((short) id);
        // entry.color() is stored without the alpha byte (the biome lists draw
        // it through WorldPreview.nativeColor), so force an opaque ARGB here.
        return entry != null ? entry.color() | 0xFF000000 : null;
    }

    /** Display name for a short biome id; null (chart falls back to "biome_<id>") when unknown. */
    private @Nullable String profileBiomeName(int id) {
        BiomesList.BiomeEntry entry = biomeIdLookup().get((short) id);
        return entry != null ? entry.name() : null;
    }

    private static void place(AbstractWidget widget, int x, int y, int width, int height) {
        widget.setX(x);
        widget.setY(y);
        widget.setWidth(width);
        widget.setHeight(height);
    }

    private Component footerLabel(Component full, String shortKey, int width) {
        if (font.width(full) <= width - 6) return full;
        Component brief = Component.translatable(shortKey);
        if (font.width(brief) <= width - 6) return brief;
        return Component.literal(font.plainSubstrByWidth(brief.getString(), Math.max(1, width - 6)));
    }

    private void layoutWidgets() {
        restoreBaseVisibility();
        int left = 8;
        int top = 24;
        // The footer row holds four buttons across the full width (report,
        // terrain export, structure waypoints, back), and the
        // shared display draws its zoom HUD at its own bottom edge — so every
        // panel in both columns ends above the footer band instead of under it.
        int footerTop = height - 32;
        footerRowY = footerTop;
        int panelBottom = footerTop - 8;
        // Below the two toolbar rows. (Adapted from the brief's 74: the second
        // action row occupies y 68..88, so 74 would put the panels under it.)
        int panelsTop = 94;
        int leftW = Math.max(240, width * 36 / 100);
        int rightX = left + leftW + 6;
        int rightW = Math.max(60, width - rightX - 8);

        // Row 1: region selector fields + Match-View / size / expand buttons.
        // The selector keeps a minimum width on narrow screens; the buttons
        // are right-shifted (never past the screen edge) so they cannot
        // overlap. The overlay trigger reserves its slot inside the group, so
        // Match View + Size + Expand always fit as one right-shifted unit.
        int row1ButtonsW = 80 + 4 + 82 + 4 + 56;
        int selectorRight = Math.max(left + 150, left + leftW - row1ButtonsW - 4);
        selectorRight = Math.min(selectorRight, width - 8 - row1ButtonsW - 6);
        int selectorW = Math.max(120, selectorRight - left);
        regionSelector.layout(new ScreenRectangle(left, top, selectorW, 42));
        int row1X = Math.min(left + selectorW + 6, width - 8 - row1ButtonsW);
        place(alignViewportButton, row1X, top + 18, 80, 20);
        place(presetButton, row1X + 84, top + 18, 82, 20);
        place(overlayButton, row1X + 170, top + 18, 56, 20);
        overlayButton.setMessage(WorldPreviewComponents.ANALYSIS_ACTION_EXPAND);

        // Row 2: analysis actions.
        int row2Y = top + 44;
        place(startButton, left, row2Y, 78, 20);
        place(pauseButton, left + 82, row2Y, 66, 20);
        place(cancelButton, left + 152, row2Y, 66, 20);
        place(boxSelectButton, left + 222, row2Y, 90, 20);
        place(locateButton, left + 316, row2Y, 90, 20);

        // The overview panel stops above the report/back buttons, which now
        // share the left column's bottom band with it.
        overviewPanel.setX(left);
        overviewPanel.setY(panelsTop);
        overviewPanel.setWidth(leftW);
        overviewPanel.setHeight(Math.max(60, footerTop - 6 - panelsTop));

        // The tab row sits at the top of the right column; the map and the
        // three chart widgets take turns sharing one rectangle below it, so
        // every page ends exactly at panelBottom (applyTabVisibility decides
        // which one is drawn).
        int tabsY = panelsTop;
        // 24px floor: the widest label may overflow its button on very narrow
        // columns, but the buttons themselves must never collide.
        int tabW = overlayTabWidth(rightW);
        place(tabMapButton, rightX, tabsY, tabW, 20);
        place(tabProfileButton, rightX + tabW + TAB_GAP, tabsY, tabW, 20);
        place(tabHeightButton, rightX + 2 * (tabW + TAB_GAP), tabsY, tabW, 20);
        place(tabBiomesButton, rightX + 3 * (tabW + TAB_GAP), tabsY, tabW, 20);
        int contentY = tabsY + 22;
        int contentH = Math.max(1, panelBottom - contentY);
        previewContainer.previewDisplay().setPosition(rightX, contentY);
        previewContainer.previewDisplay().setSize(rightW, contentH);
        profileChart.setX(rightX);
        profileChart.setY(contentY);
        profileChart.setWidth(rightW);
        profileChart.setHeight(contentH);
        histogramChart.setX(rightX);
        histogramChart.setY(contentY);
        histogramChart.setWidth(rightW);
        histogramChart.setHeight(contentH);
        sharePanel.setX(rightX);
        sharePanel.setY(contentY);
        sharePanel.setWidth(rightW);
        sharePanel.setHeight(contentH);
        // Direction preset button: top-right of the profile page's title row.
        // Its bottom (contentY + 22) stays above the chart's drawing domain
        // (top = getY() + 24); on narrow columns it yields width so the
        // short profile title still fits.
        int dirW = Math.min(90, Math.max(44, rightW - 120));
        place(directionButton, rightX + rightW - dirW - 4, contentY + 2, dirW, 20);
        profileChart.setCompactTitle(rightW < 200);

        int footerCount = 5;
        int footerGap = 2;
        int footerCell = Math.max(1, (width - 16 - footerGap * (footerCount - 1)) / footerCount);
        exportReportButton.setMessage(footerLabel(WorldPreviewComponents.ANALYSIS_EXPORT_REPORT,
                "world_preview.analysis.footer.report.short", footerCell));
        terrainExportButton.setMessage(footerLabel(WorldPreviewComponents.TERRAIN_EXPORT_FROM_ANALYSIS,
                "world_preview.analysis.footer.terrain.short", footerCell));
        structureWaypointsButton.setMessage(footerLabel(WorldPreviewComponents.ANALYSIS_SAVE_STRUCTURE_WAYPOINTS,
                "world_preview.analysis.footer.structures.short", footerCell));
        saveProfileWaypointButton.setMessage(footerLabel(Component.translatable("world_preview.analysis.profile.save_waypoint"),
                "world_preview.analysis.profile.save_waypoint.short", footerCell));
        AbstractWidget[] footer = {exportReportButton, terrainExportButton, structureWaypointsButton, saveProfileWaypointButton, closeButton};
        for (int i = 0; i < footer.length; i++) {
            if (footer[i] != null) place(footer[i], left + i * (footerCell + footerGap), footerTop, footerCell, 20);
        }

        // Single layout exit: with the overlay open the geometry above is
        // replaced wholesale (and the base widgets re-hidden); the tab
        // visibility matrix applies to both layouts, so every init / resize /
        // open / close path keeps it in sync.
        if (overlayOpen) {
            layoutOverlay();
        }
        applyTabVisibility();
    }

    /**
     * Normal-layout visibility for every base widget. The overlay hides these
     * wholesale (the screen's click dispatch is first-added-wins and the map
     * never yields clicks to later-added widgets, so hiding is the only way
     * to make the overlay the sole hit target); restoring at the top of the
     * normal layout guarantees that closing the overlay brings every one of
     * them back regardless of who hid them.
     */
    private void restoreBaseVisibility() {
        regionSelector.visible = true;
        for (AbstractWidget field : selectorFields) {
            field.visible = true;
        }
        overviewPanel.visible = true;
        startButton.visible = true;
        pauseButton.visible = true;
        cancelButton.visible = true;
        alignViewportButton.visible = true;
        presetButton.visible = true;
        boxSelectButton.visible = true;
        locateButton.visible = true;
        exportReportButton.visible = true;
        terrainExportButton.visible = true;
        structureWaypointsButton.visible = true;
        if (closeButton != null) {
            closeButton.visible = true;
        }
    }

    /**
     * Overlay geometry: a near-fullscreen rectangle whose top band holds the
     * (moved, not copied) four tab buttons plus the collapse trigger, and
     * whose content area below is shared by the display and the three chart
     * widgets per {@link #applyTabVisibility()}. The tab width recipe is the
     * panel row's; the direction button sits at the content's top right and
     * the compact profile title switches by the overlay content width.
     * Idempotent — every open / resize / init path funnels here through
     * {@link #layoutWidgets()}.
     */
    private void layoutOverlay() {
        int ox = 8;
        int oy = 8;
        int ow = Math.max(60, width - 16);
        int oh = Math.max(60, height - 16);
        int contentY = oy + 26;
        int contentH = Math.max(1, oh - 26);

        // Hide every base widget; the tab buttons, the direction button, the
        // display and the charts are moved / managed below.
        regionSelector.visible = false;
        for (AbstractWidget field : selectorFields) {
            field.visible = false;
        }
        overviewPanel.visible = false;
        startButton.visible = false;
        pauseButton.visible = false;
        cancelButton.visible = false;
        alignViewportButton.visible = false;
        presetButton.visible = false;
        boxSelectButton.visible = false;
        locateButton.visible = false;
        exportReportButton.visible = false;
        terrainExportButton.visible = false;
        structureWaypointsButton.visible = false;
        saveProfileWaypointButton.visible = false;
        if (closeButton != null) {
            closeButton.visible = false;
        }

        // Tab band across the top of the overlay rectangle.
        int tabW = overlayTabWidth(ow);
        place(tabMapButton, ox, oy + 1, tabW, 20);
        place(tabProfileButton, ox + tabW + TAB_GAP, oy + 1, tabW, 20);
        place(tabHeightButton, ox + 2 * (tabW + TAB_GAP), oy + 1, tabW, 20);
        place(tabBiomesButton, ox + 3 * (tabW + TAB_GAP), oy + 1, tabW, 20);
        overlayButton.setMessage(WorldPreviewComponents.ANALYSIS_ACTION_COLLAPSE);
        place(overlayButton, ox + overlayCollapseX(ow), oy + 1, 66, 20);

        // Content rectangle below the band; its bottom lands exactly on the
        // overlay's bottom edge.
        previewContainer.previewDisplay().setPosition(ox, contentY);
        previewContainer.previewDisplay().setSize(ow, contentH);
        profileChart.setX(ox);
        profileChart.setY(contentY);
        profileChart.setWidth(ow);
        profileChart.setHeight(contentH);
        histogramChart.setX(ox);
        histogramChart.setY(contentY);
        histogramChart.setWidth(ow);
        histogramChart.setHeight(contentH);
        sharePanel.setX(ox);
        sharePanel.setY(contentY);
        sharePanel.setWidth(ow);
        sharePanel.setHeight(contentH);

        // Direction preset: top-right of the content area (the profile page
        // shows it via applyTabVisibility); the overlay is wide enough that
        // the profile title never needs its compact form.
        int dirW = Math.min(90, Math.max(44, ow - 120));
        place(directionButton, ox + ow - dirW - 4, contentY + 2, dirW, 20);
        profileChart.setCompactTitle(ow < 200);
    }

    /** Tab button width inside the overlay band (same recipe as the panel tab row). */
    static int overlayTabWidth(int bandWidth) {
        return Math.max(24, Math.min(48, (bandWidth - 3 * TAB_GAP) / 4));
    }

    /** Collapse trigger X inside the overlay band: right-aligned with a 4px margin. */
    static int overlayCollapseX(int bandWidth) {
        return bandWidth - 66 - 4;
    }

    public void resize(Minecraft client, int width, int height) {
        super.resize(client, width, height);
        layoutWidgets();
    }

    @Override
    public void tick() {
        super.tick();
        refreshTargetActions();
        // Vanilla draws the EditBox text highlight regardless of focus, so a
        // selection left on a coordinate field (double-click, shift-click)
        // would keep rendering a phantom band after the field loses focus.
        regionSelector.clearStaleSelections();
        // Stale detection: the session keeps running after the screen closes;
        // when the worldgen context it was created under has been replaced,
        // cancel it and lock the controls instead of letting it write results
        // (or reports) belonging to another world.
        if (!stale && session.isStale(previewContainer.workManager().epoch())) {
            stale = true;
            session.cancel();
            AnalysisProgress progress = session.progress();
            overviewPanel.setSessionData(progress, session.request().y(), session.request().sampleStep());
            overviewPanel.setMetrics(session.result());
            overviewPanel.setError(Component.translatable("world_preview.analysis.stale"));
            showStatus(Component.translatable("world_preview.analysis.stale"), STATUS_BAD);
            updateControlState();
            return;
        }
        if (stale) {
            return;
        }

        // Lightweight control-state update every tick.
        boolean running = session.isRunning();
        // Compare against the PREVIOUS tick's value, captured before anything
        // else can sync state for this tick: updateControlState() writes
        // lastRunning at its end, so a lastRunning-based check below would
        // always see "no transition" on the very tick the analysis ends.
        boolean transitioned = prevTickRunning != running;
        prevTickRunning = running;
        if (running != lastRunning) {
            updateControlState();
        } else {
            startButton.active = !running;
            pauseButton.active = running;
            cancelButton.active = running;
            refreshExportButton(running);
        }
        if (statusMessage != null && System.currentTimeMillis() >= statusUntil) {
            statusMessage = null;
        }

        // Expensive metrics/profile updates only while the analysis is active, and throttled.
        if (!running) {
            // Push the final snapshot exactly once on a running→terminal
            // transition (completion / cancel / failure — including cancels
            // issued by the button handler between ticks), and once at screen
            // open (the cooldown starts at 0). Otherwise stay idle: a finished
            // session's data cannot change, so there is no periodic repoll.
            if (transitioned || profileRefreshCooldown == 0) {
                AnalysisProgress progress = session.progress();
                RegionMetrics metrics = session.result();
                overviewPanel.setSessionData(progress, session.request().y(), session.request().sampleStep());
                overviewPanel.setMetrics(metrics);
                profileChart.setMeanHeight(metrics.meanHeight().isPresent()
                        ? metrics.meanHeight().getAsDouble() : null);
                overviewPanel.setError(progress.error() != null
                        ? Component.translatable("world_preview.analysis.error", progress.error())
                        : null);
                // Reattach path: a session that ran (or finished) while the
                // screen was closed has never been probed in this open. Fire
                // the probe once on the first terminal/idle push, before the
                // spawn score is computed, so the score and the structures
                // section match a fresh run instead of silently regressing.
                if (!structuresProbed) {
                    refreshStructures();
                }
                refreshSpawnAndBiomePanels(metrics);
                refreshChartTabs(metrics);
                profileRefreshCooldown = 20;
            }
            return;
        }

        if (profileRefreshCooldown > 0) {
            profileRefreshCooldown--;
            return;
        }
        profileRefreshCooldown = 10; // ~0.5s at 20 TPS

        AnalysisProgress progress = session.progress();
        RegionMetrics metrics = session.result();
        overviewPanel.setSessionData(progress, session.request().y(), session.request().sampleStep());
        overviewPanel.setMetrics(metrics);
        profileChart.setMeanHeight(metrics.meanHeight().isPresent()
                ? metrics.meanHeight().getAsDouble() : null);
        overviewPanel.setError(progress.error() != null
                ? Component.translatable("world_preview.analysis.error", progress.error())
                : null);
        // Spawn score/top biomes refresh at the same 0.5s cadence as the
        // metrics — the old screen computed them only once, so the score and
        // the biome shares never updated while the analysis ran.
        refreshSpawnAndBiomePanels(metrics);
        refreshChartTabs(metrics);
        if (progress.status() == AnalysisStatus.RUNNING
                || progress.status() == AnalysisStatus.QUEUED
                || metrics.state() == AnalysisDataState.PENDING) {
            ProfileResult result = profileChart.result();
            if (result != null) {
                profileChart.setResult(session.profile(result.request()));
            }
        }
    }

    /**
     * 1.21.1's {@code Screen.render} runs the vanilla menu backdrop pass
     * (panorama + processBlurEffect + menu background) before the widgets.
     * This screen paints its own opaque backdrop and draws its title and
     * panel headers before calling {@code super.render}, which that pass
     * would smear; skip it entirely (the fork's backdrop fill already covers
     * the screen, matching the 1.20.1 output).
     */
    @Override
    public void renderBackground(GuiGraphics graphics, int mouseX, int mouseY, float partialTick) {
    }

    @Override
    public void render(GuiGraphics graphics, int mouseX, int mouseY, float partialTick) {
        // Box-select highlight follows the live mode flag every frame: the mode
        // can also exit via callback completion or a right-click on the map
        // (handled inside MapInteractionController).
        syncBoxSelectState();
        // Draw directly to avoid triggering the screen blur more than once per frame.
        graphics.fill(0, 0, width, height, 0xFF101018);
        // The overlay band owns the top strip, so the title and the Y/step
        // summary would only bleed through between the band's buttons.
        if (!overlayOpen) {
            graphics.drawCenteredString(font, WorldPreviewComponents.ANALYSIS_TITLE, width / 2, 8, 0xFFFFFFFF);
            // Gray summary of the analysis plane (Y layer + sample step), right-aligned in the toolbar area.
            Component viewInfo = Component.translatable("world_preview.analysis.y_step",
                    session.request().y(), session.request().sampleStep());
            graphics.drawString(font, viewInfo, Math.max(0, width - 8 - font.width(viewInfo)), TOOLBAR_TOP + 6, 0xFF999999);
        }
        super.render(graphics, mouseX, mouseY, partialTick);
        // Green selection line under the active chart tab (SeedSearchScreen pattern).
        PanelRenderer.tabSelectionLine(graphics, activeTabButton());
        // Shared status line (region validation / clamping / export), 6s expiry.
        // The box-select hint bar is drawn by PreviewDisplay (renderRegionOverlay)
        // while the mode is active, so it stays clipped to the map area.
        if (statusMessage != null && System.currentTimeMillis() < statusUntil) {
            if (statusColor == STATUS_INFO) {
                PanelRenderer.statusBar(graphics, font, width, footerRowY, statusMessage);
            } else {
                // Colored status (red/green): same band geometry as
                // PanelRenderer.statusBar, only the text color differs.
                graphics.fill(0, footerRowY + 20, width, height, 0xAA000000);
                graphics.drawString(font, statusMessage, 8, height - 11, statusColor);
            }
        }
    }

    @Override
    public boolean mouseClicked(double mouseX, double mouseY, int button) {
        final MouseButtonEvent event = new MouseButtonEvent(mouseX, mouseY, button);
        // A middle press on the visible biome table starts a browser-style
        // autoscroll (the panel ticks it from its render pass, so it keeps
        // scrolling while the mouse holds still). The screen only routes the
        // release: vanilla's container does not forward non-primary releases
        // to the focused child.
        if (event.button() == InputConstants.MOUSE_BUTTON_MIDDLE
                && sharePanel.visible
                && sharePanel.isMouseOver(event.x(), event.y())
                && sharePanel.beginScrollPan(event.y())) {
            sharePanActive = true;
            return true;
        }
        if (event.button() == InputConstants.MOUSE_BUTTON_MIDDLE
                && overviewPanel.visible
                && overviewPanel.isMouseOver(event.x(), event.y())
                && overviewPanel.beginScrollPan(event.y())) {
            overviewPanActive = true;
            return true;
        }
        if (button == InputConstants.MOUSE_BUTTON_LEFT && activeTab == ChartTab.PROFILE && profileChart.visible) {
            ProfilePoint hit = profileChart.hitPoint(mouseX, mouseY);
            if (hit != null) {
                if (hit.state() == AnalysisDataState.SAMPLED && previewContainer.mapReady() && !stale
                        && !session.isStale(previewContainer.workManager().epoch())) {
                    selectedProfilePoint = hit;
                    previewContainer.navigateToTarget(hit.x(), hit.z());
                    switchToTab(ChartTab.MAP);
                    showStatus(Component.translatable("world_preview.analysis.profile.point_located", hit.x(), hit.z()), STATUS_GOOD);
                } else {
                    showStatus(Component.translatable("world_preview.analysis.profile.point_invalid"), STATUS_INFO);
                }
                return true;
            }
        }
        // Prefer the back button even if a large display widget still overlaps it.
        if (closeButton != null && closeButton.visible && closeButton.active
                && closeButton.isMouseOver(event.x(), event.y())) {
            return closeButton.mouseClicked(mouseX, mouseY, button);
        }
        return super.mouseClicked(mouseX, mouseY, button);
    }

    @Override
    public boolean mouseReleased(double mouseX, double mouseY, int button) {
        final MouseButtonEvent event = new MouseButtonEvent(mouseX, mouseY, button);
        if (sharePanActive) {
            sharePanActive = false;
            sharePanel.endScrollPan();
            if (event.button() == InputConstants.MOUSE_BUTTON_MIDDLE) {
                return true;
            }
        }
        if (overviewPanActive) {
            overviewPanActive = false;
            overviewPanel.endScrollPan();
            if (event.button() == InputConstants.MOUSE_BUTTON_MIDDLE) {
                return true;
            }
        }
        return super.mouseReleased(mouseX, mouseY, button);
    }

    @Override
    public boolean keyPressed(int keyCode, int scanCode, int modifiers) {
        final KeyEvent event = new KeyEvent(keyCode, scanCode, modifiers);
        // While the overlay is open, ESC / the inventory key collapse it
        // first: vanilla's ESC branch and the inventory branch below would
        // otherwise close the whole screen.
        if (overlayOpen && (event.isEscape()
                || (minecraft != null && event.matches(minecraft.options.keyInventory)))) {
            closeOverlay();
            return true;
        }
        if (super.keyPressed(keyCode, scanCode, modifiers)) {
            return true;
        }
        // ESC / inventory key should always leave this screen.
        if (minecraft != null && event.matches(minecraft.options.keyInventory)) {
            onClose();
            return true;
        }
        return false;
    }

    @Override
    public void onClose() {
        if (closed) return;
        closed = true;
        // Whatever future path closes the screen while the overlay is up must
        // not leak the overlay state into the next open.
        overlayOpen = false;
        // The biome highlight picked in the share panel does not outlive the screen.
        previewContainer.previewDisplay().setSelectedBiomeId((short) -1);
        // Neither does the box-select state nor the analysis region overlay:
        // the preview display is shared with the main preview screen.
        var display = previewContainer.previewDisplay();
        display.setRegionSelectMode(false);
        display.setRegionSelectCallback(null);
        display.setAnalysisRegionOverlay(null);
        // The display widget is a single instance shared with the main
        // preview screen, which expects it visible.
        display.visible = true;
        // init() re-armed the display's occluder-yield list for this
        // screen; hand the main screen's list back before leaving.
        previewContainer.rearmDisplayOccluders();
        // Always leave the screen first so a slow cleanup cannot freeze navigation.
        if (minecraft != null) {
            minecraft.setScreen(parent);
        }
        // Detach only: the session is owned by the PreviewContainer so a
        // running analysis keeps going in the background and is re-attached
        // (or cancelled on a world change) by the container.
    }
}
