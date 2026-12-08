package com.luka.carplay.settings;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.util.Hashtable;

/** Shared native-menu schema; menu.ini overrides individual SD config keys at boot. */
public final class CarPlayMenuConfig {
    public static final String ROOT = "/mnt/app/root/carplay-altscreen/";
    public static final int TOUCHPAD_ROW = 9;
    public static final int CONSOLE_KEYS_ROW = 10;
    public static final int CLUSTER_MAPS_ROW = 11, MANEUVER_PREVIEW_ROW = 12;
    public static final int WIRELESS_ROW = 13, USB_ROW = 14, DISCONNECT_BT_ROW = 15;
    public static final int RGI_LAYOUT_FIRST_ROW = 16;
    public static final String PREVIEW_NEXT = "next", PREVIEW_FOLLOW_ROAD = "follow_road";
    private static volatile String maneuverPreview;
    public static final String PAD_OFF = "off", PAD_SWIPE = "swipe", PAD_DOT = "dot";
    private static final String LEGACY_TOUCHPAD_KEY = "touchpad.touchpoint";
    public static final String[] KEYS = {"card.enable", "card.position", "rgi.enable",
        "rgi.opacity", "rgi.black_frame", "siri.short_press", "screen.fps",
        "screen.resolution", "screen.physical_size", "touchpad.mode", "console_keys.enable",
        "screen.cluster_maps", "rgi.maneuver_preview", "connection.wireless", "connection.usb", "connection.disconnect_bluetooth",
        "rgi.layout.classic_big.dx", "rgi.layout.classic_big.dy", "rgi.layout.classic_small.dx", "rgi.layout.classic_small.dy",
        "rgi.layout.sport_big.dx", "rgi.layout.sport_big.dy", "rgi.layout.sport_small.dx", "rgi.layout.sport_small.dy"};
    public static final String[][] VALUES = {{"false", "true"}, {"left", "right", "top"},
        {"false", "true"}, {"0.0", "0.2", "0.4", "0.6", "0.8", "1.0"}, {"0", "1"},
        {"false", "true"}, {"15", "20", "25", "30", "60"},
        {"720x228", "1152x364", "1280x404", "1440x455", "1920x607"},
        {"146x55", "200x75", "219x83", "292x110", "365x138"}, {PAD_OFF, PAD_SWIPE, PAD_DOT},
        {"false", "true"}, {"false", "true"}, {PREVIEW_NEXT, PREVIEW_FOLLOW_ROAD},
        {"false", "true"}, {"false", "true"}, {"false", "true"},
        RgiLayoutSettings.OFFSET_VALUES, RgiLayoutSettings.OFFSET_VALUES,
        RgiLayoutSettings.OFFSET_VALUES, RgiLayoutSettings.OFFSET_VALUES,
        RgiLayoutSettings.OFFSET_VALUES, RgiLayoutSettings.OFFSET_VALUES,
        RgiLayoutSettings.OFFSET_VALUES, RgiLayoutSettings.OFFSET_VALUES};
    private static final String[] DEFAULTS = {"true", "left", "false", "1.0", "1", "true",
        "30", "1440x455", "200x75", PAD_SWIPE, "false", "true", PREVIEW_FOLLOW_ROAD, "true", "true", "false",
        "0", "0", "0", "0", "0", "0", "0", "0"};

    /** Prevent construction. Params: none. Returns: none. */
    private CarPlayMenuConfig() { }

    /** Read a bounded INI or flat override file. Params: file, flat format flag. Returns: key/value map. */
    public static Hashtable read(File file, boolean flat) {
        Hashtable values = new Hashtable();
        BufferedReader reader = null;
        try {
            if (!file.isFile() || file.length() > 65536L) return values;
            reader = new BufferedReader(new FileReader(file));
            String section = "", line;
            int size = 0;
            while ((line = reader.readLine()) != null) {
                size += line.length();
                if (size > 65536 || line.indexOf(0) >= 0) return new Hashtable();
                int comment = line.indexOf(';'), hash = line.indexOf('#');
                if (hash >= 0 && (comment < 0 || hash < comment)) comment = hash;
                if (comment >= 0) line = line.substring(0, comment);
                line = line.trim();
                if (line.startsWith("[")) {
                    int end = line.indexOf(']');
                    if (end > 0) section = line.substring(1, end).trim().toLowerCase(java.util.Locale.ENGLISH);
                    continue;
                }
                int eq = line.indexOf('=');
                if (eq <= 0) continue;
                String key = line.substring(0, eq).trim().toLowerCase(java.util.Locale.ENGLISH);
                values.put(flat ? key : section + "." + key, line.substring(eq + 1).trim());
            }
        } catch (Exception error) { return new Hashtable(); }
        finally { if (reader != null) try { reader.close(); } catch (Exception ignored) { } }
        return values;
    }

    /** Read effective raw configuration, retaining values outside menu presets.
     * Params: row, runtime root directory. Returns: configured text or module default.
     */
    public static String effective(int row, File root) {
        Hashtable overrides = read(new File(root, "menu.ini"), true);
        Object value = overrides.get(KEYS[row]);
        if (row == DISCONNECT_BT_ROW) return "true".equals(value) ? "true" : "false";
        if (value == null) {
            Hashtable base = read(new File(root, "config.ini"), false);
            value = base.get(KEYS[row]);
            if (value == null) {
                String[] aliases = {"second_screen.card", "second_screen.card_position", "", "", "", "",
                    "second_screen.fps", "second_screen.resolution", "second_screen.physical_size", "", "", "", "", "", ""};
                if (row < aliases.length) value = base.get(aliases[row]);
            }
        }
        return value == null ? DEFAULTS[row] : (String)value;
    }

    /** Normalize boolean spelling for display. Params: row and raw value. Returns: comparable text. */
    public static String normalize(int row, String value) {
        value = value.toLowerCase(java.util.Locale.ENGLISH);
        if (row == 0 || row == 2 || row == 5 || row == CONSOLE_KEYS_ROW || row == CLUSTER_MAPS_ROW || row == WIRELESS_ROW || row == USB_ROW || row == DISCONNECT_BT_ROW) {
            if (value.equals("on") || value.equals("1") || value.equals("yes")) return "true";
            if (value.equals("off") || value.equals("0") || value.equals("no")) return "false";
        }
        return value;
    }

    public static boolean consoleKeysEnabled(File root) {
        return "true".equals(normalize(CONSOLE_KEYS_ROW, effective(CONSOLE_KEYS_ROW, root)));
    }

    public static boolean clusterMapsEnabled(File root) {
        String configured = normalize(CLUSTER_MAPS_ROW, effective(CLUSTER_MAPS_ROW, root));
        return !"false".equals(configured);
    }

    public static String maneuverPreview(File root) {
        String configured = normalize(MANEUVER_PREVIEW_ROW, effective(MANEUVER_PREVIEW_ROW, root));
        return PREVIEW_NEXT.equals(configured) ? PREVIEW_NEXT : PREVIEW_FOLLOW_ROAD;
    }

    public static synchronized void refreshManeuverPreview() {
        maneuverPreview = maneuverPreview(new File(ROOT));
    }

    public static boolean alwaysShowNextManeuver() {
        String value = maneuverPreview;
        if (value == null) {
            refreshManeuverPreview();
            value = maneuverPreview;
        }
        return PREVIEW_NEXT.equals(value);
    }

    /** Resolve the menu override before the SD config. Params: runtime root. Returns: the selected touchpad mode. */
    public static String touchpadMode(File root) {
        String mode = touchpadMode(read(new File(root, "menu.ini"), true));
        if (mode == null) mode = touchpadMode(read(new File(root, "config.ini"), false));
        return mode == null ? PAD_SWIPE : mode;
    }

    /** Read a mode or interpret the v14 boolean. Params: one settings file's values. Returns: mode or null when absent. */
    private static String touchpadMode(Hashtable values) {
        String mode = (String)values.get(KEYS[TOUCHPAD_ROW]);
        if (mode != null) {
            mode = mode.toLowerCase(java.util.Locale.ENGLISH);
            return PAD_OFF.equals(mode) || PAD_DOT.equals(mode) ? mode : PAD_SWIPE;
        }
        String legacy = (String)values.get(LEGACY_TOUCHPAD_KEY);
        if (legacy == null) return null;
        legacy = legacy.toLowerCase(java.util.Locale.ENGLISH);
        return "true".equals(legacy) || "on".equals(legacy) || "1".equals(legacy) || "yes".equals(legacy)
            ? PAD_DOT : PAD_SWIPE;
    }
}
