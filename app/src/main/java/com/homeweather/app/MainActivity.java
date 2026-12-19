package com.homeweather.app;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.location.Address;
import android.location.Geocoder;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.webkit.JavascriptInterface;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class MainActivity extends Activity {
    private static final String PREFS = "hw_prefs";
    private static final String KEY_LAT = "loc_lat";
    private static final String KEY_LON = "loc_lon";
    private static final String KEY_CITY = "loc_city";
    private static final int REQ_LOC = 101;

    private WebView webView;
    private SharedPreferences prefs;
    private final ExecutorService ioPool = Executors.newSingleThreadExecutor();
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private volatile String lastLocationJson = null;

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

        webView.setWebViewClient(new WebViewClient() {
            @Override
            public void onPageFinished(WebView view, String url) {
                super.onPageFinished(view, url);
                if (lastLocationJson != null) {
                    pushJs("window.__onPhoneLocation && window.__onPhoneLocation(" + lastLocationJson + ")");
                }
            }
        });
        webView.addJavascriptInterface(new Bridge(), "AndroidApp");

        setContentView(webView);
        webView.loadUrl("file:///android_asset/index.html");
        ensurePermissionsAndServiceOnStart();
    }

    @Override
    protected void onResume() {
        super.onResume();
        LiveSyncService.ensureStarted(this);
        LiveTempWidgetProvider.scheduleNextAlarm(this);
    }

    private void pushJs(String script) {
        mainHandler.post(() -> {
            if (webView != null) {
                webView.evaluateJavascript(script, null);
            }
        });
    }

    private boolean hasLocationPermission() {
        return checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
                || checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED;
    }

    private void ensurePermissionsAndServiceOnStart() {
        List<String> req = new ArrayList<>();
        if (!hasLocationPermission()) {
            req.add(Manifest.permission.ACCESS_COARSE_LOCATION);
            req.add(Manifest.permission.ACCESS_FINE_LOCATION);
        } else {
            fetchPhoneLocation(false);
        }
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            req.add(Manifest.permission.POST_NOTIFICATIONS);
        }
        if (!req.isEmpty()) {
            requestPermissions(req.toArray(new String[0]), REQ_LOC);
        }
        LiveSyncService.ensureStarted(this);
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_LOC) {
            if (hasLocationPermission()) {
                fetchPhoneLocation(true);
            } else {
                publishDeniedLocation();
            }
            LiveSyncService.ensureStarted(this);
        }
    }

    private void publishDeniedLocation() {
        try {
            JSONObject obj = new JSONObject();
            obj.put("granted", false);
            String lat = prefs.getString(KEY_LAT, "");
            String lon = prefs.getString(KEY_LON, "");
            if (!lat.isEmpty() && !lon.isEmpty()) {
                obj.put("lat", Double.parseDouble(lat));
                obj.put("lon", Double.parseDouble(lon));
                obj.put("city", prefs.getString(KEY_CITY, ""));
            }
            lastLocationJson = obj.toString();
            pushJs("window.__onPhoneLocation && window.__onPhoneLocation(" + lastLocationJson + ")");
        } catch (Exception ignored) {
        }
    }

    @SuppressLint("MissingPermission")
    private void fetchPhoneLocation(boolean forceFresh) {
        if (!hasLocationPermission()) {
            publishDeniedLocation();
            return;
        }
        LocationManager lm = (LocationManager) getSystemService(Context.LOCATION_SERVICE);
        if (lm == null) {
            publishDeniedLocation();
            return;
        }

        Location bestLast = null;
        String[] providers = new String[]{
                LocationManager.NETWORK_PROVIDER,
                LocationManager.GPS_PROVIDER,
                LocationManager.PASSIVE_PROVIDER
        };
        for (String p : providers) {
            try {
                Location l = lm.getLastKnownLocation(p);
                if (l != null && (bestLast == null || l.getTime() > bestLast.getTime())) {
                    bestLast = l;
                }
            } catch (Exception ignored) {
            }
        }
        if (bestLast != null) {
            handleNewLocation(bestLast);
        }

        List<String> active = new ArrayList<>();
        try {
            if (lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER)) {
                active.add(LocationManager.NETWORK_PROVIDER);
            }
        } catch (Exception ignored) {
        }
        try {
            if (lm.isProviderEnabled(LocationManager.GPS_PROVIDER)) {
                active.add(LocationManager.GPS_PROVIDER);
            }
        } catch (Exception ignored) {
        }
        if (Build.VERSION.SDK_INT >= 31) {
            try {
                if (lm.isProviderEnabled(LocationManager.FUSED_PROVIDER)) {
                    active.add(LocationManager.FUSED_PROVIDER);
                }
            } catch (Exception ignored) {
            }
        }

        if (active.isEmpty()) {
            if (bestLast == null) publishDeniedLocation();
            return;
        }

        final LocationListener listener = new LocationListener() {
            @Override
            public void onLocationChanged(Location location) {
                handleNewLocation(location);
                try {
                    lm.removeUpdates(this);
                } catch (Exception ignored) {
                }
            }
            @Override public void onProviderEnabled(String provider) {}
            @Override public void onProviderDisabled(String provider) {}
            @Override public void onStatusChanged(String provider, int status, Bundle extras) {}
        };

        mainHandler.post(() -> {
            for (String p : active) {
                try {
                    lm.requestLocationUpdates(p, 0L, 0f, listener, Looper.getMainLooper());
                } catch (Exception ignored) {
                }
            }
            mainHandler.postDelayed(() -> {
                try {
                    lm.removeUpdates(listener);
                } catch (Exception ignored) {
                }
            }, forceFresh ? 12000L : 9000L);
        });
    }

    private void handleNewLocation(Location loc) {
        double lat = loc.getLatitude();
        double lon = loc.getLongitude();
        ioPool.execute(() -> {
            String city = "";
            try {
                Geocoder gc = new Geocoder(MainActivity.this, Locale.getDefault());
                List<Address> list = gc.getFromLocation(lat, lon, 1);
                if (list != null && !list.isEmpty()) {
                    Address a = list.get(0);
                    String c = a.getLocality();
                    if (c == null || c.isEmpty()) c = a.getSubAdminArea();
                    if (c == null || c.isEmpty()) c = a.getAdminArea();
                    if (c == null || c.isEmpty()) c = a.getSubLocality();
                    if (c != null) city = c.trim();
                }
            } catch (Exception ignored) {
            }

            prefs.edit()
                    .putString(KEY_LAT, String.valueOf(lat))
                    .putString(KEY_LON, String.valueOf(lon))
                    .putString(KEY_CITY, city)
                    .apply();

            try {
                JSONObject obj = new JSONObject();
                obj.put("granted", true);
                obj.put("lat", lat);
                obj.put("lon", lon);
                obj.put("city", city);
                lastLocationJson = obj.toString();
                pushJs("window.__onPhoneLocation && window.__onPhoneLocation(" + lastLocationJson + ")");
            } catch (Exception ignored) {
            }
        });
    }

    private class Bridge {
        @JavascriptInterface
        public String getLocationState() {
            if (lastLocationJson != null) return lastLocationJson;
            try {
                JSONObject obj = new JSONObject();
                obj.put("granted", hasLocationPermission());
                String lat = prefs.getString(KEY_LAT, "");
                String lon = prefs.getString(KEY_LON, "");
                if (!lat.isEmpty() && !lon.isEmpty()) {
                    obj.put("lat", Double.parseDouble(lat));
                    obj.put("lon", Double.parseDouble(lon));
                    obj.put("city", prefs.getString(KEY_CITY, ""));
                }
                return obj.toString();
            } catch (Exception e) {
                return "{\"granted\":false}";
            }
        }

        @JavascriptInterface
        public void updateWidget(String tempText, String mode) {
            ioPool.execute(() -> LiveTempWidgetProvider.updateFromApp(MainActivity.this, tempText, mode));
        }

        @JavascriptInterface
        public void requestLocationNow() {
            mainHandler.post(() -> {
                if (!hasLocationPermission()) {
                    requestPermissions(new String[]{
                            Manifest.permission.ACCESS_COARSE_LOCATION,
                            Manifest.permission.ACCESS_FINE_LOCATION
                    }, REQ_LOC);
                } else {
                    fetchPhoneLocation(true);
                }
            });
        }
    }

    @Override
    protected void onDestroy() {
        ioPool.shutdownNow();
        super.onDestroy();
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
