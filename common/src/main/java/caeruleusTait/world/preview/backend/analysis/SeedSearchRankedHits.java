package caeruleusTait.world.preview.backend.analysis;

import net.minecraft.core.BlockPos;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.PriorityQueue;

/**
 * Bounded multi-hit accumulator, equivalent to gathering every hit followed by
 * a stable {@code comparingDouble(Ranked::score).reversed()} sort and truncation.
 * The monitor orders successful records just as the old list's add lock did;
 * it also protects the total count, which is not capped at the retained size.
 * This class neither deduplicates seeds nor decides when a search should stop.
 */
final class SeedSearchRankedHits {
    private record Entry(SeedSearchResult.Ranked hit, int sequence) {}

    private static final Comparator<Entry> BEST_FIRST = (left, right) -> {
        int scoreOrder = Double.compare(right.hit().score(), left.hit().score());
        return scoreOrder != 0 ? scoreOrder : Integer.compare(left.sequence(), right.sequence());
    };

    private final int limit;
    /** Lowest score first; among tied scores the latest record is evicted first. */
    private final PriorityQueue<Entry> worstFirst;
    private int totalCount;

    SeedSearchRankedHits(int limit) {
        if (limit < 1 || limit > SeedSearchRequest.MAX_HITS_LIMIT) {
            throw new IllegalArgumentException("limit must be 1-" + SeedSearchRequest.MAX_HITS_LIMIT);
        }
        this.limit = limit;
        this.worstFirst = new PriorityQueue<>(limit, BEST_FIRST.reversed());
    }

    /** Records a hit and returns its zero-based record order, even when it is not retained. */
    synchronized int add(long seed, double score, @Nullable BlockPos structurePos) {
        // A task records at most maxAttempts (a positive int) hits, so this
        // zero-based sequence and the independent count cannot overflow.
        int sequence = totalCount++;
        if (worstFirst.size() == limit) {
            // Equal scores arrive later than every retained entry, so they
            // cannot displace the worst retained tie. Double.compare preserves
            // the old ordering for NaN, infinities and signed zero as well.
            if (Double.compare(score, worstFirst.element().hit().score()) <= 0) {
                return sequence;
            }
            worstFirst.remove();
        }
        worstFirst.add(new Entry(new SeedSearchResult.Ranked(seed, score, structurePos), sequence));
        return sequence;
    }

    synchronized int totalCount() {
        return totalCount;
    }

    /** Returns a detached immutable best-first snapshot; later records remain allowed. */
    synchronized List<SeedSearchResult.Ranked> snapshot() {
        List<Entry> sorted = new ArrayList<>(worstFirst);
        sorted.sort(BEST_FIRST);
        List<SeedSearchResult.Ranked> hits = new ArrayList<>(sorted.size());
        for (Entry entry : sorted) {
            hits.add(entry.hit());
        }
        return List.copyOf(hits);
    }
}
