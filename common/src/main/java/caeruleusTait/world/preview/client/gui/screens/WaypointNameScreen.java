// Modified from original World Preview (https://modrinth.com/mod/world-preview).
// See CHANGES.md for details.
package caeruleusTait.world.preview.client.gui.screens;

import caeruleusTait.world.preview.client.WorldPreviewComponents;
import caeruleusTait.world.preview.domain.waypoint.Waypoint;
import caeruleusTait.world.preview.domain.waypoint.WaypointStore;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.CycleButton;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.CommonComponents;
import net.minecraft.network.chat.Component;

/**
 * Small modal dialog that names a newly placed waypoint and lets the player
 * pick a pin color. Confirming stores the waypoint via the preview container.
 * When opened for an already-created waypoint it pre-fills the current values
 * and also offers a delete button.
 */
public final class WaypointNameScreen extends Screen {

    private static final int DEFAULT_COLOR_INDEX = 4; // blue

    private final Screen parent;
    private final PreviewContainer container;
    private final long originEpoch;
    private final BlockPos pos;
    /** Non-null when editing an already-created waypoint. */
    private final Waypoint existing;

    private EditBox nameBox;
    private CycleButton<Integer> colorCycle;
    private Button confirmButton;
    private int colorIndex = DEFAULT_COLOR_INDEX;
    private Button deleteButton;

    public WaypointNameScreen(Screen parent, PreviewContainer container, BlockPos pos) {
        super(WorldPreviewComponents.WAYPOINT_TITLE);
        this.parent = parent;
        this.container = container;
        this.originEpoch = container.workManager().epoch();
        this.pos = pos;
        this.existing = null;
    }

    /** Editor variant: pre-fills name/color and shows the delete button. */
    public WaypointNameScreen(Screen parent, PreviewContainer container, Waypoint existing) {
        super(WorldPreviewComponents.WAYPOINT_TITLE);
        this.parent = parent;
        this.container = container;
        this.originEpoch = container.workManager().epoch();
        this.pos = new BlockPos(existing.x(), existing.y(), existing.z());
        this.existing = existing;
        this.colorIndex = paletteIndexOf(existing.color());
    }

    @Override
    protected void init() {
        // EditBox.setValue() fires the responder immediately, so confirmButton
        // must exist before the responder is registered below.
        confirmButton = Button.builder(CommonComponents.GUI_DONE, ignored -> confirm())
                .bounds(width / 2 - 100, height / 2 + 22, 98, 20).build();
        Button cancelButton = Button.builder(CommonComponents.GUI_CANCEL, ignored -> goBack())
                .bounds(width / 2 + 2, height / 2 + 22, 98, 20).build();

        nameBox = new EditBox(font, width / 2 - 100, height / 2 - 30, 200, 20,
                WorldPreviewComponents.WAYPOINT_NAME);
        nameBox.setMaxLength(32);
        nameBox.setResponder(value -> confirmButton.active = !value.isBlank());
        nameBox.setValue(existing != null
                ? existing.name()
                : WorldPreviewComponents.WAYPOINT_DEFAULT_NAME.getString());
        setInitialFocus(nameBox);

        colorCycle = CycleButton.<Integer>builder(index -> Component.translatable(
                        "world_preview.waypoint.color." + index), colorIndex)
                .withValues(java.util.List.of(0, 1, 2, 3, 4, 5, 6, 7))
                .create(width / 2 - 100, height / 2 - 4, 200, 20,
                        WorldPreviewComponents.WAYPOINT_COLOR, (btn, value) -> colorIndex = value);

        addRenderableWidget(nameBox);
        addRenderableWidget(colorCycle);
        addRenderableWidget(confirmButton);
        addRenderableWidget(cancelButton);

        // Delete is offered only when editing an already-created waypoint.
        if (existing != null) {
            deleteButton = Button.builder(WorldPreviewComponents.BTN_WAYPOINT_DELETE, ignored -> deleteWaypoint())
                    .bounds(width / 2 - 100, height / 2 + 46, 200, 20).build();
            addRenderableWidget(deleteButton);
        }
    }

    private static int paletteIndexOf(int color) {
        for (int i = 0; i < WaypointStore.PALETTE.length; i++) {
            if (WaypointStore.PALETTE[i] == color) {
                return i;
            }
        }
        return DEFAULT_COLOR_INDEX;
    }

    // This dialog can outlive a pending seed edit or a world reload. Do not
    // attach a point picked on the old map to the newly active world.
    private boolean currentMap() {
        return container.mapReady() && originEpoch == container.workManager().epoch();
    }

    private void confirm() {
        if (!currentMap()) return;
        String name = nameBox.getValue().isBlank()
                ? WorldPreviewComponents.WAYPOINT_DEFAULT_NAME.getString()
                : nameBox.getValue();
        int color = colorIndex >= 0 && colorIndex < WaypointStore.PALETTE.length
                ? WaypointStore.PALETTE[colorIndex]
                : WaypointStore.PALETTE[DEFAULT_COLOR_INDEX];
        if (existing != null) {
            container.updateWaypoint(existing, name, color);
        } else {
            container.addWaypoint(name, pos, color);
        }
        goBack();
    }

    /** Removes the edited waypoint and returns to the map. */
    private void deleteWaypoint() {
        if (!currentMap()) return;
        container.deleteWaypoint(existing);
        goBack();
    }

    private void goBack() {
        if (minecraft != null) {
            minecraft.gui.setScreen(parent);
        }
    }

    @Override
    public void extractRenderState(GuiGraphicsExtractor graphics, int mouseX, int mouseY, float partialTick) {
        graphics.fill(0, 0, width, height, 0x88101018);
        graphics.centeredText(font, title, width / 2, height / 2 - 52, 0xFFFFFFFF);
        String coords = String.format("§7[%d, %d, %d]§r", pos.getX(), pos.getY(), pos.getZ());
        graphics.centeredText(font, coords, width / 2, height / 2 - 38, 0xFFCCCCCC);

        boolean ready = currentMap();
        confirmButton.active = ready && !nameBox.getValue().isBlank();
        if (deleteButton != null) deleteButton.active = ready;
        if (!ready) {
            graphics.centeredText(font, Component.translatable("world_preview.navigation.stale_waypoint"),
                    width / 2, height / 2 - 68, 0xFFFFB468);
        }

        // Color preview square next to the cycle button
        int previewX = width / 2 + 104;
        int previewY = height / 2 - 2;
        graphics.fill(previewX, previewY, previewX + 14, previewY + 14,
                WaypointStore.PALETTE[colorIndex]);

        super.extractRenderState(graphics, mouseX, mouseY, partialTick);
    }

    @Override
    public boolean keyPressed(net.minecraft.client.input.KeyEvent event) {
        if (event.key() == com.mojang.blaze3d.platform.InputConstants.KEY_RETURN && confirmButton.active) {
            confirm();
            return true;
        }
        return super.keyPressed(event);
    }

    @Override
    public void onClose() {
        goBack();
    }
}
