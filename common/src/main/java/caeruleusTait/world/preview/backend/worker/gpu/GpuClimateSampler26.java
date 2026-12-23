// Modified from original World Preview (https://modrinth.com/mod/world-preview).
// See CHANGES.md for details.
package caeruleusTait.world.preview.backend.worker.gpu;

import caeruleusTait.world.preview.WorldPreview;
import net.minecraft.world.level.levelgen.NoiseRouter;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.densityfunction.SamplerContext;
import net.minecraft.world.level.biome.Climate;

import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.function.BooleanSupplier;

/**
 * Six-channel point-climate batches. Normal finite arithmetic is rounded at
 * each binary32 operation, in vanilla order, through binary64 (including
 * division). Exceptional arithmetic is marked in the kernel and that point is
 * re-evaluated by vanilla's compiled CPU sampler, before Climate.target or
 * preview short encoding. There is no guessed quantization-error tolerance.
 * Unsupported graphs and failed/cancelled passes return null for CPU fallback.
 */
public final class GpuClimateSampler26 implements AutoCloseable {
    public static final int CHANNELS = 6;
    /** At most 6 MiB of float output and 6 MiB of packed input per dispatch. */
    public static final int MAX_POINTS = 262_144;
    private static final byte[] NO_LAYERS = new byte[1080];

    private final VulkanGpu gpu;
    private final boolean ownsGpu;
    private final GlslGenerator26.Kernel kernel;
    private final Climate.Sampler exact;
    private volatile boolean failed;
    private volatile boolean closed;

    private GpuClimateSampler26(VulkanGpu gpu, boolean ownsGpu, GlslGenerator26.Kernel kernel,
                                RandomState state) {
        this.gpu = gpu;
        this.ownsGpu = ownsGpu;
        this.kernel = kernel;
        // EMPTY_UNCACHED avoids sharing mutable caches between concurrent passes.
        this.exact = state.createClimateSampler(SamplerContext.EMPTY_UNCACHED);
    }

    /** A worker owns one lazy device across its candidate seeds, never a global leak. */
    public static final class Session implements AutoCloseable {
        private VulkanGpu gpu;
        private boolean tried;
        private boolean closed;

        private synchronized DeviceCreation device() {
            if (closed) return new DeviceCreation(true, null);
            if (!GpuPolicy.enabled()) return new DeviceCreation(false, null);
            if (!tried) {
                tried = true;
                gpu = VulkanGpu.createOrNull();
            }
            return new DeviceCreation(true,
                    gpu != null && gpu.isAvailable() && gpu.supportsFloat64() ? gpu : null);
        }

        @Override public synchronized void close() {
            if (closed) return;
            closed = true;
            if (gpu != null) gpu.close();
            gpu = null;
        }
    }

    private record DeviceCreation(boolean attempted, VulkanGpu gpu) {}

    /** Distinguishes a policy-skipped creation from an unsupported graph/device attempt. */
    public record Creation(boolean attempted, @org.jetbrains.annotations.Nullable GpuClimateSampler26 sampler) {}

    /** No device is created until a supported graph actually needs a pass. */
    public static Session openSession() { return new Session(); }

    public static GpuClimateSampler26 create(RandomState state, NoiseRouter router) {
        return tryCreate(state, router).sampler();
    }

    public static Creation tryCreate(RandomState state, NoiseRouter router) {
        if (!GpuPolicy.enabled()) return new Creation(false, null);
        final GlslGenerator26.Kernel kernel = kernel(state, router);
        if (kernel == null) return new Creation(true, null);
        if (!GpuPolicy.enabled()) return new Creation(false, null);
        final VulkanGpu gpu = VulkanGpu.createOrNull();
        if (gpu == null) return new Creation(true, null);
        if (!gpu.supportsFloat64()) { gpu.close(); return new Creation(true, null); }
        return new Creation(true, new GpuClimateSampler26(gpu, true, kernel, state));
    }

    public static GpuClimateSampler26 create(Session session, RandomState state, NoiseRouter router) {
        return tryCreate(session, state, router).sampler();
    }

    public static Creation tryCreate(Session session, RandomState state, NoiseRouter router) {
        if (!GpuPolicy.enabled()) return new Creation(false, null);
        if (session == null) return new Creation(true, null);
        final GlslGenerator26.Kernel kernel = kernel(state, router);
        if (kernel == null) return new Creation(true, null);
        final DeviceCreation result = session.device();
        return new Creation(result.attempted(), result.gpu() == null ? null
                : new GpuClimateSampler26(result.gpu(), false, kernel, state));
    }

    /** Preview borrows the height scanner's queue; this sampler never closes it. */
    static GpuClimateSampler26 create(VulkanGpu gpu, RandomState state, NoiseRouter router) {
        return tryCreate(gpu, state, router).sampler();
    }

    static Creation tryCreate(VulkanGpu gpu, RandomState state, NoiseRouter router) {
        if (!GpuPolicy.enabled()) return new Creation(false, null);
        if (gpu == null || !gpu.isAvailable() || !gpu.supportsFloat64()) return new Creation(true, null);
        final GlslGenerator26.Kernel kernel = kernel(state, router);
        return new Creation(true, kernel == null ? null : new GpuClimateSampler26(gpu, false, kernel, state));
    }

    private static GlslGenerator26.Kernel kernel(RandomState state, NoiseRouter router) {
        // Callers own the policy gate and its explicit outcome. A kernel null
        // here is an actual unsupported-graph result, never a hidden policy skip.
        if (state == null || router == null) return null;
        try {
            final var functions = List.of(router.temperature(), router.vegetation(), router.continents(),
                    router.erosion(), router.depth(), router.ridges());
            final List<DensityGraph26.Node> roots = new ArrayList<>(CHANNELS);
            int noisy = 0;
            for (var function : functions) {
                final var root = DensityGraph26.buildPoint(state, function).root();
                if (!supported(root)) return null;
                if (hasNoise(root)) noisy++;
                roots.add(root);
            }
            // Constant-dominated nether/end/cave presets do not amortize a dispatch.
            if (noisy < 3) return null;
            return GlslGenerator26.generateMultiLazyExactUnbounded(roots);
        } catch (RuntimeException e) {
            WorldPreview.LOGGER.info("[GPU] climate sampling unavailable: {}", e.toString());
            return null;
        }
    }

    /** Returns point-major values or null. Coordinates are integral block positions. */
    public float[] trySample(double[] packed, int count, BooleanSupplier canceled) {
        if (failed || closed || !GpuPolicy.enabled() || packed == null || count <= 0 || count > MAX_POINTS
                || packed.length != (long) count * 3 || stopped(canceled)) return null;
        for (double value : packed) {
            // Vanilla worldgen coordinate domain; out-of-world/modded coordinates
            // must not overflow the shader's floor/int conversion.
            if (!Double.isFinite(value) || value != Math.rint(value) || Math.abs(value) > 30_000_000) return null;
        }
        try {
            final byte[] layers = kernel.layerBytes().length == 0 ? NO_LAYERS : kernel.layerBytes();
            // Recheck under the queue lock: a waiting pass must observe off/close
            // after another pass drains. VulkanGpu also serializes native close.
            final float[] result;
            synchronized (gpu) {
                if (failed || closed || !GpuPolicy.enabled() || stopped(canceled) || !gpu.isAvailable()) return null;
                result = gpu.dispatchGridWithLayers(kernel.glsl(), packed, count, count * CHANNELS, layers,
                        () -> stopped(canceled) || !GpuPolicy.enabled());
            }
            if (result == null || result.length != count * CHANNELS) return null;
            recheckRows(exact, packed, result, count,
                    () -> stopped(canceled) || !GpuPolicy.enabled() || closed);
            return stopped(canceled) || closed || !GpuPolicy.enabled() ? null : result;
        } catch (CancellationException e) {
            return null;
        } catch (RuntimeException | LinkageError e) {
            failed = true;
            WorldPreview.LOGGER.warn("[GPU] climate sampling failed, reverting to CPU: {}", e.toString());
            return null;
        }
    }

    /** Recheck marked rows before either quantization consumer sees them. */
    static void recheckRows(Climate.Sampler exact, double[] packed, float[] result, int count,
                            BooleanSupplier canceled) {
        for (int i = 0; i < count; i++) {
            if ((i & 63) == 0 && stopped(canceled)) throw new CancellationException();
            int c = i * CHANNELS;
            boolean uncertain = false;
            for (int j = 0; j < CHANNELS; j++) {
                float v = result[c + j];
                uncertain |= !Float.isFinite(v) || (v != 0 && Math.abs(v) < Float.MIN_NORMAL);
            }
            if (uncertain) {
                int p = i * 3;
                int x = (int) packed[p], y = (int) packed[p + 1], z = (int) packed[p + 2];
                result[c] = exact.temperature().sampleValue(x, y, z);
                result[c + 1] = exact.humidity().sampleValue(x, y, z);
                result[c + 2] = exact.continentalness().sampleValue(x, y, z);
                result[c + 3] = exact.erosion().sampleValue(x, y, z);
                result[c + 4] = exact.depth().sampleValue(x, y, z);
                result[c + 5] = exact.weirdness().sampleValue(x, y, z);
            }
        }
    }

    private static boolean stopped(BooleanSupplier canceled) {
        return canceled.getAsBoolean() || Thread.currentThread().isInterrupted();
    }

    int layerCount() { return kernel.layerCount(); }
    boolean isFailed() { return failed; }

    @Override public void close() {
        synchronized (gpu) {
            if (closed) return;
            closed = true;
            if (ownsGpu) gpu.close();
        }
    }

    private static List<DensityGraph26.Node> children(DensityGraph26.Node node) {
        List<DensityGraph26.Node> children = new ArrayList<>(node.in);
        if (node.spline != null) splineChildren(node.spline, children);
        return children;
    }

    private static void splineChildren(DensityGraph26.SplineTree tree, List<DensityGraph26.Node> children) {
        if (tree instanceof DensityGraph26.SplineMultipoint part) {
            children.add(part.coordinate());
            for (var value : part.values()) splineChildren(value, children);
        }
    }

    private static boolean supported(DensityGraph26.Node root) {
        final Set<DensityGraph26.Node> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        final List<DensityGraph26.Node> pending = new ArrayList<>(List.of(root));
        while (!pending.isEmpty()) {
            var node = pending.removeLast();
            if (!seen.add(node)) continue;
            switch (node.kind) {
                case INTERPOLATED, BLENDED_NOISE, FIND_TOP_SURFACE -> { return false; }
                default -> { }
            }
            // Unknown/exceptional graph constants cannot be given Java float
            // semantics by a shader that is allowed to flush denormals.
            if (!normalOrZero(node.f0) || !normalOrZero(node.f1)
                    || !Double.isFinite(node.d0) || !Double.isFinite(node.d1)) return false;
            if (node.numbers != null) for (float number : node.numbers) if (!normalOrZero(number)) return false;
            if (node.spline != null && !supportedSpline(node.spline)) return false;
            pending.addAll(children(node));
        }
        return true;
    }

    private static boolean normalOrZero(float v) {
        return Float.isFinite(v) && (v == 0 || Math.abs(v) >= Float.MIN_NORMAL);
    }

    private static boolean supportedSpline(DensityGraph26.SplineTree tree) {
        if (tree instanceof DensityGraph26.SplineConstant constant) return normalOrZero(constant.value());
        var part = (DensityGraph26.SplineMultipoint) tree;
        for (float v : part.locations()) if (!normalOrZero(v)) return false;
        for (float v : part.derivatives()) if (!normalOrZero(v)) return false;
        for (var value : part.values()) if (!supportedSpline(value)) return false;
        return true;
    }

    private static boolean hasNoise(DensityGraph26.Node root) {
        final Set<DensityGraph26.Node> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        final List<DensityGraph26.Node> pending = new ArrayList<>(List.of(root));
        while (!pending.isEmpty()) {
            var node = pending.removeLast();
            if (!seen.add(node)) continue;
            switch (node.kind) {
                case NOISE, SHIFT, SHIFT_A, SHIFT_B -> { return true; }
                default -> { }
            }
            pending.addAll(children(node));
        }
        return false;
    }
}
