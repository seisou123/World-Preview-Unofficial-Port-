package caeruleusTait.world.preview.backend.analysis;

import org.jetbrains.annotations.Nullable;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Objects;

/**
 * Immutable identity of the world generation configuration that preview data,
 * search hits, analysis results and cache files belong to.
 *
 * <p>Contexts may reuse results only when their identities match: the seed,
 * dimension, encoded generator/dimension configuration, loaded registry payloads,
 * ordered datapack content revision and compatibility configuration must agree.
 * An unreadable or unencodable context receives a non-reusable revision rather
 * than claiming to match other incomplete contexts.</p>
 *
 * <p>Consumers MUST compare identities (via {@link #shortKey()}) before
 * reusing or publishing any worldgen-derived result. When the identity does
 * not match, the result is stale and must be discarded instead of being
 * written into the new world — this prevents cross-seed contamination when
 * the player changes the seed, generator, datapacks or compat settings.</p>
 */
public record WorldIdentity(
        long seed,
        String dimension,
        String generatorClass,
        String dataPacks,
        String registryDigest,
        String compatProfile,
        String generationDigest) {

    public WorldIdentity {
        dimension = dimension == null ? "unknown" : dimension;
        generatorClass = generatorClass == null ? "unknown" : generatorClass;
        dataPacks = dataPacks == null ? "none" : dataPacks;
        registryDigest = registryDigest == null ? "none" : registryDigest;
        compatProfile = compatProfile == null ? "n/a" : compatProfile;
        generationDigest = generationDigest == null ? "legacy" : generationDigest;
    }

    /** Compatibility constructor for callers that already supply their own content revisions. */
    public WorldIdentity(long seed, String dimension, String generatorClass, String dataPacks,
                         String registryDigest, String compatProfile) {
        this(seed, dimension, generatorClass, dataPacks, registryDigest, compatProfile, "legacy");
    }

    /**
     * Canonical factory used by {@link WorldgenContext#identity()}. Kept
     * dependency-free (no Minecraft types) so it stays unit-testable.
     */
    public static WorldIdentity of(long seed, @Nullable String dimension, @Nullable String generatorClass,
                                   @Nullable String dataPacks, @Nullable String registryDigest,
                                   @Nullable String compatProfile) {
        return new WorldIdentity(seed, dimension, generatorClass, dataPacks, registryDigest, compatProfile);
    }

    public static WorldIdentity of(long seed, String dimension, String generatorClass, String dataPacks,
                                   String registryDigest, String compatProfile, String generationDigest) {
        return new WorldIdentity(seed, dimension, generatorClass, dataPacks, registryDigest, compatProfile,
                generationDigest);
    }

    /**
     * SHA-256 over every component. Stable across JVM runs; suitable as a
     * cache-file key component.
     */
    public String stableKey() {
        // Versioned, length-framed fields prevent delimiter-bearing pack IDs or compat
        // strings from aliasing a different partition of the same concatenated text.
        StringBuilder fields = new StringBuilder("worldgen-identity-v2;").append(seed).append(';');
        for (String field : new String[] {dimension, generatorClass, dataPacks, registryDigest,
                compatProfile, generationDigest}) {
            fields.append(field.length()).append(':').append(field);
        }
        String canonical = fields.toString();
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(canonical.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(hash.length * 2);
            for (byte b : hash) {
                sb.append(Character.forDigit((b >> 4) & 0xF, 16));
                sb.append(Character.forDigit(b & 0xF, 16));
            }
            return sb.toString();
        } catch (NoSuchAlgorithmException e) {
            // SHA-256 is mandatory on every supported JVM; never silently weaken the key.
            throw new IllegalStateException("SHA-256 is required for cache identity", e);
        }
    }

    /**
     * Short form of {@link #stableKey()} (first 12 hex chars). Used in cache
     * file names and result lineage markers where the full digest is noise.
     */
    public String shortKey() {
        return stableKey().substring(0, 12);
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof WorldIdentity that)) return false;
        return seed == that.seed
                && dimension.equals(that.dimension)
                && generatorClass.equals(that.generatorClass)
                && dataPacks.equals(that.dataPacks)
                && registryDigest.equals(that.registryDigest)
                && compatProfile.equals(that.compatProfile)
                && generationDigest.equals(that.generationDigest);
    }

    @Override
    public int hashCode() {
        return Objects.hash(seed, dimension, generatorClass, dataPacks, registryDigest, compatProfile,
                generationDigest);
    }
}
