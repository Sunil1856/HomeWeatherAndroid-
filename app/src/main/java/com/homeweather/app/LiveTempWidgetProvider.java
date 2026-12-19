package com.homeweather.app;

import android.app.AlarmManager;
import android.app.PendingIntent;
import android.appwidget.AppWidgetManager;
import android.appwidget.AppWidgetProvider;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.os.Build;
import android.os.SystemClock;
import android.widget.RemoteViews;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class LiveTempWidgetProvider extends AppWidgetProvider {
    public static final String ACTION_REFRESH = "com.homeweather.app.ACTION_REFRESH_WIDGET";
    private static final String PREFS = "hw_prefs";
    private static final String KEY_TEMP = "w_temp";
    private static final String KEY_MODE = "w_mode"; // "indoor" | "outside" | "offline"
    private static final String KEY_LAT = "loc_lat";
    private static final String KEY_LON = "loc_lon";
    private static final String ESP_DATA_URL = "http://10.215.198.200/data";
    private static final long ALARM_INTERVAL_MS = 60 * 1000L;
    private static final long OUTSIDE_CACHE_MS = 60 * 1000L;
    private static volatile long lastOutsideAttemptMs = 0L;

    private static final ExecutorService POOL = Executors.newSingleThreadExecutor();

    public static void updateFromApp(Context ctx, String tempText, String mode) {
        SharedPreferences prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        prefs.edit()
                .putString(KEY_TEMP, tempText)
                .putString(KEY_MODE, mode)
                .apply();
        pushVisualUpdate(ctx, tempText, mode);
    }

    public static boolean hasWidgets(Context ctx) {
        AppWidgetManager mgr = AppWidgetManager.getInstance(ctx);
        int[] ids = mgr.getAppWidgetIds(new ComponentName(ctx, LiveTempWidgetProvider.class));
        return ids != null && ids.length > 0;
    }

    @Override
    public void onEnabled(Context context) {
        super.onEnabled(context);
        scheduleNextAlarm(context);
    }

    @Override
    public void onDisabled(Context context) {
        super.onDisabled(context);
        AlarmManager am = (AlarmManager) context.getSystemService(Context.ALARM_SERVICE);
        if (am != null) {
            am.cancel(alarmIntent(context));
        }
    }

    @Override
    public void onUpdate(Context context, AppWidgetManager appWidgetManager, int[] appWidgetIds) {
        SharedPreferences prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        String cachedTemp = prefs.getString(KEY_TEMP, "--\u00B0");
        String cachedMode = prefs.getString(KEY_MODE, "offline");
        pushVisualUpdate(context, cachedTemp, cachedMode);
        scheduleNextAlarm(context);
        refreshInBackground(context);
    }

    @Override
    public void onReceive(Context context, Intent intent) {
        super.onReceive(context, intent);
        String act = intent != null ? intent.getAction() : null;
        if (ACTION_REFRESH.equals(act)
                || Intent.ACTION_BOOT_COMPLETED.equals(act)
                || Intent.ACTION_MY_PACKAGE_REPLACED.equals(act)) {
            if (hasWidgets(context)) {
                scheduleNextAlarm(context);
                refreshInBackground(context);
            }
        }
    }

    private void refreshInBackground(Context context) {
        final PendingResult pr = goAsync();
        final Context appCtx = context.getApplicationContext();
        POOL.execute(() -> {
            try {
                String[] latest = fetchBestLiveTemp(appCtx);
                if (latest != null) {
                    updateFromApp(appCtx, latest[0], latest[1]);
                }
            } finally {
                if (pr != null) pr.finish();
            }
        });
    }

    public static String[] fetchBestLiveTemp(Context ctx) {
        return fetchBestLiveTemp(ctx, true);
    }

    public static String[] fetchBestLiveTemp(Context ctx, boolean forceOutsideRefresh) {
        // 1. Try indoor ESP32 reading (preferring Wi-Fi client Network if present)
        try {
            String body = httpGet(ctx, ESP_DATA_URL + "?t=" + System.currentTimeMillis(), 1200, true);
            JSONObject obj = new JSONObject(body);
            if (obj.optBoolean("ok", false)) {
                int t = obj.getInt("temp");
                lastOutsideAttemptMs = 0L;
                return new String[]{t + "\u00B0", "indoor"};
            }
        } catch (Exception ignored) {
        }

        // 2. Fallback to saved GPS outside temperature when away from home Wi-Fi (rate-limited to avoid API spam)
        long now = SystemClock.elapsedRealtime();
        if (!forceOutsideRefresh && lastOutsideAttemptMs != 0L && (now - lastOutsideAttemptMs) < OUTSIDE_CACHE_MS) {
            return null;
        }
        lastOutsideAttemptMs = now;
        try {
            SharedPreferences prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
            String lat = prefs.getString(KEY_LAT, "");
            String lon = prefs.getString(KEY_LON, "");
            if (!lat.isEmpty() && !lon.isEmpty()) {
                String url = "https://api.open-meteo.com/v1/forecast?latitude=" + lat
                        + "&longitude=" + lon + "&current=temperature_2m&timezone=auto";
                String body = httpGet(ctx, url, 3500, false);
                JSONObject obj = new JSONObject(body);
                JSONObject cur = obj.optJSONObject("current");
                if (cur != null && cur.has("temperature_2m")) {
                    long rounded = Math.round(cur.getDouble("temperature_2m"));
                    return new String[]{rounded + "\u00B0", "outside"};
                }
            }
        } catch (Exception ignored) {
        }

        return null;
    }

    private static Network findWifiNetwork(Context ctx) {
        try {
            ConnectivityManager cm = (ConnectivityManager) ctx.getSystemService(Context.CONNECTIVITY_SERVICE);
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

    private static String httpGet(Context ctx, String urlStr, int timeoutMs, boolean preferWifi) throws Exception {
        URL url = new URL(urlStr);
        Network wifiNet = preferWifi ? findWifiNetwork(ctx) : null;
        HttpURLConnection conn = null;
        try {
            conn = (wifiNet != null)
                    ? (HttpURLConnection) wifiNet.openConnection(url)
                    : (HttpURLConnection) url.openConnection();
            return readHttp(conn, timeoutMs);
        } catch (Exception firstErr) {
            if (wifiNet != null) {
                if (conn != null) conn.disconnect();
                HttpURLConnection fallback = (HttpURLConnection) url.openConnection();
                return readHttp(fallback, timeoutMs);
            }
            throw firstErr;
        }
    }

    private static String readHttp(HttpURLConnection conn, int timeoutMs) throws Exception {
        try {
            conn.setConnectTimeout(timeoutMs);
            conn.setReadTimeout(timeoutMs);
            conn.setRequestMethod("GET");
            conn.setUseCaches(false);
            InputStream is = conn.getInputStream();
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[1024];
            int n;
            while ((n = is.read(buf)) != -1) {
                bos.write(buf, 0, n);
            }
            return bos.toString(StandardCharsets.UTF_8.name());
        } finally {
            conn.disconnect();
        }
    }

    private static PendingIntent alarmIntent(Context ctx) {
        Intent i = new Intent(ctx, LiveTempWidgetProvider.class);
        i.setAction(ACTION_REFRESH);
        return PendingIntent.getBroadcast(
                ctx, 0, i, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    public static void scheduleNextAlarm(Context ctx) {
        AlarmManager am = (AlarmManager) ctx.getSystemService(Context.ALARM_SERVICE);
        if (am == null) return;
        long triggerAt = SystemClock.elapsedRealtime() + ALARM_INTERVAL_MS;
        PendingIntent pi = alarmIntent(ctx);
        if (Build.VERSION.SDK_INT >= 23) {
            am.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME, triggerAt, pi);
        } else {
            am.set(AlarmManager.ELAPSED_REALTIME, triggerAt, pi);
        }
    }

    private static void pushVisualUpdate(Context ctx, String tempText, String mode) {
        AppWidgetManager mgr = AppWidgetManager.getInstance(ctx);
        ComponentName cn = new ComponentName(ctx, LiveTempWidgetProvider.class);
        int[] ids = mgr.getAppWidgetIds(cn);
        if (ids == null || ids.length == 0) return;

        Bitmap bmp = renderIconBitmap(tempText, mode);

        Intent launch = new Intent(ctx, MainActivity.class);
        launch.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent pi = PendingIntent.getActivity(
                ctx, 1, launch, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        for (int id : ids) {
            RemoteViews rv = new RemoteViews(ctx.getPackageName(), R.layout.widget_live_icon);
            rv.setImageViewBitmap(R.id.widget_img, bmp);
            rv.setOnClickPendingIntent(R.id.widget_img, pi);
            mgr.updateAppWidget(id, rv);
        }
    }

    private static Bitmap renderIconBitmap(String tempText, String mode) {
        final int size = 192;
        Bitmap bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(bmp);

        RectF rect = new RectF(4f, 4f, size - 4f, size - 4f);
        Paint bgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        bgPaint.setShader(new LinearGradient(
                0f, 0f, size, size,
                Color.parseColor("#1D4ED8"),
                Color.parseColor("#0F172A"),
                Shader.TileMode.CLAMP));
        c.drawRoundRect(rect, 44f, 44f, bgPaint);

        Paint borderPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        borderPaint.setStyle(Paint.Style.STROKE);
        borderPaint.setStrokeWidth(2.5f);
        borderPaint.setColor(Color.argb(65, 255, 255, 255));
        c.drawRoundRect(rect, 44f, 44f, borderPaint);

        Paint sunPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        sunPaint.setShader(new LinearGradient(
                118f, 22f, 160f, 64f,
                Color.parseColor("#FDE047"),
                Color.parseColor("#F97316"),
                Shader.TileMode.CLAMP));
        c.drawCircle(142f, 42f, 16f, sunPaint);

        Paint cloudPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        cloudPaint.setColor(Color.parseColor("#F8FAFC"));
        Path cloud = new Path();
        cloud.addCircle(122f, 52f, 11f, Path.Direction.CW);
        cloud.addCircle(138f, 49f, 13f, Path.Direction.CW);
        cloud.addRect(122f, 48f, 146f, 63f, Path.Direction.CW);
        cloud.addCircle(146f, 55f, 8.5f, Path.Direction.CW);
        c.drawPath(cloud, cloudPaint);

        int dotColor = "indoor".equals(mode) ? Color.parseColor("#4ADE80")
                : "outside".equals(mode) ? Color.parseColor("#38BDF8")
                : Color.parseColor("#94A3B8");
        Paint dotPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        dotPaint.setColor(dotColor);
        c.drawCircle(36f, 38f, 8f, dotPaint);

        String display = (tempText == null || tempText.isEmpty()) ? "--\u00B0" : tempText;
        Paint textPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        textPaint.setColor(Color.WHITE);
        textPaint.setTextAlign(Paint.Align.CENTER);
        textPaint.setTypeface(Typeface.create("sans-serif", Typeface.BOLD));
        textPaint.setTextSize(display.length() <= 3 ? 74f : 58f);
        textPaint.setShadowLayer(6f, 0f, 3f, Color.argb(110, 0, 0, 0));
        c.drawText(display, size / 2f + 2f, 134f, textPaint);

        String sub = "indoor".equals(mode) ? "ROOM"
                : "outside".equals(mode) ? "OUTSIDE"
                : "OFFLINE";
        Paint subPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        subPaint.setColor(Color.parseColor("#BAE6FD"));
        subPaint.setTextAlign(Paint.Align.CENTER);
        subPaint.setTypeface(Typeface.create("sans-serif", Typeface.BOLD));
        subPaint.setLetterSpacing(0.14f);
        subPaint.setTextSize(17f);
        c.drawText(sub, size / 2f, 166f, subPaint);

        return bmp;
    }
}
