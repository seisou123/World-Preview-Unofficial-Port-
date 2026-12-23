// Modified from original World Preview (https://modrinth.com/mod/world-preview).
// See CHANGES.md for details.
package caeruleusTait.world.preview.mixin.client;

import caeruleusTait.world.preview.SpawnOverrideManager;
import caeruleusTait.world.preview.WorldPreview;
import caeruleusTait.world.preview.client.WorldPreviewComponents;
import caeruleusTait.world.preview.client.gui.screens.PreviewTab;
import net.minecraft.client.gui.components.tabs.MenuTabBar;
import net.minecraft.client.gui.components.tabs.TabManager;
import net.minecraft.client.gui.screens.worldselection.CreateWorldScreen;
import org.jetbrains.annotations.Nullable;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(CreateWorldScreen.class)
public abstract class CreateWorldScreenMixin {

    @Shadow private @Nullable MenuTabBar tabNavigationBar;

    private PreviewTab previewTab;
    private boolean wasPreviewTabCurrent = false;

    @Inject(method = "init", at = @At("HEAD"))
    private void recordPreviewTabState(CallbackInfo ci) {
        if (previewTab != null && tabNavigationBar != null) {
            TabManager tm = ((TabNavigationBarAccessor) tabNavigationBar).getTabManager();
            wasPreviewTabCurrent = (tm.getCurrentTab() == previewTab);
            WorldPreview.LOGGER.info("[WP-Mixin] recordPreviewTabState: wasPreviewTabCurrent={}", wasPreviewTabCurrent);
        }
    }

    @Redirect(
            method = "init()V",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/client/gui/components/tabs/MenuTabBar$Builder;build()Lnet/minecraft/client/gui/components/tabs/MenuTabBar;"
            )
    )
    private MenuTabBar appendPreviewTab(MenuTabBar.Builder builder) {
        if (previewTab == null) {
            previewTab = new PreviewTab((CreateWorldScreen) (Object) this, ((ScreenAccessor) this).getMinecraft());
            WorldPreview.LOGGER.info("[WP-Mixin] Created new PreviewTab");
        } else {
            WorldPreview.LOGGER.info("[WP-Mixin] Reusing existing PreviewTab");
        }

        // init() creates a fresh builder. Keep the vanilla buttons and labels,
        // and let init() both store and register the same completed bar.
        MenuTabBar navigationBar = builder.addTab(WorldPreviewComponents.TITLE, previewTab).build();
        previewTab.mainScreenWidget().onScreenReentry();
        return navigationBar;
    }

    @Inject(method = "init", at = @At("TAIL"))
    private void forceReaddPreviewWidgets(CallbackInfo ci) {
        if (previewTab != null && tabNavigationBar != null && wasPreviewTabCurrent) {
            TabManager tm = ((TabNavigationBarAccessor) tabNavigationBar).getTabManager();
            // When Screen.rebuildWidgets() calls init(), clearWidgets() has
            // emptied the screen's children/renderables lists.
            // If previewTab is still the current tab (vanilla's init() didn't switch
            // away), TabManager.setCurrentTab() short-circuits (tab == currentTab) and
            // does NOT re-add the preview tab's widgets. Null out currentTab so
            // setCurrentTab() does not short-circuit. The two-argument overload
            // re-adds the widgets and lays them out when the tab area is set.
            if (tm.getCurrentTab() == previewTab) {
                WorldPreview.LOGGER.info("[WP-Mixin] forceReaddPreviewWidgets: nulling currentTab to force re-registration");
                ((TabManagerAccessor) tm).setCurrentTabField(null);
            }
            tm.setCurrentTab(previewTab, true);
            wasPreviewTabCurrent = false;
            WorldPreview.LOGGER.info("[WP-Mixin] forceReaddPreviewWidgets: completed re-registration");
        }
    }

    @Inject(method = "popScreen", at = @At("HEAD"))
    private void saveConfigOnClose(CallbackInfo ci) {
        if (previewTab != null) {
            previewTab.close();
            previewTab = null;
        }
        WorldPreview.get().saveConfig();
    }

    @Inject(method = "onCreate", at = @At("HEAD"))
    private void saveConfigOnCreate(CallbackInfo ci) {
        if (previewTab != null) {
            previewTab.close();
            previewTab = null;
        }
        SpawnOverrideManager.reset();
        WorldPreview.get().saveConfig();
    }

}
