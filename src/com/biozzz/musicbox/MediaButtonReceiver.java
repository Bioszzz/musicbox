package com.biozzz.musicbox;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.media.session.MediaSession;
import android.view.KeyEvent;

/** 媒体按钮接收器：耳机/系统按键 → 转给 MediaSession，由 Callback 处理播放/暂停/切歌。
 *  三家播放器（QQ音乐/网易云/喜马拉雅）的会话都有 mediaButtonReceiver，我们没有，
 *  这 currently 是唯一查到的结构差异。 */
public class MediaButtonReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context ctx, Intent intent) {
        if (intent == null || !Intent.ACTION_MEDIA_BUTTON.equals(intent.getAction())) return;
        KeyEvent key = intent.getParcelableExtra(Intent.EXTRA_KEY_EVENT);
        if (key == null) return;
        MediaSession s = PlayerService.getSession();
        if (s != null) s.getController().dispatchMediaButtonEvent(key);
    }
}
