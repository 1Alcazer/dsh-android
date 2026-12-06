package dev.dsh.android;

import android.app.Notification;
import android.app.NotificationManager;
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
 *
 * <p>Uses {@code specialUse} on Android 14+ to avoid the 6-hour {@code dataSync} limit,
 * guards foreground promotion and notification updates defensively for OEM ROMs, and never
 * cancels itself synchronously inside {@link #onCreate()}.</p>
 */
public final class EngineService extends Service implements Engine.Listener {
    private static final int NOTIFICATION_ID = 1001;
    private static final String ACTION_START = "dev.dsh.android.action.START";
    private static final String ACTION_STOP = "dev.dsh.android.action.STOP";

    private PowerManager.WakeLock wakeLock;
    private Engine engine;
    private volatile boolean foreground;
    private volatile boolean explicitStop;

    public static void start(Context context) {
        try {
            Intent intent = new Intent(context, EngineService.class).setAction(ACTION_START);
            if (Build.VERSION.SDK_INT >= 26) {
                context.startForegroundService(intent);
            } else {
                context.startService(intent);
            }
        } catch (Throwable error) {
            LogStore.append("EngineService", "start skipped: " + error.getMessage());
        }
    }

    public static void stop(Context context) {
        try {
            context.stopService(new Intent(context, EngineService.class));
        } catch (Throwable ignored) {
        }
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
            explicitStop = true;
            if (engine != null) engine.stop();
            stopSelfCleanly();
            return START_NOT_STICKY;
        }
        explicitStop = false;
        promoteForeground(buildNotification(
                engine != null ? engine.state() : Engine.State.STARTING,
                engine != null ? engine.statusMessage() : getString(R.string.engine_preparing)));
        acquireWakeLock();
        return START_STICKY;
    }

    private void promoteForeground(Notification notification) {
        try {
            if (Build.VERSION.SDK_INT >= 34) {
                startForeground(NOTIFICATION_ID, notification,
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
            } else {
                startForeground(NOTIFICATION_ID, notification);
            }
            foreground = true;
        } catch (Throwable error) {
            foreground = false;
            LogStore.append("EngineService", "foreground start refused: " + error);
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
            title = "Loading DeepSeek Harness";
        } else {
            title = "DeepSeek Harness";
        }
        String text = (message != null && !message.isEmpty())
                ? message
                : getString(R.string.engine_preparing);

        Notification.Builder builder = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, App.CHANNEL_ENGINE)
                : new Notification.Builder(this);
        builder.setSmallIcon(R.drawable.ic_stat)
                .setContentTitle(title)
                .setContentText(text)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setShowWhen(false)
                .setCategory(Notification.CATEGORY_SERVICE)
                .setContentIntent(contentPending)
                .addAction(new Notification.Action.Builder(
                        android.R.drawable.ic_menu_close_clear_cancel,
                        "Stop",
                        stopPending).build());
        return builder.build();
    }

    private static int pendingFlags() {
        return PendingIntent.FLAG_UPDATE_CURRENT
                | (Build.VERSION.SDK_INT >= 23 ? PendingIntent.FLAG_IMMUTABLE : 0);
    }

    private void acquireWakeLock() {
        try {
            if (wakeLock != null && wakeLock.isHeld()) return;
            PowerManager pm = getSystemService(PowerManager.class);
            if (pm == null) return;
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "DshAndroid::EngineWakeLock");
            wakeLock.setReferenceCounted(false);
            wakeLock.acquire();
        } catch (Throwable ignored) {
        }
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
        foreground = false;
        releaseWakeLock();
        try {
            if (Build.VERSION.SDK_INT >= 24) {
                stopForeground(STOP_FOREGROUND_REMOVE);
            } else {
                @SuppressWarnings("deprecation")
                boolean remove = true;
                stopForeground(remove);
            }
        } catch (Throwable ignored) {
        }
        stopSelf();
    }

    @Override
    public void onState(Engine.State state, String message, int progressPercent) {
        if (!foreground && state != Engine.State.RUNNING) {
            return;
        }
        if ((state == Engine.State.STOPPED || state == Engine.State.FAILED) && (explicitStop || foreground)) {
            stopSelfCleanly();
            return;
        }
        if (!foreground) return;
        try {
            NotificationManager nm = getSystemService(NotificationManager.class);
            if (nm != null) {
                nm.notify(NOTIFICATION_ID, buildNotification(state, message));
            }
        } catch (Throwable ignored) {
        }
    }

    @Override
    public void onDestroy() {
        if (engine != null) engine.removeListener(this);
        releaseWakeLock();
        foreground = false;
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
