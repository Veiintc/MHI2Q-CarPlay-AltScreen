/* Reconstructed from V4.1 Fix2 with REA and Vineflower.
 * Reference JAR SHA256: 9dc0a25c395909abe77a5752fae3c950549151e8613b6bc893145f6e27ad091f
 * Reconstructed behavior, not the original author's source. */
package com.luka.carplay.cluster;

import com.luka.carplay.framework.Log;
import de.audi.atip.mmicombi.IViewSizeListener;
import java.io.FileOutputStream;
import java.lang.reflect.Method;

public final class ViewSizeEarlyTap implements IViewSizeListener {
   static final int SIZE_SMALL = 1;
   static final int SIZE_LARGE = 2;
   private static final String TAG = "ViewTap";
   private static final long INSTALL_RETRY_MS = 2000L;
   static final ViewSizeEarlyTap INSTANCE = new ViewSizeEarlyTap();
   static final int WRITER = (int)(System.currentTimeMillis() & 1073741823L) | 1;
   private static String path = "/tmp/mmi-mirror-view-press";
   private static boolean installed;
   private static long lastInstallTryMs;
   private static boolean installWarned;
   private static int lastSize = -1;
   private static int seq;
    /** V4.1 reconstructed ViewSizeEarlyTap behavior.
     * Parameters: none. Returns: as declared; void methods update module state.
     */
private ViewSizeEarlyTap() {
   }

    /** V4.1 reconstructed setPath behavior.
     * Parameters: String. Returns: as declared; void methods update module state.
     */
static synchronized void setPath(String var0) {
      if (var0 != null && var0.length() > 0) {
         path = var0;
      }
   }

    /** V4.1 reconstructed isInstalled behavior.
     * Parameters: none. Returns: as declared; void methods update module state.
     */
static synchronized boolean isInstalled() {
      return installed;
   }

    /** V4.1 reconstructed sequence behavior.
     * Parameters: none. Returns: as declared; void methods update module state.
     */
static synchronized int sequence() {
      return seq;
   }

    /** V4.1 reconstructed ensureInstalled behavior.
     * Parameters: long. Returns: as declared; void methods update module state.
     */
static void ensureInstalled(long var0) {
      synchronized (com.luka.carplay.cluster.ViewSizeEarlyTap.class) {
         if (installed) {
            return;
         }

         if (lastInstallTryMs != 0L && var0 - lastInstallTryMs < 2000L) {
            return;
         }

         lastInstallTryMs = var0 == 0L ? 1L : var0;
      }

      String var2 = "Navigation";

      try {
         Class var3 = Class.forName("de.audi.tghu.navi.app.Navigation");
         Object var14 = var3.getMethod("getInstance", new Class[0]).invoke(null, new Object[0]);
         if (var14 == null) {
            return;
         }

         var2 = "getViewSizeChangeHandler";
         Object var5 = var14.getClass().getMethod("getViewSizeChangeHandler", new Class[0]).invoke(var14, new Object[0]);
         if (var5 == null) {
            return;
         }

         var2 = "addViewSizeChangedListener";
         Method var6 = var5.getClass()
            .getMethod(
               "addViewSizeChangedListener",
               new Class[]{de.audi.atip.mmicombi.IViewSizeListener.class}
            );
         synchronized (com.luka.carplay.cluster.ViewSizeEarlyTap.class) {
            if (installed) {
               return;
            }

            installed = true;
         }

         var6.invoke(var5, new Object[]{INSTANCE});
         Log.w("ViewTap", "VIEW_EARLY_TAP installed handler=" + var5.getClass().getName() + " writer=" + WRITER);
      } catch (Throwable var12) {
         boolean var4;
         synchronized (com.luka.carplay.cluster.ViewSizeEarlyTap.class) {
            var4 = !installWarned;
            installWarned = true;
         }

         if (var4) {
            Log.w("ViewTap", "VIEW_EARLY_TAP unavailable step=" + var2 + " " + var12);
         }
      }
   }

    /** V4.1 reconstructed viewSizeChanged behavior.
     * Parameters: int. Returns: as declared; void methods update module state.
     */
public void viewSizeChanged(int var1) {
      try {
         onSize(var1, ClusterStateController.isCarPlayActive(), ClusterStateController.isSportLayout(), ClusterStateController.layoutClassName());
      } catch (Throwable var3) {
      }
   }

    /** V4.1 reconstructed onSize behavior.
     * Parameters: int,boolean,boolean,String. Returns: as declared; void methods update module state.
     */
static int onSize(int var0, boolean var1, boolean var2, String var3) {
      int var5 = 0;
      synchronized (com.luka.carplay.cluster.ViewSizeEarlyTap.class) {
         int var4 = lastSize;
         lastSize = var0;
         if (var4 < 0 || var4 == var0 || var0 != 1 && var0 != 2) {
            return 0;
         }

         if (var1 && var2) {
            var5 = ++seq;
         }
      }

      String var6 = var0 == 1 ? "SMALL" : "FULL";
      boolean var7 = var5 != 0 && write(var5, var6, var3);
      if (var1) {
         Log.w(
            "ViewTap",
            "VIEW_EARLY size="
               + var0
               + " view="
               + var6
               + " sport="
               + (var2 ? 1 : 0)
               + " seq="
               + var5
               + " token="
               + (var5 == 0 ? "skip_classic" : (var7 ? "written" : "failed"))
         );
         ClusterStateController.wakeForViewChange();
      }

      return var7 ? var5 : 0;
   }

    /** V4.1 reconstructed write behavior.
     * Parameters: int,String,String. Returns: as declared; void methods update module state.
     */
private static boolean write(int var0, String var1, String var2) {
      String var3;
      synchronized (com.luka.carplay.cluster.ViewSizeEarlyTap.class) {
         var3 = path;
      }

      String var4 = "writer="
         + WRITER
         + "\nseq="
         + var0
         + "\nview="
         + var1
         + "\nlayout="
         + (var2 == null ? "unknown" : var2)
         + "\nsource=ViewSizeChangeHandler\neof=1\n";
      FileOutputStream var5 = null;

      boolean var7;
      try {
         var5 = new FileOutputStream(var3, false);
         var5.write(var4.getBytes("US-ASCII"));
         var5.close();
         var5 = null;
         return true;
      } catch (Throwable var19) {
         var7 = false;
      } finally {
         try {
            if (var5 != null) {
               var5.close();
            }
         } catch (Throwable var17) {
         }
      }

      return var7;
   }

    /** V4.1 reconstructed resetForTest behavior.
     * Parameters: none. Returns: as declared; void methods update module state.
     */
static synchronized void resetForTest() {
      lastSize = -1;
      seq = 0;
      installed = false;
      lastInstallTryMs = 0L;
      installWarned = false;
   }

}
