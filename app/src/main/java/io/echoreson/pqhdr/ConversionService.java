package io.echoreson.pqhdr;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.net.Uri;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;
import io.echoreson.pqhdr.fast.R;

public final class ConversionService extends Service implements BatchEngine.Listener {
    private static final String ACTION_START = "io.echoreson.pqhdr.START_CONVERSION";
    private static final String ACTION_STOP = "io.echoreson.pqhdr.STOP_CONVERSION";
    private static final String CHANNEL = "batch_conversion";
    private static final int NOTIFICATION_ID = 410;

    private final BatchEngine engine = BatchEngine.get();
    private NotificationManager notifications;
    private PowerManager.WakeLock wakeLock;
    private boolean converting;

    static void start(Context context, Uri input, Uri output, NativeConverter.Settings settings) {
        Intent intent = new Intent(context, ConversionService.class).setAction(ACTION_START)
                .putExtra("input", input.toString())
                .putExtra("output", output.toString())
                .putExtra("exposure", settings.exposure)
                .putExtra("white", settings.white)
                .putExtra("knee", settings.knee)
                .putExtra("headroom", settings.headroom)
                .putExtra("saturation", settings.saturation)
                .putExtra("quality", settings.quality)
                .putExtra("gainScale", settings.gainScale)
                .putExtra("chroma422", settings.chroma422)
                .putExtra("decodeThreads", settings.decodeThreads);
        context.startForegroundService(intent);
    }

    @Override public void onCreate() {
        super.onCreate();
        notifications = getSystemService(NotificationManager.class);
        NotificationChannel channel = new NotificationChannel(CHANNEL, "照片转换", NotificationManager.IMPORTANCE_LOW);
        notifications.createNotificationChannel(channel);
    }

    @Override public IBinder onBind(Intent intent) { return null; }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent != null ? intent.getAction() : null;
        if (ACTION_STOP.equals(action)) {
            if (converting) engine.cancel();
            else stopSelf(startId);
            return START_NOT_STICKY;
        }
        if (converting) return START_NOT_STICKY;
        if (!ACTION_START.equals(action)) {
            stopSelf(startId);
            return START_NOT_STICKY;
        }

        try {
            showForeground(notice("正在读取文件夹…", true, false, 0, 0));
            String input = intent.getStringExtra("input");
            String output = intent.getStringExtra("output");
            if (input == null || output == null || engine.isBusy()) {
                stopForeground(STOP_FOREGROUND_REMOVE);
                stopSelf(startId);
                return START_NOT_STICKY;
            }

            PowerManager power = getSystemService(PowerManager.class);
            wakeLock = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, getPackageName() + ":conversion");
            wakeLock.acquire();
            NativeConverter.Settings settings = new NativeConverter.Settings(
                    intent.getFloatExtra("exposure", 0),
                    intent.getIntExtra("white", 203),
                    intent.getIntExtra("knee", 40),
                    intent.getFloatExtra("headroom", 3),
                    intent.getIntExtra("saturation", 100),
                    intent.getIntExtra("quality", 92),
                    intent.getIntExtra("gainScale", 2),
                    intent.getBooleanExtra("chroma422", false),
                    intent.getIntExtra("decodeThreads", 4));

            converting = true;
            engine.start(this, Uri.parse(input), Uri.parse(output), settings);
            engine.attach(this);
        } catch (RuntimeException failure) {
            engine.reportStartFailure(failure);
            finish("无法启动后台转换");
        }
        return START_NOT_STICKY;
    }

    @Override public void onState(BatchEngine.State state) {
        if (!converting || state.previewing) return;
        if (state.busy) {
            boolean stopping = engine.isStopping();
            String message = stopping ? "处理完当前照片后停止" : state.message;
            if (state.total > 0) message += "  (" + (state.done + 1) + "/" + state.total + ")";
            publish(notice(message, true, stopping, state.done, state.total));
        } else {
            finish(state.message);
        }
    }

    @Override public void onTimeout(int startId, int foregroundServiceType) {
        if (converting) engine.cancel();
        finish("已达到系统后台运行时限");
    }

    @Override public void onDestroy() {
        engine.detach(this);
        if (converting) engine.cancel();
        releaseWakeLock();
        super.onDestroy();
    }

    private void showForeground(Notification notification) {
        if (Build.VERSION.SDK_INT >= 35) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING);
        } else if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
        } else {
            startForeground(NOTIFICATION_ID, notification);
        }
    }

    private Notification notice(String message, boolean working, boolean stopping, int done, int total) {
        Intent open = new Intent(this, MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        PendingIntent reopen = PendingIntent.getActivity(this, 0, open, PendingIntent.FLAG_IMMUTABLE);
        Notification.Builder notification = new Notification.Builder(this, CHANNEL)
                .setSmallIcon(R.drawable.ic_conversion_notification)
                .setContentTitle(getString(R.string.app_name))
                .setContentText(message.replace('\n', ' '))
                .setStyle(new Notification.BigTextStyle().bigText(message))
                .setContentIntent(reopen)
                .setOnlyAlertOnce(true)
                .setOngoing(working)
                .setAutoCancel(!working);
        if (working) {
            notification.setCategory(Notification.CATEGORY_PROGRESS)
                    .setProgress(total, done, total == 0);
            if (Build.VERSION.SDK_INT >= 31) {
                notification.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE);
            }
            if (!stopping) {
                Intent stop = new Intent(this, ConversionService.class).setAction(ACTION_STOP);
                PendingIntent cancel = PendingIntent.getService(this, 1, stop, PendingIntent.FLAG_IMMUTABLE);
                notification.addAction(new Notification.Action.Builder(null, "完成当前后停止", cancel).build());
            }
        }
        return notification.build();
    }

    private void finish(String message) {
        converting = false;
        engine.detach(this);
        releaseWakeLock();
        stopForeground(STOP_FOREGROUND_REMOVE);
        publish(notice(message, false, false, 0, 0));
        stopSelf();
    }

    private void publish(Notification notification) {
        try {
            if (notifications.areNotificationsEnabled()) notifications.notify(NOTIFICATION_ID, notification);
        } catch (SecurityException ignored) {
            // Notification access can change while a conversion is running.
        }
    }

    private void releaseWakeLock() {
        if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
        wakeLock = null;
    }
}
