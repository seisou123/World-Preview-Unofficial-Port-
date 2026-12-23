// Modified from original World Preview (https://modrinth.com/mod/world-preview).
// See CHANGES.md for details.
package caeruleusTait.world.preview.backend.worker.gpu;

import caeruleusTait.world.preview.WorldPreview;
import org.lwjgl.glfw.GLFW;
import org.lwjgl.opengl.GL;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL15;
import org.lwjgl.opengl.GL20;
import org.lwjgl.opengl.GL30;
import org.lwjgl.opengl.GL41;
import org.lwjgl.opengl.GL43;
import org.lwjgl.opengl.GLCapabilities;
import org.lwjgl.system.MemoryUtil;

import java.io.Serial;
import java.nio.ByteBuffer;
import java.nio.DoubleBuffer;
import java.nio.FloatBuffer;
import java.nio.IntBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BooleanSupplier;
import java.util.function.IntConsumer;

/**
 * OpenGL compute device for versions whose game does not ship the Vulkan bindings.
 *
 * <p>The kernels the generator emits are ordinary GLSL 450 compute shaders with
 * {@code std430} storage buffers, so Minecraft's own {@code lwjgl-opengl} and
 * {@code lwjgl-glfw} can run them: nothing has to be bundled with the mod. The
 * device uses one private hidden window and context that shares no objects with
 * the game's context. That context is made current on the calling thread for the
 * duration of one call only (the context the thread had before is restored
 * afterwards), and all devices of the process serialize on one lock because they
 * share the context, its buffers and its compiled programs.</p>
 *
 * <p>Any failure (no context of at least OpenGL 4.3, no {@code shaderFloat64},
 * a GL error) retires the device for the process and the callers keep the CPU
 * path. A kernel that does not build is a property of that kernel: it is
 * remembered and fails fast, the device stays usable.</p>
 */
public final class GlCompute implements GpuCompute {

    private static final int LOCAL_SIZE = 64;
    private static final int MAX_PASSES = 3;
    private static final int MAX_PROGRAMS = 32;
    /** OpenGL guarantees at least 65535 workgroups per dispatch dimension. */
    private static final int MAX_DISPATCH_GROUPS = 65_535;
    private static final int INPUT = 0;
    private static final int OUTPUT = 1;
    private static final int CORNERS = 2;
    private static final int LAYERS = 3;
    private static final int PARAMS = 4;
    private static final int FAILED_PROGRAM = 0;
    private static final BooleanSupplier NEVER_CANCELED = () -> false;
    /** How long a dispatch waits for another dispatch; a running shader build never blocks it longer. */
    private static final long BUSY_WAIT_MILLIS = 2000L;
    /** Serializes every device: one GL context can be current on one thread at a time. */
    private static final ReentrantLock LOCK = new ReentrantLock();
    // LWJGL keeps the function pointers per thread; one capability set per thread that used the context.
    private static final ThreadLocal<GLCapabilities> THREAD_CAPABILITIES = new ThreadLocal<>();
    // Buffers of the shared context; a slot grows only when needed and is never smaller than its logical size.
    private static final int[] buffers = new int[5];
    private static final long[] capacities = new long[5];
    private static final long[] sizes = new long[5];
    private static final Map<String, Integer> programs = new LinkedHashMap<>(16, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Integer> eldest) {
            if (size() > MAX_PROGRAMS) {
                if (eldest.getValue() != FAILED_PROGRAM) {
                    GL20.glDeleteProgram(eldest.getValue());
                }
                built.remove(eldest.getKey());
                return true;
            }
            return false;
        }
    };
    /** Kernels that are built or known to fail; read without the device lock by {@link #isReady}. */
    private static final Set<String> built = ConcurrentHashMap.newKeySet();
    /** Kernels queued for the background builder; guarded by {@link #PENDING}. */
    private static final Set<String> pending = new LinkedHashSet<>();
    private static final Object PENDING = new Object();
    private static Thread builderThread;
    private static String building; // guarded by PENDING; do not re-queue the kernel currently linking
    private static final ShaderBuildCooldown BUILD_COOLDOWN = new ShaderBuildCooldown();
    /** Test override; an empty property disables disk caching without touching the loader singleton. */
    static final String CACHE_DIRECTORY_PROPERTY = "worldpreview.gpu.cacheDir";
    private static volatile boolean stopping;
    private static boolean shutdownComplete; // guarded by LOCK
    // Guarded by LOCK; standalone proofs distinguish binary hits/rejection from a source rebuild.
    private static long sourceBuildCount;
    private static long binaryHitCount;
    private static long binaryRejectionCount;
    /** Null in production; standalone subprocess proofs inject an allocation failure during publication. */
    private static Runnable publicationProbe; // guarded by LOCK
    /** True once the production path asked for builds off the calling thread; tests keep the default. */
    private static volatile boolean asyncBuilds;
    private static byte[] uploadedLayers;
    private static volatile boolean failed;

    /**
     * Thrown when another thread held the device for longer than {@link #BUSY_WAIT_MILLIS}, for
     * example while the driver compiles a large kernel in the background. It extends
     * {@link CancellationException} because every caller already treats that as "this request did
     * not run, use the CPU path, disable nothing".
     */
    public static final class BusyException extends CancellationException {
        @Serial
        private static final long serialVersionUID = 1L;

        public BusyException(String message) {
            super(message);
        }
    }

    /** The context and LWJGL capabilities a thread had before it borrowed the compute context. */
    private record SavedContext(long context, GLCapabilities capabilities) {
    }

    private final SharedContext shared;
    private volatile boolean closed;

    private record Pass(String glsl, int input, int output, int extra, int invocations) {
    }

    /**
     * The process owns one hidden window. Handle close never tears it down; the client Window.close hook
     * drains native work and destroys it on the GLFW main thread before the game terminates GLFW.
     */
    private static final class SharedContext {
        private static final Object CREATE_LOCK = new Object();
        private static volatile SharedContext instance;
        private static volatile RuntimeException failure;

        private final long window;
        private final String renderer;
        private final String vendor;
        private final String version;
        private final int[] binaryFormats;
        private final boolean float64;
        private final boolean version450;
        private final LinkPolicy linkPolicy = new LinkPolicy(); // Context session state; guarded by LOCK.

        private SharedContext(long window, String renderer, String vendor, String version, int[] binaryFormats,
                              boolean float64, boolean version450) {
            this.window = window;
            this.renderer = renderer;
            this.vendor = vendor;
            this.version = version;
            this.binaryFormats = binaryFormats;
            this.float64 = float64;
            this.version450 = version450;
        }

        private static SharedContext get() {
            if (stopping) {
                throw new BusyException("OpenGL compute is shutting down");
            }
            SharedContext shared = instance;
            if (shared == null) {
                synchronized (CREATE_LOCK) {
                    if (stopping) {
                        throw new BusyException("OpenGL compute is shutting down");
                    }
                    shared = instance;
                    if (shared == null) {
                        if (failure != null) {
                            throw failure;
                        }
                        try {
                            shared = create();
                        } catch (Throwable t) {
                            failure = t instanceof RuntimeException ? (RuntimeException) t : new IllegalStateException(t);
                            throw failure;
                        }
                        instance = shared;
                    }
                }
            }
            return shared;
        }

        private static SharedContext create() {
            if (System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("mac")) {
                // Apple's OpenGL ends at 4.1 and has no compute shaders.
                throw new IllegalStateException("macOS provides no OpenGL 4.3");
            }
            if (GLFW.glfwGetPlatform() == GLFW.GLFW_PLATFORM_WAYLAND) {
                // Wayland keeps its event queues on the thread that initialized GLFW.
                throw new IllegalStateException("compute contexts are not created on Wayland");
            }
            // Idempotent while the game runs; this class never terminates GLFW.
            if (!GLFW.glfwInit()) {
                throw new IllegalStateException("GLFW is not available");
            }
            long handle = MemoryUtil.NULL;
            try {
                for (int[] version : new int[][]{{4, 5}, {4, 3}}) {
                    GLFW.glfwDefaultWindowHints();
                    GLFW.glfwWindowHint(GLFW.GLFW_VISIBLE, GLFW.GLFW_FALSE);
                    GLFW.glfwWindowHint(GLFW.GLFW_CONTEXT_VERSION_MAJOR, version[0]);
                    GLFW.glfwWindowHint(GLFW.GLFW_CONTEXT_VERSION_MINOR, version[1]);
                    GLFW.glfwWindowHint(GLFW.GLFW_OPENGL_PROFILE, GLFW.GLFW_OPENGL_CORE_PROFILE);
                    GLFW.glfwWindowHint(GLFW.GLFW_OPENGL_FORWARD_COMPAT, GLFW.GLFW_TRUE);
                    handle = GLFW.glfwCreateWindow(1, 1, "world-preview-compute", MemoryUtil.NULL, MemoryUtil.NULL);
                    if (handle != MemoryUtil.NULL) {
                        break;
                    }
                }
            } finally {
                // Hints are process-global: leave them as the game expects for its own windows.
                GLFW.glfwDefaultWindowHints();
            }
            if (handle == MemoryUtil.NULL) {
                throw new IllegalStateException("no OpenGL 4.3 or newer context could be created");
            }
            final long previous = GLFW.glfwGetCurrentContext();
            final GLCapabilities previousCapabilities = currentCapabilities();
            boolean initialized = false;
            try {
                if (previous != handle) {
                    GLFW.glfwMakeContextCurrent(handle);
                    if (GLFW.glfwGetCurrentContext() != handle) {
                        throw new IllegalStateException("the compute context could not be made current");
                    }
                }
                GL.createCapabilities();
                final String version = GL11.glGetString(GL11.GL_VERSION);
                final String[] parts = version == null ? new String[0] : version.split("[ .]");
                if (parts.length < 2) {
                    throw new IllegalStateException("OpenGL 4.3 is required, got " + version);
                }
                final int level = Integer.parseInt(parts[0]) * 10 + Integer.parseInt(parts[1]);
                if (level < 43) {
                    throw new IllegalStateException("OpenGL 4.3 is required, got " + version);
                }
                boolean doublePrecision = false;
                final int extensionCount = GL11.glGetInteger(GL30.GL_NUM_EXTENSIONS);
                for (int i = 0; i < extensionCount; i++) {
                    final String extension = GL30.glGetStringi(GL30.GL_EXTENSIONS, i);
                    if (extension != null && extension.startsWith("GL_ARB_gpu_shader_fp64")) {
                        doublePrecision = true;
                    }
                }
                final int count = GL11.glGetInteger(GL41.GL_NUM_PROGRAM_BINARY_FORMATS);
                int[] formats = new int[0];
                if (count > 0 && count <= 32) {
                    formats = new int[count];
                    GL11.glGetIntegerv(GL41.GL_PROGRAM_BINARY_FORMATS, formats);
                }
                final SharedContext shared = new SharedContext(handle, GL11.glGetString(GL11.GL_RENDERER),
                        GL11.glGetString(GL11.GL_VENDOR), version, formats, doublePrecision, level >= 45);
                initialized = true;
                return shared;
            } finally {
                try {
                    restore(previous, previousCapabilities, handle);
                } finally {
                    if (!initialized) {
                        GLFW.glfwDestroyWindow(handle);
                    }
                }
            }
        }
    }

    private GlCompute(SharedContext shared) {
        this.shared = shared;
    }

    /** Returns null when no usable OpenGL compute context exists; never throws. */
    public static GlCompute createOrNull() {
        if (stopping || failed) {
            return null;
        }
        try {
            final SharedContext shared = SharedContext.get();
            return stopping ? null : new GlCompute(shared);
        } catch (Throwable t) {
            WorldPreview.LOGGER.info("[GPU] OpenGL compute unavailable: {}", t.toString());
            return null;
        }
    }

    @Override
    public boolean supportsFloat64() {
        return shared.float64;
    }

    @Override
    public String deviceName() {
        return shared.renderer;
    }

    @Override
    public boolean isAvailable() {
        return !closed && !failed && !stopping;
    }

    private void ensureAvailable() {
        if (stopping) {
            throw new BusyException("OpenGL compute is shutting down");
        }
        if (closed || failed) {
            throw new IllegalStateException(closed ? "OpenGL compute device is closed" : "OpenGL compute device failed");
        }
    }

    @Override
    public void buildInBackground(boolean background) {
        if (!closed && !stopping) {
            asyncBuilds = background;
        }
    }

    /**
     * True when every given kernel is built (or known to fail). Missing kernels are queued for
     * the background builder, so a production caller can warm the cache and still see
     * {@code false} until the driver is done.
     */
    @Override
    public boolean isReady(String... glsl) {
        if (!isAvailable()) {
            return false;
        }
        if (!asyncBuilds) {
            return true;
        }
        boolean ready = true;
        for (String kernel : glsl) {
            if (kernel == null || built.contains(kernel)) {
                continue;
            }
            ready = false;
            queueBuild(kernel);
        }
        return ready;
    }

    /** Waits a bounded time for the device; a shader build in progress surfaces as {@link BusyException}. */
    private static void lockDevice() {
        final boolean locked;
        try {
            locked = LOCK.tryLock(BUSY_WAIT_MILLIS, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new BusyException("interrupted while waiting for the compute device");
        }
        if (!locked) {
            throw new BusyException("the compute device is busy");
        }
    }

    private static void queueBuild(String glsl) {
        synchronized (PENDING) {
            if (stopping || failed || built.contains(glsl) || glsl.equals(building)
                    || !BUILD_COOLDOWN.canBuild() || pending.size() >= MAX_PROGRAMS) {
                return;
            }
            pending.add(glsl);
            if (builderThread == null || !builderThread.isAlive()) {
                final Thread thread = new Thread(GlCompute::buildLoop, "worldpreview-shader-build");
                thread.setDaemon(true);
                builderThread = thread;
                thread.start();
            }
            PENDING.notifyAll();
        }
    }

    /** One kernel at a time so waiting dispatches can interleave; no lock is held while idle. */
    private static void buildLoop() {
        try {
            while (true) {
                final String glsl;
                synchronized (PENDING) {
                    while (!stopping && !failed && pending.isEmpty()) {
                        try {
                            PENDING.wait();
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                            return;
                        }
                    }
                    if (stopping || failed) {
                        return;
                    }
                    final java.util.Iterator<String> iterator = pending.iterator();
                    glsl = iterator.next();
                    iterator.remove();
                    building = glsl;
                }
                try {
                    buildInBackground(glsl);
                } finally {
                    synchronized (PENDING) {
                        building = null;
                    }
                }
            }
        } finally {
            synchronized (PENDING) {
                if (builderThread == Thread.currentThread()) {
                    builderThread = null;
                }
                PENDING.notifyAll();
            }
        }
    }

    /** Builds one kernel with the shared context current; never throws. */
    private static void buildInBackground(String glsl) {
        LOCK.lock();
        try {
            if (stopping || failed || built.contains(glsl) || !BUILD_COOLDOWN.canBuild()) {
                return;
            }
            final SharedContext context = SharedContext.instance;
            if (context == null) {
                return; // A queued build must never create or resurrect the process context.
            }
            final SavedContext saved = acquire(context.window);
            try {
                buildProgram(glsl);
            } finally {
                restore(saved.context(), saved.capabilities(), context.window);
            }
        } catch (CancellationException e) {
            // Resource pressure/cooldown/shutdown is retryable, not a bad kernel or a lost device.
        } catch (IllegalArgumentException e) {
            WorldPreview.LOGGER.warn("[GPU] background shader build failed: {}", e.getMessage());
        } catch (Throwable t) {
            failed = true;
            WorldPreview.LOGGER.warn("[GPU] OpenGL compute failed while building a shader, reverting to CPU: {}",
                    t.toString());
        } finally {
            LOCK.unlock();
        }
    }

    /** Makes the shared context current on this thread, remembering what to give back. */
    private SavedContext acquire() {
        ensureAvailable();
        return acquire(shared.window);
    }

    /** Same for the background builder, which has no device handle. */
    private static SavedContext acquire(long window) {
        final long previousContext = GLFW.glfwGetCurrentContext();
        final GLCapabilities previousCapabilities = currentCapabilities();
        if (previousContext != window) {
            GLFW.glfwMakeContextCurrent(window);
            if (GLFW.glfwGetCurrentContext() != window) {
                throw new IllegalStateException("the compute context could not be made current");
            }
        }
        try {
            final GLCapabilities cached = THREAD_CAPABILITIES.get();
            if (cached == null) {
                THREAD_CAPABILITIES.set(GL.createCapabilities());
            } else {
                GL.setCapabilities(cached);
            }
            return new SavedContext(previousContext, previousCapabilities);
        } catch (RuntimeException | Error t) {
            restore(previousContext, previousCapabilities, window);
            throw t;
        }
    }

    private void release(SavedContext saved) {
        restore(saved.context(), saved.capabilities(), shared.window);
    }

    /** GL.getCapabilities() throws when a thread has no context; null stands for that state. */
    private static GLCapabilities currentCapabilities() {
        try {
            return GL.getCapabilities();
        } catch (IllegalStateException e) {
            return null;
        }
    }

    /** Puts the thread back on the context it had, which may be the game's render context. */
    private static void restore(long previousContext, GLCapabilities previousCapabilities, long window) {
        GL.setCapabilities(previousCapabilities);
        if (previousContext != window) {
            GLFW.glfwMakeContextCurrent(previousContext);
        }
    }

    private static void checkCanceled(BooleanSupplier isCanceled) {
        if (isCanceled != null && isCanceled.getAsBoolean()) {
            throw new CancellationException();
        }
    }

    private static int dispatchGroups(int invocations) {
        return (int) (((long) invocations + LOCAL_SIZE - 1) / LOCAL_SIZE);
    }

    private static void validateInvocations(int invocations) {
        if (invocations <= 0 || dispatchGroups(invocations) > MAX_DISPATCH_GROUPS) {
            throw new IllegalArgumentException("compute invocation count exceeds device limits");
        }
    }

    /** Runs a kernel over {@code input.length / 3} packed (x,y,z) doubles. */
    @Override
    public float[] dispatchF64WithLayers(String glsl, double[] input, int outCount, byte[] layerData,
                                         BooleanSupplier isCanceled) {
        Objects.requireNonNull(input, "input");
        return dispatchGridWithLayers(glsl, input, input.length / 3, outCount, layerData, isCanceled);
    }

    private static void requireDispatch(String glsl, double[] params, int invocationCount, int outCount,
                                        byte[] layerData) {
        Objects.requireNonNull(glsl, "glsl");
        Objects.requireNonNull(params, "params");
        validateInvocations(invocationCount);
        if (outCount <= 0 || params.length == 0 || (layerData != null && layerData.length == 0)) {
            throw new IllegalArgumentException("dispatch requires nonempty input, output and optional layers");
        }
    }

    @Override
    public float[] dispatchGridWithLayers(String glsl, double[] params, int invocationCount, int outCount,
                                          byte[] layerData, BooleanSupplier isCanceled) {
        lockDevice();
        try {
            ensureAvailable();
            checkCanceled(isCanceled);
            requireDispatch(glsl, params, invocationCount, outCount, layerData);
            try {
                final SavedContext saved = acquire();
                try {
                    uploadDoubles(INPUT, params);
                    ensureSize(OUTPUT, (long) outCount * Float.BYTES);
                    if (layerData != null) {
                        uploadBytes(LAYERS, layerData);
                    }
                    execute(isCanceled,
                            new Pass(glsl, INPUT, OUTPUT, layerData == null ? -1 : LAYERS, invocationCount));
                    return readFloats(OUTPUT, outCount);
                } finally {
                    release(saved);
                }
            } catch (Throwable t) {
                return fail(t);
            }
        } finally {
            LOCK.unlock();
        }
    }

    @Override
    public int[] dispatchIntGridWithLayers(String glsl, double[] params, int invocationCount, int outCount,
                                           byte[] layerData, BooleanSupplier isCanceled) {
        lockDevice();
        try {
            ensureAvailable();
            checkCanceled(isCanceled);
            requireDispatch(glsl, params, invocationCount, outCount, layerData);
            try {
                final SavedContext saved = acquire();
                try {
                    uploadDoubles(INPUT, params);
                    ensureSize(OUTPUT, (long) outCount * Integer.BYTES);
                    if (layerData != null) {
                        uploadBytes(LAYERS, layerData);
                    }
                    execute(isCanceled,
                            new Pass(glsl, INPUT, OUTPUT, layerData == null ? -1 : LAYERS, invocationCount));
                    return readInts(OUTPUT, outCount);
                } finally {
                    release(saved);
                }
            } catch (Throwable t) {
                return fail(t);
            }
        } finally {
            LOCK.unlock();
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

    private int[] dispatchStreaming(String glsl, double[] params, int columns, int invocations,
                                    byte[] layerData, BooleanSupplier isCanceled) {
        lockDevice();
        try {
            ensureAvailable();
            checkCanceled(isCanceled);
            validateStreaming(params, columns, layerData);
            validateInvocations(invocations);
            try {
                final SavedContext saved = acquire();
                try {
                    uploadDoubles(INPUT, params);
                    ensureSize(OUTPUT, (long) columns * Integer.BYTES);
                    uploadBytes(LAYERS, layerData);
                    execute(isCanceled, new Pass(glsl, INPUT, OUTPUT, LAYERS, invocations));
                    return readInts(OUTPUT, columns);
                } finally {
                    release(saved);
                }
            } catch (Throwable t) {
                return fail(t);
            }
        } finally {
            LOCK.unlock();
        }
    }

    @Override
    public int[] dispatchStreaming(String glsl, double[] params, int columns, byte[] layerData,
                                   BooleanSupplier isCanceled) {
        return dispatchStreaming(glsl, params, columns, columns, layerData, isCanceled);
    }

    /** One workgroup processes several columns, each split across {@code lanes} invocations. */
    @Override
    public int[] dispatchStreamingLanes(String glsl, double[] params, int columns, int lanes,
                                        byte[] layerData, BooleanSupplier isCanceled) {
        if (lanes <= 0 || lanes > LOCAL_SIZE || LOCAL_SIZE % lanes != 0) {
            throw new IllegalArgumentException("streaming lanes must divide the workgroup size");
        }
        return dispatchStreaming(glsl, params, columns, Math.multiplyExact(columns, lanes), layerData, isCanceled);
    }

    /** Upper-graph scan: binding 0 {@code float corners[]}, binding 1 {@code uint heights[]}, binding 2 int parameters. */
    @Override
    public int[] dispatchScan(String glsl, float[] corners, int outCount, int[] params) {
        lockDevice();
        try {
            ensureAvailable();
            validateInvocations(outCount);
            try {
                final SavedContext saved = acquire();
                try {
                    uploadFloats(INPUT, corners);
                    ensureSize(OUTPUT, (long) outCount * Integer.BYTES);
                    uploadInts(PARAMS, params);
                    execute(NEVER_CANCELED, new Pass(glsl, INPUT, OUTPUT, PARAMS, outCount));
                    return readInts(OUTPUT, outCount);
                } finally {
                    release(saved);
                }
            } catch (Throwable t) {
                return fail(t);
            }
        } finally {
            LOCK.unlock();
        }
    }

    /** Corner grid followed by a device-resident height reduction; the corners never reach the host. */
    @Override
    public int[] dispatchHeightGrid(String cornerGlsl, String scanGlsl, double[] input,
                                    int positions, int cornerCount, byte[] layerData, int[] params,
                                    BooleanSupplier isCanceled) {
        lockDevice();
        try {
            ensureAvailable();
            checkCanceled(isCanceled);
            if (params == null || params.length < 11 || params[10] <= 0 || cornerCount <= 0) {
                throw new IllegalArgumentException("height scan requires positive counts and at least 11 parameters");
            }
            validateInvocations(positions);
            validateInvocations(params[10]);
            try {
                final SavedContext saved = acquire();
                try {
                    uploadDoubles(INPUT, input);
                    ensureSize(CORNERS, (long) cornerCount * Float.BYTES);
                    uploadBytes(LAYERS, layerData);
                    ensureSize(OUTPUT, (long) params[10] * Integer.BYTES);
                    uploadInts(PARAMS, params);
                    execute(isCanceled,
                            new Pass(cornerGlsl, INPUT, CORNERS, LAYERS, positions),
                            new Pass(scanGlsl, CORNERS, OUTPUT, PARAMS, params[10]));
                    return readInts(OUTPUT, params[10]);
                } finally {
                    release(saved);
                }
            } catch (Throwable t) {
                return fail(t);
            }
        } finally {
            LOCK.unlock();
        }
    }

    private static int program(String glsl) {
        Integer cached = programs.get(glsl);
        if (cached != null) {
            repairReadiness(glsl);
            if (cached == FAILED_PROGRAM) {
                throw new IllegalArgumentException("the compute shader failed to build earlier in this session");
            }
            return cached;
        }
        if (asyncBuilds) {
            // Building takes tens of seconds in the driver: queue it and let the caller keep the CPU path.
            queueBuild(glsl);
            throw new BusyException("compute shader is still being built");
        }
        return buildProgram(glsl);
    }

    /** Compiles and links one kernel; the device lock is held and the shared context is current. */
    private static int buildProgram(String glsl) {
        requireCleanGl("before compute program build");
        Integer cached = programs.get(glsl);
        if (cached != null) {
            repairReadiness(glsl);
            if (cached == FAILED_PROGRAM) {
                throw new IllegalArgumentException("the compute shader failed to build earlier in this session");
            }
            return cached;
        }
        if (!BUILD_COOLDOWN.canBuild()) {
            throw new BusyException("compute compiler is cooling down after resource pressure");
        }
        final SharedContext context = SharedContext.get();
        String source = glsl;
        if (!context.version450 && source.startsWith("#version 450")) {
            source = "#version 430" + source.substring("#version 450".length());
        }
        final ProgramBinaryCache cache = programCache();
        final int fromCache = cachedProgram(cache, context, source);
        if (fromCache != 0) {
            publishProgram(glsl, fromCache); // This method consumes ownership even if publication fails.
            binaryHitCount++;
            logBuilt(glsl, true, 0);
            return fromCache;
        }
        final long start = System.nanoTime();
        int shader = 0;
        int program = 0;
        try {
            sourceBuildCount++;
            shader = GL20.glCreateShader(GL43.GL_COMPUTE_SHADER);
            if (shader == 0) {
                throw retryBuild(glsl, "driver could not allocate a compute shader");
            }
            GL20.glShaderSource(shader, source);
            GL20.glCompileShader(shader);
            if (GL20.glGetShaderi(shader, GL20.GL_COMPILE_STATUS) == GL11.GL_FALSE) {
                throw buildFailure(glsl, "compute shader compilation failed: ", GL20.glGetShaderInfoLog(shader, 16_384));
            }
            if (compilerOutOfMemory()) {
                throw retryBuild(glsl, "compute shader compiler ran out of memory");
            }
            final int compiledShader = shader;
            final String linkedSource = source;
            final boolean requestedHint = context.linkPolicy.useBinaryHint(cache != null && context.binaryFormats.length > 0);
            // Reached only after a binary miss and successful compilation, never on a dispatch/cache hit.
            final LinkHintCache hints = requestedHint ? cache.linkHints() : null;
            final String hintKey = hints == null ? null : linkHintKey(context, source);
            final boolean binaryHint = context.linkPolicy.useBinaryHint(requestedHint, hints, hintKey);
            final LinkedProgram result = context.linkPolicy.link(binaryHint,
                    hint -> linkProgram(compiledShader, linkedSource, hint, binaryHint && !hint));
            program = result.program();
            GL20.glDeleteShader(shader);
            shader = 0;
            final int linked = program;
            // Allocate the callback while native ownership is still local.
            final IntConsumer publisher = value -> publishProgram(glsl, value);
            program = 0; // publishProgram consumes ownership on both success and failure.
            publishRecoveredProgram(linked, publisher, hints, hintKey, context.linkPolicy.recoveredLastLink());
            if (result.binaryRetrievable()) {
                storeProgram(cache, context, source, linked);
            }
            logBuilt(glsl, false, start);
            return linked;
        } catch (LinkResourceFailure e) {
            throw retryBuild(glsl, e.getMessage());
        } catch (OutOfMemoryError e) {
            throw retryBuild(glsl, "compute compiler allocation failed");
        } catch (IllegalArgumentException e) {
            // Only deterministic bad GLSL/link verdicts are negatively cached for the session.
            programs.put(glsl, FAILED_PROGRAM);
            built.add(glsl);
            throw e;
        } finally {
            if (shader != 0) {
                GL20.glDeleteShader(shader);
            }
            if (program != 0 && !programs.containsValue(program)) {
                GL20.glDeleteProgram(program);
            }
        }
    }

    @FunctionalInterface
    interface LinkAttempt {
        // The attempt owns cleanup until it returns a detached, fully wrapped program.
        LinkedProgram link(boolean binaryHint);
    }

    record LinkedProgram(int program, boolean binaryRetrievable) {
    }

    /** Optional persistence must run after publication, outside its native-ownership transaction. */
    static void publishRecoveredProgram(int program, IntConsumer publisher, LinkHintCache hints,
                                        String key, boolean recovered) {
        publisher.accept(program);
        if (recovered && hints != null) {
            hints.rememberRecovery(key);
        }
    }

    private static String linkHintKey(SharedContext context, String source) {
        try {
            // A format-order change is a safe preference miss, not a device-wide verdict.
            return ProgramBinaryCache.key(source, context.vendor, context.renderer, context.version,
                    context.binaryFormats[0]);
        } catch (RuntimeException | OutOfMemoryError ignored) {
            return null;
        }
    }

    /** One shared-context session, not a disk-cache/device failure; all access is serialized by LOCK. */
    static final class LinkPolicy {
        private boolean binaryHintEnabled = true;
        private boolean recoveredLastLink;

        boolean useBinaryHint(boolean requested) {
            return requested && binaryHintEnabled;
        }

        boolean useBinaryHint(boolean requested, LinkHintCache hints, String key) {
            return useBinaryHint(requested) && (hints == null || !hints.prefersPlain(key));
        }

        LinkedProgram link(boolean requested, LinkAttempt attempt) {
            recoveredLastLink = false;
            final boolean hinted = useBinaryHint(requested);
            final LinkedProgram result = linkWithOptionalBinary(hinted, hint -> {
                final LinkedProgram linked = attempt.link(hint);
                if (hinted && !hint) recoveredLastLink = true;
                return linked;
            });
            if (recoveredLastLink) {
                // Reached only after a hinted resource failure AND a successful unhinted link.
                binaryHintEnabled = false;
            }
            return result;
        }

        boolean recoveredLastLink() {
            return recoveredLastLink;
        }

        void reset() {
            binaryHintEnabled = true;
            recoveredLastLink = false;
        }
    }

    /** Link-only resource pressure, never a deterministic bad-kernel verdict or a cooldown signal. */
    static final class LinkResourceFailure extends RuntimeException {
        @Serial
        private static final long serialVersionUID = 1L;

        LinkResourceFailure(String message) {
            super(message);
        }
    }

    /** No GL, cache or cooldown effects: only a hinted resource failure permits one unhinted attempt. */
    static LinkedProgram linkWithOptionalBinary(boolean binaryHint, LinkAttempt attempt) {
        if (!binaryHint) {
            return attempt.link(false);
        }
        try {
            return attempt.link(true);
        } catch (LinkResourceFailure e) {
            return attempt.link(false);
        }
    }

    /** Reuses the compiled shader, never the failed program; cleanup completes before another attempt. */
    private static LinkedProgram linkProgram(int shader, String source, boolean binaryHint, boolean fallback) {
        int program = 0;
        boolean attached = false;
        boolean transferred = false;
        try {
            program = GL20.glCreateProgram();
            if (program == 0) {
                compilerOutOfMemory(); // Non-resource GL errors must still propagate, even on allocation failure.
                throw new LinkResourceFailure("driver could not allocate a compute program");
            }
            GL20.glAttachShader(program, shader);
            attached = true;
            if (binaryHint) {
                // This hint must precede linking; otherwise many drivers return an empty binary.
                GL41.glProgramParameteri(program, GL41.GL_PROGRAM_BINARY_RETRIEVABLE_HINT, GL11.GL_TRUE);
            }
            GL20.glLinkProgram(program); // Native driver work cannot be canceled by Thread.interrupt().
            if (GL20.glGetProgrami(program, GL20.GL_LINK_STATUS) == GL11.GL_FALSE) {
                String log = GL20.glGetProgramInfoLog(program, 16_384);
                throw linkFailure(log, compilerOutOfMemory());
            }
            if (compilerOutOfMemory()) {
                throw new LinkResourceFailure("compute program linker ran out of memory");
            }
            GL20.glDetachShader(program, shader);
            attached = false;
            // Allocate the wrapper while ownership is still local: heap OOM must not leak the GL object.
            final LinkedProgram result = new LinkedProgram(program, binaryHint);
            logLink(source, binaryHint, fallback, "success");
            transferred = true;
            return result;
        } catch (RuntimeException e) {
            logLink(source, binaryHint, fallback, e.getMessage());
            throw e;
        } finally {
            try {
                if (attached) {
                    GL20.glDetachShader(program, shader);
                }
            } finally {
                if (!transferred && program != 0) {
                    GL20.glDeleteProgram(program);
                }
            }
        }
    }

    /** Caller checks GL errors first so an OOM-looking log cannot hide an unrelated driver fault. */
    static RuntimeException linkFailure(String log, boolean outOfMemory) {
        final String reason = "compute program link failed: " + verdict(log);
        if (outOfMemory || ShaderBuildCooldown.isResourceFailure(log)) {
            return new LinkResourceFailure(reason);
        }
        return new IllegalArgumentException(reason);
    }

    private static void logLink(String source, boolean binaryHint, boolean fallback, String result) {
        try {
            String hash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(source.getBytes(StandardCharsets.UTF_8)));
            WorldPreview.LOGGER.info("[GPU] compute link source SHA256={} hint={} fallback={}: {}",
                    hash, binaryHint, fallback, result);
        } catch (NoSuchAlgorithmException | RuntimeException | OutOfMemoryError ignored) {
            // Diagnostics must not affect native ownership, fallback selection or cooldown.
        }
    }

    /** Consumes ownership of a newly linked program, including every failed publication path. */
    private static void publishProgram(String source, int program) {
        boolean published = false;
        try {
            programs.put(source, program);
            if (publicationProbe != null) {
                publicationProbe.run();
            }
            BUILD_COOLDOWN.succeeded(source);
            built.add(source); // Last operation: readers never observe ready before ownership is committed.
            published = true;
        } catch (OutOfMemoryError e) {
            throw retryBuild(source, "compute program publication allocation failed");
        } finally {
            if (!published) {
                programs.remove(source);
                built.remove(source);
                GL20.glDeleteProgram(program);
            }
        }
    }

    private static void repairReadiness(String source) {
        try {
            built.add(source);
        } catch (OutOfMemoryError e) {
            // The valid program remains owned by programs; a later call may publish readiness again.
            throw retryBuild(source, "compute readiness publication allocation failed");
        }
    }

    /** Diagnostics must not revoke a successfully handed-off program if logging runs out of heap. */
    private static void logBuilt(String source, boolean binary, long start) {
        try {
            if (binary) {
                WorldPreview.LOGGER.info("[GPU] loaded compute shader ({} chars) from binary cache", source.length());
            } else {
                WorldPreview.LOGGER.info("[GPU] built compute shader ({} chars) in {} ms", source.length(),
                        (System.nanoTime() - start) / 1_000_000);
            }
        } catch (RuntimeException | OutOfMemoryError ignored) {
            // A log line is not part of GL ownership or readiness.
        }
    }

    private static RuntimeException buildFailure(String source, String prefix, String log) {
        boolean oom = compilerOutOfMemory();
        if (oom || ShaderBuildCooldown.isResourceFailure(log)) {
            return retryBuild(source, prefix + verdict(log));
        }
        return new IllegalArgumentException(prefix + verdict(log));
    }

    private static BusyException retryBuild(String source, String reason) {
        drainErrors();
        final long delay = BUILD_COOLDOWN.failed(source);
        built.remove(source);
        try {
            WorldPreview.LOGGER.warn("[GPU] transient shader compiler failure; retry in {} ms: {}", delay, reason);
        } catch (RuntimeException | OutOfMemoryError ignored) {
            // Retry signaling and GL cleanup must survive a logger allocation failure too.
        }
        return new BusyException("compute compiler resource pressure; retry after cooldown");
    }

    /** Drains only compiler errors; unrelated GL faults still retire the device. */
    private static boolean compilerOutOfMemory() {
        boolean oom = false;
        int unexpected = GL11.GL_NO_ERROR;
        for (int i = 0; i < 32; i++) {
            int error = GL11.glGetError();
            if (error == GL11.GL_NO_ERROR) {
                if (unexpected != GL11.GL_NO_ERROR) {
                    throw new IllegalStateException("compute compiler GL error 0x" + Integer.toHexString(unexpected));
                }
                return oom;
            }
            if (error == GL11.GL_OUT_OF_MEMORY) {
                oom = true;
            } else {
                unexpected = error;
            }
        }
        throw new IllegalStateException("compute compiler GL error queue did not clear");
    }

    /** Existing dispatch/upload errors must propagate before optional binary code clears its own errors. */
    private static void requireCleanGl(String operation) {
        int first = GL11.GL_NO_ERROR;
        for (int i = 0; i < 32; i++) {
            int error = GL11.glGetError();
            if (error == GL11.GL_NO_ERROR) {
                if (first != GL11.GL_NO_ERROR) {
                    throw new IllegalStateException(operation + ": OpenGL error 0x" + Integer.toHexString(first));
                }
                return;
            }
            if (first == GL11.GL_NO_ERROR) {
                first = error;
            }
        }
        throw new IllegalStateException(operation + ": OpenGL error queue did not clear");
    }

    /** Optional binary operations must leave no rejection errors for the next source build/dispatch. */
    private static boolean drainErrors() {
        boolean clean = true;
        for (int i = 0; i < 32; i++) {
            if (GL11.glGetError() == GL11.GL_NO_ERROR) {
                return clean;
            }
            clean = false;
        }
        return false;
    }

    /** Resolve lazily: headless tests and early client startup need not have a WorldPreview singleton. */
    private static ProgramBinaryCache programCache() {
        try {
            final String override = System.getProperty(CACHE_DIRECTORY_PROPERTY);
            final Path directory;
            if (override != null) {
                if (override.isBlank()) {
                    return null;
                }
                directory = Path.of(override);
            } else {
                final WorldPreview preview = WorldPreview.get();
                if (preview == null || preview.configDir() == null) {
                    return null;
                }
                directory = preview.configDir().resolve("gpu-cache");
            }
            return new ProgramBinaryCache(directory);
        } catch (RuntimeException | LinkageError | OutOfMemoryError ignored) {
            return null;
        }
    }

    private static int cachedProgram(ProgramBinaryCache cache, SharedContext context, String source) {
        if (cache != null) {
            try {
                for (int format : context.binaryFormats) {
                    String key = ProgramBinaryCache.key(source, context.vendor, context.renderer, context.version, format);
                    int program = loadProgram(cache, key, format);
                    if (program != 0) {
                        return program;
                    }
                }
            } catch (RuntimeException | OutOfMemoryError ignored) {
                drainErrors(); // Even allocating a cache key/payload must be an optional optimization.
            }
        }
        return 0;
    }

    /** The file was already bounded and verified before any direct buffer or temporary GL object exists. */
    private static int loadProgram(ProgramBinaryCache cache, String key, int format) {
        final ProgramBinaryCache.Binary data = cache.load(key, format);
        if (data == null) {
            return 0;
        }
        int program = 0;
        ByteBuffer binary = null;
        boolean accepted = false;
        try {
            binary = MemoryUtil.memAlloc(data.bytes().length);
            binary.put(data.bytes()).flip();
            program = GL20.glCreateProgram();
            if (program != 0) {
                GL41.glProgramBinary(program, data.format(), binary);
                boolean linked = GL20.glGetProgrami(program, GL20.GL_LINK_STATUS) == GL11.GL_TRUE;
                accepted = drainErrors() && linked;
                if (!accepted) {
                    binaryRejectionCount++;
                }
            }
            if (accepted) {
                return program;
            }
        } catch (RuntimeException | OutOfMemoryError ignored) {
            // Driver rejection, corrupt cache or cache allocation pressure always falls back to source.
        } finally {
            if (binary != null) {
                MemoryUtil.memFree(binary);
            }
            if (!accepted && program != 0) {
                GL20.glDeleteProgram(program);
            }
            drainErrors();
        }
        cache.invalidate(key);
        return 0;
    }

    private static void storeProgram(ProgramBinaryCache cache, SharedContext context, String source, int program) {
        if (cache == null || context.binaryFormats.length == 0) {
            return;
        }
        ByteBuffer binary = null;
        IntBuffer lengthOut = null;
        IntBuffer formatOut = null;
        try {
            final int length = GL20.glGetProgrami(program, GL41.GL_PROGRAM_BINARY_LENGTH);
            if (!drainErrors() || length <= 0 || length > ProgramBinaryCache.MAX_BINARY_BYTES) {
                return;
            }
            // The actual format is returned by glGetProgramBinary. Reserve against a supported key first.
            String reservation = ProgramBinaryCache.key(source, context.vendor, context.renderer, context.version,
                    context.binaryFormats[0]);
            if (!cache.prepare(reservation, length)) {
                return;
            }
            binary = MemoryUtil.memAlloc(length);
            lengthOut = MemoryUtil.memAllocInt(1);
            formatOut = MemoryUtil.memAllocInt(1);
            GL41.glGetProgramBinary(program, lengthOut, formatOut, binary);
            int written = lengthOut.get(0);
            int format = formatOut.get(0);
            if (!drainErrors() || written <= 0 || written > length
                    || Arrays.stream(context.binaryFormats).noneMatch(value -> value == format)) {
                return;
            }
            byte[] bytes = new byte[written];
            binary.get(bytes);
            cache.store(ProgramBinaryCache.key(source, context.vendor, context.renderer, context.version, format),
                    format, bytes);
        } catch (RuntimeException | OutOfMemoryError ignored) {
            // Full/read-only/unavailable disk or an unexportable binary cannot invalidate a linked program.
        } finally {
            if (binary != null) {
                MemoryUtil.memFree(binary);
            }
            if (lengthOut != null) {
                MemoryUtil.memFree(lengthOut);
            }
            if (formatOut != null) {
                MemoryUtil.memFree(formatOut);
            }
            drainErrors();
        }
    }

    /** The assembly dump a driver prints behind a failed link is megabytes; only the verdict matters. */
    private static String verdict(String log) {
        final String text = log == null ? "" : log.strip();
        final int end = text.indexOf("-- internal assembly text --");
        return end >= 0 ? text.substring(0, end).strip() : text;
    }

    private static void execute(BooleanSupplier isCanceled, Pass... passes) {
        checkCanceled(isCanceled);
        if (passes.length == 0 || passes.length > MAX_PASSES) {
            throw new IllegalArgumentException("unsupported compute pass count");
        }
        for (Pass pass : passes) {
            validateInvocations(pass.invocations());
        }
        requireCleanGl("compute buffer upload");
        // Build every program before the first dispatch so that a bad shader leaves the buffers untouched.
        for (Pass pass : passes) {
            program(pass.glsl());
        }
        for (Pass pass : passes) {
            checkCanceled(isCanceled);
            bind(0, pass.input());
            bind(1, pass.output());
            if (pass.extra() < 0) {
                GL43.glBindBufferBase(GL43.GL_SHADER_STORAGE_BUFFER, 2, 0);
            } else {
                bind(2, pass.extra());
            }
            GL20.glUseProgram(programs.get(pass.glsl()));
            GL43.glDispatchCompute(dispatchGroups(pass.invocations()), 1, 1);
            // Later passes may both read and write storage buffers of earlier ones.
            GL43.glMemoryBarrier(GL43.GL_SHADER_STORAGE_BARRIER_BIT);
        }
        GL43.glMemoryBarrier(GL43.GL_BUFFER_UPDATE_BARRIER_BIT);
        final int error = GL11.glGetError();
        if (error != GL11.GL_NO_ERROR) {
            throw new IllegalStateException("OpenGL error 0x" + Integer.toHexString(error));
        }
    }

    /** Exposes exactly the logical size of a slot. */
    private static void bind(int binding, int slot) {
        GL30.glBindBufferRange(GL43.GL_SHADER_STORAGE_BUFFER, binding, buffers[slot], 0, sizes[slot]);
    }

    private static void ensureSize(int slot, long bytes) {
        sizes[slot] = bytes;
        if (capacities[slot] < bytes) {
            if (buffers[slot] == 0) {
                buffers[slot] = GL15.glGenBuffers();
            }
            GL15.glBindBuffer(GL43.GL_SHADER_STORAGE_BUFFER, buffers[slot]);
            GL15.glBufferData(GL43.GL_SHADER_STORAGE_BUFFER, bytes, GL15.GL_DYNAMIC_COPY);
            capacities[slot] = bytes;
            if (slot == LAYERS) {
                uploadedLayers = null;
            }
        }
    }

    private static void uploadDoubles(int slot, double[] values) {
        ensureSize(slot, (long) values.length * Double.BYTES);
        final DoubleBuffer direct = MemoryUtil.memAllocDouble(values.length);
        try {
            direct.put(values).flip();
            GL15.glBindBuffer(GL43.GL_SHADER_STORAGE_BUFFER, buffers[slot]);
            GL15.glBufferSubData(GL43.GL_SHADER_STORAGE_BUFFER, 0, direct);
        } finally {
            MemoryUtil.memFree(direct);
        }
    }

    private static void uploadFloats(int slot, float[] values) {
        ensureSize(slot, (long) values.length * Float.BYTES);
        final FloatBuffer direct = MemoryUtil.memAllocFloat(values.length);
        try {
            direct.put(values).flip();
            GL15.glBindBuffer(GL43.GL_SHADER_STORAGE_BUFFER, buffers[slot]);
            GL15.glBufferSubData(GL43.GL_SHADER_STORAGE_BUFFER, 0, direct);
        } finally {
            MemoryUtil.memFree(direct);
        }
    }

    private static void uploadInts(int slot, int[] values) {
        ensureSize(slot, (long) values.length * Integer.BYTES);
        final IntBuffer direct = MemoryUtil.memAllocInt(values.length);
        try {
            direct.put(values).flip();
            GL15.glBindBuffer(GL43.GL_SHADER_STORAGE_BUFFER, buffers[slot]);
            GL15.glBufferSubData(GL43.GL_SHADER_STORAGE_BUFFER, 0, direct);
        } finally {
            MemoryUtil.memFree(direct);
        }
    }

    /** Layer bytes are re-uploaded only when they changed. */
    private static void uploadBytes(int slot, byte[] values) {
        ensureSize(slot, values.length);
        if (slot == LAYERS && Arrays.equals(uploadedLayers, values)) {
            return;
        }
        final ByteBuffer direct = MemoryUtil.memAlloc(values.length);
        try {
            direct.put(values).flip();
            GL15.glBindBuffer(GL43.GL_SHADER_STORAGE_BUFFER, buffers[slot]);
            GL15.glBufferSubData(GL43.GL_SHADER_STORAGE_BUFFER, 0, direct);
        } finally {
            MemoryUtil.memFree(direct);
        }
        if (slot == LAYERS) {
            uploadedLayers = values.clone();
        }
    }

    private static float[] readFloats(int slot, int count) {
        final FloatBuffer direct = MemoryUtil.memAllocFloat(count);
        try {
            GL15.glBindBuffer(GL43.GL_SHADER_STORAGE_BUFFER, buffers[slot]);
            GL15.glGetBufferSubData(GL43.GL_SHADER_STORAGE_BUFFER, 0, direct);
            final float[] values = new float[count];
            direct.get(values);
            return values;
        } finally {
            MemoryUtil.memFree(direct);
        }
    }

    private static int[] readInts(int slot, int count) {
        final IntBuffer direct = MemoryUtil.memAllocInt(count);
        try {
            GL15.glBindBuffer(GL43.GL_SHADER_STORAGE_BUFFER, buffers[slot]);
            GL15.glGetBufferSubData(GL43.GL_SHADER_STORAGE_BUFFER, 0, direct);
            final int[] values = new int[count];
            direct.get(values);
            return values;
        } finally {
            MemoryUtil.memFree(direct);
        }
    }

    /** Validation and shader errors leave the shared context usable; a GL error retires it. */
    private static <T> T fail(Throwable t) {
        if (t instanceof CancellationException) {
            throw (CancellationException) t;
        }
        if (t instanceof IllegalArgumentException) {
            throw (IllegalArgumentException) t;
        }
        failed = true;
        WorldPreview.LOGGER.warn("[GPU] OpenGL compute failed, reverting to CPU: {}", t.toString());
        throw new IllegalStateException(t);
    }

    /**
     * Process owner, called by the client Window.close HEAD hook on GLFW's main/render thread (or by
     * the standalone harness on the thread that initialized GLFW). Never call from a shutdown hook
     * or a device handle. A native link cannot be canceled: wait without holding any builder lock,
     * then retire GL objects and detach the hidden context before the game terminates GLFW.
     */
    public static void shutdownBeforeGlfwTerminate() {
        final Thread builder;
        synchronized (PENDING) {
            stopping = true;
            pending.clear();
            builder = builderThread;
            PENDING.notifyAll();
        }
        if (builder == Thread.currentThread()) {
            throw new IllegalStateException("the shader builder cannot own GLFW shutdown");
        }
        boolean interrupted = Thread.interrupted();
        try {
            if (builder != null) {
                while (builder.isAlive()) {
                    try {
                        builder.join();
                    } catch (InterruptedException ignored) {
                        // Interrupting glLinkProgram is unsafe and does not stop native driver work.
                        interrupted = true;
                    }
                }
            }
            // Also wait for any synchronous dispatch/build and any in-flight first context creation.
            LOCK.lock();
            try {
                synchronized (SharedContext.CREATE_LOCK) {
                    if (shutdownComplete) {
                        return;
                    }
                    final SharedContext context = SharedContext.instance;
                    if (context != null) {
                        try {
                            final SavedContext saved = acquire(context.window);
                            try {
                                GL20.glUseProgram(0);
                                for (int program : programs.values()) {
                                    if (program != FAILED_PROGRAM) {
                                        GL20.glDeleteProgram(program);
                                    }
                                }
                                for (int buffer : buffers) {
                                    if (buffer != 0) {
                                        GL15.glDeleteBuffers(buffer);
                                    }
                                }
                            } finally {
                                restore(saved.context() == context.window ? MemoryUtil.NULL : saved.context(),
                                        saved.context() == context.window ? null : saved.capabilities(), context.window);
                            }
                        } catch (RuntimeException | LinkageError e) {
                            WorldPreview.LOGGER.warn("[GPU] compute cleanup before GLFW shutdown: {}", e.toString());
                        } finally {
                            // Only the explicit main-thread lifecycle owner destroys the process window.
                            GLFW.glfwDestroyWindow(context.window);
                            context.linkPolicy.reset();
                            SharedContext.instance = null;
                        }
                    }
                    programs.clear();
                    built.clear();
                    Arrays.fill(buffers, 0);
                    Arrays.fill(capacities, 0);
                    Arrays.fill(sizes, 0);
                    uploadedLayers = null;
                    BUILD_COOLDOWN.clear();
                    THREAD_CAPABILITIES.remove();
                    shutdownComplete = true;
                }
            } finally {
                LOCK.unlock();
            }
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    /** Releases only this handle; shared native work lives until the explicit process shutdown owner. */
    @Override
    public void close() {
        closed = true;
    }
}
