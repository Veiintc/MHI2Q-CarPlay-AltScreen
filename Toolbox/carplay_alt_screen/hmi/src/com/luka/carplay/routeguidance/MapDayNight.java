/* Reconstructed from V4.1 Fix2 with REA and Vineflower.
 * Reference JAR SHA256: 9dc0a25c395909abe77a5752fae3c950549151e8613b6bc893145f6e27ad091f
 * Reconstructed behavior, not the original author's source. */
package com.luka.carplay.routeguidance;

import com.luka.carplay.framework.Log;
import de.audi.app.terminalmode.IContext;
import de.audi.app.terminalmode.INightDayModeHandler;

public final class MapDayNight {
   public static final int UNKNOWN = 0;
   public static final int DAY = 1;
   public static final int NIGHT = 2;
   static final long POLL_MS = 500L;
   private static final String TAG = "DayNight";
   private static volatile int state = 0;
   private static volatile Object context;
   private static volatile boolean resend;
   private static Thread poller;
   private static int generation;
   private static boolean warned;
    /** V4.1 reconstructed MapDayNight behavior.
     * Parameters: none. Returns: as declared; void methods update module state.
     */
private MapDayNight() {
   }

    /** V4.1 reconstructed state behavior.
     * Parameters: none. Returns: as declared; void methods update module state.
     */
public static int state() {
      return state;
   }

    /** V4.1 reconstructed start behavior.
     * Parameters: Object. Returns: as declared; void methods update module state.
     */
public static synchronized void start(Object var0) {
      if (var0 != null) {
         context = var0;
         if (poller == null) {
            final int var1 = ++generation;
            Thread var2 = new Thread(new Runnable() { public void run() { MapDayNight.loop(var1); } }, "carplay-daynight");
            var2.setDaemon(true);
            poller = var2;
            var2.start();
         }
      }
   }

    /** V4.1 reconstructed stop behavior.
     * Parameters: none. Returns: as declared; void methods update module state.
     */
public static synchronized void stop() {
      generation++;
      context = null;
      poller = null;
   }

    /** V4.1 reconstructed current behavior.
     * Parameters: int. Returns: as declared; void methods update module state.
     */
private static synchronized boolean current(int var0) {
      return var0 == generation;
   }

    /** V4.1 reconstructed loop behavior.
     * Parameters: int. Returns: as declared; void methods update module state.
     */
private static void loop(int var0) {
      while (current(var0)) {
         poll();

         try {
            Thread.sleep(500L);
         } catch (InterruptedException var2) {
         }
      }
   }

    /** V4.1 reconstructed poll behavior.
     * Parameters: none. Returns: as declared; void methods update module state.
     */
static void poll() {
      Object var0 = context;
      if (var0 != null) {
         int var1 = read(var0);
         if (var1 == state) {
            if (resend) {
               resend = !RendererServer.dayNightChanged(var1);
            }
         } else {
            int var2 = state;
            state = var1;
            Log.w("DayNight", "DAYNIGHT map=" + name(var1) + " was=" + name(var2) + " source=terminalmode.requestedNightMode");
            resend = !RendererServer.dayNightChanged(var1);
         }
      }
   }

    /** V4.1 reconstructed read behavior.
     * Parameters: Object. Returns: as declared; void methods update module state.
     */
static int read(Object var0) {
      if (!(var0 instanceof IContext)) {
         return 0;
      } else {
         try {
            INightDayModeHandler var1 = ((IContext)var0).getNightDayModeHandler();
            if (var1 == null) {
               return 0;
            } else {
               return var1.getRequestedNightMode() ? 2 : 1;
            }
         } catch (Throwable var2) {
            if (!warned) {
               warned = true;
               Log.w("DayNight", "DAYNIGHT unavailable, card stays day: " + var2);
            }

            return 0;
         }
      }
   }

    /** V4.1 reconstructed name behavior.
     * Parameters: int. Returns: as declared; void methods update module state.
     */
static String name(int var0) {
      return var0 == 2 ? "night" : (var0 == 1 ? "day" : "unknown");
   }

}
