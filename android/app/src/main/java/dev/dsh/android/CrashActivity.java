package dev.dsh.android;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.Typeface;
import android.os.Build;
import android.os.Bundle;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

/**
 * Interactive fallback crash viewer shown instead of a silent black-screen exit
 * if an uncaught fatal exception hits anywhere in the native shell or WebView.
 */
public final class CrashActivity extends Activity {
    public static final String EXTRA_TRACE = "trace";
    public static final String EXTRA_THREAD = "thread";

    public static void launch(Context context, String threadName, String trace) {
        Intent intent = new Intent(context, CrashActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                        | Intent.FLAG_ACTIVITY_CLEAR_TASK
                        | Intent.FLAG_ACTIVITY_NO_ANIMATION)
                .putExtra(EXTRA_THREAD, threadName == null ? "unknown" : threadName)
                .putExtra(EXTRA_TRACE, trace == null ? "" : trace);
        context.startActivity(intent);
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        String thread = getIntent().getStringExtra(EXTRA_THREAD);
        String trace = getIntent().getStringExtra(EXTRA_TRACE);
        if (trace == null || trace.isEmpty()) {
            trace = "No stacktrace recorded. Check Logs for details.";
        }

        String header = "DeepSeek Harness encountered a startup error\n"
                + "Device: " + Build.MANUFACTURER + " " + Build.MODEL
                + " (Android " + Build.VERSION.RELEASE + " / SDK " + Build.VERSION.SDK_INT + ")\n"
                + "Thread: " + (thread == null ? "main" : thread) + "\n\n";
        final String fullReport = header + trace;

        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Ui.color(this, R.color.bg));
        LinearLayout page = Ui.column(this);
        int pad = Ui.dp(this, 18);
        page.setPadding(pad, Ui.dp(this, 24), pad, Ui.dp(this, 18));

        TextView title = Ui.text(this, "Shell Diagnostic Report", 20, Ui.color(this, R.color.danger));
        title.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        page.addView(title);

        TextView sub = Ui.text(this,
                "Please copy or screenshot this trace so we can fix it immediately.",
                13, Ui.color(this, R.color.text_dim));
        sub.setPadding(0, Ui.dp(this, 6), 0, Ui.dp(this, 14));
        page.addView(sub);

        ScrollView scroll = new ScrollView(this);
        scroll.setBackground(Ui.rounded(this, Ui.color(this, R.color.bg_elevated), 12));
        TextView body = new TextView(this);
        body.setText(fullReport);
        body.setTypeface(Typeface.MONOSPACE);
        body.setTextSize(11);
        body.setTextColor(Ui.color(this, R.color.text));
        body.setTextIsSelectable(true);
        body.setPadding(Ui.dp(this, 14), Ui.dp(this, 14), Ui.dp(this, 14), Ui.dp(this, 14));
        scroll.addView(body);
        page.addView(scroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        LinearLayout actions = Ui.row(this);
        actions.setPadding(0, Ui.dp(this, 14), 0, 0);

        TextView copyBtn = Ui.button(this, "Copy trace", true);
        copyBtn.setOnClickListener(v -> {
            ClipboardManager cm = getSystemService(ClipboardManager.class);
            if (cm != null) {
                cm.setPrimaryClip(ClipData.newPlainText("DSH crash trace", fullReport));
                Toast.makeText(this, "Copied stacktrace", Toast.LENGTH_SHORT).show();
            }
        });

        TextView retryBtn = Ui.button(this, "Retry launch", false);
        retryBtn.setTextColor(Color.WHITE);
        retryBtn.setOnClickListener(v -> {
            startActivity(new Intent(this, MainActivity.class)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK));
            finish();
        });

        LinearLayout.LayoutParams gap = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        gap.rightMargin = Ui.dp(this, 10);
        actions.addView(copyBtn, gap);
        actions.addView(retryBtn, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        page.addView(actions);

        root.addView(page);
        setContentView(root);
        Ui.insets(this, root);
    }
}
