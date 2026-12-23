package caeruleusTait.world.preview.backend.runtime;

import net.minecraft.world.level.validation.ContentValidationException;
import net.minecraft.world.level.validation.DirectoryValidator;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;

/** One source-byte pass creates a private copy and its identity. No mtime memoization.
 * Links and unvalidated entries fail closed before their targets can be read.
 * A lease keeps the copy and registered private resources alive until all borrowers drain. */
public final class UserPackSnapshot implements AutoCloseable {
    private static final DirectoryValidator NO_LINKS = new DirectoryValidator(path -> false);
    private final Path directory;
    private final UserPackRevision revision;
    private final List<AutoCloseable> resources = new ArrayList<>();
    private int references = 1;
    private boolean ownerClosed;

    private UserPackSnapshot(Path directory, UserPackRevision revision) {
        this.directory = directory;
        this.revision = revision;
    }

    public static UserPackSnapshot capture(@Nullable Path source) throws IOException {
        Path copy = Files.createTempDirectory("world_preview_packs_");
        try {
            MessageDigest digest;
            try { digest = MessageDigest.getInstance("SHA-256"); }
            catch (NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
            Path canonicalRoot = null;
            if (source != null) {
                Path absoluteRoot = source.toAbsolutePath().normalize();
                List<Path> components = new ArrayList<>();
                for (Path parent = absoluteRoot; parent != null; parent = parent.getParent()) components.add(parent);
                for (Path component : components.reversed()) requireDirect(component);
                canonicalRoot = absoluteRoot.toRealPath();
            }
            String root = canonicalRoot == null ? "<none>" : canonicalRoot.toString();
            field(digest, "user-packs-v1");
            field(digest, root);
            if (canonicalRoot != null) {
                if (!requireDirect(canonicalRoot).isDirectory()) throw new IOException("Not a datapack directory: " + source);
                copyTree(canonicalRoot, canonicalRoot, copy, digest);
            }
            return new UserPackSnapshot(copy, new UserPackRevision(root, HexFormat.of().formatHex(digest.digest())));
        } catch (IOException | RuntimeException | Error failed) {
            try { deleteTree(copy); } catch (IOException cleanup) { failed.addSuppressed(cleanup); }
            throw failed;
        }
    }

    private static BasicFileAttributes requireDirect(Path path) throws IOException {
        var attributes = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        try { NO_LINKS.validateAndResolveLink(path, attributes); }
        catch (ContentValidationException e) { throw new IOException("Invalid preview datapack path: " + path, e); }
        if (!attributes.isDirectory() && !attributes.isRegularFile()) throw new IOException("Unsupported preview datapack path: " + path);
        return attributes;
    }

    private static void copyTree(Path root, Path path, Path target, MessageDigest digest) throws IOException {
        if (Thread.currentThread().isInterrupted()) throw new IOException("Interrupted while snapshotting user packs");
        var attributes = requireDirect(path);
        String relative = root.relativize(path).toString().replace(path.getFileSystem().getSeparator(), "/");
        field(digest, relative);
        if (attributes.isDirectory()) {
            field(digest, "directory");
            Files.createDirectories(target);
            List<Path> children;
            try (var entries = Files.list(path)) {
                children = entries.sorted(Comparator.comparing(p -> p.getFileName().toString())).toList();
            } catch (UncheckedIOException e) { throw e.getCause(); }
            for (Path child : children) copyTree(root, child, target.resolve(child.getFileName().toString()), digest);
        } else {
            field(digest, "file");
            // Fixed framing does not depend on read() chunk boundaries or mutable file attributes.
            MessageDigest contents;
            try { contents = MessageDigest.getInstance("SHA-256"); }
            catch (NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
            long count = 0;
            try (var input = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS); var output = Files.newOutputStream(target)) {
                byte[] buffer = new byte[65536];
                int length;
                while ((length = input.read(buffer)) != -1) {
                    if (Thread.currentThread().isInterrupted()) throw new IOException("Interrupted while snapshotting " + path);
                    output.write(buffer, 0, length);
                    contents.update(buffer, 0, length);
                    count += length;
                }
            }
            digest.update(ByteBuffer.allocate(Long.BYTES).putLong(count).array());
            digest.update(contents.digest());
        }
    }

    private static void field(MessageDigest digest, String text) {
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        digest.update(ByteBuffer.allocate(Integer.BYTES).putInt(bytes.length).array());
        digest.update(bytes);
    }

    public synchronized void requireOpen() throws IOException {
        if (references == 0) throw new IOException("User-pack snapshot is closed");
    }

    public UserPackRevision revision() { return revision; }
    public Path directory() { return directory; }

    public synchronized Lease retain() {
        if (references == 0) throw new IllegalStateException("User-pack snapshot already released");
        references++;
        return new Lease(this);
    }

    /** Only private resources may be registered; never register the game's manager/repository. */
    public synchronized void own(AutoCloseable resource) {
        if (references == 0) throw new IllegalStateException("User-pack snapshot already released");
        resources.add(resource);
    }

    @Override public void close() {
        synchronized (this) {
            if (ownerClosed) return;
            ownerClosed = true;
        }
        release();
    }

    private void release() {
        List<AutoCloseable> closing;
        synchronized (this) {
            if (--references != 0) return;
            closing = new ArrayList<>(resources);
            resources.clear();
        }
        RuntimeException failure = null;
        for (int i = closing.size() - 1; i >= 0; i--) {
            try { closing.get(i).close(); }
            catch (Exception e) {
                if (failure == null) failure = new IllegalStateException("Failed to close private datapack resource", e);
                else failure.addSuppressed(e);
            }
        }
        try { deleteTree(directory); }
        catch (IOException e) {
            if (failure == null) failure = new UncheckedIOException(e);
            else failure.addSuppressed(e);
        }
        if (failure != null) caeruleusTait.world.preview.WorldPreview.LOGGER.warn("Failed to release private datapack snapshot", failure);
    }

    static void deleteTree(Path root) throws IOException {
        if (!Files.exists(root)) return;
        try (var paths = Files.walk(root)) {
            for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(path);
        }
    }

    public static final class Lease implements AutoCloseable {
        private UserPackSnapshot owner;
        private Lease(UserPackSnapshot owner) { this.owner = owner; }
        @Override public void close() {
            UserPackSnapshot released;
            synchronized (this) { released = owner; owner = null; }
            if (released != null) released.release();
        }
    }
}
