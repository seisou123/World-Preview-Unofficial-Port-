package caeruleusTait.world.preview.client.gui.screens;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;

/** Ordered, bounded seed selection state for the comparison screen. */
final class ComparisonSeedSelection {
    static final int MAX_SEEDS = 8;
    private final LinkedHashSet<String> seeds = new LinkedHashSet<>();

    ComparisonSeedSelection(Iterable<String> initial) {
        if (initial != null) for (String seed : initial) add(seed);
    }

    boolean add(String seed) {
        if (seed == null || seed.isBlank() || seeds.contains(seed) || seeds.size() >= MAX_SEEDS) return false;
        return seeds.add(seed);
    }
    boolean remove(String seed) { return seeds.remove(seed); }
    boolean contains(String seed) { return seeds.contains(seed); }
    int size() { return seeds.size(); }
    boolean isFull() { return seeds.size() >= MAX_SEEDS; }
    List<String> values() { return List.copyOf(new ArrayList<>(seeds)); }

    static List<String> page(Iterable<String> source, int page, int pageSize) {
        if (source == null || page < 0 || pageSize <= 0) return List.of();
        int start = Math.multiplyExact(page, pageSize);
        List<String> result = new ArrayList<>(pageSize);
        int index = 0;
        for (String value : source) {
            if (index >= start && result.size() < pageSize) result.add(value);
            if (result.size() == pageSize) break;
            index++;
        }
        return List.copyOf(result);
    }
}
