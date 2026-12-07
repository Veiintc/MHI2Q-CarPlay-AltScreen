package com.luka.carplay.routeguidance;

import com.luka.carplay.framework.StateFile;
import java.io.File;
import java.io.FileOutputStream;
import java.lang.reflect.Method;
import java.util.Hashtable;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import com.luka.carplay.cluster.ClusterStateController;
import com.luka.carplay.cluster.ClusterLayerController;
import de.audi.tghu.fwhmi.IDisplayManagerKombiControl;

/** Host JVM checks; the class is never included in the vehicle JAR. */
public final class HmiPortTest {
    /** Record production crop writes. Parameters: proxy/method/arguments.
     * Returns null for void display operations; no vehicle display is accessed.
     */
    public static final class DisplayProbe implements InvocationHandler {
        int cropCalls, x;
        public synchronized Object invoke(Object proxy, Method method, Object[] args) {
            if (method.getName().equals("setCropping")) {
                cropCalls++;
                x = ((Integer)args[6]).intValue();
            }
            return null;
        }
    }

    /** Set isolated controller state without starting vehicle workers.
     * @param name private controller field @param value fixture value
     * Returns: no value; reflection failure fails the host test.
     */
    private static void controllerField(String name, Object value) throws Exception {
        Field field = ClusterStateController.class.getDeclaredField(name);
        field.setAccessible(true);
        field.set(null, value);
    }

    /** Replay unchanged SMALL view across skin changes through real RGI apply.
     * Parameters: none. Returns nothing; checks cropping updates without a VIEW press.
     */
    private static void sportLayoutRefresh() throws Exception {
        DisplayProbe probe = new DisplayProbe();
        IDisplayManagerKombiControl dm = (IDisplayManagerKombiControl)Proxy.newProxyInstance(
            HmiPortTest.class.getClassLoader(), new Class[] { IDisplayManagerKombiControl.class }, probe);
        ClusterLayerController.bind(dm, 1);
        controllerField("carPlaySessionActive", Boolean.TRUE);
        controllerField("rgiPresentationActive", Boolean.TRUE);
        controllerField("smallScreenViewArea", Boolean.TRUE);
        controllerField("lastLayoutClass", "unknown");
        ClusterLayerController.setGlassLayout(280, 200, new int[] {1,1,1,1},
            new int[] {10,20,30,40}, new int[] {0,0,0,0});
        Method observed = ClusterStateController.class.getDeclaredMethod("acceptLayoutObservation",
            new Class[] {String.class, Boolean.TYPE});
        observed.setAccessible(true);
        observed.invoke(null, new Object[] {"LayoutMIB2HighB9", Boolean.FALSE});
        check(probe.x == 20, "classic SMALL crop missing");
        int previous = probe.cropCalls;
        observed.invoke(null, new Object[] {"LayoutMIB2HighB9Sport", Boolean.TRUE});
        check(probe.cropCalls > previous && probe.x == 40, "Sport crop waits for VIEW press");
        previous = probe.cropCalls;
        observed.invoke(null, new Object[] {"LayoutMIB2HighB9Sport", Boolean.TRUE});
        check(probe.cropCalls == previous, "unchanged skin repeatedly reapplied");
        observed.invoke(null, new Object[] {"LayoutMIB2HighB9", Boolean.FALSE});
        check(probe.x == 20, "return to Classic did not restore crop");
        controllerField("carPlaySessionActive", Boolean.FALSE);
        previous = probe.cropCalls;
        observed.invoke(null, new Object[] {"LayoutMIB2HighB9Sport", Boolean.TRUE});
        check(probe.cropCalls == previous, "inactive session changed planes");
        ClusterLayerController.setGlassLayout(0, 0, null, null, null);
        controllerField("carPlaySessionActive", Boolean.TRUE);
        ClusterLayerController.onVcPresentation(false);
        observed.invoke(null, new Object[] {"LayoutMIB2HighB9", Boolean.FALSE});
        Field backing = ClusterLayerController.class.getDeclaredField("stockBacking");
        backing.setAccessible(true);
        check(!backing.getBoolean(null), "Classic retained Sport backing");
        observed.invoke(null, new Object[] {"LayoutMIB2HighB9Sport", Boolean.TRUE});
        check(backing.getBoolean(null), "built-in Sport arrow lacks stock backing");
        ClusterLayerController.setCustomRgiPack(true);
        ClusterLayerController.setRendererPackStatus(ClusterLayerController.RENDERER_PACK_LOADED);
        check(!backing.getBoolean(null), "custom pack retained opaque stock backing");
        ClusterLayerController.setRendererPackStatus(ClusterLayerController.RENDERER_PACK_REJECTED);
        check(backing.getBoolean(null), "rejected pack did not restore Sport fallback");
        controllerField("carPlaySessionActive", Boolean.FALSE);
        controllerField("rgiPresentationActive", Boolean.FALSE);
        System.out.println("HMI_SPORT_SAME_VIEW_REAPPLY=PASS");
    }
    /** Fail a host check. @param value expected condition @param message failure text
     * Returns: no value; throws AssertionError on failure.
     */
    private static void check(boolean value, String message) {
        if (!value) throw new AssertionError(message);
    }

    /** Parse a temporary snapshot via the production parser.
     * @param file fixture path @param text fixture contents
     * @return production parser result or null for incomplete data
     */
    private static Hashtable state(File file, String text) throws Exception {
        FileOutputStream stream = new FileOutputStream(file);
        stream.write(text.getBytes("UTF-8")); stream.close();
        Method parse = StateFile.class.getDeclaredMethod("parse", new Class[] { File.class });
        parse.setAccessible(true);
        return (Hashtable)parse.invoke(null, new Object[] { file });
    }

    /** Run transaction, ETA inference and UTF-8 boundary checks.
     * @param args writable fixture filename as the single argument
     * Returns: no value; an assertion or exception fails the process.
     */
    public static void main(String[] args) throws Exception {
        File file = new File(args[0]);
        check(state(file, "enable=off\n") == null, "partial state committed");
        check(state(file, "enable=off\neof=1\ntrailing junk\n") == null, "post-EOF bytes committed");
        check(state(file, "enable=off\neof=1\n\n").get("enable").equals("off"), "valid EOF failed");
        check(state(file, "enable=off\neof=0\n") == null, "false EOF committed");
        check(state(file, "enable=o\u0000ff\neof=1\n") == null, "NUL state committed");
        EtaClock clock = new EtaClock();
        int now = 1700000000, remaining = 900, offset = 28800;
        check(clock.resolve(now + remaining + offset, remaining, now, offset) == now + remaining,
              "local ETA not normalized");
        check(clock.verdict() == EtaClock.LOCAL && clock.takeVerdictChanged(), "local verdict missing");
        check(!clock.takeVerdictChanged(), "verdict latch not consumed");
        clock.reset();
        check(clock.resolve(now + remaining, remaining, now, -18000) == now + remaining &&
              clock.verdict() == EtaClock.UTC, "UTC ETA altered");
        clock.reset();
        check(clock.resolve(now + 9999, remaining, now, offset) == now + 9999 &&
              clock.verdict() == EtaClock.UNCLEAR, "uncertain ETA guessed");
        check(clock.resolve(-1, remaining, now, offset) == -1, "unknown ETA changed");
        check(RgiCardFields.etaMinutesLocal(86400L + 3660L) == 61, "ETA midnight wrap");
        check(RgiCardFields.etaMinutesLocal(-1) == 65535, "unknown ETA sentinel");
        check(RgiCardFields.context(true, false, false, false) == 6, "sport small context");
        check(RgiCardFields.context(false, true, true, false) == 7, "phone context");
        check(RgiCardFields.context(true, true, true, true) == 8, "startup priority");
        String text = "导航\ud83d\ude97道路";
        for (int limit = 0; limit <= 20; limit++) {
            byte[] bytes = RendererServer.utf8Within(text, limit);
            check(bytes.length <= limit, "UTF-8 cap exceeded");
            String decoded = new String(bytes, "UTF-8");
            check(text.startsWith(decoded) && decoded.indexOf('\ufffd') < 0, "split UTF-8 scalar");
        }
        sportLayoutRefresh();
        System.out.println("HMI_STATE_ETA_CONTEXT_UTF8=PASS");
    }
}
