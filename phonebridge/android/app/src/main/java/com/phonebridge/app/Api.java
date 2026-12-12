package com.phonebridge.app;

import android.content.ContentResolver;
import android.content.Context;
import android.database.Cursor;
import android.net.ConnectivityManager;
import android.net.LinkAddress;
import android.net.LinkProperties;
import android.net.Network;
import android.net.Uri;
import android.provider.OpenableColumns;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.HttpURLConnection;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;

/** Talks to PhoneBridge.exe on the PC. All methods block: call them off the main thread. */
final class Api {
    private Api() {}

    static final int DISCOVERY_PORT = 8766;

    static class AuthException extends IOException {
        AuthException() { super("unauthorized"); }
    }

    interface Progress {
        void onProgress(long sent, long total, int fileIndex, int fileCount, String name);
    }

    private static HttpURLConnection open(Context c, String pathAndQuery, int readTimeoutMs) throws IOException {
        URL url = new URL(Prefs.baseUrl(c) + pathAndQuery);
        HttpURLConnection con = (HttpURLConnection) url.openConnection();
        con.setConnectTimeout(5000);
        con.setReadTimeout(readTimeoutMs);
        con.setUseCaches(false);
        con.setRequestProperty("X-Token", Prefs.token(c));
        return con;
    }

    private static String readAll(InputStream in) throws IOException {
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) > 0) bo.write(buf, 0, n);
        return new String(bo.toByteArray(), StandardCharsets.UTF_8);
    }

    private static String finish(HttpURLConnection con) throws IOException {
        int code = con.getResponseCode();
        if (code == 401) throw new AuthException();
        if (code < 200 || code >= 300) throw new IOException("HTTP " + code);
        try (InputStream in = con.getInputStream()) {
            return readAll(in);
        } finally {
            con.disconnect();
        }
    }

    /** Long-poll: waits (up to ~25 s on the PC side) for new clipboard items. */
    static JSONObject waitItems(Context c, long since, String instance) throws IOException {
        String q = "/api/wait?since=" + since + "&inst=" + URLEncoder.encode(instance, "UTF-8");
        HttpURLConnection con = open(c, q, 40000);
        try {
            return new JSONObject(finish(con));
        } catch (JSONException e) {
            throw new IOException("bad response", e);
        }
    }

    static void sendText(Context c, String text) throws IOException {
        HttpURLConnection con = open(c, "/api/text", 15000);
        con.setRequestMethod("POST");
        con.setDoOutput(true);
        con.setRequestProperty("Content-Type", "application/json; charset=utf-8");
        byte[] body;
        try {
            body = new JSONObject().put("text", text).toString().getBytes(StandardCharsets.UTF_8);
        } catch (JSONException e) {
            throw new IOException(e);
        }
        con.setFixedLengthStreamingMode(body.length);
        try (OutputStream out = con.getOutputStream()) {
            out.write(body);
        }
        finish(con);
    }

    static String displayName(Context c, Uri uri) {
        String name = null;
        try (Cursor cur = c.getContentResolver().query(uri, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (cur != null && cur.moveToFirst() && !cur.isNull(0)) name = cur.getString(0);
        } catch (RuntimeException ignored) {
        }
        if (name == null || name.isEmpty()) {
            name = uri.getLastPathSegment();
        }
        if (name == null || name.isEmpty()) name = "file";
        return name;
    }

    static long size(Context c, Uri uri) {
        try (Cursor cur = c.getContentResolver().query(uri, new String[]{OpenableColumns.SIZE}, null, null, null)) {
            if (cur != null && cur.moveToFirst() && !cur.isNull(0)) return cur.getLong(0);
        } catch (RuntimeException ignored) {
        }
        return -1;
    }

    /** Uploads the files as one multipart request. Returns the number of files sent. */
    static int upload(Context c, List<Uri> uris, Progress progress) throws IOException {
        ContentResolver cr = c.getContentResolver();
        List<String> names = new ArrayList<>();
        long total = 0;
        boolean known = true;
        for (Uri u : uris) {
            names.add(displayName(c, u));
            long s = size(c, u);
            if (s < 0) known = false; else total += s;
        }
        if (!known) total = -1;

        String boundary = "----PhoneBridge" + System.nanoTime();
        HttpURLConnection con = open(c, "/api/upload", 120000);
        con.setRequestMethod("POST");
        con.setDoOutput(true);
        con.setChunkedStreamingMode(64 * 1024);
        con.setRequestProperty("Content-Type", "multipart/form-data; boundary=" + boundary);

        long sent = 0;
        try (OutputStream out = new BufferedOutputStream(con.getOutputStream(), 64 * 1024)) {
            byte[] buf = new byte[64 * 1024];
            for (int i = 0; i < uris.size(); i++) {
                String safe = names.get(i).replace("\"", "%22").replace("\r", " ").replace("\n", " ");
                String head = "--" + boundary + "\r\n"
                        + "Content-Disposition: form-data; name=\"files\"; filename=\"" + safe + "\"\r\n"
                        + "Content-Type: application/octet-stream\r\n\r\n";
                out.write(head.getBytes(StandardCharsets.UTF_8));
                try (InputStream in = cr.openInputStream(uris.get(i))) {
                    if (in == null) throw new IOException("cannot open " + names.get(i));
                    int n;
                    long lastReport = 0;
                    while ((n = in.read(buf)) > 0) {
                        out.write(buf, 0, n);
                        sent += n;
                        if (progress != null && sent - lastReport > 256 * 1024) {
                            lastReport = sent;
                            progress.onProgress(sent, total, i, uris.size(), names.get(i));
                        }
                    }
                }
                out.write("\r\n".getBytes(StandardCharsets.UTF_8));
                if (progress != null) progress.onProgress(sent, total, i, uris.size(), names.get(i));
            }
            out.write(("--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8));
        }
        finish(con);
        return uris.size();
    }

    static String tokenHash(String token) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] d = md.digest(("pb:" + token).getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (byte b : d) sb.append(String.format("%02x", b));
            return sb.substring(0, 16);
        } catch (Exception e) {
            return "";
        }
    }

    /** Broadcast addresses to try: the Wi-Fi subnet's own broadcast plus 255.255.255.255. */
    private static List<InetAddress> broadcastTargets(Context c) {
        List<InetAddress> out = new ArrayList<>();
        try {
            ConnectivityManager cm = c.getSystemService(ConnectivityManager.class);
            Network net = cm == null ? null : cm.getActiveNetwork();
            LinkProperties lp = net == null ? null : cm.getLinkProperties(net);
            if (lp != null) {
                for (LinkAddress la : lp.getLinkAddresses()) {
                    InetAddress a = la.getAddress();
                    if (!(a instanceof Inet4Address)) continue;
                    byte[] ip = a.getAddress();
                    int prefix = la.getPrefixLength();
                    int hostBits = 32 - prefix;
                    int v = ((ip[0] & 0xff) << 24) | ((ip[1] & 0xff) << 16) | ((ip[2] & 0xff) << 8) | (ip[3] & 0xff);
                    int mask = hostBits >= 32 ? 0 : (0xffffffff << hostBits);
                    int b = v | ~mask;
                    out.add(InetAddress.getByAddress(new byte[]{
                            (byte) (b >>> 24), (byte) (b >>> 16), (byte) (b >>> 8), (byte) b}));
                }
            }
        } catch (Exception ignored) {
        }
        try {
            out.add(InetAddress.getByName("255.255.255.255"));
        } catch (Exception ignored) {
        }
        return out;
    }

    /**
     * Looks for the PC on the local Wi-Fi (used when its address changed).
     * Returns {host, port} or null.
     */
    static String[] discover(Context c) {
        String token = Prefs.token(c);
        if (token.isEmpty()) return null;
        byte[] msg = ("PBDISCOVER:" + tokenHash(token)).getBytes(StandardCharsets.UTF_8);
        try (DatagramSocket s = new DatagramSocket()) {
            s.setBroadcast(true);
            s.setSoTimeout(1500);
            for (int round = 0; round < 2; round++) {
                for (InetAddress target : broadcastTargets(c)) {
                    try {
                        s.send(new DatagramPacket(msg, msg.length, target, DISCOVERY_PORT));
                    } catch (IOException ignored) {
                    }
                }
                byte[] buf = new byte[128];
                DatagramPacket p = new DatagramPacket(buf, buf.length);
                try {
                    s.receive(p);
                    String r = new String(p.getData(), 0, p.getLength(), StandardCharsets.UTF_8).trim();
                    if (r.startsWith("PBHERE:")) {
                        int port = Integer.parseInt(r.substring(7).trim());
                        return new String[]{p.getAddress().getHostAddress(), String.valueOf(port)};
                    }
                } catch (SocketTimeoutException ignored) {
                }
            }
        } catch (Exception ignored) {
        }
        return null;
    }
}
