package caeruleusTait.world.preview.compat.temperaturebands;

import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.LdcInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.VarInsnNode;
import org.spongepowered.asm.mixin.extensibility.IMixinConfigPlugin;
import org.spongepowered.asm.mixin.extensibility.IMixinInfo;

import java.util.List;
import java.util.Set;

/** Temporary compatibility for Temperature Bands 3.0.2's World Preview benchmark. */
public abstract class TemperatureBandsCompatibilityPlugin implements IMixinConfigPlugin {
    protected static final String MOD_ID = "temperaturebands";
    private static final String VERSION = "3.0.2";
    private static final String MANAGER = "caeruleusTait/world/preview/backend/WorkManager";
    private static final String MIXIN = "caeruleusTait.world.preview.compat.temperaturebands.mixin.TemperatureBandsWorkManagerMixin";
    private static final String QUEUE_METHOD = "queueRangeReal";
    private static final String QUEUE_MESSAGE = "Queued {} chunks for generation using {} new batches ({} in flight) [{} ms] {}";
    private static final String LOGGER = "org/slf4j/Logger";
    private static final String INFO_DESC = "(Ljava/lang/String;[Ljava/lang/Object;)V";
    private static final String BRIDGE = "worldPreview$temperatureBands$log";
    private static final String BRIDGE_DESC = "(L" + LOGGER + ";Ljava/lang/String;[Ljava/lang/Object;)V";

    protected abstract String installedVersion();

    @Override
    public boolean shouldApplyMixin(String targetClassName, String mixinClassName) {
        return MIXIN.equals(mixinClassName) && MANAGER.replace('/', '.').equals(targetClassName)
                && VERSION.equals(installedVersion());
    }

    @Override
    public void preApply(String targetClassName, ClassNode targetClass, String mixinClassName, IMixinInfo mixinInfo) {
        // Read our legacy signature in the current namespace (including Fabric intermediary).
        var legacy = mixinInfo.getClassNode(0).methods.stream()
                .filter(method -> QUEUE_METHOD.equals(method.name)).toList();
        if (legacy.size() != 1) throw incompatible("expected one legacy benchmark method");
        wireQueueLog(targetClass, legacy.get(0).desc);
    }

    static void wireQueueLog(ClassNode target, String legacyDesc) {
        if (!MANAGER.equals(target.name)) throw incompatible("unexpected target " + target.name);
        Type[] args = Type.getArgumentTypes(legacyDesc);
        if (args.length != 3 || args[0].getSort() != Type.OBJECT || !args[0].equals(args[1])
                || !Type.LONG_TYPE.equals(args[2]) || !Type.VOID_TYPE.equals(Type.getReturnType(legacyDesc))) {
            throw incompatible("unexpected legacy descriptor " + legacyDesc);
        }
        String queueDesc = Type.getMethodDescriptor(Type.VOID_TYPE, args[0], args[1], Type.getObjectType(MANAGER + "$QueuePass"));
        var methods = target.methods.stream().filter(method -> QUEUE_METHOD.equals(method.name)).toList();
        if (methods.stream().anyMatch(method -> legacyDesc.equals(method.desc))) {
            throw incompatible("legacy signature already present in WorkManager");
        }
        var queueMethods = methods.stream().filter(method -> queueDesc.equals(method.desc)).toList();
        if (queueMethods.size() != 1) throw incompatible("expected one QueuePass method in WorkManager");
        MethodNode queue = queueMethods.get(0);
        MethodInsnNode log = null;
        LdcInsnNode message = null;
        for (var insn : queue.instructions) {
            if (insn instanceof LdcInsnNode ldc && QUEUE_MESSAGE.equals(ldc.cst)) {
                if (message != null) throw incompatible("ambiguous queue statistics message");
                message = ldc;
            }
            if (insn instanceof MethodInsnNode call && call.getOpcode() == Opcodes.INVOKEINTERFACE
                    && LOGGER.equals(call.owner) && "info".equals(call.name) && INFO_DESC.equals(call.desc)) {
                if (log != null || message == null) throw incompatible("ambiguous queue statistics call");
                log = call;
            }
        }
        if (message == null || log == null) throw incompatible("queue statistics call not found");
        var next = log.getNext();
        while (next != null && next.getOpcode() < 0) next = next.getNext();
        if (next == null || next.getOpcode() != Opcodes.RETURN) throw incompatible("queue statistics call is not at the return");

        var previous = message.getPrevious();
        while (previous != null && previous.getOpcode() < 0) previous = previous.getPrevious();
        if (!(previous instanceof FieldInsnNode logger) || logger.getOpcode() != Opcodes.GETSTATIC
                || !"caeruleusTait/world/preview/WorldPreview".equals(logger.owner)
                || !"LOGGER".equals(logger.name) || !("L" + LOGGER + ";").equals(logger.desc)) {
            throw incompatible("queue statistics logger not found");
        }
        // Put WorkManager.this below the original logger, message and argument array.
        queue.instructions.insertBefore(logger, new VarInsnNode(Opcodes.ALOAD, 0));
        queue.instructions.set(log, new MethodInsnNode(Opcodes.INVOKESPECIAL, MANAGER, BRIDGE, BRIDGE_DESC, false));
        ++queue.maxStack;
    }

    private static IllegalStateException incompatible(String detail) {
        return new IllegalStateException("Temperature Bands " + VERSION + " benchmark compatibility: " + detail);
    }

    @Override public void onLoad(String mixinPackage) {}
    @Override public String getRefMapperConfig() { return null; }
    @Override public void acceptTargets(Set<String> myTargets, Set<String> otherTargets) {}
    @Override public List<String> getMixins() { return null; }
    @Override public void postApply(String targetClassName, ClassNode targetClass, String mixinClassName, IMixinInfo mixinInfo) {}
}
