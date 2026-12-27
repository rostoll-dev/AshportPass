package com.rostoll.ashportpda;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.provider.OpenableColumns;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Spinner;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class MailboxManager {
    private static final String MAILBOX_API_URL = "https://rostollapi.duckdns.org/api/mailbox";
    private static final String APP_PREFS = "AshportPDA_AppPrefs";
    private static final String PREF_SENDER_NAME = "mailbox_sender_name";
    private static final String PREF_SENDER_ID = "mailbox_sender_id";
    private static final int MAX_ATTACHMENT_BYTES = 1500 * 1024; // 1.5 MB raw text -> safely under 2 MB JSON cap

    private static final String[] CATEGORY_LABELS = {
            "💡 Suggestion",
            "🐛 Bug Report",
            "📦 Data / Capture",
            "💬 Message"
    };
    private static final String[] CATEGORY_VALUES = {
            "suggestion",
            "bug",
            "data",
            "message"
    };

    private final Activity activity;
    private final int filePickerRequestCode;
    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    private String pendingAttachmentName = "";
    private String pendingAttachmentText = null;
    private TextView activeAttachmentLabel = null;
    private Button activeClearAttachBtn = null;
    private boolean isSending = false;

    public MailboxManager(Activity activity, int filePickerRequestCode) {
        this.activity = activity;
        this.filePickerRequestCode = filePickerRequestCode;
    }

    public void shutdown() {
        activeAttachmentLabel = null;
        activeClearAttachBtn = null;
        executor.shutdownNow();
    }

    private int getCachedPlayerId() {
        try {
            SharedPreferences timerPrefs = activity.getSharedPreferences(ApiTimerManager.PREFS_CACHE, Context.MODE_PRIVATE);
            String cachedKey = timerPrefs.getString("cached_key_info", null);
            if (cachedKey != null && cachedKey.startsWith("{")) {
                JSONObject obj = new JSONObject(cachedKey);
                int pid = obj.optInt("playerId", 0);
                if (pid > 0) return pid;
            }
        } catch (Exception ignored) {}

        SharedPreferences appPrefs = activity.getSharedPreferences(APP_PREFS, Context.MODE_PRIVATE);
        return appPrefs.getInt(PREF_SENDER_ID, 0);
    }

    private String getCachedPlayerName() {
        try {
            SharedPreferences timerPrefs = activity.getSharedPreferences(ApiTimerManager.PREFS_CACHE, Context.MODE_PRIVATE);
            String cachedName = timerPrefs.getString("cached_player_name", "");
            if (cachedName != null && !cachedName.trim().isEmpty()) {
                return cachedName.trim();
            }
        } catch (Exception ignored) {}

        SharedPreferences appPrefs = activity.getSharedPreferences(APP_PREFS, Context.MODE_PRIVATE);
        return appPrefs.getString(PREF_SENDER_NAME, "");
    }

    public void showMailboxDialog(final String activePageUrl, final String appVersion) {
        pendingAttachmentName = "";
        pendingAttachmentText = null;

        SharedPreferences appPrefs = activity.getSharedPreferences(APP_PREFS, Context.MODE_PRIVATE);
        String savedName = getCachedPlayerName();
        int cachedPlayerId = getCachedPlayerId();

        ScrollView scroll = new ScrollView(activity);
        LinearLayout layout = new LinearLayout(activity);
        layout.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(16);
        layout.setPadding(pad, dp(12), pad, pad);
        layout.setBackgroundColor(Color.parseColor("#162634"));
        scroll.addView(layout);

        TextView intro = new TextView(activity);
        intro.setText("Send suggestions, bug reports, or script/JSON captures straight to Rostoll. Your API key is never included.");
        intro.setTextColor(Color.parseColor("#90a4ae"));
        intro.setTextSize(12f);
        intro.setPadding(0, 0, 0, dp(10));
        layout.addView(intro);

        layout.addView(makeLabel("Category"));
        Spinner categorySpinner = new Spinner(activity);
        ArrayAdapter<String> adapter = new ArrayAdapter<String>(activity, android.R.layout.simple_spinner_item, CATEGORY_LABELS) {
            @Override
            public View getView(int position, View convertView, ViewGroup parent) {
                TextView tv = (TextView) super.getView(position, convertView, parent);
                tv.setTextColor(Color.WHITE);
                tv.setTextSize(14f);
                tv.setPadding(dp(10), dp(8), dp(10), dp(8));
                return tv;
            }

            @Override
            public View getDropDownView(int position, View convertView, ViewGroup parent) {
                TextView tv = (TextView) super.getDropDownView(position, convertView, parent);
                tv.setTextColor(Color.WHITE);
                tv.setBackgroundColor(Color.parseColor("#162634"));
                tv.setTextSize(14f);
                tv.setPadding(dp(12), dp(10), dp(12), dp(10));
                return tv;
            }
        };
        categorySpinner.setAdapter(adapter);
        categorySpinner.setBackground(makeInputBg());
        LinearLayout.LayoutParams spinLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(42));
        spinLp.bottomMargin = dp(10);
        categorySpinner.setLayoutParams(spinLp);
        layout.addView(categorySpinner);

        layout.addView(makeLabel("Your Ashport Name & ID (Optional)"));
        LinearLayout senderRow = new LinearLayout(activity);
        senderRow.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams senderLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        senderLp.bottomMargin = dp(10);
        senderRow.setLayoutParams(senderLp);

        EditText nameInput = makeStyledEditText("Name (optional)", savedName, false);
        LinearLayout.LayoutParams nameLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.4f);
        nameLp.rightMargin = dp(6);
        senderRow.addView(nameInput, nameLp);

        EditText idInput = makeStyledEditText("ID #", cachedPlayerId > 0 ? String.valueOf(cachedPlayerId) : "", false);
        idInput.setInputType(InputType.TYPE_CLASS_NUMBER);
        senderRow.addView(idInput, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 0.8f));
        layout.addView(senderRow);

        layout.addView(makeLabel("Message"));
        EditText messageInput = makeStyledEditText("Describe your idea, bug, or what data you're sharing...", "", true);
        messageInput.setMinLines(4);
        messageInput.setMaxLines(8);
        LinearLayout.LayoutParams msgLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        msgLp.bottomMargin = dp(10);
        layout.addView(messageInput, msgLp);

        CheckBox includeContextCb = new CheckBox(activity);
        includeContextCb.setText("Include app/device info & current page URL");
        includeContextCb.setTextColor(Color.parseColor("#cfd8dc"));
        includeContextCb.setTextSize(12f);
        includeContextCb.setChecked(true);
        layout.addView(includeContextCb);

        if (activePageUrl != null && !activePageUrl.isEmpty()) {
            TextView urlPreview = new TextView(activity);
            urlPreview.setText("Page: " + activePageUrl);
            urlPreview.setTextColor(Color.parseColor("#64b5f6"));
            urlPreview.setTextSize(11f);
            urlPreview.setPadding(dp(4), 0, 0, dp(8));
            layout.addView(urlPreview);
        }

        Button toggleDataBtn = makeSmallButton("📋 + Paste JSON / Text Data (Optional)", "#263c4f");
        LinearLayout.LayoutParams tdLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(36));
        tdLp.topMargin = dp(4);
        tdLp.bottomMargin = dp(8);
        toggleDataBtn.setLayoutParams(tdLp);
        layout.addView(toggleDataBtn);

        EditText dataInput = makeStyledEditText("Paste raw JSON, logs, or capture text here...", "", true);
        dataInput.setMinLines(3);
        dataInput.setMaxLines(6);
        dataInput.setTypeface(Typeface.MONOSPACE);
        dataInput.setTextSize(11f);
        dataInput.setVisibility(View.GONE);
        LinearLayout.LayoutParams dataLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        dataLp.bottomMargin = dp(10);
        layout.addView(dataInput, dataLp);

        toggleDataBtn.setOnClickListener(v -> {
            boolean show = dataInput.getVisibility() != View.VISIBLE;
            dataInput.setVisibility(show ? View.VISIBLE : View.GONE);
            toggleDataBtn.setText(show ? "📋 Hide Pasted Data Box" : "📋 + Paste JSON / Text Data (Optional)");
        });

        LinearLayout attachRow = new LinearLayout(activity);
        attachRow.setOrientation(LinearLayout.HORIZONTAL);
        attachRow.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams arLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        arLp.bottomMargin = dp(6);
        attachRow.setLayoutParams(arLp);

        Button pickFileBtn = makeSmallButton("📎 Attach .json / .txt / .log", "#2b4c65");
        LinearLayout.LayoutParams pfLp = new LinearLayout.LayoutParams(0, dp(38), 1f);
        pfLp.rightMargin = dp(6);
        pickFileBtn.setLayoutParams(pfLp);
        pickFileBtn.setOnClickListener(v -> openFilePicker());
        attachRow.addView(pickFileBtn);

        Button clearAttachBtn = makeSmallButton("✕", "#7f1d1d");
        clearAttachBtn.setLayoutParams(new LinearLayout.LayoutParams(dp(42), dp(38)));
        clearAttachBtn.setVisibility(View.GONE);
        clearAttachBtn.setOnClickListener(v -> {
            pendingAttachmentName = "";
            pendingAttachmentText = null;
            refreshAttachmentUI();
        });
        attachRow.addView(clearAttachBtn);
        layout.addView(attachRow);

        TextView attachLabel = new TextView(activity);
        attachLabel.setText("No file attached (max 1.5 MB text/JSON)");
        attachLabel.setTextColor(Color.parseColor("#78909c"));
        attachLabel.setTextSize(11f);
        attachLabel.setPadding(dp(2), 0, 0, dp(8));
        layout.addView(attachLabel);

        activeAttachmentLabel = attachLabel;
        activeClearAttachBtn = clearAttachBtn;

        TextView statusTv = new TextView(activity);
        statusTv.setTextColor(Color.parseColor("#ffb74d"));
        statusTv.setTextSize(12f);
        statusTv.setVisibility(View.GONE);
        statusTv.setPadding(0, dp(4), 0, dp(4));
        layout.addView(statusTv);

        AlertDialog dialog = new AlertDialog.Builder(activity, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle("📬 Feedback & Data Mailbox")
                .setView(scroll)
                .setPositiveButton("📤 Send", null)
                .setNegativeButton("Cancel", null)
                .create();

        dialog.setOnDismissListener(d -> {
            activeAttachmentLabel = null;
            activeClearAttachBtn = null;
        });

        dialog.setOnShowListener(d -> {
            Button sendBtn = dialog.getButton(AlertDialog.BUTTON_POSITIVE);
            sendBtn.setOnClickListener(v -> {
                if (isSending) return;

                String msg = messageInput.getText().toString().trim();
                String pasted = dataInput.getText().toString().trim();
                if (msg.isEmpty() && pasted.isEmpty() && pendingAttachmentText == null) {
                    statusTv.setText("⚠️ Please enter a message, paste data, or attach a file.");
                    statusTv.setVisibility(View.VISIBLE);
                    return;
                }

                int catIdx = categorySpinner.getSelectedItemPosition();
                String category = (catIdx >= 0 && catIdx < CATEGORY_VALUES.length)
                        ? CATEGORY_VALUES[catIdx] : "suggestion";
                String senderName = nameInput.getText().toString().trim();
                String rawId = idInput.getText().toString().trim();
                int senderId = 0;
                if (!rawId.isEmpty()) {
                    try {
                        senderId = Integer.parseInt(rawId);
                    } catch (NumberFormatException ignored) {}
                }

                // Remember sender name/ID locally for convenience
                SharedPreferences.Editor ed = appPrefs.edit().putString(PREF_SENDER_NAME, senderName);
                if (senderId > 0) ed.putInt(PREF_SENDER_ID, senderId);
                ed.apply();

                final JSONObject body = new JSONObject();
                try {
                    body.put("source", "ashportpass");
                    body.put("category", category);
                    if (senderId > 0) body.put("sender_id", senderId);
                    if (!senderName.isEmpty()) body.put("sender_name", senderName);
                    body.put("message", msg);
                    if (includeContextCb.isChecked()) {
                        if (activePageUrl != null && !activePageUrl.isEmpty()) {
                            body.put("page_url", activePageUrl);
                        }
                        JSONObject dev = new JSONObject();
                        dev.put("app_version", appVersion != null ? appVersion : "unknown");
                        dev.put("android_version", Build.VERSION.RELEASE + " (API " + Build.VERSION.SDK_INT + ")");
                        dev.put("device_model", Build.MANUFACTURER + " " + Build.MODEL);
                        body.put("device_info", dev);
                    }
                    if (!pasted.isEmpty()) {
                        body.put("data_text", pasted);
                    }
                    if (pendingAttachmentText != null && !pendingAttachmentText.isEmpty()) {
                        JSONObject att = new JSONObject();
                        att.put("name", pendingAttachmentName.isEmpty() ? "attachment.txt" : pendingAttachmentName);
                        att.put("content", pendingAttachmentText);
                        body.put("attachment", att);
                    }
                } catch (Exception e) {
                    statusTv.setText("⚠️ Failed to build request payload.");
                    statusTv.setVisibility(View.VISIBLE);
                    return;
                }

                isSending = true;
                sendBtn.setEnabled(false);
                sendBtn.setText("⏳ Sending...");
                statusTv.setTextColor(Color.parseColor("#90caf9"));
                statusTv.setText("Uploading securely to Rostoll...");
                statusTv.setVisibility(View.VISIBLE);

                executor.execute(() -> {
                    HttpURLConnection conn = null;
                    try {
                        byte[] payloadBytes = body.toString().getBytes(StandardCharsets.UTF_8);
                        if (payloadBytes.length > 1950 * 1024) {
                            throw new Exception("Total upload exceeds 2 MB limit.");
                        }

                        URL url = new URL(MAILBOX_API_URL);
                        conn = (HttpURLConnection) url.openConnection();
                        conn.setRequestMethod("POST");
                        conn.setDoOutput(true);
                        conn.setConnectTimeout(15000);
                        conn.setReadTimeout(20000);
                        conn.setRequestProperty("Content-Type", "application/json; charset=UTF-8");
                        conn.setRequestProperty("Accept", "application/json");
                        conn.setFixedLengthStreamingMode(payloadBytes.length);

                        try (OutputStream os = conn.getOutputStream()) {
                            os.write(payloadBytes);
                        }

                        int code = conn.getResponseCode();
                        InputStream is = (code >= 200 && code < 400) ? conn.getInputStream() : conn.getErrorStream();
                        StringBuilder sb = new StringBuilder();
                        if (is != null) {
                            try (BufferedReader br = new BufferedReader(new InputStreamReader(is, StandardCharsets.UTF_8))) {
                                String line;
                                while ((line = br.readLine()) != null) sb.append(line);
                            }
                        }
                        JSONObject resp = sb.toString().trim().startsWith("{")
                                ? new JSONObject(sb.toString().trim()) : new JSONObject();

                        if (code >= 200 && code < 300 && resp.optBoolean("ok", false)) {
                            final int ticketId = resp.optInt("ticket_id", 0);
                            mainHandler.post(() -> {
                                isSending = false;
                                if (dialog.isShowing()) dialog.dismiss();
                                Toast.makeText(activity,
                                        ticketId > 0 ? "✅ Sent! Ticket #" + ticketId : "✅ Sent to Rostoll!",
                                        Toast.LENGTH_LONG).show();
                            });
                        } else {
                            String errMsg = resp.optString("error", "HTTP " + code);
                            throw new Exception(errMsg);
                        }
                    } catch (Exception e) {
                        final String err = e.getMessage() != null ? e.getMessage() : "Network error";
                        mainHandler.post(() -> {
                            isSending = false;
                            if (dialog.isShowing()) {
                                sendBtn.setEnabled(true);
                                sendBtn.setText("📤 Send");
                                statusTv.setTextColor(Color.parseColor("#ff8a80"));
                                statusTv.setText("⚠️ " + err);
                                statusTv.setVisibility(View.VISIBLE);
                            }
                        });
                    } finally {
                        if (conn != null) conn.disconnect();
                    }
                });
            });
        });

        dialog.show();
    }

    @SuppressWarnings("deprecation")
    private void openFilePicker() {
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("*/*");
        try {
            activity.startActivityForResult(intent, filePickerRequestCode);
        } catch (Exception e) {
            Intent fallback = new Intent(Intent.ACTION_GET_CONTENT);
            fallback.addCategory(Intent.CATEGORY_OPENABLE);
            fallback.setType("*/*");
            try {
                activity.startActivityForResult(Intent.createChooser(fallback, "Attach text/JSON file"), filePickerRequestCode);
            } catch (Exception ex) {
                Toast.makeText(activity, "Could not open file picker", Toast.LENGTH_SHORT).show();
            }
        }
    }

    public void handleFilePickerResult(int resultCode, Intent data) {
        if (resultCode != Activity.RESULT_OK || data == null || data.getData() == null) return;
        final Uri uri = data.getData();

        if (activeAttachmentLabel != null) {
            activeAttachmentLabel.setText("⏳ Reading attachment...");
            activeAttachmentLabel.setTextColor(Color.parseColor("#90caf9"));
        }

        executor.execute(() -> {
            try {
                String name = resolveDisplayName(uri);
                byte[] bytes = readUriBytesBounded(uri, MAX_ATTACHMENT_BYTES);
                if (bytes == null) {
                    throw new Exception("File is larger than 1.5 MB limit.");
                }
                if (bytes.length == 0) {
                    throw new Exception("Selected file is empty.");
                }
                for (int i = 0; i < Math.min(bytes.length, 4096); i++) {
                    if (bytes[i] == 0) {
                        throw new Exception("Only text/JSON/log files are supported.");
                    }
                }
                final String content = new String(bytes, StandardCharsets.UTF_8);
                final String finalName = name;
                mainHandler.post(() -> {
                    pendingAttachmentName = finalName;
                    pendingAttachmentText = content;
                    refreshAttachmentUI();
                });
            } catch (Exception e) {
                final String msg = e.getMessage() != null ? e.getMessage() : "Could not read file";
                mainHandler.post(() -> {
                    pendingAttachmentName = "";
                    pendingAttachmentText = null;
                    refreshAttachmentUI();
                    Toast.makeText(activity, "⚠️ " + msg, Toast.LENGTH_LONG).show();
                });
            }
        });
    }

    private void refreshAttachmentUI() {
        if (activeAttachmentLabel == null) return;
        if (pendingAttachmentText != null && !pendingAttachmentText.isEmpty()) {
            double kb = pendingAttachmentText.getBytes(StandardCharsets.UTF_8).length / 1024.0;
            activeAttachmentLabel.setText(String.format(Locale.US, "📎 %s (%.1f KB)", pendingAttachmentName, kb));
            activeAttachmentLabel.setTextColor(Color.parseColor("#69f0ae"));
            if (activeClearAttachBtn != null) activeClearAttachBtn.setVisibility(View.VISIBLE);
        } else {
            activeAttachmentLabel.setText("No file attached (max 1.5 MB text/JSON)");
            activeAttachmentLabel.setTextColor(Color.parseColor("#78909c"));
            if (activeClearAttachBtn != null) activeClearAttachBtn.setVisibility(View.GONE);
        }
    }

    private String resolveDisplayName(Uri uri) {
        String name = "attachment.txt";
        Cursor cursor = null;
        try {
            cursor = activity.getContentResolver().query(uri, null, null, null, null);
            if (cursor != null && cursor.moveToFirst()) {
                int idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                if (idx >= 0) {
                    String found = cursor.getString(idx);
                    if (found != null && !found.trim().isEmpty()) name = found.trim();
                }
            }
        } catch (Exception ignored) {
        } finally {
            if (cursor != null) cursor.close();
        }
        return name;
    }

    private byte[] readUriBytesBounded(Uri uri, int maxBytes) throws Exception {
        try (InputStream is = activity.getContentResolver().openInputStream(uri);
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            if (is == null) throw new Exception("Unable to open selected file.");
            byte[] buf = new byte[8192];
            int total = 0;
            int n;
            while ((n = is.read(buf)) != -1) {
                total += n;
                if (total > maxBytes) return null;
                out.write(buf, 0, n);
            }
            return out.toByteArray();
        }
    }

    private TextView makeLabel(String text) {
        TextView tv = new TextView(activity);
        tv.setText(text);
        tv.setTextColor(Color.parseColor("#f2851d"));
        tv.setTextSize(11f);
        tv.setTypeface(Typeface.DEFAULT_BOLD);
        tv.setPadding(0, dp(2), 0, dp(4));
        return tv;
    }

    private EditText makeStyledEditText(String hint, String initial, boolean multiline) {
        EditText et = new EditText(activity);
        et.setHint(hint);
        et.setText(initial);
        et.setTextColor(Color.WHITE);
        et.setHintTextColor(Color.parseColor("#607d8b"));
        et.setTextSize(13f);
        et.setPadding(dp(10), dp(8), dp(10), dp(8));
        et.setBackground(makeInputBg());
        if (multiline) {
            et.setGravity(Gravity.TOP | Gravity.START);
            et.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        } else {
            et.setSingleLine(true);
        }
        return et;
    }

    private GradientDrawable makeInputBg() {
        GradientDrawable gd = new GradientDrawable();
        gd.setColor(Color.parseColor("#0d1822"));
        gd.setStroke(dp(1), Color.parseColor("#3a556a"));
        gd.setCornerRadius(dp(6));
        return gd;
    }

    private Button makeSmallButton(String label, String colorHex) {
        Button btn = new Button(activity);
        btn.setText(label);
        btn.setTextColor(Color.WHITE);
        btn.setAllCaps(false);
        btn.setTextSize(12f);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(Color.parseColor(colorHex));
        bg.setCornerRadius(dp(6));
        btn.setBackground(bg);
        return btn;
    }

    private int dp(int val) {
        return Math.round(val * activity.getResources().getDisplayMetrics().density);
    }
}
