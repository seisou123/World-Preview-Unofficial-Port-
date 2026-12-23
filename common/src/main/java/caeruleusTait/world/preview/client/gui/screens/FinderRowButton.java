package caeruleusTait.world.preview.client.gui.screens;

import caeruleusTait.world.preview.client.gui.screens.settings.SettingsTheme;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.network.chat.Component;

/** One reusable table slot. The icon and text are bound together when the viewport changes. */
final class FinderRowButton extends Button {
    private final Font font;
    private final PreviewContainer container;
    private int dataIndex;
    private final boolean catalog;
    private final FinderViewport viewport;
    private boolean selected, bound;
    private int mode, color;
    private short id;
    private String name = "", secondary = "";
    private MapTargetLayout.Columns columns;
    private MapTargetState.Place place;
    private long distance;
    private int relief, water, village;

    FinderRowButton(Font font, PreviewContainer container, MapTargetLayout layout, int slot, boolean catalog, OnPress onPress) {
        super(catalog ? layout.cardX(slot) : layout.x() + 2,
                catalog ? layout.cardY(slot) : layout.rowY(slot),
                catalog ? layout.cardWidth(slot) : layout.rowWidth(),
                catalog ? MapTargetLayout.CARD_PITCH - 4 : layout.rowHeight() - 1,
                Component.empty(), onPress, DEFAULT_NARRATION);
        this.font = font;
        this.container = container;
        this.dataIndex = slot;
        this.catalog = catalog;
        this.viewport = layout.viewport(catalog);
        visible = active = false;
    }

    void setDataIndex(int index) { dataIndex = index; }

    void bind(int mode, short id, int color, String name, String secondary, Component description,
              MapTargetState.Place place, MapTargetLayout.Columns columns, long distance,
              int relief, int water, int village, boolean selected) {
        bound = false;
        this.mode = mode;
        this.id = id;
        this.color = color;
        this.name = name;
        this.secondary = secondary;
        this.place = place;
        this.columns = columns;
        this.distance = distance;
        this.relief = relief;
        this.water = water;
        this.village = village;
        this.selected = selected;
        setMessage(description);
        setTooltip(Tooltip.create(description));
        bound = true;
    }

    @Override
    public boolean isMouseOver(double x, double y) {
        return bound && visible && active && y >= viewport.top() && y < viewport.bottom() && super.isMouseOver(x, y);
    }

    @Override
    public boolean mouseClicked(double x, double y, int button) {
        return isMouseOver(x, y) && super.mouseClicked(x, y, button);
    }

    private String fit(String value, int width) {
        if (width <= 0) return "";
        if (font.width(value) <= width) return value;
        return font.plainSubstrByWidth(value, Math.max(0, width - font.width("…"))) + "…";
    }

    private void number(GuiGraphics g, int right, int span, int y, long value, int tint) {
        if (right < 0) return;
        String label = fit(Long.toString(value), span - 4);
        g.drawString(font, Component.literal(label), getX() + right - font.width(label), y, tint);
    }

    @Override
    protected void renderWidget(GuiGraphics g, int mouseX, int mouseY, float partialTick) {
        if (!bound) return;
        int x = getX(), y = getY(), w = getWidth(), h = getHeight();
        boolean hover = active && isHoveredOrFocused();
        int background = selected ? 0xFF234847 : hover ? 0xFF303853 : (dataIndex & 1) == 0 ? 0xFF202435 : 0xFF1B1F2F;
        if (catalog) {
            g.fill(x, y, x + w, y + h, hover ? SettingsTheme.PRIMARY : SettingsTheme.BORDER);
            g.fill(x + 1, y + 1, x + w - 1, y + h - 1, background);
        } else {
            g.fill(x, y, x + w, y + h, background);
            if (selected || hover) g.fill(x, y, x + 2, y + h, selected ? SettingsTheme.PRIMARY : SettingsTheme.BORDER);
        }
        FinderSymbol.draw(g, container, mode, id, color, x + 5, y + (h - 14) / 2);
        g.enableScissor(x + 23, y, x + w - 2, y + h);
        try {
            int tint = active ? SettingsTheme.TEXT : SettingsTheme.TEXT_DISABLED;
            if (catalog) {
                // Namespace is searchable and present in the tooltip, not a dominant ID column.
                String namespace = secondary.contains(":") ? secondary.substring(0, secondary.indexOf(':')) : "";
                boolean modded = !namespace.isEmpty() && !namespace.equals("minecraft");
                int ty = modded ? y + 2 : y + (h - font.lineHeight) / 2;
                g.drawString(font, Component.literal(fit(name, w - 36)), x + 23, ty, tint);
                if (modded) g.drawString(font, Component.literal(fit(namespace, w - 36)), x + 23, y + 12, SettingsTheme.TEXT_DIM);
                g.drawString(font, Component.literal("›"), x + w - 9, y + (h - font.lineHeight) / 2, hover ? SettingsTheme.PRIMARY_LIGHT : SettingsTheme.TEXT_DIM);
                return;
            }
            if (place == null || columns == null) return;
            boolean stacked = h > 20;
            int ty = stacked ? y + 3 : y + (h - font.lineHeight) / 2;
            g.drawString(font, Component.literal(fit(name, columns.nameEnd() - 27)), x + 23, ty, tint);
            number(g, columns.x(), 62, ty, place.x(), 0xFFDDE6EF);
            number(g, columns.z(), 62, ty, place.z(), 0xFFDDE6EF);
            number(g, columns.distance(), 48, ty, distance, SettingsTheme.PRIMARY_LIGHT);
            if (stacked) {
                String detail = columns.x() < 0 ? "X " + place.x() + "  Z " + place.z() : "";
                if (!secondary.isEmpty()) detail = detail.isEmpty() ? secondary : detail + " · " + secondary;
                g.drawString(font, Component.literal(fit(detail, w - 27)), x + 23, y + 15, SettingsTheme.TEXT_DIM);
            } else {
                number(g, columns.relief(), 36, ty, relief, 0xFFADE2B3);
                number(g, columns.water(), 44, ty, water, 0xFF88CFFF);
                number(g, columns.village(), 48, ty, village, 0xFFFFCF8C);
            }
        } finally { g.disableScissor(); }
    }
}
