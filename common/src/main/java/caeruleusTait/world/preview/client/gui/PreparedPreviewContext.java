package caeruleusTait.world.preview.client.gui;

import caeruleusTait.world.preview.backend.runtime.PreviewRuntimeInputs;
import caeruleusTait.world.preview.backend.runtime.UserPackSnapshot;
import net.minecraft.client.gui.screens.worldselection.WorldCreationContext;
import org.jetbrains.annotations.Nullable;

/** A single preparation result; structural identity is never re-read from live UI state.
 * The asynchronous chain owns this lease, independently of the provider cache. */
public record PreparedPreviewContext(
        @Nullable WorldCreationContext context,
        @Nullable Object structuralFingerprint,
        @Nullable PreviewRuntimeInputs runtimeInputs,
        @Nullable UserPackSnapshot.Lease lease
) implements AutoCloseable {
    public static PreparedPreviewContext borrowed(@Nullable WorldCreationContext context, @Nullable Object fingerprint,
                                                  @Nullable PreviewRuntimeInputs inputs) {
        return new PreparedPreviewContext(context, fingerprint, inputs, inputs == null ? null : inputs.retain());
    }
    @Override public void close() { if (lease != null) lease.close(); }
}
