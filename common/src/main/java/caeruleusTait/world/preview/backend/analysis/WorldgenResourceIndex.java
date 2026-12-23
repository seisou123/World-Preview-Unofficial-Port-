package caeruleusTait.world.preview.backend.analysis;

import caeruleusTait.world.preview.backend.runtime.PreviewPackRepository;
import net.minecraft.resources.Identifier;
import net.minecraft.server.packs.FilePackResources;
import net.minecraft.server.packs.FixedPathPackResources;
import net.minecraft.server.packs.OverlayedPackResources;
import net.minecraft.server.packs.PackResources;
import net.minecraft.server.packs.PackType;
import net.minecraft.server.packs.PathPackResources;
import net.minecraft.server.packs.resources.MultiPackResourceManager;
import net.minecraft.server.packs.resources.ResourceManager;

import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.Proxy;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.zip.ZipFile;

/**
 * Complete candidate IDs; the resource manager still decides filtering, overlays and priority.
 *
 * <p>Minecraft members are located by shape (field type, method signature, nesting) so the lookup
 * is identical under Mojang names on NeoForge, intermediary names on Fabric and SRG member names on
 * Forge. Only loader-owned classes and members are addressed by name: loaders do not remap their
 * own classes. Anything unrecognised raises {@link IOException}; the caller then keeps a
 * context-local, non-reusable identity rather than trusting a partial index.
 */
final class WorldgenResourceIndex {
    private WorldgenResourceIndex() {}

    /** Bundles one mod's resources behind NIO roots named by the loader, not Minecraft. */
    private static final String FABRIC_NIO_PACK = "net.fabricmc.fabric.impl.resource.pack.ModNioPackResources";
    /** NeoForge mod packs that expose arbitrary (union/nested) jar contents. */
    private static final String NEOFORGE_JAR_PACK = "net.neoforged.neoforge.resource.JarContentsPackResources";
    /** The hidden parent of NeoForge's mod packs; it carries metadata only. */
    private static final String NEOFORGE_EMPTY_PACK = "net.neoforged.neoforge.resource.EmptyPackResources";

    /** Explicit completeness contract for nonstandard pack implementations/adapters. */
    interface CompletePack extends PackResources {
        Set<Identifier> completeServerDataIds() throws IOException;
    }

    /** A transparent manager decorator must explicitly expose its authoritative delegate. */
    interface ManagerDelegate extends ResourceManager {
        ResourceManager indexedDelegate();
    }

    static void requireAuthoritativeManager(ResourceManager manager) throws IOException {
        Set<ResourceManager> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        while (true) {
            if (manager == null || !visited.add(manager)) throw new IOException("Invalid resource manager delegate chain");
            if (manager instanceof ManagerDelegate wrapper) {
                manager = wrapper.indexedDelegate();
            } else if (manager.getClass() == MultiPackResourceManager.class) {
                return;
            } else {
                throw new IOException("No complete resource index for manager " + manager.getClass().getName());
            }
        }
    }

    static Set<Identifier> ids(List<PackResources> packs) throws IOException {
        Set<Identifier> result = new TreeSet<>();
        for (PackResources pack : packs) add(pack, result);
        return result;
    }

    private static void add(PackResources pack, Set<Identifier> result) throws IOException {
        Class<?> type = pack.getClass();
        if (type == PreviewPackRepository.ResourceView.class) {
            // Index the same active delegate that serves this view's resource lookups.
            // The view checks snapshot lifetime; do not reopen or close the delegate.
            add(((PreviewPackRepository.ResourceView) pack).indexedDelegate(), result);
        } else if (pack instanceof CompletePack complete) {
            result.addAll(complete.completeServerDataIds());
        } else if (type == FixedPathPackResources.class) {
            addVanillaPack((FixedPathPackResources) pack, result);
        } else if (type == PathPackResources.class) {
            // Also the mod packs of NeoForge 21.x: they are built on this very class.
            walkPack((Path) uniqueField(pack, Path.class), result);
        } else if (type == FilePackResources.class) {
            addZipPack((FilePackResources) pack, result);
        } else if (type == OverlayedPackResources.class) {
            // The stack holds the primary pack and every overlay in lookup order.
            for (Object child : list(uniqueField(pack, List.class))) {
                if (!(child instanceof PackResources resources)) throw new IOException("Invalid overlay pack");
                add(resources, result);
            }
        } else if (type.getName().equals(FABRIC_NIO_PACK)) {
            // Fabric serves the first base path that contains a file: candidates are the union.
            for (Object root : loaderField(pack, FABRIC_NIO_PACK, "basePaths", List.class)) {
                if (!(root instanceof Path path)) throw new IOException("Invalid Fabric pack root");
                walkPack(path, result);
            }
        } else if (type.getName().equals(NEOFORGE_JAR_PACK)) {
            addNeoForgeContents(pack, result);
        } else if (type.getName().equals(NEOFORGE_EMPTY_PACK)) {
            // It is the hidden parent of the mod packs and must never hide data of its own.
            if (!pack.getNamespaces(PackType.SERVER_DATA).isEmpty()) throw new IOException("Nonempty empty pack");
        } else {
            // An unknown implementation may reject empty roots or only list selected paths.
            // Never mistake a silently empty/partial list for a complete content revision.
            throw new IOException("No complete resource index for pack " + type.getName());
        }
    }

    private static void addVanillaPack(FixedPathPackResources pack, Set<Identifier> result) throws IOException {
        // Empty listResources paths are rejected by FileUtil.decomposePath. A legal,
        // nonexisting child probe obtains every namespace root without opening files.
        for (String namespace : pack.getNamespaces(PackType.SERVER_DATA)) {
            List<Path> probes = new ArrayList<>();
            pack.listRawPaths(PackType.SERVER_DATA, Identifier.fromNamespaceAndPath(namespace, "world_preview_identity_probe"), probes::add);
            for (Path probe : probes) walkNamespace(probe.getParent(), namespace, result);
        }
    }

    private static void addZipPack(FilePackResources pack, Set<Identifier> result) throws IOException {
        Object access = uniqueField(pack, sharedZipAccessType());
        String prefix = (String) uniqueField(pack, String.class);
        String data = prefix.isEmpty() ? "data/" : prefix + "/data/";
        // Borrow the exact handle used by getResource. Reopening its filesystem path
        // could index a replacement archive while the manager still reads the old one.
        // The pack owns this handle: never close it or its shared filesystem here.
        ZipFile zip = activeZip(access);
        var entries = zip.entries();
        while (entries.hasMoreElements()) {
            var entry = entries.nextElement();
            if (!entry.isDirectory() && entry.getName().startsWith(data)) {
                addRelative(entry.getName().substring(data.length()), result);
            }
        }
    }

    /**
     * Vanilla keeps the ZIP owner in a nested holder of the pack. Its name and visibility differ
     * per mapping and loader patch, so it is recognised as the nested type owning the ZIP opener.
     */
    private static Class<?> sharedZipAccessType() throws IOException {
        Class<?> match = null;
        for (var nested : FilePackResources.class.getDeclaredClasses()) {
            if (nested.isSynthetic() || zipOpener(nested) == null) continue;
            if (match != null) throw new IOException("Ambiguous shared pack ZIP access type");
            match = nested;
        }
        if (match == null) throw new IOException("Shared pack ZIP access type unavailable");
        return match;
    }

    private static ZipFile activeZip(Object access) throws IOException {
        if (access.getClass() != sharedZipAccessType()) {
            throw new IOException("Unknown shared pack ZIP access implementation");
        }
        return openZip(access, zipOpener(access.getClass()));
    }

    /** The sole instance method returning a ZipFile, whatever it is named; null when absent or ambiguous. */
    private static Method zipOpener(Class<?> owner) {
        Method opener = null;
        for (var method : owner.getDeclaredMethods()) {
            if (!Modifier.isStatic(method.getModifiers()) && !method.isSynthetic()
                    && method.getReturnType() == ZipFile.class && method.getParameterCount() == 0) {
                if (opener != null) return null;
                opener = method;
            }
        }
        return opener;
    }

    /** Borrow the pack's own lazy handle; the pack keeps ownership of it. */
    private static ZipFile openZip(Object access, Method opener) throws IOException {
        if (opener == null || !opener.trySetAccessible()) throw new IOException("Pack ZIP opener unavailable");
        try {
            Object value = opener.invoke(access);
            if (!(value instanceof ZipFile zip)) throw new IOException("Pack ZIP could not be opened");
            return zip;
        } catch (InvocationTargetException e) {
            throw new IOException("Pack ZIP access failed", e.getCause());
        } catch (ReflectiveOperationException | RuntimeException e) {
            throw new IOException("Pack ZIP API unavailable", e);
        }
    }

    private static void addNeoForgeContents(PackResources pack, Set<Identifier> result) throws IOException {
        Class<?> owner = pack.getClass();
        Field contentsField = null;
        for (var candidate : owner.getDeclaredFields()) {
            if (candidate.getType().getName().equals("net.neoforged.fml.jarcontents.JarContents")
                    && !Modifier.isStatic(candidate.getModifiers())) {
                if (contentsField != null) throw new IOException("Ambiguous NeoForge pack contents");
                contentsField = candidate;
            }
        }
        if (contentsField == null) throw new IOException("Missing NeoForge pack contents");
        Object contents = field(pack, owner, contentsField.getName());
        String prefix = (String) uniqueField(pack, String.class);
        String data = prefix.isEmpty() ? "data/" : prefix + "/data/";
        try {
            ClassLoader loader = owner.getClassLoader();
            Class<?> api = Class.forName("net.neoforged.fml.jarcontents.JarContents", false, loader);
            Class<?> visitor = Class.forName("net.neoforged.fml.jarcontents.JarResourceVisitor", false, loader);
            Object callback = Proxy.newProxyInstance(loader, new Class<?>[] {visitor}, (proxy, method, args) -> {
                if (method.getName().equals("visit")) {
                    String path = (String) args[0];
                    if (!path.startsWith(data)) throw new IOException("Invalid JarContents resource prefix");
                    addRelative(path.substring(data.length()), result);
                    return null;
                }
                if (method.getName().equals("toString")) return "Worldgen resource ID visitor";
                if (method.getName().equals("hashCode")) return System.identityHashCode(proxy);
                if (method.getName().equals("equals")) return proxy == args[0];
                throw new IOException("Unsupported JarContents visitor method " + method);
            });
            api.getMethod("visitContent", String.class, visitor).invoke(contents, data, callback);
        } catch (InvocationTargetException e) {
            throw new IOException("NeoForge content enumeration failed", e.getCause());
        } catch (ReflectiveOperationException e) {
            throw new IOException("NeoForge content enumeration API unavailable", e);
        }
    }

    private static void walkPack(Path root, Set<Identifier> result) throws IOException {
        Path data = root.resolve("data");
        if (Files.notExists(data, LinkOption.NOFOLLOW_LINKS)) return;
        requireDirectory(data);
        walkNamespaces(data, result);
    }

    /** Every regular file below each namespace directory is a candidate of this pack. */
    private static void walkNamespaces(Path data, Set<Identifier> result) throws IOException {
        try (var namespaces = Files.list(data)) {
            for (Path namespace : namespaces.toList()) {
                var attrs = Files.readAttributes(namespace, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                if (attrs.isSymbolicLink()) throw new IOException("Symbolic pack namespace cannot be indexed safely");
                String name = namespace.getFileName().toString();
                if (attrs.isDirectory() && Identifier.isValidNamespace(name)) {
                    walkNamespace(namespace, name, result);
                }
            }
        }
    }

    private static void walkNamespace(Path root, String namespace, Set<Identifier> result) throws IOException {
        if (Files.notExists(root, LinkOption.NOFOLLOW_LINKS)) return;
        requireDirectory(root);
        Files.walkFileTree(root, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult preVisitDirectory(Path directory, BasicFileAttributes attrs) throws IOException {
                if (attrs.isSymbolicLink()) throw new IOException("Symbolic pack entries cannot be indexed safely");
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path path, BasicFileAttributes attrs) throws IOException {
                if (attrs.isSymbolicLink()) throw new IOException("Symbolic pack entries cannot be indexed safely");
                if (attrs.isRegularFile()) {
                    addRelative(namespace + "/" + root.relativize(path).toString().replace('\\', '/'), result);
                }
                return FileVisitResult.CONTINUE;
            }
        });
    }

    private static void requireDirectory(Path path) throws IOException {
        var attrs = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (!attrs.isDirectory() || attrs.isSymbolicLink()) throw new IOException("Invalid pack directory " + path);
    }

    private static void addRelative(String path, Set<Identifier> result) throws IOException {
        int slash = path.indexOf('/');
        if (slash <= 0) return; // Not beneath a valid namespace directory.
        String name = path.substring(slash + 1);
        Identifier id = Identifier.tryBuild(path.substring(0, slash), name);
        if (id == null) return; // Not addressable through the official resource identifier API.
        // The identifier validates characters, not path segments. ZIP resources can still expose
        // these literal names; silently skipping them would claim an incomplete revision.
        if (java.util.Arrays.stream(name.split("/", -1))
                .anyMatch(part -> part.isEmpty() || part.equals(".") || part.equals(".."))) {
            throw new IOException("Ambiguous server-data resource path: " + path);
        }
        result.add(id);
    }

    private static List<?> list(Object value) throws IOException {
        if (value instanceof List<?> list) return list;
        throw new IOException("Invalid pack root list");
    }

    private static boolean isA(Class<?> type, String superName) {
        for (Class<?> owner = type; owner != null; owner = owner.getSuperclass()) {
            if (owner.getName().equals(superName)) return true;
        }
        return false;
    }

    private static Class<?> loaderClass(Class<?> type, String superName) throws IOException {
        for (Class<?> owner = type; owner != null; owner = owner.getSuperclass()) {
            if (owner.getName().equals(superName)) return owner;
        }
        throw new IOException("Not a " + superName);
    }

    /** A loader-owned field keeps its name: loaders never remap their own classes. */
    private static List<?> loaderField(Object target, String ownerName, String name, Class<?> type) throws IOException {
        Class<?> owner = loaderClass(target.getClass(), ownerName);
        try {
            Field field = owner.getDeclaredField(name);
            if (field.getType() == type) return list(field(target, owner, name));
        } catch (NoSuchFieldException changed) {
            // A newer loader may rename it; the shape-based lookup below is the fallback.
        }
        return list(uniqueField(target, owner, type));
    }

    private static Object uniqueField(Object target, Class<?> type) throws IOException {
        return uniqueField(target, target.getClass(), type);
    }

    /**
     * The single instance field of exactly this type. Used for Minecraft members whose names
     * differ per mapping; a missing or ambiguous slot is a safe miss, never a guess.
     */
    private static Object uniqueField(Object target, Class<?> owner, Class<?> type) throws IOException {
        Field match = null;
        for (var candidate : owner.getDeclaredFields()) {
            if (candidate.getType() == type && !Modifier.isStatic(candidate.getModifiers()) && !candidate.isSynthetic()) {
                if (match != null) throw new IOException("Ambiguous " + type.getName() + " field in " + owner.getName());
                match = candidate;
            }
        }
        if (match == null) throw new IOException("Missing " + type.getName() + " field in " + owner.getName());
        return field(target, owner, match.getName());
    }

    private static Object field(Object target, Class<?> owner, String name) throws IOException {
        try {
            var field = owner.getDeclaredField(name);
            if (!field.trySetAccessible()) throw new IOException("Pack index field is inaccessible: " + owner.getName() + "." + name);
            return field.get(target);
        } catch (ReflectiveOperationException | RuntimeException e) {
            // No Unsafe, module-opening, or permissive fallback: the context takes a safe miss.
            throw new IOException("Pack index API unavailable: " + owner.getName() + "." + name, e);
        }
    }
}
