package com.veintc.carplay.touchcursor;

import de.audi.atip.hmi.IRootWindow;
import de.audi.atip.hmi.KbdService;
import de.audi.atip.hmi.event.TimerSyncer;
import de.audi.atip.hmi.event.TouchEvent;
import de.audi.atip.timer.Timer;
import de.audi.atip.timer.TimerListener;
import de.esolutions.hmi.widgets.audi.base.InitializationContext;
import de.esolutions.hmi.widgets.audi.base.RedrawContext;
import de.esolutions.hmi.widgets.audi.base.eal.EALManager;
import de.esolutions.hmi.widgets.audi.evo.widgets.ContainerController;
import de.esolutions.hmi.widgets.audi.evo.high.widgets.ContainerRendererHigh;

/** A real OEM child widget owns the dot and follows screen connect/disconnect. */
public final class CursorOverlay extends ContainerController implements PadGestures.Output, TimerListener {
    private static final long CLICK_FEEDBACK_MS = 140L;
    static final long IDLE_TIMEOUT_MS = 4500L;
    private static final long WAKE_CLICK_GUARD_MS = 200L;
    private static final long STOCK_INPUT_WAKE_GUARD_MS = 250L;
    private Thread owner;
    private IRootWindow root;
    private KbdService keyboard;
    private int previousMode = -1;
    private Timer idle;
    private Timer feedback;
    private Timer pairHeartbeat;
    private volatile Timer sync;
    private int screenWidth, screenHeight;
    private CursorDotView dot;
    private PadGestures gesture;
    private boolean visible, knobConsumed;
    private long lastInput, wakeTime, stockGuardUntil;
    private int anchorX, anchorY, sampleX, sampleY;
    private P1002CursorRuntime.Session bound;
    private boolean captured;
    private boolean failed;
    private boolean renderReported;
    private boolean touchReported;
    private boolean feedbackActive;

    /** Create an inert main-screen child in the OEM above-screen layer. Parameters: none. Returns: overlay controller. */
    public CursorOverlay() {
        setBounds(0, 0, 1, 1); setVisible(true); setEnabled(false);
        setScreenLayer(1); setRenderer(new Renderer(this));
    }

    /** Keep pixel coordinates independent of container animations. Parameters: none. Returns: unit scale. */
    public float getScaling() { return 1; }
    /** Disable drawer translation for this owned overlay. Parameters: none. Returns: zero x translation. */
    public float getTransX() { return 0; }
    /** Disable drawer translation for this owned overlay. Parameters: none. Returns: zero y translation. */
    public float getTransY() { return 0; }
    /** Keep the disk's own alpha channel authoritative. Parameters: none. Returns: full parent opacity. */
    public float getOpacity() { return 1; }

    /** Connect through the OEM lifecycle and capture its exact window. Parameters: context. Returns: none. */
    public void connected(InitializationContext context) {
        owner = Thread.currentThread(); failed = false;
        renderReported = false; touchReported = false;
        try {
            root = context.getRootWindow();
            keyboard = context.getTerminal().getKbdService();
            super.connected(context);
            EALManager manager = (EALManager)context.getTerminal().getGUIManager();
            screenWidth = manager.getScreenWidth(); screenHeight = manager.getScreenHeight();
            P1002CursorRuntime.report("OVERLAY_CONNECTED screen=" + screenWidth + "x" + screenHeight
                + " root=" + (root == null ? "null" : root.getClass().getName()) + " keyboard="
                + (keyboard == null ? -1 : keyboard.getCurrentKeyboardType()));
            setBounds(0, 0, screenWidth, screenHeight);
            idle = new Timer("CarPlayCursorIdle", IDLE_TIMEOUT_MS, true, new TimerSyncer(this));
            feedback = new Timer("P1002WhiteDotFeedback", CLICK_FEEDBACK_MS, true, new TimerSyncer(this));
            pairHeartbeat = new Timer("CarPlayCursorPair", 160, true, new TimerSyncer(this));
            sync = new Timer("CarPlayCursorSession", 1, true, new TimerSyncer(this));
            P1002CursorRuntime.register(this);
        } catch (Throwable error) { failed = true; clear(); P1002CursorRuntime.report(error); }
    }

    /** Clean up on the same HMI thread before OEM node destruction. Parameters: none. Returns: none. */
    public void disconnecting() {
        clear();
        if (idle != null) idle.cancel();
        feedback = null; pairHeartbeat = null;
        Timer old = sync; sync = null;
        if (old != null) old.cancel();
        P1002CursorRuntime.unregister(this);
        try { super.disconnecting(); }
        catch (Throwable error) { P1002CursorRuntime.report(error); }
        finally { root = null; owner = null; }
    }

    /** Match the event window without a global combi lookup. Parameters: window. Returns: ownership. */
    boolean owns(IRootWindow window) { return root == window && owner == Thread.currentThread(); }
    /** Report whether a functioning gesture owns pad keys. Parameters: none. Returns: capture flag. */
    boolean capturing() { return captured && !failed && bound == P1002CursorRuntime.session(); }

    /** Match the reviewed Audi pad paths; preserve unknown and shared AB3 joystick inputs.
     * Parameters: raw DSI keyboard ID. Returns: whether this cursor owns that pad. */
    boolean capturingPad(int source) {
        return capturing() && P1002CursorRuntime.matchesPad(keyboard, source);
    }

    /** Hand control back to the main rotary knob while retaining the pointer position. */
    void yieldToRotary() {
        if (gesture == null) return;
        gesture.softTimeout();
        visible = false;
        hide();
        idle.cancel();
        stockGuardUntil = System.currentTimeMillis() + STOCK_INPUT_WAKE_GUARD_MS;
        releaseCapture();
        root.repaint();
    }

    /** Bind a fresh service identity only when native drawing is ready. Parameters: none. Returns: ready status. */
    private boolean ready() {
        if (owner != Thread.currentThread() || failed || dot == null) return false;
        P1002CursorRuntime.Session next = P1002CursorRuntime.session();
        if (next != null && !next.geometry.fits(screenWidth, screenHeight)) { clear(); return false; }
        if (next != bound) {
            clear(); bound = next;
            if (bound != null) gesture = new PadGestures(bound.geometry.width,
                bound.geometry.height, 1024, false, this);
        }
        return bound != null && gesture != null;
    }

    /** Process one pad event, acknowledging drawing before consuming. Parameters: OEM touch event. Returns: consumed flag. */
    boolean touch(TouchEvent event) {
        if (!touchReported) {
            touchReported = true;
            P1002CursorRuntime.Session next = P1002CursorRuntime.session();
            P1002CursorRuntime.report("OVERLAY_TOUCH event=" + event.getID()
                + " owner=" + (owner == Thread.currentThread()) + " failed=" + failed + " dot=" + (dot != null)
                + " session=" + (next != null) + " fits=" + (next != null && next.geometry.fits(screenWidth, screenHeight))
                + " screen=" + screenWidth + "x" + screenHeight);
        }
        try { return handleTouch(event); }
        catch (Throwable error) { failed = true; clear(); P1002CursorRuntime.report(error); return false; }
    }

    private boolean handleTouch(TouchEvent event) {
        if (!ready()) return false;
        long now = System.currentTimeMillis();
        if (expireIdle(now)) root.repaint();
        int id = event.getID();
        if (id == TouchEvent.TOUCH_PAD_PRESSED) {
            if (now < stockGuardUntil || event.isPalm()) return false;
            int mode = keyboard.getRecognizerMode();
            if (mode != 6) {
                if (!keyboard.setRecognizerMode(6)) { clear(); return false; }
                if (previousMode == -1) previousMode = mode;
            }
            captured = true;
            sampleX = anchorX = toPad(event.getX(), bound.geometry.padWidth);
            sampleY = anchorY = toPad(event.getY(), bound.geometry.padHeight);
        } else if (!captured) return false;

        if (event.isPalm() || id == TouchEvent.TOUCH_PAD_PALM || id == TouchEvent.TOUCH_PAD_SCROLL) {
            gesture.cancel();
        } else if (id == TouchEvent.TOUCH_PAD_RELEASED) {
            gesture.sample(0, sampleX, sampleY, 0, 0, false, now);
        } else if (id == TouchEvent.TOUCH_PAD_MOVED_ABS || id == TouchEvent.TOUCH_PAD_MOVED_REL
                || id == TouchEvent.TOUCH_PAD_PRESSED) {
            if (id == TouchEvent.TOUCH_PAD_MOVED_REL) {
                sampleX -= 2 * signedByte(event.getX());
                sampleY -= 2 * signedByte(event.getY());
            } else if (id != TouchEvent.TOUCH_PAD_PRESSED) {
                sampleX = toPad(event.getX(), bound.geometry.padWidth);
                sampleY = toPad(event.getY(), bound.geometry.padHeight);
            }
            int fingers = event.getFingerCount();
            int dx = sampleX - anchorX, dy = sampleY - anchorY;
            boolean wake = fingers == 2 || fingers == 1 && dx * dx + dy * dy >= 42 * 42;
            if (!visible && wake) {
                visible = true;
                wakeTime = now;
            }
            gesture.sample(fingers, sampleX, sampleY, event.getDistance(), event.getAngle(), false, now);
        } else if (id != TouchEvent.TOUCH_PAD_TAPPED && id != TouchEvent.TOUCH_PAD_DOUBLETAPPED) {
            return false;
        }
        lastInput = now;
        if (visible && !show(gesture.x(), gesture.y())) { clear(); return false; }
        if (!visible && id == TouchEvent.TOUCH_PAD_RELEASED) releaseCapture();
        else idle.restart();
        root.repaint();
        return true;
    }

    private static int toPad(int coordinate, int resolution) { return coordinate * 1024 / resolution; }
    private static int signedByte(int value) { return value > 127 ? value - 256 : value; }

    boolean knobKey(boolean pressed) {
        if (!pressed && knobConsumed) {
            knobConsumed = false;
            if (gesture != null) gesture.knobUp(System.currentTimeMillis());
            return true;
        }
        if (!pressed || !ready()) return false;
        knobConsumed = false;
        long now = System.currentTimeMillis();
        if (gesture.isTwoFingers()) { knobConsumed = true; return true; }
        if (!visible || now - wakeTime < WAKE_CLICK_GUARD_MS) {
            yieldToRotary();
            return false;
        }
        knobConsumed = gesture.knobDown(now);
        if (knobConsumed) { lastInput = now; idle.restart(); }
        return knobConsumed;
    }

    public boolean hasPairInput() { return PinchTransport.get().available(); }

    public void touch(int count, int x, int y, int bx, int by, boolean pair) {
        if (pair) {
            PinchTransport transport = PinchTransport.get();
            transport.touch(count, x, y, bx, by);
            if (pairHeartbeat != null) {
                if (transport.held()) pairHeartbeat.restart();
                else pairHeartbeat.cancel();
            }
        } else if (bound != null && P1002CursorRuntime.sendTouch(bound, count, x, y) && gesture.knobHeld()) {
            feedbackActive = feedback != null;
            if (feedbackActive && show(x, y)) feedback.restart();
        }
    }

    /** Draw within the negotiated rectangle on this widget's private node. Parameters: video x/y. Returns: draw success. */
    public boolean show(int x, int y) {
        return owner == Thread.currentThread() && bound != null && bound == P1002CursorRuntime.session()
            && dot != null && dot.show(bound.geometry.offsetX + x, bound.geometry.offsetY + y, feedbackActive);
    }

    /** Hide only this dot. Parameters: none. Returns: none. */
    public void hide() {
        if (owner != Thread.currentThread()) return;
        stopFeedback();
        if (dot != null) dot.hide();
    }
    public void click(int x, int y) {
        touch(1, x, y, 0, 0, false);
        touch(0, x, y, 0, 0, false);
    }

    private void stopFeedback() {
        feedbackActive = false;
        if (feedback != null) feedback.cancel();
    }

    /** Clear capture and restore our keyboard mode without overwriting a newer OEM mode. Parameters: none. Returns: none. */
    void clear() {
        if (owner != Thread.currentThread()) return;
        if (gesture != null) gesture.softTimeout();
        if (pairHeartbeat != null) pairHeartbeat.cancel();
        visible = false;
        hide();
        gesture = null; bound = null;
        releaseCapture();
    }

    /** End expired capture while retaining the last pointer position. Parameters: time. Returns: whether hidden. */
    private boolean expireIdle(long now) {
        if (gesture == null || !visible && !captured || now - lastInput < IDLE_TIMEOUT_MS) return false;
        gesture.softTimeout();
        visible = false;
        hide();
        releaseCapture();
        return true;
    }

    /** Release pad ownership and restore its previous mode. Parameters: none. Returns: none. */
    private void releaseCapture() {
        int restore = previousMode;
        previousMode = -1; captured = false;
        try {
            if (restore >= 0 && keyboard != null && keyboard.getRecognizerMode() == 6)
                keyboard.setRecognizerMode(restore);
        } catch (Throwable error) { failed = true; P1002CursorRuntime.report(error); }
    }

    /** Schedule a service-thread update without accessing native nodes. Parameters: none. Returns: none. */
    void requestSync() {
        Timer timer = sync;
        if (timer != null) timer.restart();
    }

    /** Hide stale cursor through TimerSyncer's HMI event. Parameters: timer. Returns: none. */
    public void fireTimer(Timer timer) {
        if (owner != Thread.currentThread()) return;
        if (bound != P1002CursorRuntime.session()) clear();
        else if (timer == idle) expireIdle(System.currentTimeMillis());
        else if (timer == pairHeartbeat && pairHeartbeat != null) {
            PinchTransport transport = PinchTransport.get();
            transport.renew();
            if (transport.held()) pairHeartbeat.restart();
        }
        else if (timer == feedback && feedbackActive) {
            feedbackActive = false;
            if (gesture != null && visible) show(gesture.x(), gesture.y());
        }
        if (root != null) root.repaint();
    }
    /** Ignore cancellation notification. Parameters: timer. Returns: none. */
    public void cancelTimer(Timer timer) { }

    /** OEM renderer extension; it receives an already prepared child context. */
    private static final class Renderer extends ContainerRendererHigh {
        private final CursorOverlay overlay;
        /** Bind an owned controller. Parameters: overlay. Returns: renderer. */
        Renderer(CursorOverlay overlay) { super(overlay); this.overlay = overlay; }
        /** Let OEM create the private node, then bind the dot to it. Parameters: redraw context. Returns: none. */
        public void render(RedrawContext context) {
            try {
                super.render(context);
                if (overlay.dot == null && getNode() != null && getNode().isValid())
                    overlay.dot = new CursorDotView(getEALManager(), getNode(), 0);
                if (!overlay.renderReported) {
                    overlay.renderReported = true;
                    P1002CursorRuntime.report("OVERLAY_RENDER node=" + (getNode() != null)
                        + " valid=" + (getNode() != null && getNode().isValid())
                        + " dot=" + (overlay.dot != null) + " eal="
                        + getEALManager().getScreenWidth() + "x" + getEALManager().getScreenHeight());
                }
                P1002CursorRuntime.Session s = P1002CursorRuntime.session();
                if (s != null && !s.geometry.fits(getEALManager().getScreenWidth(), getEALManager().getScreenHeight())) {
                    overlay.failed = true; overlay.clear();
                } else if (overlay.bound != s) overlay.clear();
            } catch (Throwable error) { overlay.failed = true; overlay.clear(); P1002CursorRuntime.report(error); }
        }
        /** Release our texture before OEM destroys its parent. Parameters: none. Returns: none. */
        public void disconnect() {
            if (overlay.dot != null) overlay.dot.dispose();
            overlay.dot = null;
            super.disconnect();
        }
    }
}
