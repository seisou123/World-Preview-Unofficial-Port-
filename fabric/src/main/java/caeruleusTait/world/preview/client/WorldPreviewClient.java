// Modified from original World Preview (https://modrinth.com/mod/world-preview).
// See CHANGES.md for details.
package caeruleusTait.world.preview.client;

import net.fabricmc.api.ClientModInitializer;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.renderer.texture.TextureHandle;
import org.apache.commons.lang3.StringUtils;

import java.util.Arrays;
import java.util.stream.Collectors;

public class WorldPreviewClient implements ClientModInitializer {

    @Override
    public void onInitializeClient() {
        // Shader registration removed - modern MC uses a new render pipeline system
    }


    /** Draws the full caller-owned texture without registering it with TextureManager. */
    public static void renderTexture(GuiGraphicsExtractor guiGraphicsExtractor, TextureHandle texture, double xMin, double yMin, double xMax, double yMax) {
        if (texture == null || texture.textureView().isClosed()) return;

        final int x = (int) xMin;
        final int y = (int) yMin;
        final int w = (int) (xMax - xMin);
        final int h = (int) (yMax - yMin);
        guiGraphicsExtractor.blit(texture.textureView(), texture.sampler(), x, y, x + w, y + h,
                0.0F, 1.0F, 0.0F, 1.0F);
    }

    public static String toTitleCase(String input) {
        if (input == null || input.isBlank()) {
            return input;
        }

        return Arrays
                .stream(input.split(" "))
                .map(StringUtils::capitalize)
                .collect(Collectors.joining(" "));
    }
}
