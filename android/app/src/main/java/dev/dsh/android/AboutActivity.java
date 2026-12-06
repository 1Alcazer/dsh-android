package dev.dsh.android;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Intent;
import android.os.Build;
import android.os.Bundle;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONObject;

/** Build version, native Bionic ARM64 architecture, hardware tuning, and licenses. */
public final class AboutActivity extends Activity {
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        Engine engine = Engine.get(this);

        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Ui.color(this, R.color.bg));
        LinearLayout page = Ui.column(this);
        page.addView(Ui.toolbarBar(this, "About", v -> finish()));

        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        LinearLayout content = Ui.column(this);
        content.setPadding(Ui.dp(this, 18), Ui.dp(this, 4), Ui.dp(this, 18), Ui.dp(this, 28));
        scroll.addView(content);

        content.addView(sectionLabel("Application"));
        LinearLayout appCard = card();
        addValueRow(appCard, "DSH Android",
                "v0.2.3-alpha.3 · Upstream DeepSeek Harness (841f76d3)");
        addValueRow(appCard, "Runtime Architecture",
                "100% Native Android ARM64 / ARMv8.1-A Bionic (W^X targetSdk 35, 16KB page aligned)");
        addValueRow(appCard, "Microkernel & JS Runtime",
                "Node.js v26.14.0 Bionic · Cordis v4.2.0-alpha.2 · node:sqlite FTS5");
        content.addView(appCard);

        content.addView(sectionLabel("Device & Tuning"));
        LinearLayout hwCard = card();
        String hwRaw = "{}";
        try {
            hwRaw = NativeBridge.nativeHardwareSummary();
        } catch (Throwable ignored) {
        }
        String hwPretty = formatHardware(hwRaw);
        addValueRow(hwCard, "Hardware Telemetry", hwPretty);
        addValueRow(hwCard, "Device", Build.MANUFACTURER + " " + Build.MODEL
                + " · Android " + Build.VERSION.RELEASE + " (SDK " + Build.VERSION.SDK_INT + ")");
        addValueRow(hwCard, "Native Libraries", getApplicationInfo().nativeLibraryDir);
        content.addView(hwCard);

        content.addView(sectionLabel("Bundled Bionic Subsystems"));
        LinearLayout binCard = card();
        addValueRow(binCard, "N-API Addons, Workstation & Deep Native Suites",
                "libdsh_require_builtin.so · libdsh_flock.so · libdsh_pty.so · libdsh_koffi.so\n"
                        + "libdsh_landlock_run.so · libdsh_android_host.so · libdsh_ctl.so\n"
                        + "libnode.so · libbash.so · libgit.so · librg.so · libqjs_cli.so\n"
                        + "GitHub Suite: gh 2.106 · ssh/ssh-keygen/scp/sftp (OpenSSH 10.6)\n"
                        + "3D CAD Suite: openscad 2026 (CGAL/Eigen/Boost/MCAD) · dsh-cad-convert (Assimp 6)\n"
                        + "Video Editing Suite: ffmpeg 9.1 · ffprobe (H.264/HEVC/AV1/VP9/Opus/ASS)\n"
                        + "Reverse Engineering Suite: rizin 0.9.1 · rz-bin/rz-asm/rz-diff/rz-find/rz-ax/rz-hash · yara 4.6\n"
                        + "Workstation: busybox 1.38 (150+ applets) · curl · jq · sqlite3 · zip · unzip · adb");
        content.addView(binCard);

        content.addView(sectionLabel("Diagnostics & Legal"));
        LinearLayout legalCard = card();
        String diag = buildDiagnostics(engine, hwRaw);
        addRow(legalCard, "Copy diagnostics", "Copy version, hardware telemetry, and paths",
                () -> {
                    ClipboardManager cm = getSystemService(ClipboardManager.class);
                    if (cm != null) {
                        cm.setPrimaryClip(ClipData.newPlainText("DSH diagnostics", diag));
                        Toast.makeText(this, "Diagnostics copied", Toast.LENGTH_SHORT).show();
                    }
                });
        addRow(legalCard, "Open-source licenses", "MIT, GPL, LGPL, and third-party notices",
                () -> startActivity(new Intent(this, LicensesActivity.class)));
        content.addView(legalCard);

        page.addView(scroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        root.addView(page);
        setContentView(root);
        Ui.insets(this, root);
    }

    private static String formatHardware(String jsonText) {
        try {
            JSONObject obj = new JSONObject(jsonText);
            return obj.optString("arch", "aarch64")
                    + " · " + obj.optInt("cores", 4) + " cores"
                    + " · RAM " + obj.optLong("memAvailMb", 0) + "/" + obj.optLong("memTotalMb", 0) + " MiB free\n"
                    + "V8 heap cap " + obj.optInt("heapMb", 1024) + " MiB · UV threads " + obj.optInt("uvThreads", 4)
                    + " · Kernel " + obj.optString("kernel", "");
        } catch (Exception ignored) {
            return jsonText;
        }
    }

    private String buildDiagnostics(Engine engine, String hwRaw) {
        return "DSH Android v0.2.3-alpha.3\n"
                + "Device: " + Build.MANUFACTURER + " " + Build.MODEL
                + " (SDK " + Build.VERSION.SDK_INT + ")\n"
                + "Hardware: " + hwRaw + "\n"
                + "State: " + engine.state().name() + " · port=" + engine.port() + "\n"
                + "Home: " + engine.homeDir().getAbsolutePath() + "\n"
                + "Workspace: " + engine.workspaceDir().getAbsolutePath() + "\n"
                + "NativeLibDir: " + getApplicationInfo().nativeLibraryDir + "\n";
    }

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

    private void addValueRow(LinearLayout card, String title, String value) {
        LinearLayout row = Ui.column(this);
        row.setPadding(Ui.dp(this, 14), Ui.dp(this, 12), Ui.dp(this, 14), Ui.dp(this, 12));
        TextView heading = Ui.text(this, title, 14, Ui.color(this, R.color.text));
        TextView detail = Ui.text(this, value, 12, Ui.color(this, R.color.text_dim));
        detail.setPadding(0, Ui.dp(this, 3), 0, 0);
        detail.setLineSpacing(Ui.dp(this, 2), 1f);
        detail.setTextIsSelectable(true);
        row.addView(heading);
        row.addView(detail);
        card.addView(row);
    }

    private void addRow(LinearLayout card, String title, String subtitle, Runnable action) {
        LinearLayout row = Ui.row(this);
        row.setPadding(Ui.dp(this, 14), Ui.dp(this, 13), Ui.dp(this, 12), Ui.dp(this, 13));
        row.setClickable(true);
        row.setOnClickListener(v -> action.run());
        LinearLayout texts = Ui.column(this);
        TextView heading = Ui.text(this, title, 15, Ui.color(this, R.color.text));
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
}
