package com.phonebridge.app;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.graphics.drawable.Icon;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Keeps a connection to the PC and puts every text copied on the PC
 * straight into the phone's clipboard.
 */
public class BridgeService extends Service {
    private static final String CHANNEL = "bridge";
    private static final int NOTIF_ID = 1;
    private static final int MAX_CLIP_CHARS = 200_000; // stay well under Android's binder limit

    // Read by MainActivity to show the status.
    static volatile boolean running;
    static volatile boolean connected;
    static volatile String status = "꺼져 있어요";
    static volatile String lastFromPc = "";
    /** The 「복사」 detector ignores clipboard changes we make ourselves until this time. */
    static volatile long suppressAutoUntil;

    private volatile boolean stopped;
    private Thread worker;
    private Handler main;
    private String shownText = "";

    static void start(Context c) {
        Intent i = new Intent(c, BridgeService.class);
        c.startForegroundService(i);
    }

    static void stop(Context c) {
        c.stopService(new Intent(c, BridgeService.class));
    }

    @Override
    public void onCreate() {
        super.onCreate();
        main = new Handler(Looper.getMainLooper());
        NotificationManager nm = getSystemService(NotificationManager.class);
        NotificationChannel ch = new NotificationChannel(CHANNEL, getString(R.string.channel_name),
                NotificationManager.IMPORTANCE_LOW);
        ch.setShowBadge(false);
        nm.createNotificationChannel(ch);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        Notification n = build("PC를 찾는 중…");
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE);
        } else {
            startForeground(NOTIF_ID, n);
        }
        running = true;
        if (worker == null) {
            stopped = false;
            worker = new Thread(this::loop, "PhoneBridge");
            worker.setDaemon(true);
            worker.start();
        }
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        stopped = true;
        running = false;
        connected = false;
        status = "꺼져 있어요";
        if (worker != null) worker.interrupt();
        worker = null;
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    private void loop() {
        long since = -1;
        String instance = "";
        int fails = 0;
        while (!stopped) {
            if (!Prefs.isPaired(this)) {
                setStatus(false, "PC 연결 정보가 없어요. 앱에서 연결해 주세요");
                sleep(3000);
                continue;
            }
            try {
                JSONObject r = Api.waitItems(this, since, instance);
                if (stopped) break;
                String inst = r.getString("instance");
                long last = r.getLong("last");
                if (!inst.equals(instance)) {
                    // First connection, or the PC program restarted: start from "now".
                    instance = inst;
                } else {
                    JSONArray items = r.getJSONArray("items");
                    JSONObject newest = null;
                    for (int i = 0; i < items.length(); i++) {
                        JSONObject it = items.getJSONObject(i);
                        if ("pc".equals(it.optString("from"))) newest = it;
                    }
                    if (newest != null) {
                        if ("image".equals(newest.optString("kind"))) {
                            long id = newest.getLong("id");
                            java.io.File f = ClipProvider.newFile(this, id);
                            try {
                                Api.download(this, "/api/clipimg?id=" + id, f);
                                applyImage(f);
                            } catch (java.io.IOException e) {
                                //noinspection ResultOfMethodCallIgnored
                                f.delete();
                            }
                        } else {
                            String text = newest.optString("text", "");
                            if (!text.isEmpty()) applyClipboard(text);
                        }
                    }
                }
                since = last;
                fails = 0;
                setStatus(true, "PC와 연결됨 · " + Prefs.host(this));
            } catch (Api.AuthException e) {
                setStatus(false, "PC 연결 정보가 바뀌었어요. QR코드로 다시 연결해 주세요");
                sleep(10000);
            } catch (Exception e) {
                if (stopped) break;
                fails++;
                setStatus(false, "PC를 찾는 중… (PC 프로그램이 켜져 있나요?)");
                if (fails >= 2) {
                    String[] found = Api.discover(this);
                    if (found != null) {
                        int port = Integer.parseInt(found[1]);
                        if (!found[0].equals(Prefs.host(this)) || port != Prefs.port(this)) {
                            Prefs.setHost(this, found[0], port);
                            continue; // try the new address right away
                        }
                    }
                }
                sleep(Math.min(2000L * fails, 15000L));
            }
        }
    }

    private void applyClipboard(String text) {
        final String t = text.length() > MAX_CLIP_CHARS ? text.substring(0, MAX_CLIP_CHARS) : text;
        main.post(() -> {
            try {
                ClipboardManager cm = getSystemService(ClipboardManager.class);
                suppressAutoUntil = android.os.SystemClock.elapsedRealtime() + 2500;
                cm.setPrimaryClip(ClipData.newPlainText("PhoneBridge", t));
                DebugLog.add(this, "📥 PC에서 글이 왔어요: 「" + DebugLog.shorten(t, 15) + "」");
                lastFromPc = t;
                Toast.makeText(getApplicationContext(), "📋 PC에서 복사한 글이 들어왔어요", Toast.LENGTH_SHORT).show();
            } catch (RuntimeException e) {
                Toast.makeText(getApplicationContext(), "😥 글이 너무 길어서 복사하지 못했어요", Toast.LENGTH_SHORT).show();
            }
        });
    }

    private void applyImage(java.io.File f) {
        main.post(() -> {
            try {
                ClipboardManager cm = getSystemService(ClipboardManager.class);
                suppressAutoUntil = android.os.SystemClock.elapsedRealtime() + 2500;
                cm.setPrimaryClip(ClipData.newUri(getContentResolver(), "PhoneBridge 이미지", ClipProvider.uriFor(f)));
                DebugLog.add(this, "📥 PC에서 이미지가 왔어요");
                Toast.makeText(getApplicationContext(), "🖼️ PC에서 복사한 이미지가 들어왔어요", Toast.LENGTH_SHORT).show();
            } catch (RuntimeException e) {
                Toast.makeText(getApplicationContext(), "😥 이미지를 클립보드에 넣지 못했어요", Toast.LENGTH_SHORT).show();
            }
        });
    }

    private void setStatus(boolean ok, String text) {
        connected = ok;
        status = text;
        if (text.equals(shownText)) return;
        shownText = text;
        DebugLog.add(this, (ok ? "🟢 " : "🟠 ") + text);
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (!stopped) nm.notify(NOTIF_ID, build(text));
    }

    private Notification build(String text) {
        PendingIntent open = PendingIntent.getActivity(this, 0,
                new Intent(this, MainActivity.class),
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        PendingIntent send = PendingIntent.getActivity(this, 1,
                new Intent(this, SendClipActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        Notification.Action action = new Notification.Action.Builder(
                Icon.createWithResource(this, R.drawable.ic_notify), "📋 클립보드 PC로 보내기", send).build();
        return new Notification.Builder(this, CHANNEL)
                .setSmallIcon(R.drawable.ic_notify)
                .setContentTitle("PhoneBridge")
                .setContentText(text)
                .setContentIntent(open)
                .addAction(action)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setShowWhen(false)
                .build();
    }

    private void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ignored) {
        }
    }
}
