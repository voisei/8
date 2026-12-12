package com.phonebridge.app;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.widget.Toast;

/**
 * Invisible screen: Android only lets an app read the clipboard while it is in front,
 * so this pops up for a moment, reads it, sends it to the PC and closes.
 */
public class SendClipActivity extends Activity {
    static final String EXTRA_AUTO = "auto";

    private static String lastSentKey = "";
    private static long lastSentAt;

    private boolean done;
    private boolean auto;
    private final Handler main = new Handler(Looper.getMainLooper());

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        auto = getIntent().getBooleanExtra(EXTRA_AUTO, false);
        main.postDelayed(() -> {
            if (!done) DebugLog.add(this, "⚠️ 화면이 앞으로 나오지 못해서 클립보드를 못 읽었어요");
            close();
        }, 2500); // never stay around if focus doesn't come
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (!hasFocus || done) return;
        done = true;
        sendClipboard(this, auto);
        close();
    }

    @SuppressWarnings("deprecation")
    private void close() {
        if (isFinishing()) return;
        finish();
        overridePendingTransition(0, 0);
    }

    /**
     * Reads the clipboard (caller must be in front) and sends it to the PC in the background.
     * auto = triggered by the 「복사」 detector: stay quiet and skip things already sent.
     */
    static void sendClipboard(Activity a, boolean auto) {
        final Context app = a.getApplicationContext();
        if (!Prefs.isPaired(app)) {
            if (!auto) Toast.makeText(app, "먼저 PhoneBridge 앱에서 PC를 연결해 주세요", Toast.LENGTH_LONG).show();
            return;
        }
        ClipboardManager cm = a.getSystemService(ClipboardManager.class);
        ClipData cd = cm == null ? null : cm.getPrimaryClip();
        if (cd == null || cd.getItemCount() == 0) {
            DebugLog.add(app, "📭 클립보드가 비어 있거나 읽기가 막혔어요");
            if (!auto) Toast.makeText(app, "클립보드가 비어 있어요 🙂", Toast.LENGTH_SHORT).show();
            return;
        }
        ClipData.Item item = cd.getItemAt(0);
        Uri uri = item.getUri();
        String type = uri == null ? null : a.getContentResolver().getType(uri);
        final boolean isImage = uri != null && type != null && type.startsWith("image/");

        final String text;
        final String key;
        if (isImage) {
            DebugLog.add(app, "🖼️ 클립보드에 이미지가 있어요 (" + type + ")");
            if (ClipProvider.isOurs(uri)) {
                DebugLog.add(app, "↩️ PC에서 온 이미지라 다시 안 보내요");
                if (!auto) Toast.makeText(app, "PC에서 온 이미지라 이미 PC에 있어요 🙂", Toast.LENGTH_SHORT).show();
                return;
            }
            text = null;
            key = "u:" + uri;
        } else {
            CharSequence t = item.coerceToText(a);
            text = t == null ? "" : t.toString();
            if (text.trim().isEmpty()) {
                if (!auto) Toast.makeText(app, "클립보드가 비어 있어요 🙂", Toast.LENGTH_SHORT).show();
                return;
            }
            DebugLog.add(app, "📝 클립보드 글: 「" + DebugLog.shorten(text, 15) + "」");
            if (auto && text.equals(BridgeService.lastFromPc)) { // it came from the PC
                DebugLog.add(app, "↩️ PC에서 온 글이라 다시 안 보내요");
                return;
            }
            key = "t:" + text;
        }
        long now = SystemClock.elapsedRealtime();
        if (auto && key.equals(lastSentKey) && now - lastSentAt < 60_000) {
            DebugLog.add(app, "↩️ 방금 보낸 것과 같아서 건너뛰었어요");
            return;
        }
        lastSentKey = key;
        lastSentAt = now;

        final Handler main = new Handler(Looper.getMainLooper());
        new Thread(() -> {
            String msg;
            try {
                if (isImage) {
                    Api.sendImage(app, uri);
                    msg = "🖼️ 이미지를 PC로 보냈어요! PC에서 Ctrl+V";
                } else {
                    Api.sendText(app, text);
                    msg = auto ? "💻 PC로 보냈어요" : "✅ PC로 보냈어요! PC에서 Ctrl+V 하세요";
                }
                DebugLog.add(app, "✅ PC로 보냈어요");
            } catch (Api.UnsupportedImageException e) {
                msg = "😥 이 이미지 형식은 PC로 못 보내요";
                DebugLog.add(app, "❌ 이미지 형식을 PC가 못 읽어요");
            } catch (Exception e) {
                lastSentKey = ""; // allow retry
                msg = "😥 PC로 보내지 못했어요. PC 프로그램이 켜져 있나요?";
                DebugLog.add(app, "❌ 보내기 실패: " + e.getClass().getSimpleName() + " " + DebugLog.shorten(e.getMessage(), 40));
            }
            final String m = msg;
            main.post(() -> Toast.makeText(app, m, Toast.LENGTH_SHORT).show());
        }).start();
    }
}
