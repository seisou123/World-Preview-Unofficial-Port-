// Modified from original World Preview (https://modrinth.com/mod/world-preview).
// See CHANGES.md for details.
package caeruleusTait.world.preview.backend.worker.gpu;

import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CancellationException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** Device-free policy/lifetime tests: no worldgen bootstrap or OpenGL context. */
class GpuHeightScanLaneTest {
    @Test
    void laneSelectionPreservesEveryBoundary() {
        int[][] cases = {{1, 32}, {64, 32}, {65, 8}, {256, 8},
                {257, 4}, {1024, 4}, {1025, 1}};
        for (int[] entry : cases) {
            assertEquals(entry[1], GpuHeightScan.selectStreamingLanes(entry[0]),
                    "columns=" + entry[0]);
        }
        assertThrows(IllegalArgumentException.class, () -> GpuHeightScan.selectStreamingLanes(0));
    }

    @Test
    void dispatchUsesTheSelectedLaneAtEveryBoundary() throws Exception {
        Device device = new Device();
        try (GpuHeightScan scanner = scanner(device)) {
            for (int columns : new int[]{64, 65, 256, 257, 1024, 1025}) {
                assertNotNull(scan(scanner, columns));
                assertEquals(GpuHeightScan.selectStreamingLanes(columns), scanner.lastStreamingLanes);
                assertEquals(scanner.lastStreamingLanes, device.dispatched.get(device.dispatched.size() - 1));
            }
        }
    }

    @Test
    void coldScanQueuesOnlyTheRequestedLaneAndRetriesIt() throws Exception {
        Device device = new Device();
        device.pending = true;
        try (GpuHeightScan scanner = scanner(device)) {
            assertEquals(List.of(), device.readiness);
            assertNull(scan(scanner, 63));
            assertEquals(List.of(32), device.readiness);
            assertEquals(List.of(), device.dispatched);
            device.pending = false;
            assertNotNull(scan(scanner, 63));
            assertEquals(List.of(32, 32), device.readiness);
            assertEquals(List.of(32), device.dispatched);
            assertEquals(32, scanner.lastStreamingLanes);
        }
    }

    @Test
    void hardLaneFailuresFallBackIndependentlyAndAreNotRecompiled() throws Exception {
        Device device = new Device();
        device.broken.add(32);
        try (GpuHeightScan scanner = scanner(device)) {
            assertNotNull(scan(scanner, 64));
            assertEquals(List.of(32, 8), device.dispatched);
            assertEquals(8, scanner.lastStreamingLanes);
            device.dispatched.clear();
            device.broken.add(8);
            assertNotNull(scan(scanner, 64));
            assertEquals(List.of(8, 1), device.dispatched);
            assertEquals(1, scanner.lastStreamingLanes);
            device.dispatched.clear();
            assertNotNull(scan(scanner, 64));
            assertEquals(List.of(1), device.dispatched);
            device.dispatched.clear();
            assertNotNull(scan(scanner, 257));
            assertEquals(List.of(4), device.dispatched);
            assertEquals(4, scanner.lastStreamingLanes);
        }
    }

    @Test
    void busyAndCancellationNeverRetireOrDowngradeALane() throws Exception {
        for (int columns : new int[]{64, 65, 257, 1025}) {
            for (boolean duringReadiness : new boolean[]{false, true}) {
                for (boolean busy : new boolean[]{false, true}) {
                    Device device = new Device();
                    RuntimeException retryable = busy ? new GlCompute.BusyException("shader OOM cooldown")
                            : new CancellationException("request canceled");
                    if (duringReadiness) device.readinessFailure = retryable;
                    else device.dispatchFailure = retryable;
                    try (GpuHeightScan scanner = scanner(device)) {
                        assertNull(scan(scanner, columns));
                        assertEquals(0, scanner.lastStreamingLanes);
                        assertNotNull(scan(scanner, columns));
                        assertEquals(GpuHeightScan.selectStreamingLanes(columns), scanner.lastStreamingLanes);
                    }
                }
            }
        }
    }

    @Test
    void canceledBeforeDispatchDoesNotQueueAnyKernel() throws Exception {
        Device device = new Device();
        try (GpuHeightScan scanner = scanner(device)) {
            assertNull(scanner.tryTopSolidHeightGrid(0, 0, 3, 5, 4, -64, 255, () -> true));
            assertEquals(List.of(), device.readiness);
            assertNotNull(scan(scanner, 15));
            assertEquals(32, scanner.lastStreamingLanes);
        }
    }

    @Test
    void lane32GeneratorKeepsPaddingInvocationsAtTheReductionBarrier() throws Exception {
        DensityGraph.Node root = root();
        String glsl = GlslGenerator.generateStreamingLaneScan(List.of(root), root, 32).glsl();
        org.junit.jupiter.api.Assertions.assertTrue(glsl.contains("gl_WorkGroupID.x * 2u + lid / 32u"));
        org.junit.jupiter.api.Assertions.assertTrue(glsl.contains("int startCell = (cells * lane) / 32;"));
        org.junit.jupiter.api.Assertions.assertTrue(glsl.contains("int endCell = (cells * (lane + 1)) / 32;"));
        org.junit.jupiter.api.Assertions.assertTrue(glsl.contains("laneHeights[lid] = result;"));
        org.junit.jupiter.api.Assertions.assertTrue(glsl.contains("barrier();\n  if (lane == 0"));
        org.junit.jupiter.api.Assertions.assertTrue(glsl.contains("j < 32; j++"));
    }

    private static int[] scan(GpuHeightScan scanner, int columns) {
        return scanner.tryTopSolidHeightGrid(-32, -48, columns, 1, 4, -7, 1, () -> false);
    }

    private static GpuHeightScan scanner(Device device) throws Exception {
        DensityGraph.Node root = root();
        List<DensityGraph.Node> roots = List.of(root);
        return new GpuHeightScan(device.proxy(), root, roots,
                GlslGenerator.generateStreamingScan(roots, root));
    }

    /** Avoid Minecraft's registry bootstrap: a hand-built constant interpolation is sufficient. */
    private static DensityGraph.Node root() {
        DensityGraph.Node value = new DensityGraph.Node();
        value.kind = DensityGraph.Kind.CONSTANT;
        value.numbers = new double[]{1.0};
        DensityGraph.Node interpolation = new DensityGraph.Node();
        interpolation.kind = DensityGraph.Kind.INTERPOLATED;
        interpolation.in.add(value);
        interpolation.cellXz = 4;
        interpolation.cellY = 8;
        return interpolation;
    }

    /** Only the scanner's device contract; successful output is an unambiguous no-hit column. */
    private static final class Device {
        final List<Integer> readiness = new ArrayList<>();
        final List<Integer> dispatched = new ArrayList<>();
        final Set<Integer> broken = new HashSet<>();
        boolean pending;
        RuntimeException readinessFailure;
        RuntimeException dispatchFailure;

        GpuCompute proxy() {
            return (GpuCompute) Proxy.newProxyInstance(GpuCompute.class.getClassLoader(),
                    new Class<?>[]{GpuCompute.class}, (proxy, method, args) -> {
                        switch (method.getName()) {
                            case "isAvailable", "supportsFloat64": return true;
                            case "deviceName": return "device-free test";
                            case "close", "buildInBackground": return null;
                            case "isReady": {
                                String[] shaders = (String[]) args[0];
                                assertEquals(1, shaders.length, "must not queue unused shader variants");
                                readiness.add(lanes(shaders[0]));
                                if (readinessFailure != null) {
                                    RuntimeException failure = readinessFailure;
                                    readinessFailure = null;
                                    throw failure;
                                }
                                return !pending;
                            }
                            case "dispatchStreaming", "dispatchStreamingLanes": {
                                int lanes = method.getName().equals("dispatchStreaming") ? 1 : (Integer) args[3];
                                assertEquals(lanes, lanes((String) args[0]));
                                dispatched.add(lanes);
                                if (dispatchFailure != null) {
                                    RuntimeException failure = dispatchFailure;
                                    dispatchFailure = null;
                                    throw failure;
                                }
                                if (broken.contains(lanes)) throw new IllegalArgumentException("broken lane " + lanes);
                                return new int[(Integer) args[2]];
                            }
                            default: throw new AssertionError("unexpected device call " + method.getName());
                        }
                    });
        }

        private static int lanes(String shader) {
            for (int lanes : new int[]{32, 8, 4}) {
                if (shader.contains("int lane = int(lid % " + lanes + "u);")) return lanes;
            }
            return 1;
        }
    }
}
