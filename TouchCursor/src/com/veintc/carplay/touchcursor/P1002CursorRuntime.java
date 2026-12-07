package com.veintc.carplay.touchcursor;

import com.luka.carplay.settings.CarPlayMenuConfig;
import com.luka.carplay.framework.Log;
import java.io.File;
import java.util.Vector;
import java.util.WeakHashMap;
import de.audi.atip.base.IFrameworkAccess;
import de.audi.app.terminalmode.dsi.carplay.DSICarplaySafeProxy;
import de.audi.atip.hmi.HMIService;
import de.audi.atip.hmi.HMITerminal;
import de.audi.atip.hmi.IRootWindow;
import de.audi.atip.hmi.KbdService;
import de.audi.atip.hmi.event.ATIPEvent;
import de.audi.atip.hmi.event.GestureEvent;
import de.audi.atip.hmi.event.KeyEvent;
import de.audi.atip.hmi.event.JoystickEvent;
import de.audi.atip.hmi.event.TouchEvent;
import de.audi.atip.hmi.view.Screen;
import de.esolutions.hmi.widgets.audi.base.AbstractScreenWidget;
import org.dsi.ifc.carplay.ServiceConfiguration;

/** P1002-specific main-screen binding. Native service callbacks only publish snapshots. */
public final class P1002CursorRuntime {
    public static final int SCREEN = 3200000;
    private static final Vector overlays = new Vector();
    private static volatile Session current;
    private static volatile Session pending;
    private static final WeakHashMap inputs = new WeakHashMap();
    private static int diagnosticLines;
    private static int diagnosticInputs;
    private static int padReferenceLines, padGestureLines, lastPad, lastGesture, lastFingerCount, gestureSamples;
    private static boolean lastPalm;

    /** Remember the actual P1002 input-listener terminal. Parameters: listener/terminal/framework. Returns: none. */
    public static void bindInput(Object listener, int terminal, IFrameworkAccess framework) {
        try {
            if (listener != null && framework != null && terminal >= 0 && terminal < 8) {
                synchronized (inputs) { inputs.put(listener, new Input(terminal, framework)); }
            }
        } catch (Throwable error) { report(error); }
    }

    /** Binding owned by a weak listener key; no reference back to that key. */
    private static final class Input {
        final int terminal;
        final IFrameworkAccess framework;
        /** Store constructor-verified terminal identity. Parameters: terminal/framework. Returns: binding. */
        Input(int terminal, IFrameworkAccess framework) { this.terminal = terminal; this.framework = framework; }
    }

    /** Resolve the current window from the listener's OEM constructor, not from event receiver type. Parameters: listener/event. Returns: consumed. */
    public static boolean interceptInput(Object listener, ATIPEvent event) {
        try {
            int source = P1002InputSource.take(event);
            boolean off = padDisabled();
            Input binding;
            synchronized (inputs) { binding = (Input)inputs.get(listener); }
            if (event instanceof TouchEvent && diagnosticInputs < 12) {
                diagnosticInputs++;
                HMIService hmi = binding == null ? null : binding.framework.getHMIService();
                IRootWindow root = hmi == null ? null : hmi.getRootWindow(binding.terminal);
                Screen screen = root == null ? null : root.getCurrentScreen();
                report("INPUT event=" + event.getID() + " source=" + source
                    + " binding=" + (binding != null) + " screen=" + (screen == null ? -1 : screen.getID())
                    + " dot=" + enabled() + " off=" + off + " overlays=" + overlays.size());
            }
            if (!off && !enabled()) return false;
            if (binding == null) return false;
            HMIService hmi = binding.framework.getHMIService();
            IRootWindow window = hmi.getRootWindow(binding.terminal);
            if (off) return binding.terminal == HMITerminal.MAIN && suppressPad(hmi, window, event, source);
            return interceptWindow(window, event, source);
        } catch (Throwable error) { report(error); return false; }
    }

    /** Snapshot one service generation. Parameters: proxy/config/geometry. Returns: immutable session identity. */
    static final class Session {
        final DSICarplaySafeProxy proxy;
        final ServiceConfiguration source;
        final PointerGeometry geometry;
        /** Freeze one pending start call. Parameters: proxy/config/geometry. Returns: session identity. */
        Session(DSICarplaySafeProxy proxy, ServiceConfiguration source, PointerGeometry geometry) {
            this.proxy = proxy; this.source = source; this.geometry = geometry;
        }
    }

    /** Read a diagnostic override. Parameters: none. Returns: override text, or null for the persisted choice. */
    private static String override() {
        try { return System.getProperty("p1002.touchcursor"); }
        catch (Throwable error) { return "false"; }
    }

    /** Expose the menu when the persisted choice controls this binding. Parameters: none. Returns: availability. */
    public static boolean menuModeAvailable() { return override() == null; }

    /** Check input ownership using the choice sampled at session start. Parameters: none. Returns: enabled flag. */
    public static boolean enabled() {
        String mode = override();
        Session active = current;
        return mode == null ? active != null && active.geometry != null : "true".equals(mode);
    }

    /** Check the successful session for the off mode. Parameters: none. Returns: whether to suppress pad input. */
    static boolean padDisabled() {
        Session active = current;
        return active != null && active.geometry == null && override() == null;
    }

    /** Mute only CarPlay's touchpad events and its tagged navigation keys. Parameters: HMI, window, event, raw keyboard ID. Returns: consumed flag. */
    private static boolean suppressPad(HMIService hmi, IRootWindow window, ATIPEvent event, int source) {
        Screen screen = window == null ? null : window.getCurrentScreen();
        if (screen == null || screen.getID() != SCREEN) return false;
        if (event instanceof TouchEvent)
            return event.getID() >= TouchEvent.TOUCH_PAD_PRESSED && event.getID() <= TouchEvent.TOUCH_PAD_PALM;
        if (source != 9 && source != 1) return false;
        HMITerminal terminal = hmi.getHMITerminal(HMITerminal.MAIN);
        KbdService keyboard = terminal == null ? null : terminal.getKbdService();
        if (!matchesPad(keyboard, source)) return false;
        return event instanceof GestureEvent || isPadNavigation(event, source);
    }

    /** Match the reviewed DSI panel/source pairs. Parameters: keyboard service/raw keyboard ID. Returns: pad source match. */
    static boolean matchesPad(KbdService keyboard, int source) {
        if (keyboard == null) return false;
        int panel = keyboard.getCurrentKeyboardType();
        return (panel == 6 && source == 9) || (panel == 15 && source == 1);
    }

    /** Record raw gesture fields before the stock listener can collapse them into movement or release. */
    static void tracePadGesture(int keyboard, int gesture, int fingers, boolean palm,
            int x, int y, int param1, int param2, int time, int valid) {
        if (valid != 1 || (keyboard != 9 && keyboard != 1) || session() == null) return;
        traceActivePadGesture(keyboard, gesture, fingers, palm, x, y, param1, param2, time);
    }

    private static synchronized void traceActivePadGesture(int keyboard, int gesture, int fingers, boolean palm,
            int x, int y, int param1, int param2, int time) {
        if (padReferenceLines >= 12 && padGestureLines >= 36) return;
        boolean same = keyboard == lastPad && gesture == lastGesture && fingers == lastFingerCount && palm == lastPalm;
        boolean other = fingers > 1 || palm || (keyboard == lastPad && lastFingerCount > 1)
            || gesture < 1 || (gesture > 5 && gesture != 8 && gesture != 13);
        if (!same) {
            lastPad = keyboard; lastGesture = gesture; lastFingerCount = fingers; lastPalm = palm;
            gestureSamples = 0;
        }
        if (other) {
            if (padGestureLines >= 36 || gestureSamples >= 5) return;
            padGestureLines++;
        } else {
            if (padReferenceLines >= 12 || gestureSamples >= 2) return;
            padReferenceLines++;
        }
        gestureSamples++;
        report("PAD_RAW pad=" + keyboard + " gesture=" + gesture + " fingers=" + fingers + " palm=" + palm
            + " x=" + x + " y=" + y + " p1=" + param1 + " p2=" + param2 + " panelTime=" + time);
    }

    /** Identify pad-generated inputs that overlap rotary/joystick navigation. Parameters: event/raw keyboard ID. Returns: navigation match. */
    private static boolean isPadNavigation(ATIPEvent event, int source) {
        if (!(event instanceof KeyEvent)) return false;
        int code = ((KeyEvent)event).getKeyCode();
        return code == 64 || code == 65 || (event instanceof JoystickEvent && code == 22 && source == 9);
    }

    /** Prepare capabilities before OEM startService. Parameters: proxy/config. Returns: the config to send. */
    public static ServiceConfiguration prepare(DSICarplaySafeProxy proxy, ServiceConfiguration config) {
        return prepare(proxy, config, new File(CarPlayMenuConfig.ROOT));
    }

    /** Sample persisted mode once per connection. Parameters: proxy/config/runtime root. Returns: the session's config. */
    static ServiceConfiguration prepare(DSICarplaySafeProxy proxy, ServiceConfiguration config, File root) {
        synchronized (proxy) {
            current = null; pending = null;
            try {
                String mode = override();
                if (mode == null) mode = CarPlayMenuConfig.touchpadMode(root);
                else mode = "true".equals(mode) ? CarPlayMenuConfig.PAD_DOT : CarPlayMenuConfig.PAD_SWIPE;
                boolean pointer = CarPlayMenuConfig.PAD_DOT.equals(mode);
                PointerGeometry g = pointer ? PointerGeometry.from(config) : null;
                report("MODE mode=" + mode + " features=" + config.inputFeatures + " resolution="
                    + config.screenResolution + ":" + config.xResolution + "x" + config.yResolution
                    + " offset=" + config.xOffset + "," + config.yOffset + " pad="
                    + config.touchpadXResolution + "x" + config.touchpadYResolution
                    + " geometry=" + (g == null ? "rejected" : g.width + "x" + g.height));
                if (CarPlayMenuConfig.PAD_OFF.equals(mode)) pending = new Session(proxy, config, null);
                if (g != null) {
                    // Another connection may reuse the caller's original configuration.
                    ServiceConfiguration advertised = new ServiceConfiguration(config.initialAppState, config.initialResources,
                        config.screenResolution, config.xResolution, config.yResolution, config.xOffset, config.yOffset,
                        config.displayName, config.useRightHandDrive, config.touchpadXResolution, config.touchpadYResolution,
                        config.bluetoothIdentities, config.startInNightMode, config.physicalDisplayHeight,
                        config.physicalDisplayWidth, config.inputFeatures | 4);
                    pending = new Session(proxy, advertised, g);
                    config = advertised;
                }
            } catch (Throwable error) { report(error); }
            notifyHmi();
            return config;
        }
    }

    /** Publish only a successfully returned matching start call. Parameters: proxy/config. Returns: none. */
    public static void started(DSICarplaySafeProxy proxy, ServiceConfiguration config) {
        synchronized (proxy) {
            Session candidate = pending;
            if (candidate != null && candidate.proxy == proxy && candidate.source == config) {
                current = candidate; pending = null;
                report("SESSION_STARTED dot=" + (candidate.geometry != null));
                notifyHmi();
            } else report("SESSION_STARTED pending=" + (candidate != null) + " matched=false");
        }
    }

    /** Revoke service identity without touching EAL from the service thread. Parameters: proxy. Returns: none. */
    public static void disconnected(DSICarplaySafeProxy proxy) {
        synchronized (proxy) {
            if (current != null && current.proxy == proxy) current = null;
            if (pending != null && pending.proxy == proxy) pending = null;
            notifyHmi();
        }
    }

    /** Add an owned child before the original screen connects. Parameters: OEM screen. Returns: same screen. */
    public static Screen attach(Screen screen) {
        try {
            if (screen != null) report("SCREEN_FACTORY class=" + screen.getClass().getName() + " id=" + screen.getID());
            if (screen instanceof AbstractScreenWidget && screen.getID() == SCREEN)
                ((AbstractScreenWidget)screen).add(new CursorOverlay());
        } catch (Throwable error) { report(error); }
        return screen;
    }

    /** Register on the owning HMI thread. Parameters: connected overlay. Returns: none. */
    static void register(CursorOverlay overlay) { overlays.addElement(overlay); }
    /** Forget a disconnected screen. Parameters: overlay. Returns: none. */
    static void unregister(CursorOverlay overlay) { overlays.removeElement(overlay); }
    /** Read the immutable active identity. Parameters: none. Returns: session or null. */
    static Session session() {
        Session active = current;
        return active != null && active.geometry != null && enabled() ? active : null;
    }

    /** Ask TimerSyncer to deliver lifecycle cleanup on HMI threads. Parameters: none. Returns: none. */
    private static void notifyHmi() {
        Object[] copy;
        synchronized (overlays) { copy = overlays.toArray(); }
        for (int i = 0; i < copy.length; i++) {
            try { ((CursorOverlay)copy[i]).requestSync(); }
            catch (Throwable error) { report(error); }
        }
    }

    /** Intercept only events for a connected P1002 video screen. Parameters: OEM event. Returns: consumed flag. */
    public static boolean intercept(ATIPEvent event) {
        try {
            if (!(event.getReceiver() instanceof IRootWindow)) return false;
            return interceptWindow((IRootWindow)event.getReceiver(), event, -1);
        } catch (Throwable error) { report(error); return false; }
    }

    /** Intercept an event at its resolved window. Parameters: OEM window/event/raw source. Returns: consumed. */
    private static boolean interceptWindow(IRootWindow window, ATIPEvent event, int source) {
        try {
            if (window == null) return false;
            Screen screen = window.getCurrentScreen();
            for (int i = 0; i < overlays.size(); i++) {
                CursorOverlay overlay = (CursorOverlay)overlays.elementAt(i);
                if (!overlay.owns(window)) continue;
                if (screen == null || screen.getID() != SCREEN || session() == null) {
                    overlay.clear(); return false;
                }
                if (event instanceof TouchEvent) return overlay.touch((TouchEvent)event);
                if (isPadNavigation(event, source)) return overlay.capturingPad(source);
                if (source == 1 && event instanceof KeyEvent
                        && ((KeyEvent)event).getKeyCode() == KeyEvent.INC_MENU_ENTER) {
                    if (event.getID() == KeyEvent.KEY_TURNED) overlay.yieldToRotary();
                    else if (event.getID() == KeyEvent.KEY_PRESSED || event.getID() == KeyEvent.KEY_RELEASED)
                        return overlay.knobKey(event.getID() == KeyEvent.KEY_PRESSED);
                }
            }
        } catch (Throwable error) { report(error); }
        return false;
    }

    /** Send one contact frame only to the live CarPlay service generation. */
    static boolean sendTouch(Session expected, int count, int x, int y) {
        synchronized (expected.proxy) {
            if (session() != expected) return false;
            try {
                expected.proxy.postTouchEvent(1, count, new org.dsi.ifc.carplay.TouchEvent[] {
                    new org.dsi.ifc.carplay.TouchEvent(x, y)
                });
                return true;
            } catch (Throwable error) { report(error); return false; }
        }
    }

    /** Deliver a matched pair without racing synchronized service removal. Parameters: generation/x/y. Returns: delivery success. */
    static boolean tap(Session expected, int x, int y) {
        synchronized (expected.proxy) {
            if (session() != expected) return false;
            boolean sent = false;
            try {
                expected.proxy.postTouchEvent(1, 1, new org.dsi.ifc.carplay.TouchEvent[] {
                    new org.dsi.ifc.carplay.TouchEvent(x, y)
                });
                sent = true;
            } catch (Throwable error) { report(error); }
            finally {
                try { expected.proxy.postTouchEvent(1, 0, new org.dsi.ifc.carplay.TouchEvent[] {
                    new org.dsi.ifc.carplay.TouchEvent(x, y)
                }); }
                catch (Throwable error) { sent = false; report(error); }
            }
            return sent;
        }
    }

    /** Emit bounded error context to the existing HMI log. Parameters: error. Returns: none. */
    static void report(Throwable error) { report("ERROR " + error); }
    static synchronized void report(String detail) {
        if (diagnosticLines >= 96) return;
        diagnosticLines++;
        try { Log.w("P1002Cursor", detail); }
        catch (Throwable ignored) { }
    }
}
