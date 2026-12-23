// Modified from original World Preview (https://modrinth.com/mod/world-preview).
// See CHANGES.md for details.
package caeruleusTait.world.preview.backend.worker.gpu;

import java.util.function.BooleanSupplier;

/**
 * Parent-visible surface of the compute device.
 *
 * <p>The implementation is {@link GlCompute}, an OpenGL compute context over
 * Minecraft's own LWJGL bindings, so this game version needs nothing bundled.
 * Only JDK types cross this boundary.</p>
 *
 * <p>The scanner and surface sampler talk to this interface exclusively; a
 * missing device, a failed shader build or a lost device surfaces as
 * {@code null}/exception and the caller keeps the CPU path.</p>
 */
public interface GpuCompute extends AutoCloseable {

    boolean supportsFloat64();

    String deviceName();

    /** False after {@link #close()} or a terminal device failure. */
    boolean isAvailable();

    /**
     * Runs a kernel with a packed double parameter block and an explicit
     * invocation count. Binding 0 exposes exactly {@code params.length}
     * doubles, binding 1 exposes exactly {@code outCount} floats and optional
     * binding 2 exactly {@code layerData.length} bytes.
     */
    float[] dispatchGridWithLayers(String glsl, double[] params, int invocationCount, int outCount,
                                   byte[] layerData, BooleanSupplier isCanceled);

    /** Integer-output variant of {@link #dispatchGridWithLayers}; preserves every output bit. */
    int[] dispatchIntGridWithLayers(String glsl, double[] params, int invocationCount, int outCount,
                                    byte[] layerData, BooleanSupplier isCanceled);

    /** Same as {@link #dispatchGridWithLayers} for packed {@code (x,y,z)} double input. */
    float[] dispatchF64WithLayers(String glsl, double[] input, int outCount,
                                  byte[] layerData, BooleanSupplier isCanceled);

    /**
     * Runs the upper-graph scan kernel. Binding 0 is {@code float corners[]},
     * binding 1 {@code uint heights[]}, binding 2 the int parameter block.
     */
    int[] dispatchScan(String glsl, float[] corners, int outCount, int[] params);

    /** One column per invocation; {@code params[6]} must equal {@code columns}. */
    int[] dispatchStreaming(String glsl, double[] params, int columns,
                            byte[] layerData, BooleanSupplier isCanceled);

    /** One workgroup processes several columns, each split across {@code lanes} invocations. */
    int[] dispatchStreamingLanes(String glsl, double[] params, int columns, int lanes,
                                 byte[] layerData, BooleanSupplier isCanceled);

    /** Metadata-driven corner grid followed by a device-resident height reduction. */
    int[] dispatchHeightGrid(String cornerGlsl, String scanGlsl, double[] input, int positions,
                             int cornerCount, byte[] layerData, int[] params,
                             BooleanSupplier isCanceled);

    /**
     * Asks the device to build kernels on a background thread from now on. With background
     * builds a dispatch whose kernel is not built yet throws {@code CancellationException}
     * instead of blocking, and {@link #isReady} reports when the kernel can run. The default
     * keeps the synchronous behaviour of other implementations.
     */
    default void buildInBackground(boolean background) {
    }

    /**
     * False when at least one given kernel is not built yet; such kernels are queued for a
     * background build. Kernels that failed to build count as ready so their dispatch fails
     * fast exactly as before. Always true without background builds.
     */
    default boolean isReady(String... glsl) {
        return true;
    }

    @Override
    void close();
}
