package caeruleusTait.world.preview.client.gui.screens;

import caeruleusTait.world.preview.backend.analysis.SeedSearchService;
import caeruleusTait.world.preview.client.gui.input.KeyEvent;
import caeruleusTait.world.preview.backend.analysis.SpawnAdvisor;
import caeruleusTait.world.preview.client.WorldPreviewComponents;
import caeruleusTait.world.preview.client.gui.ScoreColors;
import caeruleusTait.world.preview.client.gui.widgets.lists.BiomesList;
import caeruleusTait.world.preview.domain.waypoint.WaypointStore;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.chat.CommonComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.tags.TagKey;
import net.minecraft.world.level.biome.Biome;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Compares a selection of up to eight seeds by sampling the biome
 * composition around the origin or the map center (radius 512, step 16, y=64).
 * For every seed it reports the biome diversity, water share, most common
 * biome and a spawn score; seeds sampled without a worldgen context are
 * marked unavailable.
 *
 * <p>Sampling runs on a single-threaded daemon executor owned by this screen.
 * The worker publishes an immutable snapshot list per finished seed;
 * {@link #tick()} copies it into a render field on the main thread. The cancel
 * flag is checked at every grid row.</p>
 */
public final class SeedComparisonScreen extends Screen {

    /** Sampling square half-extent around the selected center, in blocks. */
    private static final int SAMPLE_RADIUS = 512;
    /** Sampling grid step, in blocks. */
    private static final int SAMPLE_STEP = 16;
    /** Sampling height, in blocks. */
    private static final int SAMPLE_Y = 64;
    private static final int MAX_SEEDS = ComparisonSeedSelection.MAX_SEEDS;

    private static final TagKey<Biome> IS_OCEAN = TagKey.create(Registries.BIOME, ResourceLocation.parse("minecraft:is_ocean"));
    private static final TagKey<Biome> IS_RIVER = TagKey.create(Registries.BIOME, ResourceLocation.parse("minecraft:is_river"));
    private static final TagKey<Biome> IS_DEEP_OCEAN = TagKey.create(Registries.BIOME, ResourceLocation.parse("minecraft:is_deep_ocean"));

    private final Screen parent;
    private final PreviewContainer container;
    /** Worldgen epoch captured at construction; comparison aborts when it changes. */
    private final long epochAtOpen;

    // The pool is not capped: later hits remain selectable even when the table is full.
    private final Map<String, String> candidates = new LinkedHashMap<>();
    private ComparisonSeedSelection selection;
    @Nullable private ComparisonSeedSelection draft;
    private List<SeedLine> seedLines = List.of();
    private final List<Button> rows = new ArrayList<>();
    private ComparisonLayout layout;
    private int page;
    private int selectedRow;
    private boolean useCurrentCenter;
    private boolean autoStarted;
    private volatile long runGeneration;
    private final int mapX;
    private final int mapZ;
    private final String dimension;
    private String input = "";
    private Button edit, centerButton, compareButton, applyButton, copyButton;
    private Button previous, next, add, clear;
    private EditBox seedInput;

    /**
     * Read-only biome classification map: identifier string → biome entry.
     * Built once in the constructor on the main thread, then only read from the
     * worker thread (safe: never mutated after construction).
     */
    private final Map<String, BiomesList.BiomeEntry> biomeByIdentifier;

    /** Single-threaded daemon worker; created lazily, shut down in {@link #onClose()}. */
    @Nullable private ExecutorService executor;
    /** Cancel flag, checked at every grid row and between seeds. */
    private final AtomicBoolean cancelled = new AtomicBoolean(false);
    /** True while a comparison task is executing. */
    private volatile boolean running = false;
    /** Immutable snapshot list published by the worker (one row per finished seed). */
    private volatile List<ComparisonRow> publishedResults = List.of();
    /** Render-side copy of {@link #publishedResults}, refreshed in {@link #tick()}. */
    private List<ComparisonRow> renderRows = List.of();

    /** One compared seed: its string and the stable table row color. */
    private record SeedLine(String seed, int color) {}

    /** Immutable per-seed result; {@code available == false} marks an unusable seed. */
    private record ComparisonRow(
            SeedLine seed,
            boolean available,
            long diversity,
            double waterPercent,
            String topBiome,
            double topBiomePercent,
            int spawnScore) {

        static ComparisonRow unavailable(SeedLine seed) {
            return new ComparisonRow(seed, false, 0, 0.0, "", 0.0, 0);
        }
    }

    public SeedComparisonScreen(Screen parent, PreviewContainer container) {
        this(parent, container, List.of());
    }

    /**
     * Opens the comparison with a preferred seed list (e.g. search hits carried
     * over as seed strings). Preferred seeds come first, then the current
     * seed, then saved seeds; duplicates collapse and the list is capped.
     */
    public SeedComparisonScreen(Screen parent, PreviewContainer container, List<String> preferredSeeds) {
        super(WorldPreviewComponents.COMPARISON_TITLE);
        this.parent = parent;
        this.container = container;
        this.epochAtOpen = container.workManager().epoch();

        var viewport = container.currentSearchViewport();
        mapX = viewport.center().getX();
        mapZ = viewport.center().getZ();
        dimension = viewport.dimension();
        if (preferredSeeds != null) {
            for (String seed : preferredSeeds) addCandidate(seed, "world_preview.search.view.results");
        }
        addCandidate(container.dataProvider().seed(), "world_preview.comparison.current");
        for (String seed : container.worldPreview().cfg().savedSeeds) {
            addCandidate(seed, "world_preview.search.view.saved");
        }
        // Preserve the old automatic selection. History is opt-in, including favorites.
        selection = new ComparisonSeedSelection(candidates.keySet());
        for (var entry : container.worldPreview().seedSearchHistory().byRecency()) {
            addCandidate(entry.seed, entry.favorite ? "world_preview.search.view.favorites" : "world_preview.search.view.history");
        }
        refreshSeedLines();

        // Classification map for water detection; identifiers not in the map count as land.
        Map<String, BiomesList.BiomeEntry> byIdentifier = new HashMap<>();
        for (BiomesList.BiomeEntry entry : container.allBiomes()) {
            byIdentifier.put(entry.entry().key().location().toString(), entry);
        }
        this.biomeByIdentifier = Map.copyOf(byIdentifier);
    }

    private void addCandidate(String seed, String source) {
        if (seed != null && !seed.isBlank()) candidates.putIfAbsent(seed, source);
    }

    private static Component label(String key, Object... args) {
        return Component.translatable("world_preview.comparison." + key, args);
    }

    private Button action(int column, int count, int y, Component text, Button.OnPress handler) {
        return addRenderableWidget(Button.builder(text, handler)
                .bounds(layout.buttonX(column, count), y, layout.buttonWidth(column, count), 20).build());
    }

    @Override
    protected void init() {
        clearWidgets();
        setFocused(null);
        rows.clear();
        layout = ComparisonLayout.of(width, height, draft != null);
        if (draft != null) {
            buildEditor();
            return;
        }
        edit = action(0, 3, 18, label("edit", selection.size(), MAX_SEEDS), b -> {
            if (running) return;
            draft = new ComparisonSeedSelection(selection.values());
            page = 0;
            input = "";
            rebuildWidgets();
        });
        centerButton = action(1, 3, 18, centerLabel(), b -> {
            if (running || stale()) return;
            useCurrentCenter = !useCurrentCenter;
            b.setMessage(centerLabel());
            startComparison();
        });
        compareButton = action(2, 3, 18, WorldPreviewComponents.COMPARISON_START, b -> {
            if (running) stopComparison();
            else startComparison();
        });
        copyButton = action(0, 3, layout.footer(), label("copy"), b -> {
            if (!seedLines.isEmpty()) minecraft.keyboardHandler.setClipboard(seedLines.get(selectedRow).seed());
        });
        applyButton = action(1, 3, layout.footer(), label("apply"), b -> applySelected());
        applyButton.setTooltip(Tooltip.create(label(container.seedIsEditable() ? "apply_hint" : "locked")));
        action(2, 3, layout.footer(), CommonComponents.GUI_BACK, b -> onClose());
        for (int i = 0; i < seedLines.size(); i++) rows.add(addRenderableWidget(new ResultButton(i)));
        refreshRowHints();
        updateControlState();
        if (!autoStarted && !seedLines.isEmpty()) {
            autoStarted = true;
            startComparison();
        }
    }

    private void buildEditor() {
        int inputWidth = layout.buttonX(2, 3) - layout.left() - 4;
        seedInput = addRenderableWidget(new EditBox(font, layout.left(), 18, inputWidth, 20, label("seed_input")));
        seedInput.setMaxLength(128);
        seedInput.setHint(label("seed_hint"));
        seedInput.setValue(input);
        seedInput.setResponder(value -> {
            input = value;
            updateAddButton();
        });
        add = action(2, 3, 18, label("add"), b -> {
            if (!draft.add(input)) return;
            addCandidate(input, "world_preview.comparison.manual");
            page = new ArrayList<>(candidates.keySet()).indexOf(input) / layout.rows();
            seedInput.setValue("");
            refreshCandidates();
        });
        previous = action(0, 3, 41, label("previous"), b -> { page--; refreshCandidates(); });
        clear = action(1, 3, 41, Component.translatable("world_preview.search.biome.clear"), b -> {
            draft = new ComparisonSeedSelection(List.of());
            refreshCandidates();
        });
        next = action(2, 3, 41, label("next"), b -> { page++; refreshCandidates(); });
        for (int i = 0; i < layout.rows(); i++) {
            final int slot = i;
            rows.add(addRenderableWidget(Button.builder(Component.empty(), b -> toggleCandidate(slot))
                    .bounds(layout.left(), layout.rowY(i), layout.width(), 20).build()));
        }
        action(0, 2, layout.footer(), CommonComponents.GUI_CANCEL, b -> finishEditing(false));
        action(1, 2, layout.footer(), CommonComponents.GUI_DONE, b -> finishEditing(true));
        refreshCandidates();
    }

    private void updateAddButton() {
        add.active = !draft.isFull() && !input.isBlank() && !draft.contains(input);
    }

    private void toggleCandidate(int slot) {
        List<String> shown = ComparisonSeedSelection.page(candidates.keySet(), page, layout.rows());
        if (slot >= shown.size()) return;
        String seed = shown.get(slot);
        if (!draft.remove(seed)) draft.add(seed);
        refreshCandidates();
    }

    private int pages() {
        return Math.max(1, (candidates.size() + layout.rows() - 1) / layout.rows());
    }

    private void refreshCandidates() {
        page = Math.max(0, Math.min(page, pages() - 1));
        previous.active = page > 0;
        next.active = page + 1 < pages();
        clear.active = draft.size() > 0;
        updateAddButton();
        List<String> shown = ComparisonSeedSelection.page(candidates.keySet(), page, layout.rows());
        for (int i = 0; i < rows.size(); i++) {
            Button row = rows.get(i);
            row.visible = i < shown.size();
            if (!row.visible) { row.active = false; continue; }
            String seed = shown.get(i);
            boolean chosen = draft.contains(seed);
            row.active = chosen || !draft.isFull();
            Component source = Component.translatable(candidates.get(seed));
            Component full = Component.literal((chosen ? "[x] " : "[ ] ") + seed + "  ·  ").append(source);
            row.setMessage(Component.literal(fit(full.getString(), layout.width() - 10)));
            row.setTooltip(Tooltip.create(full));
        }
    }

    private void finishEditing(boolean commit) {
        boolean changed = commit && !selection.values().equals(draft.values());
        if (changed) {
            selection = draft;
            selectedRow = 0;
            refreshSeedLines();
        }
        draft = null;
        input = "";
        rebuildWidgets();
        if (changed && !seedLines.isEmpty() && !running) startComparison();
    }

    private void refreshSeedLines() {
        List<SeedLine> lines = new ArrayList<>();
        for (String seed : selection.values()) {
            lines.add(new SeedLine(seed, WaypointStore.PALETTE[lines.size() % WaypointStore.PALETTE.length]));
        }
        seedLines = List.copyOf(lines);
        publishedResults = renderRows = List.of();
    }

    private boolean stale() {
        return container.workManager().epoch() != epochAtOpen;
    }

    private Component centerLabel() {
        return label(useCurrentCenter ? "center.current" : "center.origin");
    }

    private Component methodHint() {
        return label("method", dimension, useCurrentCenter ? mapX : 0, useCurrentCenter ? mapZ : 0,
                SAMPLE_RADIUS, SAMPLE_STEP, SAMPLE_Y);
    }

    private void applySelected() {
        if (seedLines.isEmpty() || !container.seedIsEditable() || stale()) return;
        stopComparison();
        container.setSeed(seedLines.get(selectedRow).seed());
        container.commitSeedEdit();
        onClose();
    }

    @Override
    public void tick() {
        super.tick();
        if (draft != null) return;
        List<ComparisonRow> results = publishedResults;
        if (stale()) {
            stopComparison();
            results = List.of();
        }
        if (renderRows != results) {
            renderRows = results;
            refreshRowHints();
        }
        updateControlState();
    }

    @Override
    public void removed() {
        stopComparison();
        if (executor != null) executor.shutdownNow();
        super.removed();
    }

    @Override
    public void onClose() {
        if (draft != null) {
            finishEditing(false);
            return;
        }
        stopComparison();
        if (minecraft != null) minecraft.setScreen(parent);
    }

    // ===== Comparison control =====

    private void startComparison() {
        if (running || seedLines.isEmpty() || stale() || draft != null) {
            return;
        }
        if (executor == null || executor.isShutdown()) {
            executor = Executors.newSingleThreadExecutor(r -> {
                Thread thread = new Thread(r, "world_preview-seed-comparison");
                thread.setDaemon(true);
                return thread;
            });
        }
        cancelled.set(false);
        long generation = ++runGeneration;
        publishedResults = List.of();
        renderRows = List.of();
        running = true;
        updateControlState();
        // Capture immutable inputs for the worker; the classification map is a
        // read-only final field safe to read from another thread.
        final List<SeedLine> lines = seedLines;
        @Nullable final SeedSearchService.SeedContextFactory factory = container.seedSearchFactory();
        int centerX = useCurrentCenter ? mapX : 0;
        int centerZ = useCurrentCenter ? mapZ : 0;
        refreshRowHints();
        executor.execute(() -> runComparison(lines, factory, generation, centerX, centerZ));
    }

    private void stopComparison() {
        cancelled.set(true);
    }

    private void updateControlState() {
        boolean hasSeeds = !seedLines.isEmpty();
        boolean ready = !running && !stale();
        edit.active = ready;
        centerButton.active = ready && hasSeeds;
        applyButton.active = ready && hasSeeds && container.seedIsEditable();
        copyButton.active = hasSeeds;
        compareButton.active = hasSeeds && !stale();
        compareButton.setMessage(running ? WorldPreviewComponents.COMPARISON_STOP : WorldPreviewComponents.COMPARISON_START);
    }

    // ===== Worker =====

    private void runComparison(List<SeedLine> lines, @Nullable SeedSearchService.SeedContextFactory factory, long generation, int centerX, int centerZ) {
        try {
            for (SeedLine line : lines) {
                if (cancelled.get() || stale()) {
                    return;
                }
                // Lineage guard: the comparison factory was captured for a
                // specific worldgen context; once the context is rebuilt
                // (seed/dimension/generator/compat change) its samplers are
                // stale and must not produce rows for the new world.
                if (container.workManager().epoch() != epochAtOpen) {
                    caeruleusTait.world.preview.WorldPreview.LOGGER.info(
                            "Seed comparison aborted: worldgen context changed since opening");
                    return;
                }
                ComparisonRow row = evaluateSeed(line, factory, centerX, centerZ);
                if (row == null) {
                    return; // cancelled mid-seed
                }
                if (cancelled.get() || generation != runGeneration || container.workManager().epoch() != epochAtOpen) return;
                // Publish an immutable snapshot after every seed (single worker thread).
                List<ComparisonRow> next = new ArrayList<>(publishedResults);
                next.add(row);
                publishedResults = List.copyOf(next);
            }
        } finally {
            if (generation == runGeneration) running = false;
        }
    }

    /**
     * Samples one seed around the selected center. Returns null when cancelled
     * mid-seed; returns an unavailable row for unusable seeds or sampling errors.
     */
    @Nullable
    private ComparisonRow evaluateSeed(SeedLine line, @Nullable SeedSearchService.SeedContextFactory factory, int centerX, int centerZ) {
        // Same parsing as the preview's own seed bar: text seeds hash to a
        // long, so they compare against the worldgen the preview showed.
        long seedLong = SeedSearchScreen.parseSeed(line.seed());
        if (factory == null) {
            return ComparisonRow.unavailable(line);
        }
        try (var sampler = factory.createSampler(seedLong)) {
            Map<ResourceLocation, Long> counts = new HashMap<>();
            long waterCount = 0;
            long total = 0;
            for (int dx = -SAMPLE_RADIUS; dx <= SAMPLE_RADIUS; dx += SAMPLE_STEP) {
                if (cancelled.get() || stale()) {
                    return null;
                }
                for (int dz = -SAMPLE_RADIUS; dz <= SAMPLE_RADIUS; dz += SAMPLE_STEP) {
                    ResourceLocation biomeId = sampler.biomeAt(centerX + dx, SAMPLE_Y, centerZ + dz);
                    if (biomeId != null) {
                        total++;
                        counts.merge(biomeId, 1L, Long::sum);
                        if (isWater(biomeId)) {
                            waterCount++;
                        }
                    }
                }
            }
            if (cancelled.get() || stale()) {
                return null;
            }

            if (total == 0) return ComparisonRow.unavailable(line);
            double waterPercent = waterCount * 100.0 / total;
            double waterShare = waterCount / (double) total;
            Map.Entry<ResourceLocation, Long> top = counts.entrySet().stream()
                    .max(Map.Entry.comparingByValue())
                    .orElse(null);
            String topName = "";
            double topPercent = 0.0;
            if (top != null) {
                BiomesList.BiomeEntry entry = biomeByIdentifier.get(top.getKey().toString());
                topName = entry != null ? entry.name() : top.getKey().toString();
                topPercent = top.getValue() * 100.0 / total;
            }
            // Terrain shape data is unknown at this level; score composition only.
            int spawnScore = SpawnAdvisor.evaluate(new SpawnAdvisor.SpawnInput(waterShare, 0.5, null, 0)).score();
            return new ComparisonRow(line, true, counts.size(), waterPercent, topName, topPercent, spawnScore);
        } catch (Exception e) {
            caeruleusTait.world.preview.WorldPreview.LOGGER.warn(
                    "Seed comparison failed for seed {}", line.seed(), e);
            return ComparisonRow.unavailable(line);
        }
    }

    /** Ocean, deep-ocean or river biomes count as water; unknown identifiers as land. */
    private boolean isWater(ResourceLocation biomeId) {
        BiomesList.BiomeEntry entry = biomeByIdentifier.get(biomeId.toString());
        if (entry == null) {
            return false;
        }
        return entry.entry().is(IS_OCEAN) || entry.entry().is(IS_RIVER) || entry.entry().is(IS_DEEP_OCEAN);
    }

    // Screen.render would otherwise blur the already drawn comparison table.
    @Override
    public void renderBackground(GuiGraphics graphics, int mouseX, int mouseY, float partialTick) {}

    private void refreshRowHints() {
        centerButton.setTooltip(Tooltip.create(methodHint()));
        for (int i = 0; i < rows.size(); i++) {
            var text = Component.literal(seedLines.get(i).seed());
            if (i < renderRows.size() && renderRows.get(i).available()) {
                ComparisonRow result = renderRows.get(i);
                text.append("\n" + result.topBiome() + "  " + percent(result.topBiomePercent()));
            }
            rows.get(i).setTooltip(Tooltip.create(text.append("\n").append(methodHint())));
        }
    }

    private static String percent(double value) {
        return String.format(Locale.ROOT, "%.1f%%", value);
    }

    private String fit(String text, int available) {
        if (font.width(text) <= available) return text;
        return font.plainSubstrByWidth(text, Math.max(0, available - font.width("…"))) + "…";
    }

    private void cell(GuiGraphics graphics, int column, int y, String value, int color) {
        int left = layout.columnX(column) + (column == 0 ? 11 : 1);
        graphics.drawString(font, fit(value, layout.columnX(column + 1) - left - 3), left, y, color);
    }

    /** Vanilla button input keeps keyboard focus, tooltips and mouse hit boxes in sync. */
    private final class ResultButton extends Button {
        private final int index;

        ResultButton(int slot) {
            super(layout.left(), layout.rowY(slot), layout.width(), layout.rowStep() - 1,
                    Component.literal(seedLines.get(slot).seed()), b -> selectedRow = slot, DEFAULT_NARRATION);
            index = slot;
        }

        @Override
        protected void renderWidget(GuiGraphics graphics, int mouseX, int mouseY, float partialTick) {
            int left = getX(), top = getY();
            int bg = index == selectedRow ? 0xFF29475F : isHoveredOrFocused() ? 0xFF303C48
                    : index % 2 == 0 ? 0xFF1F252E : 0xFF1A1F28;
            graphics.fill(left, top, left + getWidth(), top + getHeight(), bg);
            SeedLine line = seedLines.get(index);
            graphics.fill(left, top, left + (index == selectedRow ? 6 : 3), top + getHeight(), line.color());
            int y = top + (getHeight() - font.lineHeight) / 2;
            cell(graphics, 0, y, line.seed(), 0xFFFFFFFF);
            ComparisonRow result = index < renderRows.size() && !stale() ? renderRows.get(index) : null;
            if (result == null || !result.available()) {
                Component status = result == null ? label("pending") : WorldPreviewComponents.COMPARISON_UNAVAILABLE;
                graphics.drawString(font, status, layout.columnX(1) + 1, y, 0xFFB6BBC4);
                return;
            }
            cell(graphics, 1, y, Long.toString(result.diversity()), 0xFFE0E4E8);
            cell(graphics, 2, y, percent(result.waterPercent()), 0xFFE0E4E8);
            cell(graphics, 3, y, result.topBiome() + " " + percent(result.topBiomePercent()), 0xFFE0E4E8);
            cell(graphics, 4, y, Integer.toString(result.spawnScore()), ScoreColors.scoreColor(result.spawnScore()));
        }
    }

    @Override
    public void render(GuiGraphics graphics, int mouseX, int mouseY, float partialTick) {
        graphics.fill(0, 0, width, height, 0xFF101018);
        String caption;
        if (stale()) caption = label("context_changed").getString();
        else if (draft != null) {
            caption = label("selection", draft.size(), MAX_SEEDS).getString() + "    ·    " + (page + 1) + "/" + pages();
        } else {
            caption = title.getString() + "   " + renderRows.size() + "/" + seedLines.size()
                    + "    ·    ±" + SAMPLE_RADIUS + "   Y=" + SAMPLE_Y + "    " + dimension;
        }
        graphics.drawCenteredString(font, fit(caption, layout.width()), width / 2, 5, stale() ? 0xFFFF9988 : 0xFFFFFFFF);
        if (draft == null) {
            int header = layout.rowTop() - 13;
            cell(graphics, 0, header, label("seed_input").getString(), 0xFFCCDDDD);
            cell(graphics, 1, header, WorldPreviewComponents.COMPARISON_COL_DIVERSITY.getString(), 0xFFCCDDDD);
            cell(graphics, 2, header, WorldPreviewComponents.COMPARISON_COL_WATER.getString(), 0xFFCCDDDD);
            cell(graphics, 3, header, WorldPreviewComponents.COMPARISON_COL_TOP.getString(), 0xFFCCDDDD);
            cell(graphics, 4, header, label("estimate").getString(), 0xFFCCDDDD);
            if (seedLines.isEmpty()) graphics.drawCenteredString(font, label("empty"), width / 2, layout.rowY(1), 0xFFCCCCCC);
        }
        super.render(graphics, mouseX, mouseY, partialTick);
    }

    @Override
    public boolean keyPressed(int keyCode, int scanCode, int modifiers) {
        final KeyEvent event = new KeyEvent(keyCode, scanCode, modifiers);
        if (super.keyPressed(keyCode, scanCode, modifiers)) {
            return true;
        }
        if (draft != null && seedInput.isFocused()) return false;
        if (minecraft != null && event.matches(minecraft.options.keyInventory)) {
            onClose();
            return true;
        }
        return false;
    }
}
