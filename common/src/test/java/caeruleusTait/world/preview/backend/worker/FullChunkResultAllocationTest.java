package caeruleusTait.world.preview.backend.worker;

import caeruleusTait.world.preview.backend.WorkManager;
import caeruleusTait.world.preview.backend.sampler.ChunkSampler;
import caeruleusTait.world.preview.backend.sampler.FullQuartSampler;
import caeruleusTait.world.preview.backend.sampler.QuarterQuartSampler;
import caeruleusTait.world.preview.backend.sampler.RefineFullSampler;
import caeruleusTait.world.preview.backend.sampler.RefineQuarterSampler;
import caeruleusTait.world.preview.backend.sampler.SingleQuartSampler;
import caeruleusTait.world.preview.backend.storage.PreviewStorage;
import caeruleusTait.world.preview.testing.TestBootstrap;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.QuartPos;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.biome.Biome;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.lang.management.ManagementFactory;
import java.lang.reflect.Field;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** Tests the inclusive output layout; the opt-in allocation case uses no world generation. */
class FullChunkResultAllocationTest {
    private static volatile Object sink;

    @BeforeAll
    static void bootstrap() throws Exception {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        TestBootstrap.installWorldPreview();
    }

    @Test
    void inclusiveLayersRetainAllChannelsAndSamplerExpansionOrder() throws Exception {
        for (boolean raw : new boolean[]{false, true}) {
            for (ChunkSampler sampler : List.of(new FullQuartSampler(), new QuarterQuartSampler(),
                    new SingleQuartSampler(), new RefineFullSampler(), new RefineQuarterSampler())) {
                for (int[] range : new int[][]{{-64, 320, 8}, {0, 0, 8}, {-7, 9, 3}}) {
                    StubSamples samples = allocate(StubSamples.class);
                    samples.raw = raw;
                    ChunkPos chunk = new ChunkPos(-3, 5);
                    PreviewStorage storage = new PreviewStorage(-64, 320);
                    WorkManager manager = new WorkManager(null, null) {
                        @Override public PreviewStorage previewStorage() { return storage; }
                    };
                    FullChunkWorkUnit unit = unit(manager, samples, sampler, chunk, range);
                    List<WorkResult> result = unit.work();
                    int levels = (range[1] - range[0]) / range[2] + 1;
                    int channels = raw ? 7 : 1;
                    assertEquals(levels * channels, result.size());
                    int layer = 0;
                    for (int y = range[0]; y <= range[1]; y += range[2], layer++) {
                        for (int channel = 0; channel < channels; channel++) {
                            WorkResult actual = result.get(layer * channels + channel);
                            BlockResultBuffer expected = new BlockResultBuffer(16);
                            WorkResult reference = new WorkResult(unit, QuartPos.fromBlock(y), actual.section(), expected, List.of());
                            for (BlockPos point : sampler.blocksForChunk(chunk, y)) {
                                short value = channel == 0 ? (short) 7 : (short) (channel * 11);
                                sampler.expandRaw(point, value, reference);
                            }
                            assertEquals(QuartPos.fromBlock(y), actual.quartY());
                            assertEquals(expected, actual.results(), sampler.getClass().getSimpleName());
                            assertTrue(actual.structures().isEmpty());
                        }
                    }
                    assertEquals(levels * sampler.blocksForChunk(chunk, range[0]).size(), samples.calls);
                    assertFalse(unit.wasInterrupted());
                }
            }
        }
    }

    @Test
    void benchmarkFullColumnResultAllocationAgainstOldPublicApi() throws Exception {
        Assumptions.assumeTrue(Boolean.getBoolean("worldpreview.fullResultBench"), "explicit allocation-only A/B benchmark");
        var bean = ManagementFactory.getPlatformMXBean(com.sun.management.ThreadMXBean.class);
        assertTrue(bean.isThreadAllocatedMemorySupported());
        bean.setThreadAllocatedMemoryEnabled(true);
        long thread = Thread.currentThread().threadId();
        for (boolean raw : new boolean[]{false, true}) {
            StubSamples samples = allocate(StubSamples.class);
            samples.raw = raw;
            PreviewStorage storage = new PreviewStorage(-64, 320);
            WorkManager manager = new WorkManager(null, null) {
                @Override public PreviewStorage previewStorage() { return storage; }
            };
            FullChunkWorkUnit unit = unit(manager, samples, new FullQuartSampler(), new ChunkPos(0, 0), new int[]{-64, 320, 8});
            int repeats = 101;
            long[] bytes = new long[repeats];
            long[] nanos = new long[repeats];
            for (int run = -30; run < repeats; run++) {
                long before = bean.getThreadAllocatedBytes(thread);
                long started = System.nanoTime();
                List<WorkResult> result = unit.work();
                long elapsed = System.nanoTime() - started;
                long allocated = bean.getThreadAllocatedBytes(thread) - before;
                sink = result;
                assertEquals(raw ? 343 : 49, result.size());
                if (run >= 0) {
                    bytes[run] = allocated;
                    nanos[run] = elapsed;
                }
            }
            Arrays.sort(bytes);
            Arrays.sort(nanos);
            System.out.printf("FULL-RESULT-AB raw=%s layers=49 results=%d minBytes=%d medianBytes=%d minMicros=%.3f medianMicros=%.3f scope=stub-sampling-production-results%n",
                    raw, raw ? 343 : 49, bytes[0], bytes[repeats / 2], nanos[0] / 1e3, nanos[repeats / 2] / 1e3);
        }
    }

    private static FullChunkWorkUnit unit(WorkManager manager, StubSamples samples, ChunkSampler sampler,
                                          ChunkPos chunk, int[] range) {
        return new FullChunkWorkUnit(manager, sampler, chunk, samples, null, range[0], range[1], range[2]) {
            @Override public short biomeIdFrom(Holder<Biome> ignored) { return 7; }
        };
    }

    private static <T> T allocate(Class<T> type) throws Exception {
        Class<?> unsafeClass = Class.forName("sun.misc.Unsafe");
        Field singleton = unsafeClass.getDeclaredField("theUnsafe");
        singleton.setAccessible(true);
        return type.cast(unsafeClass.getMethod("allocateInstance", Class.class).invoke(singleton.get(null), type));
    }

    private static final class StubSamples extends SampleUtils {
        private static final short[] NOISE = {11, 22, 33, 44, 55, 66};
        private static final BiomeResult RAW = new BiomeResult(null, NOISE);
        private static final BiomeResult NORMAL = new BiomeResult(null, null);
        boolean raw;
        int calls;
        private StubSamples() throws java.io.IOException { super(null, null, null, null, null, null, null); }
        @Override public boolean hasRawNoiseInfo() { return raw; }
        @Override public BiomeResult doSample(BlockPos point) { calls++; return raw ? RAW : NORMAL; }
        @Override public BiomeResult[] doSampleAll(List<BlockPos> positions, java.util.function.BooleanSupplier cancelled) {
            return null; // Exercise scalar result assembly, independent of GPU policy and hardware.
        }
    }
}
