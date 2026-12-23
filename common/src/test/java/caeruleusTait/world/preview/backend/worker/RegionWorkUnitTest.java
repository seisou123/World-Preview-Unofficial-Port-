package caeruleusTait.world.preview.backend.worker;

import caeruleusTait.world.preview.backend.analysis.AnalysisRequest;
import caeruleusTait.world.preview.backend.analysis.AnalysisSession;
import caeruleusTait.world.preview.backend.analysis.MetricAggregator;
import caeruleusTait.world.preview.backend.analysis.Region;
import caeruleusTait.world.preview.backend.storage.PreviewStorage;
import caeruleusTait.world.preview.testing.TestBootstrap;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class RegionWorkUnitTest {
    @BeforeEach
    void initializeWorldPreview() throws Exception {
        TestBootstrap.installWorldPreview();
    }

    @Test
    void incrementalCoordinatesMatchInclusiveGridWithoutDuplicatingEnd() throws Exception {
        for (int step : new int[]{1, 2, 3, 8, Integer.MAX_VALUE}) {
            AnalysisRequest request = request(Region.of(-7, -9, 8, 10), step, false);
            PreviewStorage storage = new PreviewStorage(0, 128);
            MetricAggregator metrics = new MetricAggregator(1000, step);
            List<String> sampled = new ArrayList<>();
            RegionWorkUnit work = new RegionWorkUnit(request, storage, metrics, (x, z, y) -> {
                sampled.add(x + "," + z);
                return new AnalysisSession.Sample((short) 7, (short) 64);
            });
            List<String> expected = new ArrayList<>();
            List<Integer> xs = RegionWorkUnit.coordinates(-7, 8, step);
            List<Integer> zs = RegionWorkUnit.coordinates(-9, 10, step);
            for (int row = 0; row < zs.size(); row++) {
                for (int x : xs) expected.add(x + "," + zs.get(row));
                work.run(row, () -> false);
            }
            assertEquals(expected, sampled, "step=" + step);
            assertEquals(expected.size(), metrics.presentSampleCount());
            assertEquals(zs.size(), storage.writeCounter());
        }
    }

    @Test
    void partialRowNotifiesReadersWhenCancellationStopsTheNextSample() throws Exception {
        AnalysisRequest request = request(Region.of(0, 0, 12, 0), 4, false);
        PreviewStorage storage = new PreviewStorage(0, 128);
        MetricAggregator metrics = new MetricAggregator(4, 4);
        AtomicBoolean cancelled = new AtomicBoolean();
        AtomicInteger calls = new AtomicInteger();
        RegionWorkUnit work = new RegionWorkUnit(request, storage, metrics, (x, z, y) -> {
            calls.incrementAndGet();
            cancelled.set(true);
            return new AnalysisSession.Sample((short) 7, (short) 64);
        });
        work.run(0, cancelled::get);
        assertEquals(1, calls.get());
        assertEquals(1, metrics.presentSampleCount());
        assertEquals(1, storage.writeCounter());
        assertEquals((short) 7, storage.getRawData4(0, 16, 0, PreviewStorage.FLAG_BIOME));
        assertEquals(Short.MIN_VALUE, storage.getRawData4(1, 16, 0, PreviewStorage.FLAG_BIOME));
    }

    @Test
    void staleRunCannotPublishASampleThatWasAlreadyInFlight() throws Exception {
        AnalysisRequest request = request(Region.of(0, 0, 0, 0), 1, false);
        PreviewStorage storage = new PreviewStorage(0, 128);
        MetricAggregator metrics = new MetricAggregator(1);
        AtomicBoolean current = new AtomicBoolean(true);
        RegionWorkUnit work = new RegionWorkUnit(request, storage, metrics, (x, z, y) -> {
            current.set(false);
            return new AnalysisSession.Sample((short) 7, (short) 64);
        }, current::get);
        work.run(0, () -> false);
        assertEquals(0, metrics.presentSampleCount());
        assertEquals(0, storage.writeCounter());
        assertEquals(Short.MIN_VALUE, storage.getRawData4(0, 16, 0, PreviewStorage.FLAG_BIOME));
    }

    @Test
    void noiseChannelsKeepTheirOrderAndDefensiveCopy() throws Exception {
        AnalysisRequest request = request(Region.of(0, 0, 0, 0), 1, true);
        PreviewStorage storage = new PreviewStorage(0, 128);
        MetricAggregator metrics = new MetricAggregator(1);
        short[] input = {1, 2, 3, 4, 5, 6};
        AnalysisSession.Sample sample = new AnalysisSession.Sample((short) 7, (short) 64, input);
        input[0] = 99;
        new RegionWorkUnit(request, storage, metrics, (x, z, y) -> sample).run(0, () -> false);
        long[] flags = {PreviewStorage.FLAG_NOISE_TEMPERATURE, PreviewStorage.FLAG_NOISE_HUMIDITY,
                PreviewStorage.FLAG_NOISE_CONTINENTALNESS, PreviewStorage.FLAG_NOISE_EROSION,
                PreviewStorage.FLAG_NOISE_DEPTH, PreviewStorage.FLAG_NOISE_WEIRDNESS};
        for (int i = 0; i < flags.length; i++) {
            assertEquals((short) (i + 1), storage.getRawData4(0, 16, 0, flags[i]));
        }
        assertArrayEquals(new short[]{1, 2, 3, 4, 5, 6}, sample.noise());
    }

    @Test
    void publishedChannelsAdvanceSectionVersionsButMissingValuesDoNot() throws Exception {
        AnalysisRequest request = request(Region.of(0, 0, 4, 0), 4, true);
        PreviewStorage storage = new PreviewStorage(0, 128);
        MetricAggregator metrics = new MetricAggregator(2, 4);
        AnalysisSession.Sample sample = new AnalysisSession.Sample((short) 7, Short.MIN_VALUE,
                new short[]{1, Short.MIN_VALUE, 3, 4, 5, 6});
        var biomes = storage.section4(0, 16, 0, PreviewStorage.FLAG_BIOME);
        var heights = storage.section4(0, 0, 0, PreviewStorage.FLAG_HEIGHT);
        var temperature = storage.section4(0, 16, 0, PreviewStorage.FLAG_NOISE_TEMPERATURE);
        var humidity = storage.section4(0, 16, 0, PreviewStorage.FLAG_NOISE_HUMIDITY);
        long biomeVersion = biomes.writeVersion();
        long heightVersion = heights.writeVersion();
        long temperatureVersion = temperature.writeVersion();
        long humidityVersion = humidity.writeVersion();
        new RegionWorkUnit(request, storage, metrics, (x, z, y) -> sample).run(0, () -> false);
        assertEquals(biomeVersion + 2, biomes.writeVersion());
        assertEquals(temperatureVersion + 2, temperature.writeVersion());
        assertEquals(heightVersion, heights.writeVersion());
        assertEquals(humidityVersion, humidity.writeVersion());
        assertEquals(1, storage.writeCounter());
    }

    @Test
    void aLaterSamplerFailureStillNotifiesAboutThePublishedPrefix() throws Exception {
        AnalysisRequest request = request(Region.of(0, 0, 4, 0), 4, false);
        PreviewStorage storage = new PreviewStorage(0, 128);
        MetricAggregator metrics = new MetricAggregator(2, 4);
        IllegalStateException failure = new IllegalStateException("second sample failed");
        RegionWorkUnit work = new RegionWorkUnit(request, storage, metrics, (x, z, y) -> {
            if (x == 4) throw failure;
            return new AnalysisSession.Sample((short) 7, (short) 64);
        });
        assertSame(failure, assertThrows(IllegalStateException.class, () -> work.run(0, () -> false)));
        assertEquals(1, metrics.presentSampleCount());
        assertEquals(1, storage.writeCounter());
        assertEquals((short) 7, storage.getRawData4(0, 16, 0, PreviewStorage.FLAG_BIOME));
        assertEquals(Short.MIN_VALUE, storage.getRawData4(1, 16, 0, PreviewStorage.FLAG_BIOME));
    }

    private static AnalysisRequest request(Region region, int step, boolean noise) {
        return new AnalysisRequest(1L, "minecraft:overworld", region, 64, step, true, false, noise);
    }
}
