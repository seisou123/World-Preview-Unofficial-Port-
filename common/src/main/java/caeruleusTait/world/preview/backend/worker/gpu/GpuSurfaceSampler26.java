// Modified from original World Preview (https://modrinth.com/mod/world-preview).
// See CHANGES.md for details.
package caeruleusTait.world.preview.backend.worker.gpu;

import caeruleusTait.world.preview.WorldPreview;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.densityfunction.DensityFunction;
import net.minecraft.world.level.levelgen.densityfunction.DensityFunctions;
import net.minecraft.world.level.levelgen.densityfunction.DensitySampler;
import net.minecraft.world.level.levelgen.densityfunction.DensityVolume;
import net.minecraft.world.level.levelgen.densityfunction.SamplerContext;
import net.minecraft.world.level.levelgen.densityfunction.ScopedDensityBuffer;
import net.minecraft.world.level.levelgen.densityfunction.op.CacheFunction;
import net.minecraft.world.level.levelgen.densityfunction.op.upscale.UpscaleFunction;

import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.function.BooleanSupplier;

/** Surface point samples on the height scanner's borrowed compute device. */
final class GpuSurfaceSampler26 {
    private final VulkanGpu gpu;
    private final GlslGenerator26.Kernel kernel;
    private final int cell;
    private final int roots;
    private final ThreadLocal<DensitySampler.Bound> reference;
    private volatile boolean failed;
    volatile int lastCorrections;

    private GpuSurfaceSampler26(VulkanGpu gpu, GlslGenerator26.Kernel kernel, int cell,
                                int roots, RandomState state, DensityFunction input) {
        this.gpu = gpu;
        this.kernel = kernel;
        this.cell = cell;
        this.roots = roots;
        this.reference = ThreadLocal.withInitial(() -> state.samplersWithContext(
                SamplerContext.builder().enableCaches().build()).get(input));
    }

    static GpuSurfaceSampler26 create(VulkanGpu gpu, RandomState state, NoiseGeneratorSettings settings) {
        return create(gpu, state, settings.noiseRouter().chunkSurfaceLevel());
    }

    static GpuSurfaceSampler26 create(VulkanGpu gpu, RandomState state, DensityFunction function) {
        try {
            final DensityGraph26 graph = DensityGraph26.buildPoint(state, function);
            DensityGraph26.Node root = graph.root();
            while (root.kind == DensityGraph26.Kind.IDENTITY) root = root.in.getFirst();
            DensityFunction original = unwrap(function);
            if (root.kind == DensityGraph26.Kind.INTERPOLATED) {
                if (root.i0 != 16 || root.i1 != 1 || !(original instanceof UpscaleFunction interpolation)) {
                    return null;
                }
                // sampleValue uses point arithmetic at exact cell corners and
                // bulk input arithmetic for the corner volume everywhere else.
                if ((interpolation.input().domainAxes() & 2) != 0
                        || !supportedSurfaceInput(root.in.get(0)) || !supportedSurfaceInput(root.in.get(1))) return null;
                final List<DensityGraph26.Node> roots = List.of(root.in.get(0), root.in.get(1));
                return new GpuSurfaceSampler26(gpu, GlslGenerator26.generateSurfaceGrid(roots),
                        16, 2, state, interpolation.input());
            }
            return new GpuSurfaceSampler26(gpu, GlslGenerator26.generateSurfaceGrid(List.of(root)),
                    0, 1, state, function);
        } catch (RuntimeException e) {
            WorldPreview.LOGGER.info("[GPU] surface estimate unavailable: {}", e.toString());
            return null;
        }
    }

    float[] tryGrid(int minX, int minZ, int width, int height, int stride, BooleanSupplier canceled) {
        if (failed || !GpuPolicy.enabled() || canceled.getAsBoolean() || width <= 0 || height <= 0 || stride <= 0
                || (long) width * height > 1_048_576
                || (long) (width - 1) * stride > Integer.MAX_VALUE
                || (long) (height - 1) * stride > Integer.MAX_VALUE
                || minX < Integer.MIN_VALUE + 32 || minZ < Integer.MIN_VALUE + 32
                || minX + (long) (width - 1) * stride > Integer.MAX_VALUE - 32
                || minZ + (long) (height - 1) * stride > Integer.MAX_VALUE - 32) return null;
        try {
            lastCorrections = 0;
            final int startX = cell == 0 ? minX : Math.floorDiv(minX, cell) * cell;
            final int startZ = cell == 0 ? minZ : Math.floorDiv(minZ, cell) * cell;
            final long lastX = minX + (long) (width - 1) * stride;
            final long lastZ = minZ + (long) (height - 1) * stride;
            final long cw = cell == 0 ? width : (lastX - startX) / cell + 2;
            final long ch = cell == 0 ? height : (lastZ - startZ) / cell + 2;
            if (cw > 1_048_576 || ch > 1_048_576 || cw * ch > 1_048_576) return null;
            final int cornerWidth = (int) cw;
            final int count = (int) (cw * ch);
            final float[] raw = gpu.dispatchGridWithLayers(kernel.glsl(),
                    new double[]{count, startX, startZ, cornerWidth, cell == 0 ? stride : cell}, count,
                    Math.multiplyExact(count, roots * 2), kernel.layerBytes(), canceled);
            DensitySampler.Bound bound = null;
            for (int i = 0; i < count; i++) {
                if ((i & 63) == 0 && canceled.getAsBoolean()) return null;
                final int x = startX + (i % cornerWidth) * (cell == 0 ? stride : cell);
                final int z = startZ + (i / cornerWidth) * (cell == 0 ? stride : cell);
                for (int r = 0; r < roots; r++) {
                    final int index = (i * roots + r) * 2;
                    if (raw[index + 1] == 0.0F && Float.isFinite(raw[index])) continue;
                    if (bound == null) bound = reference.get();
                    if (cell != 0 && r == 0) {
                        try (ScopedDensityBuffer buffer = bound.sampleVolume(new DensityVolume(1, 1, 1, x, 0, z))) {
                            raw[index] = buffer.get(0);
                        }
                    } else {
                        raw[index] = bound.sampleValue(x, 0, z);
                    }
                    lastCorrections++;
                }
            }
            if (canceled.getAsBoolean()) return null;
            final float[] result = new float[width * height];
            for (int i = 0; i < result.length; i++) {
                if ((i & 255) == 0 && canceled.getAsBoolean()) return null;
                if (cell == 0) {
                    result[i] = raw[i * 2];
                    continue;
                }
                final int x = minX + (i % width) * stride;
                final int z = minZ + (i / width) * stride;
                final int rx = x - startX;
                final int rz = z - startZ;
                final int cx = rx / cell;
                final int cz = rz / cell;
                final int base = (cz * cornerWidth + cx) * roots * 2;
                final int dx = rx % cell;
                final int dz = rz % cell;
                if (dx == 0 && dz == 0) {
                    result[i] = raw[base + 2]; // direct point sampler at exact cell corner
                } else {
                    final float a = raw[base];
                    final float b = raw[base + roots * 2];
                    final float c = raw[base + cornerWidth * roots * 2];
                    final float d = raw[base + (cornerWidth + 1) * roots * 2];
                    final float alphaX = dx / (float) cell;
                    result[i] = DensityGraph26.weightedLinear(dz / (float) cell,
                            DensityGraph26.weightedLinear(alphaX, a, b),
                            DensityGraph26.weightedLinear(alphaX, c, d));
                }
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

    private static boolean supportedSurfaceInput(DensityGraph26.Node node) {
        while (node.kind == DensityGraph26.Kind.IDENTITY) node = node.in.getFirst();
        // These values are integral cell heights, so point interpolation can
        // preserve every float bit after the small set of uncertain searches.
        return node.kind == DensityGraph26.Kind.FIND_TOP_SURFACE
                || node.kind == DensityGraph26.Kind.CONSTANT;
    }

    private static DensityFunction unwrap(DensityFunction function) {
        while (true) {
            if (function instanceof DensityFunctions.HolderHolder holder) function = holder.function().value();
            else if (function instanceof CacheFunction cache) function = cache.input();
            else return function;
        }
    }
}
