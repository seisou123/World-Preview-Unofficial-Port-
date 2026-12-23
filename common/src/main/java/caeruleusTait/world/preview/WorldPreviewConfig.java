// Modified from original World Preview (https://modrinth.com/mod/world-preview).
// See CHANGES.md for details.
package caeruleusTait.world.preview;

import java.util.ArrayList;
import java.util.List;

public class WorldPreviewConfig {

    public int configVersion = 4;
    public List<String> savedSeeds = new ArrayList<>();

    // Analysis defaults. Older config files may omit these fields.
    public int analysisDefaultSampleStep = 1;
    public long analysisMaxRegionBlocks = 4_000_000L;

    public boolean showInPauseMenu = true;
    public boolean showPlayer = true;
    public boolean showControls = true;
    public boolean showFrameTime = false;
    public boolean showMinimap = false;
    public boolean showStatistics = false;
    public boolean showCoordinates = false;
    public boolean showBiomeCounts = false;
    public boolean showAnalysisButton = true;
    public boolean showSeedSearchButton = true;
    public int searchMinAreaPercent = 0;
    public int searchMaxDistance = 0;
    public boolean scrollWheelZooms = true;
    // Drag-time coarse sampling: while the map is dragged, the biome layer
    // samples one quart-column per chunk and the detail layers wait for
    // release; the coarse fill is refined in place on release.
    public boolean dragDownsamples = true;
    public boolean openAtPlayer = false;
    public boolean hoverNoiseValues = false;
    public boolean enablePreload = true;
    public boolean preloadOnlyWhenIdle = true;
    public int preloadRadius = 128;
    public boolean buildFullVertChunk = false;
    public boolean backgroundSampleVertChunk = false;
    public boolean sampleStructures = false;
    public boolean sampleHeightmap = false;
    public boolean sampleIntersections = false;
    public boolean storeNoiseSamples = false;
    public boolean usePerNoiseTypeGradients = true;
    /**
     * Opt-in: tint water and outline coastlines on the noise views, using the
     * heightmap channel as a terrain reference. Has no effect unless the
     * heightmap layer is sampled (it is sampled automatically while this is on).
     */
    public boolean noiseTerrainOverlay = false;
    /**
     * Opt-in: draw isolines on the noise views. The colour ramp stays smooth;
     * thin lines mark where the displayed parameter crosses each band boundary,
     * so the band structure is readable again. Purely a display option over the
     * already-sampled noise data.
     */
    public boolean noiseIsolines = false;
    /** Number of bands the isolines split each noise field into. */
    public int noiseIsolineBands = 8;
    public int heightmapMinY = 32;
    public int heightmapMaxY = 255;
    public boolean onlySampleInVisualRange = true;
    /**
     * Opt-in: prefill the height channel with the router's cheap surface
     * estimate ({@code preliminarySurfaceLevel}) while the exact Y scan is
     * still running, so the heightmap view and the noise-view terrain overlay
     * show relief instead of empty space during the first seconds.
     *
     * <p>The estimate is a bound, not the surface: it is quantised to the noise
     * cell height and can be off by tens of blocks at cliffs.  Every column is
     * overwritten by the exact scan; this only changes what an intermediate
     * frame looks like.  Has no effect unless a height layer is wanted
     * ({@code sampleHeightmap}, {@code noiseTerrainOverlay} or the terrain
     * palette), the
     * biome-view estimate is on ({@link #surfaceEstimateBiomeView}), or
     * biome terrain shading is on ({@link #biomeTerrainShading}).</p>
     */
    public boolean surfaceEstimateFill = true;
    /**
     * Opt-in: also run the surface-estimate prefiller when no height layer is
     * sampled, i.e. for the default biome view.
     *
     * <p>Without terrain shading this pass does not change the biome
     * texture: it fills the height channel behind the hover, measure and
     * coordinate readouts.  With no height layer on, the exact scan never
     * runs over these chunks, so the readings stay approximate; the estimate
     * is a bound on the surface and can be off by tens of blocks at cliffs.
     * Off by default because it spends one cheap sampling pass over the
     * viewport for those readouts.</p>
     *
     * <p>Requires {@link #surfaceEstimateFill}.  Has no effect while
     * {@code sampleHeightmap} or {@code noiseTerrainOverlay} is on: the
     * estimate already runs for those, and the exact scan replaces it.</p>
     */
    public boolean surfaceEstimateBiomeView = false;
    /**
     * Opt-in: shade the biome view with the same simulated sun illumination
     * as the heightmap view, using the height channel as the terrain
     * reference.  Biome colours are multiplied by the hillshade brightness;
     * the hillshade azimuth/altitude/ambient/exaggeration settings are shared.
     *
     * <p>The height source is a sampled height layer when one is on, otherwise
     * the biome-view surface estimate: enabling this setting also enables the
     * estimate pass (when {@link #surfaceEstimateFill} allows it).  Off by
     * default because it changes the biome map's colours; without any height
     * source the setting has no effect.</p>
     */
    public boolean biomeTerrainShading = false;
    /**
     * Relief detail for {@link #biomeTerrainShading}: {@code 1} samples every
     * second height cell for the sun shading, {@code 2} the full sampled
     * height field, and {@code 3} one shading sample per texture pixel with
     * the raw (wide) light range.  Biome colours keep their full resolution
     * at every tier; only the relief detail changes, which cuts the shading
     * cost quadratically on the lower tier and multiplies it on the top one.
     * Values below 1 are migrated to 1: the old 0 (fourth-cell) tier is gone.
     */
    public int biomeTerrainShadingQuality = 2;
    /**
     * Opt-in: replace the biome colours with a height-based terrain palette
     * (water depth, sand, grass, rock, snow) and a per-pixel dither, so the
     * biome view reads as a terrain map.  Independent of
     * {@link #biomeTerrainShading} (either switch enables the terrain mode);
     * the shading-quality tier controls only the relief resolution.
     *
     * <p>The palette paints absolute elevation, so it samples the exact height
     * layer rather than the surface estimate: that estimate is a lower bound
     * and would put most lowland below sea level, which renders forests as
     * water.  Off by default because it stops the map from showing biome
     * colours.</p>
     */
    public boolean biomeTerrainPalette = false;
    /**
     * Reuse the dummy preview runtime (temp world, pack repository, resource
     * manager and loaded server resources) when the datapack set, pack
     * selection and feature flags are unchanged.  This skips the server
     * resource reload on every setup after the first, which is the slow part
     * of opening the map.  Turn off if a mod keeps state in the reload result
     * that must be rebuilt for each preview.
     */
    public boolean cachePreviewRuntime = true;
    /**
     * Run the GPU-accelerated sampling passes (OpenGL compute) when a
     * compatible device is found. Results are identical to the CPU paths,
     * which run automatically when there is no usable device or the world's
     * generator is not supported. Off forces the CPU paths, e.g. on a
     * misbehaving driver.
     */
    public boolean gpuAcceleration = true;
    public boolean cacheInGame = true;
    public boolean cacheInNew = false;
    public boolean enableCompression = true;
    public String colorMap = "world_preview:inferno";

    // Spawn override: when the player sets a spawn pin on the preview map,
    // these coordinates are stored and applied when the world is created.
    public boolean spawnOverrideEnabled = false;
    public int spawnOverrideX = 0;
    public int spawnOverrideZ = 0;

    // Hillshade rendering settings
    public boolean enableHillshade = false;
    public float hillshadeAzimuth = 315f;
    public float hillshadeAltitude = 45f;
    public float hillshadeAmbient = 0.3f;
    public float hillshadeExaggeration = 1.0f;

    // Contour line settings (preview page)
    public boolean enableContours = false;
    public int contourInterval = 10;
    public boolean contourMinorLines = true;

    // Compatibility configuration
    public boolean autoDetectMods = true;
    public List<String> disabledCompatMods = new ArrayList<>();
    public String activeCompatProfile = "auto";

    private int numThreads = Math.max(Runtime.getRuntime().availableProcessors() - 1, 1);

    public int numThreads() {
        return numThreads;
    }

    public void setNumThreads(int numThreads) {
        this.numThreads = Math.max(1, Math.min(Runtime.getRuntime().availableProcessors(), numThreads));
    }

    public static WorldPreviewConfig defaults() {
        return new WorldPreviewConfig();
    }

    public WorldPreviewConfig copy() {
        WorldPreviewConfig copy = new WorldPreviewConfig();
        copy.apply(this);
        return copy;
    }

    public void apply(WorldPreviewConfig source) {
        if (source == null) {
            throw new IllegalArgumentException("source");
        }
        configVersion = source.configVersion;
        savedSeeds = source.savedSeeds == null ? new ArrayList<>() : new ArrayList<>(source.savedSeeds);
        analysisDefaultSampleStep = source.analysisDefaultSampleStep;
        analysisMaxRegionBlocks = source.analysisMaxRegionBlocks;
        showInPauseMenu = source.showInPauseMenu;
        showPlayer = source.showPlayer;
        showControls = source.showControls;
        showFrameTime = source.showFrameTime;
        showMinimap = source.showMinimap;
        showStatistics = source.showStatistics;
        showCoordinates = source.showCoordinates;
        showBiomeCounts = source.showBiomeCounts;
        showAnalysisButton = source.showAnalysisButton;
        showSeedSearchButton = source.showSeedSearchButton;
        searchMinAreaPercent = source.searchMinAreaPercent;
        searchMaxDistance = source.searchMaxDistance;
        scrollWheelZooms = source.scrollWheelZooms;
        dragDownsamples = source.dragDownsamples;
        openAtPlayer = source.openAtPlayer;
        hoverNoiseValues = source.hoverNoiseValues;
        enablePreload = source.enablePreload;
        preloadOnlyWhenIdle = source.preloadOnlyWhenIdle;
        preloadRadius = source.preloadRadius;
        buildFullVertChunk = source.buildFullVertChunk;
        backgroundSampleVertChunk = source.backgroundSampleVertChunk;
        sampleStructures = source.sampleStructures;
        sampleHeightmap = source.sampleHeightmap;
        surfaceEstimateFill = source.surfaceEstimateFill;
        surfaceEstimateBiomeView = source.surfaceEstimateBiomeView;
        biomeTerrainShading = source.biomeTerrainShading;
        biomeTerrainShadingQuality = source.biomeTerrainShadingQuality;
        biomeTerrainPalette = source.biomeTerrainPalette;
        cachePreviewRuntime = source.cachePreviewRuntime;
        gpuAcceleration = source.gpuAcceleration;
        sampleIntersections = source.sampleIntersections;
        storeNoiseSamples = source.storeNoiseSamples;
        usePerNoiseTypeGradients = source.usePerNoiseTypeGradients;
        noiseTerrainOverlay = source.noiseTerrainOverlay;
        noiseIsolines = source.noiseIsolines;
        noiseIsolineBands = source.noiseIsolineBands;
        heightmapMinY = source.heightmapMinY;
        heightmapMaxY = source.heightmapMaxY;
        onlySampleInVisualRange = source.onlySampleInVisualRange;
        cacheInGame = source.cacheInGame;
        cacheInNew = source.cacheInNew;
        enableCompression = source.enableCompression;
        colorMap = source.colorMap;
        spawnOverrideEnabled = source.spawnOverrideEnabled;
        spawnOverrideX = source.spawnOverrideX;
        spawnOverrideZ = source.spawnOverrideZ;
        enableHillshade = source.enableHillshade;
        hillshadeAzimuth = source.hillshadeAzimuth;
        hillshadeAltitude = source.hillshadeAltitude;
        hillshadeAmbient = source.hillshadeAmbient;
        hillshadeExaggeration = source.hillshadeExaggeration;
        enableContours = source.enableContours;
        contourInterval = source.contourInterval;
        contourMinorLines = source.contourMinorLines;
        autoDetectMods = source.autoDetectMods;
        disabledCompatMods = source.disabledCompatMods == null
                ? new ArrayList<>() : new ArrayList<>(source.disabledCompatMods);
        activeCompatProfile = source.activeCompatProfile;
        setNumThreads(source.numThreads);
    }

    /**
     * Grid downsample factor for the biome-view relief shading: 1 = the full
     * sampled height field, 2 = every second sample.
     */
    public int biomeTerrainShadingGridFactor() {
        return biomeTerrainShadingQuality <= 1 ? 2 : 1;
    }

    /**
     * Supersample factor for the biome-view relief shading. The top tier
     * shades one sample per texture pixel, i.e. exactly the number of texels
     * one height cell covers; High and below use the field as-is.
     */
    public int biomeTerrainShadingSupersample(int quartExpand) {
        return biomeTerrainShadingQuality >= 3 ? Math.max(1, quartExpand) : 1;
    }

    public WorldPreviewConfig normalized() {
        WorldPreviewConfig normalized = copy();
        normalized.savedSeeds.removeIf(seed -> seed == null);
        normalized.analysisDefaultSampleStep = Math.max(1, Math.min(256, normalized.analysisDefaultSampleStep));
        normalized.analysisMaxRegionBlocks = Math.max(1L, Math.min(4_000_000L, normalized.analysisMaxRegionBlocks));
        normalized.preloadRadius = Math.max(0, normalized.preloadRadius);
        normalized.searchMinAreaPercent = Math.max(0, Math.min(100, normalized.searchMinAreaPercent));
        normalized.searchMaxDistance = Math.max(0, normalized.searchMaxDistance);
        normalized.hillshadeAzimuth = Math.max(0f, Math.min(360f, normalized.hillshadeAzimuth));
        normalized.hillshadeAltitude = Math.max(0f, Math.min(90f, normalized.hillshadeAltitude));
        normalized.hillshadeAmbient = Math.max(0f, Math.min(1f, normalized.hillshadeAmbient));
        normalized.hillshadeExaggeration = Math.max(0.1f, Math.min(5f, normalized.hillshadeExaggeration));
        normalized.biomeTerrainShadingQuality = Math.max(1, Math.min(3, normalized.biomeTerrainShadingQuality));
        normalized.contourInterval = Math.max(1, Math.min(64, normalized.contourInterval));
        if (normalized.heightmapMinY > normalized.heightmapMaxY) {
            int min = normalized.heightmapMinY;
            normalized.heightmapMinY = normalized.heightmapMaxY;
            normalized.heightmapMaxY = min;
        }
        if (normalized.colorMap == null || normalized.colorMap.isBlank()) {
            normalized.colorMap = defaults().colorMap;
        }
        if (normalized.disabledCompatMods == null) {
            normalized.disabledCompatMods = new ArrayList<>();
        }
        if (normalized.activeCompatProfile == null || normalized.activeCompatProfile.isBlank()) {
            normalized.activeCompatProfile = "auto";
        }
        normalized.setNumThreads(normalized.numThreads);
        return normalized;
    }

    public void validate() {
        if (savedSeeds == null
                || analysisDefaultSampleStep < 1 || analysisDefaultSampleStep > 256
                || analysisMaxRegionBlocks < 1 || analysisMaxRegionBlocks > 4_000_000L
                || preloadRadius < 0 || heightmapMinY > heightmapMaxY
                || colorMap == null || colorMap.isBlank()
                || activeCompatProfile == null || activeCompatProfile.isBlank()
                || disabledCompatMods == null || numThreads < 1) {
            throw new IllegalArgumentException("Invalid world preview config");
        }
    }
}
