package com.veintc.carplay.touchcursor;

import java.nio.ByteBuffer;
import de.esolutions.hmi.widgets.audi.base.HMIImage;
import de.esolutions.hmi.widgets.audi.base.eal.EALManager;
import de.esolutions.hmi.widgets.audi.base.eal.IWrappedNode3D;
import de.esolutions.hmi.widgets.audi.base.eal.IWrappedNode3DImage;
import de.esolutions.hmi.widgets.audi.base.eal.TextureDescription;

/** P1002 EAL drawing component. The event/session binding supplies a private
 * CarPlay-screen parent on the HMI thread; this class never selects a global
 * scene, changes a display/context, or modifies an AltScreen node. */
public final class CursorDotView {
    public static final int CLICK_SIZE = 24;
    private final EALManager manager;
    private final IWrappedNode3D parent;
    private final int nodeIndex;
    private final Thread owner;
    private IWrappedNode3DImage image;
    private ByteBuffer pixels;
    private int displayedSize;
    private boolean failed;

    /** Bind a private overlay. Parameters: existing EAL manager, private parent,
     * verified scene node index. Returns: a drawing object; creates no native nodes. */
    public CursorDotView(EALManager manager, IWrappedNode3D parent, int nodeIndex) {
        if (manager == null || parent == null) throw new IllegalArgumentException("overlay binding");
        this.manager = manager;
        this.parent = parent;
        this.nodeIndex = nodeIndex;
        this.owner = Thread.currentThread();
    }

    /** Show/move the disk using parent-local EAL coordinates.
     * Parameters: centre x/y. Returns: true only when drawing calls succeeded. */
    public boolean show(int x, int y) {
        return show(x, y, false);
    }

    /** Draw the enlarged click indicator using the same owned image. */
    boolean show(int x, int y, boolean clickFeedback) {
        if (failed || Thread.currentThread() != owner) return false;
        try {
            if (!parent.isValid()) return false;
            if (image == null) {
                // Retain direct storage until disposal, even if the native texture
                // implementation defers its upload beyond this call.
                pixels = ByteBuffer.allocateDirect(WhiteDot.SIZE * WhiteDot.SIZE * 4);
                pixels.put(WhiteDot.rgba());
                pixels.flip();
                // P1002 constructor order was checked in OEM bytecode:
                // buffer, format, width, height, cache, owner key.
                TextureDescription texture = manager.createTextureDescription(pixels,
                    HMIImage.PIXEL_FORMAT_RGBA8888, WhiteDot.SIZE, WhiteDot.SIZE, null, this);
                image = manager.createImage3D(parent, "P1002WhiteDot", texture, nodeIndex, true, this);
                if (image == null) { failed = true; return false; }
            }
            if (!image.isValid()) return false;
            int size = clickFeedback ? CLICK_SIZE : WhiteDot.SIZE;
            if (displayedSize != size) {
                image.setSize(size, size);
                displayedSize = size;
            }
            image.setPosition(x - size / 2, y - size / 2, 0);
            image.setVisible(true);
            return true;
        } catch (Throwable error) {
            P1002CursorRuntime.report("DOT_DRAW_FAILED " + error);
            failed = true;
            return false;
        }
    }

    /** Hide this component only. Parameters: none. Returns: native-call success. */
    public boolean hide() {
        if (Thread.currentThread() != owner) return false;
        if (image == null) return true;
        try { image.setVisible(false); return true; }
        catch (Throwable error) { failed = true; return false; }
    }

    /** Release only the owned image/texture. Parameters: none. Returns: success.
     * The caller remains responsible for its private parent and session lifecycle. */
    public boolean dispose() {
        if (Thread.currentThread() != owner) return false;
        IWrappedNode3DImage old = image;
        image = null;
        displayedSize = 0;
        if (old == null) { pixels = null; return true; }
        try {
            parent.remove(old);
            manager.destroy(old);
            pixels = null;
            return true;
        } catch (Throwable error) { failed = true; return false; }
    }
}
