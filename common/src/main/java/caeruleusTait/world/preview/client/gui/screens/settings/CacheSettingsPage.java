package caeruleusTait.world.preview.client.gui.screens.settings;

import caeruleusTait.world.preview.WorldPreview;
import caeruleusTait.world.preview.WorldPreviewConfig;
import caeruleusTait.world.preview.client.gui.screens.PreviewContainer;
import caeruleusTait.world.preview.domain.ui.PageCategory;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.StringWidget;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.client.gui.navigation.ScreenRectangle;
import net.minecraft.network.chat.Component;
import org.jetbrains.annotations.Nullable;

import java.util.Timer;
import java.util.TimerTask;

import static caeruleusTait.world.preview.client.WorldPreviewComponents.*;

public class CacheSettingsPage extends AbstractSettingsPage {

    private static final Component CLEAR_ANALYSIS = Component.translatable("world_preview.settings.cache.clear.analysis");
    private static final Component CLEAR_ANALYSIS_TOOLTIP = Component.translatable("world_preview.settings.cache.clear.analysis.tooltip");

    private final WorldPreviewConfig cfg;
    private final PreviewContainer previewContainer;
    @Nullable
    private final SettingsScreen returnTo;

    public CacheSettingsPage(WorldPreviewConfig cfg, PreviewContainer previewContainer) {
        this(cfg, previewContainer, null);
    }

    public CacheSettingsPage(WorldPreviewConfig cfg, PreviewContainer previewContainer,
                             @Nullable SettingsScreen returnTo) {
        super("cache", PageCategory.CACHE);
        this.cfg = cfg;
        this.previewContainer = previewContainer;
        this.returnTo = returnTo;
    }

    @Override
    public void build(ScreenRectangle area, PreviewContainer ignored) {
        widgets.clear();

        int x = area.left() + SettingsTheme.CONTENT_PADDING;
        int y = area.top() + 4;
        int rowH = SettingsTheme.ROW_HEIGHT + SettingsTheme.ROW_VSPACE;
        int width = controlWidth(area, x);
        Minecraft mc = Minecraft.getInstance();

        widgets.add(new StringWidget(x, y, contentWidth(area, x), 12,
                SETTINGS_CACHE_DESC, mc.font).alignLeft());
        y += 16;

        y = addSection(x, y, area, Component.translatable("world_preview.settings.cache.section.runtime"));
        addCheckboxRow(x, y, area, SETTINGS_GENERAL_RUNTIME_CACHE, cfg.cachePreviewRuntime,
                SETTINGS_GENERAL_RUNTIME_CACHE_TOOLTIP,
                val -> cfg.cachePreviewRuntime = val);
        y += rowH;

        y = addSection(x, y + 8, area, Component.translatable("world_preview.settings.cache.section.disk"));
        addCheckboxRow(x, y, area, SETTINGS_CACHE_G_ENABLE, cfg.cacheInGame,
                val -> cfg.cacheInGame = val);
        y += rowH;
        addCheckboxRow(x, y, area, SETTINGS_CACHE_N_ENABLE, cfg.cacheInNew,
                val -> cfg.cacheInNew = val);
        y += rowH;
        addCheckboxRow(x, y, area, SETTINGS_CACHE_COMPRESSION, cfg.enableCompression,
                SETTINGS_CACHE_COMPRESSION_TOOLTIP,
                val -> cfg.enableCompression = val);
        y += rowH;

        y = addSection(x, y + 8, area, Component.translatable("world_preview.settings.cache.section.export"));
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
            if (mc.player != null) {
                mc.player.displayClientMessage(resultMsg, false);
            }
            new Timer(true).schedule(new TimerTask() {
                @Override
                public void run() {
                    mc.execute(() -> b.setMessage(SETTINGS_GENERAL_EXPORT));
                }
            }, 3000);
        }).bounds(x, y, width, 20).build();
        exportBtn.setTooltip(Tooltip.create(SETTINGS_GENERAL_EXPORT_TOOLTIP));
        widgets.add(exportBtn);
        y += rowH;

        Button terrainExportBtn = Button.builder(TERRAIN_EXPORT_OPEN, b -> {
            previewContainer.openTerrainExportScreen(returnTo != null ? returnTo : previewContainer.parentScreen());
        }).bounds(x, y, width, 20).build();
        terrainExportBtn.setTooltip(Tooltip.create(TERRAIN_EXPORT_OPEN_TOOLTIP));
        widgets.add(terrainExportBtn);
        y += rowH;

        y = addSection(x, y + 8, area, Component.translatable("world_preview.settings.cache.section.cleanup"));
        Button clearBtn = Button.builder(SETTINGS_CACHE_CLEAR, b -> {
            try {
                previewContainer.dataProvider().clearCache();
            } catch (Exception e) {
                if (mc.player != null) {
                    mc.player.displayClientMessage(SETTINGS_CACHE_CLEAR_FAILED, false);
                }
            }
        }).bounds(x, y, width, 20).build();
        clearBtn.setTooltip(Tooltip.create(SETTINGS_CACHE_CLEAR_TOOLTIP));
        widgets.add(clearBtn);

        y += 28;
        Button clearAnalysisBtn = Button.builder(CLEAR_ANALYSIS, b -> {
            try {
                WorldPreview.get().clearAnalysisData();
            } catch (Exception e) {
                if (mc.player != null) {
                    mc.player.displayClientMessage(SETTINGS_CACHE_CLEAR_FAILED, false);
                }
            }
        }).bounds(x, y, width, 20).build();
        clearAnalysisBtn.setTooltip(Tooltip.create(CLEAR_ANALYSIS_TOOLTIP));
        widgets.add(clearAnalysisBtn);
    }

    @Override
    public void reset() {
        WorldPreviewConfig defaults = WorldPreviewConfig.defaults();
        cfg.cachePreviewRuntime = defaults.cachePreviewRuntime;
        cfg.cacheInGame = defaults.cacheInGame;
        cfg.cacheInNew = defaults.cacheInNew;
        cfg.enableCompression = defaults.enableCompression;
    }
}
