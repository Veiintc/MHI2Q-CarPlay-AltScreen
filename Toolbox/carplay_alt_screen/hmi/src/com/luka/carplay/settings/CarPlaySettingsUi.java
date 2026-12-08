/* Native widget construction follows LuKa's CarPlaySettingsUi pattern (GPL-3.0).
 * This implementation belongs to Settings/module 11 and uses this project's config schema. */
package com.luka.carplay.settings;

import com.luka.carplay.cluster.ClusterLayerController;
import com.luka.carplay.framework.Log;
import com.luka.carplay.framework.StateFile;
import com.luka.carplay.input.ConsoleKeyCarPlay;
import de.audi.atip.base.IFrameworkAccess;
import de.audi.atip.hmi.event.RunnableEvent;
import de.audi.atip.hmi.model.ChoiceModel;
import de.audi.atip.hmi.model.HMIModel;
import de.audi.atip.hmi.model.listener.DefaultChoiceListener;
import de.audi.atip.hmi.view.HMIView;
import de.audi.atip.hmi.view.Screen;
import de.audi.atip.model.SettingsModelBank;
import de.audi.tghu.settings.hmi.evohigh.SettingsScreenFactory;
import de.audi.tghu.settings.hmi.evohigh.FontFactory;
import de.esolutions.hmi.widgets.audi.base.AbstractScreenWidget;
import de.esolutions.hmi.widgets.audi.base.AbstractWidget;
import de.esolutions.hmi.widgets.audi.base.StringUtility;
import de.esolutions.hmi.widgets.audi.base.widgets.AbstractWidgetController;
import de.esolutions.hmi.widgets.audi.evo.high.widgets.CompositeRendererHigh;
import de.esolutions.hmi.widgets.audi.evo.widgets.LabelController;
import de.esolutions.hmi.widgets.audi.evo.widgets.TitleBarWidget;
import de.esolutions.hmi.widgets.audi.evo.widgets.menu.MenuController;
import de.esolutions.hmi.widgets.audi.evo.widgets.menu.MenuItemController;
import de.esolutions.hmi.widgets.audi.evo.widgets.menu.InfolineController;
import de.esolutions.hmi.widgets.audi.evo.widgets.menu.ListController;
import de.audi.atip.hmi.event.KeyEvent;
import java.io.File;
import java.util.Hashtable;

/** Native Settings -> CarPlay settings, independent of an active phone connection. */
public final class CarPlaySettingsUi {
    /* Keep private resources outside the stock CN P1002 constant ranges. */
    /* Model IDs must retain module 11 and compact indices starting at 900. */
    private static final int MODEL = 1100900, TEXT = 1199500, CUSTOM_TEXT = 1199600;
    private static final int TOUCHPAD = CarPlayMenuConfig.TOUCHPAD_ROW;
    private static final int CONSOLE_KEYS = CarPlayMenuConfig.CONSOLE_KEYS_ROW;
    private static final int CLUSTER_MAPS = CarPlayMenuConfig.CLUSTER_MAPS_ROW;
    private static final int MANEUVER_PREVIEW = CarPlayMenuConfig.MANEUVER_PREVIEW_ROW;
    private static final int WIRELESS = CarPlayMenuConfig.WIRELESS_ROW, USB = CarPlayMenuConfig.USB_ROW;
    private static final int DISCONNECT_BT = CarPlayMenuConfig.DISCONNECT_BT_ROW;
    private static final int RESET = CarPlayMenuConfig.KEYS.length, GREEN = RESET + 1, RED = RESET + 2,
        REBOOT = RESET + 3, ROWS = REBOOT + 1;
    private static final int MAP_CARDS_HINT = TEXT + 90, MAP_CARDS_LABEL = TEXT + 91;
    private static final int RGI_POSITION_TITLE = TEXT + 92, RGI_POSITION_HINT = TEXT + 93;
    private static final int RGI_OFFSET_TEXT = TEXT - 100;
    private static final String RGI_OFFSET_HINT = "保存后立即生效，0 恢复默认位置。X 正值向右，Y 正值向下。";
    private static final String RGI_POSITION_UNAVAILABLE = "需要启用自定义 RGI 卡包。";
    private static final boolean TOUCHPAD_AVAILABLE = touchpadAvailable();
    private static final ChoiceModel[] models = new ChoiceModel[ROWS];
    private static final Hashtable texts = new Hashtable();
    private static IFrameworkAccess framework;
    private static volatile boolean saving;
    private static final int GROUP_TITLE = TEXT + 40, ROW_HINT = TEXT + 50;
    private static volatile int statusRow = -1;
    private static volatile String status;
    private static final String[] GROUPS = {"按键与触摸板", "导航与转向提示", "第二屏显示", "系统操作", "无线设置"};
    private static final int[][] GROUP_ROWS = {{5, TOUCHPAD, CONSOLE_KEYS}, {0, 1, 2, 3, 4, CLUSTER_MAPS, MANEUVER_PREVIEW}, {6, 7, 8}, {GREEN, RED, REBOOT}, {WIRELESS, USB, DISCONNECT_BT}};
    private static final int[] RGI_POSITION_ROWS = new int[8];
    static {
        for (int i = 0; i < RGI_POSITION_ROWS.length; i++)
            RGI_POSITION_ROWS[i] = CarPlayMenuConfig.RGI_LAYOUT_FIRST_ROW + i;
    }
    private static final String[] HINTS = {
        "开关手机转向卡片，重启 MMI 后生效。",
        "更改手机转向卡片位置，重启 MMI 后生效。",
        "开关内置 RGI 转向箭头，重启 MMI 后生效。",
        "调整原版 RGI 黑底透明度，重启 MMI 后生效。",
        "控制原车转向黑框的显示，重启 MMI 后生效。",
        "短按方向盘语音键唤醒 Siri，重启 MMI 后生效。",
        "调整第二屏目标帧率，重启 MMI 后生效。",
        "调整第二屏分辨率，重启 MMI 后生效。",
        "调整第二屏物理尺寸，重启 MMI 后生效。",
        "保存后重连 CarPlay，应用本次触摸板模式。",
        "保存后立即生效。CarPlay 连接时可用。",
        "控制 CarPlay 仪表地图。重启 MMI 后生效，RGI 转向箭头单独控制。",
        "下次收到导航更新时生效。需要启用 RGI 转向提示。",
        "保存后用于下一次无线连接。需要已安装无线组件。",
        "保存后用于下一次 USB 接入。需要已安装无线组件。",
        "下次无线连接生效。开启后，只有 Wi-Fi 双向通信确认且收到手机请求才允许关闭蓝牙。",
        RGI_OFFSET_HINT, RGI_OFFSET_HINT, RGI_OFFSET_HINT, RGI_OFFSET_HINT,
        RGI_OFFSET_HINT, RGI_OFFSET_HINT, RGI_OFFSET_HINT, RGI_OFFSET_HINT,
        "", "确认后向车机发送原厂绿菜单按键事件。",
        "确认后向车机发送原厂红菜单按键事件。", "停车后确认，车机将重启。",
    };
    private static final String[] LABELS = {"手机转向卡片", "手机卡片位置", "RGI 转向箭头",
        "原版 RGI 黑底不透明度", "原车转向黑框", "短按语音键唤醒 Siri", "第二屏目标帧率",
        "第二屏分辨率", "第二屏物理尺寸", "触摸板模式", "实体按键直达 CarPlay",
        "仪表地图总开关", "远距离转向预览", "开启无线 CarPlay", "开启 USB CarPlay", "连接后关闭蓝牙",
        "经典大地图 X", "经典大地图 Y", "经典小地图 X", "经典小地图 Y",
        "运动大地图 X", "运动大地图 Y", "运动小地图 X", "运动小地图 Y",
        "恢复 SD 配置", "绿菜单触发", "红菜单触发", "重启车机"};
    private static final String[][] OPTIONS = {{"关闭", "开启"}, {"左侧", "右侧", "上方"},
        {"关闭", "开启"}, {"0%", "20%", "40%", "60%", "80%", "100%"}, {"隐藏", "显示"},
        {"关闭", "开启"}, {"15", "20", "25", "30", "60（不限制）"},
        {"720×228", "1152×364", "1280×404", "1440×455", "1920×607"},
        {"146×55", "200×75", "219×83", "292×110", "365×138"}, {"关闭", "滑动", "圆点"},
        {"关闭", "开启"}, {"关闭", "开启"}, {"始终显示下一转向", "距离远时显示沿道路方向"},
        {"关闭", "开启"}, {"关闭", "开启"}, {"关闭", "开启"},
        RgiLayoutSettings.OFFSET_VALUES, RgiLayoutSettings.OFFSET_VALUES,
        RgiLayoutSettings.OFFSET_VALUES, RgiLayoutSettings.OFFSET_VALUES,
        RgiLayoutSettings.OFFSET_VALUES, RgiLayoutSettings.OFFSET_VALUES,
        RgiLayoutSettings.OFFSET_VALUES, RgiLayoutSettings.OFFSET_VALUES,
        {"保留车内设置", "清除车内设置"},
        {"取消", "打开绿菜单"}, {"取消", "打开红菜单"}, {"取消", "确认重启"}};

    /** Prevent construction. Params: none. Returns: none. */
    private CarPlaySettingsUi() { }

    /** Check for a menu-aware cursor binding in this HMI. Params: none. Returns: whether to expose the setting. */
    private static boolean touchpadAvailable() {
        try {
            Class cursor = Class.forName("com.veintc.carplay.touchcursor.P1002CursorRuntime");
            Object available = cursor.getMethod("menuModeAvailable", new Class[0]).invoke(null, new Object[0]);
            return Boolean.TRUE.equals(available);
        } catch (Throwable error) { return false; }
    }

    /** Keep the reset row's existing resource slot. Params: row or slot. Returns: the corresponding slot or row. */
    private static int slotForRow(int row) {
        if (row < TOUCHPAD) return row;
        if (row == RESET) return TOUCHPAD;
        if (row >= GREEN) return row - RGI_POSITION_ROWS.length;
        return row + (RgiLayoutSettings.isRow(row) ? 4 : 1);
    }

    private static int rowForSlot(int slot) {
        if (slot < TOUCHPAD) return slot;
        if (slot == TOUCHPAD) return RESET;
        if (slot <= DISCONNECT_BT + 1) return slot - 1;
        if (slot < CarPlayMenuConfig.RGI_LAYOUT_FIRST_ROW + 4) return slot + RGI_POSITION_ROWS.length;
        return slot - 4;
    }

    /** Test whether the active custom pack owns builtin RGI controls. Params: none. Returns: ownership flag. */
    private static boolean packActive() { return StateFile.get("rgi", "mode", "off").startsWith("pack_"); }

    /** Return effective preset or extra custom choice. Params: row. Returns: choice index. */
    private static int selected(int row) {
        if (row >= RESET) return 0;
        if (RgiLayoutSettings.isRow(row)) return RgiLayoutSettings.selected(row);
        File root = new File(CarPlayMenuConfig.ROOT);
        if (row == CONSOLE_KEYS) return CarPlayMenuConfig.consoleKeysEnabled(root) ? 1 : 0;
        if (row == CLUSTER_MAPS) return CarPlayMenuConfig.clusterMapsEnabled(root) ? 1 : 0;
        if (row == MANEUVER_PREVIEW)
            return CarPlayMenuConfig.PREVIEW_NEXT.equals(CarPlayMenuConfig.maneuverPreview(root)) ? 0 : 1;
        String raw = row == TOUCHPAD ? CarPlayMenuConfig.touchpadMode(root)
            : CarPlayMenuConfig.normalize(row, CarPlayMenuConfig.effective(row, root));
        for (int i = 0; i < CarPlayMenuConfig.VALUES[row].length; i++)
            if (CarPlayMenuConfig.VALUES[row][i].equals(raw)) return i;
        return CarPlayMenuConfig.VALUES[row].length;
    }

    /** Persist one selection away from the HMI thread. Params: row and selected index. Returns: none. */
    private static synchronized void save(final int row, final int choice, int terminal) {
        if (row >= GREEN && choice != 1) return;
        if ((row == WIRELESS || row == USB) && !ConnectionSettings.available()) return;
        if (row == DISCONNECT_BT && !ConnectionSettings.supportsBluetoothHandoff()) return;
        if (row == GREEN || row == RED) {
            int key = row == GREEN ? KeyEvent.KEY_COMBO_GEM : KeyEvent.KEY_COMBO_REM;
            try {
                long now = framework.getMonotonicTime();
                framework.getHMIService().fireKeyEvent(KeyEvent.KEY_PRESSED, now, key, terminal);
                framework.getHMIService().fireKeyEvent(KeyEvent.KEY_RELEASED, now, key, terminal);
            } catch (Throwable e) { Log.w("CarPlaySettings", "engineering menu event failed: " + e); }
            finally { if (models[row] != null) models[row].setValue(0); }
            return;
        }
        if (saving || (row == TOUCHPAD && !TOUCHPAD_AVAILABLE)) return;
        if (row >= 2 && row <= 4 && packActive()) return;
        if (RgiLayoutSettings.isRow(row) && !packActive()) return;
        if (row == RESET && choice != 1) return;
        if (row < RESET && (choice < 0 || choice >= CarPlayMenuConfig.VALUES[row].length)) return;
        saving = true;
        status = row == REBOOT ? "正在请求重启" : "正在保存，请稍候";
        statusRow = row;
        Thread worker = new Thread(new Runnable() {
            /** Run a bounded-output helper and publish completion. Params: none. Returns: none. */
            public void run() {
                boolean ok = false;
                try {
                    String script = CarPlayMenuConfig.ROOT + "bin/mirror/altscreen_config.sh";
                    String[] args = row == REBOOT ? new String[]{"/bin/sh", script, "system-reboot"}
                        : row == RESET ? new String[]{"/bin/sh", script, "menu-reset"}
                        : new String[]{"/bin/sh", script, "menu-set", CarPlayMenuConfig.KEYS[row], CarPlayMenuConfig.VALUES[row][choice]};
                    Process process = Runtime.getRuntime().exec(args);
                    ok = process.waitFor() == 0;
                    process.getInputStream().close();
                    process.getErrorStream().close();
                    process.getOutputStream().close();
                    if (ok && (row == WIRELESS || row == USB || row == RESET)) ConnectionSettings.publish();
                    if (ok && (row == MANEUVER_PREVIEW || row == RESET)) CarPlayMenuConfig.refreshManeuverPreview();
                    if (ok && (RgiLayoutSettings.isRow(row) || row == RESET)) {
                        RgiLayoutSettings.refresh();
                        ClusterLayerController.reapply();
                    }
                } catch (Throwable error) { Log.w("CarPlaySettings", "save failed: " + error); }
                final boolean success = ok;
                try {
                    framework.getHMIService().getEventDispatcher().postEvent(new RunnableEvent(new Runnable() {
                        /** Refresh native models on the HMI queue. Params: none. Returns: none. */
                        public void run() {
                            saving = false;
                            if (success && (row == CONSOLE_KEYS || row == RESET)) ConsoleKeyCarPlay.refreshSetting();
                            status = row == REBOOT ? (success ? "重启请求已发送" : "当前车机未能执行重启")
                                : success ? savedHint(row) : "保存失败，原设置保留，请重试";
                            for (int i = 0; i < ROWS; i++) if (models[i] != null) models[i].setValue(selected(i));
                        }
                    }));
                } catch (Throwable error) { saving = false; status = "保存结果请重新进入页面核对"; }
            }
        }, "carplay-settings-save");
        worker.setDaemon(true);
        try { worker.start(); } catch (Throwable error) { saving = false; status = "保存线程启动失败"; }
    }

    private static String rowHint(int row) {
        String message = status;
        if (statusRow == row && message != null) return message;
        if (row == RESET) return resetHint();
        return HINTS[row];
    }

    private static String resetHint() {
        return TOUCHPAD_AVAILABLE
            ? "恢复 SD 配置。实体按键和卡片位置立即生效，触摸板重连生效，转向预览随导航更新，连接选项在下次连接生效，显示设置重启 MMI。"
            : "恢复 SD 配置。实体按键和卡片位置立即生效，转向预览随导航更新，连接选项在下次连接生效，显示设置重启 MMI。";
    }

    private static String savedHint(int row) {
        if (row == CONSOLE_KEYS) return "已保存，立即生效。CarPlay 连接时可用。";
        if (row == TOUCHPAD) return "已保存，重新连接 CarPlay 后生效。";
        if (row == RESET) return "已" + resetHint();
        return "已保存。" + HINTS[row];
    }

    /** Extends stock model IDs with private choice models. */
    public static final class Bank extends SettingsModelBank {
        /** Preserve OEM models and append custom IDs. Params: none. Returns: new bank. */
        public Bank() {
            HMIModel[] grown = new HMIModel[Math.max(900 + ROWS, models.length)];
            System.arraycopy(models, 0, grown, 0, models.length);
            models = grown;
            int[] ids = new int[modelIDs.length + ROWS - (TOUCHPAD_AVAILABLE ? 0 : 1)];
            System.arraycopy(modelIDs, 0, ids, 0, modelIDs.length);
            int next = modelIDs.length;
            for (int i = 0; i < ROWS; i++)
                if (rowForSlot(i) != TOUCHPAD || TOUCHPAD_AVAILABLE) ids[next++] = MODEL + i;
            modelIDs = ids;
        }

        /** Create custom choice listeners or delegate OEM IDs. Params: index. Returns: none. */
        protected synchronized void createModel(int index) {
            if (index < 900 || index >= 900 + ROWS) { super.createModel(index); return; }
            if (this.models[index] != null) return;
            final int row = rowForSlot(index - 900);
            if (row == TOUCHPAD && !TOUCHPAD_AVAILABLE) return;
            final ChoiceModel model = new ChoiceModel(MODEL + index - 900);
            model.setValue(selected(row));
            model.setChoiceListener(new DefaultChoiceListener() {
                /** Handle a validated selection. Params: model ID, value, unused, terminal. Returns: none. */
                public void itemSelected(int id, int value, int unused, int terminal) { save(row, value, terminal); }
            });
            this.models[index] = model;
            CarPlaySettingsUi.models[row] = model;
        }
    }

    /** Extends only the Settings root and one newly allocated Settings screen. */
    public static final class Factory extends SettingsScreenFactory {
        /** Bind framework access. Params: framework. Returns: new page factory. */
        public Factory(IFrameworkAccess fw) {
            super(fw);
            framework = fw;
            ConnectionSettings.publish();
        }

        /** Add our entry or create our page while retaining OEM pages. Params: screen ID, terminal. Returns: screen. */
        protected Screen createScreen(int id, int terminal) {
            if (id >= CarPlaySettingsSmm.SCREEN && id <= CarPlaySettingsSmm.RGI_POSITION) {
                AbstractScreenWidget screen = (AbstractScreenWidget)super.createScreen(1100041, terminal);
                buildPage(screen, terminal, id);
                return screen;
            }
            Screen screen = super.createScreen(id, terminal);
            if (id == 1100040 && CarPlaySettingsSmm.ready) {
                try { addEntry((AbstractScreenWidget)screen, terminal); }
                catch (Throwable error) { Log.w("CarPlaySettings", "entry failed: " + error); }
            }
            return screen;
        }

        /** Resolve our dynamic Chinese labels before OEM resources. Params: text ID. Returns: text. */
        public String getText(int id) {
            if (id == TEXT) return "CarPlay 设置";
            if (id == RGI_POSITION_TITLE) return "自定义 RGI 卡片位置";
            if (id == RGI_POSITION_HINT) return "分别调整四种仪表布局的 X / Y。当前布局下，卡片显示时可直接查看效果。";
            if (id == TEXT + 2) return "当前由自定义 RGI 卡包管理，内置设置不生效";
            if (id >= GROUP_TITLE && id < GROUP_TITLE + GROUPS.length) return GROUPS[id - GROUP_TITLE];
            if (id >= ROW_HINT && id < ROW_HINT + ROWS) return rowHint(id - ROW_HINT);
            String custom = (String)texts.get(new Integer(id));
            return custom == null ? super.getText(id) : custom;
        }

        /** Mark our text slots available. Params: text ID. Returns: native text status. */
        public int getTextStatus(int id) {
            if (id == TEXT || id == TEXT + 2 || id == RGI_POSITION_TITLE || id == RGI_POSITION_HINT
                    || (id >= GROUP_TITLE && id < GROUP_TITLE + GROUPS.length)
                    || (id >= ROW_HINT && id < ROW_HINT + ROWS) || texts.containsKey(new Integer(id))) return 8;
            return super.getTextStatus(id);
        }

        /** Find a native menu in the main area. Params: widget tree. Returns: menu or null. */
        private MenuController findMenu(AbstractWidgetController root) {
            if (root instanceof MenuController) return (MenuController)root;
            for (int i = 0; i < root.getChildrenSize(); i++) {
                AbstractWidget child = root.getChild(i);
                if (child instanceof AbstractWidgetController) {
                    MenuController menu = findMenu((AbstractWidgetController)child);
                    if (menu != null) return menu;
                }
            }
            return null;
        }

        /** Build a styled native row. Params: terminal, row number. Returns: new menu item. */
        private MenuItemController row(int terminal, int row) {
            MenuItemController item = new MenuItemController();
            CompositeRendererHigh renderer = new CompositeRendererHigh(item);
            item.setRenderer(renderer);
            renderer.setFonts(FontFactory.getFonts(3, terminal, getFramework()));
            item.setWidgetID(1);
            item.setInternalID(1109900 + row);
            item.setGlassplateInsetsTop(7); item.setGlassplateInsetsBottom(6);
            return item;
        }

        /** Append an independent entry once, preserving all OEM rows. Params: screen, terminal. Returns: none. */
        private void addEntry(AbstractScreenWidget screen, int terminal) {
            MenuController menu = findMenu((AbstractWidgetController)screen.getMainArea());
            if (menu == null) return;
            for (int i = 0; i < menu.getChildrenSize(); i++)
                if (menu.getChild(i) instanceof MenuItemController
                        && ((MenuItemController)menu.getChild(i)).getInternalID() == 1109899) return;
            menu.add(submenu(terminal, -1, TEXT, CarPlaySettingsSmm.OPEN));
        }

        private MenuItemController submenu(int terminal, int index, int label, int event) {
            MenuItemController item = row(terminal, index);
            item.setType(MenuItemController.TYPE_SUBMENU);
            item.setBitmaps(new int[]{39, 39, 39, 39});
            item.setLabelId(label);
            item.setEvent(event);
            return item;
        }

        /** Construct a settings screen from the OEM layout with only its own model bindings. */
        private void buildPage(AbstractScreenWidget screen, int terminal, int screenId) {
            MenuController menu = findMenu((AbstractWidgetController)screen.getMainArea());
            if (menu == null) throw new IllegalStateException("no native menu template");
            for (int i = menu.getChildrenSize() - 1; i >= 0; i--)
                if (menu.getChild(i) instanceof MenuItemController || menu.getChild(i) instanceof ListController)
                    menu.remove(menu.getChild(i));
            HMIView[] statusViews = screen.findViews(138);
            int group = screenId - CarPlaySettingsSmm.FIRST_GROUP;
            boolean rgiPosition = screenId == CarPlaySettingsSmm.RGI_POSITION;
            int[] rows = rgiPosition ? RGI_POSITION_ROWS : group < 0 ? new int[]{RESET} : GROUP_ROWS[group];
            if (group < 0)
                for (int i = 0; i < GROUPS.length; i++)
                    menu.add(submenu(terminal, 20 + i, GROUP_TITLE + i, CarPlaySettingsSmm.FIRST_GROUP + i));
            // Only the input page has a conditional row. Keep model IDs in OEM lookup order.
            int count = rows.length + 1 - (group == 0 && !TOUCHPAD_AVAILABLE ? 1 : 0);
            int[] ids = new int[count]; HMIView[][] views = new HMIView[count][];
            ids[0] = 138; views[0] = statusViews == null ? new HMIView[0] : statusViews;
            int view = 1;
            for (int i = 0; i < rows.length; i++) {
                int setting = rows[i];
                if (setting == TOUCHPAD && !TOUCHPAD_AVAILABLE) continue;
                MenuItemController item = settingRow(terminal, setting);
                ids[view] = MODEL + slotForRow(setting);
                views[view++] = new HMIView[]{item};
                menu.add(item);
            }
            if (group == CarPlaySettingsSmm.NAVIGATION_GROUP) {
                MenuItemController position = submenu(terminal, 25, RGI_POSITION_TITLE, CarPlaySettingsSmm.RGI_POSITION);
                position.setInfolineTextIdEnabled(RGI_POSITION_HINT);
                if (!packActive()) {
                    position.setEnabled(false);
                    position.setInfolineTextDisabled(RGI_POSITION_UNAVAILABLE);
                }
                menu.add(position);
                menu.add(unavailableMapCardsRow(terminal));
            }
            InfolineController infoline = menu.getInfoline();
            if (infoline != null && infoline.getInfolineRenderer() != null)
                infoline.getInfolineRenderer().setAutoWrap(StringUtility.WRAP_MODE_STANDARD);
            screen.setID(screenId);
            screen.setViews(ids, views);
            screen.setModelIDs(new int[0]); screen.setEventIDs(new int[0]);
            screen.setConditionWidgets(new int[0], new AbstractWidget[0][]);
            screen.setToplevelScreen(false);
            ((de.esolutions.hmi.widgets.audi.evo.ScreenWidgetEVO)screen).setOpenSelectionDrawerByHkReturn(false);
            updateTitle(screen, rgiPosition ? RGI_POSITION_TITLE : group < 0 ? TEXT : GROUP_TITLE + group);
        }

        private MenuItemController unavailableMapCardsRow(int terminal) {
            MenuItemController item = row(terminal, 24);
            String hint = "当前 P1002 接收器缺少随导航状态切换地图卡片的接口。";
            texts.put(new Integer(MAP_CARDS_LABEL), "导航时自动隐藏地图卡片");
            texts.put(new Integer(MAP_CARDS_HINT), hint);
            item.setType(MenuItemController.TYPE_ACTION);
            item.setLabelId(MAP_CARDS_LABEL);
            item.setInfolineTextIdEnabled(MAP_CARDS_HINT);
            item.setInfolineTextDisabled(hint);
            item.setEnabled(false);
            return item;
        }

        private MenuItemController settingRow(int terminal, int setting) {
            int slot = slotForRow(setting);
            MenuItemController item = row(terminal, slot);
            int label = TEXT + 10 + slot;
            texts.put(new Integer(label), LABELS[setting]);
            item.setLabelId(label);
            item.setType(MenuItemController.TYPE_COMBO_BOX);
            item.setModelID(MODEL + slot);
            item.setInfolineTextIdEnabled(ROW_HINT + setting);
            if (setting == DISCONNECT_BT && !ConnectionSettings.supportsBluetoothHandoff()) {
                item.setEnabled(false);
                item.setInfolineTextDisabled("需要安装支持 Wi-Fi 接管确认的接收器组件");
            }
            if ((setting == WIRELESS || setting == USB) && !ConnectionSettings.available()) {
                item.setEnabled(false);
                item.setInfolineTextDisabled("需要先安装无线组件");
            }
            if (setting >= 2 && setting <= 4 && packActive()) {
                item.setEnabled(false);
                item.setInfolineTextIdEnabled(TEXT + 2);
                item.setInfolineTextDisabled("当前由自定义 RGI 卡包管理");
            }
            boolean offset = RgiLayoutSettings.isRow(setting);
            if (offset && !packActive()) {
                item.setEnabled(false);
                item.setInfolineTextDisabled(RGI_POSITION_UNAVAILABLE);
            }
            int count = OPTIONS[setting].length + (setting == RESET || setting == TOUCHPAD || setting >= CONSOLE_KEYS ? 0 : 1);
            int[] choices = new int[count];
            for (int i = 0; i < count; i++) {
                choices[i] = (offset ? RGI_OFFSET_TEXT : CUSTOM_TEXT + slot * 20) + i;
                String text = i < OPTIONS[setting].length ? OPTIONS[setting][i]
                    : "自定义：" + CarPlayMenuConfig.effective(setting, new File(CarPlayMenuConfig.ROOT));
                texts.put(new Integer(choices[i]), offset ? (text.equals("0") ? "0（默认位置）" : text + " px") : text);
            }
            int[] bitmaps = new int[44];
            for (int i = 0; i < 42; i++) bitmaps[i] = 127;
            bitmaps[42] = 129; bitmaps[43] = 332;
            item.setBitmaps(bitmaps);
            item.setTextIds(choices);
            if (models[setting] != null) models[setting].setValue(selected(setting));
            return item;
        }

        /** Set the title through the OEM title area's label. Params: screen and title resource. Returns: none. */
        private void updateTitle(AbstractWidgetController root, int title) {
            if (root instanceof TitleBarWidget) {
                java.util.List titles = ((TitleBarWidget)root).getTitleWidgets();
                for (int i = 0; i < titles.size(); i++)
                    if (titles.get(i) instanceof LabelController)
                        ((LabelController)titles.get(i)).setTextIds(new int[]{title});
                return;
            }
            for (int i = 0; i < root.getChildrenSize(); i++) {
                AbstractWidget child = root.getChild(i);
                if (child instanceof AbstractWidgetController)
                    updateTitle((AbstractWidgetController)child, title);
            }
        }
    }
}
