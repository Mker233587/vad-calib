package dev.memoryai.vadcalib;

import android.Manifest;
import android.app.Activity;
import android.content.pm.PackageManager;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaRecorder;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import com.konovalov.vad.webrtc.Vad;
import com.konovalov.vad.webrtc.VadWebRTC;
import com.konovalov.vad.webrtc.config.FrameSize;
import com.konovalov.vad.webrtc.config.Mode;
import com.konovalov.vad.webrtc.config.SampleRate;

import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

public class VadCalibrationActivity extends Activity {
    private static final String TAG = "VadCalib";
    private static final int SAMPLE_RATE = 16000;
    private static final int BUFFER_SIZE = 1280;
    private static final int FRAME = 320;

    private TextView timerView;
    private TextView statusView;
    private Button btn;

    private VadWebRTC vad;
    private AudioRecord rec;
    private volatile boolean running = false;
    private Thread worker;
    private final List<String> lines = new ArrayList<>();
    private long startMs = 0;
    private final Handler ui = new Handler(Looper.getMainLooper());

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setGravity(Gravity.CENTER);
        root.setBackgroundColor(0xFF000000);
        root.setPadding(40, 80, 40, 80);

        timerView = new TextView(this);
        timerView.setTextSize(64);
        timerView.setTextColor(0xFFFFFFFF);
        timerView.setGravity(Gravity.CENTER);
        timerView.setText("00:00");

        statusView = new TextView(this);
        statusView.setTextSize(16);
        statusView.setTextColor(0xFFAAAAAA);
        statusView.setGravity(Gravity.CENTER);
        statusView.setPadding(0, 30, 0, 30);
        statusView.setText("点开始：安静10s→摩擦10s→远景10s→近景10s→大声10s→安静10s\n做完点「停止并上传」");

        btn = new Button(this);
        btn.setText("开始");
        btn.setOnClickListener(v -> {
            if (!running) startCalib();
            else stopCalib();
        });

        root.addView(timerView);
        root.addView(statusView);
        root.addView(btn);
        setContentView(root);

        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, 100);
        }
    }

    private void startCalib() {
        try {
            vad = Vad.builder()
                    .setSampleRate(SampleRate.SAMPLE_RATE_16K)
                    .setFrameSize(FrameSize.FRAME_SIZE_320)
                    .setMode(Mode.VERY_AGGRESSIVE)
                    .setSpeechDurationMs(50)
                    .setSilenceDurationMs(300)
                    .build();
        } catch (Throwable t) {
            statusView.setText("VAD 初始化失败: " + t.getMessage());
            return;
        }
        lines.clear();
        running = true;
        btn.setText("停止并上传");
        statusView.setText("录中...");
        startMs = System.currentTimeMillis();
        worker = new Thread(this::loop, "VadCalib");
        worker.start();
        ui.post(tick);
    }

    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            if (!running) return;
            long sec = (System.currentTimeMillis() - startMs) / 1000;
            timerView.setText(String.format("%02d:%02d", sec / 60, sec % 60));
            ui.postDelayed(this, 250);
        }
    };

    private void loop() {
        try {
            int minBuf = AudioRecord.getMinBufferSize(SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
            if (minBuf <= 0) minBuf = BUFFER_SIZE * 2;
            rec = new AudioRecord(MediaRecorder.AudioSource.MIC,
                    SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT, minBuf * 2);
            if (rec.getState() != AudioRecord.STATE_INITIALIZED) {
                ui.post(() -> statusView.setText("AudioRecord 初始化失败"));
                return;
            }
            rec.startRecording();
            byte[] buf = new byte[BUFFER_SIZE];
            while (running) {
                int n = rec.read(buf, 0, BUFFER_SIZE);
                if (n <= 0) continue;
                long t = System.currentTimeMillis() - startMs;
                int frames = n / (FRAME * 2);
                for (int f = 0; f < frames; f++) {
                    short[] frame = new short[FRAME];
                    int base = f * FRAME * 2;
                    int peak = 0;
                    long sumSq = 0;
                    for (int i = 0; i < FRAME; i++) {
                        short s = (short) ((buf[base + i * 2] & 0xFF) | (buf[base + i * 2 + 1] << 8));
                        frame[i] = s;
                        int a = Math.abs(s);
                        if (a > peak) peak = a;
                        sumSq += (long) s * s;
                    }
                    int rms = (int) Math.sqrt((double) sumSq / FRAME);
                    boolean speech = false;
                    try { speech = vad.isSpeech(frame); } catch (Throwable t2) {}
                    String line = "t=" + String.format("%.2f", t / 1000.0) + " vad=" + speech + " peak=" + peak + " rms=" + rms;
                    lines.add(line);
                }
            }
        } catch (Throwable t) {
            Log.e(TAG, "loop error: " + t.getMessage(), t);
        } finally {
            if (rec != null) {
                try { rec.stop(); } catch (Throwable t) {}
                try { rec.release(); } catch (Throwable t) {}
                rec = null;
            }
            if (vad != null) { try { vad.close(); } catch (Throwable t) {} vad = null; }
        }
    }

    private void stopCalib() {
        running = false;
        btn.setEnabled(false);
        btn.setText("上传中...");
        statusView.setText("正在上传 " + lines.size() + " 行...");
        new Thread(() -> {
            if (worker != null) {
                try { worker.join(2000); } catch (InterruptedException e) {}
            }
            StringBuilder sb = new StringBuilder();
            for (String l : lines) sb.append(l).append('\n');
            String result = upload(sb.toString());
            ui.post(() -> {
                btn.setEnabled(true);
                btn.setText("开始");
                statusView.setText(result);
            });
        }, "Uploader").start();
    }

    private String upload(String text) {
        HttpURLConnection conn = null;
        try {
            URL url = new URL(CalibConfig.API_BASE + "/api/debug-log?tag=vadcalib&token=" + CalibConfig.DEBUG_TOKEN);
            conn = (HttpURLConnection) url.openConnection();
            conn.setDoOutput(true);
            conn.setRequestMethod("POST");
            conn.setRequestProperty("Content-Type", "text/plain");
            conn.setConnectTimeout(15000);
            conn.setReadTimeout(30000);
            try (OutputStream os = conn.getOutputStream()) {
                os.write(text.getBytes(StandardCharsets.UTF_8));
            }
            int code = conn.getResponseCode();
            if (code == 200) {
                return "上传成功 " + lines.size() + " 行";
            }
            return "上传失败 HTTP " + code;
        } catch (Throwable t) {
            return "上传失败: " + t.getMessage();
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    @Override
    protected void onDestroy() {
        running = false;
        if (worker != null) { try { worker.interrupt(); } catch (Throwable t) {} }
        if (rec != null) {
            try { rec.stop(); } catch (Throwable t) {}
            try { rec.release(); } catch (Throwable t) {}
            rec = null;
        }
        if (vad != null) { try { vad.close(); } catch (Throwable t) {} vad = null; }
        super.onDestroy();
    }
}
