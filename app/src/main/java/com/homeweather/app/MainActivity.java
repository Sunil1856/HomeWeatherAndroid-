package com.homeweather.app;

import android.app.Activity;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;
import org.json.JSONObject;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class MainActivity extends Activity {
    private static final String PREFS = "hw_prefs";
    private static final String KEY_HOST = "esp_host";
    private static final String DEFAULT_HOST = "10.215.198.200";

    private TextView tempView, humView, statusView, summaryView, updatedView;
    private EditText hostInput;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final ExecutorService exec = Executors.newSingleThreadExecutor();
    private final Runnable pollTask = new Runnable() {
        @Override
        public void run() {
            fetchData();
            ui.postDelayed(this, 3000);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        SharedPreferences prefs = getSharedPreferences(PREFS, MODE_PRIVATE);
        String savedHost = prefs.getString(KEY_HOST, DEFAULT_HOST);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setGravity(Gravity.CENTER_HORIZONTAL);
        root.setBackgroundColor(Color.parseColor("#0B132B"));
        root.setPadding(48, 80, 48, 48);

        TextView title = new TextView(this);
        title.setText("MY HOME • ROOM");
        title.setTextColor(Color.parseColor("#94A3B8"));
        title.setTextSize(13);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setGravity(Gravity.CENTER);
        root.addView(title);

        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setGravity(Gravity.CENTER_HORIZONTAL);
        card.setPadding(40, 48, 40, 48);
        GradientDrawable cardBg = new GradientDrawable();
        cardBg.setColor(Color.parseColor("#172542"));
        cardBg.setCornerRadius(44);
        cardBg.setStroke(2, Color.parseColor("#2A3B5E"));
        card.setBackground(cardBg);
        LinearLayout.LayoutParams cardLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        cardLp.setMargins(0, 32, 0, 28);
        root.addView(card, cardLp);

        tempView = new TextView(this);
        tempView.setText("--°C");
        tempView.setTextColor(Color.WHITE);
        tempView.setTextSize(64);
        tempView.setGravity(Gravity.CENTER);
        card.addView(tempView);

        statusView = new TextView(this);
        statusView.setText("Connecting...");
        statusView.setTextColor(Color.parseColor("#BAE6FD"));
        statusView.setTextSize(17);
        statusView.setGravity(Gravity.CENTER);
        card.addView(statusView);

        humView = new TextView(this);
        humView.setText("Humidity: -- %");
        humView.setTextColor(Color.parseColor("#CBD5E1"));
        humView.setTextSize(18);
        humView.setPadding(0, 24, 0, 0);
        humView.setGravity(Gravity.CENTER);
        card.addView(humView);

        summaryView = new TextView(this);
        summaryView.setText("Ideal range: 22°C – 26°C");
        summaryView.setTextColor(Color.parseColor("#94A3B8"));
        summaryView.setTextSize(14);
        summaryView.setPadding(0, 20, 0, 0);
        summaryView.setGravity(Gravity.CENTER);
        card.addView(summaryView);

        LinearLayout hostRow = new LinearLayout(this);
        hostRow.setOrientation(LinearLayout.HORIZONTAL);
        hostRow.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        rowLp.setMargins(0, 12, 0, 20);
        root.addView(hostRow, rowLp);

        hostInput = new EditText(this);
        hostInput.setText(savedHost);
        hostInput.setTextColor(Color.WHITE);
        hostInput.setHint("ESP32 IP");
        hostInput.setSingleLine(true);
        LinearLayout.LayoutParams inpLp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        hostRow.addView(hostInput, inpLp);

        Button saveBtn = new Button(this);
        saveBtn.setText("Refresh");
        saveBtn.setOnClickListener(v -> {
            String h = hostInput.getText().toString().trim();
            if (!h.isEmpty()) {
                prefs.edit().putString(KEY_HOST, h).apply();
            }
            fetchData();
        });
        hostRow.addView(saveBtn);

        updatedView = new TextView(this);
        updatedView.setText("Waiting for sensor...");
        updatedView.setTextColor(Color.parseColor("#64748B"));
        updatedView.setTextSize(12);
        updatedView.setGravity(Gravity.CENTER);
        root.addView(updatedView);

        setContentView(root);
    }

    @Override
    protected void onResume() {
        super.onResume();
        ui.post(pollTask);
    }

    @Override
    protected void onPause() {
        super.onPause();
        ui.removeCallbacks(pollTask);
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        exec.shutdownNow();
    }

    private void fetchData() {
        String host = hostInput.getText().toString().trim();
        if (host.isEmpty()) host = DEFAULT_HOST;
        final String urlStr = "http://" + host + "/data?t=" + System.currentTimeMillis();
        exec.execute(() -> {
            try {
                HttpURLConnection conn = (HttpURLConnection) new URL(urlStr).openConnection();
                conn.setConnectTimeout(3000);
                conn.setReadTimeout(3000);
                BufferedReader br = new BufferedReader(new InputStreamReader(conn.getInputStream()));
                StringBuilder sb = new StringBuilder();
                String line;
                while ((line = br.readLine()) != null) sb.append(line);
                br.close();
                conn.disconnect();

                JSONObject json = new JSONObject(sb.toString());
                boolean ok = json.optBoolean("ok", false);
                ui.post(() -> {
                    if (ok) {
                        int t = json.optInt("temp", 0);
                        int h = json.optInt("humidity", 0);
                        tempView.setText(t + "°C");
                        humView.setText("Humidity: " + h + " %");
                        if (t > 26) {
                            statusView.setText("Too Warm (+" + (t - 26) + "°C)");
                            statusView.setTextColor(Color.parseColor("#FDBA74"));
                        } else if (t < 22) {
                            statusView.setText("Too Cool (-" + (22 - t) + "°C)");
                            statusView.setTextColor(Color.parseColor("#7DD3FC"));
                        } else {
                            statusView.setText("Optimal (On Target)");
                            statusView.setTextColor(Color.parseColor("#6EE7B7"));
                        }
                        summaryView.setText("Ideal range: 22°C – 26°C • Hum: " + h + "%");
                    } else {
                        String err = json.optString("error", "Sensor error");
                        statusView.setText(err);
                        statusView.setTextColor(Color.parseColor("#FCA5A5"));
                    }
                    String now = new SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(new Date());
                    updatedView.setText("Updated " + now);
                });
            } catch (Exception e) {
                ui.post(() -> {
                    statusView.setText("ESP32 offline / unreachable");
                    statusView.setTextColor(Color.parseColor("#FCA5A5"));
                });
            }
        });
    }
}
