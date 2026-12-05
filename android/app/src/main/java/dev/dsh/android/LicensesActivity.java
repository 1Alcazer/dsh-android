package dev.dsh.android;

import android.app.Activity;
import android.os.Bundle;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

/** Displays bundled open-source notices and full license texts from assets/licenses. */
public final class LicensesActivity extends Activity {
    private static final String[][] ENTRIES = {
            {"Third-Party Notices", "NOTICE.txt", "Component inventory and attribution"},
            {"DeepSeek Harness (MIT)", "DSH-MIT.txt", "@deepseek-ai/dsh@0.2.3-alpha.3 & Cordis"},
            {"Node.js (MIT)", "Node-MIT.txt", "Node.js v26.14.0 ARM64 Bionic runtime"},
            {"GNU GPL v3.0", "GPL-3.0.txt", "GNU Bash v5.3 shell runtime"},
            {"GNU GPL v2.0", "GPL-2.0.txt", "Git v2.56 VCS binaries"},
            {"GNU LGPL v2.1", "LGPL-2.1.txt", "Supporting shared libraries"},
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Ui.color(this, R.color.bg));
        LinearLayout page = Ui.column(this);
        page.addView(Ui.toolbarBar(this, "Licenses", v -> finish()));

        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        LinearLayout content = Ui.column(this);
        content.setPadding(Ui.dp(this, 18), Ui.dp(this, 12), Ui.dp(this, 18), Ui.dp(this, 28));
        scroll.addView(content);

        LinearLayout card = Ui.column(this);
        card.setBackground(Ui.outlined(this, Ui.color(this, R.color.card), 18,
                Ui.color(this, R.color.divider)));
        card.setPadding(Ui.dp(this, 2), Ui.dp(this, 4), Ui.dp(this, 2), Ui.dp(this, 4));

        for (String[] entry : ENTRIES) {
            String title = entry[0];
            String file = entry[1];
            String subtitle = entry[2];
            LinearLayout row = Ui.row(this);
            row.setPadding(Ui.dp(this, 14), Ui.dp(this, 13), Ui.dp(this, 12), Ui.dp(this, 13));
            row.setClickable(true);
            row.setOnClickListener(v -> Ui.info(this, title, readAsset("licenses/" + file)));

            LinearLayout texts = Ui.column(this);
            texts.addView(Ui.text(this, title, 15, Ui.color(this, R.color.text)));
            TextView sub = Ui.text(this, subtitle, 12, Ui.color(this, R.color.text_dim));
            sub.setPadding(0, Ui.dp(this, 2), 0, 0);
            texts.addView(sub);
            row.addView(texts, new LinearLayout.LayoutParams(0,
                    ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            TextView chevron = Ui.text(this, "›", 22, Ui.color(this, R.color.text_dim));
            chevron.setPadding(Ui.dp(this, 10), 0, Ui.dp(this, 2), 0);
            row.addView(chevron);
            card.addView(row);
        }

        content.addView(card);
        page.addView(scroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        root.addView(page);
        setContentView(root);
        Ui.insets(this, root);
    }

    private String readAsset(String assetPath) {
        try (InputStream in = getAssets().open(assetPath);
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) >= 0) {
                out.write(buf, 0, n);
            }
            return new String(out.toByteArray(), StandardCharsets.UTF_8);
        } catch (Exception error) {
            return "Unable to load " + assetPath + ": " + error.getMessage();
        }
    }
}
