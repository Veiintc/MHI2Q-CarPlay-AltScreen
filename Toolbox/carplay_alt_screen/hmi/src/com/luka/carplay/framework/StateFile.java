/* Reconstructed from V4.1 Fix2 with REA and Vineflower.
 * Reference JAR SHA256: 9dc0a25c395909abe77a5752fae3c950549151e8613b6bc893145f6e27ad091f
 * Reconstructed behavior, not the original author's source. */
package com.luka.carplay.framework;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.util.Hashtable;

/** Reads the config framework's complete, EOF-terminated module snapshots. */
public final class StateFile {
    public static final String DIR = "/mnt/app/root/carplay-altscreen/state/";
    private static final Hashtable CACHE = new Hashtable();

    /** Prevent construction. Parameters: none. Returns: no value. */
    private StateFile() { }

    /** Look up a key from a complete module snapshot.
     * @param module module filename without .conf
     * @param key case-sensitive state key
     * @param fallback value used for an absent/incomplete file or missing key
     * @return stored value, or fallback
     */
    public static String get(String module, String key, String fallback) {
        Hashtable values = load(module);
        Object value = values == null ? null : values.get(key);
        return value == null ? fallback : (String)value;
    }

    /** Test a module snapshot. @param module filename without .conf
     * @return true only when its complete snapshot can be read
     */
    public static boolean present(String module) { return load(module) != null; }

    /** Reuse a parsed snapshot until file metadata changes.
     * @param module filename without .conf
     * @return cached complete values, or null when missing/invalid
     */
    private static synchronized Hashtable load(String module) {
        File file = new File(DIR + module + ".conf");
        long modified = file.lastModified(), length = file.length();
        Entry entry = (Entry)CACHE.get(module);
        if (entry != null && entry.modified == modified && entry.length == length)
            return entry.values;
        if (entry == null) { entry = new Entry(); CACHE.put(module, entry); }
        entry.modified = modified;
        entry.length = length;
        entry.values = modified == 0L ? null : parse(file);
        return entry.values;
    }

    /** Parse at most 64 KiB; commit only when the final nonblank record is eof=1.
     * @param file state snapshot to read
     * @return parsed key/value table, or null for IO, size or completeness errors
     */
    private static Hashtable parse(File file) {
        BufferedReader reader = null;
        try {
            if (file.length() <= 0L || file.length() > 65536L) return null;
            reader = new BufferedReader(new FileReader(file));
            Hashtable values = new Hashtable();
            String line;
            boolean complete = false;
            int characters = 0;
            while ((line = reader.readLine()) != null) {
                characters += line.length() + 1;
                if (characters > 65536 || line.indexOf(0) >= 0) return null;
                line = line.trim();
                if (line.length() == 0) continue;
                complete = line.equals("eof=1");
                int separator = line.indexOf('=');
                if (separator > 0) {
                    String key = line.substring(0, separator).trim();
                    if (!key.equals("eof")) values.put(key, line.substring(separator + 1).trim());
                }
            }
            return complete ? values : null;
        } catch (Throwable error) {
            return null;
        } finally {
            if (reader != null) try { reader.close(); } catch (Throwable ignored) { }
        }
    }

    private static final class Entry {
        long modified;
        long length;
        Hashtable values;
        /** Construct an empty cache entry. Parameters: none. Returns: no value. */
        private Entry() { }
    }
}
