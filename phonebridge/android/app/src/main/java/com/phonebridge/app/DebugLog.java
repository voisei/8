package com.phonebridge.app;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.SystemClock;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/** A short "what happened" list shown in the app, to find out where copying gets stuck. */
final class DebugLog {
    private DebugLog() {}

    private static final int MAX_LINES = 40;
    /** While this is in the future, every tapped button's label is logged (diagnostic mode). */
    static volatile long verboseUntil;

    private static SharedPreferences sp(Context c) {
        return c.getApplicationContext().getSharedPreferences("pb_log", Context.MODE_PRIVATE);
    }

    static boolean verbose() {
        return SystemClock.elapsedRealtime() < verboseUntil;
    }

    static synchronized void add(Context c, String line) {
        String time = new SimpleDateFormat("HH:mm:ss", Locale.KOREA).format(new Date());
        String old = sp(c).getString("log", "");
        StringBuilder sb = new StringBuilder(time).append("  ").append(line.replace('\n', ' '));
        if (!old.isEmpty()) sb.append('\n').append(old);
        String[] lines = sb.toString().split("\n");
        if (lines.length > MAX_LINES) {
            StringBuilder cut = new StringBuilder();
            for (int i = 0; i < MAX_LINES; i++) {
                if (i > 0) cut.append('\n');
                cut.append(lines[i]);
            }
            sb = cut;
        }
        sp(c).edit().putString("log", sb.toString()).apply();
    }

    static String get(Context c) {
        return sp(c).getString("log", "");
    }

    static void clear(Context c) {
        sp(c).edit().remove("log").apply();
    }

    static String shorten(String s, int max) {
        String one = s == null ? "" : s.replace('\n', ' ').trim();
        return one.length() > max ? one.substring(0, max) + "…" : one;
    }
}
