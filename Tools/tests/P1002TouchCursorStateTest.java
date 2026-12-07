import com.veintc.carplay.touchcursor.P1002TouchCursorState;

/** Host test for the OEM-independent P1002 cursor state machine. */
public final class P1002TouchCursorStateTest {
    private static final class Sink implements P1002TouchCursorState.Sink {
        int shows, hides, touches;
        int x, y;
        public void show(int x, int y) { shows++; this.x = x; this.y = y; }
        public void hide() { hides++; }
        public void touch(boolean pressed, int x, int y) { touches++; }
    }

    /** Check state transitions, clamping and idle hiding. Parameters: none. Returns: none. */
    public static void main(String[] args) {
        Sink sink = new Sink();
        P1002TouchCursorState state = new P1002TouchCursorState(sink, 800, 480, 400, 240, 0);
        require(state.start(10) && sink.shows == 1, "start");
        require(state.move(1000, -1000, 20) && state.x() == 799 && state.y() == 0, "clamp");
        require(state.tap(30) && sink.touches == 2, "tap press release");
        require(!state.hideIfIdle(100, 100), "timeout boundary");
        require(state.hideIfIdle(131, 100) && !state.isVisible(), "idle hide");
        require(state.stop() && sink.hides == 1, "stop leaves already hidden cursor");
        require(!state.move(1, 1, 200) && !state.tap(200), "inactive ignored");
        System.out.println("P1002_CURSOR_STATE_PASS");
    }

    /** Fail a test invariant. Parameters: condition/message. Returns: none; throws on failure. */
    private static void require(boolean condition, String message) {
        if (!condition) throw new IllegalStateException(message);
    }
}
