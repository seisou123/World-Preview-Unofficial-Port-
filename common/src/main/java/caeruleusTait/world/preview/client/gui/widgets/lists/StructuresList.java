// Modified from original World Preview (https://modrinth.com/mod/world-preview).
// See CHANGES.md for details.
package caeruleusTait.world.preview.client.gui.widgets.lists;

import caeruleusTait.world.preview.client.WorldPreviewClient;
import caeruleusTait.world.preview.client.gui.StructureIconTextures;
import caeruleusTait.world.preview.client.gui.screens.PreviewContainer;
import caeruleusTait.world.preview.client.gui.input.MouseButtonEvent;
import caeruleusTait.world.preview.client.gui.widgets.ToggleButton;
import com.mojang.blaze3d.platform.NativeImage;
import net.minecraft.Util;
import com.mojang.blaze3d.platform.InputConstants;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.client.renderer.texture.DynamicTexture;
import net.minecraft.client.resources.sounds.SimpleSoundInstance;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.Collection;

import static caeruleusTait.world.preview.client.gui.screens.PreviewContainer.BUTTONS_TEXTURE;
import static caeruleusTait.world.preview.client.gui.screens.PreviewContainer.BUTTONS_TEX_HEIGHT;
import static caeruleusTait.world.preview.client.gui.screens.PreviewContainer.BUTTONS_TEX_WIDTH;
import caeruleusTait.world.preview.client.gui.PreviewDisplayDataProvider.StructureRenderInfo;

public class StructuresList extends BaseObjectSelectionList<StructuresList.StructureEntry> {

    @Nullable private java.util.function.Consumer<StructureEntry> onRightClick;
    @Nullable private java.util.function.Consumer<StructureEntry> onDoubleClick;
    private final StructureIconTextures<DynamicTexture> iconTextures = StructureIconTextures.dynamicTextures();

    public StructuresList(Minecraft minecraft, int width, int height, int x, int y) {
        super(minecraft, width, height, x, y, 24);
    }

    /** Set right-click callback (used to open the seed search for this structure). */
    public void setRightClickListener(java.util.function.Consumer<StructureEntry> listener) {
        this.onRightClick = listener;
    }

    /** Set double-click callback (used to locate the structure on the map). */
    public void setDoubleClickListener(java.util.function.Consumer<StructureEntry> listener) {
        this.onDoubleClick = listener;
    }

    public StructureEntry createEntry(short id, ResourceLocation ResourceLocation, NativeImage icon, Item item, String name, boolean show, boolean showByDefault) {
        return new StructureEntry(id, ResourceLocation, icon, item, name, show, showByDefault);
    }

    /** Device-free draw hooks; entry extraction still selects the real icon path and geometry. */
    protected void renderStructureItem(GuiGraphics graphics, ItemStack item, int x, int y) {
        graphics.renderItem(item, x, y);
    }

    protected void renderStructureTexture(GuiGraphics graphics, DynamicTexture texture,
                                          int x0, int y0, int x1, int y1) {
        WorldPreviewClient.renderTexture(graphics, texture, x0, y0, x1, y1);
    }

    @Override
    public void replaceEntries(Collection<StructureEntry> entryList) {
        // Rows are filtered and reused by the structure picker and finder.
        // Keep their textures until PreviewContainer retires the complete entry set.
        super.replaceEntries(entryList);

        // If we have more than one page, make sure we don't let the scrollbar run away
        double maxScroll = Math.max(0.0, super.getItemCount() * super.itemHeight - super.height);
        if(super.scrollAmount() > maxScroll) {
            // Make sure that the top entry is visible
            super.setScrollAmount(maxScroll);
        }
    }

    /**
     * Width the list needs so no row name collides with the eye toggle or the
     * scrollbar column; the floating panel clamps this via
     * PreviewContainer#clampFloatingPanelWidth.
     */
    public int preferredContentWidth(Font font) {
        int maxNameWidth = 0;
        for (StructureEntry entry : children()) {
            maxNameWidth = Math.max(maxNameWidth, font.width(entry.renderedName()));
        }
        return PreviewContainer.structuresPanelWidth(maxNameWidth);
    }

    public class StructureEntry extends BaseObjectSelectionList.Entry<StructuresList.StructureEntry> implements StructureRenderInfo {
        private final short id;
        private final ResourceLocation structureKey;
        private final Item item;
        private final ItemStack itemStack;
        private final StructureIconTextures.Lease<DynamicTexture> iconTexture;
        private final int iconWidth;
        private final int iconHeight;
        private final String name;
        private final Tooltip tooltip;
        private final boolean showByDefault;
        private final boolean isPrimaryNamespace;

        private boolean show;
        public final ToggleButton toggleVisible;

        public StructureEntry(short id, ResourceLocation ResourceLocation, @NotNull NativeImage icon, @Nullable Item item, String name, boolean show, boolean showByDefault) {
            this.id = id;
            this.structureKey = ResourceLocation;
            this.item = item;
            this.itemStack = this.item == null ? null : new ItemStack(this.item, 1);
            this.iconWidth = icon.getWidth();
            this.iconHeight = icon.getHeight();
            this.showByDefault = showByDefault;
            this.show = show;
            this.toggleVisible = new ToggleButton(
                    0, 0, 20, 20, /* x, y, width, height */
                    140, 20, 20, 20, /* xTexStart, yTexStart, xDiffTex, yDiffTex */
                    BUTTONS_TEXTURE, BUTTONS_TEX_WIDTH, BUTTONS_TEX_HEIGHT, /* ResourceLocation, textureWidth, textureHeight*/
                    this::toggleVisible
            );

            this.toggleVisible.selected = show;

            this.isPrimaryNamespace = ResourceLocation.getNamespace().equals("minecraft");
            // One naming rule for the sidebar, the hover panel and the
            // analysis screen (see StructureNames).
            this.name = caeruleusTait.world.preview.client.gui.StructureNames
                    .displayString(ResourceLocation, name);
            this.tooltip = Tooltip.create(caeruleusTait.world.preview.client.gui.StructureNames
                    .withId(ResourceLocation, name));
            // Acquire last: a failure while building metadata/widgets cannot
            // strand a lease. Old/new entry sets may overlap during reload.
            this.iconTexture = iconTextures.acquire("wp_structure_icon", icon, itemStack);
        }

        /** Retires this entry only; another entry may still lease the same upload. */
        public void closeIconTexture() {
            iconTexture.close();
        }

        public void reset() {
            show = showByDefault;
            toggleVisible.selected = show;
        }

        private void toggleVisible(Button btn) {
            show = toggleVisible.selected;
        }

        public void setVisible(boolean show) {
            this.show = show;
        }

        @Override
        public Tooltip tooltip() {
            return tooltip;
        }

        @Override
        public @NotNull Component getNarration() {
            return Component.empty();
        }

        /** The exact string renderContent draws (italic marker for third-party namespaces). */
        String renderedName() {
            return isPrimaryNamespace ? name : "§o" + name;
        }

        @Override
        public void renderContent(
                GuiGraphics guiGraphics,
                int mouseX,
                int mouseY,
                boolean hovered,
                float partialTick
        ) {
            int top = getContentY();
            int left = getContentX();
            extractIcon(guiGraphics, left, top);
            String formatName = renderedName();
            guiGraphics.drawString(minecraft.font, formatName, left + 16 + 4, top + 6, 0xFFFFFFFF);
            toggleVisible.setPosition(getRowRight() - 22, top);
            toggleVisible.render(guiGraphics, mouseX, mouseY, partialTick);
        }

        /** Actual sidebar symbol dispatch, separated from text/widgets for headless coverage. */
        void extractIcon(GuiGraphics graphics, int left, int top) {
            int x0 = left + 2;
            int y0 = top + 2;
            if (itemStack != null && !itemStack.isEmpty()) {
                renderStructureItem(graphics, itemStack, x0, y0);
            } else if (hasIconTexture()) {
                renderStructureTexture(graphics, iconTexture(), x0, y0, x0 + iconWidth, y0 + iconHeight);
            }
        }

        private long lastClickMs;
        private double lastClickX;
        private double lastClickY;
        private int lastClickButton = -1;

        @Override
        public boolean mouseClicked(double mouseX, double mouseY, int button) {
            final MouseButtonEvent event = new MouseButtonEvent(mouseX, mouseY, button);
            // 1.21.1 has no double-click dispatch; derive it from click timing
            // with the GuiEventListener.DOUBLE_CLICK_THRESHOLD contract (same
            // button, within 250ms and 10px).
            final long now = Util.getMillis();
            final boolean doubleClick = button == lastClickButton
                    && now - lastClickMs <= 250L
                    && Math.abs(mouseX - lastClickX) <= 10.0
                    && Math.abs(mouseY - lastClickY) <= 10.0;
            lastClickMs = now;
            lastClickX = mouseX;
            lastClickY = mouseY;
            lastClickButton = button;
            if (event.button() == InputConstants.MOUSE_BUTTON_RIGHT && onRightClick != null) {
                // Right-click: open the seed search pre-filled with this structure
                minecraft.getSoundManager().play(SimpleSoundInstance.forUI(SoundEvents.UI_BUTTON_CLICK, 1.0F));
                onRightClick.accept(this);
                return true;
            }
            minecraft.getSoundManager().play(SimpleSoundInstance.forUI(SoundEvents.UI_BUTTON_CLICK, 1.0F));
            if (toggleVisible.isMouseOver(event.x(), event.y())) {
                toggleVisible.onPress();
                return true;
            }
            if (doubleClick && event.button() == InputConstants.MOUSE_BUTTON_LEFT && onDoubleClick != null) {
                onDoubleClick.accept(this);
            }
            return true;
        }

        public ResourceLocation structureId() {
            return structureKey;
        }

        public String name() {
            return name;
        }

        public boolean showByDefault() {
            return showByDefault;
        }

        public boolean show() {
            return show;
        }

        public short id() {
            return id;
        }

        public Item item() {
            return item;
        }

        public ItemStack itemStack() {
            return itemStack;
        }

        /** Read-only display item for pick lists (may be null when the structure has no item). */
        public ItemStack displayItem() {
            return itemStack;
        }

        /** Whether the uploaded icon texture is alive and safe to draw. */
        public boolean hasIconTexture() {
            return iconTexture.texture() != null;
        }

        @Nullable
        public DynamicTexture iconTexture() {
            return iconTexture.texture();
        }

        public int iconWidth() {
            return iconWidth;
        }

        public int iconHeight() {
            return iconHeight;
        }
    }

}
