package com.rostoll.ashportpda;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class ScriptManager {
    public static class UserScript {
        public String id;
        public String name;
        public String description;
        public String runAt;
        public String matchPattern;
        public List<String> matchPatterns = new ArrayList<>();
        public String code;
        public boolean enabled;
    }

    private static class PendingUpdate {
        final String scriptId;
        final String scriptName;
        final String localVersion;
        final String remoteVersion;
        final String downloadUrl;

        PendingUpdate(String scriptId, String scriptName, String localVersion, String remoteVersion, String downloadUrl) {
            this.scriptId = scriptId;
            this.scriptName = scriptName;
            this.localVersion = localVersion;
            this.remoteVersion = remoteVersion;
            this.downloadUrl = downloadUrl;
        }
    }

    public interface OnScriptsChangedListener {
        void onScriptsChanged();
    }

    private final Activity activity;
    private final SharedPreferences prefs;
    private static final String KEY_LAST_UPDATE_CHECK = "last_script_update_check_ms";
    private static final String KEY_PENDING_UPDATES = "pending_updates_json";
    private static final long UPDATE_CHECK_INTERVAL_MS = 12L * 60L * 60L * 1000L;

    private final OnScriptsChangedListener listener;
    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private final AtomicBoolean isCheckingUpdates = new AtomicBoolean(false);
    private final AtomicBoolean isInstallingUpdates = new AtomicBoolean(false);

    public ScriptManager(Activity activity, OnScriptsChangedListener listener) {
        this.activity = activity;
        this.prefs = activity.getSharedPreferences("AshportPDA_UserScripts", Context.MODE_PRIVATE);
        this.listener = listener;
        seedBundledAssetsIfNeeded();
    }

    private void seedBundledAssetsIfNeeded() {
        if (prefs.getBoolean("bundled_seeded_v1", false)) return;
        try {
            JSONArray arr = getScriptsJson();
            String[] files = activity.getAssets().list("scripts");
            if (files != null) {
                Arrays.sort(files);
                for (String filename : files) {
                    if (!filename.endsWith(".js")) continue;
                    String code = readAsset("scripts/" + filename);
                    if (!code.isEmpty()) {
                        arr.put(createScriptJson(UUID.randomUUID().toString(), filename, code, true));
                    }
                }
            }
            prefs.edit()
                    .putString("scripts_list", arr.toString())
                    .putBoolean("bundled_seeded_v1", true)
                    .apply();
        } catch (Exception ignored) {}
    }

    private String readAsset(String path) {
        StringBuilder sb = new StringBuilder();
        try (InputStream is = activity.getAssets().open(path);
             BufferedReader br = new BufferedReader(new InputStreamReader(is, StandardCharsets.UTF_8))) {
            String line;
            while ((line = br.readLine()) != null) sb.append(line).append("\n");
        } catch (Exception ignored) {}
        return sb.toString();
    }

    private JSONObject createScriptJson(String id, String fallbackName, String code, boolean enabled) throws Exception {
        String name = extractMeta(code, "name", fallbackName);
        String desc = extractMeta(code, "description", "Custom Ashport userscript");
        String runAt = extractMeta(code, "run-at", "document-end");
        List<String> matches = extractMatchPatterns(code);
        JSONArray matchesArr = new JSONArray();
        for (String m : matches) matchesArr.put(m);

        return new JSONObject()
                .put("id", id)
                .put("name", name)
                .put("description", desc)
                .put("runAt", runAt)
                .put("match", matches.get(0))
                .put("matches", matchesArr)
                .put("code", code)
                .put("enabled", enabled);
    }

    private String extractMeta(String code, String key, String fallback) {
        Pattern p = Pattern.compile("(?m)^\\s*//\\s*@" + Pattern.quote(key) + "\\s+(.+)$");
        Matcher m = p.matcher(code);
        if (m.find() && m.group(1) != null) {
            return m.group(1).trim();
        }
        return fallback;
    }

    private List<String> extractMetaAll(String code, String key) {
        List<String> out = new ArrayList<>();
        Pattern p = Pattern.compile("(?m)^\\s*//\\s*@" + Pattern.quote(key) + "\\s+(.+)$");
        Matcher m = p.matcher(code);
        while (m.find()) {
            String val = m.group(1);
            if (val != null) {
                String trimmed = val.trim();
                if (!trimmed.isEmpty() && !out.contains(trimmed)) {
                    out.add(trimmed);
                }
            }
        }
        return out;
    }

    private List<String> extractMatchPatterns(String code) {
        List<String> patterns = extractMetaAll(code, "match");
        for (String inc : extractMetaAll(code, "include")) {
            if (!patterns.contains(inc)) patterns.add(inc);
        }
        if (patterns.isEmpty()) {
            patterns.add("*://*.ashport.net/*");
        }
        return patterns;
    }

    private JSONArray getScriptsJson() {
        try {
            return new JSONArray(prefs.getString("scripts_list", "[]"));
        } catch (Exception e) {
            return new JSONArray();
        }
    }

    private void saveScriptsJson(JSONArray arr) {
        prefs.edit().putString("scripts_list", arr.toString()).apply();
        if (listener != null) listener.onScriptsChanged();
    }

    private JSONObject getPendingUpdatesJson() {
        try {
            return new JSONObject(prefs.getString(KEY_PENDING_UPDATES, "{}"));
        } catch (Exception e) {
            return new JSONObject();
        }
    }

    private void savePendingUpdatesJson(JSONObject obj) {
        prefs.edit().putString(KEY_PENDING_UPDATES, obj.toString()).apply();
    }

    private void clearPendingUpdate(String scriptId) {
        if (scriptId == null) return;
        JSONObject pending = getPendingUpdatesJson();
        if (pending.has(scriptId)) {
            pending.remove(scriptId);
            savePendingUpdatesJson(pending);
        }
    }

    private PendingUpdate getPendingForScript(UserScript script, JSONObject pendingJson) {
        if (script == null || pendingJson == null || !pendingJson.has(script.id)) return null;
        JSONObject p = pendingJson.optJSONObject(script.id);
        if (p == null) return null;
        String remoteVer = p.optString("version", "").trim();
        String url = p.optString("url", "").trim();
        String localVer = extractMeta(script.code, "version", "");
        if (remoteVer.isEmpty() || url.isEmpty() || !isNewerVersion(remoteVer, localVer)) {
            return null;
        }
        return new PendingUpdate(script.id, script.name, localVer, remoteVer, url);
    }

    public List<UserScript> getAllScripts() {
        List<UserScript> list = new ArrayList<>();
        JSONArray arr = getScriptsJson();
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o == null) continue;
            UserScript s = new UserScript();
            s.id = o.optString("id");
            s.name = o.optString("name", "Unnamed Script");
            s.description = o.optString("description", "");
            s.runAt = o.optString("runAt", "document-end");
            s.code = o.optString("code", "");

            List<String> patterns = new ArrayList<>();
            JSONArray mArr = o.optJSONArray("matches");
            if (mArr != null && mArr.length() > 0) {
                for (int j = 0; j < mArr.length(); j++) {
                    String pat = mArr.optString(j, "").trim();
                    if (!pat.isEmpty() && !patterns.contains(pat)) patterns.add(pat);
                }
            }
            if (patterns.isEmpty()) {
                patterns = extractMatchPatterns(s.code);
            }
            s.matchPatterns = patterns;
            s.matchPattern = patterns.isEmpty() ? "*" : patterns.get(0);
            s.enabled = o.optBoolean("enabled", true);
            list.add(s);
        }
        return list;
    }

    public List<UserScript> getEnabledScripts() {
        List<UserScript> enabled = new ArrayList<>();
        for (UserScript s : getAllScripts()) {
            if (s.enabled && !s.code.trim().isEmpty()) {
                enabled.add(s);
            }
        }
        return enabled;
    }

    public void showScriptManagerDialog() {
        AlertDialog.Builder builder = new AlertDialog.Builder(activity, android.R.style.Theme_DeviceDefault_NoActionBar_Fullscreen);

        LinearLayout root = new LinearLayout(activity);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.parseColor("#0b1926"));

        LinearLayout header = new LinearLayout(activity);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setBackgroundColor(Color.parseColor("#132738"));
        int pad = dp(14);
        header.setPadding(pad, pad, pad, pad);

        TextView title = new TextView(activity);
        title.setText("📜 User Scripts Manager");
        title.setTextColor(Color.WHITE);
        title.setTextSize(18f);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        header.addView(title, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        AlertDialog dialog = builder.setView(root).create();

        Button closeBtn = makeButton("✕ Close", "#3a4d5c");
        closeBtn.setOnClickListener(v -> dialog.dismiss());
        header.addView(closeBtn);
        root.addView(header);

        LinearLayout actions = new LinearLayout(activity);
        actions.setOrientation(LinearLayout.HORIZONTAL);
        actions.setPadding(pad, dp(10), pad, dp(10));

        LinearLayout listContainer = new LinearLayout(activity);
        listContainer.setOrientation(LinearLayout.VERTICAL);
        listContainer.setPadding(pad, dp(4), pad, pad);

        Button updateAllBtn = makeButton("⬆ Update All", "#2e7d32");
        LinearLayout.LayoutParams updateAllLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(38));
        updateAllLp.setMargins(pad, 0, pad, dp(8));
        updateAllBtn.setLayoutParams(updateAllLp);
        updateAllBtn.setVisibility(View.GONE);

        Runnable refreshAction = () -> refreshListUI(listContainer, updateAllBtn);

        Button addCodeBtn = makeButton("＋ Paste .user.js", "#f2851d");
        LinearLayout.LayoutParams lpLeft = new LinearLayout.LayoutParams(0, dp(42), 1f);
        lpLeft.rightMargin = dp(8);
        addCodeBtn.setLayoutParams(lpLeft);
        addCodeBtn.setOnClickListener(v -> showEditorDialog(null, refreshAction));

        Button addUrlBtn = makeButton("⬇ Install via URL", "#5c7c8e");
        addUrlBtn.setLayoutParams(new LinearLayout.LayoutParams(0, dp(42), 1f));
        addUrlBtn.setOnClickListener(v -> showInstallUrlDialog(refreshAction));

        actions.addView(addCodeBtn);
        actions.addView(addUrlBtn);
        root.addView(actions);

        Button checkUpdatesBtn = makeButton("🔄 Check for Script Updates", "#2b5468");
        LinearLayout.LayoutParams updateLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(38));
        updateLp.setMargins(pad, 0, pad, dp(8));
        checkUpdatesBtn.setLayoutParams(updateLp);
        checkUpdatesBtn.setOnClickListener(v -> {
            Toast.makeText(activity, "Checking for script updates...", Toast.LENGTH_SHORT).show();
            checkForScriptUpdates(true, refreshAction);
        });
        root.addView(checkUpdatesBtn);
        root.addView(updateAllBtn);

        ScrollView scroll = new ScrollView(activity);
        scroll.addView(listContainer);
        root.addView(scroll, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));

        refreshListUI(listContainer, updateAllBtn);
        dialog.show();
    }

    private void refreshListUI(LinearLayout container, Button updateAllBtn) {
        container.removeAllViews();
        List<UserScript> scripts = getAllScripts();
        JSONObject pendingJson = getPendingUpdatesJson();
        List<PendingUpdate> allPending = new ArrayList<>();
        Runnable refreshAction = () -> refreshListUI(container, updateAllBtn);

        if (scripts.isEmpty()) {
            if (updateAllBtn != null) updateAllBtn.setVisibility(View.GONE);
            TextView empty = new TextView(activity);
            empty.setText("No userscripts installed. Tap '＋ Paste .user.js' or '⬇ Install via URL' above.");
            empty.setTextColor(Color.parseColor("#90a4ae"));
            empty.setPadding(dp(8), dp(20), dp(8), dp(20));
            container.addView(empty);
            return;
        }

        for (UserScript script : scripts) {
            PendingUpdate pending = getPendingForScript(script, pendingJson);
            if (pending != null) {
                allPending.add(pending);
            }

            LinearLayout card = new LinearLayout(activity);
            card.setOrientation(LinearLayout.VERTICAL);
            GradientDrawable cardBg = new GradientDrawable();
            cardBg.setColor(Color.parseColor("#152a3a"));
            cardBg.setStroke(dp(pending != null ? 2 : 1), Color.parseColor(pending != null ? "#f2851d" : "#29465b"));
            cardBg.setCornerRadius(dp(8));
            card.setBackground(cardBg);
            int pad = dp(12);
            card.setPadding(pad, pad, pad, pad);
            LinearLayout.LayoutParams cardLp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            cardLp.bottomMargin = dp(10);
            card.setLayoutParams(cardLp);

            LinearLayout topRow = new LinearLayout(activity);
            topRow.setOrientation(LinearLayout.HORIZONTAL);
            topRow.setGravity(Gravity.CENTER_VERTICAL);

            TextView nameTv = new TextView(activity);
            nameTv.setText(script.name);
            nameTv.setTextColor(Color.WHITE);
            nameTv.setTextSize(16f);
            nameTv.setTypeface(Typeface.DEFAULT_BOLD);
            topRow.addView(nameTv, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

            Switch toggle = new Switch(activity);
            toggle.setChecked(script.enabled);
            toggle.setOnCheckedChangeListener((btn, isChecked) -> setScriptEnabled(script.id, isChecked));
            topRow.addView(toggle);
            card.addView(topRow);

            TextView metaTv = new TextView(activity);
            String ver = extractMeta(script.code, "version", "");
            String verTag = ver.isEmpty() ? "" : "v" + ver + " • ";
            metaTv.setText(verTag + "@run-at " + script.runAt + (script.description.isEmpty() ? "" : " • " + script.description));
            metaTv.setTextColor(Color.parseColor("#90a4ae"));
            metaTv.setTextSize(12f);
            metaTv.setPadding(0, dp(4), 0, dp(pending != null ? 6 : 10));
            card.addView(metaTv);

            if (pending != null) {
                TextView badgeTv = new TextView(activity);
                String fromVer = pending.localVersion.isEmpty() ? "" : "v" + pending.localVersion + " → ";
                badgeTv.setText("⬆ Update available: " + fromVer + "v" + pending.remoteVersion);
                badgeTv.setTextColor(Color.parseColor("#ffd54f"));
                badgeTv.setTextSize(12f);
                badgeTv.setTypeface(Typeface.DEFAULT_BOLD);
                badgeTv.setPadding(0, 0, 0, dp(8));
                card.addView(badgeTv);

                Button updateOneBtn = makeButton("⬇ Update to v" + pending.remoteVersion, "#2e7d32");
                LinearLayout.LayoutParams upLp = new LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT, dp(36));
                upLp.bottomMargin = dp(8);
                updateOneBtn.setLayoutParams(upLp);
                updateOneBtn.setOnClickListener(v -> {
                    List<PendingUpdate> single = new ArrayList<>();
                    single.add(pending);
                    showUpdatesConfirmDialog(single, refreshAction);
                });
                card.addView(updateOneBtn);
            }

            LinearLayout btnRow = new LinearLayout(activity);
            btnRow.setOrientation(LinearLayout.HORIZONTAL);

            Button editBtn = makeButton("✎ Edit Code", "#3a556a");
            LinearLayout.LayoutParams editLp = new LinearLayout.LayoutParams(0, dp(36), 1f);
            editLp.rightMargin = dp(8);
            editBtn.setLayoutParams(editLp);
            editBtn.setOnClickListener(v -> showEditorDialog(script, refreshAction));

            Button delBtn = makeButton("🗑 Delete", "#6a2c2c");
            delBtn.setLayoutParams(new LinearLayout.LayoutParams(dp(100), dp(36)));
            delBtn.setOnClickListener(v -> {
                deleteScript(script.id);
                refreshListUI(container, updateAllBtn);
            });

            btnRow.addView(editBtn);
            btnRow.addView(delBtn);
            card.addView(btnRow);

            container.addView(card);
        }

        if (updateAllBtn != null) {
            if (allPending.size() >= 2) {
                updateAllBtn.setText("⬆ Update All Available (" + allPending.size() + ")");
                updateAllBtn.setVisibility(View.VISIBLE);
                updateAllBtn.setOnClickListener(v -> showUpdatesConfirmDialog(allPending, refreshAction));
            } else {
                updateAllBtn.setVisibility(View.GONE);
            }
        }
    }

    private void showUpdatesConfirmDialog(List<PendingUpdate> updates, Runnable onInstalled) {
        if (updates == null || updates.isEmpty()) return;
        if (activity.isFinishing() || activity.isDestroyed()) return;

        StringBuilder msg = new StringBuilder();
        if (updates.size() == 1) {
            PendingUpdate u = updates.get(0);
            String verJump = u.localVersion.isEmpty()
                    ? "v" + u.remoteVersion
                    : "v" + u.localVersion + " → v" + u.remoteVersion;
            msg.append("Update this userscript?\n\n• ")
               .append(u.scriptName)
               .append(" (")
               .append(verJump)
               .append(")");
        } else {
            msg.append("Updates are available for ")
               .append(updates.size())
               .append(" userscripts:\n\n");
            for (PendingUpdate u : updates) {
                String verJump = u.localVersion.isEmpty()
                        ? "v" + u.remoteVersion
                        : "v" + u.localVersion + " → v" + u.remoteVersion;
                msg.append("• ")
                   .append(u.scriptName)
                   .append(" (")
                   .append(verJump)
                   .append(")\n");
            }
            msg.append("\nConfirm to download and install these updates, or tap Later to review them individually in User Scripts Manager.");
        }

        String positiveLabel = updates.size() == 1 ? "Confirm Update" : "Confirm & Update All";

        new AlertDialog.Builder(activity, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle("📜 Userscript Update Available")
                .setMessage(msg.toString().trim())
                .setPositiveButton(positiveLabel, (d, w) -> installConfirmedUpdates(updates, onInstalled))
                .setNegativeButton("Later", null)
                .show();
    }

    private void installConfirmedUpdates(List<PendingUpdate> updates, Runnable onInstalled) {
        if (updates == null || updates.isEmpty()) return;
        if (!isInstallingUpdates.compareAndSet(false, true)) {
            Toast.makeText(activity, "Already installing script updates...", Toast.LENGTH_SHORT).show();
            return;
        }

        Toast.makeText(activity,
                updates.size() == 1 ? "Downloading script update..." : "Downloading " + updates.size() + " script updates...",
                Toast.LENGTH_SHORT).show();

        executor.execute(() -> {
            Map<String, String> downloadedCodes = new HashMap<>();
            int failed = 0;

            try {
                for (PendingUpdate item : updates) {
                    String newCode = httpGetText(item.downloadUrl);
                    if (newCode != null && newCode.contains("==UserScript==")) {
                        downloadedCodes.put(item.scriptId, newCode);
                    } else {
                        failed++;
                    }
                }

                final int finalFailed = failed;
                activity.runOnUiThread(() -> {
                    try {
                        int applied = 0;
                        if (!downloadedCodes.isEmpty()) {
                            JSONArray arr = getScriptsJson();
                            JSONObject pending = getPendingUpdatesJson();
                            for (int i = 0; i < arr.length(); i++) {
                                JSONObject o = arr.optJSONObject(i);
                                if (o == null) continue;
                                String id = o.optString("id", "");
                                if (downloadedCodes.containsKey(id)) {
                                    String code = downloadedCodes.get(id);
                                    String name = o.optString("name", "Script");
                                    boolean enabled = o.optBoolean("enabled", true);
                                    arr.put(i, createScriptJson(id, name, code, enabled));
                                    pending.remove(id);
                                    applied++;
                                }
                            }
                            savePendingUpdatesJson(pending);
                            if (applied > 0) {
                                saveScriptsJson(arr);
                            }
                        }

                        if (onInstalled != null) onInstalled.run();

                        if (applied > 0 && finalFailed == 0) {
                            String okMsg = applied == 1
                                    ? "1 userscript updated (reload page to apply)"
                                    : applied + " userscripts updated (reload page to apply)";
                            Toast.makeText(activity, okMsg, Toast.LENGTH_LONG).show();
                        } else if (applied > 0) {
                            Toast.makeText(activity,
                                    applied + " updated, " + finalFailed + " failed (reload page to apply)",
                                    Toast.LENGTH_LONG).show();
                        } else {
                            Toast.makeText(activity, "Script update download failed", Toast.LENGTH_LONG).show();
                        }
                    } catch (Exception e) {
                        Toast.makeText(activity, "Failed to apply script update", Toast.LENGTH_LONG).show();
                    } finally {
                        isInstallingUpdates.set(false);
                    }
                });
            } catch (Exception e) {
                isInstallingUpdates.set(false);
                activity.runOnUiThread(() ->
                        Toast.makeText(activity, "Script update failed: " + e.getMessage(), Toast.LENGTH_LONG).show());
            }
        });
    }

    private void showEditorDialog(UserScript existing, Runnable onDone) {
        LinearLayout layout = new LinearLayout(activity);
        layout.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(14);
        layout.setPadding(pad, pad, pad, pad);
        layout.setBackgroundColor(Color.parseColor("#1a2630"));

        EditText codeInput = new EditText(activity);
        codeInput.setTextColor(Color.parseColor("#e0f2f1"));
        codeInput.setHintTextColor(Color.parseColor("#607d8b"));
        codeInput.setTypeface(Typeface.MONOSPACE);
        codeInput.setTextSize(12f);
        codeInput.setGravity(Gravity.TOP | Gravity.START);
        codeInput.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        codeInput.setMinLines(14);
        codeInput.setMaxLines(22);

        if (existing != null) {
            codeInput.setText(existing.code);
        } else {
            codeInput.setText("// ==UserScript==\n// @name         New Ashport Script\n// @description  Custom helper\n// @match        https://ashport.net/*\n// @run-at       document-end\n// ==/UserScript==\n\nconsole.log('Ashport script running!');\n");
        }

        layout.addView(codeInput);

        new AlertDialog.Builder(activity, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle(existing != null ? "Edit: " + existing.name : "New Userscript")
                .setView(layout)
                .setPositiveButton("Save & Apply", (d, w) -> {
                    String code = codeInput.getText().toString();
                    if (code.trim().isEmpty()) return;
                    saveOrUpdateScript(existing != null ? existing.id : null, code);
                    if (onDone != null) onDone.run();
                    Toast.makeText(activity, "Script saved (reload page to apply)", Toast.LENGTH_SHORT).show();
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void showInstallUrlDialog(Runnable onDone) {
        EditText urlInput = new EditText(activity);
        urlInput.setHint("https://example.com/script.user.js");
        urlInput.setTextColor(Color.WHITE);
        urlInput.setHintTextColor(Color.GRAY);
        urlInput.setInputType(InputType.TYPE_TEXT_VARIATION_URI);

        LinearLayout box = new LinearLayout(activity);
        int pad = dp(18);
        box.setPadding(pad, pad, pad, pad);
        box.addView(urlInput, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        new AlertDialog.Builder(activity, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle("Install Userscript from URL")
                .setView(box)
                .setPositiveButton("Fetch & Install", (d, w) -> {
                    String urlStr = urlInput.getText().toString().trim();
                    if (urlStr.isEmpty()) return;
                    Toast.makeText(activity, "Fetching script...", Toast.LENGTH_SHORT).show();
                    executor.execute(() -> {
                        HttpURLConnection conn = null;
                        try {
                            conn = (HttpURLConnection) new URL(urlStr).openConnection();
                            conn.setConnectTimeout(12000);
                            conn.setReadTimeout(12000);
                            conn.setInstanceFollowRedirects(true);
                            int codeHttp = conn.getResponseCode();
                            if (codeHttp < 200 || codeHttp >= 300) {
                                throw new Exception("HTTP " + codeHttp);
                            }
                            StringBuilder sb = new StringBuilder();
                            try (BufferedReader br = new BufferedReader(new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8))) {
                                String line;
                                while ((line = br.readLine()) != null) sb.append(line).append("\n");
                            }
                            final String code = sb.toString();
                            activity.runOnUiThread(() -> {
                                saveOrUpdateScript(null, code);
                                if (onDone != null) onDone.run();
                                Toast.makeText(activity, "Userscript installed!", Toast.LENGTH_SHORT).show();
                            });
                        } catch (Exception e) {
                            activity.runOnUiThread(() ->
                                    Toast.makeText(activity, "Download failed: " + e.getMessage(), Toast.LENGTH_LONG).show());
                        } finally {
                            if (conn != null) conn.disconnect();
                        }
                    });
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void saveOrUpdateScript(String existingId, String code) {
        try {
            JSONArray arr = getScriptsJson();
            if (existingId == null) {
                arr.put(createScriptJson(UUID.randomUUID().toString(), "Custom Script", code, true));
            } else {
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject o = arr.optJSONObject(i);
                    if (o != null && existingId.equals(o.optString("id"))) {
                        boolean enabled = o.optBoolean("enabled", true);
                        arr.put(i, createScriptJson(existingId, o.optString("name", "Script"), code, enabled));
                        break;
                    }
                }
                clearPendingUpdate(existingId);
            }
            saveScriptsJson(arr);
        } catch (Exception ignored) {}
    }

    private void setScriptEnabled(String id, boolean enabled) {
        try {
            JSONArray arr = getScriptsJson();
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o != null && id.equals(o.optString("id"))) {
                    o.put("enabled", enabled);
                    break;
                }
            }
            saveScriptsJson(arr);
        } catch (Exception ignored) {}
    }

    private void deleteScript(String id) {
        JSONArray arr = getScriptsJson();
        JSONArray updated = new JSONArray();
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o != null && !id.equals(o.optString("id"))) {
                updated.put(o);
            }
        }
        clearPendingUpdate(id);
        saveScriptsJson(updated);
    }

    private Button makeButton(String text, String hexColor) {
        Button b = new Button(activity);
        b.setText(text);
        b.setTextColor(Color.WHITE);
        b.setAllCaps(false);
        b.setTextSize(13f);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(Color.parseColor(hexColor));
        bg.setCornerRadius(dp(6));
        b.setBackground(bg);
        b.setPadding(dp(12), 0, dp(12), 0);
        return b;
    }

    public void checkForScriptUpdatesIfDue() {
        long lastCheck = prefs.getLong(KEY_LAST_UPDATE_CHECK, 0L);
        if (System.currentTimeMillis() - lastCheck >= UPDATE_CHECK_INTERVAL_MS) {
            checkForScriptUpdates(false, null);
        }
    }

    public void checkForScriptUpdates(boolean showNoUpdateToast, Runnable onChecked) {
        if (!isCheckingUpdates.compareAndSet(false, true)) {
            if (showNoUpdateToast) {
                Toast.makeText(activity, "Already checking for script updates...", Toast.LENGTH_SHORT).show();
            }
            return;
        }
        executor.execute(() -> {
            try {
                JSONArray arr = getScriptsJson();
                JSONObject prevPending = getPendingUpdatesJson();
                JSONObject nextPending = new JSONObject();
                List<PendingUpdate> available = new ArrayList<>();

                for (int i = 0; i < arr.length(); i++) {
                    JSONObject o = arr.optJSONObject(i);
                    if (o == null) continue;

                    String id = o.optString("id", "");
                    String name = o.optString("name", "Script");
                    String localCode = o.optString("code", "");
                    String localVer = extractMeta(localCode, "version", "");
                    String updateUrl = extractMeta(localCode, "updateURL", "");
                    String downloadUrl = extractMeta(localCode, "downloadURL", "");

                    if (updateUrl.isEmpty() && downloadUrl.isEmpty()) continue;
                    String checkUrl = !updateUrl.isEmpty() ? updateUrl : downloadUrl;
                    String fetchUrl = !downloadUrl.isEmpty() ? downloadUrl : updateUrl;

                    String metaText = httpGetText(checkUrl);
                    if (metaText == null) {
                        // Keep any valid cached pending entry on transient network blip
                        JSONObject oldEntry = prevPending.optJSONObject(id);
                        if (oldEntry != null) {
                            String oldVer = oldEntry.optString("version", "");
                            String oldUrl = oldEntry.optString("url", "");
                            if (!oldVer.isEmpty() && !oldUrl.isEmpty() && isNewerVersion(oldVer, localVer)) {
                                nextPending.put(id, oldEntry);
                                available.add(new PendingUpdate(id, name, localVer, oldVer, oldUrl));
                            }
                        }
                        continue;
                    }

                    if (!metaText.contains("==UserScript==")) continue;

                    String remoteVer = extractMeta(metaText, "version", "");
                    if (remoteVer.isEmpty() || !isNewerVersion(remoteVer, localVer)) continue;

                    JSONObject entry = new JSONObject()
                            .put("version", remoteVer)
                            .put("url", fetchUrl);
                    nextPending.put(id, entry);
                    available.add(new PendingUpdate(id, name, localVer, remoteVer, fetchUrl));
                }

                savePendingUpdatesJson(nextPending);
                prefs.edit().putLong(KEY_LAST_UPDATE_CHECK, System.currentTimeMillis()).apply();

                activity.runOnUiThread(() -> {
                    if (onChecked != null) onChecked.run();
                    if (!available.isEmpty()) {
                        showUpdatesConfirmDialog(available, onChecked);
                    } else if (showNoUpdateToast) {
                        Toast.makeText(activity, "All userscripts are up to date", Toast.LENGTH_SHORT).show();
                    }
                });
            } catch (Exception ignored) {
            } finally {
                isCheckingUpdates.set(false);
            }
        });
    }

    private String httpGetText(String urlStr) {
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(urlStr).openConnection();
            conn.setConnectTimeout(10000);
            conn.setReadTimeout(10000);
            conn.setInstanceFollowRedirects(true);
            if (conn.getResponseCode() != 200) return null;
            StringBuilder sb = new StringBuilder();
            try (BufferedReader br = new BufferedReader(new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = br.readLine()) != null) sb.append(line).append("\n");
            }
            return sb.toString();
        } catch (Exception e) {
            return null;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private boolean isNewerVersion(String remote, String local) {
        if (local == null || local.isEmpty()) return true;
        String[] rParts = remote.replaceAll("[^0-9.]", "").split("\\.");
        String[] lParts = local.replaceAll("[^0-9.]", "").split("\\.");
        int len = Math.max(rParts.length, lParts.length);
        for (int i = 0; i < len; i++) {
            long r = (i < rParts.length) ? parseSafeLong(rParts[i]) : 0L;
            long l = (i < lParts.length) ? parseSafeLong(lParts[i]) : 0L;
            if (r > l) return true;
            if (r < l) return false;
        }
        return false;
    }

    private long parseSafeLong(String s) {
        try {
            return (s == null || s.isEmpty()) ? 0L : Long.parseLong(s);
        } catch (Exception e) {
            return 0L;
        }
    }

    private int dp(int val) {
        return Math.round(val * activity.getResources().getDisplayMetrics().density);
    }
}
