import com.veintc.carplay.touchcursor.CursorDotView;
import com.veintc.carplay.touchcursor.WhiteDot;
import java.lang.reflect.*;
import java.nio.ByteBuffer;
import de.esolutions.hmi.widgets.audi.base.eal.*;
import sun.misc.Unsafe;

/** Exercises the real dot-view implementation with acknowledged EAL test doubles. */
public final class CursorDotViewLifecycleTest {
    private static final class Node implements InvocationHandler {
        boolean valid = true, visible, fail; int removals, calls; float x, y;
        /** Record native-node operations. Parameters: proxy/method/args. Returns: typed acknowledgement. */
        public Object invoke(Object proxy, Method method, Object[] args) {
            calls++;
            if (fail) throw new IllegalStateException("node failure");
            if (method.getName().equals("isValid")) return Boolean.valueOf(valid);
            if (method.getName().equals("setVisible")) visible = ((Boolean)args[0]).booleanValue();
            if (method.getName().equals("setPosition")) { x = ((Float)args[0]).floatValue(); y = ((Float)args[1]).floatValue(); }
            if (method.getName().equals("remove")) { removals++; return Boolean.TRUE; }
            if (method.getReturnType() == boolean.class) return Boolean.FALSE;
            if (method.getReturnType() == int.class) return Integer.valueOf(0);
            if (method.getReturnType() == float.class) return Float.valueOf(0);
            return null;
        }
    }
    public static class Manager extends EALManager {
        IWrappedNode3DImage image; ByteBuffer pixels; int creates, destroys;
        /** Compile the real OEM constructor signature; tests bypass native setup. Parameters: none. Returns: manager. */
        public Manager() { super(null); }
        /** Retain submitted pixel bytes. Parameters: OEM texture fields. Returns: null test descriptor. */
        public TextureDescription createTextureDescription(ByteBuffer p, int format, int width, int height, ITextureCache cache, Object key) {
            require(p.isDirect() && width == WhiteDot.SIZE && height == WhiteDot.SIZE &&
                p.remaining() == width * height * 4, "native texture contract"); pixels = p; return null;
        }
        /** Acknowledge one image creation. Parameters: OEM creation fields. Returns: test node. */
        public IWrappedNode3DImage createImage3D(IWrappedNode3D parent, String name, TextureDescription texture, int index, boolean flag, Object key) {
            creates++; return image;
        }
        /** Record only the owned node's disposal. Parameters: node. Returns: none. */
        public void destroy(IWrappedNode3D node) { require(node == image, "only owned image destroyed"); destroys++; }
    }
    /** Assert a lifecycle invariant. Parameters: condition/message. Returns: none; throws on failure. */
    private static void require(boolean condition, String message) {
        if (!condition) throw new IllegalStateException(message);
    }
    /** Create an acknowledged interface node. Parameters: type/handler. Returns: interface proxy. */
    private static Object node(Class type, Node handler) {
        return Proxy.newProxyInstance(type.getClassLoader(), new Class[] {type}, handler);
    }
    /** Replay node lifetime, thread confinement and draw failure. Parameters: args unused. Returns: none. */
    public static void main(String[] args) throws Exception {
        Field access = Unsafe.class.getDeclaredField("theUnsafe"); access.setAccessible(true);
        Unsafe unsafe = (Unsafe)access.get(null);
        Manager manager = (Manager)unsafe.allocateInstance(Manager.class);
        Node parentState = new Node(), imageState = new Node();
        IWrappedNode3D parent = (IWrappedNode3D)node(IWrappedNode3D.class, parentState);
        manager.image = (IWrappedNode3DImage)node(IWrappedNode3DImage.class, imageState);
        final CursorDotView view = new CursorDotView(manager, parent, 0);
        require(view.show(100, 200) && manager.creates == 1 && imageState.visible, "draw acknowledged");
        require(imageState.x == 91 && imageState.y == 191 && view.show(110, 210) && manager.creates == 1, "centre and reuse");
        final boolean[] foreign = new boolean[3]; int before = imageState.calls;
        Thread thread = new Thread(new Runnable() {
            /** Attempt prohibited cross-thread access. Parameters: none. Returns: none. */
            public void run() { foreign[0] = view.show(0, 0); foreign[1] = view.hide(); foreign[2] = view.dispose(); }
        });
        thread.start(); thread.join(3000);
        require(!thread.isAlive() && !foreign[0] && !foreign[1] && !foreign[2] && imageState.calls == before, "native calls confined to owner");
        require(view.hide() && !imageState.visible, "owned hide");
        require(view.dispose() && manager.destroys == 1 && parentState.removals == 1, "owned node destroyed once");
        require(view.dispose() && manager.destroys == 1, "idempotent dispose");
        CursorDotView failing = new CursorDotView(manager, parent, 0);
        imageState.fail = true;
        require(!failing.show(1, 1) && !failing.show(2, 2), "draw failure never acknowledged");
        imageState.fail = false; require(failing.dispose(), "cleanup after partial creation");
        parentState.valid = false;
        require(!new CursorDotView(manager, parent, 0).show(1, 1), "invalid OEM parent rejected");
        System.out.println("P1002_DOT_VIEW_LIFECYCLE_HOST_PASS");
    }
}
