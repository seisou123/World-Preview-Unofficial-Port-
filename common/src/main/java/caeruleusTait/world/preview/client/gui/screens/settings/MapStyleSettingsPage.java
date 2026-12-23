package caeruleusTait.world.preview.client.gui.screens.settings;

import caeruleusTait.world.preview.WorldPreviewConfig;
import caeruleusTait.world.preview.client.gui.screens.PreviewContainer;
import caeruleusTait.world.preview.domain.ui.PageCategory;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.AbstractSliderButton;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.components.Checkbox;
import net.minecraft.client.gui.components.StringWidget;
import net.minecraft.client.gui.navigation.ScreenRectangle;
import net.minecraft.network.chat.Component;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;

import static caeruleusTait.world.preview.client.WorldPreviewComponents.*;

public class MapStyleSettingsPage extends AbstractSettingsPage {

    private final WorldPreviewConfig cfg;

    private Checkbox biomeTerrainShadingWidget;
    private AbstractSliderButton biomeTerrainShadingQualityWidget;
    private Checkbox biomeTerrainPaletteWidget;
    private AbstractSliderButton isolineBandsWidget;
    private final List<AbstractSliderButton> hillshadeSliders = new ArrayList<>();
    private AbstractSliderButton contourIntervalWidget;
    private Checkbox contourMinorWidget;

    public MapStyleSettingsPage(WorldPreviewConfig cfg) {
        super("map_style", PageCategory.MAP_STYLE);
        this.cfg = cfg;
    }

    @Override
    public void build(ScreenRectangle area, PreviewContainer previewContainer) {
        widgets.clear();
        hillshadeSliders.clear();

        int x = area.left() + SettingsTheme.CONTENT_PADDING;
        int y = area.top() + 4;
        int rowH = SettingsTheme.ROW_HEIGHT + SettingsTheme.ROW_VSPACE;
        Minecraft mc = Minecraft.getInstance();

        widgets.add(new StringWidget(x, y, contentWidth(area, x), 12,
                Component.translatable("world_preview.settings.map_style.title"), mc.font));
        y += 20;

        y = addSection(x, y, area, Component.translatable("world_preview.settings.map_style.section.noise"));
        addCheckboxRow(x, y, area, SETTINGS_NOISE_GRADIENTS, cfg.usePerNoiseTypeGradients,
                SETTINGS_NOISE_GRADIENTS_TOOLTIP,
                val -> cfg.usePerNoiseTypeGradients = val);
        y += rowH;
        addCheckboxRow(x, y, area, SETTINGS_NOISE_TERRAIN_OVERLAY, cfg.noiseTerrainOverlay,
                SETTINGS_NOISE_TERRAIN_OVERLAY_TOOLTIP,
                val -> cfg.noiseTerrainOverlay = val);
        y += rowH;
        addCheckboxRow(x, y, area, SETTINGS_NOISE_ISOLINES, cfg.noiseIsolines,
                SETTINGS_NOISE_ISOLINES_TOOLTIP,
                val -> cfg.noiseIsolines = val);
        y += rowH;
        isolineBandsWidget = addSliderRowWidget(x, y, area,
                Component.translatable("world_preview.settings.general.noise_isoline_bands", cfg.noiseIsolineBands),
                cfg.noiseIsolineBands, 2, 16, SETTINGS_NOISE_ISOLINE_BANDS_TOOLTIP,
                val -> cfg.noiseIsolineBands = val);
        y += formRowHeight(area, x);

        y = addSection(x, y, area, Component.translatable("world_preview.settings.map_style.section.lighting"));
        addCheckboxRow(x, y, area, SETTINGS_HILLSHADE, cfg.enableHillshade,
                SETTINGS_HILLSHADE_TOOLTIP,
                val -> cfg.enableHillshade = val);
        y += rowH;
        biomeTerrainShadingWidget = addCheckboxRowWidget(x, y, area,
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
                MapStyleSettingsPage::biomeShadingQualityName);
        y += formRowHeight(area, x);
        biomeTerrainPaletteWidget = addCheckboxRowWidget(x, y, area,
                SETTINGS_GENERAL_BIOME_TERRAIN_PALETTE, cfg.biomeTerrainPalette,
                SETTINGS_GENERAL_BIOME_TERRAIN_PALETTE_TOOLTIP,
                val -> cfg.biomeTerrainPalette = val);
        y += rowH;
        hillshadeSliders.add(addSliderRowWidget(x, y, area,
                Component.translatable("world_preview.settings.general.hillshade_azimuth", (int) cfg.hillshadeAzimuth),
                (int) cfg.hillshadeAzimuth, 0, 360, null,
                val -> cfg.hillshadeAzimuth = val));
        y += formRowHeight(area, x);
        hillshadeSliders.add(addSliderRowWidget(x, y, area,
                Component.translatable("world_preview.settings.general.hillshade_altitude", (int) cfg.hillshadeAltitude),
                (int) cfg.hillshadeAltitude, 0, 90, null,
                val -> cfg.hillshadeAltitude = val));
        y += formRowHeight(area, x);
        hillshadeSliders.add(addSliderRowWidget(x, y, area,
                Component.translatable("world_preview.settings.general.hillshade_ambient", cfg.hillshadeAmbient),
                (int) (cfg.hillshadeAmbient * 100), 0, 100, null,
                val -> cfg.hillshadeAmbient = val / 100f));
        y += formRowHeight(area, x);
        hillshadeSliders.add(addSliderRowWidget(x, y, area,
                Component.translatable("world_preview.settings.general.hillshade_exaggeration", cfg.hillshadeExaggeration),
                (int) (cfg.hillshadeExaggeration * 10), 1, 50, null,
                val -> cfg.hillshadeExaggeration = val / 10f));
        y += formRowHeight(area, x);

        y = addSection(x, y, area, Component.translatable("world_preview.settings.map_style.section.contours"));
        addCheckboxRow(x, y, area, SETTINGS_CONTOURS, cfg.enableContours,
                SETTINGS_CONTOURS_TOOLTIP,
                val -> cfg.enableContours = val);
        y += rowH;
        contourIntervalWidget = addSliderRowWidget(x, y, area,
                Component.translatable("world_preview.settings.general.contour_interval", cfg.contourInterval),
                cfg.contourInterval, 5, 64, SETTINGS_CONTOUR_INTERVAL_TOOLTIP,
                val -> cfg.contourInterval = val);
        y += formRowHeight(area, x);
        contourMinorWidget = addCheckboxRowWidget(x, y, area, SETTINGS_CONTOUR_MINOR, cfg.contourMinorLines,
                SETTINGS_CONTOUR_MINOR_TOOLTIP,
                val -> cfg.contourMinorLines = val);

        syncEnabledStates();
    }

    @Override
    public void reset() {
        WorldPreviewConfig defaults = WorldPreviewConfig.defaults();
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
        syncEnabledStates();
    }

    @Override
    public void tick() {
        syncEnabledStates();
    }

    private void syncEnabledStates() {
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
