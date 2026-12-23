package caeruleusTait.world.preview.backend.runtime;

import java.util.Objects;

/** Content identity of source user packs, not the private staging directory. */
public record UserPackRevision(String canonicalSourceRoot, String contentDigest) {
    public UserPackRevision {
        Objects.requireNonNull(canonicalSourceRoot);
        Objects.requireNonNull(contentDigest);
    }
}
