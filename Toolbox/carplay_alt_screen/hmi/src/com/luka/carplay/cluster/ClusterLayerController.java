/*
 * ClusterLayerController — the single owner of the CarPlay cluster plane geometry.
 *
 * Extracted out of the stock CombiMapController so the stock class carries only a one-line call-out
 * (patch footprint = minimal, survives a firmware re-decompile).  All CarPlay cluster-plane policy
 * lives here:
 *
 *   98  = maneuver_render window (Software, 328x181)   — our RGI maneuver
 *   101 = stock 987 KDK backing  (Image, 328x180)      — sport/full size
 *   102 = stock 987 KDK backing  (Image, 210x153)      — popup size
 *
 * While CarPlay shows a route only the maneuver animation is visible: both backings stay at
 * opacity 0, so the arrow sits directly on the map.  Stock gets its backing model back on release.
 *
 * CarPlay ownership/navigation gates eligibility; VC FctID44 gates actual visibility,
 * and VC FctID54 selects the KDK stage. The requested View mode never reveals a layer.
 * The arrow fades with the VC's own 200 ms linear KDK animation instead of popping: FctID44
 * withdraws visibility at 30 % of the VC fade-out (the remaining 140 ms is ours) and returns it
 * just before the VC reopens the KDK. Layout changes hide the arrow before moving it.
 * Q7: the cluster may never send FctID44 for a CarPlay route.  Like stock's Q7-FPK fallback
 * (ClusterKDKHandlerImpl: "did not get request from Kombi in time... setting expected KDK
 * visibility"), the arrow is shown when no FctID44 has arrived 1.5 s after guidance began.
 * Stock hints are retained for restoration when CarPlay releases the cluster.  ctx 80/81 (ScreenModule) already removes the layers from composition on nav-off; the
 * opacity=0 here is the belt to that suspenders.
 *
 * Geometry comes from the terminal's active stock Layout.  This is important on B9: Classic and
 * Sport use different in-tube anchors/crops, and the stock skin switch changes the Layout object at
 * runtime.  We cache primitive values rather than the Layout itself so reapply() remains safe after
 * a context transition.
 *
 * Copyright (c) 2026 LuKa (@LuKa_dev)
 */
package com.luka.carplay.cluster;

import com.luka.carplay.core.ScreenModule;
import com.luka.carplay.settings.RgiLayoutSettings;

import com.luka.carplay.framework.Log;
import de.audi.tghu.fwhmi.IDisplayManagerKombiControl;
import de.esolutions.hmi.widgets.audi.base.Layout;

public final class ClusterLayerController {

    /* CarPlay cluster displayables (see dc[80] = {98,101,102,99} in DisplayManagerMIB2High). */
    private static final int MANEUVER      = 98;    /* maneuver_render (Software) */
    private static final int BACKING_SPORT = 101;   /* 987 KDK backing, 328x180 */
    private static final int BACKING_POPUP = 102;   /* 987 KDK backing, 210x153 */
    /* Stock CombiMapController/Layout slots.  Names describe the KDK stage, not the skin: the
     * in-tube values themselves differ between LayoutMIB2HighB9 and LayoutMIB2HighB9Sport. */
    private static final int LC_IN_TUBE_X = 58, LC_IN_TUBE_Y = 59;
    private static final int LC_POPUP_X = 60, LC_POPUP_Y = 61;
    private static final int LC_POPUP_CROP_X = 118, LC_POPUP_CROP_Y = 119;
    private static final int LC_POPUP_CROP_W = 120, LC_POPUP_CROP_H = 121;
    private static final int LC_IN_TUBE_CROP_X = 122, LC_IN_TUBE_CROP_Y = 123;
    private static final int LC_IN_TUBE_CROP_W = 124, LC_IN_TUBE_CROP_H = 125;
    /* Stock map-only offset, recorded for diagnostics; never applied to KDK. */
    private static final int LC_SMALL_STAGE_DX = 80, LC_SMALL_STAGE_DY = 81;
    /* Full-range durations; a reversed fade takes the share it still has to cover. */
    private static final int FADE_IN_MS = 200, FADE_OUT_MS = 140, FADE_STEP_MS = 33;
    private static final long Q7_KDK_FALLBACK_MS = 1500L;
    private static final Object LOCK = new Object();
    private static final Object APPLY_LOCK = new Object();
    /* Arrow fade and Q7 fallback state; guarded by APPLY_LOCK like every DM write. */
    private static int maneuverOpacity = -1;       /* last value written to 98, -1 unknown */
    private static boolean fading;
    private static int fadeFrom, fadeTo, fadeDuration, fadeTerminal;
    private static long fadeStart;
    private static IDisplayManagerKombiControl fadeDm;
    private static String lastCrop;
    private static long guidanceSince;             /* 0 = CarPlay not guiding */
    private static long q7FallbackAt;              /* 0 = nothing scheduled */
    private static boolean q7FallbackLogged;
    private static final Object FADE_WAKE = new Object();
    private static boolean fadeWakePending;
    private static Thread fader;
    private static IDisplayManagerKombiControl lastDm;
    private static int lastTerminal;
    private static boolean lastStockPopup = true;
    private static boolean vcPopup = true;
    private static boolean haveVcStage;
    private static boolean vcVisible;
    private static boolean haveVcVisibility;
    private static boolean lastStockVisible;
    private static int lastStockOpacity;
    /* Safe fallback used only before stock CombiMapController publishes its live Layout. */
    private static Geometry lastGeometry = new Geometry(
        984, 139, 1091, 110,
        59, 27, 210, 153,
        0, 0, 328, 180,
        -476, 0,
        "fallback-sport");
    private static boolean haveLayout;
    private static boolean errorLogged;
    private static String lastAppliedSignature;
    private static volatile ViewportListener viewportListener;

    public interface ViewportListener {
        void onManeuverViewportChanged();
    }

    public static void setViewportListener(ViewportListener listener) { viewportListener = listener; }
    public static void clearViewportListener(ViewportListener listener) {
        if (viewportListener == listener) viewportListener = null;
    }

    /** Source pixels actually visible on VC, in the renderer's 328x181 frame.
     * Use the same stage selection and crop as applyNow(), without moving the plane. */
    public static int[] maneuverViewport() {
        synchronized (LOCK) {
            boolean popup = haveVcStage ? vcPopup : lastStockPopup;
            Geometry g = lastGeometry;
            return popup ? new int[]{g.popupCropX, g.popupCropY, g.popupCropW, g.popupCropH}
                : new int[]{g.inTubeCropX, g.inTubeCropY, g.inTubeCropW, g.inTubeCropH};
        }
    }

    private ClusterLayerController() {}

    private static final class Geometry {
        final int inTubeX, inTubeY, popupX, popupY;
        final int popupCropX, popupCropY, popupCropW, popupCropH;
        final int inTubeCropX, inTubeCropY, inTubeCropW, inTubeCropH;
        final int smallStageDX, smallStageDY;
        final String layoutName;

        Geometry(int inTubeX, int inTubeY, int popupX, int popupY,
                 int popupCropX, int popupCropY, int popupCropW, int popupCropH,
                 int inTubeCropX, int inTubeCropY, int inTubeCropW, int inTubeCropH,
                 int smallStageDX, int smallStageDY,
                 String layoutName) {
            this.inTubeX = inTubeX;
            this.inTubeY = inTubeY;
            this.popupX = popupX;
            this.popupY = popupY;
            this.popupCropX = popupCropX;
            this.popupCropY = popupCropY;
            this.popupCropW = popupCropW;
            this.popupCropH = popupCropH;
            this.inTubeCropX = inTubeCropX;
            this.inTubeCropY = inTubeCropY;
            this.inTubeCropW = inTubeCropW;
            this.inTubeCropH = inTubeCropH;
            this.smallStageDX = smallStageDX;
            this.smallStageDY = smallStageDY;
            this.layoutName = layoutName;
        }

        boolean sameValues(Geometry other) {
            return other != null
                && inTubeX == other.inTubeX && inTubeY == other.inTubeY
                && popupX == other.popupX && popupY == other.popupY
                && popupCropX == other.popupCropX && popupCropY == other.popupCropY
                && popupCropW == other.popupCropW && popupCropH == other.popupCropH
                && inTubeCropX == other.inTubeCropX && inTubeCropY == other.inTubeCropY
                && inTubeCropW == other.inTubeCropW && inTubeCropH == other.inTubeCropH
                && smallStageDX == other.smallStageDX && smallStageDY == other.smallStageDY;
        }
    }

    private static Geometry geometryFrom(Layout layout) {
        return new Geometry(
            layout.getIntegerConstant(LC_IN_TUBE_X),
            layout.getIntegerConstant(LC_IN_TUBE_Y),
            layout.getIntegerConstant(LC_POPUP_X),
            layout.getIntegerConstant(LC_POPUP_Y),
            layout.getIntegerConstant(LC_POPUP_CROP_X),
            layout.getIntegerConstant(LC_POPUP_CROP_Y),
            layout.getIntegerConstant(LC_POPUP_CROP_W),
            layout.getIntegerConstant(LC_POPUP_CROP_H),
            layout.getIntegerConstant(LC_IN_TUBE_CROP_X),
            layout.getIntegerConstant(LC_IN_TUBE_CROP_Y),
            layout.getIntegerConstant(LC_IN_TUBE_CROP_W),
            layout.getIntegerConstant(LC_IN_TUBE_CROP_H),
            layout.getIntegerConstant(LC_SMALL_STAGE_DX),
            layout.getIntegerConstant(LC_SMALL_STAGE_DY),
            layout.getClass().getName());
    }

    /** Seed/cache the exact OEM geometry even before the first KDK model delta. */
    public static void updateLayout(IDisplayManagerKombiControl dm, int terminal, Layout layout) {
        if (dm == null || layout == null) return;
        Geometry geometry;
        try {
            geometry = geometryFrom(layout);
        } catch (Throwable t) {
            Log.w("ClusterLayers", "layout read failed: " + t);
            return;
        }
        boolean changed;
        synchronized (LOCK) {
            changed = !geometry.sameValues(lastGeometry)
                || !geometry.layoutName.equals(lastGeometry.layoutName);
            lastDm = dm;
            lastTerminal = terminal;
            lastGeometry = geometry;
            haveLayout = true;
        }
        if (changed) {
            ViewportListener listener = viewportListener;
            if (listener != null) {
                try { listener.onManeuverViewportChanged(); }
                catch (Throwable t) { Log.w("ClusterLayers", "viewport listener failed: " + t); }
            }
            Log.i("ClusterLayers", "layout=" + geometry.layoutName
                + " inTube=(" + geometry.inTubeX + "," + geometry.inTubeY + ") crop=("
                + geometry.inTubeCropX + "," + geometry.inTubeCropY + ","
                + geometry.inTubeCropW + "x" + geometry.inTubeCropH + ") popup=("
                + geometry.popupX + "," + geometry.popupY + ") crop=("
                + geometry.popupCropX + "," + geometry.popupCropY + ","
                + geometry.popupCropW + "x" + geometry.popupCropH + ")"
                + " smallStage=(" + geometry.smallStageDX + "," + geometry.smallStageDY + ")");
        }
    }

    /** Cold-boot fallback before the first stock KDK model update. The first real update replaces
     * the conservative popup geometry with the authoritative popup/in-tube layout. */
    public static void bind(IDisplayManagerKombiControl dm, int terminal) {
        synchronized (LOCK) {
            if (lastDm != dm) {
                lastStockVisible = false;
                lastStockOpacity = 0;
            }
            lastDm = dm;
            lastTerminal = terminal;
            haveLayout = true;
        }
    }

    /** Single source for acknowledged KDK visibility, independent of CarPlay sessions. */
    public static boolean isKdkVisible() {
        synchronized (LOCK) {
            return haveVcVisibility ? vcVisible : lastStockVisible && lastStockOpacity > 0;
        }
    }
    /** V4.1 reconstructed onVcVisibility behavior.
     * Parameters: boolean. Returns: as declared; void methods update module state.
     */
public static void onVcVisibility(boolean var0) {
      synchronized (LOCK) {
         vcVisible = var0;
         haveVcVisibility = true;
      }

      Log.w("ClusterLayers", "VC Fct44 KDK visible=" + var0);
      reapply();
      ScreenModule.onVcKdkVisibility(var0);
   }

    /** V4.1 reconstructed onVcPresentation behavior.
     * Parameters: boolean. Returns: as declared; void methods update module state.
     */
public static void onVcPresentation(boolean var0) {
      boolean var1;
      synchronized (LOCK) {
         var1 = !haveVcStage || vcPopup != var0;
         vcPopup = var0;
         haveVcStage = true;
      }

      Log.w("ClusterLayers", "VC Fct54 KDK stage=" + (var0 ? "popup" : "inTube"));
      reapply();
      if (var1) {
         ClusterLayerController.ViewportListener var6 = viewportListener;
         if (var6 != null) {
            try {
               var6.onManeuverViewportChanged();
            } catch (Throwable var4) {
               Log.w("ClusterLayers", "viewport listener failed: " + var4);
            }
         }
      }
   }


    /** Cache stock hints for normal-navigation restoration. CarPlay uses the same VC
     * visibility/presentation inputs, captured before stock availability can mask them. */
    public static void apply(IDisplayManagerKombiControl dm, int terminal, Layout layout,
                             boolean stockVisible, int stockOpacity, boolean inTube) {
        updateLayout(dm, terminal, layout);
        synchronized (LOCK) {
            lastDm = dm;
            lastTerminal = terminal;
            lastStockPopup = !inTube;
            lastStockVisible = stockVisible;
            lastStockOpacity = stockOpacity;
            haveLayout = true;
        }
        reapply();
    }

    /** ABI retained by the existing firmware CombiMapController. */
    public static void apply(IDisplayManagerKombiControl dm, int terminal, Layout layout,
                             boolean popup, boolean stockVisible, int stockOpacity) {
        apply(dm, terminal, layout, stockVisible, stockOpacity, !popup);
    }

    /** Re-apply the last stock KDK geometry after ScreenModule changes ctx 80/81. */
    public static void reapply() {
        synchronized (APPLY_LOCK) { reapplySerialized(); }
    }

    private static void reapplySerialized() {
        IDisplayManagerKombiControl dm;
        int terminal;
        boolean stockVisible;
        int stockOpacity;
        Geometry geometry;
        synchronized (LOCK) {
            if (!haveLayout || lastDm == null) return;
            dm = lastDm;
            terminal = lastTerminal;
            stockVisible = lastStockVisible;
            stockOpacity = lastStockOpacity;
            geometry = lastGeometry;
        }
        applyNow(dm, terminal, geometry, stockVisible, stockOpacity);
    }
    /** V4.1 reconstructed applyNow behavior.
     * Parameters: IDisplayManagerKombiControl,int,Geometry,boolean,int. Returns: as declared; void methods update module state.
     */
private static void applyNow(IDisplayManagerKombiControl var0, int var1, Geometry var2, boolean var3, int var4) {
      boolean var6 = ScreenModule.isConnected();
      boolean var7 = ScreenModule.isNavActive();
      boolean var8 = ClusterStateController.isSportLayout();
      boolean var5;
      boolean var9;
      boolean var10;
      boolean customPack;
      int var11;
      int var12;
      int var13;
      int[] var14;
      int[] var15;
      int[] var16;
      synchronized (LOCK) {
         var12 = glassW;
         var13 = glassH;
         var14 = glassFlags;
         var15 = glassX;
         var16 = glassY;
         var5 = var6 && haveVcStage ? vcPopup : lastStockPopup;
         customPack = packActiveLocked();
         var10 = var8 && !var5 && !customPack;
         var9 = haveVcVisibility;
         var11 = kdkIndependent ? 100 : (haveVcVisibility ? (vcVisible ? 100 : 0) : (var3 ? var4 : 0));
      }

      long var30 = System.currentTimeMillis();
      if (!var6 || !var7) {
         guidanceSince = 0L;
         q7FallbackLogged = false;
      } else if (guidanceSince == 0L || var30 < guidanceSince) {
         guidanceSince = var30;
      }

      q7FallbackAt = 0L;
      if (guidanceSince != 0L && !var9 && var2.layoutName.indexOf("Q7") >= 0) {
         long var19 = guidanceSince + 1500L;
         if (var30 >= var19) {
            var11 = 100;
            if (!q7FallbackLogged) {
               q7FallbackLogged = true;
               Log.w("ClusterLayers", "Q7 KDK fallback: no VC FctID44 1500 ms after CarPlay guidance began, showing the arrow");
            }
         } else {
            q7FallbackAt = var19;
         }
      }

      int var31 = var6 && var7 ? var11 : 0;
      var10 = var10 && var6 && var7;
      logDecision(var2, var5, var31, var10);

      try {
         if (!var6) {
            fading = false;
            lastCrop = null;
            maneuverOpacity = 0;
            stockBacking = false;
            var0.setOpacity(98, var1, 0);
            if (var3) {
               var0.setOpacity(var5 ? 102 : 101, var1, var4);
               var0.setOpacity(var5 ? 101 : 102, var1, 0);
            } else {
               var0.setOpacity(101, var1, 0);
               var0.setOpacity(102, var1, 0);
            }

            errorLogged = false;
            return;
         }

         if (!var7) {
            fading = false;
            lastCrop = null;
            maneuverOpacity = 0;
            stockBacking = false;
            var0.setOpacity(98, var1, 0);
            var0.setOpacity(101, var1, 0);
            var0.setOpacity(102, var1, 0);
            return;
         }

         if (var14 != null) {
            applyGlass(var0, var1, var8, var12, var13, var14, var15, var16, var30);
            errorLogged = false;
            if (q7FallbackAt != 0L) {
               wakeFader();
            }

            return;
         }

         int var20 = var5 ? var2.popupCropX : var2.inTubeCropX;
         int var21 = var5 ? var2.popupCropY : var2.inTubeCropY;
         int var22 = var5 ? var2.popupCropW : var2.inTubeCropW;
         int var23 = var5 ? var2.popupCropH : var2.inTubeCropH;
         int var24 = var5 ? var2.popupX : var2.inTubeX;
         int var25 = var5 ? var2.popupY : var2.inTubeY;
         String var26 = var20 + "," + var21 + " " + var22 + "x" + var23 + "@" + var24 + "," + var25 + "/" + var1;
         if (!var26.equals(lastCrop) && maneuverOpacity != 0) {
            fading = false;
            var0.setOpacity(98, var1, 0);
            maneuverOpacity = 0;
         }

         // Keep the KDK source viewport and move only the custom card's destination.
         if (customPack) {
            int offset = rgiLayoutOffsetIndex(var8);
            int[] offsets = RgiLayoutSettings.offsets();
            var24 += offsets[offset];
            var25 += offsets[offset + 1];
         }
         var0.setCropping(98, var1, var20, var21, var22, var23, var24, var25, var22, var23);
         lastCrop = var26;
         if (var10) {
            var0.setPosition(101, var1, var24, var25);
         }

         stockBacking = var10;
         fadeManeuverTo(var0, var1, var31, var30);
         var0.setOpacity(101, var1, var10 ? maneuverOpacity : 0);
         var0.setOpacity(102, var1, 0);
         errorLogged = false;
      } catch (Throwable var27) {
         if (!errorLogged) {
            errorLogged = true;
            Log.w("ClusterLayers", "apply failed: " + var27);
         }
      }

      if (q7FallbackAt != 0L) {
         wakeFader();
      }
   }

    /** V4.1 reconstructed fadeManeuverTo behavior.
     * Parameters: IDisplayManagerKombiControl,int,int,long. Returns: as declared; void methods update module state.
     */
private static void fadeManeuverTo(IDisplayManagerKombiControl var0, int var1, int var2, long var3) {
      if (!fading || fadeTo != var2 || fadeDm != var0 || fadeTerminal != var1) {
         int var5 = maneuverOpacity;
         if (fading) {
            stepFade(var3);
            var5 = maneuverOpacity;
         }

         fading = false;
         if (var5 < 0) {
            var0.setOpacity(98, var1, 0);
            if (stockBacking) {
               var0.setOpacity(101, var1, 0);
            }

            var5 = 0;
            maneuverOpacity = 0;
         }

         if (var5 != var2) {
            int var6 = var2 > var5 ? var2 - var5 : var5 - var2;
            fadeFrom = var5;
            fadeTo = var2;
            fadeStart = var3;
            fadeDuration = (var2 > var5 ? 200 : 140) * var6 / 100;
            fadeDm = var0;
            fadeTerminal = var1;
            fading = true;
            wakeFader();
         }
      }
   }

    /** V4.1 reconstructed stepFade behavior.
     * Parameters: long. Returns: as declared; void methods update module state.
     */
private static void stepFade(long var0) {
      if (fading) {
         long var2 = var0 - fadeStart;
         int var4;
         if (var2 >= 0L && var2 < fadeDuration) {
            var4 = fadeFrom + (int)((fadeTo - fadeFrom) * var2 / fadeDuration);
         } else {
            var4 = fadeTo;
            fading = false;
         }

         try {
            fadeDm.setOpacity(98, fadeTerminal, var4);
            if (stockBacking) {
               fadeDm.setOpacity(101, fadeTerminal, var4);
            }

            maneuverOpacity = var4;
         } catch (Throwable var6) {
            fading = false;
            if (!errorLogged) {
               errorLogged = true;
               Log.w("ClusterLayers", "fade failed: " + var6);
            }
         }
      }
   }


    private static void wakeFader() {
        synchronized (FADE_WAKE) {
            fadeWakePending = true;
            if (fader == null) {
                fader = new Thread(new Runnable() {
                    public void run() { fadeLoop(); }
                }, "cluster-arrow-fade");
                fader.setDaemon(true);
                fader.start();
            }
            FADE_WAKE.notifyAll();
        }
    }

    /* Own thread: DM writes only, no file I/O.  Sleeps until a ramp or the Q7 deadline. */
    private static void fadeLoop() {
        while (true) {
            long wait = 0L;
            boolean q7Due = false;
            try {
                synchronized (APPLY_LOCK) {
                    long now = System.currentTimeMillis();
                    stepFade(now);
                    if (fading) wait = FADE_STEP_MS;
                    if (q7FallbackAt != 0L) {
                        long left = q7FallbackAt - now;
                        if (left <= 0L) {
                            q7FallbackAt = 0L;
                            q7Due = true;
                        } else if (wait == 0L || left < wait) {
                            wait = left;
                        }
                    }
                }
                if (q7Due) {
                    reapply();
                    continue;
                }
                synchronized (FADE_WAKE) {
                    if (!fadeWakePending) {
                        if (wait == 0L) FADE_WAKE.wait();
                        else FADE_WAKE.wait(wait);
                    }
                    fadeWakePending = false;
                }
            } catch (InterruptedException e) {
                synchronized (FADE_WAKE) { fader = null; }
                return;
            } catch (Throwable t) {
                if (!errorLogged) {
                    errorLogged = true;
                    Log.w("ClusterLayers", "fade loop: " + t);
                }
                try { Thread.sleep(FADE_STEP_MS); }     /* never spin on a repeating failure */
                catch (InterruptedException e) {
                    synchronized (FADE_WAKE) { fader = null; }
                    return;
                }
            }
        }
    }

    /** One line per distinct geometry decision — the exact numbers written to the DM.
     *  Every Classic/Sport/singlescreen bug so far was a guess about which branch ran; this makes
     *  it readable in /tmp/carplay_java.log instead. Logged only when the tuple changes. */
    private static void logDecision(Geometry g, boolean popup, int opacity) {
        int cropX = popup ? g.popupCropX : g.inTubeCropX;
        int cropY = popup ? g.popupCropY : g.inTubeCropY;
        int cropW = popup ? g.popupCropW : g.inTubeCropW;
        int cropH = popup ? g.popupCropH : g.inTubeCropH;
        int dstX  = popup ? g.popupX     : g.inTubeX;
        int dstY  = popup ? g.popupY     : g.inTubeY;

        String line = "apply " + g.layoutName
            + " view=" + (com.luka.carplay.core.ScreenModule.isSmallScreenViewArea()
                          ? "single" : "full")
            + " stage=" + (popup ? "popup" : "inTube")
            + " backing=" + (popup ? BACKING_POPUP : BACKING_SPORT)
            + " opacity=" + opacity
            + " src=(" + cropX + "," + cropY + " " + cropW + "x" + cropH + ")"
            + " dst=(" + dstX + "," + dstY + ")"
            + " smallStageOffset=(" + g.smallStageDX + "," + g.smallStageDY + ") [not applied]";

        /* Every value that can change the picture is in the line, so comparing the line itself
         * is the dedup key. */
        synchronized (LOCK) {
            if (line.equals(lastAppliedSignature)) return;
            lastAppliedSignature = line;
        }
        Log.i("ClusterLayers", line);
    }



   private static boolean kdkIndependent;

   public static final int RENDERER_PACK_UNREPORTED = 0;

   public static final int RENDERER_PACK_NONE = 1;

   public static final int RENDERER_PACK_LOADED = 2;

   public static final int RENDERER_PACK_REJECTED = 3;

   private static boolean customRgiPack;

   private static int rendererPackStatus = 0;

   private static boolean stockBacking;

   private static int glassW;

   private static int glassH;

   private static int[] glassFlags;

   private static int[] glassX;

   private static int[] glassY;

   private static long glassHoldUntil;

   private static final long GLASS_MOVE_HOLD_MS = 600L;

    /** V4.1 reconstructed setKdkIndependent behavior.
     * Parameters: boolean. Returns: as declared; void methods update module state.
     */
public static void setKdkIndependent(boolean var0) {
      boolean var1;
      synchronized (LOCK) {
         var1 = kdkIndependent != var0;
         kdkIndependent = var0;
      }

      if (var1) {
         Log.w("ClusterLayers", "arrow visibility " + (var0 ? "independent of" : "follows") + " VC FctID44");
         reapply();
      }
   }


    /** V4.1 reconstructed setGlassLayout behavior.
     * Parameters: int,int,int[],int[],int[]. Returns: as declared; void methods update module state.
     */
public static void setGlassLayout(int var0, int var1, int[] var2, int[] var3, int[] var4) {
      boolean var5;
      String var6;
      synchronized (LOCK) {
         boolean var8 = var2 != null && var2.length == 4 && var3 != null && var4 != null && var0 > 0 && var1 > 0;
         var5 = var8 != (glassFlags != null)
            || var8 && (glassW != var0 || glassH != var1 || !sameInts(glassFlags, var2) || !sameInts(glassX, var3) || !sameInts(glassY, var4));
         glassW = var8 ? var0 : 0;
         glassH = var8 ? var1 : 0;
         glassFlags = var8 ? var2 : null;
         glassX = var8 ? var3 : null;
         glassY = var8 ? var4 : null;
         var6 = var8 ? glassDescription() : "kdk-slot";
      }

      if (var5) {
         Log.w("ClusterLayers", "RGI window layout " + var6);
         reapply();
      }
   }


    /** V4.1 reconstructed isGlassLayout behavior.
     * Parameters: none. Returns: as declared; void methods update module state.
     */
public static boolean isGlassLayout() {
      synchronized (LOCK) {
         return glassFlags != null;
      }
   }


    /** V4.1 reconstructed glassDescription behavior.
     * Parameters: none. Returns: as declared; void methods update module state.
     */
private static String glassDescription() {
      String[] var0 = new String[]{"classic_big", "classic_small", "sport_big", "sport_small"};
      StringBuffer var1 = new StringBuffer("glass " + glassW + "x" + glassH);

      for (int var2 = 0; var2 < 4; var2++) {
         var1.append(' ').append(var0[var2]).append('=');
         if ((glassFlags[var2] & 2) != 0) {
            var1.append("hidden");
         } else if ((glassFlags[var2] & 1) == 0) {
            var1.append("unset");
         } else {
            var1.append(glassX[var2]).append(',').append(glassY[var2]);
         }
      }

      return var1.toString();
   }


    /** V4.1 reconstructed sameInts behavior.
     * Parameters: int[],int[]. Returns: as declared; void methods update module state.
     */
private static boolean sameInts(int[] var0, int[] var1) {
      if (var0 == var1) {
         return true;
      } else if (var0 != null && var1 != null && var0.length == var1.length) {
         for (int var2 = 0; var2 < var0.length; var2++) {
            if (var0[var2] != var1[var2]) {
               return false;
            }
         }

         return true;
      } else {
         return false;
      }
   }


    /** V4.1 reconstructed setCustomRgiPack behavior.
     * Parameters: boolean. Returns: as declared; void methods update module state.
     */
public static void setCustomRgiPack(boolean var0) {
      boolean var1;
      synchronized (LOCK) {
         var1 = customRgiPack != var0;
         customRgiPack = var0;
      }

      if (var1) {
         reapply();
      }
   }


    /** V4.1 reconstructed setRendererPackStatus behavior.
     * Parameters: int. Returns: as declared; void methods update module state.
     */
public static void setRendererPackStatus(int var0) {
      boolean var1;
      boolean var2;
      synchronized (LOCK) {
         var1 = rendererPackStatus != var0;
         rendererPackStatus = var0;
         var2 = customRgiPack;
      }

      if (var1) {
         if (var0 == 2) RgiLayoutSettings.refresh();
         Log.w(
            "ClusterLayers",
            "renderer RGI pack "
               + packStatusName(var0)
               + (var0 == 3 ? " -> built-in arrow, treated as no pack (Sport SMALL stock backing)" : "")
               + " rgi.conf pack="
               + var2
         );
         reapply();
      }
   }


    /** V4.1 reconstructed isCustomPackActive behavior.
     * Parameters: none. Returns: as declared; void methods update module state.
     */
public static boolean isCustomPackActive() {
      synchronized (LOCK) {
         return packActiveLocked();
      }
   }


    /** V4.1 reconstructed packActiveLocked behavior.
     * Parameters: none. Returns: as declared; void methods update module state.
     */
private static boolean packActiveLocked() {
      return rendererPackStatus == 0 ? customRgiPack : rendererPackStatus == 2;
   }


    /** V4.1 reconstructed packStatusName behavior.
     * Parameters: int. Returns: as declared; void methods update module state.
     */
private static String packStatusName(int var0) {
      if (var0 == 1) {
         return "none";
      } else if (var0 == 2) {
         return "loaded";
      } else {
         return var0 == 3 ? "rejected" : "unreported(" + var0 + ")";
      }
   }


    private static int rgiLayoutOffsetIndex(boolean sport) {
        return (sport ? 4 : 0) + (ScreenModule.isSmallScreenViewArea() ? 2 : 0);
    }

    /** V4.1 reconstructed applyGlass behavior.
     * Parameters: IDisplayManagerKombiControl,int,boolean,int,int,int[],int[],int[],long. Returns: as declared; void methods update module state.
     */
private static void applyGlass(IDisplayManagerKombiControl var0, int var1, boolean var2, int var3, int var4, int[] var5, int[] var6, int[] var7, long var8) {
      int offset = rgiLayoutOffsetIndex(var2);
      int var11 = offset / 2;
      boolean var10 = (var11 & 1) == 0;
      boolean var12 = (var5[var11] & 1) != 0 && (var5[var11] & 2) == 0;
      String var13 = "glass " + var6[var11] + "," + var7[var11] + " " + var3 + "x" + var4 + "/" + var1 + (var12 ? "" : " hidden");
      if (!var13.equals(lastCrop)) {
         if (maneuverOpacity != 0) {
            fading = false;
            var0.setOpacity(98, var1, 0);
            maneuverOpacity = 0;
         }

         if (lastCrop != null) {
            glassHoldUntil = var8 + 600L;
         }

         Log.w("ClusterLayers", "glass card " + var13 + " layout=" + (var2 ? "sport" : "classic") + "/" + (var10 ? "big" : "small"));
      }

      if (var12) {
         // The manifest geometry above still controls layout-change fades.
         // Shifting the active card keeps its existing opacity on screen.
         int[] offsets = RgiLayoutSettings.offsets();
         var0.setCropping(98, var1, 0, 0, var3, var4,
             var6[var11] + offsets[offset], var7[var11] + offsets[offset + 1], var3, var4);
      }

      lastCrop = var13;
      stockBacking = false;
      boolean var14 = var12 && var8 < glassHoldUntil;
      if (var14) {
         q7FallbackAt = glassHoldUntil;
      }

      fadeManeuverTo(var0, var1, var12 && !var14 ? 100 : 0, var8);
      var0.setOpacity(101, var1, 0);
      var0.setOpacity(102, var1, 0);
   }


    /** V4.1 reconstructed logDecision behavior.
     * Parameters: ClusterLayerController.Geometry,boolean,int,boolean. Returns: as declared; void methods update module state.
     */
private static void logDecision(ClusterLayerController.Geometry var0, boolean var1, int var2, boolean var3) {
      int var4 = var1 ? var0.popupCropX : var0.inTubeCropX;
      int var5 = var1 ? var0.popupCropY : var0.inTubeCropY;
      int var6 = var1 ? var0.popupCropW : var0.inTubeCropW;
      int var7 = var1 ? var0.popupCropH : var0.inTubeCropH;
      int var8 = var1 ? var0.popupX : var0.inTubeX;
      int var9 = var1 ? var0.popupY : var0.inTubeY;
      String var10 = "apply "
         + var0.layoutName
         + " view="
         + (ScreenModule.isSmallScreenViewArea() ? "single" : "full")
         + " stage="
         + (var1 ? "popup" : "inTube")
         + " backing="
         + (var1 ? 102 : 101)
         + " opacity="
         + var2
         + " stockBacking="
         + (var3 ? "sport-small" : "off")
         + " src=("
         + var4
         + ","
         + var5
         + " "
         + var6
         + "x"
         + var7
         + ") dst=("
         + var8
         + ","
         + var9
         + ") smallStageOffset=("
         + var0.smallStageDX
         + ","
         + var0.smallStageDY
         + ") [not applied]";
      synchronized (LOCK) {
         if (var10.equals(lastAppliedSignature)) {
            return;
         }

         lastAppliedSignature = var10;
      }

      Log.w("ClusterLayers", var10);
   }

}
