import java.lang.reflect.*;
import java.util.ArrayList;
import de.audi.atip.base.IFrameworkAccess;
import de.audi.kbd.dsi.KbdHandler;
import de.audi.kbd.dsi.KbdListener;
import org.dsi.ifc.keypanel.DSIKeyPanel;
import sun.misc.Unsafe;

/** Execute the patched OEM mode-switch method, retaining OEM rejection branches. */
public final class P1002KeyboardModeTest {
    private static final class DsiProbe implements InvocationHandler {
        final ArrayList<String> modes = new ArrayList<String>();
        /** Record actual DSI mode calls. Parameters: proxy/method/args. Returns: typed default. */
        public Object invoke(Object proxy, Method method, Object[] args) {
            if (method.getName().equals("setRecognizerMode")) modes.add(args[0] + ":" + args[1]);
            if (method.getReturnType() == boolean.class) return Boolean.FALSE;
            if (method.getReturnType() == int.class) return Integer.valueOf(0);
            return null;
        }
    }
    /** Change only test-instance fields. Parameters: instance/name/value. Returns: none. */
    private static void set(Object object, String name, Object value) throws Exception {
        Field field = object.getClass().getDeclaredField(name); field.setAccessible(true); field.set(object, value);
    }
    /** Assert mode-switch observations. Parameters: condition/message. Returns: none; throws if false. */
    private static void require(boolean condition, String message) {
        if (!condition) throw new IllegalStateException(message);
    }
    /** Test the injected mode through all material OEM gates. Parameters: args unused. Returns: none. */
    public static void main(String[] args) throws Exception {
        Field access = Unsafe.class.getDeclaredField("theUnsafe"); access.setAccessible(true);
        Unsafe unsafe = (Unsafe)access.get(null);
        KbdHandler handler = (KbdHandler)unsafe.allocateInstance(KbdHandler.class);
        KbdListener listener = (KbdListener)unsafe.allocateInstance(KbdListener.class);
        DsiProbe dsi = new DsiProbe();
        set(handler, "kbdListener", listener); set(listener, "currentKeyboardType", Integer.valueOf(6));
        P1002KeyboardReplayTest.QuietLog log = new P1002KeyboardReplayTest.QuietLog(); log.setLogThreshold(0);
        set(handler, "logChannel", log); set(handler, "currentPowerState", Integer.valueOf(0));
        set(handler, "currentRecognizerMode", Integer.valueOf(25));
        set(handler, "currentGenSettingAccumulationTime", Integer.valueOf(3));
        set(handler, "framework", Proxy.newProxyInstance(IFrameworkAccess.class.getClassLoader(), new Class[] {IFrameworkAccess.class}, dsi));
        set(handler, "dsiKeyPanel", Proxy.newProxyInstance(DSIKeyPanel.class.getClassLoader(), new Class[] {DSIKeyPanel.class}, dsi));
        System.setProperty("p1002.touchcursor", "false");
        require(!handler.setRecognizerMode(6) && dsi.modes.isEmpty(), "switch disabled retains OEM rejection");
        System.setProperty("p1002.touchcursor", "true");
        require(handler.setRecognizerMode(6) && handler.getRecognizerMode() == 6,
                "injected branch retains OEM mode state write");
        require(dsi.modes.toString().equals("[9:6]"), "original DSI path targets touch keyboard 9");
        require(!handler.setRecognizerMode(6) && dsi.modes.size() == 1, "same-mode check retained");
        require(handler.setRecognizerMode(25) && handler.getRecognizerMode() == 25, "original mode restored");
        set(handler, "currentPowerState", Integer.valueOf(2));
        require(!handler.setRecognizerMode(6) && dsi.modes.size() == 2, "standby remains rejected");
        set(handler, "currentPowerState", Integer.valueOf(0));
        set(listener, "currentKeyboardType", Integer.valueOf(1));
        require(!handler.setRecognizerMode(6) && dsi.modes.size() == 2, "non-touch panel remains rejected");
        set(listener, "currentKeyboardType", Integer.valueOf(6)); set(handler, "dsiKeyPanel", null);
        require(!handler.setRecognizerMode(6) && dsi.modes.size() == 2, "absent native DSI remains rejected");
        System.out.println("P1002_CURSOR_OEM_MODE_PASS target=9:6 disabled=reject standby=reject restore=25");
    }
}
