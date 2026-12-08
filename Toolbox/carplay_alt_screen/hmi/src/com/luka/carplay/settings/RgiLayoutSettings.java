package com.luka.carplay.settings;

import java.io.File;
import java.util.Hashtable;

/** User offsets from the custom card's default placement, in cluster pixels. */
public final class RgiLayoutSettings {
    static final int STEP = 5;
    static final int LIMIT = 100;
    static final String[] OFFSET_VALUES = new String[2 * LIMIT / STEP + 1];
    static {
        for (int i = 0; i < OFFSET_VALUES.length; i++)
            OFFSET_VALUES[i] = Integer.toString(i * STEP - LIMIT);
    }
    private static volatile int[] offsets;

    private RgiLayoutSettings() { }

    static boolean isRow(int row) {
        return row >= CarPlayMenuConfig.RGI_LAYOUT_FIRST_ROW && row < CarPlayMenuConfig.KEYS.length;
    }

    static int selected(int row) {
        return (offsets()[row - CarPlayMenuConfig.RGI_LAYOUT_FIRST_ROW] + LIMIT) / STEP;
    }

    /** One snapshot for both axes, even if a save completes during composition. */
    public static int[] offsets() {
        int[] snapshot = offsets;
        return snapshot == null ? refresh() : snapshot;
    }

    public static synchronized int[] refresh() {
        offsets = read(new File(CarPlayMenuConfig.ROOT));
        return offsets;
    }

    static int[] read(File root) {
        Hashtable overrides = CarPlayMenuConfig.read(new File(root, "menu.ini"), true);
        Hashtable base = CarPlayMenuConfig.read(new File(root, "config.ini"), false);
        int first = CarPlayMenuConfig.RGI_LAYOUT_FIRST_ROW;
        int[] result = new int[CarPlayMenuConfig.KEYS.length - first];
        for (int i = 0; i < result.length; i++) {
            String key = CarPlayMenuConfig.KEYS[first + i];
            String raw = (String)overrides.get(key);
            if (raw == null) raw = (String)base.get(key);
            if (raw == null) continue;
            try {
                int value = Integer.parseInt(raw);
                if (value >= -LIMIT && value <= LIMIT && value % STEP == 0) result[i] = value;
            } catch (NumberFormatException ignored) { }
        }
        return result;
    }
}
