package com.phonebridge.app;

import android.accessibilityservice.AccessibilityService;
import android.app.Notification;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;

import java.util.Locale;

/**
 * Notices the moment you tap "복사"/"Copy" (or an app shows a "copied" message)
 * and sends the new clipboard to the PC. It only looks at the words on the tapped
 * button / message; nothing on the screen is stored or sent anywhere.
 */
public class ClipAccessibilityService extends AccessibilityService {
    private final Handler main = new Handler(Looper.getMainLooper());
    private long lastLaunch;

    private final Runnable launch = () -> {
        long now = SystemClock.elapsedRealtime();
        if (now - lastLaunch < 800 || now < BridgeService.suppressAutoUntil) return;
        lastLaunch = now;
        try {
            Intent i = new Intent(this, SendClipActivity.class)
                    .putExtra(SendClipActivity.EXTRA_AUTO, true)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                            | Intent.FLAG_ACTIVITY_NO_ANIMATION
                            | Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS);
            startActivity(i);
        } catch (RuntimeException ex) {
            DebugLog.add(this, "❌ 클립보드 읽는 화면을 못 띄웠어요: " + ex.getClass().getSimpleName());
        }
    };

    static boolean isEnabled(Context c) {
        String s = Settings.Secure.getString(c.getContentResolver(), Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
        if (s == null) return false;
        ComponentName me = new ComponentName(c, ClipAccessibilityService.class);
        for (String part : s.split(":")) {
            if (part.equalsIgnoreCase(me.flattenToString()) || part.equalsIgnoreCase(me.flattenToShortString())) {
                return true;
            }
        }
        return false;
    }

    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        DebugLog.add(this, "🟢 복사 감지 기능이 켜졌어요");
    }

    /** Label of a tapped view: its own text, description and id, plus its children's text. */
    private static void collect(AccessibilityNodeInfo n, StringBuilder sb, int depth, int[] budget) {
        if (n == null || budget[0]-- <= 0) return;
        if (n.getText() != null) sb.append(n.getText()).append(' ');
        if (n.getContentDescription() != null) sb.append(n.getContentDescription()).append(' ');
        String id = n.getViewIdResourceName();
        if (id != null) {
            String tail = id.substring(id.indexOf('/') + 1).toLowerCase(Locale.ROOT);
            if (tail.contains("copy")) sb.append("[id:copy] ");
        }
        if (depth >= 2) return;
        for (int i = 0; i < n.getChildCount() && budget[0] > 0; i++) {
            collect(n.getChild(i), sb, depth + 1, budget);
        }
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent e) {
        if (e == null) return;
        CharSequence pkg = e.getPackageName();
        if (pkg != null && getPackageName().contentEquals(pkg)) return;
        int type = e.getEventType();
        boolean toast = type == AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED
                && !(e.getParcelableData() instanceof Notification);
        if (type != AccessibilityEvent.TYPE_VIEW_CLICKED && !toast) return;

        StringBuilder sb = new StringBuilder();
        for (CharSequence t : e.getText()) {
            if (t != null) sb.append(t).append(' ');
        }
        if (e.getContentDescription() != null) sb.append(e.getContentDescription()).append(' ');
        if (type == AccessibilityEvent.TYPE_VIEW_CLICKED) {
            // Some buttons keep their label in a child view: look inside.
            AccessibilityNodeInfo src = e.getSource();
            if (src != null) {
                StringBuilder inner = new StringBuilder();
                collect(src, inner, 0, new int[]{12});
                if (sb.length() == 0 || inner.indexOf("[id:copy]") >= 0) sb.append(inner);
            }
        }
        String words = sb.toString().trim().toLowerCase(Locale.ROOT);
        if (DebugLog.verbose()) {
            DebugLog.add(this, (toast ? "🔍 알림글 " : "🔍 누름 ") + "「" + DebugLog.shorten(words, 30) + "」 " + pkg);
        }
        if (words.isEmpty() || words.contains("붙여넣") || words.contains("paste")) return;

        boolean hit;
        if (!toast) {
            // A short button label such as 복사, 링크 복사, 이미지 복사, Copy, Copy link
            hit = words.contains("[id:copy]")
                    || (words.length() <= 30 && (words.contains("복사") || words.contains("copy")));
        } else {
            // A toast such as "클립보드에 복사했습니다" / "Copied to clipboard"
            hit = words.contains("복사") || words.contains("copied") || words.contains("클립보드") || words.contains("clipboard");
        }
        if (!hit) return;
        if (!Prefs.isPaired(this)) {
            DebugLog.add(this, "⚠️ 복사 감지했지만 PC 연결 정보가 없어요");
            return;
        }
        if (!Prefs.autoSend(this)) {
            DebugLog.add(this, "⏸️ 복사 감지했지만 「자동으로 보내기」가 꺼져 있어요");
            return;
        }
        if (SystemClock.elapsedRealtime() < BridgeService.suppressAutoUntil) return;
        DebugLog.add(this, "✂️ 복사 감지: 「" + DebugLog.shorten(words, 20) + "」 (" + pkg + ")");
        main.removeCallbacks(launch);
        main.postDelayed(launch, 400); // give the app a moment to finish copying
    }

    @Override
    public void onInterrupt() {
    }
}
