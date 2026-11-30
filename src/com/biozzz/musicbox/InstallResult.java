package com.biozzz.musicbox;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInstaller;
import android.util.Log;
import android.widget.Toast;

/**
 * PackageInstaller 的结果回执。
 *
 * 正常路径是 STATUS_PENDING_USER_ACTION —— 系统不自己弹窗，而是把「安装确认界面」的
 * Intent 塞回来让我们启动。不处理这条，用户会看到什么都没发生。
 *
 * ★ 配套要求：Updater 里那个 PendingIntent 必须是 FLAG_MUTABLE，否则系统塞不进这些
 *   附加数据，回执收到的就是空 intent（status = -1）。
 */
public class InstallResult extends BroadcastReceiver {

    static final String TAG = "MusicBox";

    @Override
    public void onReceive(Context ctx, Intent i) {
        int st = i.getIntExtra(PackageInstaller.EXTRA_STATUS, -1);
        String msg = i.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE);
        Log.i(TAG, "安装回执 status=" + st + " msg=" + msg
                + " extras=" + (i.getExtras() == null ? "null" : i.getExtras().keySet()));

        if (st == PackageInstaller.STATUS_PENDING_USER_ACTION) {
            Intent confirm = i.getParcelableExtra(Intent.EXTRA_INTENT);
            if (confirm != null) {
                confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                try {
                    ctx.startActivity(confirm);
                    Toast.makeText(ctx, "请在系统界面点「安装」确认", Toast.LENGTH_LONG).show();
                } catch (Exception e) {
                    Log.e(TAG, "启动安装确认失败: " + e);
                    show(ctx, "打不开安装界面", "系统把确认界面交回来了，但启动失败：\n" + e);
                }
            } else {
                show(ctx, "安装回执不完整", "系统没给安装确认界面，请再点一次更新。");
            }
        } else if (st == PackageInstaller.STATUS_SUCCESS) {
            show(ctx, "更新完成", "新版本已经装好。");
        } else {
            show(ctx, "安装没成功", why(st) + "\n\n系统原文：" + (msg == null ? "（无）" : msg));
        }
    }

    /** 状态码翻成人话，光给数字用户看不懂。 */
    private static String why(int st) {
        if (st == -1) return "回执里没有状态数据。多半是安装用的 PendingIntent 被标成了不可变。";
        if (st == PackageInstaller.STATUS_FAILURE_ABORTED) return "你取消了安装。";
        if (st == PackageInstaller.STATUS_FAILURE_BLOCKED) return "系统拦截了这次安装。";
        if (st == PackageInstaller.STATUS_FAILURE_CONFLICT) return "跟已装的版本冲突。";
        if (st == PackageInstaller.STATUS_FAILURE_INCOMPATIBLE) return "这个安装包跟当前系统不兼容。";
        if (st == PackageInstaller.STATUS_FAILURE_INVALID) return "安装包本身有问题。";
        if (st == PackageInstaller.STATUS_FAILURE_STORAGE) return "存储空间不够。";
        if (st == PackageInstaller.STATUS_FAILURE_TIMEOUT) return "安装超时了。";
        return "系统返回的状态码是 " + st + "。";
    }

    /** receiver 的 ctx 是 application，直接弹对话框会 BadToken；借 Activity 用。 */
    private static void show(Context ctx, String title, String detail) {
        Activity act = MainActivity.inst;
        if (act != null && !act.isFinishing()) {
            try {
                new AlertDialog.Builder(act)
                        .setTitle(title)
                        .setMessage(detail)
                        .setPositiveButton("知道了", null)
                        .show();
                return;
            } catch (Throwable t) {
                Log.w(TAG, "弹结果窗失败: " + t);
            }
        }
        Toast.makeText(ctx, title + "：" + detail, Toast.LENGTH_LONG).show();
    }
}
