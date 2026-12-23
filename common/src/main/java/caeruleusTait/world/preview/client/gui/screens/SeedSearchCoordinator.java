// Modified from original World Preview (https://modrinth.com/mod/world-preview).
// See CHANGES.md for details.
package caeruleusTait.world.preview.client.gui.screens;

import caeruleusTait.world.preview.backend.analysis.SeedSearchRequest;
import caeruleusTait.world.preview.backend.analysis.SeedSearchResult;
import caeruleusTait.world.preview.backend.analysis.SeedSearchService;
import net.minecraft.client.Minecraft;
import org.jetbrains.annotations.Nullable;

import java.util.function.Consumer;

import static caeruleusTait.world.preview.WorldPreview.LOGGER;

/** Seed-search lifecycle owned by the preview, independently of any observing screen. */
final class SeedSearchCoordinator {
    private final SeedSearchService service;
    @Nullable private volatile SeedSearchService.SeedContextFactory factory;
    @Nullable private volatile SearchRun currentRun;
    @Nullable private volatile SeedSearchResult lastResult;
    @Nullable private volatile SearchMetadata lastMetadata;

    /** Immutable UI lineage, including misses/cancellation which carry no request in their result. */
    record SearchMetadata(SeedSearchRequest request, String criteriaLabel) { }

    SeedSearchCoordinator(Minecraft minecraft, int threadCount) {
        this(new SeedSearchService(minecraft, threadCount));
    }

    /** Package-private service seam for controlled lifecycle tests. */
    SeedSearchCoordinator(SeedSearchService service) {
        this.service = service;
    }

    boolean isRunning() {
        return service.isSearching();
    }

    void cancel() {
        service.cancel();
    }

    void close() {
        service.close();
    }

    void setFactory(SeedSearchService.SeedContextFactory factory) {
        this.factory = factory;
    }

    void clearFactory() {
        factory = null;
    }

    @Nullable
    SeedSearchService.SeedContextFactory factory() {
        return factory;
    }

    /**
     * Binds request, label and completion side effects once per accepted run.
     * Only the UI observers may change when a screen reattaches. Synchronizing
     * publication with dispatch also supports an immediately completing headless
     * service without losing its result between startSearch and listener setup.
     */
    synchronized boolean start(SeedSearchRequest request, String criteriaLabel,
                               Consumer<SeedSearchResult> onFinished,
                               Consumer<SeedSearchResult> onComplete, Consumer<Integer> onProgress) {
        var contextFactory = factory;
        if (contextFactory == null) {
            LOGGER.warn("Search context not available");
            return false;
        }
        var run = new SearchRun(new SearchMetadata(request, criteriaLabel), onFinished, onComplete, onProgress);
        var previousRun = currentRun;
        var previousResult = lastResult;
        var previousMetadata = lastMetadata;
        // A completed future's exceptionally handler can dispatch inline while
        // startSearch is still on this thread. Publish before entering Service;
        // the monitor alone only protects callbacks coming from other threads.
        currentRun = run;
        lastResult = null;
        lastMetadata = null;
        try {
            boolean started = service.startSearch(request, contextFactory, null,
                    result -> complete(run, result), attempts -> progress(run, attempts));
            if (!started && currentRun == run && !run.completed) {
                currentRun = previousRun;
                lastResult = previousResult;
                lastMetadata = previousMetadata;
            }
            // Do not publish again here: an inline completion may already have
            // retired this run, or its callbacks may have started another run.
            return started;
        } catch (RuntimeException | Error failure) {
            if (currentRun == run && !run.completed) {
                currentRun = previousRun;
                lastResult = previousResult;
                lastMetadata = previousMetadata;
            }
            throw failure;
        }
    }

    private synchronized void complete(SearchRun run, SeedSearchResult result) {
        if (currentRun != run || run.completed) {
            return;
        }
        run.completed = true;
        lastResult = result;
        lastMetadata = run.metadata;
        try {
            // HUD/history/quick-apply belong to the originating run, not to
            // whichever screen currently observes it. Never replay on reopen.
            // Commit first so an observer refreshing the history sees the hit.
            run.onFinished.accept(result);
        } finally {
            try {
                run.completeObserver.accept(result);
            } finally {
                // Keep immutable completed metadata, not closures retaining an
                // obsolete screen. A reentrant new start must remain current.
                if (currentRun == run) {
                    currentRun = null;
                }
            }
        }
    }

    private synchronized void progress(SearchRun run, int attempts) {
        if (currentRun == run && !run.completed) {
            run.progressObserver.accept(attempts);
        }
    }

    /** Changes observation only; request/label/completion effects remain bound to the run. */
    synchronized void reattach(Consumer<SeedSearchResult> onComplete, Consumer<Integer> onProgress) {
        var run = currentRun;
        if (run != null && !run.completed) {
            run.completeObserver = onComplete;
            run.progressObserver = onProgress;
        }
    }

    /** The most recently accepted run, including its immutable parameters while in progress. */
    @Nullable
    SearchMetadata metadata() {
        var run = currentRun;
        return run == null ? lastMetadata : run.metadata;
    }

    @Nullable
    SeedSearchResult lastResult() {
        return lastResult;
    }

    @Nullable
    String lastCriteria() {
        var metadata = lastMetadata;
        return metadata == null ? null : metadata.criteriaLabel();
    }

    private static final class SearchRun {
        final SearchMetadata metadata;
        final Consumer<SeedSearchResult> onFinished;
        Consumer<SeedSearchResult> completeObserver;
        Consumer<Integer> progressObserver;
        boolean completed;

        SearchRun(SearchMetadata metadata, Consumer<SeedSearchResult> onFinished,
                  Consumer<SeedSearchResult> onComplete, Consumer<Integer> onProgress) {
            this.metadata = metadata;
            this.onFinished = onFinished;
            this.completeObserver = onComplete;
            this.progressObserver = onProgress;
        }
    }
}
