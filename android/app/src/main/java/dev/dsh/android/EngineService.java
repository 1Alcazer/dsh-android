package dev.dsh.android;

import android.app.Notification;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;

/**
 * Foreground service keeping the on-device Bionic ARM64 Node engine active while
 * streaming agent turns, running background subagents, or editing projects.
 */
public final class EngineService extends Service implements Engine.Listener {
    private static final int NOTIFICATION_ID = 1001;
    private static final String ACTION_START = "dev.dsh.android.action.START";
    private static final String ACTION_STOP = "dev.dsh.android.action.STOP";

    private PowerManager.WakeLock wakeLock;
    private Engine engine;

    public static void start(Context context) {
        Intent intent = new Intent(context, EngineService.class).setAction(ACTION_START);
        if (Build.VERSION.SDK_INT >= 26) {
            context.startForegroundService(intent);
        } else {
            context.startService(intent);
        }
    }

    public static void stop(Context context) {
        context.stopService(new Intent(context, EngineService.class));
    }

    @Override
    public void onCreate() {
        super.onCreate();
        engine = Engine.get(this);
        engine.addListener(this);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent != null ? intent.getAction() : ACTION_START;
        if (ACTION_STOP.equals(action)) {
            if (engine != null) engine.stop();
            stopSelfCleanly();
            return START_NOT_STICKY;
        }
        promoteForeground(buildNotification(
                engine != null ? engine.state() : Engine.State.STARTING,
                engine != null ? engine.statusMessage() : getString(R.string.engine_preparing)));
        acquireWakeLock();
        return START_STICKY;
    }

    private void promoteForeground(Notification notification) {
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIFICATION_ID, notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
        } else {
            startForeground(NOTIFICATION_ID, notification);
        }
    }

    private Notification buildNotification(Engine.State state, String message) {
        Intent openIntent = new Intent(this, MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent contentPending = PendingIntent.getActivity(
                this, 0, openIntent, pendingFlags());

        Intent stopIntent = new Intent(this, EngineService.class).setAction(ACTION_STOP);
        PendingIntent stopPending = PendingIntent.getService(
                this, 1, stopIntent, pendingFlags());

        String title;
        if (state == Engine.State.RUNNING && engine != null && engine.port() > 0) {
            title = "DeepSeek Harness · port " + engine.port();
        } else if (state == Engine.State.PREPARING) {
            title = "Preparing native engine";
        } else {
            title = "Starting DeepSeek Harness";
        }
        String text = (message != null && !message.isEmpty())
                ? message
                : getString(R.string.app_subtitle);

        Notification.Builder builder = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, App.CHANNEL_ENGINE)
                : new Notification.Builder(this);
        builder.setSmallIcon(R.drawable.ic_stat)
                .setContentTitle(title)
                .setContentText(text)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setContentIntent(contentPending)
                .addAction(new Notification.Action.Builder(
                        null, "Stop", stopPending).build());
        return builder.build();
    }

    private static int pendingFlags() {
        return PendingIntent.FLAG_UPDATE_CURRENT
                | (Build.VERSION.SDK_INT >= 23 ? PendingIntent.FLAG_IMMUTABLE : 0);
    }

    private void acquireWakeLock() {
        if (wakeLock != null && wakeLock.isHeld()) return;
        PowerManager pm = getSystemService(PowerManager.class);
        if (pm == null) return;
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "DshAndroid::EngineWakeLock");
        wakeLock.setReferenceCounted(false);
        wakeLock.acquire();
    }

    private void releaseWakeLock() {
        if (wakeLock != null && wakeLock.isHeld()) {
            try {
                wakeLock.release();
            } catch (Throwable ignored) {
            }
        }
    }

    private void stopSelfCleanly() {
        releaseWakeLock();
        if (Build.VERSION.SDK_INT >= 24) {
            stopForeground(STOP_FOREGROUND_REMOVE);
        } else {
            stopForeground(true);
        }
        stopSelf();
    }

    @Override
    public void onState(Engine.State state, String message, int progressPercent) {
        if (state == Engine.State.STOPPED || state == Engine.State.FAILED) {
            stopSelfCleanly();
            return;
        }
        android.app.NotificationManager nm = getSystemService(android.app.NotificationManager.class);
        if (nm != null) {
            nm.notify(NOTIFICATION_ID, buildNotification(state, message));
        }
    }

    @Override
    public void onDestroy() {
        if (engine != null) engine.removeListener(this);
        releaseWakeLock();
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
