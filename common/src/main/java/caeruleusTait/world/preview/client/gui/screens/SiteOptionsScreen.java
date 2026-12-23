package caeruleusTait.world.preview.client.gui.screens;

import caeruleusTait.world.preview.client.gui.PanelRenderer;
import caeruleusTait.world.preview.client.gui.input.KeyEvent;
import caeruleusTait.world.preview.client.gui.screens.settings.SettingsTheme;
import com.mojang.blaze3d.platform.InputConstants;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.CommonComponents;
import net.minecraft.network.chat.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

/** Draft editor for cached site-search criteria. */
final class SiteOptionsScreen extends Screen {
    private static final String[] CONDITION_KEYS = {"relief", "water", "village"};
    private static final String[] CONDITION_LABEL_KEYS = {"relief_label", "water_label", "village_label"};
    private static final String HEIGHT_WARNING = "height_sampling_off";
    private static final String STRUCTURE_WARNING = "structure_sampling_off";
    private static final int[] DEFAULT_VALUES = {4, 32, 128};

    private final Screen parent;
    private final Consumer<SiteOptions> accept;
    private final List<SiteOptions.Biome> biomes;
    private final SiteOptions initial;
    private final boolean heightEnabled;
    private final boolean structuresEnabled;
    private final SiteDraft draft;
    private final FinderScrollPan scrollPan = new FinderScrollPan();
    private final Button[] conditionValues = new Button[3];
    private final Button[] conditionToggles = new Button[3];

    private SiteOptionsLayout layout;
    private FinderEditBox filter;
    private List<SiteOptions.Biome> visibleBiomes = List.of();
    private List<BiomeRowButton> rows = List.of();
    private Button sortButton, rangeButton, clearBiome, selectedBiome, resetButton;
    private int firstBoundIndex = -1;
    private double thumbGrabOffset = Double.NaN;
    private double lastThumbMouseY;
    private boolean returned;

    SiteOptionsScreen(Screen parent, SiteOptions initial, List<SiteOptions.Biome> biomes,
                      boolean heightEnabled, boolean structuresEnabled, Consumer<SiteOptions> accept) {
        super(text("title"));
        this.parent = parent;
        this.initial = initial;
        this.accept = accept;
        this.biomes = biomes == null ? List.of() : List.copyOf(biomes);
        this.heightEnabled = heightEnabled;
        this.structuresEnabled = structuresEnabled;
        this.draft = new SiteDraft(initial);
    }

    private static Component text(String key, Object... args) {
        return Component.translatable("world_preview.sites." + key, args);
    }

    private static Component target(String key, Object... args) {
        return Component.translatable("world_preview.targets." + key, args);
    }

    private List<Integer> choices(int index) {
        return switch (index) {
            case 0 -> SiteOptions.RELIEF.subList(1, SiteOptions.RELIEF.size());
            case 1 -> SiteOptions.WATER.subList(1, SiteOptions.WATER.size());
            default -> SiteOptions.VILLAGE.subList(1, SiteOptions.VILLAGE.size());
        };
    }

    private Component conditionValue(int index) { return text("within", draft.value(index)); }
    private Component conditionToggleLabel(int index) { return text(draft.enabled(index) ? "enabled" : "disabled"); }
    private Component sortLabel() { return text(draft.nearest() ? "nearest" : "flattest"); }
    private Component rangeLabel() { return target("radius", draft.radius()); }

    private Component selectedBiomeLabel() {
        String key = draft.biomeKey();
        if (key.isEmpty()) return text("selected_none");
        String name = biomes.stream().filter(b -> b.key().equals(key)).map(SiteOptions.Biome::name).findFirst().orElse(key);
        return text("selected_biome", name);
    }

    private String dependencyWarning(int index) {
        if (index == 0 && !heightEnabled) return HEIGHT_WARNING;
        if (index == 2 && !structuresEnabled) return STRUCTURE_WARNING;
        return null;
    }

    private Component conditionTooltip(int index) {
        Component help = text(CONDITION_KEYS[index] + "_help");
        String warning = dependencyWarning(index);
        return warning == null ? help : help.copy().append("\n").append(text(warning));
    }

    private FinderActionButton action(int x, int y, int w, int h, Component label, Button.OnPress onPress) {
        return addRenderableWidget(new FinderActionButton(font, x, y, w, h, label, onPress));
    }

    @Override
    protected void init() {
        endScrollGesture();
        setFocused(null);
        clearWidgets();
        layout = SiteOptionsLayout.of(width, height, (heightEnabled ? 0 : 1) + (structuresEnabled ? 0 : 1));
        for (int i = 0; i < conditionValues.length; i++) {
            final int slot = i;
            int y = layout.conditionY(i);
            conditionToggles[i] = action(layout.conditionToggleX(), y, layout.conditionToggleWidth(),
                    layout.controlHeight(), conditionToggleLabel(i), button -> {
                        draft.toggleEnabled(slot);
                        if (draft.enabled(slot) && draft.value(slot) <= 0) draft.setValue(slot, DEFAULT_VALUES[slot]);
                        updateDraftControls();
                    });
            conditionValues[i] = action(layout.conditionValueX(), y, layout.conditionValueWidth(),
                    layout.controlHeight(), conditionValue(i), button -> {
                        draft.setConditionValue(slot, SiteDraft.next(choices(slot), draft.value(slot)));
                        updateDraftControls();
                    });
            conditionToggles[i].setTooltip(Tooltip.create(conditionTooltip(i)));
            conditionValues[i].setTooltip(Tooltip.create(conditionTooltip(i)));
        }

        sortButton = action(layout.toolbarX(), layout.toolbarY(), layout.toolbarButtonWidth(),
                layout.controlHeight(), sortLabel(), button -> {
                    draft.setNearest(!draft.nearest());
                    updateDraftControls();
                });
        Component sortHelp = text("sort_help");
        sortButton.setTooltip(Tooltip.create(heightEnabled ? sortHelp : sortHelp.copy().append("\n").append(text(HEIGHT_WARNING))));
        rangeButton = action(layout.toolbarSecondX(), layout.toolbarY(), layout.toolbarButtonWidth(),
                layout.controlHeight(), rangeLabel(), button -> {
                    draft.setRadius(SiteDraft.next(MapTargetState.RADII, draft.radius()));
                    updateDraftControls();
                });
        rangeButton.setTooltip(Tooltip.create(target("range_help")));

        Component filterLabel = target("type_filter");
        filter = addRenderableWidget(new FinderEditBox(font, layout.biomeFilterX(), layout.filterY(),
                layout.biomeFilterWidth(), layout.controlHeight(), filterLabel));
        filter.setMaxLength(128);
        filter.setHint(filterLabel);
        filter.setValue(draft.filterText());
        filter.setTooltip(Tooltip.create(filterLabel));
        filter.setResponder(value -> {
            if (value.equals(draft.filterText())) return;
            endScrollGesture();
            draft.setFilterText(value);
            refilterBiomes(0);
        });

        selectedBiome = action(layout.biomeSelectedX(), layout.filterY(), layout.biomeSelectedWidth(),
                layout.controlHeight(), selectedBiomeLabel(), button -> { });
        selectedBiome.active = false;
        clearBiome = action(layout.biomeClearX(), layout.filterY(), layout.biomeClearWidth(),
                layout.controlHeight(), Component.literal("×"), button -> {
                    draft.clearSelection();
                    updateDraftControls();
                });
        clearBiome.setTooltip(Tooltip.create(text("clear_biome")));

        int poolSize = layout.viewport().poolSize();
        var rowList = new ArrayList<BiomeRowButton>(poolSize);
        // Keep real widgets for input and narration; draw them only inside the list's scissor.
        for (int i = 0; i < poolSize; i++) rowList.add(addWidget(new BiomeRowButton(i)));
        rows = List.copyOf(rowList);

        action(layout.searchX(), layout.footer(), layout.footerButtonWidth(), layout.footerHeight(),
                text("search"), button -> submit()).setPrimary(true);
        action(layout.cancelX(), layout.footer(), layout.footerButtonWidth(), layout.footerHeight(),
                CommonComponents.GUI_CANCEL, button -> onClose());
        resetButton = action(layout.resetX(), layout.resetY(), layout.resetWidth(), layout.resetHeight(),
                text("reset"), button -> resetDraft());
        resetButton.setTooltip(Tooltip.create(text("reset")));

        refilterBiomes(scrollPan.position());
        updateDraftControls();
        focusFirstRowOrFilter();
    }

    private void resetDraft() {
        endScrollGesture();
        draft.reset(SiteOptions.defaults(heightEnabled, initial.radius()));
        setOffset(0);
        updateDraftControls();
    }

    private void updateDraftControls() {
        for (int i = 0; i < conditionValues.length; i++) {
            conditionToggles[i].setMessage(conditionToggleLabel(i));
            conditionValues[i].setMessage(conditionValue(i));
        }
        sortButton.setMessage(sortLabel());
        rangeButton.setMessage(rangeLabel());
        Component label = selectedBiomeLabel();
        selectedBiome.setMessage(label);
        selectedBiome.setTooltip(Tooltip.create(label));
        clearBiome.active = !draft.biomeKey().isEmpty();
        resetButton.active = !draft.snapshot().equals(SiteOptions.defaults(heightEnabled, initial.radius()));
    }

    private void refilterBiomes(double offset) {
        String query = draft.filterText();
        visibleBiomes = biomes.stream().filter(b -> MapTargetState.matches(query, b.name(), b.key())).toList();
        clearRowFocus();
        firstBoundIndex = -1;
        setOffset(offset);
    }

    private void positionRows() {
        var view = layout.viewport();
        double offset = scrollPan.position();
        int first = view.firstIndex(offset);
        int count = visibleBiomes.size();
        int end = view.visibleEnd(offset, count);
        BiomeRowButton focused = getFocused() instanceof BiomeRowButton row ? row : null;
        int focusedIndex = focused == null ? -1 : firstBoundIndex + focused.slot;
        boolean rebind = first != firstBoundIndex;
        firstBoundIndex = first;
        for (BiomeRowButton row : rows) {
            int index = first + row.slot;
            if (rebind) row.bind(index < count ? visibleBiomes.get(index) : null);
            int y = view.slotY(row.slot, offset);
            row.setY(y);
            row.visible = index < end && view.intersects(y, row.getHeight());
            row.active = row.visible;
        }
        if (focused != null && (rebind || !focused.visible)) {
            // Keep focus on the same biome, not the widget that previously represented it.
            focusRow(focusedIndex);
        }
    }

    private void clearRowFocus() {
        if (getFocused() instanceof BiomeRowButton) setFocused(null);
    }

    private void focusRow(int index) {
        int slot = layout.visibleSlot(index, scrollPan.position(), visibleBiomes.size());
        BiomeRowButton row = slot < 0 ? null : rows.get(slot);
        if (getFocused() != row) setFocused(row);
    }

    private void setOffset(double requested) {
        scrollPan.set(requested, layout.viewport().maxOffset(visibleBiomes.size()));
        positionRows();
    }

    private String fit(String value, int maxWidth) {
        if (maxWidth <= 0) return "";
        if (font.width(value) <= maxWidth) return value;
        int ellipsisWidth = font.width("…");
        return maxWidth < ellipsisWidth ? "" : font.plainSubstrByWidth(value, maxWidth - ellipsisWidth) + "…";
    }

    private final class BiomeRowButton extends Button {
        private final int slot;
        private SiteOptions.Biome biome;
        private Component rowLabel = Component.empty();

        BiomeRowButton(int slot) {
            super(layout.biomeFilterX(), layout.viewport().slotY(slot, 0), layout.biomeRowWidth(), layout.rowHeight(),
                    Component.empty(), button -> ((BiomeRowButton) button).pick(), DEFAULT_NARRATION);
            this.slot = slot;
            visible = false;
            active = false;
        }

        void bind(SiteOptions.Biome biome) {
            if (this.biome == biome) return;
            this.biome = biome;
            String label = biome == null ? "" : biome.name() + "  ·  " + biome.key();
            String clippedLabel = fit(label, getWidth() - 12);
            rowLabel = Component.literal(clippedLabel);
            setMessage(Component.literal(label));
            setTooltip(biome != null && !clippedLabel.equals(label) ? Tooltip.create(getMessage()) : null);
        }

        @Override
        public boolean isMouseOver(double x, double y) {
            return layout.containsList(x, y) && super.isMouseOver(x, y);
        }

        @Override
        protected boolean clicked(double x, double y) { return isMouseOver(x, y); }

        private void pick() {
            if (biome == null) return;
            draft.setBiomeKey(biome.key());
            updateDraftControls();
        }

        @Override
        protected void renderWidget(GuiGraphics graphics, int mouseX, int mouseY, float partialTick) {
            if (biome == null) return;
            boolean selected = biome.key().equals(draft.biomeKey());
            int x = getX(), y = getY(), w = getWidth(), h = getHeight();
            graphics.fill(x, y, x + w, y + h, selected ? 0xFF29475F
                    : isHoveredOrFocused() ? SettingsTheme.PANEL_BG
                    : ((firstBoundIndex + slot) % 2 == 0 ? 0xFF1F252E : 0xFF1A1F28));
            graphics.fill(x, y, x + (selected ? 3 : 1), y + h,
                    selected ? SettingsTheme.PRIMARY : SettingsTheme.BORDER);
            graphics.drawString(font, rowLabel, x + 7, y + (h - font.lineHeight) / 2, SettingsTheme.TEXT);
        }
    }

    private static long nowMs() { return System.nanoTime() / 1_000_000L; }

    private boolean startListGesture(double x, double y, int button) {
        var view = layout.viewport();
        int count = visibleBiomes.size();
        double max = view.maxOffset(count);
        if (button == InputConstants.MOUSE_BUTTON_MIDDLE && layout.containsList(x, y)
                && scrollPan.begin(y, max, nowMs())) {
            thumbGrabOffset = Double.NaN;
            clearRowFocus();
            return true;
        }
        if (button != InputConstants.MOUSE_BUTTON_LEFT || max == 0 || !layout.containsScrollbar(x, y)) return false;
        int thumbHeight = view.thumbHeight(count);
        if (thumbHeight >= view.height()) return false;
        endScrollGesture();
        setFocused(null);
        double offset = scrollPan.position();
        int thumbTop = (int) Math.round(view.thumbPosition(offset, count));
        thumbGrabOffset = view.grabOffset(y, offset, count);
        lastThumbMouseY = Double.NaN;
        if (y >= thumbTop && y < thumbTop + thumbHeight) lastThumbMouseY = y;
        else dragScrollbar(y);
        return true;
    }

    private void dragScrollbar(double y) {
        if (y == lastThumbMouseY) return;
        lastThumbMouseY = y;
        setOffset(layout.viewport().offsetAt(y - thumbGrabOffset, visibleBiomes.size()));
    }

    private boolean draggingScrollbar() { return !Double.isNaN(thumbGrabOffset); }

    private void endScrollGesture() {
        scrollPan.end();
        thumbGrabOffset = Double.NaN;
    }

    private boolean releaseListGesture(double y, int button) {
        if (draggingScrollbar() && button == InputConstants.MOUSE_BUTTON_LEFT) {
            if (minecraft == null || minecraft.isWindowActive()) dragScrollbar(y);
            endScrollGesture();
            return true;
        }
        if (scrollPan.active() && button == InputConstants.MOUSE_BUTTON_MIDDLE) {
            endScrollGesture();
            return true;
        }
        return false;
    }

    private void updateScroll(double mouseY) {
        if ((scrollPan.moving() || draggingScrollbar()) && minecraft != null && !minecraft.isWindowActive()) {
            endScrollGesture();
        }
        if ((draggingScrollbar() || scrollPan.active()) && minecraft != null) {
            var window = minecraft.getWindow();
            // Sample the same unrounded GUI coordinate used by the input events.
            if (window.getScreenHeight() > 0) {
                mouseY = minecraft.mouseHandler.ypos() * window.getGuiScaledHeight() / window.getScreenHeight();
            }
        }
        if (draggingScrollbar() && mouseY != lastThumbMouseY) {
            dragScrollbar(mouseY); // Positions rows immediately, as in mouseDragged.
        } else {
            if (scrollPan.moving()) scrollPan.advance(mouseY, nowMs(), layout.viewport().maxOffset(visibleBiomes.size()));
            positionRows();
        }
    }

    private void submit() {
        if (returned) return;
        returned = true;
        accept.accept(draft.snapshot());
        restoreParent();
    }

    private void restoreParent() {
        endScrollGesture();
        if (minecraft != null) minecraft.setScreen(parent);
    }

    @Override
    public void onClose() {
        if (returned) return;
        returned = true;
        restoreParent();
    }

    @Override
    public void removed() {
        endScrollGesture();
        super.removed();
    }

    @Override
    public void resize(Minecraft client, int width, int height) {
        endScrollGesture();
        super.resize(client, width, height);
    }

    @Override
    public boolean mouseScrolled(double mouseX, double mouseY, double horizontal, double vertical) {
        if (layout.containsList(mouseX, mouseY)) {
            if (vertical != 0) {
                var view = layout.viewport();
                thumbGrabOffset = Double.NaN;
                scrollPan.wheel(-vertical * view.pitch(), view.maxOffset(visibleBiomes.size()), nowMs());
            }
            return true;
        }
        return super.mouseScrolled(mouseX, mouseY, horizontal, vertical);
    }

    private boolean handleKey(int key) {
        if (filter.isFocused() || rows.isEmpty()) return false;
        var view = layout.viewport();
        double offset = scrollPan.position();
        if (key == InputConstants.KEY_PAGEUP || key == InputConstants.KEY_PAGEDOWN) {
            endScrollGesture();
            setOffset(offset + (key == InputConstants.KEY_PAGEUP ? -view.height() : view.height()));
            return true;
        }
        if ((key == InputConstants.KEY_UP || key == InputConstants.KEY_DOWN) && !visibleBiomes.isEmpty()) {
            endScrollGesture();
            int index;
            if (getFocused() instanceof BiomeRowButton row) {
                index = firstBoundIndex + row.slot + (key == InputConstants.KEY_UP ? -1 : 1);
            } else {
                BiomeRowButton first = firstVisibleRow();
                index = firstBoundIndex + (first == null ? 0 : first.slot);
            }
            int count = visibleBiomes.size();
            index = Math.max(0, Math.min(count - 1, index));
            setOffset(layout.offsetToReveal(index, offset, count));
            focusRow(index);
            return true;
        }
        if (key == InputConstants.KEY_RETURN && getFocused() instanceof BiomeRowButton row) {
            row.pick();
            return true;
        }
        return false;
    }

    @Override
    public boolean keyPressed(int keyCode, int scanCode, int modifiers) {
        if (handleKey(keyCode) || super.keyPressed(keyCode, scanCode, modifiers)) return true;
        if (minecraft != null && !filter.isFocused()
                && new KeyEvent(keyCode, scanCode, modifiers).matches(minecraft.options.keyInventory)) {
            onClose();
            return true;
        }
        return false;
    }

    @Override
    public boolean mouseClicked(double mouseX, double mouseY, int button) {
        return startListGesture(mouseX, mouseY, button) || super.mouseClicked(mouseX, mouseY, button);
    }

    @Override
    public boolean mouseDragged(double mouseX, double mouseY, int button, double dx, double dy) {
        if (button == InputConstants.MOUSE_BUTTON_LEFT && draggingScrollbar()) {
            dragScrollbar(mouseY);
            return true;
        }
        return button == InputConstants.MOUSE_BUTTON_MIDDLE && scrollPan.active() || super.mouseDragged(mouseX, mouseY, button, dx, dy);
    }

    @Override
    public boolean mouseReleased(double mouseX, double mouseY, int button) {
        boolean handled = releaseListGesture(mouseY, button);
        return super.mouseReleased(mouseX, mouseY, button) || handled;
    }

    private BiomeRowButton firstVisibleRow() {
        for (BiomeRowButton row : rows) if (row.visible) return row;
        return null;
    }

    private void focusFirstRowOrFilter() {
        BiomeRowButton first = firstVisibleRow();
        setFocused(first != null ? first : filter);
    }

    private void drawConditionRows(GuiGraphics graphics) {
        for (int i = 0; i < conditionValues.length; i++) {
            int y = layout.conditionY(i);
            int h = layout.controlHeight();
            boolean enabled = draft.enabled(i);
            int left = layout.leftX() + 6;
            int right = layout.leftX() + layout.leftWidth() - 6;
            graphics.fill(left, y, right, y + h, enabled ? SettingsTheme.CONTENT_BG : SettingsTheme.SIDEBAR_BG);
            graphics.fill(left, y + 2, left + 2, y + h - 2, enabled ? SettingsTheme.PRIMARY : SettingsTheme.TEXT_DISABLED);
            int labelX = left + 8;
            int textWidth = layout.conditionToggleX() - labelX - 5;
            graphics.drawString(font, Component.literal(fit(text(CONDITION_LABEL_KEYS[i]).getString(), textWidth)),
                    labelX, y + (h - font.lineHeight) / 2, enabled ? SettingsTheme.TEXT : SettingsTheme.TEXT_DIM);
            if (dependencyWarning(i) != null) {
                graphics.fill(layout.conditionToggleX() - 4, y + 3, layout.conditionToggleX() - 2, y + h - 3, 0xFFFFB347);
            }
        }
    }

    private void drawDependencyHints(GuiGraphics graphics) {
        if (layout.dependencyLines() == 0) return;
        int x = layout.leftX() + 7;
        int maxWidth = layout.leftWidth() - 14;
        int y = layout.dependencyY();
        if (!heightEnabled && !structuresEnabled && layout.dependencyLines() == 1) {
            int gap = 6;
            int w = (maxWidth - gap) / 2;
            drawDependencyHint(graphics, HEIGHT_WARNING, x, y, w);
            drawDependencyHint(graphics, STRUCTURE_WARNING, x + w + gap, y, maxWidth - w - gap);
            return;
        }
        if (!heightEnabled) {
            drawDependencyHint(graphics, HEIGHT_WARNING, x, y, maxWidth);
            y += SiteOptionsLayout.DEPENDENCY_PITCH;
        }
        if (!structuresEnabled) drawDependencyHint(graphics, STRUCTURE_WARNING, x, y, maxWidth);
    }

    private void drawDependencyHint(GuiGraphics graphics, String key, int x, int y, int w) {
        graphics.drawString(font, Component.literal(fit(text(key).getString(), w)), x, y, SettingsTheme.TEXT_DIM);
    }

    private void drawScrollbar(GuiGraphics graphics, FinderViewport view) {
        if (rows.isEmpty()) return;
        int x = layout.scrollbarX();
        graphics.fill(x, view.top(), x + SiteOptionsLayout.SCROLLBAR_WIDTH, view.bottom(), 0xFF171B23);
        int count = visibleBiomes.size();
        int thumbTop = (int) Math.round(view.thumbPosition(scrollPan.position(), count));
        int thumbHeight = view.thumbHeight(count);
        int color = thumbHeight == view.height() ? SettingsTheme.BORDER
                : draggingScrollbar() || scrollPan.active() ? SettingsTheme.PRIMARY_LIGHT : SettingsTheme.PRIMARY;
        graphics.fill(x + 1, thumbTop, x + SiteOptionsLayout.SCROLLBAR_WIDTH - 1, thumbTop + thumbHeight, color);
    }

    private void drawBiomeRows(GuiGraphics graphics, FinderViewport view, int mouseX, int mouseY, float partialTick) {
        if (rows.isEmpty()) return;
        int x = layout.biomeFilterX();
        int right = x + layout.biomeRowWidth();
        // Older widget renderers can mark clipped pixels as hovered even inside a scissor.
        boolean inRows = mouseX >= x && mouseX < right && mouseY >= view.top() && mouseY < view.bottom();
        graphics.enableScissor(x, view.top(), right, view.bottom());
        try {
            for (BiomeRowButton row : rows) {
                row.render(graphics, inRows ? mouseX : -1, inRows ? mouseY : -1, partialTick);
            }
        } finally {
            graphics.disableScissor();
        }
    }

    private void panel(GuiGraphics graphics, int x, int y, int w, int h, Component heading, Component right) {
        int headingWidth = w - PanelRenderer.PANEL_PAD * 2 - (right == null ? 0 : font.width(right) + 4);
        PanelRenderer.panelBackground(graphics, x, y, w, h);
        PanelRenderer.panelHeader(graphics, font, x, y, w, Component.literal(fit(heading.getString(), headingWidth)), right);
    }

    @Override
    public void renderBackground(GuiGraphics graphics, int mouseX, int mouseY, float partialTick) {}

    @Override
    public void render(GuiGraphics graphics, int mouseX, int mouseY, float partialTick) {
        updateScroll(mouseY);
        var view = layout.viewport();
        graphics.fill(0, 0, width, height, SettingsTheme.BACKGROUND);
        graphics.drawString(font, Component.literal(fit(title.getString(), layout.titleWidth())), layout.margin(),
                layout.titleY(font.lineHeight), SettingsTheme.TEXT);
        int rightTop = layout.rightPanelTop();
        panel(graphics, layout.leftX(), layout.panelTop(), layout.leftWidth(), layout.leftPanelBottom() - layout.panelTop(),
                text("conditions_heading"), null);
        panel(graphics, layout.rightX(), rightTop, layout.rightWidth(), layout.rightPanelBottom() - rightTop,
                text("biomes_heading"), Component.literal(visibleBiomes.size() + " / " + biomes.size()));
        drawConditionRows(graphics);
        drawDependencyHints(graphics);
        drawScrollbar(graphics, view);
        drawBiomeRows(graphics, view, mouseX, mouseY, partialTick);
        if (visibleBiomes.isEmpty() && view.height() >= font.lineHeight) {
            int x = layout.biomeFilterX() + layout.biomeRowWidth() / 2;
            int y = view.top() + (view.height() - font.lineHeight) / 2;
            graphics.drawCenteredString(font, Component.literal(fit(text("no_biomes").getString(), layout.biomeRowWidth() - 4)),
                    x, y, SettingsTheme.TEXT_DIM);
        }
        super.render(graphics, mouseX, mouseY, partialTick);
    }
}
