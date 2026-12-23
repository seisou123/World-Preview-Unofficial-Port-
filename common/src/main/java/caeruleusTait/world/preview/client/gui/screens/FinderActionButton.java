package caeruleusTait.world.preview.client.gui.screens;

import caeruleusTait.world.preview.client.gui.screens.settings.SettingsTheme;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.network.chat.Component;

/** Fixed-width action in the finder palette, retaining vanilla button input and narration. */
final class FinderActionButton extends Button {
    private final Font font;
    private boolean selected, primary;

    FinderActionButton(Font font, int x, int y, int w, int h, Component label, OnPress action) {
        super(x, y, w, h, label, action, DEFAULT_NARRATION);
        this.font = font;
    }

    void setSelected(boolean selected) { this.selected = selected; }
    void setPrimary(boolean primary) { this.primary = primary; }

    @Override
    protected void extractContents(GuiGraphicsExtractor g, int mouseX, int mouseY, float partialTick) {
        int x = getX(), y = getY(), w = getWidth(), h = getHeight();
        boolean hover = active && isHoveredOrFocused();
        int bg = !active ? SettingsTheme.SIDEBAR_BG : primary ? (hover ? 0xFF267D78 : 0xFF205D5C)
                : selected ? 0xFF29454B : hover ? SettingsTheme.PANEL_BG : SettingsTheme.CONTENT_BG;
        int border = hover || selected || primary && active ? SettingsTheme.PRIMARY : SettingsTheme.BORDER;
        if (!active) border = SettingsTheme.BORDER;
        g.fill(x, y, x + w, y + h, border);
        g.fill(x + 1, y + 1, x + w - 1, y + h - 1, bg);
        if (selected) g.fill(x + 2, y + h - 2, x + w - 2, y + h - 1, SettingsTheme.PRIMARY);
        String label = getMessage().getString();
        if (font.width(label) > w - 8) label = font.plainSubstrByWidth(label, Math.max(0, w - 8 - font.width("…"))) + "…";
        g.enableScissor(x + 2, y + 1, x + w - 2, y + h - 1);
        try {
            g.text(font, Component.literal(label), x + (w - font.width(label)) / 2, y + (h - font.lineHeight) / 2,
                    !active ? SettingsTheme.TEXT_DISABLED : selected ? SettingsTheme.PRIMARY_LIGHT : SettingsTheme.TEXT);
        } finally { g.disableScissor(); }
    }
}
