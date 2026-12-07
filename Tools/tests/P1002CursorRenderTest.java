import com.veintc.carplay.touchcursor.CursorOverlay;
import com.veintc.carplay.touchcursor.P1002CursorRuntime;
import com.veintc.carplay.touchcursor.CursorDotView;
import de.audi.atip.base.IFrameworkAccess;
import de.esolutions.hmi.widgets.audi.base.*;
import de.esolutions.hmi.widgets.audi.base.eal.*;
import de.esolutions.hmi.widgets.audi.evo.high.HMITerminalImplMIB2High;
import de.esolutions.hmi.widgets.audi.evo.high.RedrawContextHigh;
import de.esolutions.hmi.widgets.audi.evo.high.widgets.ScreenRendererHigh;
import de.esolutions.hmi.widgets.audi.evo.high.widgets.CompositeRendererHigh;
import java.lang.reflect.*;
import java.util.ArrayList;
import sun.misc.Unsafe;

/** Exercise actual captured OEM screen/child renderer bytecode, with EAL endpoints substituted. */
public final class P1002CursorRenderTest {
    private static final class Node implements InvocationHandler {
        Object proxy, parent;
        boolean valid = true, visible;
        float x, y;
        /** Acknowledge only node operations. Parameters: proxy/method/args. Returns: typed field/default. */
        public Object invoke(Object receiver, Method method, Object[] args) {
            String name = method.getName();
            if (name.equals("equals")) return Boolean.valueOf(receiver == args[0]);
            if (name.equals("hashCode")) return Integer.valueOf(System.identityHashCode(receiver));
            if (name.equals("getParent")) return parent;
            if (name.equals("isValid")) return Boolean.valueOf(valid);
            if (name.equals("setVisible")) visible = ((Boolean)args[0]).booleanValue();
            if (name.equals("setPosition")) { x = ((Float)args[0]).floatValue(); y = ((Float)args[1]).floatValue(); }
            if (method.getReturnType() == boolean.class) return Boolean.TRUE;
            if (method.getReturnType() == int.class) return Integer.valueOf(0);
            if (method.getReturnType() == float.class) return Float.valueOf(0);
            return null;
        }
    }
    public static class Manager extends CursorDotViewLifecycleTest.Manager {
        IWrappedNode3D screens, above;
        IWrappedLayer layer;
        ArrayList<IWrappedNode3D> destroyed;
        ArrayList<Node> created;
        int layerIndex, layerWidth, layerHeight;
        String layerName;
        /** Declare the OEM constructor, bypassed in this host harness. Parameters: none. Returns: manager. */
        public Manager() { super(); }
        /** Supply the known main-display width. Parameters: none. Returns: 800 pixels. */
        public int getScreenWidth() { return 800; }
        /** Supply the known main-display height. Parameters: none. Returns: 480 pixels. */
        public int getScreenHeight() { return 480; }
        /** Return the host scene root. Parameters: none. Returns: isolated root. */
        public IWrappedNode3D getScreensNode() { return screens; }
        /** Observe the actual OEM layer request. Parameters: name/index/width/height. Returns: layer double. */
        public IWrappedLayer createLayer(String name, int index, int width, int height) {
            layerName = name; layerIndex = index; layerWidth = width; layerHeight = height; return layer;
        }
        /** Preserve the parent chosen by actual OEM rendering. Parameters: parent/name/size/index. Returns: owned node double. */
        public IWrappedNode3D createNode3D(IWrappedNode3D parent, String name, float width, float height, int index) {
            Node state = new Node(); state.parent = parent;
            state.proxy = service(IWrappedNode3D.class, state); created.add(state);
            return (IWrappedNode3D)state.proxy;
        }
        /** Record disposal order. Parameters: node. Returns: none. */
        public void destroy(IWrappedNode3D node) { destroyed.add(node); }
    }
    /** Instantiate a native interface double. Parameters: interface/handler. Returns: proxy. */
    private static Object service(Class type, InvocationHandler handler) {
        return Proxy.newProxyInstance(type.getClassLoader(), new Class[] {type}, handler);
    }
    /** Supply host terminal dependencies without native startup. Parameters: object/field/value. Returns: none. */
    private static void set(Object object, String name, Object value) throws Exception {
        for (Class type = object.getClass(); type != null; type = type.getSuperclass()) {
            try { Field f = type.getDeclaredField(name); f.setAccessible(true); f.set(object, value); return; }
            catch (NoSuchFieldException ignored) { }
        }
        throw new NoSuchFieldException(name);
    }
    /** Assert an OEM rendering contract. Parameters: flag/message. Returns: none; throws on failure. */
    private static void require(boolean flag, String message) {
        if (!flag) throw new IllegalStateException(message);
    }
    /** Replay actual layer selection, private-parent creation, dot visibility, and disposal order.
     * Parameters: args unused. Returns: none; does not validate native EAL or physical video occlusion. */
    public static void main(String[] args) throws Exception {
        Field field = Unsafe.class.getDeclaredField("theUnsafe"); field.setAccessible(true);
        Unsafe unsafe = (Unsafe)field.get(null);
        final Manager manager = (Manager)unsafe.allocateInstance(Manager.class);
        IFrameworkAccess fw = (IFrameworkAccess)service(IFrameworkAccess.class, new InvocationHandler() {
            /** Provide a non-null log channel for OEM static widget initialization. Parameters: proxy/method/args. Returns: typed default. */
            public Object invoke(Object proxy, Method method, Object[] args) {
                if (method.getName().equals("getLogChannel")) return new P1002KeyboardReplayTest.QuietLog();
                if (method.getName().equals("getLanguageMgr")) return service(method.getReturnType(), new InvocationHandler() {
                    /** Provide left-to-right layout for the OEM above layer. Parameters: proxy/method/args. Returns: true. */
                    public Object invoke(Object proxy, Method method, Object[] args) {
                        if (method.getName().equals("isLeftToRightOrientation")) return Boolean.TRUE;
                        return null;
                    }
                });
                if (method.getReturnType() == boolean.class) return Boolean.TRUE;
                if (method.getReturnType() == int.class) return Integer.valueOf(0);
                return null;
            }
        });
        AbstractWidget.setFrameworkAccess(fw);
        manager.created = new ArrayList<Node>(); manager.destroyed = new ArrayList<IWrappedNode3D>();
        manager.screens = (IWrappedNode3D)service(IWrappedNode3D.class, new Node());
        manager.above = (IWrappedNode3D)service(IWrappedNode3D.class, new Node());
        final Node image = new Node(); manager.image = (IWrappedNode3DImage)service(IWrappedNode3DImage.class, image);
        manager.layer = (IWrappedLayer)service(IWrappedLayer.class, new InvocationHandler() {
            /** Expose the isolated layer parent. Parameters: proxy/method/args. Returns: node or acknowledgement. */
            public Object invoke(Object proxy, Method method, Object[] args) {
                if (method.getName().equals("getNode")) return manager.above;
                if (method.getReturnType() == boolean.class) return Boolean.TRUE;
                return null;
            }
        });
        InvocationHandler dependencies = new InvocationHandler() {
            /** Supply layout/language dependencies. Parameters: proxy/method/args. Returns: typed service result. */
            public Object invoke(Object proxy, Method method, Object[] args) {
                if (method.getName().equals("getLanguageMgr")) return service(method.getReturnType(), this);
                if (method.getName().equals("getDistance")) return Integer.valueOf(((Integer)args[0]).intValue() == 1 ? 800 : 480);
                if (method.getReturnType() == boolean.class) return Boolean.TRUE;
                if (method.getReturnType() == int.class) return Integer.valueOf(0);
                return null;
            }
        };
        HMITerminalImplMIB2High terminal = (HMITerminalImplMIB2High)unsafe.allocateInstance(HMITerminalImplMIB2High.class);
        set(terminal, "ealManager", manager); set(terminal, "layout", service(Layout.class, dependencies));
        set(terminal, "framework", fw);
        AbstractScreenWidget screen = (AbstractScreenWidget)unsafe.allocateInstance(AbstractScreenWidget.class);
        set(screen, "terminal", terminal);
        ScreenRendererHigh screenRenderer = new ScreenRendererHigh(screen);
        CursorOverlay overlay = new CursorOverlay();
        set(overlay, "terminal", terminal); overlay.setBounds(0, 0, 800, 480);
        overlay.connected(new InitializationContext(terminal));
        Field failed = CursorOverlay.class.getDeclaredField("failed");
        failed.setAccessible(true);
        require(!failed.getBoolean(overlay), "actual overlay connection completes without an exception");
        Field sessionTimer = CursorOverlay.class.getDeclaredField("sync");
        sessionTimer.setAccessible(true);
        de.audi.atip.timer.Timer connectedTimer = (de.audi.atip.timer.Timer)sessionTimer.get(overlay);
        require(connectedTimer != null && connectedTimer.getDelay() > 0,
            "the actual OEM timer accepts the session timer delay");
        Field registrations = P1002CursorRuntime.class.getDeclaredField("overlays");
        registrations.setAccessible(true);
        require(((java.util.Vector)registrations.get(null)).contains(overlay), "connected overlay registered for input");
        CompositeRendererHigh renderer = (CompositeRendererHigh)overlay.getRenderer();
        renderer.setCompositesDirty(true);
        RedrawContextHigh context = (RedrawContextHigh)screenRenderer.createRedrawContextRoot();
        require(context.parentNode == null, "OEM root redraw context starts without a parent");
        screenRenderer.prepareRedrawContextForChildren(context, overlay);
        require(context.parentNode == manager.above && manager.layerIndex == 150
            && manager.layerName.equals("secondaryScreenAbove") && manager.layerWidth == 800 && manager.layerHeight == 480,
            "actual OEM screen layer 1 selects above layer at index 150");
        renderer.render(context);
        require(manager.created.size() == 1 && manager.created.get(0).parent == manager.above,
            "actual OEM composite renderer creates only its owned child under the above layer");
        require(manager.created.get(0).visible, "disabled input widget remains renderable");
        Field dotField = CursorOverlay.class.getDeclaredField("dot"); dotField.setAccessible(true);
        CursorDotView dot = (CursorDotView)dotField.get(overlay);
        require(dot != null && dot.show(100, 200) && image.visible && image.x == 91 && image.y == 191,
            "actual renderer connects the dot to the prepared child");
        renderer.render(context);
        require(manager.created.size() == 1 && manager.creates == 1, "redraw reuses child and image");
        Field diagnosticLines = P1002CursorRuntime.class.getDeclaredField("diagnosticLines");
        diagnosticLines.setAccessible(true);
        int recorded = diagnosticLines.getInt(null);
        for (int frame = 0; frame < 100; frame++) renderer.render(context);
        require(diagnosticLines.getInt(null) == recorded, "repeated rendering does not produce repeated diagnostics");
        renderer.disconnect();
        require(manager.destroyed.size() == 2 && manager.destroyed.get(0) == manager.image
            && manager.destroyed.get(1) == manager.created.get(0).proxy && dotField.get(overlay) == null,
            "image disposed before OEM parent and dot binding cleared");
        overlay.disconnecting();
        require(!((java.util.Vector)registrations.get(null)).contains(overlay), "disconnected overlay removed from input");
        System.out.println("P1002_CURSOR_OEM_RENDER_PASS layer=150 parent=owned image-before-parent=true native=false");
    }
}
