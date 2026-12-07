import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import de.audi.atip.base.IFrameworkAccess;
import de.audi.atip.hmi.event.KeyEvent;
import de.audi.atip.hmi.modelaccess.ButtonModelGUI;
import de.audi.atip.log.LogChannel;
import de.audi.kbd.dsi.KbdListener;
import de.audi.kbd.hmi.VirtualButtonHandler;
import sun.misc.Unsafe;

/** Replay original model dispatch and check the separate diagnostics output. */
public final class P1002ConsoleTraceTest {
    private static void require(boolean condition, String failure) {
        if (!condition) throw new IllegalStateException(failure);
    }

    private static void pressAndRelease(VirtualButtonHandler handler, int key, int terminal) {
        handler.keyPressed(new KeyEvent(null, KeyEvent.KEY_PRESSED, key, terminal));
        handler.keyReleased(new KeyEvent(null, KeyEvent.KEY_RELEASED, key, terminal));
    }

    public static void main(String[] args) throws Exception {
        Path directory = Paths.get(args[0]);
        Path logFile = directory.resolve("p1002-console-keys.log");
        Path marker = directory.resolve("p1002-console-keys.enabled");
        System.setProperty("p1002.console.trace.directory", directory.toString());

        LogChannel log = new P1002KeyboardReplayTest.QuietLog();
        log.setLogThreshold(0);
        IFrameworkAccess framework = (IFrameworkAccess)Proxy.newProxyInstance(
                IFrameworkAccess.class.getClassLoader(), new Class<?>[] {IFrameworkAccess.class},
                (proxy, method, values) -> log);
        List<String> delivered = new ArrayList<>();
        List<String> originalCalls = Arrays.asList("getID", "keyPressed:5:2", "keyTyped:5:2",
                "getID", "keyReleased:5:2");
        ButtonModelGUI model = (ButtonModelGUI)Proxy.newProxyInstance(
                ButtonModelGUI.class.getClassLoader(), new Class<?>[] {ButtonModelGUI.class},
                (proxy, method, values) -> {
                    String name = method.getName();
                    if (name.equals("getID")) {
                        delivered.add(name);
                        return Integer.valueOf(116);
                    }
                    delivered.add(name + ":" + values[0] + ":" + values[1]);
                    return null;
                });
        VirtualButtonHandler handler = new VirtualButtonHandler(framework, 23);
        handler.addModel(model);
        pressAndRelease(handler, 5, 2);
        require(delivered.equals(originalCalls), "disabled trace changed OEM calls");
        require(!Files.exists(logFile), "trace should be off until requested");

        Files.createFile(marker);
        Field unsafeField = Unsafe.class.getDeclaredField("theUnsafe");
        unsafeField.setAccessible(true);
        Unsafe unsafe = (Unsafe)unsafeField.get(null);
        KbdListener listener = (KbdListener)unsafe.allocateInstance(KbdListener.class);
        Field logger = KbdListener.class.getDeclaredField("logChannelInput");
        logger.setAccessible(true);
        logger.set(listener, log);
        // An invalid sample from a non-touchpad keyboard returns before reaching hardware services.
        listener.updateKey2(2, 104, 1, 257, 0);
        listener.updateKey2(2, 99, 1, 258, 0);
        delivered.clear();
        pressAndRelease(handler, 5, 2);
        require(delivered.equals(originalCalls), "enabled trace changed OEM calls");
        List<String> lines = Files.readAllLines(logFile, StandardCharsets.US_ASCII);
        String[] expected = {"raw keyboard=2 key=104 state=1 dsiTime=257 valid=0",
                "keyPressed hmi=5 terminal=2 model=116 virtual=23",
                "keyTyped hmi=5 terminal=2 model=116 virtual=23",
                "keyReleased hmi=5 terminal=2 model=116 virtual=23"};
        require(lines.size() == expected.length, "unexpected count of trace records");
        for (int index = 0; index < expected.length; index++) {
            String[] record = lines.get(index).split(" ", 3);
            require(Integer.parseInt(record[0]) == index + 1 && Long.parseLong(record[1]) > 0
                    && record[2].equals(expected[index]), "incorrect trace record: " + lines.get(index));
        }

        Files.delete(logFile);
        Files.createDirectory(logFile);
        delivered.clear();
        pressAndRelease(handler, 5, 2);
        require(delivered.equals(originalCalls), "unwritable log interrupted OEM calls");
        Files.delete(logFile);
        Files.write(logFile, new byte[65536]);
        delivered.clear();
        pressAndRelease(handler, 5, 2);
        require(Files.size(logFile) == 65536 && delivered.equals(originalCalls), "log cap changed OEM calls");
        Files.delete(marker);
        System.out.println("P1002_CONSOLE_TRACE_REPLAY_PASS");
    }
}
