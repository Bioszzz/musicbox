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
import android.widget.RemoteViews;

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
    private MediaSession session;
    private NotificationManager nm;
    private String curTitle = "曲库", curArtist = "";
    private boolean curPlaying = false, curFav = false;
    private long curPosMs = 0, curDurMs = 0;
    private String artFor = null;
    private Bitmap artBmp = null;

    /** 网页上报时服务可能还没 onCreate，状态先落这儿，服务起来再补一次。 */
    private static String pTitle = "曲库", pArtist = "";
    private static boolean pPlaying = false, pFav = false, pHasPending = false;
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

    /** 收藏状态由网页那头同步过来，只落静态字段，等下一次 update 一起画，避免重复 notify。 */
    static void putFav(boolean fav) { pFav = fav; }

    @Override
    public void onCreate() {
        super.onCreate();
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
        curFav = pFav;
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

    /** 填充一张卡片布局：收起态和展开态共用一套数据绑定。 */
    private RemoteViews fill(RemoteViews rv, boolean big) {
        Bitmap art = makeArt(curTitle);
        if (art != null) rv.setImageViewBitmap(R.id.art, art);

        rv.setTextViewText(R.id.title, curTitle);
        rv.setTextViewText(R.id.artist, curArtist);

        int p = 0;
        if (curDurMs > 0) p = (int) (1000L * Math.max(0, Math.min(curPosMs, curDurMs)) / curDurMs);
        rv.setProgressBar(R.id.seek, 1000, p, false);

        if (big) {
            rv.setTextViewText(R.id.pos, mmss(curPosMs));
            rv.setTextViewText(R.id.dur, mmss(curDurMs));
            rv.setOnClickPendingIntent(R.id.btn_lyric, lyricIntent());
            rv.setImageViewResource(R.id.btn_fav,
                    curFav ? android.R.drawable.btn_star_big_on
                           : android.R.drawable.btn_star_big_off);
            rv.setOnClickPendingIntent(R.id.btn_fav, act("fav"));
            // 图标统一染白，跟深色卡片一致
            rv.setInt(R.id.btn_lyric, "setColorFilter", Color.WHITE);
            rv.setInt(R.id.btn_fav, "setColorFilter", Color.WHITE);
        }

        rv.setImageViewResource(R.id.btn_play,
                curPlaying ? android.R.drawable.ic_media_pause : android.R.drawable.ic_media_play);
        rv.setOnClickPendingIntent(R.id.btn_play, act(curPlaying ? "pause" : "play"));
        rv.setOnClickPendingIntent(R.id.btn_prev, act("prev"));
        rv.setOnClickPendingIntent(R.id.btn_next, act("next"));
        rv.setInt(R.id.btn_play, "setColorFilter", Color.WHITE);
        rv.setInt(R.id.btn_prev, "setColorFilter", Color.WHITE);
        rv.setInt(R.id.btn_next, "setColorFilter", Color.WHITE);
        return rv;
    }

    private Notification buildNotification() {
        Intent open = new Intent(this, MainActivity.class);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= 23) flags |= PendingIntent.FLAG_IMMUTABLE;
        PendingIntent pi = PendingIntent.getActivity(this, 0, open, flags);

        RemoteViews small = fill(new RemoteViews(getPackageName(), R.layout.notify_small), false);
        RemoteViews big = fill(new RemoteViews(getPackageName(), R.layout.notify_big), true);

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
                .setCustomContentView(small)
                .setCustomBigContentView(big);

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
