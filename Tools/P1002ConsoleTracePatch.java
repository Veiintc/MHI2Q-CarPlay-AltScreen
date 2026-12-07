import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import jdk.internal.org.objectweb.asm.ClassReader;
import jdk.internal.org.objectweb.asm.ClassWriter;
import jdk.internal.org.objectweb.asm.Opcodes;
import jdk.internal.org.objectweb.asm.tree.*;

/** Host-side patch of only the raw key entry and the existing model dispatches. */
public final class P1002ConsoleTracePatch implements Opcodes {
    private static final String KBD = "de/audi/kbd/dsi/KbdListener";
    private static final String BUTTON = "de/audi/kbd/hmi/VirtualButtonHandler";
    private static final String MODEL = "de/audi/atip/hmi/modelaccess/ButtonModelGUI";
    private static final String TRACE = "com/veintc/carplay/diagnostics/P1002ConsoleKeyTrace";
    private static final String EVENT = "(Lde/audi/atip/hmi/event/KeyEvent;)V";

    private static MethodNode method(ClassNode node, String name, String descriptor) {
        for (Object entry : node.methods) {
            MethodNode candidate = (MethodNode)entry;
            if (candidate.name.equals(name) && candidate.desc.equals(descriptor)) return candidate;
        }
        throw new IllegalStateException("OEM method missing: " + node.name + "." + name + descriptor);
    }

    private static void traceRaw(ClassNode owner) {
        MethodNode raw = method(owner, "updateKey2", "(IIIII)V");
        InsnList prefix = new InsnList();
        for (int local = 1; local <= 5; local++) prefix.add(new VarInsnNode(ILOAD, local));
        prefix.add(new MethodInsnNode(INVOKESTATIC, TRACE, "raw", "(IIIII)V", false));
        raw.instructions.insert(prefix);
    }

    private static void traceButtons(MethodNode handler, String... phases) {
        int modelId = handler.maxLocals++;
        int captured = 0;
        int dispatched = 0;
        for (AbstractInsnNode instruction : handler.instructions.toArray()) {
            if (!(instruction instanceof MethodInsnNode)) continue;
            MethodInsnNode call = (MethodInsnNode)instruction;
            if (call.getOpcode() != INVOKEINTERFACE || !call.owner.equals(MODEL)) continue;
            if (call.name.equals("getID") && call.desc.equals("()I")) {
                InsnList remember = new InsnList();
                remember.add(new InsnNode(DUP));
                remember.add(new VarInsnNode(ISTORE, modelId));
                handler.instructions.insert(call, remember);
                captured++;
            } else if (dispatched < phases.length && call.name.equals(phases[dispatched])
                    && call.desc.equals("(II)V")) {
                if (captured != 1) throw new IllegalStateException("Missing original model ID");
                InsnList observe = new InsnList();
                observe.add(new InsnNode(DUP2));
                observe.add(new VarInsnNode(ILOAD, modelId));
                observe.add(new VarInsnNode(ALOAD, 0));
                observe.add(new FieldInsnNode(GETFIELD, BUTTON, "buttonId", "I"));
                observe.add(new LdcInsnNode(phases[dispatched++]));
                observe.add(new MethodInsnNode(INVOKESTATIC, TRACE, "button", "(IIIILjava/lang/String;)V", false));
                handler.instructions.insertBefore(call, observe);
            } else {
                throw new IllegalStateException("Unexpected OEM button call: " + call.name + call.desc);
            }
        }
        if (captured != 1 || dispatched != phases.length) {
            throw new IllegalStateException("Unexpected dispatch shape: " + handler.name);
        }
    }

    private static byte[] patch(byte[] original) {
        ClassReader reader = new ClassReader(original);
        ClassNode owner = new ClassNode(ASM5);
        reader.accept(owner, 0);
        for (Object entry : owner.methods) {
            for (AbstractInsnNode instruction : ((MethodNode)entry).instructions.toArray()) {
                if (instruction instanceof MethodInsnNode && ((MethodInsnNode)instruction).owner.equals(TRACE)) {
                    throw new IllegalStateException("Class already instrumented: " + owner.name);
                }
            }
        }
        if (owner.name.equals(KBD) && owner.version == V1_5) {
            traceRaw(owner);
        } else if (owner.name.equals(BUTTON) && owner.version == V1_2) {
            traceButtons(method(owner, "keyPressed", EVENT), "keyPressed", "keyTyped");
            traceButtons(method(owner, "keyReleased", EVENT), "keyReleased");
        } else {
            throw new IllegalStateException("Unexpected OEM class/version: " + owner.name + "/" + owner.version);
        }
        ClassWriter writer = new ClassWriter(reader, ClassWriter.COMPUTE_MAXS);
        owner.accept(writer);
        return writer.toByteArray();
    }

    public static void main(String[] args) throws Exception {
        Path source = Paths.get(args[0]);
        Path destination = Paths.get(args[1]);
        for (String name : new String[] {KBD, BUTTON}) {
            String entry = name + ".class";
            Path output = destination.resolve(entry);
            Files.createDirectories(output.getParent());
            Files.write(output, patch(Files.readAllBytes(source.resolve(entry))));
        }
    }
}
