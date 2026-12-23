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
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.zip.ZipFile;

/** Complete candidate IDs; the resource manager still decides filtering, overlays and priority. */
final class WorldgenResourceIndex {
    private WorldgenResourceIndex() {}

    /** Explicit completeness contract for nonstandard pack implementations/adapters. */
    interface CompletePack extends PackResources {
        Set<Identifier> completeServerDataIds() throws IOException;
    }

    /** A transparent manager decorator must explicitly expose its authoritative delegate. */
    interface ManagerDelegate extends ResourceManager {
        ResourceManager indexedDelegate();
    }

    static void requireAuthoritativeManager(ResourceManager manager) throws IOException {
        Set<ResourceManager> visited = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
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
        if (pack.getClass() == PreviewPackRepository.ResourceView.class) {
            // Index the same active delegate that serves this view's resource lookups.
            // The view checks snapshot lifetime; do not reopen or close the delegate.
            add(((PreviewPackRepository.ResourceView) pack).indexedDelegate(), result);
        } else if (pack instanceof CompletePack complete) {
            result.addAll(complete.completeServerDataIds());
        } else if (pack.getClass() == FixedPathPackResources.class) {
            // Empty listResources paths are rejected by FileUtil.decomposePath. A legal,
            // nonexisting child probe obtains every namespace root without opening files.
            var fixed = (FixedPathPackResources) pack;
            for (String namespace : pack.getNamespaces(PackType.SERVER_DATA)) {
                List<Path> probes = new java.util.ArrayList<>();
                fixed.listRawPaths(PackType.SERVER_DATA,
                        Identifier.fromNamespaceAndPath(namespace, "world_preview_identity_probe"), probes::add);
                for (Path probe : probes) walkNamespace(probe.getParent(), namespace, result);
            }
        } else if (pack.getClass() == PathPackResources.class) {
            walkPack((Path) field(pack, PathPackResources.class, "root"), result);
        } else if (pack.getClass() == FilePackResources.class) {
            Object access = field(pack, FilePackResources.class, "zipFileAccess");
            String prefix = (String) field(pack, FilePackResources.class, "prefix");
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
        } else if (pack.getClass() == OverlayedPackResources.class) {
            for (Object child : list(field(pack, OverlayedPackResources.class, "packResourcesStack"))) {
                if (!(child instanceof PackResources resources)) throw new IOException("Invalid overlay pack");
                add(resources, result);
            }
        } else if (pack.getClass().getName().equals("net.fabricmc.fabric.impl.resource.pack.ModNioPackResources")) {
            for (Object root : list(field(pack, pack.getClass(), "basePaths"))) {
                if (!(root instanceof Path path)) throw new IOException("Invalid Fabric pack root");
                walkPack(path, result);
            }
        } else if (pack.getClass().getName().equals("net.neoforged.neoforge.resource.JarContentsPackResources")) {
            addNeoForgeContents(pack, result);
        } else if (pack.getClass().getName().equals("net.neoforged.neoforge.resource.EmptyPackResources")) {
            if (!pack.getNamespaces(PackType.SERVER_DATA).isEmpty()) throw new IOException("Nonempty empty pack");
        } else {
            // An unknown implementation may reject empty roots or only list selected paths.
            // Never mistake a silently empty/partial list for a complete content revision.
            throw new IOException("No complete resource index for pack " + pack.getClass().getName());
        }
    }

    private static ZipFile activeZip(Object access) throws IOException {
        if (!access.getClass().getName().equals("net.minecraft.server.packs.FilePackResources$SharedZipFileAccess")) {
            throw new IOException("Unknown shared pack ZIP access implementation");
        }
        try {
            var method = access.getClass().getDeclaredMethod("getOrCreateZipFile");
            if (!method.trySetAccessible()) throw new IOException("Shared pack ZIP access is inaccessible");
            Object value = method.invoke(access);
            if (!(value instanceof ZipFile zip)) throw new IOException("Shared pack ZIP could not be opened");
            return zip;
        } catch (InvocationTargetException e) {
            throw new IOException("Shared pack ZIP access failed", e.getCause());
        } catch (ReflectiveOperationException | RuntimeException e) {
            throw new IOException("Shared pack ZIP API unavailable", e);
        }
    }

    private static void addNeoForgeContents(PackResources pack, Set<Identifier> result) throws IOException {
        Object contents = field(pack, pack.getClass(), "contents");
        String prefix = (String) field(pack, pack.getClass(), "prefix");
        String data = prefix.isEmpty() ? "data/" : prefix + "/data/";
        try {
            ClassLoader loader = pack.getClass().getClassLoader();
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
        try (var namespaces = Files.list(data)) {
            for (Path namespace : namespaces.toList()) {
                var attrs = Files.readAttributes(namespace, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                if (attrs.isSymbolicLink()) throw new IOException("Symbolic pack namespace cannot be indexed safely");
                if (attrs.isDirectory() && Identifier.isValidNamespace(namespace.getFileName().toString())) {
                    walkNamespace(namespace, namespace.getFileName().toString(), result);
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
        // Identifier validates characters, not path segments. ZIP resources can still expose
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
