package com.phonebridge.app;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.widget.Toast;

/**
 * Invisible screen: Android only lets an app read the clipboard while it is in front,
 * so this pops up for a moment, reads it, sends it to the PC and closes.
 */
public class SendClipActivity extends Activity {
    private boolean done;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (!hasFocus || done) return;
        done = true;
        sendClipboard(this);
        finish();
    }

    /** Reads the clipboard (caller must be in front) and sends it to the PC in the background. */
    static void sendClipboard(Activity a) {
        final Context app = a.getApplicationContext();
        if (!Prefs.isPaired(app)) {
            Toast.makeText(app, "먼저 PhoneBridge 앱에서 PC를 연결해 주세요", Toast.LENGTH_LONG).show();
            return;
        }
        String text = null;
        ClipboardManager cm = a.getSystemService(ClipboardManager.class);
        ClipData cd = cm == null ? null : cm.getPrimaryClip();
        if (cd != null && cd.getItemCount() > 0) {
            CharSequence t = cd.getItemAt(0).coerceToText(a);
            if (t != null) text = t.toString();
        }
        if (text == null || text.trim().isEmpty()) {
            Toast.makeText(app, "클립보드가 비어 있어요 🙂", Toast.LENGTH_SHORT).show();
            return;
        }
        final String s = text;
        final Handler main = new Handler(Looper.getMainLooper());
        new Thread(() -> {
            String msg;
            try {
                Api.sendText(app, s);
                msg = "✅ PC로 보냈어요! PC에서 Ctrl+V 하세요";
            } catch (Exception e) {
                msg = "😥 PC로 보내지 못했어요. PC 프로그램이 켜져 있나요?";
            }
            final String m = msg;
            main.post(() -> Toast.makeText(app, m, Toast.LENGTH_SHORT).show());
        }).start();
    }
}
