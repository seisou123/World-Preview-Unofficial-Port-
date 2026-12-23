package caeruleusTait.world.preview.compat.temperaturebands;

import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.InvokeDynamicInsnNode;
import org.objectweb.asm.tree.LdcInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.TypeInsnNode;
import org.objectweb.asm.tree.VarInsnNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class TemperatureBandsCompatibilityTest {
    private static final String MANAGER = "caeruleusTait/world/preview/backend/WorkManager";
    private static final String MIXIN = "caeruleusTait/world/preview/compat/temperaturebands/mixin/TemperatureBandsWorkManagerMixin";
    private static final String BRIDGE = "worldPreview$temperatureBands$log";
    private static final String QUEUE_DESC = "(Lnet/minecraft/core/BlockPos;Lnet/minecraft/core/BlockPos;L" + MANAGER + "$QueuePass;)V";
    private static final String LEGACY_DESC = "(Lnet/minecraft/core/BlockPos;Lnet/minecraft/core/BlockPos;J)V";
    private static final String INFO_DESC = "(Ljava/lang/String;[Ljava/lang/Object;)V";
    private static final String BRIDGE_DESC = "(Lorg/slf4j/Logger;Ljava/lang/String;[Ljava/lang/Object;)V";
    private static final String LOG_SCOPE = "caeruleusTait/world/preview/compat/temperaturebands/TemperatureBandsQueueLog";

    @Test
    void onlyTheExactVersionAndMixinAreEnabled() {
        for (String version : new String[]{null, "3.0.1", "3.0.2", "3.0.3", "3.0.2+fabric", "3.0.2-beta"}) {
            var plugin = new TemperatureBandsCompatibilityPlugin() {
                @Override protected String installedVersion() { return version; }
            };
            assertEquals("3.0.2".equals(version),
                    plugin.shouldApplyMixin(MANAGER.replace('/', '.'), MIXIN.replace('/', '.')), String.valueOf(version));
            assertFalse(plugin.shouldApplyMixin(MANAGER.replace('/', '.'), "other.Mixin"));
            assertFalse(plugin.shouldApplyMixin("other.Target", MIXIN.replace('/', '.')));
        }
    }

    @Test
    void onlyTheActualQueueLogIsRoutedThroughTheBridge() throws IOException {
        ClassNode target = readClass(MANAGER);
        MethodNode queue = method(target, "queueRangeReal", QUEUE_DESC);
        MethodInsnNode original = onlyInfoCall(queue);
        int callIndex = queue.instructions.indexOf(original);
        var before = queue.instructions.toArray();
        int stackBefore = queue.maxStack;
        int loggerIndex = queue.instructions.indexOf(Arrays.stream(before)
                .filter(insn -> insn instanceof FieldInsnNode field && "LOGGER".equals(field.name))
                .findFirst().orElseThrow());
        assertTrue(loggerIndex < callIndex);

        TemperatureBandsCompatibilityPlugin.wireQueueLog(target, LEGACY_DESC);

        var after = queue.instructions.toArray();
        assertEquals(before.length + 1, after.length);
        for (int i = 0; i < loggerIndex; ++i) assertSame(before[i], after[i]);
        for (int i = loggerIndex; i < before.length; ++i) {
            if (i != callIndex) assertSame(before[i], after[i + 1]);
        }
        var receiver = assertInstanceOf(VarInsnNode.class, after[loggerIndex]);
        assertEquals(Opcodes.ALOAD, receiver.getOpcode());
        assertEquals(0, receiver.var);
        assertEquals(stackBefore + 1, queue.maxStack);
        var bridge = assertInstanceOf(MethodInsnNode.class, after[callIndex + 1]);
        assertEquals(Opcodes.INVOKESPECIAL, bridge.getOpcode());
        assertEquals(MANAGER, bridge.owner);
        assertEquals(BRIDGE, bridge.name);
        assertEquals(BRIDGE_DESC, bridge.desc);
        assertTrue(target.methods.stream().noneMatch(m -> LEGACY_DESC.equals(m.desc)));
    }

    @Test
    void refusesAnAmbiguousLogBeforeChangingTheTarget() throws IOException {
        ClassNode target = readClass(MANAGER);
        MethodNode queue = method(target, "queueRangeReal", QUEUE_DESC);
        var log = onlyInfoCall(queue);
        var message = Arrays.stream(queue.instructions.toArray()).filter(LdcInsnNode.class::isInstance)
                .map(LdcInsnNode.class::cast).filter(insn -> insn.cst instanceof String s && s.startsWith("Queued {} chunks"))
                .findFirst().orElseThrow();
        queue.instructions.insertBefore(log, new LdcInsnNode(message.cst));
        var before = queue.instructions.toArray();

        assertThrows(IllegalStateException.class, () -> TemperatureBandsCompatibilityPlugin.wireQueueLog(target, LEGACY_DESC));
        assertArrayEquals(before, queue.instructions.toArray());
    }

    @Test
    void bridgeCallsLegacyMethodWithoutCapturingTheMixinType() throws IOException {
        ClassNode mixin = readClass(MIXIN);
        MethodNode bridge = method(mixin, BRIDGE, BRIDGE_DESC);
        assertEquals(Opcodes.ACC_PRIVATE, bridge.access & (Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC));
        var calls = Arrays.stream(bridge.instructions.toArray()).filter(MethodInsnNode.class::isInstance)
                .map(MethodInsnNode.class::cast).toList();
        var legacy = calls.stream().filter(call -> MIXIN.equals(call.owner) && "queueRangeReal".equals(call.name)
                && LEGACY_DESC.equals(call.desc)).findFirst().orElseThrow();
        assertNotEquals(Opcodes.INVOKESTATIC, legacy.getOpcode());
        for (var insn : bridge.instructions) {
            assertFalse(insn instanceof InvokeDynamicInsnNode, "a captured mixin can leak into bootstrap descriptors");
            if (insn instanceof TypeInsnNode type) assertNotEquals(MIXIN, type.desc);
        }
        int callIndex = bridge.instructions.indexOf(legacy);
        var cleanup = bridge.tryCatchBlocks.stream().filter(block -> block.type == null
                && bridge.instructions.indexOf(block.start) <= callIndex
                && callIndex < bridge.instructions.indexOf(block.end)).findFirst().orElseThrow();
        assertTrue(calls.stream().anyMatch(call -> LOG_SCOPE.equals(call.owner) && "restore".equals(call.name)
                && bridge.instructions.indexOf(call) > bridge.instructions.indexOf(cleanup.handler)));
    }

    @Test
    void legacyCallSitePreservesTheLocalsRequiredByTemperatureBands() throws IOException {
        ClassNode mixin = readClass(MIXIN);
        MethodNode legacy = method(mixin, "queueRangeReal", LEGACY_DESC);
        int callIndex = legacy.instructions.indexOf(onlyInfoCall(legacy));
        for (String name : List.of("units", "retainedBatches")) {
            assertTrue(legacy.localVariables.stream().anyMatch(local -> name.equals(local.name) && "I".equals(local.desc)
                    && legacy.instructions.indexOf(local.start) < callIndex
                    && legacy.instructions.indexOf(local.end) > callIndex), name);
        }
    }

    @Test
    void retainsOriginalLogAndRestoresNestedScope() {
        Logger logger = LoggerFactory.getLogger(getClass());
        String message = "Queued {} batches";
        Object[] arguments = {33, 4, 7, 35L, "{early abort}"};
        var outer = new TemperatureBandsQueueLog(logger, message, arguments);
        var inner = new TemperatureBandsQueueLog(logger, "nested", new Object[]{5, 1, 2, 8L, ""});
        assertNull(TemperatureBandsQueueLog.current());

        var previous = outer.push();
        try {
            assertNull(previous);
            var log = TemperatureBandsQueueLog.current();
            assertSame(logger, log.logger());
            assertSame(message, log.message());
            assertSame(arguments, log.arguments());
            assertEquals(33, log.units());
            assertEquals(7, log.retainedBatches());
            var suspended = inner.push();
            try {
                assertSame(outer, suspended);
                assertSame(inner, TemperatureBandsQueueLog.current());
            } finally {
                TemperatureBandsQueueLog.restore(suspended);
            }
            assertSame(outer, TemperatureBandsQueueLog.current());
        } finally {
            TemperatureBandsQueueLog.restore(previous);
        }
        assertNull(TemperatureBandsQueueLog.current());
    }

    private static ClassNode readClass(String name) throws IOException {
        try (var in = TemperatureBandsCompatibilityTest.class.getResourceAsStream('/' + name + ".class")) {
            assertNotNull(in, name);
            var node = new ClassNode();
            new ClassReader(in).accept(node, 0);
            return node;
        }
    }

    private static MethodNode method(ClassNode node, String name, String descriptor) {
        return node.methods.stream().filter(m -> name.equals(m.name) && descriptor.equals(m.desc)).findFirst().orElseThrow();
    }

    private static MethodInsnNode onlyInfoCall(MethodNode method) {
        var calls = Arrays.stream(method.instructions.toArray()).filter(MethodInsnNode.class::isInstance)
                .map(MethodInsnNode.class::cast).filter(call -> call.getOpcode() == Opcodes.INVOKEINTERFACE
                        && "org/slf4j/Logger".equals(call.owner) && "info".equals(call.name) && INFO_DESC.equals(call.desc))
                .toList();
        assertEquals(1, calls.size());
        return calls.get(0);
    }
}
