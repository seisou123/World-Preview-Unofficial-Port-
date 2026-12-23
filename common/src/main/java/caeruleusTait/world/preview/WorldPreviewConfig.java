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
    /** Prefill provisional height values before the exact scan; never an exact completion. */
    public boolean surfaceEstimateFill = true;
    /** Opt-in approximate hover/measure heights when the exact height layer is disabled. */
    public boolean surfaceEstimateBiomeView = false;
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
