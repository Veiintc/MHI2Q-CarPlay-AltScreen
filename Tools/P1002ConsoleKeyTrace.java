package com.veintc.carplay.diagnostics;

import java.io.File;
import java.io.FileWriter;
import java.io.IOException;

/** Volatile, bounded diagnostics for the P1002 physical console buttons. */
public final class P1002ConsoleKeyTrace {
    private static final int MAX_BYTES = 65536;
    private static int sequence;

    private P1002ConsoleKeyTrace() { }

    public static void raw(int keyboard, int key, int state, int dsiTime, int valid) {
        switch (key) {
            case 1: case 3: case 4: case 15: case 104:
                append(new StringBuffer("raw keyboard=").append(keyboard).append(" key=").append(key)
                        .append(" state=").append(state).append(" dsiTime=").append(dsiTime)
                        .append(" valid=").append(valid));
        }
    }

    public static void button(int key, int terminal, int model, int virtualButton, String phase) {
        boolean candidateKey = key == 1 || key == 2 || key == 4 || key == 5 || key == 82;
        boolean candidateButton = virtualButton == 19 || virtualButton == 20 || virtualButton == 22
                || virtualButton == 23 || virtualButton == 40;
        if (!candidateKey && !candidateButton) return;
        append(new StringBuffer(phase).append(" hmi=").append(key).append(" terminal=")
                .append(terminal).append(" model=").append(model).append(" virtual=")
                .append(virtualButton));
    }

    private static synchronized void append(StringBuffer event) {
        try {
            File directory = new File(System.getProperty("p1002.console.trace.directory", "/tmp"));
            if (!new File(directory, "p1002-console-keys.enabled").isFile()) return;
            File log = new File(directory, "p1002-console-keys.log");
            String line = new StringBuffer().append(sequence + 1).append(' ')
                    .append(System.currentTimeMillis()).append(' ').append(event).append('\n').toString();
            if (log.length() + line.length() > MAX_BYTES) return;
            FileWriter output = new FileWriter(log.getPath(), true);
            try {
                output.write(line);
            } finally {
                output.close();
            }
            sequence++;
        } catch (IOException ignored) {
            // Lost diagnostics must not interrupt the original input callback.
        } catch (SecurityException ignored) {
            // On a restricted VM, keep the original input callback running.
        }
    }
}
