import com.veintc.carplay.touchcursor.*;
import java.io.File;
import java.lang.reflect.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import de.audi.app.terminalmode.dsi.carplay.DSICarplaySafeProxy;
import de.audi.atip.base.IFrameworkAccess;
import de.audi.atip.hmi.*;
import de.audi.atip.hmi.event.*;
import de.audi.atip.hmi.view.Screen;
import de.audi.atip.keyhandling.*;
import de.audi.atip.timer.Timer;
import de.audi.kbd.dsi.*;
import de.audi.kbd.hmi.*;
import de.esolutions.fw.comm.dsi.keypanel.impl.DSIKeyPanelReplyService;
import de.esolutions.fw.dsi.keypanel.DSIKeyPanelDispatcher;
import de.esolutions.fw.util.serializer.IDeserializer;
import de.esolutions.hmi.widgets.audi.base.eal.*;
import org.dsi.ifc.carplay.DSICarplay;
import org.dsi.ifc.carplay.ServiceConfiguration;
import org.dsi.ifc.keypanel.DSIKeyPanel;
import sun.misc.Unsafe;

/** Actual OEM producer/queue/listener replay; native window/DSI/EAL endpoints are substituted. */
public final class P1002CursorPipelineTest {
    public static class QuietTimer extends Timer {
        int restarts;
        /** Compile the exact timer API without running its native setup. Parameters: none. Returns: timer. */
        public QuietTimer() { super("host", 4500L, true, null); }
        /** Suppress hardware-free timer scheduling. Parameters: none. Returns: none. */
        public synchronized void restart() { restarts++; }
        /** Suppress timer cancellation. Parameters: none. Returns: true. */
        public boolean cancel() { return true; }
    }

    private static final class Environment implements InvocationHandler {
        Object root, screen, hmi, registry, distributor, dispatcher, terminal, keyboard;
        final P1002KeyboardReplayTest.QuietLog log = new P1002KeyboardReplayTest.QuietLog();
        final ArrayList<ATIPEvent> queue = new ArrayList<ATIPEvent>();
        final ArrayList<String> nativeTouches = new ArrayList<String>();
        final ArrayList<String> fallback = new ArrayList<String>();
        DSIKeyPanelReplyService keyPanel;
        int screenId = 3200000, mode = 25, panel = 6; long time = 1000;
        boolean failClock, clockFailed;

        void updateKey2(int keyboard, int key, int state, int time, int valid) throws Exception {
            reply((short)38, keyboard, key, state, time, valid);
        }

        void updateEncoder2(int keyboard, int key, int count, int time, int valid) throws Exception {
            reply((short)30, keyboard, key, count, time, valid);
        }

        void updateGesture2(int keyboard, int gesture, int fingers, boolean palm,
                int x, int y, int dx, int dy, int time, int valid) throws Exception {
            reply((short)42, keyboard, gesture, fingers, palm, x, y, dx, dy, time, valid);
        }

        private void reply(short method, Object... values) throws Exception {
            int[] index = {0};
            IDeserializer input = (IDeserializer)service(IDeserializer.class,
                (proxy, call, args) -> values[index[0]++]);
            keyPanel.handleCallMethod(method, input, null);
            require(index[0] == values.length, "reply fields were not consumed");
        }
        /** Implement only isolated hardware endpoints. Parameters: proxy/method/args. Returns: typed response. */
        public Object invoke(Object proxy, Method method, Object[] args) {
            String n = method.getName();
            if (n.equals("getLogChannel")) return log;
            if (n.equals("getHMIService")) return hmi;
            if (n.equals("getHMITerminal")) return terminal;
            if (n.equals("getKbdService")) return keyboard;
            if (n.equals("getHMITerminalRegistry")) return registry;
            if (n.equals("getKeyEventDistributor")) return distributor;
            if (n.equals("getRootWindow")) return ((Integer)args[0]).intValue() == 0 ? root : null;
            if (n.equals("getCurrentScreen")) return screen;
            if (n.equals("getID")) return Integer.valueOf(screenId);
            if (n.equals("getEventDispatcher")) return dispatcher;
            if (n.equals("getMonotonicTime")) {
                if (failClock) {
                    clockFailed = true;
                    throw new IllegalStateException("injected OEM producer failure");
                }
                return Long.valueOf(++time);
            }
            if (n.equals("postEvent")) { queue.add((ATIPEvent)args[0]); return null; }
            if (n.equals("getRecognizerMode")) return Integer.valueOf(mode);
            if (n.equals("setRecognizerMode")) { mode = ((Integer)args[0]).intValue(); return Boolean.TRUE; }
            if (n.equals("getCurrentKeyboardType")) return Integer.valueOf(panel);
            if (n.equals("postTouchEvent")) {
                org.dsi.ifc.carplay.TouchEvent p = ((org.dsi.ifc.carplay.TouchEvent[])args[2])[0];
                nativeTouches.add(args[1] + ":" + p.x + ":" + p.y);
            }
            if (proxy == distributor && !n.equals("setHardkeyListeners")) fallback.add(n);
            if (n.equals("equals")) return Boolean.valueOf(proxy == args[0]);
            if (n.equals("hashCode")) return Integer.valueOf(System.identityHashCode(proxy));
            Class type = method.getReturnType();
            if (type == boolean.class) return Boolean.FALSE;
            if (type == int.class) return Integer.valueOf(0);
            if (type == long.class) return Long.valueOf(0);
            return null;
        }
        /** Deliver queued events on this owner thread. Parameters: none. Returns: none. */
        void drain() {
            while (!queue.isEmpty()) {
                ATIPEvent event = queue.remove(0);
                require(event.getReceiver() instanceof KeyInputListener, "real OEM receiver is not IRootWindow");
                event.dispatch();
            }
        }
    }

    /** Create a service interface double. Parameters: type/handler. Returns: typed interface instance. */
    private static Object service(Class type, InvocationHandler handler) {
        return Proxy.newProxyInstance(type.getClassLoader(), new Class[] {type}, handler);
    }
    /** Inject an isolated OEM field. Parameters: object/name/value. Returns: none. */
    private static void set(Object object, String name, Object value) throws Exception {
        Class type = object.getClass();
        while (type != null) {
            try { Field f = type.getDeclaredField(name); f.setAccessible(true); f.set(object, value); return; }
            catch (NoSuchFieldException ignored) { type = type.getSuperclass(); }
        }
        throw new NoSuchFieldException(name);
    }
    /** Assert the observed full path. Parameters: value/message. Returns: none; throws if false. */
    private static void require(boolean value, String message) {
        if (!value) throw new IllegalStateException(message);
    }

    /** Replay off and swipe in the same installed input listener. Parameters: OEM test endpoints and service config. Returns: none. */
    private static void replayOff(Environment e, KbdListener listener, KeyBoardManagerImpl manager,
            DSICarplaySafeProxy proxy, ServiceConfiguration config) throws Exception {
        System.clearProperty("p1002.touchcursor");
        int touchesBeforeOff = e.nativeTouches.size();
        Path root = Files.createTempDirectory("p1002-off-replay-");
        Path menu = root.resolve("menu.ini");
        try {
            Method prepare = P1002CursorRuntime.class.getDeclaredMethod("prepare",
                DSICarplaySafeProxy.class, ServiceConfiguration.class, File.class);
            prepare.setAccessible(true);
            Files.write(menu, "touchpad.mode=off\n".getBytes(StandardCharsets.US_ASCII));
            ServiceConfiguration advertised = (ServiceConfiguration)prepare.invoke(null, proxy, config, root.toFile());
            require(advertised == config && config.inputFeatures == 9, "off mode preserves stock capability advertisement");
            P1002CursorRuntime.started(proxy, advertised);
            e.fallback.clear();
            e.updateGesture2(1, 4, 1, false, 100, 100, 0, 0, 220, 1);
            e.updateGesture2(1, 3, 0, false, 0, 0, 0, 0, 221, 1);
            e.updateGesture2(1, 1, 0, false, 0, 0, 0, 0, 222, 1);
            e.drain();
            require(e.fallback.isEmpty() && e.nativeTouches.size() == touchesBeforeOff && e.mode == 25, "AB3 pad is silent in off mode");
            e.updateEncoder2(1, 76, 1, 223, 1);
            e.updateEncoder2(1, 16, 1, 224, 1);
            e.drain();
            require(e.fallback.toString().equals("[keyTurned]"),
                "AB3 pad turn is muted and a physical turn on the same keyboard ID reaches OEM");

            set(listener, "currentKeyboardType", Integer.valueOf(6)); e.panel = 6;
            e.fallback.clear();
            e.updateGesture2(9, 4, 1, false, 100, 100, 0, 0, 230, 1);
            e.updateGesture2(9, 8, 1, false, 170, 100, 0, 0, 231, 1);
            e.updateGesture2(9, 1, 0, false, 170, 100, 0, 0, 232, 1);
            e.updateKey2(9, 24, 1, 233, 1);
            e.updateEncoder2(9, 76, 1, 234, 1);
            require(!e.queue.isEmpty(), "OEM is producing real input events");
            e.drain();
            require(e.fallback.isEmpty() && e.nativeTouches.size() == touchesBeforeOff && e.mode == 25, "pad-9 and its navigation events are silent");

            Object prior = P1002InputSource.enter(9);
            try { manager.fireGestureEvent(10906, 1, 0, 0, 0, 0, 235L, 0); }
            finally { P1002InputSource.leave(prior); }
            manager.fireGestureEvent(10906, 1, 0, 0, 0, 0, 236L, 0);
            e.updateEncoder2(1, 16, 1, 237, 1);
            manager.fireKeyEvent(10401, 238L, 17, 0); e.drain();
            require(e.fallback.toString().equals("[triggerGestureEvent, keyTurned, keyPressed]"),
                "only tagged pad gestures are muted, physical rotary and confirm still work");

            e.screenId = 42; e.fallback.clear();
            e.updateGesture2(9, 4, 1, false, 100, 100, 0, 0, 239, 1);
            e.updateGesture2(9, 1, 0, false, 100, 100, 0, 0, 240, 1); e.drain();
            require(e.fallback.contains("touchPadPressed"), "off mode is limited to the CarPlay page");

            e.screenId = 3200000; e.fallback.clear();
            Files.write(menu, "touchpad.mode=swipe\n".getBytes(StandardCharsets.US_ASCII));
            e.updateGesture2(9, 4, 1, false, 100, 100, 0, 0, 241, 1);
            e.updateGesture2(9, 1, 0, false, 100, 100, 0, 0, 242, 1); e.drain();
            require(e.fallback.isEmpty(), "changing the saved mode leaves the current session intact");
            advertised = (ServiceConfiguration)prepare.invoke(null, proxy, config, root.toFile());
            P1002CursorRuntime.started(proxy, advertised);
            e.updateGesture2(9, 4, 1, false, 100, 100, 0, 0, 243, 1);
            e.updateGesture2(9, 1, 0, false, 100, 100, 0, 0, 244, 1); e.drain();
            require(e.fallback.contains("touchPadPressed") && e.fallback.contains("touchPadReleased"),
                "reconnect restores swipe handling");
        } finally {
            Files.deleteIfExists(menu);
            Files.delete(root);
        }
        System.out.println("P1002_TOUCHPAD_OFF_REPLAY_PASS");
    }

    /** Replay actual modern and AB3 input chains through patched KeyInputListener. Parameters: args unused. Returns: none. */
    public static void main(String[] args) throws Exception {
        System.clearProperty("p1002.touchcursor");
        require(!P1002CursorRuntime.enabled(), "input listener is created before dot mode is active");
        Field access = Unsafe.class.getDeclaredField("theUnsafe"); access.setAccessible(true);
        Unsafe unsafe = (Unsafe)access.get(null);
        Environment e = new Environment(); e.log.setLogThreshold(0);
        e.root = service(IRootWindow.class, e); e.screen = service(Screen.class, e);
        e.dispatcher = service(EventDispatcher.class, e); e.hmi = service(HMIService.class, e);
        e.registry = service(IHMITerminalRegistry.class, e); e.distributor = service(IKeyEventDistributor.class, e);
        e.terminal = service(HMITerminal.class, e); e.keyboard = service(KbdService.class, e);
        IFrameworkAccess fw = (IFrameworkAccess)service(IFrameworkAccess.class, e);
        KeyBoardManagerImpl manager = new KeyBoardManagerImpl(fw, (IVirtualGUIManager)service(IVirtualGUIManager.class, e));
        KbdListener listener = (KbdListener)unsafe.allocateInstance(KbdListener.class);
        KbdHandler handler = (KbdHandler)unsafe.allocateInstance(KbdHandler.class);
        set(listener, "fwServices", fw); set(listener, "keyBoardManager", manager);
        set(listener, "logChannelInput", e.log); set(listener, "logChannelKeyEvent", e.log);
        set(listener, "kbdHandler", handler); set(handler, "kbdListener", listener);
        set(listener, "powerEventLock", new Object()); set(listener, "powerState", new int[8]);
        set(listener, "currentKeyboardType", Integer.valueOf(6));
        DSIKeyPanelDispatcher panel = new DSIKeyPanelDispatcher(0);
        panel.addNotificationListener(DSIKeyPanel.ATTR_KEY2, listener);
        panel.addNotificationListener(DSIKeyPanel.ATTR_ENCODER2, listener);
        panel.addNotificationListener(DSIKeyPanel.ATTR_GESTURE2, listener);
        e.keyPanel = (DSIKeyPanelReplyService)panel.getService();
        CursorDotViewLifecycleTest.Manager drawing = (CursorDotViewLifecycleTest.Manager)unsafe.allocateInstance(CursorDotViewLifecycleTest.Manager.class);
        final float[] imageGeometry = new float[4];
        InvocationHandler validNode = new InvocationHandler() {
            /** Acknowledge native node operations. Parameters: proxy/method/args. Returns: validity or default. */
            public Object invoke(Object proxy, Method method, Object[] args) {
                if (method.getName().equals("setSize")) {
                    imageGeometry[0] = ((Float)args[0]).floatValue();
                    imageGeometry[1] = ((Float)args[1]).floatValue();
                }
                if (method.getName().equals("setPosition")) {
                    imageGeometry[2] = ((Float)args[0]).floatValue();
                    imageGeometry[3] = ((Float)args[1]).floatValue();
                }
                if (method.getReturnType() == boolean.class) return Boolean.TRUE;
                return null;
            }
        };
        IWrappedNode3D parent = (IWrappedNode3D)service(IWrappedNode3D.class, validNode);
        drawing.image = (IWrappedNode3DImage)service(IWrappedNode3DImage.class, validNode);
        CursorOverlay overlay = (CursorOverlay)unsafe.allocateInstance(CursorOverlay.class);
        set(overlay, "owner", Thread.currentThread()); set(overlay, "root", e.root);
        set(overlay, "keyboard", e.keyboard); set(overlay, "previousMode", Integer.valueOf(-1));
        set(overlay, "screenWidth", Integer.valueOf(800)); set(overlay, "screenHeight", Integer.valueOf(480));
        set(overlay, "dot", new CursorDotView(drawing, parent, 0));
        Timer idle = (Timer)unsafe.allocateInstance(QuietTimer.class);
        QuietTimer feedback = (QuietTimer)unsafe.allocateInstance(QuietTimer.class);
        set(overlay, "idle", idle);
        set(overlay, "feedback", feedback);
        Method register = P1002CursorRuntime.class.getDeclaredMethod("register", CursorOverlay.class); register.setAccessible(true);
        register.invoke(null, overlay);
        DSICarplaySafeProxy proxy = (DSICarplaySafeProxy)unsafe.allocateInstance(DSICarplaySafeProxy.class);
        set(proxy, "dsi", service(DSICarplay.class, e));
        ServiceConfiguration config = new ServiceConfiguration();
        config.inputFeatures = 9; config.screenResolution = 3; config.xResolution = 780; config.yResolution = 468;
        config.xOffset = 20; config.yOffset = 5; config.touchpadXResolution = 256; config.touchpadYResolution = 256;
        System.setProperty("p1002.touchcursor", "true");
        proxy.startService(config);
        e.updateGesture2(9, 4, 1, false, 100, 100, 0, 0, 1, 1);
        e.updateGesture2(9, 1, 0, false, 102, 99, 0, 0, 2, 1); e.drain();
        require(e.nativeTouches.isEmpty() && e.mode == 25 && imageGeometry[0] == 0,
            "capacitive contact alone cannot click or wake the cursor");
        e.updateGesture2(9, 4, 1, false, 100, 100, 0, 0, 3, 1);
        e.updateGesture2(9, 8, 1, false, 130, 100, 0, 0, 4, 1);
        e.updateGesture2(9, 1, 0, false, 130, 100, 0, 0, 5, 1); e.drain();
        require(e.nativeTouches.isEmpty() && e.mode == 6 && imageGeometry[0] == 18,
            "deliberate motion wakes without sending a touch");
        set(overlay, "wakeTime", Long.valueOf(1));
        Object previous = P1002InputSource.enter(1);
        try {
            manager.fireKeyEvent(10401, 20, 17, 0);
            manager.fireKeyEvent(10402, 21, 17, 0);
        } finally { P1002InputSource.leave(previous); }
        e.drain();
        require(e.nativeTouches.size() == 2 && e.nativeTouches.get(0).startsWith("1:")
            && e.nativeTouches.get(1).startsWith("0:") && feedback.restarts == 1,
            "known physical knob press and release send one native click with feedback");
        overlay.fireTimer(feedback);
        require(imageGeometry[0] == 18, "feedback returns to the regular cursor size");
        e.fallback.clear();
        manager.fireKeyEvent(10401, 24, 17, 0); e.drain();
        require(e.fallback.contains("keyPressed") && e.nativeTouches.size() == 2,
            "unknown input source retains the OEM route");
        e.fallback.clear();
        e.updateKey2(9, 24, 1, 101, 1);
        e.updateKey2(5, 24, 1, 102, 1);
        require(e.queue.size() == 2 && e.queue.get(0) instanceof JoystickEvent
            && e.queue.get(1) instanceof JoystickEvent, "true producers emit two same-terminal joystick events");
        e.drain();
        require(e.fallback.toString().equals("[keyMoved]"), "queued pad edge consumed but physical joystick direction preserved");
        e.fallback.clear();
        e.updateEncoder2(9, 76, 1, 103, 1);
        e.updateEncoder2(1, 16, 1, 104, 1); e.drain();
        require(e.fallback.toString().equals("[keyTurned]"), "pad encoder consumed but physical rotary knob preserved");
        e.fallback.clear();
        manager.fireJoyStickEvent(10404, 30, 22, 1, 0);
        manager.fireWheelButtonEvent(10403, 31, 64, 0, 1, 0, 0); e.drain();
        require(e.fallback.size() == 2, "unscoped joystick and encoder retain OEM fallback");
        e.fallback.clear(); e.failClock = true;
        try {
            e.updateKey2(9, 24, 1, 105, 1);
        } finally { e.failClock = false; }
        require(e.clockFailed && e.queue.isEmpty(), "OEM dispatcher handles the producer exception before enqueue");
        manager.fireJoyStickEvent(10404, 32, 22, 1, 0); e.drain();
        require(e.fallback.toString().equals("[keyMoved]"), "exception cannot leak pad source to next unscoped event");
        e.fallback.clear(); e.panel = 0;
        e.updateKey2(9, 24, 1, 106, 1); e.drain();
        require(e.fallback.toString().equals("[keyMoved]"), "unverified keyboard type preserves edge handling");
        e.panel = 6; e.fallback.clear();
        System.out.println("P1002_CURSOR_OEM_SOURCE_QUEUE_PASS pad=filtered knob=preserved unknown=preserved exception=restored");
        set(overlay, "lastInput", Long.valueOf(System.currentTimeMillis() - 4500L));
        overlay.fireTimer(idle);
        require(e.mode == 25, "idle releases the pad recognizer mode");
        set(listener, "currentKeyboardType", Integer.valueOf(15)); e.panel = 15;
        e.updateGesture2(1, 4, 1, false, 100, 100, 0, 0, 28, 1);
        e.updateGesture2(1, 2, 0, false, 0, 0, 0, 0, 29, 1);
        e.updateGesture2(1, 1, 0, false, 0, 0, 0, 0, 30, 1); e.drain();
        require(e.nativeTouches.size() == 2, "legacy pad's explicit double tap does not click");
        e.fallback.clear(); e.screenId = 42;
        e.updateGesture2(1, 4, 1, false, 100, 100, 0, 0, 31, 1); e.drain();
        require(e.mode == 25 && e.fallback.contains("touchPadPressed"), "other OEM pages retain input");
        e.screenId = 3200000;
        replayOff(e, listener, manager, proxy, config);
        System.out.println("P1002_CURSOR_OEM_PIPELINE_PASS capacitive=wake_only rotary=physical_click fallback=preserved");
    }
}
