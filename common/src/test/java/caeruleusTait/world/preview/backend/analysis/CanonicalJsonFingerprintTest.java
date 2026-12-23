package caeruleusTait.world.preview.backend.analysis;

import com.google.gson.JsonParser;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.*;

class CanonicalJsonFingerprintTest {
    @Test
    void objectOrderIsCanonicalAtEveryDepth() throws Exception {
        var first = JsonParser.parseString("{\"z\":[{\"b\":2,\"a\":1}],\"a\":true}");
        var second = JsonParser.parseString("{\"a\":true,\"z\":[{\"a\":1,\"b\":2}]}");
        assertEquals("{\"a\":true,\"z\":[{\"a\":1,\"b\":2}]}", CanonicalJsonFingerprint.canonical(first));
        assertEquals(CanonicalJsonFingerprint.digest(first), CanonicalJsonFingerprint.digest(second));
        assertEquals(CanonicalJsonFingerprint.digest(new ByteArrayInputStream(
                        CanonicalJsonFingerprint.canonical(first).getBytes(StandardCharsets.UTF_8))),
                CanonicalJsonFingerprint.digest(first));
    }

    @Test
    void arraysRetainOrderAndMultiplicity() {
        assertNotEquals(digest("[1,2]"), digest("[2,1]"));
        assertNotEquals(digest("[1,2]"), digest("[1,2,2]"));
    }

    @Test
    void escapedPropertyNamesAndNullsRemainValidJson() {
        var value = JsonParser.parseString("{\"quote\\\"\\n\":null,\"\\\\key\":\"|:,\"}");
        assertEquals(value, JsonParser.parseString(CanonicalJsonFingerprint.canonical(value)));
        assertEquals(64, CanonicalJsonFingerprint.digest(value).length());
    }

    @Test
    void resourceDigestUsesBytesRatherThanMetadataOrFileIdentity() throws Exception {
        String first = CanonicalJsonFingerprint.digest(new ByteArrayInputStream("payload".getBytes(StandardCharsets.UTF_8)));
        String same = CanonicalJsonFingerprint.digest(new ByteArrayInputStream("payload".getBytes(StandardCharsets.UTF_8)));
        String changed = CanonicalJsonFingerprint.digest(new ByteArrayInputStream("payload2".getBytes(StandardCharsets.UTF_8)));
        assertEquals(first, same);
        assertNotEquals(first, changed);
    }

    private static String digest(String json) {
        return CanonicalJsonFingerprint.digest(JsonParser.parseString(json));
    }
}
