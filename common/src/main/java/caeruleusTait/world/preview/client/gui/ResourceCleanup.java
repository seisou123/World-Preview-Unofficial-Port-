package caeruleusTait.world.preview.client.gui;

import java.util.function.Consumer;

/** Attempts every independent cleanup while preserving the first unchecked failure. */
public final class ResourceCleanup {
    private ResourceCleanup() { }

    public static void runAll(Runnable... actions) {
        forEach(actions, Runnable::run);
    }

    public static <T> void forEach(T[] resources, Consumer<T> cleanup) {
        Throwable first = null;
        for (T resource : resources) {
            try {
                cleanup.accept(resource);
            } catch (RuntimeException | Error failure) {
                if (first == null) first = failure;
                else if (first != failure) first.addSuppressed(failure);
            }
        }
        if (first instanceof RuntimeException failure) throw failure;
        if (first instanceof Error failure) throw failure;
    }
}
