// Modified from original World Preview (https://modrinth.com/mod/world-preview).
// See CHANGES.md for details.
package caeruleusTait.world.preview.backend.worker.gpu;

import org.lwjgl.PointerBuffer;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.util.shaderc.Shaderc;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VkApplicationInfo;
import org.lwjgl.vulkan.VkBufferCreateInfo;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkCommandBufferAllocateInfo;
import org.lwjgl.vulkan.VkCommandBufferBeginInfo;
import org.lwjgl.vulkan.VkCommandPoolCreateInfo;
import org.lwjgl.vulkan.VkComputePipelineCreateInfo;
import org.lwjgl.vulkan.VkDescriptorBufferInfo;
import org.lwjgl.vulkan.VkDescriptorPoolCreateInfo;
import org.lwjgl.vulkan.VkDescriptorPoolSize;
import org.lwjgl.vulkan.VkDescriptorSetAllocateInfo;
import org.lwjgl.vulkan.VkDescriptorSetLayoutBinding;
import org.lwjgl.vulkan.VkDescriptorSetLayoutCreateInfo;
import org.lwjgl.vulkan.VkDevice;
import org.lwjgl.vulkan.VkDeviceCreateInfo;
import org.lwjgl.vulkan.VkDeviceQueueCreateInfo;
import org.lwjgl.vulkan.VkInstance;
import org.lwjgl.vulkan.VkInstanceCreateInfo;
import org.lwjgl.vulkan.VkMemoryAllocateInfo;
import org.lwjgl.vulkan.VkMemoryBarrier;
import org.lwjgl.vulkan.VkMemoryRequirements;
import org.lwjgl.vulkan.VkPhysicalDevice;
import org.lwjgl.vulkan.VkPhysicalDeviceFeatures;
import org.lwjgl.vulkan.VkPhysicalDeviceMemoryProperties;
import org.lwjgl.vulkan.VkPhysicalDeviceProperties;
import org.lwjgl.vulkan.VkPipelineLayoutCreateInfo;
import org.lwjgl.vulkan.VkPipelineShaderStageCreateInfo;
import org.lwjgl.vulkan.VkQueue;
import org.lwjgl.vulkan.VkQueueFamilyProperties;
import org.lwjgl.vulkan.VkShaderModuleCreateInfo;
import org.lwjgl.vulkan.VkSubmitInfo;
import org.lwjgl.vulkan.VkWriteDescriptorSet;

import java.nio.ByteBuffer;
import java.nio.DoubleBuffer;
import java.nio.FloatBuffer;
import java.nio.IntBuffer;
import java.nio.LongBuffer;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CancellationException;
import java.util.function.BooleanSupplier;

import static org.lwjgl.system.MemoryStack.stackPush;
import static org.lwjgl.vulkan.VK10.*;

/**
 * Headless Vulkan compute helper for the 26.3 GPU height scanner.
 *
 * <p>Creates its own {@code VkInstance}/{@code VkDevice} with a compute queue, so
 * it never touches the game's RenderPearl device or render thread. Shaders are
 * compiled from GLSL at runtime with the {@code lwjgl-shaderc} module that ships
 * with 26.3. Any failure (no device, no shaderFloat64, compilation, device loss)
 * is reported to the caller, which falls back to the CPU height scan.</p>
 */
public final class VulkanGpu implements AutoCloseable {
    private static final int LOCAL_SIZE = 64;
    private static final int INPUT = 0;
    private static final int OUTPUT = 1;
    private static final int CORNERS = 2;
    private static final int LAYERS = 3;
    private static final int PARAMS = 4;
    private static final int MAX_PASSES = 3;
    private static final int MAX_PIPELINES = 32;
    private static final BooleanSupplier NEVER_CANCELED = () -> false;

    private final VkInstance instance;
    private final VkDevice device;
    private final VkQueue queue;
    private final boolean float64;
    private final long commandPool;
    private final String deviceName;
    private final int[] memoryTypeFlags;
    private final long maxStorageBufferRange;
    private final int maxDispatchGroups;
    private final Map<String, CachedPipeline> pipelines = new LinkedHashMap<>(16, 0.75f, true);
    // All access, including host reads/writes, is serialized by this object's monitor.
    // A slot grows only when needed; its descriptor always exposes the current logical size.
    private final GpuBuffer[] buffers = new GpuBuffer[5];
    private boolean closed;
    private boolean deviceLost;
    private boolean terminalFailure;
    private boolean submissionPending;
    private VkCommandBuffer command;
    private long descriptorPool;
    private long bufferAllocations;
    private long layerUploads;
    private long layerUploadBytes;
    private long commandBufferAllocations;
    private long descriptorPoolCreations;

    private record CachedPipeline(long setLayout, long pipelineLayout, long pipeline,
                                  int bindingCount) {
    }

    private VulkanGpu(VkInstance instance, VkDevice device, VkQueue queue,
                      boolean float64, long commandPool, String deviceName,
                      int[] memoryTypeFlags, long maxStorageBufferRange, int maxDispatchGroups) {
        this.instance = instance;
        this.device = device;
        this.queue = queue;
        this.float64 = float64;
        this.commandPool = commandPool;
        this.deviceName = deviceName;
        this.memoryTypeFlags = memoryTypeFlags;
        this.maxStorageBufferRange = maxStorageBufferRange;
        this.maxDispatchGroups = maxDispatchGroups;
    }

    /** Returns null when Vulkan is unavailable; never throws for a missing driver. */
    public static VulkanGpu createOrNull() {
        try {
            return create();
        } catch (Throwable t) {
            System.out.println("VULKAN unavailable: " + t);
            return null;
        }
    }

    private static VulkanGpu create() {
        VkInstance instance = null;
        VkDevice device = null;
        long commandPool = 0;
        boolean success = false;
        try (MemoryStack stack = stackPush()) {
            VkApplicationInfo appInfo = VkApplicationInfo.calloc(stack)
                    .sType(VK_STRUCTURE_TYPE_APPLICATION_INFO)
                    .pApplicationName(stack.UTF8("world-preview-gpu-test"))
                    .applicationVersion(VK_MAKE_VERSION(1, 0, 0))
                    .pEngineName(stack.UTF8("none"))
                    .engineVersion(VK_MAKE_VERSION(1, 0, 0))
                    .apiVersion(VK_MAKE_VERSION(1, 1, 0));
            VkInstanceCreateInfo instanceInfo = VkInstanceCreateInfo.calloc(stack)
                    .sType(VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO)
                    .pApplicationInfo(appInfo);
            PointerBuffer pInstance = stack.mallocPointer(1);
            check(vkCreateInstance(instanceInfo, null, pInstance), "vkCreateInstance");
            instance = new VkInstance(pInstance.get(0), instanceInfo);

            IntBuffer count = stack.mallocInt(1);
            check(vkEnumeratePhysicalDevices(instance, count, null), "vkEnumeratePhysicalDevices(count)");
            if (count.get(0) == 0) {
                throw new IllegalStateException("no Vulkan physical device");
            }
            PointerBuffer devices = stack.mallocPointer(count.get(0));
            check(vkEnumeratePhysicalDevices(instance, count, devices), "vkEnumeratePhysicalDevices");

            VkPhysicalDevice chosen = null;
            int chosenQueue = -1;
            VkPhysicalDeviceProperties chosenProps = null;
            for (int d = 0; d < count.get(0); d++) {
                VkPhysicalDevice candidate = new VkPhysicalDevice(devices.get(d), instance);
                IntBuffer qCount = stack.mallocInt(1);
                vkGetPhysicalDeviceQueueFamilyProperties(candidate, qCount, null);
                VkQueueFamilyProperties.Buffer qProps = VkQueueFamilyProperties.malloc(qCount.get(0), stack);
                vkGetPhysicalDeviceQueueFamilyProperties(candidate, qCount, qProps);
                int qf = -1;
                for (int i = 0; i < qCount.get(0); i++) {
                    if ((qProps.get(i).queueFlags() & VK_QUEUE_COMPUTE_BIT) != 0) {
                        qf = i;
                        break;
                    }
                }
                if (qf < 0) {
                    continue;
                }
                VkPhysicalDeviceProperties props = VkPhysicalDeviceProperties.malloc(stack);
                vkGetPhysicalDeviceProperties(candidate, props);
                if (chosen == null || props.deviceType() == VK_PHYSICAL_DEVICE_TYPE_DISCRETE_GPU) {
                    chosen = candidate;
                    chosenQueue = qf;
                    chosenProps = props;
                }
            }
            if (chosen == null) {
                throw new IllegalStateException("no Vulkan compute queue");
            }

            VkPhysicalDeviceFeatures supported = VkPhysicalDeviceFeatures.malloc(stack);
            vkGetPhysicalDeviceFeatures(chosen, supported);
            boolean float64 = supported.shaderFloat64();

            VkPhysicalDeviceFeatures enabled = VkPhysicalDeviceFeatures.calloc(stack)
                    .shaderFloat64(float64);
            VkDeviceQueueCreateInfo.Buffer queueInfo = VkDeviceQueueCreateInfo.calloc(1, stack);
            queueInfo.get(0)
                    .sType(VK_STRUCTURE_TYPE_DEVICE_QUEUE_CREATE_INFO)
                    .queueFamilyIndex(chosenQueue)
                    .pQueuePriorities(stack.floats(1.0f));
            VkDeviceCreateInfo deviceInfo = VkDeviceCreateInfo.calloc(stack)
                    .sType(VK_STRUCTURE_TYPE_DEVICE_CREATE_INFO)
                    .pQueueCreateInfos(queueInfo)
                    .pEnabledFeatures(enabled);
            PointerBuffer pDevice = stack.mallocPointer(1);
            check(vkCreateDevice(chosen, deviceInfo, null, pDevice), "vkCreateDevice");
            device = new VkDevice(pDevice.get(0), chosen, deviceInfo);
            PointerBuffer pQueue = stack.mallocPointer(1);
            vkGetDeviceQueue(device, chosenQueue, 0, pQueue);
            VkQueue queue = new VkQueue(pQueue.get(0), device);

            VkCommandPoolCreateInfo poolInfo = VkCommandPoolCreateInfo.calloc(stack)
                    .sType(VK_STRUCTURE_TYPE_COMMAND_POOL_CREATE_INFO)
                    .flags(VK_COMMAND_POOL_CREATE_RESET_COMMAND_BUFFER_BIT)
                    .queueFamilyIndex(chosenQueue);
            LongBuffer pPool = stack.mallocLong(1);
            check(vkCreateCommandPool(device, poolInfo, null, pPool), "vkCreateCommandPool");

            commandPool = pPool.get(0);
            VkPhysicalDeviceMemoryProperties memoryProperties = VkPhysicalDeviceMemoryProperties.malloc(stack);
            vkGetPhysicalDeviceMemoryProperties(chosen, memoryProperties);
            final int[] memoryTypeFlags = new int[memoryProperties.memoryTypeCount()];
            for (int i = 0; i < memoryTypeFlags.length; i++) {
                memoryTypeFlags[i] = memoryProperties.memoryTypes(i).propertyFlags();
            }
            VulkanGpu gpu = new VulkanGpu(instance, device, queue, float64, commandPool,
                    chosenProps.deviceNameString(), memoryTypeFlags,
                    Integer.toUnsignedLong(chosenProps.limits().maxStorageBufferRange()),
                    chosenProps.limits().maxComputeWorkGroupCount(0));
            success = true;
            return gpu;
        } finally {
            if (!success) {
                if (device != null) {
                    if (commandPool != 0) {
                        vkDestroyCommandPool(device, commandPool, null);
                    }
                    vkDestroyDevice(device, null);
                }
                if (instance != null) {
                    vkDestroyInstance(instance, null);
                }
            }
        }
    }

    public boolean supportsFloat64() {
        return float64;
    }

    public String deviceName() {
        return deviceName;
    }

    /**
     * Runs a compute shader over {@code input.length / 3} packed (x,y,z) doubles.
     *
     * <p>Binding 0 is {@code double in[]}, binding 1 is {@code float out[]}.
     * Returns the raw float results.</p>
     */
    public float[] dispatchF64(String glsl, double[] input, int outCount) {
        return dispatchInternal(glsl, input, outCount, null);
    }

    /** Same as {@link #dispatchF64} plus a third storage buffer with layer data. */
    public float[] dispatchF64WithLayers(String glsl, double[] input, int outCount, byte[] layerData) {
        return dispatchInternal(glsl, input, outCount, layerData);
    }

    synchronized float[] dispatchF64WithLayers(String glsl, double[] input, int outCount,
                                               byte[] layerData, BooleanSupplier isCanceled) {
        return dispatchInternal(glsl, input, outCount, layerData, isCanceled);
    }

    private synchronized float[] dispatchInternal(String glsl, double[] input, int outCount, byte[] layerData) {
        return dispatchInternal(glsl, input, outCount, layerData, NEVER_CANCELED);
    }

    private float[] dispatchInternal(String glsl, double[] input, int outCount,
                                     byte[] layerData, BooleanSupplier isCanceled) {
        Objects.requireNonNull(input, "input");
        return dispatchGridWithLayers(glsl, input, input.length / 3, outCount, layerData, isCanceled);
    }

    /**
     * Runs a kernel with a packed double parameter block and an explicit invocation count.
     * Binding 0 exposes exactly {@code params.length} doubles, binding 1 exposes exactly
     * {@code outCount} floats, and optional read-only binding 2 exposes exactly
     * {@code layerData.length} bytes. The kernel must guard invocations beyond
     * {@code invocationCount} in its final workgroup.
     * Parameters and layer bytes must not be modified by the caller during this call.
     */
    public synchronized float[] dispatchGridWithLayers(String glsl, double[] params,
                                                       int invocationCount, int outCount,
                                                       byte[] layerData, BooleanSupplier isCanceled) {
        ensureAvailable();
        checkCanceled(isCanceled);
        Objects.requireNonNull(glsl, "glsl");
        Objects.requireNonNull(params, "params");
        validateInvocations(invocationCount);
        if (outCount <= 0 || params.length == 0 || (layerData != null && layerData.length == 0)) {
            throw new IllegalArgumentException("dispatch requires nonempty input, output and optional layers");
        }
        try (MemoryStack stack = stackPush()) {
            final GpuBuffer in = hostBuffer(stack, INPUT, (long) params.length * Double.BYTES);
            final GpuBuffer out = hostBuffer(stack, OUTPUT, (long) outCount * Float.BYTES);
            final GpuBuffer layer = layerData == null ? null : hostBuffer(stack, LAYERS, layerData.length);
            mapAndFill(in, params);
            if (layer != null) {
                mapAndFillBytes(layer, layerData);
            }
            execute(isCanceled, new Dispatch(glsl, in, out, layer, invocationCount));
            return readFloats(out, outCount);
        }
    }

    /** Integer-output variant of {@link #dispatchGridWithLayers}; preserves every output bit. */
    public synchronized int[] dispatchIntGridWithLayers(String glsl, double[] params,
                                                       int invocationCount, int outCount,
                                                       byte[] layerData, BooleanSupplier isCanceled) {
        ensureAvailable();
        checkCanceled(isCanceled);
        Objects.requireNonNull(glsl, "glsl");
        Objects.requireNonNull(params, "params");
        validateInvocations(invocationCount);
        if (outCount <= 0 || params.length == 0 || (layerData != null && layerData.length == 0)) {
            throw new IllegalArgumentException("dispatch requires nonempty input, output and optional layers");
        }
        try (MemoryStack stack = stackPush()) {
            final GpuBuffer in = hostBuffer(stack, INPUT, (long) params.length * Double.BYTES);
            final GpuBuffer out = hostBuffer(stack, OUTPUT, (long) outCount * Integer.BYTES);
            final GpuBuffer layer = layerData == null ? null : hostBuffer(stack, LAYERS, layerData.length);
            mapAndFill(in, params);
            if (layer != null) {
                mapAndFillBytes(layer, layerData);
            }
            execute(isCanceled, new Dispatch(glsl, in, out, layer, invocationCount));
            return readInts(out, outCount);
        }
    }

    synchronized int[] dispatchStreaming(String glsl, double[] params, int columns,
                                         byte[] layerData, BooleanSupplier isCanceled) {
        ensureAvailable();
        checkCanceled(isCanceled);
        validateStreaming(params, columns, layerData);
        validateInvocations(columns);
        try (MemoryStack stack = stackPush()) {
            final GpuBuffer in = hostBuffer(stack, INPUT, (long) params.length * Double.BYTES);
            final GpuBuffer out = hostBuffer(stack, OUTPUT, (long) columns * Integer.BYTES);
            final GpuBuffer layers = hostBuffer(stack, LAYERS, layerData.length);
            mapAndFill(in, params);
            mapAndFillBytes(layers, layerData);
            execute(isCanceled, new Dispatch(glsl, in, out, layers, columns));
            return readInts(out, columns);
        }
    }

    /** One workgroup processes several columns, each split across {@code lanes} invocations. */
    synchronized int[] dispatchStreamingLanes(String glsl, double[] params, int columns, int lanes,
                                              byte[] layerData, BooleanSupplier isCanceled) {
        ensureAvailable();
        checkCanceled(isCanceled);
        validateStreaming(params, columns, layerData);
        if (lanes <= 0 || lanes > 64 || LOCAL_SIZE % lanes != 0) {
            throw new IllegalArgumentException("streaming lanes must divide the workgroup size");
        }
        final int invocations = Math.multiplyExact(columns, lanes);
        validateInvocations(invocations);
        try (MemoryStack stack = stackPush()) {
            final GpuBuffer in = hostBuffer(stack, INPUT, (long) params.length * Double.BYTES);
            final GpuBuffer out = hostBuffer(stack, OUTPUT, (long) columns * Integer.BYTES);
            final GpuBuffer layers = hostBuffer(stack, LAYERS, layerData.length);
            mapAndFill(in, params);
            mapAndFillBytes(layers, layerData);
            execute(isCanceled, new Dispatch(glsl, in, out, layers, invocations));
            return readInts(out, columns);
        }
    }

    private static void validateStreaming(double[] params, int columns, byte[] layerData) {
        if (params == null || (params.length != 7 && params.length != 8)
                || columns <= 0 || params[6] != columns) {
            throw new IllegalArgumentException("streaming scan requires seven or eight matching parameters");
        }
        for (double value : params) {
            if (!Double.isFinite(value) || value < Integer.MIN_VALUE || value > Integer.MAX_VALUE
                    || value != (int) value) {
                throw new IllegalArgumentException("streaming scan parameters must be integers in int range");
            }
        }
        final int width = (int) params[2];
        final int stride = (int) params[3];
        if (width <= 0 || stride <= 0 || columns % width != 0
                || (params.length == 7 && (long) width * width != columns)
                || (params.length == 8 && params[7] != 0 && params[7] != 1)
                || params[4] < Integer.MIN_VALUE + 8.0 || params[5] > Integer.MAX_VALUE - 8.0
                || layerData == null || layerData.length == 0) {
            throw new IllegalArgumentException("unsupported streaming scan dimensions or layer data");
        }
        final int rows = columns / width;
        final boolean rowMajor = params.length == 8 && params[7] == 1;
        final int xCount = rowMajor ? width : rows;
        final int zCount = rowMajor ? rows : width;
        if (params[0] + (long) (xCount - 1) * stride > Integer.MAX_VALUE
                || params[1] + (long) (zCount - 1) * stride > Integer.MAX_VALUE) {
            throw new IllegalArgumentException("streaming scan coordinates exceed int range");
        }
    }

    /**
     * Runs the upper-graph scan kernel. Binding 0 is {@code float corners[]},
     * binding 1 is {@code uint heights[]}, binding 2 is the int parameter block.
     * Returns the height words as raw ints (block + 1, or
     * {@link Integer#MIN_VALUE} for a column without positive density).
     *
     * <p>Must use the same monitor as {@link #dispatchF64WithLayers}: all
     * dispatches share one {@code VkQueue} and one command pool, and several
     * heightmap workers call this scanner concurrently. Without this the queue
     * races and the driver reports {@code VK_ERROR_DEVICE_LOST}.</p>
     */
    public synchronized int[] dispatchScan(String glsl, float[] corners, int outCount, int[] params) {
        ensureAvailable();
        validateInvocations(outCount);
        try (MemoryStack stack = stackPush()) {
            final GpuBuffer in = hostBuffer(stack, INPUT, (long) corners.length * Float.BYTES);
            final GpuBuffer out = hostBuffer(stack, OUTPUT, (long) outCount * Integer.BYTES);
            final GpuBuffer param = hostBuffer(stack, PARAMS, (long) params.length * Integer.BYTES);
            mapAndFillFloats(in, corners);
            mapAndFillInts(param, params);
            execute(NEVER_CANCELED, new Dispatch(glsl, in, out, param, outCount));
            return readInts(out, outCount);
        }
    }

    /** Keeps the intermediate corner grid on the device between the two kernels. */
    synchronized int[] dispatchHeightScan(String cornerGlsl, String scanGlsl,
                                          double[] input, int cornerCount, byte[] layerData,
                                          int[] params, BooleanSupplier isCanceled) {
        return dispatchHeightGrid(cornerGlsl, scanGlsl, input, input.length / 3,
                cornerCount, layerData, params, isCanceled);
    }

    /** Metadata-driven corner grid followed by a device-resident height reduction. */
    synchronized int[] dispatchHeightGrid(String cornerGlsl, String scanGlsl,
                                          double[] input, int positions, int cornerCount,
                                          byte[] layerData, int[] params,
                                          BooleanSupplier isCanceled) {
        ensureAvailable();
        if (isCanceled.getAsBoolean()) {
            throw new CancellationException();
        }
        if (params == null || params.length < 11 || params[10] <= 0 || cornerCount <= 0) {
            throw new IllegalArgumentException("height scan requires positive counts and at least 11 parameters");
        }
        validateInvocations(positions);
        validateInvocations(params[10]);
        try (MemoryStack stack = stackPush()) {
            final GpuBuffer in = hostBuffer(stack, INPUT, (long) input.length * Double.BYTES);
            final GpuBuffer corners = hostBuffer(stack, CORNERS, (long) cornerCount * Float.BYTES);
            final GpuBuffer layers = hostBuffer(stack, LAYERS, layerData.length);
            final GpuBuffer out = hostBuffer(stack, OUTPUT, (long) params[10] * Integer.BYTES);
            final GpuBuffer param = hostBuffer(stack, PARAMS, (long) params.length * Integer.BYTES);
            mapAndFill(in, input);
            mapAndFillBytes(layers, layerData);
            mapAndFillInts(param, params);
            checkCanceled(isCanceled);
            execute(isCanceled, new Dispatch(cornerGlsl, in, corners, layers, positions),
                    new Dispatch(scanGlsl, corners, out, param, params[10]));
            return readInts(out, params[10]);
        }
    }

    /**
     * Evaluates column invariants once, then corners, keeping the column cache
     * after the {@code cornerCount} results in the same output SSBO.
     * Input starts with {@code [levels, positions, columns]}, then packed x/y/z.
     */
    synchronized float[] dispatchColumnCached(String columnGlsl, String cornerGlsl,
                                              double[] input, int cornerCount,
                                              int valuesPerColumn, byte[] layerData) {
        return dispatchColumnCached(columnGlsl, cornerGlsl, input, cornerCount, valuesPerColumn, layerData, false);
    }

    synchronized float[] dispatchColumnCachedGrid(String columnGlsl, String cornerGlsl,
                                                  double[] input, int cornerCount,
                                                  int valuesPerColumn, byte[] layerData) {
        return dispatchColumnCached(columnGlsl, cornerGlsl, input, cornerCount, valuesPerColumn, layerData, true);
    }

    private float[] dispatchColumnCached(String columnGlsl, String cornerGlsl,
                                         double[] input, int cornerCount, int valuesPerColumn,
                                         byte[] layerData, boolean gridCoordinates) {
        ensureAvailable();
        final ColumnDimensions dimensions = gridCoordinates
                ? validateColumnGrid(input, cornerCount, valuesPerColumn, layerData)
                : validateColumnCache(input, cornerCount, valuesPerColumn, layerData);
        validateInvocations(dimensions.columns());
        validateInvocations(dimensions.positions());
        try (MemoryStack stack = stackPush()) {
            final GpuBuffer in = hostBuffer(stack, INPUT, (long) input.length * Double.BYTES);
            final GpuBuffer out = hostBuffer(stack, CORNERS, (long) dimensions.floatCapacity() * Float.BYTES);
            final GpuBuffer layers = hostBuffer(stack, LAYERS, layerData.length);
            mapAndFill(in, input);
            mapAndFillBytes(layers, layerData);
            execute(NEVER_CANCELED,
                    new Dispatch(columnGlsl, in, out, layers, dimensions.columns()),
                    new Dispatch(cornerGlsl, in, out, layers, dimensions.positions()));
            return readFloats(out, cornerCount);
        }
    }

    /** Keeps the column cache and corner grid on the device through the height scan. */
    synchronized int[] dispatchHeightScanColumnCached(String columnGlsl, String cornerGlsl, String scanGlsl,
                                                      double[] input, int cornerCount, int valuesPerColumn,
                                                      byte[] layerData, int[] params,
                                                      BooleanSupplier isCanceled) {
        return dispatchHeightColumnCached(columnGlsl, cornerGlsl, scanGlsl, input, cornerCount,
                valuesPerColumn, layerData, params, isCanceled, false);
    }

    synchronized int[] dispatchHeightGridColumnCached(String columnGlsl, String cornerGlsl, String scanGlsl,
                                                      double[] input, int cornerCount, int valuesPerColumn,
                                                      byte[] layerData, int[] params,
                                                      BooleanSupplier isCanceled) {
        return dispatchHeightColumnCached(columnGlsl, cornerGlsl, scanGlsl, input, cornerCount,
                valuesPerColumn, layerData, params, isCanceled, true);
    }

    private int[] dispatchHeightColumnCached(String columnGlsl, String cornerGlsl, String scanGlsl,
                                             double[] input, int cornerCount, int valuesPerColumn,
                                             byte[] layerData, int[] params,
                                             BooleanSupplier isCanceled, boolean gridCoordinates) {
        ensureAvailable();
        checkCanceled(isCanceled);
        final ColumnDimensions dimensions = gridCoordinates
                ? validateColumnGrid(input, cornerCount, valuesPerColumn, layerData)
                : validateColumnCache(input, cornerCount, valuesPerColumn, layerData);
        if (params == null || params.length < 11) {
            throw new IllegalArgumentException("height scan requires at least 11 parameters");
        }
        if (params[8] != dimensions.levels() || params[10] != dimensions.columns()
                || params[9] <= 0 || Math.multiplyExact(dimensions.positions(), params[9]) != cornerCount) {
            throw new IllegalArgumentException("height scan parameters do not match column cache dimensions");
        }
        if (params.length != 11 && params.length != Math.addExact(11, dimensions.columns())) {
            throw new IllegalArgumentException("height scan column mapping must contain one entry per column");
        }
        validateInvocations(dimensions.columns());
        validateInvocations(dimensions.positions());
        try (MemoryStack stack = stackPush()) {
            final GpuBuffer in = hostBuffer(stack, INPUT, (long) input.length * Double.BYTES);
            final GpuBuffer corners = hostBuffer(stack, CORNERS, (long) dimensions.floatCapacity() * Float.BYTES);
            final GpuBuffer layers = hostBuffer(stack, LAYERS, layerData.length);
            final GpuBuffer out = hostBuffer(stack, OUTPUT, (long) dimensions.columns() * Integer.BYTES);
            final GpuBuffer param = hostBuffer(stack, PARAMS, (long) params.length * Integer.BYTES);
            mapAndFill(in, input);
            mapAndFillBytes(layers, layerData);
            mapAndFillInts(param, params);
            checkCanceled(isCanceled);
            execute(isCanceled,
                    new Dispatch(columnGlsl, in, corners, layers, dimensions.columns()),
                    new Dispatch(cornerGlsl, in, corners, layers, dimensions.positions()),
                    new Dispatch(scanGlsl, corners, out, param, dimensions.columns()));
            return readInts(out, dimensions.columns());
        }
    }

    private static ColumnDimensions validateColumnCache(double[] input, int cornerCount,
                                                         int valuesPerColumn, byte[] layerData) {
        if (input == null || input.length < 3) {
            throw new IllegalArgumentException("column cache input requires levels, positions and columns");
        }
        final int levels = positiveIntMetadata(input[0], "levels");
        final int positions = positiveIntMetadata(input[1], "positions");
        final int columns = positiveIntMetadata(input[2], "columns");
        if (Math.multiplyExact(levels, columns) != positions
                || Math.addExact(3, Math.multiplyExact(positions, 3)) != input.length) {
            throw new IllegalArgumentException("column cache input length does not match its dimensions");
        }
        if (cornerCount <= 0 || cornerCount % positions != 0 || valuesPerColumn <= 0) {
            throw new IllegalArgumentException("column cache requires positive values per column and whole corner roots");
        }
        if (layerData == null || layerData.length == 0) {
            throw new IllegalArgumentException("column cache requires layer data for binding 2");
        }
        final int capacity = Math.addExact(cornerCount, Math.multiplyExact(columns, valuesPerColumn));
        return new ColumnDimensions(levels, positions, columns, capacity);
    }

    /** Grid kernels retain the packed cache's first three dimensions, without its xyz tail. */
    private static ColumnDimensions validateColumnGrid(double[] input, int cornerCount,
                                                        int valuesPerColumn, byte[] layerData) {
        if (input == null || input.length < 10) {
            throw new IllegalArgumentException("corner grid requires ten metadata values");
        }
        for (double value : input) {
            if (!Double.isFinite(value) || value < Integer.MIN_VALUE || value > Integer.MAX_VALUE
                    || value != (int) value) {
                throw new IllegalArgumentException("corner grid metadata must be int coordinates and dimensions");
            }
        }
        final int levels = positiveIntMetadata(input[0], "levels");
        final int positions = positiveIntMetadata(input[1], "positions");
        final int columns = positiveIntMetadata(input[2], "columns");
        final int width = positiveIntMetadata(input[3], "width");
        if (Math.multiplyExact(levels, columns) != positions || cornerCount <= 0
                || cornerCount % positions != 0 || valuesPerColumn <= 0
                || layerData == null || layerData.length == 0
                || input[7] + (long) (levels - 1) * 8 > Integer.MAX_VALUE
                || (input[9] != 0 && input[9] != 1)) {
            throw new IllegalArgumentException("corner grid dimensions do not match the cache");
        }
        final int mode = (int) input[8];
        if (mode == 2) {
            if (columns % width != 0 || input.length != 10L + width + columns / width) {
                throw new IllegalArgumentException("sparse corner grid requires complete X/Z axes");
            }
        } else {
            if ((mode != 0 && mode != 1) || input[4] <= 0
                    || input.length != 10L + (mode == 1 ? columns : 0)) {
                throw new IllegalArgumentException("corner grid requires a regular lattice or active-column mapping");
            }
            // Check the same integer domain as the old host-expanded coordinates.
            final int checks = mode == 1 ? columns : 1;
            for (int i = 0; i < checks; i++) {
                final int original = mode == 1 ? (int) input[10 + i] : columns - 1;
                if (original < 0) throw new IllegalArgumentException("negative active column");
                final long major = (long) (original / width) * (int) input[4];
                // For a regular lattice, the last column need not be at its widest row.
                final long minor = (long) (mode == 1 ? original % width : Math.min(width, columns) - 1)
                        * (int) input[4];
                final long dx = input[9] == 1 ? minor : major;
                final long dz = input[9] == 1 ? major : minor;
                if (dx > Integer.MAX_VALUE || dz > Integer.MAX_VALUE
                        || input[5] + dx > Integer.MAX_VALUE || input[6] + dz > Integer.MAX_VALUE) {
                    throw new IllegalArgumentException("corner grid coordinates exceed int range");
                }
            }
        }
        final int capacity = Math.addExact(cornerCount, Math.multiplyExact(columns, valuesPerColumn));
        return new ColumnDimensions(levels, positions, columns, capacity);
    }

    private static int positiveIntMetadata(double value, String name) {
        if (!(value >= 1.0 && value <= Integer.MAX_VALUE) || value != (int) value) {
            throw new IllegalArgumentException(name + " must be a positive integer in int range");
        }
        return (int) value;
    }

    private record ColumnDimensions(int levels, int positions, int columns, int floatCapacity) {
    }

    private record Dispatch(String glsl, GpuBuffer input, GpuBuffer output,
                            GpuBuffer extra, int invocations) {
    }

    private CachedPipeline pipeline(String glsl, int bindingCount) {
        CachedPipeline cached = pipelines.get(glsl);
        if (cached != null) {
            if (cached.bindingCount() != bindingCount) {
                throw new IllegalArgumentException("shader binding count changed");
            }
            return cached;
        }
        try (MemoryStack stack = stackPush()) {
            long setLayout = 0;
            long module = 0;
            long layout = 0;
            long computePipeline = 0;
            ByteBuffer spv = null;
            boolean installed = false;
            try {
                setLayout = createDescriptorSetLayout(device, stack, bindingCount);
                spv = compileGlsl(glsl);
                VkShaderModuleCreateInfo moduleInfo = VkShaderModuleCreateInfo.calloc(stack)
                        .sType(VK_STRUCTURE_TYPE_SHADER_MODULE_CREATE_INFO)
                        .pCode(spv);
                LongBuffer pModule = stack.mallocLong(1);
                checkDevice(vkCreateShaderModule(device, moduleInfo, null, pModule), "vkCreateShaderModule");
                module = pModule.get(0);
                VkPipelineShaderStageCreateInfo stage = VkPipelineShaderStageCreateInfo.calloc(stack)
                        .sType(VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO)
                        .stage(VK_SHADER_STAGE_COMPUTE_BIT)
                        .module(module)
                        .pName(stack.UTF8("main"));
                VkPipelineLayoutCreateInfo layoutInfo = VkPipelineLayoutCreateInfo.calloc(stack)
                        .sType(VK_STRUCTURE_TYPE_PIPELINE_LAYOUT_CREATE_INFO)
                        .pSetLayouts(stack.longs(setLayout));
                LongBuffer pLayout = stack.mallocLong(1);
                checkDevice(vkCreatePipelineLayout(device, layoutInfo, null, pLayout), "vkCreatePipelineLayout");
                layout = pLayout.get(0);
                VkComputePipelineCreateInfo.Buffer info = VkComputePipelineCreateInfo.calloc(1, stack);
                info.get(0).sType(VK_STRUCTURE_TYPE_COMPUTE_PIPELINE_CREATE_INFO).stage(stage).layout(layout);
                LongBuffer pPipeline = stack.callocLong(1);
                final int status = vkCreateComputePipelines(device, VK_NULL_HANDLE, info, null, pPipeline);
                computePipeline = pPipeline.get(0);
                checkDevice(status, "vkCreateComputePipelines");
                cached = new CachedPipeline(setLayout, layout, computePipeline, bindingCount);
                pipelines.put(glsl, cached);
                installed = true;
                return cached;
            } finally {
                if (module != 0) {
                    vkDestroyShaderModule(device, module, null);
                }
                if (spv != null) {
                    MemoryUtil.memFree(spv);
                }
                if (!installed) {
                    if (computePipeline != 0) {
                        vkDestroyPipeline(device, computePipeline, null);
                    }
                    if (layout != 0) {
                        vkDestroyPipelineLayout(device, layout, null);
                    }
                    if (setLayout != 0) {
                        vkDestroyDescriptorSetLayout(device, setLayout, null);
                    }
                }
            }
        }
    }

    private void execute(BooleanSupplier isCanceled, Dispatch... dispatches) {
        checkCanceled(isCanceled);
        if (dispatches.length == 0 || dispatches.length > MAX_PASSES) {
            throw new IllegalArgumentException("unsupported compute pass count");
        }
        // The previous submission has completed before this monitor can be acquired.
        // Evict before resolving any pass so no current pipeline can be destroyed.
        while (pipelines.size() > MAX_PIPELINES - MAX_PASSES) {
            final var oldest = pipelines.entrySet().iterator();
            final CachedPipeline cached = oldest.next().getValue();
            oldest.remove();
            destroyPipeline(cached);
        }
        final CachedPipeline[] cached = new CachedPipeline[dispatches.length];
        for (int i = 0; i < dispatches.length; i++) {
            checkCanceled(isCanceled);
            validateInvocations(dispatches[i].invocations());
            cached[i] = pipeline(dispatches[i].glsl(), dispatches[i].extra() == null ? 2 : 3);
        }
        try (MemoryStack stack = stackPush()) {
            if (command == null) {
                VkCommandBufferAllocateInfo alloc = VkCommandBufferAllocateInfo.calloc(stack)
                        .sType(VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO)
                        .commandPool(commandPool).level(VK_COMMAND_BUFFER_LEVEL_PRIMARY).commandBufferCount(1);
                PointerBuffer pCommand = stack.mallocPointer(1);
                checkDevice(vkAllocateCommandBuffers(device, alloc, pCommand), "vkAllocateCommandBuffers");
                command = new VkCommandBuffer(pCommand.get(0), device);
                commandBufferAllocations++;
            } else {
                checkDevice(vkResetCommandBuffer(command, 0), "vkResetCommandBuffer");
            }
            if (descriptorPool == 0) {
                descriptorPool = createDescriptorPool(device, stack, MAX_PASSES * 3, MAX_PASSES);
                descriptorPoolCreations++;
            } else {
                checkDevice(vkResetDescriptorPool(device, descriptorPool, 0), "vkResetDescriptorPool");
            }
            VkCommandBufferBeginInfo begin = VkCommandBufferBeginInfo.calloc(stack)
                    .sType(VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO)
                    .flags(VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT);
            checkDevice(vkBeginCommandBuffer(command, begin), "vkBeginCommandBuffer");
            for (int i = 0; i < dispatches.length; i++) {
                final Dispatch pass = dispatches[i];
                final CachedPipeline shader = cached[i];
                final long set = descriptorSet(stack, descriptorPool, shader, pass);
                vkCmdBindPipeline(command, VK_PIPELINE_BIND_POINT_COMPUTE, shader.pipeline());
                vkCmdBindDescriptorSets(command, VK_PIPELINE_BIND_POINT_COMPUTE, shader.pipelineLayout(),
                        0, stack.longs(set), null);
                vkCmdDispatch(command, dispatchGroups(pass.invocations()), 1, 1);
                final boolean last = i == dispatches.length - 1;
                VkMemoryBarrier.Buffer barrier = VkMemoryBarrier.calloc(1, stack);
                // Later passes may both read the cache and write corners in the same SSBO.
                barrier.get(0).sType(VK_STRUCTURE_TYPE_MEMORY_BARRIER)
                        .srcAccessMask(VK_ACCESS_SHADER_WRITE_BIT)
                        .dstAccessMask(last ? VK_ACCESS_HOST_READ_BIT
                                : VK_ACCESS_SHADER_READ_BIT | VK_ACCESS_SHADER_WRITE_BIT);
                vkCmdPipelineBarrier(command, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                        last ? VK_PIPELINE_STAGE_HOST_BIT : VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                        0, barrier, null, null);
            }
            checkDevice(vkEndCommandBuffer(command), "vkEndCommandBuffer");
            checkCanceled(isCanceled);
            VkSubmitInfo submit = VkSubmitInfo.calloc(stack).sType(VK_STRUCTURE_TYPE_SUBMIT_INFO)
                    .pCommandBuffers(stack.pointers(command));
            final int submitStatus = vkQueueSubmit(queue, submit, VK_NULL_HANDLE);
            if (submitStatus != VK_SUCCESS) {
                terminalFailure = true;
                checkDevice(submitStatus, "vkQueueSubmit");
            }
            submissionPending = true;
            try {
                final int waitStatus = vkQueueWaitIdle(queue);
                if (waitStatus == VK_SUCCESS || waitStatus == VK_ERROR_DEVICE_LOST) {
                    submissionPending = false;
                } else {
                    terminalFailure = true;
                    final int drainStatus = vkDeviceWaitIdle(device);
                    if (drainStatus == VK_SUCCESS || drainStatus == VK_ERROR_DEVICE_LOST) {
                        submissionPending = false;
                    }
                    checkDevice(drainStatus, "vkDeviceWaitIdle after failed queue wait");
                }
                checkDevice(waitStatus, "vkQueueWaitIdle");
            } finally {
                // Unknown completion forbids resetting, overwriting or freeing any slot.
                // close() retries the drain and retains everything if that also fails.
                if (submissionPending) {
                    terminalFailure = true;
                }
            }
        }
    }

    private static int dispatchGroups(int invocations) {
        return (int) (((long) invocations + LOCAL_SIZE - 1) / LOCAL_SIZE);
    }

    private void validateInvocations(int invocations) {
        if (invocations <= 0 || dispatchGroups(invocations) > maxDispatchGroups) {
            throw new IllegalArgumentException("compute invocation count exceeds device limits");
        }
    }

    private long descriptorSet(MemoryStack stack, long pool, CachedPipeline shader, Dispatch pass) {
        VkDescriptorSetAllocateInfo alloc = VkDescriptorSetAllocateInfo.calloc(stack)
                .sType(VK_STRUCTURE_TYPE_DESCRIPTOR_SET_ALLOCATE_INFO)
                .descriptorPool(pool).pSetLayouts(stack.longs(shader.setLayout()));
        LongBuffer pSet = stack.mallocLong(1);
        checkDevice(vkAllocateDescriptorSets(device, alloc, pSet), "vkAllocateDescriptorSets");
        final long set = pSet.get(0);
        final GpuBuffer[] buffers = {pass.input(), pass.output(), pass.extra()};
        VkWriteDescriptorSet.Buffer writes = VkWriteDescriptorSet.calloc(shader.bindingCount(), stack);
        for (int i = 0; i < shader.bindingCount(); i++) {
            VkDescriptorBufferInfo.Buffer info = VkDescriptorBufferInfo.calloc(1, stack);
            // Pooled capacity may exceed this call's data. SSBO .length() must see
            // the logical range (not stale tails from an earlier, larger dispatch).
            info.get(0).buffer(buffers[i].buffer).offset(0).range(buffers[i].size);
            writes.get(i).sType(VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET)
                    .dstSet(set).dstBinding(i).descriptorCount(1)
                    .descriptorType(VK_DESCRIPTOR_TYPE_STORAGE_BUFFER).pBufferInfo(info);
        }
        vkUpdateDescriptorSets(device, writes, null);
        return set;
    }

    private static void checkCanceled(BooleanSupplier isCanceled) {
        if (isCanceled.getAsBoolean()) {
            throw new CancellationException();
        }
    }

    synchronized boolean isAvailable() {
        return !closed && !deviceLost && !terminalFailure;
    }

    private void ensureAvailable() {
        if (closed || deviceLost || terminalFailure || submissionPending) {
            throw new IllegalStateException(closed ? "Vulkan device is closed" : "Vulkan device is unavailable");
        }
    }

    private void checkDevice(int result, String what) {
        if (result == VK_ERROR_DEVICE_LOST) {
            deviceLost = true;
        }
        check(result, what);
    }

    @Override
    public synchronized void close() {
        if (closed) {
            return;
        }
        final int waitStatus = vkDeviceWaitIdle(device);
        if (waitStatus != VK_SUCCESS && waitStatus != VK_ERROR_DEVICE_LOST) {
            terminalFailure = true;
            check(waitStatus, "vkDeviceWaitIdle during close");
        }
        closed = true;
        submissionPending = false;
        if (command != null) {
            vkFreeCommandBuffers(device, commandPool, command);
            command = null;
        }
        if (descriptorPool != 0) {
            vkDestroyDescriptorPool(device, descriptorPool, null);
            descriptorPool = 0;
        }
        for (int i = 0; i < buffers.length; i++) {
            destroyBuffer(buffers[i]);
            buffers[i] = null;
        }
        for (CachedPipeline cached : pipelines.values()) {
            destroyPipeline(cached);
        }
        pipelines.clear();
        vkDestroyCommandPool(device, commandPool, null);
        vkDestroyDevice(device, null);
        vkDestroyInstance(instance, null);
    }

    private void destroyPipeline(CachedPipeline cached) {
        vkDestroyPipeline(device, cached.pipeline(), null);
        vkDestroyPipelineLayout(device, cached.pipelineLayout(), null);
        vkDestroyDescriptorSetLayout(device, cached.setLayout(), null);
    }

    /** Snapshot for headless reuse/retention tests; no Vulkan calls or allocations on the dispatch path. */
    synchronized ResourceStats resourceStats() {
        int retained = 0;
        long capacity = 0;
        for (GpuBuffer buffer : buffers) {
            if (buffer != null) {
                retained++;
                capacity += buffer.capacity;
            }
        }
        return new ResourceStats(bufferAllocations, retained, capacity, layerUploads, layerUploadBytes,
                commandBufferAllocations, descriptorPoolCreations, pipelines.size());
    }

    record ResourceStats(long bufferAllocations, int retainedBuffers, long retainedBufferBytes,
                         long layerUploads, long layerUploadBytes, long commandBufferAllocations,
                         long descriptorPoolCreations, int retainedPipelines) {
    }

    private GpuBuffer hostBuffer(MemoryStack stack, int slot, long size) {
        final long limit = Math.min(maxStorageBufferRange, Integer.MAX_VALUE);
        if (size <= 0 || size > limit) {
            throw new IllegalArgumentException("storage buffer size exceeds device or mapped-view limits");
        }
        GpuBuffer current = buffers[slot];
        if (current == null || current.capacity < size) {
            // No submission can be pending here. Release before growing so retained
            // native allocations stay bounded by the five roles, even on failure.
            buffers[slot] = null;
            destroyBuffer(current);
            final long rounded = Math.max(256L, Long.highestOneBit(size - 1) << 1);
            current = createHostBuffer(stack, Math.min(limit, rounded));
            buffers[slot] = current;
        }
        current.size = size;
        return current;
    }

    private GpuBuffer createHostBuffer(MemoryStack stack, long capacity) {
        long buffer = 0;
        long memory = 0;
        boolean mapped = false;
        boolean success = false;
        try {
            VkBufferCreateInfo bufferInfo = VkBufferCreateInfo.calloc(stack)
                    .sType(VK_STRUCTURE_TYPE_BUFFER_CREATE_INFO)
                    .size(capacity).usage(VK_BUFFER_USAGE_STORAGE_BUFFER_BIT)
                    .sharingMode(VK_SHARING_MODE_EXCLUSIVE);
            LongBuffer pBuffer = stack.mallocLong(1);
            checkDevice(vkCreateBuffer(device, bufferInfo, null, pBuffer), "vkCreateBuffer");
            buffer = pBuffer.get(0);
            VkMemoryRequirements memReq = VkMemoryRequirements.malloc(stack);
            vkGetBufferMemoryRequirements(device, buffer, memReq);
            int memType = findMemoryType(memReq.memoryTypeBits(),
                    VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK_MEMORY_PROPERTY_HOST_COHERENT_BIT);
            VkMemoryAllocateInfo allocInfo = VkMemoryAllocateInfo.calloc(stack)
                    .sType(VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO)
                    .allocationSize(memReq.size()).memoryTypeIndex(memType);
            LongBuffer pMemory = stack.mallocLong(1);
            checkDevice(vkAllocateMemory(device, allocInfo, null, pMemory), "vkAllocateMemory");
            memory = pMemory.get(0);
            checkDevice(vkBindBufferMemory(device, buffer, memory, 0), "vkBindBufferMemory");
            PointerBuffer pMapped = stack.mallocPointer(1);
            checkDevice(vkMapMemory(device, memory, 0, VK_WHOLE_SIZE, 0, pMapped), "vkMapMemory");
            mapped = true;
            final GpuBuffer result = new GpuBuffer(buffer, memory, capacity, pMapped.get(0));
            bufferAllocations++;
            success = true;
            return result;
        } finally {
            if (!success) {
                if (mapped) {
                    vkUnmapMemory(device, memory);
                }
                if (buffer != 0) {
                    vkDestroyBuffer(device, buffer, null);
                }
                if (memory != 0) {
                    vkFreeMemory(device, memory, null);
                }
            }
        }
    }

    private void mapAndFill(GpuBuffer buffer, double[] values) {
        buffer.doubles.put(0, values);
    }

    private void mapAndFillBytes(GpuBuffer buffer, byte[] values) {
        // Array identity alone is unsafe: callers can edit or recycle a byte[].
        // Compare against a retained snapshot so both same-array edits and equal
        // arrays behave correctly without reuploading unchanged noise layers.
        if (Arrays.equals(buffer.layerSnapshot, values)) {
            return;
        }
        final byte[] snapshot = buffer.layerSnapshot == null || buffer.layerSnapshot.length != values.length
                ? new byte[values.length] : buffer.layerSnapshot;
        // Do not retain an old snapshot if an upload/copy fails halfway through.
        buffer.layerSnapshot = null;
        buffer.bytes.put(0, values);
        System.arraycopy(values, 0, snapshot, 0, values.length);
        buffer.layerSnapshot = snapshot;
        layerUploads++;
        layerUploadBytes += values.length;
    }

    private void mapAndFillFloats(GpuBuffer buffer, float[] values) {
        buffer.floats.put(0, values);
    }

    private void mapAndFillInts(GpuBuffer buffer, int[] values) {
        buffer.ints.put(0, values);
    }

    private float[] readFloats(GpuBuffer buffer, int count) {
        final float[] result = new float[count];
        buffer.floats.get(0, result);
        return result;
    }

    private int[] readInts(GpuBuffer buffer, int count) {
        final int[] result = new int[count];
        buffer.ints.get(0, result);
        return result;
    }

    private void destroyBuffer(GpuBuffer buffer) {
        if (buffer == null) {
            return;
        }
        vkUnmapMemory(device, buffer.memory);
        vkDestroyBuffer(device, buffer.buffer, null);
        vkFreeMemory(device, buffer.memory, null);
    }

    private long createDescriptorSetLayout(VkDevice device, MemoryStack stack, int bindingCount) {
        VkDescriptorSetLayoutBinding.Buffer bindings = VkDescriptorSetLayoutBinding.calloc(bindingCount, stack);
        for (int i = 0; i < bindingCount; i++) {
            bindings.get(i)
                    .binding(i)
                    .descriptorType(VK_DESCRIPTOR_TYPE_STORAGE_BUFFER)
                    .descriptorCount(1)
                    .stageFlags(VK_SHADER_STAGE_COMPUTE_BIT);
        }
        VkDescriptorSetLayoutCreateInfo info = VkDescriptorSetLayoutCreateInfo.calloc(stack)
                .sType(VK_STRUCTURE_TYPE_DESCRIPTOR_SET_LAYOUT_CREATE_INFO)
                .pBindings(bindings);
        LongBuffer pLayout = stack.mallocLong(1);
        checkDevice(vkCreateDescriptorSetLayout(device, info, null, pLayout), "vkCreateDescriptorSetLayout");
        return pLayout.get(0);
    }

    private long createDescriptorPool(VkDevice device, MemoryStack stack,
                                               int bindingCount, int setCount) {
        VkDescriptorPoolSize.Buffer sizes = VkDescriptorPoolSize.calloc(1, stack);
        sizes.get(0)
                .type(VK_DESCRIPTOR_TYPE_STORAGE_BUFFER)
                .descriptorCount(bindingCount);
        VkDescriptorPoolCreateInfo info = VkDescriptorPoolCreateInfo.calloc(stack)
                .sType(VK_STRUCTURE_TYPE_DESCRIPTOR_POOL_CREATE_INFO)
                .maxSets(setCount)
                .pPoolSizes(sizes);
        LongBuffer pPool = stack.mallocLong(1);
        checkDevice(vkCreateDescriptorPool(device, info, null, pPool), "vkCreateDescriptorPool");
        return pPool.get(0);
    }

    private static ByteBuffer compileGlsl(String source) {
        final long compiler = Shaderc.shaderc_compiler_initialize();
        if (compiler == 0) {
            throw new IllegalStateException("shaderc compiler initialization failed");
        }
        long options = 0;
        long result = 0;
        ByteBuffer sourceBuffer = null;
        ByteBuffer fileName = null;
        ByteBuffer entryPoint = null;
        try {
            options = Shaderc.shaderc_compile_options_initialize();
            if (options == 0) {
                throw new IllegalStateException("shaderc options initialization failed");
            }
            Shaderc.shaderc_compile_options_set_target_env(options,
                    Shaderc.shaderc_target_env_vulkan, Shaderc.shaderc_env_version_vulkan_1_1);
            sourceBuffer = MemoryUtil.memUTF8(source, false);
            fileName = MemoryUtil.memUTF8("kernel.comp");
            entryPoint = MemoryUtil.memUTF8("main");
            result = Shaderc.shaderc_compile_into_spv(compiler, sourceBuffer,
                    Shaderc.shaderc_compute_shader, fileName, entryPoint, options);
            if (result == 0) {
                throw new IllegalStateException("shaderc returned no result");
            }
            final int status = Shaderc.shaderc_result_get_compilation_status(result);
            if (status != Shaderc.shaderc_compilation_status_success) {
                throw new IllegalStateException("shaderc failed: status=" + status + "\n"
                        + Shaderc.shaderc_result_get_error_message(result));
            }
            final ByteBuffer bytes = Shaderc.shaderc_result_get_bytes(result);
            final ByteBuffer copy = MemoryUtil.memAlloc(bytes.remaining());
            copy.put(bytes).flip();
            return copy;
        } finally {
            MemoryUtil.memFree(sourceBuffer);
            MemoryUtil.memFree(fileName);
            MemoryUtil.memFree(entryPoint);
            if (result != 0) {
                Shaderc.shaderc_result_release(result);
            }
            if (options != 0) {
                Shaderc.shaderc_compile_options_release(options);
            }
            Shaderc.shaderc_compiler_release(compiler);
        }
    }

    private int findMemoryType(int typeBits, int required) {
        for (int i = 0; i < memoryTypeFlags.length; i++) {
            if ((typeBits & (1 << i)) != 0 && (memoryTypeFlags[i] & required) == required) {
                return i;
            }
        }
        throw new IllegalStateException("no memory type for bits " + Integer.toBinaryString(typeBits));
    }

    private static void check(int result, String what) {
        if (result != VK_SUCCESS) {
            throw new IllegalStateException(what + " failed: VkResult=" + result);
        }
    }

    private static final class GpuBuffer {
        final long buffer;
        final long memory;
        final long capacity;
        final ByteBuffer bytes;
        final DoubleBuffer doubles;
        final FloatBuffer floats;
        final IntBuffer ints;
        long size;
        byte[] layerSnapshot;

        GpuBuffer(long buffer, long memory, long capacity, long address) {
            this.buffer = buffer;
            this.memory = memory;
            this.capacity = capacity;
            this.bytes = MemoryUtil.memByteBuffer(address, Math.toIntExact(capacity));
            this.doubles = MemoryUtil.memDoubleBuffer(address, (int) (capacity / Double.BYTES));
            this.floats = MemoryUtil.memFloatBuffer(address, (int) (capacity / Float.BYTES));
            this.ints = MemoryUtil.memIntBuffer(address, (int) (capacity / Integer.BYTES));
        }
    }
}
