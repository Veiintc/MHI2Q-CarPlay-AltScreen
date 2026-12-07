/* Reconstructed from V4.1 Fix2 with REA and Vineflower.
 * Reference JAR SHA256: 9dc0a25c395909abe77a5752fae3c950549151e8613b6bc893145f6e27ad091f
 * Reconstructed behavior, not the original author's source. */
package com.luka.carplay.framework;

import java.io.File;
import java.io.FileOutputStream;
import java.io.UnsupportedEncodingException;
import java.util.Calendar;
import java.util.Date;

public final class CrashTrace {
   private static String path = "/tmp/carplay_trace.log";
   private static final String DIAGNOSTICS_MARKER = "/mnt/app/root/carplay-altscreen/state/diagnostics.enabled";
   private static long maxBytes = 262144L;
   private static final long RETRY_MS = 5000L;
   private static final int MAX_EVENT_CHARS = 512;
   private static final Object LOCK = new Object();
   private static volatile boolean enabled = resolveEnabled();
   private static FileOutputStream out;
   private static long bytes;
   private static long seq;
   private static long retryAtMs;
    /** V4.1 reconstructed CrashTrace behavior.
     * Parameters: none. Returns: as declared; void methods update module state.
     */
private CrashTrace() {
   }

    /** V4.1 reconstructed isEnabled behavior.
     * Parameters: none. Returns: as declared; void methods update module state.
     */
public static boolean isEnabled() {
      return enabled;
   }

    /** V4.1 reconstructed refresh behavior.
     * Parameters: String. Returns: as declared; void methods update module state.
     */
public static void refresh(String var0) {
      enabled = resolveEnabled();
      step("TRACE_SESSION reason=" + var0);
   }

    /** V4.1 reconstructed resolveEnabled behavior.
     * Parameters: none. Returns: as declared; void methods update module state.
     */
private static boolean resolveEnabled() {
      try {
         return new File("/mnt/app/root/carplay-altscreen/state/diagnostics.enabled").exists();
      } catch (Throwable var1) {
         return false;
      }
   }

    /** V4.1 reconstructed step behavior.
     * Parameters: String. Returns: as declared; void methods update module state.
     */
public static void step(String var0) {
      if (enabled) {
         try {
            if (var0 == null) {
               var0 = "null";
            }

            if (var0.length() > 512) {
               var0 = var0.substring(0, 512) + " [truncated]";
            }

            String var1 = threadName();
            if (!isOwnThread(var1)) {
               StockCallMonitor.note("TRACE " + var0);
               return;
            }

            long var2 = System.currentTimeMillis();
            synchronized (LOCK) {
               StringBuffer var5 = new StringBuffer(192);
               StockCallMonitor.drainTo(var5);
               var5.append(stamp(var2))
                  .append(" [TRACE] #")
                  .append(++seq)
                  .append(" t=")
                  .append(var1)
                  .append(' ')
                  .append(var0)
                  .append(" stock=")
                  .append(StockCallMonitor.inflight())
                  .append('\n');
               write(var5.toString());
            }
         } catch (Throwable var8) {
         }
      }
   }

    /** V4.1 reconstructed isOwnThread behavior.
     * Parameters: String. Returns: as declared; void methods update module state.
     */
static boolean isOwnThread(String var0) {
      return var0.startsWith("carplay-")
         || var0.startsWith("RendererServer-")
         || var0.equals("cluster-state-controller")
         || var0.equals("BAPActionBlink")
         || var0.equals("CarPlayHook-Retry")
         || var0.equals("rgi-map-refresh");
   }

    /** V4.1 reconstructed threadName behavior.
     * Parameters: none. Returns: as declared; void methods update module state.
     */
static String threadName() {
      try {
         String var0 = Thread.currentThread().getName();
         return var0 == null ? "?" : var0;
      } catch (Throwable var1) {
         return "?";
      }
   }

    /** V4.1 reconstructed stamp behavior.
     * Parameters: long. Returns: as declared; void methods update module state.
     */
static String stamp(long var0) {
      Calendar var2 = Calendar.getInstance();
      var2.setTime(new Date(var0));
      int var3 = var2.get(11);
      int var4 = var2.get(12);
      int var5 = var2.get(13);
      int var6 = var2.get(14);
      StringBuffer var7 = new StringBuffer(12);
      if (var3 < 10) {
         var7.append('0');
      }

      var7.append(var3).append(':');
      if (var4 < 10) {
         var7.append('0');
      }

      var7.append(var4).append(':');
      if (var5 < 10) {
         var7.append('0');
      }

      var7.append(var5).append('.');
      if (var6 < 100) {
         var7.append('0');
      }

      if (var6 < 10) {
         var7.append('0');
      }

      var7.append(var6);
      return var7.toString();
   }

    /** V4.1 reconstructed write behavior.
     * Parameters: String. Returns: as declared; void methods update module state.
     */
private static void write(String var0) {
      byte[] var1;
      try {
         var1 = var0.getBytes("UTF-8");
      } catch (UnsupportedEncodingException var10) {
         var1 = var0.getBytes();
      }

      long var2 = ElapsedClock.nowMs();
      label45:
      if (out != null) {
         try {
            if (bytes + var1.length > maxBytes) {
               out.close();
               out = new FileOutputStream(path, false);
               bytes = 0L;
            }

            out.write(var1);
            bytes += var1.length;
         } catch (Throwable var8) {
            fail(var2);
         }
      } else if (var2 >= retryAtMs) {
         try {
            File var4 = new File(path);
            long var5 = var4.exists() ? var4.length() : 0L;
            boolean var7 = var5 < maxBytes;
            out = new FileOutputStream(path, var7);
            bytes = var7 ? var5 : 0L;
            break label45;
         } catch (Throwable var9) {
            fail(var2);
         }
      }
   }

    /** V4.1 reconstructed fail behavior.
     * Parameters: long. Returns: as declared; void methods update module state.
     */
private static void fail(long var0) {
      if (out != null) {
         try {
            out.close();
         } catch (Throwable var3) {
         }

         out = null;
      }

      bytes = 0L;
      retryAtMs = var0 + 5000L;
   }

}
