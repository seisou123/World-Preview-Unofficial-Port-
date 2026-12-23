// Modified from original World Preview (https://modrinth.com/mod/world-preview).
// See CHANGES.md for details.
package caeruleusTait.world.preview.backend.worker.gpu;

import org.lwjgl.glfw.GLFW;
import org.lwjgl.opengl.GL;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL15;
import org.lwjgl.opengl.GL20;
import org.lwjgl.opengl.GL43;
import org.lwjgl.opengl.GLCapabilities;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Standalone subprocess proof: no Minecraft bootstrap or game. Run in separate JVMs with the same
 * cache directory using build/load, corruption, synthetic hint-evidence and lifecycle modes. The parent JUnit
 * launches separate processes: native/GLFW lifetime never belongs to the shared test runner.
 */
public final class GlComputeSubprocessProof {
    private static final String KERNEL = """
            #version 450
            layout(local_size_x = 64) in;
            layout(std430, binding = 0) readonly buffer In { double params[]; } inBuf;
            layout(std430, binding = 1) buffer Out { float values[]; } outBuf;
            void main() {
                uint i = gl_GlobalInvocationID.x;
                if (i < uint(outBuf.values.length())) outBuf.values[i] = float(inBuf.params[0]) + float(i);
            }
            """;

    private static final String OTHER_KERNEL = KERNEL + "\n// independent binary-cache control\n";

    private GlComputeSubprocessProof() {
    }

    public static void main(String[] args) throws Exception {
        String mode = args.length == 0 ? "lifecycle" : args[0];
        if (mode.equals("unused")) {
            GlCompute.shutdownBeforeGlfwTerminate();
            if (GlCompute.createOrNull() != null) {
                throw new AssertionError("unused service resurrected");
            }
            System.out.println("GL-PROOF OK mode=unused (no GL/native initialization)");
            return;
        }
        Path directory = args.length > 1 ? Path.of(args[1]) : null;
        System.setProperty(GlCompute.CACHE_DIRECTORY_PROPERTY, directory == null ? "" : directory.toString());
        if (directory != null && mode.equals("blocked")) {
            if (!Files.exists(directory)) {
                Files.write(directory, new byte[]{1});
            }
        }
        final boolean initialized;
        try {
            initialized = GLFW.glfwInit();
        } catch (IllegalStateException | UnsatisfiedLinkError unavailable) {
            skip("GLFW/native unavailable: " + unavailable);
            return;
        }
        if (!initialized) {
            skip("GLFW initialization unavailable");
            return;
        }
        GLFW.glfwDefaultWindowHints();
        GLFW.glfwWindowHint(GLFW.GLFW_VISIBLE, GLFW.GLFW_FALSE);
        GLFW.glfwWindowHint(GLFW.GLFW_CONTEXT_VERSION_MAJOR, 3);
        GLFW.glfwWindowHint(GLFW.GLFW_CONTEXT_VERSION_MINOR, 2);
        GLFW.glfwWindowHint(GLFW.GLFW_OPENGL_PROFILE, GLFW.GLFW_OPENGL_CORE_PROFILE);
        long window = GLFW.glfwCreateWindow(64, 64, "wp-compute-proof", 0, 0);
        if (window == 0) {
            GLFW.glfwTerminate();
            skip("render context unavailable");
            return;
        }
        GLFW.glfwMakeContextCurrent(window);
        GLCapabilities capabilities = GL.createCapabilities();
        GlCompute first = GlCompute.createOrNull();
        if (first == null || !first.supportsFloat64()) {
            if (first != null) {
                first.close();
            }
            GlCompute.shutdownBeforeGlfwTerminate();
            GLFW.glfwMakeContextCurrent(0);
            GL.setCapabilities(null);
            GLFW.glfwDestroyWindow(window);
            GLFW.glfwTerminate();
            skip("OpenGL 4.3/float64 compute device unavailable");
            return;
        }
        try {
            if (!mode.equals("lifecycle") && !mode.equals("blocked")
                    && ((int[]) member(field("shared").get(first), "binaryFormats")).length == 0) {
                skip("driver does not support retrievable program binaries");
                return;
            }
            if (mode.equals("lifecycle")) {
                lifecycle(first, window, capabilities);
            } else if (mode.equals("publication")) {
                publication(first);
            } else if (mode.equals("upload-fault")) {
                uploadFault(first);
            } else if (mode.equals("hint-seed") || mode.equals("hint-source") || mode.equals("hint-binary")) {
                syntheticHintEvidence(mode, directory, first);
                contextRestored(window, capabilities);
            } else {
                cache(mode, directory, first);
                contextRestored(window, capabilities);
            }
        } finally {
            first.close();
            // The owner runs while the render context and GLFW are still alive, never after terminate.
            GlCompute.shutdownBeforeGlfwTerminate();
            contextRestored(window, capabilities);
            if (GlCompute.createOrNull() != null) {
                throw new AssertionError("compute service resurrected after shutdown");
            }
            GLFW.glfwMakeContextCurrent(0);
            GL.setCapabilities(null);
            GLFW.glfwDestroyWindow(window);
            GLFW.glfwTerminate();
        }
        if (GlCompute.createOrNull() != null) {
            throw new AssertionError("createOrNull called native GLFW after terminate");
        }
        System.out.println("GL-PROOF OK mode=" + mode);
    }

    private static void skip(String reason) {
        System.out.println("GL-PROOF SKIP: " + reason);
    }

    private static void cache(String mode, Path directory, GlCompute gpu) throws Exception {
        if (directory == null) {
            throw new IllegalArgumentException("cache proof needs a path");
        }
        if (mode.equals("corrupt")) {
            try (var files = Files.list(directory)) {
                for (Path path : files.filter(p -> p.toString().endsWith(".bin")).toList()) {
                    Files.write(path, new byte[ProgramBinaryCache.HEADER_BYTES + 1]);
                }
            }
        }
        if (mode.equals("reject")) {
            // A valid cache header/hash with a driver-invalid payload must fall back without poisoning GL.
            Object context = field("shared").get(gpu);
            int[] formats = (int[]) member(context, "binaryFormats");
            if (formats.length == 0) {
                throw new AssertionError("driver advertises no binary formats");
            }
            String source = (boolean) member(context, "version450") ? KERNEL
                    : "#version 430" + KERNEL.substring("#version 450".length());
            ProgramBinaryCache store = new ProgramBinaryCache(directory);
            for (int format : formats) {
                String key = ProgramBinaryCache.key(source, (String) member(context, "vendor"),
                        (String) member(context, "renderer"), (String) member(context, "version"), format);
                if (!store.store(key, format, new byte[64])) {
                    throw new AssertionError("could not prepare a rejected binary");
                }
            }
        }
        gpu.buildInBackground(true);
        awaitReady(gpu, KERNEL);
        check(gpu);
        if (!mode.equals("blocked")) {
            try (var files = Files.list(directory)) {
                if (files.noneMatch(p -> p.toString().endsWith(".bin"))) {
                    throw new AssertionError("driver did not publish a retrievable binary");
                }
            }
        }
        long sources = (long) field("sourceBuildCount").get(null);
        long hits = (long) field("binaryHitCount").get(null);
        long rejections = (long) field("binaryRejectionCount").get(null);
        if (mode.equals("load") ? sources != 0 || hits != 1 : sources != 1 || hits != 0) {
            throw new AssertionError("wrong cache path: sources=" + sources + " hits=" + hits);
        }
        if (mode.equals("reject") && rejections == 0) {
            throw new AssertionError("driver-invalid cache payload was not submitted/rejected");
        }
        System.out.println("CACHE-PROOF mode=" + mode + " ready=" + gpu.isReady(KERNEL)
                + " sources=" + sources + " hits=" + hits + " rejections=" + rejections);
    }

    /** Synthetic evidence tests wiring across JVMs, not an observed native resource failure. */
    private static void syntheticHintEvidence(String mode, Path directory, GlCompute gpu) throws Exception {
        if (directory == null) throw new IllegalArgumentException("hint proof needs a path");
        Object context = field("shared").get(gpu);
        int[] formats = (int[]) member(context, "binaryFormats");
        LinkHintCache hints = new LinkHintCache(directory);
        String preferred = hintProofKey(context, KERNEL, formats[0]);
        String other = hintProofKey(context, OTHER_KERNEL, formats[0]);
        if (mode.equals("hint-seed")) {
            if (Files.exists(directory)) throw new AssertionError("synthetic proof needs a fresh cache directory");
            // Deliberate test fixture, NOT proof that this driver actually failed a hinted link.
            hints.rememberRecovery(preferred);
            if (!hints.prefersPlain(preferred) || hints.prefersPlain(other)) {
                throw new AssertionError("could not seed precise synthetic recovery evidence");
            }
            assertProofBinary(directory, context, KERNEL, false);
            assertProofBinary(directory, context, OTHER_KERNEL, false);
            assertBuildCounts(0, 0);
            System.out.println("HINT-PROOF synthetic recovery evidence seeded; no native OOM induced or claimed");
            return;
        }
        if (!hints.prefersPlain(preferred)) throw new AssertionError("fresh JVM lost synthetic source preference");
        assertProofBinary(directory, context, KERNEL, false);
        gpu.buildInBackground(true);
        if (mode.equals("hint-source")) {
            if (hints.prefersPlain(other)) throw new AssertionError("preference leaked to another source");
            awaitReady(gpu, KERNEL);
            check(gpu);
            assertBuildCounts(1, 0);
            assertProofBinary(directory, context, KERNEL, false);
            awaitReady(gpu, OTHER_KERNEL);
            check(gpu, OTHER_KERNEL);
            assertBuildCounts(2, 0);
            assertProofBinary(directory, context, OTHER_KERNEL, true);
            // Set up coexistence for the third JVM only after a real, independent binary was exported.
            hints.rememberRecovery(other);
            if (!hints.prefersPlain(other)) throw new AssertionError("could not seed synthetic binary coexistence");
            System.out.println("HINT-PROOF synthetic preference: source dispatch OK, no binary; other source exported binary;"
                    + " synthetic coexistence evidence seeded");
        } else {
            if (!hints.prefersPlain(other)) throw new AssertionError("binary coexistence preference missing");
            assertProofBinary(directory, context, OTHER_KERNEL, true);
            awaitReady(gpu, OTHER_KERNEL);
            check(gpu, OTHER_KERNEL);
            assertBuildCounts(0, 1); // A source rebuild with hint suppressed cannot satisfy this assertion.
            awaitReady(gpu, KERNEL);
            check(gpu);
            assertBuildCounts(1, 1);
            assertProofBinary(directory, context, KERNEL, false);
            System.out.println("HINT-PROOF synthetic preference + real binary: binary loaded first;"
                    + " preferred source still dispatches without binary export");
        }
    }

    private static String hintProofKey(Object context, String glsl, int format) throws Exception {
        String source = (boolean) member(context, "version450") ? glsl
                : "#version 430" + glsl.substring("#version 450".length());
        return ProgramBinaryCache.key(source, (String) member(context, "vendor"),
                (String) member(context, "renderer"), (String) member(context, "version"), format);
    }

    private static void assertProofBinary(Path directory, Object context, String source, boolean expected)
            throws Exception {
        boolean found = false;
        for (int format : (int[]) member(context, "binaryFormats")) {
            found |= Files.isRegularFile(directory.resolve(hintProofKey(context, source, format) + ".bin"));
        }
        if (found != expected) throw new AssertionError("wrong per-source binary presence: expected=" + expected);
    }

    private static void assertBuildCounts(long expectedSources, long expectedHits) throws Exception {
        long sources = (long) field("sourceBuildCount").get(null);
        long hits = (long) field("binaryHitCount").get(null);
        if (sources != expectedSources || hits != expectedHits || (long) field("binaryRejectionCount").get(null) != 0) {
            throw new AssertionError("wrong hint proof path: sources=" + sources + " hits=" + hits
                    + " expected=" + expectedSources + "/" + expectedHits);
        }
    }

    private static void publication(GlCompute gpu) throws Exception {
        @SuppressWarnings("unchecked") Map<String, Integer> programs = (Map<String, Integer>) field("programs").get(null);
        @SuppressWarnings("unchecked") Set<String> built = (Set<String>) field("built").get(null);
        ShaderBuildCooldown cooldown = (ShaderBuildCooldown) field("BUILD_COOLDOWN").get(null);
        int[] failedProgram = {0};
        Runnable failPublication = () -> {
            failedProgram[0] = programs.getOrDefault(KERNEL, 0);
            throw new OutOfMemoryError("synthetic publication failure after programs.put");
        };
        field("publicationProbe").set(null, failPublication);
        try {
            check(gpu);
            throw new AssertionError("source publication OOM was not retryable");
        } catch (GlCompute.BusyException expected) {
            assertUnpublished(gpu, programs, built, failedProgram[0]);
        } finally {
            field("publicationProbe").set(null, null);
        }
        cooldown.clear();
        check(gpu); // A later source build must recover and export a binary.
        built.remove(KERNEL);
        check(gpu); // A valid in-memory hit must repair any missing readiness publication.
        if (!built.contains(KERNEL)) {
            throw new AssertionError("memory cache hit failed to repair readiness");
        }
        withCompute(gpu, () -> {
            GL20.glUseProgram(0);
            GL20.glDeleteProgram(programs.remove(KERNEL));
            built.remove(KERNEL);
        });
        long sources = (long) field("sourceBuildCount").get(null);
        failedProgram[0] = 0;
        field("publicationProbe").set(null, failPublication);
        try {
            check(gpu);
            throw new AssertionError("binary publication OOM was not retryable");
        } catch (GlCompute.BusyException expected) {
            assertUnpublished(gpu, programs, built, failedProgram[0]);
        } finally {
            field("publicationProbe").set(null, null);
        }
        if ((long) field("sourceBuildCount").get(null) != sources) {
            throw new AssertionError("binary publication proof unexpectedly rebuilt source");
        }
        cooldown.clear();
        gpu.buildInBackground(true);
        awaitReady(gpu, KERNEL);
        check(gpu);
        if ((long) field("binaryHitCount").get(null) != 1 || !gpu.isReady(KERNEL)) {
            throw new AssertionError("binary publication did not recover readiness");
        }
        System.out.println("PUBLICATION-PROOF source/binary OOM rollback/delete, memory readiness repair OK");
    }

    private static void assertUnpublished(GlCompute gpu, Map<String, Integer> programs, Set<String> built,
                                          int program) throws Exception {
        if (program == 0 || programs.containsKey(KERNEL) || built.contains(KERNEL) || !gpu.isAvailable()) {
            throw new AssertionError("publication failure left ownership/readiness inconsistent");
        }
        withCompute(gpu, () -> {
            if (GL20.glIsProgram(program)) {
                throw new AssertionError("failed publication leaked its temporary GL program");
            }
        });
    }

    private static void uploadFault(GlCompute gpu) throws Exception {
        check(gpu); // Publish a real binary first; then force the rejected-binary fallback path.
        @SuppressWarnings("unchecked") Map<String, Integer> programs = (Map<String, Integer>) field("programs").get(null);
        @SuppressWarnings("unchecked") Set<String> built = (Set<String>) field("built").get(null);
        Object context = field("shared").get(gpu);
        String source = (boolean) member(context, "version450") ? KERNEL
                : "#version 430" + KERNEL.substring("#version 450".length());
        ProgramBinaryCache cache = new ProgramBinaryCache(Path.of(System.getProperty(GlCompute.CACHE_DIRECTORY_PROPERTY)));
        for (int format : (int[]) member(context, "binaryFormats")) {
            String key = ProgramBinaryCache.key(source, (String) member(context, "vendor"),
                    (String) member(context, "renderer"), (String) member(context, "version"), format);
            if (!cache.store(key, format, new byte[64])) {
                throw new AssertionError("could not prepare rejected binary for upload-fault proof");
            }
        }
        long sources = (long) field("sourceBuildCount").get(null);
        long rejections = (long) field("binaryRejectionCount").get(null);
        withCompute(gpu, () -> {
            GL20.glUseProgram(0);
            GL20.glDeleteProgram(programs.remove(KERNEL));
            built.remove(KERNEL);
            // A real upload fault, not a synthetic exception: nonzero buffer length with no buffer bound.
            GL15.glBindBuffer(GL43.GL_SHADER_STORAGE_BUFFER, 0);
            GL15.glBufferData(GL43.GL_SHADER_STORAGE_BUFFER, 4L, GL15.GL_DYNAMIC_COPY);
            Class<?> pass = Class.forName(GlCompute.class.getName() + "$Pass");
            var constructor = pass.getDeclaredConstructor(String.class, int.class, int.class, int.class, int.class);
            constructor.setAccessible(true);
            Object passes = java.lang.reflect.Array.newInstance(pass, 1);
            java.lang.reflect.Array.set(passes, 0, constructor.newInstance(KERNEL, 0, 1, -1, 64));
            Method execute = GlCompute.class.getDeclaredMethod("execute", java.util.function.BooleanSupplier.class,
                    passes.getClass());
            execute.setAccessible(true);
            try {
                execute.invoke(null, (java.util.function.BooleanSupplier) () -> false, passes);
                throw new AssertionError("binary fallback swallowed a pre-existing upload GL error");
            } catch (java.lang.reflect.InvocationTargetException failure) {
                if (!(failure.getCause() instanceof IllegalStateException)
                        || !failure.getCause().getMessage().contains("compute buffer upload")) {
                    throw failure;
                }
            }
            if (GL11.glGetError() != GL11.GL_NO_ERROR) {
                throw new AssertionError("upload fault was not drained when propagated");
            }
        });
        if ((long) field("sourceBuildCount").get(null) != sources
                || (long) field("binaryRejectionCount").get(null) != rejections || programs.containsKey(KERNEL)) {
            throw new AssertionError("upload fault reached optional binary/compiler code");
        }
        check(gpu); // With no upload error, rejection is optional and source fallback must still work.
        if ((long) field("binaryRejectionCount").get(null) <= rejections) {
            throw new AssertionError("control dispatch never exercised binary rejection");
        }
        System.out.println("UPLOAD-FAULT-PROOF existing GL error propagated before binary fallback OK");
    }

    @FunctionalInterface
    private interface ComputeAction {
        void run() throws Exception;
    }

    private static void withCompute(GlCompute gpu, ComputeAction action) throws Exception {
        ReentrantLock lock = (ReentrantLock) field("LOCK").get(null);
        Object context = field("shared").get(gpu);
        Method acquire = GlCompute.class.getDeclaredMethod("acquire", long.class);
        acquire.setAccessible(true);
        lock.lock();
        try {
            Object saved = acquire.invoke(null, (long) member(context, "window"));
            try {
                action.run();
            } finally {
                Method release = GlCompute.class.getDeclaredMethod("release", saved.getClass());
                release.setAccessible(true);
                release.invoke(gpu, saved);
            }
        } finally {
            lock.unlock();
        }
    }

    private static void lifecycle(GlCompute gpu, long window, GLCapabilities capabilities) throws Exception {
        check(gpu);
        contextRestored(window, capabilities);
        GlCompute other = GlCompute.createOrNull();
        gpu.close();
        if (other == null || !other.isAvailable()) {
            throw new AssertionError("per-handle close retired another device");
        }
        check(other);
        contextRestored(window, capabilities);
        // Inject the retry outcome without trying to force a native OOM on the test GPU.
        ShaderBuildCooldown cooldown = (ShaderBuildCooldown) field("BUILD_COOLDOWN").get(null);
        String retry = KERNEL + "\n//retryable";
        Method retryBuild = GlCompute.class.getDeclaredMethod("retryBuild", String.class, String.class);
        retryBuild.setAccessible(true);
        ReentrantLock lock = (ReentrantLock) field("LOCK").get(null);
        Method acquire = GlCompute.class.getDeclaredMethod("acquire", long.class);
        acquire.setAccessible(true);
        Object context = field("shared").get(other);
        long computeWindow = (long) member(context, "window");
        lock.lock();
        try {
            Object saved = acquire.invoke(null, computeWindow);
            try {
                Object failure = retryBuild.invoke(null, retry, "synthetic compiler OOM");
                if (!(failure instanceof GlCompute.BusyException)) {
                    throw new AssertionError("retry escaped as permanent failure");
                }
            } finally {
                Method release = GlCompute.class.getDeclaredMethod("release", saved.getClass());
                release.setAccessible(true);
                release.invoke(other, saved);
            }
        } finally {
            lock.unlock();
        }
        other.buildInBackground(true);
        for (int i = 0; i < 1000; i++) {
            if (other.isReady(retry)) {
                throw new AssertionError("OOM kernel incorrectly marked built");
            }
        }
        @SuppressWarnings("unchecked") Set<String> built = (Set<String>) field("built").get(null);
        @SuppressWarnings("unchecked") Map<String, Integer> programs = (Map<String, Integer>) field("programs").get(null);
        if (built.contains(retry) || programs.containsKey(retry)) {
            throw new AssertionError("OOM kernel was negatively cached");
        }
        cooldown.clear();
        awaitReady(other, retry);
        float[] retryResult = other.dispatchGridWithLayers(retry, new double[]{7}, 64, 64, null, () -> false);
        if (retryResult[63] != 70) {
            throw new AssertionError("retry kernel did not recover");
        }
        String bad = "#version 450\nthis is not valid GLSL";
        awaitReady(other, bad);
        try {
            other.dispatchGridWithLayers(bad, new double[]{7}, 64, 64, null, () -> false);
            throw new AssertionError("invalid GLSL was accepted");
        } catch (IllegalArgumentException expected) {
            if (!Integer.valueOf(0).equals(programs.get(bad)) || !built.contains(bad)) {
                throw new AssertionError("deterministic GLSL failure was not cached");
            }
        }
        other.close();
        // Simulate in-flight driver/link ownership. Shutdown must wait even if interrupted.
        CountDownLatch nativeEntered = new CountDownLatch(1);
        CountDownLatch nativeExited = new CountDownLatch(1);
        AtomicReference<Throwable> failure = new AtomicReference<>();
        Thread fakeNative = new Thread(() -> {
            lock.lock();
            try {
                nativeEntered.countDown();
                Thread.sleep(250);
            } catch (Throwable t) {
                failure.set(t);
            } finally {
                nativeExited.countDown();
                lock.unlock();
            }
        }, "wp-simulated-native-link");
        fakeNative.start();
        if (!nativeEntered.await(5, TimeUnit.SECONDS)) {
            throw new AssertionError("native simulation did not start");
        }
        Thread.currentThread().interrupt();
        GlCompute.shutdownBeforeGlfwTerminate();
        if (!Thread.interrupted()) {
            throw new AssertionError("shutdown lost the owner's interrupt status");
        }
        fakeNative.join();
        if (nativeExited.getCount() != 0 || failure.get() != null || field("builderThread").get(null) != null) {
            throw new AssertionError("shutdown did not drain native/builder ownership", failure.get());
        }
        contextRestored(window, capabilities);
    }

    private static void check(GlCompute gpu) {
        check(gpu, KERNEL);
    }

    private static void check(GlCompute gpu, String source) {
        float[] values = gpu.dispatchGridWithLayers(source, new double[]{7}, 64, 64, null, () -> false);
        if (values.length != 64) throw new AssertionError("wrong GPU result length");
        for (int i = 0; i < values.length; i++) {
            if (values[i] != 7 + i) {
                throw new AssertionError("wrong GPU result at " + i);
            }
        }
    }

    private static void awaitReady(GlCompute gpu, String source) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
        while (!gpu.isReady(source)) {
            if (System.nanoTime() - deadline >= 0 || !gpu.isAvailable()) {
                throw new AssertionError("async build never became ready");
            }
            Thread.sleep(10);
        }
    }

    private static void contextRestored(long window, GLCapabilities capabilities) {
        if (GLFW.glfwGetCurrentContext() != window || GL.getCapabilities() != capabilities) {
            throw new AssertionError("render context/capabilities not restored");
        }
        if (GL11.glGetError() != GL11.GL_NO_ERROR) {
            throw new AssertionError("compute operation leaked a GL error");
        }
    }

    private static Field field(String name) throws Exception {
        Field field = GlCompute.class.getDeclaredField(name);
        field.setAccessible(true);
        return field;
    }

    private static Object member(Object owner, String name) throws Exception {
        Field field = owner.getClass().getDeclaredField(name);
        field.setAccessible(true);
        return field.get(owner);
    }
}
