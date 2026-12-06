package dev.dsh.android;

import android.app.Application;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.os.Build;
import android.os.Looper;

import java.io.File;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/** Application entry point: resilient crash capture and notification channel setup. */
public final class App extends Application {
    public static final String TAG = "DshAndroid";
    public static final String CHANNEL_ENGINE = "engine";
    public static final String CHANNEL_AGENT = "agent";
    private static App instance;
    private static volatile boolean crashUiLaunched = false;

    public static App get() {
        return instance;
    }

    @Override
    public void onCreate() {
        super.onCreate();
        instance = this;
        installCrashHandler();
        createChannels();
    }

    public File logsDir() {
        File dir = new File(getFilesDir(), "logs");
        if (!dir.exists()) dir.mkdirs();
        return dir;
    }

    private void installCrashHandler() {
        final Thread.UncaughtExceptionHandler previous = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler((thread, error) -> {
            String trace = "";
            try {
                StringWriter buffer = new StringWriter();
                buffer.write(new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(new Date()));
                buffer.write("\nFATAL on " + thread.getName() + "\n");
                error.printStackTrace(new PrintWriter(buffer));
                trace = buffer.toString();
                LogStore.appendRaw(this, "crash.log", trace);
            } catch (Throwable ignored) {
                // Never mask the original crash.
            }
            if (!crashUiLaunched && thread == Looper.getMainLooper().getThread()) {
                crashUiLaunched = true;
                try {
                    CrashActivity.launch(this, thread.getName(), trace);
                    android.os.Process.killProcess(android.os.Process.myPid());
                    System.exit(10);
                    return;
                } catch (Throwable ignored) {
                }
            }
            if (previous != null) previous.uncaughtException(thread, error);
        });
    }

    private void createChannels() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return;
        try {
            NotificationManager manager = getSystemService(NotificationManager.class);
            if (manager == null) return;
            NotificationChannel engine = new NotificationChannel(
                    CHANNEL_ENGINE,
                    getString(R.string.app_name),
                    NotificationManager.IMPORTANCE_LOW);
            engine.setDescription("Keeps the on-device DeepSeek Harness engine running.");
            engine.setShowBadge(false);
            manager.createNotificationChannel(engine);

            NotificationChannel agent = new NotificationChannel(
                    CHANNEL_AGENT,
                    "Agent Alerts",
                    NotificationManager.IMPORTANCE_DEFAULT);
            agent.setDescription("Notifications sent by DeepSeek Harness agents and dsh-ctl.");
            manager.createNotificationChannel(agent);
        } catch (Throwable ignored) {
        }
    }
}
