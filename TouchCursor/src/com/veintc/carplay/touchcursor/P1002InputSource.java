package com.veintc.carplay.touchcursor;

import java.util.WeakHashMap;
import com.luka.carplay.input.ConsoleKeyCarPlay;
import de.audi.atip.hmi.event.ATIPEvent;
import de.audi.atip.hmi.event.KeyEvent;
import de.audi.atip.keyhandling.IKeyEventDistributor;
import de.esolutions.fw.comm.core.method.MethodException;
import de.esolutions.fw.comm.dsi.keypanel.DSIKeyPanelReply;

/** Keep raw DSI keyboard identity across the OEM asynchronous event queue.
 * No timing heuristic, event subclass, or strong reference to queued events. */
public final class P1002InputSource {
    private static final ThreadLocal producer = new ThreadLocal();
    private static final WeakHashMap queued = new WeakHashMap();
    private static final WeakHashMap comboPresses = new WeakHashMap();

    private static final class Source {
        final int padSource;
        final int releasedKey;

        Source(int padSource, int releasedKey) {
            this.padSource = padSource;
            this.releasedKey = releasedKey;
        }
    }

    /** Enter one synchronous OEM producer scope. Parameters: raw keyboard ID.
     * Returns: previous thread-local scope, restored by the injected finally. */
    public static Object enter(int keyboard) {
        return enter(keyboard, 0);
    }

    private static Object enter(int keyboard, int releasedKey) {
        Object previous = producer.get();
        int padSource = P1002CursorRuntime.enabled() || P1002CursorRuntime.padDisabled() ? keyboard : -1;
        producer.set(padSource == -1 && releasedKey == 0 ? null : new Source(padSource, releasedKey));
        return previous;
    }

    /** Restore a nested producer even after an OEM exception.
     * Parameters: prior scope returned by enter. Returns: none. */
    public static void leave(Object previous) { producer.set(previous); }

    public static void updateKey2(DSIKeyPanelReply reply, int keyboard, int key, int state, int time, int valid)
            throws MethodException {
        int releasedKey = 0;
        if (keyboard == 1 && state == 0 && valid == 1) {
            if (key == 4) releasedKey = KeyEvent.KEY_NAV;
            if (key == 3) releasedKey = KeyEvent.KEY_TEL;
        }
        Object prior = enter(keyboard, releasedKey);
        try { reply.updateKey2(keyboard, key, state, time, valid); }
        finally { leave(prior); }
    }

    public static void updateEncoder2(DSIKeyPanelReply reply, int keyboard, int key, int count, int time, int valid)
            throws MethodException {
        Object prior = enter(keyboard);
        try { reply.updateEncoder2(keyboard, key, count, time, valid); }
        finally { leave(prior); }
    }

    public static void updateGesture2(DSIKeyPanelReply reply, int keyboard, int gesture, int fingers, boolean palm,
            int x, int y, int param1, int param2, int time, int valid) throws MethodException {
        Object prior = enter(keyboard);
        try {
            P1002CursorRuntime.tracePadGesture(keyboard, gesture, fingers, palm, x, y, param1, param2, time, valid);
            reply.updateGesture2(keyboard, gesture, fingers, palm, x, y, param1, param2, time, valid);
        }
        finally { leave(prior); }
    }

    /** Tag the exact event before the original dispatcher enqueues it.
     * Parameters: OEM event. Returns: none; unscoped events stay unknown. */
    public static void enqueue(ATIPEvent event) {
        Source source = (Source)producer.get();
        if (source != null && source.padSource != -1 && event != null) {
            synchronized (queued) { queued.put(event, source); }
        }
    }

    /** The OEM combo detector emits a press during the physical release only for the short path. */
    public static void enqueueKey(ATIPEvent event) {
        Source source = (Source)producer.get();
        if (source != null && source.padSource == 1 && event instanceof KeyEvent
                && ((KeyEvent)event).getKeyCode() == KeyEvent.INC_MENU_ENTER)
            enqueue(event);
        if (source == null || source.releasedKey == 0 || event.getID() != KeyEvent.KEY_PRESSED) return;
        KeyEvent key = (KeyEvent)event;
        if (key.getKeyCode() == source.releasedKey && key.getTerminalID() == 0) {
            synchronized (comboPresses) { comboPresses.put(event, Boolean.TRUE); }
        }
    }

    public static void dispatchKeyPressed(IKeyEventDistributor distributor, KeyEvent event) {
        boolean fromPhysicalRelease;
        synchronized (comboPresses) { fromPhysicalRelease = comboPresses.remove(event) != null; }
        ConsoleKeyCarPlay.dispatchPressed(distributor, event, fromPhysicalRelease);
    }

    /** Take a single-use source tag on the HMI consumer thread.
     * Parameters: OEM event. Returns: raw keyboard ID, or -1 when unknown. */
    public static int take(ATIPEvent event) {
        Source source;
        synchronized (queued) { source = (Source)queued.remove(event); }
        return source == null ? -1 : source.padSource;
    }
}
