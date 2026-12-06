package dev.dsh.android;

import android.app.Notification;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.net.Uri;
import android.os.BatteryManager;
import android.os.Build;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.os.StatFs;
import android.speech.tts.TextToSpeech;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Localhost-only Bearer-authenticated Android bridge running inside {@link EngineService}.
 * Exposes device telemetry, notifications, clipboard, file/URL opening, TTS, and
 * non-root {@code uid=2000} Shizuku/ADB execution to the DeepSeek Harness agent and {@code dsh-ctl}.
 */
public final class DshControlServer {
    private static final int DEFAULT_SYS_TIMEOUT_MS = 30000;
    private static final AtomicInteger NOTIF_SEQ = new AtomicInteger(2000);

    private final Context app;
    private final String token;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final ExecutorService pool = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "dsh-ctl-srv");
        t.setDaemon(true);
        return t;
    });

    private volatile ServerSocket serverSocket;
    private volatile int port = -1;
    private volatile boolean running = false;
    private volatile TextToSpeech tts;
    private volatile boolean ttsReady = false;

    public DshControlServer(Context context) {
        this.app = context.getApplicationContext();
        byte[] raw = new byte[24];
        new SecureRandom().nextBytes(raw);
        StringBuilder sb = new StringBuilder(48);
        for (byte b : raw) sb.append(String.format(Locale.US, "%02x", b));
        this.token = sb.toString();
    }

    public void start() throws IOException {
        if (running) return;
        ServerSocket ss = new ServerSocket(0, 32, InetAddress.getByName("127.0.0.1"));
        this.serverSocket = ss;
        this.port = ss.getLocalPort();
        this.running = true;

        Thread acceptThread = new Thread(() -> {
            while (running && !ss.isClosed()) {
                try {
                    Socket sock = ss.accept();
                    pool.execute(() -> handleClient(sock));
                } catch (IOException ignored) {
                    if (!running) break;
                }
            }
        }, "dsh-ctl-accept");
        acceptThread.setDaemon(true);
        acceptThread.start();
        LogStore.append("Control", "Android bridge listening at http://127.0.0.1:" + port);
    }

    public void stop() {
        running = false;
        ServerSocket ss = this.serverSocket;
        this.serverSocket = null;
        if (ss != null) {
            try {
                ss.close();
            } catch (IOException ignored) {
            }
        }
        TextToSpeech t = this.tts;
        this.tts = null;
        if (t != null) {
            try {
                t.shutdown();
            } catch (Throwable ignored) {
            }
        }
    }

    public String baseUrl() {
        return port > 0 ? ("http://127.0.0.1:" + port) : null;
    }

    public String token() {
        return token;
    }

    private void handleClient(Socket sock) {
        try (Socket s = sock) {
            s.setSoTimeout(35000);
            InputStream in = new BufferedInputStream(s.getInputStream(), 8192);
            OutputStream out = s.getOutputStream();

            String requestLine = readLine(in);
            if (requestLine == null || requestLine.isEmpty()) return;
            String[] parts = requestLine.split(" ");
            if (parts.length < 2) {
                writeJson(out, 400, errorJson("Malformed request"));
                return;
            }
            String method = parts[0].trim();
            String path = parts[1].trim();
            int qIdx = path.indexOf('?');
            if (qIdx >= 0) path = path.substring(0, qIdx);

            int contentLength = 0;
            String authHeader = null;
            String line;
            while ((line = readLine(in)) != null && !line.isEmpty()) {
                int colon = line.indexOf(':');
                if (colon <= 0) continue;
                String k = line.substring(0, colon).trim().toLowerCase(Locale.US);
                String v = line.substring(colon + 1).trim();
                if ("content-length".equals(k)) {
                    try {
                        contentLength = Math.max(0, Math.min(2 * 1024 * 1024, Integer.parseInt(v)));
                    } catch (NumberFormatException ignored) {
                    }
                } else if ("authorization".equals(k)) {
                    authHeader = v;
                }
            }

            if (authHeader == null || !authHeader.startsWith("Bearer ")) {
                writeJson(out, 401, errorJson("Unauthorized"));
                return;
            }
            String provided = authHeader.substring(7).trim();
            if (!MessageDigest.isEqual(
                    provided.getBytes(StandardCharsets.UTF_8),
                    token.getBytes(StandardCharsets.UTF_8))) {
                writeJson(out, 403, errorJson("Forbidden"));
                return;
            }

            String reqBody = "";
            if (contentLength > 0) {
                byte[] buf = new byte[contentLength];
                int off = 0;
                while (off < contentLength) {
                    int n = in.read(buf, off, contentLength - off);
                    if (n < 0) break;
                    off += n;
                }
                reqBody = new String(buf, 0, off, StandardCharsets.UTF_8);
            }

            dispatch(method, path, reqBody, out);
        } catch (Throwable e) {
            LogStore.append("Control", "Client error: " + e.getMessage());
        }
    }

    private void dispatch(String method, String path, String reqBody, OutputStream out) throws Exception {
        if ("GET".equals(method) && "/v1/status".equals(path)) {
            writeJson(out, 200, buildStatusJson());
            return;
        }
        if ("POST".equals(method) && "/v1/notify".equals(path)) {
            JSONObject body = new JSONObject(reqBody.isEmpty() ? "{}" : reqBody);
            String title = body.optString("title", "DeepSeek Harness");
            String msg = body.optString("message", "");
            postNotification(title, msg);
            writeJson(out, 200, new JSONObject().put("ok", true));
            return;
        }
        if ("POST".equals(method) && "/v1/toast".equals(path)) {
            JSONObject body = new JSONObject(reqBody.isEmpty() ? "{}" : reqBody);
            String msg = body.optString("message", "");
            mainHandler.post(() -> Toast.makeText(app, msg, Toast.LENGTH_SHORT).show());
            writeJson(out, 200, new JSONObject().put("ok", true));
            return;
        }
        if ("/v1/clipboard".equals(path)) {
            if ("GET".equals(method)) {
                String text = getClipboard();
                writeJson(out, 200, new JSONObject().put("ok", true).put("text", text));
                return;
            }
            if ("POST".equals(method)) {
                JSONObject body = new JSONObject(reqBody.isEmpty() ? "{}" : reqBody);
                setClipboard(body.optString("text", ""));
                writeJson(out, 200, new JSONObject().put("ok", true));
                return;
            }
        }
        if ("POST".equals(method) && "/v1/open".equals(path)) {
            JSONObject body = new JSONObject(reqBody.isEmpty() ? "{}" : reqBody);
            String target = body.optString("target", "").trim();
            if (target.isEmpty()) {
                writeJson(out, 400, errorJson("Missing target"));
                return;
            }
            openTarget(target);
            writeJson(out, 200, new JSONObject().put("ok", true).put("target", target));
            return;
        }
        if ("POST".equals(method) && "/v1/speak".equals(path)) {
            JSONObject body = new JSONObject(reqBody.isEmpty() ? "{}" : reqBody);
            String text = body.optString("text", "");
            speak(text);
            writeJson(out, 200, new JSONObject().put("ok", true));
            return;
        }
        if ("POST".equals(method) && "/v1/sys".equals(path)) {
            JSONObject body = new JSONObject(reqBody.isEmpty() ? "{}" : reqBody);
            String command = body.optString("command", "").trim();
            long timeoutMs = body.optLong("timeoutMs", DEFAULT_SYS_TIMEOUT_MS);
            if (command.isEmpty()) {
                writeJson(out, 400, errorJson("Missing command"));
                return;
            }
            executePrivileged(command, timeoutMs, false, out);
            return;
        }
        if ("POST".equals(method) && "/v1/sys-raw".equals(path)) {
            JSONObject body = new JSONObject(reqBody.isEmpty() ? "{}" : reqBody);
            String command = body.optString("command", "").trim();
            long timeoutMs = body.optLong("timeoutMs", DEFAULT_SYS_TIMEOUT_MS);
            if (command.isEmpty()) {
                writeRawSysError(out, 400, "rish: missing command\n");
                return;
            }
            executePrivileged(command, timeoutMs, true, out);
            return;
        }
        writeJson(out, 404, errorJson("Unknown endpoint: " + method + " " + path));
    }

    private JSONObject buildStatusJson() throws Exception {
        Engine engine = Engine.get(app);
        JSONObject root = new JSONObject();
        try {
            root.put("hardware", new JSONObject(NativeBridge.nativeHardwareSummary()));
        } catch (Throwable ignored) {
        }

        // Battery telemetry
        IntentFilter batFilter = new IntentFilter(Intent.ACTION_BATTERY_CHANGED);
        Intent batIntent = app.registerReceiver(null, batFilter);
        JSONObject bat = new JSONObject();
        if (batIntent != null) {
            int level = batIntent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
            int scale = batIntent.getIntExtra(BatteryManager.EXTRA_SCALE, 100);
            int temp = batIntent.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0);
            int status = batIntent.getIntExtra(BatteryManager.EXTRA_STATUS, -1);
            bat.put("percent", (level >= 0 && scale > 0) ? (level * 100) / scale : -1);
            bat.put("charging", status == BatteryManager.BATTERY_STATUS_CHARGING
                    || status == BatteryManager.BATTERY_STATUS_FULL);
            bat.put("tempC", temp / 10.0);
        }
        root.put("battery", bat);

        // Storage telemetry
        File ws = engine.workspaceDir();
        StatFs fs = new StatFs(ws.getAbsolutePath());
        JSONObject storage = new JSONObject();
        storage.put("workspace", ws.getAbsolutePath());
        storage.put("allFilesAccess", engine.hasAllFilesAccess());
        storage.put("freeMb", fs.getAvailableBytes() / (1024L * 1024L));
        storage.put("totalMb", fs.getTotalBytes() / (1024L * 1024L));
        root.put("storage", storage);

        // Privilege bridges (zero root)
        boolean shizukuInstalled = ShizukuBridge.isInstalled(app);
        boolean shizukuAlive = ShizukuBridge.isAlive();
        boolean shizukuPerm = shizukuAlive && ShizukuBridge.hasPermission();
        JSONObject shizuku = new JSONObject()
                .put("installed", shizukuInstalled)
                .put("running", shizukuAlive)
                .put("permissionGranted", shizukuPerm)
                .put("uid", shizukuPerm ? ShizukuBridge.serverUid() : -1)
                .put("version", shizukuPerm ? ShizukuBridge.serverVersion() : -1);
        root.put("shizuku", shizuku);

        List<String> adbOnline = AdbBridge.listOnlineDevices(app);
        if (adbOnline.isEmpty() && (!AdbBridge.latestConnectTarget().isEmpty() || !Prefs.adbTarget(app).isEmpty())) {
            AdbBridge.autoConnectIfNeeded(app);
            adbOnline = AdbBridge.listOnlineDevices(app);
        }
        JSONObject adb = new JSONObject()
                .put("savedTarget", Prefs.adbTarget(app))
                .put("nsdConnectTarget", AdbBridge.latestConnectTarget())
                .put("nsdPairingTarget", AdbBridge.latestPairingTarget())
                .put("onlineDevices", new JSONArray(adbOnline))
                .put("shellReady", !adbOnline.isEmpty());
        root.put("adb", adb);

        String tier;
        if (shizukuPerm) tier = "uid-2000-shizuku";
        else if (!adbOnline.isEmpty()) tier = "uid-2000-adb";
        else if (engine.hasAllFilesAccess()) tier = "app-uid-shared-storage";
        else tier = "app-uid";

        root.put("unrestrictedMode", Prefs.unrestricted(app));
        root.put("rootlessTier", tier);
        root.put("androidSdk", Build.VERSION.SDK_INT);
        root.put("enginePort", engine.port());
        return root;
    }

    private void executePrivileged(String command, long timeoutMs, boolean rawFrame, OutputStream out)
            throws Exception {
        String backend;
        ShizukuBridge.ExecResult res;
        if (ShizukuBridge.isAlive() && ShizukuBridge.hasPermission()) {
            backend = "shizuku";
            res = ShizukuBridge.exec(command, timeoutMs);
        } else if (!AdbBridge.listOnlineDevices(app).isEmpty() || AdbBridge.autoConnectIfNeeded(app)) {
            backend = "adb";
            res = AdbBridge.execShell(app, command, timeoutMs);
        } else {
            String msg = "No non-root uid=2000 privilege backend connected. Enable Shizuku or Wireless debugging in DSH Settings.";
            if (rawFrame) {
                writeRawSysError(out, 403, msg + "\n");
            } else {
                writeJson(out, 403, new JSONObject()
                        .put("ok", false)
                        .put("backend", "none")
                        .put("error", msg));
            }
            return;
        }
        if (rawFrame) {
            byte[] stdoutBytes = res.stdout.getBytes(StandardCharsets.UTF_8);
            byte[] stderrBytes = res.stderr.getBytes(StandardCharsets.UTF_8);
            String hdr = "HTTP/1.1 200 OK\r\n"
                    + "Content-Type: application/octet-stream\r\n"
                    + "X-DSH-Backend: " + backend + "\r\n"
                    + "X-DSH-Exit-Code: " + res.exitCode + "\r\n"
                    + "X-DSH-Stdout-Len: " + stdoutBytes.length + "\r\n"
                    + "Content-Length: " + (stdoutBytes.length + stderrBytes.length) + "\r\n"
                    + "Connection: close\r\n\r\n";
            out.write(hdr.getBytes(StandardCharsets.US_ASCII));
            if (stdoutBytes.length > 0) out.write(stdoutBytes);
            if (stderrBytes.length > 0) out.write(stderrBytes);
            out.flush();
            return;
        }
        JSONObject ok = new JSONObject()
                .put("ok", res.exitCode == 0)
                .put("backend", backend)
                .put("exitCode", res.exitCode)
                .put("stdout", res.stdout)
                .put("stderr", res.stderr);
        writeJson(out, 200, ok);
    }

    private static void writeRawSysError(OutputStream out, int code, String msg) throws IOException {
        byte[] payload = msg.getBytes(StandardCharsets.UTF_8);
        String reason = code == 400 ? "Bad Request" : "Forbidden";
        String hdr = "HTTP/1.1 " + code + " " + reason + "\r\n"
                + "Content-Type: text/plain; charset=utf-8\r\n"
                + "X-DSH-Exit-Code: 1\r\n"
                + "X-DSH-Stdout-Len: 0\r\n"
                + "Content-Length: " + payload.length + "\r\n"
                + "Connection: close\r\n\r\n";
        out.write(hdr.getBytes(StandardCharsets.US_ASCII));
        out.write(payload);
        out.flush();
    }

    private void postNotification(String title, String message) {
        NotificationManager nm = app.getSystemService(NotificationManager.class);
        if (nm == null) return;
        Intent open = new Intent(app, MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_NEW_TASK);
        PendingIntent pi = PendingIntent.getActivity(app, 2, open,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        Notification.Builder nb = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(app, App.CHANNEL_AGENT)
                : new Notification.Builder(app);
        nb.setSmallIcon(R.drawable.ic_stat)
                .setContentTitle(title)
                .setContentText(message)
                .setStyle(new Notification.BigTextStyle().bigText(message))
                .setAutoCancel(true)
                .setContentIntent(pi);
        nm.notify(NOTIF_SEQ.incrementAndGet(), nb.build());
    }

    private String getClipboard() {
        AtomicReference<String> ref = new AtomicReference<>("");
        CountDownLatch latch = new CountDownLatch(1);
        mainHandler.post(() -> {
            try {
                ClipboardManager cm = app.getSystemService(ClipboardManager.class);
                if (cm != null && cm.hasPrimaryClip()) {
                    ClipData clip = cm.getPrimaryClip();
                    if (clip != null && clip.getItemCount() > 0) {
                        CharSequence seq = clip.getItemAt(0).coerceToText(app);
                        if (seq != null) ref.set(seq.toString());
                    }
                }
            } finally {
                latch.countDown();
            }
        });
        try {
            latch.await(2, TimeUnit.SECONDS);
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
        return ref.get();
    }

    private void setClipboard(String text) {
        CountDownLatch latch = new CountDownLatch(1);
        mainHandler.post(() -> {
            try {
                ClipboardManager cm = app.getSystemService(ClipboardManager.class);
                if (cm != null) {
                    cm.setPrimaryClip(ClipData.newPlainText("DSH Android", text));
                }
            } finally {
                latch.countDown();
            }
        });
        try {
            latch.await(2, TimeUnit.SECONDS);
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
    }

    private void openTarget(String target) {
        Intent intent;
        if (target.startsWith("http://") || target.startsWith("https://")
                || target.startsWith("mailto:") || target.startsWith("market:")
                || target.startsWith("package:") || target.startsWith("tel:")) {
            intent = new Intent(Intent.ACTION_VIEW, Uri.parse(target));
        } else {
            File f = new File(target);
            if (f.isDirectory()) {
                Uri docUri = Uri.parse("content://com.android.externalstorage.documents/document/primary%3A");
                if (target.startsWith(Environment.getExternalStorageDirectory().getAbsolutePath())) {
                    String rel = target.substring(Environment.getExternalStorageDirectory().getAbsolutePath().length());
                    while (rel.startsWith("/")) rel = rel.substring(1);
                    docUri = Uri.parse("content://com.android.externalstorage.documents/document/"
                            + Uri.encode("primary:" + rel));
                }
                intent = new Intent(Intent.ACTION_VIEW);
                intent.setDataAndType(docUri, "vnd.android.document/directory");
            } else {
                Uri contentUri = DshFileProvider.uriForFile(f);
                String mime = new DshFileProvider().getType(contentUri);
                intent = new Intent(Intent.ACTION_VIEW);
                intent.setDataAndType(contentUri, mime);
                intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            }
        }
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        app.startActivity(intent);
    }

    private void speak(String text) {
        mainHandler.post(() -> {
            if (tts == null) {
                tts = new TextToSpeech(app, status -> {
                    if (status == TextToSpeech.SUCCESS) {
                        ttsReady = true;
                        tts.speak(text, TextToSpeech.QUEUE_FLUSH, null, "dsh-tts");
                    }
                });
            } else if (ttsReady) {
                tts.speak(text, TextToSpeech.QUEUE_FLUSH, null, "dsh-tts");
            }
        });
    }

    private static String readLine(InputStream in) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream(128);
        int prev = -1;
        while (true) {
            int b = in.read();
            if (b < 0) return baos.size() == 0 ? null : new String(baos.toByteArray(), StandardCharsets.UTF_8);
            if (b == '\n') {
                byte[] arr = baos.toByteArray();
                int len = (prev == '\r' && arr.length > 0) ? arr.length - 1 : arr.length;
                return new String(arr, 0, len, StandardCharsets.UTF_8);
            }
            baos.write(b);
            prev = b;
        }
    }

    private static JSONObject errorJson(String msg) {
        try {
            return new JSONObject().put("ok", false).put("error", msg);
        } catch (Exception e) {
            return new JSONObject();
        }
    }

    private static void writeJson(OutputStream out, int code, JSONObject obj) throws IOException {
        byte[] payload = obj.toString().getBytes(StandardCharsets.UTF_8);
        String reason = code == 200 ? "OK" : (code == 400 ? "Bad Request"
                : code == 401 ? "Unauthorized" : code == 403 ? "Forbidden" : "Not Found");
        String hdr = "HTTP/1.1 " + code + " " + reason + "\r\n"
                + "Content-Type: application/json; charset=utf-8\r\n"
                + "Content-Length: " + payload.length + "\r\n"
                + "Connection: close\r\n\r\n";
        out.write(hdr.getBytes(StandardCharsets.US_ASCII));
        out.write(payload);
        out.flush();
    }
}
