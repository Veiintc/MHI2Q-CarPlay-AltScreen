import java.io.StringWriter;
import java.io.PrintWriter;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.HashMap;
import java.util.zip.ZipFile;
import jdk.internal.org.objectweb.asm.*;
import jdk.internal.org.objectweb.asm.tree.*;
import jdk.internal.org.objectweb.asm.util.Textifier;
import jdk.internal.org.objectweb.asm.util.TraceMethodVisitor;

/** Host-only structural comparison, independent of the runtime API comparison. */
public final class P1002CursorPatchContractTest {
    /** Load OEM bytes from a ZIP member. Parameters: jar/name. Returns: class bytes. */
    private static byte[] read(ZipFile jar, String name) throws Exception {
        java.io.InputStream input = jar.getInputStream(jar.getEntry(name));
        java.io.ByteArrayOutputStream output = new java.io.ByteArrayOutputStream();
        byte[] bytes = new byte[8192]; int n;
        while ((n = input.read(bytes)) != -1) output.write(bytes, 0, n);
        input.close(); return output.toByteArray();
    }
    /** Parse one class. Parameters: bytes. Returns: ASM tree. */
    private static ClassNode node(byte[] data) {
        ClassNode n = new ClassNode(Opcodes.ASM5); new ClassReader(data).accept(n, 0); return n;
    }
    /** Produce constant-pool-independent method text. Parameters: method. Returns: declarations/code/debug text. */
    private static String text(MethodNode m) {
        Textifier t = new Textifier(); m.accept(new TraceMethodVisitor(t));
        StringWriter result = new StringWriter(); t.print(new PrintWriter(result));
        return result.toString();
    }
    /** Recognize the methods that carry the reviewed hooks. */
    private static boolean changed(String owner, MethodNode m) {
        return (owner.endsWith("/KeyInputListener") && (m.name.equals("processEvent") || m.name.equals("<init>")))
            || (owner.endsWith("/DSICarplaySafeProxy") && (m.name.equals("startService") || m.name.equals("removeDSIService")))
            || (owner.endsWith("/TerminalModeScreenBag1") && m.name.equals("tERMINALMODEIPODOUT"))
            || (owner.endsWith("/KbdHandler") && m.name.equals("setRecognizerMode") && m.desc.equals("(IZ)Z"))
            || (owner.endsWith("/DSIKeyPanelReplyService") && m.name.equals("handleCallMethod"))
            || (owner.endsWith("/KeyBoardManagerImpl") && ((m.name.equals("fireJoyStickEvent") && m.desc.equals("(IJIII)Lde/esolutions/fw/util/commons/job/Job;"))
                || (m.name.equals("fireWheelButtonEvent") && m.desc.equals("(IJIIIII)Lde/esolutions/fw/util/commons/job/Job;"))
                || (m.name.equals("fireKeyEvent") && m.desc.equals("(IJIJI)Lde/esolutions/fw/util/commons/job/Job;"))
                || (m.name.equals("fireGestureEvent") && (m.desc.equals("(IIIIIIJI)Lde/esolutions/fw/util/commons/job/Job;")
                    || m.desc.equals("(IJII[Ljava/lang/String;[II)Lde/esolutions/fw/util/commons/job/Job;")))));
    }
    /** Assert an invariant. Parameters: condition/message. Returns: none; throws on failure. */
    private static void require(boolean condition, String message) {
        if (!condition) throw new IllegalStateException(message);
    }
    /** Compare all untouched methods and reject repeated/foreign-shaped patches. Parameters: OEM jar/patched folder. Returns: none. */
    public static void main(String[] args) throws Exception {
        String[] names = {"de/audi/kbd/hmi/KeyInputListener", "de/audi/app/terminalmode/dsi/carplay/DSICarplaySafeProxy",
            "de/audi/tghu/terminalmode/hmi/evohigh/TerminalModeScreenBag1", "de/audi/kbd/dsi/KbdHandler",
            "de/esolutions/fw/comm/dsi/keypanel/impl/DSIKeyPanelReplyService",
            "de/audi/kbd/hmi/KeyBoardManagerImpl"};
        int untouched = 0, modified = 0;
        Method patch = P1002TouchCursorPatch.class.getDeclaredMethod("patch", byte[].class); patch.setAccessible(true);
        try (ZipFile jar = new ZipFile(args[0])) {
            for (String name : names) {
                byte[] original = read(jar, name + ".class");
                byte[] patched = Files.readAllBytes(Paths.get(args[1], name + ".class"));
                ClassNode a = node(original), b = node(patched);
                HashMap<String, MethodNode> methods = new HashMap<String, MethodNode>();
                for (Object value : b.methods) { MethodNode m = (MethodNode)value; methods.put(m.name + m.desc, m); }
                require(a.methods.size() == b.methods.size(), "method count");
                for (Object value : a.methods) {
                    MethodNode m = (MethodNode)value;
                    if (changed(name, m)) { modified++; continue; }
                    require(text(m).equals(text(methods.get(m.name + m.desc))), "untouched method changed: " + name + m.name + m.desc);
                    untouched++;
                }
                try { patch.invoke(null, new Object[] {patched}); throw new IllegalStateException("repeated patch accepted"); }
                catch (java.lang.reflect.InvocationTargetException expected) {
                    require(expected.getCause().getMessage().contains("already patched"), "correct duplicate rejection");
                }
                if (name.endsWith("/KbdHandler")) {
                    for (Object value : a.methods) {
                        MethodNode m = (MethodNode)value;
                        if (!m.name.equals("setRecognizerMode") || !m.desc.equals("(IZ)Z")) continue;
                        for (AbstractInsnNode i = m.instructions.getFirst(); i != null; i = i.getNext())
                            if (i instanceof TableSwitchInsnNode) { TableSwitchInsnNode s = (TableSwitchInsnNode)i; s.min = 1; s.max = 27; }
                    }
                    ClassWriter writer = new ClassWriter(0); a.accept(writer);
                    try { patch.invoke(null, new Object[] {writer.toByteArray()}); throw new IllegalStateException("foreign table accepted"); }
                    catch (java.lang.reflect.InvocationTargetException expected) {
                        require(expected.getCause().getMessage().contains("keyboard mode table changed"), "correct shape rejection");
                    }
                }
            }
        }
        require(modified == 12, "only twelve targeted methods");
        System.out.println("P1002_CURSOR_UNTOUCHED_METHODS_PASS count=" + untouched + " modified=" + modified);
    }
}
