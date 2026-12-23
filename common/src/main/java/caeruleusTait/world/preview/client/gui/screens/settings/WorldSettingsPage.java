package caeruleusTait.world.preview.client.gui.screens.settings;

import caeruleusTait.world.preview.RenderSettings;
import caeruleusTait.world.preview.WorldPreviewConfig;
import caeruleusTait.world.preview.client.gui.screens.PreviewContainer;
import caeruleusTait.world.preview.domain.ui.PageCategory;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.CycleButton;
import net.minecraft.client.gui.components.StringWidget;
import net.minecraft.client.gui.navigation.ScreenRectangle;
import net.minecraft.locale.Language;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;

import java.util.Comparator;
import java.util.List;

import static caeruleusTait.world.preview.client.WorldPreviewComponents.*;

public class WorldSettingsPage extends AbstractSettingsPage {

    // Match the container's default without initializing LevelStem in headless tests.
    private static final ResourceLocation OVERWORLD = ResourceLocation.withDefaultNamespace("overworld");

    private final WorldPreviewConfig cfg;
    private final RenderSettings rs;
    private final PreviewContainer previewContainer;
    private final SettingsScreen returnTo;

    public WorldSettingsPage(WorldPreviewConfig cfg, RenderSettings rs,
                             PreviewContainer previewContainer, SettingsScreen returnTo) {
        super("world", PageCategory.WORLD);
        this.cfg = cfg;
        this.rs = rs;
        this.previewContainer = previewContainer;
        this.returnTo = returnTo;
    }

    @Override
    public void build(ScreenRectangle area, PreviewContainer ignored) {
        widgets.clear();

        int x = area.left() + SettingsTheme.CONTENT_PADDING;
        int y = addSection(x, area.top() + 4, area, SETTINGS_DIM_HEAD);
        int rowH = SettingsTheme.ROW_HEIGHT + SettingsTheme.ROW_VSPACE;
        int width = controlWidth(area, x);
        Minecraft mc = Minecraft.getInstance();

        List<ResourceLocation> keys = previewContainer.levelStemKeys();
        if (keys == null || keys.isEmpty()) {
            widgets.add(new StringWidget(x, y, contentWidth(area, x), 24,
                    Component.translatable("world_preview.settings.dimensions.empty"), mc.font).alignLeft());
            y += 24 + SettingsTheme.ROW_VSPACE;
        } else {
            ResourceLocation[] dims = keys.stream()
                    .sorted(Comparator.comparing(ResourceLocation::toString))
                    .toArray(ResourceLocation[]::new);
            ResourceLocation selected = displayDimension(rs.dimension, keys);
            CycleButton<ResourceLocation> dimBtn = CycleButton.<ResourceLocation>builder(id -> {
                String langKey = id.toLanguageKey("dimension");
                return Language.getInstance().has(langKey)
                        ? Component.translatable(langKey) : Component.literal(id.toString());
            }).withValues(dims).withInitialValue(selected).create(x, y, width, 20, SETTINGS_DIM_TITLE,
                    (btn, val) -> rs.dimension = val);
            widgets.add(dimBtn);
            y += rowH;
        }

        y = addSection(x, y + 8, area, SETTINGS_BIOMES_TITLE);
        widgets.add(new StringWidget(x, y, contentWidth(area, x), 12,
                Component.translatable("world_preview.settings.biomes.open.desc"), mc.font).alignLeft());
        y += 16;
        Button openBtn = Button.builder(Component.translatable("world_preview.settings.biomes.open"), b -> {
            // Read the same draft at click time, since the cycle button can change it in place.
            ResourceLocation filterDimension = displayDimension(rs.dimension, previewContainer.levelStemKeys());
            mc.setScreen(new BiomesEditorScreen(returnTo, previewContainer, filterDimension));
        }).bounds(x, y, width, 20).build();
        widgets.add(openBtn);
        y += rowH;

        y = addSection(x, y + 8, area, Component.translatable("world_preview.settings.world.section.search_defaults"));
        addSliderRow(x, y, area, SETTINGS_GENERAL_SEARCH_MIN_AREA,
                cfg.searchMinAreaPercent, 0, 100, SETTINGS_GENERAL_SEARCH_MIN_AREA_TOOLTIP,
                val -> cfg.searchMinAreaPercent = val);
        y += formRowHeight(area, x);
        addSliderRow(x, y, area, SETTINGS_GENERAL_SEARCH_MAX_DISTANCE,
                cfg.searchMaxDistance, 0, 4096, SETTINGS_GENERAL_SEARCH_MAX_DISTANCE_TOOLTIP,
                val -> cfg.searchMaxDistance = val);
        y += formRowHeight(area, x);
    }

    @Override
    public void reset() {
        WorldPreviewConfig defaults = WorldPreviewConfig.defaults();
        rs.dimension = null;
        cfg.searchMinAreaPercent = defaults.searchMinAreaPercent;
        cfg.searchMaxDistance = defaults.searchMaxDistance;
    }

    /**
     * Keeps an available key, otherwise prefers the Overworld and then the first sorted key.
     * Used for display and filtering only: a null (default) or stale draft value is not changed.
     */
    static ResourceLocation displayDimension(ResourceLocation current, List<ResourceLocation> keys) {
        if (keys == null || keys.isEmpty()) {
            return null;
        }
        if (current != null && keys.contains(current)) {
            return current;
        }
        if (keys.contains(OVERWORLD)) {
            return OVERWORLD;
        }
        return keys.stream()
                .sorted(Comparator.comparing(ResourceLocation::toString))
                .findFirst()
                .orElse(null);
    }
}
