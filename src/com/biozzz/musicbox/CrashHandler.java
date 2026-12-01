package com.biozzz.musicbox;

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.util.Log;

import java.io.FileWriter;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * 全局异常出口。
 *
 * 行为：任何未捕获异常都打一行规范日志 + 落盘，然后安静退出（不弹系统崩溃框）。
 * 一行格式：
 *   12-01 13:20:01 | step=update:buildNotification | java.lang.IllegalStateException: xxx @ PlayerService.java:188 | cause=...
 *
 * 落三份，解决「写了但读不到」：
 *   1. logcat（MB-CRASH）
 *   2. /sdcard/Download/musicbox-crash.log —— 公共目录，SSH 能读
 *   3. SharedPreferences(musicbox.crashLog) —— 设置页能直接显示
 */
public final class CrashHandler implements Thread.UncaughtExceptionHandler {
    private static final String TAG = "MB-CRASH";
    private static final String PUB = "/sdcard/Download/musicbox-crash.log";
    private static volatile String step = "启动";
    private static volatile Context appCtx = null;

    /** 在最早期调用一次；重复调用安全。 */
    public static void install(Context c) {
        if (Thread.getDefaultUncaughtExceptionHandler() instanceof CrashHandler) return;
        appCtx = c.getApplicationContext();
        Thread.setDefaultUncaughtExceptionHandler(new CrashHandler());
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
        // 公共目录：SSH 那个 uid 能读
        try {
            FileWriter fw = new FileWriter(PUB, true);
            try { fw.write(s + "\n"); fw.flush(); } finally { fw.close(); }
        } catch (Throwable ignore) { }
        // app 配置：设置页显示「最近一次崩溃」
        if (appCtx != null) {
            try {
                SharedPreferences sp = appCtx.getSharedPreferences("musicbox", Context.MODE_PRIVATE);
                String old = sp.getString("crashLog", "");
                String all = (old + "\n" + s).trim();
                if (all.length() > 2000) all = all.substring(all.length() - 2000);
                sp.edit().putString("crashLog", all).apply();
            } catch (Throwable ignore) { }
        }
    }

    @Override
    public void uncaughtException(Thread t, Throwable e) {
        String one = line(null, e);
        append("THREAD=" + t.getName() + " | " + one);

        // 不弹系统「屡次崩溃」框，改弹自己的错误页，异常原文直接画在屏幕上。
        // 关键：绝不调用系统默认 handler —— 调了才会弹系统框。
        // 异常页要在新 task 里起，否则会被正在崩的 MainActivity 栈带死。
        try {
            Context c = appCtx;
            if (c != null) {
                Intent i = new Intent(c, CrashActivity.class);
                i.putExtra("msg", one);
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK);
                c.startActivity(i);
            }
        } catch (Throwable ignore) {
            append("错误页启动失败");
        }
        // 不 kill 进程：让错误页活着。用户点「重新打开」再走正常启动。
    }
}
