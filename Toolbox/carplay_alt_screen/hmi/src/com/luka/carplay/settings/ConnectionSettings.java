package com.luka.carplay.settings;

import com.luka.carplay.connectivity.CarPlaySettingsServer;
import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;

/** Publishes connection policy to the installed wireless daemon's localhost client. */
final class ConnectionSettings {
    private static final File ROOT = new File(CarPlayMenuConfig.ROOT);
    private static final File PERSIST = new File("/mnt/persist/carplay");
    private static final File HOOKS = new File("/mnt/app/root/hooks");

    private ConnectionSettings() { }

    static boolean available() { return new File(HOOKS, "wireless-daemon").isFile(); }

    static boolean supportsBluetoothHandoff() {
        return available() && new File(HOOKS, "bluetooth-handoff-policy").isFile();
    }

    static void publish() {
        if (!available()) return;
        CarPlaySettingsServer server = CarPlaySettingsServer.getInstance();
        server.publish(snapshot(ROOT, PERSIST));
        server.start();
    }

    static String snapshot(File root, File persist) {
        Object auto = CarPlayMenuConfig.read(new File(persist, "wireless_policy.conf"), true).get("auto");
        return "wireless_carplay=" + flag(root, CarPlayMenuConfig.WIRELESS_ROW)
            + "\nusb_carplay=" + flag(root, CarPlayMenuConfig.USB_ROW)
            + "\nauto_connect=" + ("0".equals(auto) ? "0" : "1")
            + "\nwifi_internet=" + wifiInternet(persist)
            + "\n---\n";
    }

    private static String wifiInternet(File persist) {
        File cache = new File(persist, "wifi_internet");
        BufferedReader reader = null;
        try {
            if (cache.isFile() && cache.length() <= 128L) {
                reader = new BufferedReader(new FileReader(cache));
                String value = reader.readLine();
                if (value != null && ("1".equals(value.trim()) || "wifi_internet=1".equals(value.trim())))
                    return "1";
            }
        } catch (Exception ignored) { }
        finally { if (reader != null) try { reader.close(); } catch (Exception ignored) { } }
        return "0";
    }

    private static String flag(File root, int row) {
        return "false".equals(CarPlayMenuConfig.normalize(row, CarPlayMenuConfig.effective(row, root))) ? "0" : "1";
    }
}
