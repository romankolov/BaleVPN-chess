package ai.bale.chess.android;

import android.content.Context;
import android.util.Log;

import java.io.File;
import java.io.FileOutputStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * Minimal, dependency-free crash recorder.
 *
 * <p>Installs a process-wide uncaught-exception handler that persists the last
 * stack trace to the app's private files directory and mirrors it to logcat
 * under {@code BaleChess}. {@link ChessActivity} shows the recorded trace on the
 * next launch, so a crash on a device can be reported without an adb session.
 *
 * <p>Nothing here records user content: only the thread name and the throwable
 * (whose messages are ours). Tokens, phone numbers and chat text are never
 * included.
 */
public final class CrashLog {
    private static final String TAG = "BaleChess";
    private static final String FILE = "last-crash.txt";
    private static final int MAX_CHARS = 8 * 1024;

    private static volatile Context appContext;

    private CrashLog() {}

    /** Installs the handler. Safe to call more than once. */
    public static synchronized void install(final Context context) {
        final Context app = context.getApplicationContext();
        appContext = app;
        final Thread.UncaughtExceptionHandler previous = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler((thread, error) -> {
            try {
                record(app, error, "uncaught");
            } catch (Throwable ignored) {
                // Never let the reporter mask the original crash.
            }
            if (previous != null) previous.uncaughtException(thread, error);
        });
    }

    /** Records a handled failure using the installed application context. */
    public static void record(Throwable error, String where) {
        Context context = appContext;
        if (context == null) {
            if (error != null) Log.e(TAG, "[" + where + "]", error);
            return;
        }
        record(context, error, where);
    }

    /** Records a handled failure (e.g. from a JNI callback) without crashing. */
    public static void record(Context context, Throwable error, String where) {
        if (error == null) return;
        try {
            String text = describe(error, where);
            Log.e(TAG, "[" + where + "] " + text);
            File file = new File(context.getFilesDir(), FILE);
            try (FileOutputStream out = new FileOutputStream(file, false)) {
                out.write(text.getBytes(StandardCharsets.UTF_8));
            }
        } catch (Throwable ignored) {
            // Recording is best effort only.
        }
    }

    /** Last recorded trace, or "" when there is none. */
    public static String read(Context context) {
        try {
            File file = new File(context.getFilesDir(), FILE);
            if (!file.isFile()) return "";
            byte[] bytes = new byte[(int) Math.min(file.length(), MAX_CHARS)];
            try (java.io.FileInputStream in = new java.io.FileInputStream(file)) {
                int read = 0;
                while (read < bytes.length) {
                    int n = in.read(bytes, read, bytes.length - read);
                    if (n < 0) break;
                    read += n;
                }
                return new String(bytes, 0, read, StandardCharsets.UTF_8);
            }
        } catch (Throwable ignored) {
            return "";
        }
    }

    public static void clear(Context context) {
        try {
            new File(context.getFilesDir(), FILE).delete();
        } catch (Throwable ignored) {
            // Ignored.
        }
    }

    private static String describe(Throwable error, String where) {
        StringWriter buffer = new StringWriter();
        buffer.append(new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(new Date()))
                .append("  [").append(where).append("]  thread=")
                .append(Thread.currentThread().getName()).append('\n');
        PrintWriter writer = new PrintWriter(buffer);
        error.printStackTrace(writer);
        writer.flush();
        String text = buffer.toString();
        return text.length() <= MAX_CHARS ? text : text.substring(0, MAX_CHARS);
    }
}
