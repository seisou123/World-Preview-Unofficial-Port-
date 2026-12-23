package caeruleusTait.world.preview.client.gui.widgets;

import caeruleusTait.world.preview.RenderSettings;
import caeruleusTait.world.preview.WorldPreview;
import caeruleusTait.world.preview.WorldPreviewConfig;
import caeruleusTait.world.preview.backend.color.PreviewData;
import caeruleusTait.world.preview.backend.storage.PreviewSection;
import caeruleusTait.world.preview.backend.storage.PreviewStorage;
import caeruleusTait.world.preview.backend.terrain.ContourRenderer;
import caeruleusTait.world.preview.backend.terrain.HillshadeRenderer;
import caeruleusTait.world.preview.backend.terrain.NoiseIsolines;
import caeruleusTait.world.preview.backend.terrain.NoiseTerrainOverlay;
import caeruleusTait.world.preview.backend.terrain.TerrainPalette;
import caeruleusTait.world.preview.client.WorldPreviewClient;
import caeruleusTait.world.preview.client.gui.PreviewDisplayDataProvider;
import caeruleusTait.world.preview.client.gui.ResourceCleanup;
import caeruleusTait.world.preview.client.gui.StructureIconTextures;
import caeruleusTait.world.preview.domain.preview.accuracy.ViewportMapping;
import it.unimi.dsi.fastutil.shorts.Short2LongMap;
import it.unimi.dsi.fastutil.shorts.Short2LongOpenHashMap;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.renderer.texture.DynamicTexture;
import net.minecraft.core.BlockPos;
import net.minecraft.core.QuartPos;
import com.mojang.blaze3d.platform.NativeImage;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.levelgen.NoiseRouterData;
import net.minecraft.world.level.material.MapColor;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Software rasterizer and GPU-texture owner for {@link PreviewDisplay}.
 *
 * <p>Responsible for turning preview storage sections into pixels: section
 * tiling ({@link #generateRenderData}), per-mode colorization
 * ({@link #updateTexture}), hillshade/contour post-processing, structure /
 * player / spawn icon overlays, and the visible-biome/structure counting that
 * feeds the sidebar lists.
 */
class PreviewRenderEngine {

    /** Item-icon structures are drawn 16x16 GUI pixels; see renderStructures. */
    private static final int ITEM_ICON_GUI_SIZE = 16;

    record TextureCoordinate(int x, int z) {}

    record RenderHelper(
            PreviewSection dataSection,
            PreviewSection structureSection,
            /** Heightmap channel for the same section, or null when the noise overlay is off. */
            PreviewSection heightSection,
            PreviewSection.AccessData accessData,
            int sectionStartTexX,
            int sectionStartTexZ
    ) {}

    /** Borrowed pixels/texture: iconTextureOwner closes each unique GPU resource. */
    record IconData(@Nullable NativeImage img, @Nullable DynamicTexture texture) { }

    private final PreviewDisplay host;

    private short[] heightFieldBuffer;
    private int[] heightFieldColors;
    /**
     * Per-section sample grids for the noise overlays: every sample point of a
     * section window is read once into these arrays instead of re-reading up
     * to nine neighbours per column from the (possibly compressed) section.
     */
    private short[] noiseHeightGrid;
    private short[] noiseValueGrid;
    /**
     * Upper bound on the supersampled shading grid.  Ultra doubles each axis,
     * so the cell count is four times the height field; past this size the
     * buffers (16 MB of shade plus 32 MB of heights at the cap) stop being a
     * reasonable trade and the full-resolution field is used instead.
     */
    private static final long MAX_SUPERSAMPLED_CELLS = 16_000_000L;
    // Cached hillshade state: rebuilt only when the config parameters change,
    // and the output buffer is reused across heavy renders (a full-viewport
    // render used to allocate a fresh renderer + width*height array per pass).
    private HillshadeRenderer hillshadeRenderer;
    private float hillshadeAzimuth = Float.NaN;
    private float hillshadeAltitude = Float.NaN;
    private float hillshadeAmbient = Float.NaN;
    private float hillshadeExaggeration = Float.NaN;
    /** Whether the cached renderer belongs to the Ultra (wide-range) tier. */
    private boolean hillshadeUltraCache;
    private byte[] hillshadeBuffer;
    private HillshadeRenderer.ShadeLut shadeLut;
    private int shadeLutNeutral = -1;
    private boolean shadeLutSymmetric;
    // Height-only part of the terrain palette, rebuilt when yMin or the sea
    // level changes.  The palette colour is a pure function of (height, slope);
    // four of its five blends depend on the height alone.
    private TerrainPalette.Lut paletteLut;
    private int paletteLutYMin = Integer.MIN_VALUE;
    private int paletteLutSeaLevel = Integer.MIN_VALUE;
    private final NativeImagePixelSink pixelSink = new NativeImagePixelSink();
    // Reduced-quality biome shading: the hillshade is computed on a coarser
    // grid and expanded back, so the biome colours stay at full resolution.
    private short[] shadingHeightBuffer;
    private byte[] shadingShadeBuffer;
    private byte[] shadingUpscaleBuffer;
    // Cached contour state: rebuilt only when the config parameters change.
    // ContourRenderer is stateless (all fields final, render() side-effect-free
    // apart from blending into the caller's color buffer), so the instance can
    // be reused across heavy renders instead of allocating one per pass.
    private ContourRenderer contourRenderer;
    private int contourIntervalCache = -1;
    private boolean contourMinorLinesCache;
    private int heightFieldWidth;
    private int heightFieldHeight;
    private Short2LongMap visibleBiomes;
    private Short2LongMap visibleStructures;
    private NativeImage previewImg;
    private DynamicTexture previewTexture;
    private long[] workingVisibleBiomes;
    private long[] workingVisibleStructures;
    private int[] colorMap;
    private int[] colorMapGrayScale;
    private int[] heightColorMap;
    private int[] noiseColorMap;
    private int[] noiseColorMapTemperature;
    private int[] noiseColorMapHumidity;
    private int[] noiseColorMapContinentalness;
    private int[] noiseColorMapErosion;
    private int[] noiseColorMapDepth;
    private int[] noiseColorMapWeirdness;
    private int[] noiseColorMapPeaksAndValleys;
    // (R10) Precomputed peaks-and-valleys transform: maps the raw short noise
    // sample (indexed by rawData & 0xFFFF) directly to the final palette index.
    // Depends only on the fixed transform, not on the palette colors.
    private short[] peaksValleysLut;
    private boolean[] cavesMap;
    private IconData[] structureIcons;
    private StructureIconTextures<DynamicTexture> iconTextureOwner;
    private IconData playerIcon;
    private IconData spawnIcon;
    private ItemStack[] structureItems;
    private PreviewDisplayDataProvider.StructureRenderInfo[] structureRenderInfoMap;
    private final NativeImage dummyIcon;

    // Set to true during updateTexture() whenever any workingVisibleBiomes
    // entry changes.  This lets biomesChanged() skip the O(N) array scan
    // on frames where nothing changed.
    private boolean biomeCountsDirty = false;

    // --- Incremental raster cache ---
    // Loading batches complete several times per second; repainting every
    // visible texel for each of them (0.35-1.6M texels depending on GUI scale)
    // was the dominant frame-time spike while the map filled in.  A section is
    // repainted only when its value version moved.  The cache is keyed by
    // section identity and dropped whenever the viewport, the render mode, the
    // textures or the color mapping changes.
    private final java.util.IdentityHashMap<PreviewSection, RasterVersion> rasterVersions = new java.util.IdentityHashMap<>();
    private final DependencyVersions visibleDependencies = new DependencyVersions();
    private final DependencyVersions pendingDependencies = new DependencyVersions();
    private RasterSignature lastRasterSignature = null;
    private RasterSignature pendingRasterSignature = null;
    private boolean[] structureVisibility = new boolean[0];
    private boolean lastSampleStructures;
    private boolean lastHideAllStructures;
    private boolean fullRasterDue = true;
    private boolean forceFullRaster = true;
    private boolean partialRasterUsed = false;
    private long[] recountedBiomes;
    private boolean textureChanged;
    private boolean rasterWorkDue;

    private record RasterVersion(PreviewSection heightSection, long dataVersion, long heightVersion) {
        boolean matches(RenderHelper helper) {
            return heightSection == helper.heightSection()
                    && dataVersion == helper.dataSection().writeVersion()
                    && (heightSection == null || heightVersion == heightSection.writeVersion());
        }
    }

    /** Versions taken before reading any pixels, counts or structure snapshots. */
    static final class DependencyVersions {
        private final java.util.IdentityHashMap<PreviewSection, Long> versions = new java.util.IdentityHashMap<>();

        void capture(List<RenderHelper> helpers) {
            versions.clear();
            for (RenderHelper helper : helpers) {
                capture(helper.dataSection());
                capture(helper.heightSection());
                capture(helper.structureSection());
            }
        }

        private void capture(PreviewSection section) {
            if (section != null && !versions.containsKey(section)) {
                versions.put(section, section.writeVersion());
            }
        }

        boolean changed(List<RenderHelper> helpers) {
            for (RenderHelper helper : helpers) {
                if (changed(helper.dataSection()) || changed(helper.heightSection())
                        || changed(helper.structureSection())) {
                    return true;
                }
            }
            return false;
        }

        private boolean changed(PreviewSection section) {
            if (section == null) return false;
            Long version = versions.get(section);
            return version == null || version.longValue() != section.writeVersion();
        }

        void copyFrom(DependencyVersions source) {
            versions.clear();
            versions.putAll(source.versions);
        }

        void clear() {
            versions.clear();
        }
    }

    private record RasterSignature(
            int centerX, int centerY, int centerZ,
            int texWidth, int texHeight,
            int quartExpand, int quartStride,
            RenderSettings.RenderMode mode,
            PreviewStorage storage, int yMin, int seaLevel, boolean waterSea,
            short selectedBiomeId, boolean highlightCaves,
            boolean noiseTerrainOverlay, boolean noiseIsolines, int noiseIsolineBands,
            boolean biomeTerrainShading, boolean biomeTerrainPalette, int biomeTerrainShadingQuality,
            boolean sampleHeightmap, boolean surfaceEstimateFill,
            boolean enableHillshade, float hillshadeAzimuth, float hillshadeAltitude,
            float hillshadeAmbient, float hillshadeExaggeration,
            boolean enableContours, int contourInterval, boolean contourMinorLines,
            String colorMap, boolean perNoiseTypeGradients
    ) {}

    PreviewRenderEngine(PreviewDisplay host) {
        this.host = host;
        this.visibleBiomes = new Short2LongOpenHashMap();
        this.visibleStructures = new Short2LongOpenHashMap();
        this.dummyIcon = new NativeImage(16, 16, true);
        this.structureIcons = new IconData[0];
    }

    // === Textures ===

    int[] colorMap() { return colorMap; }
    Short2LongMap visibleBiomes() { return visibleBiomes; }
    Short2LongMap visibleStructures() { return visibleStructures; }

    /** Closes and recreates both display textures for the given pixel size. */
    void createDisplayTextures(int texWidth, int texHeight) {
        closeDisplayTextures();
        // Create NativeImage first, then wrap in DynamicTexture
        // This ensures we have full control over the image data
        previewImg = new NativeImage(NativeImage.Format.RGBA, texWidth, texHeight, true);
        previewTexture = new DynamicTexture(() -> "preview_display", previewImg);
        // Immediately fill with opaque black and upload so the GPU texture is
        // never in an undefined state.  Without this, the render-skip path can
        // render an unuploaded texture, which appears as a black screen on
        // most GPU drivers — the root cause of the "black screen until drag" bug.
        previewImg.fillRect(0, 0, texWidth, texHeight, 0xFF000000);
        previewTexture.upload();
    }

    /**
     * Drops the incremental raster cache and forces the next heavy pass to
     * repaint the whole viewport.  Called whenever the pixels of unchanged
     * sections can no longer be reused: texture recreation, color/data reload,
     * a render-mode switch, or a highlight/filter change.
     */
    void invalidateRasterCache() {
        rasterVersions.clear();
        visibleDependencies.clear();
        pendingDependencies.clear();
        lastRasterSignature = null;
        pendingRasterSignature = null;
        forceFullRaster = true;
        partialRasterUsed = false;
    }

    private RasterSignature rasterSignature() {
        final RenderSettings settings = host.renderSettings();
        final WorldPreviewConfig config = host.config();
        final BlockPos center = host.center();
        return new RasterSignature(
                center.getX(), center.getY(), center.getZ(),
                host.getTexWidth(), host.getTexHeight(),
                settings.quartExpand(), settings.quartStride(), settings.mode,
                host.workManager().previewStorage(), host.dataProvider().yMin(),
                host.workManager().seaLevel(), host.workManager().hasWaterSea(),
                host.selectedBiomeId(), host.highlightCaves(),
                config.noiseTerrainOverlay, config.noiseIsolines, config.noiseIsolineBands,
                config.biomeTerrainShading, config.biomeTerrainPalette, config.biomeTerrainShadingQuality,
                config.sampleHeightmap, config.surfaceEstimateFill,
                config.enableHillshade, config.hillshadeAzimuth, config.hillshadeAltitude,
                config.hillshadeAmbient, config.hillshadeExaggeration,
                config.enableContours, config.contourInterval, config.contourMinorLines,
                config.colorMap, config.usePerNoiseTypeGradients
        );
    }

    /** Compare in place: the unchanged per-frame probe allocates nothing. */
    private boolean rasterSignatureMatches() {
        final RasterSignature signature = lastRasterSignature;
        if (signature == null) return false;
        final RenderSettings settings = host.renderSettings();
        final WorldPreviewConfig config = host.config();
        final BlockPos center = host.center();
        return signature.centerX == center.getX() && signature.centerY == center.getY()
                && signature.centerZ == center.getZ()
                && signature.texWidth == host.getTexWidth() && signature.texHeight == host.getTexHeight()
                && signature.quartExpand == settings.quartExpand() && signature.quartStride == settings.quartStride()
                && signature.mode == settings.mode && signature.storage == host.workManager().previewStorage()
                && signature.yMin == host.dataProvider().yMin() && signature.seaLevel == host.workManager().seaLevel()
                && signature.waterSea == host.workManager().hasWaterSea()
                && signature.selectedBiomeId == host.selectedBiomeId() && signature.highlightCaves == host.highlightCaves()
                && signature.noiseTerrainOverlay == config.noiseTerrainOverlay
                && signature.noiseIsolines == config.noiseIsolines && signature.noiseIsolineBands == config.noiseIsolineBands
                && signature.biomeTerrainShading == config.biomeTerrainShading
                && signature.biomeTerrainPalette == config.biomeTerrainPalette
                && signature.biomeTerrainShadingQuality == config.biomeTerrainShadingQuality
                && signature.sampleHeightmap == config.sampleHeightmap && signature.surfaceEstimateFill == config.surfaceEstimateFill
                && signature.enableHillshade == config.enableHillshade
                && Float.floatToIntBits(signature.hillshadeAzimuth) == Float.floatToIntBits(config.hillshadeAzimuth)
                && Float.floatToIntBits(signature.hillshadeAltitude) == Float.floatToIntBits(config.hillshadeAltitude)
                && Float.floatToIntBits(signature.hillshadeAmbient) == Float.floatToIntBits(config.hillshadeAmbient)
                && Float.floatToIntBits(signature.hillshadeExaggeration) == Float.floatToIntBits(config.hillshadeExaggeration)
                && signature.enableContours == config.enableContours && signature.contourInterval == config.contourInterval
                && signature.contourMinorLines == config.contourMinorLines
                && java.util.Objects.equals(signature.colorMap, config.colorMap)
                && signature.perNoiseTypeGradients == config.usePerNoiseTypeGradients;
    }

    /** View/settings changes must bypass the visible-version fast path. */
    boolean renderStateChanged() {
        if (forceFullRaster || !rasterSignatureMatches()
                || lastSampleStructures != host.config().sampleStructures
                || lastHideAllStructures != host.renderSettings().hideAllStructures) {
            return true;
        }
        final int count = structureRenderInfoMap == null ? 0 : structureRenderInfoMap.length;
        if (structureVisibility.length != count) return true;
        for (int i = 0; i < count; i++) {
            if (structureVisibility[i] != structureRenderInfoMap[i].show()) return true;
        }
        return false;
    }

    boolean visibleDependenciesChanged(List<RenderHelper> helpers) {
        return visibleDependencies.changed(helpers);
    }

    /** Capture before rasterization and overlay traversal, never after them. */
    void captureRenderDependencies(List<RenderHelper> helpers) {
        pendingDependencies.capture(helpers);
    }

    boolean textureChanged() {
        return textureChanged;
    }

    /**
     * Starts a heavy raster pass and decides whether the whole viewport must be
     * repainted or only the sections whose sampled values changed since the
     * last pass.
     *
     * <p>A full pass resets the visible-count aggregates ({@link #beginFrameCounts()});
     * a partial pass leaves biome counts untouched to avoid double-counting,
     * but structures are recounted independently. Once sampling settles,
     * the biome view can recount without rasterizing an unchanged viewport.
     *
     * @return true when the pass must repaint everything
     */
    boolean beginRaster(List<RenderHelper> renderData) {
        final RenderSettings settings = host.renderSettings();
        pendingRasterSignature = rasterSignature();
        final boolean pixelsChanged = rasterDependenciesChanged(renderData);
        // A changed height field still requires a full post-process, but a
        // structure-only update must not re-shade or upload the unchanged map.
        final boolean full = forceFullRaster
                || !pendingRasterSignature.equals(lastRasterSignature)
                || (pixelsChanged && ((settings.mode == RenderSettings.RenderMode.HEIGHTMAP
                        && (host.config().enableHillshade || host.config().enableContours))
                        || (settings.mode == RenderSettings.RenderMode.BIOMES && biomeShadingEnabled())));
        fullRasterDue = full;
        rasterWorkDue = full || pixelsChanged;
        textureChanged = false;
        if (full) {
            rasterVersions.clear();
            beginFrameCounts();
        } else {
            // Structures are traversed in full even when the base raster is
            // partial. Recount them independently so late structures publish
            // counts without waiting for another biome value or the idle pass.
            Arrays.fill(workingVisibleStructures, 0L);
            biomeCountsDirty = true;
        }
        return full;
    }

    private boolean rasterDependenciesChanged(List<RenderHelper> renderData) {
        for (RenderHelper helper : renderData) {
            RasterVersion version = rasterVersions.get(helper.dataSection());
            if (version == null || !version.matches(helper)) return true;
        }
        return false;
    }

    /** Commits only the state captured before raster/overlay reads. */
    void finishRaster() {
        lastRasterSignature = pendingRasterSignature;
        visibleDependencies.copyFrom(pendingDependencies);
        lastSampleStructures = host.config().sampleStructures;
        lastHideAllStructures = host.renderSettings().hideAllStructures;
        final int count = structureRenderInfoMap == null ? 0 : structureRenderInfoMap.length;
        if (structureVisibility.length != count) structureVisibility = new boolean[count];
        for (int i = 0; i < count; i++) structureVisibility[i] = structureRenderInfoMap[i].show();
        // Only biome increments defer counts. Other modes have no biome
        // recount debt; their pixel dependencies already replay late writes.
        partialRasterUsed |= pendingRasterSignature.mode() == RenderSettings.RenderMode.BIOMES
                && !fullRasterDue && textureChanged;
        if (fullRasterDue) partialRasterUsed = false;
        fullRasterDue = false;
        forceFullRaster = false;
    }

    /**
     * True when the biome view should build a height field and apply the
     * hillshade post-process.  A height source is required: a sampled height
     * layer, or the surface estimate (which the shading setting forces on
     * through {@code WorkManager.wantBiomeEstimate}).  With no source the
     * setting is inert, matching its disabled checkbox.
     */
    private boolean biomeShadingEnabled() {
        final WorldPreviewConfig config = host.config();
        return (config.biomeTerrainShading || config.biomeTerrainPalette)
                && (config.sampleHeightmap || config.noiseTerrainOverlay || config.surfaceEstimateFill);
    }

    /** True while incremental biome counts still need a final full recount. */
    boolean partialRasterUsed() {
        return partialRasterUsed;
    }

    /**
     * Settles deferred biome counts without touching pixels, structure counts or
     * hover entries. The caller only requests this while idle and not dragging.
     * Never commits dependency versions: a publication during the scan must
     * still drive the normal raster/overlay path on the next frame.
     */
    boolean recountBiomesIfUnchanged(List<RenderHelper> helpers) {
        if (!partialRasterUsed || helpers == null || renderStateChanged()
                || host.renderSettings().mode != RenderSettings.RenderMode.BIOMES
                || visibleDependencies.changed(helpers) || rasterDependenciesChanged(helpers)) {
            return false;
        }
        final int stride = host.renderSettings().quartStride();
        if (recountedBiomes == null || recountedBiomes.length != workingVisibleBiomes.length) {
            recountedBiomes = new long[workingVisibleBiomes.length];
        }
        Arrays.fill(recountedBiomes, 0L);
        for (RenderHelper helper : helpers) {
            final PreviewSection.AccessData access = helper.accessData();
            for (int x = access.minX(); x < access.maxX(); x += stride) {
                for (int z = access.minZ(); z < access.maxZ(); z += stride) {
                    final short biome = helper.dataSection().get(x, z);
                    if (biome >= 0 && biome < colorMap.length) recountedBiomes[biome]++;
                }
            }
        }
        // Do not publish a mixed count or consume debt when a worker wrote
        // during the scan. The committed pre-raster snapshot stays untouched.
        if (renderStateChanged() || visibleDependencies.changed(helpers)
                || rasterDependenciesChanged(helpers)) {
            return false;
        }
        System.arraycopy(recountedBiomes, 0, workingVisibleBiomes, 0, workingVisibleBiomes.length);
        biomeCountsDirty = true;
        partialRasterUsed = false;
        return true;
    }

    /** Forces the next heavy raster pass to repaint the whole viewport. */
    void requestFullRaster() {
        forceFullRaster = true;
    }

    /** Fills the main texture with opaque black and uploads it (error/loading states). */
    void fillBlackAndUpload() {
        previewImg.fillRect(0, 0, host.getTexWidth(), host.getTexHeight(), 0xFF000000);
        previewTexture.upload();
    }

    /** Keeps CPU-painted versions from acknowledging a failed GPU upload. */
    final void uploadMainTextureOrInvalidate() {
        try {
            uploadMainTexture();
        } catch (RuntimeException | Error failure) {
            invalidateRasterCache();
            throw failure;
        }
    }

    void uploadMainTexture() {
        previewTexture.upload();
    }

    DynamicTexture mainTexture() {
        return previewTexture;
    }

    /** Loads world-dependent rendering inputs (icons, colormaps, count arrays). */
    void reloadData() {
        closeIconTextures();
        try {
            reloadDataInputs();
        } catch (RuntimeException | Error failure) {
            try {
                closeIconTextures();
            } catch (RuntimeException | Error cleanup) {
                if (failure != cleanup) failure.addSuppressed(cleanup);
            }
            throw failure;
        }
    }

    private void reloadDataInputs() {
        // Reset the cached visible-biome / visible-structure maps so that the
        // next render frame does not mistake stale data from a previous world
        // configuration for the current one.  Without this reset,
        // biomesChanged() would see tempBiomesSet (empty, because the storage
        // was just recreated) != visibleBiomes (non-empty, left over from the
        // previous world) and call onVisibleBiomesChanged(empty), which
        // clears the biome list in the GUI.
        visibleBiomes = new Short2LongOpenHashMap();
        visibleStructures = new Short2LongOpenHashMap();
        // The color tables and the storage are about to be replaced: no
        // previously painted texture pixel can be reused.
        invalidateRasterCache();

        PreviewDisplayDataProvider provider = host.dataProvider();
        structureRenderInfoMap = provider.renderStructureMap();
        structureItems = provider.structureItems();
        reloadIconTextures(provider.structureIcons(), structureItems, provider.playerIcon(), provider.spawnIcon(),
                StructureIconTextures.dynamicTextures());
        try {
            heightColorMap = provider.heightColorMap();
            noiseColorMap = provider.noiseColorMap();
            // Per-noise-type gradients: each noise parameter gets its own
            // dedicated color gradient for better visual differentiation.
            noiseColorMapTemperature = provider.noiseColorMapFor(RenderSettings.RenderMode.NOISE_TEMPERATURE);
            noiseColorMapHumidity = provider.noiseColorMapFor(RenderSettings.RenderMode.NOISE_HUMIDITY);
            noiseColorMapContinentalness = provider.noiseColorMapFor(RenderSettings.RenderMode.NOISE_CONTINENTALNESS);
            noiseColorMapErosion = provider.noiseColorMapFor(RenderSettings.RenderMode.NOISE_EROSION);
            noiseColorMapDepth = provider.noiseColorMapFor(RenderSettings.RenderMode.NOISE_DEPTH);
            noiseColorMapWeirdness = provider.noiseColorMapFor(RenderSettings.RenderMode.NOISE_WEIRDNESS);
            noiseColorMapPeaksAndValleys = provider.noiseColorMapFor(RenderSettings.RenderMode.NOISE_PEAKS_AND_VALLEYS);
            // When per-noise-type gradients are disabled in config, fall back
            // to the shared colormap for all noise render modes.
            if (!host.config().usePerNoiseTypeGradients) {
                noiseColorMapTemperature = noiseColorMap;
                noiseColorMapHumidity = noiseColorMap;
                noiseColorMapContinentalness = noiseColorMap;
                noiseColorMapErosion = noiseColorMap;
                noiseColorMapDepth = noiseColorMap;
                noiseColorMapWeirdness = noiseColorMap;
                noiseColorMapPeaksAndValleys = noiseColorMap;
            }
            // (R10) Precompute the peaks-and-valleys transform once per reload
            // instead of calling NoiseRouterData.peaksAndValleys for every
            // pixel on every heavy render.  Replicates the per-pixel branch in
            // updateTexture() exactly (Short.MAX_VALUE scaling, 0.75 divisor,
            // clamp to [-1, 1], 512 + data*512 palette index clamped to 1023).
            // Built into a local first so a mid-build failure can never leave
            // a half-filled LUT visible to the render thread.
            final short[] pvLut = new short[65536];
            for (int i = 0; i < 65536; i++) {
                float data = (short) i / (float) Short.MAX_VALUE;
                data /= 0.75f;
                data = NoiseRouterData.peaksAndValleys(Math.min(1.0f, Math.max(-1.0f, data)));
                pvLut[i] = (short) Math.min(1023, Math.max(0, 512 + (int) (data * 512)));
            }
            peaksValleysLut = pvLut;
        } catch (Throwable e) {
            WorldPreview.LOGGER.error("Failed to build the peaks & valleys transform LUT; falling back to per-pixel transforms", e);
            // (R10) Never trust a partially built transform LUT; the noise
            // branch falls back to the per-pixel path while it is null.
            peaksValleysLut = null;
        }
        PreviewData.BiomeData[] rawBiomeMap = provider.previewData().biomeId2BiomeData();
        workingVisibleBiomes = new long[rawBiomeMap.length];
        workingVisibleStructures = new long[structureIcons.length];
        colorMap = new int[rawBiomeMap.length];
        colorMapGrayScale = new int[rawBiomeMap.length];
        cavesMap = new boolean[rawBiomeMap.length];
        for (short i = 0; i < rawBiomeMap.length; ++i) {
            colorMap[i] = textureColor(rawBiomeMap[i].color());
            colorMapGrayScale[i] = grayScale(colorMap[i]);
            cavesMap[i] = rawBiomeMap[i].isCave();
        }
    }

    /** Owner injection keeps upload/cleanup regressions independent of the render device. */
    void reloadIconTextures(NativeImage[] images, ItemStack[] items, @Nullable NativeImage player,
                            @Nullable NativeImage spawn, StructureIconTextures<DynamicTexture> owner) {
        closeIconTextures();
        iconTextureOwner = owner;
        try {
            // Keep borrowed pixels and dimensions even when an item avoids an
            // upload: renderStructures uses them for visibility and positioning.
            structureIcons = new IconData[images.length];
            for (int i = 0; i < images.length; i++) {
                ItemStack item = i < items.length ? items[i] : null;
                structureIcons[i] = new IconData(images[i], owner.acquire("struct_icon", images[i], item).texture());
            }
            playerIcon = new IconData(player, owner.acquire("player_icon", player, null).texture());
            spawnIcon = new IconData(spawn, owner.acquire("spawn_icon", spawn, null).texture());
        } catch (RuntimeException | Error failure) {
            try {
                closeIconTextures();
            } catch (RuntimeException | Error cleanup) {
                if (failure != cleanup) failure.addSuppressed(cleanup);
            }
            throw failure;
        }
    }

    private void closeIconTextures() {
        var retiring = iconTextureOwner;
        iconTextureOwner = null;
        structureIcons = new IconData[0];
        playerIcon = null;
        spawnIcon = null;
        if (retiring != null) retiring.close();
    }

    void closeDisplayTextures() {
        // Texture identity is not in RasterSignature. Even a same-size
        // recreation must discard the versions painted into the old image.
        var texture = previewTexture;
        var image = previewImg;
        // Retire handles before invoking closers, including throwing closers.
        previewTexture = null;
        previewImg = null;
        ResourceCleanup.runAll(this::invalidateRasterCache,
                () -> StructureIconTextures.closeDynamicTexture(texture),
                () -> { if (image != null) image.close(); });
    }

    void close() {
        // All owners are independent: do not let a later failure mask the first
        // one, or prevent the remaining GPU/pixel resources from being tried.
        ResourceCleanup.runAll(this::closeIconTextures, this::closeDisplayTextures, dummyIcon::close);
    }

    /**
     * Exports the current preview image to a PNG file in the game directory.
     * @return the path to the saved file, or null on failure
     */
    String exportImage() {
        try {
            if (previewImg == null) return null;
            final java.io.File dir = new java.io.File(Minecraft.getInstance().gameDirectory, "world_preview_exports");
            dir.mkdirs();
            final String timestamp = java.time.format.DateTimeFormatter
                    .ofPattern("yyyy-MM-dd_HH-mm-ss")
                    .format(java.time.LocalDateTime.now());
            final java.io.File outFile = new java.io.File(dir, "preview_" + timestamp + ".png");
            previewImg.writeToFile(outFile);
            writeExportMetadata(outFile.toPath(), timestamp);
            return outFile.getAbsolutePath();
        } catch (Exception e) {
            WorldPreview.LOGGER.error("Failed to export preview image", e);
            return null;
        }
    }

    /**
     * Sidecar JSON for the exported viewport: world lineage and view center in
     * the terrain export metadata style, so a shared screenshot maps back to
     * the world and zoom it was taken from.
     */
    private void writeExportMetadata(java.nio.file.Path pngPath, String timestamp) {
        try {
            com.google.gson.JsonObject metadata = new com.google.gson.JsonObject();
            metadata.addProperty("timestamp", timestamp);
            var context = WorldPreview.get().workManager().worldgenContext();
            if (context != null) {
                metadata.addProperty("seed", Long.toString(context.seed()));
                metadata.addProperty("dimension", context.dimension());
                metadata.addProperty("identity", context.identity().shortKey());
            }
            var c = host.center();
            metadata.addProperty("centerX", c.getX());
            metadata.addProperty("centerY", c.getY());
            metadata.addProperty("centerZ", c.getZ());
            metadata.addProperty("pixelsPerChunk", host.renderSettings().pixelsPerChunk());
            String name = pngPath.getFileName().toString();
            java.nio.file.Path metaPath = pngPath.resolveSibling(name.substring(0, name.length() - 4) + ".json");
            java.nio.file.Files.writeString(metaPath,
                    new com.google.gson.GsonBuilder().setPrettyPrinting().create().toJson(metadata) + "\n");
        } catch (Exception e) {
            WorldPreview.LOGGER.error("Failed to write preview export metadata", e);
        }
    }

    // === Coordinate mapping ===

    ViewportMapping currentMapping() {
        BlockPos c = host.center();
        return new ViewportMapping(
                c.getX(),
                c.getY(),
                c.getZ(),
                host.getTexWidth(),
                host.getTexHeight(),
                host.renderSettings().toScaleSpec(),
                host.minecraft().getWindow().getGuiScale()
        );
    }

    private TextureCoordinate blockToTexture(BlockPos blockPos) {
        ViewportMapping map = currentMapping();
        return new TextureCoordinate(
                map.worldToTextureX(blockPos.getX()),
                map.worldToTextureZ(blockPos.getZ())
        );
    }

    // === Rasterization ===

    List<RenderHelper> generateRenderData() {
        final BlockPos center = host.center();
        final double scaleBlockPos = host.scaleBlockPos();
        final int texWidth = host.getTexWidth();
        final int texHeight = host.getTexHeight();
        final int xMin = center.getX() - (int) (texWidth * scaleBlockPos / 2.0) - 1;
        final int zMin = center.getZ() - (int) (texHeight * scaleBlockPos / 2.0) - 1;

        final RenderSettings renderSettings = host.renderSettings();
        final int quartExpand = renderSettings.quartExpand();
        final int quartStride = renderSettings.quartStride();

        final int quartsInWidth = (texWidth / quartExpand) * quartStride;
        final int quartsInHeight = (texHeight / quartExpand) * quartStride;

        final int minQuartX = QuartPos.fromBlock(xMin);
        final int minQuartZ = QuartPos.fromBlock(zMin);

        final int maxQuartX = minQuartX + quartsInWidth;
        final int maxQuartZ = minQuartZ + quartsInHeight;

        int quartX = minQuartX;
        int quartY = QuartPos.fromBlock(center.getY());
        int quartZ = minQuartZ;

        int sectionStartTexX = 0;
        int sectionStartTexZ = 0;

        final List<RenderHelper> res = new ArrayList<>(((quartsInWidth / PreviewSection.SIZE) + 2) * ((quartsInHeight / PreviewSection.SIZE) + 2));

        PreviewStorage storage = host.workManager().previewStorage();
        if (storage == null) {
            return res;
        }

        // The semantic overlay only applies to noise views and needs the
        // heightmap channel of the same section to classify water/land. Skipped
        // in dimensions whose worldgen fluid is not water (see updateTexture).
        final boolean noiseOverlay = renderSettings.mode.isNoise()
                && host.config().noiseTerrainOverlay
                && host.workManager().hasWaterSea();
        // The biome view's relief shading also reads the height channel; load
        // it alongside the biome section so the raster pass can build the
        // height field without a second section lookup.
        final boolean biomeShading = renderSettings.mode == RenderSettings.RenderMode.BIOMES
                && biomeShadingEnabled();

        // Load sections — no outer synchronized(storage) needed because
        // section4() already synchronizes on the correct y-layer monitor
        // (blocks[indexY]).  The outer lock was redundant and caused
        // unnecessary contention with worker threads that lock on the
        // same y-layer arrays.
        while (true) {
            long flag = renderSettings.mode.flag;
            int useY = renderSettings.mode.useY ? quartY : 0;
            PreviewSection dataSection = storage.section4(quartX, useY, quartZ, flag);
            PreviewSection structureSection = storage.section4(quartX, 0, quartZ, PreviewStorage.FLAG_STRUCT_START);
            PreviewSection heightSection = (noiseOverlay || biomeShading)
                    ? storage.section4(quartX, 0, quartZ, PreviewStorage.FLAG_HEIGHT)
                    : null;
            PreviewSection.AccessData accessData = dataSection.calcQuartOffsetData(quartX, quartZ, maxQuartX, maxQuartZ);

            res.add(new RenderHelper(dataSection, structureSection, heightSection, accessData, sectionStartTexX, sectionStartTexZ));

            // Can we fit more stuff in the X direction?
            if (accessData.continueX()) {
                int quartDiffX = accessData.maxX() - accessData.minX();
                quartX += quartDiffX;
                sectionStartTexX += (quartDiffX * quartExpand) / quartStride;
                continue;
            }

            // We are at the end in the X direction, can we continue in the Z direction?
            if (accessData.continueZ()) {
                int quartDiffZ = accessData.maxZ() - accessData.minZ();
                quartX = minQuartX;
                quartZ += quartDiffZ;
                sectionStartTexZ += (quartDiffZ * quartExpand) / quartStride;
                sectionStartTexX = 0;
                continue;
            }

            // We are done drawing now
            break;
        }

        return res;
    }

    /** Resets per-frame visibility counters and marks the counts dirty. */
    void beginFrameCounts() {
        Arrays.fill(workingVisibleBiomes, (short) 0);
        Arrays.fill(workingVisibleStructures, (short) 0);
        // Empty/new viewports must also clear previously published counts.
        biomeCountsDirty = true;
    }

    void updateTexture(List<RenderHelper> renderData) {
        final RenderSettings renderSettings = host.renderSettings();
        final WorldPreviewConfig config = host.config();
        final int texWidth = host.getTexWidth();
        final int texHeight = host.getTexHeight();
        int texX = 0;

        final int quartExpand = renderSettings.quartExpand();
        final int quartStride = renderSettings.quartStride();

        if (renderData.isEmpty()) {
            return;
        }
        // No sampled pixel dependency moved: overlays/counts may still need a
        // pass, but allocating/resetting the height field or uploading would
        // repeat the previous image (including all shading work).
        if (!rasterWorkDue) {
            return;
        }

        // Per-texel constants hoisted out of the sample loops below: each was
        // previously re-evaluated for every quart sample (two virtual calls
        // plus a division per pixel in the hot path).
        final int yMin = host.dataProvider().yMin();
        final short selectedBiomeId = host.selectedBiomeId();
        final boolean highlightCaves = host.highlightCaves();
        final int hfExpand = Math.max(1, quartExpand);

        // Semantic overlay for the noise views: water tint + coastline, drawn
        // from the heightmap channel. Both are resolved once per frame. The
        // overlay is water-specific: dimensions whose worldgen fluid is lava
        // (the Nether) or that report a sea level but no ocean (the End) would
        // otherwise have their whole sub-sea-level terrain tinted as sea.
        final boolean noiseOverlay = renderSettings.mode.isNoise()
                && config.noiseTerrainOverlay
                && host.workManager().hasWaterSea();
        final int overlaySeaLevel = noiseOverlay ? host.workManager().seaLevel() : 0;
        // Isolines are independent of the terrain overlay; 0 bands = off.
        final int isolineBands = renderSettings.mode.isNoise() && config.noiseIsolines
                ? Math.max(1, config.noiseIsolineBands)
                : 0;

        final boolean biomeShading = renderSettings.mode == RenderSettings.RenderMode.BIOMES
                && biomeShadingEnabled();
        boolean needHeightField = (renderSettings.mode == RenderSettings.RenderMode.HEIGHTMAP
                && (config.enableHillshade || config.enableContours))
                || biomeShading;
        if (needHeightField) {
            heightFieldWidth = texWidth / hfExpand;
            heightFieldHeight = texHeight / hfExpand;
            int bufSize = heightFieldWidth * heightFieldHeight;
            if (heightFieldBuffer == null || heightFieldBuffer.length < bufSize) {
                heightFieldBuffer = new short[bufSize];
                heightFieldColors = new int[bufSize];
            }
            java.util.Arrays.fill(heightFieldBuffer, biomeShading ? Short.MIN_VALUE : (short) 0);
            java.util.Arrays.fill(heightFieldColors, 0x00000000);
        } else {
            heightFieldBuffer = null;
            heightFieldColors = null;
        }

        // The seven NOISE_* modes share one formula and differ only in palette.
        // Resolve the palette once per frame instead of duplicating the branch.
        final int[] noisePalette = switch (renderSettings.mode) {
            case NOISE_TEMPERATURE -> noiseColorMapTemperature;
            case NOISE_HUMIDITY -> noiseColorMapHumidity;
            case NOISE_CONTINENTALNESS -> noiseColorMapContinentalness;
            case NOISE_EROSION -> noiseColorMapErosion;
            case NOISE_DEPTH -> noiseColorMapDepth;
            case NOISE_WEIRDNESS -> noiseColorMapWeirdness;
            case NOISE_PEAKS_AND_VALLEYS -> noiseColorMapPeaksAndValleys;
            default -> null;
        };

        // Render the biomes / heightmap
        //
        // Batch optimization: instead of calling fillRect once per quart sample
        // (which is one JNI call per pixel when quartExpand==1), we detect runs
        // of consecutive same-color pixels along the Z axis and merge them into
        // a single fillRect call.  This reduces JNI calls by 3-10x on typical
        // biome maps where large regions share the same biome.
        final boolean fullRaster = fullRasterDue;
        for (RenderHelper r : renderData) {
            final PreviewSection dataSection = r.dataSection();
            final RasterVersion paintedVersion = rasterVersions.get(dataSection);
            if (!fullRaster && paintedVersion != null && paintedVersion.matches(r)) {
                // No value changed in this section since it was painted:
                // keep its pixels (the viewport mapping is stable, otherwise
                // beginRaster() forced a full pass).
                continue;
            }
            texX = r.sectionStartTexX();
            // Capture BEFORE painting: a worker that writes during this pass
            // bumps the version after its stores, so the stored value stays
            // behind and the next pass repaints the section.  (A volatile
            // read of the version also publishes every store that preceded
            // the bump, so the pixels painted here are self-consistent.)
            final long versionAtPaintStart = dataSection.writeVersion();
            final long heightVersionAtPaintStart = r.heightSection() == null ? 0 : r.heightSection().writeVersion();
            textureChanged = true;

            // Preload the overlay sample grids for this section window.  The
            // overlays read up to nine neighbours per column; over a section
            // window every sample point is visited once, so a grid read turns
            // five to nine storage lookups per column into one.
            final PreviewSection.AccessData access = r.accessData();
            final int gridCols;
            final int gridRows;
            short[] overlayHeights = null;
            short[] overlayValues = null;
            if (renderSettings.mode.isNoise() && (noiseOverlay || isolineBands > 0)) {
                gridCols = (access.maxX() - access.minX() + quartStride - 1) / quartStride;
                gridRows = (access.maxZ() - access.minZ() + quartStride - 1) / quartStride;
                if (noiseOverlay && r.heightSection() != null && gridCols > 0 && gridRows > 0) {
                    overlayHeights = ensureNoiseGrid(noiseHeightGrid, gridCols * gridRows);
                    noiseHeightGrid = overlayHeights;
                    final PreviewSection heights = r.heightSection();
                    for (int gi = 0; gi < gridCols; gi++) {
                        final int x = access.minX() + gi * quartStride;
                        for (int gj = 0; gj < gridRows; gj++) {
                            overlayHeights[gj * gridCols + gi] =
                                    heights.get(x, access.minZ() + gj * quartStride);
                        }
                    }
                }
                if (isolineBands > 0
                        && renderSettings.mode != RenderSettings.RenderMode.NOISE_PEAKS_AND_VALLEYS
                        && gridCols > 0 && gridRows > 0) {
                    overlayValues = ensureNoiseGrid(noiseValueGrid, gridCols * gridRows);
                    noiseValueGrid = overlayValues;
                    for (int gi = 0; gi < gridCols; gi++) {
                        final int x = access.minX() + gi * quartStride;
                        for (int gj = 0; gj < gridRows; gj++) {
                            overlayValues[gj * gridCols + gi] =
                                    dataSection.get(x, access.minZ() + gj * quartStride);
                        }
                    }
                }
            } else {
                gridCols = 0;
                gridRows = 0;
            }
            final short[] heightGrid = overlayHeights;
            final short[] valueGrid = overlayValues;

            for (int x = access.minX(), gi = 0; x < access.maxX(); x += quartStride, gi++) {
                int texZ = r.sectionStartTexZ();

                // Batch state for consecutive same-color pixels along Z
                int batchStartZ = texZ;
                int batchEndZ = texZ;
                int batchColor = 0xFF000000;
                boolean batchActive = false;

                for (int z = access.minZ(), gj = 0; z < access.maxZ(); z += quartStride, gj++) {
                    // Use the same sample for palette lookup and isoline neighbours.
                    final short rawData = valueGrid == null ? dataSection.get(x, z) : valueGrid[gj * gridCols + gi];
                    int color = 0xFF000000;
                    boolean deferredPaint = false;
                    switch (renderSettings.mode) {
                        case BIOMES -> {
                            if (rawData >= 0 && rawData < colorMap.length) {
                                color = selectedBiomeId >= 0 || highlightCaves
                                        ? colorMapGrayScale[rawData] : colorMap[rawData];
                                if (selectedBiomeId == rawData || (highlightCaves && cavesMap[rawData])) {
                                    color = colorMap[rawData];
                                }
                                if (fullRaster) {
                                    workingVisibleBiomes[rawData] += 1;
                                    biomeCountsDirty = true;
                                }
                            }
                            if (heightFieldBuffer != null && r.heightSection() != null) {
                                final int hfIdx = (texZ / hfExpand) * heightFieldWidth + texX / hfExpand;
                                if (hfIdx >= 0 && hfIdx < heightFieldBuffer.length) {
                                    final short rawHeight = r.heightSection().get(x, z);
                                    heightFieldColors[hfIdx] = color;
                                    // Short.MIN_VALUE means "no height yet":
                                    // the post-process leaves those cells unshaded.
                                    heightFieldBuffer[hfIdx] = rawHeight == Short.MIN_VALUE
                                            ? Short.MIN_VALUE : (short) Math.max(0, rawHeight - yMin);
                                    deferredPaint = canDeferBasePaint(color, texX, texZ, hfExpand,
                                            heightFieldWidth, heightFieldHeight);
                                }
                            }
                        }
                        case HEIGHTMAP -> {
                            if (rawData > Short.MIN_VALUE) {
                                int idx = rawData - yMin;
                                if (idx >= 0 && idx < heightColorMap.length) {
                                    color = heightColorMap[idx];
                                }
                                if (heightFieldBuffer != null) {
                                    int hfIdx = (texZ / hfExpand) * heightFieldWidth + texX / hfExpand;
                                    if (hfIdx >= 0 && hfIdx < heightFieldBuffer.length) {
                                        // 1 unit = 1 world block above yMin; a byte clamp here used to
                                        // flatten every sample above yMin+191 (overworld surface y>=126)
                                        int hfHeight = Math.max(0, idx);
                                        heightFieldBuffer[hfIdx] = (short) hfHeight;
                                        heightFieldColors[hfIdx] = color;
                                        deferredPaint = canDeferBasePaint(color, texX, texZ, hfExpand,
                                                heightFieldWidth, heightFieldHeight);
                                    }
                                }
                            }
                        }
                        case INTERSECTIONS -> {
                            if (rawData >= 0) {
                                // Main y-intersection
                                color = MapColor.byId(rawData).col;
                                color = textureColor(color == 0 ? 0xFFFFFF : color);
                            } else if (rawData > Short.MIN_VALUE) {
                                // See through one layer of air
                                color = MapColor.byId(-rawData).col;
                                color = highlightColor(textureColor(color == 0 ? 0xFFFFFF : color));
                            }
                        }
                        case NOISE_TEMPERATURE, NOISE_HUMIDITY, NOISE_CONTINENTALNESS, NOISE_EROSION,
                             NOISE_DEPTH, NOISE_WEIRDNESS, NOISE_PEAKS_AND_VALLEYS -> {
                            if (rawData > Short.MIN_VALUE && noisePalette != null) {
                                if (renderSettings.mode == RenderSettings.RenderMode.NOISE_PEAKS_AND_VALLEYS
                                        && peaksValleysLut != null) {
                                    // (R10) Precomputed transform: raw short sample
                                    // -> final palette index in one lookup.
                                    color = noisePalette[peaksValleysLut[rawData & 0xFFFF]];
                                } else {
                                    float data = ((float) rawData) / ((float) Short.MAX_VALUE);
                                    if (renderSettings.mode == RenderSettings.RenderMode.NOISE_PEAKS_AND_VALLEYS) {
                                        data /= 0.75f;
                                        data = NoiseRouterData.peaksAndValleys(Math.min(1.0f, Math.max(-1.0f, data)));
                                    }
                                    final int idx = Math.min(1023, Math.max(0, 512 + (int) (data * 512)));
                                    color = noisePalette[idx];
                                }
                                // Isolines go on before the terrain overlay: on
                                // land they read as band boundaries; over water
                                // the tint damps them instead of drawing
                                // isotherms across open sea. Peaks & valleys
                                // displays peaksAndValleys(raw), a nonlinear
                                // transform, so bands of the raw weirdness would
                                // not line up with the colours; that mode gets
                                // no isolines rather than misplaced ones.
                                if (isolineBands > 0
                                        && renderSettings.mode != RenderSettings.RenderMode.NOISE_PEAKS_AND_VALLEYS) {
                                    color = valueGrid != null
                                            ? applyIsolinesFromGrid(color, valueGrid, gi, gj,
                                                    gridCols, gridRows, isolineBands)
                                            : applyIsolines(color, r.dataSection(), x, z,
                                                    quartStride, access, isolineBands);
                                }
                                if (noiseOverlay && r.heightSection() != null) {
                                    color = heightGrid != null
                                            ? applyNoiseOverlayFromGrid(color, heightGrid, gi, gj,
                                                    gridCols, gridRows, overlaySeaLevel)
                                            : applyNoiseOverlay(color, r.heightSection(), x, z,
                                                    quartStride, access, overlaySeaLevel);
                                }
                            }
                        }
                        default -> {
                        }
                    }

                    int w = Math.min(texWidth - texX, quartExpand);
                    int h = Math.min(texHeight - texZ, quartExpand);

                    // A covered, alpha-bearing field cell is written by the
                    // final pass even when its height is still unknown. End any
                    // pending base run here so it cannot cross a deferred cell.
                    if (deferredPaint) {
                        if (batchActive && batchEndZ > batchStartZ) {
                            int batchH = Math.min(texHeight - batchStartZ, batchEndZ - batchStartZ);
                            previewImg.fillRect(texX, batchStartZ, quartExpand, batchH, batchColor);
                        }
                        batchActive = false;
                    } else if (batchActive && color == batchColor && w == quartExpand && h == quartExpand) {
                        batchEndZ += quartExpand;
                    } else {
                        // Flush previous batch
                        if (batchActive && batchEndZ > batchStartZ) {
                            int batchH = Math.min(texHeight - batchStartZ, batchEndZ - batchStartZ);
                            previewImg.fillRect(texX, batchStartZ, quartExpand, batchH, batchColor);
                        }
                        // Start new batch
                        batchStartZ = texZ;
                        batchColor = color;
                        batchEndZ = texZ + h;
                        batchActive = true;
                    }

                    texZ += quartExpand;
                }
                // Flush remaining batch
                if (batchActive && batchEndZ > batchStartZ) {
                    int batchH = Math.min(texHeight - batchStartZ, batchEndZ - batchStartZ);
                    previewImg.fillRect(texX, batchStartZ, quartExpand, batchH, batchColor);
                }

                texX += quartExpand;
            }
            // Mark the section as painted at the version read before the
            // pass.  A worker that wrote during the pass bumps it again and
            // the next pass repaints this section.
            rasterVersions.put(dataSection, new RasterVersion(r.heightSection(),
                    versionAtPaintStart, heightVersionAtPaintStart));
        }
        if (heightFieldBuffer != null && heightFieldWidth > 0 && heightFieldHeight > 0) {
            applyHeightmapPostProcessing(quartExpand, texWidth, texHeight);
        }

    }

    /**
     * Initial pixels may be omitted only when the final field pass covers the
     * exact cell. A nonzero alpha guarantees shading cannot turn its colour
     * into the zero value skipped by that pass. Zero-alpha colours therefore
     * keep the original base write, as do small fields and texture-edge strips.
     */
    static boolean canDeferBasePaint(int color, int texX, int texY, int expand,
                                     int fieldWidth, int fieldHeight) {
        return expand > 0 && (color & 0xFF000000) != 0 && fieldWidth >= 2 && fieldHeight >= 2
                && texX >= 0 && texY >= 0 && texX % expand == 0 && texY % expand == 0
                && texX / expand < fieldWidth && texY / expand < fieldHeight;
    }

    private static short[] ensureNoiseGrid(short[] current, int size) {
        return current != null && current.length >= size ? current : new short[size];
    }

    /**
     * Grid-fed clone of {@link #applyNoiseOverlay}: the centre and its eight
     * neighbours come from the preloaded section grid, indices outside it are
     * unknown.  The access-window rule is preserved because the grid only
     * contains sample points of that window.
     */
    static int applyNoiseOverlayFromGrid(int color, short[] grid, int gi, int gj,
                                         int cols, int rows, int seaLevel) {
        final int index = gj * cols + gi;
        final int height = grid[index];
        if (height == NoiseTerrainOverlay.UNKNOWN_HEIGHT) {
            return color;
        }
        final int east = gi + 1 < cols ? grid[index + 1] : NoiseTerrainOverlay.UNKNOWN_HEIGHT;
        final int west = gi > 0 ? grid[index - 1] : NoiseTerrainOverlay.UNKNOWN_HEIGHT;
        final int south = gj + 1 < rows ? grid[index + cols] : NoiseTerrainOverlay.UNKNOWN_HEIGHT;
        final int north = gj > 0 ? grid[index - cols] : NoiseTerrainOverlay.UNKNOWN_HEIGHT;
        if (height >= seaLevel) {
            return NoiseTerrainOverlay.apply(color, height, east, west, south, north,
                    NoiseTerrainOverlay.UNKNOWN_HEIGHT, NoiseTerrainOverlay.UNKNOWN_HEIGHT,
                    NoiseTerrainOverlay.UNKNOWN_HEIGHT, NoiseTerrainOverlay.UNKNOWN_HEIGHT,
                    seaLevel);
        }
        final int northEast = gi + 1 < cols && gj > 0
                ? grid[index - cols + 1] : NoiseTerrainOverlay.UNKNOWN_HEIGHT;
        final int northWest = gi > 0 && gj > 0
                ? grid[index - cols - 1] : NoiseTerrainOverlay.UNKNOWN_HEIGHT;
        final int southEast = gi + 1 < cols && gj + 1 < rows
                ? grid[index + cols + 1] : NoiseTerrainOverlay.UNKNOWN_HEIGHT;
        final int southWest = gi > 0 && gj + 1 < rows
                ? grid[index + cols - 1] : NoiseTerrainOverlay.UNKNOWN_HEIGHT;
        return NoiseTerrainOverlay.apply(color, height, east, west, south, north,
                northEast, northWest, southEast, southWest, seaLevel);
    }

    /** Grid-fed clone of {@link #applyIsolines}. */
    static int applyIsolinesFromGrid(int color, short[] values, int gi, int gj,
                                     int cols, int rows, int bands) {
        final int index = gj * cols + gi;
        final short value = values[index];
        if (value == NoiseIsolines.UNKNOWN) {
            return color;
        }
        final int east = gi + 1 < cols ? values[index + 1] : NoiseIsolines.UNKNOWN;
        final int south = gj + 1 < rows ? values[index + cols] : NoiseIsolines.UNKNOWN;
        return NoiseIsolines.apply(color, value, east, south, bands);
    }

    /**
     * Applies the semantic terrain overlay to one noise-view sample.
     * <p>
     * Neighbour heights are only consulted inside the current section's
     * access window; across a section border the comparison is skipped rather
     * than reading a section this frame did not load. A {@code Short.MIN_VALUE}
     * neighbour means "not sampled yet" and never counts as land, so the
     * progressive fill does not draw a false coastline at the sampling frontier.
     * <p>
     * The four diagonal samples are only taken for water columns: they feed the
     * coast-line guard, which is the only consumer, while land relief shading
     * reads the orthogonal axes alone. Skipping them on land removes four
     * storage lookups from the majority of samples.
     * </p>
     */
    private static int applyNoiseOverlay(int color, PreviewSection heights, int x, int z,
                                         int quartStride, PreviewSection.AccessData access, int seaLevel) {
        final int height = heights.get(x, z);
        if (height == NoiseTerrainOverlay.UNKNOWN_HEIGHT) {
            return color;
        }
        final boolean eastIn = x + quartStride < access.maxX();
        final boolean westIn = x - quartStride >= access.minX();
        final boolean southIn = z + quartStride < access.maxZ();
        final boolean northIn = z - quartStride >= access.minZ();
        final int east = eastIn
                ? heights.get(x + quartStride, z)
                : NoiseTerrainOverlay.UNKNOWN_HEIGHT;
        final int west = westIn
                ? heights.get(x - quartStride, z)
                : NoiseTerrainOverlay.UNKNOWN_HEIGHT;
        final int south = southIn
                ? heights.get(x, z + quartStride)
                : NoiseTerrainOverlay.UNKNOWN_HEIGHT;
        final int north = northIn
                ? heights.get(x, z - quartStride)
                : NoiseTerrainOverlay.UNKNOWN_HEIGHT;
        if (height >= seaLevel) {
            // Land: relief shading only looks at the four orthogonal axes.
            return NoiseTerrainOverlay.apply(color, height, east, west, south, north,
                    NoiseTerrainOverlay.UNKNOWN_HEIGHT, NoiseTerrainOverlay.UNKNOWN_HEIGHT,
                    NoiseTerrainOverlay.UNKNOWN_HEIGHT, NoiseTerrainOverlay.UNKNOWN_HEIGHT,
                    seaLevel);
        }
        final int northEast = eastIn && northIn
                ? heights.get(x + quartStride, z - quartStride)
                : NoiseTerrainOverlay.UNKNOWN_HEIGHT;
        final int northWest = westIn && northIn
                ? heights.get(x - quartStride, z - quartStride)
                : NoiseTerrainOverlay.UNKNOWN_HEIGHT;
        final int southEast = eastIn && southIn
                ? heights.get(x + quartStride, z + quartStride)
                : NoiseTerrainOverlay.UNKNOWN_HEIGHT;
        final int southWest = westIn && southIn
                ? heights.get(x - quartStride, z + quartStride)
                : NoiseTerrainOverlay.UNKNOWN_HEIGHT;
        return NoiseTerrainOverlay.apply(color, height, east, west, south, north,
                northEast, northWest, southEast, southWest, seaLevel);
    }

    /**
     * Applies the isoline overlay to one noise-view sample.
     * <p>
     * Same access-window rule as the terrain overlay: a neighbour outside the
     * section this frame loaded, or one that has not been sampled yet, is
     * treated as unknown and cannot produce a line.
     * </p>
     */
    private static int applyIsolines(int color, PreviewSection data, int x, int z,
                                     int quartStride, PreviewSection.AccessData access, int bands) {
        final short value = data.get(x, z);
        if (value == NoiseIsolines.UNKNOWN) {
            return color;
        }
        final int east = x + quartStride < access.maxX()
                ? data.get(x + quartStride, z)
                : NoiseIsolines.UNKNOWN;
        final int south = z + quartStride < access.maxZ()
                ? data.get(x, z + quartStride)
                : NoiseIsolines.UNKNOWN;
        return NoiseIsolines.apply(color, value, east, south, bands);
    }

    private void applyHeightmapPostProcessing(int quartExpand, int texWidth, int texHeight) {
        final WorldPreviewConfig config = host.config();
        final boolean heightmapMode = host.renderSettings().mode == RenderSettings.RenderMode.HEIGHTMAP;
        final boolean biomeShading = host.renderSettings().mode == RenderSettings.RenderMode.BIOMES
                && biomeShadingEnabled();
        final boolean applyHillshade = heightmapMode ? config.enableHillshade : biomeShading;
        int fw = heightFieldWidth;
        int fh = heightFieldHeight;
        if (fw < 2 || fh < 2) return;

        byte[] shadeBuffer = null;
        final boolean ultra = biomeShading && config.biomeTerrainShadingQuality >= 3;
        final boolean palette = biomeShading && config.biomeTerrainPalette
                && host.workManager().hasWaterSea();
        final boolean wideShade = ultra || palette;
        if (applyHillshade) {
            if (hillshadeRenderer == null
                    || hillshadeAzimuth != config.hillshadeAzimuth
                    || hillshadeAltitude != config.hillshadeAltitude
                    || hillshadeAmbient != config.hillshadeAmbient
                    || hillshadeExaggeration != config.hillshadeExaggeration
                    || hillshadeUltraCache != wideShade) {
                // Ultra and the terrain palette keep the raw illumination range
                // (no Reinhard compression) and let steep slopes keep more of
                // their light: the heightmap view's tone-mapped 0.5 slope
                // weight left lit slopes only ~1% brighter than flat ground.
                hillshadeRenderer = new HillshadeRenderer(
                        config.hillshadeAzimuth, config.hillshadeAltitude,
                        config.hillshadeAmbient, config.hillshadeExaggeration,
                        wideShade ? 0.2f : 0.5f, !wideShade);
                hillshadeAzimuth = config.hillshadeAzimuth;
                hillshadeAltitude = config.hillshadeAltitude;
                hillshadeAmbient = config.hillshadeAmbient;
                hillshadeExaggeration = config.hillshadeExaggeration;
                hillshadeUltraCache = wideShade;
            }
            // Quality tiers change only the shading grid: the biome colours
            // stay at full raster resolution, and the relief is either
            // supersampled (Ultra), kept as-is (High), or sampled coarser and
            // expanded again (Medium/Low) before the blend.
            final int qualityFactor = biomeShading
                    ? Math.max(1, config.biomeTerrainShadingGridFactor()) : 1;
            int supersample = 1;
            if (biomeShading) {
                // Ultra must reach the texture's own resolution: a fixed 2x
                // only halves a 4-pixel quart cell and still reads as a
                // 4-pixel staircase.  quartExpand is the number of texels one
                // height cell covers, so it is exactly the factor needed.
                supersample = ultra
                        ? Math.max(1, quartExpand)
                        : Math.max(1, config.biomeTerrainShadingSupersample(quartExpand));
                if (palette) {
                    // The palette evaluates its colour once per height cell and
                    // expands that colour over the whole cell, so the shade is
                    // box-filtered back to the same grid anyway.  A full Ultra
                    // supersample buys only a smoother cell value at 16x the
                    // hillshade cost; 2x keeps cliffs soft at a quarter of it.
                    supersample = Math.min(2, supersample);
                }
            }
            while (supersample > 1
                    && (long) fw * fh * supersample * supersample > MAX_SUPERSAMPLED_CELLS) {
                supersample >>= 1;
            }
            if (supersample > 1) {
                shadeBuffer = renderSupersampledShade(supersample, fw, fh, quartExpand);
            } else if (qualityFactor <= 1) {
                final int size = fw * fh;
                if (hillshadeBuffer == null || hillshadeBuffer.length < size) {
                    hillshadeBuffer = new byte[size];
                }
                // Write the returned buffer back: render() only reuses the
                // caller's array when it is large enough, otherwise it allocates
                // a fresh one, so the field must track the array actually in use.
                hillshadeBuffer = hillshadeRenderer.render(heightFieldBuffer, fw, fh,
                        (float) quartExpand, hillshadeBuffer);
                shadeBuffer = hillshadeBuffer;
            } else {
                shadeBuffer = renderCoarseShade(qualityFactor, fw, fh, quartExpand);
            }
        }

        if (shadeBuffer != null) {
            final int yMin = host.dataProvider().yMin();
            final int seaLevel = host.workManager().seaLevel();
            final int quartStride = Math.max(1, host.renderSettings().quartStride());
            final float cellBlocks = 4f * quartStride;
            final boolean ultraTint = ultra && !palette && host.workManager().hasWaterSea();
            final int neutral = biomeShading ? hillshadeRenderer.neutralShade() : 128;
            final TerrainPalette.Lut terrainPalette = palette ? paletteLut(yMin, seaLevel) : null;
            if (shadeLut == null || shadeLutNeutral != neutral || shadeLutSymmetric != wideShade) {
                shadeLut = new HillshadeRenderer.ShadeLut(neutral, wideShade);
                shadeLutNeutral = neutral;
                shadeLutSymmetric = wideShade;
            }
            final HillshadeRenderer.ShadeLut blend = shadeLut;
            for (int fy = 0; fy < fh; fy++) {
                for (int fx = 0; fx < fw; fx++) {
                    int idx = fy * fw + fx;
                    int baseColor = heightFieldColors[idx];
                    if (baseColor == 0x00000000) continue;
                    // Biome shading: the sentinel means neither the estimate
                    // nor the exact scan has reached this cell; keep the flat
                    // biome colour instead of shading against a missing
                    // neighbour.
                    if (biomeShading && heightFieldBuffer[idx] == Short.MIN_VALUE) continue;
                    if (palette) {
                        final float slope = heightSlope(heightFieldBuffer, fx, fy, fw, fh, cellBlocks);
                        baseColor = terrainPalette.color(heightFieldBuffer[idx] + yMin, slope);
                    } else if (ultraTint) {
                        baseColor = applyUltraTerrainTint(baseColor, heightFieldBuffer,
                                fx, fy, fw, fh, yMin, seaLevel, cellBlocks);
                    }
                    heightFieldColors[idx] = blend.apply(baseColor, shadeBuffer[idx]);
                }
            }
        }

        if (heightmapMode && config.enableContours) {
            // Cached like hillshadeRenderer above: rebuild only when the
            // contour config changes instead of allocating a new renderer
            // (and re-deriving its intervals/alphas) on every heavy render.
            if (contourRenderer == null
                    || contourIntervalCache != config.contourInterval
                    || contourMinorLinesCache != config.contourMinorLines) {
                contourRenderer = new ContourRenderer(
                        config.contourInterval, config.contourMinorLines,
                        0xC08B4513, 0x608B6914);
                contourIntervalCache = config.contourInterval;
                contourMinorLinesCache = config.contourMinorLines;
            }
            contourRenderer.render(heightFieldBuffer, heightFieldColors, fw, fh);
        }

        // Generate contiguous rows once and transfer each visible nonzero run
        // in bulk. The sink keeps skipped zero cells and texture-edge strips,
        // and dithers in texture coordinates before converting ARGB to RGBA.
        pixelSink.write(previewImg, heightFieldColors, fw, fh, quartExpand, palette);
    }

    /**
     * Height-only palette tables for the current data provider / dimension.
     * Kept across passes; the key is the same pair that makes the static
     * palette computation reproducible, so no invalidation hook is needed.
     */
    private TerrainPalette.Lut paletteLut(int yMin, int seaLevel) {
        if (paletteLut == null || paletteLutYMin != yMin || paletteLutSeaLevel != seaLevel) {
            paletteLut = new TerrainPalette.Lut(yMin, yMin + 2047, seaLevel);
            paletteLutYMin = yMin;
            paletteLutSeaLevel = seaLevel;
        }
        return paletteLut;
    }

    /**
     * Hypsometric tint for the Ultra tier: snow above the snow line, rock on
     * steep slopes, deep blue below sea level.  This is what gives the biome
     * view a readable terrain silhouette without switching to the heightmap
     * palette; it is applied before the illumination so shaded snow still
     * darkens like the rest of the map.
     */
    private int applyUltraTerrainTint(int color, short[] heights, int fx, int fy,
                                      int fw, int fh, int yMin, int seaLevel, float cellBlocks) {
        final int rel = heights[fy * fw + fx];
        if (rel == Short.MIN_VALUE) {
            return color;
        }
        final int worldY = rel + yMin;
        final float slope = heightSlope(heights, fx, fy, fw, fh, cellBlocks);

        final float snow = smoothstep(seaLevel + 55f, seaLevel + 95f, worldY);
        final float rock = smoothstep(0.55f, 1.25f, slope) * (1f - snow * 0.65f);
        final float wet = worldY < seaLevel
                ? smoothstep(0f, 30f, seaLevel - worldY) : 0f;
        if (snow <= 0f && rock <= 0f && wet <= 0f) {
            return color;
        }

        int out = color;
        if (wet > 0f) {
            out = blendArgb(out, 0xFF1E3A66, wet * 0.60f);
        }
        if (rock > 0f) {
            out = blendArgb(out, 0xFF8C8C90, rock * 0.55f);
        }
        if (snow > 0f) {
            out = blendArgb(out, 0xFFF4F8FC, snow * 0.85f);
        }
        return out;
    }

    /** Central-difference surface gradient in blocks per block, 0 at holes. */
    private static float heightSlope(short[] heights, int fx, int fy,
                                     int fw, int fh, float cellBlocks) {
        final int xm = Math.max(0, fx - 1);
        final int xp = Math.min(fw - 1, fx + 1);
        final int ym = Math.max(0, fy - 1);
        final int yp = Math.min(fh - 1, fy + 1);
        float dx = 0f;
        float dz = 0f;
        if (xp > xm) {
            final short a = heights[fy * fw + xm];
            final short b = heights[fy * fw + xp];
            if (a != Short.MIN_VALUE && b != Short.MIN_VALUE) {
                dx = (b - a) / ((xp - xm) * cellBlocks);
            }
        }
        if (yp > ym) {
            final short a = heights[ym * fw + fx];
            final short b = heights[yp * fw + fx];
            if (a != Short.MIN_VALUE && b != Short.MIN_VALUE) {
                dz = (b - a) / ((yp - ym) * cellBlocks);
            }
        }
        return (float) Math.sqrt(dx * dx + dz * dz);
    }

    /** Straight alpha blend; the three colour lanes are moved independently. */
    private static int blendArgb(int base, int overlay, float t) {
        if (t <= 0f) {
            return base;
        }
        final float k = Math.min(1f, t);
        final int a = (base >>> 24) & 0xFF;
        final int c1 = (int) (((base >>> 16) & 0xFF) + (((overlay >>> 16) & 0xFF) - ((base >>> 16) & 0xFF)) * k);
        final int c2 = (int) (((base >>> 8) & 0xFF) + (((overlay >>> 8) & 0xFF) - ((base >>> 8) & 0xFF)) * k);
        final int c3 = (int) ((base & 0xFF) + ((overlay & 0xFF) - (base & 0xFF)) * k);
        return (a << 24) | (c1 << 16) | (c2 << 8) | c3;
    }

    private static float smoothstep(float edge0, float edge1, float x) {
        if (edge1 <= edge0) {
            return x < edge0 ? 0f : 1f;
        }
        final float t = Math.max(0f, Math.min(1f, (x - edge0) / (edge1 - edge0)));
        return t * t * (3f - 2f * t);
    }

    /**
     * Renders the biome-view hillshade on a grid {@code factor} times coarser
     * than the height field, then expands the shade values back to the field
     * resolution.  The biome colours themselves are untouched: only the relief
     * detail is sampled less often, which is what the quality tier trades for
     * a quadratic drop in shading cost.
     *
     * <p>A coarse cell takes the first sampled height inside its block.  A
     * block whose samples are all the no-data sentinel stays sentinel, so the
     * unsampled frontier still shades flat.</p>
     */
    private byte[] renderCoarseShade(int factor, int fw, int fh, int quartExpand) {
        final int sw = (fw + factor - 1) / factor;
        final int sh = (fh + factor - 1) / factor;
        final int coarseSize = sw * sh;
        if (shadingHeightBuffer == null || shadingHeightBuffer.length < coarseSize) {
            shadingHeightBuffer = new short[coarseSize];
        }
        for (int by = 0; by < sh; by++) {
            final int y0 = by * factor;
            final int y1 = Math.min(fh, y0 + factor);
            for (int bx = 0; bx < sw; bx++) {
                final int x0 = bx * factor;
                final int x1 = Math.min(fw, x0 + factor);
                short pick = Short.MIN_VALUE;
                search:
                for (int y = y0; y < y1; y++) {
                    final int row = y * fw;
                    for (int x = x0; x < x1; x++) {
                        final short h = heightFieldBuffer[row + x];
                        if (h != Short.MIN_VALUE) {
                            pick = h;
                            break search;
                        }
                    }
                }
                shadingHeightBuffer[by * sw + bx] = pick;
            }
        }

        if (shadingShadeBuffer == null || shadingShadeBuffer.length < coarseSize) {
            shadingShadeBuffer = new byte[coarseSize];
        }
        // The coarse sample spacing is factor times the full-resolution one,
        // so the gradient uses the matching block scale and a slope keeps the
        // same brightness.
        shadingShadeBuffer = hillshadeRenderer.render(shadingHeightBuffer, sw, sh,
                (float) quartExpand * factor, shadingShadeBuffer);
        final byte[] coarseShade = shadingShadeBuffer;

        final int fullSize = fw * fh;
        if (shadingUpscaleBuffer == null || shadingUpscaleBuffer.length < fullSize) {
            shadingUpscaleBuffer = new byte[fullSize];
        }
        for (int fy = 0; fy < fh; fy++) {
            final int coarseRow = (fy / factor) * sw;
            final int row = fy * fw;
            for (int fx = 0; fx < fw; fx++) {
                shadingUpscaleBuffer[row + fx] = coarseShade[coarseRow + fx / factor];
            }
        }
        return shadingUpscaleBuffer;
    }

    /**
     * Renders the biome-view hillshade on a grid {@code factor} times denser
     * than the height field (bilinear upsampling of the heights), then
     * averages the shade back to the field resolution.  This removes the
     * blocky relief at zoom levels where one sampled quart spans several
     * pixels, at the cost of a factor-squared larger shading pass.  A cell
     * touching the no-data sentinel copies its nearest valid sample, so the
     * unsampled frontier still shades flat instead of as a cliff.
     */
    private byte[] renderSupersampledShade(int factor, int fw, int fh, int quartExpand) {
        final int uw = fw * factor;
        final int uh = fh * factor;
        final int upSize = uw * uh;
        if (shadingHeightBuffer == null || shadingHeightBuffer.length < upSize) {
            shadingHeightBuffer = new short[upSize];
        }
        for (int oy = 0; oy < uh; oy++) {
            final int y0 = oy / factor;
            final int y1 = Math.min(y0 + 1, fh - 1);
            final float ty = (oy % factor) / (float) factor;
            final int row0 = y0 * fw;
            final int row1 = y1 * fw;
            final int outRow = oy * uw;
            for (int ox = 0; ox < uw; ox++) {
                final int x0 = ox / factor;
                final int x1 = Math.min(x0 + 1, fw - 1);
                final float tx = (ox % factor) / (float) factor;
                final short h00 = heightFieldBuffer[row0 + x0];
                final short h01 = heightFieldBuffer[row0 + x1];
                final short h10 = heightFieldBuffer[row1 + x0];
                final short h11 = heightFieldBuffer[row1 + x1];
                final short value;
                if ((h00 | h01 | h10 | h11) < 0) {
                    // No-data sentinel: take the nearest valid sample instead
                    // of interpolating the sentinel as a deep cliff.
                    if (h00 >= 0) {
                        value = h00;
                    } else if (h01 >= 0) {
                        value = h01;
                    } else if (h10 >= 0) {
                        value = h10;
                    } else {
                        value = h11;
                    }
                } else {
                    final float top = h00 + (h01 - h00) * tx;
                    final float bottom = h10 + (h11 - h10) * tx;
                    value = (short) Math.round(top + (bottom - top) * ty);
                }
                shadingHeightBuffer[outRow + ox] = value;
            }
        }

        if (shadingShadeBuffer == null || shadingShadeBuffer.length < upSize) {
            shadingShadeBuffer = new byte[upSize];
        }
        shadingShadeBuffer = hillshadeRenderer.render(shadingHeightBuffer, uw, uh,
                (float) quartExpand / factor, shadingShadeBuffer);
        final byte[] upShade = shadingShadeBuffer;

        final int fullSize = fw * fh;
        if (shadingUpscaleBuffer == null || shadingUpscaleBuffer.length < fullSize) {
            shadingUpscaleBuffer = new byte[fullSize];
        }
        final int area = factor * factor;
        for (int fy = 0; fy < fh; fy++) {
            final int outRow = fy * fw;
            final int upRowBase = fy * factor * uw;
            for (int fx = 0; fx < fw; fx++) {
                int sum = 0;
                final int upColBase = fx * factor;
                for (int j = 0; j < factor; j++) {
                    final int row = upRowBase + j * uw + upColBase;
                    for (int i = 0; i < factor; i++) {
                        sum += upShade[row + i] & 0xFF;
                    }
                }
                shadingUpscaleBuffer[outRow + fx] = (byte) ((sum + area / 2) / area);
            }
        }
        return shadingUpscaleBuffer;
    }

    // === Overlays ===

    void renderStructures(List<RenderHelper> renderData, GuiGraphicsExtractor guiGraphicsExtractor) {
        renderStructures(renderData, guiGraphicsExtractor, true);
    }

    /**
     * @param updateHoverGrid false on render-skip frames: the hover grid from
     *     the last heavy render is still valid, and re-adding the same
     *     structures every idle frame made the grid grow without bound.
     */
    void renderStructures(List<RenderHelper> renderData, GuiGraphicsExtractor guiGraphicsExtractor, boolean updateHoverGrid) {
        // Render-skip frames pass the cached list, which is null until the
        // first heavy render (and after invalidateRenderCache): nothing to draw.
        if (!host.config().sampleStructures || renderData == null) {
            return;
        }
        final RenderSettings renderSettings = host.renderSettings();
        final int texWidth = host.getTexWidth();
        final int texHeight = host.getTexHeight();

        // (R3) One viewport mapping for the whole pass: blockToTexture() used
        // to build a fresh ViewportMapping (+ ScaleSpec) per structure, and the
        // screen conversion below built yet another one per structure.
        final ViewportMapping map = currentMapping();

        // Draw structures
        //  - Do this in a separate RenderHelper loop to ensure that the biome data is overwritten
        for (RenderHelper r : renderData) {
            for (PreviewSection.PreviewStruct structure : r.structureSection().structures()) {
                short id = structure.structureId();
                // Guard against invalid structure IDs from stale storage data
                if (id < 0 || id >= structureIcons.length || id >= structureItems.length || id >= structureRenderInfoMap.length) {
                    continue;
                }
                // (R3) Inlined blockToTexture(structure.center()) on the hoisted
                // mapping — identical world->texel math, no per-structure mapping.
                final TextureCoordinate texCenter = new TextureCoordinate(
                        map.worldToTextureX(structure.center().getX()),
                        map.worldToTextureZ(structure.center().getZ())
                );
                IconData iconData = structureIcons[id];
                NativeImage icon = iconData.img;
                DynamicTexture iconTexture = iconData.texture;
                ItemStack item = structureItems[id];
                boolean hasItem = item != null && !item.isEmpty();
                if (icon == null && !hasItem) {
                    continue;
                }
                if (icon == null) {
                    icon = dummyIcon;
                }

                // Check if visible
                final int xMin = -(icon.getWidth() / 2);
                final int xMax = (icon.getWidth() / 2) + 1 + texWidth;
                final int zMin = -(icon.getHeight() / 2);
                final int zMax = (icon.getHeight() / 2) + 1 + texHeight;
                if (texCenter.x() < xMin || texCenter.z() < zMin || texCenter.x() > xMax || texCenter.z() > zMax) {
                    continue;
                }

                // Every heavy pass clears and recounts structures independently
                // of the base map; cached frames never accumulate counts.
                if (updateHoverGrid && id >= 0 && id < workingVisibleStructures.length) {
                    workingVisibleStructures[id] += 1;
                }

                // Do not render hidden structures, but still count them
                if (!structureRenderInfoMap[id].show() || renderSettings.hideAllStructures) {
                    continue;
                }

                // Render icon / item
                // texCenter/texStart are in texture-pixel space; convert via ViewportMapping
                final int texStartX = texCenter.x() - (icon.getWidth() / 2);
                final int texStartZ = texCenter.z() - (icon.getHeight() / 2);

                // (R3) Reuses the mapping hoisted at the head of this method.
                final int rXMin = map.textureToScreenX(texStartX, host.getX());
                final int rZMin = map.textureToScreenZ(texStartZ, host.getY());
                final int rXMax = map.textureToScreenXCeil(texStartX + icon.getWidth(), host.getX());
                final int rZMax = map.textureToScreenZCeil(texStartZ + icon.getHeight(), host.getY());

                final int itemX;
                final int itemZ;
                if (hasItem) {
                    // Items are always 16 GUI pixels; center on texCenter in GUI space
                    itemX = map.textureToScreenXRound(texCenter.x(), host.getX()) - 8;
                    itemZ = map.textureToScreenZRound(texCenter.z(), host.getY()) - 8;
                    renderStructureItem(guiGraphicsExtractor, item, itemX, itemZ);
                } else {
                    itemX = rXMin;
                    itemZ = rZMin;
                    if (iconTexture != null) {
                        renderStructureTexture(guiGraphicsExtractor, iconTexture, rXMin, rZMin, rXMax, rZMax);
                    }
                }

                if (updateHoverGrid) {
                    if (hasItem) {
                        // Drawn at a fixed 16 GUI pixels, not at the icon
                        // texture size: register the box the player sees.
                        host.hoverInspector.putStructEntryGui(itemX, itemZ, ITEM_ICON_GUI_SIZE, structure);
                    } else {
                        host.hoverInspector.putStructEntry(
                                texCenter.x(),
                                texCenter.z(),
                                icon.getWidth(),
                                icon.getHeight(),
                                structure
                        );
                    }
                }
            }
        }
    }

    /** Device-free dispatch seam; renderStructures owns selection and geometry. */
    void renderStructureItem(GuiGraphicsExtractor graphics, ItemStack item, int x, int y) {
        graphics.item(item, x, y);
    }

    void renderStructureTexture(GuiGraphicsExtractor graphics, DynamicTexture texture,
                                int x0, int y0, int x1, int y1) {
        WorldPreviewClient.renderTexture(graphics, texture, x0, y0, x1, y1);
    }

    void renderSpawnPin(GuiGraphicsExtractor guiGraphicsExtractor) {
        BlockPos pinPos = host.spawnPinPos();
        if (pinPos == null) return;
        renderStickyIcon(guiGraphicsExtractor, playerIcon, pinPos);
    }

    void renderPlayerAndSpawn(GuiGraphicsExtractor guiGraphicsExtractor) {
        if (!host.config().showPlayer) {
            return;
        }

        PreviewDisplayDataProvider.PlayerData playerData =
                host.dataProvider().getPlayerData(host.minecraft().getUser().getProfileId());
        if (playerData.currentPos() != null) {
            renderStickyIcon(guiGraphicsExtractor, playerIcon, playerData.currentPos());
        }
        if (playerData.spawnPos() != null) {
            renderStickyIcon(guiGraphicsExtractor, spawnIcon, playerData.spawnPos());
        }
    }

    /**
     * Render the player and spawn icons in double the size
     */
    private void renderStickyIcon(GuiGraphicsExtractor guiGraphicsExtractor, IconData iconData, BlockPos pos) {
        final Minecraft minecraft = host.minecraft();
        final double guiScale = minecraft.getWindow().getGuiScale();
        final NativeImage icon = iconData.img;
        final int texWidth = host.getTexWidth();
        final int texHeight = host.getTexHeight();

        // (R3) Inlined blockToTexture(pos) on a single hoisted mapping instead
        // of allocating one inside blockToTexture; same clamping as before.
        final ViewportMapping map = currentMapping();
        final TextureCoordinate texCenter = new TextureCoordinate(
                Math.max(0, Math.min(texWidth, map.worldToTextureX(pos.getX()))),
                Math.max(0, Math.min(texHeight, map.worldToTextureZ(pos.getZ())))
        );

        // Render icon at double size — tex coords are texture-pixel space; convert to GUI
        final int texStartX = texCenter.x() - icon.getWidth();
        final int texStartZ = texCenter.z() - icon.getHeight();

        final int rXMin = host.getX() + (int) Math.floor(texStartX / guiScale);
        final int rZMin = host.getY() + (int) Math.floor(texStartZ / guiScale);
        final int rXMax = host.getX() + (int) Math.ceil((texStartX + icon.getWidth() * 2) / guiScale);
        final int rZMax = host.getY() + (int) Math.ceil((texStartZ + icon.getHeight() * 2) / guiScale);

        WorldPreviewClient.renderTexture(guiGraphicsExtractor, iconData.texture, rXMin, rZMin, rXMax, rZMax);
    }

    // === Visible-count reporting ===

    /**
     * Pushes updated visible biome/structure counts to the sidebar lists.
     * Fast path: if updateTexture didn't modify any biome counts this
     * frame, skip the O(N) array scan entirely.
     */
    void biomesChanged() {
        if (!biomeCountsDirty) {
            return;
        }

        // Quick check: if nothing changed since last frame, skip the expensive
        // map creation and comparison entirely.  We compare the raw arrays
        // directly because they are always the same length and a simple
        // reference-equality / content check is far cheaper than building
        // new Short2LongOpenHashMap objects every frame.
        boolean biomesChanged = false;
        boolean structuresChanged = false;

        // Only build new maps if the working arrays actually differ from what
        // we last reported.  This avoids creating Short2LongOpenHashMap
        // objects (and their internal hash tables) every single frame when the
        // user is not scrolling.
        if (visibleBiomes.size() == 0) {
            // Need to check if any biomes are now visible
            for (short i = 0; i < workingVisibleBiomes.length; ++i) {
                if (workingVisibleBiomes[i] > 0) { biomesChanged = true; break; }
            }
        } else {
            // Quick size check first, then content check
            int visibleCount = 0;
            for (short i = 0; i < workingVisibleBiomes.length; ++i) {
                if (workingVisibleBiomes[i] > 0) visibleCount++;
            }
            biomesChanged = (visibleCount != visibleBiomes.size());
            if (!biomesChanged) {
                // Same count — verify values match
                for (short i = 0; i < workingVisibleBiomes.length; ++i) {
                    if (workingVisibleBiomes[i] > 0) {
                        long prev = visibleBiomes.get(i);
                        if (prev != workingVisibleBiomes[i]) {
                            biomesChanged = true;
                            break;
                        }
                    }
                }
            }
        }

        if (visibleStructures.size() == 0) {
            for (short i = 0; i < workingVisibleStructures.length; ++i) {
                if (workingVisibleStructures[i] > 0) { structuresChanged = true; break; }
            }
        } else {
            int visibleCount = 0;
            for (short i = 0; i < workingVisibleStructures.length; ++i) {
                if (workingVisibleStructures[i] > 0) visibleCount++;
            }
            structuresChanged = (visibleCount != visibleStructures.size());
            if (!structuresChanged) {
                for (short i = 0; i < workingVisibleStructures.length; ++i) {
                    if (workingVisibleStructures[i] > 0) {
                        long prev = visibleStructures.get(i);
                        if (prev != workingVisibleStructures[i]) {
                            structuresChanged = true;
                            break;
                        }
                    }
                }
            }
        }

        if (biomesChanged) {
            Short2LongMap tempBiomesSet = new Short2LongOpenHashMap(workingVisibleBiomes.length);
            for (short i = 0; i < workingVisibleBiomes.length; ++i) {
                if (workingVisibleBiomes[i] > 0) {
                    tempBiomesSet.put(i, workingVisibleBiomes[i]);
                }
            }
            host.dataProvider().onVisibleBiomesChanged(tempBiomesSet);
            visibleBiomes = tempBiomesSet;
        }

        if (structuresChanged) {
            Short2LongMap tempStructuresSet = new Short2LongOpenHashMap(workingVisibleStructures.length);
            for (short i = 0; i < workingVisibleStructures.length; ++i) {
                if (workingVisibleStructures[i] > 0) {
                    tempStructuresSet.put(i, workingVisibleStructures[i]);
                }
            }
            host.dataProvider().onVisibleStructuresChanged(tempStructuresSet);
            visibleStructures = tempStructuresSet;
        }
    }

    // === Color helpers ===

    private static int textureColor(int orig) {
        // MC 1.21.6+: NativeImage stores pixels in ARGB format (not ABGR as in 1.21).
        // Only add full alpha; do NOT swap R and B channels.
        return orig | (0xFF << 24);
    }

    private static int highlightColor(int orig) {
        int R = (orig >> 0) & 0xFF;
        int G = (orig >> 8) & 0xFF;
        int B = (orig >> 16) & 0xFF;

        final int diff = ((R + G + B) / 3) > 200 ? -100 : 100;

        R += diff;
        G += diff;
        B += diff;
        R = Math.max(Math.min(R, 255), 0);
        G = Math.max(Math.min(G, 255), 0);
        B = Math.max(Math.min(B, 255), 0);
        return (0xFF << 24) | (B << 16) | (G << 8) | R;
    }

    private static int grayScale(int orig) {
        int R = (orig >> 0) & 0xFF;
        int G = (orig >> 8) & 0xFF;
        int B = (orig >> 16) & 0xFF;

        final int gray = Math.max(32, Math.min(256 - 32, (R + G + B) / 3));
        return (0xFF << 24) | (gray << 16) | (gray << 8) | gray;
    }
}
