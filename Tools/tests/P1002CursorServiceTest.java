package com.veintc.carplay.touchcursor;

import java.io.File;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import de.audi.app.terminalmode.dsi.carplay.DSICarplaySafeProxy;
import org.dsi.ifc.carplay.DSICarplay;
import org.dsi.ifc.carplay.ServiceConfiguration;
import sun.misc.Unsafe;

/** Host-only test of the actual patched proxy, including synchronized removal. */
public final class P1002CursorServiceTest {
    private static final class NativeProbe implements InvocationHandler {
        final ArrayList touches = new ArrayList();
        int starts; boolean failStart, failPress;
        ServiceConfiguration lastConfig;
        CountDownLatch pressed, release;
        /** Simulate DSI delivery without a native service. Parameters: proxy/method/args. Returns: null. */
        public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
            if (method.getName().equals("startService")) {
                lastConfig = (ServiceConfiguration)args[0];
                starts++; if (failStart) throw new IllegalStateException("native start failure");
            }
            if (method.getName().equals("postTouchEvent")) {
                int fingers = ((Integer)args[1]).intValue(); touches.add(new Integer(fingers));
                if (fingers == 1) {
                    if (pressed != null) { pressed.countDown(); require(release.await(3, TimeUnit.SECONDS), "press gate"); }
                    if (failPress) throw new IllegalStateException("native press failure");
                }
            }
            return null;
        }
    }

    /** Assert a host invariant. Parameters: condition/message. Returns: none; throws on failure. */
    private static void require(boolean value, String message) {
        if (!value) throw new IllegalStateException(message);
    }

    /** Allocate a proxy without the vehicle constructor and inject a mock native DSI. Parameters: native probe. Returns: OEM proxy. */
    private static DSICarplaySafeProxy proxy(NativeProbe probe) throws Exception {
        Field access = Unsafe.class.getDeclaredField("theUnsafe"); access.setAccessible(true);
        Unsafe unsafe = (Unsafe)access.get(null);
        DSICarplaySafeProxy result = (DSICarplaySafeProxy)unsafe.allocateInstance(DSICarplaySafeProxy.class);
        Object dsi = Proxy.newProxyInstance(DSICarplay.class.getClassLoader(), new Class[] {DSICarplay.class}, probe);
        Field field = DSICarplaySafeProxy.class.getDeclaredField("dsi"); field.setAccessible(true); field.set(result, dsi);
        return result;
    }

    /** Build a valid video fixture. Parameters: none. Returns: negotiated config. */
    private static ServiceConfiguration config() {
        ServiceConfiguration c = new ServiceConfiguration(); c.inputFeatures = 9;
        c.screenResolution = 3; c.xResolution = 780; c.yResolution = 468;
        c.xOffset = 20; c.yOffset = 5; c.touchpadXResolution = 256; c.touchpadYResolution = 256;
        c.displayName = "Audi MMI"; c.useRightHandDrive = true; c.startInNightMode = true;
        c.physicalDisplayWidth = 174; c.physicalDisplayHeight = 105;
        c.bluetoothIdentities = new String[]{"p1002-fixture"};
        return c;
    }

    /** Replay persisted modes, reconnect negotiation and invalid geometry. Parameters: none. Returns: none. */
    private static void menuPreference() throws Exception {
        System.clearProperty("p1002.touchcursor");
        require(P1002CursorRuntime.menuModeAvailable(), "the menu is available without a diagnostic override");
        Path root = Files.createTempDirectory("p1002-menu-fixture-");
        Path menu = root.resolve("menu.ini");
        try {
            File directory = root.toFile();
            DSICarplaySafeProxy proxy = proxy(new NativeProbe());
            ServiceConfiguration c = config();
            require(P1002CursorRuntime.prepare(proxy, c, directory) == c, "DPAD sends the original config");
            P1002CursorRuntime.started(proxy, c);
            require(c.inputFeatures == 9 && !P1002CursorRuntime.enabled(), "missing mode keeps DPAD");
            Files.write(menu, "touchpad.touchpoint=true\n".getBytes(StandardCharsets.US_ASCII));
            require(!P1002CursorRuntime.enabled(), "saving dot mode cannot change a negotiated session");
            ServiceConfiguration advertised = P1002CursorRuntime.prepare(proxy, c, directory);
            require(advertised != c && c.inputFeatures == 9 && advertised.inputFeatures == 13
                && !P1002CursorRuntime.enabled(), "the dot session is pending until start succeeds");
            P1002CursorRuntime.started(proxy, advertised);
            require(P1002CursorRuntime.enabled(), "reconnect activates the saved dot mode");

            Files.write(menu, "touchpad.touchpoint=false\n".getBytes(StandardCharsets.US_ASCII));
            require(P1002CursorRuntime.enabled(), "saving DPAD takes effect on reconnect");
            require(P1002CursorRuntime.prepare(proxy, c, directory) == c, "DPAD can reuse the caller's config");
            P1002CursorRuntime.started(proxy, c);
            require(c.inputFeatures == 9 && P1002CursorRuntime.session() == null, "reconnect restores DPAD");

            Files.write(menu, "touchpad.touchpoint=false\ntouchpad.mode=off\n".getBytes(StandardCharsets.US_ASCII));
            require(P1002CursorRuntime.prepare(proxy, c, directory) == c && !P1002CursorRuntime.padDisabled(),
                "off mode waits for OEM start");
            P1002CursorRuntime.started(proxy, c);
            require(P1002CursorRuntime.padDisabled() && !P1002CursorRuntime.enabled(),
                "off mode activates without a cursor");

            Files.write(menu, "touchpad.touchpoint=false\ntouchpad.mode=dot\n".getBytes(StandardCharsets.US_ASCII));
            require(P1002CursorRuntime.padDisabled(), "selecting dot leaves the off session intact");
            advertised = P1002CursorRuntime.prepare(proxy, c, directory);
            require(advertised != c && advertised.inputFeatures == 13, "new mode overrides the legacy value");
            P1002CursorRuntime.started(proxy, advertised);
            require(P1002CursorRuntime.enabled() && !P1002CursorRuntime.padDisabled(),
                "reconnect from off activates the dot");

            c = config();
            c.touchpadXResolution = 0;
            require(P1002CursorRuntime.prepare(proxy, c, directory) == c, "invalid geometry forwards the original config");
            P1002CursorRuntime.started(proxy, c);
            require(c.inputFeatures == 9 && !P1002CursorRuntime.enabled(), "unsupported geometry preserves DPAD");
        } finally {
            Files.deleteIfExists(menu);
            Files.delete(root);
        }
        System.out.println("P1002_CURSOR_MENU_SESSION_PASS");
    }

    /** Replay capability, failed start, failed touch and removal races. Parameters: args unused. Returns: none. */
    public static void main(String[] args) throws Exception {
        menuPreference();
        System.setProperty("p1002.touchcursor", "false");
        require(!P1002CursorRuntime.menuModeAvailable(), "an explicit diagnostic override owns mode selection");
        NativeProbe nativeProbe = new NativeProbe(); DSICarplaySafeProxy proxy = proxy(nativeProbe);
        ServiceConfiguration c = config(); proxy.startService(c);
        require(c.inputFeatures == 9 && nativeProbe.lastConfig == c
            && P1002CursorRuntime.session() == null && nativeProbe.starts == 1, "disabled OEM start preserved");
        System.setProperty("p1002.touchcursor", "true");
        c = config(); proxy.startService(c);
        require(c.inputFeatures == 9 && nativeProbe.lastConfig != c && nativeProbe.lastConfig.inputFeatures == 13
            && nativeProbe.starts == 2, "only the config sent to DSI gains the touch capability");
        for (Field field : ServiceConfiguration.class.getFields()) {
            if (field.getName().equals("inputFeatures")) continue;
            require(java.util.Objects.equals(field.get(c), field.get(nativeProbe.lastConfig)),
                "advertised configuration lost " + field.getName());
        }
        P1002CursorRuntime.Session session = P1002CursorRuntime.session();
        require(session != null && session.proxy == proxy, "matching successful start published");
        require(P1002CursorRuntime.sendTouch(session, 1, 10, 20), "matched tap");
        require(P1002CursorRuntime.sendTouch(session, 0, 10, 20), "matched release");
        require(nativeProbe.touches.toString().equals("[1, 0]"), "press and release");
        nativeProbe.failPress = true;
        require(!P1002CursorRuntime.sendTouch(session, 1, 10, 20), "native press failure reported");
        require(P1002CursorRuntime.sendTouch(session, 0, 10, 20), "explicit release after failure");
        require(nativeProbe.touches.toString().equals("[1, 0, 1, 0]"), "release attempted even after press throws");
        nativeProbe.failPress = false; nativeProbe.failStart = true;
        try { proxy.startService(config()); throw new IllegalStateException("missing native start failure"); }
        catch (IllegalStateException expected) { require(expected.getMessage().equals("native start failure"), "original exception preserved"); }
        require(P1002CursorRuntime.session() == null && !P1002CursorRuntime.sendTouch(session, 1, 1, 1), "failed restart revokes old generation");
        nativeProbe.failStart = false; proxy.startService(config());
        final P1002CursorRuntime.Session concurrent = P1002CursorRuntime.session();
        final Method remove = DSICarplaySafeProxy.class.getDeclaredMethod("removeDSIService", new Class[0]); remove.setAccessible(true);
        nativeProbe.pressed = new CountDownLatch(1); nativeProbe.release = new CountDownLatch(1);
        final DSICarplaySafeProxy testedProxy = proxy;
        final boolean[] tapResult = new boolean[1];
        Thread tapping = new Thread(new Runnable() {
            /** Deliver a matched pair. Parameters: none. Returns: none. */
            public void run() { tapResult[0] = P1002CursorRuntime.sendTouch(concurrent, 1, 100, 100); }
        });
        Thread removing = new Thread(new Runnable() {
            /** Invoke the actual synchronized OEM removal. Parameters: none. Returns: none. */
            public void run() {
                try { remove.invoke(testedProxy, new Object[0]); }
                catch (Exception error) { throw new IllegalStateException(error.toString()); }
            }
        });
        tapping.start(); require(nativeProbe.pressed.await(3, TimeUnit.SECONDS), "press reached native DSI");
        removing.start();
        for (int i = 0; i < 100 && removing.getState() != Thread.State.BLOCKED; i++) Thread.sleep(5);
        require(removing.getState() == Thread.State.BLOCKED, "service removal waits for the in-flight contact frame");
        nativeProbe.release.countDown(); tapping.join(3000); removing.join(3000);
        require(!tapping.isAlive() && !removing.isAlive() && tapResult[0], "bounded contact frame and removal");
        require(P1002CursorRuntime.session() == null && !P1002CursorRuntime.sendTouch(concurrent, 1, 1, 1), "removal revokes generation");
        System.out.println("P1002_CURSOR_SERVICE_GENERATION_PASS");
    }
}
