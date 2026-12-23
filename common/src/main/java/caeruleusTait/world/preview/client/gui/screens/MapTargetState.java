package caeruleusTait.world.preview.client.gui.screens;

import java.util.Comparator;
import java.util.List;
import java.util.HashSet;
import java.util.Set;
import java.util.Locale;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicLong;

/** UI-only target filtering and request lineage; deliberately independent of Minecraft/bootstrap. */
final class MapTargetState {
    static final List<Integer> RADII = List.of(256, 512, 1024, 2048);

    record Context(Object storage, long epoch, long seed, String dimension, String fingerprint) {
        boolean matches(Context other) {
            return other != null && storage == other.storage && epoch == other.epoch && seed == other.seed
                    && Objects.equals(dimension, other.dimension) && Objects.equals(fingerprint, other.fingerprint);
        }
    }

    record Place(String name, String id, int x, int y, int z, boolean waypoint) {
        double distanceSquared(int originX, int originZ) {
            double dx = (double) x - originX;
            double dz = (double) z - originZ;
            return dx * dx + dz * dz;
        }
    }

    private final AtomicLong generation = new AtomicLong();
    long cancel() { return generation.incrementAndGet(); }
    boolean accepts(long ticket, Context requested, Context current) {
        return generation.get() == ticket && requested != null && requested.matches(current);
    }
    boolean current(long ticket) { return generation.get() == ticket; }

    enum Completion { IGNORE, INVALIDATE, PUBLISH }

    Completion completion(long ticket, boolean open, Context requested, Context live) {
        if (!open || !current(ticket)) return Completion.IGNORE;
        return accepts(ticket, requested, live) ? Completion.PUBLISH : Completion.INVALIDATE;
    }

    /** Keep a selection across scrolling, never across filtering it out or changing maps. */
    static final class Selection {
        private Place place;
        private final Set<Place> saved = new HashSet<>();
        private Context context;

        void reset(Context next) {
            if (context == null || !context.matches(next)) saved.clear();
            context = next;
            place = null;
        }

        void select(Place next) { place = next; }
        Place current() { return place; }
        void retain(List<Place> filtered) {
            if (place != null && !filtered.contains(place)) place = null;
        }
        boolean canSave() { return place != null && !place.waypoint() && !saved.contains(place); }
        void saved() { if (canSave()) saved.add(place); }
    }

    static boolean matches(String query, String name, String id) {
        String normalized = query.strip().toLowerCase(Locale.ROOT);
        return name.toLowerCase(Locale.ROOT).contains(normalized)
                || id.toLowerCase(Locale.ROOT).contains(normalized);
    }

    static List<Place> filtered(List<Place> places, String query) {
        return places.stream().filter(p -> matches(query, p.name(), p.id())
                        || (!query.isBlank() && (p.x() + " " + p.y() + " " + p.z()).contains(query.strip()))).toList();
    }

    static List<Place> sorted(List<Place> places, int x, int z, String query) {
        return filtered(places, query).stream().sorted(Comparator.comparingDouble((Place p) -> p.distanceSquared(x, z))
                        .thenComparingInt(Place::x).thenComparingInt(Place::z).thenComparingInt(Place::y)
                        .thenComparing(Place::id)).toList();
    }

    static int clampScroll(int offset, int count, int visibleRows) {
        return Math.max(0, Math.min(offset, Math.max(0, count - Math.max(1, visibleRows))));
    }
}
