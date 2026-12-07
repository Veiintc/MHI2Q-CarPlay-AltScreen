import java.lang.reflect.*;
import java.util.ArrayList;
import de.audi.atip.base.IFrameworkAccess;
import de.audi.atip.hmi.view.IKeyBoardManager;
import de.audi.atip.log.LogChannel;
import de.audi.kbd.dsi.KbdHandler;
import de.audi.kbd.dsi.KbdListener;
import sun.misc.Unsafe;

/** Run exact captured OEM keyboard bytecode with hardware-free framework services. */
public final class P1002KeyboardReplayTest {
    public static final class QuietLog extends LogChannel {
        /** Ignore textual OEM logging. Parameters: OEM logging arguments. Returns: none. */
        public void log(int level, String text, Object a, Object b, Object c, Object d,
                        long x, long y, long z, int flags, Throwable error) { }
        /** Ignore numeric OEM logging. Parameters: OEM logging arguments. Returns: none. */
        public void log(int level, int id, Object a, Object b, Object c, Object d,
                        long x, long y, long z, int flags, Throwable error) { }
    }

    private static final class Calls implements InvocationHandler {
        final ArrayList<Object[]> touch = new ArrayList<Object[]>();
        final ArrayList<Object[]> joystick = new ArrayList<Object[]>();
        long now;
        /** Record emitted events, substituting only hardware services. Parameters: proxy/method/args. Returns: typed default. */
        public Object invoke(Object proxy, Method method, Object[] args) {
            if (method.getName().equals("fireTouchEvent")) touch.add(args.clone());
            if (method.getName().equals("fireJoyStickEvent")) joystick.add(args.clone());
            if (method.getName().equals("getMonotonicTime")) return Long.valueOf(++now);
            Class type = method.getReturnType();
            if (type == boolean.class) return Boolean.FALSE;
            if (type == int.class) return Integer.valueOf(0);
            if (type == long.class) return Long.valueOf(0);
            return null;
        }
    }

    /** Set an isolated OEM field without invoking native constructors. Parameters: object/field/value. Returns: none. */
    private static void set(Object object, String name, Object value) throws Exception {
        Field f = object.getClass().getDeclaredField(name); f.setAccessible(true); f.set(object, value);
    }
    /** Assert an observed fact. Parameters: condition/message. Returns: none; throws on failure. */
    private static void require(boolean condition, String message) {
        if (!condition) throw new IllegalStateException(message);
    }
    /** Extract the event ID sequence. Parameters: recorded touch calls. Returns: list of IDs. */
    private static String ids(ArrayList<Object[]> calls) {
        ArrayList<Object> result = new ArrayList<Object>();
        for (Object[] call : calls) result.add(call[0]);
        return result.toString();
    }
    /** Run old-panel and modern-panel gesture paths in the real P1002 bytecode. Parameters: args unused. Returns: none. */
    public static void main(String[] args) throws Exception {
        Field access = Unsafe.class.getDeclaredField("theUnsafe"); access.setAccessible(true);
        Unsafe unsafe = (Unsafe)access.get(null);
        Calls calls = new Calls();
        KbdListener listener = (KbdListener)unsafe.allocateInstance(KbdListener.class);
        KbdHandler handler = (KbdHandler)unsafe.allocateInstance(KbdHandler.class);
        QuietLog log = new QuietLog(); log.setLogThreshold(0);
        set(listener, "fwServices", Proxy.newProxyInstance(IFrameworkAccess.class.getClassLoader(), new Class[] {IFrameworkAccess.class}, calls));
        set(listener, "keyBoardManager", Proxy.newProxyInstance(IKeyBoardManager.class.getClassLoader(), new Class[] {IKeyBoardManager.class}, calls));
        set(listener, "logChannelInput", log); set(listener, "logChannelKeyEvent", log);
        set(listener, "kbdHandler", handler); set(handler, "kbdListener", listener);
        set(listener, "currentKeyboardType", Integer.valueOf(0));
        listener.updateGesture2(9, 4, 1, false, 100, 100, 0, 0, 1, 1);
        listener.updateGesture2(9, 8, 1, false, 101, 100, 0, 0, 2, 1);
        listener.updateGesture2(9, 1, 0, false, 101, 100, 0, 0, 3, 1);
        require(ids(calls.touch).equals("[10904, 10911, 10905]"), "modern branch has no TAPPED event");
        require(((Integer)calls.touch.get(2)[5]).intValue() == 0, "modern release records zero fingers");
        System.out.println("P1002_OEM_MODERN_GESTURE_IDS=" + ids(calls.touch));
        calls.touch.clear(); set(listener, "currentKeyboardType", Integer.valueOf(15));
        listener.updateGesture2(1, 4, 1, false, 100, 100, 0, 0, 1, 1);
        listener.updateGesture2(1, 5, 1, false, 255, 1, 0, 0, 2, 1);
        listener.updateGesture2(1, 3, 0, false, 0, 0, 0, 0, 3, 1);
        listener.updateGesture2(1, 1, 0, false, 0, 0, 0, 0, 4, 1);
        require(ids(calls.touch).equals("[10904, 10912, 10905, 10906]"), "old panel explicit tap path");
        require(((Integer)calls.touch.get(2)[5]).intValue() == 1, "old release forces one finger");
        System.out.println("P1002_OEM_OLD_GESTURE_IDS=" + ids(calls.touch));
        Method joy = KbdListener.class.getDeclaredMethod("fireJoystickEvent", int.class, int.class); joy.setAccessible(true);
        joy.invoke(listener, Integer.valueOf(24), Integer.valueOf(0));
        require(calls.joystick.size() == 1 && ((Integer)calls.joystick.get(0)[4]).intValue() == 0,
                "joystick factory accepts terminal only; raw keyboard ID already lost");
        System.out.println("P1002_OEM_KEYBOARD_REPLAY_PASS");
    }
}
