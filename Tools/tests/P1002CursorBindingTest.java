import com.veintc.carplay.touchcursor.P1002CursorRuntime;
import com.veintc.carplay.touchcursor.PointerGeometry;
import de.audi.atip.hmi.event.ATIPEvent;
import de.audi.atip.hmi.event.ATIPEventListener;
import org.dsi.ifc.carplay.ServiceConfiguration;

/** Host replay of unchanged ATIPEvent fallback and negotiated geometry.
 * The actual patched KeyInputListener route is covered by P1002CursorPipelineTest. */
public final class P1002CursorBindingTest {
    private static final class Receiver implements ATIPEventListener {
        int count;
        /** Count unconsumed OEM dispatch. Parameters: event. Returns: none. */
        public void processEvent(ATIPEvent event) { count++; }
    }
    private static final class Event extends ATIPEvent {
        /** Expose the OEM single-receiver constructor. Parameters: receiver. Returns: event. */
        Event(ATIPEventListener receiver) { super(receiver, 123); }
        /** Expose the OEM receiver-array constructor. Parameters: receivers. Returns: event. */
        Event(ATIPEventListener[] receivers) { super(receivers, 123); }
    }
    /** Assert a host invariant. Parameters: condition/message. Returns: none; throws if false. */
    private static void require(boolean value, String message) {
        if (!value) throw new IllegalStateException(message);
    }
    /** Test actual dispatch fallback and geometry enum/offset handling. Parameters: args unused. Returns: none. */
    public static void main(String[] args) {
        Receiver a = new Receiver(), b = new Receiver();
        for (int enabled = 0; enabled < 2; enabled++) {
            System.setProperty("p1002.touchcursor", enabled == 1 ? "true" : "false");
            new Event(a).dispatch();
            new Event(new ATIPEventListener[] {a, null, b}).dispatch();
            new Event((ATIPEventListener)null).dispatch();
        }
        require(a.count == 4 && b.count == 2, "OEM single/array/null fallback preserved");
        ServiceConfiguration c = new ServiceConfiguration();
        c.inputFeatures = 9; c.screenResolution = 3; c.xResolution = 780; c.yResolution = 468;
        c.xOffset = 20; c.yOffset = 5; c.touchpadXResolution = 256; c.touchpadYResolution = 256;
        c.physicalDisplayWidth = 174; c.physicalDisplayHeight = 105;
        PointerGeometry g = PointerGeometry.from(c);
        require(g.width == 780 && g.height == 468 && g.fits(800, 480), "video pixels and offsets");
        c.inputFeatures = 1;
        require(PointerGeometry.from(c) != null, "valid KeyPanel geometry does not require the OEM touch flag");
        c.inputFeatures = 9;
        require(!g.fits(799, 480) && !g.fits(800, 472), "reject other terminal geometry");
        c.screenResolution = 0; c.xOffset = 0; c.yOffset = 0;
        require(PointerGeometry.from(c).width == 800, "enum0");
        c.screenResolution = 1; require(PointerGeometry.from(c).height == 540, "enum1");
        c.screenResolution = 2; require(PointerGeometry.from(c).width == 1024, "enum2");
        c.screenResolution = 4; require(PointerGeometry.from(c) == null, "unknown enum rejected");
        c.screenResolution = 3; c.xOffset = Integer.MAX_VALUE;
        require(!PointerGeometry.from(c).fits(800, 480), "offset arithmetic cannot overflow");
        c.touchpadXResolution = 0; require(PointerGeometry.from(c) == null, "invalid pad rejected");
        System.out.println("P1002_CURSOR_BINDING_HOST_PASS");
    }
}
