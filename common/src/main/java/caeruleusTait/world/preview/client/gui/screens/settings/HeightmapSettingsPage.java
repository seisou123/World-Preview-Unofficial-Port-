package caeruleusTait.world.preview.client.gui.screens.settings;

import caeruleusTait.world.preview.WorldPreviewConfig;
import caeruleusTait.world.preview.backend.color.ColorMap;
import caeruleusTait.world.preview.backend.color.PreviewData;
import caeruleusTait.world.preview.client.gui.screens.PreviewContainer;
import caeruleusTait.world.preview.domain.ui.PageCategory;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.Checkbox;
import net.minecraft.client.gui.components.CycleButton;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.components.StringWidget;
import net.minecraft.client.gui.navigation.ScreenRectangle;
import net.minecraft.network.chat.Component;

import java.util.Map;

import static caeruleusTait.world.preview.client.WorldPreviewComponents.*;

public class HeightmapSettingsPage extends AbstractSettingsPage {

    private final WorldPreviewConfig cfg;
    private final PreviewContainer previewContainer;

    private Checkbox surfaceEstimateBiomeWidget;
    private EditBox minYBox;
    private EditBox maxYBox;

    public HeightmapSettingsPage(WorldPreviewConfig cfg, PreviewContainer previewContainer) {
        super("heightmap", PageCategory.HEIGHTMAP);
        this.cfg = cfg;
        this.previewContainer = previewContainer;
    }

    @Override
    public void build(ScreenRectangle area, PreviewContainer previewContainer) {
        widgets.clear();

        int x = area.left() + SettingsTheme.CONTENT_PADDING;
        int y = area.top() + 4;
        int rowH = SettingsTheme.ROW_HEIGHT + SettingsTheme.ROW_VSPACE;
        Minecraft mc = Minecraft.getInstance();

        y = addSection(x, y, area, Component.translatable("world_preview.settings.heightmap.section.sampling"));
        addCheckboxRow(x, y, area, SETTINGS_GENERAL_HEIGHTMAP, cfg.sampleHeightmap,
                SETTINGS_GENERAL_HEIGHTMAP_TOOLTIP, val -> cfg.sampleHeightmap = val);
        y += rowH;
        addCheckboxRow(x, y, area, SETTINGS_GENERAL_SURFACE_ESTIMATE, cfg.surfaceEstimateFill,
                SETTINGS_GENERAL_SURFACE_ESTIMATE_TOOLTIP, val -> {
                    cfg.surfaceEstimateFill = val;
                    syncSurfaceEstimateBiomeEnabled();
                });
        y += rowH;
        surfaceEstimateBiomeWidget = addCheckboxRowWidget(x, y, area,
                SETTINGS_GENERAL_SURFACE_ESTIMATE_BIOME, cfg.surfaceEstimateBiomeView,
                SETTINGS_GENERAL_SURFACE_ESTIMATE_BIOME_TOOLTIP,
                val -> cfg.surfaceEstimateBiomeView = val);
        syncSurfaceEstimateBiomeEnabled();
        y += rowH;

        y = addSection(x, y, area, Component.translatable("world_preview.settings.heightmap.section.range"));

        // Presets
        java.util.List<PreviewData.HeightmapPresetData> presets = previewContainer.previewData().heightmapPresets();
        if (!presets.isEmpty()) {
            PreviewData.HeightmapPresetData[] presetArray = presets.toArray(PreviewData.HeightmapPresetData[]::new);
            PreviewData.HeightmapPresetData selected = presets.stream()
                    .filter(p -> p.minY() == cfg.heightmapMinY && p.maxY() == cfg.heightmapMaxY)
                    .findFirst()
                    .orElse(presetArray[0]);

            CycleButton<PreviewData.HeightmapPresetData> presetBtn = CycleButton.<PreviewData.HeightmapPresetData>builder(
                    p -> Component.literal(String.format("%s: y=%d-%d", p.name(), p.minY(), p.maxY()))
            ).withValues(presetArray).withInitialValue(selected)
             .create(x, y, controlWidth(area, x), 20,
                     SETTINGS_HEIGHTMAP_PRESETS,
                     (btn, p) -> {
                         cfg.heightmapMinY = p.minY();
                         cfg.heightmapMaxY = p.maxY();
                         if (minYBox != null) minYBox.setValue(String.valueOf(p.minY()));
                         if (maxYBox != null) maxYBox.setValue(String.valueOf(p.maxY()));
                     });
            widgets.add(presetBtn);
            y += rowH;
        }

        int editX = formControlX(area, x);
        int editWidth = Math.min(60, controlWidth(area, editX));

        // Min Y
        widgets.add(new StringWidget(x, y, formLabelWidth(area, x), formLabelHeight(area, x),
                SETTINGS_HEIGHTMAP_MIN_Y, mc.font).alignLeft());
        minYBox = new EditBox(mc.font, editX, formControlY(area, x, y), editWidth, 20,
                SETTINGS_HEIGHTMAP_MIN_Y);
        minYBox.setValue(String.valueOf(cfg.heightmapMinY));
        minYBox.setResponder(s -> {
            if (!s.isEmpty()) {
                if (s.matches("-?\\d*") && parseIntSafe(s) >= -64 && parseIntSafe(s) <= 512) {
                    cfg.heightmapMinY = parseIntSafe(s);
                } else {
                    minYBox.setValue(String.valueOf(cfg.heightmapMinY));
                }
            }
        });
        widgets.add(minYBox);
        y += formRowHeight(area, x);

        // Max Y
        widgets.add(new StringWidget(x, y, formLabelWidth(area, x), formLabelHeight(area, x),
                SETTINGS_HEIGHTMAP_MAX_Y, mc.font).alignLeft());
        maxYBox = new EditBox(mc.font, editX, formControlY(area, x, y), editWidth, 20,
                SETTINGS_HEIGHTMAP_MAX_Y);
        maxYBox.setValue(String.valueOf(cfg.heightmapMaxY));
        maxYBox.setResponder(s -> {
            if (!s.isEmpty()) {
                if (s.matches("-?\\d*") && parseIntSafe(s) >= -64 && parseIntSafe(s) <= 512) {
                    cfg.heightmapMaxY = parseIntSafe(s);
                } else {
                    maxYBox.setValue(String.valueOf(cfg.heightmapMaxY));
                }
            }
        });
        widgets.add(maxYBox);
        y += formRowHeight(area, x);

        // Visual range
        addCheckboxRow(x, y, area, SETTINGS_HEIGHTMAP_VISUAL, cfg.onlySampleInVisualRange,
                val -> cfg.onlySampleInVisualRange = val);
        y += rowH;

        // Colormap
        Map<String, ColorMap> colorMaps = previewContainer.previewData().colorMaps();
        if (!colorMaps.isEmpty()) {
            String[] keys = colorMaps.keySet().stream().sorted().toArray(String[]::new);
            String selectedKey = colorMaps.containsKey(cfg.colorMap) ? cfg.colorMap : keys[0];

            CycleButton<String> colormapBtn = CycleButton.<String>builder(
                    key -> {
                        ColorMap map = colorMaps.get(key);
                        return map != null ? Component.literal(map.name()) : Component.literal(key);
                    }
            ).withValues(keys).withInitialValue(selectedKey)
             .create(x, y, controlWidth(area, x), 20,
                     SETTINGS_HEIGHTMAP_COLORMAP,
                     (btn, val) -> cfg.colorMap = val);
            widgets.add(colormapBtn);
        }
    }

    private int parseIntSafe(String s) {
        try { return Integer.parseInt(s); } catch (NumberFormatException e) { return 0; }
    }

    @Override
    public void tick() {
        syncSurfaceEstimateBiomeEnabled();
    }

    private void syncSurfaceEstimateBiomeEnabled() {
        if (surfaceEstimateBiomeWidget != null) {
            surfaceEstimateBiomeWidget.active = cfg.surfaceEstimateFill;
        }
    }

    @Override
    public void reset() {
        WorldPreviewConfig defaults = WorldPreviewConfig.defaults();
        cfg.sampleHeightmap = defaults.sampleHeightmap;
        cfg.surfaceEstimateFill = defaults.surfaceEstimateFill;
        cfg.surfaceEstimateBiomeView = defaults.surfaceEstimateBiomeView;
        cfg.heightmapMinY = 32;
        cfg.heightmapMaxY = 255;
        cfg.onlySampleInVisualRange = true;
        cfg.colorMap = defaults.colorMap;
        syncSurfaceEstimateBiomeEnabled();
    }
}
