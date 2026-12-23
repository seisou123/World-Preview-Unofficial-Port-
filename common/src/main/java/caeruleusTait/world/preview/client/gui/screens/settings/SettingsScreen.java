package caeruleusTait.world.preview.client.gui.screens.settings;

import caeruleusTait.world.preview.RenderSettings;
import caeruleusTait.world.preview.WorldPreview;
import caeruleusTait.world.preview.WorldPreviewConfig;
import caeruleusTait.world.preview.backend.color.PreviewData;
import caeruleusTait.world.preview.backend.color.PreviewMappingData;
import caeruleusTait.world.preview.client.gui.screens.PreviewContainer;
import caeruleusTait.world.preview.client.gui.widgets.lists.BiomesList;
import caeruleusTait.world.preview.domain.ui.PageCategory;
import caeruleusTait.world.preview.domain.ui.PageRegistry;
import com.mojang.blaze3d.platform.InputConstants;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.CycleButton;
import net.minecraft.client.gui.navigation.ScreenRectangle;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.CommonComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;

import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static caeruleusTait.world.preview.client.WorldPreviewComponents.*;

/**
 * Main settings screen with sidebar navigation and category pages.
 * Uses pending state copies so changes are only applied on Done.
 */
public class SettingsScreen extends Screen {

    private final Screen parent;
    private final PreviewContainer previewContainer;
    private final WorldPreviewConfig pendingConfig;
    private final RenderSettings pendingRender;
    private final Map<ResourceLocation, BiomesList.BiomeEntry.State> initialBiomeStates = new java.util.HashMap<>();

    private SidebarPanel sidebar;
    private SettingsLayout layout;
    private PageCategory selectedCategory = PageCategory.GENERAL;
    private AbstractSettingsPage currentPage;
    private final PageRegistry pageRegistry;
    private SettingsContentContainer contentContainer;
    /** True between a middle-press autoscroll start on the content container and its release. */
    private boolean contentPanActive;

    public SettingsScreen(Screen parent, PreviewContainer previewContainer) {
        super(SETTINGS_TITLE);
        this.parent = parent;
        this.previewContainer = previewContainer;

        // Create pending state copies
        WorldPreviewConfig original = WorldPreview.get().cfg();
        this.pendingConfig = copyConfig(original);

        RenderSettings originalRs = WorldPreview.get().renderSettings();
        this.pendingRender = new RenderSettings();
        copyRenderSettings(originalRs, this.pendingRender);
        pageRegistry = createPages(pendingConfig, pendingRender, previewContainer, this);
        for (BiomesList.BiomeEntry entry : previewContainer.allBiomes()) {
            initialBiomeStates.put(entry.entry().key().location(), entry.state());
        }
    }

    private WorldPreviewConfig copyConfig(WorldPreviewConfig src) {
        return src.copy();
    }

    private void copyRenderSettings(RenderSettings src, RenderSettings dst) {
        dst.apply(src);
    }

    private void applyConfig(WorldPreviewConfig src, WorldPreviewConfig dst) {
        dst.apply(src);
    }

    private void applyRenderSettings(RenderSettings src, RenderSettings dst) {
        dst.apply(src);
    }

    @Override
    protected void init() {
        List<PageCategory> categories = pageRegistry.categories();
        layout = SettingsLayout.of(width, height, categories.size());
        SettingsLayout.Rect nav = layout.navigation();
        sidebar = null;
        if (layout.sidebar()) {
            sidebar = new SidebarPanel(nav, categories, this::selectCategory);
            sidebar.buttons().forEach(this::addRenderableWidget);
        } else if (nav.hasArea()) {
            addRenderableWidget(CycleButton.<PageCategory>builder(SidebarPanel::title)
                    .withValues(categories).withInitialValue(selectedCategory)
                    .displayOnlyValue()
                    .create(nav.x(), nav.y(), nav.width(), nav.height(), title,
                            (button, category) -> selectCategory(category)));
        }

        SettingsLayout.Rect view = layout.content();
        contentContainer = new SettingsContentContainer(view.x(), view.y(), view.width(), view.height());
        addRenderableWidget(contentContainer);
        rebuildCurrentPage();

        addFooterButton(layout.reset(), Component.translatable("world_preview.settings.reset_page"), b -> {
            resetPage(currentPage);
            rebuildCurrentPage();
        });
        addFooterButton(layout.cancel(), CommonComponents.GUI_CANCEL, b -> onClose());
        addFooterButton(layout.done(), CommonComponents.GUI_DONE, b -> onDone());
    }

    private void addFooterButton(SettingsLayout.Rect bounds, Component label, Button.OnPress onPress) {
        if (bounds.hasArea()) {
            addRenderableWidget(Button.builder(label, onPress)
                    .bounds(bounds.x(), bounds.y(), bounds.width(), bounds.height()).build());
        }
    }

    static PageRegistry createPages(WorldPreviewConfig cfg, RenderSettings render,
                                    PreviewContainer preview, SettingsScreen returnTo) {
        PageRegistry registry = new PageRegistry();
        for (AbstractSettingsPage page : List.of(
                new GeneralSettingsPage(cfg, preview),
                new WorldSettingsPage(cfg, render, preview, returnTo),
                new MapStyleSettingsPage(cfg),
                new HeightmapSettingsPage(cfg, preview),
                new ResolutionSettingsPage(cfg, render),
                new CacheSettingsPage(cfg, preview, returnTo))) {
            registry.register(page.category(), page);
        }
        return registry;
    }

    /** Reset only the current page's pending options, not the live settings. */
    static void resetPage(AbstractSettingsPage page) {
        if (page != null) {
            page.reset();
        }
    }

    private void selectCategory(PageCategory category) {
        if (selectedCategory != category) {
            selectedCategory = category;
            rebuildCurrentPage();
        }
    }

    private void rebuildCurrentPage() {
        currentPage = (AbstractSettingsPage) pageRegistry.get(selectedCategory);
        SettingsLayout.Rect view = layout.content();
        contentPanActive = false;
        contentContainer.visible = view.hasArea();
        if (view.hasArea()) {
            int formWidth = Math.max(0, view.width() - SettingsContentContainer.SCROLLBAR_WIDTH);
            currentPage.build(new ScreenRectangle(view.x(), view.y(), formWidth, view.height()), previewContainer);
            contentContainer.setWidgets(currentPage.widgets());
        } else {
            contentContainer.setWidgets(List.of());
        }
    }

    /**
     * True when at least one biome entry differs from the state captured when
     * this screen was constructed (i.e. the user edited biome colors/caves in
     * the settings session and they have not been restored).
     */
    private boolean hasBiomeColorEdits() {
        for (BiomesList.BiomeEntry entry : previewContainer.allBiomes()) {
            BiomesList.BiomeEntry.State initial = initialBiomeStates.get(entry.entry().key().location());
            if (initial == null || !initial.equals(entry.state())) {
                return true;
            }
        }
        return false;
    }

    private void onDone() {
        if (!pageRegistry.validateAll().isEmpty()) {
            return;
        }

        // Materialize widget values into the detached candidates, then normalize and validate
        // before touching live state or any files.
        for (var page : pageRegistry.pages()) {
            ((AbstractSettingsPage) page).save();
        }
        WorldPreviewConfig configCandidate = pendingConfig.normalized();
        RenderSettings renderCandidate = pendingRender.normalized();
        configCandidate.validate();
        renderCandidate.validate();

        WorldPreview worldPreview = WorldPreview.get();
        boolean zoomChanged = worldPreview.renderSettings().pixelsPerChunk() != renderCandidate.pixelsPerChunk();
        worldPreview.saveConfig(configCandidate, renderCandidate, collectConfigBiomeColors());
        applyConfig(configCandidate, worldPreview.cfg());
        applyRenderSettings(renderCandidate, worldPreview.renderSettings());
        resumePreview(previewContainer, zoomChanged, hasBiomeColorEdits());
        previewContainer.resetTabs();

        minecraft.setScreen(parent);
    }

    /** Called only after applying Done's candidates, or with no zoom on Cancel. */
    static void resumePreview(PreviewContainer preview, boolean zoomChanged, boolean colorsChanged) {
        if (zoomChanged) {
            // Re-derive block scale only after the final draft has become live.
            // This does not rebuild worldgen; the single close notification below
            // chooses the retained-state or structural-rebuild path.
            preview.previewDisplay().applyIncrementalZoom();
        }
        preview.onSettingsClosed(colorsChanged);
    }

    private Map<ResourceLocation, PreviewMappingData.ColorEntry> collectConfigBiomeColors() {
        return previewContainer.allBiomes().stream()
                .filter(x -> x.dataSource() == PreviewData.DataSource.CONFIG)
                .collect(Collectors.toMap(
                        x -> x.entry().key().location(),
                        x -> new PreviewMappingData.ColorEntry(
                                PreviewData.DataSource.CONFIG,
                                x.color(),
                                x.isCave(),
                                x.name()
                        )
                ));
    }

    @Override
    public void tick() {
        super.tick();
        if (currentPage != null) {
            currentPage.tick();
        }
    }

    @Override
    public boolean mouseClicked(double mouseX, double mouseY, int button) {
        // A middle press inside the content viewport starts a browser-style
        // autoscroll (the container ticks it from its render pass, so it keeps
        // scrolling while the mouse holds still). The screen only routes the
        // release: vanilla's container does not forward non-primary releases
        // to the focused child.
        if (button == InputConstants.MOUSE_BUTTON_MIDDLE
                && contentContainer != null
                && contentContainer.isMouseOver(mouseX, mouseY)
                && contentContainer.beginScrollPan(mouseY)) {
            contentPanActive = true;
            return true;
        }
        return super.mouseClicked(mouseX, mouseY, button);
    }

    @Override
    public boolean mouseReleased(double mouseX, double mouseY, int button) {
        if (contentPanActive) {
            contentPanActive = false;
            if (contentContainer != null) {
                contentContainer.endScrollPan();
            }
            if (button == InputConstants.MOUSE_BUTTON_MIDDLE) {
                return true;
            }
        }
        return super.mouseReleased(mouseX, mouseY, button);
    }

    @Override
    public void renderBackground(GuiGraphics graphics, int mouseX, int mouseY, float delta) {}

    @Override
    public void render(GuiGraphics graphics, int mouseX, int mouseY, float delta) {
        graphics.fill(0, 0, width, height, SettingsTheme.BACKGROUND);
        if (layout != null) {
            SettingsLayout.Rect panel = layout.panel();
            if (panel.hasArea()) {
                graphics.fill(panel.x() - 1, panel.y() - 1, panel.right() + 1, panel.bottom() + 1, SettingsTheme.BORDER);
                graphics.fill(panel.x(), panel.y(), panel.right(), panel.bottom(), SettingsTheme.PANEL_BG);
            }
            SettingsLayout.Rect view = layout.content();
            if (view.hasArea()) {
                graphics.fill(view.x(), view.y(), view.right(), view.bottom(), SettingsTheme.CONTENT_BG);
            }
            if (sidebar != null) {
                sidebar.renderBackground(graphics, selectedCategory);
            }
            if (layout.headerHeight() >= font.lineHeight) {
                graphics.drawCenteredString(font, title, width / 2,
                        panel.y() + (layout.headerHeight() - font.lineHeight) / 2, SettingsTheme.TEXT);
            }
        }
        super.render(graphics, mouseX, mouseY, delta);
    }

    @Override
    public void onClose() {
        // Discard pending configuration and restore any biome edits made in the editor.
        for (BiomesList.BiomeEntry entry : previewContainer.allBiomes()) {
            entry.restore(initialBiomeStates.get(entry.entry().key().location()));
        }
        // Restore() undid the edits, so hasBiomeColorEdits() is normally false
        // here; route through the suspend/resume splitter regardless so a still
        // suspended WorkManager is resumed cheaply (no unconditional rebuild).
        resumePreview(previewContainer, false, hasBiomeColorEdits());
        minecraft.setScreen(parent);
    }
}
