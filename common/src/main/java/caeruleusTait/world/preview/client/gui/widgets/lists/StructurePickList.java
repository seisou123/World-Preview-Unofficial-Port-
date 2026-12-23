// Modified from original World Preview (https://modrinth.com/mod/world-preview).
// See CHANGES.md for details.
package caeruleusTait.world.preview.client.gui.widgets.lists;

import caeruleusTait.world.preview.client.WorldPreviewClient;
import caeruleusTait.world.preview.backend.analysis.StructurePlacementSupport;
import java.util.function.Function;
import caeruleusTait.world.preview.client.gui.input.MouseButtonEvent;
import caeruleusTait.world.preview.client.WorldPreviewComponents;
import com.mojang.blaze3d.platform.InputConstants;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.resources.sounds.SimpleSoundInstance;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.client.renderer.texture.DynamicTexture;
import net.minecraft.world.item.ItemStack;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.function.Consumer;

/**
 * Single-pick structure selection list used by the structure picker screen:
 * the first row is always a "None" option, followed by one row per structure
 * showing its item icon and name, with a green check mark on the current
 * selection. Rows are filtered by a case-insensitive text filter (display
 * name or identifier path); the "None" row always stays visible at the top.
 * Picking a row is reported to the owning screen via
 * {@link #setOnPick(Consumer)}.
 */
public class StructurePickList extends BaseObjectSelectionList<StructurePickList.Row> {

    /** The structures offered by the picker, in display order. */
    private final List<StructuresList.StructureEntry> entries;

    /** ResourceLocation of the currently selected structure (null = the "None" row). */
    @Nullable private final ResourceLocation currentId;

    private final Map<ResourceLocation, StructurePlacementSupport.Result> supportCache = new HashMap<>();
    private final Function<ResourceLocation, StructurePlacementSupport.Result> supportResolver;
    @Nullable private String filter = null;

    /** Called with the picked option when a row is clicked. */
    @Nullable private Consumer<Pick> onPick;

    public StructurePickList(Minecraft minecraft, List<StructuresList.StructureEntry> entries, @Nullable ResourceLocation currentId, Function<ResourceLocation, StructurePlacementSupport.Result> supportResolver) {
        super(minecraft, 100, 100, 0, 0, 20);
        this.entries = List.copyOf(entries);
        this.currentId = currentId;
        this.supportResolver = supportResolver;
        rebuild();
    }

    // ===== Configuration =====

    /** Sets a case-insensitive filter matched against the display name and the identifier path. */
    public void setFilter(@Nullable String filter) {
        String normalized = filter == null ? null : filter.strip().toLowerCase(Locale.ROOT);
        if (normalized != null && normalized.isEmpty()) {
            normalized = null;
        }
        this.filter = normalized;
        rebuild();
    }

    /** Callback invoked when a row is picked (id and name are null for the "None" row). */
    public void setOnPick(@Nullable Consumer<Pick> listener) {
        this.onPick = listener;
    }

    // ===== Row management =====

    /** Rebuilds the visible rows from the filter; the "None" row always stays on top. */
    private void rebuild() {
        List<Row> rows = new ArrayList<>();
        rows.add(createRow(null));
        for (StructuresList.StructureEntry entry : entries) {
            if (filter != null
                    && !entry.name().toLowerCase(Locale.ROOT).contains(filter)
                    && !entry.structureId().getPath().toLowerCase(Locale.ROOT).contains(filter)) {
                continue;
            }
            rows.add(createRow(entry));
        }
        replaceEntries(rows);
    }

    /** Factory for rows: inner-class rows need an enclosing instance, so they are built here. */
    private Row createRow(@Nullable StructuresList.StructureEntry entry) {
        return new Row(entry);
    }

    /** Device-free draw hooks; Row.extractIcon retains production selection/scaling. */
    protected void renderStructureItem(GuiGraphics graphics, ItemStack item, int x, int y) {
        graphics.renderItem(item, x, y);
    }

    protected void renderStructureTexture(GuiGraphics graphics, DynamicTexture texture,
                                          int x0, int y0, int x1, int y1) {
        WorldPreviewClient.renderTexture(graphics, texture, x0, y0, x1, y1);
    }

    public class Row extends BaseObjectSelectionList.Entry<Row> {
        @Nullable private final StructuresList.StructureEntry entry;

        private Row(@Nullable StructuresList.StructureEntry entry) {
            this.entry = entry;
        }

        @Nullable
        public ResourceLocation id() {
            return entry != null ? entry.structureId() : null;
        }

        private boolean isSelected() {
            return Objects.equals(id(), currentId);
        }

        private String rowText() {
            String text = isSelected() ? "§a✔ §r" : "";
            text += entry != null ? entry.name() : WorldPreviewComponents.SEARCH_STRUCTURE_NONE.getString();
            if (entry != null) text += " [" + Component.translatable(switch (supportCache.computeIfAbsent(entry.structureId(), supportResolver).level()) {
                case SUPPORTED -> "world_preview.search.placement.label.supported";
                case PARTIAL -> "world_preview.search.placement.label.partial";
                case UNSUPPORTED -> "world_preview.search.placement.label.unsupported";
                case UNKNOWN -> "world_preview.search.placement.label.unknown";
            }).getString() + "]";
            return text;
        }

        @Override
        public @NotNull Component getNarration() {
            return Component.translatable("narrator.select", rowText());
        }

        @Override
        public void renderContent(@NotNull GuiGraphics guiGraphics, int mouseX, int mouseY, boolean hovered, float partialTick) {
            int top = getContentY();
            int left = getContentX();
            extractIcon(guiGraphics, left, top);
            guiGraphics.drawString(StructurePickList.this.minecraft.font, rowText(), left + 20, top + 6, 0xFFFFFFFF);
        }

        /** Production picker-symbol dispatch without unrelated text/font work. */
        void extractIcon(GuiGraphics graphics, int left, int top) {
            ItemStack item = entry == null ? null : entry.displayItem();
            if (item != null && !item.isEmpty()) {
                renderStructureItem(graphics, item, left + 2, top + 2);
            } else if (entry != null && entry.hasIconTexture()) {
                // Texture-based structures have no item icon: draw their loaded
                // icon texture, scaled to fit the 16x16 icon box without distortion.
                final int iw = entry.iconWidth();
                final int ih = entry.iconHeight();
                if (iw > 0 && ih > 0) {
                    final float scale = Math.min(16f / iw, 16f / ih);
                    final int dw = Math.max(1, Math.round(iw * scale));
                    final int dh = Math.max(1, Math.round(ih * scale));
                    final int x0 = left + 2 + (16 - dw) / 2;
                    final int y0 = top + 2 + (16 - dh) / 2;
                    renderStructureTexture(graphics, entry.iconTexture(), x0, y0, x0 + dw, y0 + dh);
                }
            }
        }

        @Override
        public boolean mouseClicked(double mouseX, double mouseY, int button) {
            final MouseButtonEvent event = new MouseButtonEvent(mouseX, mouseY, button);
            if (event.button() != InputConstants.MOUSE_BUTTON_LEFT) {
                return false;
            }
            StructurePickList.this.minecraft.getSoundManager()
                    .play(SimpleSoundInstance.forUI(SoundEvents.UI_BUTTON_CLICK, 1.0F));
            if (onPick != null) {
                onPick.accept(new Pick(id(), entry != null ? entry.name() : null));
            }
            return true;
        }
    }

    /** One picked option: a structure (id + name), or the "None" row (both null). */
    public record Pick(@Nullable ResourceLocation id, @Nullable String name) {
    }
}
