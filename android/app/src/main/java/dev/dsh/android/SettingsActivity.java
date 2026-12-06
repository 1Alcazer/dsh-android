package dev.dsh.android;

import android.Manifest;
import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.PowerManager;
import android.provider.Settings;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.CompoundButton;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

/** Native settings for the shell around the engine. DSH's own settings live in the web UI. */
public final class SettingsActivity extends Activity implements Engine.Listener {
    private Engine engine;
    private TextView engineSummary;
    private TextView allFilesSummary;
    private TextView batterySummary;
    private TextView privilegeSummary;
    private TextView workspacePath;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        engine = Engine.get(this);

        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Ui.color(this, R.color.bg));
        LinearLayout page = Ui.column(this);
        page.addView(Ui.toolbarBar(this, "Settings", v -> finish()));

        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        LinearLayout content = Ui.column(this);
        content.setPadding(Ui.dp(this, 18), Ui.dp(this, 4), Ui.dp(this, 18), Ui.dp(this, 28));
        scroll.addView(content);

        content.addView(sectionLabel("Engine"));
        LinearLayout engineCard = card();
        engineSummary = addValueRow(engineCard, "Status", "");
        addRow(engineCard, "Restart engine", "Stop and start the Node process",
                () -> {
                    engine.restart();
                    toast("Restarting…");
                });
        addRow(engineCard, "Safe mode", "Back up the provider patch and reset bundles",
                () -> Ui.confirm(this, "Start in safe mode?",
                        "Safe mode backs up cordis.patch.yml and boots with the official bundle "
                                + "defaults. Sessions and installed packages are kept.",
                        "Start safe mode", "Cancel", () -> {
                            engine.enterSafeMode();
                            returnToMain();
                        }));
        addRow(engineCard, "Stop engine", "Leave the process stopped until next launch",
                () -> Ui.confirm(this, "Stop the engine?", "The interface disconnects until it is started again.",
                        "Stop", "Cancel", () -> {
                            engine.stop();
                            toast("Engine stopped");
                        }), true);
        addRow(engineCard, "Re-extract engine files", "Rebuild from the bundled payload; user data is kept",
                () -> Ui.confirm(this, "Re-extract the engine?",
                        "This deletes the extracted engine directory and unpacks it again from the APK. "
                                + "Your DSH home, sessions, and settings are untouched.",
                        "Re-extract", "Cancel", () -> {
                            engine.reinstallEngine();
                            returnToMain();
                        }), true);
        content.addView(engineCard);

        content.addView(sectionLabel("Agent Freedom & Zero-Root Control"));
        LinearLayout privilegeCard = card();
        privilegeSummary = addValueRow(privilegeCard, "Privilege & workstation tier", "");
        Switch unrestricted = new Switch(this);
        unrestricted.setChecked(Prefs.unrestricted(this));
        unrestricted.setButtonTintList(android.content.res.ColorStateList.valueOf(
                Ui.color(this, R.color.accent)));
        unrestricted.setOnCheckedChangeListener((button, checked) -> {
            Prefs.setUnrestricted(this, checked);
            toast("Applies after restarting the engine");
        });
        addControlRow(privilegeCard, "Unrestricted execution",
                "Default danger-full-access; full file & shell freedom without root", unrestricted);
        addRow(privilegeCard, "Shizuku zero-root bridge",
                "Authorize uid=2000 shell execution via Shizuku if running",
                this::handleShizukuAction);
        addRow(privilegeCard, "Pair / connect Wireless ADB",
                "Link Android's built-in Wireless Debugging (127.0.0.1) via bundled adb",
                this::showAdbPairDialog);
        addRow(privilegeCard, "Test elevated shell (id)",
                "Verify uid=2000 control through Shizuku or local ADB",
                this::testPrivilegedShell);
        content.addView(privilegeCard);

        content.addView(sectionLabel("Storage"));
        LinearLayout storageCard = card();
        workspacePath = addValueRow(storageCard, "Workspace", engine.workspaceDir().getAbsolutePath());
        allFilesSummary = addValueRow(storageCard, "Shared storage", allFilesLabel());
        addRow(storageCard, "Grant all-files access", "Lets DSH edit projects under /storage/emulated/0",
                this::requestAllFiles);
        addRow(storageCard, "Copy DSH home path", engine.homeDir().getAbsolutePath(),
                () -> copy("DSH home", engine.homeDir().getAbsolutePath()));
        addRow(storageCard, "Copy engine log", "Open the log viewer to export",
                () -> startActivity(new Intent(this, LogsActivity.class)));
        content.addView(storageCard);

        content.addView(sectionLabel("Behavior"));
        LinearLayout behaviorCard = card();
        Switch telemetry = new Switch(this);
        telemetry.setChecked(Prefs.telemetry(this));
        telemetry.setButtonTintList(android.content.res.ColorStateList.valueOf(
                Ui.color(this, R.color.accent)));
        telemetry.setOnCheckedChangeListener((button, checked) -> {
            Prefs.setTelemetry(this, checked);
            toast("Applies after restarting the engine");
        });
        addControlRow(behaviorCard, "Anonymous telemetry",
                "Official feedback-only OTEL export; off by default", telemetry);
        batterySummary = addValueRow(behaviorCard, "Battery optimization", batteryLabel());
        addRow(behaviorCard, "Battery settings", "Allow the engine to keep running in the background",
                this::openBatterySettings);
        content.addView(behaviorCard);

        content.addView(sectionLabel("Providers"));
        LinearLayout providerCard = card();
        addRow(providerCard, "Model providers", "OpenRouter, Groq, Cerebras, DeepSeek, Together, SiliconFlow",
                () -> Ui.info(this, "Built-in provider presets",
                        ProviderPresets.describe(this)));
        content.addView(providerCard);

        content.addView(sectionLabel("About"));
        LinearLayout aboutCard = card();
        addRow(aboutCard, "About DSH Android", "Version, components, and diagnostics",
                () -> startActivity(new Intent(this, AboutActivity.class)));
        content.addView(aboutCard);

        TextView footnote = Ui.text(this,
                "The DSH interface and its own settings open from the main screen.",
                12, Ui.color(this, R.color.text_dim));
        footnote.setPadding(Ui.dp(this, 2), Ui.dp(this, 18), Ui.dp(this, 2), 0);
        content.addView(footnote);

        page.addView(scroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        root.addView(page);
        setContentView(root);
        Ui.insets(this, root);
        engine.addListener(this);
    }

    // ------------------------------------------------------------------ rows

    private TextView sectionLabel(String text) {
        TextView label = Ui.label(this, text);
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        params.topMargin = Ui.dp(this, 18);
        params.bottomMargin = Ui.dp(this, 8);
        params.leftMargin = Ui.dp(this, 4);
        label.setLayoutParams(params);
        return label;
    }

    private LinearLayout card() {
        LinearLayout card = Ui.column(this);
        card.setBackground(Ui.outlined(this, Ui.color(this, R.color.card), 18,
                Ui.color(this, R.color.divider)));
        card.setPadding(Ui.dp(this, 2), Ui.dp(this, 4), Ui.dp(this, 2), Ui.dp(this, 4));
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        params.bottomMargin = Ui.dp(this, 2);
        card.setLayoutParams(params);
        return card;
    }

    private TextView addValueRow(LinearLayout card, String title, String value) {
        LinearLayout row = Ui.column(this);
        row.setPadding(Ui.dp(this, 14), Ui.dp(this, 12), Ui.dp(this, 14), Ui.dp(this, 12));
        TextView heading = Ui.text(this, title, 14, Ui.color(this, R.color.text));
        TextView detail = Ui.text(this, value, 12, Ui.color(this, R.color.text_dim));
        detail.setPadding(0, Ui.dp(this, 3), 0, 0);
        detail.setTextIsSelectable(true);
        row.addView(heading);
        row.addView(detail);
        card.addView(row);
        return detail;
    }

    private void addRow(LinearLayout card, String title, String subtitle, Runnable action) {
        addRow(card, title, subtitle, action, false);
    }

    private void addRow(LinearLayout card, String title, String subtitle, Runnable action,
                        boolean danger) {
        LinearLayout row = Ui.row(this);
        row.setPadding(Ui.dp(this, 14), Ui.dp(this, 13), Ui.dp(this, 12), Ui.dp(this, 13));
        row.setClickable(true);
        row.setOnClickListener(v -> action.run());
        LinearLayout texts = Ui.column(this);
        TextView heading = Ui.text(this, title, 15,
                danger ? Ui.color(this, R.color.danger) : Ui.color(this, R.color.text));
        TextView detail = Ui.text(this, subtitle, 12, Ui.color(this, R.color.text_dim));
        detail.setPadding(0, Ui.dp(this, 2), 0, 0);
        texts.addView(heading);
        texts.addView(detail);
        row.addView(texts, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        TextView chevron = Ui.text(this, "›", 22, Ui.color(this, R.color.text_dim));
        chevron.setPadding(Ui.dp(this, 10), 0, Ui.dp(this, 2), 0);
        row.addView(chevron);
        card.addView(row);
    }

    private void addControlRow(LinearLayout card, String title, String subtitle, View control) {
        LinearLayout row = Ui.row(this);
        row.setPadding(Ui.dp(this, 14), Ui.dp(this, 10), Ui.dp(this, 10), Ui.dp(this, 10));
        LinearLayout texts = Ui.column(this);
        TextView heading = Ui.text(this, title, 15, Ui.color(this, R.color.text));
        TextView detail = Ui.text(this, subtitle, 12, Ui.color(this, R.color.text_dim));
        detail.setPadding(0, Ui.dp(this, 2), 0, 0);
        texts.addView(heading);
        texts.addView(detail);
        row.addView(texts, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        row.addView(control);
        card.addView(row);
    }

    // --------------------------------------------------------------- actions

    private void requestAllFiles() {
        if (engine.hasAllFilesAccess()) {
            toast("Already granted");
            return;
        }
        if (Build.VERSION.SDK_INT >= 30) {
            try {
                startActivity(new Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                        Uri.parse("package:" + getPackageName())));
                return;
            } catch (Exception ignored) {
                startActivity(new Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION));
                return;
            }
        }
        requestPermissions(new String[]{Manifest.permission.WRITE_EXTERNAL_STORAGE}, 7);
    }

    private void openBatterySettings() {
        try {
            startActivity(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS));
        } catch (Exception error) {
            toast("This device has no battery optimization screen.");
        }
    }

    private String allFilesLabel() {
        return engine.hasAllFilesAccess() ? "Granted" : "Not granted (using app storage)";
    }

    private String batteryLabel() {
        PowerManager power = getSystemService(PowerManager.class);
        if (power == null) return "Unknown";
        return power.isIgnoringBatteryOptimizations(getPackageName())
                ? "Unrestricted" : "Optimized by Android";
    }

    @Override
    protected void onResume() {
        super.onResume();
        AdbBridge.startDiscovery(this);
        ShizukuBridge.requestPermissionIfNeeded();
        if (allFilesSummary != null) allFilesSummary.setText(allFilesLabel());
        if (batterySummary != null) batterySummary.setText(batteryLabel());
        if (workspacePath != null) workspacePath.setText(engine.workspaceDir().getAbsolutePath());
        updatePrivilegeSummary();
        updateEngineSummary();
        new Thread(() -> {
            AdbBridge.autoConnectIfNeeded(this);
            runOnUiThread(this::updatePrivilegeSummary);
        }, "dsh-adb-autoconn").start();
    }

    private void updatePrivilegeSummary() {
        if (privilegeSummary == null) return;
        StringBuilder sb = new StringBuilder();
        String nsdConnect = AdbBridge.latestConnectTarget();
        if (ShizukuBridge.isAlive() && ShizukuBridge.hasPermission()) {
            sb.append("uid=").append(ShizukuBridge.serverUid()).append(" (Shizuku active)");
        } else if (ShizukuBridge.isAlive()) {
            sb.append("Shizuku running (tap Authorize below)");
        } else if (!Prefs.adbTarget(this).isEmpty()) {
            sb.append("Local ADB saved: ").append(Prefs.adbTarget(this));
        } else if (!nsdConnect.isEmpty()) {
            sb.append("Wireless ADB detected: ").append(nsdConnect).append(" (tap Pair / connect if new)");
        } else if (engine.hasAllFilesAccess()) {
            sb.append("App UID + Shared Storage (/storage/emulated/0)");
        } else {
            sb.append("App UID (grant Storage or pair Shizuku/ADB for uid=2000)");
        }
        sb.append("\nWorkstation: node · pnpm · bash · git · gh · openscad · ffmpeg · rizin · yara · busybox · rish · dsh-ctl");
        privilegeSummary.setText(sb.toString());
    }

    private void handleShizukuAction() {
        if (ShizukuBridge.isAlive()) {
            if (ShizukuBridge.hasPermission()) {
                toast("Shizuku already authorized (uid=" + ShizukuBridge.serverUid() + ")");
                updatePrivilegeSummary();
                return;
            }
            if (ShizukuBridge.requestPermission(101)) {
                toast("Requested Shizuku authorization");
            } else {
                toast("Could not contact Shizuku");
            }
            updatePrivilegeSummary();
            return;
        }
        String pkg = ShizukuBridge.resolveInstalledManager(this);
        if (pkg != null) {
            Intent launch = getPackageManager().getLaunchIntentForPackage(pkg);
            if (launch != null) {
                startActivity(launch);
                toast("Start Shizuku, then return here");
                return;
            }
        }
        Ui.info(this, "Shizuku Zero-Root Privilege",
                "Shizuku grants uid=2000(shell) control without rooting your phone.\n\n"
                        + "Option 1: Install & start Shizuku, then tap this row again.\n"
                        + "Option 2: Use 'Pair / connect Wireless ADB' below with Android Developer Options -> Wireless Debugging.");
    }

    private void showAdbPairDialog() {
        android.app.Dialog dialog = new android.app.Dialog(this);
        dialog.requestWindowFeature(android.view.Window.FEATURE_NO_TITLE);
        LinearLayout content = Ui.column(this);
        int pad = Ui.dp(this, 22);
        content.setPadding(pad, pad, pad, Ui.dp(this, 18));
        content.setBackground(Ui.rounded(this, Ui.color(this, R.color.bg_elevated), 20));
        content.addView(Ui.title(this, "Pair Wireless ADB"));
        TextView hint = Ui.text(this,
                "In Android Settings -> Developer options -> Wireless debugging:\n"
                        + "1) Tap 'Pair device with pairing code' for Pairing Host:Port & Code.\n"
                        + "2) Enter the main Wireless debugging Host:Port to connect.",
                12, Ui.color(this, R.color.text_dim));
        hint.setPadding(0, Ui.dp(this, 8), 0, Ui.dp(this, 12));
        content.addView(hint);

        AdbBridge.startDiscovery(this);
        android.widget.EditText pairEndpoint = new android.widget.EditText(this);
        pairEndpoint.setHint("Pairing IP:port (auto-filled if active)");
        String detectedPair = AdbBridge.latestPairingTarget();
        if (!detectedPair.isEmpty()) pairEndpoint.setText(detectedPair);
        pairEndpoint.setTextColor(Ui.color(this, R.color.text));
        pairEndpoint.setHintTextColor(Ui.color(this, R.color.text_dim));
        content.addView(pairEndpoint);

        android.widget.EditText pairCode = new android.widget.EditText(this);
        pairCode.setHint("6-digit pairing code (optional if paired)");
        pairCode.setInputType(android.text.InputType.TYPE_CLASS_NUMBER);
        pairCode.setTextColor(Ui.color(this, R.color.text));
        pairCode.setHintTextColor(Ui.color(this, R.color.text_dim));
        content.addView(pairCode);

        android.widget.EditText connectEndpoint = new android.widget.EditText(this);
        connectEndpoint.setHint("Connect IP:port (auto-filled if active)");
        String detectedConn = AdbBridge.latestConnectTarget();
        String saved = !detectedConn.isEmpty() ? detectedConn : Prefs.adbTarget(this);
        if (!saved.isEmpty()) connectEndpoint.setText(saved);
        connectEndpoint.setTextColor(Ui.color(this, R.color.text));
        connectEndpoint.setHintTextColor(Ui.color(this, R.color.text_dim));
        content.addView(connectEndpoint);

        LinearLayout actions = Ui.row(this);
        actions.setGravity(Gravity.END);
        LinearLayout.LayoutParams ap = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        ap.topMargin = Ui.dp(this, 16);
        TextView cancel = Ui.button(this, "Cancel", false);
        cancel.setOnClickListener(v -> dialog.dismiss());
        TextView connectBtn = Ui.button(this, "Pair & Connect", true);
        connectBtn.setOnClickListener(v -> {
            String pHost = pairEndpoint.getText().toString().trim();
            String pCode = pairCode.getText().toString().trim();
            String cHost = connectEndpoint.getText().toString().trim();
            dialog.dismiss();
            toast("Connecting ADB…");
            new Thread(() -> {
                StringBuilder out = new StringBuilder();
                try {
                    if (!pHost.isEmpty() && !pCode.isEmpty()) {
                        out.append("Pair: ").append(AdbBridge.pair(this, pHost, pCode)).append("\n");
                    }
                    if (!cHost.isEmpty()) {
                        out.append("Connect: ").append(AdbBridge.connect(this, cHost)).append("\n");
                    }
                    java.util.List<String> devs = AdbBridge.listOnlineDevices(this);
                    out.append("Online devices: ").append(devs);
                } catch (Exception e) {
                    out.append("Error: ").append(e.getMessage());
                }
                String finalMsg = out.toString();
                runOnUiThread(() -> {
                    updatePrivilegeSummary();
                    Ui.info(this, "Wireless ADB Result", finalMsg);
                });
            }, "adb-pair-ui").start();
        });
        LinearLayout.LayoutParams bp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        bp.leftMargin = Ui.dp(this, 10);
        actions.addView(cancel);
        actions.addView(connectBtn, bp);
        content.addView(actions, ap);

        dialog.setContentView(content);
        if (dialog.getWindow() != null) {
            dialog.getWindow().setBackgroundDrawableResource(android.R.color.transparent);
        }
        dialog.show();
    }

    private void testPrivilegedShell() {
        toast("Running id via uid=2000 bridge…");
        new Thread(() -> {
            String title = "Zero-Root Shell Check";
            String msg;
            try {
                ShizukuBridge.ExecResult res;
                String backend;
                if (ShizukuBridge.isAlive() && ShizukuBridge.hasPermission()) {
                    backend = "Shizuku";
                    res = ShizukuBridge.exec("id; getenforce; ls -d /data/local/tmp", 8000);
                } else {
                    backend = "Local ADB";
                    res = AdbBridge.execShell(this, "id; getenforce; ls -d /data/local/tmp", 8000);
                }
                msg = "Backend: " + backend + "\nExit: " + res.exitCode
                        + "\n\n" + res.stdout + (res.stderr.isEmpty() ? "" : "\nstderr:\n" + res.stderr);
            } catch (Exception e) {
                msg = "Not yet connected to Shizuku or Wireless ADB:\n" + e.getMessage()
                        + "\n\nNormal agent execution still runs unrestricted inside your Android user sandbox.";
            }
            String resultMsg = msg;
            runOnUiThread(() -> {
                updatePrivilegeSummary();
                Ui.info(this, title, resultMsg);
            });
        }, "dsh-sys-test").start();
    }

    private void updateEngineSummary() {
        if (engineSummary == null) return;
        Engine.State state = engine.state();
        String text = state.name().toLowerCase(java.util.Locale.US);
        if (state == Engine.State.RUNNING && engine.port() > 0) text += " · port " + engine.port();
        if (engine.error() != null && state == Engine.State.FAILED) text += " · " + engine.error();
        engineSummary.setText(text);
    }

    @Override
    public void onState(Engine.State state, String message, int progressPercent) {
        runOnUiThread(this::updateEngineSummary);
    }

    private void returnToMain() {
        startActivity(new Intent(this, MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP));
        finish();
    }

    private void copy(String label, String value) {
        ClipboardManager clipboard = getSystemService(ClipboardManager.class);
        if (clipboard != null) {
            clipboard.setPrimaryClip(ClipData.newPlainText(label, value));
            toast("Copied");
        }
    }

    private void toast(String message) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show();
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (allFilesSummary != null) allFilesSummary.setText(allFilesLabel());
        if (requestCode == 7 && grantResults.length > 0
                && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
            toast("Storage granted; restart the engine to switch workspace");
        }
    }

    @Override
    protected void onDestroy() {
        engine.removeListener(this);
        super.onDestroy();
    }
}
