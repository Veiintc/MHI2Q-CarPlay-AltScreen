package de.audi.app.system;

import java.io.File;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.Comparator;
import com.luka.carplay.input.ConsoleKeyCarPlay;
import com.luka.carplay.telephony.GatedPhoneService;
import de.audi.app.terminalmode.IContext;
import de.audi.app.terminalmode.device.IDeviceManager;
import de.audi.app.terminalmode.device.TMDevice;
import de.audi.app.terminalmode.device.TMDeviceID;
import de.audi.app.terminalmode.dsi.carplay.CarplayDSILifecycleController;
import de.audi.app.terminalmode.dsi.carplay.DSICarplaySafe;
import de.audi.app.terminalmode.events.CallStateChangedEvent;
import de.audi.app.terminalmode.smartphone.carplay.CarPlayDSIManager;
import de.audi.atip.base.IFrameworkAccess;
import de.audi.atip.hmi.HMIService;
import de.audi.atip.hmi.IHMITerminalRegistry;
import de.audi.atip.hmi.event.ATIPEvent;
import de.audi.atip.hmi.event.EventDispatcher;
import de.audi.atip.hmi.event.KeyEvent;
import de.audi.atip.hmi.model.AbstractModelBank;
import de.audi.atip.hmi.model.ButtonListener;
import de.audi.atip.hmi.model.ButtonModel;
import de.audi.atip.hmi.model.ChoiceModel;
import de.audi.atip.hmi.model.HMIModel;
import de.audi.atip.keyhandling.IKeyEventDistributor;
import de.audi.atip.keyhandling.IVirtualGUIManager;
import de.audi.atip.log.NullLogChannel;
import de.audi.atip.power.IPowerManager;
import de.audi.atip.start.ILastmodeHandler;
import de.audi.atip.start.ILastmodeStorage;
import de.audi.atip.timer.Timer;
import de.audi.atip.timer.TimerListener;
import de.audi.kbd.KeyMap;
import de.audi.kbd.dsi.KbdListener;
import de.audi.kbd.hmi.KeyBoardManagerImpl;
import de.audi.kbd.hmi.VirtualButtonHandler;
import de.esolutions.fw.comm.dsi.keypanel.impl.DSIKeyPanelReplyService;
import de.esolutions.fw.dsi.keypanel.DSIKeyPanelDispatcher;
import de.esolutions.fw.util.serializer.IDeserializer;
import org.dsi.ifc.keypanel.DSIKeyPanel;
import org.osgi.framework.BundleContext;
import sun.misc.Unsafe;

/** Feed each captured DSI listener stream through the stock keyboard and button dispatch. */
public final class P1002PhysicalConsoleReplay {
    private static final class AppManager extends AbstractAppManagerCore {
        AppManager(IFrameworkAccess framework) { super(framework); }
        void handleHKSource(int key, int terminal) { }
        void handleHKOption(int key, int terminal) { }
        void handleHKNav(int key, int terminal) { }
    }

    private static final class Callbacks implements ButtonListener {
        final List<String> events = new ArrayList<>();
        public void keyPressed(int model, int key, int terminal) { record("pressed", model, key, terminal); }
        public void keyReleased(int model, int key, int terminal) { record("released", model, key, terminal); }
        public void keyTyped(int model, int key, int terminal) { record("typed", model, key, terminal); }
        public void keyLongTyped(int model, int key, int terminal) { record("longTyped", model, key, terminal); }
        private void record(String phase, int model, int key, int terminal) {
            events.add(phase + ":" + model + ":" + key + ":" + terminal);
        }
    }

    private static final class ReplayTimer extends Timer {
        private final long[] clock;
        private final TimerListener receiver;
        private long due = Long.MAX_VALUE;

        ReplayTimer(Timer original, TimerListener receiver, long[] clock) {
            super(original.getName(), original.getDelay(), true, receiver);
            this.clock = clock;
            this.receiver = receiver;
        }

        public synchronized void restart() { due = clock[0] + getDelay(); }
        public boolean cancel() {
            boolean running = due != Long.MAX_VALUE;
            due = Long.MAX_VALUE;
            return running;
        }
        public boolean isRunning() { return due != Long.MAX_VALUE; }

        void fire() {
            clock[0] = due;
            due = Long.MAX_VALUE;
            receiver.fireTimer(this);
        }
    }

    private static void advance(long target, long[] clock, ReplayTimer first, ReplayTimer second) {
        while (Math.min(first.due, second.due) <= target) {
            (first.due <= second.due ? first : second).fire();
        }
        clock[0] = target;
    }

    private static final class ScheduledEvent {
        final long due, order;
        final ATIPEvent event;
        ScheduledEvent(long due, long order, ATIPEvent event) { this.due = due; this.order = order; this.event = event; }
    }

    private static void advance(long target, long[] clock, ReplayTimer first, ReplayTimer second,
                                PriorityQueue<ScheduledEvent> hmiQueue) {
        while (true) {
            long hmiDue = hmiQueue.isEmpty() ? Long.MAX_VALUE : hmiQueue.peek().due;
            long oemDue = Math.min(first.due, second.due);
            if (Math.min(hmiDue, oemDue) > target) break;
            if (oemDue <= hmiDue) {
                advance(oemDue, clock, first, second);
            } else {
                clock[0] = hmiDue;
                hmiQueue.remove().event.dispatch();
            }
        }
        advance(target, clock, first, second);
    }

    private static <T> T proxy(Class<T> api, InvocationHandler handler) {
        return api.cast(Proxy.newProxyInstance(api.getClassLoader(), new Class<?>[] {api}, handler));
    }

    private static void set(Object receiver, String name, Object value) throws Exception {
        field(receiver.getClass(), name).set(receiver, value);
    }

    private static Field field(Class<?> owner, String name) throws Exception {
        Field field = owner.getDeclaredField(name);
        field.setAccessible(true);
        return field;
    }

    private static void require(boolean passed, String reason) {
        if (!passed) throw new IllegalStateException(reason);
    }

    private static void updateKey(DSIKeyPanelReplyService service, int keyboard, int key, int state, int time, int valid)
            throws Exception {
        int[] values = {keyboard, key, state, time, valid};
        int[] index = {0};
        IDeserializer input = proxy(IDeserializer.class, (object, method, args) -> values[index[0]++]);
        service.handleCallMethod((short)38, input, null);
        require(index[0] == values.length, "reply fields were not consumed");
    }

    private static void configure(Method reconcile, IFrameworkAccess framework, Path menu, boolean enabled)
            throws Exception {
        Files.write(menu, ("console_keys.enable=" + enabled + "\n").getBytes(StandardCharsets.US_ASCII));
        reconcile.invoke(null, framework, menu.getParent().toFile());
    }

    private interface Input {
        void send(long timestamp, int key, int state, int dsiTime) throws Exception;
    }

    private static void checkPress(Input input, long[] clock, List<Integer> pages, Callbacks callbacks,
            int raw, int duration, int page, String route) throws Exception {
        int before = pages.size(), firstCallback = callbacks.events.size();
        long start = clock[0] + 1000;
        input.send(start, raw, 1, 0);
        input.send(start + duration, raw, 0, duration < 500 ? duration : 0);
        List<Integer> requested = pages.subList(before, pages.size());
        List<String> stock = callbacks.events.subList(firstCallback, callbacks.events.size());
        require(requested.equals(page == 0 ? new ArrayList<Integer>() : Arrays.asList(page)),
            "key " + raw + " at " + duration + " ms sent " + requested);
        require(stock.equals(page == 0
                ? Arrays.asList("pressed:" + route, "typed:" + route, "released:" + route)
                : Arrays.asList("pressed:" + route, "released:" + route)),
            "key " + raw + " at " + duration + " ms sent OEM callbacks " + stock);
    }

    private static void checkBoundaries(Input input, long[] clock, List<Integer> pages, Callbacks callbacks)
            throws Exception {
        for (int duration : new int[] {499, 500, 501, 520, 539, 540, 600}) {
            checkPress(input, clock, pages, callbacks, 4, duration, duration < 500 ? 3 : 0, "116:5:0");
            checkPress(input, clock, pages, callbacks, 3, duration, duration < 500 ? 2 : 0, "118:4:0");
        }
        // Two physical taps with a 20 ms gap must generate one request each.
        long start = clock[0] + 1000;
        int before = pages.size();
        input.send(start, 4, 1, 0);
        input.send(start + 150, 4, 0, 150);
        input.send(start + 170, 4, 1, 0);
        input.send(start + 320, 4, 0, 150);
        require(pages.subList(before, pages.size()).equals(Arrays.asList(3, 3)), "rapid NAV taps duplicated or lost");
        System.out.println("P1002_CONSOLE_BOUNDARIES_PASS NAV/TEL=499,500,501,520,539,540,600 ms and rapid NAV taps");
    }

    public static void main(String[] args) throws Exception {
        long[] timestamp = {0};
        long[] nextOrder = {0};
        boolean enabled = args.length > 1 && args[1].equals("enabled");
        boolean disabled = args.length > 1 && args[1].equals("disabled");
        List<Integer> pages = new ArrayList<>();
        int[] foregroundRequests = {0};
        boolean[] failRequest = {false};
        int[] failedRequests = {0};
        PriorityQueue<ScheduledEvent> hmiQueue = new PriorityQueue<>(
            Comparator.comparingLong((ScheduledEvent event) -> event.due).thenComparingLong(event -> event.order));
        EventDispatcher dispatcher = proxy(EventDispatcher.class, (object, method, values) -> {
            if (method.getName().equals("isDispatchThread")) return true;
            if (method.getName().equals("postEvent")) {
                long delay = values.length == 1 ? 0 : (Long)values[1];
                hmiQueue.add(new ScheduledEvent(timestamp[0] + delay, nextOrder[0]++, (ATIPEvent)values[0]));
            }
            return null;
        });
        AbstractModelBank.initLogging(name -> NullLogChannel.getInstance());
        Map<Integer, HMIModel> models = new HashMap<>();
        ChoiceModel switchToCarPlay = new ChoiceModel(4095) {
            public void setValue(int value) {
                super.setValue(value);
                foregroundRequests[0]++;
            }
        };
        HMIService hmi = proxy(HMIService.class, (object, method, values) -> {
            if (method.getName().equals("getEventDispatcher")) return dispatcher;
            if (method.getName().equals("getChoiceModel") && (Integer)values[0] == 4095) return switchToCarPlay;
            if (!method.getName().equals("getModel")) return null;
            int model = (Integer)values[0];
            return models.computeIfAbsent(model, id -> id == 3937 ? new ChoiceModel(id) : new ButtonModel(id));
        });
        AbstractModelBank.setHMIservice(hmi);
        ILastmodeStorage storage = proxy(ILastmodeStorage.class, (object, method, values) -> 0);
        ILastmodeHandler lastmode = proxy(ILastmodeHandler.class, (object, method, values) -> storage);
        BundleContext bundle = proxy(BundleContext.class, (object, method, values) -> null);
        IPowerManager power = proxy(IPowerManager.class, (object, method, values) -> null);
        Map<Integer, VirtualButtonHandler> handlers = new HashMap<>();
        IKeyEventDistributor distributor = proxy(IKeyEventDistributor.class, (object, method, values) -> {
            if (method.getName().equals("setHardkeyListeners")) return null;
            KeyEvent event = (KeyEvent)values[0];
            VirtualButtonHandler handler = handlers.get(KeyMap.getVirtualButtonId(event.getKeyCode()));
            require(handler != null, "no virtual button for " + event.getKeyCode());
            if (method.getName().equals("keyPressed")) handler.keyPressed(event);
            else if (method.getName().equals("keyReleased")) handler.keyReleased(event);
            else throw new IllegalStateException("unexpected key event " + method.getName());
            return null;
        });
        IHMITerminalRegistry registry = proxy(IHMITerminalRegistry.class, (object, method, values) -> distributor);
        IFrameworkAccess framework = proxy(IFrameworkAccess.class, (object, method, values) -> {
            switch (method.getName()) {
                case "getLogChannel": return NullLogChannel.getInstance();
                case "getHMIService": return hmi;
                case "getHmiServiceApp": return hmi;
                case "getHMITerminalRegistry": return registry;
                case "getLastmodeHandler": return lastmode;
                case "getBundleCxt": return bundle;
                case "getPowerMgr": return power;
                case "getMonotonicTime": return timestamp[0];
                default:
                    if (method.getReturnType() == boolean.class) return false;
                    if (method.getReturnType() == int.class) return 0;
                    return null;
            }
        });
        AppManager application = new AppManager(framework);
        Callbacks callbacks = new Callbacks();
        for (int virtual : new int[] {19, 20, 22, 23, 40}) {
            VirtualButtonHandler handler = new VirtualButtonHandler(framework, virtual);
            ButtonModel model = (ButtonModel)application.getVirtualButton(virtual);
            model.setButtonListener(callbacks);
            handler.addModel(model);
            handlers.put(virtual, handler);
        }
        KeyBoardManagerImpl delivery = new KeyBoardManagerImpl(framework,
            proxy(IVirtualGUIManager.class, (object, method, values) -> null));
        Field access = Unsafe.class.getDeclaredField("theUnsafe");
        access.setAccessible(true);
        Unsafe unsafe = (Unsafe)access.get(null);
        KbdListener listener = (KbdListener)unsafe.allocateInstance(KbdListener.class);
        set(listener, "fwServices", framework);
        set(listener, "keyBoardManager", delivery);
        set(listener, "logChannelInput", NullLogChannel.getInstance());
        set(listener, "logChannelKeyEvent", NullLogChannel.getInstance());
        set(listener, "powerEventLock", new Object());
        set(listener, "powerState", new int[8]);
        Class<?> detector = Class.forName("de.audi.kbd.dsi.ComboKeyDetector");
        Constructor<?> constructor = detector.getDeclaredConstructor(IFrameworkAccess.class, KbdListener.class);
        constructor.setAccessible(true);
        TimerListener comboDetector = (TimerListener)constructor.newInstance(framework, listener);
        set(listener, "comboKeyDetector", comboDetector);
        Field delayField = detector.getDeclaredField("keydelayTimer");
        Field comboField = detector.getDeclaredField("keycomboTimer");
        delayField.setAccessible(true);
        comboField.setAccessible(true);
        ReplayTimer delayTimer = new ReplayTimer((Timer)delayField.get(comboDetector), comboDetector, timestamp);
        ReplayTimer comboTimer = new ReplayTimer((Timer)comboField.get(comboDetector), comboDetector, timestamp);
        delayField.set(comboDetector, delayTimer);
        comboField.set(comboDetector, comboTimer);
        DSIKeyPanelDispatcher panel = new DSIKeyPanelDispatcher(0);
        panel.addNotificationListener(DSIKeyPanel.ATTR_KEY2, listener);
        DSIKeyPanelReplyService keyPanel = (DSIKeyPanelReplyService)panel.getService();
        Input input = (at, key, state, dsiTime) -> {
            advance(at, timestamp, delayTimer, comboTimer, hmiQueue);
            updateKey(keyPanel, 1, key, state, dsiTime, 1);
            advance(at, timestamp, delayTimer, comboTimer, hmiQueue);
        };
        System.out.println("OEM key-combination delay: " + delayTimer.getDelay() + " ms");

        IContext context = null;
        Field installed = field(ConsoleKeyCarPlay.class, "installed");
        Field buttonListener = field(ButtonModel.class, "buttonListener");
        Method reconcile = ConsoleKeyCarPlay.class.getDeclaredMethod("reconcile", IFrameworkAccess.class, File.class);
        reconcile.setAccessible(true);
        IContext[] connections = new IContext[2];
        Path menu = null;
        if (enabled || disabled) {
            Class<?> type = Class.forName("de.audi.app.terminalmode.SmartphoneManager$SmartphoneType");
            TMDevice device = new TMDevice(TMDeviceID.class.getConstructor(String.class, type)
                .newInstance("fixture", type.getField("CARPLAY").get(null)));
            Field state = field(TMDevice.class, "connectionState");
            state.set(device, state.getType().getField("ACTIVE").get(null));
            device.setSelected(true);
            IDeviceManager devices = proxy(IDeviceManager.class, (obj, method, values) -> device);
            DSICarplaySafe dsi = proxy(DSICarplaySafe.class, (obj, method, values) -> {
                require(method.getName().equals("requestUI"), "unexpected CarPlay DSI request");
                if (failRequest[0]) {
                    failedRequests[0]++;
                    throw new IllegalStateException("injected requestUI failure");
                }
                pages.add((Integer)values[0]);
                return null;
            });
            CarplayDSILifecycleController controller =
                (CarplayDSILifecycleController)unsafe.allocateInstance(CarplayDSILifecycleController.class);
            set(controller, "dsiCarplaySafe", dsi);
            CarPlayDSIManager manager = (CarPlayDSIManager)unsafe.allocateInstance(CarPlayDSIManager.class);
            set(manager, "carPlayDSILifecycleController", controller);
            for (int i = 0; i < connections.length; i++) {
                connections[i] = proxy(IContext.class, (obj, method, values) -> {
                    if (method.getName().equals("getFramework")) return framework;
                    if (method.getName().equals("getDeviceManager")) return devices;
                    if (method.getName().equals("get") && values.length == 2 && values[1] == CarPlayDSIManager.class)
                        return manager;
                    return null;
                });
            }
            context = connections[0];
            menu = Files.createTempDirectory("p1002-console-config-").resolve("menu.ini");
            menu.getParent().toFile().deleteOnExit();
            menu.toFile().deleteOnExit();
            ConsoleKeyCarPlay.activate(context);
            configure(reconcile, framework, menu, enabled);
            require((installed.get(null) != null) == enabled, "initial shortcut setting was not applied");
        }

        List<String> expected = new ArrayList<>();
        int beforeDisconnect = 0;
        for (String line : Files.readAllLines(Paths.get(args[0]), StandardCharsets.US_ASCII)) {
            String[] row = line.split("\t");
            require(row.length == 6 || row.length == 7, "expected timestamp, five DSI fields and optional session marker");
            int before = callbacks.events.size();
            advance(Long.parseLong(row[0]), timestamp, delayTimer, comboTimer, hmiQueue);
            if (row.length == 7 && row[6].equals("disconnected") && context != null) {
                beforeDisconnect = pages.size();
                ConsoleKeyCarPlay.deactivate();
                context = null;
                if (enabled) {
                    for (int id : new int[] {116, 114, 118, 119})
                        require(buttonListener.get(models.get(id)) == callbacks, "listener not restored for " + id);
                    require(installed.get(null) == null, "disconnected session still installed");
                }
            }
            int afterTimers = callbacks.events.size();
            int keyboard = Integer.parseInt(row[1]), raw = Integer.parseInt(row[2]),
                    state = Integer.parseInt(row[3]), dsiTime = Integer.parseInt(row[4]), valid = Integer.parseInt(row[5]);
            require(keyboard == 1 && valid == 1 && (state == 0 || state == 1), "unexpected sampled key edge");
            updateKey(keyPanel, keyboard, raw, state, dsiTime, valid);
            advance(timestamp[0], timestamp, delayTimer, comboTimer, hmiQueue);
            String route;
            switch (raw) {
                case 1: route = "114:2:0"; break;
                case 3: route = "118:4:0"; break;
                case 4: route = "116:5:0"; break;
                case 15: route = "119:1:0"; break;
                default: throw new IllegalStateException("unexpected sampled key " + raw);
            }
            if (state == 1) expected.addAll(Arrays.asList("pressed:" + route, "typed:" + route));
            else expected.add("released:" + route);
            System.out.println(raw + "\t" + state + "\t" + dsiTime + "\ttimers="
                    + callbacks.events.subList(before, afterTimers) + "\tedge="
                    + callbacks.events.subList(afterTimers, callbacks.events.size()));
        }
        advance(timestamp[0] + 10000, timestamp, delayTimer, comboTimer, hmiQueue);
        if (enabled) {
            List<Integer> expectedPages = Arrays.asList(3, 3, 3, 5, 2, 4);
            require(pages.equals(expectedPages), "unexpected CarPlay pages: " + pages);
            require(beforeDisconnect == pages.size(), "detached key sent a CarPlay page request");
            require(foregroundRequests[0] == pages.size(), "missing or duplicate foreground toggle");
            List<String> stockTyped = new ArrayList<>();
            for (String event : callbacks.events)
                if (event.startsWith("typed:")) stockTyped.add(event);
            require(stockTyped.equals(Arrays.asList("typed:116:5:0", "typed:116:5:0",
                "typed:114:2:0", "typed:118:4:0", "typed:119:1:0")), "unexpected stock typed: " + stockTyped);
            List<String> allEdges = new ArrayList<>();
            for (String event : expected)
                if (!event.startsWith("typed:")) allEdges.add(event);
            List<String> stockEdges = new ArrayList<>();
            for (String event : callbacks.events)
                if (!event.startsWith("typed:")) stockEdges.add(event);
            require(stockEdges.equals(allEdges), "press/release callbacks changed: " + stockEdges);
            System.out.println("P1002_CONSOLE_SHORTCUTS_PASS pages=" + pages + " stock typed=" + stockTyped);
        } else {
            require(callbacks.events.equals(expected), "unexpected model dispatch sequence: " + callbacks.events);
            require(pages.isEmpty(), "disabled shortcuts issued DSI request");
        }
        System.out.println("P1002_PHYSICAL_CONSOLE_REPLAY_PASS");
        if (!enabled) return;

        ConsoleKeyCarPlay.activate(connections[1]);
        configure(reconcile, framework, menu, true);
        checkBoundaries(input, timestamp, pages, callbacks);
        new GatedPhoneService(null);
        GatedPhoneService.onCarPlayCalls(new CallStateChangedEvent[] {
            new CallStateChangedEvent("", "", 3, 0, "incoming")
        });
        checkPress(input, timestamp, pages, callbacks, 3, 250, 0, "118:4:0");
        GatedPhoneService.onCarPlayCalls(null);
        checkPress(input, timestamp, pages, callbacks, 3, 250, 2, "118:4:0");
        System.out.println("P1002_CONSOLE_TEL_CALL_PASSTHROUGH_PASS");

        int beforeFailure = foregroundRequests[0];
        failRequest[0] = true;
        checkPress(input, timestamp, pages, callbacks, 4, 250, 0, "116:5:0");
        checkPress(input, timestamp, pages, callbacks, 1, 250, 0, "114:2:0");
        failRequest[0] = false;
        require(failedRequests[0] == 2 && foregroundRequests[0] == beforeFailure,
            "failed DSI request caused a duplicate or a foreground switch");
        System.out.println("P1002_CONSOLE_DSI_FAILURE_PASS");

        configure(reconcile, framework, menu, false);
        checkPress(input, timestamp, pages, callbacks, 4, 250, 0, "116:5:0");
        configure(reconcile, framework, menu, true);
        checkPress(input, timestamp, pages, callbacks, 4, 250, 3, "116:5:0");
        int beforeHold = callbacks.events.size(), beforeRoutes = pages.size();
        long press = timestamp[0] + 1000;
        input.send(press, 1, 1, 0);
        ConsoleKeyCarPlay.deactivate();
        input.send(press + 200, 1, 0, 200);
        require(callbacks.events.subList(beforeHold, callbacks.events.size()).equals(
            Arrays.asList("pressed:114:2:0", "typed:114:2:0", "released:114:2:0"))
            && pages.size() == beforeRoutes && installed.get(null) == null, "disconnect lost a held MEDIA key");
        ConsoleKeyCarPlay.activate(connections[0]);
        configure(reconcile, framework, menu, true);
        checkPress(input, timestamp, pages, callbacks, 1, 250, 5, "114:2:0");
        require(foregroundRequests[0] == pages.size(), "session change caused a duplicate foreground switch");
        ConsoleKeyCarPlay.deactivate();
        System.out.println("P1002_CONSOLE_SESSION_PASS live setting, held key disconnect, reconnect");
    }
}
