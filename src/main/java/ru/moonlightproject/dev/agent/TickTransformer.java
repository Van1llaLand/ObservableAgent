package ru.moonlightproject.dev.agent;

import java.lang.instrument.ClassFileTransformer;
import java.security.ProtectionDomain;
import java.util.Set;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.InsnList;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.LabelNode;
import org.objectweb.asm.tree.LdcInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.TryCatchBlockNode;
import org.objectweb.asm.tree.VarInsnNode;

final class TickTransformer implements ClassFileTransformer {
    private static final String LEVEL = "net/minecraft/server/level/ServerLevel";
    private static final String CACHE = "net/minecraft/server/level/ServerChunkCache";
    private static final String TICKER = "net/minecraft/world/level/chunk/LevelChunk$BoundTickingBlockEntity";
    private static final String ENTITY = "net/minecraft/world/entity/Entity";
    private static final String BLOCK_STATE_PREFIX = "net/minecraft/world/level/block/state/";
    private static final String FLUID_STATE = "net/minecraft/world/level/material/FluidState";
    private static final String HOOK = "ru/moonlightproject/dev/agent/TickHooks";
    private static final String BEGIN = "(Ljava/lang/String;Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;";
    private static final String END = "(Ljava/lang/Object;)V";
    private static final Set<String> ENTITY_METHODS = Set.of("tick", "inactiveTick", "rideTick");
    private static final Set<String> ENTITY_CALLERS = Set.of("tickNonPassenger", "tickPassenger", "exo$runEntityTick", "exo$runPassengerTick");
    private static final System.Logger LOGGER = System.getLogger(TickTransformer.class.getName());
    private volatile boolean entityHook;

    record Hook(String kind, int world, int target, int position) {
        private static final int SELF = -1;
        private static final int RECEIVER = -2;
        private static final int NONE = -3;
    }

    static boolean targets(String name) {
        return LEVEL.equals(name) || CACHE.equals(name) || TICKER.equals(name);
    }

    boolean hasEntityHook() {
        return entityHook;
    }

    @Override
    public byte[] transform(ClassLoader loader, String name, Class<?> existing, ProtectionDomain domain, byte[] bytes) {
        if (!targets(name)) return null;
        try {
            ClassReader reader = new ClassReader(bytes);
            ClassNode type = new ClassNode();
            reader.accept(type, ClassReader.SKIP_FRAMES);
            boolean changed = false;
            boolean foundEntity = false;
            for (MethodNode method : type.methods) {
                for (AbstractInsnNode instruction : method.instructions.toArray()) {
                    if (!(instruction instanceof MethodInsnNode call) || call.getOpcode() == Opcodes.INVOKESTATIC) continue;
                    Hook hook = identify(name, method.name, call);
                    if (hook == null) continue;
                    instrument(method, call, hook);
                    changed = true;
                    foundEntity |= hook.kind.equals("ENTITY");
                }
            }
            if (!changed) return null;
            ClassWriter writer = new ClassWriter(reader, ClassWriter.COMPUTE_FRAMES) {
                @Override
                protected ClassLoader getClassLoader() {
                    return loader;
                }
            };
            type.accept(writer);
            if (foundEntity) entityHook = true;
            return writer.toByteArray();
        } catch (RuntimeException | LinkageError failure) {
            LOGGER.log(System.Logger.Level.WARNING, "Could not instrument Minecraft tick class " + name, failure);
            return null;
        }
    }

    private static Hook identify(String owner, String method, MethodInsnNode call) {
        if (Type.getReturnType(call.desc).getSort() != Type.VOID) return null;
        int arguments = Type.getArgumentTypes(call.desc).length;
        if (owner.equals(LEVEL)) {
            if (call.owner.equals(ENTITY) && arguments == 0 && ENTITY_CALLERS.contains(method) && ENTITY_METHODS.contains(call.name)) {
                return new Hook("ENTITY", Hook.SELF, Hook.RECEIVER, Hook.NONE);
            }
            boolean block = call.owner.startsWith(BLOCK_STATE_PREFIX);
            boolean fluid = call.owner.equals(FLUID_STATE);
            if ((block || fluid) && arguments == 3 && call.name.equals("randomTick")) {
                return new Hook("RANDOM_BLOCK", 0, Hook.RECEIVER, 1);
            }
            if ((block || fluid) && arguments == 3 && call.name.equals("tick")
                    && method.equals(block ? "tickBlock" : "tickFluid")) {
                return new Hook(block ? "SCHEDULED_BLOCK" : "SCHEDULED_FLUID", 0, Hook.RECEIVER, 1);
            }
        }
        if (owner.equals(TICKER) && call.owner.equals("net/minecraft/world/level/block/entity/BlockEntityTicker")
                && call.name.equals("tick") && arguments == 4) {
            return new Hook("BLOCK_ENTITY", 0, 3, 1);
        }
        if (owner.equals(CACHE) && call.owner.equals(LEVEL) && call.name.equals("tickChunk") && arguments == 2) {
            return new Hook("CHUNK", Hook.RECEIVER, 0, Hook.NONE);
        }
        return null;
    }

    private static void instrument(MethodNode method, MethodInsnNode call, Hook hook) {
        Type[] arguments = Type.getArgumentTypes(call.desc);
        int[] locals = new int[arguments.length];
        InsnList before = new InsnList();
        for (int i = arguments.length - 1; i >= 0; i--) {
            Type type = arguments[i];
            locals[i] = method.maxLocals;
            method.maxLocals += type.getSize();
            before.add(new VarInsnNode(type.getOpcode(Opcodes.ISTORE), locals[i]));
        }
        int receiver = method.maxLocals++;
        int token = method.maxLocals++;
        int exception = method.maxLocals++;
        before.add(new VarInsnNode(Opcodes.ASTORE, receiver));
        before.add(new LdcInsnNode(hook.kind));
        loadReference(before, hook.world, receiver, locals, arguments);
        loadReference(before, hook.target, receiver, locals, arguments);
        loadReference(before, hook.position, receiver, locals, arguments);
        before.add(new MethodInsnNode(Opcodes.INVOKESTATIC, HOOK, "begin", BEGIN, false));
        before.add(new VarInsnNode(Opcodes.ASTORE, token));
        before.add(new VarInsnNode(Opcodes.ALOAD, receiver));
        for (int i = 0; i < arguments.length; i++) {
            before.add(new VarInsnNode(arguments[i].getOpcode(Opcodes.ILOAD), locals[i]));
        }
        LabelNode start = new LabelNode();
        LabelNode end = new LabelNode();
        LabelNode handler = new LabelNode();
        LabelNode next = new LabelNode();
        before.add(start);
        method.instructions.insertBefore(call, before);

        InsnList after = new InsnList();
        after.add(end);
        emitEnd(after, token);
        after.add(new org.objectweb.asm.tree.JumpInsnNode(Opcodes.GOTO, next));
        after.add(handler);
        after.add(new VarInsnNode(Opcodes.ASTORE, exception));
        emitEnd(after, token);
        after.add(new VarInsnNode(Opcodes.ALOAD, exception));
        after.add(new InsnNode(Opcodes.ATHROW));
        after.add(next);
        method.instructions.insert(call, after);
        method.tryCatchBlocks.add(0, new TryCatchBlockNode(start, end, handler, null));
    }

    private static void emitEnd(InsnList code, int token) {
        code.add(new VarInsnNode(Opcodes.ALOAD, token));
        code.add(new MethodInsnNode(Opcodes.INVOKESTATIC, HOOK, "end", END, false));
    }

    private static void loadReference(InsnList code, int source, int receiver, int[] locals, Type[] arguments) {
        if (source == Hook.NONE) {
            code.add(new InsnNode(Opcodes.ACONST_NULL));
        } else if (source == Hook.SELF || source == Hook.RECEIVER) {
            code.add(new VarInsnNode(Opcodes.ALOAD, source == Hook.SELF ? 0 : receiver));
        } else {
            if (arguments[source].getSort() != Type.OBJECT) {
                throw new IllegalArgumentException("Expected an object argument for an Observable tick hook");
            }
            code.add(new VarInsnNode(Opcodes.ALOAD, locals[source]));
        }
    }
}
