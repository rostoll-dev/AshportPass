package com.rostoll.ashportpda;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.SharedPreferences;
import android.net.Uri;
import android.util.Log;
import android.webkit.JavascriptInterface;
import android.webkit.WebView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Iterator;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class GmBridge {
    private static final String TAG = "AshportPass_JS";

    public interface QuickItemsBridgeListener {
        void onRouteChanged(String url);
        void onInventoryData(String itemsJson);
        void onQuickItemResult(String itemId, boolean ok, String message);
    }

    private final SharedPreferences prefs;
    private final WebView webView;
    private final ExecutorService executor = Executors.newCachedThreadPool();
    private final SecureKeyStore secureKeyStore;
    private volatile String currentUrl = "";
    private volatile QuickItemsBridgeListener quickItemsListener;

    public GmBridge(Context context, WebView webView) {
        this.prefs = context.getSharedPreferences("AshportPDA_GMStorage", Context.MODE_PRIVATE);
        this.webView = webView;
        this.secureKeyStore = new SecureKeyStore(context);
    }

    public void setQuickItemsListener(QuickItemsBridgeListener listener) {
        this.quickItemsListener = listener;
    }

    public void setCurrentUrl(String url) {
        this.currentUrl = url != null ? url : "";
    }

    private boolean isAshportOrigin() {
        String u = currentUrl;
        if (u == null || u.isEmpty()) return false;
        try {
            Uri uri = Uri.parse(u);
            String scheme = uri.getScheme() != null ? uri.getScheme().toLowerCase(Locale.US) : "";
            String host = uri.getHost() != null ? uri.getHost().toLowerCase(Locale.US) : "";
            return "https".equals(scheme) && (host.equals("ashport.net") || host.endsWith(".ashport.net"));
        } catch (Exception e) {
            return false;
        }
    }

    @JavascriptInterface
    public void onRouteChanged(final String url) {
        if (!isAshportOrigin()) return;
        if (url != null && url.startsWith("https://ashport.net")) {
            this.currentUrl = url;
        }
        final QuickItemsBridgeListener l = quickItemsListener;
        if (l != null) {
            webView.post(() -> l.onRouteChanged(url));
        }
    }

    @JavascriptInterface
    public void onInventoryData(final String itemsJson) {
        if (!isAshportOrigin()) return;
        final QuickItemsBridgeListener l = quickItemsListener;
        if (l != null) {
            webView.post(() -> l.onInventoryData(itemsJson));
        }
    }

    @JavascriptInterface
    public void onQuickItemResult(final String itemId, final boolean ok, final String message) {
        if (!isAshportOrigin()) return;
        final QuickItemsBridgeListener l = quickItemsListener;
        if (l != null) {
            webView.post(() -> l.onQuickItemResult(itemId, ok, message));
        }
    }

    @JavascriptInterface
    public String getApiKey() {
        if (!isAshportOrigin()) {
            Log.w(TAG, "Blocked getApiKey() from untrusted origin: " + currentUrl);
            return "";
        }
        return secureKeyStore.getApiKey();
    }

    @JavascriptInterface
    public void setValue(String key, String value) {
        if (!isAshportOrigin()) return;
        prefs.edit().putString(key, value).apply();
    }

    @JavascriptInterface
    public String getValue(String key, String defaultValue) {
        if (!isAshportOrigin()) return defaultValue;
        return prefs.getString(key, defaultValue);
    }

    @JavascriptInterface
    public void deleteValue(String key) {
        if (!isAshportOrigin()) return;
        prefs.edit().remove(key).apply();
    }

    @JavascriptInterface
    public String listValues() {
        if (!isAshportOrigin()) return "[]";
        Map<String, ?> all = prefs.getAll();
        return new JSONArray(all.keySet()).toString();
    }

    @JavascriptInterface
    public void setClipboard(final String text) {
        if (!isAshportOrigin()) return;
        webView.post(() -> {
            ClipboardManager cm = (ClipboardManager) webView.getContext().getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm != null) {
                cm.setPrimaryClip(ClipData.newPlainText("Ashport Pass", text != null ? text : ""));
            }
        });
    }

    @JavascriptInterface
    public void log(String message) {
        Log.d(TAG, message != null ? message : "");
    }

    @JavascriptInterface
    public void showToast(final String message) {
        if (!isAshportOrigin()) return;
        webView.post(() -> android.widget.Toast.makeText(
                webView.getContext(),
                message,
                android.widget.Toast.LENGTH_LONG
        ).show());
    }

    @JavascriptInterface
    public void xmlHttpRequest(final String requestId, final String method, final String urlStr,
                               final String headersJson, final String bodyData) {
        if (!isAshportOrigin()) {
            resolveError(requestId, "Blocked: untrusted origin");
            return;
        }
        if (urlStr == null || !(urlStr.startsWith("https://") || urlStr.startsWith("http://"))) {
            resolveError(requestId, "Blocked: unsupported URL scheme");
            return;
        }

        executor.execute(() -> {
            HttpURLConnection conn = null;
            try {
                URL url = new URL(urlStr);
                conn = (HttpURLConnection) url.openConnection();
                conn.setRequestMethod(method != null ? method.toUpperCase(Locale.US) : "GET");
                conn.setConnectTimeout(15000);
                conn.setReadTimeout(15000);

                if (headersJson != null && !headersJson.isEmpty()) {
                    JSONObject headers = new JSONObject(headersJson);
                    Iterator<String> keys = headers.keys();
                    while (keys.hasNext()) {
                        String k = keys.next();
                        conn.setRequestProperty(k, headers.optString(k));
                    }
                }

                if (bodyData != null && !bodyData.isEmpty() &&
                        ("POST".equalsIgnoreCase(method) || "PUT".equalsIgnoreCase(method) || "PATCH".equalsIgnoreCase(method))) {
                    conn.setDoOutput(true);
                    try (OutputStream os = conn.getOutputStream()) {
                        os.write(bodyData.getBytes(StandardCharsets.UTF_8));
                    }
                }

                int status = conn.getResponseCode();
                InputStream is = (status >= 200 && status < 400) ? conn.getInputStream() : conn.getErrorStream();
                StringBuilder responseText = new StringBuilder();
                if (is != null) {
                    try (BufferedReader br = new BufferedReader(new InputStreamReader(is, StandardCharsets.UTF_8))) {
                        String line;
                        while ((line = br.readLine()) != null) {
                            responseText.append(line).append("\n");
                        }
                    }
                }

                JSONObject result = new JSONObject();
                result.put("status", status);
                result.put("responseText", responseText.toString());
                result.put("finalUrl", conn.getURL().toString());

                final String payload = result.toString();
                webView.post(() -> webView.evaluateJavascript(
                        "window.__gmResolveXhr(" + JSONObject.quote(requestId) + ", true, " + payload + ");", null));

            } catch (Exception e) {
                resolveError(requestId, e.getMessage());
            } finally {
                if (conn != null) conn.disconnect();
            }
        });
    }

    private void resolveError(final String requestId, final String msg) {
        try {
            JSONObject err = new JSONObject();
            err.put("error", msg != null ? msg : "Request error");
            final String payload = err.toString();
            webView.post(() -> webView.evaluateJavascript(
                    "window.__gmResolveXhr(" + JSONObject.quote(requestId) + ", false, " + payload + ");", null));
        } catch (Exception ignored) {}
    }
}
