// Modified from original World Preview (https://modrinth.com/mod/world-preview).
// See CHANGES.md for details.
package caeruleusTait.world.preview.client.gui.screens;

import caeruleusTait.world.preview.client.WorldPreviewComponents;
import caeruleusTait.world.preview.client.gui.input.KeyEvent;
import caeruleusTait.world.preview.client.gui.widgets.lists.StructurePickList;
import caeruleusTait.world.preview.client.gui.widgets.lists.StructuresList;
import com.mojang.blaze3d.platform.InputConstants;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.CommonComponents;
import net.minecraft.resources.ResourceLocation;
import org.jetbrains.annotations.Nullable;

import java.util.Arrays;
import java.util.List;
import java.util.Objects;

/**
 * Structure picker for the seed search screen: a filterable single-pick list
 * with a "None" row plus one row per structure (item icon + name). Picking a
 * row applies it to the parent seed search screen; closing without picking
 * (Esc, back button, E) changes nothing and never touches a running search.
 */
public final class StructureSelectScreen extends Screen {

    private final SeedSearchScreen parent;
    private final PreviewContainer container;
    @Nullable private final ResourceLocation currentId;

    private EditBox filterBox;
    private StructurePickList pickList;
    /** True between a middle-press autoscroll start on the pick list and its release. */
    private boolean listPanActive;

    public StructureSelectScreen(SeedSearchScreen parent, PreviewContainer container, @Nullable ResourceLocation currentId) {
        super(WorldPreviewComponents.SEARCH_STRUCTURE_PICK);
        this.parent = parent;
        this.container = container;
        this.currentId = currentId;
    }

    @Override
    protected void init() {
        clearWidgets();

        pickList = new StructurePickList(minecraft, structureEntries(), currentId, id -> StructureSearchSupport.inspect(container, id));
        pickList.setX(8);
        pickList.setY(48);
        pickList.setWidth(width - 16);
        pickList.setHeight((height - 36) - 48);
        pickList.setOnPick(pick -> {
            parent.structurePicked(pick.id(), pick.name());
            onClose();
        });

        filterBox = new EditBox(font, 8, 24, Math.min(200, width - 16), 20, WorldPreviewComponents.SEARCH_STRUCTURE_FILTER);
        filterBox.setHint(WorldPreviewComponents.SEARCH_STRUCTURE_FILTER);
        filterBox.setMaxLength(64);
        filterBox.setResponder(pickList::setFilter);

        addRenderableWidget(pickList);
        addRenderableWidget(filterBox);

        // Back button: closes without changing the picked structure.
        var backButton = Button.builder(CommonComponents.GUI_BACK, ignored -> onClose())
                .size(90, 20)
                .build();
        backButton.setX(width - 96);
        backButton.setY(height - 32);
        addRenderableWidget(backButton);
    }

    /** The structures offered by the picker (empty when the entries are not loaded yet). */
    private List<StructuresList.StructureEntry> structureEntries() {
        StructuresList.StructureEntry[] entries = container.structureEntries();
        if (entries == null) {
            return List.of();
        }
        return Arrays.stream(entries).filter(Objects::nonNull).toList();
    }

    @Override
    public void onClose() {
        // Return without applying a pick; a search, if any, keeps running.
        if (minecraft != null) {
            minecraft.setScreen(parent);
        }
    }

    /**
     * 1.21.1's {@code Screen.render} runs the vanilla menu backdrop pass
     * (panorama + processBlurEffect + menu background) before the widgets.
     * This screen paints its own opaque backdrop and draws its title and
     * panel headers before calling {@code super.render}, which that pass
     * would smear; skip it entirely (the fork's backdrop fill already covers
     * the screen, matching the 1.20.1 output).
     */
    @Override
    public void renderBackground(GuiGraphics graphics, int mouseX, int mouseY, float partialTick) {
    }

    @Override
    public void render(GuiGraphics graphics, int mouseX, int mouseY, float partialTick) {
        graphics.fill(0, 0, width, height, 0xFF101018);
        graphics.drawCenteredString(font, title, width / 2, 8, 0xFFFFFFFF);
        super.render(graphics, mouseX, mouseY, partialTick);
    }

    @Override
    public boolean keyPressed(int keyCode, int scanCode, int modifiers) {
        final KeyEvent event = new KeyEvent(keyCode, scanCode, modifiers);
        if (super.keyPressed(keyCode, scanCode, modifiers)) {
            return true;
        }
        if (minecraft != null && event.matches(minecraft.options.keyInventory)) {
            onClose();
            return true;
        }
        return false;
    }

    @Override
    public boolean mouseClicked(double mouseX, double mouseY, int button) {
        // A middle press on the pick list starts a browser-style autoscroll
        // (the list ticks it from its render pass, so it keeps scrolling while
        // the mouse holds still). The screen only routes the release: vanilla's
        // container does not forward non-primary releases to the focused child.
        if (button == InputConstants.MOUSE_BUTTON_MIDDLE
                && pickList.visible
                && pickList.isMouseOver(mouseX, mouseY)
                && pickList.beginScrollPan(mouseY)) {
            listPanActive = true;
            return true;
        }
        return super.mouseClicked(mouseX, mouseY, button);
    }

    @Override
    public boolean mouseReleased(double mouseX, double mouseY, int button) {
        if (listPanActive) {
            listPanActive = false;
            pickList.endScrollPan();
            if (button == InputConstants.MOUSE_BUTTON_MIDDLE) {
                return true;
            }
        }
        return super.mouseReleased(mouseX, mouseY, button);
    }
}
