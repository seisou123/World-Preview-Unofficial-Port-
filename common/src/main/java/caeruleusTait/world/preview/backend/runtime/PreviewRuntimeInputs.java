package caeruleusTait.world.preview.backend.runtime;

import java.nio.file.Path;
import java.util.Objects;

/** Immutable binding: the revision and the bytes consumed by both reload stages. */
public record PreviewRuntimeInputs(UserPackSnapshot snapshot,
        java.util.List<net.minecraft.server.packs.repository.Pack> builtins,
        @org.jetbrains.annotations.Nullable java.util.List<String> selectedPackIds) {
    public PreviewRuntimeInputs {
        Objects.requireNonNull(snapshot);
        builtins = java.util.List.copyOf(builtins);
        if (selectedPackIds != null) selectedPackIds = java.util.List.copyOf(selectedPackIds);
    }
    public PreviewRuntimeInputs(UserPackSnapshot snapshot) { this(snapshot, java.util.List.of(), null); }
    public PreviewRuntimeInputs(UserPackSnapshot snapshot, java.util.List<net.minecraft.server.packs.repository.Pack> builtins) {
        this(snapshot, builtins, null);
    }
    public PreviewRuntimeInputs withSelection(java.util.List<String> ids) {
        return new PreviewRuntimeInputs(snapshot, builtins, ids);
    }
    public UserPackRevision revision() { return snapshot.revision(); }
    public Path sourceDirectory() { return snapshot.directory(); }
    public UserPackSnapshot.Lease retain() { return snapshot.retain(); }
}
