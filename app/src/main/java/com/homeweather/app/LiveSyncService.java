package com.homeweather.app;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.ServiceInfo;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;
import android.os.SystemClock;

import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

public class LiveSyncService extends Service {
    private static final String CHANNEL_ID = "hw_live_bar_v2";
    private static final int NOTIF_ID = 401;
    private static final String PREFS = "hw_prefs";
    private static final long POLL_INTERVAL_SECONDS = 5L;
    private static final long WIDGET_RESYNC_MS = 60_000L;

    private ScheduledExecutorService scheduler;
    private BroadcastReceiver screenReceiver;
    private volatile String lastShownTemp = "";
    private volatile String lastShownMode = "";
    private volatile long lastWidgetPushMs = 0L;

    public static void ensureStarted(Context ctx) {
        Intent i = new Intent(ctx, LiveSyncService.class);
        try {
            if (Build.VERSION.SDK_INT >= 26) {
                ctx.startForegroundService(i);
            } else {
                ctx.startService(i);
            }
        } catch (Exception ignored) {
        }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        createChannel();

        SharedPreferences prefs = getSharedPreferences(PREFS, MODE_PRIVATE);
        String t = prefs.getString("w_temp", "--\u00B0");
        String m = prefs.getString("w_mode", "offline");
        startForegroundCompat(buildNotification(t, m));

        screenReceiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                triggerPollNow();
            }
        };
        IntentFilter filter = new IntentFilter();
        filter.addAction(Intent.ACTION_SCREEN_ON);
        filter.addAction(Intent.ACTION_USER_PRESENT);
        registerReceiver(screenReceiver, filter);

        scheduler = Executors.newSingleThreadScheduledExecutor();
        scheduler.scheduleWithFixedDelay(() -> {
            PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
            if (pm == null || pm.isInteractive()) {
                pollOnce(false);
            }
        }, 1, POLL_INTERVAL_SECONDS, TimeUnit.SECONDS);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        triggerPollNow();
        return START_STICKY;
    }

    private void triggerPollNow() {
        if (scheduler != null && !scheduler.isShutdown()) {
            scheduler.execute(() -> pollOnce(true));
        }
    }

    private void pollOnce(boolean forceRefresh) {
        try {
            String[] latest = LiveTempWidgetProvider.fetchBestLiveTemp(this, forceRefresh);
            if (latest != null) {
                boolean changed = !latest[0].equals(lastShownTemp) || !latest[1].equals(lastShownMode);
                long now = SystemClock.elapsedRealtime();
                if (changed || forceRefresh || (now - lastWidgetPushMs) >= WIDGET_RESYNC_MS) {
                    LiveTempWidgetProvider.updateFromApp(this, latest[0], latest[1]);
                    lastWidgetPushMs = now;
                }
                if (changed || forceRefresh) {
                    lastShownTemp = latest[0];
                    lastShownMode = latest[1];
                    NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
                    if (nm != null) {
                        nm.notify(NOTIF_ID, buildNotification(latest[0], latest[1]));
                    }
                }
            }
        } catch (Exception ignored) {
        }
    }

    private void createChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationChannel ch = new NotificationChannel(
                    CHANNEL_ID, "Live Status Bar Temp", NotificationManager.IMPORTANCE_DEFAULT);
            ch.setShowBadge(false);
            ch.setSound(null, null);
            ch.enableVibration(false);
            ch.enableLights(false);
            ch.setLockscreenVisibility(Notification.VISIBILITY_PUBLIC);
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) nm.createNotificationChannel(ch);
        }
    }

    private void startForegroundCompat(Notification n) {
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
        } else {
            startForeground(NOTIF_ID, n);
        }
    }

    private Notification buildNotification(String tempText, String mode) {
        lastShownTemp = tempText;
        lastShownMode = mode;
        String label = "indoor".equals(mode) ? "Room: " + tempText + "C (Live)"
                : "outside".equals(mode) ? "Outside: " + tempText + "C"
                : "Waiting for ESP32...";

        Intent open = new Intent(this, MainActivity.class);
        open.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent pi = PendingIntent.getActivity(
                this, 2, open, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        Notification.Builder nb = (Build.VERSION.SDK_INT >= 26)
                ? new Notification.Builder(this, CHANNEL_ID)
                : new Notification.Builder(this);

        nb.setContentTitle("Home Weather")
                .setContentText(label)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setShowWhen(false)
                .setWhen(System.currentTimeMillis())
                .setSortKey("00")
                .setCategory(Notification.CATEGORY_STATUS)
                .setVisibility(Notification.VISIBILITY_PUBLIC)
                .setSmallIcon(resolveTempIconRes(tempText))
                .setLargeIcon(renderNotificationBadge(tempText, mode))
                .setContentIntent(pi);

        if (Build.VERSION.SDK_INT >= 31) {
            nb.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE);
        } else if (Build.VERSION.SDK_INT < 26) {
            nb.setPriority(Notification.PRIORITY_DEFAULT).setSound(null);
        }
        return nb.build();
    }

    private int resolveTempIconRes(String tempText) {
        try {
            if (tempText != null) {
                String clean = tempText.replace("\u00B0", "").replace("C", "").trim();
                int v = Integer.parseInt(clean);
                if (v >= -9 && v <= 55) {
                    String name = (v < 0) ? ("ic_t_n" + Math.abs(v)) : ("ic_t_" + v);
                    int id = getResources().getIdentifier(name, "drawable", getPackageName());
                    if (id != 0) return id;
                }
            }
        } catch (Exception ignored) {
        }
        return R.drawable.ic_t_off;
    }

    private Bitmap renderNotificationBadge(String tempText, String mode) {
        int size = 128;
        Bitmap bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(bmp);

        RectF rect = new RectF(4f, 4f, size - 4f, size - 4f);
        Paint bg = new Paint(Paint.ANTI_ALIAS_FLAG);
        bg.setShader(new LinearGradient(0, 0, size, size,
                Color.parseColor("#1D4ED8"), Color.parseColor("#0F172A"), Shader.TileMode.CLAMP));
        c.drawRoundRect(rect, 32f, 32f, bg);

        Paint dot = new Paint(Paint.ANTI_ALIAS_FLAG);
        if ("indoor".equals(mode)) {
            dot.setColor(Color.parseColor("#34D399"));
        } else if ("outside".equals(mode)) {
            dot.setColor(Color.parseColor("#38BDF8"));
        } else {
            dot.setColor(Color.parseColor("#94A3B8"));
        }
        c.drawCircle(24f, 24f, 7f, dot);

        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        p.setColor(Color.WHITE);
        p.setTextAlign(Paint.Align.CENTER);
        p.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        String txt = (tempText == null || tempText.isEmpty()) ? "--\u00B0" : tempText;
        p.setTextSize(txt.length() <= 3 ? 52f : 42f);
        Paint.FontMetrics fm = p.getFontMetrics();
        float y = (size / 2f) - ((fm.ascent + fm.descent()) / 2f) + 4f;
        c.drawText(txt, size / 2f, y, p);
        return bmp;
    }

    @Override
    public void onTimeout(int startId, int fgsType) {
        stopSelf();
    }

    @Override
    public void onDestroy() {
        if (screenReceiver != null) {
            try { unregisterReceiver(screenReceiver); } catch (Exception ignored) {}
        }
        if (scheduler != null) scheduler.shutdownNow();
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
