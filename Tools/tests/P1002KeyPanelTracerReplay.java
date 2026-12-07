import java.io.InputStream;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Enumeration;
import java.util.List;
import java.util.Properties;
import de.audi.tghu.dsitrace.AbstractTraceProxy;
import de.audi.tghu.dsitrace.DSIKeyPanelListenerProxy;
import de.audi.tghu.dsitrace.ITraceEvent;
import de.audi.tghu.dsitrace.ITraceRegistry;
import de.audi.tghu.dsitrace.TraceConfigurator;
import de.audi.tghu.dsitrace.appender.RollingFileAppender;
import org.dsi.ifc.keypanel.DSIKeyPanelListener;

/** Replay synthetic keypresses through the unmodified OEM tracer and file appender. */
public final class P1002KeyPanelTracerReplay {
    private static void require(boolean condition, String failure) {
        if (!condition) throw new IllegalStateException(failure);
    }

    public static void main(String[] args) throws Exception {
        Properties properties = new Properties();
        try (InputStream input = Files.newInputStream(Paths.get(args[0]))) {
            properties.load(input);
        }
        Path file = Paths.get(args[1]).resolve("keypanel.log");
        require("keypanelFile".equals(properties.getProperty("use.appender"))
                && "".equals(properties.getProperty("activate.extension")), "unexpected backend or active extension");
        List<String> scopes = new ArrayList<>();
        for (String name : properties.stringPropertyNames()) {
            if (name.startsWith("org.dsi.ifc.")) scopes.add(name + "=" + properties.getProperty(name));
            require(!name.startsWith("extension.") && !name.endsWith(".port"), "unexpected control configuration");
        }
        require(scopes.equals(Arrays.asList("org.dsi.ifc.keypanel.DSIKeyPanel=full")), "expected KeyPanel only");
        properties.setProperty("appender.keypanelFile.file", file.toString());

        TraceConfigurator configuration = new TraceConfigurator();
        Method configure = TraceConfigurator.class.getDeclaredMethod("doConfigureAppenders", Properties.class);
        configure.setAccessible(true);
        configure.invoke(configuration, properties);
        Enumeration<?> appenders = configuration.getAllAppenders();
        RollingFileAppender writer = (RollingFileAppender)appenders.nextElement();
        require(!appenders.hasMoreElements(), "expected one local appender");
        require(writer.getMaximumFileSize() == 65536 && writer.getMaxBackupIndex() == 1
                && writer.getImmediateFlush(), "unexpected file rotation or flushing");

        List<String> forwarded = new ArrayList<>();
        ClassLoader loader = P1002KeyPanelTracerReplay.class.getClassLoader();
        ITraceRegistry registry = (ITraceRegistry)Proxy.newProxyInstance(loader,
                new Class<?>[] {ITraceRegistry.class}, (proxy, method, values) -> {
                    if (method.getName().equals("callAppenders")) writer.doAppend((ITraceEvent)values[0]);
                    return null;
                });
        DSIKeyPanelListener listener = (DSIKeyPanelListener)Proxy.newProxyInstance(loader,
                new Class<?>[] {DSIKeyPanelListener.class}, (proxy, method, values) -> {
                    if (method.getName().equals("updateKey2")) forwarded.add(Arrays.toString(values));
                    return null;
                });
        DSIKeyPanelListenerProxy tap = new DSIKeyPanelListenerProxy(registry, listener, 0);
        tap.yySetTraceMode(AbstractTraceProxy.YY_TRACE_MODE_FULL);
        tap.updateKey2(2, 4, 1, 257, 1);
        tap.updateKey2(2, 104, 0, 341, 1);
        require(forwarded.equals(Arrays.asList("[2, 4, 1, 257, 1]", "[2, 104, 0, 341, 1]")),
                "original listener lost or changed a callback");
        List<String> events = new ArrayList<>();
        for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
            if (line.contains("updateKey2")) events.add(line);
        }
        require(events.size() == 2, "the OEM writer did not record both callbacks");
        require(events.get(0).endsWith("|int:2|int:4|int:1|int:257|int:1")
                && events.get(1).endsWith("|int:2|int:104|int:0|int:341|int:1"),
                "incorrect raw parameters: " + events);

        for (int index = 0; index < 3000; index++) tap.updateKey2(2, 4, 1, index, 1);
        writer.close();
        Path rotated = file.resolveSibling("keypanel.log.1");
        require(Files.exists(rotated) && !Files.exists(file.resolveSibling("keypanel.log.2")),
                "unexpected rolling log file count");
        require(Files.size(file) + Files.size(rotated) < 132000, "rolling file size exceeded the two-file limit");
        System.out.println("P1002_VENDOR_KEYPANEL_FILE_REPLAY_PASS");
    }
}
