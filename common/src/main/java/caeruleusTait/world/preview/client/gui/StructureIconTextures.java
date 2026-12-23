package caeruleusTait.world.preview.client.gui;

import com.mojang.blaze3d.platform.NativeImage;
import net.minecraft.world.item.ItemStack;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.Objects;
import java.util.function.BiFunction;
import java.util.function.Consumer;

/**
 * One owner's GPU icon resources, keyed by borrowed source-image identity.
 * Never owns/closes source pixels and never shares resources across owners.
 * Render-thread confined, just like the textures and entries that use it.
 */
public final class StructureIconTextures<T> implements AutoCloseable {
    private final IdentityHashMap<NativeImage, Shared<T>> textures = new IdentityHashMap<>();
    private final BiFunction<String, NativeImage, T> uploader;
    private final Consumer<T> closer;
    private boolean closed;

    public StructureIconTextures(BiFunction<String, NativeImage, T> uploader, Consumer<T> closer) {
        this.uploader = Objects.requireNonNull(uploader);
        this.closer = Objects.requireNonNull(closer);
    }

    /**
     * A nonempty item is sufficient in every consumer. A merely nonnull item
     * is not: FinderSymbol falls back to the source texture for an empty stack.
     */
    public Lease<T> acquire(String label, @Nullable NativeImage image, @Nullable ItemStack item) {
        if (closed) throw new IllegalStateException("icon texture owner is closed");
        if (image == null || (item != null && !item.isEmpty())) return new Lease<>(null, null, null);
        Shared<T> shared = textures.get(image);
        if (shared == null) {
            T texture = Objects.requireNonNull(uploader.apply(label, image), "uploaded texture");
            shared = new Shared<>(texture);
            textures.put(image, shared);
        }
        shared.references++;
        return new Lease<>(this, image, shared);
    }

    private void release(NativeImage image, Shared<T> shared) {
        if (shared.closed) return;
        if (--shared.references == 0) {
            textures.remove(image);
            closeShared(shared);
        }
    }

    private void closeShared(Shared<T> shared) {
        if (!shared.closed) {
            shared.closed = true;
            closer.accept(shared.texture);
        }
    }

    /** Invalidates all outstanding leases, closing each unique upload once even if a closer throws. */
    @Override
    public void close() {
        if (closed) return;
        closed = true;
        var retiring = new ArrayList<>(textures.values());
        textures.clear();
        Throwable failure = null;
        for (Shared<T> shared : retiring) {
            try {
                closeShared(shared);
            } catch (RuntimeException | Error error) {
                if (failure == null) failure = error;
                else if (failure != error) failure.addSuppressed(error);
            }
        }
        if (failure instanceof RuntimeException error) throw error;
        if (failure instanceof Error error) throw error;
    }

    private static final class Shared<T> {
        final T texture;
        int references;
        boolean closed;

        Shared(T texture) { this.texture = texture; }
    }

    /** Entry-local retirement does not invalidate another entry's lease to the same image. */
    public static final class Lease<T> implements AutoCloseable {
        @Nullable private final StructureIconTextures<T> owner;
        @Nullable private final NativeImage image;
        @Nullable private final Shared<T> shared;
        private boolean released;

        private Lease(@Nullable StructureIconTextures<T> owner, @Nullable NativeImage image,
                      @Nullable Shared<T> shared) {
            this.owner = owner;
            this.image = image;
            this.shared = shared;
        }

        @Nullable
        public T texture() {
            return released || shared == null || shared.closed ? null : shared.texture;
        }

        @Override
        public void close() {
            if (released) return;
            released = true;
            if (owner != null) owner.release(image, shared);
        }
    }
}
