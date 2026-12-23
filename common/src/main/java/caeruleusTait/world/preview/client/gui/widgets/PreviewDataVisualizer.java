package caeruleusTait.world.preview.client.gui.widgets;

import caeruleusTait.world.preview.RenderSettings;
import caeruleusTait.world.preview.backend.WorkManager;
import caeruleusTait.world.preview.backend.storage.PreviewStorage;
import caeruleusTait.world.preview.backend.storage.MinimapSnapshot;
import caeruleusTait.world.preview.client.WorldPreviewClient;
import caeruleusTait.world.preview.client.gui.PreviewDisplayDataProvider;
import com.mojang.blaze3d.platform.NativeImage;
import com.mojang.blaze3d.systems.RenderSystem;
import it.unimi.dsi.fastutil.shorts.Short2LongMap;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.renderer.texture.TextureResources;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import org.jetbrains.annotations.Nullable;

/**
 * Owns minimap and statistics overlays for {@link PreviewDisplay}.
 *
 * <p>The minimap is a navigational control, not just a badge: it shows the
 * whole sampled area, marks the current viewport, and {@link #minimapBlockAt}
 * turns a click on it into a world position the display can jump to.
 */
final class PreviewDataVisualizer {
    private final Minecraft minecraft;
    private final PreviewDisplayDataProvider dataProvider;
    private final WorkManager workManager;

    private NativeImage minimapImg;
    private TextureResources minimapTexture;
    private int minimapTexW;
    private int minimapTexH;

    private int[] colorMap;
    private int texWidth;
    private int texHeight;
    private double scaleBlockPos;

    // Last painted minimap layout, in GUI coordinates. Hit-testing and
    // navigation use exactly the rectangle that was drawn, so the click never
    // lands a pixel away from the picture.
    private boolean minimapVisible;
    private int miniX0;
    private int miniY0;
    private int miniX1;
    private int miniY1;
    private int miniBlockMinX;
    private int miniBlockMinZ;
    private int miniBlockMaxX;
    private int miniBlockMaxZ;
    private int miniBlockY;

    private PreviewStorage minimapCacheStorage;
    private long minimapCacheWriteCounter = -1;
    private int minimapCacheY = Integer.MIN_VALUE;
    private int[] minimapCacheBounds;
    private MinimapSnapshot minimapSnapshot;
    private MinimapSnapshot uploadedMinimapSnapshot;
    private int uploadedMinimapY = Integer.MIN_VALUE;
    private boolean minimapNeedsRegenerate = true;
    private boolean minimapRetrySnapshot;
    private boolean minimapChecked;
    private long lastMinimapCheckNanos;

    // Time throttle for bounds refresh + minimap regeneration. Storage now
    // reuses unchanged section bounds, but rasterisation and texture upload
    // still stay cooldown-limited. Viewport/crosshair drawing stays per frame.
    private long lastMinimapRegenerateNanos = 0;
    private static final long MINIMAP_REGENERATE_COOLDOWN_NANOS = 250_000_000L;

    // The preview's top-right tool row (settings, reset, structure/cave
    // toggles, expand) is drawn over the map at yMin..yMin+20, right-aligned
    // like the minimap.  The card starts below it: flush against the map's top
    // it would sit underneath the buttons.
    private static final int TOP_TOOL_ROW_INSET = 22;

    // Second statistics HUD line: cached layer coverage. Kept across frames
    // and only re-scanned when the layer, the render mode or the storage
    // write counter moves.
    private int progressCacheCount = -1;
    private int progressCacheY = Integer.MIN_VALUE;
    private long progressCacheFlags = Long.MIN_VALUE;
    private long progressCacheWriteCounter = -1;
    private long progressCacheNanos = 0;

    PreviewDataVisualizer(Minecraft minecraft, PreviewDisplayDataProvider dataProvider, WorkManager workManager) {
        this.minecraft = minecraft;
        this.dataProvider = dataProvider;
        this.workManager = workManager;
    }

    void updateRenderContext(
            int[] colorMap,
            int texWidth,
            int texHeight,
            double scaleBlockPos
    ) {
        this.colorMap = colorMap;
        this.texWidth = texWidth;
        this.texHeight = texHeight;
        this.scaleBlockPos = scaleBlockPos;
        invalidateCache();
    }

    void invalidateCache() {
        minimapCacheStorage = null;
        minimapCacheWriteCounter = -1;
        minimapCacheBounds = null;
        minimapSnapshot = null;
        uploadedMinimapSnapshot = null;
        minimapNeedsRegenerate = true;
        minimapRetrySnapshot = false;
        minimapChecked = false;
        // First paint after a context change stays immediate.
        lastMinimapRegenerateNanos = 0;
        // The coverage cache belongs to the storage that was just replaced: a
        // stale count would be reported as the new layer's progress until the
        // layer, mode or write counter happens to move.  Reseed every key so
        // the next frame re-scans, and drop the cached number.
        progressCacheCount = -1;
        progressCacheY = Integer.MIN_VALUE;
        progressCacheFlags = Long.MIN_VALUE;
        progressCacheWriteCounter = -1;
        progressCacheNanos = 0;
    }

    void close() {
        caeruleusTait.world.preview.client.gui.ResourceCleanup.runAll(this::releaseTexture, this::invalidateCache);
    }

    private void releaseTexture() {
        final TextureResources texture = minimapTexture;
        final NativeImage image = minimapImg;
        minimapTexture = null;
        minimapImg = null;
        minimapTexW = 0;
        minimapTexH = 0;
        // Detach first, then attempt both independent closes. A failed close
        // must not retain resources or prevent the image/cache from being freed.
        caeruleusTait.world.preview.client.gui.ResourceCleanup.runAll(
                () -> { if (texture != null) texture.close(); },
                () -> { if (image != null) image.close(); });
    }

    /**
     * Creates the minimap texture at exactly the raster size, so the blit is a
     * 1:1 upload instead of a stretched 80x80 texture whose spare area used to
     * read as an empty band around the picture.
     */
    private void ensureTexture(int width, int height) {
        if (minimapTexture != null && minimapTexW == width && minimapTexH == height) {
            return;
        }
        releaseTexture();
        minimapImg = new NativeImage(NativeImage.Format.RGBA, width, height, true);
        minimapImg.fillRect(0, 0, width, height, 0xFF0B0B12);
        minimapTexture = TextureResources.from2dImage(() -> "minimap_display", minimapImg);
        minimapTexW = width;
        minimapTexH = height;
        minimapTextureRecreated();
    }

    /** Also used by the headless seam: even identical content must populate a new texture. */
    void minimapTextureRecreated() {
        minimapNeedsRegenerate = true;
        lastMinimapRegenerateNanos = 0L;
    }

    /** True when the point is inside the minimap rectangle painted last frame. */
    boolean minimapHit(double mouseX, double mouseY) {
        return minimapVisible
                && mouseX >= miniX0 && mouseX < miniX1
                && mouseY >= miniY0 && mouseY < miniY1;
    }

    /**
     * Maps a point on the minimap to the world position it represents.
     *
     * @return the block under the point, or {@code null} when the point is
     *         outside the minimap or no overview is on screen
     */
    @Nullable
    BlockPos minimapBlockAt(double mouseX, double mouseY) {
        if (!minimapHit(mouseX, mouseY)) {
            return null;
        }
        final int spanX = miniBlockMaxX - miniBlockMinX;
        final int spanZ = miniBlockMaxZ - miniBlockMinZ;
        if (spanX <= 0 || spanZ <= 0) {
            return null;
        }
        final double fx = (mouseX - miniX0) / (double) (miniX1 - miniX0);
        final double fz = (mouseY - miniY0) / (double) (miniY1 - miniY0);
        final int blockX = Math.max(miniBlockMinX,
                Math.min(miniBlockMaxX - 1, miniBlockMinX + (int) Math.floor(fx * spanX)));
        final int blockZ = Math.max(miniBlockMinZ,
                Math.min(miniBlockMaxZ - 1, miniBlockMinZ + (int) Math.floor(fz * spanZ)));
        return new BlockPos(blockX, miniBlockY, blockZ);
    }

    /** Refresh only the bounds keys; the caller supplies the cooldown decision. */
    int[] refreshMinimapBounds(PreviewStorage storage, int currentY, boolean cooldownElapsed) {
        if (cooldownElapsed) refreshMinimapSnapshot(storage, currentY, false, 0L);
        return minimapCacheBounds;
    }

    private void refreshMinimapSnapshot(PreviewStorage storage, int currentY, boolean recordAttempt, long now) {
        // Sample once before taking the snapshot so a later notification remains pending.
        final long currentWriteCounter = storage.writeCounter();
        if (minimapCacheStorage == storage && minimapCacheY == currentY
                && minimapCacheWriteCounter == currentWriteCounter && !minimapRetrySnapshot) return;

        // Throttle actual attempts, including ones that find no visible change.
        // A clean idle frame must not delay the next publication.
        if (recordAttempt) {
            minimapChecked = true;
            lastMinimapCheckNanos = now;
        }
        minimapSnapshot = storage.minimapSnapshot(currentY);
        minimapCacheBounds = minimapSnapshot.bounds();
        minimapCacheStorage = storage;
        minimapCacheWriteCounter = currentWriteCounter;
        minimapCacheY = currentY;
        minimapRetrySnapshot = !minimapSnapshot.versionsStillCurrent();
        minimapNeedsRegenerate |= minimapRetrySnapshot || uploadedMinimapY != currentY
                || !minimapSnapshot.sameContent(uploadedMinimapSnapshot);
    }

    /** Snapshot attempts are rate limited independently of raster/upload. */
    int[] checkMinimapBounds(PreviewStorage storage, int currentY, long now) {
        if (!minimapChecked || now - lastMinimapCheckNanos >= MINIMAP_REGENERATE_COOLDOWN_NANOS) {
            refreshMinimapSnapshot(storage, currentY, true, now);
        }
        return minimapCacheBounds;
    }

    /** Narrow headless seam: only a successful raster AND upload commits the captured dependency stamp. */
    boolean regenerateMinimap(long now, Runnable raster, Runnable upload) {
        if (!minimapNeedsRegenerate || minimapSnapshot == null || minimapCacheBounds == null
                || (lastMinimapRegenerateNanos != 0
                && now - lastMinimapRegenerateNanos < MINIMAP_REGENERATE_COOLDOWN_NANOS)) return false;
        final MinimapSnapshot painted = minimapSnapshot;
        final int paintedY = minimapCacheY;
        raster.run();
        upload.run();
        uploadedMinimapSnapshot = painted;
        uploadedMinimapY = paintedY;
        lastMinimapRegenerateNanos = now;
        minimapRetrySnapshot = !painted.versionsStillCurrent();
        minimapNeedsRegenerate = minimapRetrySnapshot;
        return true;
    }

    void renderMinimap(GuiGraphicsExtractor guiGraphics, int xMin, int yMin, int xMax, int yMax,
                       BlockPos centerPos, double mouseX, double mouseY) {
        minimapVisible = false;
        final PreviewStorage storage = workManager.previewStorage();
        if (dataProvider.isUpdating() || storage == null || colorMap == null) {
            return;
        }

        final int currentY = centerPos.getY();
        final long now = System.nanoTime();
        final int[] bounds = checkMinimapBounds(storage, currentY, now);
        if (bounds == null) {
            return;
        }

        final int sampledMinX = bounds[0];
        final int sampledMinZ = bounds[1];
        final int spanX = bounds[2] - sampledMinX;
        final int spanZ = bounds[3] - sampledMinZ;
        if (spanX <= 0 || spanZ <= 0) {
            return;
        }

        // --- Layout: a corner card that never outgrows the preview area ---
        final int pad = 6;
        final int avail = Math.min(xMax - xMin, yMax - yMin);
        int longSide = Math.round(avail * 0.40f);
        longSide = Math.max(96, Math.min(180, longSide));
        longSide = Math.min(longSide, avail - pad * 2 - TOP_TOOL_ROW_INSET);
        if (longSide < 24) {
            return;
        }
        final int miniW;
        final int miniH;
        if (spanX >= spanZ) {
            miniW = longSide;
            miniH = Math.max(12, Math.round((float) longSide * spanZ / spanX));
        } else {
            miniH = longSide;
            miniW = Math.max(12, Math.round((float) longSide * spanX / spanZ));
        }
        final int miniX = xMax - pad - miniW;
        final int miniY = yMin + pad + TOP_TOOL_ROW_INSET;

        // Rasterise at twice the on-screen size: the texture is downscaled by
        // the blit, which keeps biome borders crisp on gui scales above 1.
        final int rasterW = miniW * 2;
        final int rasterH = miniH * 2;
        ensureTexture(rasterW, rasterH);

        // While a storage/Y change is cooldown-suppressed, keep showing the
        // previous image; never commit its old stamp against the new layer.
        if (minimapNeedsRegenerate && minimapCacheStorage == storage && minimapCacheY == currentY) {
            regenerateMinimap(now, () -> {
                minimapImg.fillRect(0, 0, rasterW, rasterH, 0xFF0B0B12);
                storage.fillMinimapImage(currentY, sampledMinX, sampledMinZ, spanX, spanZ,
                        colorMap, minimapImg, rasterW, rasterH);
            }, () -> minimapImg.writeToGpuTexture(
                    RenderSystem.getDevice().createCommandEncoder(), minimapTexture.texture()));
        }

        final boolean hovered = mouseX >= miniX && mouseX < miniX + miniW
                && mouseY >= miniY && mouseY < miniY + miniH;

        // --- Card ---
        guiGraphics.fill(miniX + 1, miniY + 1, miniX + miniW + 3, miniY + miniH + 3, 0x38000000);
        guiGraphics.fill(miniX - 1, miniY - 1, miniX + miniW + 1, miniY + miniH + 1,
                hovered ? 0xFF6FCBEF : 0xFF14141F);
        WorldPreviewClient.renderTexture(guiGraphics, minimapTexture, miniX, miniY, miniX + miniW, miniY + miniH);
        guiGraphics.fill(miniX, miniY, miniX + miniW, miniY + 1, 0x1AFFFFFF);

        // --- Viewport indicator: white, as the tooltip promises ---
        final int vpMinX = centerPos.getX() - (int) (texWidth * scaleBlockPos / 2.0);
        final int vpMaxX = centerPos.getX() + (int) (texWidth * scaleBlockPos / 2.0);
        final int vpMinZ = centerPos.getZ() - (int) (texHeight * scaleBlockPos / 2.0);
        final int vpMaxZ = centerPos.getZ() + (int) (texHeight * scaleBlockPos / 2.0);

        int vx0 = miniX + (int) Math.round((double) (Math.max(vpMinX, sampledMinX) - sampledMinX) * miniW / spanX);
        int vx1 = miniX + (int) Math.round((double) (Math.min(vpMaxX, sampledMinX + spanX) - sampledMinX) * miniW / spanX);
        int vy0 = miniY + (int) Math.round((double) (Math.max(vpMinZ, sampledMinZ) - sampledMinZ) * miniH / spanZ);
        int vy1 = miniY + (int) Math.round((double) (Math.min(vpMaxZ, sampledMinZ + spanZ) - sampledMinZ) * miniH / spanZ);

        vx0 = Math.max(miniX, Math.min(vx0, miniX + miniW));
        vx1 = Math.max(miniX, Math.min(vx1, miniX + miniW));
        vy0 = Math.max(miniY, Math.min(vy0, miniY + miniH));
        vy1 = Math.max(miniY, Math.min(vy1, miniY + miniH));
        // Zoomed far out the viewport is a fraction of a pixel: keep a
        // three-pixel marker so "where am I" never disappears.
        if (vx1 - vx0 < 3) {
            final int cx = (vx0 + vx1) / 2;
            vx0 = Math.max(miniX, cx - 1);
            vx1 = Math.min(miniX + miniW, vx0 + 3);
        }
        if (vy1 - vy0 < 3) {
            final int cy = (vy0 + vy1) / 2;
            vy0 = Math.max(miniY, cy - 1);
            vy1 = Math.min(miniY + miniH, vy0 + 3);
        }

        // Dim everything outside the viewport so the current camera window
        // reads at a glance instead of competing with the rest of the map.
        final int dim = 0x26000000;
        if (vy0 > miniY) guiGraphics.fill(miniX, miniY, miniX + miniW, vy0, dim);
        if (vy1 < miniY + miniH) guiGraphics.fill(miniX, vy1, miniX + miniW, miniY + miniH, dim);
        if (vx0 > miniX) guiGraphics.fill(miniX, vy0, vx0, vy1, dim);
        if (vx1 < miniX + miniW) guiGraphics.fill(vx1, vy0, miniX + miniW, vy1, dim);

        final int box = 0xFFFFFFFF;
        guiGraphics.fill(vx0, vy0, vx1, vy0 + 1, box);
        guiGraphics.fill(vx0, vy1 - 1, vx1, vy1, box);
        guiGraphics.fill(vx0, vy0 + 1, vx0 + 1, vy1 - 1, box);
        guiGraphics.fill(vx1 - 1, vy0 + 1, vx1, vy1 - 1, box);

        minimapVisible = true;
        miniX0 = miniX;
        miniY0 = miniY;
        miniX1 = miniX + miniW;
        miniY1 = miniY + miniH;
        miniBlockMinX = sampledMinX;
        miniBlockMinZ = sampledMinZ;
        miniBlockMaxX = sampledMinX + spanX;
        miniBlockMaxZ = sampledMinZ + spanZ;
        miniBlockY = currentY;
    }

    void renderStatistics(GuiGraphicsExtractor guiGraphics, int xMin, int yMin, int xMax, int yMax,
                          Short2LongMap visibleBiomes, Short2LongMap visibleStructures,
                          RenderSettings.RenderMode mode, int layerBlockY) {
        if (dataProvider.isUpdating() || !workManager.isSetup()) {
            return;
        }

        final int threads = workManager.threadCount();
        final int biomeCount = visibleBiomes.size();
        final int structCount = visibleStructures.size();

        final String stats = Component.translatable(
                "world_preview.preview.statistics",
                biomeCount, structCount, threads
        ).getString();

        final String progress = layerProgressLine(mode, layerBlockY);

        final int lineHeight = minecraft.font.lineHeight;
        int textW = minecraft.font.width(stats);
        if (progress != null) {
            textW = Math.max(textW, minecraft.font.width(progress));
        }
        final int lines = progress == null ? 1 : 2;
        int startY = yMax - lineHeight - 5 - (lines - 1) * (lineHeight + 1);
        int startX = xMax - textW - 5;
        guiGraphics.fill(startX - 3, startY - 1, xMax - 2, yMax - 4, 0x80000000);
        guiGraphics.text(minecraft.font, stats, startX, startY, 0xFFFFFFFF);
        if (progress != null) {
            guiGraphics.text(minecraft.font, progress, startX, startY + lineHeight + 1, 0xFFAAAAAA);
        }
    }

    /**
     * Second HUD line: how many chunk columns of the active layer have
     * actually been sampled.
     *
     * <p>Without it the map cannot answer "is this black area still loading or
     * will it stay black" — switching to a layer that was never sampled looks
     * exactly like a slow load.
     *
     * <p>The value counts completed chunk columns, not allocated sections:
     * the render path pre-allocates every viewport section, so a section count
     * would jump to the viewport area immediately and then stand still while
     * the pixels are still being filled in.  Completion bits are only granted
     * to units that ran to the end, so the number keeps moving.  Coarse-first
     * chunks are excluded: they are re-sampled at full resolution right after
     * the coarse pass, and counting them would make the number drop at that
     * transition.
     *
     * <p>Cooldown-limited and cached like the minimap rescan: the scan walks
     * every section of a layer under the layer lock and the write counter moves
     * several times per second while sampling. The cache keys are deliberately
     * not updated while suppressed, so a pending change retries once the
     * cooldown window has elapsed.
     */
    @Nullable
    private String layerProgressLine(@Nullable RenderSettings.RenderMode mode, int layerBlockY) {
        final PreviewStorage storage = workManager.previewStorage();
        if (storage == null || mode == null) {
            return null;
        }
        if (progressCacheY != layerBlockY
                || progressCacheFlags != mode.flag
                || progressCacheWriteCounter != storage.writeCounter()) {
            final long now = System.nanoTime();
            if (now - progressCacheNanos >= MINIMAP_REGENERATE_COOLDOWN_NANOS) {
                // Noise sections never receive completion bits: the units that
                // fill them complete on their primary (biome) section.  Count
                // that layer instead so the line keeps moving in noise views.
                final long completionFlag = mode.flag < PreviewStorage.FLAG_NOISE
                        ? mode.flag : PreviewStorage.FLAG_BIOME;
                progressCacheCount = storage.completedChunkCount(layerBlockY, completionFlag);
                progressCacheY = layerBlockY;
                progressCacheFlags = mode.flag;
                progressCacheWriteCounter = storage.writeCounter();
                progressCacheNanos = now;
            }
        }

        if (progressCacheCount < 0) {
            // No scan has run yet (the cooldown starts at 0, so this only
            // happens within the first 250 ms of the JVM).
            return null;
        }
        return Component.translatable("world_preview.preview.progress", progressCacheCount).getString();
    }
}
