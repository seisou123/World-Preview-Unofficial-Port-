package caeruleusTait.world.preview.backend.analysis;

import com.google.gson.JsonElement;

import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/** Deterministic JSON object ordering; array order (pack/tag priority) is significant. */
final class CanonicalJsonFingerprint {
    private static final ThreadLocal<byte[]> DIGEST_BUFFER =
            ThreadLocal.withInitial(() -> new byte[16 * 1024]);

    private CanonicalJsonFingerprint() {}

    static String canonical(JsonElement value) {
        StringBuilder result = new StringBuilder();
        try {
            append(result, value);
        } catch (IOException impossible) {
            throw new AssertionError(impossible);
        }
        return result.toString();
    }

    private static void append(Appendable result, JsonElement value) throws IOException {
        if (value.isJsonObject()) {
            result.append('{');
            boolean first = true;
            for (var entry : value.getAsJsonObject().entrySet().stream()
                    .sorted(java.util.Map.Entry.comparingByKey()).toList()) {
                if (!first) result.append(',');
                first = false;
                // Let Gson escape property names rather than inventing a JSON string encoder.
                result.append(new com.google.gson.JsonPrimitive(entry.getKey()).toString()).append(':');
                append(result, entry.getValue());
            }
            result.append('}');
        } else if (value.isJsonArray()) {
            result.append('[');
            boolean first = true;
            for (JsonElement child : value.getAsJsonArray()) {
                if (!first) result.append(',');
                first = false;
                append(result, child);
            }
            result.append(']');
        } else {
            result.append(value.toString());
        }
    }

    static String digest(JsonElement value) {
        MessageDigest digest = sha256();
        try (var writer = new BufferedWriter(new OutputStreamWriter(
                new DigestOutputStream(OutputStream.nullOutputStream(), digest), StandardCharsets.UTF_8))) {
            append(writer, value);
        } catch (IOException impossible) {
            throw new IllegalStateException("Unable to digest canonical JSON", impossible);
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    static String digest(InputStream input) throws IOException {
        MessageDigest digest = sha256();
        byte[] buffer = DIGEST_BUFFER.get();
        int read;
        while ((read = input.read(buffer)) != -1) digest.update(buffer, 0, read);
        return HexFormat.of().formatHex(digest.digest());
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            // Never silently substitute a weaker, collision-prone cache identity.
            throw new IllegalStateException("SHA-256 is required for cache identity", e);
        }
    }
}
