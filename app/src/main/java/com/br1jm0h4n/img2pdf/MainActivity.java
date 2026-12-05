package com.br1jm0h4n.img2pdf;

import android.content.ClipData;
import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.view.ContextThemeWrapper;
import android.webkit.JavascriptInterface;
import android.webkit.WebView;

import android.app.DownloadManager;
import android.content.ContentValues;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.MediaStore;
import android.provider.OpenableColumns;
import android.database.Cursor;
import android.util.Base64;
import android.webkit.CookieManager;
import android.webkit.URLUtil;
import android.widget.Toast;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import org.json.JSONArray;
import org.json.JSONObject;

import com.getcapacitor.BridgeActivity;
import com.google.android.material.color.DynamicColors;
import com.google.android.material.color.MaterialColors;
import com.google.android.material.R;

public class MainActivity extends BridgeActivity {
    private Context dynamicColorContext;


    @Override
    public void onCreate(Bundle savedInstanceState) {

        super.onCreate(savedInstanceState);

        Context materialContext =
            new ContextThemeWrapper(
                this,
                R.style.Theme_Material3_DayNight_NoActionBar
            );

        /*
         * Apply Android 12+ dynamic colors ONLY to this
         * temporary palette context.
         */
        dynamicColorContext =
            DynamicColors.wrapContextIfAvailable(
                materialContext
            );


        /*
         * Expose the resolved Material palette to JavaScript.
         */
        WebView webView = bridge.getWebView();

        webView.addJavascriptInterface(
            new DynamicColorJavascriptInterface(),
            "DynamicColorBridge"
        );
        webView.setVerticalScrollBarEnabled(false);

        webViewUserAgent = webView.getSettings().getUserAgentString();

        webView.addJavascriptInterface(
            new DownloadJavascriptInterface(),
            "AndroidDownloadBridge"
        );

        webView.setDownloadListener(
            (url, userAgent, contentDisposition, mimetype, contentLength) ->
                handleDownloadStart(url, userAgent, contentDisposition, mimetype)
        );

        webView.addJavascriptInterface(
            new ShareJavascriptInterface(),
            "AndroidShareBridge"
        );

        handleShareIntent(getIntent());
    }


    /* ============================================================
     * SHARE-SHEET SUPPORT (receive images from other apps)
     * ============================================================ */

    private static final String EXTRA_SHARE_HANDLED = "img2pdf_share_handled";
    private final Object shareLock = new Object();
    private String pendingShareJson = null;

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleShareIntent(intent);
    }

    private File sharedDir() {
        return new File(getCacheDir(), "shared");
    }

    @SuppressWarnings("deprecation")
    private List<Uri> extractShareUris(Intent intent) {
        List<Uri> uris = new ArrayList<>();
        String action = intent.getAction();

        if (Intent.ACTION_SEND.equals(action)) {
            Uri u = Build.VERSION.SDK_INT >= 33
                ? intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri.class)
                : (Uri) intent.getParcelableExtra(Intent.EXTRA_STREAM);
            if (u != null) uris.add(u);
        } else if (Intent.ACTION_SEND_MULTIPLE.equals(action)) {
            List<Uri> list = Build.VERSION.SDK_INT >= 33
                ? intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri.class)
                : intent.<Uri>getParcelableArrayListExtra(Intent.EXTRA_STREAM);
            if (list != null) uris.addAll(list);
        }

        /* Some apps only fill ClipData. */
        if (uris.isEmpty()) {
            ClipData clip = intent.getClipData();
            if (clip != null) {
                for (int i = 0; i < clip.getItemCount(); i++) {
                    Uri u = clip.getItemAt(i).getUri();
                    if (u != null) uris.add(u);
                }
            }
        }
        return uris;
    }

    private String queryDisplayName(Uri uri) {
        try (Cursor c = getContentResolver().query(
                uri, new String[] { OpenableColumns.DISPLAY_NAME }, null, null, null)) {
            if (c != null && c.moveToFirst()) {
                String n = c.getString(0);
                if (n != null && !n.isEmpty()) return n;
            }
        } catch (Exception ignored) {}
        String last = uri.getLastPathSegment();
        return last != null ? last : "image";
    }

    private void handleShareIntent(Intent intent) {
        if (intent == null) return;
        String action = intent.getAction();
        if (!Intent.ACTION_SEND.equals(action)
                && !Intent.ACTION_SEND_MULTIPLE.equals(action)) return;

        /* Don't re-import the same share if the activity is recreated. */
        if (intent.getBooleanExtra(EXTRA_SHARE_HANDLED, false)) return;
        intent.putExtra(EXTRA_SHARE_HANDLED, true);

        final List<Uri> uris = extractShareUris(intent);
        if (uris.isEmpty()) return;

        /* Copy off the UI thread; big photos take a moment. */
        new Thread(() -> {
            File dir = sharedDir();
            File[] old = dir.listFiles();
            if (old != null) for (File f : old) f.delete();
            dir.mkdirs();

            JSONArray arr = new JSONArray();
            for (int i = 0; i < uris.size(); i++) {
                Uri uri = uris.get(i);
                try {
                    String mime = getContentResolver().getType(uri);
                    if (mime != null && !mime.startsWith("image/")) continue;

                    String name = sanitizeFileName(queryDisplayName(uri));
                    File out = new File(dir, (i + 1) + "_" + name);

                    try (InputStream in = getContentResolver().openInputStream(uri);
                         FileOutputStream fos = new FileOutputStream(out)) {
                        if (in == null) continue;
                        byte[] buf = new byte[64 * 1024];
                        int n;
                        while ((n = in.read(buf)) > 0) fos.write(buf, 0, n);
                    }

                    JSONObject o = new JSONObject();
                    o.put("name", name);
                    o.put("path", out.getAbsolutePath());
                    o.put("mime", mime == null ? "" : mime);
                    arr.put(o);
                } catch (Exception e) {
                    toast("Could not read a shared image");
                }
            }

            if (arr.length() == 0) return;

            synchronized (shareLock) {
                pendingShareJson = arr.toString();
            }
            runOnUiThread(() -> bridge.getWebView().evaluateJavascript(
                "window.__checkShared && window.__checkShared();", null));
        }).start();
    }

    private class ShareJavascriptInterface {

        @JavascriptInterface
        public String consumePending() {
            synchronized (shareLock) {
                String json = pendingShareJson;
                pendingShareJson = null;
                return json == null ? "[]" : json;
            }
        }

        /* Delete one imported temp file once JS has loaded it. */
        @JavascriptInterface
        public void deleteShared(String path) {
            try {
                File f = new File(path).getCanonicalFile();
                File dir = sharedDir().getCanonicalFile();
                if (f.getParentFile() != null && f.getParentFile().equals(dir)) f.delete();
            } catch (Exception ignored) {}
        }
    }


    /* ============================================================
     * DOWNLOAD SUPPORT
     * ============================================================ */

    private String webViewUserAgent;

    private static class PendingFile {
        OutputStream out;
        Uri uri;
        File file;
        String name;
    }

    private final Map<String, PendingFile> pendingFiles = new HashMap<>();


    private void toast(final String message) {
        runOnUiThread(() ->
            Toast.makeText(MainActivity.this, message, Toast.LENGTH_SHORT).show()
        );
    }


    private String sanitizeFileName(String name) {
        if (name == null) name = "";
        name = name.replaceAll("[/:*?<>|\"]", "_").trim();
        while (name.startsWith(".")) name = name.substring(1);
        if (name.isEmpty()) name = "download-" + System.currentTimeMillis();
        return name;
    }


    private File uniqueFile(File dir, String name) {
        File file = new File(dir, name);
        if (!file.exists()) return file;

        int dot = name.lastIndexOf('.');
        String base = dot > 0 ? name.substring(0, dot) : name;
        String ext = dot > 0 ? name.substring(dot) : "";

        int i = 1;
        while (file.exists()) {
            file = new File(dir, base + " (" + i + ")" + ext);
            i++;
        }
        return file;
    }


    private boolean isSameOrigin(String url) {
        try {
            String host = Uri.parse(url).getHost();
            if (host == null) return false;
            if ("localhost".equalsIgnoreCase(host)) return true;

            String current = bridge.getWebView().getUrl();
            return current != null
                && host.equalsIgnoreCase(Uri.parse(current).getHost());
        } catch (Exception e) {
            return false;
        }
    }


    /* Remote http(s) files: hand off to Android DownloadManager. */
    private void enqueueDownload(
        String url,
        String userAgent,
        String contentDisposition,
        String mimetype,
        String filenameHint
    ) {
        try {
            String name = (filenameHint != null && !filenameHint.isEmpty())
                ? filenameHint
                : URLUtil.guessFileName(url, contentDisposition, mimetype);
            name = sanitizeFileName(name);

            DownloadManager.Request request =
                new DownloadManager.Request(Uri.parse(url));

            if (mimetype != null && !mimetype.isEmpty()) {
                request.setMimeType(mimetype);
            }

            String cookie = CookieManager.getInstance().getCookie(url);
            if (cookie != null) request.addRequestHeader("Cookie", cookie);

            String ua = userAgent != null ? userAgent : webViewUserAgent;
            if (ua != null) request.addRequestHeader("User-Agent", ua);

            request.setNotificationVisibility(
                DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED
            );
            request.setDestinationInExternalPublicDir(
                Environment.DIRECTORY_DOWNLOADS,
                name
            );

            DownloadManager dm =
                (DownloadManager) getSystemService(Context.DOWNLOAD_SERVICE);
            dm.enqueue(request);

            toast("Downloading: " + name);

        } catch (Exception e) {
            toast("Download failed: " + e.getMessage());
        }
    }


    /*
     * Catch-all: WebView calls this for every navigation or media
     * action that turns into a download (buttons that set
     * location.href, form submits, window.open, video element
     * download button, Content-Disposition: attachment, ...).
     */
    private void handleDownloadStart(
        String url,
        String userAgent,
        String contentDisposition,
        String mimetype
    ) {
        if (url == null) return;

        boolean hasDisposition =
            contentDisposition != null && !contentDisposition.isEmpty();

        if (url.startsWith("blob:") || url.startsWith("data:") || isSameOrigin(url)) {

            /* Only the page itself can read these, so let JS do it. */
            String hint = "";
            if (hasDisposition || (!url.startsWith("blob:") && !url.startsWith("data:"))) {
                hint = URLUtil.guessFileName(url, contentDisposition, mimetype);
            }

            final String js =
                "window.__bridgeDownloadUrl && window.__bridgeDownloadUrl("
                + JSONObject.quote(url) + ","
                + JSONObject.quote(hint) + ","
                + JSONObject.quote(mimetype == null ? "" : mimetype)
                + ");";

            runOnUiThread(() -> bridge.getWebView().evaluateJavascript(js, null));

        } else if (url.startsWith("http://") || url.startsWith("https://")) {

            enqueueDownload(url, userAgent, contentDisposition, mimetype, null);

        } else {
            toast("Unsupported download link");
        }
    }


    /* Chunked file writer + DownloadManager access for JavaScript. */
    private class DownloadJavascriptInterface {

        @JavascriptInterface
        public String beginSave(String filename, String mime) {
            try {
                String safeName = sanitizeFileName(filename);
                if (mime == null || mime.isEmpty()) mime = "application/octet-stream";

                PendingFile pf = new PendingFile();
                pf.name = safeName;

                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {

                    ContentValues values = new ContentValues();
                    values.put(MediaStore.MediaColumns.DISPLAY_NAME, safeName);
                    values.put(MediaStore.MediaColumns.MIME_TYPE, mime);
                    values.put(
                        MediaStore.MediaColumns.RELATIVE_PATH,
                        Environment.DIRECTORY_DOWNLOADS
                    );
                    values.put(MediaStore.MediaColumns.IS_PENDING, 1);

                    Uri uri = getContentResolver().insert(
                        MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                        values
                    );
                    if (uri == null) return null;

                    pf.uri = uri;
                    pf.out = getContentResolver().openOutputStream(uri);

                } else {

                    File dir = Environment.getExternalStoragePublicDirectory(
                        Environment.DIRECTORY_DOWNLOADS
                    );
                    File file;
                    OutputStream out;

                    try {
                        if (!dir.exists()) dir.mkdirs();
                        file = uniqueFile(dir, safeName);
                        out = new FileOutputStream(file);
                    } catch (Exception e) {
                        /* No storage permission: use app-specific folder. */
                        dir = getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS);
                        file = uniqueFile(dir, safeName);
                        out = new FileOutputStream(file);
                    }

                    pf.file = file;
                    pf.out = out;
                }

                if (pf.out == null) return null;

                String id = UUID.randomUUID().toString();
                synchronized (pendingFiles) {
                    pendingFiles.put(id, pf);
                }
                return id;

            } catch (Exception e) {
                return null;
            }
        }


        @JavascriptInterface
        public boolean appendChunk(String id, String base64) {
            PendingFile pf;
            synchronized (pendingFiles) {
                pf = pendingFiles.get(id);
            }
            if (pf == null) return false;

            try {
                pf.out.write(Base64.decode(base64, Base64.DEFAULT));
                return true;
            } catch (Exception e) {
                return false;
            }
        }


        @JavascriptInterface
        public boolean finishSave(String id) {
            PendingFile pf;
            synchronized (pendingFiles) {
                pf = pendingFiles.remove(id);
            }
            if (pf == null) return false;

            try {
                pf.out.flush();
                pf.out.close();

                if (pf.uri != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    ContentValues values = new ContentValues();
                    values.put(MediaStore.MediaColumns.IS_PENDING, 0);
                    getContentResolver().update(pf.uri, values, null, null);
                }

                toast("Saved to Downloads: " + pf.name);
                return true;

            } catch (Exception e) {
                toast("Failed to save file: " + e.getMessage());
                return false;
            }
        }


        @JavascriptInterface
        public void abortSave(String id) {
            PendingFile pf;
            synchronized (pendingFiles) {
                pf = pendingFiles.remove(id);
            }
            if (pf == null) return;

            try { pf.out.close(); } catch (Exception ignored) {}

            try {
                if (pf.uri != null) getContentResolver().delete(pf.uri, null, null);
                if (pf.file != null) pf.file.delete();
            } catch (Exception ignored) {}
        }


        @JavascriptInterface
        public void downloadUrl(String url, String filename, String mime) {
            enqueueDownload(url, null, null, mime, filename);
        }


        @JavascriptInterface
        public void toast(String message) {
            MainActivity.this.toast(message);
        }
    }


    private class DynamicColorJavascriptInterface {

        @JavascriptInterface
        public String getPalette() {
            return buildPaletteJson();
        }
    }


    /*
     * Resolve colors from the isolated dynamic Material
     * context rather than the Activity.
     */
    private int resolveColor(int attr, int fallback) {

        return MaterialColors.getColor(
            dynamicColorContext,
            attr,
            fallback
        );
    }


    private String hex(int color) {

        return String.format(
            "#%06X",
            0xFFFFFF & color
        );
    }


    private String buildPaletteJson() {

        int[][] palette = {

            { R.attr.colorPrimary,                 0 },
            { R.attr.colorOnPrimary,               0 },
            { R.attr.colorPrimaryContainer,       0 },
            { R.attr.colorOnPrimaryContainer,     0 },

            { R.attr.colorSecondary,               0 },
            { R.attr.colorOnSecondary,             0 },
            { R.attr.colorSecondaryContainer,      0 },
            { R.attr.colorOnSecondaryContainer,    0 },

            { R.attr.colorTertiary,                 0 },
            { R.attr.colorOnTertiary,               0 },
            { R.attr.colorTertiaryContainer,       0 },
            { R.attr.colorOnTertiaryContainer,     0 },

            { R.attr.colorError,                    0 },
            { R.attr.colorOnError,                  0 },
            { R.attr.colorErrorContainer,           0 },
            { R.attr.colorOnErrorContainer,         0 },

            { R.attr.colorSurface,                  0 },
            { R.attr.colorOnSurface,                0 },
            { R.attr.colorSurfaceVariant,          0 },
            { R.attr.colorOnSurfaceVariant,        0 },

            { R.attr.colorSurfaceContainerLowest,   0 },
            { R.attr.colorSurfaceContainerLow,     0 },
            { R.attr.colorSurfaceContainer,         0 },
            { R.attr.colorSurfaceContainerHigh,    0 },
            { R.attr.colorSurfaceContainerHighest, 0 },

            { R.attr.colorSurfaceDim,               0 },
            { R.attr.colorSurfaceBright,            0 },

            { R.attr.colorOutline,                  0 },
            { R.attr.colorOutlineVariant,           0 }
        };


        String[] keys = {

            "primary",
            "onPrimary",
            "primaryContainer",
            "onPrimaryContainer",

            "secondary",
            "onSecondary",
            "secondaryContainer",
            "onSecondaryContainer",

            "tertiary",
            "onTertiary",
            "tertiaryContainer",
            "onTertiaryContainer",

            "error",
            "onError",
            "errorContainer",
            "onErrorContainer",

            "surface",
            "onSurface",
            "surfaceVariant",
            "onSurfaceVariant",

            "surfaceContainerLowest",
            "surfaceContainerLow",
            "surfaceContainer",
            "surfaceContainerHigh",
            "surfaceContainerHighest",

            "surfaceDim",
            "surfaceBright",

            "outline",
            "outlineVariant"
        };


        StringBuilder sb =
            new StringBuilder("{");


        for (int i = 0; i < palette.length; i++) {

            int color = resolveColor(
                palette[i][0],
                0xFF6750A4
            );


            sb.append("\"")
              .append(keys[i])
              .append("\":\"")
              .append(hex(color))
              .append("\"");


            if (i < palette.length - 1) {
                sb.append(",");
            }
        }


        sb.append("}");

        return sb.toString();
    }
}
