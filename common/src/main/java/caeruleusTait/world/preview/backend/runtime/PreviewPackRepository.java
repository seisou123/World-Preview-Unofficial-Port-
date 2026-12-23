package caeruleusTait.world.preview.backend.runtime;

import net.minecraft.resources.Identifier;
import net.minecraft.server.packs.PackLocationInfo;
import net.minecraft.server.packs.PackResources;
import net.minecraft.server.packs.repository.PackSource;
import net.minecraft.server.packs.PackType;
import net.minecraft.server.packs.metadata.MetadataSectionType;
import net.minecraft.server.packs.repository.FolderRepositorySource;
import net.minecraft.server.packs.repository.Pack;
import net.minecraft.server.packs.repository.PackRepository;
import net.minecraft.server.packs.repository.RepositorySource;
import net.minecraft.server.packs.resources.IoSupplier;
import net.minecraft.world.level.validation.DirectoryValidator;
import net.minecraft.world.level.validation.PathAllowList;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;

/** Replaces only source file packs. Loader-provided builtin/mod Pack objects are
 * borrowed, never closed by a preview resource manager. Private file resources
 * belong to the snapshot, not the temporary WorldLoader manager. */
public final class PreviewPackRepository extends PackRepository {
    private final UserPackSnapshot snapshot;
    private final Set<Pack> privatePacks;

    private PreviewPackRepository(RepositorySource source, UserPackSnapshot snapshot, Set<Pack> privatePacks) {
        super(source);
        this.snapshot = snapshot;
        this.privatePacks = privatePacks;
    }

    public static PackRepository create(PreviewRuntimeInputs inputs, List<Pack> builtins) {
        return create(inputs.sourceDirectory(), builtins, inputs.snapshot());
    }

    static PreviewPackRepository create(Path directory, List<Pack> builtins, UserPackSnapshot snapshot) {
        var folder = new FolderRepositorySource(directory, PackType.SERVER_DATA,
                PackSource.WORLD, new DirectoryValidator(new PathAllowList(List.of())));
        Set<Pack> privatePacks = java.util.Collections.newSetFromMap(new IdentityHashMap<>());
        return new PreviewPackRepository(output -> {
            privatePacks.clear();
            builtins.forEach(output);
            folder.loadPacks(pack -> {
                privatePacks.add(pack);
                output.accept(pack);
            });
        }, snapshot, privatePacks);
    }

    /** Preserve native Pack metadata, ordering and NeoForge hidden children. */
    @Override public List<PackResources> openAllSelected() {
        List<PackResources> opened = new ArrayList<>();
        try {
            for (Pack pack : getSelectedPacks()) {
                boolean privatePack = privatePacks.contains(pack);
                try (var resources = pack.open()) {
                    resources.forEachOrdered(resource -> {
                        if (privatePack && snapshot == null) opened.add(resource);
                        else {
                            UserPackSnapshot owner = privatePack ? snapshot : null;
                            if (owner != null) owner.own(resource);
                            opened.add(new ResourceView(resource, owner));
                        }
                    });
                }
            }
            return List.copyOf(opened);
        } catch (RuntimeException | Error failed) {
            for (PackResources resource : opened) {
                try { resource.close(); }
                catch (RuntimeException cleanup) { failed.addSuppressed(cleanup); }
            }
            throw failed;
        }
    }

    public static List<Pack> builtinPacks(PackRepository repository) {
        return repository.getAvailablePacks().stream()
                .filter(pack -> !(pack.getPackSource() == PackSource.WORLD && pack.getId().startsWith("file/")))
                .toList();
    }

    public static final class ResourceView implements PackResources {
        private final PackResources resources;
        private final UserPackSnapshot owner;
        private volatile boolean closed;
        private ResourceView(PackResources resources, UserPackSnapshot owner) {
            this.resources = resources;
            this.owner = owner;
        }
        @Override public PackLocationInfo location() { return resources.location(); }
        @Override public IoSupplier<InputStream> getRootResource(String... names) { return resources.getRootResource(names); }
        @Override public <T> T getMetadataSection(MetadataSectionType<T> type) throws IOException {
            return resources.getMetadataSection(type);
        }
        /** Trusted identity-index adapter; expose the exact active handle, not a reopened path. */
        public PackResources indexedDelegate() throws IOException {
            if (closed) throw new IOException("Preview pack resource view is closed");
            if (owner != null) owner.requireOpen();
            return resources;
        }
        @Override public IoSupplier<InputStream> getResource(PackType type, Identifier id) { return resources.getResource(type, id); }
        @Override public void listResources(PackType type, String namespace, String prefix, ResourceOutput output) {
            resources.listResources(type, namespace, prefix, output);
        }
        @Override public Set<String> getNamespaces(PackType type) { return resources.getNamespaces(type); }
        @Override public String packId() { return resources.packId(); }
        @Override public java.util.Optional<net.minecraft.server.packs.repository.KnownPack> knownPackInfo() {
            return resources.knownPackInfo();
        }
        @Override public void close() { closed = true; }
    }
}
