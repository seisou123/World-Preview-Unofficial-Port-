// Modified from original World Preview (https://modrinth.com/mod/world-preview).
// See CHANGES.md for details.
package caeruleusTait.world.preview.backend.storage;

import caeruleusTait.world.preview.RenderSettings;
import caeruleusTait.world.preview.WorldPreview;
import caeruleusTait.world.preview.WorldPreviewConfig;
import net.minecraft.SharedConstants;
import net.minecraft.resources.Identifier;
import org.jetbrains.annotations.Nullable;

import java.nio.file.Path;
import java.util.Objects;

/**
 * Preview disk-cache helpers.
 * <p>
 * Uses a zip container with a single {@code bin} entry holding a non-Java-serialization
 * binary payload (see {@link PreviewStorage#writeBinary} / {@link PreviewStorage#readBinary}).
 * CACHE_FORMAT_VERSION 2 rejects legacy Java-serialized caches.
 */
public interface PreviewStorageCacheManager {

    /** Bumped to 2 when Java serialization cache I/O was disabled for safety.
     *  Bumped to 3 when the cache key gained world identity + sampling config
     *  components (old v2 caches cannot prove which world they belong to).
     *  Bumped to 4 when the height-range key components became lossless
     *  (offset-biased 10-bit fields that can represent negative Y) and the
     *  {@code onlySampleInVisualRange} flag joined the key; v3 keys clamped the
     *  range to 0..255 (colliding -64 with 0 and anything above 255 with 255)
     *  and dropped the flag, so two different height-sampling configs could
     *  share a filename.  Payload format unchanged.
     *  Bumped to 5 when unsampled height columns started publishing the
     *  {@link Short#MIN_VALUE} sentinel instead of leaving them to read back a
     *  neighbouring column's height.  v4 payloads stored those cells with a
     *  flood value that is indistinguishable from a real sample, so reusing them
     *  would keep the artefacts this version removes. */
    int CACHE_FORMAT_VERSION = 5;

    /** Zip entry name for the binary payload. */
    String CACHE_ZIP_ENTRY = "bin";

    /** Bounded/coalescing daemon writer; work retains storage/path, never a screen. */
    PreviewCacheIo CACHE_IO = PreviewCacheIo.background();

    /**
     * Offers a pure I/O write to the shared bounded/coalescing writer. The
     * manager parameter is retained only for source compatibility, never queued.
     *
     * <p>The caller must resolve {@code outFile} before calling this, while the
     * path's context (config dir / level storage) is still valid. A null path
     * means the cache identity is unavailable and no job is submitted.
     */
    static void writeCacheAsync(PreviewStorageCacheManager manager, PreviewStorage storage, @Nullable Path outFile) {
        if (outFile == null) return;
        // Keep the existing caller API, but do not retain manager (often the
        // whole screen graph) in queued work. Rejected writes stay dirty.
        CACHE_IO.submit(storage, outFile);
    }

    PreviewStorage loadPreviewStorage(long seed, int yMin, int yMax);

    void storePreviewStorage(long seed, PreviewStorage storage);

    Path cacheDir();

    /** Runtime-only shape of the data, not the render magnification. */
    record SamplingShape(@Nullable Identifier dimension, RenderSettings.SamplerType sampler, int stride,
                         long flags, int minHeight, int maxHeight) {
        static SamplingShape capture(RenderSettings settings, WorldPreviewConfig config) {
            return new SamplingShape(settings.dimension, settings.samplerType, settings.quartStride(),
                    configSamplingFlags(config), config.heightmapMinY, config.heightmapMaxY);
        }

        PreviewBlock.Layout layout() {
            return new PreviewBlock.Layout(stride, (flags & (1L << 16)) != 0);
        }
    }

    /** Bound once when opening a storage, including a miss at this known path. */
    record CacheTarget(long seed, Path path, SamplingShape shape) {
        public CacheTarget {
            path = path.toAbsolutePath().normalize();
            Objects.requireNonNull(shape);
        }
    }

    default @Nullable CacheTarget cacheTarget(long seed) {
        final String identity = usableCacheIdentityKey();
        if (identity == null) return null;
        final WorldPreview preview = WorldPreview.get();
        final RenderSettings settings = preview.renderSettings();
        final var shape = SamplingShape.capture(settings, preview.cfg());
        final String compat = cacheFileCompatPart(identity, shape, settings.pixelsPerChunk());
        return new CacheTarget(seed, cacheDir().resolve(seed + "-" + compat + ".zip"), shape);
    }

    /** Returns no path when ownership cannot be established, without resolving the cache directory. */
    default @Nullable Path cacheFilePath(long seed) {
        final var target = cacheTarget(seed);
        return target == null ? null : target.path();
    }

    default void storeBoundPreviewStorage(long seed, PreviewStorage storage) {
        final WorldPreview preview = WorldPreview.get();
        if (preview == null || preview.renderSettings() == null || preview.cfg() == null) return;
        var shape = SamplingShape.capture(preview.renderSettings(), preview.cfg());
        writeCacheAsync(this, storage, storage.cacheWritePath(seed, shape));
    }

    /** Live identity, or null when no context is available. */
    default @Nullable String cacheIdentityKey() {
        final WorldPreview worldPreview = WorldPreview.get();
        final var manager = worldPreview != null ? worldPreview.workManager() : null;
        final var context = manager != null ? manager.worldgenContext() : null;
        final var identity = context != null ? context.identity() : null;
        return identity != null ? identity.shortKey() : null;
    }

    /** Legacy compatibility part; use {@link #cacheFilePath(long)} for disk access. */
    default String cacheFileCompatPart() {
        final String identity = usableCacheIdentityKey();
        final WorldPreview preview = WorldPreview.get();
        final RenderSettings settings = preview.renderSettings();
        return cacheFileCompatPart(identity, SamplingShape.capture(settings, preview.cfg()), settings.pixelsPerChunk());
    }

    private @Nullable String usableCacheIdentityKey() {
        try {
            String identity = cacheIdentityKey();
            return identity == null || identity.isBlank() ? null : identity;
        } catch (Exception ignored) {
            // Unknown identity must never be used as a shared disk-cache key.
            return null;
        }
    }

    private static String cacheFileCompatPart(@Nullable String identity, SamplingShape shape, int pixelsPerChunk) {
        long flags = CACHE_FORMAT_VERSION & 0b1111;
        flags |= (shape.sampler().ordinal() & 0b1111) << 4;
        flags |= (PreviewSection.SHIFT & 0b1111) << 8;
        flags |= (PreviewBlock.PREVIEW_BLOCK_SHIFT & 0b1111) << 12;
        flags |= shape.flags();

        // The same seed and pack can produce different samples after a game update.
        return String.format("%s-%s-%d-%d%s", SharedConstants.getCurrentVersion().name(),
                        shape.dimension(), pixelsPerChunk, flags, identity == null ? "" : "-" + identity)
                .replace(":", "_")
                .replace(";", "_")
                .replace("/", "_")
                .replace("\\", "_");
    }

    /**
     * Config-derived components of the cache key: everything that changes the
     * identity of the sampled height/noise data without changing the seed.
     *
     * <p>Bit layout (v4): bit 16 {@code enableCompression}, bit 17
     * {@code storeNoiseSamples}, bits 18..27 {@code heightmapMinY} and bits
     * 28..37 {@code heightmapMaxY} — the latter two as
     * {@code (clamp(v, -64, 512) + 64) & 0x3FF}, lossless across the value
     * window the settings UI accepts (-64..512; v3 clamped to 0..255, which
     * collided -64 with 0 and anything above 255 with 255) — and bit 38
     * {@code onlySampleInVisualRange} (not encoded at all in v3).
     * <p>
     * Bit 39 is {@code noiseTerrainOverlay}. The switch changes the sampled
     * data even though it is not a heightmap setting: while it is on,
     * {@code HeightmapWorkUnit} widens the scan down to the noise grid floor so
     * the overlay can classify deep ocean, instead of stopping at
     * {@code heightmapMinY}. Without this bit a cache written while the
     * heightmap view was open (32..255, sub-32 columns already marked sampled)
     * would be reused verbatim when the user turns the overlay on, leaving the
     * deep-ocean columns untinted. No {@code CACHE_FORMAT_VERSION} bump is
     * needed: older caches simply have the bit clear, so enabling the overlay
     * misses and resamples, while leaving it off still matches.
     * Bit 40 is {@code biomeTerrainPalette}, which requires the same full-column
     * scan independently of the noise overlay. Its live setup snapshot includes
     * the flag as well, so already-completed truncated columns are re-sampled.
     * Bit 41 distinguishes full vertical columns from individually sampled Y
     * layers: a fine completion at Y=0 only certifies all layers in column mode.
     */
    static long configSamplingFlags(WorldPreviewConfig cfg) {
        long flags = 0;
        flags |= cfg.enableCompression ? 1L << 16 : 0;
        flags |= cfg.storeNoiseSamples ? 1L << 17 : 0;
        flags |= (long) ((Math.max(-64, Math.min(512, cfg.heightmapMinY)) + 64) & 0x3FF) << 18;
        flags |= (long) ((Math.max(-64, Math.min(512, cfg.heightmapMaxY)) + 64) & 0x3FF) << 28;
        flags |= cfg.onlySampleInVisualRange ? 1L << 38 : 0;
        flags |= cfg.noiseTerrainOverlay ? 1L << 39 : 0;
        flags |= cfg.biomeTerrainPalette ? 1L << 40 : 0;
        flags |= cfg.buildFullVertChunk ? 1L << 41 : 0;
        return flags;
    }

    /** Clears this provider's preview cache and invalidates older queued/active writes. */
    default void clearCache() {
        CACHE_IO.clear(cacheDir());
    }

    /**
     * Writes preview storage to a zip file (entry {@value #CACHE_ZIP_ENTRY}) via a temp file
     * and atomic move.
     */
    default void writeCacheFile(PreviewStorage storage, Path outFile) {
        CACHE_IO.writeNow(storage, outFile);
    }

    /** Reads or starts storage with the same target and section layout. */
    default PreviewStorage readBoundPreviewStorage(int yMin, int yMax, CacheTarget target) {
        return CACHE_IO.read(yMin, yMax, target);
    }

    /**
     * Reads a zip preview cache. No path is an immediate miss. On missing file,
     * bad magic/version, or corrupt payload, returns empty storage (and renames
     * the bad file to {@code .corrupt} when possible).
     */
    default PreviewStorage readCacheFile(int yMin, int yMax, @Nullable Path inFile) {
        if (inFile == null) return new PreviewStorage(yMin, yMax);
        return CACHE_IO.read(yMin, yMax, inFile);
    }

}
