package caeruleusTait.world.preview.client.gui.screens.settings;

import caeruleusTait.world.preview.RenderSettings;
import caeruleusTait.world.preview.WorldPreviewConfig;
import caeruleusTait.world.preview.client.gui.screens.PreviewContainer;
import caeruleusTait.world.preview.domain.ui.PageCategory;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.Checkbox;
import net.minecraft.client.gui.components.CycleButton;
import net.minecraft.client.gui.components.StringWidget;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.client.gui.navigation.ScreenRectangle;
import net.minecraft.network.chat.Component;

import static caeruleusTait.world.preview.client.WorldPreviewComponents.*;

public class ResolutionSettingsPage extends AbstractSettingsPage {

    private final WorldPreviewConfig cfg;
    private final RenderSettings rs;
    private Checkbox backgroundSampleWidget;

    public ResolutionSettingsPage(WorldPreviewConfig cfg, RenderSettings rs) {
        super("resolution", PageCategory.RESOLUTION);
        this.cfg = cfg;
        this.rs = rs;
    }

    @Override
    public void build(ScreenRectangle area, PreviewContainer pc) {
        widgets.clear();

        int x = area.left() + SettingsTheme.CONTENT_PADDING;
        int y = area.top() + 4;
        int rowH = SettingsTheme.ROW_HEIGHT + SettingsTheme.ROW_VSPACE;
        Minecraft mc = Minecraft.getInstance();

        y = addSection(x, y, area, Component.translatable("world_preview.settings.sample.section.resolution"));
        // Pixels per chunk
        widgets.add(new StringWidget(x, y, contentWidth(area, x), 12,
                SETTINGS_SAMPLE_PIXELS_TITLE_1, mc.font).alignLeft());
        y += 14;
        widgets.add(new StringWidget(x, y, contentWidth(area, x), 12,
                SETTINGS_SAMPLE_PIXELS_TITLE_2, mc.font).alignLeft());
        y += 14;

        CycleButton<Integer> pixelBtn = createPixelButton(x, y, controlWidth(area, x));
        widgets.add(pixelBtn);
        y += rowH + 4;

        // Sampler type
        widgets.add(new StringWidget(x, y, contentWidth(area, x), 12,
                SETTINGS_SAMPLE_SAMPLE_TITLE_1, mc.font).alignLeft());
        y += 14;
        widgets.add(new StringWidget(x, y, contentWidth(area, x), 12,
                SETTINGS_SAMPLE_SAMPLE_TITLE_2, mc.font).alignLeft());
        y += 14;

        CycleButton<RenderSettings.SamplerType> samplerBtn = CycleButton.<RenderSettings.SamplerType>builder(
                v -> Component.translatable("world_preview.settings.sample.sampler.name." + v.name())
        ).withValues(RenderSettings.SamplerType.values()).withInitialValue(rs.samplerType)
         .create(x, y, controlWidth(area, x), 20,
                 SETTINGS_SAMPLE_SAMPLE_TITLE_1,
                 (btn, val) -> rs.samplerType = val);
        samplerBtn.setTooltip(Tooltip.create(SETTINGS_SAMPLE_SAMPLE_TITLE_2));
        widgets.add(samplerBtn);
        y += rowH;

        y = addSection(x, y, area, Component.translatable("world_preview.settings.sample.section.layers"));
        addCheckboxRow(x, y, area, SETTINGS_GENERAL_FC, cfg.buildFullVertChunk,
                SETTINGS_GENERAL_FC_TOOLTIP, val -> {
                    cfg.buildFullVertChunk = val;
                    syncBackgroundSampleEnabled();
                });
        y += rowH;
        backgroundSampleWidget = addCheckboxRowWidget(x, y, area, SETTINGS_GENERAL_BG,
                cfg.backgroundSampleVertChunk, SETTINGS_GENERAL_BG_TOOLTIP,
                val -> cfg.backgroundSampleVertChunk = val);
        syncBackgroundSampleEnabled();
        y += rowH;
        addCheckboxRow(x, y, area, SETTINGS_GENERAL_STRUCT, cfg.sampleStructures,
                SETTINGS_GENERAL_STRUCT_TOOLTIP, val -> cfg.sampleStructures = val);
        y += rowH;
        addCheckboxRow(x, y, area, SETTINGS_GENERAL_INTERSECT, cfg.sampleIntersections,
                SETTINGS_GENERAL_INTERSECT_TOOLTIP, val -> cfg.sampleIntersections = val);
        y += rowH;
        addCheckboxRow(x, y, area, SETTINGS_GENERAL_NOISE, cfg.storeNoiseSamples,
                SETTINGS_GENERAL_NOISE_TOOLTIP, val -> cfg.storeNoiseSamples = val);
        y += rowH;

        y = addSection(x, y, area, Component.translatable("world_preview.settings.sample.section.resources"));
        int maxThreads = Math.max(1, Runtime.getRuntime().availableProcessors());
        int currentThreads = Math.max(1, Math.min(maxThreads, cfg.numThreads()));
        Component threadsLabel = Component.translatable("world_preview.settings.general.threads", currentThreads);
        addSliderRow(x, y, area, threadsLabel, currentThreads, 1, maxThreads,
                SETTINGS_GENERAL_THREADS_TOOLTIP, val -> cfg.setNumThreads(val));
        y += formRowHeight(area, x);
        addCheckboxRow(x, y, area, SETTINGS_GENERAL_GPU_ACCELERATION, cfg.gpuAcceleration,
                SETTINGS_GENERAL_GPU_ACCELERATION_TOOLTIP, val -> cfg.gpuAcceleration = val);
        y += rowH;

        y = addSection(x, y, area, Component.translatable("world_preview.settings.sample.section.preload"));
        addCheckboxRow(x, y, area, SETTINGS_GENERAL_PRELOAD, cfg.enablePreload,
                SETTINGS_GENERAL_PRELOAD_TOOLTIP, val -> cfg.enablePreload = val);
        y += rowH;
        addCheckboxRow(x, y, area, SETTINGS_GENERAL_PRELOAD_IDLE,
                cfg.preloadOnlyWhenIdle, SETTINGS_GENERAL_PRELOAD_IDLE_TOOLTIP,
                val -> cfg.preloadOnlyWhenIdle = val);
        y += rowH;
        addSliderRow(x, y, area, SETTINGS_GENERAL_PRELOAD_RADIUS,
                cfg.preloadRadius, 0, 512, SETTINGS_GENERAL_PRELOAD_RADIUS_TOOLTIP,
                val -> cfg.preloadRadius = val);
        y += formRowHeight(area, x);

        y = addSection(x, y, area, Component.translatable("world_preview.settings.sample.section.diagnostics"));
        addCheckboxRow(x, y, area, SETTINGS_GENERAL_FRAMETIME, cfg.showFrameTime,
                SETTINGS_GENERAL_FRAMETIME_TOOLTIP, val -> cfg.showFrameTime = val);
        y += rowH;
        addCheckboxRow(x, y, area, SETTINGS_GENERAL_STATISTICS, cfg.showStatistics,
                SETTINGS_GENERAL_STATISTICS_TOOLTIP, val -> cfg.showStatistics = val);
    }

    /** The actual cycle-button callback edits only the detached settings draft. */
    CycleButton<Integer> createPixelButton(int x, int y, int width) {
        Integer[] pixelOptions = {16, 8, 4, 2, 1};
        int current = rs.pixelsPerChunk();
        Integer selected = java.util.Arrays.stream(pixelOptions)
                .anyMatch(v -> v == current) ? current : 4;
        CycleButton<Integer> button = CycleButton.<Integer>builder(
                v -> Component.translatable("world_preview.settings.sample.numChunk.name.NUM_" + v))
                .withValues(pixelOptions)
                .withInitialValue(selected)
                .create(x, y, width, 20, SETTINGS_SAMPLE_PIXELS_TITLE_1,
                        (ignored, value) -> rs.setPixelsPerChunk(value));
        // Even a stride change stays pending: Done applies the final live values
        // before onSettingsClosed decides whether one rebuild is necessary.
        button.setTooltip(Tooltip.create(SETTINGS_SAMPLE_PIXELS_TITLE_2));
        return button;
    }

    @Override
    public void tick() {
        syncBackgroundSampleEnabled();
    }

    private void syncBackgroundSampleEnabled() {
        if (backgroundSampleWidget != null) {
            backgroundSampleWidget.active = !cfg.buildFullVertChunk;
        }
    }

    @Override
    public void reset() {
        WorldPreviewConfig defaults = WorldPreviewConfig.defaults();
        cfg.buildFullVertChunk = defaults.buildFullVertChunk;
        cfg.backgroundSampleVertChunk = defaults.backgroundSampleVertChunk;
        cfg.sampleStructures = defaults.sampleStructures;
        cfg.sampleIntersections = defaults.sampleIntersections;
        cfg.storeNoiseSamples = defaults.storeNoiseSamples;
        cfg.setNumThreads(defaults.numThreads());
        cfg.gpuAcceleration = defaults.gpuAcceleration;
        cfg.dragDownsamples = defaults.dragDownsamples;
        cfg.enablePreload = defaults.enablePreload;
        cfg.preloadOnlyWhenIdle = defaults.preloadOnlyWhenIdle;
        cfg.preloadRadius = defaults.preloadRadius;
        cfg.showFrameTime = defaults.showFrameTime;
        cfg.showStatistics = defaults.showStatistics;
        rs.setPixelsPerChunk(4);
        rs.samplerType = RenderSettings.SamplerType.AUTO;
        syncBackgroundSampleEnabled();
    }
}
