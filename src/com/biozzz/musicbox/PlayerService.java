package com.biozzz.musicbox;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Rect;
import android.media.MediaMetadata;
import android.media.session.MediaSession;
import android.media.session.PlaybackState;
import android.os.Build;
import android.os.IBinder;
import android.util.Log;

/**
 * 前台服务：持有一个原生 MediaSession + 媒体样式通知。
 * 系统看到这个会话，才会在通知栏/锁屏显示卡片，蓝牙耳机按键也才会派发过来。
 *
 * 声音不在这里放——播放仍在 WebView 的 <audio>。本服务只做“冒充播放器”：
 * 收到按键 -> 通过 MainActivity.runJs 指挥网页；网页状态变化 -> 这里更新卡片。
 */
public class PlayerService extends Service {

    static final String TAG = "MusicBox";
    /** 通道 id 带 v2：旧版是 IMPORTANCE_LOW，系统归到「其他(静默)」，锁屏不显示。
     *  channel 的重要性一旦建好就只能由用户改，代码改不动，所以只能换 id 重建。 */
    static final String CH = "playback_v2";
    static final String CH_OLD = "playback";
    static final int NID = 1001;

    private static PlayerService inst;
    private MediaSession session;
    private String curTitle = "曲库", curArtist = "";
    private boolean curPlaying = false;
    private long curPosMs = 0, curDurMs = 0;
    private String artFor = null;
    private Bitmap artBmp = null;

    /** 网页上报时服务可能还没 onCreate，状态先落这儿，服务起来再补一次。 */
    private static String pTitle = "曲库", pArtist = "";
    private static boolean pPlaying = false, pHasPending = false;
    private static double pPos = 0, pDur = 0;

    static PlayerService get() { return inst; }

    static void put(String title, String artist, boolean playing, double pos, double dur) {
        pTitle = (title == null || title.isEmpty()) ? "曲库" : title;
        pArtist = (artist == null) ? "" : artist;
        pPlaying = playing;
        pPos = pos;
        pDur = dur;
        pHasPending = true;
    }

    @Override
    public void onCreate() {
        super.onCreate();
        inst = this;

        if (Build.VERSION.SDK_INT >= 26) {
            NotificationManager nm = getSystemService(NotificationManager.class);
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
        session.setCallback(new MediaSession.Callback() {
            @Override public void onPlay()        { cmd("play"); }
            @Override public void onPause()       { cmd("pause"); }
            @Override public void onSkipToNext()  { cmd("next"); }
            @Override public void onSkipToPrevious(){ cmd("prev"); }
            @Override public void onSeekTo(long pos) { cmd("seek:" + (pos / 1000.0)); }
            @Override public void onStop()        { cmd("pause"); }
        });
        session.setActive(true);
        Log.i(TAG, "service created, session active");

        // 关键：startForegroundService 之后 5 秒内必须 startForeground，
        // 否则系统直接 RemoteServiceException 杀进程 —— 卡片永远出不来。
        if (pHasPending) update(pTitle, pArtist, pPlaying, pPos, pDur);
        else startForeground(NID, buildNotification());
    }

    /** 指挥网页执行动作。 */
    private void cmd(String action) {
        Log.i(TAG, "cmd -> " + action);
        String js;
        if (action.startsWith("seek:")) {
            js = "window.__nativeCmd && window.__nativeCmd('seek'," + action.substring(5) + ")";
        } else {
            js = "window.__nativeCmd && window.__nativeCmd('" + action + "')";
        }
        MainActivity.runJs(js);
    }

    /** 网页上报状态后调用：更新卡片 + 元数据 + 前台通知。 */
    void update(String title, String artist, boolean playing, double pos, double dur) {
        curTitle = (title == null || title.isEmpty()) ? "曲库" : title;
        curArtist = (artist == null) ? "" : artist;
        curPlaying = playing;
        curPosMs = (long) (pos * 1000);
        curDurMs = (long) (dur * 1000);

        MediaMetadata.Builder m = new MediaMetadata.Builder()
                .putString(MediaMetadata.METADATA_KEY_TITLE, curTitle)
                .putString(MediaMetadata.METADATA_KEY_ARTIST, curArtist)
                .putString(MediaMetadata.METADATA_KEY_ALBUM, "曲库")
                .putLong(MediaMetadata.METADATA_KEY_DURATION, curDurMs);
        Bitmap art = makeArt(curTitle);
        if (art != null) m.putBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART, art);

        session.setMetadata(m.build());
        session.setPlaybackState(new PlaybackState.Builder()
                .setActions(PlaybackState.ACTION_PLAY | PlaybackState.ACTION_PAUSE
                        | PlaybackState.ACTION_PLAY_PAUSE | PlaybackState.ACTION_SKIP_TO_NEXT
                        | PlaybackState.ACTION_SKIP_TO_PREVIOUS | PlaybackState.ACTION_SEEK_TO
                        | PlaybackState.ACTION_STOP)
                .setState(playing ? PlaybackState.STATE_PLAYING : PlaybackState.STATE_PAUSED,
                        curPosMs, 1f)
                .build());

        Notification n = buildNotification();
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK);
        } else {
            startForeground(NID, n);
        }
    }

    /** 现场画一张封面：深色渐变底 + 歌名首字。避免依赖本地图片被拦。 */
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
            artBmp = bmp;
            return bmp;
        } catch (Throwable t) {
            Log.w(TAG, "art fail: " + t);
            return null;
        }
    }

    private PendingIntent act(String a) {
        Intent i = new Intent(this, PlayerService.class).setAction(a);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= 23) flags |= PendingIntent.FLAG_IMMUTABLE;
        return PendingIntent.getService(this, a.hashCode(), i, flags);
    }

    private Notification buildNotification() {
        Intent open = new Intent(this, MainActivity.class);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= 23) flags |= PendingIntent.FLAG_IMMUTABLE;
        PendingIntent pi = PendingIntent.getActivity(this, 0, open, flags);

        Notification.Action prev = new Notification.Action.Builder(
                ico("prev"), "上一首", act("prev")).build();
        Notification.Action next = new Notification.Action.Builder(
                ico("next"), "下一首", act("next")).build();
        Notification.Action pp = new Notification.Action.Builder(
                ico(curPlaying ? "pause" : "play"), curPlaying ? "暂停" : "播放",
                act(curPlaying ? "pause" : "play")).build();

        Notification.Builder b = (Build.VERSION.SDK_INT >= 26)
                ? new Notification.Builder(this, CH)
                : new Notification.Builder(this);
        b.setSmallIcon(android.R.drawable.ic_media_play)
                .setContentTitle(curTitle)
                .setContentText(curArtist)
                .setContentIntent(pi)
                .setCategory(Notification.CATEGORY_TRANSPORT)   // 不设这条系统不当播放器，锁屏不出卡片
                .setOnlyAlertOnce(true)
                .setOngoing(curPlaying)
                .setShowWhen(false)
                .setVisibility(Notification.VISIBILITY_PUBLIC)
                .addAction(prev).addAction(pp).addAction(next);

        // 通知/锁屏卡片上的进度条。网页每秒上报一次播放位置，这里跟着走。
        // 时长还没拿到就不设，免得出现一条假进度。
        if (curDurMs > 0) {
            b.setProgress((int) Math.min(Integer.MAX_VALUE, curDurMs),
                    (int) Math.max(0, Math.min(curPosMs, curDurMs)), false);
        }

        if (Build.VERSION.SDK_INT >= 21) {
            Notification.MediaStyle st = new Notification.MediaStyle()
                    .setMediaSession(session.getSessionToken())
                    .setShowActionsInCompactView(0, 1, 2);
            b.setStyle(st);
        }
        return b.build();
    }

    private android.graphics.drawable.Icon ico(String which) {
        int res;
        if (which.equals("next")) res = android.R.drawable.ic_media_next;
        else if (which.equals("prev")) res = android.R.drawable.ic_media_previous;
        else if (which.equals("pause")) res = android.R.drawable.ic_media_pause;
        else res = android.R.drawable.ic_media_play;
        return android.graphics.drawable.Icon.createWithResource(this, res);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && intent.getAction() != null) {
            cmd(intent.getAction());   // 通知按钮点进来
        }
        return START_STICKY;
    }

    @Override
    public IBinder onBind(Intent intent) { return null; }

    @Override
    public void onDestroy() {
        inst = null;
        if (session != null) { session.setActive(false); session.release(); }
        super.onDestroy();
    }
}
