package caeruleusTait.world.preview.client.gui.screens;

import caeruleusTait.world.preview.WorldPreview;
import caeruleusTait.world.preview.client.WorldPreviewClient;
import caeruleusTait.world.preview.client.gui.widgets.lists.BiomesList;
import caeruleusTait.world.preview.client.gui.widgets.lists.StructuresList;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.world.item.ItemStack;

/** Draws the small, already-loaded symbol used by a map-finder row. */
final class FinderSymbol {
    private static final int SIZE = 14;
    private static final float ITEM_SCALE = SIZE / 16.0F;
    private static final int FALLBACK = 0xFF31384A;

    private FinderSymbol() {
    }

    /**
     * Draws one symbol in the {@value #SIZE}x{@value #SIZE} region at {@code x,y}.
     *
     * <p>For mode 0, {@code id} is the runtime structure short id.  For mode 1,
     * it is the runtime biome short id and the current editable biome color is
     * used.  Mode 2 ignores {@code id} and draws {@code color} unchanged as an
     * ARGB waypoint color; in particular, its alpha byte is preserved.</p>
     */
    static void draw(GuiGraphicsExtractor graphics, PreviewContainer container, int mode, short id,
                     int color, int x, int y) {
        if (graphics == null) {
            return;
        }
        try {
            switch (mode) {
                case 0 -> drawStructure(graphics, container, id, x, y);
                case 1 -> drawBiome(graphics, container, id, x, y);
                case 2 -> graphics.fill(x, y, x + SIZE, y + SIZE, color);
                default -> drawFallback(graphics, x, y);
            }
        } catch (RuntimeException ignored) {
            // A reload can close/replace the container entries between rows being bound and rendered.
            drawFallback(graphics, x, y);
        }
    }

    private static void drawStructure(GuiGraphicsExtractor graphics, PreviewContainer container,
                                      short id, int x, int y) {
        drawFallback(graphics, x, y);
        if (container == null) {
            return;
        }

        final StructuresList.StructureEntry entry;
        try {
            entry = container.structure4Id(id);
        } catch (RuntimeException ignored) {
            return;
        }
        if (entry == null) {
            return;
        }

        final ItemStack item = entry.displayItem();
        if (item != null && !item.isEmpty()) {
            drawItem(graphics, item, x, y);
            return;
        }

        if (!entry.hasIconTexture()) {
            return;
        }
        final int iconWidth = entry.iconWidth();
        final int iconHeight = entry.iconHeight();
        if (iconWidth <= 0 || iconHeight <= 0) {
            return;
        }
        final float scale = Math.min((float) SIZE / iconWidth, (float) SIZE / iconHeight);
        final int width = Math.max(1, Math.round(iconWidth * scale));
        final int height = Math.max(1, Math.round(iconHeight * scale));
        final int drawX = x + (SIZE - width) / 2;
        final int drawY = y + (SIZE - height) / 2;
        WorldPreviewClient.renderTexture(graphics, entry.iconTexture(),
                drawX, drawY, drawX + width, drawY + height);
    }

    private static void drawBiome(GuiGraphicsExtractor graphics, PreviewContainer container,
                                  short id, int x, int y) {
        drawFallback(graphics, x, y);
        if (container == null) {
            return;
        }

        final BiomesList.BiomeEntry entry;
        try {
            entry = container.biome4Id(id);
        } catch (RuntimeException ignored) {
            return;
        }
        if (entry != null) {
            graphics.fill(x, y, x + SIZE, y + SIZE, WorldPreview.nativeColor(entry.color()));
        }
    }

    private static void drawItem(GuiGraphicsExtractor graphics, ItemStack item, int x, int y) {
        graphics.pose().pushMatrix();
        try {
            graphics.pose().translate(x, y);
            graphics.pose().scale(ITEM_SCALE, ITEM_SCALE);
            graphics.item(item, 0, 0);
        } finally {
            graphics.pose().popMatrix();
        }
    }

    private static void drawFallback(GuiGraphicsExtractor graphics, int x, int y) {
        graphics.fill(x, y, x + SIZE, y + SIZE, FALLBACK);
    }
}
