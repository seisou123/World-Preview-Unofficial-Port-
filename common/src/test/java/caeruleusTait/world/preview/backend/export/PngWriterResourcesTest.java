package caeruleusTait.world.preview.backend.export;

import org.junit.jupiter.api.Test;

import javax.imageio.ImageIO;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.util.concurrent.CancellationException;
import java.util.zip.Deflater;

import static org.junit.jupiter.api.Assertions.*;

class PngWriterResourcesTest {
    @Test
    void successfulFinishClosesTheRealCompressorAndSinkOnce() throws Exception {
        var sink = new Sink();
        var deflater = new TrackingDeflater();
        try (var png = new PngWriter.PngStream(sink, () -> false, () -> deflater)) {
            png.header(2, 1, 0, 1);
            png.writeFilteredRow(new byte[]{0, (byte) 255}, new byte[2], true);
            png.finish();
            assertEquals(0, deflater.ends);
            png.close(); // The implicit close must not release either resource twice.
        }
        assertReleased(sink, deflater);
        var image = ImageIO.read(new ByteArrayInputStream(sink.bytes.toByteArray()));
        assertEquals(0, image.getRaster().getSample(0, 0, 0));
        assertEquals(255, image.getRaster().getSample(1, 0, 0));
    }

    @Test
    void signatureFailureClosesAcquiredResourcesAndKeepsTheOriginalException() {
        var sink = new Sink();
        var deflater = new TrackingDeflater();
        var signatureFailure = new IOException("signature write");
        sink.writeFailure = signatureFailure;
        sink.closeFailure = new IOException("close sink");
        assertSame(signatureFailure, assertThrows(IOException.class,
                () -> new PngWriter.PngStream(sink, () -> false, () -> deflater)));
        assertArrayEquals(new Throwable[]{sink.closeFailure}, signatureFailure.getSuppressed());
        assertReleased(sink, deflater);
    }

    @Test
    void compressorCreationFailureStillClosesTheOwnedSink() {
        var sink = new Sink();
        var creationFailure = new IllegalStateException("create compressor");
        assertSame(creationFailure, assertThrows(IllegalStateException.class,
                () -> new PngWriter.PngStream(sink, () -> false, () -> { throw creationFailure; })));
        assertEquals(1, sink.closes);
        assertEquals(0, sink.bytes.size());
    }

    @Test
    void failedFinishReleasesTheCompressorWithoutWritingAgain() {
        var sink = new Sink();
        var deflater = new TrackingDeflater();
        var finishFailure = new IOException("finish output");
        sink.flushFailure = finishFailure;
        sink.closeFailure = new IOException("close sink");
        assertSame(finishFailure, assertThrows(IOException.class, () -> {
            try (var png = new PngWriter.PngStream(sink, () -> false, () -> deflater)) {
                png.header(4, 1, 0, 1);
                png.writeFilteredRow(new byte[]{1, 2, 3, 4}, new byte[4], true);
                png.finish();
            }
        }));
        assertArrayEquals(new Throwable[]{sink.closeFailure}, finishFailure.getSuppressed());
        assertEquals(1, sink.flushes);
        assertEquals(sink.bytesAtFlush, sink.bytes.size(), "close must not try to finish again");
        assertReleased(sink, deflater);
    }

    @Test
    void cancelledEncodeDoesNotCompleteThePngOnClose() {
        var sink = new Sink();
        var deflater = new TrackingDeflater();
        int[] bytesBeforeClose = {-1};
        assertThrows(CancellationException.class, () -> {
            try (var png = new PngWriter.PngStream(sink, () -> true, () -> deflater)) {
                png.header(1, 64, 0, 1);
                byte[] row = {0};
                for (int i = 0; i < 63; i++) png.writeFilteredRow(row, row, true);
                bytesBeforeClose[0] = sink.bytes.size();
                png.writeFilteredRow(row, row, true);
                fail("must cancel on the 64th row");
            }
        });
        assertEquals(bytesBeforeClose[0], sink.bytes.size());
        assertEquals(0, sink.flushes);
        assertReleased(sink, deflater);
    }

    private static void assertReleased(Sink sink, TrackingDeflater deflater) {
        assertEquals(1, deflater.ends);
        // Older JDKs signal an ended compressor with NullPointerException instead.
        var closed = assertThrows(RuntimeException.class, deflater::getBytesWritten);
        assertTrue(closed instanceof IllegalStateException || closed instanceof NullPointerException, closed::toString);
        assertEquals(1, sink.closes);
    }

    private static final class TrackingDeflater extends Deflater {
        int ends;

        TrackingDeflater() { super(BEST_SPEED); }

        @Override public void end() {
            ends++;
            super.end();
        }
    }

    private static final class Sink extends OutputStream {
        final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        IOException writeFailure, flushFailure, closeFailure;
        int closes, flushes, bytesAtFlush;

        @Override public void write(int value) throws IOException {
            if (writeFailure != null) throw writeFailure;
            bytes.write(value);
        }

        @Override public void flush() throws IOException {
            flushes++;
            bytesAtFlush = bytes.size();
            if (flushFailure != null) throw flushFailure;
        }

        @Override public void close() throws IOException {
            closes++;
            if (closeFailure != null) throw closeFailure;
        }
    }
}
