package com.example.carwithin;

import android.content.Context;
import android.content.SharedPreferences;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/**
 * Installs a chained default {@link Thread.UncaughtExceptionHandler} that synchronously persists
 * the last fatal crash (timestamp, thread name, and stack trace up to 4000 chars) into
 * {@link SharedPreferences} so the next app launch surfaces it at the top of the NWG150 diagnostic
 * log box for one-tap copying.
 */
public final class CrashStore {
    public static final int MAX_STACK_TRACE_CHARS = 4_000;
    public static final String CRASH_HEADER = "★★★ [上次未捕获崩溃记录] ★★★";
    private static final String TRUNCATED_SUFFIX = "\n...[已截断，仅保留前 4000 字符]";
    private static final String PREFS_NAME = "carwithin_crash_store";
    private static final String KEY_LAST_CRASH = "last_crash_report";
    private static final DateTimeFormatter TIME_FORMAT =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS");
    private static final AtomicBoolean INSTALLED = new AtomicBoolean(false);

    private CrashStore() {}

    public static void install(Context context) {
        if (context == null || !INSTALLED.compareAndSet(false, true)) {
            return;
        }
        Context appContext = context.getApplicationContext();
        Thread.UncaughtExceptionHandler previous = Thread.getDefaultUncaughtExceptionHandler();
        Thread.UncaughtExceptionHandler chained = createChainedHandler(
                report -> persistSynchronously(appContext, report),
                previous);
        Thread.setDefaultUncaughtExceptionHandler(chained);
    }

    /** Pure JVM-testable chained uncaught exception handler factory. */
    static Thread.UncaughtExceptionHandler createChainedHandler(
            Consumer<String> synchronousWriter,
            Thread.UncaughtExceptionHandler previous) {
        return new Thread.UncaughtExceptionHandler() {
            @Override
            public void uncaughtException(Thread thread, Throwable throwable) {
                try {
                    String timestamp = LocalDateTime.now().format(TIME_FORMAT);
                    String threadName = thread == null ? "unknown" : thread.getName();
                    String report = formatCrashReport(timestamp, threadName, throwable);
                    if (synchronousWriter != null) {
                        synchronousWriter.accept(report);
                    }
                } catch (Throwable ignored) {
                    // Never interfere with the original crash handler.
                } finally {
                    if (previous != null && previous != this) {
                        previous.uncaughtException(thread, throwable);
                    }
                }
            }
        };
    }

    /** Pure JVM-testable crash formatter enforcing the 4000-character ceiling. */
    public static String formatCrashReport(String timestamp, String threadName, Throwable throwable) {
        String safeTime = (timestamp == null || timestamp.isBlank()) ? "-" : timestamp.trim();
        String safeThread = (threadName == null || threadName.isBlank()) ? "unknown" : threadName.trim();
        String typeAndMsg;
        String stack;
        if (throwable == null) {
            typeAndMsg = "null";
            stack = "(无堆栈信息)";
        } else {
            String msg = throwable.getMessage();
            typeAndMsg = throwable.getClass().getName() + (msg == null || msg.isBlank() ? "" : ": " + msg);
            StringWriter sw = new StringWriter();
            PrintWriter pw = new PrintWriter(sw);
            throwable.printStackTrace(pw);
            pw.flush();
            stack = sw.toString().replace("\r\n", "\n").trim();
        }
        String full = CRASH_HEADER
                + "\n时间：" + safeTime
                + "\n线程：" + safeThread
                + "\n✗ 异常：" + typeAndMsg
                + "\n堆栈：\n" + stack;
        if (full.length() > MAX_STACK_TRACE_CHARS) {
            int keep = Math.max(0, MAX_STACK_TRACE_CHARS - TRUNCATED_SUFFIX.length());
            return full.substring(0, keep) + TRUNCATED_SUFFIX;
        }
        return full;
    }

    /** Splits a stored crash report into display lines suitable for the NWG150 diagnostic log box. */
    public static List<String> toDisplayLines(String report) {
        if (report == null || report.isBlank()) {
            return List.of();
        }
        String[] raw = report.split("\\r?\\n");
        List<String> lines = new ArrayList<>(raw.length);
        for (String line : raw) {
            if (!line.isEmpty()) {
                lines.add(line);
            }
        }
        return lines;
    }

    private static void persistSynchronously(Context appContext, String report) {
        if (appContext == null || report == null) {
            return;
        }
        SharedPreferences prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        prefs.edit().putString(KEY_LAST_CRASH, report).commit();
    }

    public static String peekLastCrash(Context context) {
        if (context == null) {
            return null;
        }
        try {
            SharedPreferences prefs = context.getApplicationContext()
                    .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
            String value = prefs.getString(KEY_LAST_CRASH, null);
            return (value == null || value.isBlank()) ? null : value;
        } catch (Throwable ignored) {
            return null;
        }
    }

    public static void clearLastCrash(Context context) {
        if (context == null) {
            return;
        }
        try {
            context.getApplicationContext()
                    .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                    .edit()
                    .remove(KEY_LAST_CRASH)
                    .apply();
        } catch (Throwable ignored) {
        }
    }
}
