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
import android.graphics.Paint;
import android.graphics.Typeface;
import android.graphics.drawable.Icon;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;
import android.os.SystemClock;

import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

public class LiveSyncService extends Service {
    private static final String CHANNEL_ID = "hw_live_sync";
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
                if (changed) {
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
                    CHANNEL_ID, "Live Temperature", NotificationManager.IMPORTANCE_LOW);
            ch.setShowBadge(false);
            ch.setSound(null, null);
            ch.enableVibration(false);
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
                .setContentIntent(pi);

        if (Build.VERSION.SDK_INT >= 23) {
            nb.setSmallIcon(Icon.createWithBitmap(renderStatusBarTempBitmap(tempText)));
        } else {
            nb.setSmallIcon(R.mipmap.ic_launcher);
        }
        return nb.build();
    }

    private Bitmap renderStatusBarTempBitmap(String tempText) {
        int size = 64;
        Bitmap bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(bmp);
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        p.setColor(Color.WHITE);
        p.setTextAlign(Paint.Align.CENTER);
        p.setTypeface(Typeface.create("sans-serif-condensed", Typeface.BOLD));
        String txt = (tempText == null || tempText.isEmpty()) ? "--\u00B0" : tempText;
        p.setTextSize(txt.length() <= 3 ? 38f : 30f);
        c.drawText(txt, size / 2f, 45f, p);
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
