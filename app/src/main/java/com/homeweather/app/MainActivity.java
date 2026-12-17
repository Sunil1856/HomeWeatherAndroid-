package com.homeweather.app;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.net.Uri;
import android.os.Bundle;
import android.webkit.JavascriptInterface;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.EditText;

public class MainActivity extends Activity {
    private static final String PREFS = "hw_prefs";
    private static final String KEY_HOST = "esp_host";
    private static final String DEFAULT_HOST = "10.215.198.200";

    private WebView webView;
    private SharedPreferences prefs;

    @SuppressLint({"SetJavaScriptEnabled", "AddJavascriptInterface"})
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        getWindow().setStatusBarColor(Color.parseColor("#091124"));
        getWindow().setNavigationBarColor(Color.parseColor("#0C1428"));

        prefs = getSharedPreferences(PREFS, MODE_PRIVATE);

        webView = new WebView(this);
        webView.setBackgroundColor(Color.parseColor("#091124"));

        WebSettings ws = webView.getSettings();
        ws.setJavaScriptEnabled(true);
        ws.setDomStorageEnabled(true);
        ws.setMixedContentMode(WebSettings.MIXED_CONTENT_ALWAYS_ALLOW);
        ws.setAllowFileAccessFromFileURLs(true);
        ws.setAllowUniversalAccessFromFileURLs(true);
        ws.setCacheMode(WebSettings.LOAD_NO_CACHE);

        webView.setWebViewClient(new WebViewClient());
        webView.addJavascriptInterface(new Bridge(), "AndroidApp");

        setContentView(webView);
        loadDashboard();
    }

    private void loadDashboard() {
        String host = prefs.getString(KEY_HOST, DEFAULT_HOST);
        webView.loadUrl("file:///android_asset/index.html?host=" + Uri.encode(host));
    }

    private class Bridge {
        @JavascriptInterface
        public void saveHost(String host) {
            String clean = host == null ? "" : host.trim()
                    .replaceFirst("^https?://", "")
                    .replaceAll("/.*$", "");
            if (clean.isEmpty()) return;
            prefs.edit().putString(KEY_HOST, clean).apply();
            runOnUiThread(MainActivity.this::loadDashboard);
        }

        @JavascriptInterface
        public void openSettings() {
            runOnUiThread(() -> {
                EditText input = new EditText(MainActivity.this);
                input.setSingleLine(true);
                input.setText(prefs.getString(KEY_HOST, DEFAULT_HOST));
                input.setHint("10.215.198.200");

                new AlertDialog.Builder(MainActivity.this)
                        .setTitle("ESP32 IP Address")
                        .setView(input)
                        .setPositiveButton("Save", (d, w) -> {
                            String h = input.getText().toString().trim();
                            if (!h.isEmpty()) {
                                prefs.edit().putString(KEY_HOST, h).apply();
                                loadDashboard();
                            }
                        })
                        .setNegativeButton("Cancel", null)
                        .show();
            });
        }
    }

    @Override
    public void onBackPressed() {
        if (webView != null && webView.canGoBack()) {
            webView.goBack();
        } else {
            super.onBackPressed();
        }
    }
}
