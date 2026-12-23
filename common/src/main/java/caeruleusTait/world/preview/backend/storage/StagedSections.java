package caeruleusTait.world.preview.backend.storage;

import java.util.IdentityHashMap;

/** Session-local index of sections with coarse or quarter completion marks. */
final class StagedSections {
    private static final PreviewSection[] EMPTY = new PreviewSection[0];
    private IdentityHashMap<PreviewSection, Boolean> marked;

    // Called under the section monitor. Never enter a section while holding this monitor.
    synchronized void add(PreviewSection section) {
        if (marked == null) marked = new IdentityHashMap<>();
        marked.put(section, Boolean.TRUE);
    }

    synchronized void remove(PreviewSection section) {
        marked.remove(section);
        if (marked.isEmpty()) marked = null;
    }

    synchronized PreviewSection[] snapshot() {
        return marked == null ? EMPTY : marked.keySet().toArray(PreviewSection[]::new);
    }
}
