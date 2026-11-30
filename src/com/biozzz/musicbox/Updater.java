package com.biozzz.musicbox;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.PendingIntent;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.content.pm.PackageInstaller;
import android.net.Uri;
import android.os.Build;
import android.provider.Settings;
import android.util.Log;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;

/**
 * 自己更新自己。
 *
 * 版本从 Gitee 公开库的发行版读（匿名可访问），APK 也匿名下载，不需要令牌。
 * 装的时候走 PackageInstaller —— 系统 API，不需要 FileProvider，也不需要存储权限。
 *
 * 库：https://gitee.com/Bioszzz/musicbox（只有壳的源码，没有曲库内容）
 */
public class Updater {

    static final String TAG = "MusicBox";
    static final String API = "https://gitee.com/api/v5/repos/Bioszzz/musicbox/releases/latest";
    /** Gitee 对没有 UA 的请求会返 403 反爬页，必须伪装一下 */
    static final String UA = "MusicBox-Android";
    static final String ACTION_RESULT = "com.biozzz.musicbox.INSTALL_RESULT";

    /** 当前装的版本号，比如 0.0.4 */
    static String current(Context c) {
        try {
            PackageInfo p = c.getPackageManager().getPackageInfo(c.getPackageName(), 0);
            return p.versionName;
        } catch (Exception e) {
            return "0.0.0";
        }
    }

    /** 按数字段比版本：0.0.10 > 0.0.9（字符串比会错） */
    static int cmpVer(String a, String b) {
        String[] x = a.split("[^0-9]+"), y = b.split("[^0-9]+");
        int n = Math.max(x.length, y.length);
        for (int i = 0; i < n; i++) {
            int p = i < x.length && !x[i].isEmpty() ? Integer.parseInt(x[i]) : 0;
            int q = i < y.length && !y[i].isEmpty() ? Integer.parseInt(y[i]) : 0;
            if (p != q) return p > q ? 1 : -1;
        }
        return 0;
    }

    static HttpURLConnection open(String u) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(u).openConnection();
        c.setConnectTimeout(10000);
        c.setReadTimeout(60000);
        c.setRequestProperty("User-Agent", UA);
        c.setInstanceFollowRedirects(true);
        return c;
    }

    static String readAll(InputStream in) throws IOException {
        java.io.ByteArrayOutputStream bo = new java.io.ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) > 0) bo.write(buf, 0, n);
        in.close();
        return new String(bo.toByteArray(), "UTF-8");
    }

    // ------------------------------------------------------------ 查

    /**
     * 去 Gitee 问最新版。回调在主线程。
     * silent=true 时，没新版 / 出错都不打扰用户（启动时静默检查用）。
     */
    static void check(final Activity act, final boolean silent) {
        new Thread(new Runnable() {
            @Override public void run() {
                String ver = null, url = null, err = null;
                try {
                    HttpURLConnection c = open(API);
                    if (c.getResponseCode() != 200) {
                        err = "HTTP " + c.getResponseCode();
                    } else {
                        JSONObject o = new JSONObject(readAll(c.getInputStream()));
                        String tag = o.optString("tag_name", "");
                        // tag 形如 apk-v0.0.4
                        ver = tag.startsWith("apk-v") ? tag.substring(5) : tag;

                        // ★ 附件列表里混着 Gitee 自动打的源码包（.zip / .tar.gz），
                        //   只认 MusicBox- 开头的那个，别下错东西。
                        JSONArray as = o.optJSONArray("assets");
                        if (as != null) {
                            for (int i = 0; i < as.length(); i++) {
                                JSONObject a = as.getJSONObject(i);
                                String name = a.optString("name", "");
                                if (name.startsWith("MusicBox-") && name.endsWith(".apk")) {
                                    url = a.optString("browser_download_url", "");
                                    break;
                                }
                            }
                        }
                        if (ver.isEmpty() || url == null || url.isEmpty())
                            err = "发行版里没找到 MusicBox-*.apk";
                    }
                } catch (Exception e) {
                    err = e.toString();
                }
                final String fv = ver, fu = url, fe = err;
                act.runOnUiThread(new Runnable() {
                    @Override public void run() { afterCheck(act, silent, fv, fu, fe); }
                });
            }
        }, "check-update").start();
    }

    private static void afterCheck(final Activity act, boolean silent,
                                   String ver, String url, String err) {
        if (err != null) {
            Log.w(TAG, "检查更新失败: " + err);
            if (!silent) showError(act, "检查更新失败", err);
            return;
        }
        String cur = current(act);
        Log.i(TAG, "远端 " + ver + " / 本地 " + cur);
        if (cmpVer(ver, cur) <= 0) {
            if (!silent) toast(act, "已是最新版本 " + cur);
            return;
        }
        askInstall(act, ver, cur, url);
    }

    private static void askInstall(final Activity act, final String ver,
                                   final String cur, final String url) {
        new AlertDialog.Builder(act)
                .setTitle("发现新版本 " + ver)
                .setMessage("当前 " + cur + "，新版 " + ver + "。\n\n下载后系统会弹安装确认。")
                .setPositiveButton("更新", new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int w) { fetch(act, ver, url); }
                })
                .setNegativeButton("以后", null)
                .show();
    }

    // ------------------------------------------------------------ 下载 + 装

    private static File apkFile(Activity act, String ver) {
        return new File(act.getCacheDir(), "MusicBox-" + ver + ".apk");
    }

    private static int dp(Context c, int v) {
        return (int) (v * c.getResources().getDisplayMetrics().density + 0.5f);
    }

    /** 失败原因要留在屏幕上让人看清，Toast 一闪而过等于没反馈。 */
    static void showError(final Activity act, String title, String detail) {
        try {
            new AlertDialog.Builder(act)
                    .setTitle(title)
                    .setMessage(detail)
                    .setPositiveButton("知道了", null)
                    .show();
        } catch (Throwable t) {
            toast(act, title + "：" + detail);
        }
    }

    private static void fetch(final Activity act, final String ver, final String url) {
        // 上次下过就直接装，别重复下
        File f = apkFile(act, ver);
        if (f.isFile() && f.length() > 0) {
            toast(act, "安装包已经在，正在准备安装…");
            install(act, f);
            return;
        }

        // 下载框带真实进度。之前只有「请稍等…」，卡住还是在动根本分不清。
        final android.widget.LinearLayout box = new android.widget.LinearLayout(act);
        box.setOrientation(android.widget.LinearLayout.VERTICAL);
        int pad = dp(act, 18);
        box.setPadding(pad, pad, pad, pad);
        final android.widget.TextView label = new android.widget.TextView(act);
        label.setTextSize(14);
        label.setText("准备下载…");
        final android.widget.ProgressBar bar = new android.widget.ProgressBar(
                act, null, android.R.attr.progressBarStyleHorizontal);
        bar.setMax(100);
        bar.setIndeterminate(true);
        android.widget.LinearLayout.LayoutParams lp =
                new android.widget.LinearLayout.LayoutParams(
                        android.widget.LinearLayout.LayoutParams.MATCH_PARENT,
                        android.widget.LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(act, 10);
        bar.setLayoutParams(lp);
        box.addView(label);
        box.addView(bar);

        final AlertDialog wait = new AlertDialog.Builder(act)
                .setTitle("下载 " + ver)
                .setView(box)
                .setCancelable(false)
                .create();
        wait.show();

        new Thread(new Runnable() {
            @Override public void run() {
                final File dst = apkFile(act, ver);
                String err = null;
                HttpURLConnection c = null;
                try {
                    c = open(url);
                    int code = c.getResponseCode();
                    if (code != 200) throw new IOException("HTTP " + code);
                    final int total = c.getContentLength();   // -1 = 服务端没给长度
                    InputStream in = c.getInputStream();
                    OutputStream out = new FileOutputStream(dst);
                    byte[] buf = new byte[16384];
                    final long[] done = {0}, lastUi = {0};
                    int n;
                    while ((n = in.read(buf)) > 0) {
                        out.write(buf, 0, n);
                        done[0] += n;
                        long now = System.currentTimeMillis();
                        if (total > 0 && (now - lastUi[0] > 120 || done[0] >= total)) {
                            lastUi[0] = now;
                            final int pct = (int) Math.min(100, done[0] * 100 / total);
                            act.runOnUiThread(new Runnable() {
                                @Override public void run() {
                                    bar.setIndeterminate(false);
                                    bar.setProgress(pct);
                                    label.setText("已下载 " + pct + "%（"
                                            + (done[0] / 1024) + " / " + (total / 1024) + " KB）");
                                }
                            });
                        }
                    }
                    out.close();
                    in.close();
                    if (dst.length() == 0) throw new IOException("下载到的文件是空的");
                } catch (Exception e) {
                    err = e.toString();
                    dst.delete();
                } finally {
                    if (c != null) c.disconnect();
                }
                final String fe = err;
                act.runOnUiThread(new Runnable() {
                    @Override public void run() {
                        try { wait.dismiss(); } catch (Throwable t) { }
                        if (fe != null) {
                            showError(act, "下载失败", fe);
                            return;
                        }
                        toast(act, "下载完成，正在准备安装…");
                        install(act, dst);
                    }
                });
            }
        }, "download-apk").start();
    }

    /** 装。Android 8+ 要求用户先允许「安装未知应用」，没有就跳设置页。 */
    private static void install(final Activity act, final File apk) {
        if (Build.VERSION.SDK_INT >= 26
                && !act.getPackageManager().canRequestPackageInstalls()) {
            new AlertDialog.Builder(act)
                    .setTitle("需要允许安装")
                    .setMessage("Android 8 起，装 APK 要单独授权一次。\n\n"
                              + "点「去设置」→ 打开「允许来自此来源的应用」→ 返回再点一次更新（包已经下好了）。")
                    .setPositiveButton("去设置", new DialogInterface.OnClickListener() {
                        @Override public void onClick(DialogInterface d, int w) {
                            try {
                                act.startActivity(new Intent(
                                        Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                                        Uri.parse("package:" + act.getPackageName())));
                            } catch (Exception e) {
                                toast(act, "打不开设置，请手动到「设置 → 应用 → 曲库」里授权");
                            }
                        }
                    })
                    .setNegativeButton("取消", null)
                    .show();
            return;
        }

        toast(act, "正在提交安装，完成后系统会弹确认界面…");
        try {
            PackageInstaller pi = act.getPackageManager().getPackageInstaller();
            PackageInstaller.SessionParams sp = new PackageInstaller.SessionParams(
                    PackageInstaller.SessionParams.MODE_FULL_INSTALL);
            int sid = pi.createSession(sp);
            PackageInstaller.Session s = pi.openSession(sid);
            try {
                InputStream in = new java.io.FileInputStream(apk);
                OutputStream out = s.openWrite("base.apk", 0, apk.length());
                byte[] buf = new byte[16384];
                int n;
                while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                s.fsync(out);          // 必须在 close 之前，否则系统可能读到半截
                out.close();
                in.close();

                // ★ commit 必须在 session close 之前调，close 之后再 commit 会抛
                //   "Session was closed"。
                Intent done = new Intent(ACTION_RESULT).setPackage(act.getPackageName());
                // ★ 必须 FLAG_MUTABLE：系统安装器要往这个回执里塞 EXTRA_STATUS
                //   和「确认安装」界面的 Intent。设成 IMMUTABLE 这些附加数据全被丢掉，
                //   回执收到的是空 intent —— 不弹安装界面，也没有失败原因。
                //   API 30 及以下默认可变，不用（也没有）这个标记。
                int fl = PendingIntent.FLAG_UPDATE_CURRENT;
                if (Build.VERSION.SDK_INT >= 31) fl |= PendingIntent.FLAG_MUTABLE;
                PendingIntent cb = PendingIntent.getBroadcast(act, 0, done, fl);
                s.commit(cb.getIntentSender());
            } finally {
                s.close();
            }
            Log.i(TAG, "已提交安装 " + apk.getName());
        } catch (Exception e) {
            Log.e(TAG, "安装失败: " + e);
            showError(act, "安装失败", String.valueOf(e));
        }
    }

    private static void toast(final Activity act, final String msg) {
        Toast.makeText(act, msg, Toast.LENGTH_LONG).show();
    }
}
