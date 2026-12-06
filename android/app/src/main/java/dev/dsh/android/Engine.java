package dev.dsh.android;

import android.Manifest;
import android.content.Context;
import android.content.pm.PackageManager;
import android.content.res.AssetManager;
import android.os.Build;
import android.os.Environment;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructStat;

import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.lang.reflect.Field;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.GZIPInputStream;

/**
 * Owns extraction, native Bionic setup, and process lifecycle of the on-device
 * {@code @deepseek-ai/dsh@0.2.3-alpha.3} engine running on {@code libnode.so}.
 */
public final class Engine {
    public enum State {
        STOPPED,
        PREPARING,
        STARTING,
        RUNNING,
        FAILED
    }

    public interface Listener {
        void onState(State state, String message, int progressPercent);
    }

    private static final String ENGINE_ENTRY = "node_modules/@deepseek-ai/dsh/lib/bin.js";
    private static final Pattern LOCAL_URL_PATTERN =
            Pattern.compile("http://127\\.0\\.0\\.1:(\\d+)([^\\s\"'<>]*)");

    private static volatile Engine instance;

    private final App app;
    private final CopyOnWriteArrayList<Listener> listeners = new CopyOnWriteArrayList<>();
    private final ExecutorService executor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "dsh-engine-ctrl");
        t.setDaemon(true);
        return t;
    });

    private final Object lock = new Object();
    private volatile State state = State.STOPPED;
    private volatile String statusMessage = "Idle";
    private volatile int progressPercent = 0;
    private volatile int port = 0;
    private volatile String entryUrl;
    private volatile String error;
    private volatile Process process;
    private volatile int childPid = -1;
    private volatile boolean stopping = false;
    private volatile int generation = 0;
    private volatile DshControlServer controlServer;

    private Engine(App app) {
        this.app = app;
    }

    public static Engine get(Context context) {
        Engine current = instance;
        if (current != null) return current;
        synchronized (Engine.class) {
            if (instance == null) {
                Context appCtx = context.getApplicationContext();
                App resolved = appCtx instanceof App ? (App) appCtx : App.get();
                if (resolved == null) {
                    throw new IllegalStateException("App instance not initialized");
                }
                instance = new Engine(resolved);
            }
            return instance;
        }
    }

    public void addListener(Listener listener) {
        if (listener == null) return;
        listeners.addIfAbsent(listener);
        listener.onState(state, statusMessage, progressPercent);
    }

    public void removeListener(Listener listener) {
        listeners.remove(listener);
    }

    public State state() {
        return state;
    }

    public String statusMessage() {
        return statusMessage;
    }

    public int progressPercent() {
        return progressPercent;
    }

    public int port() {
        return port;
    }

    public String entryUrl() {
        return entryUrl;
    }

    public String error() {
        return error;
    }

    public File engineDir() {
        return new File(app.getFilesDir(), "dsh-engine");
    }

    public File homeDir() {
        return new File(app.getFilesDir(), "dsh-home");
    }

    public File workspaceDir() {
        if (hasAllFilesAccess()) {
            File ext = new File(Environment.getExternalStorageDirectory(), "Documents/dsh");
            if (ext.isDirectory() || ext.mkdirs()) {
                return ext;
            }
        }
        File fallback = new File(homeDir(), "workspace");
        if (!fallback.isDirectory()) fallback.mkdirs();
        return fallback;
    }

    public boolean hasAllFilesAccess() {
        if (Build.VERSION.SDK_INT >= 30) {
            return Environment.isExternalStorageManager();
        }
        return app.checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE)
                == PackageManager.PERMISSION_GRANTED;
    }

    public void start() {
        executor.execute(() -> startInternal(false));
    }

    public void stop() {
        executor.execute(this::stopInternal);
    }

    public void restart() {
        executor.execute(() -> {
            stopInternal();
            startInternal(false);
        });
    }

    public void enterSafeMode() {
        executor.execute(() -> {
            stopInternal();
            try {
                File profileDir = new File(homeDir(), "profiles/web");
                File patchFile = new File(profileDir, "cordis.patch.yml");
                if (patchFile.isFile()) {
                    String ts = new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(new Date());
                    File backup = new File(profileDir, "cordis.patch.yml.bak-" + ts);
                    if (!patchFile.renameTo(backup)) {
                        patchFile.delete();
                    }
                    LogStore.append("SafeMode", "Backed up cordis.patch.yml to " + backup.getName());
                }
                File pkg = new File(profileDir, "package.json");
                if (pkg.isFile()) pkg.delete();
                ProviderPresets.ensureProfile(app, homeDir());
            } catch (Exception e) {
                LogStore.append("SafeMode", "Failed resetting profile: " + e.getMessage());
            }
            startInternal(false);
        });
    }

    public void reinstallEngine() {
        executor.execute(() -> {
            stopInternal();
            updateState(State.PREPARING, "Clearing unpacked engine…", 2, 0, null, null);
            try {
                deleteRecursively(engineDir());
                deleteRecursively(new File(app.getCodeCacheDir(), "node-compile-cache"));
            } catch (Exception e) {
                LogStore.append("Engine", "Cleanup warning: " + e.getMessage());
            }
            startInternal(true);
        });
    }

    private void startInternal(boolean forceExtract) {
        synchronized (lock) {
            if (state == State.RUNNING || state == State.STARTING || state == State.PREPARING) {
                if (process != null && isAlive(process)) {
                    return;
                }
            }
            stopping = false;
            generation++;
        }
        int myGen = generation;

        EngineService.start(app);

        try {
            updateState(State.PREPARING, "Checking native Bionic engine…", 4, 0, null, null);
            ensureExtracted(forceExtract);
            if (myGen != generation || stopping) return;

            updateState(State.PREPARING, "Configuring ARM64 tools & certificates…", 86, 0, null, null);
            File home = homeDir();
            if (!home.isDirectory() && !home.mkdirs()) {
                throw new IOException("Cannot create DSH home: " + home);
            }
            File binDir = new File(app.getFilesDir(), "bin");
            String nativeLibDir = app.getApplicationInfo().nativeLibraryDir;
            int symRc = NativeBridge.nativeEnsureSymlinks(nativeLibDir, binDir.getAbsolutePath());
            if (symRc != 0) {
                throw new IOException("nativeEnsureSymlinks failed rc=" + symRc);
            }
            ensureShellWrappers(binDir, nativeLibDir, home);

            File tlsDir = new File(app.getFilesDir(), "tls");
            if (!tlsDir.isDirectory()) tlsDir.mkdirs();
            File caPem = new File(tlsDir, "ca-bundle.pem");
            String caStatus = NativeBridge.nativeBuildCaBundle(caPem.getAbsolutePath());
            LogStore.append("Native", "CA bundle: " + caStatus);

            File gitTemplates = new File(home, "git-templates");
            if (!gitTemplates.isDirectory()) {
                copyAssetDir("git-templates", gitTemplates);
            }
            ProviderPresets.ensureProfile(app, home);
            ensureAndroidInstructions(home, binDir, nativeLibDir);

            DshControlServer ctl = ensureControlServer();
            AdbBridge.startDiscovery(app);
            new Thread(() -> {
                try {
                    ShizukuBridge.requestPermissionIfNeeded();
                    if (!ShizukuBridge.isAlive() || !ShizukuBridge.hasPermission()) {
                        AdbBridge.autoConnectIfNeeded(app);
                    }
                } catch (Throwable ignored) {
                }
            }, "dsh-auto-priv").start();

            File compileCacheDir = new File(app.getCodeCacheDir(), "node-compile-cache");
            if (!compileCacheDir.isDirectory()) compileCacheDir.mkdirs();
            File tmpDir = new File(app.getCacheDir(), "tmp");
            if (!tmpDir.isDirectory()) tmpDir.mkdirs();
            File workDir = workspaceDir();

            int heapMb = NativeBridge.nativeRecommendedHeapMb();
            int uvThreads = NativeBridge.nativeRecommendedThreadPoolSize();
            String hwSummary = NativeBridge.nativeHardwareSummary();
            LogStore.append("Native", "Hardware: " + hwSummary);

            updateState(State.STARTING, "Booting Node.js 26 + DSH 0.2.3-alpha.3…", 92, 0, null, null);

            File nodeExe = new File(nativeLibDir, "libnode.so");
            File binJs = new File(engineDir(), ENGINE_ENTRY);
            if (!nodeExe.isFile()) throw new IOException("Missing " + nodeExe);
            if (!binJs.isFile()) throw new IOException("Missing " + binJs);

            ProcessBuilder pb = new ProcessBuilder(
                    nodeExe.getAbsolutePath(),
                    "--max-old-space-size=" + heapMb,
                    "--no-warnings",
                    binJs.getAbsolutePath(),
                    "web",
                    "--no-open",
                    "--host", "127.0.0.1",
                    "--port", "0"
            );
            pb.directory(workDir);

            Map<String, String> env = pb.environment();
            env.put("HOME", home.getAbsolutePath());
            env.put("DSH_HOME", home.getAbsolutePath());
            env.put("XDG_CONFIG_HOME", new File(home, ".config").getAbsolutePath());
            env.put("XDG_DATA_HOME", new File(home, ".local/share").getAbsolutePath());
            env.put("XDG_CACHE_HOME", app.getCacheDir().getAbsolutePath());
            env.put("DSH_NATIVE_LIB_DIR", nativeLibDir);
            env.put("DSH_RG_PATH", new File(nativeLibDir, "librg.so").getAbsolutePath());
            env.put("DSH_BASH_BIN", new File(binDir, "bash").getAbsolutePath());
            env.put("DSH_SH_BIN", "/system/bin/sh");
            env.put("DSH_DEFAULT_WORKSPACE", workDir.getAbsolutePath());
            env.put("DSH_DOCUMENTS_DIR", workDir.getAbsolutePath());
            env.put("LD_LIBRARY_PATH", nativeLibDir);

            String sysPath = env.get("PATH");
            env.put("PATH", binDir.getAbsolutePath() + ":" + nativeLibDir
                    + (sysPath != null && !sysPath.isEmpty() ? ":" + sysPath : ":/system/bin"));
            env.put("GIT_EXEC_PATH", new File(binDir, "git-core").getAbsolutePath());
            env.put("GIT_TEMPLATE_DIR", gitTemplates.getAbsolutePath());
            env.put("GIT_CONFIG_NOSYSTEM", "1");
            env.put("SHELL", new File(binDir, "bash").getAbsolutePath());
            env.put("TMPDIR", tmpDir.getAbsolutePath());
            env.put("TMP", tmpDir.getAbsolutePath());
            env.put("TEMP", tmpDir.getAbsolutePath());
            env.put("NODE_COMPILE_CACHE", compileCacheDir.getAbsolutePath());
            env.put("UV_THREADPOOL_SIZE", String.valueOf(uvThreads));
            env.put("TERM", "xterm-256color");
            env.put("COLORTERM", "truecolor");
            env.put("LANG", "en_US.UTF-8");
            File shareOpenScad = new File(engineDir(), "share/openscad/libraries");
            if (shareOpenScad.isDirectory()) {
                env.put("OPENSCADPATH", shareOpenScad.getAbsolutePath());
            }
            File rizinShare = new File(engineDir(), "share/rizin");
            if (rizinShare.isDirectory()) {
                File rzCfgDir = new File(home, ".config/rizin");
                if (rzCfgDir.isDirectory() || rzCfgDir.mkdirs()) {
                    try {
                        writeText(new File(rzCfgDir, "rizinrc"),
                                "e dir.prefix=" + engineDir().getAbsolutePath() + "\n"
                                        + "e dir.tmp=" + tmpDir.getAbsolutePath() + "\n"
                                        + "e scr.color=0\n"
                                        + "e scr.interactive=false\n");
                    } catch (IOException ignored) {
                    }
                }
                env.put("RZ_PREFIX", engineDir().getAbsolutePath());
            }
            File sandboxesRoot = new File(home, "sandboxes");
            for (String sub : new String[]{"github", "cad3d", "video", "re"}) {
                File sdir = new File(sandboxesRoot, sub);
                if (!sdir.isDirectory()) sdir.mkdirs();
            }
            env.put("DSH_SANDBOX_ROOT", sandboxesRoot.getAbsolutePath());
            env.put("GH_CONFIG_DIR", new File(sandboxesRoot, "github/gh-config").getAbsolutePath());
            env.put("GIT_SSH_COMMAND", new File(binDir, "ssh").getAbsolutePath()
                    + " -o StrictHostKeyChecking=accept-new -o UserKnownHostsFile="
                    + new File(home, ".ssh/known_hosts").getAbsolutePath());
            if (caPem.isFile() && caPem.length() > 0) {
                env.put("NODE_EXTRA_CA_CERTS", caPem.getAbsolutePath());
                env.put("SSL_CERT_FILE", caPem.getAbsolutePath());
                env.put("CURL_CA_BUNDLE", caPem.getAbsolutePath());
                env.put("GIT_SSL_CAINFO", caPem.getAbsolutePath());
            }
            env.put("npm_config_package_import_method", "copy");
            env.put("npm_config_store_dir", new File(home, ".pnpm-store").getAbsolutePath());
            boolean unrestricted = Prefs.unrestricted(app);
            env.put("DSH_PERMISSION_MODE", unrestricted ? "danger-full-access" : "workspace-write");
            env.put("DSH_ANDROID_UNRESTRICTED", unrestricted ? "1" : "0");
            env.put("ANDROID_ADB_SERVER_PORT", "5037");
            env.put("DSH_CTL_BIN", new File(binDir, "dsh-ctl").getAbsolutePath());
            if (ctl != null && ctl.baseUrl() != null) {
                env.put("DSH_ANDROID_CTL_URL", ctl.baseUrl());
                env.put("DSH_ANDROID_CTL_TOKEN", ctl.token());
            }
            if (!Prefs.telemetry(app)) {
                env.put("DSH_TELEMETRY_DISABLED", "1");
                env.put("DO_NOT_TRACK", "1");
            } else {
                env.remove("DSH_TELEMETRY_DISABLED");
                env.remove("DO_NOT_TRACK");
            }

            Process launched = pb.start();
            synchronized (lock) {
                if (myGen != generation || stopping) {
                    launched.destroyForcibly();
                    return;
                }
                this.process = launched;
                this.childPid = extractPid(launched);
            }
            LogStore.append("Engine", "Spawned libnode.so pid=" + childPid + " heap=" + heapMb + "M");

            final StringBuilder lastStderr = new StringBuilder();
            startStreamReader(launched.getInputStream(), "stdout", myGen, lastStderr);
            startStreamReader(launched.getErrorStream(), "stderr", myGen, lastStderr);

            Thread watcher = new Thread(() -> {
                try {
                    int code = launched.waitFor();
                    synchronized (lock) {
                        if (myGen != generation) return;
                        this.process = null;
                        this.childPid = -1;
                        if (stopping) {
                            updateState(State.STOPPED, "Stopped", 0, 0, null, null);
                            return;
                        }
                    }
                    String detail = lastStderr.toString().trim();
                    if (detail.isEmpty()) detail = "Engine exited with status " + code;
                    LogStore.append("Engine", "Exited unexpectedly rc=" + code + " (" + detail + ")");
                    updateState(State.FAILED, "Engine stopped (" + code + ")", 0, 0, null, detail);
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
            }, "dsh-proc-watch-" + myGen);
            watcher.setDaemon(true);
            watcher.start();
        } catch (Exception e) {
            LogStore.append("Engine", "Startup failure: " + e);
            updateState(State.FAILED, "Startup failed", 0, 0, null,
                    e.getMessage() != null ? e.getMessage() : e.toString());
        }
    }

    private void startStreamReader(InputStream in, String tag, int myGen, StringBuilder lastStderr) {
        Thread t = new Thread(() -> {
            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(in, StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    if ("stderr".equals(tag)) {
                        String trimmed = line.trim();
                        if (!trimmed.isEmpty()) {
                            synchronized (lastStderr) {
                                lastStderr.setLength(0);
                                lastStderr.append(trimmed.length() > 200
                                        ? trimmed.substring(0, 200)
                                        : trimmed);
                            }
                        }
                    }
                    LogStore.appendEngine(tag, redactTokens(line));
                    if (myGen != generation || stopping) continue;

                    Matcher m = LOCAL_URL_PATTERN.matcher(line);
                    if (m.find()) {
                        int foundPort = Integer.parseInt(m.group(1));
                        String suffix = m.group(2) != null ? m.group(2) : "";
                        String foundUrl = "http://127.0.0.1:" + foundPort + suffix;
                        boolean hasToken = foundUrl.contains("token=");
                        if (hasToken || this.entryUrl == null) {
                            waitForPortReady(foundPort);
                            if (myGen == generation && !stopping) {
                                updateState(State.RUNNING,
                                        "Ready on port " + foundPort,
                                        100, foundPort, foundUrl, null);
                            }
                        }
                    }
                }
            } catch (IOException ignored) {
            }
        }, "dsh-" + tag + "-" + myGen);
        t.setDaemon(true);
        t.start();
    }

    private static void waitForPortReady(int targetPort) {
        for (int i = 0; i < 20; i++) {
            try (Socket s = new Socket()) {
                s.connect(new InetSocketAddress("127.0.0.1", targetPort), 150);
                return;
            } catch (IOException ignored) {
                try {
                    Thread.sleep(40);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        }
    }

    private void stopInternal() {
        Process proc;
        int pid;
        synchronized (lock) {
            stopping = true;
            generation++;
            proc = this.process;
            pid = this.childPid;
            this.process = null;
            this.childPid = -1;
        }
        if (proc != null) {
            if (pid > 1) {
                NativeBridge.nativeKillProcessGroup(pid, 15);
            }
            proc.destroy();
            try {
                if (!proc.waitFor(2000, TimeUnit.MILLISECONDS)) {
                    if (pid > 1) {
                        NativeBridge.nativeKillProcessGroup(pid, 9);
                    }
                    proc.destroyForcibly();
                    proc.waitFor(1000, TimeUnit.MILLISECONDS);
                }
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
        }
        updateState(State.STOPPED, "Stopped", 0, 0, null, null);
        EngineService.stop(app);
    }

    private void updateState(State newState, String message, int pct,
                             int newPort, String newUrl, String err) {
        this.state = newState;
        this.statusMessage = message;
        this.progressPercent = pct;
        if (newPort > 0 || newState == State.STOPPED || newState == State.FAILED) {
            this.port = newPort;
            this.entryUrl = newUrl;
        }
        this.error = err;
        for (Listener l : listeners) {
            l.onState(newState, message, pct);
        }
    }

    private void ensureExtracted(boolean forceExtract) throws Exception {
        String manifestJson = readAssetText("dsh-engine.manifest.json");
        JSONObject manifest = new JSONObject(manifestJson);
        String expectedSha = manifest.getString("sha256");
        long totalEntries = Math.max(1L, manifest.optLong("entries", 38000L));

        File dest = engineDir();
        File stamp = new File(dest, ".installed-manifest.json");
        File bin = new File(dest, ENGINE_ENTRY);
        if (!forceExtract && stamp.isFile() && bin.isFile()) {
            String installedText = readFileText(stamp);
            if (installedText != null && installedText.contains(expectedSha)) {
                updateState(State.PREPARING, "Engine verified", 82, 0, null, null);
                return;
            }
        }

        File staging = new File(app.getFilesDir(), "dsh-engine.staging");
        if (staging.exists()) {
            deleteRecursively(staging);
        }
        if (!staging.mkdirs()) {
            throw new IOException("Cannot create engine staging directory: " + staging);
        }

        LogStore.append("Engine", "Extracting bundled DSH engine (" + manifest.optString("version") + ")…");
        extractTarGzFromAsset("dsh-engine.tar.gz", staging, totalEntries);

        writeText(new File(staging, ".installed-manifest.json"), manifestJson);

        File backup = new File(app.getFilesDir(), "dsh-engine.old");
        if (backup.exists()) deleteRecursively(backup);
        if (dest.exists() && !dest.renameTo(backup)) {
            deleteRecursively(dest);
        }
        if (!staging.renameTo(dest)) {
            throw new IOException("Failed promoting staged engine directory");
        }
        if (backup.exists()) {
            deleteRecursively(backup);
        }
    }

    private void extractTarGzFromAsset(String assetName, File destRoot, long totalEntries) throws Exception {
        File canonicalRoot = destRoot.getCanonicalFile();
        String rootAbs = canonicalRoot.getPath();
        String rootPrefix = rootAbs.endsWith(File.separator) ? rootAbs : (rootAbs + File.separator);
        try (InputStream assetIn = app.getAssets().open(assetName)) {
            extractTarGzStream(assetIn, canonicalRoot, rootPrefix, totalEntries, pct ->
                    updateState(State.PREPARING,
                            "Unpacking DeepSeek Harness (" + pct + "%)…",
                            pct, 0, null, null));
        }
    }

    interface ProgressCallback {
        void onPercent(int pct);
    }

    static long extractTarGzStream(InputStream rawIn, File canonicalRoot, String rootPrefix,
                                   long totalEntries, ProgressCallback progress) throws Exception {
        byte[] header = new byte[512];
        byte[] copyBuf = new byte[32768];
        String nextLongName = null;
        String nextLongLink = null;
        Map<String, String> globalPax = new HashMap<>();
        Map<String, String> nextPax = null;
        long count = 0;
        int lastReportedPct = 4;

        try (BufferedInputStream bufIn = new BufferedInputStream(rawIn, 65536);
             GZIPInputStream gzIn = new GZIPInputStream(bufIn, 65536)) {

            while (readFully(gzIn, header, 512)) {
                if (isAllZero(header)) {
                    break;
                }
                int type = header[156] & 0xFF;
                long size = parseTarNumber(header, 124, 12);
                int mode = (int) parseTarNumber(header, 100, 8);

                if (type == 'L' || type == 'K') {
                    byte[] longData = readBytesExact(gzIn, size);
                    skipPadding(gzIn, size);
                    int len = longData.length;
                    while (len > 0 && longData[len - 1] == 0) len--;
                    String str = new String(longData, 0, len, StandardCharsets.UTF_8);
                    if (type == 'L') nextLongName = str;
                    else nextLongLink = str;
                    continue;
                }

                if (type == 'x' || type == 'g') {
                    byte[] paxBytes = readBytesExact(gzIn, size);
                    skipPadding(gzIn, size);
                    Map<String, String> parsed = parsePaxRecords(paxBytes);
                    if (type == 'g') globalPax.putAll(parsed);
                    else nextPax = parsed;
                    continue;
                }

                String name = nextLongName;
                if (name == null && nextPax != null) name = nextPax.get("path");
                if (name == null) {
                    String prefix = readTarString(header, 345, 155);
                    String rawName = readTarString(header, 0, 100);
                    name = prefix.isEmpty() ? rawName : (prefix + "/" + rawName);
                }

                String linkName = nextLongLink;
                if (linkName == null && nextPax != null) linkName = nextPax.get("linkpath");
                if (linkName == null) {
                    linkName = readTarString(header, 157, 100);
                }

                if (nextPax != null && nextPax.containsKey("size")) {
                    try {
                        size = Long.parseLong(nextPax.get("size"));
                    } catch (NumberFormatException ignored) {
                    }
                } else if (globalPax.containsKey("size")) {
                    try {
                        size = Long.parseLong(globalPax.get("size"));
                    } catch (NumberFormatException ignored) {
                    }
                }

                nextLongName = null;
                nextLongLink = null;
                nextPax = null;

                while (name.startsWith("./")) name = name.substring(2);
                while (name.startsWith("/")) name = name.substring(1);
                if (name.isEmpty() || ".".equals(name)) {
                    skipFully(gzIn, size);
                    skipPadding(gzIn, size);
                    continue;
                }

                File targetFile = safeLexicalResolve(canonicalRoot, rootPrefix, name);
                if (type == '5') {
                    if (!targetFile.isDirectory() && !targetFile.mkdirs()) {
                        throw new IOException("mkdir failed: " + targetFile);
                    }
                    skipFully(gzIn, size);
                    skipPadding(gzIn, size);
                } else if (type == '2') {
                    ensureParent(targetFile);
                    removeIfExists(targetFile);
                    Os.symlink(linkName, targetFile.getAbsolutePath());
                    skipFully(gzIn, size);
                    skipPadding(gzIn, size);
                } else if (type == '1') {
                    ensureParent(targetFile);
                    removeIfExists(targetFile);
                    String cleanTarget = linkName;
                    while (cleanTarget.startsWith("./")) cleanTarget = cleanTarget.substring(2);
                    while (cleanTarget.startsWith("/")) cleanTarget = cleanTarget.substring(1);
                    File linkedSrc = safeLexicalResolve(canonicalRoot, rootPrefix, cleanTarget);
                    Os.link(linkedSrc.getAbsolutePath(), targetFile.getAbsolutePath());
                    skipFully(gzIn, size);
                    skipPadding(gzIn, size);
                } else if (type == '0' || type == 0) {
                    ensureParent(targetFile);
                    removeIfExists(targetFile);
                    try (FileOutputStream fos = new FileOutputStream(targetFile);
                         BufferedOutputStream bos = new BufferedOutputStream(fos, 32768)) {
                        long rem = size;
                        while (rem > 0) {
                            int chunk = (int) Math.min(copyBuf.length, rem);
                            int n = gzIn.read(copyBuf, 0, chunk);
                            if (n < 0) throw new IOException("Unexpected EOF in tar stream");
                            bos.write(copyBuf, 0, n);
                            rem -= n;
                        }
                    }
                    skipPadding(gzIn, size);
                    if ((mode & 0111) != 0) {
                        Os.chmod(targetFile.getAbsolutePath(), mode & 07777);
                    }
                } else {
                    skipFully(gzIn, size);
                    skipPadding(gzIn, size);
                }

                count++;
                if ((count & 511) == 0 && progress != null) {
                    int pct = (int) Math.min(82, 5 + (count * 77) / totalEntries);
                    if (pct > lastReportedPct) {
                        lastReportedPct = pct;
                        progress.onPercent(pct);
                    }
                }
            }
        }
        return count;
    }

    private static File safeLexicalResolve(File root, String rootPrefix, String relPath) throws IOException {
        String[] parts = relPath.split("/");
        java.util.ArrayList<String> clean = new java.util.ArrayList<>(parts.length);
        for (String p : parts) {
            if (p.isEmpty() || ".".equals(p)) continue;
            if ("..".equals(p)) {
                if (clean.isEmpty()) throw new IOException("Tar path escapes root: " + relPath);
                clean.remove(clean.size() - 1);
            } else {
                clean.add(p);
            }
        }
        File cur = root;
        for (String seg : clean) {
            cur = new File(cur, seg);
        }
        String joined = cur.getPath();
        if (!joined.equals(root.getPath()) && !joined.startsWith(rootPrefix)) {
            throw new IOException("Tar path escape blocked: " + relPath);
        }
        return cur;
    }

    private static void ensureParent(File file) throws IOException {
        File parent = file.getParentFile();
        if (parent != null && !parent.isDirectory() && !parent.mkdirs()) {
            throw new IOException("mkdirs failed: " + parent);
        }
    }

    private static void removeIfExists(File f) {
        try {
            Os.lstat(f.getAbsolutePath());
            f.delete();
        } catch (Exception ignored) {
        }
    }

    private static boolean readFully(InputStream in, byte[] buf, int len) throws IOException {
        int off = 0;
        while (off < len) {
            int n = in.read(buf, off, len - off);
            if (n < 0) return false;
            off += n;
        }
        return true;
    }

    private static byte[] readBytesExact(InputStream in, long len) throws IOException {
        if (len > 4 * 1024 * 1024) throw new IOException("Oversized tar metadata block: " + len);
        byte[] out = new byte[(int) len];
        if (!readFully(in, out, (int) len)) throw new IOException("Unexpected EOF reading tar metadata");
        return out;
    }

    private static void skipFully(InputStream in, long bytes) throws IOException {
        long rem = bytes;
        byte[] scratch = new byte[4096];
        while (rem > 0) {
            int n = in.read(scratch, 0, (int) Math.min(scratch.length, rem));
            if (n < 0) throw new IOException("Unexpected EOF skipping tar payload");
            rem -= n;
        }
    }

    private static void skipPadding(InputStream in, long size) throws IOException {
        long rem = size & 511L;
        if (rem != 0) skipFully(in, 512L - rem);
    }

    private static boolean isAllZero(byte[] block) {
        for (byte b : block) {
            if (b != 0) return false;
        }
        return true;
    }

    private static long parseTarNumber(byte[] buf, int off, int len) {
        if ((buf[off] & 0x80) != 0) {
            long val = 0;
            for (int i = 1; i < len; i++) {
                val = (val << 8) | (buf[off + i] & 0xFFL);
            }
            return val;
        }
        long val = 0;
        for (int i = off; i < off + len; i++) {
            byte b = buf[i];
            if (b == 0 || b == ' ') {
                if (val == 0) continue;
                break;
            }
            if (b >= '0' && b <= '7') {
                val = (val << 3) + (b - '0');
            }
        }
        return val;
    }

    private static String readTarString(byte[] buf, int off, int len) {
        int end = off;
        int limit = off + len;
        while (end < limit && buf[end] != 0) end++;
        return new String(buf, off, end - off, StandardCharsets.UTF_8);
    }

    private static Map<String, String> parsePaxRecords(byte[] data) {
        Map<String, String> map = new HashMap<>();
        int i = 0;
        while (i < data.length) {
            int sp = i;
            while (sp < data.length && data[sp] != ' ') sp++;
            if (sp >= data.length) break;
            int recLen;
            try {
                recLen = Integer.parseInt(new String(data, i, sp - i, StandardCharsets.US_ASCII));
            } catch (NumberFormatException e) {
                break;
            }
            if (recLen <= 0 || i + recLen > data.length) break;
            int eq = sp + 1;
            int end = i + recLen;
            while (eq < end && data[eq] != '=') eq++;
            if (eq < end) {
                int valEnd = end;
                if (valEnd > eq + 1 && data[valEnd - 1] == '\n') valEnd--;
                String k = new String(data, sp + 1, eq - (sp + 1), StandardCharsets.UTF_8);
                String v = new String(data, eq + 1, valEnd - (eq + 1), StandardCharsets.UTF_8);
                map.put(k, v);
            }
            i += recLen;
        }
        return map;
    }

    private static void deleteRecursively(File target) {
        if (target == null) return;
        try {
            StructStat st = Os.lstat(target.getAbsolutePath());
            if (!OsConstants.S_ISLNK(st.st_mode) && OsConstants.S_ISDIR(st.st_mode)) {
                File[] children = target.listFiles();
                if (children != null) {
                    for (File child : children) {
                        deleteRecursively(child);
                    }
                }
            }
        } catch (Exception ignored) {
            // Proceed to delete attempt
        }
        target.delete();
    }

    private void copyAssetDir(String assetPath, File outDir) throws IOException {
        AssetManager am = app.getAssets();
        String[] children = am.list(assetPath);
        if (children == null || children.length == 0) {
            ensureParent(outDir);
            try (InputStream in = am.open(assetPath);
                 FileOutputStream out = new FileOutputStream(outDir)) {
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) >= 0) out.write(buf, 0, n);
            }
            return;
        }
        if (!outDir.isDirectory()) outDir.mkdirs();
        for (String name : children) {
            copyAssetDir(assetPath + "/" + name, new File(outDir, name));
        }
    }

    private String readAssetText(String path) throws IOException {
        try (InputStream in = app.getAssets().open(path);
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) >= 0) out.write(buf, 0, n);
            return new String(out.toByteArray(), StandardCharsets.UTF_8);
        }
    }

    private static String readFileText(File f) {
        try (FileInputStream in = new FileInputStream(f);
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) >= 0) out.write(buf, 0, n);
            return new String(out.toByteArray(), StandardCharsets.UTF_8);
        } catch (IOException ignored) {
            return null;
        }
    }

    private static void writeText(File f, String content) throws IOException {
        ensureParent(f);
        try (FileOutputStream out = new FileOutputStream(f)) {
            out.write(content.getBytes(StandardCharsets.UTF_8));
        }
    }

    private static int extractPid(Process proc) {
        try {
            Field f = proc.getClass().getDeclaredField("pid");
            f.setAccessible(true);
            return f.getInt(proc);
        } catch (Throwable ignored) {
            return -1;
        }
    }

    private static boolean isAlive(Process proc) {
        if (Build.VERSION.SDK_INT >= 26) {
            return proc.isAlive();
        }
        try {
            proc.exitValue();
            return false;
        } catch (IllegalThreadStateException stillRunning) {
            return true;
        }
    }

    private static String redactTokens(String line) {
        return line.replaceAll("token=[A-Za-z0-9._\\-]+", "token=[REDACTED]");
    }

    private DshControlServer ensureControlServer() {
        DshControlServer current = this.controlServer;
        if (current != null && current.baseUrl() != null) return current;
        synchronized (lock) {
            if (this.controlServer == null) {
                DshControlServer srv = new DshControlServer(app);
                try {
                    srv.start();
                    this.controlServer = srv;
                } catch (IOException e) {
                    LogStore.append("Control", "Cannot start Android control bridge: " + e.getMessage());
                }
            }
            return this.controlServer;
        }
    }

    private void ensureAndroidInstructions(File home, File binDir, String nativeLibDir) {
        try {
            File agentsMd = new File(home, "AGENTS.md");
            String marker = "<!-- DSH-ANDROID-ENV -->";
            if (agentsMd.isFile()) {
                String existing = readFileText(agentsMd);
                if (existing == null || !existing.startsWith(marker)) {
                    return;
                }
            }
            String doc = marker + "\n"
                    + "# DSH Android Native ARM64 Environment\n\n"
                    + "You are running natively inside Android ARM64 (Bionic ELF64, non-root) inside `"
                    + app.getPackageName() + "`.\n\n"
                    + "## Execution & Storage Freedom\n"
                    + "- Default permission mode is `"
                    + (Prefs.unrestricted(app) ? "danger-full-access" : "workspace-write")
                    + "` (`DSH_PERMISSION_MODE`).\n"
                    + "- Read/write across the active workspace, `/storage/emulated/0` (when all-files access is granted), `$DSH_HOME` (`"
                    + home.getAbsolutePath() + "`), and `$TMPDIR` without container restrictions.\n"
                    + "- On Android, native W^X prevents `execve` from writable app data dirs: run custom binaries via `node`, `qjs`, `bash`, or `sh`, OR place compiled ARM64 ELFs in `/data/local/tmp` via `dsh-ctl sys`.\n\n"
                    + "## Built-in Cordis Suite Plugins & Native ARM64 Bionic Tools (`" + binDir.getAbsolutePath() + "`)\n"
                    + "- **Core**: `node` (v26.14.0), `bash` (5.3), `git` (2.56 + http/https), `rg` (ripgrep), `qjs` (QuickJS)\n"
                    + "- **Native Git & GitHub Plugin (`github_*`)**: `gh` (2.106), `ssh`/`ssh-keygen`/`scp`/`sftp` (OpenSSH 10.6), direct REST/GraphQL/Git/SSH/Actions/Releases\n"
                    + "- **Native 3D CAD Studio Plugin (`cad_*`)**: `openscad` (CGAL/Boost/Eigen + MCAD), `dsh-cad-convert` (Assimp GLB/GLTF/STL/OBJ/PLY/FBX/DAE), interactive 3D HTML viewer\n"
                    + "- **Native Video & Photo Editing Plugin (`video_*`, `photo_edit`)**: `ffmpeg` (9.1), `ffprobe` (H.264/HEVC/AV1/VP9/Opus/ASS/filters/raster photo editing/sandboxes)\n"
                    + "- **Native Reverse Engineering Suite (`re_*`)**: `rizin` (0.9.1: `pdf`/`pdsf`/`agfj`/ESIL), `rz-bin`/`rz-asm`/`rz-diff`/`rz-find`/`rz-ax`/`rz-hash`, `yara` (4.6), isolated `/data/local/tmp/dsh-re-sandbox` execution via `dsh-ctl sys` (optional external `analyzeHeadless` when Ghidra is installed on device)\n"
                    + "- **Workstation**: `curl`, `sqlite3` (FTS5), `jq`, `zip`, `unzip`, `adb` (37.0.0), `xdg-open`, `open`, `dsh-ctl`\n"
                    + "- **BusyBox 1.38 (150+ UNIX tools)**: `awk`, `sed`, `find`, `xargs`, `tar`, `gzip`, `bzip2`, `xz`, `diff`, `patch`, `ps`, `top`, `kill`, `free`, `df`, `du`, `head`, `tail`, `cut`, `sort`, `uniq`, `wc`, `tr`, `tee`, `nc`, `wget`, `httpd`, `vi`, `stat`, `readlink`, `realpath`, `base64`, `sha256sum`, `timeout`, `xxd`, `tree`\n"
                    + "- Shared libraries directory (`LD_LIBRARY_PATH`): `" + nativeLibDir + "`\n\n"
                    + "## Android Control & Zero-Root `uid=2000` Escalation (`dsh-ctl`)\n"
                    + "- `dsh-ctl status` — Inspect hardware, battery, thermal, storage, Shizuku & Wireless ADB status\n"
                    + "- `dsh-ctl notify \"<title>\" \"<body>\"` / `dsh-ctl toast \"<msg>\"` — User alerts\n"
                    + "- `dsh-ctl open <url_or_path>` / `xdg-open <target>` — Open links/files in Android apps\n"
                    + "- `dsh-ctl clipboard get` / `dsh-ctl clipboard set \"<text>\"` — Clipboard IPC\n"
                    + "- `dsh-ctl speak \"<text>\"` — Android TextToSpeech\n"
                    + "- `dsh-ctl sys \"<cmd>\"` or `rish -c \"<cmd>\"` — Execute shell command with `uid=2000(shell)` privilege (auto-routes via Shizuku or NSD-discovered Wireless ADB): run `screencap -p`, `uiautomator dump`, `input tap/swipe/text`, `pm`, `am`, `settings`, `dumpsys`, `logcat`, and access `/data/local/tmp` or `/storage/emulated/0/Android/data` without root.\n";
            writeText(agentsMd, doc);
        } catch (IOException ignored) {
        }
    }

    private void ensureShellWrappers(File binDir, String nativeLibDir, File home) {
        try {
            File nodeExe = new File(nativeLibDir, "libnode.so");
            File dshBin = new File(engineDir(), ENGINE_ENTRY);
            if (nodeExe.isFile() && dshBin.isFile()) {
                File dshWrap = new File(binDir, "dsh");
                writeText(dshWrap, "#!/system/bin/sh\nexec \"" + nodeExe.getAbsolutePath()
                        + "\" \"" + dshBin.getAbsolutePath() + "\" \"$@\"\n");
                try { Os.chmod(dshWrap.getAbsolutePath(), 0755); } catch (Throwable ignored) {}
            }
            File pnpmCjs = new File(engineDir(), "share/pnpm/bin/pnpm.cjs");
            if (nodeExe.isFile() && pnpmCjs.isFile()) {
                File pnpmWrap = new File(binDir, "pnpm");
                writeText(pnpmWrap, "#!/system/bin/sh\nexport npm_config_package_import_method=copy\n"
                        + "export npm_config_store_dir=\"" + new File(home, ".pnpm-store").getAbsolutePath() + "\"\n"
                        + "exec \"" + nodeExe.getAbsolutePath() + "\" \"" + pnpmCjs.getAbsolutePath() + "\" \"$@\"\n");
                try { Os.chmod(pnpmWrap.getAbsolutePath(), 0755); } catch (Throwable ignored) {}
            }
        } catch (IOException ignored) {
        }
    }
}
