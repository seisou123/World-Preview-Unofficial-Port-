package caeruleusTait.world.preview.client.gui.screens.settings;

import caeruleusTait.world.preview.WorldPreview;
import caeruleusTait.world.preview.WorldPreviewConfig;
import caeruleusTait.world.preview.client.gui.screens.PreviewContainer;
import caeruleusTait.world.preview.domain.ui.ConfigBinding;
import caeruleusTait.world.preview.domain.ui.PageCategory;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.AbstractSliderButton;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.components.Checkbox;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.StringWidget;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.client.gui.navigation.ScreenRectangle;
import net.minecraft.network.chat.Component;
import org.jetbrains.annotations.Nullable;

import java.util.List;

import static caeruleusTait.world.preview.client.WorldPreviewComponents.*;

public class GeneralSettingsPage extends AbstractSettingsPage {

    private final WorldPreviewConfig cfg;
    private final PreviewContainer previewContainer;
    /**
     * The settings screen, used as the return target for screens this page
     * opens. Optional so the page keeps working standalone in tests.
     */
    @Nullable
    private final net.minecraft.client.gui.screens.Screen returnTo;

    // Controls that only do something while their master toggle is on.
    // Synced from tick() so they follow build(), reset() and page rebuilds.
    private Checkbox backgroundSampleWidget;
    private Checkbox surfaceEstimateBiomeWidget;
    private Checkbox biomeTerrainShadingWidget;
    private AbstractSliderButton biomeTerrainShadingQualityWidget;
    private Checkbox biomeTerrainPaletteWidget;

    private AbstractSliderButton isolineBandsWidget;
    private final java.util.List<AbstractSliderButton> hillshadeSliders = new java.util.ArrayList<>();
    private AbstractSliderButton contourIntervalWidget;
    private Checkbox contourMinorWidget;

    public GeneralSettingsPage(WorldPreviewConfig cfg, PreviewContainer previewContainer) {
        this(cfg, previewContainer, null);
    }

    public GeneralSettingsPage(WorldPreviewConfig cfg, PreviewContainer previewContainer,
                               @Nullable net.minecraft.client.gui.screens.Screen returnTo) {
        super("general", PageCategory.GENERAL);
        this.cfg = cfg;
        this.previewContainer = previewContainer;
        this.returnTo = returnTo;
    }

    @Override
    public void build(ScreenRectangle area, PreviewContainer previewContainer) {
        widgets.clear();
        // The slider list outlives the rebuild (it is what tick() syncs), but
        // the widgets it points at do not: without this the list grows on
        // every rebuild and the stale entries are driven forever.
        hillshadeSliders.clear();

        int x = area.left() + SettingsTheme.CONTENT_PADDING;
        int y = area.top() + 4;
        int rowH = SettingsTheme.ROW_HEIGHT + SettingsTheme.ROW_VSPACE;
        Minecraft mc = Minecraft.getInstance();

        // Title
        widgets.add(new StringWidget(x, y, contentWidth(area, x), 12,
                SETTINGS_GENERAL_HEAD, mc.font));
        y += 20;

        // ===== Section 1: Sampling =====
        widgets.add(new StringWidget(x, y, contentWidth(area, x), 12,
                SETTINGS_GENERAL_SECTION_SAMPLING, mc.font));
        y += 16;

        // Threads slider
        int maxThreads = Math.max(1, Runtime.getRuntime().availableProcessors());
        int currentThreads = Math.max(1, Math.min(maxThreads, cfg.numThreads()));
        Component threadsLabel = Component.translatable("world_preview.settings.general.threads", currentThreads);
        y = addSliderRow(x, y, area, threadsLabel,
                currentThreads, 1, maxThreads,
                SETTINGS_GENERAL_THREADS_TOOLTIP,
                val -> cfg.setNumThreads(val));
        y += rowH;

        // Sampling toggles
        y = addCheckboxRow(x, y, SETTINGS_GENERAL_FC, cfg.buildFullVertChunk,
                SETTINGS_GENERAL_FC_TOOLTIP,
                val -> cfg.buildFullVertChunk = val);
        y += rowH;
        // A no-op while the per-chunk full-column mode is on; disabled below.
        backgroundSampleWidget = addCheckboxRowWidget(x, y, SETTINGS_GENERAL_BG,
                cfg.backgroundSampleVertChunk, SETTINGS_GENERAL_BG_TOOLTIP,
                val -> cfg.backgroundSampleVertChunk = val);
        y += rowH;
        y = addCheckboxRow(x, y, SETTINGS_GENERAL_STRUCT, cfg.sampleStructures,
                SETTINGS_GENERAL_STRUCT_TOOLTIP,
                val -> cfg.sampleStructures = val);
        y += rowH;
        y = addCheckboxRow(x, y, SETTINGS_GENERAL_HEIGHTMAP, cfg.sampleHeightmap,
                SETTINGS_GENERAL_HEIGHTMAP_TOOLTIP,
                val -> cfg.sampleHeightmap = val);
        y += rowH;
        y = addCheckboxRow(x, y, SETTINGS_GENERAL_SURFACE_ESTIMATE, cfg.surfaceEstimateFill,
                SETTINGS_GENERAL_SURFACE_ESTIMATE_TOOLTIP,
                val -> cfg.surfaceEstimateFill = val);
        y += rowH;
        surfaceEstimateBiomeWidget = addCheckboxRowWidget(x, y,
                SETTINGS_GENERAL_SURFACE_ESTIMATE_BIOME, cfg.surfaceEstimateBiomeView,
                SETTINGS_GENERAL_SURFACE_ESTIMATE_BIOME_TOOLTIP,
                val -> cfg.surfaceEstimateBiomeView = val);
        y += rowH;
        y = addCheckboxRow(x, y, SETTINGS_GENERAL_RUNTIME_CACHE, cfg.cachePreviewRuntime,
                SETTINGS_GENERAL_RUNTIME_CACHE_TOOLTIP,
                val -> cfg.cachePreviewRuntime = val);
        y += rowH;
        y = addCheckboxRow(x, y, SETTINGS_GENERAL_INTERSECT, cfg.sampleIntersections,
                SETTINGS_GENERAL_INTERSECT_TOOLTIP,
                val -> cfg.sampleIntersections = val);
        y += rowH;
        y = addCheckboxRow(x, y, SETTINGS_GENERAL_NOISE, cfg.storeNoiseSamples,
                SETTINGS_GENERAL_NOISE_TOOLTIP,
                val -> cfg.storeNoiseSamples = val);
        y += rowH;

        // ===== Section 2: Display =====
        y += 8;
        widgets.add(new StringWidget(x, y, contentWidth(area, x), 12,
                SETTINGS_GENERAL_SECTION_DISPLAY, mc.font));
        y += 16;

        y = addCheckboxRow(x, y, SETTINGS_GENERAL_BIOME_COUNTS, cfg.showBiomeCounts,
                SETTINGS_GENERAL_BIOME_COUNTS_TOOLTIP, val -> cfg.showBiomeCounts = val);
        y += rowH;
        y = addCheckboxRow(x, y, SETTINGS_GENERAL_ANALYSIS_BUTTON, cfg.showAnalysisButton,
                SETTINGS_GENERAL_ANALYSIS_BUTTON_TOOLTIP, val -> cfg.showAnalysisButton = val);
        y += rowH;
        y = addCheckboxRow(x, y, SETTINGS_GENERAL_SEED_SEARCH_BUTTON, cfg.showSeedSearchButton,
                SETTINGS_GENERAL_SEED_SEARCH_BUTTON_TOOLTIP, val -> cfg.showSeedSearchButton = val);
        y += rowH;
        y = addSliderRow(x, y, area, SETTINGS_GENERAL_SEARCH_MIN_AREA,
                cfg.searchMinAreaPercent, 0, 100, SETTINGS_GENERAL_SEARCH_MIN_AREA_TOOLTIP,
                val -> cfg.searchMinAreaPercent = val);
        y += rowH;
        y = addSliderRow(x, y, area, SETTINGS_GENERAL_SEARCH_MAX_DISTANCE,
                cfg.searchMaxDistance, 0, 4096, SETTINGS_GENERAL_SEARCH_MAX_DISTANCE_TOOLTIP,
                val -> cfg.searchMaxDistance = val);
        y += rowH;
        y = addCheckboxRow(x, y, SETTINGS_GENERAL_CONTROLS, cfg.showControls,
                SETTINGS_GENERAL_CONTROLS_TOOLTIP,
                val -> cfg.showControls = val);
        y += rowH;
        y = addCheckboxRow(x, y, SETTINGS_GENERAL_FRAMETIME, cfg.showFrameTime,
                SETTINGS_GENERAL_FRAMETIME_TOOLTIP,
                val -> cfg.showFrameTime = val);
        y += rowH;
        y = addCheckboxRow(x, y, SETTINGS_GENERAL_MINIMAP, cfg.showMinimap,
                SETTINGS_GENERAL_MINIMAP_TOOLTIP,
                val -> cfg.showMinimap = val);
        y += rowH;
        y = addCheckboxRow(x, y, SETTINGS_GENERAL_STATISTICS, cfg.showStatistics,
                SETTINGS_GENERAL_STATISTICS_TOOLTIP,
                val -> cfg.showStatistics = val);
        y += rowH;
        y = addCheckboxRow(x, y, SETTINGS_GENERAL_COORDINATES, cfg.showCoordinates,
                SETTINGS_GENERAL_COORDINATES_TOOLTIP,
                val -> cfg.showCoordinates = val);
        y += rowH;
        y = addCheckboxRow(x, y, SETTINGS_GENERAL_ZOOM, cfg.scrollWheelZooms,
                SETTINGS_GENERAL_ZOOM_TOOLTIP,
                val -> cfg.scrollWheelZooms = val);
        y += rowH;
        y = addCheckboxRow(x, y, SETTINGS_GENERAL_OPEN_AT_PLAYER, cfg.openAtPlayer,
                SETTINGS_GENERAL_OPEN_AT_PLAYER_TOOLTIP,
                val -> cfg.openAtPlayer = val);
        y += rowH;
        y = addCheckboxRow(x, y, SETTINGS_GENERAL_HOVER_NOISE, cfg.hoverNoiseValues,
                SETTINGS_GENERAL_HOVER_NOISE_TOOLTIP,
                val -> cfg.hoverNoiseValues = val);
        y += rowH;

        // ===== Section 3: Other =====
        y += 8;
        widgets.add(new StringWidget(x, y, contentWidth(area, x), 12,
                SETTINGS_GENERAL_SECTION_OTHER, mc.font));
        y += 16;

        // Preload
        y = addCheckboxRow(x, y, SETTINGS_GENERAL_PRELOAD, cfg.enablePreload,
                SETTINGS_GENERAL_PRELOAD_TOOLTIP,
                val -> cfg.enablePreload = val);
        y += rowH;
        y = addCheckboxRow(x, y, SETTINGS_GENERAL_PRELOAD_IDLE,
                cfg.preloadOnlyWhenIdle, SETTINGS_GENERAL_PRELOAD_IDLE_TOOLTIP,
                val -> cfg.preloadOnlyWhenIdle = val);
        y += rowH;
        y = addSliderRow(x, y, area, SETTINGS_GENERAL_PRELOAD_RADIUS,
                cfg.preloadRadius, 0, 512, SETTINGS_GENERAL_PRELOAD_RADIUS_TOOLTIP,
                val -> cfg.preloadRadius = val);
        y += rowH;

        // Menu toggles
        y += 4;
        y = addCheckboxRow(x, y, SETTINGS_GENERAL_SHOW_IN_MENU, cfg.showInPauseMenu,
                SETTINGS_GENERAL_SHOW_IN_MENU_TOOLTIP,
                val -> cfg.showInPauseMenu = val);
        y += rowH;
        y = addCheckboxRow(x, y, SETTINGS_GENERAL_SHOW_PLAYER, cfg.showPlayer,
                SETTINGS_GENERAL_SHOW_PLAYER_TOOLTIP,
                val -> cfg.showPlayer = val);
        y += rowH;

        // ===== Section 4: Terrain Enhancement =====
        y += 8;
        widgets.add(new StringWidget(x, y, contentWidth(area, x), 12,
                Component.translatable("world_preview.settings.general.section.terrain"), mc.font));
        y += 16;

        y = addCheckboxRow(x, y, SETTINGS_NOISE_GRADIENTS, cfg.usePerNoiseTypeGradients,
                SETTINGS_NOISE_GRADIENTS_TOOLTIP,
                val -> cfg.usePerNoiseTypeGradients = val);
        y += rowH;

        y = addCheckboxRow(x, y, SETTINGS_NOISE_TERRAIN_OVERLAY, cfg.noiseTerrainOverlay,
                SETTINGS_NOISE_TERRAIN_OVERLAY_TOOLTIP,
                val -> cfg.noiseTerrainOverlay = val);
        y += rowH;

        y = addCheckboxRow(x, y, SETTINGS_NOISE_ISOLINES, cfg.noiseIsolines,
                SETTINGS_NOISE_ISOLINES_TOOLTIP,
                val -> cfg.noiseIsolines = val);
        y += rowH;
        isolineBandsWidget = addSliderRowWidget(x, y, area,
                Component.translatable("world_preview.settings.general.noise_isoline_bands", cfg.noiseIsolineBands),
                cfg.noiseIsolineBands, 2, 16, SETTINGS_NOISE_ISOLINE_BANDS_TOOLTIP,
                val -> cfg.noiseIsolineBands = val);
        y += rowH;

        y = addCheckboxRow(x, y, SETTINGS_HILLSHADE, cfg.enableHillshade,
                SETTINGS_HILLSHADE_TOOLTIP,
                val -> cfg.enableHillshade = val);
        y += rowH;
        biomeTerrainShadingWidget = addCheckboxRowWidget(x, y,
                SETTINGS_GENERAL_BIOME_TERRAIN_SHADING, cfg.biomeTerrainShading,
                SETTINGS_GENERAL_BIOME_TERRAIN_SHADING_TOOLTIP,
                val -> cfg.biomeTerrainShading = val);
        y += rowH;
        // Relief detail only: the biome colours stay at full resolution.
        biomeTerrainShadingQualityWidget = addSliderRowWidget(x, y, area,
                SETTINGS_GENERAL_BIOME_TERRAIN_SHADING_QUALITY,
                cfg.biomeTerrainShadingQuality, 1, 3,
                SETTINGS_GENERAL_BIOME_TERRAIN_SHADING_QUALITY_TOOLTIP,
                val -> cfg.biomeTerrainShadingQuality = val,
                GeneralSettingsPage::biomeShadingQualityName);
        y += rowH;
        biomeTerrainPaletteWidget = addCheckboxRowWidget(x, y,
                SETTINGS_GENERAL_BIOME_TERRAIN_PALETTE, cfg.biomeTerrainPalette,
                SETTINGS_GENERAL_BIOME_TERRAIN_PALETTE_TOOLTIP,
                val -> cfg.biomeTerrainPalette = val);
        y += rowH;
        hillshadeSliders.add(addSliderRowWidget(x, y, area,
                Component.translatable("world_preview.settings.general.hillshade_azimuth", (int) cfg.hillshadeAzimuth),
                (int) cfg.hillshadeAzimuth, 0, 360, null,
                val -> cfg.hillshadeAzimuth = val));
        y += rowH;
        hillshadeSliders.add(addSliderRowWidget(x, y, area,
                Component.translatable("world_preview.settings.general.hillshade_altitude", (int) cfg.hillshadeAltitude),
                (int) cfg.hillshadeAltitude, 0, 90, null,
                val -> cfg.hillshadeAltitude = val));
        y += rowH;
        hillshadeSliders.add(addSliderRowWidget(x, y, area,
                Component.translatable("world_preview.settings.general.hillshade_ambient", cfg.hillshadeAmbient),
                (int) (cfg.hillshadeAmbient * 100), 0, 100, null,
                val -> cfg.hillshadeAmbient = val / 100f));
        y += rowH;
        hillshadeSliders.add(addSliderRowWidget(x, y, area,
                Component.translatable("world_preview.settings.general.hillshade_exaggeration", cfg.hillshadeExaggeration),
                (int) (cfg.hillshadeExaggeration * 10), 1, 50, null,
                val -> cfg.hillshadeExaggeration = val / 10f));
        y += rowH;

        y = addCheckboxRow(x, y, SETTINGS_CONTOURS, cfg.enableContours,
                SETTINGS_CONTOURS_TOOLTIP,
                val -> cfg.enableContours = val);
        y += rowH;
        contourIntervalWidget = addSliderRowWidget(x, y, area,
                Component.translatable("world_preview.settings.general.contour_interval", cfg.contourInterval),
                cfg.contourInterval, 5, 64, SETTINGS_CONTOUR_INTERVAL_TOOLTIP,
                val -> cfg.contourInterval = val);
        y += rowH;
        contourMinorWidget = addCheckboxRowWidget(x, y, SETTINGS_CONTOUR_MINOR, cfg.contourMinorLines,
                SETTINGS_CONTOUR_MINOR_TOOLTIP,
                val -> cfg.contourMinorLines = val);
        y += rowH;

        // Export button
        y += 8;
        Button exportBtn = Button.builder(SETTINGS_GENERAL_EXPORT, b -> {
            String path = previewContainer.previewDisplay().exportImage();
            Component resultMsg = path != null
                    ? Component.translatable("world_preview.preview.export_image.success", path)
                    : Component.translatable("world_preview.preview.export_image.failed");
            b.setMessage(resultMsg);
            if (path != null) {
                WorldPreview.LOGGER.info("Preview image exported to: {}", path);
            } else {
                WorldPreview.LOGGER.warn("Failed to export preview image");
            }
            if (Minecraft.getInstance().player != null) {
Minecraft.getInstance().player.displayClientMessage(resultMsg, false);
            }
            new java.util.Timer(true).schedule(new java.util.TimerTask() {
                @Override
                public void run() {
                    Minecraft.getInstance().execute(() -> b.setMessage(SETTINGS_GENERAL_EXPORT));
                }
            }, 3000);
        }).bounds(x, y, controlWidth(area, x), 20).build();
        exportBtn.setTooltip(Tooltip.create(SETTINGS_GENERAL_EXPORT_TOOLTIP));
        widgets.add(exportBtn);
        y += rowH;

        y += 4;
        Button terrainExportBtn = Button.builder(TERRAIN_EXPORT_OPEN, b -> {
            previewContainer.openTerrainExportScreen(returnTo != null ? returnTo : previewContainer.parentScreen());
        }).bounds(x, y, controlWidth(area, x), 20).build();
        terrainExportBtn.setTooltip(Tooltip.create(TERRAIN_EXPORT_OPEN_TOOLTIP));
        widgets.add(terrainExportBtn);
    }

    @Override
    public void reset() {
        WorldPreviewConfig defaults = WorldPreviewConfig.defaults();
        cfg.setNumThreads(defaults.numThreads());
        cfg.buildFullVertChunk = defaults.buildFullVertChunk;
        cfg.backgroundSampleVertChunk = defaults.backgroundSampleVertChunk;
        cfg.sampleStructures = defaults.sampleStructures;
        cfg.sampleHeightmap = defaults.sampleHeightmap;
        cfg.surfaceEstimateFill = defaults.surfaceEstimateFill;
        cfg.surfaceEstimateBiomeView = defaults.surfaceEstimateBiomeView;
        cfg.cachePreviewRuntime = defaults.cachePreviewRuntime;
        cfg.sampleIntersections = defaults.sampleIntersections;
        cfg.storeNoiseSamples = defaults.storeNoiseSamples;
        cfg.showBiomeCounts = defaults.showBiomeCounts;
        cfg.showAnalysisButton = defaults.showAnalysisButton;
        cfg.showSeedSearchButton = defaults.showSeedSearchButton;
        cfg.searchMinAreaPercent = defaults.searchMinAreaPercent;
        cfg.searchMaxDistance = defaults.searchMaxDistance;
        cfg.showControls = defaults.showControls;
        cfg.showFrameTime = defaults.showFrameTime;
        cfg.showMinimap = defaults.showMinimap;
        cfg.showStatistics = defaults.showStatistics;
        cfg.showCoordinates = defaults.showCoordinates;
        cfg.scrollWheelZooms = defaults.scrollWheelZooms;
        cfg.dragDownsamples = defaults.dragDownsamples;
        cfg.openAtPlayer = defaults.openAtPlayer;
        cfg.hoverNoiseValues = defaults.hoverNoiseValues;
        cfg.enablePreload = defaults.enablePreload;
        cfg.preloadOnlyWhenIdle = defaults.preloadOnlyWhenIdle;
        cfg.preloadRadius = defaults.preloadRadius;
        cfg.showInPauseMenu = defaults.showInPauseMenu;
        cfg.showPlayer = defaults.showPlayer;
        cfg.usePerNoiseTypeGradients = defaults.usePerNoiseTypeGradients;
        cfg.noiseTerrainOverlay = defaults.noiseTerrainOverlay;
        cfg.noiseIsolines = defaults.noiseIsolines;
        cfg.noiseIsolineBands = defaults.noiseIsolineBands;
        cfg.enableHillshade = defaults.enableHillshade;
        cfg.biomeTerrainShading = defaults.biomeTerrainShading;
        cfg.biomeTerrainShadingQuality = defaults.biomeTerrainShadingQuality;
        cfg.biomeTerrainPalette = defaults.biomeTerrainPalette;
        cfg.hillshadeAzimuth = defaults.hillshadeAzimuth;
        cfg.hillshadeAltitude = defaults.hillshadeAltitude;
        cfg.hillshadeAmbient = defaults.hillshadeAmbient;
        cfg.hillshadeExaggeration = defaults.hillshadeExaggeration;
        cfg.enableContours = defaults.enableContours;
        cfg.contourInterval = defaults.contourInterval;
        cfg.contourMinorLines = defaults.contourMinorLines;
    }

    @Override
    public void tick() {
        // Master/slave enablement, applied every tick rather than from change
        // callbacks so it also holds after reset() and after the page is
        // rebuilt when the settings screen resizes.
        syncEnabled(backgroundSampleWidget, !cfg.buildFullVertChunk);
        syncEnabled(surfaceEstimateBiomeWidget, cfg.surfaceEstimateFill);
        syncEnabled(isolineBandsWidget, cfg.noiseIsolines);
        // Hillshade and contours only render in the heightmap view, and that
        // view requires height samples to exist at all.
        final boolean heightViewAvailable = cfg.sampleHeightmap || cfg.noiseTerrainOverlay;
        // The biome view can get its heights from the surface estimate when no
        // height layer is sampled; the shading toggle forces that pass on.
        final boolean terrainHeightAvailable = heightViewAvailable || cfg.surfaceEstimateFill;
        syncEnabled(biomeTerrainShadingWidget, terrainHeightAvailable);
        syncEnabled(biomeTerrainShadingQualityWidget,
                (cfg.biomeTerrainShading || cfg.biomeTerrainPalette) && terrainHeightAvailable);
        syncEnabled(biomeTerrainPaletteWidget, terrainHeightAvailable);
        final boolean hillshadeActive = (cfg.enableHillshade && heightViewAvailable)
                || ((cfg.biomeTerrainShading || cfg.biomeTerrainPalette) && terrainHeightAvailable);
        for (AbstractSliderButton slider : hillshadeSliders) {
            syncEnabled(slider, hillshadeActive);
        }
        syncEnabled(contourIntervalWidget, cfg.enableContours && heightViewAvailable);
        syncEnabled(contourMinorWidget, cfg.enableContours && heightViewAvailable);
    }

    /** Slider message for a quality tier: 1 = low, 2 = high, 3 = ultra. */
    private static Component biomeShadingQualityName(int quality) {
        return switch (quality) {
            case 1 -> Component.translatable("world_preview.settings.general.biome_terrain_shading_quality.low");
            case 2 -> Component.translatable("world_preview.settings.general.biome_terrain_shading_quality.high");
            default -> Component.translatable("world_preview.settings.general.biome_terrain_shading_quality.ultra");
        };
    }

    private static void syncEnabled(@Nullable AbstractWidget widget, boolean enabled) {
        if (widget != null && widget.active != enabled) {
            widget.active = enabled;
        }
    }
}
