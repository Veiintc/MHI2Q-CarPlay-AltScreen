/* Reconstructed from V4.1 Fix2 with REA and Vineflower.
 * Reference JAR SHA256: 9dc0a25c395909abe77a5752fae3c950549151e8613b6bc893145f6e27ad091f
 * Reconstructed behavior, not the original author's source. */
package com.luka.carplay.speech;

import com.luka.carplay.framework.ElapsedClock;
import com.luka.carplay.framework.Log;
import com.luka.carplay.framework.StateFile;
import de.audi.app.terminalmode.IContext;
import de.audi.app.terminalmode.osgi.IServiceManager;
import de.audi.app.terminalmode.smartphone.IDSISmartphoneManager;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.Proxy;
import org.osgi.framework.ServiceReference;

public final class SiriShortPress {
   private static final String TAG = "Siri";
   private static final String MARK = "SIRI_SHORT_PRESS ";
   private static final String[] ROUTE_PATH = new String[]{"sdsManager", "hmiListener"};
   private static final String ROUTE_FIELD = "terminalModeSDSHandler";
   private static final String ROUTE_TYPE = "de.audi.app.sdsmanager.apps.terminalmode.ITerminalModeSDSHandler";
   private static final String TAP_FIELD = "speechRequestHandler";
   private static final String TAP_TYPE = "de.audi.app.terminalmode.smartphone.ISpeechRequestHandler";
   private static final String CARPLAY_PACKAGE = "de.audi.app.terminalmode.smartphone.carplay.";
   private static final String KEY_HANDLER = "de.audi.app.terminalmode.SDSAppHandler";
   private static final Object[] NO_ARGS = new Object[0];
   private static final Class[] NO_TYPES = new Class[0];
   private static final long ROUTED_WINDOW_MS = 5000L;
   private static Object context;
   private static volatile boolean armed;
   private static volatile long routedAt;
   private static Object listener;
   private static Object routeReal;
   private static Object routeProxy;
   private static Object manager;
   private static Object tapReal;
   private static Object tapProxy;
   private static String lastNote;
    /** V4.1 reconstructed SiriShortPress behavior.
     * Parameters: none. Returns: as declared; void methods update module state.
     */
private SiriShortPress() {
   }

    /** V4.1 reconstructed install behavior.
     * Parameters: Object. Returns: as declared; void methods update module state.
     */
public static synchronized void install(Object var0) {
      if ("off".equals(StateFile.get("siri", "short_press", "on"))) {
         if (!"config off".equals(lastNote)) {
            Log.w("Siri", "SIRI_SHORT_PRESS off by config ([siri] short_press)");
         }

         lastNote = "config off";
      } else {
         context = var0;
         lastNote = null;
         armed = true;

         try {
            armRoute("activate");
            armTap("activate", false);
         } catch (Throwable var2) {
            note("activate", "error " + var2);
         }
      }
   }

    /** V4.1 reconstructed uninstall behavior.
     * Parameters: none. Returns: as declared; void methods update module state.
     */
public static synchronized void uninstall() {
      armed = false;
      routedAt = 0L;
      restore(listener, "terminalModeSDSHandler", routeProxy, routeReal);
      restore(manager, "speechRequestHandler", tapProxy, tapReal);
      tapProxy = null;
      tapReal = null;
      manager = null;
      routeProxy = null;
      routeReal = null;
      listener = null;
      context = null;
      lastNote = null;
   }

    /** V4.1 reconstructed armRoute behavior.
     * Parameters: String. Returns: as declared; void methods update module state.
     */
private static void armRoute(String var0) throws Exception {
      if (!(context instanceof IContext)) {
         note(var0, "context is " + name(context));
      } else {
         IServiceManager var1 = ((IContext)context).getServiceManager();
         if (var1 == null) {
            note(var0, "no service manager");
         } else {
            ServiceReference[] var2 = var1.getServiceReferences(
               de.audi.atip.interapp.SDSService.class
            );
            if (var2 != null && var2.length != 0) {
               Object var3 = var1.getService(var2[0]);
               Object var4 = var3;

               try {
                  for (int var5 = 0; var4 != null && var5 < ROUTE_PATH.length; var5++) {
                     var4 = read(var4, ROUTE_PATH[var5]);
                  }
               } finally {
                  if (var3 != null) {
                     var1.releaseService(var2[0]);
                  }
               }

               if (var4 == null) {
                  note(var0, "no SDS key listener behind " + name(var3));
               } else {
                  Field var11 = findField(var4.getClass(), "terminalModeSDSHandler");
                  if (var11 != null
                     && "de.audi.app.sdsmanager.apps.terminalmode.ITerminalModeSDSHandler".equals(var11.getType().getName())
                     && !Modifier.isFinal(var11.getModifiers())) {
                     var11.setAccessible(true);
                     Object var6 = var11.get(var4);
                     if (var6 == null) {
                        note(var0, "no terminal-mode handler yet");
                     } else if (var6 != routeProxy || var4 != listener) {
                        Object var7 = unwrap(
                           var6,
                           com.luka.carplay.speech.SiriShortPress.Route.class
                        );
                        Object var8 = var7 != var6
                           ? var6
                           : Proxy.newProxyInstance(var11.getType().getClassLoader(), new Class[]{var11.getType()}, new SiriShortPress.Route(var7));
                        var11.set(var4, var8);
                        if (var11.get(var4) != var8) {
                           note(var0, "route field write did not take");
                        } else {
                           listener = var4;
                           routeReal = var7;
                           routeProxy = var8;
                           Log.w(
                              "Siri", "SIRI_SHORT_PRESS route installed (" + var0 + "): " + name(var4) + "." + "terminalModeSDSHandler" + " -> " + name(var7)
                           );
                        }
                     }
                  } else {
                     note(var0, "no writable terminalModeSDSHandler on " + name(var4));
                  }
               }
            } else {
               note(var0, "no SDSService registered");
            }
         }
      }
   }

    /** V4.1 reconstructed shortPressGoesToSiri behavior.
     * Parameters: Object. Returns: as declared; void methods update module state.
     */
static synchronized boolean shortPressGoesToSiri(Object var0) {
      if (!armed) {
         return false;
      } else {
         try {
            if (!Boolean.TRUE.equals(call(var0, "isTerminalModeDeviceActive"))) {
               return false;
            } else if (!armTap("press", true)) {
               return false;
            } else if (keyHandler() == null) {
               note("press", "SDSAppHandler is not registered");
               return false;
            } else {
               routedAt = nowMs();
               return true;
            }
         } catch (Throwable var2) {
            note("press", "error " + var2);
            return false;
         }
      }
   }

    /** V4.1 reconstructed armTap behavior.
     * Parameters: String,boolean. Returns: as declared; void methods update module state.
     */
private static boolean armTap(String var0, boolean var1) throws Exception {
      String var2 = null;
      IDSISmartphoneManager var3 = null;
      Field var4 = null;
      Object var5 = null;
      if (!(context instanceof IContext)) {
         var2 = "context is " + name(context);
      } else if ((var3 = ((IContext)context).getSmartphoneDSIManager()) == null) {
         var2 = "no smartphone manager";
      } else if ((var4 = findField(var3.getClass(), "speechRequestHandler")) != null
         && "de.audi.app.terminalmode.smartphone.ISpeechRequestHandler".equals(var4.getType().getName())
         && !Modifier.isFinal(var4.getModifiers())) {
         var4.setAccessible(true);
         if ((var5 = var4.get(var3)) == null) {
            var2 = "no speech handler yet";
         }
      } else {
         var2 = "no writable speechRequestHandler on " + name(var3);
      }

      if (var2 == null && var5 == tapProxy && var3 == manager) {
         return true;
      } else {
         Object var6 = var5 != null
            ? unwrap(
               var5,
               com.luka.carplay.speech.SiriShortPress.Tap.class
            )
            : null;
         if (var2 == null && !name(var6).startsWith("de.audi.app.terminalmode.smartphone.carplay.")) {
            var2 = "active speech handler is " + name(var6);
         }

         if (var2 != null) {
            if (var1) {
               note(var0, var2);
            }

            return false;
         } else {
            boolean var7 = tapProxy != null && var6 == tapReal;
            Object var8 = var6 != var5
               ? var5
               : (var7 ? tapProxy : Proxy.newProxyInstance(var4.getType().getClassLoader(), new Class[]{var4.getType()}, new SiriShortPress.Tap(var6)));
            var4.set(var3, var8);
            if (var4.get(var3) != var8) {
               if (var1) {
                  note(var0, "tap field write did not take");
               }

               return false;
            } else {
               boolean var9 = tapProxy == null;
               manager = var3;
               tapReal = var6;
               tapProxy = var8;
               Log.w(
                  "Siri",
                  "SIRI_SHORT_PRESS tap "
                     + (var9 ? "installed" : "re-armed")
                     + " ("
                     + var0
                     + "): "
                     + name(var3)
                     + "."
                     + "speechRequestHandler"
                     + " -> "
                     + name(var6)
               );
               return true;
            }
         }
      }
   }

    /** V4.1 reconstructed tap behavior.
     * Parameters: Object. Returns: as declared; void methods update module state.
     */
static void tap(Object var0) {
      Object var1 = null;
      IServiceManager var2 = null;
      ServiceReference var3 = null;

      try {
         var2 = serviceManager();
         ServiceReference[] var4 = var2 != null
            ? var2.getServiceReferences(
               de.audi.atip.interapp.ISDSKeyInterceptor.class
            )
            : null;

         for (int var5 = 0; var4 != null && var5 < var4.length && var1 == null; var5++) {
            Object var6 = var2.getService(var4[var5]);
            if (isKeyHandler(var6)) {
               var1 = var6;
               var3 = var4[var5];
            } else if (var6 != null) {
               var2.releaseService(var4[var5]);
            }
         }

         if (var1 != null) {
            call(var1, "pttLongDetected");
            call(var1, "pttReleasedAfterLongPress");
            Log.w("Siri", "SIRI_SHORT_PRESS short press -> Siri");
            return;
         }
      } catch (Throwable var19) {
         Log.w("Siri", "SIRI_SHORT_PRESS stock long-press pair failed: " + var19);
      } finally {
         if (var1 != null && var2 != null && var3 != null) {
            try {
               var2.releaseService(var3);
            } catch (Throwable var17) {
            }
         }
      }

      Log.w("Siri", "SIRI_SHORT_PRESS short press -> plain Siri tap, SDSAppHandler not found");

      try {
         call(var0, "startSpeechSession");
         call(var0, "pttReleasedAfterLongPress");
      } catch (Throwable var18) {
         Log.w("Siri", "SIRI_SHORT_PRESS plain Siri tap failed: " + var18);
      }
   }

    /** V4.1 reconstructed serviceManager behavior.
     * Parameters: none. Returns: as declared; void methods update module state.
     */
private static synchronized IServiceManager serviceManager() {
      return context instanceof IContext ? ((IContext)context).getServiceManager() : null;
   }

    /** V4.1 reconstructed keyHandler behavior.
     * Parameters: none. Returns: as declared; void methods update module state.
     */
private static Object keyHandler() {
      IServiceManager var0 = serviceManager();
      if (var0 == null) {
         return null;
      } else {
         ServiceReference[] var1 = var0.getServiceReferences(
            de.audi.atip.interapp.ISDSKeyInterceptor.class
         );

         for (int var2 = 0; var1 != null && var2 < var1.length; var2++) {
            Object var3 = var0.getService(var1[var2]);
            if (var3 != null) {
               var0.releaseService(var1[var2]);
               if (isKeyHandler(var3)) {
                  return var3;
               }
            }
         }

         return null;
      }
   }

    /** V4.1 reconstructed takeRouted behavior.
     * Parameters: none. Returns: as declared; void methods update module state.
     */
private static boolean takeRouted() {
      long var0 = routedAt;
      routedAt = 0L;
      if (var0 == 0L) {
         return false;
      } else {
         long var2 = nowMs() - var0;
         return var2 >= 0L && var2 < 5000L;
      }
   }

    /** V4.1 reconstructed nowMs behavior.
     * Parameters: none. Returns: as declared; void methods update module state.
     */
private static long nowMs() {
      return ElapsedClock.nowMs();
   }

    /** V4.1 reconstructed isKeyHandler behavior.
     * Parameters: Object. Returns: as declared; void methods update module state.
     */
private static boolean isKeyHandler(Object var0) {
      for (Class var1 = var0 != null ? var0.getClass() : null; var1 != null; var1 = var1.getSuperclass()) {
         if ("de.audi.app.terminalmode.SDSAppHandler".equals(var1.getName())) {
            return true;
         }
      }

      return false;
   }

    /** V4.1 reconstructed call behavior.
     * Parameters: Object,String. Returns: as declared; void methods update module state.
     */
private static Object call(Object var0, String var1) throws Throwable {
      Method var2 = var0.getClass().getMethod(var1, NO_TYPES);
      var2.setAccessible(true);

      try {
         return var2.invoke(var0, NO_ARGS);
      } catch (InvocationTargetException var4) {
         throw var4.getTargetException();
      }
   }

    /** V4.1 reconstructed restore behavior.
     * Parameters: Object,String,Object,Object. Returns: as declared; void methods update module state.
     */
private static void restore(Object var0, String var1, Object var2, Object var3) {
      if (var0 != null && var2 != null) {
         try {
            Field var4 = findField(var0.getClass(), var1);
            if (var4 == null) {
               return;
            }

            var4.setAccessible(true);
            if (var4.get(var0) == var2) {
               var4.set(var0, var3);
            }
         } catch (Throwable var5) {
            Log.w("Siri", "SIRI_SHORT_PRESS " + var1 + " not restored: " + var5);
         }
      }
   }

    /** V4.1 reconstructed read behavior.
     * Parameters: Object,String. Returns: as declared; void methods update module state.
     */
private static Object read(Object var0, String var1) throws Exception {
      Field var2 = findField(var0.getClass(), var1);
      if (var2 == null) {
         return null;
      } else {
         var2.setAccessible(true);
         return var2.get(var0);
      }
   }

    /** V4.1 reconstructed findField behavior.
     * Parameters: Class,String. Returns: as declared; void methods update module state.
     */
private static Field findField(Class var0, String var1) {
      while (var0 != null && var0 != (java.lang.Object.class)) {
         try {
            return var0.getDeclaredField(var1);
         } catch (NoSuchFieldException var3) {
            var0 = var0.getSuperclass();
         }
      }

      return null;
   }

    /** V4.1 reconstructed unwrap behavior.
     * Parameters: Object,Class. Returns: as declared; void methods update module state.
     */
private static Object unwrap(Object var0, Class var1) {
      try {
         if (Proxy.isProxyClass(var0.getClass())) {
            InvocationHandler var2 = Proxy.getInvocationHandler(var0);
            if (var1.isInstance(var2)) {
               return ((SiriShortPress.Forward)var2).real;
            }
         }
      } catch (Throwable var3) {
      }

      return var0;
   }

    /** V4.1 reconstructed note behavior.
     * Parameters: String,String. Returns: as declared; void methods update module state.
     */
private static void note(String var0, String var1) {
      if (!var1.equals(lastNote)) {
         lastNote = var1;
         Log.w("Siri", "SIRI_SHORT_PRESS stock voice key kept (" + var0 + "): " + var1);
      }
   }

    /** V4.1 reconstructed name behavior.
     * Parameters: Object. Returns: as declared; void methods update module state.
     */
private static String name(Object var0) {
      return var0 == null ? "null" : var0.getClass().getName();
   }


   private abstract static class Forward implements InvocationHandler {
      final Object real;

      Forward(Object var1) {
         this.real = var1;
      }

      public final Object invoke(Object var1, Method var2, Object[] var3) throws Throwable {
         if (var2.getDeclaringClass()
            == (
               java.lang.Object.class
            )) {
            String var4 = var2.getName();
            if ("equals".equals(var4)) {
               return var3[0] == var1 ? Boolean.TRUE : Boolean.FALSE;
            }

            if ("hashCode".equals(var4)) {
               return new Integer(System.identityHashCode(var1));
            }

            if ("toString".equals(var4)) {
               return this.getClass().getName() + "(" + this.real + ")";
            }
         }

         return this.handle(var2, var3);
      }

      abstract Object handle(Method var1, Object[] var2) throws Throwable;

      final Object forward(Method var1, Object[] var2) throws Throwable {
         try {
            return var1.invoke(this.real, var2);
         } catch (InvocationTargetException var4) {
            throw var4.getTargetException();
         }
      }
   }

   private static final class Route extends SiriShortPress.Forward {
      Route(Object var1) {
         super(var1);
      }

      Object handle(Method var1, Object[] var2) throws Throwable {
         Object var3 = this.forward(var1, var2);
         return "isTerminalModeSpeechActive".equals(var1.getName()) && !Boolean.TRUE.equals(var3) && SiriShortPress.shortPressGoesToSiri(this.real)
            ? Boolean.TRUE
            : var3;
      }
   }

   private static final class Tap extends SiriShortPress.Forward {
      Tap(Object var1) {
         super(var1);
      }

      Object handle(Method var1, Object[] var2) throws Throwable {
         String var3 = var1.getName();
         boolean var4 = !"prewarm".equals(var3) && SiriShortPress.takeRouted();
         if ("cancelPrewarm".equals(var3) && SiriShortPress.armed && var4) {
            SiriShortPress.tap(this.real);
            return null;
         } else {
            return this.forward(var1, var2);
         }
      }
   }
}
