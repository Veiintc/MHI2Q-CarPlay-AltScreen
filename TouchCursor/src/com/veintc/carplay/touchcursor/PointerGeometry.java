package com.veintc.carplay.touchcursor;

import org.dsi.ifc.carplay.ServiceConfiguration;

/** Immutable negotiated video rectangle; physical millimetres are never used as pixels. */
public final class PointerGeometry {
    public final int width, height, offsetX, offsetY, padWidth, padHeight;

    /** Snapshot validated geometry. Parameters: config/video dimensions. Returns: immutable geometry. */
    private PointerGeometry(ServiceConfiguration c, int width, int height) {
        this.width = width; this.height = height;
        offsetX = c.xOffset; offsetY = c.yOffset;
        padWidth = c.touchpadXResolution; padHeight = c.touchpadYResolution;
    }

    /** Resolve P1002's four resolution enums. Parameters: negotiated config. Returns: geometry or null if invalid. */
    public static PointerGeometry from(ServiceConfiguration c) {
        if (c == null || c.touchpadXResolution < 2 || c.touchpadYResolution < 2
                || c.touchpadXResolution > 65536 || c.touchpadYResolution > 65536
                || c.xOffset < 0 || c.yOffset < 0) return null;
        int width, height;
        switch (c.screenResolution) {
            case 0: width = 800; height = 480; break;
            case 1: width = 960; height = 540; break;
            case 2: width = 1024; height = 480; break;
            case 3: width = c.xResolution; height = c.yResolution; break;
            default: return null;
        }
        if (width < 1 || height < 1 || width > 8192 || height > 8192) return null;
        return new PointerGeometry(c, width, height);
    }

    /** Reject a video rectangle outside its actual HMI terminal. Parameters: terminal pixel dimensions. Returns: fit status. */
    public boolean fits(int screenWidth, int screenHeight) {
        return (long)offsetX + width <= screenWidth && (long)offsetY + height <= screenHeight;
    }
}
