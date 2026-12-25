package com.example.aivideo;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ContentValues;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Bundle;
import android.provider.MediaStore;
import android.text.InputType;
import android.view.WindowManager;
import android.widget.*;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;

public class MainActivity extends Activity {
    private static final String ENDPOINT =
            "https://queue.fal.run/fal-ai/wan-25-preview/text-to-video";

    private EditText keyBox, promptBox, countBox;
    private Spinner duration, resolution, aspect;
    private Button start, stop;
    private TextView status;
    private VideoView player;
    private SharedPreferences prefs;
    private volatile boolean stopRequested;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        prefs = getSharedPreferences("app", MODE_PRIVATE);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(32, 32, 32, 32);

        keyBox = field(root, "fal.ai APIキー", prefs.getString("key", ""));
        keyBox.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        promptBox = field(root, "作りたい動画の説明（日本語より英語が安定）", "");
        duration = spinner(root, "1本の長さ（秒）", "5", "10");
        resolution = spinner(root, "解像度", "480p", "720p", "1080p");
        aspect = spinner(root, "画面比率", "16:9", "9:16", "1:1");
        countBox = field(root, "本数（上限なし・1本ごとに課金）", "1");
        countBox.setInputType(InputType.TYPE_CLASS_NUMBER);

        start = new Button(this);
        start.setText("生成する");
        start.setOnClickListener(v -> confirm());
        root.addView(start);

        stop = new Button(this);
        stop.setText("次の1本から中止");
        stop.setEnabled(false);
        stop.setOnClickListener(v -> stopRequested = true);
        root.addView(stop);

        status = new TextView(this);
        status.setTextIsSelectable(true);
        root.addView(status);

        player = new VideoView(this);
        MediaController mc = new MediaController(this);
        mc.setAnchorView(player);
        player.setMediaController(mc);
        root.addView(player, new LinearLayout.LayoutParams(-1, 700));

        ScrollView scroll = new ScrollView(this);
        scroll.setFitsSystemWindows(true);
        scroll.addView(root);
        setContentView(scroll);
    }

    private EditText field(LinearLayout root, String label, String value) {
        TextView t = new TextView(this);
        t.setText(label);
        root.addView(t);
        EditText e = new EditText(this);
        e.setText(value);
        root.addView(e);
        return e;
    }

    private Spinner spinner(LinearLayout root, String label, String... items) {
        TextView t = new TextView(this);
        t.setText(label);
        root.addView(t);
        Spinner s = new Spinner(this);
        s.setAdapter(new ArrayAdapter<>(this,
                android.R.layout.simple_spinner_dropdown_item, items));
        root.addView(s);
        return s;
    }

    private void confirm() {
        final String key = keyBox.getText().toString().trim();
        final String prompt = promptBox.getText().toString().trim();
        final int count;
        try {
            count = Integer.parseInt(countBox.getText().toString().trim());
        } catch (NumberFormatException e) {
            status.setText("本数を入力してください");
            return;
        }
        if (key.isEmpty() || prompt.isEmpty() || count < 1) {
            status.setText("APIキー・説明・本数を入力してください");
            return;
        }
        final String sec = (String) duration.getSelectedItem();
        final String res = (String) resolution.getSelectedItem();
        final String ratio = (String) aspect.getSelectedItem();
        // 2026年12月時点の単価。最新はfal.aiで確認
        double rate = res.equals("480p") ? 0.05 : res.equals("720p") ? 0.10 : 0.15;
        double cost = rate * Integer.parseInt(sec) * count;

        new AlertDialog.Builder(this)
                .setMessage(String.format("概算 $%.2f かかります。生成しますか？", cost))
                .setNegativeButton("やめる", null)
                .setPositiveButton("生成", (d, w) -> {
                    prefs.edit().putString("key", key).apply();
                    run(key, prompt, sec, res, ratio, count);
                })
                .show();
    }

    private void run(String key, String prompt, String sec, String res, String ratio, int count) {
        stopRequested = false;
        start.setEnabled(false);
        stop.setEnabled(true);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        new Thread(() -> {
            int done = 0;
            try {
                for (int i = 1; i <= count && !stopRequested; i++) {
                    String label = i + "/" + count;
                    show(label + " 送信中...");

                    JSONObject body = new JSONObject();
                    body.put("prompt", prompt);
                    body.put("duration", sec);
                    body.put("resolution", res);
                    body.put("aspect_ratio", ratio);
                    body.put("enable_safety_checker", true);

                    JSONObject job = request("POST", ENDPOINT, key, body);
                    String statusUrl = job.getString("status_url");
                    String resultUrl = job.getString("response_url");

                    int errors = 0;
                    while (true) {
                        Thread.sleep(5000);
                        try {
                            JSONObject s = request("GET", statusUrl, key, null);
                            errors = 0;
                            String st = s.getString("status");
                            show(label + " " + st);
                            if (st.equals("COMPLETED")) break;
                        } catch (IOException e) {
                            // 一時的な通信エラーは再試行（課金済みの結果を失わないため）
                            if (++errors >= 12) throw e;
                        }
                    }

                    String videoUrl = request("GET", resultUrl, key, null)
                            .getJSONObject("video").getString("url");
                    show(label + " 保存中...");
                    Uri saved = save(videoUrl, i);
                    done++;
                    runOnUiThread(() -> {
                        player.setVideoURI(saved);
                        player.start();
                    });
                }
                show("完了: " + done + "本を Movies/AIVideo に保存しました");
            } catch (Exception e) {
                show("エラー（" + done + "本は保存済み）:\n" + e.getMessage());
            } finally {
                runOnUiThread(() -> {
                    start.setEnabled(true);
                    stop.setEnabled(false);
                    getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
                });
            }
        }).start();
    }

    private void show(String text) {
        runOnUiThread(() -> status.setText(text));
    }

    private JSONObject request(String method, String url, String key, JSONObject body)
            throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        try {
            c.setRequestMethod(method);
            c.setConnectTimeout(30000);
            c.setReadTimeout(60000);
            c.setRequestProperty("Authorization", "Key " + key);
            if (body != null) {
                c.setDoOutput(true);
                c.setRequestProperty("Content-Type", "application/json");
                try (OutputStream out = c.getOutputStream()) {
                    out.write(body.toString().getBytes("UTF-8"));
                }
            }
            int code = c.getResponseCode();
            InputStream in = code < 400 ? c.getInputStream() : c.getErrorStream();
            ByteArrayOutputStream buf = new ByteArrayOutputStream();
            if (in != null) {
                copy(in, buf);
                in.close();
            }
            String text = buf.toString("UTF-8");
            if (code >= 500) throw new IOException("HTTP " + code + " " + text);
            if (code >= 400) throw new RuntimeException("HTTP " + code + " " + text);
            return new JSONObject(text);
        } finally {
            c.disconnect();
        }
    }

    private Uri save(String url, int number) throws Exception {
        ContentValues v = new ContentValues();
        v.put(MediaStore.Video.Media.DISPLAY_NAME,
                "ai_" + System.currentTimeMillis() + "_" + number + ".mp4");
        v.put(MediaStore.Video.Media.MIME_TYPE, "video/mp4");
        v.put(MediaStore.Video.Media.RELATIVE_PATH, "Movies/AIVideo");
        Uri uri = getContentResolver()
                .insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, v);
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(30000);
        c.setReadTimeout(60000);
        try (InputStream in = c.getInputStream();
             OutputStream out = getContentResolver().openOutputStream(uri)) {
            copy(in, out);
        } catch (Exception e) {
            getContentResolver().delete(uri, null, null);
            throw new IOException("保存に失敗。動画URL: " + url);
        } finally {
            c.disconnect();
        }
        return uri;
    }

    private static void copy(InputStream in, OutputStream out) throws IOException {
        byte[] b = new byte[65536];
        int n;
        while ((n = in.read(b)) != -1) out.write(b, 0, n);
    }
}
