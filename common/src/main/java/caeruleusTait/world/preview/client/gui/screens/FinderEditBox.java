package caeruleusTait.world.preview.client.gui.screens;

import caeruleusTait.world.preview.client.gui.screens.settings.SettingsTheme;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.network.chat.Component;

/** Themed frame around the real vanilla text editor (including cursor, selection and IME). */
final class FinderEditBox extends EditBox {
    private final Font font;
    private final int lineHeight;
    private Component placeholder;
    private int outerX, outerY, outerWidth, outerHeight;

    FinderEditBox(Font font, int x, int y, int w, int h, Component label) {
        super(font, x + 6, y + (h - font.lineHeight) / 2, Math.max(1, w - 12), h, label);
        this.font = font;
        lineHeight = font.lineHeight;
        setBordered(false);
        setTextColor(SettingsTheme.TEXT);
        setTextColorUneditable(SettingsTheme.TEXT_DISABLED);
        setOuterBounds(x, y, w, h);
    }

    void setOuterBounds(int x, int y, int w, int h) {
        outerX = x; outerY = y; outerWidth = w; outerHeight = h;
        setWidth(Math.max(1, w - 12));
        setX(x + 6);
        setY(y + (h - lineHeight) / 2);
    }

    @Override
    public void setHint(Component hint) {
        placeholder = hint;
        // The vanilla hint is never populated: this widget draws its own placeholder.
        // Newer EditBox#setHint requires a non-null component.
    }

    @Override
    public void renderWidget(GuiGraphics g, int mouseX, int mouseY, float partialTick) {
        g.fill(outerX, outerY, outerX + outerWidth, outerY + outerHeight,
                isFocused() ? SettingsTheme.PRIMARY : SettingsTheme.BORDER);
        g.fill(outerX + 1, outerY + 1, outerX + outerWidth - 1, outerY + outerHeight - 1, SettingsTheme.SIDEBAR_BG);
        if (placeholder != null && getValue().isEmpty()) {
            int inset = isFocused() ? 7 : 0;
            g.enableScissor(getX() + inset, outerY + 1, outerX + outerWidth - 3, outerY + outerHeight - 1);
            try { g.drawString(font, placeholder, getX() + inset, getY(), SettingsTheme.TEXT_DIM); }
            finally { g.disableScissor(); }
        }
        super.renderWidget(g, mouseX, mouseY, partialTick);
    }

    @Override
    protected boolean clicked(double x, double y) { return isMouseOver(x, y); }

    @Override
    public boolean isMouseOver(double x, double y) {
        return visible && active && x >= outerX && x < outerX + outerWidth && y >= outerY && y < outerY + outerHeight;
    }
}
