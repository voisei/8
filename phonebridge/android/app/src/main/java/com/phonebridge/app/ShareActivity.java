package com.phonebridge.app;

import android.app.Activity;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.Parcelable;
import android.widget.ProgressBar;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.List;

/** Handles 「공유 → PC로 보내기」 and the text selection menu. */
public class ShareActivity extends Activity {
    private TextView title, msg;
    private ProgressBar bar;
    private final Handler main = new Handler(Looper.getMainLooper());

    @Override
    @SuppressWarnings("deprecation")
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_share);
        setFinishOnTouchOutside(false);
        title = findViewById(R.id.shareTitle);
        msg = findViewById(R.id.shareMsg);
        bar = findViewById(R.id.shareBar);

        if (!Prefs.isPaired(this)) {
            done("🔗 연결이 필요해요", "먼저 PhoneBridge 앱에서 PC를 연결해 주세요.", 2500);
            return;
        }

        Intent in = getIntent();
        String action = in.getAction();
        if (Intent.ACTION_PROCESS_TEXT.equals(action)) {
            CharSequence t = in.getCharSequenceExtra(Intent.EXTRA_PROCESS_TEXT);
            sendText(t == null ? null : t.toString());
        } else if (Intent.ACTION_SEND.equals(action)) {
            Uri u = in.getParcelableExtra(Intent.EXTRA_STREAM);
            if (u != null) {
                List<Uri> list = new ArrayList<>();
                list.add(u);
                upload(list);
            } else {
                CharSequence t = in.getCharSequenceExtra(Intent.EXTRA_TEXT);
                sendText(t == null ? null : t.toString());
            }
        } else if (Intent.ACTION_SEND_MULTIPLE.equals(action)) {
            ArrayList<Parcelable> raw = in.getParcelableArrayListExtra(Intent.EXTRA_STREAM);
            List<Uri> list = new ArrayList<>();
            if (raw != null) for (Parcelable p : raw) if (p instanceof Uri) list.add((Uri) p);
            upload(list);
        } else {
            finish();
        }
    }

    private void sendText(final String text) {
        if (text == null || text.trim().isEmpty()) {
            done("🤔 보낼 글이 없어요", "", 1500);
            return;
        }
        msg.setText(preview(text));
        new Thread(() -> {
            try {
                Api.sendText(getApplicationContext(), text);
                main.post(() -> done("✅ PC로 보냈어요!", "PC에서 Ctrl+V 하면 붙여넣어져요.", 1200));
            } catch (Exception e) {
                main.post(() -> done("😥 보내지 못했어요", "PC 프로그램이 켜져 있는지, 같은 와이파이인지 확인해 주세요.", 3000));
            }
        }).start();
    }

    private void upload(final List<Uri> uris) {
        if (uris.isEmpty()) {
            done("🤔 보낼 파일이 없어요", "", 1500);
            return;
        }
        msg.setText(uris.size() + "개 파일 준비 중…");
        new Thread(() -> {
            try {
                Api.upload(getApplicationContext(), uris, (sent, total, idx, count, name) -> main.post(() -> {
                    msg.setText((count > 1 ? "(" + (idx + 1) + "/" + count + ") " : "") + name);
                    if (total > 0) {
                        bar.setIndeterminate(false);
                        bar.setProgress((int) (sent * 100 / total));
                    }
                }));
                main.post(() -> done("✅ " + uris.size() + "개 파일을 보냈어요!",
                        "PC의 「다운로드 › PhoneBridge」 폴더에 저장됐어요.", 1500));
            } catch (Exception e) {
                main.post(() -> done("😥 보내지 못했어요", "PC 프로그램이 켜져 있는지, 같은 와이파이인지 확인해 주세요.", 3000));
            }
        }).start();
    }

    private void done(String t, String m, long closeAfterMs) {
        title.setText(t);
        msg.setText(m);
        bar.setIndeterminate(false);
        bar.setProgress(100);
        main.postDelayed(this::finish, closeAfterMs);
    }

    private static String preview(String s) {
        String one = s.replace('\n', ' ').trim();
        return one.length() > 80 ? one.substring(0, 80) + "…" : one;
    }
}
