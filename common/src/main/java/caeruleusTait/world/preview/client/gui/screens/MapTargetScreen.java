package caeruleusTait.world.preview.client.gui.screens;

import caeruleusTait.world.preview.backend.storage.MapTargetQuery;
import caeruleusTait.world.preview.backend.storage.PreviewStorage;
import caeruleusTait.world.preview.backend.storage.SiteQuery;
import caeruleusTait.world.preview.client.gui.PanelRenderer;
import caeruleusTait.world.preview.client.gui.screens.settings.SettingsTheme;
import caeruleusTait.world.preview.domain.waypoint.WaypointStore;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.CommonComponents;
import net.minecraft.network.chat.Component;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.function.BooleanSupplier;

/** Searches only already sampled map storage. Opening this screen never queues world generation. */
public final class MapTargetScreen extends Screen {
    private static final int LIMIT = 256;
    private record Type(MapTargetQuery.Kind kind, short id, String name, String key) {}

    private final Screen parent;
    private final PreviewContainer container;
    private final MapTargetState state = new MapTargetState();
    private final MapTargetState.Selection selection = new MapTargetState.Selection();
    private final List<FinderRowButton> rows = new ArrayList<>();
    private final List<FinderRowButton> cards = new ArrayList<>();
    private final FinderScrollPan pan = new FinderScrollPan();
    private final Map<MapTargetState.Place, Integer> colors = new HashMap<>();
    private final Map<MapTargetState.Place, SiteQuery.Hit> details = new HashMap<>();
    private final FinderActionButton[] tabs = new FinderActionButton[4];
    private MapTargetLayout layout;
    private MapTargetLayout.Columns columns;
    private FinderEditBox filter;
    private Button locate, copy, save, radiusButton, refreshButton, typeButton;
    private ExecutorService executor;
    private Future<?> pending;
    private boolean open, searching, resumeSearch, siteOptionsAccepted, invalidated;
    private int mode, radius = 512;
    private int boundFirst = -1;
    private double dragAnchor = Double.NaN;
    private Type chosen;
    private SiteOptions sites;
    private String siteBiome = "";
    private Component feedback;
    private int feedbackTicks;
    private MapTargetState.Context context;
    private BlockPos origin = BlockPos.ZERO;
    private List<Type> types = List.of();
    private List<MapTargetState.Place> places = List.of();
    private List<MapTargetState.Place> visiblePlaces = List.of();
    private List<Type> visibleTypes = List.of();
    private Component status = text("choose");
    private String query = "";
    public MapTargetScreen(Screen parent, PreviewContainer container) {
        super(text("title"));
        this.parent = parent;
        this.container = container;
    }

    private static Component text(String suffix, Object... args) {
        return Component.translatable("world_preview.targets." + suffix, args);
    }

    private static Component site(String suffix, Object... args) {
        return Component.translatable("world_preview.sites." + suffix, args);
    }

    private void editSites() {
        if (!valid()) {
            if (chosen != null || sites != null) { invalidate(); return; }
            resetSearch();
        }
        if (!valid()) return;
        var stamp = context;
        var choices = new SiteCatalog(container).choices();
        var config = container.worldPreview().cfg();
        var initial = sites == null ? SiteOptions.defaults(config.sampleHeightmap, radius) : sites;
        setFocused(null);
        minecraft.setScreen(new SiteOptionsScreen(this, initial, choices, config.sampleHeightmap, config.sampleStructures, options -> {
            if (!stamp.matches(capture())) { invalidate(); return; }
            siteOptionsAccepted = true;
            sites = options;
            siteBiome = choices.stream().filter(b -> b.key().equals(options.biomeKey()))
                    .map(SiteOptions.Biome::name).findFirst().orElse(options.biomeKey());
            mode = 0;
            chosen = null;
            query = "";
            radius = options.radius();
        }));
    }

    private FinderActionButton button(Component label, int x, int y, int w, int h, Button.OnPress action) {
        var button = addRenderableWidget(new FinderActionButton(font, x, y, w, h, label, action));
        if (font.width(label) > w - 8) button.setTooltip(Tooltip.create(label));
        return button;
    }

    @Override
    protected void init() {
        boolean restart = searching || resumeSearch;
        cancel();
        resumeSearch = false;
        open = true;
        clearWidgets();
        rows.clear();
        cards.clear();
        boundFirst = -1;
        pan.end();
        dragAnchor = Double.NaN;
        layout = MapTargetLayout.of(width, height, sites != null && (!sites.nearest() || sites.relief() > 0 || sites.water() > 0 || sites.village() > 0));
        int x = layout.x(), w = layout.width(), right = x + w;
        button(CommonComponents.GUI_BACK, right - 64, 3, 64, 16, b -> onClose());
        Component[] labels = {text("structures"), text("biomes"), text("waypoints"), site("title")};
        for (int i = 0; i < tabs.length; i++) {
            final int tab = i;
            int cell = layout.tabWidth(i);
            var button = new FinderActionButton(font, layout.tabX(i), MapTargetLayout.TAB_Y, cell, 17,
                    labels[i], ignored -> selectMode(tab));
            button.setTooltip(Tooltip.create(labels[i].copy().append("\n").append(i == 3 ? site("hint") :
                    text(i == 0 ? "structure_note" : i == 1 ? "biome_note" : "waypoint_note"))));
            tabs[i] = addRenderableWidget(button);
        }
        int ty = MapTargetLayout.TOOL_Y;
        typeButton = button(text("types"), x, ty, Math.min(128, w / 4), 18, b -> {
            if (sites != null) { editSites(); return; }
            chosen = null;
            query = "";
            filter.setValue("");
            resetSearch();
        });
        filter = addRenderableWidget(new FinderEditBox(font, x, ty, Math.min(200, w / 2), 18, text("filter")));
        filter.setMaxLength(128);
        filter.setValue(query);
        filter.setResponder(value -> {
            query = value;
            pan.end();
            dragAnchor = Double.NaN;
            pan.set(0, 0);
            feedback = null;
            refreshRows();
        });
        int refreshWidth = Math.min(108, Math.max(56, Math.min(w / 5, font.width(text("refresh")) + 12)));
        refreshButton = button(text("refresh"), right - refreshWidth, ty, refreshWidth, 18, b -> {
            if (chosen != null || sites != null) search();
            else resetSearch();
        });
        radiusButton = button(Component.empty(), right - refreshWidth - 60, ty, 56, 18, b -> {
            radius = MapTargetState.RADII.get((MapTargetState.RADII.indexOf(radius) + 1) % MapTargetState.RADII.size());
            if (sites != null) sites = sites.withRadius(radius);
            if (chosen != null || sites != null) search();
            else refreshRows();
        });
        for (int i = 0; i < layout.viewport(false).poolSize(); i++) {
            final int slot = i;
            rows.add(addWidget(new FinderRowButton(font, container, layout, i, false, b -> pick(slot))));
        }
        for (int i = 0; i < layout.viewport(true).poolSize(); i++) {
            final int slot = i;
            cards.add(addWidget(new FinderRowButton(font, container, layout, i, true, b -> pick(slot))));
        }
        int cell = Math.min(116, (w - 8) / 3);
        int y = layout.actionY();
        copy = button(text("copy"), right - 3 * cell - 8, y, cell, 20, b -> copy());
        save = button(text("save"), right - 2 * cell - 4, y, cell, 20, b -> save());
        var locateAction = button(text("locate"), right - cell, y, cell, 20, b -> navigate());
        locateAction.setPrimary(true);
        locate = locateAction;
        setInitialFocus(filter);
        if (siteOptionsAccepted || restart && valid()) {
            siteOptionsAccepted = false;
            search();
        } else if (context == null && !invalidated) {
            resetSearch();
        } else if (!valid()) {
            invalidate();
        } else {
            refreshRows();
        }
    }

    private void selectMode(int tab) {
        if (tab == 3) { editSites(); return; }
        if (sites == null && mode == tab && valid() && chosen == null) return;
        boolean rebuild = sites != null;
        mode = tab;
        sites = null;
        chosen = null;
        query = "";
        if (rebuild) {
            cancel();
            context = null;
            invalidated = false;
            init();
        } else {
            filter.setValue("");
            resetSearch();
        }
    }

    private MapTargetState.Context capture() {
        if (!container.mapReady()) return null;
        var manager = container.workManager();
        var ctx = manager.worldgenContext();
        if (ctx == null || container.isUpdating()) return null;
        var storage = manager.previewStorage();
        long epoch = manager.epoch();
        long seed = ctx.seed();
        String dimension = ctx.dimension();
        String fingerprint = ctx.fingerprint();
        if (container.isUpdating() || manager.worldgenContext() != ctx || manager.epoch() != epoch
                || manager.previewStorage() != storage) return null;
        return new MapTargetState.Context(storage, epoch, seed, dimension, fingerprint);
    }

    private boolean valid() {
        return open && context != null && context.matches(capture());
    }

    private boolean typeAvailable(Type wanted) {
        for (Type type : readTypes()) {
            if (type.kind() == wanted.kind() && type.id() == wanted.id() && type.key().equals(wanted.key())) return true;
        }
        return false;
    }

    private void beginQuery() {
        pan.end();
        dragAnchor = Double.NaN;
        cancel();
        invalidated = false;
        context = capture();
        origin = container.previewDisplay().center().immutable();
        details.clear();
        colors.clear();
        places = List.of();
        selection.reset(context);
        pan.set(0, 0);
        feedback = null;
    }

    private void resetSearch() {
        beginQuery();
        chosen = null;
        sites = null;
        types = readTypes();
        status = text(context == null ? "unavailable" : "choose");
        if (mode == 2 && context != null) {
            var found = new ArrayList<MapTargetState.Place>();
            for (var waypoint : container.worldPreview().waypointStore()
                    .forSeedDimension(context.seed(), context.dimension())) {
                var place = new MapTargetState.Place(waypoint.name(), waypoint.id(), waypoint.x(),
                        waypoint.y(), waypoint.z(), true);
                colors.put(place, waypoint.color());
                found.add(place);
            }
            places = MapTargetState.sorted(found, origin.getX(), origin.getZ(), "");
            status = places.isEmpty() ? text("no_waypoints") : text("waypoint_scope", places.size());
        }
        refreshRows();
    }

    private List<Type> readTypes() {
        var data = container.previewData();
        if (data == null || mode == 2 || context == null) return List.of();
        var result = new ArrayList<Type>();
        if (mode == 0) {
            for (var entry : data.structId2StructData()) {
                if (entry == null || entry.tag() == null) continue;
                var display = container.structure4Id(entry.id());
                result.add(new Type(MapTargetQuery.Kind.STRUCTURE, (short) entry.id(),
                        display != null ? display.name() : entry.tag().toString(), entry.tag().toString()));
            }
        } else {
            for (var entry : data.biomeId2BiomeData()) {
                if (entry == null || entry.tag() == null) continue;
                var display = container.biome4Id(entry.id());
                result.add(new Type(MapTargetQuery.Kind.BIOME, (short) entry.id(),
                        display != null ? display.name() : entry.tag().toString(), entry.tag().toString()));
            }
        }
        result.sort(Comparator.comparing(Type::name).thenComparing(Type::key));
        return List.copyOf(result);
    }

    private boolean showingTypes() { return sites == null && mode != 2 && chosen == null; }

    private int count() { return showingTypes() ? visibleTypes.size() : visiblePlaces.size(); }
    private List<FinderRowButton> visiblePool() { return showingTypes() ? cards : rows; }
    private FinderViewport viewport() { return layout.viewport(showingTypes()); }
    private int firstIndex() { return viewport().firstIndex(pan.position()); }
    private double maxOffset() { return viewport().maxOffset(count()); }
    private boolean draggingThumb() { return !Double.isNaN(dragAnchor); }
    private boolean overflow() { return maxOffset() > 0; }

    private void clearRowFocus() {
        // Slots are reused as the viewport moves. Do not silently transfer focus to a new entry.
        if (getFocused() instanceof FinderRowButton) setFocused(null);
    }

    private void refreshRows() {
        if (filter == null || locate == null) return;
        pan.end();
        dragAnchor = Double.NaN;
        clearRowFocus();
        visibleTypes = showingTypes() ? types.stream()
                .filter(type -> MapTargetState.matches(query, type.name(), type.key())).toList() : List.of();
        // Both query paths and the waypoint snapshot are already ranked.
        visiblePlaces = showingTypes() ? List.of() : MapTargetState.filtered(places, query);
        selection.retain(visiblePlaces);
        boolean ready = valid();
        int tab = sites == null ? mode : 3;
        for (int i = 0; i < tabs.length; i++) tabs[i].setSelected(i == tab);
        columns = layout.columns(sites != null && (!sites.nearest() || sites.relief() > 0),
                sites != null && sites.water() > 0, sites != null && sites.village() > 0);
        typeButton.visible = chosen != null || sites != null;
        if (typeButton.visible) {
            Component name = sites != null ? site("edit") : Component.literal(chosen.name());
            typeButton.setMessage(fit(name, typeButton.getWidth() - 10));
            typeButton.setTooltip(Tooltip.create(sites != null ? criteriaLabel() : text("types").copy().append(" · ").append(name)));
        }
        radiusButton.visible = mode != 2;
        radiusButton.setMessage(Component.literal("±" + radius));
        radiusButton.setTooltip(Tooltip.create(text("radius", radius).copy().append("\n").append(text("range_help"))));
        refreshButton.active = !searching;
        refreshButton.setTooltip(Tooltip.create(text("refresh").copy().append("\n").append(status)));
        int left = layout.x() + (typeButton.visible ? typeButton.getWidth() + 4 : 0);
        int filterWidth = Math.min(200, (radiusButton.visible ? radiusButton : refreshButton).getX() - left - 4);
        filter.setOuterBounds(left, MapTargetLayout.TOOL_Y, filterWidth, 18);
        Component hint = text(showingTypes() ? "type_filter" : "filter");
        filter.setHint(fit(hint, filter.getWidth()));
        filter.setTooltip(Tooltip.create(hint));
        boolean actionable = ready && selection.current() != null;
        locate.visible = copy.visible = actionable;
        save.visible = actionable && mode != 2;
        locate.active = copy.active = actionable;
        save.active = actionable && selection.canSave();
        copy.setX((mode == 2 ? locate : save).getX() - copy.getWidth() - 4);
        pan.set(pan.position(), maxOffset());
        bindRows(ready);
    }

    private static int blocks(int squared) {
        return squared < 0 ? -1 : (int) Math.round(Math.sqrt(squared));
    }

    private void bindRows(boolean ready) {
        boundFirst = firstIndex();
        var pool = visiblePool();
        for (var hidden : showingTypes() ? rows : cards) {
            hidden.visible = hidden.active = false;
        }
        for (int i = 0; i < pool.size(); i++) {
            var button = pool.get(i);
            int index = boundFirst + i;
            button.visible = button.active = false;
            if (index >= count()) continue;
            button.setDataIndex(index);
            if (showingTypes()) {
                var type = visibleTypes.get(index);
                button.bind(mode, type.id(), 0, type.name(), type.key(), text("type_row", type.name(), type.key()),
                        null, columns, 0, -1, -1, -1, false);
            } else {
                var place = visiblePlaces.get(index);
                var hit = details.get(place);
                long distance = distance(place);
                var description = text("place_row", place.name(), place.x(), place.y(), place.z(), distance).copy();
                String metrics = hit == null ? "" : siteMetrics(hit);
                if (!metrics.isEmpty()) description.append("\n").append(metrics);
                if (hit != null) description.append("\n").append(site(hit.relief() < 0 ? "layer_y" : "height_y"));
                button.bind(hit != null ? 1 : mode, hit != null ? hit.biome() : chosen != null ? chosen.id() : (short) -1,
                        colors.getOrDefault(place, 0), place.name(), metrics, description, place, columns, distance,
                        hit == null ? -1 : hit.relief(), hit == null ? -1 : blocks(hit.waterSquared()),
                        hit == null ? -1 : blocks(hit.villageSquared()), place.equals(selection.current()));
            }
        }
        positionRows(ready);
    }

    /** Keep actual widget positions and hit rectangles aligned to the clipped viewport. */
    private void positionRows(boolean ready) {
        FinderViewport area = viewport();
        var pool = visiblePool();
        for (int i = 0; i < pool.size(); i++) {
            var button = pool.get(i);
            int y = area.slotY(i, pan.position());
            if (button.getY() != y) button.setY(y);
            button.visible = boundFirst + i < count() && area.intersects(y, button.getHeight());
            button.active = button.visible && ready;
            if (!button.visible && getFocused() == button) setFocused(null);
        }
    }

    private void updateViewport() {
        boolean ready = valid();
        if (firstIndex() != boundFirst) {
            clearRowFocus();
            bindRows(ready);
        } else {
            positionRows(ready);
        }
    }

    private void pick(int slot) {
        if (!valid()) { invalidate(); return; }
        int index = boundFirst + slot;
        if (index >= count()) return;
        if (showingTypes()) {
            chosen = visibleTypes.get(index);
            filter.setValue("");
            search();
        } else {
            selection.select(visiblePlaces.get(index));
            feedback = null;
            refreshRows();
        }
    }

    /** Only the live ticket owns the busy flag, even if its map has just gone away. */
    private void complete(long ticket, MapTargetState.Context stamp, Runnable publish) {
        switch (state.completion(ticket, open, stamp, capture())) {
            case IGNORE -> { }
            case INVALIDATE -> invalidate();
            case PUBLISH -> {
                pending = null;
                searching = false;
                publish.run();
                refreshRows();
            }
        }
    }

    private void search() {
        beginQuery();
        SiteCatalog catalog = sites != null && context != null ? new SiteCatalog(container) : null;
        SiteQuery.Criteria criteria = catalog == null ? null : catalog.resolve(sites);
        if (context == null || context.storage() == null || (sites != null ? criteria == null : chosen == null || !typeAvailable(chosen))) {
            status = text("unavailable");
            refreshRows();
            return;
        }
        var stamp = context;
        PreviewStorage storage = (PreviewStorage) stamp.storage();
        var center = origin;
        var type = chosen;
        int requestedRadius = radius;
        boolean fullColumn = container.worldPreview().cfg().buildFullVertChunk;
        long ticket = state.cancel();
        searching = true;
        status = text("searching");
        refreshRows();
        if (executor == null || executor.isShutdown()) {
            executor = Executors.newSingleThreadExecutor(task -> {
                Thread thread = new Thread(task, "world-preview-map-targets");
                thread.setDaemon(true);
                return thread;
            });
        }
        BooleanSupplier cancelled = () -> Thread.currentThread().isInterrupted() || !state.current(ticket)
                || container.workManager().epoch() != stamp.epoch()
                || container.workManager().previewStorage() != stamp.storage();
        pending = executor.submit(() -> {
            try {
                if (criteria != null) {
                    var result = SiteQuery.find(storage, center.getX(), center.getY(), center.getZ(),
                            requestedRadius, LIMIT, fullColumn, criteria, cancelled);
                    minecraft.execute(() -> complete(ticket, stamp, () -> publishSites(catalog, result)));
                    return;
                }
                var result = MapTargetQuery.find(storage, type.kind(), type.id(),
                        center.getX(), center.getY(), center.getZ(), requestedRadius, LIMIT, fullColumn, cancelled);
                var found = result.hits().stream().map(hit -> new MapTargetState.Place(type.name(), type.key(),
                        hit.x(), hit.y(), hit.z(), false)).toList();
                minecraft.execute(() -> complete(ticket, stamp, () -> {
                    places = MapTargetState.sorted(found, center.getX(), center.getZ(), "");
                    status = text("coverage", places.size(), result.sampledChunks(), result.totalChunks());
                    if (places.isEmpty()) status = text(result.sampledChunks() == 0 ? "unsampled"
                            : result.sampledChunks() < result.totalChunks() ? "empty_partial" : "empty");
                }));
            } catch (RuntimeException failure) {
                if (!state.current(ticket)) return;
                caeruleusTait.world.preview.WorldPreview.LOGGER.warn("Could not query preview samples", failure);
                minecraft.execute(() -> complete(ticket, stamp, () -> {
                    status = text("failed");
                }));
            }
        });
    }

    private String siteMetrics(SiteQuery.Hit hit) {
        List<String> parts = new ArrayList<>();
        if (hit.relief() >= 0) parts.add(site("delta", hit.relief()).getString());
        if (hit.waterSquared() >= 0) parts.add(site("to_water", Math.round(Math.sqrt(hit.waterSquared()))).getString());
        if (hit.villageSquared() >= 0) parts.add(site("to_village", Math.round(Math.sqrt(hit.villageSquared()))).getString());
        return String.join(" · ", parts);
    }

    private void publishSites(SiteCatalog catalog, SiteQuery.Result result) {
        var found = new ArrayList<MapTargetState.Place>();
        for (var hit : result.hits()) {
            var biome = catalog.biome(hit.biome());
            var place = new MapTargetState.Place(biome.name(), biome.key(), hit.x(), hit.y(), hit.z(), false);
            found.add(place);
            details.put(place, hit);
        }
        places = List.copyOf(found);
        if (result.noVillageMarkers()) status = site("no_villages");
        else if (result.noWaterSamples()) status = site("no_water");
        else if (result.sampled() == 0) status = text("unsampled");
        else if (found.isEmpty() && result.missingHeight() > 0) status = site("no_height", result.missingHeight());
        else if (found.isEmpty()) status = site("no_match");
        else status = site("coverage", found.size(), result.sampled(), result.total(), result.missingHeight());
    }

    private void scroll(double delta) {
        dragAnchor = Double.NaN;
        clearRowFocus();
        pan.set(pan.position() + delta, maxOffset());
        updateViewport();
    }

    private void invalidate() {
        cancel();
        invalidated = true;
        resumeSearch = siteOptionsAccepted = false;
        context = null;
        selection.reset(null);
        details.clear();
        colors.clear();
        places = List.of();
        types = List.of();
        feedback = null;
        status = text("changed");
        refreshRows();
    }

    @Override
    public void tick() {
        super.tick();
        if (feedback != null && --feedbackTicks <= 0) feedback = null;
        if (context != null && !valid()) invalidate();
    }

    private void navigate() {
        if (!valid()) { invalidate(); return; }
        var selected = selection.current();
        if (selected == null) return;
        container.navigateToTarget(selected.x(), selected.z());
        onClose();
    }

    private void copy() {
        if (!valid()) { invalidate(); return; }
        var selected = selection.current();
        if (selected == null) return;
        minecraft.keyboardHandler.setClipboard(selected.x() + " " + selected.y() + " " + selected.z());
        feedback = text("copied");
        feedbackTicks = 45;
    }

    private void save() {
        if (!valid()) { invalidate(); return; }
        if (!selection.canSave()) return;
        var selected = selection.current();
        var store = container.worldPreview().waypointStore();
        var duplicate = store.forSeedDimension(context.seed(), context.dimension()).stream()
                .filter(point -> point.x() == selected.x() && point.y() == selected.y() && point.z() == selected.z())
                .findFirst();
        if (duplicate.isPresent()) {
            feedback = text("saved_existing", duplicate.get().name());
            feedbackTicks = 45;
            selection.saved();
            refreshRows();
            return;
        }
        String name = sites == null ? selected.name() : site("waypoint", selected.name(), selected.x(), selected.z()).getString();
        container.addWaypoint(name, new BlockPos(selected.x(), selected.y(), selected.z()), WaypointStore.PALETTE[4]);
        selection.saved();
        feedback = text("saved");
        feedbackTicks = 45;
        refreshRows();
    }

    private void cancel() {
        searching = false;
        state.cancel();
        if (pending != null) { pending.cancel(true); pending = null; }
    }

    @Override
    public void removed() {
        pan.end();
        dragAnchor = Double.NaN;
        resumeSearch = searching;
        open = false;
        cancel();
        if (executor != null) executor.shutdownNow();
        super.removed();
    }

    @Override
    public void onClose() {
        pan.end();
        dragAnchor = Double.NaN;
        open = false;
        cancel();
        setFocused(null);
        if (minecraft != null) minecraft.setScreen(parent);
    }

    private boolean startScroll(double x, double y, int button) {
        boolean catalog = showingTypes();
        pan.end();
        dragAnchor = Double.NaN;
        if (!layout.inViewport(catalog, x, y) || !overflow() || !valid()) return false;
        if (button == com.mojang.blaze3d.platform.InputConstants.MOUSE_BUTTON_MIDDLE) {
            setFocused(null);
            return pan.begin(y, maxOffset(), System.nanoTime() / 1_000_000L);
        }
        if (button != com.mojang.blaze3d.platform.InputConstants.MOUSE_BUTTON_LEFT || x < layout.scrollbarX(catalog)) return false;
        FinderViewport area = viewport();
        dragAnchor = area.grabOffset(y, pan.position(), count());
        setFocused(null);
        dragScroll(y);
        return true;
    }

    private void dragScroll(double y) {
        pan.set(viewport().offsetAt(y - dragAnchor, count()), maxOffset());
        updateViewport();
    }

    private boolean releaseScroll(int button) {
        boolean middle = pan.active();
        boolean thumb = draggingThumb();
        // An unrelated release must not interrupt wheel easing.
        if (middle || thumb) pan.end();
        dragAnchor = Double.NaN;
        return middle && button == com.mojang.blaze3d.platform.InputConstants.MOUSE_BUTTON_MIDDLE
                || thumb && button == com.mojang.blaze3d.platform.InputConstants.MOUSE_BUTTON_LEFT;
    }

    private void tickPan(double mouseY) {
        if (!pan.moving() && !draggingThumb()) return;
        if (minecraft == null || !minecraft.isWindowActive() || !valid() || !overflow()) {
            pan.end(); dragAnchor = Double.NaN; return;
        }
        // MouseHandler routes drag events to the screen even outside the track.
        // Keep their fractional Y; the render pass only receives integer mouse coordinates.
        if (!draggingThumb()) {
            var window = minecraft.getWindow();
            double pointerY = window.getScreenHeight() > 0
                    ? minecraft.mouseHandler.ypos() * window.getGuiScaledHeight() / window.getScreenHeight() : mouseY;
            pan.advance(pointerY, System.nanoTime() / 1_000_000L, maxOffset());
            updateViewport();
        }
    }

    @Override
    public boolean mouseClicked(double mouseX, double mouseY, int button) {
        return startScroll(mouseX, mouseY, button) || super.mouseClicked(mouseX, mouseY, button);
    }

    @Override
    public boolean mouseDragged(double mouseX, double mouseY, int button, double dx, double dy) {
        if (pan.active() && button == com.mojang.blaze3d.platform.InputConstants.MOUSE_BUTTON_MIDDLE) return true;
        if (!draggingThumb() || button != com.mojang.blaze3d.platform.InputConstants.MOUSE_BUTTON_LEFT) return super.mouseDragged(mouseX, mouseY, button, dx, dy);
        dragScroll(mouseY);
        return true;
    }

    @Override
    public boolean mouseReleased(double mouseX, double mouseY, int button) {
        return releaseScroll(button) || super.mouseReleased(mouseX, mouseY, button);
    }

    @Override
    protected void setInitialFocus() {
        if (filter != null) setInitialFocus(filter);
    }

    @Override
    public boolean mouseScrolled(double mouseX, double mouseY, double horizontal, double vertical) {
        dragAnchor = Double.NaN;
        if (layout.inViewport(showingTypes(), mouseX, mouseY)) {
            clearRowFocus();
            pan.wheel(-vertical * viewport().pitch(), maxOffset(), System.nanoTime() / 1_000_000L);
            return true;
        }
        pan.end();
        return super.mouseScrolled(mouseX, mouseY, horizontal, vertical);
    }

    @Override
    public boolean keyPressed(int keyCode, int scanCode, int modifiers) {
        int key = keyCode;
        if (key == com.mojang.blaze3d.platform.InputConstants.KEY_PAGEUP
                || key == com.mojang.blaze3d.platform.InputConstants.KEY_PAGEDOWN) {
            scroll(key == com.mojang.blaze3d.platform.InputConstants.KEY_PAGEUP ? -viewport().height() : viewport().height());
            return true;
        }
        if (super.keyPressed(keyCode, scanCode, modifiers)) return true;
        var event = new caeruleusTait.world.preview.client.gui.input.KeyEvent(keyCode, scanCode, modifiers);
        if (minecraft != null && !filter.isFocused() && event.matches(minecraft.options.keyInventory)) {
            onClose();
            return true;
        }
        return false;
    }

    @Override
    public void renderBackground(GuiGraphics graphics, int mouseX, int mouseY, float partialTick) {}

    private Component criteriaLabel() {
        var parts = new ArrayList<String>();
        if (!sites.biomeKey().isEmpty()) parts.add(siteBiome);
        if (sites.relief() > 0) parts.add(site("relief", sites.relief()).getString());
        if (sites.water() > 0) parts.add(site("water", sites.water()).getString());
        if (sites.village() > 0) parts.add(site("village", sites.village()).getString());
        parts.add(site(sites.nearest() ? "nearest" : "flattest").getString());
        return Component.literal(String.join(" · ", parts));
    }

    private void column(GuiGraphics g, Component value, int right, int span) {
        if (right < 0) return;
        Component label = fit(value, span - 4);
        g.drawString(font, label, layout.x() + 2 + right - font.width(label), MapTargetLayout.HEADER_Y + 2, SettingsTheme.TEXT_DIM);
    }

    private void header(GuiGraphics g) {
        int x = layout.x(), y = MapTargetLayout.HEADER_Y;
        int w = layout.viewportWidth(showingTypes());
        g.fill(x + 1, y + 1, x + w - 1, MapTargetLayout.LIST_Y - 1, SettingsTheme.CONTENT_BG);
        if (showingTypes()) {
            g.drawString(font, text(mode == 0 ? "structures" : "biomes"), x + 7, y + 3, SettingsTheme.TEXT);
            return;
        }
        g.drawString(font, fit(text("name"), columns.nameEnd() - 27), x + 25, y + 2, SettingsTheme.TEXT_DIM);
        column(g, Component.literal("X"), columns.x(), 60);
        column(g, Component.literal("Z"), columns.z(), 60);
        column(g, Component.literal("ΔY"), columns.relief(), 36);
        column(g, text("water"), columns.water(), 44);
        column(g, text("village"), columns.village(), 48);
        column(g, text("distance"), columns.distance(), 56);
    }

    private void inspector(GuiGraphics g) {
        int x = layout.detailX(), y = MapTargetLayout.HEADER_Y, w = layout.detailWidth();
        int bottom = layout.listBottom();
        PanelRenderer.panelBackground(g, x, y, w, bottom - y + 2);
        var place = selection.current();
        Component title = place == null ? text("scope") : Component.literal(place.name());
        PanelRenderer.panelHeader(g, font, x, y, w, fit(title, w - 14), null);
        g.fill(x + 6, y + 17, x + w - 6, y + 18, SettingsTheme.PRIMARY_DARK);
        int line = y + 23;
        List<Component> lines = new ArrayList<>();
        if (place != null) {
            lines.add(text("detail_coords", place.x(), place.y(), place.z()));
            lines.add(text("detail_distance", distance(place)));
            var hit = details.get(place);
            if (hit != null && !siteMetrics(hit).isEmpty()) lines.add(Component.literal(siteMetrics(hit)));
        }
        if (sites != null) {
            lines.add(site(!sites.nearest() || sites.relief() > 0 ? "height_y" : "layer_y"));
            lines.add(criteriaLabel());
        } else {
            lines.add(text(mode == 2 ? "waypoint_note" : mode == 0 ? "structure_note" : "biome_note"));
        }
        if (mode != 2) {
            lines.add(text("origin", origin.getX(), origin.getY(), origin.getZ(), radius));
            lines.add(sites == null ? text("limit", LIMIT) : site("limit", LIMIT, site(sites.nearest() ? "nearest" : "flattest")));
            lines.add(text("sampled_only"));
        }
        for (Component value : lines) {
            for (var part : font.split(value, w - 16)) {
                if (line + font.lineHeight > bottom - 2) return;
                g.drawString(font, part, x + 8, line, SettingsTheme.TEXT_DIM);
                line += font.lineHeight + 2;
            }
            line += 5;
        }
    }

    private void summary(GuiGraphics g) {
        int x = layout.x(), w = layout.width(), y = layout.listBottom() + 4;
        if (showingTypes()) return;
        var selected = selection.current();
        g.fill(x, layout.listBottom() + 2, x + w, layout.actionY() - 2, SettingsTheme.SIDEBAR_BG);
        if (selected == null) {
            if (count() > 0) g.drawString(font, fit(text("select"), w - 12), x + 5, y, SettingsTheme.TEXT_DIM);
            return;
        }
        var coords = text("detail_coords", selected.x(), selected.y(), selected.z());
        Component note = feedback != null ? feedback : Component.literal(selected.name());
        g.drawString(font, fit(coords, w - 12), x + 5, y, SettingsTheme.TEXT);
        int remaining = w - font.width(coords) - 18;
        if (remaining > 14) {
            var right = fit(note, remaining);
            g.drawString(font, right, x + w - 5 - font.width(right), y, SettingsTheme.PRIMARY_LIGHT);
        }
        int free = copy.getX() - x - 10;
        if (feedback != null && free > 40) g.drawString(font, fit(Component.literal(selected.name()), free), x + 5, layout.actionY() + 6, SettingsTheme.TEXT_DIM);
    }

    @Override
    public void render(GuiGraphics graphics, int mouseX, int mouseY, float partialTick) {
        tickPan(mouseY);
        graphics.fill(0, 0, width, height, SettingsTheme.BACKGROUND);
        int x = layout.x(), w = layout.width();
        graphics.fill(x, 3, x + 2, 17, SettingsTheme.PRIMARY);
        graphics.drawString(font, title, x + 7, 6, SettingsTheme.TEXT);
        if (sites != null) {
            int start = x + font.width(title) + 18;
            graphics.drawString(font, fit(criteriaLabel(), x + w - start - 70), start, 6, SettingsTheme.PRIMARY_LIGHT);
        }
        boolean catalog = showingTypes();
        int top = MapTargetLayout.HEADER_Y, bottom = layout.viewportBottom(catalog);
        PanelRenderer.panelBackground(graphics, x, top, layout.viewportWidth(catalog), bottom - top + 1);
        int size = count();
        int firstVisible = -1, lastVisible = -1;
        for (int i = 0; i < visiblePool().size(); i++) {
            if (visiblePool().get(i).visible) {
                if (firstVisible < 0) firstVisible = boundFirst + i + 1;
                lastVisible = boundFirst + i + 1;
            }
        }
        String page = firstVisible < 0 ? "" : firstVisible + "–" + lastVisible + " / " + size;
        int pageWidth = font.width(page);
        if (size > 0) graphics.drawString(font, fit(status, w - pageWidth - 14), x + 3, MapTargetLayout.STATUS_Y, SettingsTheme.TEXT_DIM);
        graphics.drawString(font, Component.literal(page), x + w - pageWidth - 3, MapTargetLayout.STATUS_Y, SettingsTheme.PRIMARY_LIGHT);
        header(graphics);
        if (size == 0) {
            Component empty = !query.isBlank() && (catalog ? !types.isEmpty() : !places.isEmpty())
                    ? text("no_filter_matches") : status;
            PanelRenderer.emptyHint(graphics, font, x + 4, MapTargetLayout.LIST_Y,
                    layout.viewportWidth(catalog) - 12, bottom - MapTargetLayout.LIST_Y, empty);
        } else if (overflow()) {
            int sx = layout.scrollbarX(catalog), sy = (int) Math.round(viewport().thumbPosition(pan.position(), size));
            graphics.fill(sx + 2, MapTargetLayout.LIST_Y, sx + 8, bottom, SettingsTheme.SIDEBAR_BG);
            graphics.fill(sx + 2, sy, sx + 8, sy + viewport().thumbHeight(size),
                    draggingThumb() || pan.active() ? SettingsTheme.PRIMARY_LIGHT : SettingsTheme.PRIMARY_DARK);
        }
        if (catalog) {
            graphics.drawString(font, fit(text("browse_hint"), w - 8), x + 4, bottom + 5, SettingsTheme.TEXT_DIM);
        } else {
            if (layout.wide()) inspector(graphics);
            summary(graphics);
        }
        super.render(graphics, mouseX, mouseY, partialTick);
        // Only the rows are clipped, never the header, scrollbar, or action buttons.
        if (viewport().height() > 0) {
            graphics.enableScissor(x, MapTargetLayout.LIST_Y, layout.scrollbarX(catalog), bottom);
            try {
                boolean inside = layout.inViewport(catalog, mouseX, mouseY) && mouseX < layout.scrollbarX(catalog);
                for (var row : visiblePool()) {
                    if (row.visible) row.render(graphics, inside ? mouseX : -1, inside ? mouseY : -1, partialTick);
                }
            } finally { graphics.disableScissor(); }
        }
    }

    private Component fit(Component value, int maxWidth) {
        if (maxWidth <= 0) return Component.empty();
        if (font.width(value) <= maxWidth) return value;
        return Component.literal(font.plainSubstrByWidth(value.getString(), Math.max(0, maxWidth - font.width("…"))) + "…");
    }

    private long distance(MapTargetState.Place place) {
        return Math.round(Math.sqrt(place.distanceSquared(origin.getX(), origin.getZ())));
    }
}
