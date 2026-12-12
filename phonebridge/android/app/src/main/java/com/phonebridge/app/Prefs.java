package com.phonebridge.app;

import android.content.Context;
import android.content.SharedPreferences;
import android.net.Uri;

/** Small wrapper around the saved connection settings. */
final class Prefs {
    private Prefs() {}

    private static SharedPreferences sp(Context c) {
        return c.getApplicationContext().getSharedPreferences("pb", Context.MODE_PRIVATE);
    }

    static String host(Context c) { return sp(c).getString("host", ""); }
    static int port(Context c) { return sp(c).getInt("port", 8765); }
    static String token(Context c) { return sp(c).getString("token", ""); }
    static boolean enabled(Context c) { return sp(c).getBoolean("enabled", false); }
    static boolean autoSend(Context c) { return sp(c).getBoolean("autoSend", true); }

    static void setAutoSend(Context c, boolean on) {
        sp(c).edit().putBoolean("autoSend", on).apply();
    }

    static boolean isPaired(Context c) {
        return !host(c).isEmpty() && !token(c).isEmpty();
    }

    static String baseUrl(Context c) {
        return "http://" + host(c) + ":" + port(c);
    }

    static void setEnabled(Context c, boolean on) {
        sp(c).edit().putBoolean("enabled", on).apply();
    }

    static void setHost(Context c, String host, int port) {
        sp(c).edit().putString("host", host).putInt("port", port).apply();
    }

    static void savePair(Context c, String host, int port, String token) {
        sp(c).edit().putString("host", host).putInt("port", port).putString("token", token).apply();
    }

    /**
     * Accepts either the app link (phonebridge://pair?h=IP&p=PORT&t=TOKEN)
     * or the phone address shown on the PC (http://IP:PORT/?t=TOKEN).
     * Returns true when it found a usable address and saved it.
     */
    static boolean savePairFrom(Context c, Uri u) {
        if (u == null) return false;
        String scheme = u.getScheme();
        String host, token;
        int port;
        try {
            if ("phonebridge".equalsIgnoreCase(scheme)) {
                host = u.getQueryParameter("h");
                token = u.getQueryParameter("t");
                String p = u.getQueryParameter("p");
                port = (p == null || p.isEmpty()) ? 8765 : Integer.parseInt(p);
            } else if ("http".equalsIgnoreCase(scheme)) {
                host = u.getHost();
                token = u.getQueryParameter("t");
                port = u.getPort() > 0 ? u.getPort() : 80;
            } else {
                return false;
            }
        } catch (RuntimeException e) {
            return false;
        }
        if (host == null || host.isEmpty() || token == null || token.length() < 8) return false;
        if (port <= 0 || port > 65535) return false;
        savePair(c, host, port, token);
        return true;
    }

    static boolean savePairFrom(Context c, String text) {
        if (text == null) return false;
        String t = text.trim();
        if (t.isEmpty()) return false;
        if (!t.contains("://")) t = "http://" + t;
        return savePairFrom(c, Uri.parse(t));
    }
}
