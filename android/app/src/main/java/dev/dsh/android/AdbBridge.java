package dev.dsh.android;

import android.content.Context;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * Wrapper around the bundled Bionic ARM64 {@code libadb.so} client (ADB 37.0.0)
 * enabling zero-root {@code uid=2000(shell)} access via on-device Wireless Debugging.
 */
public final class AdbBridge {
    private AdbBridge() {
    }

    private static ShizukuBridge.ExecResult runAdb(Context context, List<String> args, long timeoutMs)
            throws IOException {
        Engine engine = Engine.get(context);
        String libDir = context.getApplicationInfo().nativeLibraryDir;
        File adbExe = new File(libDir, "libadb.so");
        if (!adbExe.isFile()) {
            throw new IOException("libadb.so is missing from nativeLibraryDir");
        }
        File home = engine.homeDir();
        if (!home.isDirectory()) home.mkdirs();
        File tmpDir = new File(context.getCacheDir(), "tmp");
        if (!tmpDir.isDirectory()) tmpDir.mkdirs();

        List<String> cmd = new ArrayList<>(args.size() + 1);
        cmd.add(adbExe.getAbsolutePath());
        cmd.addAll(args);

        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.directory(home);
        Map<String, String> env = pb.environment();
        env.put("HOME", home.getAbsolutePath());
        env.put("TMPDIR", tmpDir.getAbsolutePath());
        env.put("LD_LIBRARY_PATH", libDir);
        env.put("ANDROID_ADB_SERVER_PORT", "5037");

        Process p = pb.start();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        Thread t1 = new Thread(() -> drain(p.getInputStream(), out), "adb-out");
        Thread t2 = new Thread(() -> drain(p.getErrorStream(), err), "adb-err");
        t1.start();
        t2.start();

        boolean done = false;
        try {
            done = p.waitFor(Math.max(2000L, timeoutMs), TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        if (!done) {
            p.destroyForcibly();
            try {
                p.waitFor(1000, TimeUnit.MILLISECONDS);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
        }
        try {
            t1.join(1000);
            t2.join(1000);
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
        int code = done ? p.exitValue() : 124;
        return new ShizukuBridge.ExecResult(
                code,
                new String(out.toByteArray(), StandardCharsets.UTF_8),
                new String(err.toByteArray(), StandardCharsets.UTF_8)
        );
    }

    public static String pair(Context context, String hostPort, String pairingCode) throws IOException {
        ShizukuBridge.ExecResult res = runAdb(
                context, Arrays.asList("pair", hostPort.trim(), pairingCode.trim()), 20000);
        String msg = (res.stdout + "\n" + res.stderr).trim();
        LogStore.append("ADB", "pair " + hostPort + " rc=" + res.exitCode + ": " + msg);
        if (res.exitCode != 0) throw new IOException(msg.isEmpty() ? "Pairing failed" : msg);
        return msg;
    }

    public static String connect(Context context, String hostPort) throws IOException {
        String target = hostPort.trim();
        ShizukuBridge.ExecResult res = runAdb(context, Arrays.asList("connect", target), 10000);
        String msg = (res.stdout + "\n" + res.stderr).trim();
        LogStore.append("ADB", "connect " + target + " rc=" + res.exitCode + ": " + msg);
        if (res.exitCode != 0 || msg.contains("failed to connect") || msg.contains("cannot connect")) {
            throw new IOException(msg.isEmpty() ? "Connect failed" : msg);
        }
        Prefs.setAdbTarget(context, target);
        return msg;
    }

    public static List<String> listOnlineDevices(Context context) {
        List<String> online = new ArrayList<>();
        try {
            ShizukuBridge.ExecResult res = runAdb(context, Arrays.asList("devices"), 5000);
            if (res.exitCode != 0) return online;
            for (String line : res.stdout.split("\\r?\\n")) {
                line = line.trim();
                if (line.isEmpty() || line.startsWith("List of devices") || line.startsWith("*")) {
                    continue;
                }
                String[] parts = line.split("\\s+");
                if (parts.length >= 2 && "device".equals(parts[1])) {
                    online.add(parts[0]);
                }
            }
        } catch (IOException ignored) {
        }
        return online;
    }

    public static ShizukuBridge.ExecResult execShell(Context context, String command, long timeoutMs)
            throws IOException {
        List<String> online = listOnlineDevices(context);
        if (online.isEmpty()) {
            String saved = Prefs.adbTarget(context);
            if (!saved.isEmpty()) {
                try {
                    connect(context, saved);
                    online = listOnlineDevices(context);
                } catch (IOException ignored) {
                }
            }
        }
        if (online.isEmpty()) {
            throw new IOException("No local ADB device online. Pair Wireless Debugging in DSH Settings.");
        }
        return runAdb(context, Arrays.asList("-s", online.get(0), "shell", command), timeoutMs);
    }

    private static void drain(InputStream in, ByteArrayOutputStream out) {
        byte[] buf = new byte[8192];
        try {
            int n;
            while ((n = in.read(buf)) >= 0) {
                out.write(buf, 0, n);
            }
        } catch (IOException ignored) {
        }
    }
}
