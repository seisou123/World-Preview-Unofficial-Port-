package caeruleusTait.world.preview.client.gui.widgets;

import caeruleusTait.world.preview.WorldPreviewConfig;
import caeruleusTait.world.preview.backend.WorkManager;
import caeruleusTait.world.preview.backend.storage.PreviewSection;
import caeruleusTait.world.preview.backend.storage.PreviewStorage;
import caeruleusTait.world.preview.client.gui.PreviewDisplayDataProvider;
import caeruleusTait.world.preview.client.gui.widgets.lists.BiomesList;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.core.BlockPos;
import net.minecraft.core.QuartPos;
import net.minecraft.network.chat.Component;
import net.minecraft.util.FormattedCharSequence;
import net.minecraft.world.level.levelgen.NoiseRouterData;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;

/**
 * Hover-query and tooltip subsystem of {@link PreviewDisplay}.
 *
 * <p>Owns the spatial structure-hover grid (populated by the renderer while
 * drawing structure icons) and the mouse/center-keyed hover caches. Hover
 * world coordinates depend on both the cursor position and the map center
 * (including in-progress drag offsets), so the cache key covers both.
 */
class HoverInspector {

    /** Data for the currently hovered map position. */
    record HoverInfo(
            int blockX,
            int blockY,
            int blockZ,
            BiomesList.BiomeEntry entry,
            short height,
            double temperature,
            double humidity,
            double continentalness,
            double erosion,
            double depth,
            double weirdness,
            double pv
    ) {}

    record StructHoverHelperEntry(BoundingBox boundingBox, PreviewSection.PreviewStruct structure) {}

    private record StructHoverHelperCell(List<StructHoverHelperEntry> entries) {}

    private final PreviewDisplay host;

    private StructHoverHelperCell[] hoverGrid;
    /**
     * Every structure icon registered during the last heavy render, in draw
     * order. The hover grid serves hit-testing under the cursor; this list
     * serves "locate the structure in view", which must not depend on where
     * the mouse happens to be.
     */
    private final List<StructHoverHelperEntry> frameStructures = new ArrayList<>();
    private static final int HOVER_GRID_CELL_SIZE = 64;
    private int hoverGridWidth;
    private int hoverGridHeight;

    // --- Mouse / map-center cache for tooltip skip ---
    private double lastMouseX = -1;
    private double lastMouseZ = -1;
    private int lastHoverCenterX = Integer.MIN_VALUE;
    private int lastHoverCenterY = Integer.MIN_VALUE;
    private int lastHoverCenterZ = Integer.MIN_VALUE;
    private HoverInfo cachedHoverInfo = null;
    private List<StructHoverHelperEntry> cachedStructInfos = null;
    private final short[] hoverBatchBuffer = new short[8];

    // (C4) Level-2 tooltip cache: identity of everything that determines the
    // rendered tooltip panel.  kind 1 = biome hover, kind 2 = structure hover
    // (coords/name come from the first hovered structure).  The raw name is
    // stored pre-formatting, so a name edit changes the key; language and
    // showControls are part of the key so translation/controls switches
    // rebuild automatically; textWidth is the panel wrap width so a widget
    // resize (different GUI scale / panel size) also rebuilds.
    private record TooltipKey(int kind, int x, int y, int z, int height,
                              String name, boolean showControls, boolean hoverNoise,
                              String language, int textWidth) {}

    // Fully resolved tooltip: built text plus its final panel layout
    // (newline split + font wrapping + panel sizing).  The cursor
    // positioning is per-frame and lives in renderHoverPanel.
    private record ResolvedTooltip(String text, List<FormattedCharSequence> lines,
                                   int panelWidth, int panelHeight) {}

    private TooltipKey lastTooltipKey = null;
    private ResolvedTooltip cachedTooltip = null;

    HoverInspector(PreviewDisplay host) {
        this.host = host;
    }

    /** (Re-)creates the spatial grid; called whenever the texture is resized. */
    void resizeGrid(int texWidth, int texHeight) {
        hoverGridWidth = (texWidth / HOVER_GRID_CELL_SIZE) + 1;
        hoverGridHeight = (texHeight / HOVER_GRID_CELL_SIZE) + 1;
        hoverGrid = new StructHoverHelperCell[hoverGridWidth * hoverGridHeight];
        for (int i = 0; i < hoverGrid.length; ++i) {
            hoverGrid[i] = new StructHoverHelperCell(new ArrayList<>());
        }
    }

    /** Clears per-cell entries; called when the renderer rebuilds the frame. */
    void clearGridEntries() {
        // Called from reloadData as well as the render loop, and the grid does
        // not exist until the first texture resize.
        if (hoverGrid != null) {
            for (int i = 0; i < hoverGrid.length; i++) {
                hoverGrid[i].entries.clear();
            }
        }
        frameStructures.clear();
    }

    /** Registers a rendered structure icon for hover hit tests (texture-pixel space). */
    void putStructEntry(int texX, int texZ, int texWidthIcon, int texHeightIcon,
                        PreviewSection.PreviewStruct structure) {
        int cellX = Math.max(0, Math.min(hoverGridWidth - 1, texX / HOVER_GRID_CELL_SIZE));
        int cellZ = Math.max(0, Math.min(hoverGridHeight - 1, texZ / HOVER_GRID_CELL_SIZE));
        final StructHoverHelperEntry entry = new StructHoverHelperEntry(
                new BoundingBox(texX, 0, texZ, texX + texWidthIcon, 0, texZ + texHeightIcon),
                structure
        );
        hoverGrid[(cellX * hoverGridHeight) + cellZ].entries.add(entry);
        frameStructures.add(entry);
    }

    /**
     * Registers an item-icon structure, which is drawn at a fixed 16 GUI pixels
     * rather than at the icon's texture size. The hit box has to match what the
     * player sees, so it arrives in GUI pixels and is converted into the
     * texture-pixel space the hover query works in.
     */
    void putStructEntryGui(int guiX, int guiZ, int guiSize, PreviewSection.PreviewStruct structure) {
        final int guiScale = Math.max(1, (int) host.minecraft().getWindow().getGuiScale());
        putStructEntry((guiX - host.getX()) * guiScale, (guiZ - host.getY()) * guiScale,
                guiSize * guiScale, guiSize * guiScale, structure);
    }

    /** Drops the Level-1 hover query cache so the next frame re-queries storage. */
    void invalidateQueryCache() {
        lastMouseX = -1;
        lastMouseZ = -1;
        lastHoverCenterX = Integer.MIN_VALUE;
        lastHoverCenterY = Integer.MIN_VALUE;
        lastHoverCenterZ = Integer.MIN_VALUE;
        cachedHoverInfo = null;
        cachedStructInfos = null;
    }

    /**
     * Drops both cache levels: the hover query cache and the resolved tooltip
     * (Level-2).  Use when the data feeding the tooltip itself changed (e.g.
     * the structure hover grid was rebuilt), not merely when cached query
     * results may be stale.
     */
    void invalidateAll() {
        invalidateQueryCache();
        lastTooltipKey = null;
        cachedTooltip = null;
    }

    /**
     * Nearest rendered structure of the given type to {@code from}, based on
     * every structure icon drawn during the last heavy render frame. Returns
     * null when no matching structure was rendered (nothing in view, or the
     * type is hidden).
     *
     * <p>Deliberately reads the per-frame draw list rather than
     * {@link #cachedStructInfos}: that cache only holds the icons under the
     * cursor, so "locate this structure" failed whenever the mouse was not
     * already resting on one.
     */
    @Nullable
    BlockPos nearestStructureCenter(short structureId, BlockPos from) {
        final List<StructHoverHelperEntry> infos = frameStructures;
        if (infos.isEmpty()) {
            return null;
        }
        BlockPos best = null;
        double bestDistSq = Double.MAX_VALUE;
        for (StructHoverHelperEntry entry : infos) {
            if (entry.structure().structureId() != structureId) {
                continue;
            }
            BlockPos center = entry.structure().center();
            long dx = (long) center.getX() - from.getX();
            long dz = (long) center.getZ() - from.getZ();
            double distSq = (double) dx * dx + (double) dz * dz;
            if (distSq < bestDistSq) {
                bestDistSq = distSq;
                best = center;
            }
        }
        return best;
    }

    /**
     * Hover queries must work while the user is dragging. AbstractWidget's
     * {@code isHovered} can flicker false during mouse-drag frames, which made
     * the biome/coords data bar vanish every other frame (whole-bar blink).
     */
    private boolean shouldShowHoverData(double mouseX, double mouseY) {
        return host.workManager().previewStorage() != null
                && (host.isClicked() || host.isHoveredFlag() || host.widgetIsMouseOver(mouseX, mouseY));
    }

    HoverInfo hoveredBiome(double mouseX, double mouseY) {
        if (!shouldShowHoverData(mouseX, mouseY)) {
            return null;
        }
        return queryHover(mouseX, mouseY);
    }

    /**
     * Ungated hover query for overlays that already hold valid map positions
     * (the measure tool's Δh): answers even when the cursor is elsewhere, so
     * an active measurement never loses its height readout.
     */
    @Nullable HoverInfo heightProbeAt(BlockPos pos) {
        final PreviewStorage storage = host.workManager().previewStorage();
        if (storage == null) {
            return null;
        }
        final short height = storage.getRawData4(
                QuartPos.fromBlock(pos.getX()), 0, QuartPos.fromBlock(pos.getZ()), PreviewStorage.FLAG_HEIGHT);
        return new HoverInfo(pos.getX(), host.center().getY(), pos.getZ(), null, height,
                Double.NaN, Double.NaN, Double.NaN, Double.NaN, Double.NaN, Double.NaN, Double.NaN);
    }

    private HoverInfo queryHover(double mouseX, double mouseY) {
        final Minecraft minecraft = host.minecraft();
        int guiScale = (int) minecraft.getWindow().getGuiScale();
        final double scaleBlockPos = host.scaleBlockPos();
        final int texWidth = host.getTexWidth();
        final int texHeight = host.getTexHeight();

        final BlockPos center = host.center();
        final int xMin = center.getX() - (int) (texWidth * scaleBlockPos / 2.0) - 1;
        final int zMin = center.getZ() - (int) (texHeight * scaleBlockPos / 2.0) - 1;

        final int xPos = (int) ((mouseX - host.getX()) * guiScale * scaleBlockPos);
        final int zPos = (int) ((mouseY - host.getY()) * guiScale * scaleBlockPos);

        int quartX = QuartPos.fromBlock(xMin + xPos);
        int quartY = QuartPos.fromBlock(center.getY());
        int quartZ = QuartPos.fromBlock(zMin + zPos);

        // Query the active hover channels under their storage layer lock(s).
        final PreviewStorage storage = host.workManager().previewStorage();
        if (storage == null) {
            return null;
        }
        final short[] batch = storage.getBatchRawData4(
                quartX, quartY, quartZ, host.config().storeNoiseSamples && host.config().hoverNoiseValues,
                hoverBatchBuffer);
        final short biome = batch[0];
        final short height = batch[1];
        final short temperature = batch[2];
        final short humidity = batch[3];
        final short continentalness = batch[4];
        final short erosion = batch[5];
        final short depth = batch[6];
        final short weirdness = batch[7];

        if (biome < 0) {
            return new HoverInfo(
                    xMin + xPos, center.getY(), zMin + zPos, null, height,
                    Double.NaN, Double.NaN, Double.NaN, Double.NaN, Double.NaN, Double.NaN, Double.NaN
            );
        }

        // Guard against invalid biome IDs that exceed the biome map range.
        // This can happen when storage contains stale data from a different
        // world context (e.g. after a candidate-seed analysis session).
        final var biomeEntry = biome < host.dataProvider().previewData().biomeId2BiomeData().length
                ? host.dataProvider().biome4Id(biome) : null;

        if (temperature == Short.MIN_VALUE && humidity == Short.MIN_VALUE && continentalness == Short.MIN_VALUE && erosion == Short.MIN_VALUE && depth == Short.MIN_VALUE && weirdness == Short.MIN_VALUE) {
            return new HoverInfo(
                    xMin + xPos, center.getY(), zMin + zPos, biomeEntry, height,
                    Double.NaN,
                    Double.NaN,
                    Double.NaN,
                    Double.NaN,
                    Double.NaN,
                    Double.NaN,
                    Double.NaN
            );
        } else {
            return new HoverInfo(
                    xMin + xPos, center.getY(), zMin + zPos, biomeEntry, height,
                    temperature / 1.0 / Short.MAX_VALUE,
                    humidity / 1.0 / Short.MAX_VALUE,
                    continentalness / 0.5 / Short.MAX_VALUE,
                    erosion / 1.0 / Short.MAX_VALUE,
                    depth / 0.5 / Short.MAX_VALUE,
                    weirdness / 0.75 / Short.MAX_VALUE,
                    NoiseRouterData.peaksAndValleys(Math.min(1.0f, Math.max(-1.0f, weirdness / 0.75f / Short.MAX_VALUE)))
            );
        }
    }

    private List<StructHoverHelperEntry> hoveredStructures(double mouseX, double mouseY) {
        if (!shouldShowHoverData(mouseX, mouseY)) {
            return List.of();
        }

        int guiScale = (int) host.minecraft().getWindow().getGuiScale();
        final int xTexPos = (int) (mouseX - host.getX()) * guiScale;
        final int zTexPos = (int) (mouseY - host.getY()) * guiScale;

        final int xGridPos = xTexPos / HOVER_GRID_CELL_SIZE;
        final int zGridPos = zTexPos / HOVER_GRID_CELL_SIZE;

        final List<StructHoverHelperEntry> res = new ArrayList<>();
        for (int x = xGridPos - 1; x <= xGridPos + 1; ++x) {
            for (int z = zGridPos - 1; z <= zGridPos + 1; ++z) {
                if (x < 0 || x >= hoverGridWidth || z < 0 || z >= hoverGridHeight) {
                    continue;
                }
                StructHoverHelperCell cell = hoverGrid[(x * hoverGridHeight) + z];
                for (var entry : cell.entries) {
                    if (entry.boundingBox().isInside(xTexPos, 0, zTexPos)) {
                        res.add(entry);
                    }
                }
            }
        }
        return res;
    }

    private static String nameFormatter(String s) {
        int idx = s.indexOf(':');
        if (idx < 0) {
            return "§e" + s + "§r";
        }
        return String.format("§5§o%s§r§5:%s§r", s.substring(0, idx), s.substring(idx + 1));
    }

    /**
     * Split a Component into multiple Components by newline characters.
     * <p>
     * MC 1.21.11+/26.x's {@code setTooltipForNextFrame(Font, Component, int, int)}
     * calls {@code Component.getVisualOrderText()} which flattens the entire
     * component into a single {@code FormattedCharSequence}.  Newline
     * characters in that path are rendered as literal "LF" glyphs instead
     * of line breaks.
     * <p>
     * {@code setComponentTooltipForNextFrame(Font, List<Component>, int, int)}
     * renders each list element on its own line, so we resolve the component
     * to its string form, split on \n, and wrap each piece back into a
     * Component literal.
     */
    private static List<Component> splitComponentByNewline(Component component) {
        String text = component.getString();
        String[] parts = text.split("\n", -1);
        List<Component> result = new ArrayList<>(parts.length);
        for (String part : parts) {
            if (part.isEmpty()) {
                result.add(Component.empty());
            } else {
                result.add(Component.literal(part));
            }
        }
        return result;
    }

    void updateTooltip(GuiGraphicsExtractor guiGraphicsExtractor, double mouseX, double mouseY) {
        // Cache hover info — re-query when the mouse moves OR the map center
        // changes (including in-progress drag offsets via center()). Hover
        // world coordinates depend on both; mouse-only cache caused stale or
        // blinking tooltips while panning with a still cursor.
        final BlockPos hoverCenter = host.center();
        if (mouseX != lastMouseX
                || mouseY != lastMouseZ
                || hoverCenter.getX() != lastHoverCenterX
                || hoverCenter.getY() != lastHoverCenterY
                || hoverCenter.getZ() != lastHoverCenterZ) {
            lastMouseX = mouseX;
            lastMouseZ = mouseY;
            lastHoverCenterX = hoverCenter.getX();
            lastHoverCenterY = hoverCenter.getY();
            lastHoverCenterZ = hoverCenter.getZ();
            cachedHoverInfo = hoveredBiome(mouseX, mouseY);
            cachedStructInfos = hoveredStructures(mouseX, mouseY);
        }

        final HoverInfo hoverInfo = cachedHoverInfo;
        final List<StructHoverHelperEntry> structuresInfos = cachedStructInfos != null ? cachedStructInfos : List.of();
        if (hoverInfo == null && structuresInfos.isEmpty()) {
            return;
        }

        // (C4) Level-2 cache: build the tooltip identity key and reuse the
        // fully resolved tooltip (text + wrapping + panel size) while it is
        // unchanged.  Component.translatable resolution, String.format,
        // nameFormatter and the font split used to run every frame; now they
        // only run on a key miss.  Cursor positioning / flipping / clamping
        // in renderHoverPanel still runs every frame.
        final WorldPreviewConfig config = host.config();
        final TooltipKey key = buildTooltipKey(structuresInfos, hoverInfo, config);
        final ResolvedTooltip resolved;
        if (key.equals(lastTooltipKey) && cachedTooltip != null) {
            resolved = cachedTooltip;
        } else {
            resolved = layoutTooltip(buildTooltipText(structuresInfos, hoverInfo, config));
            lastTooltipKey = key;
            cachedTooltip = resolved;
        }

        // Draw the hover data bar ourselves. Minecraft's tooltip renderer uses
        // the full screen as its layout surface, so a widget scissor does not
        // reliably keep it inside this map. A local panel gives us hard bounds.
        renderHoverPanel(guiGraphicsExtractor, resolved, mouseX, mouseY);
    }

    /**
     * Builds the Level-2 tooltip cache key from the current hover state.
     * Everything that can change the rendered tooltip is part of the key
     * (including the opt-in noise values); hover list entries beyond the
     * first structure do not affect the text.
     */
    private TooltipKey buildTooltipKey(List<StructHoverHelperEntry> structuresInfos,
                                       HoverInfo hoverInfo,
                                       WorldPreviewConfig config) {
        final int kind;
        final int x;
        final int y;
        final int z;
        final int height;
        final String name;
        if (!structuresInfos.isEmpty()) {
            final var structure = structuresInfos.get(0).structure();
            kind = 2;
            x = structure.center().getX();
            y = structure.center().getY();
            z = structure.center().getZ();
            height = 0;
            final var structEntry = host.dataProvider().structure4Id(structure.structureId());
            name = structEntry == null ? null : structEntry.name();
        } else {
            kind = 1;
            x = hoverInfo.blockX;
            y = hoverInfo.blockY;
            z = hoverInfo.blockZ;
            height = hoverInfo.height;
            name = hoverInfo.entry == null ? null : hoverInfo.entry.name();
        }
        return new TooltipKey(kind, x, y, z, height, name, config.showControls, config.hoverNoiseValues,
                host.minecraft().getLanguageManager().getSelected(), layoutTextWidth());
    }

    /** Builds the tooltip component (translatable + formatted) for the current hover state. */
    private Component buildTooltipText(List<StructHoverHelperEntry> structuresInfos,
                                       HoverInfo hoverInfo,
                                       WorldPreviewConfig config) {
        String blockPosTemplate = "§3X=§b%d§r §3Y=§b%d§r §3Z=§b%d§r";
        Component tooltipComponent;

        if (!structuresInfos.isEmpty()) {
            var structure = structuresInfos.get(0).structure();
            var structEntry = host.dataProvider().structure4Id(structure.structureId());
            String structName = structEntry == null
                    ? "<N/A>"
                    : caeruleusTait.world.preview.client.gui.StructureNames
                            .displayString(structEntry.structureId(), structEntry.name());
            final String centerText = blockPosTemplate.formatted(
                    structure.center().getX(), structure.center().getY(), structure.center().getZ());
            if (config.showControls) {
                tooltipComponent = Component.translatable(
                        "world_preview.preview-display.struct.tooltip.controls",
                        structName,
                        centerText
                );
            } else {
                tooltipComponent = Component.translatable(
                        "world_preview.preview-display.struct.tooltip",
                        structName,
                        centerText
                );
            }
            // The real bounding box has been stored per structure all along
            // (and is already in old cache files); show its footprint.
            final BoundingBox bb = structure.boundingBox();
            if (bb != null) {
                tooltipComponent = tooltipComponent.copy().append(Component.translatable(
                        "world_preview.preview-display.struct.size",
                        bb.maxX() - bb.minX() + 1,
                        bb.maxY() - bb.minY() + 1,
                        bb.maxZ() - bb.minZ() + 1
                ));
            }
        } else {
            // Hover panel: biome + coords + height; the seven noise values are
            // already computed for every hover and shown behind an opt-in.
            // When controls are enabled, only the zoom hint is appended via lang.
            String height = hoverInfo.height > Short.MIN_VALUE ? String.format("§b%d§r", hoverInfo.height) : "§7<N/A>§r";

            if (config.showControls) {
                tooltipComponent = Component.translatable(
                        "world_preview.preview-display.tooltip.controls",
                        nameFormatter(hoverInfo.entry == null ? "<N/A>" : hoverInfo.entry.name()),
                        blockPosTemplate.formatted(hoverInfo.blockX, hoverInfo.blockY, hoverInfo.blockZ),
                        height
                );
            } else {
                tooltipComponent = Component.translatable(
                        "world_preview.preview-display.tooltip",
                        nameFormatter(hoverInfo.entry == null ? "<N/A>" : hoverInfo.entry.name()),
                        blockPosTemplate.formatted(hoverInfo.blockX, hoverInfo.blockY, hoverInfo.blockZ),
                        height
                );
            }
        }
        if (config.hoverNoiseValues && hoverInfo != null) {
            ((net.minecraft.network.chat.MutableComponent) tooltipComponent).append(Component.translatable(
                    "world_preview.preview-display.tooltip.noise",
                    noise(hoverInfo.temperature), noise(hoverInfo.humidity), noise(hoverInfo.continentalness),
                    noise(hoverInfo.erosion), noise(hoverInfo.depth), noise(hoverInfo.weirdness), noise(hoverInfo.pv)));
        }
        return tooltipComponent;
    }

    private static String noise(double value) {
        return Double.isNaN(value) ? "§7<N/A>§r" : String.format("%.2f", value);
    }

    /**
     * Wrap width (font pixels) used by the hover panel layout.  Part of the
     * tooltip cache key, so a panel/geometry change forces a re-layout.
     */
    private int layoutTextWidth() {
        final float textScale = 0.8F;
        final int panelPadding = 6;
        final int mapLeft = host.getX() + 4;
        final int mapRight = host.getX() + host.widgetWidth() - 4;
        final int availableWidth = Math.max(1, mapRight - mapLeft - panelPadding * 2);
        return Math.max(1, (int) (availableWidth / textScale));
    }

    /**
     * Resolves a tooltip component into its final panel layout: newline
     * split, font wrapping and panel sizing.  Cached with the tooltip key;
     * only runs on a Level-2 miss.
     */
    private ResolvedTooltip layoutTooltip(Component tooltipComponent) {
        final Minecraft minecraft = host.minecraft();
        final float textScale = 0.8F;
        final int panelPadding = 6;
        final int mapLeft = host.getX() + 4;
        final int mapTop = host.getY() + 4;
        final int mapRight = host.getX() + host.widgetWidth() - 4;
        final int mapBottom = host.getY() + host.widgetHeight() - 4;
        final int textWidth = layoutTextWidth();

        List<FormattedCharSequence> lines = new ArrayList<>();
        for (Component line : splitComponentByNewline(tooltipComponent)) {
            List<FormattedCharSequence> wrapped = minecraft.font.split(line, textWidth);
            if (wrapped.isEmpty()) {
                lines.add(FormattedCharSequence.EMPTY);
            } else {
                lines.addAll(wrapped);
            }
        }

        int textWidthMax = 0;
        for (FormattedCharSequence line : lines) {
            textWidthMax = Math.max(textWidthMax, minecraft.font.width(line));
        }
        int panelWidth = Math.min((int) Math.ceil(textWidthMax * textScale) + panelPadding * 2,
                mapRight - mapLeft);
        final int lineHeight = Math.max(1, (int) Math.ceil(minecraft.font.lineHeight * textScale));
        int panelHeight = Math.min(lines.size() * lineHeight + panelPadding * 2, mapBottom - mapTop);

        return new ResolvedTooltip(tooltipComponent.getString(), lines, panelWidth, panelHeight);
    }

    private void renderHoverPanel(GuiGraphicsExtractor guiGraphicsExtractor, ResolvedTooltip resolved,
                                  double mouseX, double mouseY) {
        final Minecraft minecraft = host.minecraft();
        final float textScale = 0.8F;
        final int panelPadding = 6;
        final int mapLeft = host.getX() + 4;
        final int mapTop = host.getY() + 4;
        final int mapRight = host.getX() + host.widgetWidth() - 4;
        final int mapBottom = host.getY() + host.widgetHeight() - 4;

        // (C4) Text wrapping and panel sizing come from the cached
        // ResolvedTooltip; only the cursor-relative positioning below is
        // recomputed every frame.
        final List<FormattedCharSequence> lines = resolved.lines();
        if (lines.isEmpty()) {
            return;
        }
        final int panelWidth = resolved.panelWidth();
        final int panelHeight = resolved.panelHeight();

        final int cursorX = (int) mouseX;
        final int cursorY = (int) mouseY;
        final int cursorGap = 12;

        // Prefer the lower-right of the cursor, but flip to the opposite side
        // when that direction would leave the map. This keeps the panel moving
        // with the cursor instead of pinning it to an edge while dragging.
        int panelX = cursorX + cursorGap;
        if (panelX + panelWidth > mapRight) {
            panelX = cursorX - cursorGap - panelWidth;
        }
        int panelY = cursorY + cursorGap;
        if (panelY + panelHeight > mapBottom) {
            panelY = cursorY - cursorGap - panelHeight;
        }

        // Final safety clamp handles a panel larger than the available map area
        // or a cursor temporarily outside the widget during a drag.
        panelX = Math.max(mapLeft, Math.min(panelX, mapRight - panelWidth));
        panelY = Math.max(mapTop, Math.min(panelY, mapBottom - panelHeight));

        guiGraphicsExtractor.enableScissor(host.getX(), host.getY(), host.getX() + host.widgetWidth(), host.getY() + host.widgetHeight());
        try {
            guiGraphicsExtractor.fill(panelX - 1, panelY - 1,
                    panelX + panelWidth + 1, panelY + panelHeight + 1, 0xFF666666);
            guiGraphicsExtractor.fill(panelX, panelY,
                    panelX + panelWidth, panelY + panelHeight, 0xF0100010);

            guiGraphicsExtractor.pose().pushMatrix();
            guiGraphicsExtractor.pose().translate(panelX + panelPadding, panelY + panelPadding);
            guiGraphicsExtractor.pose().scale(textScale, textScale);
            int lineY = 0;
            for (FormattedCharSequence line : lines) {
                if ((lineY * textScale) >= panelHeight - panelPadding) {
                    break;
                }
                guiGraphicsExtractor.text(minecraft.font, line, 0, lineY, 0xFFFFFFFF, false);
                lineY += minecraft.font.lineHeight;
            }
            guiGraphicsExtractor.pose().popMatrix();
        } finally {
            guiGraphicsExtractor.disableScissor();
        }
    }
}
