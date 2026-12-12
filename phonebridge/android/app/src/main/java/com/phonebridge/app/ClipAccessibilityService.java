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
        } catch (RuntimeException ignored) {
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
    public void onAccessibilityEvent(AccessibilityEvent e) {
        if (e == null || !Prefs.isPaired(this) || !Prefs.autoSend(this)) return;
        CharSequence pkg = e.getPackageName();
        if (pkg != null && getPackageName().contentEquals(pkg)) return;
        if (SystemClock.elapsedRealtime() < BridgeService.suppressAutoUntil) return;

        StringBuilder sb = new StringBuilder();
        for (CharSequence t : e.getText()) {
            if (t != null) sb.append(t).append(' ');
        }
        if (e.getContentDescription() != null) sb.append(e.getContentDescription());
        String words = sb.toString().trim().toLowerCase(Locale.ROOT);
        if (words.isEmpty() || words.contains("붙여넣") || words.contains("paste")) return;

        boolean hit = false;
        int type = e.getEventType();
        if (type == AccessibilityEvent.TYPE_VIEW_CLICKED) {
            // A short button label such as 복사, 링크 복사, 이미지 복사, Copy, Copy link
            hit = words.length() <= 24 && (words.contains("복사") || words.contains("copy"));
        } else if (type == AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED
                && !(e.getParcelableData() instanceof Notification)) {
            // A toast such as "클립보드에 복사했습니다" / "Copied to clipboard"
            hit = words.contains("복사") || words.contains("copied") || words.contains("클립보드") || words.contains("clipboard");
        }
        if (hit) {
            main.removeCallbacks(launch);
            main.postDelayed(launch, 400); // give the app a moment to finish copying
        }
    }

    @Override
    public void onInterrupt() {
    }
}
