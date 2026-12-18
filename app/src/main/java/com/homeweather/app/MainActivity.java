package com.homeweather.app;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.location.Address;
import android.location.Geocoder;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.Uri;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import android.net.wifi.WifiInfo;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.webkit.JavascriptInterface;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

public class MainActivity extends Activity {
    private static final String PREFS = "hw_prefs";
    private static final String KEY_HOST = "esp_host";
    private static final String KEY_LAT = "loc_lat";
    private static final String KEY_LON = "loc_lon";
    private static final String KEY_PLACE = "loc_place";
    private static final String DEFAULT_HOST = "10.215.198.200";
    private static final int REQ_LOC = 101;

    private WebView webView;
    private SharedPreferences prefs;
    private final ExecutorService ioPool = Executors.newCachedThreadPool();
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
        loadDashboard();
        ensureLocationOnStart();
    }

    private void loadDashboard() {
        List<String> lans = getLocalLanIps();
        for (String ip : lans) {
            if (ip.startsWith("192.168.4.")) {
                prefs.edit().putString(KEY_HOST, "192.168.4.1").apply();
                break;
            }
        }
        String host = prefs.getString(KEY_HOST, DEFAULT_HOST);
        webView.loadUrl("file:///android_asset/index.html?host=" + Uri.encode(host));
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

    private void ensureLocationOnStart() {
        if (!hasLocationPermission()) {
            requestPermissions(new String[]{
                    Manifest.permission.ACCESS_FINE_LOCATION,
                    Manifest.permission.ACCESS_COARSE_LOCATION
            }, REQ_LOC);
        } else {
            fetchPhoneLocation(false);
        }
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
        }
    }

    private void publishDeniedLocation() {
        try {
            JSONObject obj = new JSONObject();
            obj.put("granted", false);
            String cachedLat = prefs.getString(KEY_LAT, "");
            String cachedLon = prefs.getString(KEY_LON, "");
            if (!cachedLat.isEmpty() && !cachedLon.isEmpty()) {
                obj.put("lat", Double.parseDouble(cachedLat));
                obj.put("lon", Double.parseDouble(cachedLon));
                obj.put("place", prefs.getString(KEY_PLACE, ""));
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

        // Send best cached location immediately so weather renders at startup without delay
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

        // Request an active fix (network + GPS) for fresh accuracy
        List<String> listenProviders = new ArrayList<>();
        try {
            if (lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER)) {
                listenProviders.add(LocationManager.NETWORK_PROVIDER);
            }
        } catch (Exception ignored) {
        }
        try {
            if (lm.isProviderEnabled(LocationManager.GPS_PROVIDER)) {
                listenProviders.add(LocationManager.GPS_PROVIDER);
            }
        } catch (Exception ignored) {
        }
        if (Build.VERSION.SDK_INT >= 31) {
            try {
                if (lm.isProviderEnabled(LocationManager.FUSED_PROVIDER)) {
                    listenProviders.add(LocationManager.FUSED_PROVIDER);
                }
            } catch (Exception ignored) {
            }
        }

        if (listenProviders.isEmpty()) {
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

            @Override
            public void onProviderEnabled(String provider) {}

            @Override
            public void onProviderDisabled(String provider) {}

            @Override
            public void onStatusChanged(String provider, int status, Bundle extras) {}
        };

        mainHandler.post(() -> {
            for (String p : listenProviders) {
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
            String place = "";
            try {
                Geocoder gc = new Geocoder(MainActivity.this, Locale.getDefault());
                List<Address> list = gc.getFromLocation(lat, lon, 1);
                if (list != null && !list.isEmpty()) {
                    Address a = list.get(0);
                    String sub = a.getSubLocality();
                    String city = a.getLocality();
                    String area = a.getSubAdminArea();
                    String state = a.getAdminArea();
                    String primary = (city != null && !city.isEmpty()) ? city
                            : (area != null && !area.isEmpty()) ? area : state;
                    if (sub != null && !sub.isEmpty() && primary != null && !sub.equalsIgnoreCase(primary)) {
                        place = sub + ", " + primary;
                    } else if (primary != null) {
                        place = primary;
                    }
                }
            } catch (Exception ignored) {
            }

            prefs.edit()
                    .putString(KEY_LAT, String.valueOf(lat))
                    .putString(KEY_LON, String.valueOf(lon))
                    .putString(KEY_PLACE, place)
                    .apply();

            try {
                JSONObject obj = new JSONObject();
                obj.put("granted", true);
                obj.put("lat", lat);
                obj.put("lon", lon);
                obj.put("place", place);
                lastLocationJson = obj.toString();
                pushJs("window.__onPhoneLocation && window.__onPhoneLocation(" + lastLocationJson + ")");
            } catch (Exception ignored) {
            }
        });
    }

    private Network findWifiClientNetwork() {
        try {
            ConnectivityManager cm = (ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) return null;
            for (Network n : cm.getAllNetworks()) {
                NetworkCapabilities caps = cm.getNetworkCapabilities(n);
                if (caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
                    return n;
                }
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    private String httpCall(String fullUrl, String method, String formBody, int connectMs, int readMs, boolean preferWifi) throws Exception {
        URL url = new URL(fullUrl);
        Network wifiNet = preferWifi ? findWifiClientNetwork() : null;
        HttpURLConnection conn = null;
        try {
            conn = (wifiNet != null)
                    ? (HttpURLConnection) wifiNet.openConnection(url)
                    : (HttpURLConnection) url.openConnection();
            return executeHttp(conn, method, formBody, connectMs, readMs);
        } catch (Exception firstErr) {
            if (wifiNet != null) {
                if (conn != null) conn.disconnect();
                HttpURLConnection fallback = (HttpURLConnection) url.openConnection();
                return executeHttp(fallback, method, formBody, connectMs, readMs);
            }
            throw firstErr;
        }
    }

    private String executeHttp(HttpURLConnection conn, String method, String formBody, int connectMs, int readMs) throws Exception {
        try {
            conn.setConnectTimeout(connectMs);
            conn.setReadTimeout(readMs);
            conn.setRequestMethod(method);
            conn.setUseCaches(false);
            if ("POST".equalsIgnoreCase(method)) {
                conn.setDoOutput(true);
                conn.setRequestProperty("Content-Type", "application/x-www-form-urlencoded");
                byte[] bytes = (formBody == null ? "" : formBody).getBytes(StandardCharsets.UTF_8);
                try (OutputStream os = conn.getOutputStream()) {
                    os.write(bytes);
                }
            }
            int code = conn.getResponseCode();
            InputStream is = (code >= 200 && code < 400) ? conn.getInputStream() : conn.getErrorStream();
            if (is == null) return "{}";
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[2048];
            int r;
            while ((r = is.read(buf)) != -1) {
                bos.write(buf, 0, r);
            }
            return bos.toString(StandardCharsets.UTF_8.name());
        } finally {
            conn.disconnect();
        }
    }

    private List<String> getLocalLanIps() {
        List<String> ips = new ArrayList<>();
        try {
            Enumeration<NetworkInterface> ifaces = NetworkInterface.getNetworkInterfaces();
            while (ifaces != null && ifaces.hasMoreElements()) {
                NetworkInterface iface = ifaces.nextElement();
                if (!iface.isUp() || iface.isLoopback()) continue;
                String name = iface.getName().toLowerCase(Locale.US);
                if (name.startsWith("rmnet") || name.startsWith("ccmni") || name.startsWith("tun") || name.startsWith("dummy")) {
                    continue;
                }
                Enumeration<InetAddress> addrs = iface.getInetAddresses();
                while (addrs.hasMoreElements()) {
                    InetAddress addr = addrs.nextElement();
                    if (addr instanceof Inet4Address && !addr.isLoopbackAddress()) {
                        String host = addr.getHostAddress();
                        if (host != null && (host.startsWith("192.168.") || host.startsWith("10.") || host.startsWith("172."))) {
                            ips.add(host);
                        }
                    }
                }
            }
        } catch (Exception ignored) {
        }
        return ips;
    }

    private String resolveMdnsIp() {
        NsdManager nsd = (NsdManager) getSystemService(Context.NSD_SERVICE);
        if (nsd == null) return null;
        AtomicReference<String> foundIp = new AtomicReference<>(null);
        CountDownLatch latch = new CountDownLatch(1);
        NsdManager.DiscoveryListener dl = new NsdManager.DiscoveryListener() {
            @Override public void onDiscoveryStarted(String regType) {}
            @Override public void onServiceFound(NsdServiceInfo service) {
                if (service.getServiceName() != null
                        && service.getServiceName().toLowerCase(Locale.US).contains("home-weather")) {
                    try {
                        nsd.resolveService(service, new NsdManager.ResolveListener() {
                            @Override public void onResolveFailed(NsdServiceInfo s, int err) { latch.countDown(); }
                            @Override public void onServiceResolved(NsdServiceInfo s) {
                                InetAddress host = s.getHost();
                                if (host != null && host.getHostAddress() != null) {
                                    foundIp.compareAndSet(null, host.getHostAddress());
                                }
                                latch.countDown();
                            }
                        });
                    } catch (Exception e) {
                        latch.countDown();
                    }
                }
            }
            @Override public void onServiceLost(NsdServiceInfo service) {}
            @Override public void onDiscoveryStopped(String serviceType) {}
            @Override public void onStartDiscoveryFailed(String serviceType, int err) { latch.countDown(); }
            @Override public void onStopDiscoveryFailed(String serviceType, int err) {}
        };
        try {
            nsd.discoverServices("_http._tcp.", NsdManager.PROTOCOL_DNS_SD, dl);
            latch.await(1500, TimeUnit.MILLISECONDS);
        } catch (Exception ignored) {
        } finally {
            try { nsd.stopServiceDiscovery(dl); } catch (Exception ignored) {}
        }
        return foundIp.get();
    }

    private boolean isEspHost(String host, int timeoutMs) {
        try {
            String body = httpCall("http://" + host + "/data?probe=" + System.currentTimeMillis(),
                    "GET", null, timeoutMs, timeoutMs + 300, true);
            return body != null && body.startsWith("{")
                    && (body.contains("\"ok\"") || body.contains("GPIO27"));
        } catch (Exception e) {
            return false;
        }
    }

    private String cleanHost(String host) {
        if (host == null) return "";
        return host.trim().replaceFirst("^https?://", "").replaceAll("/.*$", "");
    }

    private class Bridge {
        @JavascriptInterface
        public void espRequestAsync(int reqId, String method, String path, String formBody) {
            ioPool.execute(() -> {
                JSONObject res = new JSONObject();
                String host = prefs.getString(KEY_HOST, DEFAULT_HOST);
                int readTimeout = (path != null && path.contains("/wifi/scan")) ? 8000 : 4500;
                try {
                    String body = httpCall("http://" + host + path, method, formBody, 3000, readTimeout, true);
                    res.put("ok", true);
                    res.put("body", body);
                } catch (Exception e) {
                    try {
                        res.put("ok", false);
                        res.put("error", e.getMessage() != null ? e.getMessage() : "Connection failed");
                    } catch (Exception ignored) {
                    }
                }
                pushJs("window.__onEspResp && window.__onEspResp(" + reqId + ", " + JSONObject.quote(res.toString()) + ")");
            });
        }

        @JavascriptInterface
        public void autoFindEsp(int reqId) {
            ioPool.execute(() -> {
                JSONObject out = new JSONObject();
                try {
                    Set<String> priority = new LinkedHashSet<>();
                    List<String> lans = getLocalLanIps();
                    for (String lip : lans) {
                        if (lip.startsWith("192.168.4.")) priority.add("192.168.4.1");
                        else if (lip.startsWith("10.215.198.")) priority.add("10.215.198.200");
                    }
                    String saved = prefs.getString(KEY_HOST, DEFAULT_HOST);
                    if (!saved.isEmpty()) priority.add(saved);
                    String mdnsIp = resolveMdnsIp();
                    if (mdnsIp != null && !mdnsIp.isEmpty()) priority.add(mdnsIp);
                    priority.add("10.215.198.200");
                    priority.add("192.168.4.1");

                    for (String cand : priority) {
                        if (isEspHost(cand, 900)) {
                            prefs.edit().putString(KEY_HOST, cand).apply();
                            out.put("found", true);
                            out.put("host", cand);
                            pushJs("window.__onEspFound && window.__onEspFound(" + reqId + ", " + JSONObject.quote(out.toString()) + ")");
                            return;
                        }
                    }

                    // Scan active local LAN/hotspot /24 subnets quickly in parallel
                    List<String> targets = new ArrayList<>();
                    for (String localIp : getLocalLanIps()) {
                        int lastDot = localIp.lastIndexOf('.');
                        if (lastDot > 0) {
                            String prefix = localIp.substring(0, lastDot + 1);
                            for (int i = 1; i <= 254; i++) {
                                String ip = prefix + i;
                                if (!ip.equals(localIp) && !priority.contains(ip)) {
                                    targets.add(ip);
                                }
                            }
                        }
                    }

                    if (!targets.isEmpty()) {
                        ExecutorService scanPool = Executors.newFixedThreadPool(32);
                        AtomicReference<String> match = new AtomicReference<>(null);
                        List<Future<?>> futures = new ArrayList<>(targets.size());
                        for (String ip : targets) {
                            futures.add(scanPool.submit(() -> {
                                if (match.get() != null) return;
                                if (isEspHost(ip, 450)) {
                                    match.compareAndSet(null, ip);
                                }
                            }));
                        }
                        long deadline = System.currentTimeMillis() + 10000L;
                        for (Future<?> f : futures) {
                            if (match.get() != null) break;
                            long rem = deadline - System.currentTimeMillis();
                            if (rem <= 0) break;
                            try { f.get(Math.min(rem, 1500L), TimeUnit.MILLISECONDS); } catch (Exception ignored) {}
                        }
                        scanPool.shutdownNow();
                        String hit = match.get();
                        if (hit != null) {
                            prefs.edit().putString(KEY_HOST, hit).apply();
                            out.put("found", true);
                            out.put("host", hit);
                            pushJs("window.__onEspFound && window.__onEspFound(" + reqId + ", " + JSONObject.quote(out.toString()) + ")");
                            return;
                        }
                    }

                    out.put("found", false);
                    out.put("error", "ESP32 not found on current Wi-Fi or 192.168.4.1");
                } catch (Exception e) {
                    try {
                        out.put("found", false);
                        out.put("error", e.getMessage());
                    } catch (Exception ignored) {}
                }
                pushJs("window.__onEspFound && window.__onEspFound(" + reqId + ", " + JSONObject.quote(out.toString()) + ")");
            });
        }

        @JavascriptInterface
        public String getHost() {
            return prefs.getString(KEY_HOST, DEFAULT_HOST);
        }

        @JavascriptInterface
        public void saveHost(String host) {
            String clean = cleanHost(host);
            if (clean.isEmpty()) return;
            prefs.edit().putString(KEY_HOST, clean).apply();
            mainHandler.post(MainActivity.this::loadDashboard);
        }

        @JavascriptInterface
        public void setHostNoReload(String host) {
            String clean = cleanHost(host);
            if (!clean.isEmpty()) {
                prefs.edit().putString(KEY_HOST, clean).apply();
            }
        }

        @JavascriptInterface
        public String getPhoneNetInfo() {
            JSONObject obj = new JSONObject();
            try {
                String ssid = "";
                boolean hasWifiClient = findWifiClientNetwork() != null;
                if (hasWifiClient && hasLocationPermission()) {
                    WifiManager wm = (WifiManager) getApplicationContext().getSystemService(WIFI_SERVICE);
                    if (wm != null) {
                        WifiInfo wi = wm.getConnectionInfo();
                        if (wi != null && wi.getSSID() != null) {
                            String raw = wi.getSSID().replace("\"", "");
                            if (!raw.equals("<unknown ssid>")) ssid = raw;
                        }
                    }
                }
                List<String> ips = getLocalLanIps();
                obj.put("ssid", ssid);
                obj.put("hasWifiClient", hasWifiClient);
                obj.put("localIps", android.text.TextUtils.join(", ", ips));
                obj.put("host", prefs.getString(KEY_HOST, DEFAULT_HOST));
            } catch (Exception ignored) {
            }
            return obj.toString();
        }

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
                    obj.put("place", prefs.getString(KEY_PLACE, ""));
                }
                return obj.toString();
            } catch (Exception e) {
                return "{\"granted\":false}";
            }
        }

        @JavascriptInterface
        public void requestLocationNow() {
            mainHandler.post(() -> {
                if (!hasLocationPermission()) {
                    requestPermissions(new String[]{
                            Manifest.permission.ACCESS_FINE_LOCATION,
                            Manifest.permission.ACCESS_COARSE_LOCATION
                    }, REQ_LOC);
                } else {
                    fetchPhoneLocation(true);
                }
            });
        }

        @JavascriptInterface
        public void openWifiSettings() {
            mainHandler.post(() -> {
                try {
                    startActivity(new Intent(Settings.ACTION_WIFI_SETTINGS));
                } catch (Exception ignored) {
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
