package dev.dsh.android;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.DownloadManager;
import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Message;
import android.util.Base64;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.webkit.CookieManager;
import android.webkit.DownloadListener;
import android.webkit.JavascriptInterface;
import android.webkit.MimeTypeMap;
import android.webkit.PermissionRequest;
import android.webkit.RenderProcessGoneDetail;
import android.webkit.URLUtil;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;

/**
 * Main WebView shell hosting the local DeepSeek Harness {@code 0.2.3-alpha.3} UI
 * alongside a native loading/error screen and quick-action sheet.
 */
public final class MainActivity extends Activity implements Engine.Listener {
    private static final int REQ_FILE_CHOOSER = 1001;
    private static final int REQ_NOTIF_PERM = 1002;
    private static final int REQ_MIC_PERM = 1003;
    private static final int REQ_SAVE_BLOB = 1004;

    private Engine engine;
    private FrameLayout root;
    private FrameLayout webContainer;
    private WebView webView;
    private LinearLayout splashView;
    private TextView splashStatus;
    private ProgressBar splashProgress;
    private TextView splashError;
    private LinearLayout errorActions;

    private ValueCallback<Uri[]> pendingFileCallback;
    private PermissionRequest pendingWebPermission;
    private byte[] pendingSaveBytes;
    private String pendingSaveMime;
    private String loadedUrl;
    private boolean pageLoaded;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        engine = Engine.get(this);

        root = new FrameLayout(this);
        root.setBackgroundColor(Ui.color(this, R.color.bg));

        webContainer = new FrameLayout(this);
        webContainer.setVisibility(View.GONE);
        root.addView(webContainer, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        splashView = buildSplashView();
        root.addView(splashView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        TextView menuBtn = buildFloatingMenuButton();
        FrameLayout.LayoutParams menuParams = new FrameLayout.LayoutParams(
                Ui.dp(this, 36), Ui.dp(this, 36), Gravity.TOP | Gravity.END);
        menuParams.topMargin = Ui.dp(this, 8);
        menuParams.rightMargin = Ui.dp(this, 10);
        root.addView(menuBtn, menuParams);

        setContentView(root);
        Ui.insets(this, root);
        BackCompat.enable(this, this::handleBackAction);

        createWebView();
        requestNotificationsIfNeeded();

        engine.addListener(this);
        engine.start();
    }

    private LinearLayout buildSplashView() {
        LinearLayout box = Ui.column(this);
        box.setBackgroundResource(R.drawable.bg_splash);
        box.setGravity(Gravity.CENTER);
        box.setPadding(Ui.dp(this, 32), Ui.dp(this, 32), Ui.dp(this, 32), Ui.dp(this, 32));

        ImageView icon = new ImageView(this);
        icon.setImageResource(R.drawable.ic_launcher);
        LinearLayout.LayoutParams iconParams = new LinearLayout.LayoutParams(
                Ui.dp(this, 68), Ui.dp(this, 68));
        iconParams.bottomMargin = Ui.dp(this, 18);
        box.addView(icon, iconParams);

        TextView title = Ui.title(this, getString(R.string.app_name));
        title.setGravity(Gravity.CENTER);
        box.addView(title);

        TextView sub = Ui.text(this, "DeepSeek Harness v0.2.3-alpha.3 · Bionic ARM64",
                12, Ui.color(this, R.color.text_dim));
        sub.setGravity(Gravity.CENTER);
        sub.setPadding(0, Ui.dp(this, 6), 0, Ui.dp(this, 22));
        box.addView(sub);

        splashProgress = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        splashProgress.setMax(100);
        splashProgress.setProgressTintList(
                android.content.res.ColorStateList.valueOf(Ui.color(this, R.color.accent)));
        splashProgress.setProgressBackgroundTintList(
                android.content.res.ColorStateList.valueOf(Ui.color(this, R.color.divider)));
        LinearLayout.LayoutParams progParams = new LinearLayout.LayoutParams(
                Ui.dp(this, 220), Ui.dp(this, 6));
        progParams.bottomMargin = Ui.dp(this, 12);
        box.addView(splashProgress, progParams);

        splashStatus = Ui.text(this, getString(R.string.engine_preparing),
                13, Ui.color(this, R.color.text_dim));
        splashStatus.setGravity(Gravity.CENTER);
        box.addView(splashStatus);

        splashError = Ui.text(this, "", 12, Ui.color(this, R.color.danger));
        splashError.setGravity(Gravity.CENTER);
        splashError.setPadding(0, Ui.dp(this, 14), 0, 0);
        splashError.setVisibility(View.GONE);
        box.addView(splashError);

        errorActions = Ui.row(this);
        errorActions.setGravity(Gravity.CENTER);
        errorActions.setPadding(0, Ui.dp(this, 18), 0, 0);
        errorActions.setVisibility(View.GONE);

        TextView retry = Ui.button(this, "Retry", true);
        retry.setOnClickListener(v -> engine.restart());
        TextView viewLogs = Ui.button(this, "Logs", false);
        viewLogs.setOnClickListener(v -> startActivity(new Intent(this, LogsActivity.class)));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.leftMargin = Ui.dp(this, 10);
        errorActions.addView(retry);
        errorActions.addView(viewLogs, lp);
        box.addView(errorActions);

        return box;
    }

    private TextView buildFloatingMenuButton() {
        TextView btn = Ui.text(this, "⋯", 18, Color.WHITE);
        btn.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        btn.setGravity(Gravity.CENTER);
        btn.setBackgroundResource(R.drawable.bg_menu_button);
        btn.setAlpha(0.75f);
        btn.setClickable(true);
        btn.setContentDescription("Shell menu");
        btn.setOnClickListener(v -> openMenuSheet());
        return btn;
    }

    @SuppressLint({"SetJavaScriptEnabled", "AddJavascriptInterface"})
    private void createWebView() {
        webContainer.removeAllViews();
        pageLoaded = false;

        WebView wv = new WebView(this);
        wv.setLayerType(View.LAYER_TYPE_HARDWARE, null);
        wv.setBackgroundColor(Ui.color(this, R.color.bg));
        if (Build.VERSION.SDK_INT >= 26) {
            wv.setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_IMPORTANT, false);
        }

        WebSettings settings = wv.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        settings.setDatabaseEnabled(true);
        settings.setAllowFileAccess(true);
        settings.setAllowContentAccess(true);
        settings.setMediaPlaybackRequiresUserGesture(false);
        settings.setSupportMultipleWindows(true);
        settings.setJavaScriptCanOpenWindowsAutomatically(true);
        settings.setUseWideViewPort(true);
        settings.setLoadWithOverviewMode(true);
        settings.setCacheMode(WebSettings.LOAD_DEFAULT);

        CookieManager.getInstance().setAcceptCookie(true);
        CookieManager.getInstance().setAcceptThirdPartyCookies(wv, true);

        wv.addJavascriptInterface(new BlobDownloadBridge(), "DshAndroidDownload");

        wv.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                return handleNavigation(request.getUrl());
            }

            @Override
            @SuppressWarnings("deprecation")
            public boolean shouldOverrideUrlLoading(WebView view, String url) {
                return handleNavigation(Uri.parse(url));
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                super.onPageFinished(view, url);
                pageLoaded = true;
                splashView.setVisibility(View.GONE);
                webContainer.setVisibility(View.VISIBLE);
            }

            @Override
            public boolean onRenderProcessGone(WebView view, RenderProcessGoneDetail detail) {
                LogStore.append("WebView", "Renderer process gone; recreating WebView cleanly");
                loadedUrl = null;
                createWebView();
                maybeLoadEngineUrl();
                return true;
            }
        });

        wv.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onShowFileChooser(WebView view, ValueCallback<Uri[]> filePathCallback,
                                             FileChooserParams fileChooserParams) {
                if (pendingFileCallback != null) {
                    pendingFileCallback.onReceiveValue(null);
                    pendingFileCallback = null;
                }
                pendingFileCallback = filePathCallback;

                Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
                intent.addCategory(Intent.CATEGORY_OPENABLE);
                String[] accepts = fileChooserParams != null ? fileChooserParams.getAcceptTypes() : null;
                intent.setType("*/*");
                if (accepts != null && accepts.length > 0 && accepts[0] != null && !accepts[0].isEmpty()) {
                    if (accepts.length == 1 && accepts[0].contains("/")) {
                        intent.setType(accepts[0]);
                    } else {
                        List<String> mimes = new ArrayList<>();
                        for (String a : accepts) {
                            if (a != null && a.contains("/")) mimes.add(a);
                        }
                        if (!mimes.isEmpty()) {
                            intent.putExtra(Intent.EXTRA_MIME_TYPES, mimes.toArray(new String[0]));
                        }
                    }
                }
                if (fileChooserParams != null
                        && fileChooserParams.getMode() == FileChooserParams.MODE_OPEN_MULTIPLE) {
                    intent.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
                }
                try {
                    startActivityForResult(intent, REQ_FILE_CHOOSER);
                } catch (Exception e) {
                    pendingFileCallback.onReceiveValue(null);
                    pendingFileCallback = null;
                    toast("No file picker available");
                }
                return true;
            }

            @Override
            public boolean onCreateWindow(WebView view, boolean isDialog,
                                          boolean isUserGesture, Message resultMsg) {
                WebView transport = new WebView(MainActivity.this);
                transport.setWebViewClient(new WebViewClient() {
                    @Override
                    public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest req) {
                        openExternal(req.getUrl());
                        v.destroy();
                        return true;
                    }

                    @Override
                    @SuppressWarnings("deprecation")
                    public boolean shouldOverrideUrlLoading(WebView v, String u) {
                        openExternal(Uri.parse(u));
                        v.destroy();
                        return true;
                    }
                });
                WebView.WebViewTransport wrapper = (WebView.WebViewTransport) resultMsg.obj;
                wrapper.setWebView(transport);
                resultMsg.sendToTarget();
                return true;
            }

            @Override
            public void onPermissionRequest(PermissionRequest request) {
                String[] resources = request.getResources();
                boolean wantsAudio = false;
                for (String r : resources) {
                    if (PermissionRequest.RESOURCE_AUDIO_CAPTURE.equals(r)) {
                        wantsAudio = true;
                    }
                }
                if (wantsAudio && checkSelfPermission(Manifest.permission.RECORD_AUDIO)
                        != PackageManager.PERMISSION_GRANTED) {
                    pendingWebPermission = request;
                    requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, REQ_MIC_PERM);
                    return;
                }
                request.grant(resources);
            }
        });

        wv.setDownloadListener(new DownloadListener() {
            @Override
            public void onDownloadStart(String url, String userAgent, String contentDisposition,
                                        String mimetype, long contentLength) {
                if (url.startsWith("blob:") || url.startsWith("data:")) {
                    String suggested = URLUtil.guessFileName(url, contentDisposition, mimetype);
                    wv.evaluateJavascript(buildBlobFetchScript(url, suggested, mimetype), null);
                    return;
                }
                try {
                    DownloadManager.Request req = new DownloadManager.Request(Uri.parse(url));
                    req.setMimeType(mimetype);
                    String filename = URLUtil.guessFileName(url, contentDisposition, mimetype);
                    req.setTitle(filename);
                    req.setNotificationVisibility(
                            DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED);
                    req.setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, filename);
                    DownloadManager dm = getSystemService(DownloadManager.class);
                    if (dm != null) {
                        dm.enqueue(req);
                        toast("Downloading " + filename);
                        return;
                    }
                } catch (Exception ignored) {
                }
                openExternal(Uri.parse(url));
            }
        });

        webContainer.addView(wv, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        this.webView = wv;
    }

    private boolean handleNavigation(Uri uri) {
        if (uri == null) return false;
        String host = uri.getHost();
        int targetPort = engine.port();
        boolean isEngineHost = ("127.0.0.1".equals(host) || "localhost".equals(host))
                && (uri.getPort() == targetPort || uri.getPort() == -1);
        if (isEngineHost && ("http".equals(uri.getScheme()) || "https".equals(uri.getScheme()))) {
            return false;
        }
        openExternal(uri);
        return true;
    }

    private void openExternal(Uri uri) {
        try {
            startActivity(new Intent(Intent.ACTION_VIEW, uri));
        } catch (ActivityNotFoundException ignored) {
            toast("No app installed to open link");
        }
    }

    private void openMenuSheet() {
        List<Ui.Item> items = new ArrayList<>();
        items.add(new Ui.Item("Reload interface", () -> {
            if (webView != null) webView.reload();
        }));
        items.add(new Ui.Item("Settings", () ->
                startActivity(new Intent(this, SettingsActivity.class))));
        items.add(new Ui.Item("Logs", () ->
                startActivity(new Intent(this, LogsActivity.class))));
        items.add(new Ui.Item("About", () ->
                startActivity(new Intent(this, AboutActivity.class))));
        items.add(new Ui.Item("Restart engine", () -> {
            loadedUrl = null;
            pageLoaded = false;
            webContainer.setVisibility(View.GONE);
            splashView.setVisibility(View.VISIBLE);
            engine.restart();
        }, true));
        Ui.sheet(this, "DSH Android", items);
    }

    @Override
    public void onState(Engine.State state, String message, int progressPercent) {
        runOnUiThread(() -> {
            if (splashStatus != null && message != null) {
                splashStatus.setText(message);
            }
            if (splashProgress != null) {
                splashProgress.setIndeterminate(state == Engine.State.STARTING && progressPercent >= 90);
                splashProgress.setProgress(progressPercent);
            }
            if (state == Engine.State.FAILED) {
                pageLoaded = false;
                loadedUrl = null;
                webContainer.setVisibility(View.GONE);
                splashView.setVisibility(View.VISIBLE);
                splashError.setVisibility(View.VISIBLE);
                splashError.setText(engine.error() != null ? engine.error() : "Startup error");
                errorActions.setVisibility(View.VISIBLE);
            } else if (state == Engine.State.RUNNING) {
                splashError.setVisibility(View.GONE);
                errorActions.setVisibility(View.GONE);
                maybeLoadEngineUrl();
            } else {
                splashError.setVisibility(View.GONE);
                errorActions.setVisibility(View.GONE);
                if (!pageLoaded) {
                    webContainer.setVisibility(View.GONE);
                    splashView.setVisibility(View.VISIBLE);
                }
            }
        });
    }

    private void maybeLoadEngineUrl() {
        String url = engine.entryUrl();
        if (url == null || webView == null) return;
        if (!url.equals(loadedUrl)) {
            loadedUrl = url;
            webView.loadUrl(url);
        }
    }

    private void requestNotificationsIfNeeded() {
        if (Build.VERSION.SDK_INT >= 33
                && !Prefs.firstRunDone(this)
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED) {
            Prefs.setFirstRunDone(this);
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, REQ_NOTIF_PERM);
        }
    }

    private void handleBackAction() {
        if (webView != null && webContainer.getVisibility() == View.VISIBLE && webView.canGoBack()) {
            webView.goBack();
            return;
        }
        moveTaskToBack(true);
    }

    @Override
    @SuppressWarnings("deprecation")
    public void onBackPressed() {
        if (Build.VERSION.SDK_INT < 33) {
            handleBackAction();
        } else {
            super.onBackPressed();
        }
    }

    @Override
    @SuppressWarnings("deprecation")
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        if (requestCode == REQ_FILE_CHOOSER) {
            ValueCallback<Uri[]> cb = pendingFileCallback;
            pendingFileCallback = null;
            if (cb == null) return;
            if (resultCode != RESULT_OK || data == null) {
                cb.onReceiveValue(null);
                return;
            }
            List<Uri> uris = new ArrayList<>();
            ClipData clip = data.getClipData();
            if (clip != null) {
                for (int i = 0; i < clip.getItemCount(); i++) {
                    Uri u = clip.getItemAt(i).getUri();
                    if (u != null) uris.add(u);
                }
            } else if (data.getData() != null) {
                uris.add(data.getData());
            }
            cb.onReceiveValue(uris.isEmpty() ? null : uris.toArray(new Uri[0]));
            return;
        }
        if (requestCode == REQ_SAVE_BLOB) {
            byte[] bytes = pendingSaveBytes;
            pendingSaveBytes = null;
            if (resultCode == RESULT_OK && data != null && data.getData() != null && bytes != null) {
                try (OutputStream out = getContentResolver().openOutputStream(data.getData())) {
                    if (out != null) {
                        out.write(bytes);
                        toast("File saved");
                    }
                } catch (Exception e) {
                    toast("Save failed: " + e.getMessage());
                }
            }
            return;
        }
        super.onActivityResult(requestCode, resultCode, data);
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_MIC_PERM && pendingWebPermission != null) {
            PermissionRequest req = pendingWebPermission;
            pendingWebPermission = null;
            if (grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                req.grant(req.getResources());
            } else {
                req.deny();
            }
        }
    }

    @Override
    protected void onDestroy() {
        engine.removeListener(this);
        if (webView != null) {
            webContainer.removeAllViews();
            webView.destroy();
            webView = null;
        }
        super.onDestroy();
    }

    private static String buildBlobFetchScript(String url, String filename, String mime) {
        return "(async()=>{try{const r=await fetch(" + quoteJs(url) + ");const b=await r.blob();"
                + "const reader=new FileReader();reader.onload=()=>{const res=String(reader.result||'');"
                + "const idx=res.indexOf(',');DshAndroidDownload.onBlobData(" + quoteJs(filename) + ","
                + quoteJs(mime != null ? mime : "application/octet-stream")
                + ",idx>=0?res.slice(idx+1):res);};reader.readAsDataURL(b);}catch(e){}})();";
    }

    private static String quoteJs(String s) {
        return "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"")
                .replace("\n", "\\n").replace("\r", "") + "\"";
    }

    private final class BlobDownloadBridge {
        @JavascriptInterface
        public void onBlobData(String filename, String mime, String base64) {
            runOnUiThread(() -> {
                try {
                    pendingSaveBytes = Base64.decode(base64, Base64.DEFAULT);
                    pendingSaveMime = mime != null && !mime.isEmpty() ? mime : "application/octet-stream";
                    Intent create = new Intent(Intent.ACTION_CREATE_DOCUMENT);
                    create.addCategory(Intent.CATEGORY_OPENABLE);
                    String resolvedMime = pendingSaveMime;
                    if ("application/octet-stream".equals(resolvedMime)) {
                        String ext = MimeTypeMap.getFileExtensionFromUrl(filename);
                        String guessed = ext != null ? MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) : null;
                        if (guessed != null) resolvedMime = guessed;
                    }
                    create.setType(resolvedMime);
                    create.putExtra(Intent.EXTRA_TITLE, filename);
                    startActivityForResult(create, REQ_SAVE_BLOB);
                } catch (Exception e) {
                    toast("Download error: " + e.getMessage());
                }
            });
        }
    }

    private void toast(String msg) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show();
    }
}
