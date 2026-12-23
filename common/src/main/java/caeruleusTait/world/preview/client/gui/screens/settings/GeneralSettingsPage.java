package caeruleusTait.world.preview.client.gui.screens.settings;

import caeruleusTait.world.preview.WorldPreviewConfig;
import caeruleusTait.world.preview.client.gui.screens.PreviewContainer;
import caeruleusTait.world.preview.domain.ui.PageCategory;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.StringWidget;
import net.minecraft.client.gui.navigation.ScreenRectangle;
import net.minecraft.network.chat.Component;

import static caeruleusTait.world.preview.client.WorldPreviewComponents.*;

public class GeneralSettingsPage extends AbstractSettingsPage {

    private final WorldPreviewConfig cfg;

    public GeneralSettingsPage(WorldPreviewConfig cfg, PreviewContainer previewContainer) {
        super("general", PageCategory.GENERAL);
        this.cfg = cfg;
    }

    @Override
    public void build(ScreenRectangle area, PreviewContainer previewContainer) {
        widgets.clear();

        int x = area.left() + SettingsTheme.CONTENT_PADDING;
        int y = area.top() + 4;
        int rowH = SettingsTheme.ROW_HEIGHT + SettingsTheme.ROW_VSPACE;
        Minecraft mc = Minecraft.getInstance();

        widgets.add(new StringWidget(x, y, contentWidth(area, x), 12,
                SETTINGS_GENERAL_HEAD, mc.font).alignLeft());
        y += 20;

        y = addSection(x, y, area, Component.translatable("world_preview.settings.general.section.entries"));
        addCheckboxRow(x, y, area, SETTINGS_GENERAL_SHOW_IN_MENU, cfg.showInPauseMenu,
                SETTINGS_GENERAL_SHOW_IN_MENU_TOOLTIP,
                val -> cfg.showInPauseMenu = val);
        y += rowH;
        addCheckboxRow(x, y, area, SETTINGS_GENERAL_SEED_SEARCH_BUTTON, cfg.showSeedSearchButton,
                SETTINGS_GENERAL_SEED_SEARCH_BUTTON_TOOLTIP, val -> cfg.showSeedSearchButton = val);
        y += rowH;
        addCheckboxRow(x, y, area, SETTINGS_GENERAL_ANALYSIS_BUTTON, cfg.showAnalysisButton,
                SETTINGS_GENERAL_ANALYSIS_BUTTON_TOOLTIP, val -> cfg.showAnalysisButton = val);
        y += rowH;

        y = addSection(x, y, area, Component.translatable("world_preview.settings.general.section.interaction"));
        addCheckboxRow(x, y, area, SETTINGS_GENERAL_ZOOM, cfg.scrollWheelZooms,
                SETTINGS_GENERAL_ZOOM_TOOLTIP,
                val -> cfg.scrollWheelZooms = val);
        y += rowH;
        addCheckboxRow(x, y, area, SETTINGS_GENERAL_OPEN_AT_PLAYER, cfg.openAtPlayer,
                SETTINGS_GENERAL_OPEN_AT_PLAYER_TOOLTIP,
                val -> cfg.openAtPlayer = val);
        y += rowH;

        y = addSection(x, y, area, Component.translatable("world_preview.settings.general.section.map_info"));
        addCheckboxRow(x, y, area, SETTINGS_GENERAL_MINIMAP, cfg.showMinimap,
                SETTINGS_GENERAL_MINIMAP_TOOLTIP,
                val -> cfg.showMinimap = val);
        y += rowH;
        addCheckboxRow(x, y, area, SETTINGS_GENERAL_COORDINATES, cfg.showCoordinates,
                SETTINGS_GENERAL_COORDINATES_TOOLTIP,
                val -> cfg.showCoordinates = val);
        y += rowH;
        addCheckboxRow(x, y, area, SETTINGS_GENERAL_SHOW_PLAYER, cfg.showPlayer,
                SETTINGS_GENERAL_SHOW_PLAYER_TOOLTIP,
                val -> cfg.showPlayer = val);
        y += rowH;
        addCheckboxRow(x, y, area, SETTINGS_GENERAL_BIOME_COUNTS, cfg.showBiomeCounts,
                SETTINGS_GENERAL_BIOME_COUNTS_TOOLTIP, val -> cfg.showBiomeCounts = val);
        y += rowH;
        addCheckboxRow(x, y, area, SETTINGS_GENERAL_CONTROLS, cfg.showControls,
                SETTINGS_GENERAL_CONTROLS_TOOLTIP,
                val -> cfg.showControls = val);
        y += rowH;
        addCheckboxRow(x, y, area, SETTINGS_GENERAL_HOVER_NOISE, cfg.hoverNoiseValues,
                SETTINGS_GENERAL_HOVER_NOISE_TOOLTIP,
                val -> cfg.hoverNoiseValues = val);
    }

    @Override
    public void reset() {
        WorldPreviewConfig defaults = WorldPreviewConfig.defaults();
        cfg.showInPauseMenu = defaults.showInPauseMenu;
        cfg.showSeedSearchButton = defaults.showSeedSearchButton;
        cfg.showAnalysisButton = defaults.showAnalysisButton;
        cfg.scrollWheelZooms = defaults.scrollWheelZooms;
        cfg.openAtPlayer = defaults.openAtPlayer;
        cfg.showMinimap = defaults.showMinimap;
        cfg.showCoordinates = defaults.showCoordinates;
        cfg.showPlayer = defaults.showPlayer;
        cfg.showBiomeCounts = defaults.showBiomeCounts;
        cfg.showControls = defaults.showControls;
        cfg.hoverNoiseValues = defaults.hoverNoiseValues;
    }
}
