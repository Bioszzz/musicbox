package com.biozzz.musicbox;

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
 */
public class InstallResult extends BroadcastReceiver {

    static final String TAG = "MusicBox";

    @SuppressWarnings("deprecation")
    @Override
    public void onReceive(Context ctx, Intent i) {
        int st = i.getIntExtra(PackageInstaller.EXTRA_STATUS, -1);
        String msg = i.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE);
        Log.i(TAG, "安装回执 status=" + st + " msg=" + msg);

        if (st == PackageInstaller.STATUS_PENDING_USER_ACTION) {
            Intent confirm = i.getParcelableExtra(Intent.EXTRA_INTENT);
            if (confirm != null) {
                confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                try {
                    ctx.startActivity(confirm);
                } catch (Exception e) {
                    Log.e(TAG, "启动安装确认失败: " + e);
                }
            }
        } else if (st == PackageInstaller.STATUS_SUCCESS) {
            Toast.makeText(ctx, "已更新到新版本", Toast.LENGTH_SHORT).show();
        } else {
            Toast.makeText(ctx, "安装没成功：" + (msg == null ? ("status " + st) : msg),
                    Toast.LENGTH_LONG).show();
        }
    }
}
