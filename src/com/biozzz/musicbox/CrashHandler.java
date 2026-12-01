package com.biozzz.musicbox;

import android.content.Context;
import android.os.Process;
import android.util.Log;

import java.io.FileWriter;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * 全局异常出口。
 *
 * 行为：任何未捕获异常都只打一行规范日志 + 写文件，然后安静退出。
 * 不交给系统默认 handler —— 交给它华为就会弹「屡次崩溃」，而且日志被冲掉后啥也看不到。
 *
 * 一行格式：
 *   12-01 13:20:01 | step=更新通知 | java.lang.IllegalStateException: xxx @ PlayerService.java:188
 *
 * step 是崩之前 mark() 记下的「当时在干什么」，用来定位是哪一步。
 */
public final class CrashHandler implements Thread.UncaughtExceptionHandler {
    private static final String TAG = "MB-CRASH";
    private static volatile String step = "启动";
    private static volatile String file = null;

    /** 在最早期调用一次；重复调用安全。 */
    public static void install(Context ctx) {
        if (Thread.getDefaultUncaughtExceptionHandler() instanceof CrashHandler) return;
        Thread.setDefaultUncaughtExceptionHandler(new CrashHandler());
        try {
            java.io.File d = ctx.getExternalFilesDir(null);
            if (d == null) d = ctx.getFilesDir();
            file = new java.io.File(d, "crash.log").getAbsolutePath();
        } catch (Throwable t) {
            file = "/sdcard/musicbox-crash.log";
        }
        append("---- 启动 " + now() + " ----");
    }

    /** 标记当前步骤，崩溃时带进那一行。 */
    public static void mark(String s) { step = s; }

    /** 能吞掉的异常走这里：打规范日志但不退出。 */
    public static void report(String where, Throwable t) {
        append(line(where, t));
    }

    private static String now() {
        return new SimpleDateFormat("MM-dd HH:mm:ss", Locale.getDefault()).format(new Date());
    }

    private static String line(String where, Throwable t) {
        StringBuilder sb = new StringBuilder();
        sb.append(now()).append(" | step=").append(where == null ? step : where);
        sb.append(" | ").append(t == null ? "null" : t.getClass().getName());
        if (t != null && t.getMessage() != null) sb.append(": ").append(t.getMessage());
        if (t != null && t.getStackTrace().length > 0) {
            StackTraceElement top = t.getStackTrace()[0];
            sb.append(" @ ").append(top.getFileName()).append(':').append(top.getLineNumber());
        }
        // 真凶常常包在 cause 里（InvocationTargetException / UndeclaredThrowableException）
        Throwable c = t == null ? null : t.getCause();
        if (c != null && c != t) {
            sb.append(" | cause=").append(c.getClass().getName());
            if (c.getMessage() != null) sb.append(": ").append(c.getMessage());
            if (c.getStackTrace().length > 0) {
                StackTraceElement ct = c.getStackTrace()[0];
                sb.append(" @ ").append(ct.getFileName()).append(':').append(ct.getLineNumber());
            }
        }
        return sb.toString();
    }

    private static void append(String s) {
        Log.e(TAG, s);
        try {
            FileWriter fw = new FileWriter(file == null ? "/sdcard/musicbox-crash.log" : file, true);
            try { fw.write(s + "\n"); fw.flush(); } finally { fw.close(); }
        } catch (Throwable ignore) {
            // 写不了文件不让步：logcat 那一行已经在
        }
    }

    @Override
    public void uncaughtException(Thread t, Throwable e) {
        append("THREAD=" + t.getName() + " | " + line(null, e));
        // 关键：绝不调用系统默认 handler。调了就会弹「应用崩溃」对话框。
        Process.killProcess(Process.myPid());
        System.exit(2);
    }
}
