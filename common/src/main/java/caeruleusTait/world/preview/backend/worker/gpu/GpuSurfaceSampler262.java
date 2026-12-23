// Modified from original World Preview (https://modrinth.com/mod/world-preview).
// See CHANGES.md for details.
package caeruleusTait.world.preview.backend.worker.gpu;

import caeruleusTait.world.preview.WorldPreview;
import net.minecraft.world.level.levelgen.DensityFunction;
import net.minecraft.world.level.levelgen.NoiseSettings;

import java.util.concurrent.CancellationException;
import java.util.function.BooleanSupplier;

/** Batched preliminary-surface sampling on a borrowed preview compute device. */
final class GpuSurfaceSampler262 {
    private final VulkanGpu gpu;
    private final DensityFunction reference;
    private final GlslGenerator262.Kernel kernel;
    private volatile boolean failed;

    private GpuSurfaceSampler262(VulkanGpu gpu, DensityFunction reference,
                                 GlslGenerator262.Kernel kernel) {
        this.gpu = gpu;
        this.reference = reference;
        this.kernel = kernel;
    }

    static GpuSurfaceSampler262 create(VulkanGpu gpu, DensityFunction reference,
                                       NoiseSettings settings) {
        try {
            final DensityGraph262 graph = DensityGraph262.buildPoint(reference, settings);
            if (!graph.gpuRenderable() || !supportedSurfaceRoot(graph.root())) return null;
            return new GpuSurfaceSampler262(gpu, reference,
                    GlslGenerator262.generateSurfaceGrid(graph.root()));
        } catch (RuntimeException e) {
            WorldPreview.LOGGER.info("[GPU] surface estimate unavailable: {}", e.toString());
            return null;
        }
    }

    private static boolean supportedSurfaceRoot(DensityGraph262.Node node) {
        while (node.kind == DensityGraph262.Kind.IDENTITY) node = node.in.getFirst();
        return node.kind == DensityGraph262.Kind.CONSTANT
                || (node.kind == DensityGraph262.Kind.FIND_TOP_SURFACE && node.numbers[1] > 0.0);
    }

    float[] tryGrid(int minX, int minZ, int width, int height, int stride,
                    BooleanSupplier canceled) {
        if (failed || !GpuPolicy.enabled() || canceled.getAsBoolean() || width <= 0 || height <= 0 || stride <= 0
                || (long) minX + (long) (width - 1) * stride > Integer.MAX_VALUE
                || (long) minZ + (long) (height - 1) * stride > Integer.MAX_VALUE) {
            return null;
        }
        try {
            final int count = Math.multiplyExact(width, height);
            final byte[] layers = kernel.layerBytes().length == 0 ? new byte[8] : kernel.layerBytes();
            final float[] raw = gpu.dispatchGridWithLayers(kernel.glsl(),
                    new double[]{count, minX, minZ, width, stride}, count,
                    Math.multiplyExact(count, 2), layers, canceled);
            final float[] result = new float[count];
            for (int i = 0; i < count; i++) {
                if ((i & 63) == 0 && canceled.getAsBoolean()) return null;
                final float value = raw[i * 2];
                result[i] = raw[i * 2 + 1] == 0.0f && Float.isFinite(value) ? value
                        : (float) reference.compute(new DensityFunction.SinglePointContext(
                                minX + (i % width) * stride, 0, minZ + (i / width) * stride));
            }
            return canceled.getAsBoolean() ? null : result;
        } catch (CancellationException e) {
            return null;
        } catch (Throwable t) {
            failed = true;
            WorldPreview.LOGGER.warn("[GPU] surface estimate failed, reverting to CPU: {}", t.toString());
            return null;
        }
    }
}
