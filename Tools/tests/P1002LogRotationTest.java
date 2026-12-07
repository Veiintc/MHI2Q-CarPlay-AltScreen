import java.io.File;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.util.Arrays;

import com.luka.carplay.framework.Log;

/** Exercise regular file rotation and the copy fallback for QNX shared memory. */
public final class P1002LogRotationTest {
    private static final int MAX = 512 * 1024;

    private static void require(boolean success, String message) {
        if (!success) throw new AssertionError(message);
    }

    public static void main(String[] args) throws Exception {
        File directory = new File(args[0]);
        File active = new File(directory, "hmi.log");
        File previous = new File(active.getPath() + ".1");
        Method rotate = Log.class.getDeclaredMethod("rotateFiles", File.class);
        rotate.setAccessible(true);
        byte[] data = new byte[MAX - 32];
        Arrays.fill(data, (byte)'a');
        Files.write(active.toPath(), data);
        File shared = new File(active.getPath()) {
            public boolean renameTo(File destination) { return false; }
        };
        rotate.invoke(null, shared);
        require(active.length() == 0, "copy fallback did not reset the active file");
        require(Arrays.equals(Files.readAllBytes(previous.toPath()), data), "previous segment did not match");

        Files.write(active.toPath(), data);
        Log.setPath(active.getPath());
        Method write = Log.class.getDeclaredMethod("writeLine", String.class);
        write.setAccessible(true);
        char[] line = new char[1024];
        Arrays.fill(line, 'b');
        String text = new String(line);
        for (int index = 0; index < 1300; index++) write.invoke(null, text);
        require(active.length() > 0 && active.length() <= MAX, "current HMI log exceeded its cap");
        require(previous.length() > 0 && previous.length() <= MAX, "previous HMI log exceeded its cap");
        require(!new File(active.getPath() + ".2").exists(), "unexpected third HMI segment");
        System.out.println("HMI_ROTATION_AND_QNX_COPY_FALLBACK_PASS");
    }
}
