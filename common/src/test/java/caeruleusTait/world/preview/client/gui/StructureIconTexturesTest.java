package caeruleusTait.world.preview.client.gui;

import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;
import com.mojang.blaze3d.platform.NativeImage;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class StructureIconTexturesTest {
    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void imageIdentitySharesWithinOwnerButNotAcrossOwners() {
        List<Object> uploads = new ArrayList<>();
        List<Object> closes = new ArrayList<>();
        try (NativeImage image = new NativeImage(7, 11, true);
             var first = new StructureIconTextures<>((label, source) -> {
                 Object texture = new Object();
                 uploads.add(texture);
                 return texture;
             }, closes::add);
             var second = new StructureIconTextures<>((label, source) -> {
                 Object texture = new Object();
                 uploads.add(texture);
                 return texture;
             }, closes::add)) {
            var a = first.acquire("a", image, null);
            var b = first.acquire("b", image, null);
            var otherOwner = second.acquire("c", image, null);
            assertSame(a.texture(), b.texture());
            assertNotSame(a.texture(), otherOwner.texture());
            assertEquals(2, uploads.size());
            a.close();
            assertNull(a.texture(), "a retired entry must not expose a still-shared texture");
            assertNotNull(b.texture());
            assertTrue(closes.isEmpty());
            b.close();
            b.close();
            assertEquals(1, closes.size());
            assertEquals(7, image.getWidth(), "GPU retirement never owns the source pixels");
            image.setPixelRGBA(0, 0, 0xFF123456);
            assertEquals(0xFF123456, image.getPixelRGBA(0, 0));
        }
        assertEquals(2, closes.size());
    }

    @Test
    void distinctImagesWithIdenticalPixelsAreNotMerged() {
        AtomicInteger uploads = new AtomicInteger();
        AtomicInteger closes = new AtomicInteger();
        try (NativeImage a = new NativeImage(8, 8, true);
             NativeImage b = new NativeImage(8, 8, true);
             var owner = new StructureIconTextures<>((label, image) -> uploads.incrementAndGet(),
                     texture -> closes.incrementAndGet())) {
            assertNotEquals(owner.acquire("a", a, null).texture(), owner.acquire("b", b, null).texture());
            assertEquals(2, uploads.get());
        }
        assertEquals(2, closes.get());
    }

    @Test
    void onlyNonemptyItemsAvoidUploadAndEmptyItemsRetainFinderFallback() {
        AtomicInteger uploads = new AtomicInteger();
        AtomicInteger closes = new AtomicInteger();
        try (NativeImage image = new NativeImage(13, 5, true);
             var owner = new StructureIconTextures<>((label, source) -> uploads.incrementAndGet(),
                     texture -> closes.incrementAndGet())) {
            var item = owner.acquire("item", image, new ItemStack(Items.STONE));
            assertNull(item.texture());
            assertEquals(0, uploads.get());
            var air = owner.acquire("air fallback", image, new ItemStack(Items.AIR));
            var empty = owner.acquire("empty fallback", image, ItemStack.EMPTY);
            var noItem = owner.acquire("no item", image, null);
            assertNotNull(air.texture());
            assertSame(air.texture(), empty.texture());
            assertSame(air.texture(), noItem.texture());
            assertEquals(1, uploads.get());
            item.close();
            assertEquals(0, closes.get());
            air.close();
            empty.close();
            noItem.close();
            assertEquals(1, closes.get());
        }
        assertEquals(1, closes.get());
    }

    @Test
    void reloadInvalidatesOldLeasesAndUploadsFreshGeneration() {
        AtomicInteger uploads = new AtomicInteger();
        AtomicInteger closes = new AtomicInteger();
        try (NativeImage image = new NativeImage(8, 8, true)) {
            var oldOwner = new StructureIconTextures<>((label, source) -> uploads.incrementAndGet(),
                    texture -> closes.incrementAndGet());
            var old = oldOwner.acquire("old", image, null);
            oldOwner.acquire("duplicate", image, null);
            oldOwner.close();
            assertNull(old.texture());
            old.close();
            oldOwner.close();
            assertEquals(1, closes.get());
            try (var next = new StructureIconTextures<>((label, source) -> uploads.incrementAndGet(),
                    texture -> closes.incrementAndGet())) {
                assertEquals(2, next.acquire("reload", image, null).texture());
            }
            assertEquals(2, closes.get());
        }
    }

    @Test
    void failedUploadIsNotCachedAndOwnerCleansEveryEarlierUpload() {
        AtomicInteger attempts = new AtomicInteger();
        AtomicInteger closes = new AtomicInteger();
        try (NativeImage a = new NativeImage(8, 8, true);
             NativeImage b = new NativeImage(8, 8, true)) {
            var owner = new StructureIconTextures<>((label, source) -> {
                int n = attempts.incrementAndGet();
                if (n == 2) throw new IllegalStateException("upload failed");
                return n;
            }, texture -> closes.incrementAndGet());
            owner.acquire("a", a, null);
            assertThrows(IllegalStateException.class, () -> owner.acquire("b", b, null));
            assertEquals(3, owner.acquire("retry b", b, null).texture());
            owner.close();
            assertEquals(2, closes.get());
            assertThrows(IllegalStateException.class, () -> owner.acquire("closed", a, null));
        }
    }

    @Test
    void throwingCloserDoesNotLeakOtherUniqueTexturesOrDoubleCloseOnLeaseRetirement() {
        AtomicInteger uploads = new AtomicInteger();
        AtomicInteger closes = new AtomicInteger();
        try (NativeImage a = new NativeImage(8, 8, true);
             NativeImage b = new NativeImage(8, 8, true)) {
            var owner = new StructureIconTextures<>((label, source) -> uploads.incrementAndGet(), texture -> {
                closes.incrementAndGet();
                throw new IllegalStateException("close " + texture);
            });
            var first = owner.acquire("a", a, null);
            var second = owner.acquire("b", b, null);
            var error = assertThrows(IllegalStateException.class, owner::close);
            assertEquals(1, error.getSuppressed().length);
            assertEquals(2, closes.get());
            assertNull(first.texture());
            assertNull(second.texture());
            first.close();
            second.close();
            owner.close();
            assertEquals(2, closes.get());
        }
    }
}
