package com.biozzz.musicbox;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;
import android.view.Gravity;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

/**
 * 崩溃时显示的错误页：把异常原文完整画在屏幕上，不再弹系统的「屡次崩溃」。
 * 用户能截图，也能点「复制」粘出来。
 */
public class CrashActivity extends Activity {
    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        String msg = getIntent().getStringExtra("msg");
        if (msg == null || msg.isEmpty()) msg = "未知异常（没有拿到消息）";
        final String finalMsg = msg;

        int pad = 22;
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(0xFF141414);
        root.setPadding(pad, pad, pad, pad);

        TextView title = new TextView(this);
        title.setText("曲库出错了");
        title.setTextColor(0xFFE78989);
        title.setTextSize(20);
        title.setPadding(0, 0, 0, 18);
        root.addView(title);

        TextView hint = new TextView(this);
        hint.setText("把下面这段发给开发者，能直接定位到哪一行：");
        hint.setTextColor(0xFF8A8A8A);
        hint.setTextSize(13);
        hint.setPadding(0, 0, 0, 12);
        root.addView(hint);

        ScrollView sv = new ScrollView(this);
        TextView detail = new TextView(this);
        detail.setText(msg);
        detail.setTextColor(0xFF9FE8C9);
        detail.setTextSize(14);
        detail.setBackgroundColor(0xFF1D1D1D);
        detail.setPadding(16, 16, 16, 16);
        sv.addView(detail, new ScrollView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        root.addView(sv, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        Button copy = new Button(this);
        copy.setText("复制错误");
        copy.setOnClickListener(v -> {
            android.content.ClipboardManager cm = (android.content.ClipboardManager)
                    getSystemService(CLIPBOARD_SERVICE);
            if (cm != null) cm.setPrimaryClip(
                    android.content.ClipData.newPlainText("曲库错误", finalMsg));
        });
        root.addView(copy, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        Button restart = new Button(this);
        restart.setText("重新打开");
        restart.setOnClickListener(v -> {
            Intent i = getBaseContext().getPackageManager()
                    .getLaunchIntentForPackage(getBaseContext().getPackageName());
            if (i != null) {
                i.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_NEW_TASK);
                startActivity(i);
            }
            finish();
        });
        root.addView(restart, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        setContentView(root);
    }
}
