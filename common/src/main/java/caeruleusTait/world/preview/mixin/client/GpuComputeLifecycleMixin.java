// Modified from original World Preview (https://modrinth.com/mod/world-preview).
// See CHANGES.md for details.
package caeruleusTait.world.preview.mixin.client;

import caeruleusTait.world.preview.backend.worker.gpu.GlCompute;
import com.mojang.blaze3d.platform.Window;
import com.mojang.blaze3d.systems.RenderSystem;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Owns process-shared compute resources before Window.close destroys windows and terminates GLFW. */
@Mixin(Window.class)
public abstract class GpuComputeLifecycleMixin {
    @Inject(method = "close", at = @At("HEAD"))
    private void worldPreview$stopComputeBeforeGlfw(CallbackInfo ci) {
        RenderSystem.assertOnRenderThread();
        GlCompute.shutdownBeforeGlfwTerminate();
    }
}
