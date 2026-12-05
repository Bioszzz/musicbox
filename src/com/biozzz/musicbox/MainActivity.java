package com.biozzz.musicbox;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.AlarmManager;
import android.app.AlertDialog;
import android.app.PendingIntent;
import android.content.ComponentName;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.Process;
import android.os.SystemClock;
import android.util.Log;
import android.view.KeyEvent;
import android.widget.SeekBar;
import android.widget.TextView;
import android.webkit.JavascriptInterface;
import android.webkit.JsPromptResult;
import android.webkit.JsResult;
import android.webkit.WebChromeClient;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * 全屏 WebView 加载本地曲库页面。
 *
 * 启动流程：
 *   1. 先扫一遍常见端口，看服务是不是已经在跑（用户可能手工起过）
 *   2. 没跑，就通过 Termux 的 RUN_COMMAND 去执行 启动歌词工具.sh
 *   3. 轮询等端口通，再加载；超时显示错误页，让用户改目录/端口重试
 *
 * 声音在网页里放；原生侧只负责媒体会话和通知卡片。
 * 按返回键不退出，退到后台，保住 WebView 里的音频。
 */
public class MainActivity extends Activity {

    static final String TAG = "MusicBox";

    /** 扫端口的顺序：上次用的优先，再常见几个 */
    static final int[] COMMON_PORTS = {8000, 8080, 5000, 8888, 3000, 8001};

    /** 曲库页面的独特标记，用来区分「是我们的服务」还是「别的 HTTP 服务」 */
    static final String PROBE_MARK = "playbtn";

    static final String DEF_DIR  = "/storage/emulated/0/我的工具/music";
    static final int    DEF_PORT = 8000;

    // ---- Termux RUN_COMMAND 的契约（Termux ≥ 0.109）----
    static final String TERMUX_RUN_ACTION = "com.termux.RUN_COMMAND";
    /** 新版 Termux（0.118+）把 RUN_COMMAND 改成 danger 级，必须运行时申请。 */
    static final String PERM_RUN = "com.termux.permission.RUN_COMMAND";
    static final int REQ_RUN = 2;
    static final String TERMUX_RUN_SVC = "com.termux/com.termux.app.RunCommandService";
    static final String X_PATH   = "com.termux.RUN_COMMAND_PATH";
    static final String X_ARGV   = "com.termux.RUN_COMMAND_ARGUMENTS";
    static final String X_WORKDIR= "com.termux.RUN_COMMAND_WORKDIR";
    static final String X_BG     = "com.termux.RUN_COMMAND_BACKGROUND";
    static final String X_SESS   = "com.termux.RUN_COMMAND_SESSION_ACTION";
    static final String TERMUX_BASH = "/data/data/com.termux/files/usr/bin/bash";

    static WebView web;
    /** 安装回执是静态 receiver，ctx 是 application，弹不了对话框；从这里借 Activity。 */
    static MainActivity inst;
    final Handler ui = new Handler(Looper.getMainLooper());

    /** 通知卡进度条点进来时带的位置/总时长；等页面加载完弹原生 seek 对话框。 */
    private double seekPos = -1, seekDur = 0;
    /** 通知卡右上角「选输出设备」点进来时置位。 */
    private volatile boolean wantOutput = false;

    /** bootstrap 扫到没服务时置位，等界面真正到前台再去拉 Termux。 */
    private volatile boolean launchWanted = false;
    /** 防止 onResume 和 bootstrap 同时触发两次拉起。 */
    private volatile boolean launching = false;
    /** 上次调 Termux 失败的异常原因，显示在错误页，别让人瞎猜。 */
    private static volatile String lastLaunchErr = "";
    /** 界面在前台时才允许 startService，否则 Android 8+ 按「后台应用」拒掉。 */
    private volatile boolean resumed = false;
    /** 通知卡片的「词」按钮进来时置位，等页面加载完滚到当前歌词行。 */
    private volatile boolean wantLyric = false;

    /* ---- 服务心跳 ----
     * 壳只在启动/回前台探活。可页面一旦加载完就只认自己那套 JS：
     * 服务半路被系统收走，页面照样能切界面，只是 fetch 全失败 ——
     * 表现就是「点哪首都是同一首」（audio.src 根本没被换掉）。
     * 所以前台待着的时候也每 25s 探一次，发现真死了就重拉 Termux + 重载页面。 */
    static final int BEAT_MS = 25000;
    private volatile boolean beating = false;
    private int beatMiss = 0;
    private final Runnable beat = new Runnable() {
        @Override public void run() {
            if (!beating) return;
            final int port = prefs().getInt("port", DEF_PORT);
            new Thread(new Runnable() {
                @Override public void run() {
                    final boolean ok = ping(port);
                    ui.post(new Runnable() {
                        @Override public void run() { onBeat(ok); }
                    });
                }
            }, "beat").start();
            ui.postDelayed(this, BEAT_MS);
        }
    };

    @SuppressLint({"SetJavaScriptEnabled", "AddJavascriptInterface"})
    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        CrashHandler.install(this);
        // 装完新 APK、系统却没杀掉旧进程时（华为 AMS 漏杀过），内存里跑的还是旧代码：
        // 页面是新的、壳是旧的，桥方法对不上就崩。这里先自杀换一次代码，再正常启动。
        if (staleCodeCheck()) return;
        inst = this;
        Intent boot = getIntent();
        if (boot != null) {
            wantLyric = boot.getBooleanExtra("lyric", false);
            wantOutput = boot.getBooleanExtra("output", false);
            if (boot.getBooleanExtra("seek", false)) {
                seekPos = boot.getDoubleExtra("seekPos", -1);
                seekDur = boot.getDoubleExtra("seekDur", 0);
            }
        }

        web = new WebView(this);
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setMediaPlaybackRequiresUserGesture(false);   // 允许脚本触发播放
        s.setMixedContentMode(WebSettings.MIXED_CONTENT_ALWAYS_ALLOW);

        web.setWebViewClient(new WebViewClient() {
            @Override
            public void onPageFinished(WebView v, String url) {
                Log.i(TAG, "page loaded: " + url);
                // 通知卡片上的「词」按钮带 lyric=true 进来，加载完把歌词滚到当前行
                if (wantLyric) {
                    wantLyric = false;
                    v.evaluateJavascript(
                            "typeof centerCur==='function' && centerCur()", null);
                }
                // 进度条点进来：弹原生 seek 对话框
                if (seekPos >= 0) showSeekDialog();
                // 右上角「选输出设备」：拉系统媒体输出切换器
                if (wantOutput) {
                    wantOutput = false;
                    openOutputSwitcher();
                }
            }
        });

        // JS 的 alert/confirm/prompt 在 WebView 里默认被直接吞掉（当「取消」返回）。
        // 不接这个：退出、删歌单、改名、新建歌单的确认框全都不弹。
        web.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onJsAlert(WebView v, String url, String msg, final JsResult r) {
                new AlertDialog.Builder(MainActivity.this)
                        .setTitle("曲库")
                        .setMessage(msg)
                        .setPositiveButton("好", new DialogInterface.OnClickListener() {
                            @Override public void onClick(DialogInterface d, int w) { r.confirm(); }
                        })
                        .setOnCancelListener(new DialogInterface.OnCancelListener() {
                            @Override public void onCancel(DialogInterface d) { r.cancel(); }
                        })
                        .show();
                return true;
            }

            @Override
            public boolean onJsConfirm(WebView v, String url, String msg, final JsResult r) {
                new AlertDialog.Builder(MainActivity.this)
                        .setTitle("曲库")
                        .setMessage(msg)
                        .setPositiveButton("确定", new DialogInterface.OnClickListener() {
                            @Override public void onClick(DialogInterface d, int w) { r.confirm(); }
                        })
                        .setNegativeButton("取消", new DialogInterface.OnClickListener() {
                            @Override public void onClick(DialogInterface d, int w) { r.cancel(); }
                        })
                        .setOnCancelListener(new DialogInterface.OnCancelListener() {
                            @Override public void onCancel(DialogInterface d) { r.cancel(); }
                        })
                        .show();
                return true;
            }

            @Override
            public boolean onJsPrompt(WebView v, String url, String msg, String def,
                                      final JsPromptResult r) {
                final android.widget.EditText input = new android.widget.EditText(MainActivity.this);
                input.setText(def == null ? "" : def);
                input.setSelection(input.getText().length());
                new AlertDialog.Builder(MainActivity.this)
                        .setTitle("曲库")
                        .setMessage(msg)
                        .setView(input)
                        .setPositiveButton("确定", new DialogInterface.OnClickListener() {
                            @Override public void onClick(DialogInterface d, int w) {
                                r.confirm(input.getText().toString());
                            }
                        })
                        .setNegativeButton("取消", new DialogInterface.OnClickListener() {
                            @Override public void onClick(DialogInterface d, int w) { r.cancel(); }
                        })
                        .setOnCancelListener(new DialogInterface.OnCancelListener() {
                            @Override public void onCancel(DialogInterface d) { r.cancel(); }
                        })
                        .show();
                return true;
            }
        });

        web.addJavascriptInterface(new Bridge(), "NativeBridge");
        setContentView(web);

        showSplash();
        bootstrap();

        if (Build.VERSION.SDK_INT >= 33) {
            requestPermissions(new String[]{"android.permission.POST_NOTIFICATIONS"}, 1);
        }
        // Termux 新版把 RUN_COMMAND 变成 danger 级权限：manifest 里声明没用，
        // 必须运行时申请，否则 startService 抛 SecurityException（「调不起 Termux」）。
        requestRunPermission();

        // 开机 5 秒后静默查一次新版。没新版不吭声，有新版才弹框。
        // 放 5 秒是等网页加载完、别跟启动抢。
        ui.postDelayed(new Runnable() {
            @Override public void run() { Updater.check(MainActivity.this, true); }
        }, 5000);
    }

    /* ==================== 启动 ==================== */

    private void bootstrap() {
        new Thread(new Runnable() {
            @Override public void run() {
                SharedPreferences sp = prefs();
                String dir  = sp.getString("dir", DEF_DIR);
                int wantPort = sp.getInt("port", DEF_PORT);

                // 1) 已经在跑？常见端口 + 上次用的端口
                LinkedHashSet<Integer> tryPorts = new LinkedHashSet<>();
                tryPorts.add(wantPort);
                for (int p : COMMON_PORTS) tryPorts.add(p);

                for (int p : tryPorts) {
                    if (alive(p)) {
                        Log.i(TAG, "已有服务在跑，端口 " + p);
                        load(p);
                        return;
                    }
                }

                // 2) 没跑，但不要在这里直接 startService。onCreate 阶段界面还没到前台，
                //    Android 8+ 会把调用方当后台应用，Termux 的 startService 直接被拒，
                //    表现就是「调不起 Termux」。标记一下，等 onResume 再拉。
                Log.i(TAG, "服务没在跑，标记待启动，等界面到前台");
                splashMsg("正在检查曲库服务…");
                launchWanted = true;
                ui.post(new Runnable() {
                    @Override public void run() { startTermuxIfNeeded(); }
                });
            }
        }, "bootstrap").start();
    }

    /**
     * 界面到前台后，把标记的服务真正拉起来。
     * bootstrap 和 onResume 都会调，用 launching 防止重复。
     */
    private void startTermuxIfNeeded() {
        if (!launchWanted || launching || !resumed) return;
        // 权限没下来之前别调 Termux，不然白抛一次 SecurityException。
        // launchWanted 留着，授权回调里会重新触发。
        if (checkSelfPermission(PERM_RUN) != PackageManager.PERMISSION_GRANTED) {
            requestRunPermission();
            return;
        }
        launching = true;
        launchWanted = false;

        final String dir = prefs().getString("dir", DEF_DIR);
        final int wantPort = prefs().getInt("port", DEF_PORT);

        new Thread(new Runnable() {
            @Override public void run() {
                // 等界面的这一会儿，服务可能已经被用户手工起好了，再探一次
                if (alive(wantPort)) { launching = false; load(wantPort); return; }

                Log.i(TAG, "调 Termux 启动服务：" + dir + " @" + wantPort);
                splashMsg("正在让 Termux 启动服务…");
                boolean sent = false;
                // startService 偶发被后台限制拦一次，退避重试 3 次
                for (int k = 0; k < 3; k++) {
                    sent = launchTermux(dir, wantPort);
                    if (sent) break;
                    Log.w(TAG, "第 " + (k + 1) + " 次调 Termux 失败，退避重试");
                    sleep(400);
                }
                if (!sent) {
                    launching = false;
                    fail("调不起 Termux。" + (lastLaunchErr.isEmpty() ? "" : "（" + lastLaunchErr + "）"));
                    return;
                }

                splashMsg("服务正在启动，请稍等…");
                for (int i = 0; i < 40; i++) {
                    sleep(500);
                    if (alive(wantPort)) { launching = false; load(wantPort); return; }
                    // 每到整秒给一句带秒数的提示，让用户知道没卡死
                    if (i % 2 == 1) splashMsg("服务正在启动… " + ((i + 1) / 2) + " 秒");
                }
                launching = false;
                fail("等了 20 秒服务还没起来。");
            }
        }, "start-termux").start();
    }

    /**
     * 通过 Termux 的 RUN_COMMAND 执行启动脚本。
     * 用 bash -lc 是为了拿到 Termux 的 PATH（脚本里要 command -v python3）。
     * MUSIC_NO_BROWSER=1 —— 壳自己就是浏览器，别让脚本再弹一个。
     *
     * 关键：不能像早期那样 `exec sh 启动歌词工具.sh`。那样 Python 就活在
     * Termux 的后台命令会话里，用户在 Termux 里 Ctrl+C 或手动 exit 会话，
     * 服务跟着一起死，再进壳就唤不起。现在改成 setsid + nohup 让服务
     * 脱离会话、独立成进程组，Termux 怎么折腾都不影响它。
     * shell 末尾加 `&` 让 RUN_COMMAND 立刻返回，不用等 Python 退出。
     */
    private boolean launchTermux(String dir, int port) {
        // setsid 让服务脱离 Termux 的会话进程组；Termux 的 toybox 自带。
        // 万一没有 setsid，退回 nohup + &，至少不会因为找不到命令而完全起不来。
        String cmd = "cd '" + dir.replace("'", "'\\''") + "'; "
                   + "if command -v setsid >/dev/null 2>&1; then "
                   + "  MUSIC_NO_BROWSER=1 setsid nohup sh 启动歌词工具.sh " + port
                   + " </dev/null >/dev/null 2>&1 & "
                   + "else "
                   + "  MUSIC_NO_BROWSER=1 nohup sh 启动歌词工具.sh " + port
                   + " </dev/null >/dev/null 2>&1 & "
                   + "fi";
        try {
            // action 必须显式写，只给 component 会被 RunCommandService 判为
            // "Invalid intent action to RunCommandService: null"
            Intent i = new Intent(TERMUX_RUN_ACTION);
            i.setComponent(ComponentName.unflattenFromString(TERMUX_RUN_SVC));
            i.putExtra(X_PATH, TERMUX_BASH);
            i.putExtra(X_ARGV, new String[]{"-lc", cmd});
            i.putExtra(X_WORKDIR, dir);
            i.putExtra(X_BG, true);
            i.putExtra(X_SESS, "0");          // 0 = 不切走当前 Termux 会话

            // 0.0.7 的意图是「前台执行」，但这里一直在 start-termux 子线程里
            // startService。Android 8+ 按进程/界面状态判后台，主线程调用最稳。
            // 顺便把真正抛出的异常带回去显示，别再只报一句「调不起」。
            final boolean[] ok = {false};
            final String[] err = {""};
            final CountDownLatch done = new CountDownLatch(1);
            ui.post(new Runnable() {
                @Override public void run() {
                    try {
                        startService(i);
                        ok[0] = true;
                    } catch (Throwable t) {
                        err[0] = t.getClass().getSimpleName() + ": " + String.valueOf(t.getMessage());
                        Log.e(TAG, "RUN_COMMAND 失败: " + t);
                    }
                    done.countDown();
                }
            });
            try { done.await(3, TimeUnit.SECONDS); } catch (InterruptedException ignored) { }
            lastLaunchErr = err[0];
            return ok[0];
        } catch (Exception e) {
            lastLaunchErr = e.getClass().getSimpleName() + ": " + String.valueOf(e.getMessage());
            Log.e(TAG, "RUN_COMMAND 失败: " + e);
            return false;
        }
    }

    /** 端口上是不是我们的曲库页面 */
    static boolean alive(int port) {
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL("http://127.0.0.1:" + port + "/").openConnection();
            c.setConnectTimeout(400);
            c.setReadTimeout(800);
            c.setRequestMethod("GET");
            if (c.getResponseCode() != 200) return false;
            String html = readText(c.getInputStream(), 262144);   // 最多读 256KB
            return html.contains("曲库") || html.contains(PROBE_MARK);
        } catch (Exception e) {
            return false;
        } finally {
            if (c != null) c.disconnect();
        }
    }

    /** 心跳用：优先打轻量的 /api/ping；不认这个路由的老服务退回读首页。 */
    static boolean ping(int port) {
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL("http://127.0.0.1:" + port + "/api/ping").openConnection();
            c.setConnectTimeout(500);
            c.setReadTimeout(1500);
            if (c.getResponseCode() == 200) {
                return readText(c.getInputStream(), 32).contains("ok");
            }
        } catch (Exception e) {
            // 404（老服务没这路由）/ 连不上 —— 交回 alive() 判
        } finally {
            if (c != null) c.disconnect();
        }
        return alive(port);
    }

    /** 读最多 max 字节。 */
    static String readText(InputStream in, int max) throws Exception {
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        try {
            byte[] buf = new byte[8192];
            int n, total = 0;
            while ((n = in.read(buf)) > 0 && total < max) {
                bo.write(buf, 0, n);
                total += n;
            }
        } finally {
            try { in.close(); } catch (Exception ignored) { }
        }
        return new String(bo.toByteArray(), "UTF-8");
    }

    /* ==================== 版本自检 / 心跳 ==================== */

    /**
     * 内存里的代码是不是比装着的 APK 老？
     *
     * 依据：包的 lastUpdateTime 明显晚于本进程的启动时刻 —— 说明这段代码是在旧包里加载的。
     * 场景：退出按钮只 finish() 时进程会留在 cached 池；装新 APK 时 AMS 偶尔漏杀
     * （exit-info 里会留一行 "No entry in mProcessNames"），于是同一个进程接着跑旧 dex，
     * 表现就是「装的是 0.1.12、跑的是上一版」，页面新壳旧、桥方法对不上。
     *
     * 处理：排一个 800ms 后拉起自己的闹钟，再杀掉本进程 —— 强制换一次代码。
     * 正常启动时进程一定晚于 APK，这里不会触发。
     */
    private boolean staleCodeCheck() {
        if (Build.VERSION.SDK_INT < 24) return false;      // getStartElapsedRealtime 要 24
        try {
            long up        = SystemClock.elapsedRealtime();
            long startWall = System.currentTimeMillis() - up + Process.getStartElapsedRealtime();
            long updated   = getPackageManager()
                    .getPackageInfo(getPackageName(), 0).lastUpdateTime;
            if (updated <= startWall + 5000L) return false;   // 5s 容差，防止时钟被跳一下
            Log.w(TAG, "内存里的代码比 APK 老（进程 " + startWall + " vs APK " + updated + "），自杀换新");
            Intent self = new Intent(this, MainActivity.class);
            self.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK);
            int piFlags = Build.VERSION.SDK_INT >= 23 ? PendingIntent.FLAG_IMMUTABLE : 0;
            PendingIntent pi = PendingIntent.getActivity(this, 0x4D42, self, piFlags);
            AlarmManager am = (AlarmManager) getSystemService(Context.ALARM_SERVICE);
            if (am != null) am.set(AlarmManager.ELAPSED_REALTIME, up + 800L, pi);
            Process.killProcess(Process.myPid());
            return true;
        } catch (Throwable t) {
            Log.w(TAG, "版本自检失败（忽略）: " + t);
            return false;
        }
    }

    private void startBeat() {
        if (beating || !resumed) return;
        beating = true;
        beatMiss = 0;
        ui.removeCallbacks(beat);
        ui.postDelayed(beat, BEAT_MS);
    }

    private void stopBeat() {
        beating = false;
        beatMiss = 0;
        ui.removeCallbacks(beat);
    }

    /** 心跳回执：两次探不通 + 复探还探不通，才认定服务没了。 */
    private void onBeat(boolean ok) {
        if (!beating) return;
        if (ok) { beatMiss = 0; return; }
        beatMiss++;
        Log.w(TAG, "心跳失败 " + beatMiss + " 次");
        if (beatMiss < 2) return;          // 偶尔慢一次不算死
        beatMiss = 0;
        final int port = prefs().getInt("port", DEF_PORT);
        new Thread(new Runnable() {
            @Override public void run() {
                if (ping(port)) return;    // 复探通了 = 只是刚才忙，什么都不做
                ui.post(new Runnable() {
                    @Override public void run() {
                        if (!beating) return;
                        Log.w(TAG, "服务两次探不通，重拉 Termux");
                        launchWanted = true;
                        startTermuxIfNeeded();   // 起来后它自己 load() → 页面重载
                    }
                });
            }
        }, "beat-recheck").start();
    }

    private void load(final int port) {
        prefs().edit().putInt("port", port).apply();
        ui.post(new Runnable() {
            @Override public void run() {
                String url = "http://127.0.0.1:" + port + "/";
                Log.i(TAG, "load " + url);
                web.loadUrl(url);
            }
        });
    }

    private void fail(final String why) {
        ui.post(new Runnable() {
            @Override public void run() { showSetup("服务没起来", why); }
        });
    }

    private static void sleep(long ms) {
        try { Thread.sleep(ms); } catch (InterruptedException e) { }
    }

    private SharedPreferences prefs() {
        return getSharedPreferences("musicbox", Context.MODE_PRIVATE);
    }

    /* ==================== 兜底页面 ==================== */

    private void showSplash() {
        web.loadDataWithBaseURL(null,
            "<!doctype html><meta name=viewport content='width=device-width'>"
          + "<style>body{background:#141414;color:#bbb;font:16px/1.8 system-ui;"
          + "display:flex;align-items:center;justify-content:center;height:100vh;margin:0}"
          + "#boot{text-align:center}#spin{width:34px;height:34px;margin:0 auto 14px;"
          + "border:3px solid #333;border-top-color:#6af;border-radius:50%;"
          + "animation:sp .8s linear infinite}@keyframes sp{to{transform:rotate(360deg)}}"
          + "#msg{font-size:14px;color:#9aa}</style>"
          + "<div id=boot><div id=spin></div><div id=msg>正在连服务…</div></div>",
            "text/html", "UTF-8", null);
    }

    /** 等待期间给一句人话，别让用户对着转圈猜是不是假按钮。 */
    private void splashMsg(final String msg) {
        ui.post(new Runnable() {
            @Override public void run() {
                web.evaluateJavascript(
                    "var e=document.getElementById('msg');if(e)e.textContent="
                        + quote(msg), null);
            }
        });
    }

    /** 把 Java 字符串转成 JS 字符串字面量（只用于 splash 的固定提示）。 */
    private static String quote(String s) {
        return "'" + s.replace("\\", "\\\\").replace("'", "\\'")
                      .replace("\n", "\\n") + "'";
    }

    /**
     * 连接设置页。启动失败时显示错误原因，从设置里主动打开时 why 传 null。
     * 两种入口共用同一张表单，改目录/端口后走同一个「重试」。
     */
    private void showSetup(String title, String why) {
        SharedPreferences sp = prefs();
        String dir = sp.getString("dir", DEF_DIR);
        int port = sp.getInt("port", DEF_PORT);

        String errLine = (why == null || why.isEmpty())
                ? "<p style='color:#8a8a8a;font-size:13px;margin:0 0 18px'>"
                  + "改完点重试，壳会按新目录/端口重新拉起服务。</p>"
                : "<p class=err>" + esc(why) + "</p>";

        String html =
            "<!doctype html><meta name=viewport content='width=device-width,initial-scale=1'>"
          + "<style>"
          + "body{background:#141414;color:#d8d8d8;font:15px/1.75 system-ui;margin:0;padding:22px}"
          + "h2{font-size:19px;margin:0 0 6px}"
          + ".err{color:#e78989;margin:0 0 18px}"
          + "p{margin:0 0 12px}"
          + "code{background:#242424;padding:2px 6px;border-radius:4px;color:#9fd;"
          + "font-size:13px;word-break:break-all}"
          + ".box{background:#1d1d1d;border:1px solid #2c2c2c;border-radius:10px;padding:14px;margin:0 0 18px}"
          + "label{display:block;font-size:13px;color:#8a8a8a;margin:10px 0 4px}"
          + "input{width:100%;box-sizing:border-box;background:#101010;border:1px solid #333;"
          + "color:#e8e8e8;padding:10px;border-radius:8px;font-size:15px}"
          + "button{width:100%;margin-top:16px;background:#2f6fe0;border:0;color:#fff;"
          + "padding:13px;border-radius:9px;font-size:16px}"
          + "ol{padding-left:20px;margin:8px 0 0}li{margin:6px 0}"
          + "</style>"
          + "<h2>" + esc(title) + "</h2>" + errLine
          + "<div class=box>"
          + "<p style='margin:0;font-size:13px;color:#8a8a8a'>壳会去 Termux 里执行启动脚本，需要：</p>"
          + "<ol>"
          + "<li>Termux 已安装（F-Droid 版）</li>"
          + "<li>在 Termux 里执行过一次：<br>"
          + "<code>echo allow-external-apps=true &gt;&gt; ~/.termux/termux.properties</code><br>然后重启 Termux</li>"
          + "<li>下面的目录和端口填对</li>"
          + "</ol></div>"
          + "<div class=box>"
          + "<label>项目目录</label><input id=dir value='" + esc(dir) + "'>"
          + "<label>端口</label><input id=port type=number value='" + port + "'>"
          + "<button onclick='go()'>重试</button>"
          + (why == null
                ? "<button onclick='NativeBridge.backToPlayer()' "
                  + "style='background:#2a2a2a;margin-top:8px'>返回曲库</button>"
                : "")
          + "</div>"
          + "<script>function go(){NativeBridge.retry(document.getElementById('dir').value,"
          + "document.getElementById('port').value)}</script>";

        web.loadDataWithBaseURL(null, html, "text/html", "UTF-8", null);
    }

    private static String esc(String s) {
        return s == null ? "" : s.replace("&", "&amp;").replace("<", "&lt;")
                                .replace(">", "&gt;").replace("'", "&#39;");
    }

    /* ==================== 网页桥 ==================== */

    private class Bridge {
        @JavascriptInterface
        public void report(final String title, final String artist,
                           final boolean playing, final double pos, final double dur,
                           final String cover) {
            // 先落状态再拉服务：服务是异步起来的，第一次 report 时它多半还是 null，
            // 直接下发会丢，卡片就永远不出现。
            PlayerService.put(title, artist, playing, pos, dur, cover);
            if (playing) ensureService();
            PlayerService svc = PlayerService.get();
            if (svc != null) svc.update(title, artist, playing, pos, dur);
        }

        /** 网页把当前歌的收藏状态报过来，通知卡片据此画亮/灭的星。 */
        @JavascriptInterface
        public void setFav(final boolean fav) {
            PlayerService.putFav(fav);
        }

        /* ===== 播放引擎多态：native=声音在壳里放（拿焦点），web=声音在 WebView 放 ===== */
        @JavascriptInterface
        public String getEngine() { return PlayerService.engine(MainActivity.this); }
        @JavascriptInterface
        public void setEngine(final String e) { PlayerService.setEngine(MainActivity.this, e); }
        @JavascriptInterface
        public void playerLoad(final String url) {
            ui.post(new Runnable() {
                @Override public void run() {
                    ensureService();
                    PlayerService svc = PlayerService.get();
                    if (svc != null) svc.playerLoad(url);
                }
            });
        }
        @JavascriptInterface
        public void playerPlay() {
            ui.post(new Runnable() {
                @Override public void run() {
                    PlayerService svc = PlayerService.get();
                    if (svc != null) svc.playerPlay();
                }
            });
        }
        @JavascriptInterface
        public void playerPause() {
            ui.post(new Runnable() {
                @Override public void run() {
                    PlayerService svc = PlayerService.get();
                    if (svc != null) svc.playerPause();
                }
            });
        }
        @JavascriptInterface
        public void playerSeek(final double sec) {
            ui.post(new Runnable() {
                @Override public void run() {
                    PlayerService svc = PlayerService.get();
                    if (svc != null) svc.playerSeek(sec);
                }
            });
        }

        @JavascriptInterface
        public void log(final String msg) {
            Log.i(TAG, "web: " + msg);
        }

        /** 通知卡调参：web 把模式和尺寸传下来，只更新内存里的通知，不落盘。
         *  正式配置只存 曲库/.userdata/cardcfg.json，壳里不留副本。 */
        @JavascriptInterface
        public void setCard(final String mode, final String cfg) {
            PlayerService.setCard(mode, cfg);
        }

        /** 最近一次崩溃的原文（规范一行）。网页启动时取走，交给服务端写进 .cache。 */
        @JavascriptInterface
        public String getCrashLog() {
            return prefs().getString("crashLog", "");
        }
        @JavascriptInterface
        public void clearCrashLog() {
            prefs().edit().remove("crashLog").apply();
        }

        /** 网页里点「检查壳更新」。JavascriptInterface 跑在桥线程，弹框要回主线程。 */
        @JavascriptInterface
        public void checkUpdate() {
            ui.post(new Runnable() {
                @Override public void run() { Updater.check(MainActivity.this, false); }
            });
        }

        /** 当前壳版本，网页可以显示出来 */
        @JavascriptInterface
        public String shellVersion() {
            return Updater.current(MainActivity.this);
        }

        /** 网页点退出：本地曲库服务已经停了，这里停前台服务、关掉界面、再杀掉进程。
         *
         * finish() 只销毁界面，进程会留在系统的 cached 池里 —— 下次点图标复用同一个进程，
         * 已加载的旧 dex 原样接着跑。要真退出就必须 killProcess（0.1.13）。 */
        @JavascriptInterface
        public void exit() {
            ui.post(new Runnable() {
                @Override public void run() {
                    stopBeat();
                    try { stopService(new Intent(MainActivity.this, PlayerService.class)); }
                    catch (Throwable t) { Log.w(TAG, "停服务失败: " + t); }
                    try { finishAndRemoveTask(); } catch (Throwable t) { finish(); }
                    // 给 finishAndRemoveTask 的 binder 事务留一点时间，再收进程
                    ui.postDelayed(new Runnable() {
                        @Override public void run() { Process.killProcess(Process.myPid()); }
                    }, 250);
                }
            });
        }

        /** 设置里点「连接设置」：主动打开目录/端口配置页 */
        @JavascriptInterface
        public void openSetup() {
            ui.post(new Runnable() {
                @Override public void run() { showSetup("连接设置", null); }
            });
        }

        /** 错误页点了重试：存下新的目录/端口，重新走一遍启动流程 */
        @JavascriptInterface
        public void retry(final String dir, final String portStr) {
            int p;
            try { p = Integer.parseInt(portStr.trim()); } catch (Exception e) { p = DEF_PORT; }
            if (p < 1 || p > 65535) p = DEF_PORT;
            prefs().edit().putString("dir", dir.trim()).putInt("port", p).apply();
            Log.i(TAG, "重试 dir=" + dir + " port=" + p);
            // 换了配置，旧的「已在跑」判断作废，允许重新拉一次
            launching = false;
            showSplash();
            bootstrap();
        }

        /** 配置页点「返回曲库」：服务没动，直接重载回页面 */
        @JavascriptInterface
        public void backToPlayer() {
            ui.post(new Runnable() {
                @Override public void run() {
                    int p = prefs().getInt("port", DEF_PORT);
                    load(p);
                }
            });
        }
    }

    /** 申请 Termux 运行命令权限。已授权就不打扰，没授权就弹系统框。 */
    private void requestRunPermission() {
        if (checkSelfPermission(PERM_RUN) == PackageManager.PERMISSION_GRANTED) return;
        try {
            requestPermissions(new String[]{PERM_RUN}, REQ_RUN);
        } catch (Throwable t) {
            Log.w(TAG, "申请 RUN_COMMAND 失败: " + t);
        }
    }

    @Override
    public void onRequestPermissionsResult(int req, String[] perms, int[] grants) {
        super.onRequestPermissionsResult(req, perms, grants);
        if (req == REQ_RUN) {
            boolean ok = grants.length > 0 && grants[0] == PackageManager.PERMISSION_GRANTED;
            Log.i(TAG, "RUN_COMMAND 授权结果: " + ok);
            if (ok) {
                // 用户刚才在授权框上花的时间，bootstrap 那次可能已经失败；重来一遍
                launchWanted = true;
                launching = false;
                startTermuxIfNeeded();
            } else {
                fail("需要允许「通过 Termux 运行命令」才能拉起服务。");
            }
        }
    }

    private void ensureService() {
        if (PlayerService.get() != null) return;    // 已经在跑，别反复拉
        Intent i = new Intent(this, PlayerService.class);
        try {
            if (Build.VERSION.SDK_INT >= 26) startForegroundService(i);
            else startService(i);
        } catch (Throwable t) {
            // Android 12+ 在后台（锁屏后网页还在上报）不许起前台服务，抛异常会带崩进程
            Log.w(TAG, "起前台服务失败: " + t);
        }
    }

    /** 壳 -> 网页：执行播放控制。由 PlayerService 调用。 */
    static void runJs(final String js) {
        final WebView w = web;
        if (w == null) return;
        w.post(new Runnable() {
            @Override public void run() { w.evaluateJavascript(js, null); }
        });
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        if (intent == null) return;
        if (intent.getBooleanExtra("lyric", false)) {
            wantLyric = true;
            web.evaluateJavascript("typeof centerCur==='function' && centerCur()", null);
        }
        if (intent.getBooleanExtra("seek", false)) {
            seekPos = intent.getDoubleExtra("seekPos", -1);
            seekDur = intent.getDoubleExtra("seekDur", 0);
            showSeekDialog();
        }
        if (intent.getBooleanExtra("output", false)) openOutputSwitcher();
    }

    /** 通知卡进度条点进来：原生对话框拖到第几秒，确认后桥接网页 seekTo。
     *  RemoteViews 点击不回传坐标，只能这样绕，没法做成直接点哪跳哪。 */
    private void showSeekDialog() {
        final double pos = seekPos, dur = seekDur;
        seekPos = -1;   // 只弹一次
        if (pos < 0 || dur <= 0) return;
        final SeekBar bar = new SeekBar(this);
        bar.setMax(1000);
        bar.setProgress((int) (1000L * Math.max(0, Math.min(pos, dur)) / dur));
        final TextView label = new TextView(this);
        label.setTextSize(15);
        label.setPadding(24, 18, 24, 0);
        final Runnable upd = new Runnable() {
            @Override public void run() {
                int sec = (int) (dur * bar.getProgress() / 1000.0);
                label.setText("跳到 " + mmss(sec) + " / " + mmss((int) dur));
            }
        };
        bar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar s, int p, boolean fromUser) { upd.run(); }
            @Override public void onStartTrackingTouch(SeekBar s) { }
            @Override public void onStopTrackingTouch(SeekBar s) { }
        });
        upd.run();
        android.widget.LinearLayout box = new android.widget.LinearLayout(this);
        box.setOrientation(android.widget.LinearLayout.VERTICAL);
        box.addView(label);
        box.addView(bar);
        new AlertDialog.Builder(this)
                .setTitle("跳转播放位置")
                .setView(box)
                .setPositiveButton("跳转", new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int w) {
                        double sec = dur * bar.getProgress() / 1000.0;
                        runJs("window.__nativeCmd && window.__nativeCmd('seek'," + sec + ")");
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private static String mmss(int sec) {
        return String.format("%02d:%02d", sec / 60, sec % 60);
    }

    /** 系统媒体输出切换器（蓝牙耳机/扬声器）。找不到系统组件就退回蓝牙设置。 */
    private void openOutputSwitcher() {
        Intent i = new Intent("com.android.settings.panel.action.MEDIA_OUTPUT")
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                .putExtra("com.android.settings.panel.extra.PACKAGE_NAME", getPackageName());
        try {
            for (android.content.pm.ResolveInfo r : getPackageManager().queryIntentActivities(i, 0)) {
                android.content.pm.ApplicationInfo ai =
                        (r.activityInfo == null) ? null : r.activityInfo.applicationInfo;
                if (ai == null) continue;
                int sys = android.content.pm.ApplicationInfo.FLAG_SYSTEM
                        | android.content.pm.ApplicationInfo.FLAG_UPDATED_SYSTEM_APP;
                if ((ai.flags & sys) != 0) {
                    i.setComponent(new ComponentName(r.activityInfo.packageName, r.activityInfo.name));
                    startActivity(i);
                    return;
                }
            }
        } catch (Throwable ignore) { }
        try {
            startActivity(new Intent(android.provider.Settings.ACTION_BLUETOOTH_SETTINGS)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        } catch (Throwable t) {
            Log.w(TAG, "输出设置打不开: " + t);
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        resumed = true;
        // bootstrap 可能先于 onResume 扫完并 post 了任务；到这里界面已前台，补一次触发
        startTermuxIfNeeded();

        // 关键：bootstrap 只在 onCreate 跑一次。用户退出到后台、进程没被杀、
        // 期间 Termux 里 Ctrl+C 把服务弄死，再点图标进来时 bootstrap 不会重跑，
        // launchWanted 也是 false —— 于是永远不拉服务。每次回前台自己探一次。
        new Thread(new Runnable() {
            @Override public void run() {
                int p = prefs().getInt("port", DEF_PORT);
                if (alive(p)) return;                 // 服务好好的，别动页面
                launchWanted = true;
                ui.post(new Runnable() {
                    @Override public void run() { startTermuxIfNeeded(); }
                });
            }
        }, "resume-probe").start();

        startBeat();   // 前台待着的时候也别让服务死得无声无息
    }

    @Override
    protected void onPause() {
        resumed = false;
        stopBeat();
        super.onPause();
    }

    /**
     * 返回键：只关一层浮层，关完就停 —— 不退后台、不回桌面。
     * 关掉浮层界面自然会变（浮层消失），但 app 留在前台原界面。
     * 「退出」是另一回事——设置里那个退出按钮才停服务+关应用。
     *
     * 壳只发一次 JS 给网页，网页自己判断关哪一层；壳完全不插手后续动作，
     * 不再回执、不再超时兜底 moveTaskToBack，也不 override onBackPressed（避免双触发）。
     */
    private void handleBack() {
        final WebView w = web;
        if (w == null) return;
        try { w.evaluateJavascript("window.__nativeBack && window.__nativeBack()", null); }
        catch (Throwable t) { /* 什么都不做：返回键只关浮层，不该动界面 */ }
    }

    @Override
    public boolean onKeyDown(int code, KeyEvent e) {
        if (code == KeyEvent.KEYCODE_BACK) {
            handleBack();
            return true;
        }
        return super.onKeyDown(code, e);
    }
    // 不 override onBackPressed：植物斗争也没 override，只靠 onKeyDown 同步处理。
    // 两边都 override 会在部分机型上双触发（一次关浮层、一次退后台）。

    @Override
    protected void onDestroy() {
        stopBeat();
        inst = null;
        super.onDestroy();
    }
}
