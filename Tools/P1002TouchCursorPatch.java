import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;
import java.util.zip.ZipFile;
import jdk.internal.org.objectweb.asm.ClassReader;
import jdk.internal.org.objectweb.asm.ClassWriter;
import jdk.internal.org.objectweb.asm.Opcodes;
import jdk.internal.org.objectweb.asm.tree.*;

/** Host-only guarded injection; no decompiled replacement of the OEM classes. */
public final class P1002TouchCursorPatch implements Opcodes {
    private static final String R = "com/veintc/carplay/touchcursor/P1002CursorRuntime";
    private static final String Q = "com/veintc/carplay/touchcursor/P1002InputSource";
    private static final String KP = "de/esolutions/fw/comm/dsi/keypanel/DSIKeyPanelReply";
    private static final String REPLY_SERVICE = KP.replace("DSIKeyPanelReply", "impl/DSIKeyPanelReplyService");
    private static final String P = "Lde/audi/app/terminalmode/dsi/carplay/DSICarplaySafeProxy;";
    private static final String C = "Lorg/dsi/ifc/carplay/ServiceConfiguration;";
    private static final String S = "Lde/audi/atip/hmi/view/Screen;";
    private static int hooks;

    /** Find exactly one OEM method. Parameters: class/name/descriptor. Returns: method or throws. */
    private static MethodNode method(ClassNode node, String name, String desc) {
        MethodNode found = null;
        for (Object item : node.methods) {
            MethodNode m = (MethodNode)item;
            if (m.name.equals(name) && m.desc.equals(desc)) {
                if (found != null) throw new IllegalStateException("duplicate method");
                found = m;
            }
            for (AbstractInsnNode i = m.instructions.getFirst(); i != null; i = i.getNext())
                if (i instanceof MethodInsnNode && (((MethodInsnNode)i).owner.equals(R) || ((MethodInsnNode)i).owner.equals(Q)))
                    throw new IllegalStateException("already patched");
        }
        if (found == null) throw new IllegalStateException("OEM method missing: " + name + desc);
        return found;
    }

    /** Build one static service callback. Parameters: method/config argument flag. Returns: instruction list. */
    private static InsnList serviceCall(String name, boolean config) {
        InsnList list = new InsnList();
        list.add(new VarInsnNode(ALOAD, 0));
        if (config) list.add(new VarInsnNode(ALOAD, 1));
        list.add(new MethodInsnNode(INVOKESTATIC, R, name, "(" + P + (config ? C : "") + ")V", false));
        return list;
    }

    private static void wrapInterfaceCall(MethodNode method, String owner, String name, String descriptor, String wrapper) {
        MethodInsnNode found = null;
        for (AbstractInsnNode i = method.instructions.getFirst(); i != null; i = i.getNext()) {
            if (!(i instanceof MethodInsnNode)) continue;
            MethodInsnNode call = (MethodInsnNode)i;
            if (!call.owner.equals(owner) || !call.name.equals(name) || !call.desc.equals(descriptor)) continue;
            if (found != null || call.getOpcode() != INVOKEINTERFACE)
                throw new IllegalStateException("unexpected OEM interface call: " + name);
            found = call;
        }
        if (found == null) throw new IllegalStateException("missing OEM interface call: " + name);
        method.instructions.set(found, new MethodInsnNode(INVOKESTATIC, Q, wrapper,
            "(L" + owner + ";" + descriptor.substring(1), false));
        hooks++;
    }

    /** Tag the exact event on the original dispatcher stack before enqueue.
     * Parameters: original OEM event factory. Returns: none; rejects a changed queue shape. */
    private static void sourceQueue(MethodNode m) {
        int count = 0;
        for (AbstractInsnNode i = m.instructions.getFirst(); i != null; i = i.getNext()) {
            if (!(i instanceof MethodInsnNode)) continue;
            MethodInsnNode call = (MethodInsnNode)i;
            if (call.owner.equals("de/audi/atip/hmi/event/EventDispatcher") && call.name.equals("postEvent")
                    && call.desc.equals("(Lde/audi/atip/hmi/event/ATIPEvent;)Lde/esolutions/fw/util/commons/job/Job;")) {
                InsnList mark = new InsnList(); mark.add(new InsnNode(DUP));
                mark.add(new MethodInsnNode(INVOKESTATIC, Q, "enqueue", "(Lde/audi/atip/hmi/event/ATIPEvent;)V", false));
                m.instructions.insertBefore(i, mark); count++;
            }
        }
        if (count != 1) throw new IllegalStateException("input queue shape changed");
        hooks++;
    }

    /** The just-constructed ordinary KeyEvent is still on the stack before being posted. */
    private static void tagOrdinaryKey(MethodNode method) {
        MethodInsnNode constructor = null;
        for (AbstractInsnNode i = method.instructions.getFirst(); i != null; i = i.getNext()) {
            if (!(i instanceof MethodInsnNode)) continue;
            MethodInsnNode call = (MethodInsnNode)i;
            if (!call.owner.equals("de/audi/atip/hmi/event/KeyEvent") || !call.name.equals("<init>")) continue;
            if (constructor != null || call.getOpcode() != INVOKESPECIAL
                    || !call.desc.equals("(Lde/audi/atip/hmi/event/ATIPEventListener;IJII)V")
                    || call.getNext().getOpcode() != ASTORE)
                throw new IllegalStateException("ordinary key event construction changed");
            constructor = call;
        }
        if (constructor == null) throw new IllegalStateException("ordinary key event missing");
        InsnList mark = new InsnList();
        mark.add(new InsnNode(DUP));
        mark.add(new MethodInsnNode(INVOKESTATIC, Q, "enqueueKey", "(Lde/audi/atip/hmi/event/ATIPEvent;)V", false));
        method.instructions.insert(constructor, mark);
        hooks++;
    }

    /** Inject a bounded set of OEM hooks. Parameters: OEM class bytes. Returns: patched class bytes. */
    private static byte[] patch(byte[] input) {
        ClassReader reader = new ClassReader(input);
        ClassNode node = new ClassNode(ASM5); reader.accept(node, 0);
        if (node.version > V1_5) throw new IllegalStateException("unexpected class version");
        if (node.name.equals("de/audi/kbd/hmi/KeyInputListener")) {
            MethodNode ctor = method(node, "<init>", "(ILde/audi/atip/base/IFrameworkAccess;Lde/audi/atip/keyhandling/IVirtualGUIManager;)V");
            MethodNode m = method(node, "processEvent", "(Lde/audi/atip/hmi/event/ATIPEvent;)V");
            int returns = 0;
            for (AbstractInsnNode i = ctor.instructions.getFirst(); i != null; i = i.getNext()) {
                if (i.getOpcode() == RETURN) {
                    InsnList binding = new InsnList();
                    binding.add(new VarInsnNode(ALOAD, 0)); binding.add(new VarInsnNode(ILOAD, 1));
                    binding.add(new VarInsnNode(ALOAD, 2));
                    binding.add(new MethodInsnNode(INVOKESTATIC, R, "bindInput",
                        "(Ljava/lang/Object;ILde/audi/atip/base/IFrameworkAccess;)V", false));
                    ctor.instructions.insertBefore(i, binding); returns++;
                }
            }
            if (returns != 1) throw new IllegalStateException("input constructor shape changed");
            wrapInterfaceCall(m, "de/audi/atip/keyhandling/IKeyEventDistributor", "keyPressed",
                "(Lde/audi/atip/hmi/event/KeyEvent;)V", "dispatchKeyPressed");
            InsnList prefix = new InsnList(); LabelNode original = new LabelNode();
            prefix.add(new VarInsnNode(ALOAD, 0));
            prefix.add(new VarInsnNode(ALOAD, 1));
            prefix.add(new MethodInsnNode(INVOKESTATIC, R, "interceptInput",
                "(Ljava/lang/Object;Lde/audi/atip/hmi/event/ATIPEvent;)Z", false));
            prefix.add(new JumpInsnNode(IFEQ, original)); prefix.add(new InsnNode(RETURN)); prefix.add(original);
            m.instructions.insert(prefix); hooks += 2;
        } else if (node.name.equals("de/audi/app/terminalmode/dsi/carplay/DSICarplaySafeProxy")) {
            // Resolve both methods before injecting, so duplicate detection sees only OEM code.
            MethodNode start = method(node, "startService", "(" + C + ")V");
            MethodNode stop = method(node, "removeDSIService", "()V");
            int returns = 0;
            for (AbstractInsnNode i = start.instructions.getFirst(); i != null; i = i.getNext())
                if (i.getOpcode() == RETURN) { start.instructions.insertBefore(i, serviceCall("started", true)); returns++; }
            if (returns != 1) throw new IllegalStateException("startService shape changed");
            InsnList prepare = new InsnList();
            prepare.add(new VarInsnNode(ALOAD, 0)); prepare.add(new VarInsnNode(ALOAD, 1));
            prepare.add(new MethodInsnNode(INVOKESTATIC, R, "prepare", "(" + P + C + ")" + C, false));
            prepare.add(new VarInsnNode(ASTORE, 1));
            start.instructions.insert(prepare);
            stop.instructions.insert(serviceCall("disconnected", false)); hooks += 3;
        } else if (node.name.equals("de/audi/tghu/terminalmode/hmi/evohigh/TerminalModeScreenBag1")) {
            MethodNode m = method(node, "tERMINALMODEIPODOUT",
                "(Lde/audi/tghu/terminalmode/hmi/evohigh/TerminalModeScreenFactory;I)" + S);
            int returns = 0;
            for (AbstractInsnNode i = m.instructions.getFirst(); i != null; i = i.getNext())
                if (i.getOpcode() == ARETURN) {
                    m.instructions.insertBefore(i, new MethodInsnNode(INVOKESTATIC, R, "attach", "(" + S + ")" + S, false));
                    returns++;
                }
            if (returns != 1) throw new IllegalStateException("screen factory shape changed");
            hooks++;
        } else if (node.name.equals("de/audi/kbd/dsi/KbdHandler")) {
            MethodNode m = method(node, "setRecognizerMode", "(IZ)Z");
            TableSwitchInsnNode table = null;
            for (AbstractInsnNode i = m.instructions.getFirst(); i != null; i = i.getNext()) {
                if (i instanceof TableSwitchInsnNode) {
                    if (table != null) throw new IllegalStateException("multiple keyboard switches");
                    table = (TableSwitchInsnNode)i;
                }
            }
            if (table == null || table.min != 0 || table.max != 26 || table.labels.get(6) != table.dflt)
                throw new IllegalStateException("keyboard mode table changed");
            LabelNode accept = new LabelNode(); InsnList extra = new InsnList();
            extra.add(accept);
            extra.add(new MethodInsnNode(INVOKESTATIC, R, "enabled", "()Z", false));
            extra.add(new JumpInsnNode(IFEQ, table.dflt));
            extra.add(new IntInsnNode(BIPUSH, 6)); extra.add(new VarInsnNode(ISTORE, 3));
            extra.add(new JumpInsnNode(GOTO, table.dflt));
            table.labels.set(6, accept); m.instructions.insertBefore(table.dflt, extra); hooks++;
        } else if (node.name.equals(REPLY_SERVICE)) {
            MethodNode reply = method(node, "handleCallMethod",
                "(SLde/esolutions/fw/util/serializer/IDeserializer;Lde/esolutions/fw/comm/core/IProxyFrontend;)V");
            wrapInterfaceCall(reply, KP, "updateKey2", "(IIIII)V", "updateKey2");
            wrapInterfaceCall(reply, KP, "updateEncoder2", "(IIIII)V", "updateEncoder2");
            wrapInterfaceCall(reply, KP, "updateGesture2", "(IIIZIIIIII)V", "updateGesture2");
        } else if (node.name.equals("de/audi/kbd/hmi/KeyBoardManagerImpl")) {
            MethodNode joystick = method(node, "fireJoyStickEvent", "(IJIII)Lde/esolutions/fw/util/commons/job/Job;");
            MethodNode encoder = method(node, "fireWheelButtonEvent", "(IJIIIII)Lde/esolutions/fw/util/commons/job/Job;");
            MethodNode gesture = method(node, "fireGestureEvent", "(IIIIIIJI)Lde/esolutions/fw/util/commons/job/Job;");
            MethodNode character = method(node, "fireGestureEvent", "(IJII[Ljava/lang/String;[II)Lde/esolutions/fw/util/commons/job/Job;");
            MethodNode ordinaryKey = method(node, "fireKeyEvent", "(IJIJI)Lde/esolutions/fw/util/commons/job/Job;");
            sourceQueue(joystick); sourceQueue(encoder);
            sourceQueue(gesture); sourceQueue(character);
            tagOrdinaryKey(ordinaryKey);
        } else throw new IllegalStateException("unapproved OEM class: " + node.name);
        ClassWriter writer = new ClassWriter(reader, ClassWriter.COMPUTE_MAXS);
        node.accept(writer); return writer.toByteArray();
    }

    /** Patch exactly six allowlisted classes. Parameters: OEM jar/output folder. Returns: none; rejects unknown shape. */
    public static void main(String[] args) throws Exception {
        String[] classes = {"de/audi/kbd/hmi/KeyInputListener",
            "de/audi/app/terminalmode/dsi/carplay/DSICarplaySafeProxy",
            "de/audi/tghu/terminalmode/hmi/evohigh/TerminalModeScreenBag1", "de/audi/kbd/dsi/KbdHandler",
            REPLY_SERVICE, "de/audi/kbd/hmi/KeyBoardManagerImpl"};
        try (ZipFile archive = new ZipFile(args[0])) {
            for (String name : classes) {
                java.io.InputStream stream = archive.getInputStream(archive.getEntry(name + ".class"));
                java.io.ByteArrayOutputStream bytes = new java.io.ByteArrayOutputStream();
                byte[] buffer = new byte[8192]; int read;
                while ((read = stream.read(buffer)) != -1) bytes.write(buffer, 0, read);
                stream.close(); Path target = Paths.get(args[1], name + ".class");
                Files.createDirectories(target.getParent()); Files.write(target, patch(bytes.toByteArray()));
            }
        }
        if (hooks != 16) throw new IllegalStateException("wrong hook count: " + hooks);
        System.out.println("P1002_CURSOR_PATCHED_CLASSES=6 HOOKS=" + hooks);
    }
}
