// Modified from original World Preview (https://modrinth.com/mod/world-preview).
// See CHANGES.md for details.
package caeruleusTait.world.preview.backend.worker.gpu;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import org.junit.jupiter.api.parallel.ResourceLock;

import java.io.File;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;

/** Permanent process shutdown is tested only in children, never in the shared JUnit/Gradle worker. */
@Execution(ExecutionMode.SAME_THREAD)
@ResourceLock("world-preview-gl-subprocess")
class GlComputeLifecycleTest {
    @TempDir
    Path work;

    @Test
    void unusedServiceShutdownNeedsNoNativeInitialization() throws Exception {
        run("unused", null);
    }

    @Test
    void ownerDrainsWorkRestoresContextAndPermanentlyStopsOnlyItsProcess() throws Exception {
        run("lifecycle", null);
    }

    @Test
    void freshProcessesLoadCorruptAndRejectBinaryWithoutPoisoningGl() throws Exception {
        Path cache = work.resolve("binary-cache");
        run("build", cache);
        run("load", cache);
        run("corrupt", cache);
        run("reject", cache);
    }

    @Test
    void syntheticHintEvidenceSurvivesProcessesWithoutDisablingOtherSourcesOrBinaryHits() throws Exception {
        Path cache = work.resolve("synthetic-hint-cache");
        run("hint-seed", cache);
        run("hint-source", cache);
        run("hint-binary", cache);
    }

    @Test
    void publicationOomRollsBackBothSourcesAndMemoryHitsRepairReadiness() throws Exception {
        run("publication", work.resolve("publication-cache"));
    }

    @Test
    void uploadFaultIsPropagatedBeforeOptionalBinaryFallback() throws Exception {
        run("upload-fault", work.resolve("upload-fault-cache"));
    }

    @Test
    void blockedCachePathStillDispatchesFromSource() throws Exception {
        run("blocked", work.resolve("blocked-file"));
    }

    private void run(String mode, Path cache) throws Exception {
        List<String> arguments = new ArrayList<>();
        arguments.add("-Xmx256m");
        if (mode.equals("unused")) {
            // A lazy stop on an unused service must not even attempt to load native GLFW/GL libraries.
            arguments.add("-Dorg.lwjgl.librarypath=" + work.resolve("no-native-libraries"));
        }
        arguments.add("-cp");
        arguments.add(classpath());
        arguments.add(GlComputeSubprocessProof.class.getName());
        arguments.add(mode);
        if (cache != null) {
            arguments.add(cache.toAbsolutePath().toString());
        }
        Path argfile = Files.createTempFile(work, "gl-proof-", ".args");
        StringBuilder encoded = new StringBuilder();
        for (String argument : arguments) {
            encoded.append('"').append(argument.replace("\\", "/").replace("\"", "\\\""))
                    .append('"').append('\n');
        }
        Files.writeString(argfile, encoded, StandardCharsets.UTF_8);
        Path output = Files.createTempFile(work, "gl-proof-" + mode + "-", ".log");
        String executable = System.getProperty("os.name", "").startsWith("Windows") ? "java.exe" : "java";
        Process child = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", executable).toString(),
                "@" + argfile.toAbsolutePath())
                .directory(work.toFile()).redirectErrorStream(true).redirectOutput(output.toFile()).start();
        try {
            boolean exited = child.waitFor(75, TimeUnit.SECONDS);
            if (!exited) {
                child.destroyForcibly();
                child.waitFor(10, TimeUnit.SECONDS);
            }
            assertTrue(Files.size(output) <= 1024 * 1024, "unbounded child log: " + output);
            String log = Files.readString(output);
            assertTrue(exited, "GL proof timed out: " + mode + "\n" + log);
            assertEquals(0, child.exitValue(), "GL proof failed: " + mode + "\n" + log);
            Assumptions.assumeFalse(log.contains("GL-PROOF SKIP:"),
                    () -> "compute device unavailable in child: " + mode + "\n" + log);
            assertTrue(log.contains("GL-PROOF OK mode=" + mode), "missing child success marker\n" + log);
            log.lines().filter(line -> line.contains("-PROOF") || line.contains("[GPU]"))
                    .forEach(System.out::println);
            System.out.println("GL subprocess " + mode + " passed");
        } finally {
            if (child.isAlive()) {
                child.destroyForcibly();
                child.waitFor(10, TimeUnit.SECONDS);
            }
        }
    }

    /** Gradle isolates tests in a URL classloader; java.class.path alone is only its worker launcher. */
    private static String classpath() throws Exception {
        Set<String> paths = new LinkedHashSet<>();
        // Put the actual proof/device code first, including lightweight javac override directories.
        for (Class<?> type : new Class<?>[]{GlComputeSubprocessProof.class, GlCompute.class}) {
            var source = type.getProtectionDomain().getCodeSource();
            if (source != null) {
                paths.add(Path.of(source.getLocation().toURI()).toAbsolutePath().toString());
            }
        }
        for (ClassLoader loader = Thread.currentThread().getContextClassLoader(); loader != null;
             loader = loader.getParent()) {
            if (loader instanceof URLClassLoader urls) {
                for (URL url : urls.getURLs()) {
                    if (url.getProtocol().equals("file")) {
                        paths.add(Path.of(url.toURI()).toAbsolutePath().toString());
                    }
                }
            }
        }
        for (String path : System.getProperty("java.class.path", "").split(Pattern.quote(File.pathSeparator))) {
            if (!path.isBlank()) {
                paths.add(Path.of(path).toAbsolutePath().toString());
            }
        }
        return String.join(File.pathSeparator, paths);
    }
}
