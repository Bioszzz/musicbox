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
import android.webkit.RenderProcessGoneDetail;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.Socket;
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

    /* ---- 高级设置（0.1.21 起）----
     * 只放「有代价、不是人人都需要」的开关。没代价的修复直接做，不占这里的位置。
     * 值都存 SharedPreferences，装新 APK 不清（只有卸载才清）。 */
    /** 发起服务前先把 Termux 切到前台。默认开：只在「服务没跑、要拉起」时闪一下，
     *  不影响服务常驻的机器。详见 bringTermuxFront() 的注释。 */
    static final String P_TERMUX_FRONT = "adv.termuxFront";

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
    /** Termux 包名。manifest 的 <queries> 里声明过，才拿得到它的 launch intent。 */
    static final String TERMUX_PKG  = "com.termux";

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

    /** WebView 渲染进程被系统收走时的重建计数：30 秒内连着崩就别无限重建。 */
    private long lastGoneAt = 0;
    private int goneCount = 0;

    /** 刚装过新 APK。
     *  装 APK 只杀壳，`setsid` 出去的 python 完全不受影响 —— 它还在跑**旧的
     *  lrc_ui.py**，而页面就是 python 发的。于是新壳配旧页面，一堆毛病全回来了：
     *    点歌换不掉（旧页面 fetch 失败没容错）、⟳ 一探就判死（旧页面没有页面自检）、
     *    检查更新慢（同一时刻服务正被换出）。
     *  等哪次 Termux 被系统清掉、服务被迫重启，代码才变新 —— 所以「过一会儿自己好了」。
     *  这个标志就是为这件事：版本变了 ⇒ 这次启动先清掉旧服务，再拉新的。 */
    private volatile boolean freshService = false;

    private int appVersionCode() {
        try {
            return getPackageManager().getPackageInfo(getPackageName(), 0).versionCode;
        } catch (Throwable t) { return -1; }
    }

    /* ---- 没有心跳（0.1.14 起） ----
     * 0.1.13 试过「前台每 25s 探一次，死了自动重拉」。实测下来这套机制在
     * swap 吃紧的机器上必然误判：探活只给 2 秒（500ms 连接 + 1500ms 读），
     * 而 python 一被换出、或点更新时 fork 出 git，2 秒内都回不了话。判死后
     * 又没查端口，直接重拉 —— 老服务明明占着 8000，新 python 必然
     * 「Address already in use」秒退（server.log 里 23 条 exit=1 全是这么来的），
     * 每次还顺手 reload 页面，把用户正在做的事（比如点更新）打断。
     *
     * 现在改成：壳只管「启动时探一次 + 起服务」，存活判断交给用户 ——
     * 页面右上角有个 ⟳，点一下才探、才拉（Bridge.reconnect）。 */

    @SuppressLint({"SetJavaScriptEnabled", "AddJavascriptInterface"})
    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        CrashHandler.install(this);
        // 装完新 APK、系统却没杀掉旧进程时（华为 AMS 漏杀过），内存里跑的还是旧代码：
        // 页面是新的、壳是旧的，桥方法对不上就崩。这里先自杀换一次代码，再正常启动。
        if (staleCodeCheck()) return;
        inst = this;
        loadWebLog();          // 接上上次没交出去的网页日志
        ensureStorage();       // 没有「所有文件访问」就跳一次设置页（native.log 要用）

        // 版本号变了 = 刚装过新壳。旧 python 里跑的还是旧页面，必须换掉。
        int code = appVersionCode(), seen = prefs().getInt("lastCode", 0);
        if (code > 0 && seen != code) {
            prefs().edit().putInt("lastCode", code).apply();
            freshService = true;
            Log.i(TAG, "版本 " + seen + " -> " + code + "，本次启动要清掉旧服务");
        }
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

            /* WebView 的渲染进程被系统收走（swap 吃紧时 iAware 清场就会这样）。
             * 以前这里什么都没写：渲染进程一死，页面就僵在那儿，看着像「服务死了」，
             * 可点 ⟳ 又探得出服务正常 —— 两条路各说各话，最难查的一种状态。
             *
             * 必须返回 true 表示自己处理；返回 false 或者干脆不重写，系统会把整个
             * App 一起杀掉。重建只能走 recreate()：这个 WebView 实例已经废了，
             * 在上面调任何方法都会抛异常。 */
            @Override
            public boolean onRenderProcessGone(WebView v, RenderProcessGoneDetail d) {
                boolean crash = (d != null) && d.didCrash();
                long now = SystemClock.elapsedRealtime();
                if (now - lastGoneAt > 30000L) goneCount = 0;
                lastGoneAt = now;
                goneCount++;
                appendWebLog("[壳] WebView 渲染进程没了 didCrash=" + crash
                        + " fd=" + fdCount() + " 30 秒内第 " + goneCount + " 次");
                if (goneCount > 3) {
                    fail("页面渲染进程反复被系统收走（30 秒内 " + goneCount
                            + " 次）。点重试再来一次。");
                    return true;
                }
                ui.post(new Runnable() {
                    @Override public void run() {
                        try { recreate(); } catch (Throwable t) { fail("页面重建失败：" + t); }
                    }
                });
                return true;
            }

            /* 主文档加载失败（服务没起来、或者壳刚拉 Termux 还没就绪）。只记一笔，
             * 不自己 reload —— 服务真没起来的话 reload 会无限循环。 */
            @Override
            public void onReceivedError(WebView v, WebResourceRequest req, WebResourceError e) {
                if (req == null || !req.isForMainFrame()) return;   // 子资源失败交给页面自己兜
                appendWebLog("[壳] 页面加载失败 " + (e == null ? "?"
                        : (e.getErrorCode() + " " + e.getDescription())));
            }

            @Override
            @SuppressWarnings("deprecation")
            public void onReceivedError(WebView v, int code, String desc, String url) {
                appendWebLog("[壳] 页面加载失败（旧接口）" + code + " " + desc);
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

                // 0) 刚装过新 APK：**不能**去探活。探到的一定是升级前那个跑旧代码的
                //    python，连上去就等于新壳配旧页面。直接清旧服务、拉新的。
                if (freshService) {
                    Log.i(TAG, "升级后首次启动：跳过探活，清掉旧服务再拉新的");
                    splashMsg("升级完成，正在重启曲库服务…");
                    launchWanted = true;
                    ui.post(new Runnable() {
                        @Override public void run() { startTermuxIfNeeded(); }
                    });
                    return;
                }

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
                // 等界面的这一会儿，服务可能已经被用户手工起好了，再探一次。
                // 升级后那次**不能探** —— 探到的准是跑旧代码的那个，连上去就白升级了。
                if (!freshService && alive(wantPort)) { launching = false; load(wantPort); return; }
                // 升级后：先请旧服务自己退（能优雅退最好）；它要是已经卡死，
                // 下面的 launchTermux 会带 pkill 兜底。
                if (freshService) quitOld(wantPort);

                Log.i(TAG, "调 Termux 启动服务：" + dir + " @" + wantPort);
                splashMsg("正在让 Termux 启动服务…");

                // 0.1.21：先切 Termux 前台，让服务生在不被冻结的组（高级设置可关）。
                boolean fronted = false;
                if (prefs().getBoolean(P_TERMUX_FRONT, true)) {
                    fronted = bringTermuxFront();
                    Log.i(TAG, "切 Termux 前台：" + (fronted ? "成功，等窗口切换" : "失败/跳过"));
                    // startActivity 是异步的，窗口真切过去要一会儿。
                    // 900ms 是估的：太短等于没切，太长让人干等。
                    if (fronted) sleep(900);
                }

                boolean sent = false;
                // startService 偶发被后台限制拦一次，退避重试 3 次
                for (int k = 0; k < 3; k++) {
                    sent = launchTermux(dir, wantPort);
                    if (sent) break;
                    Log.w(TAG, "第 " + (k + 1) + " 次调 Termux 失败，退避重试");
                    sleep(400);
                }
                if (!sent) {
                    // 界面这会儿在 Termux 上，先切回来再报错，不然用户对着终端不知道发生了什么
                    if (fronted) { sleep(150); backToSelf(); }
                    launching = false;
                    fail("调不起 Termux。" + (lastLaunchErr.isEmpty() ? "" : "（" + lastLaunchErr + "）"));
                    return;
                }

                // 命令已发（带 & 立刻返回），马上切回来 —— 别让用户盯着 Termux 终端
                if (fronted) { sleep(250); backToSelf(); }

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
    /** 升级后请旧服务自己退。它要是已经卡死（这正是常见情况），1.5 秒内就放弃，
     *  由 launchTermux 里那句 pkill 兜底。两条一起上，因为「卡住不回话」和
     *  「能回话但代码是旧的」恰好都出现过。 */
    private void quitOld(int port) {
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL("http://127.0.0.1:" + port + "/api/quit").openConnection();
            c.setRequestMethod("POST");
            c.setDoOutput(true);
            c.setConnectTimeout(800);
            c.setReadTimeout(1200);
            c.getOutputStream().write("{}".getBytes("UTF-8"));
            c.getResponseCode();
            Log.i(TAG, "旧服务接受了退出请求，等它收尾");
            sleep(600);
        } catch (Throwable t) {
            Log.i(TAG, "旧服务没应答退出请求（大概卡着），交给 pkill: " + t);
        } finally {
            if (c != null) try { c.disconnect(); } catch (Throwable ignored) { }
        }
    }

    /* ==================== 让服务生在「不被冻结」的分组里（0.1.21） ====================
     *
     * 故障链：华为的后台冻结（SIGSTOP）撞上进程正阻塞在 FUSE（/storage/emulated/0）
     * 的 I/O 上 → 内核 D 状态（不可中断）→ 信号发不进去、解冻也解不了 = 永久假死。
     * 表现：accept 循环停住，backlog（默认 5）堆满后新 SYN 被丢，页面所有 fetch
     * 失败，界面停在旧内容（打开 A 显示 B 的歌词）。
     *
     * 现场实测到的差别（同一次故障里）：
     *     壳拉起的 python  →  7:freezer:/Group_2758495886   ← 落进会被冻结的组
     *     手动起的 python  →  7:freezer:/                   ← 根组，系统不碰
     * 怀疑决定因素是「进程诞生那一刻 Termux 在前台还是后台」：壳在后台唤起服务，
     * Termux 也在后台，fork 出来的服务就继承了可冻结的组；用户自己在 Termux 里敲，
     * Termux 是前台，落根组，之后系统就不动它了。这也对上「没壳那阵子从没出过事」。
     *
     * 所以这里赌一把：发 RUN_COMMAND 之前先把 Termux 拉到前台，让它此刻算
     * 「前台应用」，fork 出的服务更有机会落在根组。代价是屏幕闪一下 Termux，
     * 所以只做成高级设置里的开关（P_TERMUX_FRONT），别的机器可以关掉。
     *
     * 注意这只是「更可能」，不是确定 —— 验证办法很直接：装完拔电冷启动一次，
     * SSH 看 cat /proc/$(cat 曲库/.cache/server.pid)/cgroup 是 / 还是 /Group_xxx。
     */

    /** 把 Termux 拉到前台。false = 没装 / 拉不动，直接跳过，不影响原来的流程。 */
    private boolean bringTermuxFront() {
        Intent li;
        try { li = getPackageManager().getLaunchIntentForPackage(TERMUX_PKG); }
        catch (Throwable t) { Log.w(TAG, "查 Termux 启动入口失败: " + t); return false; }
        if (li == null) { Log.w(TAG, "找不到 Termux（没装？），跳过切前台"); return false; }
        li.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                | Intent.FLAG_ACTIVITY_NO_ANIMATION
                | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);

        final boolean[] ok = {false};
        final CountDownLatch d = new CountDownLatch(1);
        ui.post(new Runnable() {
            @Override public void run() {
                try { startActivity(li); ok[0] = true; }
                catch (Throwable t) { Log.e(TAG, "拉 Termux 前台失败: " + t); }
                d.countDown();
            }
        });
        try { d.await(3, TimeUnit.SECONDS); } catch (InterruptedException ignored) { }
        return ok[0];
    }

    /** 服务拉起来之后把壳切回来。singleTask + REORDER_TO_FRONT 复用同一个实例，
     *  不重建 Activity、不重载页面。 */
    private void backToSelf() {
        ui.post(new Runnable() {
            @Override public void run() {
                try {
                    startActivity(new Intent(MainActivity.this, MainActivity.class)
                            .addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
                                    | Intent.FLAG_ACTIVITY_NO_ANIMATION));
                } catch (Throwable t) { Log.w(TAG, "切回壳失败: " + t); }
            }
        });
    }

    private boolean launchTermux(String dir, int port) {
        // 升级后第一次启动：先把旧 python 杀掉再起，别让新壳继续喂旧页面。
        // 三条路按可靠性排：① 按 server.pid 精确 kill（启动脚本会写这个文件）；
        // ② pkill -f 兜底（Termux 不一定装 procps，找不到就算了）；
        // ③ 之前已经试过 POST /api/quit 请它自己退。
        // 正则写 `[l]rc_ui` 不是 `lrc_ui`：pkill -f 会匹配到它自己的命令行，
        // 直接写 lrc_ui 会把正在执行这条命令的 shell 一起杀掉（老坑）。
        String fresh = freshService
                ? "p=$(cat 曲库/.cache/server.pid 2>/dev/null); "
                  + "if [ -n \"$p\" ] && [ -r \"/proc/$p/cmdline\" ]; then "
                  + "kill \"$p\" 2>/dev/null; sleep 1; kill -9 \"$p\" 2>/dev/null; fi; "
                  + "pkill -f '[l]rc_ui\\.py' 2>/dev/null; sleep 1; "
                : "";
        // setsid 让服务脱离 Termux 的会话进程组；Termux 的 toybox 自带。
        // 万一没有 setsid，退回 nohup + &，至少不会因为找不到命令而完全起不来。
        String cmd = "cd '" + dir.replace("'", "'\\''") + "'; "
                   + fresh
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

    /** 重连时用：优先打轻量的 /api/ping；不认这个路由的老服务退回读首页。 */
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

    /** 端口上有没有人 listen。比 HTTP 探活可靠：服务忙到没法回 HTTP 时，端口照样是开的。 */
    static boolean portOpen(int port) {
        Socket s = null;
        try {
            s = new Socket();
            s.connect(new InetSocketAddress("127.0.0.1", port), 400);
            return true;
        } catch (Throwable t) {
            return false;
        } finally {
            if (s != null) try { s.close(); } catch (Throwable ignored) { }
        }
    }

    private void load(final int port) {
        freshService = false;      // 新服务已经在应答了，这次升级的清理到此为止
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

    /** 「所有文件访问」那把钥匙：壳要往 曲库/.cache 写 native.log 就得先有它。
     *  Android 11+ 是分区存储，WRITE_EXTERNAL_STORAGE 已经写不了共享目录，
     *  只有 MANAGE_EXTERNAL_STORAGE（设置里叫「所有文件访问」）能写任意路径。
     *  没开就跳一次设置页；用户不开也不影响用，nlog 会自动退回内存缓冲。 */
    private void ensureStorage() {
        try {
            if (Build.VERSION.SDK_INT >= 30) {
                if (android.os.Environment.isExternalStorageManager()) return;
                Intent i = new Intent(
                        android.provider.Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                        android.net.Uri.parse("package:" + getPackageName()));
                startActivity(i);
            } else if (Build.VERSION.SDK_INT >= 23) {
                if (checkSelfPermission(android.Manifest.permission.WRITE_EXTERNAL_STORAGE)
                        == PackageManager.PERMISSION_GRANTED) return;
                requestPermissions(
                        new String[]{android.Manifest.permission.WRITE_EXTERNAL_STORAGE}, 91);
            }
        } catch (Throwable t) {
            // 个别 ROM 没有这个设置页：不跳也行，日志退回内存那条路
            Log.w(TAG, "申请存储权限失败: " + t);
        }
    }

    /** 给 PlayerService.nlog 的退路：没有存储权限时，日志先进内存缓冲，
     *  等页面连上服务再经 /api/crash 落到 曲库/.cache —— 总比什么都没留下强。 */
    static void logToBuf(String msg) {
        MainActivity a = inst;
        if (a != null) a.appendWebLog(msg);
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
          + "<button onclick='NativeBridge.openAdv()' "
          + "style='background:#2a2a2a;margin-top:8px'>高级设置</button>"
          + (why == null
                ? "<button onclick='NativeBridge.backToPlayer()' "
                  + "style='background:#2a2a2a;margin-top:8px'>返回曲库</button>"
                : "")
          + "</div>"
          + "<script>function go(){NativeBridge.retry(document.getElementById('dir').value,"
          + "document.getElementById('port').value)}</script>";

        web.loadDataWithBaseURL(null, html, "text/html", "UTF-8", null);
    }

    /**
     * 高级设置页（0.1.21 起）。
     * 只收「有代价、不是人人需要」的开关 —— 没代价的修复直接做，不占这里的位置。
     * 以后再有同类开关，照这个 .box/.row 结构往下加一段就行。
     */
    private void showAdv() {
        SharedPreferences sp = prefs();
        boolean front = sp.getBoolean(P_TERMUX_FRONT, true);

        String html =
            "<!doctype html><meta name=viewport content='width=device-width,initial-scale=1'>"
          + "<style>"
          + "body{background:#141414;color:#d8d8d8;font:15px/1.75 system-ui;margin:0;padding:22px}"
          + "h2{font-size:19px;margin:0 0 6px}"
          + ".sub{color:#8a8a8a;font-size:13px;margin:0 0 18px}"
          + ".box{background:#1d1d1d;border:1px solid #2c2c2c;border-radius:10px;"
          + "padding:14px;margin:0 0 16px}"
          + ".row{display:flex;gap:14px;align-items:flex-start}"
          + ".row span{flex:1 1 auto}"
          + ".row b{display:block;font-size:15px;color:#e8e8e8;margin:0 0 6px}"
          + ".row em{display:block;font-size:12.5px;line-height:1.7;color:#8a8a8a;font-style:normal}"
          + "input[type=checkbox]{appearance:none;flex:0 0 auto;width:46px;height:27px;"
          + "border-radius:14px;background:#3a3a3a;position:relative;margin:2px 0 0;"
          + "transition:background .15s}"
          + "input[type=checkbox]::after{content:'';position:absolute;top:3px;left:3px;"
          + "width:21px;height:21px;border-radius:50%;background:#e8e8e8;transition:left .15s}"
          + "input[type=checkbox]:checked{background:#2f6fe0}"
          + "input[type=checkbox]:checked::after{left:22px}"
          + "button{width:100%;margin-top:8px;background:#2a2a2a;border:0;color:#fff;"
          + "padding:13px;border-radius:9px;font-size:16px}"
          + "#tip{color:#7fb2e8;font-size:12.5px;height:18px;margin:8px 0 0}"
          + "</style>"
          + "<h2>高级设置</h2>"
          + "<p class=sub>这里只放有代价的开关。没代价的修复直接做，不用来这儿。</p>"

          + "<div class=box><label class=row><span>"
          + "<b>先把 Termux 切到前台</b>"
          + "<em>壳要拉起服务时，先闪一下 Termux 界面。"
          + "原因：壳在后台唤起服务，服务会落进系统「可冻结」的进程组；"
          + "一旦被冻住又正好卡在存储读写上，就永久假死 —— 点歌换不掉、"
          + "进度条不动、重试才通。先切前台能让它落进不被冻结的组。<br>"
          + "只在「服务没在跑、需要拉起」时闪一下；服务一直活着就不触发。"
          + "别的手机没这毛病，可以关掉。</em></span>"
          + "<input type=checkbox id=front " + (front ? "checked" : "")
          + " onchange=\"NativeBridge.advSet('termuxFront',this.checked)\"></label></div>"

          + "<button onclick='NativeBridge.openSetup()'>连接设置</button>"
          + "<button onclick='NativeBridge.backToPlayer()'>返回曲库</button>"
          + "<p id=tip></p>"
          + "<script>function tip(s){var e=document.getElementById('tip');"
          + "e.textContent=s;setTimeout(function(){e.textContent=''},1600)}</script>";

        web.loadDataWithBaseURL(null, html, "text/html", "UTF-8", null);
    }

    private static String esc(String s) {
        return s == null ? "" : s.replace("&", "&amp;").replace("<", "&lt;")
                                .replace(">", "&gt;").replace("'", "&#39;");
    }

    /* ==================== 网页桥 ==================== */

    /* ---- 网页日志攒着，等能连上再交给服务写 .cache（0.1.15） ----
     * 壳写不了 /storage/emulated/0（分区 + 权限），只写 logcat 又等于没写 ——
     * 用户看不见，还得插着 adb 才能读。所以走项目里已有的那条路：
     *   壳先攒着 -> 页面能连上服务时来取走 -> POST /api/crash -> 服务写 曲库/.cache/
     * 故障期间页面取不走，日志就一直攒着，不丢。
     * 另外内存里这份在 onPause 落一次到本地配置，壳被系统直接收走也能接上。 */
    private final Object webLogLock = new Object();
    private final ArrayList<String> webLogBuf = new ArrayList<String>();
    static final int WEBLOG_MAX = 400;            // 条数上限，超了丢最老的
    static final int WEBLOG_MAX_CHARS = 60000;    // 单次取走的字节上限

    private static String nowStamp() {
        return new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss",
                java.util.Locale.US).format(new java.util.Date());
    }

    /** 记一条网页侧日志。桥线程和主线程都会写，加锁。 */
    private void appendWebLog(String msg) {
        if (msg == null || msg.isEmpty()) return;
        String line = "[" + nowStamp() + "] " + msg;
        synchronized (webLogLock) {
            webLogBuf.add(line);
            while (webLogBuf.size() > WEBLOG_MAX) webLogBuf.remove(0);
        }
    }

    /** 壳可能被系统直接收走，内存这份要落进本地配置，下次起来接着攒。 */
    private void saveWebLog() {
        synchronized (webLogLock) {
            if (webLogBuf.isEmpty()) return;
            StringBuilder sb = new StringBuilder();
            for (String s : webLogBuf) sb.append(s).append('\n');
            prefs().edit().putString("webLog", sb.toString()).apply();
        }
    }

    private void loadWebLog() {
        String s = prefs().getString("webLog", "");
        if (s == null || s.isEmpty()) return;
        synchronized (webLogLock) {
            webLogBuf.clear();
            for (String ln : s.split("\n")) if (!ln.isEmpty()) webLogBuf.add(ln);
            while (webLogBuf.size() > WEBLOG_MAX) webLogBuf.remove(0);
        }
    }

    /** 本进程打开的文件 / socket 数。一路涨到几千就是泄漏，WebView 新连接会建不起来。 */
    static int fdCount() {
        try {
            String[] a = new File("/proc/self/fd").list();
            return a == null ? -1 : a.length;
        } catch (Throwable t) {
            return -1;
        }
    }

    /**
     * 曲库服务进程现在处于哪个状态（R/S/D/T/Z）。读不到返回 null。
     *
     * 只为一件事：`D` 是不可中断的等待，意味着进程卡在内核 I/O 里 —— 这种状态
     * 下 SIGSTOP 打不进去、解冻也解不了，重载页面救不回来，只能退出重开。
     * 所以 ⟳ 遇到「端口开着但 HTTP 不回」时先看一眼状态，是 D 就别白费力气重载。
     *
     * 两个前提都可能不成立，所以全程吞异常：server.pid 是服务写的（可能刚被删），
     * /proc/<别人的 pid>/stat 在有些机型被 hidepid 挡着。
     */
    String procState() {
        try {
            String dir = prefs().getString("dir", DEF_DIR);
            java.io.BufferedReader pr = new java.io.BufferedReader(
                    new java.io.FileReader(new File(dir, "曲库/.cache/server.pid")));
            String pid;
            try { pid = pr.readLine(); } finally { pr.close(); }
            if (pid == null || pid.trim().isEmpty()) return null;

            java.io.BufferedReader sr = new java.io.BufferedReader(
                    new java.io.FileReader("/proc/" + pid.trim() + "/stat"));
            String line;
            try { line = sr.readLine(); } finally { sr.close(); }
            if (line == null) return null;
            // 格式：pid (comm) S ppid ...  —— comm 里可能有空格和括号，从最后一个 ')' 切
            int p = line.lastIndexOf(')');
            if (p < 0 || p + 2 >= line.length()) return null;
            String rest = line.substring(p + 2).trim();
            int sp = rest.indexOf(' ');
            String st = sp < 0 ? rest : rest.substring(0, sp);
            return st.isEmpty() ? null : st;
        } catch (Throwable t) {
            return null;
        }
    }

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

        /** 网页侧的日志。早先只往 logcat 打一行就算了，用户根本看不到。
         *  现在攒进缓冲区，等页面能连上服务时由 takeLog() 取走、落到 曲库/.cache。 */
        @JavascriptInterface
        public void log(final String msg) {
            appendWebLog("web: " + msg);
        }

        /** 网页执行完一条通知栏指令后的回执。服务那边把它和「收到/发出」写进
         *  .cache/native.log —— 有收到没回执 = 指令没进网页；有回执但状态还是
         *  僵的 = 网页执行了、媒体管线死了。 */
        @JavascriptInterface
        public void ack(final String action, final String detail) {
            try { PlayerService.ack(action, detail); } catch (Throwable t) { }
        }

        /** 页面来取走攒下的日志，取完清空（连本地配置那份一起清）。
         *  页面拿不到服务（网络不通）时不该来取 —— 否则日志白清空，所以页面那边
         *  先自己 ping 一次，通了才调这里。 */
        @JavascriptInterface
        public String takeLog() {
            synchronized (webLogLock) {
                if (webLogBuf.isEmpty()) return "";
                StringBuilder sb = new StringBuilder();
                for (String s : webLogBuf) {
                    if (sb.length() + s.length() + 1 > WEBLOG_MAX_CHARS) break;
                    sb.append(s).append('\n');
                }
                webLogBuf.clear();
                prefs().edit().remove("webLog").apply();
                return sb.toString();
            }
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

        /** 连接设置里点「高级设置」 */
        @JavascriptInterface
        public void openAdv() {
            ui.post(new Runnable() {
                @Override public void run() { showAdv(); }
            });
        }

        /** 高级设置的开关。key 走白名单，只认登记过的 —— 免得网页随手写进别的键。
         *  改完立刻生效：下发服务时才读 prefs，不用重启壳。 */
        @JavascriptInterface
        public void advSet(final String key, final boolean on) {
            if ("termuxFront".equals(key)) {
                prefs().edit().putBoolean(P_TERMUX_FRONT, on).apply();
            } else {
                Log.w(TAG, "未知的高级设置项：" + key);
                return;
            }
            Log.i(TAG, "高级设置 " + key + "=" + on);
            ui.post(new Runnable() {
                @Override public void run() {
                    if (web != null) web.evaluateJavascript("tip('已保存')", null);
                }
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

        /**
         * 网页右上角的 ⟳：用户主动要一次重连。壳不再自己判活 —— 0.1.14 去掉心跳和
         * onResume 探活，就是因为它们「2 秒没回话就判死」在 swap 吃紧的机器上必然误判：
         * 点更新时 python 一 fork git，探活就超时，于是白拉一个 python（8000 被老服务
         * 占着，新进程 Address already in use 秒退）并顺手 reload 页面，把用户正在等的
         * 请求掐断（server.log 里 23 条启动、22 条 exit=1 全是这么来的）。
         *
         * 现在把「要不要重连」交给用户，点一下才做。
         *
         * 0.1.15 起页面会先自己 fetch 一次 /api/ping，把结果当 pageState 传进来 ——
         * 那条走的是 WebView 的网络栈，跟壳这边用 HttpURLConnection 探活是两条路。
         * 两条路对不上就说明问题在 WebView 那边，光看壳的探测会误报成「服务正常」。
         *
         * 判定：
         *   壳通 + 页面通          → 服务正常，什么都不动
         *   壳通 + 页面不通        → WebView 的网络栈坏了，重载页面重建连接（stale）
         *   壳不通 + 端口没人听    → 服务真没了，拉 Termux（gone）
         *   壳不通 + 端口开着      → 进程卡住，重载页面（hung）
         */
        @JavascriptInterface
        public void reconnect() {
            reconnectWith(null);            // 老页面不会自检，按壳的结果为准
        }

        /** 新页面（0.1.15 起）先用自己的一次 fetch 探过，再把结果带进来。
         *  pageState：page-ok / page-dead / null（老页面没这个能力）。
         *  单独起个名字而不是重载 reconnect() —— WebView 的桥对同名重载方法
         *  匹配不可靠，宁可多一个方法名也别赌。 */
        @JavascriptInterface
        public void reconnectWith(final String pageState) {
            final boolean pageOk = "page-ok".equals(pageState);
            final boolean pageKnown = pageOk || "page-dead".equals(pageState);
            new Thread(new Runnable() {
                @Override public void run() {
                    final int port = prefs().getInt("port", DEF_PORT);
                    final boolean httpOk = ping(port);
                    final boolean portOk = httpOk || portOpen(port);
                    // 只在「端口开着但不回话」时才值得去看进程状态，那正是卡住的形态
                    final String pst = (!httpOk && portOk) ? procState() : null;
                    final String kind, msg;
                    if (httpOk && (pageOk || !pageKnown)) {
                        kind = "ok";
                        msg = "服务正常";
                    } else if (httpOk) {
                        // 壳探得通、页面自己 fetch 不通 —— 问题在 WebView 的网络栈，
                        // 重载页面才能重建连接。以前这种情况会被误报成「服务正常」。
                        kind = "stale";
                        msg = "页面网络坏了，正在重载";
                        load(port);
                    } else if (!portOk) {
                        kind = "gone";
                        msg = "服务已停，正在拉起 Termux";
                        launching = false;
                        launchWanted = true;
                        startTermuxIfNeeded();     // 起来后它自己 load()，页面会重载
                    } else if ("D".equals(pst)) {
                        // D = 不可中断的内核等待：进程卡在存储 I/O 里被冻住了，
                        // 信号进不去、解冻也解不了。重载页面一样连不上，只会把提示冲掉，
                        // 所以这一档什么都不做，只告诉用户唯一有效的出路。
                        kind = "frozen";
                        msg = "服务卡在系统冻结里了（进程 D），退出重开才能恢复";
                    } else {
                        kind = "hung";
                        msg = "服务没回话，已重载页面";
                        load(port);
                    }
                    // 这一行就是下次排查的证词：两条路各是什么结果、壳开了多少 fd、
                    // 最后判成了哪一档。落进 曲库/.cache/crash.log。
                    appendWebLog("[壳] 重连 页面=" + (pageKnown ? (pageOk ? "通" : "不通") : "老页面没报")
                            + " 壳探活=" + (httpOk ? "通" : "不通")
                            + " 端口=" + (portOk ? "开着" : "没人听")
                            + " 进程=" + (pst == null ? "?" : pst)
                            + " fd=" + fdCount() + " 线程=" + Thread.activeCount()
                            + " → " + kind);
                    ui.post(new Runnable() {
                        @Override public void run() {
                            runJs("window.__reconnectResult&&window.__reconnectResult('"
                                  + kind + "','" + msg + "')");
                        }
                    });
                }
            }, "reconnect").start();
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

    /** 网页对象还在不在。写进通知按钮的日志：没了 runJs 就是空转，页面收不到任何指令。 */
    static boolean hasWeb() { return web != null; }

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

        // 这里原来还有一个 "resume-probe"：每次回前台 alive() 探一次，探不通就重拉。
        // 0.1.14 去掉了 —— 它跟心跳是同一个毛病（2 秒没回话就判死），切一次后台
        // 再回来就可能白拉一次、顺手 reload 页面。现在回前台什么都不做：
        // 服务要是真断了，页面上的 fetch 会失败并提示「点右上角 ⟳」，由用户决定何时重连。
    }

    @Override
    protected void onPause() {
        resumed = false;
        saveWebLog();          // 内存这份落一次盘，进程被系统收走也不丢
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
        inst = null;
        super.onDestroy();
    }
}
