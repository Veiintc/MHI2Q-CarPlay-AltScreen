package com.luka.carplay.settings;

import com.luka.carplay.cluster.ClusterStateController;
import com.luka.carplay.cluster.ClusterLayerController;
import de.audi.tghu.fwhmi.IDisplayManagerKombiControl;
import com.luka.carplay.routeguidance.BAPBridge;
import com.luka.carplay.routeguidance.ManeuverDistancePolicy;
import com.luka.carplay.routeguidance.ManeuverMapper;
import com.luka.carplay.routeguidance.RouteGuidance;
import de.audi.atip.interapp.combi.bap.navi.CombiBAPServiceNavi;
import de.audi.atip.interapp.combi.bap.navi.data.CombiBAPNaviManeuverDescriptor;
import org.dsi.ifc.displaymanagement.DisplayContext;
import de.audi.atip.hmi.model.AbstractModelBank;
import de.audi.atip.hmi.model.ChoiceModel;
import de.audi.atip.hmi.view.HMIView;
import de.audi.atip.hmi.view.Screen;
import de.audi.atip.log.LogChannel;
import de.audi.atip.log.LogChannelFactory;
import de.audi.atip.statemachine.AbstractSMM;
import de.audi.atip.statemachine.SMEventSystem;
import de.audi.atip.statemachine.State;
import de.audi.atip.statemachine.Transition;
import de.esolutions.hmi.widgets.audi.base.AbstractWidget;
import de.esolutions.hmi.widgets.audi.base.eal.IWrappedFont;
import de.esolutions.hmi.widgets.audi.evo.ScreenWidgetEVO;
import de.esolutions.hmi.widgets.audi.evo.widgets.ContainerController;
import de.esolutions.hmi.widgets.audi.evo.widgets.LabelController;
import de.esolutions.hmi.widgets.audi.evo.widgets.TitleBarWidget;
import de.esolutions.hmi.widgets.audi.evo.widgets.menu.ListController;
import de.esolutions.hmi.widgets.audi.evo.widgets.menu.MenuController;
import de.esolutions.hmi.widgets.audi.evo.widgets.menu.MenuItemController;
import java.io.File;
import java.io.FileOutputStream;
import java.lang.reflect.*;
import java.util.Hashtable;
import sun.misc.Unsafe;
import de.audi.atip.i18n.ILanguageManager;
import de.audi.atip.i18n.Language;
import de.audi.atip.base.IFrameworkAccess;

/** Real P1002 table and widget tests without native rendering or vehicle writes. */
public final class CarPlaySettingsTest {
    /** Fail on an invalid invariant. Params: condition/message. Returns: none. */
    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    /** Find an inherited field. Params: class and name. Returns: accessible field. */
    private static Field field(Class type, String name) throws Exception {
        while (type != null) {
            try { Field f = type.getDeclaredField(name); f.setAccessible(true); return f; }
            catch (NoSuchFieldException error) { type = type.getSuperclass(); }
        }
        throw new NoSuchFieldException(name);
    }

    /** Invoke a private production method. Params: object, name, parameter types/values. Returns: result. */
    private static Object invoke(Object obj, String name, Class[] types, Object[] values) throws Exception {
        Method method = obj.getClass().getDeclaredMethod(name, types); method.setAccessible(true);
        return method.invoke(obj, values);
    }

    private static Object invokeStatic(String name, int row) throws Exception {
        Method method = CarPlaySettingsUi.class.getDeclaredMethod(name, int.class);
        method.setAccessible(true);
        return method.invoke(null, row);
    }

    /** Load real OEM arrays without starting vehicle services. Params: none. Returns: extended machine. */
    private static CarPlaySettingsSmm machine() throws Exception {
        Unsafe unsafe = (Unsafe)field(Unsafe.class, "theUnsafe").get(null);
        CarPlaySettingsSmm smm = (CarPlaySettingsSmm)unsafe.allocateInstance(CarPlaySettingsSmm.class);
        field(AbstractSMM.class, "moduleID").setInt(smm, 11);
        String[] types = {"SettingsSMMInitStates", "SettingsSMMInitTransitions"};
        String[][] methods = {{"initStateFlagList", "initStateSuperstateList", "initStateDHSList",
            "initStateTrigger", "initStateMediatorList", "initStateSyncTriggerList",
            "initStateSyncExitTriggerList", "initStateSyncTargetList"},
            {"initTransFlagList", "initTransTrgtFlagList", "initTransitionTargetStateList"}};
        for (int i = 0; i < types.length; i++) {
            Class type = Class.forName("de.audi.tghu.settings.sm." + types[i]);
            Constructor ctor = type.getDeclaredConstructor(AbstractSMM.class, LogChannel.class);
            ctor.setAccessible(true);
            Object initializer = ctor.newInstance(smm, null);
            for (String name : methods[i]) invoke(initializer, name, new Class[0], new Object[0]);
        }
        return smm;
    }

    /** Verify entry/back targets and unchanged OEM navigation. Params: none. Returns: none. */
    private static void navigation() throws Exception {
        CarPlaySettingsSmm smm = machine();
        int[][] oldTriggers = (int[][])field(AbstractSMM.class, "stateTriggerEventList").get(smm);
        int[] originalRoot = oldTriggers[128].clone();
        int[] flags = ((int[])field(AbstractSMM.class, "stateFlagList").get(smm)).clone();
        smm.installNavigation();
        int[] newFlags = (int[])field(AbstractSMM.class, "stateFlagList").get(smm);
        for (int i = 0; i < flags.length; i++) check(flags[i] == newFlags[i], "OEM state changed");
        State root = smm.getState(1100128);
        check(root.getOutgoingTransition(CarPlaySettingsSmm.OPEN) == 1100363, "missing settings entry");
        State page = smm.getState(1100182);
        check(page.getScreenID() == CarPlaySettingsSmm.SCREEN, "wrong custom screen");
        check(page.getSuperstateID() == 1100128 && page.getOutgoingTransition(2) == 1100364, "broken return chain");
        Transition enter = smm.getTransition(1100363), back = smm.getTransition(1100364);
        check(enter.getTargetState(0) == 1100182 && back.getTargetState(0) == 1100142, "wrong transition target");
        for (int group = 0; group < CarPlaySettingsSmm.GROUP_COUNT; group++) {
            int screenId = CarPlaySettingsSmm.FIRST_GROUP + group;
            int stateId = 1100183 + group;
            State sub = smm.getState(stateId);
            check(sub.getScreenID() == screenId && sub.getSuperstateID() == 1100128, "incorrect group state");
            check(smm.getTransition(page.getOutgoingTransition(screenId)).getTargetState(0) == stateId,
                "group entry missing");
            int[] returns = {SMEventSystem.HK_RETURN, SMEventSystem.JS_FASTBACK, 2};
            for (int event : returns) {
                int groupBack = sub.getOutgoingTransition(event);
                check(groupBack >= 0 && smm.getTransition(groupBack).getTargetState(0) == 1100182,
                    "group return event " + event + " does not go to CarPlay Settings");
                int pageBack = page.getOutgoingTransition(event);
                check(pageBack >= 0 && smm.getTransition(pageBack).getTargetState(0) == 1100142,
                    "CarPlay Settings return event " + event + " does not go to OEM Settings");
            }
        }
        int navigationState = 1100183 + CarPlaySettingsSmm.NAVIGATION_GROUP;
        State navigation = smm.getState(navigationState);
        int positionState = smm.getTransition(navigation.getOutgoingTransition(CarPlaySettingsSmm.RGI_POSITION)).getTargetState(0);
        State position = smm.getState(positionState);
        check(position.getScreenID() == CarPlaySettingsSmm.RGI_POSITION, "missing custom RGI position page");
        for (int event : new int[]{SMEventSystem.HK_RETURN, SMEventSystem.JS_FASTBACK, 2})
            check(smm.getTransition(position.getOutgoingTransition(event)).getTargetState(0) == navigationState,
                "RGI positioning must return to navigation settings");
        int[] now = ((int[][])field(AbstractSMM.class, "stateTriggerEventList").get(smm))[128];
        for (int i = 0; i < originalRoot.length; i++) check(now[i] == originalRoot[i], "OEM event changed");
        CarPlaySettingsSmm wrong = machine();
        field(AbstractSMM.class, "stateFlagList").set(wrong, new int[183]);
        try { wrong.installNavigation(); throw new AssertionError("unsupported graph accepted"); }
        catch (IllegalStateException expected) { }
        System.out.println("MENU_NAVIGATION=PASS OEM P1002 entry/group/back graph, existing states preserved, incompatible graph rejected");
    }

    /** Exercise native widgets with fonts/rendering replaced. Params: whether cursor menu is expected. Returns: none. */
    private static void widgets(boolean cursor) throws Exception {
        final LogChannel log = new LogChannel() {
            /** Discard host log text. Params: native logging arguments. Returns: none. */
            public void log(int a, String b, Object c, Object d, Object e, Object f, long g, long h, long i, int j, Throwable k) { }
            /** Discard host log IDs. Params: native logging arguments. Returns: none. */
            public void log(int a, int b, Object c, Object d, Object e, Object f, long g, long h, long i, int j, Throwable k) { }
        };
        AbstractModelBank.initLogging((LogChannelFactory)Proxy.newProxyInstance(CarPlaySettingsTest.class.getClassLoader(),
            new Class[]{LogChannelFactory.class}, (o, m, a) -> log));
        IWrappedFont[][] fonts = new IWrappedFont[7][];
        for (int i = 0; i < fonts.length; i++) fonts[i] = new IWrappedFont[0];
        field(Class.forName("de.audi.tghu.settings.hmi.evohigh.FontFactory"), "fontArrays").set(null, fonts);
        CarPlaySettingsUi.Bank bank = new CarPlaySettingsUi.Bank();
        check(bank.getAllModelIds().length == 136 + (cursor ? 28 : 27), "unexpected OEM or custom model count");
        for (int i = 900; i < 928; i++) invoke(bank, "createModel", new Class[]{int.class}, new Object[]{i});
        ChoiceModel fps = (ChoiceModel)bank.getModel(0, 1100906);
        check(fps != null && fps.getValue() == 3, "fps default mismatch");
        if (cursor) {
            ChoiceModel mode = (ChoiceModel)bank.getModel(0, 1100910);
            check(mode != null && mode.getValue() == 1, "touchpad model defaults to DPAD");
        }
        ChoiceModel console = (ChoiceModel)bank.getModel(0, 1100911);
        check(console != null && console.getValue() == 0, "console keys default to off");
        check(((ChoiceModel)bank.getModel(0, 1100912)).getValue() == 1, "cluster maps must default on");
        check(((ChoiceModel)bank.getModel(0, 1100913)).getValue() == 1, "preview must keep prior default");
        check(((ChoiceModel)bank.getModel(0, 1100916)).getValue() == 0, "Bluetooth handoff must default off");
        Method save = CarPlaySettingsUi.class.getDeclaredMethod("save", int.class, int.class, int.class);
        save.setAccessible(true);
        for (int row = CarPlayMenuConfig.KEYS.length + 1; row <= CarPlayMenuConfig.KEYS.length + 3; row++)
            save.invoke(null, row, 0, 0);
        check(!field(CarPlaySettingsUi.class, "saving").getBoolean(null), "cancelling a system request did work");
        IFrameworkAccess fw = (IFrameworkAccess)Proxy.newProxyInstance(CarPlaySettingsTest.class.getClassLoader(),
            new Class[]{IFrameworkAccess.class}, (o, m, a) -> {
                if (m.getName().equals("getLogChannel")) return log;
                if (m.getName().equals("getLanguageMgr")) return Proxy.newProxyInstance(CarPlaySettingsTest.class.getClassLoader(),
                    new Class[]{ILanguageManager.class}, (x, n, v) -> new Language(-1, "en_US", "en", "English", 0, java.util.Locale.US));
                if (m.getReturnType() == int.class) return 0;
                if (m.getReturnType() == boolean.class) return false;
                return null;
            });
        CarPlaySettingsUi.Factory factory = new CarPlaySettingsUi.Factory(fw);
        de.esolutions.hmi.widgets.audi.base.AbstractWidget.setFrameworkAccess(fw);
        int[][] modelIds = {{1100909}, cursor ? new int[]{1100905, 1100910, 1100911} : new int[]{1100905, 1100911},
            {1100900, 1100901, 1100902, 1100903, 1100904, 1100912, 1100913}, {1100906, 1100907, 1100908}, {1100917, 1100918, 1100919}, {1100914, 1100915, 1100916},
            {1100920, 1100921, 1100922, 1100923, 1100924, 1100925, 1100926, 1100927}};
        String[] titles = {"CarPlay 设置", "按键与触摸板", "导航与转向提示", "第二屏显示", "系统操作", "无线设置", "自定义 RGI 卡片位置"};
        java.util.Set<String> hints = new java.util.HashSet<String>();
        for (int page = 0; page < titles.length; page++) {
            ScreenWidgetEVO screen = new ScreenWidgetEVO(1100004);
            ContainerController main = new ContainerController();
            MenuController menu = new MenuController(); main.add(menu); screen.add(main, 1);
            menu.add(new ListController());
            ContainerController title = new ContainerController(); TitleBarWidget bar = new TitleBarWidget();
            LabelController label = new LabelController(); bar.addTitle(label); title.add(bar); screen.add(title, 2);
            screen.setViews(new int[]{138}, new HMIView[][]{new HMIView[0]});
            int id = CarPlaySettingsSmm.SCREEN + page;
            invoke(factory, "buildPage", new Class[]{de.esolutions.hmi.widgets.audi.base.AbstractScreenWidget.class, int.class, int.class},
                new Object[]{screen, 0, id});
            int submenus = page == 0 ? CarPlaySettingsSmm.GROUP_COUNT : 0;
            check(screen.getID() == id && menu.getChildrenSize() == submenus + modelIds[page].length + (page == 2 ? 2 : 0), "wrong Settings rows");
            check(titles[page].equals(factory.getText(label.getTextIds()[0])), "incorrect page title");
            for (int i = 0; i < submenus; i++) {
                MenuItemController sub = (MenuItemController)menu.getChild(i);
                check(sub.getEvent() == CarPlaySettingsSmm.FIRST_GROUP + i, "wrong submenu event");
                check(titles[i + 1].equals(factory.getText(sub.getLabelId())), "wrong submenu title");
            }
            if (page == 2) {
                MenuItemController position = (MenuItemController)menu.getChild(menu.getChildrenSize() - 2);
                check(position.getEvent() == CarPlaySettingsSmm.RGI_POSITION
                    && titles[6].equals(factory.getText(position.getLabelId()))
                    && position.getInfolineTextDisabled().contains("自定义 RGI 卡包"), "custom card position entry missing");
                MenuItemController cards = (MenuItemController)menu.getChild(menu.getChildrenSize() - 1);
                check("导航时自动隐藏地图卡片".equals(factory.getText(cards.getLabelId()))
                    && cards.getInfolineTextDisabled().contains("接收器"), "missing map card availability hint");
            }
            for (int i = 0; i < modelIds[page].length; i++) {
                MenuItemController item = (MenuItemController)menu.getChild(i + submenus);
                int modelId = modelIds[page][i];
                HMIView[] matching = screen.findViews(modelId);
                check(matching != null && matching.length == 1 && matching[0] == item, "missing model binding " + modelId);
                for (int textId : item.getTextIds())
                    check(textId / 100000 == 11 && factory.getText(textId) != null, "missing Settings choice label");
                String hint = factory.getText(item.getInfolineTextIdEnabled());
                check(hint != null && (page == 6 || hints.add(hint)), "missing or duplicated hint for " + modelId);
                if (page == 6) {
                    String[] layoutLabels = {"经典大地图", "经典小地图", "运动大地图", "运动小地图"};
                    check((layoutLabels[i / 2] + (i % 2 == 0 ? " X" : " Y")).equals(factory.getText(item.getLabelId())),
                        "wrong layout or axis label at " + modelId);
                    int[] choices = item.getTextIds();
                    check(choices.length == 41 && "-100 px".equals(factory.getText(choices[0]))
                        && "0（默认位置）".equals(factory.getText(choices[20])) && "100 px".equals(factory.getText(choices[40])),
                        "invalid RGI offset range or labels");
                    check(hint.contains("立即生效"), "wrong RGI offset timing");
                } else if (modelId == 1100910) {
                    int[] choices = item.getTextIds();
                    check(choices.length == 3 && "关闭".equals(factory.getText(choices[0]))
                        && "滑动".equals(factory.getText(choices[1])) && "圆点".equals(factory.getText(choices[2])),
                        "touchpad choices must match the actual modes");
                    check(hint.contains("重连 CarPlay"), "touchpad timing is wrong");
                } else if (modelId == 1100911) {
                    check("实体按键直达 CarPlay".equals(factory.getText(item.getLabelId())), "wrong shortcut label");
                    check(hint.contains("立即生效"), "missing immediate shortcut timing");
                } else if (modelId == 1100912) {
                    check("仪表地图总开关".equals(factory.getText(item.getLabelId()))
                        && hint.contains("重启 MMI") && hint.contains("RGI"), "incorrect map toggle or timing");
                } else if (modelId == 1100913) {
                    int[] choices = item.getTextIds();
                    check(choices.length == 2 && "始终显示下一转向".equals(factory.getText(choices[0]))
                        && "距离远时显示沿道路方向".equals(factory.getText(choices[1])), "wrong preview modes");
                    check(hint.contains("下次收到导航更新"), "wrong preview timing");
                } else if (modelId >= 1100914) {
                    String[] labels = {"开启无线 CarPlay", "开启 USB CarPlay", "连接后关闭蓝牙", "绿菜单触发", "红菜单触发", "重启车机"};
                    check(labels[modelId - 1100914].equals(factory.getText(item.getLabelId())), "wrong connection or system label");
                    if (modelId == 1100916)
                        check(hint.contains("Wi-Fi 双向通信"), "Bluetooth requires the safe handoff timing");
                    if (modelId >= 1100917)
                        check("取消".equals(factory.getText(item.getTextIds()[0])), "system action needs confirmation");
                } else if (modelId == 1100909) {
                    check(hint.contains("实体按键和卡片位置立即生效") && hint.contains("重启 MMI")
                        && (hint.contains("触摸板重连") == cursor), "missing reset timing");
                } else check(hint.contains("重启 MMI"), "boot-resolved option has wrong timing");
            }
        }
        String touchpadSaved = (String)invokeStatic("savedHint", CarPlayMenuConfig.TOUCHPAD_ROW);
        String consoleSaved = (String)invokeStatic("savedHint", CarPlayMenuConfig.CONSOLE_KEYS_ROW);
        check(touchpadSaved.contains("重新连接 CarPlay") && consoleSaved.contains("立即生效"), "wrong save result timing");
        ScreenWidgetEVO root = new ScreenWidgetEVO(1100040);
        ContainerController rootArea = new ContainerController(); MenuController rootMenu = new MenuController();
        rootArea.add(rootMenu); root.add(rootArea, 1);
        MenuItemController connection = new MenuItemController(); connection.setEvent(1100050); rootMenu.add(connection);
        for (int i = 0; i < 2; i++) invoke(factory, "addEntry",
            new Class[]{de.esolutions.hmi.widgets.audi.base.AbstractScreenWidget.class, int.class}, new Object[]{root, 0});
        check(rootMenu.getChildrenSize() == 2 && rootMenu.getChild(0) == connection, "duplicate entry or removed stock item");
        check(((MenuItemController)rootMenu.getChild(1)).getEvent() == CarPlaySettingsSmm.OPEN, "entry wrong event");
        System.out.println("MENU_WIDGETS=PASS grouped OEM widgets, model/text bindings and per-setting timing");
    }

    /** Check parser precedence and custom values without coercion. Params: temp directory. Returns: none. */
    private static void parser(File dir) throws Exception {
        File config = new File(dir, "config.ini"), menu = new File(dir, "menu.ini");
        if (menu.exists() && !menu.delete()) throw new AssertionError("stale menu.ini could not be removed");
        try (FileOutputStream out = new FileOutputStream(config)) { out.write("[screen]\nfps=7\n[card]\nposition=right\n".getBytes("UTF-8")); }
        check(CarPlayMenuConfig.effective(6, dir).equals("7"), "custom fps lost");
        try (FileOutputStream out = new FileOutputStream(menu)) { out.write("screen.fps=25\n".getBytes("UTF-8")); }
        check(CarPlayMenuConfig.effective(6, dir).equals("25") && CarPlayMenuConfig.effective(1, dir).equals("right"), "per-key precedence");
        check(CarPlayMenuConfig.normalize(0, "YES").equals("true"), "boolean spelling");
        check(CarPlayMenuConfig.PAD_SWIPE.equals(CarPlayMenuConfig.touchpadMode(dir)), "missing touchpad setting defaults to DPAD");
        try (FileOutputStream out = new FileOutputStream(config, true)) {
            out.write("\n[touchpad]\nmode=dot\n".getBytes("UTF-8"));
        }
        check(CarPlayMenuConfig.PAD_DOT.equals(CarPlayMenuConfig.touchpadMode(dir)), "base config selects dot mode");
        try (FileOutputStream out = new FileOutputStream(menu, true)) {
            out.write("touchpad.touchpoint=false\n".getBytes("UTF-8"));
        }
        check(CarPlayMenuConfig.PAD_SWIPE.equals(CarPlayMenuConfig.touchpadMode(dir)), "v14 false still means swipe and overrides SD");
        try (FileOutputStream out = new FileOutputStream(menu, true)) {
            out.write("touchpad.mode=off\n".getBytes("UTF-8"));
        }
        check(CarPlayMenuConfig.PAD_OFF.equals(CarPlayMenuConfig.touchpadMode(dir)), "new mode takes precedence over the old menu key");
        check(!CarPlayMenuConfig.consoleKeysEnabled(dir), "missing console key setting must default off");
        try (FileOutputStream out = new FileOutputStream(config, true)) {
            out.write("\n[console_keys]\nenable=on\n".getBytes("UTF-8"));
        }
        check(CarPlayMenuConfig.consoleKeysEnabled(dir), "SD config enables console keys");
        try (FileOutputStream out = new FileOutputStream(menu, true)) {
            out.write("console_keys.enable=false\n".getBytes("UTF-8"));
        }
        check(!CarPlayMenuConfig.consoleKeysEnabled(dir), "in-car console key setting overrides SD");
        check(CarPlayMenuConfig.clusterMapsEnabled(dir), "missing map selection must default on");
        check(CarPlayMenuConfig.PREVIEW_FOLLOW_ROAD.equals(CarPlayMenuConfig.maneuverPreview(dir)), "missing preview selection must preserve behavior");
        try (FileOutputStream out = new FileOutputStream(config, true)) {
            out.write("\n[screen]\ncluster_maps=off\n[rgi]\nmaneuver_preview=NEXT\n".getBytes("UTF-8"));
        }
        check(!CarPlayMenuConfig.clusterMapsEnabled(dir), "SD can switch off CarPlay cluster maps");
        check(CarPlayMenuConfig.PREVIEW_NEXT.equals(CarPlayMenuConfig.maneuverPreview(dir)), "SD can select next turn");
        try (FileOutputStream out = new FileOutputStream(menu, true)) {
            out.write("screen.cluster_maps=true\nrgi.maneuver_preview=follow_road\n".getBytes("UTF-8"));
        }
        check(CarPlayMenuConfig.clusterMapsEnabled(dir), "in-car map setting overrides SD");
        check(CarPlayMenuConfig.PREVIEW_FOLLOW_ROAD.equals(CarPlayMenuConfig.maneuverPreview(dir)), "in-car preview overrides SD");
        System.out.println("MENU_CONFIG=PASS override precedence and untouched custom values");
    }

    public static final class DisplayGraph {
        private final DisplayContext[] dc = new DisplayContext[82];
        DisplayGraph(int... stock) {
            dc[74] = new DisplayContext(74, stock);
            dc[80] = new DisplayContext(80, new int[]{98, 101, 102, 3});
        }
    }

    private static void displays() throws Exception {
        Method configure = ClusterStateController.class.getDeclaredMethod("configureRgiRefreshContext", Object.class, boolean.class);
        configure.setAccessible(true);
        for (boolean enabled : new boolean[]{true, false}) {
            DisplayGraph graph = new DisplayGraph(20, 102, 101, 33);
            configure.invoke(null, graph, enabled);
            int[] expected80 = enabled ? new int[]{98, 101, 102, 3} : new int[]{98, 20, 102, 101, 33};
            int[] expected81 = enabled ? new int[]{101, 102, 3} : new int[]{20, 102, 101, 33};
            check(java.util.Arrays.equals(expected80, graph.dc[80].displayableList), "incorrect map/RGI composition");
            check(java.util.Arrays.equals(expected81, graph.dc[81].displayableList), "incorrect refresh composition");
            check(java.util.Arrays.equals(new int[]{20, 102, 101, 33}, graph.dc[74].displayableList), "stock context changed");
        }
        DisplayGraph badStock = new DisplayGraph(22);
        configure.invoke(null, badStock, false);
        check(java.util.Arrays.equals(new int[]{98, 101, 102, 3}, badStock.dc[80].displayableList), "unsupported graph must keep stock trial composition");
        Method demand = ClusterStateController.class.getDeclaredMethod("wantsComposite", boolean.class, boolean.class, boolean.class);
        demand.setAccessible(true);
        check(Boolean.TRUE.equals(demand.invoke(null, true, true, false)), "enabled maps must acquire context");
        check(Boolean.FALSE.equals(demand.invoke(null, false, true, false)), "disabled map must not acquire context");
        check(Boolean.TRUE.equals(demand.invoke(null, false, false, true)), "RGI must own context with map off");

        Method preview = ManeuverDistancePolicy.class.getDeclaredMethod("showPreview", boolean.class, int.class, int.class,
            boolean.class, boolean.class, boolean.class);
        preview.setAccessible(true);
        for (int threshold : new int[]{350, 1000, 1500, 5000}) {
            check(Boolean.TRUE.equals(preview.invoke(null, true, threshold + 1, threshold, false, false, false)), "next turn must show at long distance");
            check(Boolean.FALSE.equals(preview.invoke(null, false, threshold + 1, threshold, false, false, true)), "follow road must show after threshold exit");
            check(Boolean.TRUE.equals(preview.invoke(null, false, threshold, threshold, false, false, false)), "real turn must show at threshold");
            check(Boolean.TRUE.equals(preview.invoke(null, true, -1, threshold, false, false, false)), "next turn must show when distance is missing");
            check(Boolean.FALSE.equals(preview.invoke(null, false, -1, threshold, false, false, false)), "missing distance must preserve follow road");
            check(Boolean.TRUE.equals(preview.invoke(null, false, -1, threshold, false, false, true)), "missing distance must preserve real turn");
            check(Boolean.TRUE.equals(preview.invoke(null, false, threshold + 1, threshold, true, false, false)), "arrival must remain visible");
        }
        previewOutputs();
        System.out.println("DISPLAY_POLICIES=PASS P1002 context shapes, isolated map and RGI demand, near/far/unknown/arrival preview");
    }

    private static void previewOutputs() throws Exception {
        final int[] descriptor = {-1};
        CombiBAPServiceNavi service = (CombiBAPServiceNavi)Proxy.newProxyInstance(
            CarPlaySettingsTest.class.getClassLoader(), new Class[]{CombiBAPServiceNavi.class}, (o, m, a) -> {
                if (m.getName().equals("updateManeuverDescriptor")) {
                    descriptor[0] = ((CombiBAPNaviManeuverDescriptor[])a[0])[0].mainElement;
                }
                return null;
            });
        BAPBridge bridge = new BAPBridge();
        check(bridge.init(service), "navigation fixture failed to initialize");
        RouteGuidance.State step = new RouteGuidance.State();
        step.routeState = 1;
        step.routeGeneration = 1;
        step.maneuverCount = 1;
        step.maneuverOrder = new int[]{0};
        step.mType[0] = ManeuverMapper.MT_LEFT_TURN;
        step.mDistance[0] = 16000;
        step.distManeuverM = 13000;
        step.dirtyMask = RouteGuidance.State.DIRTY_MANEUVER_LIST;
        Field mode = field(CarPlayMenuConfig.class, "maneuverPreview");
        Field renderer = field(BAPBridge.class, "rendererRealManeuver");
        Field approach = field(BAPBridge.class, "inApproachZone");
        mode.set(null, CarPlayMenuConfig.PREVIEW_FOLLOW_ROAD);
        bridge.update(step);
        check(descriptor[0] == ManeuverMapper.FOLLOW_STREET && !renderer.getBoolean(bridge), "follow road must reach BAP and GPU policy");
        mode.set(null, CarPlayMenuConfig.PREVIEW_NEXT);
        step.dirtyMask = RouteGuidance.State.DIRTY_DIST_MAN;
        bridge.update(step);
        check(descriptor[0] != ManeuverMapper.FOLLOW_STREET && descriptor[0] > 0 && renderer.getBoolean(bridge), "changing preview must send the real turn without a new maneuver");
        check(!approach.getBoolean(bridge), "preview alone must not enter the approach zone");
        mode.set(null, CarPlayMenuConfig.PREVIEW_FOLLOW_ROAD);
        step.distManeuverM = -1;
        bridge.update(step);
        check(descriptor[0] == ManeuverMapper.FOLLOW_STREET && !renderer.getBoolean(bridge), "returning to follow road with missing distance must clear stale real turn");
    }

    private static void rgiPlacement(File directory) throws Exception {
        File config = new File(directory, "config.ini"), menu = new File(directory, "menu.ini");
        try (FileOutputStream file = new FileOutputStream(config)) {
            file.write("[rgi.layout.classic_big]\ndx=10\ndy=15\n[rgi.layout.sport_small]\ndy=17\n".getBytes("US-ASCII"));
        }
        try (FileOutputStream file = new FileOutputStream(menu)) {
            file.write(("rgi.layout.classic_big.dx=20\nrgi.layout.classic_small.dy=-25\n"
                + "rgi.layout.sport_big.dx=100\nrgi.layout.sport_small.dx=-100\n").getBytes("US-ASCII"));
        }
        int[] offsets = RgiLayoutSettings.read(directory);
        check(java.util.Arrays.equals(offsets, new int[]{20, 15, 0, -25, 100, 0, -100, 0}), "incorrect RGI coordinate precedence or validation");
        Field snapshot = field(RgiLayoutSettings.class, "offsets");
        snapshot.set(null, offsets);
        int[] placement = new int[8], hidden = {0};
        IDisplayManagerKombiControl dm = (IDisplayManagerKombiControl)Proxy.newProxyInstance(
            CarPlaySettingsTest.class.getClassLoader(), new Class[]{IDisplayManagerKombiControl.class}, (o, m, a) -> {
                if (m.getName().equals("setCropping") && (Integer)a[0] == 98)
                    for (int i = 0; i < placement.length; i++) placement[i] = (Integer)a[i + 2];
                if (m.getName().equals("setOpacity") && (Integer)a[0] == 98 && (Integer)a[2] == 0) hidden[0]++;
                return null;
            });
        Field small = field(ClusterStateController.class, "smallScreenViewArea");
        Field sport = field(ClusterStateController.class, "sportLayout");
        Field session = field(ClusterStateController.class, "carPlaySessionActive");
        Field presentation = field(ClusterStateController.class, "rgiPresentationActive");
        Field crop = field(ClusterLayerController.class, "lastCrop");
        Field opacity = field(ClusterLayerController.class, "maneuverOpacity");
        Field fading = field(ClusterLayerController.class, "fading");
        int[] flags = {1, 1, 1, 1}, x = {300, 400, 500, 600}, y = {40, 60, 80, 100};
        synchronized (field(ClusterLayerController.class, "APPLY_LOCK").get(null)) {
            ClusterLayerController.bind(dm, 0);
            ClusterLayerController.setKdkIndependent(true);
            ClusterLayerController.setRendererPackStatus(2);
            session.setBoolean(null, true);
            presentation.setBoolean(null, true);
            for (boolean glass : new boolean[]{true, false}) {
                if (glass) ClusterLayerController.setGlassLayout(304, 188, flags, x, y);
                else ClusterLayerController.setGlassLayout(0, 0, null, null, null);
                for (int i = 0; i < 4; i++) {
                    small.setBoolean(null, i % 2 == 1);
                    sport.setBoolean(null, i >= 2);
                    snapshot.set(null, new int[8]);
                    crop.set(null, null);
                    ClusterLayerController.reapply();
                    int[] before = placement.clone();
                    check(!glass || (before[4] == x[i] && before[5] == y[i]), "manifest position mismatch");
                    // Finish the initial fade before simulating a menu save on a visible card.
                    fading.setBoolean(null, false);
                    opacity.setInt(null, 100);
                    hidden[0] = 0;
                    snapshot.set(null, offsets);
                    ClusterLayerController.reapply();
                    before[4] += offsets[2 * i];
                    before[5] += offsets[2 * i + 1];
                    check(java.util.Arrays.equals(placement, before), "RGI layout must move only its own destination X and Y");
                    check(hidden[0] == 0 && opacity.getInt(null) == 100,
                        "live offset must preserve the visible card's opacity");
                }
            }
            ClusterLayerController.setRendererPackStatus(1);
            int[] builtIn = placement.clone();
            snapshot.set(null, new int[8]);
            ClusterLayerController.reapply();
            check(java.util.Arrays.equals(placement, builtIn), "built-in arrow must ignore custom offsets");
            snapshot.set(null, null);
            small.setBoolean(null, false);
            sport.setBoolean(null, false);
            session.setBoolean(null, false);
            presentation.setBoolean(null, false);
            ClusterLayerController.setKdkIndependent(false);
            ClusterLayerController.setRendererPackStatus(0);
            ClusterLayerController.reapply();
        }
        System.out.println("RGI_POSITION=PASS menu overrides, four layouts in both pack formats and no hide on live adjustment");
    }

    /** Run host checks. Params: fixture directory and expected cursor menu availability. Returns: none; failures throw. */
    public static void main(String[] args) throws Exception {
        navigation(); widgets(Boolean.parseBoolean(args[1])); parser(new File(args[0])); displays(); rgiPlacement(new File(args[0]));
        File fixture = new File(args[0], "wireless-policy");
        if (!fixture.isDirectory() && !fixture.mkdir()) throw new IllegalStateException("fixture directory");
        try (FileOutputStream file = new FileOutputStream(new File(fixture, "menu.ini"))) {
            file.write("connection.wireless=false\nconnection.usb=true\n".getBytes("US-ASCII"));
        }
        try (FileOutputStream file = new FileOutputStream(new File(fixture, "wireless_policy.conf"))) {
            file.write("auto=0\n".getBytes("US-ASCII"));
        }
        try (FileOutputStream file = new FileOutputStream(new File(fixture, "wifi_internet"))) {
            file.write("1\n".getBytes("US-ASCII"));
        }
        check("false".equals(CarPlayMenuConfig.effective(CarPlayMenuConfig.DISCONNECT_BT_ROW, fixture)),
            "Bluetooth handoff must default to retaining the pairing transport");
        check(ConnectionSettings.snapshot(fixture, fixture).equals("wireless_carplay=0\nusb_carplay=1\nauto_connect=0\nwifi_internet=1\n---\n"),
            "wireless policy payload differs from native daemon protocol");
    }
}
