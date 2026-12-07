/* Reconstructed from V4.1 Fix2 with REA and Vineflower.
 * Reference JAR SHA256: 9dc0a25c395909abe77a5752fae3c950549151e8613b6bc893145f6e27ad091f
 * Reconstructed behavior, not the original author's source. */
package com.luka.carplay.framework;

public final class StockCallMonitor {
   private static final int SIZE = 64;
   private static final Object LOCK = new Object();
   private static final long[] at = new long[64];
   private static final String[] what = new String[64];
   private static final String[] who = new String[64];
   private static int head;
   private static int count;
   private static int dropped;
   private static volatile String inflight;
    /** V4.1 reconstructed StockCallMonitor behavior.
     * Parameters: none. Returns: as declared; void methods update module state.
     */
private StockCallMonitor() {
   }

    /** V4.1 reconstructed enter behavior.
     * Parameters: String. Returns: as declared; void methods update module state.
     */
public static void enter(String var0) {
      if (CrashTrace.isEnabled()) {
         String var1 = CrashTrace.threadName();
         inflight = var0 + "@" + var1;
         record(">" + var0, var1);
      }
   }

    /** V4.1 reconstructed exit behavior.
     * Parameters: String. Returns: as declared; void methods update module state.
     */
public static void exit(String var0) {
      if (CrashTrace.isEnabled()) {
         inflight = null;
         record("<" + var0, CrashTrace.threadName());
      }
   }

    /** V4.1 reconstructed note behavior.
     * Parameters: String. Returns: as declared; void methods update module state.
     */
public static void note(String var0) {
      if (CrashTrace.isEnabled()) {
         record(var0, CrashTrace.threadName());
      }
   }

    /** V4.1 reconstructed inflight behavior.
     * Parameters: none. Returns: as declared; void methods update module state.
     */
static String inflight() {
      String var0 = inflight;
      return var0 == null ? "-" : var0;
   }

    /** V4.1 reconstructed record behavior.
     * Parameters: String,String. Returns: as declared; void methods update module state.
     */
private static void record(String var0, String var1) {
      long var2 = System.currentTimeMillis();
      synchronized (LOCK) {
         int var5 = (head + count) % 64;
         if (count == 64) {
            head = (head + 1) % 64;
            dropped++;
         } else {
            count++;
         }

         at[var5] = var2;
         what[var5] = var0;
         who[var5] = var1;
      }
   }

    /** V4.1 reconstructed drainTo behavior.
     * Parameters: StringBuffer. Returns: as declared; void methods update module state.
     */
static void drainTo(StringBuffer var0) {
      long[] var1;
      String[] var2;
      String[] var3;
      int var4;
      int var5;
      synchronized (LOCK) {
         var4 = count;
         var5 = dropped;
         if (var4 == 0 && var5 == 0) {
            return;
         }

         var1 = new long[var4];
         var2 = new String[var4];
         var3 = new String[var4];

         for (int var7 = 0; var7 < var4; var7++) {
            int var8 = (head + var7) % 64;
            var1[var7] = at[var8];
            var2[var7] = what[var8];
            var3[var7] = who[var8];
            what[var8] = null;
            who[var8] = null;
         }

         head = 0;
         count = 0;
         dropped = 0;
      }

      if (var5 > 0) {
         var0.append(CrashTrace.stamp(System.currentTimeMillis())).append(" [STOCK] dropped=").append(var5).append('\n');
      }

      for (int var11 = 0; var11 < var4; var11++) {
         var0.append(CrashTrace.stamp(var1[var11])).append(" [STOCK] t=").append(var3[var11]).append(' ').append(var2[var11]).append('\n');
      }
   }

}
