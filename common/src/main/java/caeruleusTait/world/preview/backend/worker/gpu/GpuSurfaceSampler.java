// Modified from original World Preview (https://modrinth.com/mod/world-preview).
// See CHANGES.md for details.
package caeruleusTait.world.preview.backend.worker.gpu;

import caeruleusTait.world.preview.WorldPreview;
import caeruleusTait.world.preview.backend.terrain.SurfaceEstimateField;
import net.minecraft.world.level.levelgen.DensityFunction;
import net.minecraft.world.level.levelgen.NoiseSettings;

import java.util.concurrent.CancellationException;
import java.util.function.BooleanSupplier;

/** Legacy preliminary-surface scan borrowing the exact scanner's compute device. */
final class GpuSurfaceSampler {
    private final GpuCompute gpu;
    private final DensityFunction reference;
    private final NoiseSettings settings;
    private final GlslGenerator.Kernel kernel;
    private volatile boolean failed;

    private GpuSurfaceSampler(GpuCompute gpu, DensityFunction reference, NoiseSettings settings,
                              GlslGenerator.Kernel kernel) {
        this.gpu = gpu;
        this.reference = reference;
        this.settings = settings;
        this.kernel = kernel;
    }

    static GpuSurfaceSampler create(GpuCompute gpu, DensityFunction density, NoiseSettings settings) {
        if (!GpuPolicy.enabled()) return null;
        try {
            final DensityGraph graph = DensityGraph.buildLegacySurface(density, settings);
            if (!graph.gpuRenderable()) return null;
            return new GpuSurfaceSampler(gpu, SurfaceEstimateField.wrapLegacyDensity(density), settings,
                    GlslGenerator.generateLegacySurfaceGrid(graph.root()));
        } catch (RuntimeException e) {
            WorldPreview.LOGGER.info("[GPU] surface estimate unavailable: {}", e.toString());
            return null;
        }
    }

    float[] tryGrid(int minX, int minZ, int width, int height, int stride, BooleanSupplier canceled) {
        if (failed || !GpuPolicy.enabled() || canceled.getAsBoolean() || width <= 0 || height <= 0 || stride <= 0
                || (long) minX + (long) (width - 1) * stride > Integer.MAX_VALUE
                || (long) minZ + (long) (height - 1) * stride > Integer.MAX_VALUE) return null;
        try {
            final int count = Math.multiplyExact(width, height);
            if (!gpu.isReady(kernel.glsl()) || !GpuPolicy.enabled() || canceled.getAsBoolean()) return null;
            final byte[] layers = kernel.layerBytes().length == 0 ? new byte[8] : kernel.layerBytes();
            final float[] raw = gpu.dispatchGridWithLayers(kernel.glsl(),
                    new double[]{count, minX, minZ, width, stride, settings.minY(),
                            settings.minY() + settings.height(), settings.getCellHeight()},
                    count, Math.multiplyExact(count, 2), layers, canceled);
            final float[] result = new float[count];
            for (int i = 0; i < count; i++) {
                if (canceled.getAsBoolean() || !GpuPolicy.enabled()) return null;
                result[i] = correctedValue(reference, settings, minX + (i % width) * stride,
                        minZ + (i / width) * stride, raw[i * 2], raw[i * 2 + 1], canceled);
            }
            return canceled.getAsBoolean() || !GpuPolicy.enabled() ? null : result;
        } catch (CancellationException e) {
            return null;
        } catch (Throwable t) {
            failed = true;
            WorldPreview.LOGGER.warn("[GPU] surface estimate failed, reverting to CPU: {}", t.toString());
            return null;
        }
    }

    /** Non-finite results and density decisions near 0.390625 re-run the whole legacy column. */
    static float correctedValue(DensityFunction reference, NoiseSettings settings, int x, int z,
                                 float value, float uncertain, BooleanSupplier canceled) {
        if (uncertain == 0 && Float.isFinite(value)) return value;
        int exact = SurfaceEstimateField.legacySurfaceLevel(reference, settings, x, z, canceled);
        return exact == Integer.MAX_VALUE ? Float.NaN : exact;
    }
}
