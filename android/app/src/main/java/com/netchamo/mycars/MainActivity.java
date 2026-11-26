package com.netchamo.mycars;

import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.ContentValues;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.MediaStore;
import android.provider.Settings;
import android.util.Base64;
import android.webkit.JavascriptInterface;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Toast;

import androidx.core.content.FileProvider;
import androidx.core.content.pm.PackageInfoCompat;
import androidx.webkit.WebViewAssetLoader;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;

public class MainActivity extends Activity {
    private static final int REQ_FILE = 1;
    private static final String AUTHORITY = "com.netchamo.mycars.files";
    private static final String HOST = "appassets.androidplatform.net";
    private static final String REPO = "netchamo/my-cars";
    private static final long CHECK_EVERY_MS = 20 * 60 * 1000;

    private WebView web;
    private ValueCallback<Uri[]> fileCallback;
    private Uri cameraUri;

    private long versionCode = 0;
    private String versionName = "";
    private volatile boolean pageReady = false;
    private volatile boolean webUpdateReady = false;
    private volatile String apkTag = null;
    private volatile String apkUrl = null;
    private volatile boolean downloading = false;
    private boolean usingDownloadedWeb = false;
    private long lastCheck = 0;
    private final Handler ui = new Handler(Looper.getMainLooper());

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().setStatusBarColor(0xFF14213D);
        getWindow().setNavigationBarColor(0xFF14213D);

        try {
            android.content.pm.PackageInfo pi = getPackageManager().getPackageInfo(getPackageName(), 0);
            versionCode = PackageInfoCompat.getLongVersionCode(pi);
            versionName = pi.versionName;
        } catch (Exception ignored) { }

        // A web update downloaded under an older app build is older than what this build ships with.
        File stamp = new File(webDir(), "native.txt");
        if (webFile().exists() && !String.valueOf(versionCode).equals(readText(stamp))) {
            webFile().delete();
        }

        web = new WebView(this);
        setContentView(web);

        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setDatabaseEnabled(true);
        s.setAllowFileAccess(false);
        s.setAllowContentAccess(true);

        final WebViewAssetLoader.AssetsPathHandler assets = new WebViewAssetLoader.AssetsPathHandler(this);
        final WebViewAssetLoader loader = new WebViewAssetLoader.Builder()
                .addPathHandler("/assets/", path -> {
                    if ("index.html".equals(path) && webFile().exists()) {
                        try {
                            usingDownloadedWeb = true;
                            return new WebResourceResponse("text/html", "utf-8", new FileInputStream(webFile()));
                        } catch (Exception ignored) { }
                    }
                    if ("index.html".equals(path)) usingDownloadedWeb = false;
                    return assets.handle(path);
                })
                .build();

        web.setWebViewClient(new WebViewClient() {
            @Override
            public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
                return loader.shouldInterceptRequest(request.getUrl());
            }

            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                Uri u = request.getUrl();
                if (HOST.equals(u.getHost())) return false;
                try {
                    startActivity(new Intent(Intent.ACTION_VIEW, u));
                } catch (Exception ignored) { }
                return true;
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                // If a downloaded version fails to start, fall back to the built-in one.
                ui.postDelayed(() -> {
                    if (!pageReady && usingDownloadedWeb) {
                        webFile().delete();
                        web.reload();
                    }
                }, 8000);
            }
        });

        web.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onShowFileChooser(WebView view, ValueCallback<Uri[]> callback, FileChooserParams params) {
                if (fileCallback != null) fileCallback.onReceiveValue(null);
                fileCallback = callback;
                cameraUri = null;

                String accept = String.join(",", params.getAcceptTypes());
                boolean backup = accept.contains("json");

                Intent pick = new Intent(Intent.ACTION_GET_CONTENT);
                pick.addCategory(Intent.CATEGORY_OPENABLE);
                pick.setType("*/*");
                if (!backup) {
                    pick.putExtra(Intent.EXTRA_MIME_TYPES, new String[]{"image/*", "application/pdf"});
                }
                Intent chooser = Intent.createChooser(pick, backup ? "בחירת קובץ גיבוי" : "צילום או בחירת קובץ");

                if (!backup) {
                    try {
                        File photo = new File(getCacheDir(), "camera_" + System.currentTimeMillis() + ".jpg");
                        cameraUri = FileProvider.getUriForFile(MainActivity.this, AUTHORITY, photo);
                        Intent cam = new Intent(MediaStore.ACTION_IMAGE_CAPTURE);
                        cam.putExtra(MediaStore.EXTRA_OUTPUT, cameraUri);
                        cam.addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION | Intent.FLAG_GRANT_READ_URI_PERMISSION);
                        chooser.putExtra(Intent.EXTRA_INITIAL_INTENTS, new Intent[]{cam});
                    } catch (Exception e) {
                        cameraUri = null;
                    }
                }

                try {
                    startActivityForResult(chooser, REQ_FILE);
                } catch (ActivityNotFoundException e) {
                    fileCallback.onReceiveValue(null);
                    fileCallback = null;
                    return false;
                }
                return true;
            }
        });

        web.addJavascriptInterface(new Bridge(), "AndroidBridge");
        web.loadUrl("https://" + HOST + "/assets/index.html");
        checkForUpdates(false);
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (System.currentTimeMillis() - lastCheck > CHECK_EVERY_MS) checkForUpdates(false);
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        if (requestCode != REQ_FILE || fileCallback == null) {
            super.onActivityResult(requestCode, resultCode, data);
            return;
        }
        Uri[] result = null;
        if (resultCode == RESULT_OK) {
            if (data != null && data.getData() != null) {
                result = new Uri[]{data.getData()};
            } else if (data != null && data.getClipData() != null && data.getClipData().getItemCount() > 0) {
                result = new Uri[]{data.getClipData().getItemAt(0).getUri()};
            } else if (cameraUri != null) {
                result = new Uri[]{cameraUri};
            }
        }
        fileCallback.onReceiveValue(result);
        fileCallback = null;
    }

    @Override
    public void onBackPressed() {
        web.evaluateJavascript("window.__appBack ? window.__appBack() : false", value -> {
            if (!"true".equals(value)) exitBack();
        });
    }

    private void exitBack() {
        super.onBackPressed();
    }

    /* ---------------- updates ---------------- */

    private File webDir() {
        File d = new File(getFilesDir(), "web");
        if (!d.exists()) d.mkdirs();
        return d;
    }

    private File webFile() {
        return new File(webDir(), "index.html");
    }

    private String readText(File f) {
        try (InputStream in = new FileInputStream(f)) {
            return new String(readAll(in), StandardCharsets.UTF_8);
        } catch (Exception e) {
            return null;
        }
    }

    private static byte[] readAll(InputStream in) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[16384];
        int n;
        while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        return out.toByteArray();
    }

    private String currentWeb() {
        if (webFile().exists()) return readText(webFile());
        try (InputStream in = getAssets().open("index.html")) {
            return new String(readAll(in), StandardCharsets.UTF_8);
        } catch (Exception e) {
            return "";
        }
    }

    private static String httpGet(String url, String accept) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(10000);
        c.setReadTimeout(20000);
        c.setRequestProperty("Accept", accept);
        c.setRequestProperty("User-Agent", "my-cars-app");
        c.setUseCaches(false);
        try {
            if (c.getResponseCode() != 200) return null;
            try (InputStream in = c.getInputStream()) {
                return new String(readAll(in), StandardCharsets.UTF_8);
            }
        } finally {
            c.disconnect();
        }
    }

    private void notifyWeb(String js) {
        ui.post(() -> web.evaluateJavascript(js, null));
    }

    private void checkForUpdates(boolean manual) {
        lastCheck = System.currentTimeMillis();
        new Thread(() -> {
            boolean any = false;
            boolean reached = false;
            // 1. App screens: fetched straight from the repository, no reinstall needed.
            try {
                String html = httpGet("https://api.github.com/repos/" + REPO + "/contents/index.html?ref=main",
                        "application/vnd.github.raw");
                if (html != null) reached = true;
                if (html != null && html.length() > 10000 && html.contains("</html>") && html.contains("car-manager")
                        && !html.equals(currentWeb())) {
                    File tmp = new File(webDir(), "index.tmp");
                    try (OutputStream o = new FileOutputStream(tmp)) {
                        o.write(html.getBytes(StandardCharsets.UTF_8));
                    }
                    if (tmp.renameTo(webFile())) {
                        try (OutputStream o = new FileOutputStream(new File(webDir(), "native.txt"))) {
                            o.write(String.valueOf(versionCode).getBytes(StandardCharsets.UTF_8));
                        }
                        webUpdateReady = true;
                        any = true;
                        notifyWeb("window.__webUpdateReady && window.__webUpdateReady()");
                    }
                }
            } catch (Exception ignored) { }

            // 2. The app itself: a newer installable build in the latest release.
            try {
                String json = httpGet("https://api.github.com/repos/" + REPO + "/releases/latest",
                        "application/vnd.github+json");
                if (json != null) {
                    reached = true;
                    JSONObject o = new JSONObject(json);
                    String tag = o.getString("tag_name");
                    long n = Long.parseLong(tag.replaceAll(".*\\.", ""));
                    JSONArray a = o.getJSONArray("assets");
                    String url = null;
                    for (int i = 0; i < a.length(); i++) {
                        JSONObject as = a.getJSONObject(i);
                        if (as.getString("name").endsWith(".apk")) url = as.getString("browser_download_url");
                    }
                    if (n > versionCode && url != null) {
                        apkTag = tag;
                        apkUrl = url;
                        any = true;
                        notifyWeb("window.__apkUpdateReady && window.__apkUpdateReady(" + JSONObject.quote(tag) + ")");
                    }
                }
            } catch (Exception ignored) { }

            if (manual && !any) toast(reached ? "יש לך את הגרסה העדכנית" : "אין חיבור לאינטרנט, נסה שוב מאוחר יותר");
        }).start();
    }

    private void downloadAndInstall() {
        if (downloading || apkUrl == null) return;
        if (Build.VERSION.SDK_INT >= 26 && !getPackageManager().canRequestPackageInstalls()) {
            toast("צריך לאשר לאפליקציה להתקין עדכונים. אחרי האישור חוזרים ולוחצים שוב על עדכון");
            try {
                startActivity(new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:" + getPackageName())));
            } catch (Exception ignored) { }
            return;
        }
        downloading = true;
        new Thread(() -> {
            try {
                File dir = new File(getCacheDir(), "shared");
                if (!dir.exists()) dir.mkdirs();
                File apk = new File(dir, "update.apk");
                HttpURLConnection c = (HttpURLConnection) new URL(apkUrl).openConnection();
                c.setInstanceFollowRedirects(true);
                c.setConnectTimeout(15000);
                c.setReadTimeout(30000);
                long total = c.getContentLengthLong();
                try (InputStream in = c.getInputStream(); OutputStream out = new FileOutputStream(apk)) {
                    byte[] buf = new byte[32768];
                    long done = 0;
                    int n, last = -1;
                    while ((n = in.read(buf)) > 0) {
                        out.write(buf, 0, n);
                        done += n;
                        if (total > 0) {
                            int pct = (int) (done * 100 / total);
                            if (pct != last) {
                                last = pct;
                                notifyWeb("window.__apkProgress && window.__apkProgress(" + pct + ")");
                            }
                        }
                    }
                } finally {
                    c.disconnect();
                }
                Uri uri = FileProvider.getUriForFile(this, AUTHORITY, apk);
                Intent i = new Intent(Intent.ACTION_VIEW);
                i.setDataAndType(uri, "application/vnd.android.package-archive");
                i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
                ui.post(() -> startActivity(i));
                notifyWeb("window.__apkProgress && window.__apkProgress(100)");
            } catch (Exception e) {
                toast("הורדת העדכון נכשלה, נסה שוב");
                notifyWeb("window.__apkProgress && window.__apkProgress(-1)");
            } finally {
                downloading = false;
            }
        }).start();
    }

    /* ---------------- helpers ---------------- */

    private void toast(final String msg) {
        runOnUiThread(() -> Toast.makeText(this, msg, Toast.LENGTH_LONG).show());
    }

    private File writeCache(String base64, String name) throws Exception {
        String safe = name.replaceAll("[\\\\/:*?\"<>|]", "_");
        File dir = new File(getCacheDir(), "shared");
        if (!dir.exists()) dir.mkdirs();
        File f = new File(dir, safe);
        try (FileOutputStream out = new FileOutputStream(f)) {
            out.write(Base64.decode(base64, Base64.DEFAULT));
        }
        return f;
    }

    private class Bridge {
        @JavascriptInterface
        public String ready() {
            pageReady = true;
            try {
                JSONObject o = new JSONObject();
                o.put("web", webUpdateReady);
                o.put("apk", apkTag == null ? JSONObject.NULL : apkTag);
                o.put("version", versionName);
                return o.toString();
            } catch (Exception e) {
                return "{}";
            }
        }

        @JavascriptInterface
        public void checkUpdates() {
            ui.post(() -> checkForUpdates(true));
        }

        @JavascriptInterface
        public void installUpdate() {
            ui.post(MainActivity.this::downloadAndInstall);
        }

        @JavascriptInterface
        public void saveFile(String base64, String name, String mime) {
            try {
                if (Build.VERSION.SDK_INT >= 29) {
                    ContentValues cv = new ContentValues();
                    cv.put(MediaStore.Downloads.DISPLAY_NAME, name);
                    cv.put(MediaStore.Downloads.MIME_TYPE, mime);
                    Uri uri = getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv);
                    try (OutputStream out = getContentResolver().openOutputStream(uri)) {
                        out.write(Base64.decode(base64, Base64.DEFAULT));
                    }
                    toast("קובץ הגיבוי נשמר בתיקיית ההורדות");
                } else {
                    shareFile(base64, name, mime);
                }
            } catch (Exception e) {
                toast("השמירה נכשלה");
            }
        }

        @JavascriptInterface
        public void shareFile(String base64, String name, String mime) {
            try {
                File f = writeCache(base64, name);
                Uri uri = FileProvider.getUriForFile(MainActivity.this, AUTHORITY, f);
                Intent send = new Intent(Intent.ACTION_SEND);
                send.setType(mime);
                send.putExtra(Intent.EXTRA_STREAM, uri);
                send.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                startActivity(Intent.createChooser(send, "שליחה או שמירה"));
            } catch (Exception e) {
                toast("השיתוף נכשל");
            }
        }

        @JavascriptInterface
        public void openFile(String base64, String name, String mime) {
            try {
                File f = writeCache(base64, name);
                Uri uri = FileProvider.getUriForFile(MainActivity.this, AUTHORITY, f);
                Intent view = new Intent(Intent.ACTION_VIEW);
                view.setDataAndType(uri, mime);
                view.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                startActivity(view);
            } catch (ActivityNotFoundException e) {
                toast("לא נמצאה בטלפון אפליקציה שפותחת את סוג הקובץ הזה");
            } catch (Exception e) {
                toast("לא הצלחתי לפתוח את הקובץ");
            }
        }
    }
}
