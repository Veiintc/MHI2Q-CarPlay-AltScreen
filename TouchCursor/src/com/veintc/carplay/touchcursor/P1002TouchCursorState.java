package com.veintc.carplay.touchcursor;

/**
 * P1002-independent cursor state machine. OEM event and DSI bindings call
 * this class; it does not select an HMI scene or send a CarPlay event itself.
 */
public final class P1002TouchCursorState {
    /** Rendering and CarPlay-touch callback supplied by the OEM binding. */
    public interface Sink {
        /** Show or move the cursor. Parameters: x/y in negotiated screen coordinates. Returns: ignored. */
        void show(int x, int y);

        /** Hide the cursor. Parameters: none. Returns: ignored. */
        void hide();

        /** Send one touchscreen contact. Parameters: pressed flag and x/y. Returns: ignored. */
        void touch(boolean pressed, int x, int y);
    }

    private final Sink sink;
    private final int width;
    private final int height;
    private int x;
    private int y;
    private boolean active;
    private boolean visible;
    private long lastInput;

    /**
     * Create a bounded cursor state machine.
     * Parameters: sink callback; width/height are negotiated CarPlay dimensions;
     * initialX/initialY are the initial cursor position; now is the monotonic time.
     * Returns: a new inactive state machine.
     */
    public P1002TouchCursorState(Sink sink, int width, int height,
                                 int initialX, int initialY, long now) {
        if (sink == null || width <= 0 || height <= 0) {
            throw new IllegalArgumentException("cursor geometry");
        }
        this.sink = sink;
        this.width = width;
        this.height = height;
        this.x = clamp(initialX, width);
        this.y = clamp(initialY, height);
        this.lastInput = now;
    }

    /** Start a CarPlay cursor session and show its current position.
     * Parameters: now is monotonic time. Returns: true when newly activated. */
    public boolean start(long now) {
        if (active) return false;
        active = true;
        lastInput = now;
        show();
        return true;
    }

    /** End a CarPlay cursor session and hide its owned drawing.
     * Parameters: none. Returns: true when a session was active. */
    public boolean stop() {
        if (!active) return false;
        active = false;
        if (visible) sink.hide();
        visible = false;
        return true;
    }

    /** Apply one relative touchpad movement.
     * Parameters: dx/dy are touchpad deltas; now is monotonic time.
     * Returns: true when the active cursor moved. */
    public boolean move(int dx, int dy, long now) {
        if (!active) return false;
        x = clampLong((long) x + dx, width);
        y = clampLong((long) y + dy, height);
        lastInput = now;
        show();
        return true;
    }

    /** Send a touchscreen press and release at the cursor.
     * Parameters: now is monotonic time. Returns: true when delivered. */
    public boolean tap(long now) {
        if (!active) return false;
        lastInput = now;
        show();
        sink.touch(true, x, y);
        sink.touch(false, x, y);
        return true;
    }

    /** Hide after the configured idle period without changing position.
     * Parameters: now is monotonic time; timeoutMs must be nonnegative.
     * Returns: true when the cursor was hidden by this call. */
    public boolean hideIfIdle(long now, long timeoutMs) {
        if (!active || !visible || timeoutMs < 0 || now - lastInput < timeoutMs) return false;
        sink.hide();
        visible = false;
        return true;
    }

    /** Return the current x coordinate. Parameters: none. Returns: bounded x. */
    public int x() { return x; }

    /** Return the current y coordinate. Parameters: none. Returns: bounded y. */
    public int y() { return y; }

    /** Return whether the session is active. Parameters: none. Returns: active flag. */
    public boolean isActive() { return active; }

    /** Return whether the owned drawing is visible. Parameters: none. Returns: visibility flag. */
    public boolean isVisible() { return visible; }

    /** Show the cursor through the injected sink. Parameters: none. Returns: none. */
    private void show() {
        sink.show(x, y);
        visible = true;
    }

    /** Clamp a coordinate to a screen extent. Parameters: value/extent. Returns: [0, extent-1]. */
    private static int clamp(int value, int extent) {
        return clampLong(value, extent);
    }

    /** Clamp a long coordinate without integer overflow. Parameters: value/extent. Returns: [0, extent-1]. */
    private static int clampLong(long value, int extent) {
        if (value < 0) return 0;
        if (value >= extent) return extent - 1;
        return (int) value;
    }
}
