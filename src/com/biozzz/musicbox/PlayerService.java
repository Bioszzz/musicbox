package com.biozzz.musicbox;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.Path;
import android.content.SharedPreferences;
import android.graphics.drawable.Icon;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.media.MediaMetadata;
import android.media.MediaPlayer;
import android.media.session.MediaSession;
import android.media.session.PlaybackState;
import android.os.Build;
import android.os.IBinder;
import android.util.Log;
import android.util.TypedValue;
import android.widget.RemoteViews;
import org.json.JSONObject;

/**
 * 前台服务：持有一个原生 MediaSession + 自己画的媒体通知卡片。
 * 系统看到这个会话，才会在通知栏/锁屏显示卡片，蓝牙耳机按键也才会派发过来。
 *
 * 声音不在这里放——播放仍在 WebView 的 <audio>。本服务只做“冒充播放器”：
 * 收到按键 -> 通过 MainActivity.runJs 指挥网页；网页状态变化 -> 这里更新卡片。
 *
 * 卡片不用系统的 MediaStyle 模板：那个模板不渲染进度条。自己用 RemoteViews
 * 画收起态/展开态两张布局，才能像 QQ 音乐那样显示时间轴走进度。
 */
public class PlayerService extends Service {

    static final String TAG = "MusicBox";
    /** 通道 id 带 v2：旧版是 IMPORTANCE_LOW，系统归到「其他(静默)」，锁屏不显示。
     *  channel 的重要性一旦建好就只能由用户改，代码改不动，所以只能换 id 重建。 */
    static final String CH = "playback_v2";
    static final String CH_OLD = "playback";
    static final int NID = 1001;

    private static PlayerService inst;

    /* ===== 通知栏按钮的证词（0.1.18） =====
     * 按钮由系统派发到本服务，指令再由 runJs 送进网页。中间任何一段断了，
     * 用户看到的现象都一模一样：「点了没反应」。所以每次点击记三行：
     *   收到 xxx / 发出 xxx web=在|没了 / 回执 xxx（没有回执就是没进网页）
     * 三条一对，就能分开「指令没进网页」和「网页执行了但媒体管线死了」。
     * 只在按键时写，不做定时刷盘；一次点击最多三四行，FUSE 写一行的开销可以忽略。 */
    static void nlog(String line) {
        final String s = new java.text.SimpleDateFormat("MM-dd HH:mm:ss.SSS",
                java.util.Locale.US).format(new java.util.Date()) + " " + line + "\n";
        PlayerService svc = inst;
        final String dir = svc == null ? "/storage/emulated/0/我的工具/music"
                : svc.getSharedPreferences("musicbox", MODE_PRIVATE)
                     .getString("dir", "/storage/emulated/0/我的工具/music");
        new Thread(new Runnable() {
            @Override public void run() {
                java.io.FileOutputStream fo = null;
                boolean ok = false;
                try {
                    java.io.File f = new java.io.File(dir, "曲库/.cache/native.log");
                    f.getParentFile().mkdirs();
                    if (f.length() > 512 * 1024) {          // 长到半兆就换名，别无限长
                        java.io.File old = new java.io.File(f.getPath() + ".1");
                        if (old.exists()) old.delete();
                        f.renameTo(old);
                    }
                    fo = new java.io.FileOutputStream(f, true);
                    fo.write(s.getBytes("UTF-8"));
                    ok = true;
                } catch (Throwable t) {
                    // 0.1.19：以前这里是空的 catch —— 壳没有「所有文件访问」权限时，
                    // 写盘一律 EACCES，异常被吞得干干净净。用户点了半天按钮，
                    // native.log 一个字节都没有，看着像「指令根本没到」，其实全记丢了。
                    Log.w(TAG, "nlog 写盘失败，改走内存缓冲: " + t);
                } finally {
                    try { if (fo != null) fo.close(); } catch (Throwable t) { }
                }
                if (!ok) MainActivity.logToBuf(s.trim());
            }
        }, "nlog").start();
    }
    /** 网页执行完一条指令后的回执（经 MainActivity.Bridge.ack 进来）。 */
    static void ack(String action, String detail) {
        nlog("回执 " + action + " | " + detail);
    }
    private String st() {
        return "state=" + (curPlaying ? "PLAYING" : "PAUSED")
                + " pos=" + (curPosMs / 1000.0) + " dur=" + (curDurMs / 1000.0);
    }

    private MediaSession session;
    private NotificationManager nm;
    private final android.os.Handler ui = new android.os.Handler(android.os.Looper.getMainLooper());
    private String curTitle = "曲库", curArtist = "";
    private boolean curPlaying = false, curFav = false;
    private long curPosMs = 0, curDurMs = 0;
    /** 音频焦点：声音在 WebView 放，这里持有焦点只是告诉系统「这个 app 正在播媒体」。
     *  没有焦点，锁屏不会把它当播放器，只画普通通知卡。 */
    private AudioManager am;
    private AudioFocusRequest focusReq;
    private boolean focusHeld = false;
    private final AudioManager.OnAudioFocusChangeListener focusCb =
            new AudioManager.OnAudioFocusChangeListener() {
                @Override public void onAudioFocusChange(int change) {
                    // 声音不在本进程，焦点丢了也不暂停网页——只记录状态。
                    Log.i(TAG, "audio focus change: " + change);
                }
            };

    /* 0.0.30：音频焦点伪装停用——骗华为大卡没成功，还会抢走别的播放器的焦点。
       声音在 WebView 里放，焦点本来就该归网页，这里不再插手。
       原实现（备查）：
    private void takeFocus() {
        if (focusHeld) return;
        if (am == null) am = (AudioManager) getSystemService(AUDIO_SERVICE);
        if (am == null) return;
        try {
            if (Build.VERSION.SDK_INT >= 26) {
                AudioAttributes attrs = new AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                        .build();
                focusReq = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                        .setAudioAttributes(attrs)
                        .setAcceptsDelayedFocusGain(false)
                        .setOnAudioFocusChangeListener(focusCb)
                        .build();
                am.requestAudioFocus(focusReq);
            } else {
                am.requestAudioFocus(focusCb, AudioManager.STREAM_MUSIC,
                        AudioManager.AUDIOFOCUS_GAIN);
            }
            focusHeld = true;
        } catch (Throwable t) {
            Log.w(TAG, "take focus fail: " + t);
        }
    }
    */

    /* ===== 原生播放引擎（多态：native / web） =====
     * native：声音从这里放，音频焦点由本进程持有（不是 WebView），华为才认成播放器。
     * web：声音仍在 WebView 的 <audio>，PC 浏览器和老行为都走这条。
     * 网页那份 lrc_ui 是同一个文件，靠 NB.player* 桥切换，不用维护两套前端。 */
    private MediaPlayer mp = null;
    private String mpUrl = null;
    private boolean mpSeeking = false;
    private final Runnable mpTick = new Runnable() {
        @Override public void run() {
            if (mp != null && mp.isPlaying()) {
                try {
                    double t = mp.getCurrentPosition() / 1000.0;
                    double d = mp.getDuration() / 1000.0;
                    MainActivity.runJs("typeof onNativeProgress==='function' && onNativeProgress("
                            + t + "," + d + ",true)");
                } catch (Throwable t) { }
            }
            ui.postDelayed(this, 250);
        }
    };

    /** 网页切到原生引擎：加载并播放。url 是相对路径，拼服务地址。 */
    void playerLoad(String url) {
        String full = (url == null || url.isEmpty()) ? null : url;
        if (full != null && !full.startsWith("http")) {
            int port = prefsPort();
            full = "http://127.0.0.1:" + port + (full.startsWith("/") ? full : "/" + full);
        }
        mpUrl = full;
        try {
            if (mp != null) { mp.release(); mp = null; }
            if (full == null) return;
            mp = new MediaPlayer();
            mp.setAudioAttributes(new AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build());
            mp.setDataSource(full);
            mp.setOnPreparedListener(new MediaPlayer.OnPreparedListener() {
                @Override public void onPrepared(MediaPlayer m) {
                    try {
                        m.start();
                        double d = m.getDuration() / 1000.0;
                        MainActivity.runJs("typeof onNativeProgress==='function' && onNativeProgress("
                                + "0," + d + ",true,true)");
                    } catch (Throwable t) { CrashHandler.report("native:onPrepared", t); }
                }
            });
            mp.setOnCompletionListener(new MediaPlayer.OnCompletionListener() {
                @Override public void onCompletion(MediaPlayer m) {
                    MainActivity.runJs("typeof onNativeProgress==='function' && onNativeProgress(-1,0,false,false,true)");
                }
            });
            mp.setOnErrorListener(new MediaPlayer.OnErrorListener() {
                @Override public boolean onError(MediaPlayer m, int what, int extra) {
                    CrashHandler.report("native:MediaPlayer error " + what + "/" + extra,
                            new RuntimeException("MediaPlayer error"));
                    return true;
                }
            });
            mp.prepareAsync();
            ui.removeCallbacks(mpTick);
            ui.post(mpTick);
        } catch (Throwable t) {
            CrashHandler.report("native:playerLoad", t);
        }
    }

    void playerPlay() {
        try { if (mp != null && !mp.isPlaying()) { mp.start(); } } catch (Throwable t) { }
    }
    void playerPause() {
        try { if (mp != null && mp.isPlaying()) mp.pause(); } catch (Throwable t) { }
    }
    void playerSeek(double sec) {
        try {
            if (mp != null) { mpSeeking = true; mp.seekTo((int) (sec * 1000)); mpSeeking = false; }
        } catch (Throwable t) { }
    }
    private int prefsPort() {
        return getSharedPreferences("musicbox", MODE_PRIVATE).getInt("port", 8000);
    }

    /** 原生引擎是否启用：写 SharedPreferences，网页读同一份。 */
    static String engine(android.content.Context c) {
        // 0.0.30：放弃原生引擎。它的 mpTick 每 250ms 把 playing 硬编码回传 true，
        // 和网页的 pause 状态打架——表现就是「暂停后再点播放会自动暂停」。
        // 声音回到 WebView 的 <audio>，这套状态机彻底不参与。
        return "web";
    }
    static void setEngine(android.content.Context c, String e) {
        c.getSharedPreferences("musicbox", MODE_PRIVATE).edit()
                .putString("engine", "native".equals(e) ? "native" : "web").apply();
    }

    private String artFor = null;
    private Bitmap artBmp = null;
    /** 真实封面（从 mp3 内嵌封面下载），按 URL 缓存。artBmp 是它的兜底首字图。 */
    private String realArtUrl = null;
    private Bitmap realArt = null;

    /** 网页上报时服务可能还没 onCreate，状态先落这儿，服务起来再补一次。 */
    private static String pTitle = "曲库", pArtist = "", pCover = null;
    private static boolean pPlaying = false, pFav = false, pHasPending = false;
    private static double pPos = 0, pDur = 0;

    static PlayerService get() { return inst; }
    /** 媒体按钮接收器转发耳机/系统按键时用 */
    static MediaSession getSession() { return inst == null ? null : inst.session; }

    static void put(String title, String artist, boolean playing, double pos, double dur,
                    String cover) {
        pTitle = (title == null || title.isEmpty()) ? "曲库" : title;
        pArtist = (artist == null) ? "" : artist;
        pPlaying = playing;
        pPos = pos;
        pDur = dur;
        pCover = (cover == null || cover.isEmpty()) ? null : cover;
        pHasPending = true;
    }

    /** 收藏状态由网页那头同步过来。状态变了立刻重画通知，红心马上反馈；
     *  没变就不动（网页每秒都报一次，别重复 startForeground）。 */
    static void putFav(boolean fav) {
        if (pFav == fav) return;
        pFav = fav;
        PlayerService s = inst;
        if (s != null) s.update(pTitle, pArtist, pPlaying, pPos, pDur);
    }

    /** 调参页写进来的卡片配置：模式 media(系统 MediaStyle，默认)/custom(自绘小卡) + 各尺寸 JSON。
     *  系统卡的进度条由 SystemUI 画、可拖动；自绘卡只是备选，进度条点不动是 RemoteViews 的固有限制。 */
    // 默认自绘小卡：用户 0.1.2 明确要的。系统卡可从调参页切，模式会落 .userdata。
    private static String cardMode = "custom";
    private static String cardCfg = null;
    /** 按钮颜色。华为只改通知背景/文字色，改不了我们画的 bitmap——
     *  浅色主题下背景变白、按钮还是白的就看不见。调参页给一套配色，
     *  只染按钮（播放/上一首/下一首/词/未收藏心形），不动背景避免色差。
     *  已收藏红心是状态色，保留红色。 */
    private static int btnTint = 0xFFFFFFFF;

    static void setCard(String mode, String cfg) {
        cardMode = ("media".equals(mode)) ? "media" : "custom";
        cardCfg = (cfg == null || cfg.isEmpty()) ? null : cfg;
        PlayerService svc = inst;
        if (svc != null) svc.redraw();   // 立刻重建通知，手机上马上能看到效果
    }

    /** 卡片配置只存 曲库/.userdata，壳不保留副本。
     *  冷启动时用默认 media 卡；网页加载后从 .userdata 读回来 setCard 推过来。
     *  saveCard/loadCard 不再碰 SharedPreferences，避免两处状态打架。 */

    @Override
    public void onCreate() {
        super.onCreate();
        CrashHandler.install(this);
        inst = this;
        nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);

        if (Build.VERSION.SDK_INT >= 26) {
            // IMPORTANCE_DEFAULT 才会被归进「服务提醒」，LOW 会被打进「其他(静默)」而锁屏隐藏。
            // 静音靠 setSound(null) 而不是靠压低重要性。
            NotificationChannel c = new NotificationChannel(CH, "播放控制",
                    NotificationManager.IMPORTANCE_DEFAULT);
            c.setShowBadge(false);
            c.setSound(null, null);
            c.enableVibration(false);
            c.setLockscreenVisibility(Notification.VISIBILITY_PUBLIC);
            c.setDescription("播放控制卡片");
            nm.createNotificationChannel(c);
            try { nm.deleteNotificationChannel(CH_OLD); } catch (Throwable t) { }
        }

        session = new MediaSession(this, "MusicBox");
        // ★ 让系统认这是「活跃媒体会话」，锁屏才会画媒体大卡（而不是普通通知）。
        // 官方 now-playing 卡的两个硬条件：FLAG_HANDLES_TRANSPORT_CONTROLS + 持有音频焦点。
        // 少任何一个，系统都只把它当普通通知，展开才有按钮。
        session.setFlags(MediaSession.FLAG_HANDLES_MEDIA_BUTTONS
                | MediaSession.FLAG_HANDLES_TRANSPORT_CONTROLS);
        // 点媒体卡进哪个界面
        Intent openApp = new Intent(this, MainActivity.class);
        int sflags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= 23) sflags |= PendingIntent.FLAG_IMMUTABLE;
        session.setSessionActivity(PendingIntent.getActivity(this, 81, openApp, sflags));
        // 媒体按钮接收器：三家播放器都有，我们没有。系统据此认定是「正经播放器」。
        Intent mb = new Intent(Intent.ACTION_MEDIA_BUTTON, null, this, MediaButtonReceiver.class);
        int mbflags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= 31) mbflags |= PendingIntent.FLAG_MUTABLE;
        else if (Build.VERSION.SDK_INT >= 23) mbflags |= PendingIntent.FLAG_IMMUTABLE;
        session.setMediaButtonReceiver(PendingIntent.getBroadcast(this, 82, mb, mbflags));
        session.setCallback(new MediaSession.Callback() {
            @Override public void onPlay()        { nlog("收到 play  " + st()); mkPlaying(); cmd("play"); }
            @Override public void onPause()       { nlog("收到 pause " + st()); mkPaused(); cmd("pause"); }
            @Override public void onSkipToNext()  { nlog("收到 next  " + st()); cmd("next"); }
            @Override public void onSkipToPrevious(){ nlog("收到 prev " + st()); cmd("prev"); }
            @Override public void onSeekTo(long pos) {
                nlog("收到 seek  " + (pos / 1000.0) + "s " + st());
                // 乐观反馈：先把自己记的位置改成落点再推一次状态。系统 UI 的滑块
                // 只认 PlaybackState，等网页 200ms 后才报就够它先弹簧一样回弹一次。
                curPosMs = pos;
                pushState();
                cmd("seek:" + (pos / 1000.0));
            }
            @Override public void onStop()        { nlog("收到 stop  " + st()); mkPaused(); cmd("pause"); }
            // Android 13+ 系统媒体卡忽略通知的 addAction，按钮从 PlaybackState 生成。
            // 「词」「收藏」是自定义槽位，必须走 CustomAction 回调。
            @Override public void onCustomAction(String action, android.os.Bundle extras) {
                nlog("收到 " + action + " " + st());
                if ("word".equals(action)) cmd("lyric");
                else cmd(action);
            }
        });
        session.setActive(true);
        Log.i(TAG, "service created, session active");

        // 关键：startForegroundService 之后 5 秒内必须 startForeground，
        // 否则系统直接 RemoteServiceException 杀进程 —— 卡片永远出不来。
        if (pHasPending) update(pTitle, pArtist, pPlaying, pPos, pDur);
        else startForeground(NID, buildNotification());
    }

    /** 页面不在时按下的按钮，等界面回来、页面加载完再补发一次。
     *  只留最近一条 —— 连点三下「下一首」多半是「点了没反应所以猛点」，
     *  补发一串会把歌跳过头。 */
    private static String pendingAction = null;

    /** 页面真的加载好了（MainActivity.onPageFinished 调的）。
     *  没有待办就什么都不做，正常浏览时每秒都会被调一次。 */
    static void flushPending() {
        PlayerService s = inst;
        String a = pendingAction;
        if (s == null || a == null) return;
        pendingAction = null;
        s.nlog("补发待办 " + a);
        s.cmdNow(a);
    }

    /** 指挥网页执行动作。 */
    private void cmd(String action) {
        if (!MainActivity.hasWeb()) {
            // 页面没了（Activity 被系统回收、或用户把任务划掉），可前台服务和这张卡
            // 还活着。以前这里照样发 JS —— 发进一个废掉的 WebView，不报错也不生效，
            // 用户只看到图标翻了一下（mkPlaying 的乐观反馈），于是「点得动但没声音」，
            // 卡片还停在 0:00-0:00（没有页面就没有每秒的 report）。
            // 现在：记下待办 + 把界面拉起来，页面加载完由 flushPending 补发。
            //
            // 注意 startActivity 是「尽力而为」：Android 10+ 拦后台启动 Activity，
            // 前台服务不在豁免名单里，失败只记一笔。真正可靠的那次唤醒是用户点卡片
            // 正文 —— sessionActivity 早绑好了 MainActivity，进来照样会补发。
            pendingAction = action;
            nlog("发出 " + action + " web=没了 → 记待办，拉起界面");
            Intent i = new Intent(this, MainActivity.class);
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT);
            try { startActivity(i); }
            catch (Throwable t) { nlog("拉起界面失败 " + t); }
            return;
        }
        nlog("发出 " + action + " web=在");
        cmdNow(action);
    }

    /** 真的发出去。cmd 负责前置判断，这里只管拼 JS。 */
    private void cmdNow(String action) {
        Log.i(TAG, "cmd -> " + action);
        String js;
        if (action.startsWith("seek:")) {
            js = "window.__nativeCmd && window.__nativeCmd('seek'," + action.substring(5) + ")";
        } else {
            js = "window.__nativeCmd && window.__nativeCmd('" + action + "')";
        }
        MainActivity.runJs(js);
    }

    /** 暂停要立刻有反馈：先把状态改成 PAUSED 推上去，图标当场翻成 ▶。
     *  网页 250ms 内会再报一次真实状态；它要是没报（管线僵死），至少按钮不会
     *  「点了跟没点一样」—— 这也是这一轮修的重点之一。 */
    private void mkPaused() {
        curPlaying = false;
        pushState();
        redrawIcon();
    }

    private void mkPlaying() {
        curPlaying = true;
        pushState();
        redrawIcon();
    }

    /** 只为了换播放/暂停那个图标而重建一次通知。
     *  必须重建 —— 图标画在 RemoteViews 里（自绘卡）和 addAction 里（系统卡），
     *  都是建通知那一刻定死的，光改 PlaybackState 不会重画。0.1.18 只 pushState，
     *  所以「点了立刻翻图标」对自绘卡从来没生效过，用户看到的就是「点了没反应」。 */
    private void redrawIcon() {
        try { redraw(); } catch (Throwable t) { Log.w(TAG, "redrawIcon fail: " + t); }
    }

    /** 只重推 PlaybackState（不重建通知、不重下封面），给「立刻反馈」用。 */
    private void pushState() {
        if (session == null) return;
        try { session.setPlaybackState(buildState().build()); } catch (Throwable t) { }
    }

    /** 通知栏/锁屏那排按钮和进度条，全靠这一份 PlaybackState 画。 */
    private PlaybackState.Builder buildState() {
        PlaybackState.Builder ps = new PlaybackState.Builder()
                .setActions(PlaybackState.ACTION_PLAY | PlaybackState.ACTION_PAUSE
                        | PlaybackState.ACTION_PLAY_PAUSE | PlaybackState.ACTION_SKIP_TO_NEXT
                        | PlaybackState.ACTION_SKIP_TO_PREVIOUS | PlaybackState.ACTION_SEEK_TO
                        | PlaybackState.ACTION_STOP)
                // ★ 暂停时速度必须是 0f。给 1f 的话系统按「1 倍速在走」自己外推位置：
                // 暂停状态下拖完进度条，滑块会自己往前飘/落地时回弹，看着像「不实时反馈」。
                .setState(curPlaying ? PlaybackState.STATE_PLAYING : PlaybackState.STATE_PAUSED,
                        curPosMs, curPlaying ? 1f : 0f);
        // 自定义槽位 4/5：Android 13+ 系统卡只读这里的 CustomAction，不读通知 addAction。
        // Builder 第三参是 drawable 资源 id（API 21+），不是 Icon 也不是 Bitmap。
        ps.addCustomAction(new PlaybackState.CustomAction.Builder(
                "word", "词", R.drawable.ic_word).build());
        ps.addCustomAction(new PlaybackState.CustomAction.Builder(
                "fav", curFav ? "取消收藏" : "收藏",
                curFav ? R.drawable.ic_heart_on : R.drawable.ic_heart).build());
        return ps;
    }

    /** 网页上报状态后调用：更新卡片 + 元数据 + 前台通知。 */
    void update(String title, String artist, boolean playing, double pos, double dur) {
        CrashHandler.mark("update:buildNotification");
        curTitle = (title == null || title.isEmpty()) ? "曲库" : title;
        curArtist = (artist == null) ? "" : artist;
        curPlaying = playing;
        curFav = pFav;
        curPosMs = (long) (pos * 1000);
        curDurMs = (long) (dur * 1000);

        // 0.0.30：音频焦点申请/释放已停用（见 takeFocus 注释）。

        // 封面换了就异步拉一次，拉回来再刷一帧卡片
        if (pCover != null && !pCover.equals(realArtUrl)) loadCover(pCover);

        MediaMetadata.Builder m = new MediaMetadata.Builder()
                .putString(MediaMetadata.METADATA_KEY_TITLE, curTitle)
                .putString(MediaMetadata.METADATA_KEY_ARTIST, curArtist)
                .putString(MediaMetadata.METADATA_KEY_ALBUM, "曲库")
                .putLong(MediaMetadata.METADATA_KEY_DURATION, curDurMs);
        Bitmap art = currentArt();
        if (art != null) m.putBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART, art);

        session.setMetadata(m.build());
        session.setPlaybackState(buildState().build());

        Notification n = buildNotification();
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK);
        } else {
            startForeground(NID, n);
        }
    }

    /** 调参改完立刻重画通知：重建 Builder 比 notify 更稳，切模式也要重建。 */
    void redraw() {
        CrashHandler.mark("redraw:buildNotification");
        Notification n = buildNotification();
        try {
            if (Build.VERSION.SDK_INT >= 29)
                startForeground(NID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK);
            else
                startForeground(NID, n);
        } catch (Throwable t) {
            Log.w(TAG, "redraw failed: " + t);
        }
    }

    /** 当前该显示的封面：真实封面优先，没拉到就用首字兜底图。 */
    private Bitmap currentArt() {
        Bitmap a = realArt;
        return a != null ? a : makeArt(curTitle);
    }

    /** 异步下载网页报上来的内嵌封面，解码后缓存。URL 没变就不重复拉。 */
    private void loadCover(final String url) {
        realArtUrl = url;
        realArt = null;
        new Thread(new Runnable() {
            @Override public void run() {
                Bitmap got = null;
                try {
                    java.net.HttpURLConnection c = (java.net.HttpURLConnection)
                            new java.net.URL(url).openConnection();
                    c.setConnectTimeout(4000);
                    c.setReadTimeout(6000);
                    if (c.getResponseCode() == 200) {
                        Bitmap raw = BitmapFactory.decodeStream(c.getInputStream());
                        c.disconnect();
                        if (raw != null) got = round(raw);
                    }
                } catch (Throwable t) {
                    Log.w(TAG, "cover load fail: " + t);
                }
                final Bitmap bmp = got;
                ui.post(new Runnable() {
                    @Override public void run() {
                        if (!url.equals(realArtUrl)) return;  // 期间又切歌了，丢弃
                        realArt = bmp;
                        if (inst != null && pHasPending)
                            inst.update(pTitle, pArtist, pPlaying, pPos, pDur);
                    }
                });
            }
        }, "cover").start();
    }

    /** 封面方形居中裁切 + 圆角 + 缩到 256px。
     *  必须先缩：ID3 里的 JPEG 常是 1920x1080 甚至 2560x1440，解码成 ARGB 是 8~14MB，
     *  塞进 RemoteViews/MediaSession 会撑爆 Binder，整条通知直接消失。
     *  卡片上只画 72dp，256px 足够清晰，内存降到 0.25MB。 */
    private static Bitmap round(Bitmap src) {
        int w = src.getWidth(), h = src.getHeight();
        int s = Math.min(w, h);
        final int OUT = 256;
        Bitmap out = Bitmap.createBitmap(OUT, OUT, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(out);
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
        float r = OUT * 0.12f;
        Path path = new Path();
        path.addRoundRect(new android.graphics.RectF(0, 0, OUT, OUT), r, r, Path.Direction.CW);
        c.clipPath(path);
        android.graphics.Rect srcRect = new android.graphics.Rect((w - s) / 2, (h - s) / 2,
                                                                  (w - s) / 2 + s, (h - s) / 2 + s);
        android.graphics.RectF dstRect = new android.graphics.RectF(0, 0, OUT, OUT);
        c.drawBitmap(src, srcRect, dstRect, p);
        return out;
    }

    /** 现场画一张封面：深色渐变底 + 歌名首字。没内嵌封面时兜底。 */
    private Bitmap makeArt(String title) {
        if (artBmp != null && title != null && title.equals(artFor)) return artBmp;
        try {
            int S = 512;
            Bitmap bmp = Bitmap.createBitmap(S, S, Bitmap.Config.ARGB_8888);
            Canvas c = new Canvas(bmp);
            Paint bg = new Paint();
            bg.setShader(new android.graphics.LinearGradient(0, 0, S, S,
                    new int[]{0xFF2A2A32, 0xFF4A3B52, 0xFF2A2A32}, null,
                    android.graphics.Shader.TileMode.CLAMP));
            c.drawRect(0, 0, S, S, bg);
            Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
            p.setColor(0xFFEDEDED);
            p.setTextSize(260);
            p.setTextAlign(Paint.Align.CENTER);
            String ch = (title == null || title.isEmpty()) ? "♪" : title.substring(0, 1);
            Rect r = new Rect();
            p.getTextBounds(ch, 0, ch.length(), r);
            c.drawText(ch, S / 2f, S / 2f - r.exactCenterY(), p);
            artFor = title;
            artBmp = round(bmp);
            return artBmp;
        } catch (Throwable t) {
            Log.w(TAG, "art fail: " + t);
            return null;
        }
    }

    /* ===== 自绘图标：视觉照搬 QQ 音乐，素材全用 Canvas 画，不依赖系统老图标 ===== */
    private static final int IC_PLAY = 1, IC_PAUSE = 2, IC_PREV = 3, IC_NEXT = 4,
            IC_HEART = 5, IC_HEART_ON = 6, IC_WORD = 7, IC_CAST = 8;

    private static Bitmap icon(int kind) {
        int S = 96;
        Bitmap b = Bitmap.createBitmap(S, S, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(b);
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        p.setColor(btnTint);
        p.setStyle(Paint.Style.FILL);
        switch (kind) {
            case IC_PLAY: {
                Path pa = new Path();
                pa.moveTo(32, 20); pa.lineTo(32, 76); pa.lineTo(82, 48); pa.close();
                c.drawPath(pa, p);
                break;
            }
            case IC_PAUSE: {
                c.drawRoundRect(new android.graphics.RectF(28, 20, 44, 76), 5, 5, p);
                c.drawRoundRect(new android.graphics.RectF(56, 20, 72, 76), 5, 5, p);
                break;
            }
            case IC_PREV: {
                c.drawRoundRect(new android.graphics.RectF(24, 22, 32, 74), 3, 3, p);
                Path pa = new Path();
                pa.moveTo(84, 22); pa.lineTo(84, 74); pa.lineTo(40, 48); pa.close();
                c.drawPath(pa, p);
                break;
            }
            case IC_NEXT: {
                Path pa = new Path();
                pa.moveTo(12, 22); pa.lineTo(12, 74); pa.lineTo(56, 48); pa.close();
                c.drawPath(pa, p);
                c.drawRoundRect(new android.graphics.RectF(64, 22, 72, 74), 3, 3, p);
                break;
            }
            case IC_WORD: {
                p.setTextSize(60);
                p.setTextAlign(Paint.Align.CENTER);
                Rect r = new Rect();
                p.getTextBounds("词", 0, 1, r);
                c.drawText("词", S / 2f, S / 2f - r.exactCenterY(), p);
                break;
            }
            case IC_HEART:
            case IC_HEART_ON: {
                Path pa = heartPath(S);
                if (kind == IC_HEART_ON) {
                    // 已收藏：实心红心。未收藏：白色空心描边。
                    p.setColor(Color.parseColor("#FF4D6A"));
                    c.drawPath(pa, p);
                } else {
                    p.setStyle(Paint.Style.STROKE);
                    p.setStrokeWidth(7);
                    c.drawPath(pa, p);
                }
                break;
            }
            case IC_CAST: {
                // 这是「选输出设备」不是投屏：画扬声器（喇叭+声波）。
                // 圆底画进图标本身：华为通知对 shape 背景支持有问题（会丢整条通知），
                // 视图背景留 @null，锁屏/通知栏都能显示圆钮。
                p.setStyle(Paint.Style.FILL);
                p.setColor(0xFF3A3A3D);
                c.drawCircle(48, 48, 46, p);
                p.setColor(btnTint);
                // 喇叭：左边一个方块 + 一个梯形
                Path sp = new Path();
                sp.moveTo(24, 39); sp.lineTo(35, 39); sp.lineTo(51, 25);
                sp.lineTo(51, 71); sp.lineTo(35, 57); sp.lineTo(24, 57);
                sp.close();
                c.drawPath(sp, p);
                // 两道声波
                p.setStyle(Paint.Style.STROKE);
                p.setStrokeWidth(5);
                c.drawArc(new android.graphics.RectF(52, 32, 76, 64), -50, 100, false, p);
                c.drawArc(new android.graphics.RectF(60, 24, 88, 72), -50, 100, false, p);
                break;
            }
        }
        return b;
    }

    /** 贝塞尔画一颗爱心。 */
    private static Path heartPath(int s) {
        Path p = new Path();
        float w = s * 0.78f, h = s * 0.72f;
        float x = (s - w) / 2f, y = s * 0.18f;
        p.moveTo(x + w / 2f, y + h * 0.28f);
        p.cubicTo(x + w / 2f, y + h * 0.10f, x, y - h * 0.05f, x, y + h * 0.30f);
        p.cubicTo(x, y + h * 0.58f, x + w / 2f, y + h * 0.82f, x + w / 2f, y + h);
        p.cubicTo(x + w / 2f, y + h * 0.82f, x + w, y + h * 0.58f, x + w, y + h * 0.30f);
        p.cubicTo(x + w, y - h * 0.05f, x + w / 2f, y + h * 0.10f, x + w / 2f, y + h * 0.28f);
        p.close();
        return p;
    }

    /** 进度条点击：RemoteViews 拿不到点击坐标，所以拉起主页弹一个原生 seek 对话框。
     *  时间从当前播放状态带过去，用户拖完确认再桥接网页 seekTo。 */
    private PendingIntent seekIntent() {
        Intent i = new Intent(this, MainActivity.class)
                .putExtra("seek", true)
                .putExtra("seekPos", curPosMs / 1000.0)
                .putExtra("seekDur", curDurMs / 1000.0);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= 23) flags |= PendingIntent.FLAG_IMMUTABLE;
        return PendingIntent.getActivity(this, 78, i, flags);
    }

    /** 右上角按钮：拉系统媒体输出切换器（蓝牙/扬声器）。 */
    private PendingIntent outputIntent() {
        Intent i = new Intent(this, MainActivity.class).putExtra("output", true);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= 23) flags |= PendingIntent.FLAG_IMMUTABLE;
        return PendingIntent.getActivity(this, 79, i, flags);
    }

    private PendingIntent act(String a) {
        Intent i = new Intent(this, PlayerService.class).setAction(a);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= 23) flags |= PendingIntent.FLAG_IMMUTABLE;
        return PendingIntent.getService(this, a.hashCode(), i, flags);
    }

    /** 「词」按钮：把界面切到前台并滚到当前歌词行。 */
    private PendingIntent lyricIntent() {
        Intent i = new Intent(this, MainActivity.class).putExtra("lyric", true);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= 23) flags |= PendingIntent.FLAG_IMMUTABLE;
        return PendingIntent.getActivity(this, 77, i, flags);
    }

    /** 秒 -> mm:ss */
    private static String mmss(long ms) {
        long s = Math.max(0, ms / 1000);
        return String.format("%02d:%02d", s / 60, s % 60);
    }

    /** 和网页 CARD_DEFAULT 一致。坏配置/冷启动还没推配置过来时用它兜底，
     *  保证第一帧就是小卡——以前直接 return 走 XML 原始尺寸，看着像"大卡 bug"。 */
    private static final String FALLBACK_CARD_CFG =
            "{\"scale\":45,\"pad\":0,\"art\":58,\"ml\":24,\"mr\":18,\"artistPos\":0,"
            + "\"artistGap\":6,\"title\":31,\"artist\":13,\"mt2\":16,\"t\":24,"
            + "\"seekH\":12,\"seekM\":40,\"mt3\":19,\"btnH\":46,\"playH\":46,"
            + "\"wordGap\":48,\"btnGap\":48,\"btnL\":86,\"btnR\":64}";

    /** 把调参页的尺寸套到 RemoteViews 上。API 24+ 才支持运行时改布局尺寸。 */
    private void applyConfig(RemoteViews rv) {
        if (Build.VERSION.SDK_INT < 24) return;
        try {
            String raw = (cardCfg == null || cardCfg.isEmpty()) ? FALLBACK_CARD_CFG : cardCfg;
            JSONObject c;
            try { c = new JSONObject(raw); }
            catch (Throwable bad) { c = new JSONObject(FALLBACK_CARD_CFG); }
            // 按钮配色：只染按钮图标，不动卡片背景（背景交给系统/华为，
            // 强行塞色会跟通知栏其它部分有色差）。空的/坏的就回退白色。
            btnTint = parseColor(c.optString("btnColor", ""), 0xFFFFFFFF);
            // 文字色同理：歌名/歌手/时间。华为浅色主题把背景改白后，
            // 原本的白字也看不见，得跟着方案一起染深。
            int titleTint = parseColor(c.optString("titleColor", ""), 0xFFFFFFFF);
            int subTint = parseColor(c.optString("subColor", ""), 0xFF9A9AA0);
            rv.setTextColor(R.id.title, titleTint);
            rv.setTextColor(R.id.title_side, titleTint);
            rv.setTextColor(R.id.artist, subTint);
            rv.setTextColor(R.id.artist_side, subTint);
            rv.setTextColor(R.id.pos, subTint);
            rv.setTextColor(R.id.dur, subTint);

            // 整体缩放：百分比，100=原尺寸。锁屏把卡片裁了就用它整体缩小。
            // 用小数再乘回去，所有尺寸一起缩，避免逐项改。
            float k = c.optInt("scale", 100) / 100f;
            if (k < 0.3f) k = 0.3f;
            if (k > 2.0f) k = 2.0f;

            int pad = sc(c.optInt("pad", 14), k);
            rv.setViewPadding(R.id.root, dp(pad), dp(pad), dp(pad), dp(pad));

            int art = sc(c.optInt("art", 72), k);
            size(rv, R.id.art, art, art);

            int ml = sc(c.optInt("ml", 12), k), mr = sc(c.optInt("mr", 8), k);
            margin(rv, R.id.meta, ml, 0, mr, 0);
            margin(rv, R.id.meta_side, ml, 0, mr, 0);

            // 歌手位置：0=下面（竖排两行），1=左边（同一行，省一行高度）
            boolean side = c.optInt("artistPos", 0) == 1;
            rv.setViewVisibility(R.id.meta, side ? android.view.View.GONE : android.view.View.VISIBLE);
            rv.setViewVisibility(R.id.meta_side, side ? android.view.View.VISIBLE : android.view.View.GONE);

            int titleSp = sc(c.optInt("title", 16), k), artistSp = sc(c.optInt("artist", 12), k);
            textSize(rv, R.id.title, titleSp);
            textSize(rv, R.id.artist, artistSp);
            textSize(rv, R.id.title_side, titleSp);
            textSize(rv, R.id.artist_side, artistSp);
            margin(rv, R.id.artist_side, sc(c.optInt("artistGap", 6), k), 0, 0, 0);

            margin(rv, R.id.row2, 0, sc(c.optInt("mt2", 16), k), 0, 0);
            textSize(rv, R.id.pos, sc(c.optInt("t", 11), k));
            textSize(rv, R.id.dur, sc(c.optInt("t", 11), k));
            int seekH = sc(c.optInt("seekH", 6), k), seekM = sc(c.optInt("seekM", 0), k);
            // 容器比进度条高一点，留出点击热区；左右距套在容器上，进度条和按钮一起移动。
            size(rv, R.id.seek, -1, seekH);
            size(rv, R.id.seekwrap, -1, seekH + 10);
            margin(rv, R.id.seekwrap, seekM, 0, seekM, 0);

            margin(rv, R.id.row3, 0, sc(c.optInt("mt3", 16), k), 0, 0);
            int btn = sc(c.optInt("btnH", 20), k), play = sc(c.optInt("playH", 26), k);
            int gap = sc(c.optInt("btnGap", 8), k);
            // 0.0.30：词也算按钮，词到上一首单独一个间距 wordGap；
            // btnL 是整行左距，btnR 是整行右距，不再默认居中。
            int wordGap = sc(c.optInt("wordGap", 8), k);
            margin(rv, R.id.btn_lyric, sc(c.optInt("btnL", 0), k), 0, wordGap, 0);
            margin(rv, R.id.btn_prev, 0, 0, gap, 0);
            margin(rv, R.id.btn_play, 0, 0, gap, 0);
            margin(rv, R.id.btn_next, 0, 0, gap, 0);
            margin(rv, R.id.btn_fav, 0, 0, sc(c.optInt("btnR", 0), k), 0);
            size(rv, R.id.btn_lyric, btn, btn);
            size(rv, R.id.btn_prev, btn, btn);
            size(rv, R.id.btn_play, play, play);
            size(rv, R.id.btn_next, btn, btn);
            size(rv, R.id.btn_fav, btn, btn);
        } catch (Throwable t) {
            CrashHandler.report("applyConfig:套用卡片尺寸", t);
        }
    }

    private static int sc(int v, float k) { return Math.round(v * k); }

    /** 解析 #RRGGBB，空/坏就用兜底色。 */
    private static int parseColor(String s, int fallback) {
        if (s == null || s.isEmpty()) return fallback;
        try { return Color.parseColor(s); }
        catch (Throwable bad) { return fallback; }
    }

    private int dp(int v) {
        return Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v,
                getResources().getDisplayMetrics()));
    }
    private void size(RemoteViews rv, int id, int w, int h) {
        if (w >= 0) rv.setViewLayoutWidth(id, dp(w), TypedValue.COMPLEX_UNIT_PX);
        if (h >= 0) rv.setViewLayoutHeight(id, dp(h), TypedValue.COMPLEX_UNIT_PX);
    }
    private void margin(RemoteViews rv, int id, int l, int t, int r, int b) {
        // 第二个参数必须是 RemoteViews.MARGIN_*（0~5），不是 Gravity.*。
        // Gravity.TOP=48 被原样塞进 LayoutParamAction.mProperty，系统画通知时
        // 匹配不到合法值（0~5/8/9），抛 Unknown property 48，整个 App 被带崩。
        rv.setViewLayoutMargin(id, RemoteViews.MARGIN_LEFT,   l, TypedValue.COMPLEX_UNIT_DIP);
        rv.setViewLayoutMargin(id, RemoteViews.MARGIN_TOP,    t, TypedValue.COMPLEX_UNIT_DIP);
        rv.setViewLayoutMargin(id, RemoteViews.MARGIN_RIGHT,  r, TypedValue.COMPLEX_UNIT_DIP);
        rv.setViewLayoutMargin(id, RemoteViews.MARGIN_BOTTOM, b, TypedValue.COMPLEX_UNIT_DIP);
    }
    private void textSize(RemoteViews rv, int id, int sp) {
        rv.setTextViewTextSize(id, TypedValue.COMPLEX_UNIT_SP, sp);
    }

    /** 填充一张卡片布局：收起态和展开态共用一套数据绑定。 */
    private RemoteViews fill(RemoteViews rv, boolean big) {
        applyConfig(rv);
        Bitmap art = currentArt();
        if (art != null) rv.setImageViewBitmap(R.id.art, art);

        rv.setTextViewText(R.id.title, curTitle);
        rv.setTextViewText(R.id.artist, curArtist);
        rv.setTextViewText(R.id.title_side, curTitle);
        rv.setTextViewText(R.id.artist_side, curArtist);

        int p = 0;
        if (curDurMs > 0) p = (int) (1000L * Math.max(0, Math.min(curPosMs, curDurMs)) / curDurMs);
        rv.setProgressBar(R.id.seek, 1000, p, false);
        // 自绘进度条「点哪跳哪」：RemoteViews 没有 seek 回调桥，真正拖动做不到；
        // 改用叠在进度条上的 20 个透明按钮，每段跳到对应百分比。
        for (int i = 0; i < 20; i++) {
            int id = getResources().getIdentifier("sh" + i, "id", getPackageName());
            if (id == 0) continue;
            double target = curDurMs / 1000.0 * (i + 0.5) / 20.0;
            rv.setOnClickPendingIntent(id, act("seek:" + target));
        }

        if (big) {
            rv.setTextViewText(R.id.pos, mmss(curPosMs));
            rv.setTextViewText(R.id.dur, mmss(curDurMs));
            rv.setOnClickPendingIntent(R.id.btn_lyric, lyricIntent());
            rv.setImageViewBitmap(R.id.btn_lyric, icon(IC_WORD));
            rv.setImageViewBitmap(R.id.btn_fav, icon(curFav ? IC_HEART_ON : IC_HEART));
            rv.setOnClickPendingIntent(R.id.btn_fav, act("fav"));
        }

        rv.setImageViewBitmap(R.id.btn_play, icon(curPlaying ? IC_PAUSE : IC_PLAY));
        rv.setOnClickPendingIntent(R.id.btn_play, act(curPlaying ? "pause" : "play"));
        rv.setImageViewBitmap(R.id.btn_prev, icon(IC_PREV));
        rv.setImageViewBitmap(R.id.btn_next, icon(IC_NEXT));
        rv.setOnClickPendingIntent(R.id.btn_prev, act("prev"));
        rv.setOnClickPendingIntent(R.id.btn_next, act("next"));
        return rv;
    }

    private Notification buildNotification() {
        Intent open = new Intent(this, MainActivity.class);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= 23) flags |= PendingIntent.FLAG_IMMUTABLE;
        PendingIntent pi = PendingIntent.getActivity(this, 0, open, flags);

        if ("media".equals(cardMode) && Build.VERSION.SDK_INT >= 23) {
            return buildMediaNotification(pi);
        }

        // 只发一张大卡：收起态也用 big 布局。华为锁屏会拿 customContentView 去画，
        // 之前小卡被画到锁屏上，才出现「QQ 音乐大卡 / 我们小卡」的落差。
        // 两处各建一个实例，不复用同一个 RemoteViews 对象。
        // 收起态和展开态各用一个 RemoteViews 实例，不复用同一对象。
        RemoteViews collapsed = fill(new RemoteViews(getPackageName(), R.layout.notify_big), true);
        RemoteViews expanded = fill(new RemoteViews(getPackageName(), R.layout.notify_big), true);

        Notification.Builder b = (Build.VERSION.SDK_INT >= 26)
                ? new Notification.Builder(this, CH)
                : new Notification.Builder(this);
        b.setSmallIcon(curPlaying ? android.R.drawable.ic_media_play
                                  : android.R.drawable.ic_media_pause)
                .setContentTitle(curTitle)
                .setContentText(curArtist)
                .setContentIntent(pi)
                .setCategory(Notification.CATEGORY_TRANSPORT)   // 不设这条系统不当播放器，锁屏不出卡片
                .setOnlyAlertOnce(true)
                .setOngoing(curPlaying)
                .setShowWhen(false)
                .setVisibility(Notification.VISIBILITY_PUBLIC)
                .setCustomContentView(collapsed)
                .setCustomBigContentView(expanded);

        // DecoratedMediaCustomViewStyle 才是「自定义布局 + 媒体会话」的正规组合。
        // 光设 MediaStyle 会把上面两张自定义视图冲掉，进度条就没了。
        if (Build.VERSION.SDK_INT >= 24) {
            b.setStyle(new Notification.DecoratedMediaCustomViewStyle()
                    .setMediaSession(session.getSessionToken()));
        } else if (Build.VERSION.SDK_INT >= 21) {
            b.setStyle(new Notification.MediaStyle()
                    .setMediaSession(session.getSessionToken()));
        }
        return b.build();
    }

    /** 系统 MediaStyle 模板：进度由 PlaybackState.setPosition 驱动，按钮用 addAction。
     *  样式系统说了算，不能自定义尺寸——用来和自绘方案做人工对比。 */
    private Notification buildMediaNotification(PendingIntent pi) {
        Notification.Builder b = (Build.VERSION.SDK_INT >= 26)
                ? new Notification.Builder(this, CH)
                : new Notification.Builder(this);

        Notification.Action lyric = new Notification.Action.Builder(
                Icon.createWithBitmap(icon(IC_WORD)), "词", lyricIntent()).build();
        Notification.Action prev = new Notification.Action.Builder(
                Icon.createWithBitmap(icon(IC_PREV)), "上一首", act("prev")).build();
        Notification.Action play = new Notification.Action.Builder(
                Icon.createWithBitmap(icon(curPlaying ? IC_PAUSE : IC_PLAY)),
                curPlaying ? "暂停" : "播放",
                act(curPlaying ? "pause" : "play")).build();
        Notification.Action next = new Notification.Action.Builder(
                Icon.createWithBitmap(icon(IC_NEXT)), "下一首", act("next")).build();
        Notification.Action fav = new Notification.Action.Builder(
                Icon.createWithBitmap(icon(curFav ? IC_HEART_ON : IC_HEART)), "收藏", act("fav")).build();

        b.setSmallIcon(curPlaying ? android.R.drawable.ic_media_play
                                  : android.R.drawable.ic_media_pause)
                .setContentTitle(curTitle)
                .setContentText(curArtist)
                .setContentIntent(pi)
                .setCategory(Notification.CATEGORY_TRANSPORT)
                .setOnlyAlertOnce(true)
                .setOngoing(curPlaying)
                .setShowWhen(false)
                .setVisibility(Notification.VISIBILITY_PUBLIC);

        // 华为的系统媒体卡读的是通知自带的进度，光喂 PlaybackState 不动。
        // 两条路都喂：AOSP 读 session 位置，厂商模板读这个 progress。
        if (curDurMs > 0) {
            int pct = (int) (1000L * curPosMs / curDurMs);
            if (pct < 0) pct = 0;
            if (pct > 1000) pct = 1000;
            b.setProgress(1000, pct, false);
        }

        b.addAction(lyric)
                .addAction(prev)
                .addAction(play)
                .addAction(next)
                .addAction(fav);

        Bitmap art = currentArt();
        if (art != null)
            b.setLargeIcon(Bitmap.createScaledBitmap(art, dp(128), dp(128), true));

        Notification.MediaStyle style = new Notification.MediaStyle()
                .setMediaSession(session.getSessionToken());
        // 收起态只留 3 个按钮，避免挤；展开态五个全显示。
        if (Build.VERSION.SDK_INT >= 24) style.setShowActionsInCompactView(1, 2, 3);
        else style.setShowActionsInCompactView(1, 2, 3);
        b.setStyle(style);
        return b.build();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String a = (intent == null) ? null : intent.getAction();
        if (a != null) {
            // ★ 自绘卡（cardMode=custom，默认就是这个）的按钮走的是
            //   PendingIntent.getService -> 这里，**不经过 MediaSession.Callback**。
            //   所以 onPlay/onPause 里那句「立刻翻图标」对自绘卡一次都没生效过。
            //   用户按播放，图标一动不动、也没有任何提示 —— 看上去就是「点不动」，
            //   可实际上指令可能已经发进网页了，只是网页那边在慢慢兜底。
            //   这里跟 session 那条路拉齐：先翻图标，再发指令。
            if ("play".equals(a)) mkPlaying();
            else if ("pause".equals(a)) mkPaused();
            cmd(a);   // 通知按钮点进来
        }
        return START_STICKY;
    }

    @Override
    public IBinder onBind(Intent intent) { return null; }

    @Override
    public void onDestroy() {
        inst = null;
        ui.removeCallbacks(mpTick);
        if (mp != null) { try { mp.release(); } catch (Throwable t) { } mp = null; }
        if (focusHeld && am != null) {
            try {
                if (Build.VERSION.SDK_INT >= 26 && focusReq != null) am.abandonAudioFocusRequest(focusReq);
                else am.abandonAudioFocus(focusCb);
            } catch (Throwable t) { }
            focusHeld = false;
        }
        if (session != null) { session.setActive(false); session.release(); }
        super.onDestroy();
    }
}
