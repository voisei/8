package com.phonebridge.app;

import android.Manifest;
import android.app.Activity;
import android.content.ClipData;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.provider.Settings;
import android.widget.Button;
import android.widget.EditText;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;

public class MainActivity extends Activity {
    private static final int PICK_FILES = 1;

    private TextView statusText, pcText, a11yStatus, a11yHelp;
    private Button a11yBtn, restrictBtn, verboseBtn;
    private TextView logView;
    private Switch autoSwitch;
    private EditText pairInput;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Runnable ticker = new Runnable() {
        @Override
        public void run() {
            refresh();
            main.postDelayed(this, 1000);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);
        statusText = findViewById(R.id.statusText);
        pcText = findViewById(R.id.pcText);
        autoSwitch = findViewById(R.id.autoSwitch);
        pairInput = findViewById(R.id.pairInput);
        Button sendClipBtn = findViewById(R.id.sendClipBtn);
        Button sendFileBtn = findViewById(R.id.sendFileBtn);
        Button openWebBtn = findViewById(R.id.openWebBtn);
        Button pairBtn = findViewById(R.id.pairBtn);
        Button batteryBtn = findViewById(R.id.batteryBtn);
        a11yStatus = findViewById(R.id.a11yStatus);
        a11yHelp = findViewById(R.id.a11yHelp);
        a11yBtn = findViewById(R.id.a11yBtn);
        restrictBtn = findViewById(R.id.restrictBtn);
        Switch autoSendSwitch = findViewById(R.id.autoSendSwitch);
        logView = findViewById(R.id.logView);
        verboseBtn = findViewById(R.id.verboseBtn);
        verboseBtn.setOnClickListener(v -> {
            DebugLog.verboseUntil = android.os.SystemClock.elapsedRealtime() + 60_000;
            DebugLog.add(this, "🔍 진단 모드 시작 (1분 동안 누르는 버튼 글자를 기록해요)");
            Toast.makeText(this, "이제 다른 앱에서 복사를 눌러 보고 다시 돌아와 주세요", Toast.LENGTH_LONG).show();
            refresh();
        });
        findViewById(R.id.clearLogBtn).setOnClickListener(v -> {
            DebugLog.clear(this);
            refresh();
        });

        autoSendSwitch.setChecked(Prefs.autoSend(this));
        autoSendSwitch.setOnCheckedChangeListener((v, on) -> Prefs.setAutoSend(this, on));

        a11yBtn.setOnClickListener(v -> {
            try {
                startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS));
                Toast.makeText(this, "「설치된 앱」 → PhoneBridge → 켜기", Toast.LENGTH_LONG).show();
            } catch (RuntimeException e) {
                Toast.makeText(this, "설정을 열 수 없어요", Toast.LENGTH_SHORT).show();
            }
        });
        restrictBtn.setOnClickListener(v -> {
            try {
                startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.parse("package:" + getPackageName())));
                Toast.makeText(this, "오른쪽 위 ⋮ → 「제한된 설정 허용」", Toast.LENGTH_LONG).show();
            } catch (RuntimeException e) {
                Toast.makeText(this, "설정을 열 수 없어요", Toast.LENGTH_SHORT).show();
            }
        });

        autoSwitch.setChecked(Prefs.enabled(this));
        autoSwitch.setOnCheckedChangeListener((v, on) -> {
            if (on && !Prefs.isPaired(this)) {
                Toast.makeText(this, "먼저 아래에서 PC를 연결해 주세요 🔗", Toast.LENGTH_SHORT).show();
                v.setChecked(false);
                return;
            }
            Prefs.setEnabled(this, on);
            if (on) BridgeService.start(this); else BridgeService.stop(this);
            refresh();
        });

        sendClipBtn.setOnClickListener(v -> SendClipActivity.sendClipboard(this, false));

        sendFileBtn.setOnClickListener(v -> {
            if (!requirePaired()) return;
            Intent pick = new Intent(Intent.ACTION_GET_CONTENT)
                    .setType("*/*")
                    .addCategory(Intent.CATEGORY_OPENABLE)
                    .putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
            startActivityForResult(Intent.createChooser(pick, "보낼 파일 고르기"), PICK_FILES);
        });

        openWebBtn.setOnClickListener(v -> {
            if (!requirePaired()) return;
            Uri u = Uri.parse(Prefs.baseUrl(this) + "/?t=" + Uri.encode(Prefs.token(this)));
            try {
                startActivity(new Intent(Intent.ACTION_VIEW, u));
            } catch (RuntimeException e) {
                Toast.makeText(this, "브라우저를 열 수 없어요", Toast.LENGTH_SHORT).show();
            }
        });

        pairBtn.setOnClickListener(v -> {
            if (Prefs.savePairFrom(this, pairInput.getText().toString())) {
                pairInput.setText("");
                onPaired();
            } else {
                Toast.makeText(this, "주소를 이해하지 못했어요. PC 화면의 「휴대폰 주소」를 통째로 붙여넣어 주세요", Toast.LENGTH_LONG).show();
            }
        });

        batteryBtn.setOnClickListener(v -> {
            PowerManager pm = getSystemService(PowerManager.class);
            if (pm != null && pm.isIgnoringBatteryOptimizations(getPackageName())) {
                Toast.makeText(this, "이미 꺼져 있어요 👍", Toast.LENGTH_SHORT).show();
                return;
            }
            try {
                startActivity(new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                        Uri.parse("package:" + getPackageName())));
            } catch (RuntimeException e) {
                startActivity(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS));
            }
        });

        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 10);
        }

        if (savedInstanceState == null) handlePairIntent(getIntent());
        if (Prefs.enabled(this) && Prefs.isPaired(this) && !BridgeService.running) {
            BridgeService.start(this);
        }
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handlePairIntent(intent);
    }

    private void handlePairIntent(Intent intent) {
        if (intent == null || !Intent.ACTION_VIEW.equals(intent.getAction())) return;
        if (Prefs.savePairFrom(this, intent.getData())) {
            onPaired();
        } else {
            Toast.makeText(this, "연결 정보가 올바르지 않아요 😥", Toast.LENGTH_LONG).show();
        }
    }

    private void onPaired() {
        Prefs.setEnabled(this, true);
        autoSwitch.setChecked(true);
        BridgeService.stop(this);
        BridgeService.start(this);
        Toast.makeText(this, "🎉 PC와 연결했어요!", Toast.LENGTH_LONG).show();
        refresh();
    }

    private boolean requirePaired() {
        if (Prefs.isPaired(this)) return true;
        Toast.makeText(this, "먼저 아래에서 PC를 연결해 주세요 🔗", Toast.LENGTH_SHORT).show();
        return false;
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != PICK_FILES || resultCode != RESULT_OK || data == null) return;
        ArrayList<Uri> uris = new ArrayList<>();
        ClipData cd = data.getClipData();
        if (cd != null) {
            for (int i = 0; i < cd.getItemCount(); i++) {
                Uri u = cd.getItemAt(i).getUri();
                if (u != null) uris.add(u);
            }
        } else if (data.getData() != null) {
            uris.add(data.getData());
        }
        if (uris.isEmpty()) return;
        Intent send = new Intent(this, ShareActivity.class)
                .setAction(Intent.ACTION_SEND_MULTIPLE)
                .putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        ClipData grant = ClipData.newRawUri("files", uris.get(0));
        for (int i = 1; i < uris.size(); i++) grant.addItem(new ClipData.Item(uris.get(i)));
        send.setClipData(grant);
        startActivity(send);
    }

    @Override
    protected void onResume() {
        super.onResume();
        autoSwitch.setChecked(Prefs.enabled(this));
        main.post(ticker);
    }

    @Override
    protected void onPause() {
        super.onPause();
        main.removeCallbacks(ticker);
    }

    private void refresh() {
        String log = DebugLog.get(this);
        logView.setText(log.isEmpty() ? "아직 기록이 없어요" : log);
        long left = (DebugLog.verboseUntil - android.os.SystemClock.elapsedRealtime()) / 1000;
        verboseBtn.setText(left > 0 ? "🔍 진단 모드 켜짐 (" + left + "초 남음)" : "🔍 진단 모드 1분 켜기");
        boolean a11y = ClipAccessibilityService.isEnabled(this);
        a11yStatus.setText(a11y ? "🟢 켜져 있어요! 폰에서 복사하면 PC로 가요" : "⚪ 아직 꺼져 있어요");
        a11yHelp.setVisibility(a11y ? android.view.View.GONE : android.view.View.VISIBLE);
        a11yBtn.setVisibility(a11y ? android.view.View.GONE : android.view.View.VISIBLE);
        restrictBtn.setVisibility(a11y || Build.VERSION.SDK_INT < 33 ? android.view.View.GONE : android.view.View.VISIBLE);
        if (!Prefs.isPaired(this)) {
            statusText.setText("🔗 아직 PC와 연결 안 됐어요");
            pcText.setText("아래 「PC 연결」을 따라 해 주세요.");
            return;
        }
        pcText.setText("연결할 PC: " + Prefs.host(this) + ":" + Prefs.port(this));
        if (!Prefs.enabled(this) || !BridgeService.running) {
            statusText.setText("⏸️ 자동 받기가 꺼져 있어요");
        } else if (BridgeService.connected) {
            statusText.setText("🟢 PC와 연결됐어요");
        } else {
            statusText.setText("🟠 " + BridgeService.status);
        }
    }
}
