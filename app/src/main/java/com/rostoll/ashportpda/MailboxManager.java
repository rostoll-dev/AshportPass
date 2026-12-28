package com.rostoll.ashportpda;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.provider.MediaStore;
import android.provider.OpenableColumns;
import android.text.InputType;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Spinner;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class MailboxManager {
    private static final String API_BASE = "https://rostollapi.duckdns.org";
    private static final String APP_PREFS = "AshportPDA_AppPrefs";
    private static final String PREF_UNREAD_TOTAL = "mailbox_unread_total";
    private static final String PREF_LAST_UNREAD_CHECK_MS = "mailbox_last_unread_check_ms";
    private static final String PREF_LAST_NOTIFIED_TS = "mailbox_last_notified_ts";

    private static final long HEADLESS_UNREAD_INTERVAL_MS = 10L * 60L * 1000L;
    private static final long FOREGROUND_UNREAD_MIN_MS = 20L * 1000L;
    private static final int MAX_ATTACHMENT_BYTES = 1500 * 1024; // 1.5 MB raw text -> under 2 MB JSON cap
    private static final int MAX_CLIPBOARD_BYTES = 450 * 1024;   // Safe below Android's ~1 MB Binder IPC cap

    private static final String TAB_INBOX = "inbox";
    private static final String TAB_MY_TICKETS = "my_tickets";
    private static final String TAB_NEW_TICKET = "new_ticket";
    private static final String TAB_DISCOVERIES = "discoveries";
    private static final String TAB_DEV = "dev";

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
    private static final String[] STATUS_LABELS = {
            "🟡 Pending",
            "🔵 In Progress",
            "✅ Done",
            "⚪ Dismissed"
    };
    private static final String[] STATUS_VALUES = {
            "pending",
            "in_progress",
            "done",
            "dismissed"
    };

    public interface HostCallbacks {
        void onOpenApiKeySetup();
        void onUnreadCountChanged(int unreadCount);
        void onVisibilityChanged(boolean visible);
    }

    private static class ExportItem {
        final String filename;
        final String content;

        ExportItem(String filename, String content) {
            this.filename = filename;
            this.content = content;
        }
    }

    private static class HttpResult {
        final int code;
        final JSONObject json;
        final String error;

        HttpResult(int code, JSONObject json, String error) {
            this.code = code;
            this.json = json != null ? json : new JSONObject();
            this.error = error;
        }

        boolean isOk() {
            return code >= 200 && code < 300 && json.optBoolean("ok", false);
        }

        String getErrorMessage() {
            String fromJson = json.optString("error", "").trim();
            if (!fromJson.isEmpty()) return fromJson;
            if (error != null && !error.trim().isEmpty()) return error.trim();
            return "HTTP " + code;
        }
    }

    private final Activity activity;
    private final int filePickerRequestCode;
    private final SecureKeyStore keyStore;
    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    private HostCallbacks hostCallbacks;
    private String currentPageUrl = "";
    private String currentAppVersion = "1.7.0";

    // Root overlay UI
    private LinearLayout overlayRoot;
    private TextView headerTitleTv;
    private TextView headerSubTv;
    private TextView refreshBtn;
    private TextView logoutBtn;
    private HorizontalScrollView tabScroll;
    private LinearLayout tabBar;
    private LinearLayout bodyContainer;
    private LinearLayout tourPreviewContainer;
    private boolean tourPreviewActive = false;

    // Navigation state
    private String activeTab = TAB_MY_TICKETS;
    private int openTicketId = 0;
    private boolean openTicketAsAdmin = false;
    private int openDiscoveryId = 0;
    private String myTicketsFilter = "all";
    private String adminInboxFilter = "open";
    private String discoveriesReviewedFilter = "0";
    private String discoveriesScriptFilter = "all";

    // Pending deep link when auth completes
    private int pendingDeepLinkTicketId = 0;
    private boolean pendingDeepLinkDiscoveries = false;

    // Attachment state (shared between New Ticket & Reply Composer)
    private String pendingAttachName = "";
    private String pendingAttachText = null;
    private TextView activeAttachLabel = null;
    private Button activeAttachClearBtn = null;

    private boolean isBusy = false;
    private long lastForegroundUnreadMs = 0L;

    public MailboxManager(Activity activity, int filePickerRequestCode) {
        this.activity = activity;
        this.filePickerRequestCode = filePickerRequestCode;
        this.keyStore = new SecureKeyStore(activity);
    }

    public void setHostCallbacks(HostCallbacks callbacks) {
        this.hostCallbacks = callbacks;
    }

    public void shutdown() {
        activeAttachLabel = null;
        activeAttachClearBtn = null;
        executor.shutdownNow();
    }

    // ==========================================================
    // STATIC LIFECYCLE & HEADLESS UNREAD POLLING
    // ==========================================================
    public static void onApiKeyInvalidated(Context context) {
        if (context == null) return;
        SecureKeyStore ks = new SecureKeyStore(context);
        ks.clearMailboxSession();
        SharedPreferences appPrefs = context.getSharedPreferences(APP_PREFS, Context.MODE_PRIVATE);
        appPrefs.edit()
                .remove(PREF_UNREAD_TOTAL)
                .remove(PREF_LAST_UNREAD_CHECK_MS)
                .remove(PREF_LAST_NOTIFIED_TS)
                .apply();
        TimerAlarmReceiver.cancelMailboxNotification(context);
    }

    public static void pollUnreadHeadless(Context context) {
        if (context == null) return;
        SecureKeyStore ks = new SecureKeyStore(context);
        if (!ks.hasApiKey()) {
            if (ks.hasMailboxSession()) {
                onApiKeyInvalidated(context);
            }
            return;
        }
        SecureKeyStore.MailboxSession session = ks.getMailboxSession();
        if (session == null || !session.isValid()) return;

        SharedPreferences appPrefs = context.getSharedPreferences(APP_PREFS, Context.MODE_PRIVATE);
        long now = System.currentTimeMillis();
        long lastCheck = appPrefs.getLong(PREF_LAST_UNREAD_CHECK_MS, 0L);
        if (now - lastCheck < HEADLESS_UNREAD_INTERVAL_MS) {
            return;
        }
        appPrefs.edit().putLong(PREF_LAST_UNREAD_CHECK_MS, now).apply();

        HttpResult res = httpRequestStatic("GET", "/api/mailbox/unread", session.token, null);
        if (res.code == 401) {
            onApiKeyInvalidated(context);
            return;
        }
        if (!res.isOk()) return;

        JSONObject data = res.json;
        boolean isAdmin = data.optBoolean("is_admin", session.isAdmin);
        if (isAdmin != session.isAdmin) {
            ks.updateMailboxSessionMeta(session.ashportName, session.factionTag, isAdmin);
        }

        int unreadTotal = data.optInt("unread_total", 0);
        long latestTs = data.optLong("latest_event_ts", 0L);
        int latestTicketId = data.isNull("latest_ticket_id") ? 0 : data.optInt("latest_ticket_id", 0);
        String latestSummary = data.optString("latest_summary", "").trim();
        int adminUnread = data.optInt("admin_unread_tickets", 0);
        int unrevDisc = data.optInt("unreviewed_discoveries", 0);

        appPrefs.edit().putInt(PREF_UNREAD_TOTAL, unreadTotal).apply();

        if (unreadTotal <= 0) {
            TimerAlarmReceiver.cancelMailboxNotification(context);
            return;
        }

        long lastNotified = appPrefs.getLong(PREF_LAST_NOTIFIED_TS, 0L);
        if (latestTs > lastNotified && latestTs > 0L) {
            appPrefs.edit().putLong(PREF_LAST_NOTIFIED_TS, latestTs).apply();

            boolean openDiscoveries = isAdmin && latestTicketId <= 0 && unrevDisc > 0;
            String notifTitle;
            if (openDiscoveries) {
                notifTitle = "🔬 Ashport Discoveries (" + unrevDisc + ")";
            } else if (isAdmin && adminUnread > 0) {
                notifTitle = "📬 Admin Inbox (" + adminUnread + " unread)";
            } else {
                notifTitle = unreadTotal > 1
                        ? "📬 Message Center (" + unreadTotal + " updates)"
                        : "📬 Message Center Update";
            }
            TimerAlarmReceiver.postMailboxNotification(
                    context, notifTitle, latestSummary, latestTicketId, openDiscoveries);
        }
    }

    public int getCachedUnreadCount() {
        if (!keyStore.hasApiKey() || !keyStore.hasMailboxSession()) return 0;
        SharedPreferences appPrefs = activity.getSharedPreferences(APP_PREFS, Context.MODE_PRIVATE);
        return Math.max(0, appPrefs.getInt(PREF_UNREAD_TOTAL, 0));
    }

    public void refreshUnreadBadgeAsync(boolean force) {
        if (!keyStore.hasApiKey()) {
            if (keyStore.hasMailboxSession()) {
                onApiKeyInvalidated(activity);
            }
            notifyUnreadChanged(0);
            return;
        }
        final SecureKeyStore.MailboxSession session = keyStore.getMailboxSession();
        if (session == null || !session.isValid()) {
            notifyUnreadChanged(0);
            return;
        }
        long now = System.currentTimeMillis();
        if (!force && (now - lastForegroundUnreadMs) < FOREGROUND_UNREAD_MIN_MS) {
            notifyUnreadChanged(getCachedUnreadCount());
            return;
        }
        lastForegroundUnreadMs = now;

        executor.execute(() -> {
            HttpResult res = httpRequestStatic("GET", "/api/mailbox/unread", session.token, null);
            if (res.code == 401) {
                onApiKeyInvalidated(activity);
                runOnUiSafe(() -> notifyUnreadChanged(0));
                return;
            }
            if (!res.isOk()) return;

            boolean isAdmin = res.json.optBoolean("is_admin", session.isAdmin);
            if (isAdmin != session.isAdmin) {
                keyStore.updateMailboxSessionMeta(session.ashportName, session.factionTag, isAdmin);
            }
            int unreadTotal = Math.max(0, res.json.optInt("unread_total", 0));
            SharedPreferences appPrefs = activity.getSharedPreferences(APP_PREFS, Context.MODE_PRIVATE);
            appPrefs.edit()
                    .putInt(PREF_UNREAD_TOTAL, unreadTotal)
                    .putLong(PREF_LAST_UNREAD_CHECK_MS, System.currentTimeMillis())
                    .apply();
            if (unreadTotal == 0) {
                TimerAlarmReceiver.cancelMailboxNotification(activity);
            }
            runOnUiSafe(() -> notifyUnreadChanged(unreadTotal));
        });
    }

    private void notifyUnreadChanged(int count) {
        if (hostCallbacks != null) {
            hostCallbacks.onUnreadCountChanged(Math.max(0, count));
        }
    }

    // ==========================================================
    // OVERLAY SHELL & NAVIGATION
    // ==========================================================
    public View buildOverlayView() {
        overlayRoot = new LinearLayout(activity);
        overlayRoot.setOrientation(LinearLayout.VERTICAL);
        overlayRoot.setBackgroundColor(Color.parseColor("#0b1926"));
        overlayRoot.setVisibility(View.GONE);
        overlayRoot.setClickable(true);
        overlayRoot.setFocusable(true);

        // Top Bar
        LinearLayout topBar = new LinearLayout(activity);
        topBar.setOrientation(LinearLayout.HORIZONTAL);
        topBar.setGravity(Gravity.CENTER_VERTICAL);
        topBar.setBackgroundColor(Color.parseColor("#132738"));
        topBar.setPadding(dp(8), dp(10), dp(8), dp(10));

        TextView backBtn = new TextView(activity);
        backBtn.setText("←");
        backBtn.setTextColor(Color.WHITE);
        backBtn.setTextSize(22f);
        backBtn.setGravity(Gravity.CENTER);
        backBtn.setLayoutParams(new LinearLayout.LayoutParams(dp(42), dp(38)));
        backBtn.setOnClickListener(v -> handleBackPressed());
        topBar.addView(backBtn);

        LinearLayout titleWrap = new LinearLayout(activity);
        titleWrap.setOrientation(LinearLayout.VERTICAL);
        titleWrap.setPadding(dp(6), 0, dp(6), 0);

        headerTitleTv = new TextView(activity);
        headerTitleTv.setText("📬 Message Center");
        headerTitleTv.setTextColor(Color.WHITE);
        headerTitleTv.setTextSize(17f);
        headerTitleTv.setTypeface(Typeface.DEFAULT_BOLD);
        headerTitleTv.setSingleLine(true);
        headerTitleTv.setEllipsize(TextUtils.TruncateAt.END);
        titleWrap.addView(headerTitleTv);

        headerSubTv = new TextView(activity);
        headerSubTv.setTextColor(Color.parseColor("#90a4ae"));
        headerSubTv.setTextSize(11f);
        headerSubTv.setSingleLine(true);
        headerSubTv.setEllipsize(TextUtils.TruncateAt.END);
        titleWrap.addView(headerSubTv);

        topBar.addView(titleWrap, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        refreshBtn = new TextView(activity);
        refreshBtn.setText("↻");
        refreshBtn.setTextColor(Color.parseColor("#90caf9"));
        refreshBtn.setTextSize(22f);
        refreshBtn.setGravity(Gravity.CENTER);
        refreshBtn.setLayoutParams(new LinearLayout.LayoutParams(dp(40), dp(38)));
        refreshBtn.setOnClickListener(v -> reloadActiveScreen());
        topBar.addView(refreshBtn);

        logoutBtn = new TextView(activity);
        logoutBtn.setText("⎋");
        logoutBtn.setTextColor(Color.parseColor("#ffb74d"));
        logoutBtn.setTextSize(19f);
        logoutBtn.setGravity(Gravity.CENTER);
        logoutBtn.setLayoutParams(new LinearLayout.LayoutParams(dp(38), dp(38)));
        logoutBtn.setOnClickListener(v -> showDisconnectDialog());
        topBar.addView(logoutBtn);

        overlayRoot.addView(topBar);

        View topDiv = new View(activity);
        topDiv.setBackgroundColor(Color.parseColor("#234156"));
        overlayRoot.addView(topDiv, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1)));

        // Tab Strip
        tabScroll = new HorizontalScrollView(activity);
        tabScroll.setHorizontalScrollBarEnabled(false);
        tabScroll.setBackgroundColor(Color.parseColor("#0f2030"));
        tabBar = new LinearLayout(activity);
        tabBar.setOrientation(LinearLayout.HORIZONTAL);
        tabBar.setPadding(dp(8), dp(8), dp(8), dp(8));
        tabScroll.addView(tabBar);
        overlayRoot.addView(tabScroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // Read-only Tour Preview Container (hidden outside tutorial)
        tourPreviewContainer = new LinearLayout(activity);
        tourPreviewContainer.setOrientation(LinearLayout.VERTICAL);
        tourPreviewContainer.setPadding(dp(12), dp(12), dp(12), dp(4));
        tourPreviewContainer.setVisibility(View.GONE);
        overlayRoot.addView(tourPreviewContainer, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // Body
        bodyContainer = new LinearLayout(activity);
        bodyContainer.setOrientation(LinearLayout.VERTICAL);
        overlayRoot.addView(bodyContainer, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        return overlayRoot;
    }

    public boolean isShowing() {
        return overlayRoot != null && overlayRoot.getVisibility() == View.VISIBLE;
    }

    public View getTourPreviewContainer() {
        return tourPreviewContainer;
    }

    public void setTourPreview(boolean enabled) {
        if (overlayRoot == null || tourPreviewContainer == null) return;
        if (enabled) {
            tourPreviewActive = true;
            overlayRoot.setVisibility(View.VISIBLE);
            headerTitleTv.setText("📬 Message Center");
            headerSubTv.setText("Sample Player [#123] • Preview");
            refreshBtn.setVisibility(View.GONE);
            logoutBtn.setVisibility(View.GONE);
            tabScroll.setVisibility(View.VISIBLE);

            tabBar.removeAllViews();
            TextView t1 = new TextView(activity);
            t1.setText("📋 My Tickets");
            t1.setTextSize(12f);
            t1.setTypeface(Typeface.DEFAULT_BOLD);
            t1.setTextColor(Color.WHITE);
            t1.setPadding(dp(12), dp(7), dp(12), dp(7));
            t1.setBackground(makePillBg("#f2851d", "#f2851d"));
            LinearLayout.LayoutParams lp1 = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp1.rightMargin = dp(6);
            tabBar.addView(t1, lp1);

            TextView t2 = new TextView(activity);
            t2.setText("➕ New Ticket");
            t2.setTextSize(12f);
            t2.setTextColor(Color.parseColor("#90a4ae"));
            t2.setPadding(dp(12), dp(7), dp(12), dp(7));
            t2.setBackground(makePillBg("#162634", "#29465b"));
            tabBar.addView(t2);

            bodyContainer.setVisibility(View.GONE);
            tourPreviewContainer.removeAllViews();
            tourPreviewContainer.setVisibility(View.VISIBLE);

            long now = System.currentTimeMillis();
            try {
                JSONObject sample1 = new JSONObject();
                sample1.put("id", 42);
                sample1.put("category", "bug");
                sample1.put("status", "in_progress");
                sample1.put("message_preview", "Inventory bar count didn't refresh after using a medkit...");
                sample1.put("unread", true);
                sample1.put("has_attachment", true);
                sample1.put("reply_count", 2);
                sample1.put("last_activity_at", now - 12L * 60L * 1000L);
                View c1 = buildTicketSummaryCard(sample1, false);
                c1.setOnClickListener(null);
                c1.setClickable(false);
                tourPreviewContainer.addView(c1);

                JSONObject sample2 = new JSONObject();
                sample2.put("id", 39);
                sample2.put("category", "suggestion");
                sample2.put("status", "done");
                sample2.put("message_preview", "Add a quick-jump button for Faction Heists on the Hub");
                sample2.put("unread", false);
                sample2.put("has_attachment", false);
                sample2.put("reply_count", 1);
                sample2.put("last_activity_at", now - 2L * 86400L * 1000L);
                View c2 = buildTicketSummaryCard(sample2, false);
                c2.setOnClickListener(null);
                c2.setClickable(false);
                tourPreviewContainer.addView(c2);
            } catch (Exception ignored) {}
        } else if (tourPreviewActive) {
            tourPreviewActive = false;
            tourPreviewContainer.removeAllViews();
            tourPreviewContainer.setVisibility(View.GONE);
            bodyContainer.setVisibility(View.VISIBLE);
            overlayRoot.setVisibility(View.GONE);
        }
    }

    public void showMailboxDialog(final String activePageUrl, final String appVersion) {
        openMessageCenter(activePageUrl, appVersion, 0, false);
    }

    public void openMessageCenter(final String activePageUrl, final String appVersion) {
        openMessageCenter(activePageUrl, appVersion, 0, false);
    }

    public void openMessageCenter(final String activePageUrl, final String appVersion,
                                  int targetTicketId, boolean targetDiscoveries) {
        if (overlayRoot == null) return;
        this.currentPageUrl = activePageUrl != null ? activePageUrl : "";
        this.currentAppVersion = (appVersion != null && !appVersion.isEmpty()) ? appVersion : "1.7.0";
        this.openTicketId = 0;
        this.openDiscoveryId = 0;
        this.pendingDeepLinkTicketId = Math.max(0, targetTicketId);
        this.pendingDeepLinkDiscoveries = targetDiscoveries;
        clearPendingAttachment();

        TimerAlarmReceiver.cancelMailboxNotification(activity);
        overlayRoot.setVisibility(View.VISIBLE);
        if (hostCallbacks != null) hostCallbacks.onVisibilityChanged(true);

        if (!keyStore.hasApiKey()) {
            if (keyStore.hasMailboxSession()) {
                onApiKeyInvalidated(activity);
            }
            renderNoApiKeyScreen();
            return;
        }

        SecureKeyStore.MailboxSession session = keyStore.getMailboxSession();
        if (session == null || !session.isValid()) {
            renderConsentScreen();
            return;
        }

        applyDeepLinkOrDefaultTab(session);
        renderCurrentState();
        refreshUnreadBadgeAsync(true);
    }

    public void hide() {
        if (overlayRoot != null) {
            overlayRoot.setVisibility(View.GONE);
        }
        clearPendingAttachment();
        if (hostCallbacks != null) hostCallbacks.onVisibilityChanged(false);
        refreshUnreadBadgeAsync(true);
    }

    public boolean handleBackPressed() {
        if (!isShowing()) return false;
        if (openTicketId > 0) {
            openTicketId = 0;
            clearPendingAttachment();
            renderCurrentState();
            return true;
        }
        if (openDiscoveryId > 0) {
            openDiscoveryId = 0;
            renderCurrentState();
            return true;
        }
        hide();
        return true;
    }

    private void applyDeepLinkOrDefaultTab(SecureKeyStore.MailboxSession session) {
        if (pendingDeepLinkDiscoveries && session.isAdmin) {
            activeTab = TAB_DISCOVERIES;
            openTicketId = 0;
            openDiscoveryId = 0;
        } else if (pendingDeepLinkTicketId > 0) {
            activeTab = session.isAdmin ? TAB_INBOX : TAB_MY_TICKETS;
            openTicketId = pendingDeepLinkTicketId;
            openTicketAsAdmin = session.isAdmin;
            openDiscoveryId = 0;
        } else {
            activeTab = session.isAdmin ? TAB_INBOX : TAB_MY_TICKETS;
            openTicketId = 0;
            openDiscoveryId = 0;
        }
        pendingDeepLinkTicketId = 0;
        pendingDeepLinkDiscoveries = false;
    }

    private void reloadActiveScreen() {
        if (!keyStore.hasApiKey()) {
            renderNoApiKeyScreen();
            return;
        }
        SecureKeyStore.MailboxSession session = keyStore.getMailboxSession();
        if (session == null || !session.isValid()) {
            renderConsentScreen();
            return;
        }
        renderCurrentState();
        refreshUnreadBadgeAsync(true);
    }

    private void renderCurrentState() {
        SecureKeyStore.MailboxSession session = keyStore.getMailboxSession();
        if (!keyStore.hasApiKey()) {
            renderNoApiKeyScreen();
            return;
        }
        if (session == null || !session.isValid()) {
            renderConsentScreen();
            return;
        }

        String identity = session.ashportName + " [#" + session.ashportId + "]"
                + (!session.factionTag.isEmpty() ? " [" + session.factionTag + "]" : "")
                + (session.isAdmin ? " • Dev" : "");
        headerSubTv.setText(identity);
        refreshBtn.setVisibility(View.VISIBLE);
        logoutBtn.setVisibility(View.VISIBLE);

        if (openTicketId > 0) {
            headerTitleTv.setText("Ticket #" + openTicketId);
            tabScroll.setVisibility(View.GONE);
            loadTicketDetailView(session, openTicketId, openTicketAsAdmin);
            return;
        }

        if (openDiscoveryId > 0 && session.isAdmin) {
            headerTitleTv.setText("🔬 Discovery #" + openDiscoveryId);
            tabScroll.setVisibility(View.GONE);
            loadDiscoveryDetailView(session, openDiscoveryId);
            return;
        }

        headerTitleTv.setText("📬 Message Center");
        tabScroll.setVisibility(View.VISIBLE);
        buildTabBar(session);

        if (TAB_INBOX.equals(activeTab) && session.isAdmin) {
            loadAdminInboxTab(session);
        } else if (TAB_DISCOVERIES.equals(activeTab) && session.isAdmin) {
            loadAdminDiscoveriesTab(session);
        } else if (TAB_DEV.equals(activeTab) && session.isAdmin) {
            loadAdminDevTab(session);
        } else if (TAB_NEW_TICKET.equals(activeTab)) {
            renderNewTicketTab(session);
        } else {
            activeTab = TAB_MY_TICKETS;
            loadMyTicketsTab(session);
        }
    }

    private void buildTabBar(SecureKeyStore.MailboxSession session) {
        tabBar.removeAllViews();
        if (session.isAdmin) {
            addTabPill(TAB_INBOX, "📥 Inbox");
        }
        addTabPill(TAB_MY_TICKETS, "📋 My Tickets");
        addTabPill(TAB_NEW_TICKET, "➕ New Ticket");
        if (session.isAdmin) {
            addTabPill(TAB_DISCOVERIES, "🔬 Discoveries");
            addTabPill(TAB_DEV, "🛠️ Dev");
        }
    }

    private void addTabPill(final String tabKey, String label) {
        boolean selected = tabKey.equals(activeTab);
        TextView pill = new TextView(activity);
        pill.setText(label);
        pill.setTextSize(12f);
        pill.setTypeface(selected ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT);
        pill.setTextColor(selected ? Color.WHITE : Color.parseColor("#90a4ae"));
        pill.setPadding(dp(12), dp(7), dp(12), dp(7));
        pill.setBackground(makePillBg(
                selected ? "#f2851d" : "#162634",
                selected ? "#f2851d" : "#29465b"));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.rightMargin = dp(6);
        pill.setLayoutParams(lp);
        pill.setOnClickListener(v -> {
            if (!tabKey.equals(activeTab)) {
                activeTab = tabKey;
                openTicketId = 0;
                openDiscoveryId = 0;
                clearPendingAttachment();
                renderCurrentState();
            }
        });
        tabBar.addView(pill);
    }

    // ==========================================================
    // AUTH SCREENS (NO API KEY / 1-TAP CONSENT)
    // ==========================================================
    private void renderNoApiKeyScreen() {
        headerTitleTv.setText("📬 Message Center");
        headerSubTv.setText("Ashport API Key Required");
        tabScroll.setVisibility(View.GONE);
        refreshBtn.setVisibility(View.GONE);
        logoutBtn.setVisibility(View.GONE);
        bodyContainer.removeAllViews();

        ScrollView scroll = makeBodyScroll();
        LinearLayout wrap = makePaddedColumn(dp(18));

        LinearLayout card = makeCard("#132738", "#29465b");
        TextView title = new TextView(activity);
        title.setText("🔑 Verify Your Ashport Account");
        title.setTextColor(Color.WHITE);
        title.setTextSize(17f);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        card.addView(title);

        TextView desc = new TextView(activity);
        desc.setText("Message Center links your support tickets and replies directly to your Ashport character.\n\n"
                + "Add your 'profile' Ashport API key in Ashport Pass first (stored AES-256 encrypted on your device), then return here for a 1-tap verification.");
        desc.setTextColor(Color.parseColor("#b0bec5"));
        desc.setTextSize(13f);
        desc.setPadding(0, dp(10), 0, dp(14));
        card.addView(desc);

        Button setupBtn = makeActionButton("🔑 Set Up Ashport API Key", "#f2851d");
        setupBtn.setOnClickListener(v -> {
            hide();
            if (hostCallbacks != null) {
                hostCallbacks.onOpenApiKeySetup();
            }
        });
        card.addView(setupBtn, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(44)));

        wrap.addView(card);
        scroll.addView(wrap);
        bodyContainer.addView(scroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
    }

    private void renderConsentScreen() {
        headerTitleTv.setText("📬 Message Center");
        headerSubTv.setText("One-Time In-Game Verification");
        tabScroll.setVisibility(View.GONE);
        refreshBtn.setVisibility(View.GONE);
        logoutBtn.setVisibility(View.GONE);
        bodyContainer.removeAllViews();

        String cachedName = getCachedPlayerName();
        int cachedId = getCachedPlayerId();
        String continueLabel;
        if (!cachedName.isEmpty() && cachedId > 0) {
            continueLabel = "🔐 Continue as " + cachedName + " [#" + cachedId + "]";
        } else if (!cachedName.isEmpty()) {
            continueLabel = "🔐 Continue as " + cachedName;
        } else {
            continueLabel = "🔐 Continue with Ashport Account";
        }

        ScrollView scroll = makeBodyScroll();
        LinearLayout wrap = makePaddedColumn(dp(18));

        LinearLayout card = makeCard("#132738", "#f2851d");
        TextView title = new TextView(activity);
        title.setText("Verify Once to Unlock Message Center");
        title.setTextColor(Color.WHITE);
        title.setTextSize(17f);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        card.addView(title);

        TextView desc = new TextView(activity);
        desc.setText("Tap below to verify your in-game Ashport identity using your saved Ashport Pass API key.\n\n"
                + "• Your API key is sent once over HTTPS to check ashport.net/v1/me in memory and is immediately discarded — never stored or logged.\n"
                + "• You receive an encrypted session token to view your ticket history, chat on threads, and receive reply alerts.\n"
                + "• Deleting or replacing your API key automatically signs out this session.");
        desc.setTextColor(Color.parseColor("#cfd8dc"));
        desc.setTextSize(13f);
        desc.setPadding(0, dp(10), 0, dp(14));
        card.addView(desc);

        TextView statusTv = new TextView(activity);
        statusTv.setTextColor(Color.parseColor("#ff8a80"));
        statusTv.setTextSize(12f);
        statusTv.setPadding(0, 0, 0, dp(10));
        statusTv.setVisibility(View.GONE);
        card.addView(statusTv);

        Button continueBtn = makeActionButton(continueLabel, "#2e7d32");
        continueBtn.setOnClickListener(v -> performOneTapAuth(continueBtn, statusTv, continueLabel));
        card.addView(continueBtn, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(46)));

        wrap.addView(card);
        scroll.addView(wrap);
        bodyContainer.addView(scroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
    }

    private void performOneTapAuth(Button btn, TextView statusTv, String originalLabel) {
        if (isBusy) return;
        final String apiKey = keyStore.getApiKey();
        if (apiKey.isEmpty()) {
            renderNoApiKeyScreen();
            return;
        }

        isBusy = true;
        btn.setEnabled(false);
        btn.setText("⏳ Verifying with Ashport...");
        statusTv.setVisibility(View.GONE);

        executor.execute(() -> {
            JSONObject body = new JSONObject();
            try {
                body.put("api_key", apiKey);
            } catch (Exception ignored) {}

            HttpResult res = httpRequestStatic("POST", "/api/mailbox/auth", null, body);
            runOnUiSafe(() -> {
                isBusy = false;
                if (res.isOk()) {
                    String token = res.json.optString("token", "");
                    int ashId = res.json.optInt("ashport_id", 0);
                    String ashName = res.json.optString("ashport_name", "");
                    String facTag = res.json.optString("faction_tag", "");
                    boolean isAdmin = res.json.optBoolean("is_admin", false);

                    keyStore.saveMailboxSession(token, ashId, ashName, facTag, isAdmin);
                    SecureKeyStore.MailboxSession session = keyStore.getMailboxSession();
                    Toast.makeText(activity, "✅ Verified as " + ashName + " [#" + ashId + "]", Toast.LENGTH_SHORT).show();
                    if (session != null) {
                        applyDeepLinkOrDefaultTab(session);
                    }
                    renderCurrentState();
                    refreshUnreadBadgeAsync(true);
                } else {
                    btn.setEnabled(true);
                    btn.setText(originalLabel);
                    statusTv.setText("⚠️ " + res.getErrorMessage());
                    statusTv.setVisibility(View.VISIBLE);
                    if (res.code == 401) {
                        onApiKeyInvalidated(activity);
                    }
                }
            });
        });
    }

    private void showDisconnectDialog() {
        final SecureKeyStore.MailboxSession session = keyStore.getMailboxSession();
        if (session == null) return;
        new AlertDialog.Builder(activity, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle("Disconnect Message Center?")
                .setMessage("Sign out " + session.ashportName + " [#" + session.ashportId + "] from Message Center?\n\nYour Ashport API key stays saved; you can reconnect anytime with 1 tap.")
                .setPositiveButton("Sign Out", (d, w) -> {
                    executor.execute(() -> httpRequestStatic("POST", "/api/mailbox/logout", session.token, new JSONObject()));
                    onApiKeyInvalidated(activity);
                    notifyUnreadChanged(0);
                    renderConsentScreen();
                    Toast.makeText(activity, "Signed out of Message Center", Toast.LENGTH_SHORT).show();
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void handleUnauthorizedSession() {
        onApiKeyInvalidated(activity);
        notifyUnreadChanged(0);
        Toast.makeText(activity, "Session expired — please verify again.", Toast.LENGTH_SHORT).show();
        renderConsentScreen();
    }

    // ==========================================================
    // TAB: MY TICKETS (USER)
    // ==========================================================
    private void loadMyTicketsTab(final SecureKeyStore.MailboxSession session) {
        showLoadingPlaceholder("Loading your tickets...");
        executor.execute(() -> {
            String path = "/api/mailbox/tickets?status=" + urlEncode(myTicketsFilter);
            HttpResult res = httpRequestStatic("GET", path, session.token, null);
            runOnUiSafe(() -> {
                if (!isShowing() || openTicketId > 0 || !TAB_MY_TICKETS.equals(activeTab)) return;
                if (res.code == 401) {
                    handleUnauthorizedSession();
                    return;
                }
                if (!res.isOk()) {
                    showErrorPlaceholder(res.getErrorMessage());
                    return;
                }
                renderMyTicketsList(res.json.optJSONArray("tickets"));
            });
        });
    }

    private void renderMyTicketsList(JSONArray tickets) {
        bodyContainer.removeAllViews();
        ScrollView scroll = makeBodyScroll();
        LinearLayout wrap = makePaddedColumn(dp(12));

        // Filter pills
        HorizontalScrollView filterScroll = new HorizontalScrollView(activity);
        filterScroll.setHorizontalScrollBarEnabled(false);
        LinearLayout filterRow = new LinearLayout(activity);
        filterRow.setOrientation(LinearLayout.HORIZONTAL);
        String[][] filters = {{"all", "All"}, {"open", "Open"}, {"done", "Done"}};
        for (String[] f : filters) {
            final String fVal = f[0];
            boolean sel = fVal.equals(myTicketsFilter);
            TextView chip = makeFilterChip(f[1], sel);
            chip.setOnClickListener(v -> {
                myTicketsFilter = fVal;
                renderCurrentState();
            });
            filterRow.addView(chip);
        }
        filterScroll.addView(filterRow);
        LinearLayout.LayoutParams fsLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        fsLp.bottomMargin = dp(10);
        wrap.addView(filterScroll, fsLp);

        if (tickets == null || tickets.length() == 0) {
            LinearLayout empty = makeCard("#132738", "#234156");
            TextView tv = new TextView(activity);
            tv.setText("📭 No tickets here yet.\nTap '➕ New Ticket' to send a suggestion, bug report, or data capture.");
            tv.setTextColor(Color.parseColor("#90a4ae"));
            tv.setTextSize(13f);
            empty.addView(tv);
            Button newBtn = makeActionButton("➕ Create New Ticket", "#f2851d");
            LinearLayout.LayoutParams bLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, dp(40));
            bLp.topMargin = dp(10);
            newBtn.setOnClickListener(v -> {
                activeTab = TAB_NEW_TICKET;
                renderCurrentState();
            });
            empty.addView(newBtn, bLp);
            wrap.addView(empty);
        } else {
            for (int i = 0; i < tickets.length(); i++) {
                JSONObject t = tickets.optJSONObject(i);
                if (t == null) continue;
                wrap.addView(buildTicketSummaryCard(t, false));
            }
        }

        scroll.addView(wrap);
        bodyContainer.addView(scroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
    }

    // ==========================================================
    // TAB: ADMIN INBOX (ADMIN ONLY)
    // ==========================================================
    private void loadAdminInboxTab(final SecureKeyStore.MailboxSession session) {
        showLoadingPlaceholder("Loading Admin Inbox...");
        executor.execute(() -> {
            String path = "/api/admin/tickets?status=" + urlEncode(adminInboxFilter);
            HttpResult res = httpRequestStatic("GET", path, session.token, null);
            runOnUiSafe(() -> {
                if (!isShowing() || openTicketId > 0 || !TAB_INBOX.equals(activeTab)) return;
                if (res.code == 401) {
                    handleUnauthorizedSession();
                    return;
                }
                if (!res.isOk()) {
                    showErrorPlaceholder(res.getErrorMessage());
                    return;
                }
                renderAdminInboxList(res.json.optJSONObject("counts"), res.json.optJSONArray("tickets"));
            });
        });
    }

    private void renderAdminInboxList(JSONObject counts, JSONArray tickets) {
        bodyContainer.removeAllViews();
        ScrollView scroll = makeBodyScroll();
        LinearLayout wrap = makePaddedColumn(dp(12));

        int cOpen = counts != null ? counts.optInt("open", 0) : 0;
        int cPend = counts != null ? counts.optInt("pending", 0) : 0;
        int cWip = counts != null ? counts.optInt("in_progress", 0) : 0;
        int cDone = counts != null ? counts.optInt("done", 0) : 0;
        int cDism = counts != null ? counts.optInt("dismissed", 0) : 0;
        int cTot = counts != null ? counts.optInt("total", 0) : 0;

        HorizontalScrollView filterScroll = new HorizontalScrollView(activity);
        filterScroll.setHorizontalScrollBarEnabled(false);
        LinearLayout filterRow = new LinearLayout(activity);
        filterRow.setOrientation(LinearLayout.HORIZONTAL);
        String[][] filters = {
                {"open", "Open (" + cOpen + ")"},
                {"pending", "Pending (" + cPend + ")"},
                {"in_progress", "WIP (" + cWip + ")"},
                {"done", "Done (" + cDone + ")"},
                {"dismissed", "Dismissed (" + cDism + ")"},
                {"all", "All (" + cTot + ")"}
        };
        for (String[] f : filters) {
            final String fVal = f[0];
            TextView chip = makeFilterChip(f[1], fVal.equals(adminInboxFilter));
            chip.setOnClickListener(v -> {
                adminInboxFilter = fVal;
                renderCurrentState();
            });
            filterRow.addView(chip);
        }
        filterScroll.addView(filterRow);
        LinearLayout.LayoutParams fsLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        fsLp.bottomMargin = dp(10);
        wrap.addView(filterScroll, fsLp);

        if (tickets == null || tickets.length() == 0) {
            LinearLayout empty = makeCard("#132738", "#234156");
            TextView tv = new TextView(activity);
            tv.setText("📭 No tickets match '" + adminInboxFilter + "'.");
            tv.setTextColor(Color.parseColor("#90a4ae"));
            tv.setTextSize(13f);
            empty.addView(tv);
            wrap.addView(empty);
        } else {
            for (int i = 0; i < tickets.length(); i++) {
                JSONObject t = tickets.optJSONObject(i);
                if (t == null) continue;
                wrap.addView(buildTicketSummaryCard(t, true));
            }
        }

        scroll.addView(wrap);
        bodyContainer.addView(scroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
    }

    private View buildTicketSummaryCard(JSONObject t, final boolean asAdmin) {
        final int tid = t.optInt("id", 0);
        String cat = t.optString("category", "suggestion");
        String status = t.optString("status", "pending");
        String preview = t.optString("message_preview", "(No message)");
        boolean unread = t.optBoolean("unread", false);
        boolean hasAtt = t.optBoolean("has_attachment", false);
        int replyCount = t.optInt("reply_count", 0);
        int privCount = t.optInt("private_note_count", 0);
        long activityTs = t.optLong("last_activity_at", t.optLong("created_at", 0L));

        LinearLayout card = makeCard(
                unread ? "#183044" : "#132738",
                unread ? "#f2851d" : "#234156");

        LinearLayout topRow = new LinearLayout(activity);
        topRow.setOrientation(LinearLayout.HORIZONTAL);
        topRow.setGravity(Gravity.CENTER_VERTICAL);

        String titleText = (unread ? "🟠 " : "") + "#" + tid + "  " + categoryEmoji(cat) + " " + categoryLabel(cat);
        TextView titleTv = new TextView(activity);
        titleTv.setText(titleText);
        titleTv.setTextColor(Color.WHITE);
        titleTv.setTextSize(13f);
        titleTv.setTypeface(Typeface.DEFAULT_BOLD);
        topRow.addView(titleTv, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView statusBadge = makeStatusBadge(status);
        topRow.addView(statusBadge);
        card.addView(topRow);

        if (asAdmin) {
            String sName = t.optString("sender_name", "").trim();
            int sId = t.isNull("sender_ashport_id") ? 0 : t.optInt("sender_ashport_id", 0);
            String fTag = t.optString("faction_tag", "").trim();
            String trust = t.optString("trust_level", "community");
            String who = ("verified".equals(trust) ? "✅ " : "🌐 ")
                    + (!sName.isEmpty() ? sName : "Anonymous")
                    + (sId > 0 ? " [#" + sId + "]" : "")
                    + (!fTag.isEmpty() ? " [" + fTag + "]" : "");
            TextView senderTv = new TextView(activity);
            senderTv.setText(who);
            senderTv.setTextColor(Color.parseColor("#64b5f6"));
            senderTv.setTextSize(11f);
            senderTv.setPadding(0, dp(3), 0, 0);
            card.addView(senderTv);
        }

        TextView prevTv = new TextView(activity);
        prevTv.setText(preview);
        prevTv.setTextColor(Color.parseColor("#cfd8dc"));
        prevTv.setTextSize(13f);
        prevTv.setMaxLines(2);
        prevTv.setEllipsize(TextUtils.TruncateAt.END);
        prevTv.setPadding(0, dp(5), 0, dp(5));
        card.addView(prevTv);

        StringBuilder meta = new StringBuilder();
        meta.append(formatRelativeTime(activityTs));
        if (replyCount > 0) meta.append(" • 💬 ").append(replyCount);
        if (asAdmin && privCount > 0) meta.append(" • 🔒 ").append(privCount);
        if (hasAtt) meta.append(" • 📎");

        TextView metaTv = new TextView(activity);
        metaTv.setText(meta.toString());
        metaTv.setTextColor(Color.parseColor("#78909c"));
        metaTv.setTextSize(11f);
        card.addView(metaTv);

        card.setOnClickListener(v -> {
            openTicketId = tid;
            openTicketAsAdmin = asAdmin;
            clearPendingAttachment();
            renderCurrentState();
        });
        return card;
    }

    // ==========================================================
    // TAB: NEW TICKET
    // ==========================================================
    private void renderNewTicketTab(final SecureKeyStore.MailboxSession session) {
        bodyContainer.removeAllViews();
        clearPendingAttachment();

        ScrollView scroll = makeBodyScroll();
        LinearLayout wrap = makePaddedColumn(dp(14));

        TextView whoPill = new TextView(activity);
        whoPill.setText("✅ Submitting as " + session.ashportName + " [#" + session.ashportId + "]"
                + (!session.factionTag.isEmpty() ? " [" + session.factionTag + "]" : ""));
        whoPill.setTextColor(Color.parseColor("#69f0ae"));
        whoPill.setTextSize(12f);
        whoPill.setPadding(dp(10), dp(6), dp(10), dp(6));
        whoPill.setBackground(makePillBg("#143326", "#2e7d32"));
        LinearLayout.LayoutParams wpLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        wpLp.bottomMargin = dp(12);
        wrap.addView(whoPill, wpLp);

        wrap.addView(makeLabel("Category"));
        Spinner categorySpinner = makeDarkSpinner(CATEGORY_LABELS, 0);
        LinearLayout.LayoutParams spinLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(42));
        spinLp.bottomMargin = dp(10);
        wrap.addView(categorySpinner, spinLp);

        wrap.addView(makeLabel("Message"));
        EditText messageInput = makeStyledEditText("Describe your idea, bug, or what data you're sharing...", "", true);
        messageInput.setMinLines(4);
        messageInput.setMaxLines(8);
        LinearLayout.LayoutParams msgLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        msgLp.bottomMargin = dp(10);
        wrap.addView(messageInput, msgLp);

        CheckBox includeContextCb = new CheckBox(activity);
        includeContextCb.setText("Include app/device info & current page URL");
        includeContextCb.setTextColor(Color.parseColor("#cfd8dc"));
        includeContextCb.setTextSize(12f);
        includeContextCb.setChecked(true);
        wrap.addView(includeContextCb);

        if (!currentPageUrl.isEmpty()) {
            TextView urlPreview = new TextView(activity);
            urlPreview.setText("Page: " + currentPageUrl);
            urlPreview.setTextColor(Color.parseColor("#64b5f6"));
            urlPreview.setTextSize(11f);
            urlPreview.setPadding(dp(4), 0, 0, dp(8));
            wrap.addView(urlPreview);
        }

        Button toggleDataBtn = makeActionButton("📋 + Paste JSON / Text Data (Optional)", "#263c4f");
        LinearLayout.LayoutParams tdLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(36));
        tdLp.topMargin = dp(4);
        tdLp.bottomMargin = dp(8);
        wrap.addView(toggleDataBtn, tdLp);

        EditText dataInput = makeStyledEditText("Paste raw JSON, logs, or capture text here...", "", true);
        dataInput.setMinLines(3);
        dataInput.setMaxLines(6);
        dataInput.setTypeface(Typeface.MONOSPACE);
        dataInput.setTextSize(11f);
        dataInput.setVisibility(View.GONE);
        LinearLayout.LayoutParams dataLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        dataLp.bottomMargin = dp(10);
        wrap.addView(dataInput, dataLp);

        toggleDataBtn.setOnClickListener(v -> {
            boolean show = dataInput.getVisibility() != View.VISIBLE;
            dataInput.setVisibility(show ? View.VISIBLE : View.GONE);
            toggleDataBtn.setText(show ? "📋 Hide Pasted Data Box" : "📋 + Paste JSON / Text Data (Optional)");
        });

        addAttachmentPickerWidgets(wrap);

        TextView statusTv = new TextView(activity);
        statusTv.setTextColor(Color.parseColor("#ff8a80"));
        statusTv.setTextSize(12f);
        statusTv.setVisibility(View.GONE);
        statusTv.setPadding(0, dp(4), 0, dp(6));
        wrap.addView(statusTv);

        Button submitBtn = makeActionButton("📤 Submit Ticket", "#f2851d");
        submitBtn.setOnClickListener(v -> {
            if (isBusy) return;
            String msg = messageInput.getText().toString().trim();
            String pasted = dataInput.getText().toString().trim();
            if (msg.isEmpty() && pasted.isEmpty() && pendingAttachText == null) {
                statusTv.setText("⚠️ Please enter a message, paste data, or attach a file.");
                statusTv.setVisibility(View.VISIBLE);
                return;
            }
            int idx = categorySpinner.getSelectedItemPosition();
            String cat = (idx >= 0 && idx < CATEGORY_VALUES.length) ? CATEGORY_VALUES[idx] : "suggestion";

            JSONObject body = new JSONObject();
            try {
                body.put("source", "ashportpass");
                body.put("category", cat);
                body.put("message", msg);
                if (includeContextCb.isChecked()) {
                    if (!currentPageUrl.isEmpty()) body.put("page_url", currentPageUrl);
                    JSONObject dev = new JSONObject();
                    dev.put("app_version", currentAppVersion);
                    dev.put("android_version", Build.VERSION.RELEASE + " (API " + Build.VERSION.SDK_INT + ")");
                    dev.put("device_model", Build.MANUFACTURER + " " + Build.MODEL);
                    body.put("device_info", dev);
                }
                if (!pasted.isEmpty()) body.put("data_text", pasted);
                if (pendingAttachText != null && !pendingAttachText.isEmpty()) {
                    JSONObject att = new JSONObject();
                    att.put("name", pendingAttachName.isEmpty() ? "attachment.txt" : pendingAttachName);
                    att.put("content", pendingAttachText);
                    body.put("attachment", att);
                }
            } catch (Exception e) {
                statusTv.setText("⚠️ Failed to build request payload.");
                statusTv.setVisibility(View.VISIBLE);
                return;
            }

            isBusy = true;
            submitBtn.setEnabled(false);
            submitBtn.setText("⏳ Submitting...");
            statusTv.setVisibility(View.GONE);

            executor.execute(() -> {
                HttpResult res = httpRequestStatic("POST", "/api/mailbox/tickets", session.token, body);
                runOnUiSafe(() -> {
                    isBusy = false;
                    if (res.code == 401) {
                        handleUnauthorizedSession();
                        return;
                    }
                    if (res.isOk()) {
                        int tid = res.json.optInt("ticket_id", 0);
                        clearPendingAttachment();
                        Toast.makeText(activity, "✅ Ticket #" + tid + " created!", Toast.LENGTH_SHORT).show();
                        activeTab = TAB_MY_TICKETS;
                        openTicketId = tid;
                        openTicketAsAdmin = session.isAdmin;
                        renderCurrentState();
                        refreshUnreadBadgeAsync(true);
                    } else {
                        submitBtn.setEnabled(true);
                        submitBtn.setText("📤 Submit Ticket");
                        statusTv.setText("⚠️ " + res.getErrorMessage());
                        statusTv.setVisibility(View.VISIBLE);
                    }
                });
            });
        });
        wrap.addView(submitBtn, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(44)));

        scroll.addView(wrap);
        bodyContainer.addView(scroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
    }

    // ==========================================================
    // DETAIL VIEW: TICKET THREAD + REPLY COMPOSER
    // ==========================================================
    private void loadTicketDetailView(final SecureKeyStore.MailboxSession session,
                                      final int ticketId, final boolean asAdmin) {
        showLoadingPlaceholder("Loading Ticket #" + ticketId + "...");
        executor.execute(() -> {
            String path = (asAdmin && session.isAdmin)
                    ? "/api/admin/tickets/" + ticketId
                    : "/api/mailbox/tickets/" + ticketId;
            HttpResult res = httpRequestStatic("GET", path, session.token, null);
            runOnUiSafe(() -> {
                if (!isShowing() || openTicketId != ticketId) return;
                if (res.code == 401) {
                    handleUnauthorizedSession();
                    return;
                }
                if (!res.isOk()) {
                    showErrorPlaceholder(res.getErrorMessage());
                    return;
                }
                JSONObject ticket = res.json.optJSONObject("ticket");
                if (ticket == null) {
                    showErrorPlaceholder("Invalid ticket response.");
                    return;
                }
                renderTicketDetail(session, ticket, asAdmin && session.isAdmin);
                refreshUnreadBadgeAsync(true);
            });
        });
    }

    private void renderTicketDetail(final SecureKeyStore.MailboxSession session,
                                    final JSONObject ticket, final boolean asAdmin) {
        bodyContainer.removeAllViews();
        clearPendingAttachment();

        final int tid = ticket.optInt("id", openTicketId);
        String cat = ticket.optString("category", "suggestion");
        final String status = ticket.optString("status", "pending");
        String senderName = ticket.optString("sender_name", "").trim();
        int senderId = ticket.isNull("sender_ashport_id") ? 0 : ticket.optInt("sender_ashport_id", 0);
        String facTag = ticket.optString("faction_tag", "").trim();
        long createdAt = ticket.optLong("created_at", 0L);

        // Gather all attachments/pasted data across ticket + replies for bulk save
        final List<ExportItem> allAttachments = new ArrayList<>();
        String initData = ticket.isNull("data_text") ? null : ticket.optString("data_text", null);
        String initAttName = ticket.optString("attachment_name", "");
        String initAttText = ticket.isNull("attachment_text") ? null : ticket.optString("attachment_text", null);
        if (initData != null && !initData.isEmpty()) {
            allAttachments.add(new ExportItem(
                    "ticket_" + tid + "_pasted." + guessTextExtension(initData), initData));
        }
        if (initAttText != null && !initAttText.isEmpty()) {
            String fname = !initAttName.isEmpty() ? initAttName : ("ticket_" + tid + "_attachment.txt");
            allAttachments.add(new ExportItem("ticket_" + tid + "_" + sanitizeFilename(fname), initAttText));
        }

        JSONArray messages = ticket.optJSONArray("messages");
        if (messages != null) {
            for (int i = 0; i < messages.length(); i++) {
                JSONObject m = messages.optJSONObject(i);
                if (m == null) continue;
                int mid = m.optInt("id", i + 1);
                String mData = m.isNull("data_text") ? null : m.optString("data_text", null);
                String mAttName = m.optString("attachment_name", "");
                String mAttText = m.isNull("attachment_text") ? null : m.optString("attachment_text", null);
                if (mData != null && !mData.isEmpty()) {
                    allAttachments.add(new ExportItem(
                            "ticket_" + tid + "_msg" + mid + "_pasted." + guessTextExtension(mData), mData));
                }
                if (mAttText != null && !mAttText.isEmpty()) {
                    String fname = !mAttName.isEmpty() ? mAttName : ("msg" + mid + "_attachment.txt");
                    allAttachments.add(new ExportItem("ticket_" + tid + "_msg" + mid + "_" + sanitizeFilename(fname), mAttText));
                }
            }
        }

        ScrollView scroll = makeBodyScroll();
        LinearLayout wrap = makePaddedColumn(dp(12));

        // 1. Metadata Header Card
        LinearLayout metaCard = makeCard("#132738", "#29465b");
        LinearLayout topRow = new LinearLayout(activity);
        topRow.setOrientation(LinearLayout.HORIZONTAL);
        topRow.setGravity(Gravity.CENTER_VERTICAL);

        TextView catTv = new TextView(activity);
        catTv.setText(categoryEmoji(cat) + " " + categoryLabel(cat) + "  •  #" + tid);
        catTv.setTextColor(Color.WHITE);
        catTv.setTextSize(14f);
        catTv.setTypeface(Typeface.DEFAULT_BOLD);
        topRow.addView(catTv, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        topRow.addView(makeStatusBadge(status));
        metaCard.addView(topRow);

        String who = (!senderName.isEmpty() ? senderName : "Anonymous")
                + (senderId > 0 ? " [#" + senderId + "]" : "")
                + (!facTag.isEmpty() ? " [" + facTag + "]" : "");
        TextView metaLine = new TextView(activity);
        metaLine.setText("From: " + who + " • " + formatAbsoluteTime(createdAt));
        metaLine.setTextColor(Color.parseColor("#90a4ae"));
        metaLine.setTextSize(11f);
        metaLine.setPadding(0, dp(4), 0, 0);
        metaCard.addView(metaLine);

        String pageUrl = ticket.optString("page_url", "").trim();
        if (!pageUrl.isEmpty()) {
            TextView urlTv = new TextView(activity);
            urlTv.setText("URL: " + pageUrl);
            urlTv.setTextColor(Color.parseColor("#64b5f6"));
            urlTv.setTextSize(11f);
            urlTv.setPadding(0, dp(2), 0, 0);
            metaCard.addView(urlTv);
        }

        if (allAttachments.size() >= 2) {
            Button saveAllBtn = makeActionButton(
                    "📦 Save All Attachments (" + allAttachments.size() + ") to Downloads", "#2b4c65");
            LinearLayout.LayoutParams saLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, dp(36));
            saLp.topMargin = dp(8);
            saveAllBtn.setOnClickListener(v -> saveBatchToDownloadsAsync(allAttachments));
            metaCard.addView(saveAllBtn, saLp);
        }

        if (asAdmin) {
            JSONObject devInfo = ticket.optJSONObject("device_info");
            if (devInfo != null) {
                String devLine = "App v" + devInfo.optString("app_version", "?")
                        + " • Android " + devInfo.optString("android_version", "?")
                        + " • " + devInfo.optString("device_model", "?");
                TextView devTv = new TextView(activity);
                devTv.setText(devLine);
                devTv.setTextColor(Color.parseColor("#78909c"));
                devTv.setTextSize(11f);
                devTv.setPadding(0, dp(2), 0, 0);
                metaCard.addView(devTv);
            }

            // Admin Status & Resolution Note Controls
            View div = new View(activity);
            div.setBackgroundColor(Color.parseColor("#234156"));
            LinearLayout.LayoutParams dLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1));
            dLp.topMargin = dp(8);
            dLp.bottomMargin = dp(8);
            metaCard.addView(div, dLp);

            LinearLayout ctrlRow = new LinearLayout(activity);
            ctrlRow.setOrientation(LinearLayout.HORIZONTAL);
            ctrlRow.setGravity(Gravity.CENTER_VERTICAL);

            int curIdx = 0;
            for (int i = 0; i < STATUS_VALUES.length; i++) {
                if (STATUS_VALUES[i].equals(status)) {
                    curIdx = i;
                    break;
                }
            }
            Spinner statusSpinner = makeDarkSpinner(STATUS_LABELS, curIdx);
            LinearLayout.LayoutParams spLp = new LinearLayout.LayoutParams(0, dp(40), 1f);
            spLp.rightMargin = dp(8);
            ctrlRow.addView(statusSpinner, spLp);

            Button saveStatusBtn = makeActionButton("Save Status", "#2b4c65");
            ctrlRow.addView(saveStatusBtn, new LinearLayout.LayoutParams(dp(110), dp(40)));
            metaCard.addView(ctrlRow);

            EditText resNoteInput = makeStyledEditText(
                    "Internal resolution note (admin only)...",
                    ticket.optString("resolution_note", ""),
                    false);
            LinearLayout.LayoutParams rnLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            rnLp.topMargin = dp(6);
            metaCard.addView(resNoteInput, rnLp);

            saveStatusBtn.setOnClickListener(v -> {
                if (isBusy) return;
                int selIdx = statusSpinner.getSelectedItemPosition();
                String nextStatus = (selIdx >= 0 && selIdx < STATUS_VALUES.length)
                        ? STATUS_VALUES[selIdx] : status;
                String noteVal = resNoteInput.getText().toString().trim();
                JSONObject body = new JSONObject();
                try {
                    body.put("status", nextStatus);
                    body.put("resolution_note", noteVal);
                } catch (Exception ignored) {}

                isBusy = true;
                saveStatusBtn.setEnabled(false);
                saveStatusBtn.setText("⏳");
                executor.execute(() -> {
                    HttpResult res = httpRequestStatic("POST", "/api/admin/tickets/" + tid + "/status", session.token, body);
                    runOnUiSafe(() -> {
                        isBusy = false;
                        if (res.code == 401) {
                            handleUnauthorizedSession();
                            return;
                        }
                        if (res.isOk()) {
                            Toast.makeText(activity, "✅ Status updated to " + nextStatus, Toast.LENGTH_SHORT).show();
                            loadTicketDetailView(session, tid, true);
                        } else {
                            saveStatusBtn.setEnabled(true);
                            saveStatusBtn.setText("Save Status");
                            Toast.makeText(activity, "⚠️ " + res.getErrorMessage(), Toast.LENGTH_LONG).show();
                        }
                    });
                });
            });
        }
        wrap.addView(metaCard);

        // 2. Initial Ticket Message Bubble
        wrap.addView(buildMessageBubble(
                "👤 " + (!senderName.isEmpty() ? senderName : "User"),
                formatAbsoluteTime(createdAt),
                ticket.optString("message", ""),
                initData,
                initAttName,
                initAttText,
                "ticket_" + tid,
                "#132738",
                "#29465b",
                "#90caf9"
        ));

        // 3. Thread Replies
        if (messages != null) {
            for (int i = 0; i < messages.length(); i++) {
                JSONObject m = messages.optJSONObject(i);
                if (m == null) continue;
                int mid = m.optInt("id", i + 1);
                boolean isPriv = m.optBoolean("is_private", false);
                boolean isAdminAuthor = "admin".equalsIgnoreCase(m.optString("author_role", "user"));
                String authorName = m.optString("author_name", isAdminAuthor ? "Rostoll" : "User");
                String authorLabel;
                String bgHex;
                String borderHex;
                String hdrColor;
                if (isPriv) {
                    authorLabel = "🔒 Private Note (" + authorName + ") — hidden from user";
                    bgHex = "#2b2416";
                    borderHex = "#f59e0b";
                    hdrColor = "#fcd34d";
                } else if (isAdminAuthor) {
                    authorLabel = "🛠️ " + authorName + " (Dev)";
                    bgHex = "#163246";
                    borderHex = "#64b5f6";
                    hdrColor = "#90caf9";
                } else {
                    authorLabel = "👤 " + authorName;
                    bgHex = "#132738";
                    borderHex = "#29465b";
                    hdrColor = "#cfd8dc";
                }
                wrap.addView(buildMessageBubble(
                        authorLabel,
                        formatAbsoluteTime(m.optLong("created_at", 0L)),
                        m.optString("body", ""),
                        m.isNull("data_text") ? null : m.optString("data_text", null),
                        m.optString("attachment_name", ""),
                        m.isNull("attachment_text") ? null : m.optString("attachment_text", null),
                        "ticket_" + tid + "_msg" + mid,
                        bgHex,
                        borderHex,
                        hdrColor
                ));
            }
        }

        // 4. Reply Composer Card
        LinearLayout composer = makeCard("#102130", "#29465b");
        TextView compTitle = new TextView(activity);
        compTitle.setText(asAdmin ? "💬 Reply or Add Private Note" : "💬 Add Reply");
        compTitle.setTextColor(Color.parseColor("#f2851d"));
        compTitle.setTextSize(12f);
        compTitle.setTypeface(Typeface.DEFAULT_BOLD);
        compTitle.setPadding(0, 0, 0, dp(6));
        composer.addView(compTitle);

        if (!asAdmin && ("done".equals(status) || "dismissed".equals(status))) {
            TextView reopenHint = new TextView(activity);
            reopenHint.setText("ℹ️ This ticket is currently " + status + ". Sending a reply will automatically reopen it.");
            reopenHint.setTextColor(Color.parseColor("#ffd54f"));
            reopenHint.setTextSize(11f);
            reopenHint.setPadding(0, 0, 0, dp(6));
            composer.addView(reopenHint);
        }

        final CheckBox privateCb;
        if (asAdmin) {
            privateCb = new CheckBox(activity);
            privateCb.setText("🔒 Private Note (visible only to you)");
            privateCb.setTextColor(Color.parseColor("#fcd34d"));
            privateCb.setTextSize(12f);
            composer.addView(privateCb);
        } else {
            privateCb = null;
        }

        EditText replyInput = makeStyledEditText("Write a reply...", "", true);
        replyInput.setMinLines(3);
        replyInput.setMaxLines(7);
        LinearLayout.LayoutParams riLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        riLp.topMargin = dp(4);
        riLp.bottomMargin = dp(8);
        composer.addView(replyInput, riLp);

        Button togglePasteBtn = makeActionButton("📋 + Paste JSON / Text Data", "#263c4f");
        LinearLayout.LayoutParams tpLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(34));
        tpLp.bottomMargin = dp(6);
        composer.addView(togglePasteBtn, tpLp);

        EditText pasteInput = makeStyledEditText("Paste JSON or log text...", "", true);
        pasteInput.setMinLines(2);
        pasteInput.setMaxLines(5);
        pasteInput.setTypeface(Typeface.MONOSPACE);
        pasteInput.setTextSize(11f);
        pasteInput.setVisibility(View.GONE);
        LinearLayout.LayoutParams piLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        piLp.bottomMargin = dp(8);
        composer.addView(pasteInput, piLp);

        togglePasteBtn.setOnClickListener(v -> {
            boolean show = pasteInput.getVisibility() != View.VISIBLE;
            pasteInput.setVisibility(show ? View.VISIBLE : View.GONE);
            togglePasteBtn.setText(show ? "📋 Hide Pasted Data" : "📋 + Paste JSON / Text Data");
        });

        addAttachmentPickerWidgets(composer);

        TextView replyErrTv = new TextView(activity);
        replyErrTv.setTextColor(Color.parseColor("#ff8a80"));
        replyErrTv.setTextSize(12f);
        replyErrTv.setVisibility(View.GONE);
        replyErrTv.setPadding(0, dp(2), 0, dp(6));
        composer.addView(replyErrTv);

        Button sendReplyBtn = makeActionButton("📤 Send Reply", "#f2851d");
        if (privateCb != null) {
            privateCb.setOnCheckedChangeListener((b, checked) -> {
                sendReplyBtn.setText(checked ? "🔒 Save Private Note" : "📤 Send Public Reply");
                GradientDrawable bg = new GradientDrawable();
                bg.setColor(Color.parseColor(checked ? "#b45309" : "#f2851d"));
                bg.setCornerRadius(dp(6));
                sendReplyBtn.setBackground(bg);
            });
        }
        sendReplyBtn.setOnClickListener(v -> {
            if (isBusy) return;
            String textBody = replyInput.getText().toString().trim();
            String pasted = pasteInput.getText().toString().trim();
            if (textBody.isEmpty() && pasted.isEmpty() && pendingAttachText == null) {
                replyErrTv.setText("⚠️ Enter a reply, paste data, or attach a file.");
                replyErrTv.setVisibility(View.VISIBLE);
                return;
            }
            boolean isPriv = privateCb != null && privateCb.isChecked();
            JSONObject body = new JSONObject();
            try {
                body.put("body", textBody);
                if (asAdmin) body.put("is_private", isPriv);
                if (!pasted.isEmpty()) body.put("data_text", pasted);
                if (pendingAttachText != null && !pendingAttachText.isEmpty()) {
                    JSONObject att = new JSONObject();
                    att.put("name", pendingAttachName.isEmpty() ? "attachment.txt" : pendingAttachName);
                    att.put("content", pendingAttachText);
                    body.put("attachment", att);
                }
            } catch (Exception e) {
                replyErrTv.setText("⚠️ Failed to build reply payload.");
                replyErrTv.setVisibility(View.VISIBLE);
                return;
            }

            isBusy = true;
            sendReplyBtn.setEnabled(false);
            sendReplyBtn.setText("⏳ Sending...");
            replyErrTv.setVisibility(View.GONE);

            final String path = asAdmin
                    ? "/api/admin/tickets/" + tid + "/reply"
                    : "/api/mailbox/tickets/" + tid + "/reply";

            executor.execute(() -> {
                HttpResult res = httpRequestStatic("POST", path, session.token, body);
                runOnUiSafe(() -> {
                    isBusy = false;
                    if (res.code == 401) {
                        handleUnauthorizedSession();
                        return;
                    }
                    if (res.isOk()) {
                        clearPendingAttachment();
                        boolean reopened = res.json.optBoolean("reopened", false);
                        Toast.makeText(activity,
                                isPriv ? "🔒 Private note saved"
                                        : (reopened ? "✅ Reply sent & ticket reopened!" : "✅ Reply sent!"),
                                Toast.LENGTH_SHORT).show();
                        loadTicketDetailView(session, tid, asAdmin);
                    } else {
                        sendReplyBtn.setEnabled(true);
                        sendReplyBtn.setText(isPriv ? "🔒 Save Private Note" : "📤 Send Reply");
                        replyErrTv.setText("⚠️ " + res.getErrorMessage());
                        replyErrTv.setVisibility(View.VISIBLE);
                    }
                });
            });
        });
        composer.addView(sendReplyBtn, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(42)));
        wrap.addView(composer);

        scroll.addView(wrap);
        bodyContainer.addView(scroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
    }

    private View buildMessageBubble(String authorLabel, String timeText, String bodyText,
                                    final String dataText, final String attachName, final String attachText,
                                    final String filePrefix,
                                    String bgHex, String borderHex, String authorColorHex) {
        LinearLayout card = makeCard(bgHex, borderHex);

        LinearLayout hdr = new LinearLayout(activity);
        hdr.setOrientation(LinearLayout.HORIZONTAL);
        hdr.setGravity(Gravity.CENTER_VERTICAL);

        TextView aTv = new TextView(activity);
        aTv.setText(authorLabel);
        aTv.setTextColor(Color.parseColor(authorColorHex));
        aTv.setTextSize(12f);
        aTv.setTypeface(Typeface.DEFAULT_BOLD);
        hdr.addView(aTv, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView tTv = new TextView(activity);
        tTv.setText(timeText);
        tTv.setTextColor(Color.parseColor("#78909c"));
        tTv.setTextSize(10f);
        hdr.addView(tTv);
        card.addView(hdr);

        if (bodyText != null && !bodyText.trim().isEmpty()) {
            TextView bTv = new TextView(activity);
            bTv.setText(bodyText.trim());
            bTv.setTextColor(Color.WHITE);
            bTv.setTextSize(13f);
            bTv.setTextIsSelectable(true);
            bTv.setPadding(0, dp(6), 0, dp(4));
            card.addView(bTv);
        } else {
            TextView emptyTv = new TextView(activity);
            emptyTv.setText("(Attachment / data only)");
            emptyTv.setTextColor(Color.parseColor("#90a4ae"));
            emptyTv.setTextSize(12f);
            emptyTv.setPadding(0, dp(4), 0, dp(4));
            card.addView(emptyTv);
        }

        if (dataText != null && !dataText.isEmpty()) {
            double kb = dataText.getBytes(StandardCharsets.UTF_8).length / 1024.0;
            final String saveName = filePrefix + "_pasted." + guessTextExtension(dataText);
            Button viewDataBtn = makeActionButton(
                    String.format(Locale.US, "📋 View Pasted Data (%.1f KB)", kb), "#263c4f");
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, dp(34));
            lp.topMargin = dp(4);
            viewDataBtn.setOnClickListener(v -> showTextViewerDialog("📋 Pasted Data", saveName, dataText));
            card.addView(viewDataBtn, lp);
        }

        if (attachText != null && !attachText.isEmpty()) {
            final String fname = (attachName != null && !attachName.isEmpty()) ? attachName : "attachment.txt";
            final String saveName = filePrefix + "_" + sanitizeFilename(fname);
            double kb = attachText.getBytes(StandardCharsets.UTF_8).length / 1024.0;
            Button viewAttBtn = makeActionButton(
                    String.format(Locale.US, "📎 View %s (%.1f KB)", fname, kb), "#2b4c65");
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, dp(34));
            lp.topMargin = dp(4);
            viewAttBtn.setOnClickListener(v -> showTextViewerDialog("📎 " + fname, saveName, attachText));
            card.addView(viewAttBtn, lp);
        }

        return card;
    }

    // ==========================================================
    // TAB: DISCOVERIES (ADMIN ONLY)
    // ==========================================================
    private void loadAdminDiscoveriesTab(final SecureKeyStore.MailboxSession session) {
        showLoadingPlaceholder("Loading Script Discoveries...");
        executor.execute(() -> {
            String path = "/api/admin/discoveries?reviewed=" + urlEncode(discoveriesReviewedFilter)
                    + "&script=" + urlEncode(discoveriesScriptFilter);
            HttpResult res = httpRequestStatic("GET", path, session.token, null);
            runOnUiSafe(() -> {
                if (!isShowing() || openDiscoveryId > 0 || !TAB_DISCOVERIES.equals(activeTab)) return;
                if (res.code == 401) {
                    handleUnauthorizedSession();
                    return;
                }
                if (!res.isOk()) {
                    showErrorPlaceholder(res.getErrorMessage());
                    return;
                }
                renderAdminDiscoveriesList(
                        session,
                        res.json.optJSONArray("scripts"),
                        res.json.optJSONArray("discoveries"));
            });
        });
    }

    private void renderAdminDiscoveriesList(final SecureKeyStore.MailboxSession session,
                                            JSONArray scripts, JSONArray discoveries) {
        bodyContainer.removeAllViews();
        ScrollView scroll = makeBodyScroll();
        LinearLayout wrap = makePaddedColumn(dp(12));

        // Review state filter row
        HorizontalScrollView revScroll = new HorizontalScrollView(activity);
        revScroll.setHorizontalScrollBarEnabled(false);
        LinearLayout revRow = new LinearLayout(activity);
        revRow.setOrientation(LinearLayout.HORIZONTAL);
        String[][] revFilters = {{"0", "Unreviewed"}, {"all", "All"}, {"1", "Reviewed"}};
        for (String[] rf : revFilters) {
            final String val = rf[0];
            TextView chip = makeFilterChip(rf[1], val.equals(discoveriesReviewedFilter));
            chip.setOnClickListener(v -> {
                discoveriesReviewedFilter = val;
                renderCurrentState();
            });
            revRow.addView(chip);
        }
        revScroll.addView(revRow);
        LinearLayout.LayoutParams rLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rLp.bottomMargin = dp(8);
        wrap.addView(revScroll, rLp);

        // Script filter chips
        if (scripts != null && scripts.length() > 0) {
            HorizontalScrollView scScroll = new HorizontalScrollView(activity);
            scScroll.setHorizontalScrollBarEnabled(false);
            LinearLayout scRow = new LinearLayout(activity);
            scRow.setOrientation(LinearLayout.HORIZONTAL);
            TextView allChip = makeFilterChip("All Scripts", "all".equals(discoveriesScriptFilter));
            allChip.setOnClickListener(v -> {
                discoveriesScriptFilter = "all";
                renderCurrentState();
            });
            scRow.addView(allChip);
            for (int i = 0; i < scripts.length(); i++) {
                JSONObject s = scripts.optJSONObject(i);
                if (s == null) continue;
                final String slug = s.optString("script", "");
                int unrev = s.optInt("unreviewed", 0);
                int tot = s.optInt("total", 0);
                String lbl = slug + " (" + unrev + "/" + tot + ")";
                TextView chip = makeFilterChip(lbl, slug.equals(discoveriesScriptFilter));
                chip.setOnClickListener(v -> {
                    discoveriesScriptFilter = slug;
                    renderCurrentState();
                });
                scRow.addView(chip);
            }
            scScroll.addView(scRow);
            LinearLayout.LayoutParams sLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            sLp.bottomMargin = dp(10);
            wrap.addView(scScroll, sLp);
        }

        // Bulk Export Button (2-option picker: Save .json to Downloads / Copy JSON)
        int shownCount = discoveries != null ? discoveries.length() : 0;
        if (shownCount > 0) {
            Button exportBtn = makeActionButton(
                    "📦 Export Filtered (" + shownCount + ") — Save or Copy JSON", "#2b4c65");
            LinearLayout.LayoutParams eLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, dp(38));
            eLp.bottomMargin = dp(8);
            exportBtn.setOnClickListener(v -> showExportDiscoveriesPicker(session, shownCount));
            wrap.addView(exportBtn, eLp);
        }

        // Action bar (Mark all reviewed / Clear reviewed)
        LinearLayout actRow = new LinearLayout(activity);
        actRow.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams aLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        aLp.bottomMargin = dp(10);

        Button markAllBtn = makeActionButton("✓ Mark All Reviewed", "#2e7d32");
        LinearLayout.LayoutParams b1 = new LinearLayout.LayoutParams(0, dp(36), 1f);
        b1.rightMargin = dp(6);
        markAllBtn.setOnClickListener(v -> {
            JSONObject body = new JSONObject();
            try {
                body.put("script", discoveriesScriptFilter);
            } catch (Exception ignored) {}
            executor.execute(() -> {
                HttpResult res = httpRequestStatic("POST", "/api/admin/discoveries/review_all", session.token, body);
                runOnUiSafe(() -> {
                    if (res.code == 401) {
                        handleUnauthorizedSession();
                        return;
                    }
                    if (res.isOk()) {
                        Toast.makeText(activity, "✅ Marked " + res.json.optInt("updated", 0) + " reviewed", Toast.LENGTH_SHORT).show();
                        renderCurrentState();
                        refreshUnreadBadgeAsync(true);
                    } else {
                        Toast.makeText(activity, "⚠️ " + res.getErrorMessage(), Toast.LENGTH_SHORT).show();
                    }
                });
            });
        });
        actRow.addView(markAllBtn, b1);

        Button clearRevBtn = makeActionButton("🗑️ Clear Reviewed", "#7f1d1d");
        clearRevBtn.setOnClickListener(v -> new AlertDialog.Builder(activity, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle("Clear Reviewed Discoveries?")
                .setMessage("Delete all reviewed discovery rows for '" + discoveriesScriptFilter + "'?")
                .setPositiveButton("Delete", (d, w) -> {
                    JSONObject body = new JSONObject();
                    try {
                        body.put("script", discoveriesScriptFilter);
                        body.put("reviewed_only", true);
                        body.put("confirm", true);
                    } catch (Exception ignored) {}
                    executor.execute(() -> {
                        HttpResult res = httpRequestStatic("POST", "/api/admin/discoveries/clear", session.token, body);
                        runOnUiSafe(() -> {
                            if (res.code == 401) {
                                handleUnauthorizedSession();
                                return;
                            }
                            if (res.isOk()) {
                                Toast.makeText(activity, "🗑️ Deleted " + res.json.optInt("deleted", 0) + " rows", Toast.LENGTH_SHORT).show();
                                renderCurrentState();
                            } else {
                                Toast.makeText(activity, "⚠️ " + res.getErrorMessage(), Toast.LENGTH_SHORT).show();
                            }
                        });
                    });
                })
                .setNegativeButton("Cancel", null)
                .show());
        actRow.addView(clearRevBtn, new LinearLayout.LayoutParams(0, dp(36), 1f));
        wrap.addView(actRow, aLp);

        if (discoveries == null || discoveries.length() == 0) {
            LinearLayout empty = makeCard("#132738", "#234156");
            TextView tv = new TextView(activity);
            tv.setText("📭 No matching discoveries.");
            tv.setTextColor(Color.parseColor("#90a4ae"));
            tv.setTextSize(13f);
            empty.addView(tv);
            wrap.addView(empty);
        } else {
            for (int i = 0; i < discoveries.length(); i++) {
                JSONObject d = discoveries.optJSONObject(i);
                if (d == null) continue;
                final int discId = d.optInt("id", 0);
                boolean reviewed = d.optBoolean("reviewed", false);
                LinearLayout card = makeCard(
                        reviewed ? "#11212f" : "#162d40",
                        reviewed ? "#234156" : "#f2851d");

                TextView topTv = new TextView(activity);
                topTv.setText((reviewed ? "✓ " : "🆕 ") + "[" + d.optString("category", "general") + "] " + d.optString("summary", d.optString("key", "")));
                topTv.setTextColor(Color.WHITE);
                topTv.setTextSize(13f);
                topTv.setTypeface(Typeface.DEFAULT_BOLD);
                card.addView(topTv);

                String who = ("verified".equals(d.optString("trust_level")) ? "✅ " : "🌐 ")
                        + d.optString("sender_name", "anon")
                        + (!d.optString("faction_tag", "").isEmpty() ? " [" + d.optString("faction_tag") + "]" : "");
                double kb = d.optInt("payload_bytes", 0) / 1024.0;
                TextView subTv = new TextView(activity);
                subTv.setText(String.format(Locale.US, "%s • ×%d • %.1f KB • %s • %s",
                        d.optString("script", ""),
                        d.optInt("hit_count", 1),
                        kb,
                        who,
                        formatRelativeTime(d.optLong("last_seen_at", 0L))));
                subTv.setTextColor(Color.parseColor("#90a4ae"));
                subTv.setTextSize(11f);
                subTv.setPadding(0, dp(4), 0, 0);
                card.addView(subTv);

                card.setOnClickListener(v -> {
                    openDiscoveryId = discId;
                    renderCurrentState();
                });
                wrap.addView(card);
            }
        }

        scroll.addView(wrap);
        bodyContainer.addView(scroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
    }

    private void showExportDiscoveriesPicker(final SecureKeyStore.MailboxSession session, int count) {
        String[] options = {
                "💾 Save .json to Downloads",
                "📋 Copy JSON to Clipboard"
        };
        new AlertDialog.Builder(activity, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle("Export " + count + " Discovery Payload(s)")
                .setItems(options, (d, which) -> performDiscoveriesExport(session, which == 0))
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void performDiscoveriesExport(final SecureKeyStore.MailboxSession session, final boolean saveToFile) {
        if (isBusy) return;
        isBusy = true;
        Toast.makeText(activity, "⏳ Fetching full discovery payloads...", Toast.LENGTH_SHORT).show();

        final String scriptArg = discoveriesScriptFilter;
        final String revArg = discoveriesReviewedFilter;
        executor.execute(() -> {
            String path = "/api/admin/discoveries/export?script=" + urlEncode(scriptArg)
                    + "&reviewed=" + urlEncode(revArg) + "&limit=250";
            HttpResult res = httpRequestStatic("GET", path, session.token, null);
            if (res.code == 401) {
                runOnUiSafe(() -> {
                    isBusy = false;
                    handleUnauthorizedSession();
                });
                return;
            }
            if (!res.isOk()) {
                runOnUiSafe(() -> {
                    isBusy = false;
                    Toast.makeText(activity, "⚠️ Export failed: " + res.getErrorMessage(), Toast.LENGTH_LONG).show();
                });
                return;
            }

            String pretty;
            try {
                pretty = res.json.toString(2);
            } catch (Exception e) {
                pretty = res.json.toString();
            }
            int exportedCount = res.json.optInt("count", 0);
            String stamp = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date());
            String filename = "discoveries_" + sanitizeFilename(scriptArg) + "_" + stamp + ".json";

            if (saveToFile) {
                try {
                    String savedName = saveTextToDownloadsSync(filename, pretty);
                    double kb = pretty.getBytes(StandardCharsets.UTF_8).length / 1024.0;
                    runOnUiSafe(() -> {
                        isBusy = false;
                        Toast.makeText(activity,
                                String.format(Locale.US, "💾 Saved %s (%d items, %.1f KB) to Downloads",
                                        savedName, exportedCount, kb),
                                Toast.LENGTH_LONG).show();
                    });
                } catch (Exception e) {
                    final String err = e.getMessage() != null ? e.getMessage() : "Save failed";
                    runOnUiSafe(() -> {
                        isBusy = false;
                        Toast.makeText(activity, "⚠️ " + err, Toast.LENGTH_LONG).show();
                    });
                }
            } else {
                final String finalPretty = pretty;
                runOnUiSafe(() -> {
                    isBusy = false;
                    copyToClipboard("Discoveries Export (" + exportedCount + ")", finalPretty);
                });
            }
        });
    }

    private void loadDiscoveryDetailView(final SecureKeyStore.MailboxSession session, final int discId) {
        showLoadingPlaceholder("Loading Discovery #" + discId + "...");
        executor.execute(() -> {
            HttpResult res = httpRequestStatic("GET", "/api/admin/discoveries/" + discId, session.token, null);
            runOnUiSafe(() -> {
                if (!isShowing() || openDiscoveryId != discId) return;
                if (res.code == 401) {
                    handleUnauthorizedSession();
                    return;
                }
                if (!res.isOk()) {
                    showErrorPlaceholder(res.getErrorMessage());
                    return;
                }
                JSONObject d = res.json.optJSONObject("discovery");
                if (d == null) {
                    showErrorPlaceholder("Invalid discovery payload.");
                    return;
                }
                renderDiscoveryDetail(session, d);
            });
        });
    }

    private void renderDiscoveryDetail(final SecureKeyStore.MailboxSession session, final JSONObject d) {
        bodyContainer.removeAllViews();
        final int discId = d.optInt("id", openDiscoveryId);
        final boolean reviewed = d.optBoolean("reviewed", false);

        ScrollView scroll = makeBodyScroll();
        LinearLayout wrap = makePaddedColumn(dp(12));

        LinearLayout infoCard = makeCard("#132738", "#29465b");
        TextView title = new TextView(activity);
        title.setText("[" + d.optString("category", "") + "] " + d.optString("summary", ""));
        title.setTextColor(Color.WHITE);
        title.setTextSize(15f);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        infoCard.addView(title);

        TextView meta = new TextView(activity);
        meta.setText("Script: " + d.optString("script", "") + " v" + d.optString("version", "?")
                + "\nKey: " + d.optString("key", "")
                + "\nSender: " + d.optString("sender_name", "anon")
                + (d.isNull("sender_ashport_id") ? "" : " [#" + d.optInt("sender_ashport_id") + "]")
                + " • Hits: ×" + d.optInt("hit_count", 1)
                + "\nLast Seen: " + formatAbsoluteTime(d.optLong("last_seen_at", 0L)));
        meta.setTextColor(Color.parseColor("#b0bec5"));
        meta.setTextSize(12f);
        meta.setPadding(0, dp(6), 0, dp(10));
        infoCard.addView(meta);

        String prettyJson;
        try {
            prettyJson = d.toString(2);
        } catch (Exception e) {
            prettyJson = d.toString();
        }
        final String copyPayload = prettyJson;
        final String saveFileName = "discovery_" + sanitizeFilename(d.optString("script", "script")) + "_" + discId + ".json";

        LinearLayout btnRow = new LinearLayout(activity);
        btnRow.setOrientation(LinearLayout.HORIZONTAL);

        Button copyBtn = makeActionButton("📋 Copy", "#2b4c65");
        LinearLayout.LayoutParams lp1 = new LinearLayout.LayoutParams(0, dp(38), 1f);
        lp1.rightMargin = dp(6);
        copyBtn.setOnClickListener(v -> copyToClipboard("Discovery #" + discId, copyPayload));
        btnRow.addView(copyBtn, lp1);

        Button saveBtn = makeActionButton("💾 Save", "#2b4c65");
        LinearLayout.LayoutParams lp2 = new LinearLayout.LayoutParams(0, dp(38), 1f);
        lp2.rightMargin = dp(6);
        saveBtn.setOnClickListener(v -> saveTextToDownloadsAsync(saveFileName, copyPayload));
        btnRow.addView(saveBtn, lp2);

        Button revBtn = makeActionButton(reviewed ? "↩ Unreview" : "✓ Reviewed",
                reviewed ? "#5c7c8e" : "#2e7d32");
        revBtn.setOnClickListener(v -> {
            JSONObject body = new JSONObject();
            try {
                body.put("reviewed", !reviewed);
            } catch (Exception ignored) {}
            executor.execute(() -> {
                HttpResult res = httpRequestStatic("POST", "/api/admin/discoveries/" + discId + "/review", session.token, body);
                runOnUiSafe(() -> {
                    if (res.code == 401) {
                        handleUnauthorizedSession();
                        return;
                    }
                    if (res.isOk()) {
                        Toast.makeText(activity, !reviewed ? "✅ Marked reviewed" : "↩ Marked unreviewed", Toast.LENGTH_SHORT).show();
                        loadDiscoveryDetailView(session, discId);
                        refreshUnreadBadgeAsync(true);
                    } else {
                        Toast.makeText(activity, "⚠️ " + res.getErrorMessage(), Toast.LENGTH_SHORT).show();
                    }
                });
            });
        });
        btnRow.addView(revBtn, new LinearLayout.LayoutParams(0, dp(38), 1f));
        infoCard.addView(btnRow);
        wrap.addView(infoCard);

        LinearLayout jsonCard = makeCard("#0a131c", "#234156");
        TextView jsonTv = new TextView(activity);
        jsonTv.setText(prettyJson.length() > 24000 ? prettyJson.substring(0, 24000) + "\n…(truncated — use Save or Copy for full)" : prettyJson);
        jsonTv.setTextColor(Color.parseColor("#86efac"));
        jsonTv.setTextSize(11f);
        jsonTv.setTypeface(Typeface.MONOSPACE);
        jsonTv.setTextIsSelectable(true);
        jsonCard.addView(jsonTv);
        wrap.addView(jsonCard);

        scroll.addView(wrap);
        bodyContainer.addView(scroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
    }

    // ==========================================================
    // TAB: DEV TELEMETRY & BOT ERROR LOG (ADMIN ONLY)
    // ==========================================================
    private void loadAdminDevTab(final SecureKeyStore.MailboxSession session) {
        showLoadingPlaceholder("Loading Bot & DB Telemetry...");
        executor.execute(() -> {
            HttpResult res = httpRequestStatic("GET", "/api/admin/telemetry", session.token, null);
            runOnUiSafe(() -> {
                if (!isShowing() || !TAB_DEV.equals(activeTab)) return;
                if (res.code == 401) {
                    handleUnauthorizedSession();
                    return;
                }
                if (!res.isOk()) {
                    showErrorPlaceholder(res.getErrorMessage());
                    return;
                }
                renderAdminDevTelemetry(res.json);
            });
        });
    }

    private void renderAdminDevTelemetry(JSONObject data) {
        bodyContainer.removeAllViews();
        ScrollView scroll = makeBodyScroll();
        LinearLayout wrap = makePaddedColumn(dp(12));

        // System Overview Card
        LinearLayout sysCard = makeCard("#132738", "#29465b");
        sysCard.addView(makeSectionHeading("🖥️ VPS & Database Health"));
        double dbMb = data.optLong("db_bytes", 0L) / (1024.0 * 1024.0);
        double walMb = data.optLong("wal_bytes", 0L) / (1024.0 * 1024.0);
        String ai24 = data.isNull("ai_usage_24h") ? "—" : String.valueOf(data.optInt("ai_usage_24h", 0));

        addKeyValRow(sysCard, "SQLite DB / WAL", String.format(Locale.US, "%.2f MB / %.2f MB", dbMb, walMb), "#69f0ae");
        addKeyValRow(sysCard, "Open Tickets", String.valueOf(data.optInt("open_tickets", 0)), "#ffd54f");
        addKeyValRow(sysCard, "Unreviewed Discoveries", String.valueOf(data.optInt("unreviewed_discoveries", 0)), "#ffb74d");
        addKeyValRow(sysCard, "Active Mailbox Sessions", String.valueOf(data.optInt("active_sessions", 0)), "#64b5f6");
        int dlq = data.optInt("dlq_pending", 0);
        addKeyValRow(sysCard, "Dead Letter Queue", String.valueOf(dlq), dlq > 0 ? "#ff8a80" : "#69f0ae");
        addKeyValRow(sysCard, "Ask AI Calls (24h)", ai24, "#ce93d8");

        JSONObject openapi = data.optJSONObject("openapi");
        if (openapi != null && openapi.length() > 0) {
            String ver = openapi.optString("version", openapi.optString("api_version", "?"));
            addKeyValRow(sysCard, "Latest OpenAPI Spec", ver, "#90caf9");
        }
        wrap.addView(sysCard);

        // Table Row Counts Card
        JSONObject counts = data.optJSONObject("table_counts");
        if (counts != null && counts.length() > 0) {
            LinearLayout tblCard = makeCard("#132738", "#234156");
            tblCard.addView(makeSectionHeading("📊 Table Row Counts"));
            Iterator<String> keys = counts.keys();
            while (keys.hasNext()) {
                String k = keys.next();
                addKeyValRow(tblCard, k, String.format(Locale.US, "%,d", counts.optInt(k, 0)), "#cfd8dc");
            }
            wrap.addView(tblCard);
        }

        // Wiki Meta Card
        JSONObject wikiMeta = data.optJSONObject("wiki_meta");
        if (wikiMeta != null && wikiMeta.length() > 0) {
            LinearLayout wikiCard = makeCard("#132738", "#234156");
            wikiCard.addView(makeSectionHeading("📚 WikiWatcher Meta"));
            Iterator<String> keys = wikiMeta.keys();
            int shown = 0;
            while (keys.hasNext() && shown < 10) {
                String k = keys.next();
                addKeyValRow(wikiCard, k, wikiMeta.optString(k, ""), "#b0bec5");
                shown++;
            }
            wrap.addView(wikiCard);
        }

        // Recent Bot Errors (SystemLogger Ring Buffer)
        LinearLayout errCard = makeCard("#1b1720", "#7f1d1d");
        errCard.addView(makeSectionHeading("⚠️ Recent Bot Errors (SystemLogger)"));
        JSONArray errors = data.optJSONArray("recent_errors");
        if (errors == null || errors.length() == 0) {
            TextView okTv = new TextView(activity);
            okTv.setText("✅ No recent errors recorded in system_error_log.");
            okTv.setTextColor(Color.parseColor("#69f0ae"));
            okTv.setTextSize(12f);
            errCard.addView(okTv);
        } else {
            for (int i = 0; i < errors.length(); i++) {
                JSONObject e = errors.optJSONObject(i);
                if (e == null) continue;
                final int eId = e.optInt("id", i + 1);
                final String eTitle = e.optString("title", "Error");
                final String eBody = e.optString("body", "");
                long eTs = e.optLong("created_at", 0L);

                LinearLayout row = makeCard("#111722", "#3b232a");
                TextView tTv = new TextView(activity);
                tTv.setText(eTitle);
                tTv.setTextColor(Color.parseColor("#ff8a80"));
                tTv.setTextSize(12f);
                tTv.setTypeface(Typeface.DEFAULT_BOLD);
                row.addView(tTv);

                TextView sub = new TextView(activity);
                String firstLine = eBody.trim().replace("\n", " ");
                if (firstLine.length() > 110) firstLine = firstLine.substring(0, 109) + "…";
                sub.setText(formatRelativeTime(eTs) + " • " + firstLine);
                sub.setTextColor(Color.parseColor("#90a4ae"));
                sub.setTextSize(11f);
                sub.setPadding(0, dp(3), 0, 0);
                row.addView(sub);

                row.setOnClickListener(v -> showTextViewerDialog("⚠️ " + eTitle, "bot_error_" + eId + ".txt", eBody));
                errCard.addView(row);
            }
        }
        wrap.addView(errCard);

        scroll.addView(wrap);
        bodyContainer.addView(scroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
    }

    // ==========================================================
    // ATTACHMENTS, DOWNLOADS & FILE PICKER
    // ==========================================================
    private void addAttachmentPickerWidgets(LinearLayout parent) {
        LinearLayout attachRow = new LinearLayout(activity);
        attachRow.setOrientation(LinearLayout.HORIZONTAL);
        attachRow.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams arLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        arLp.bottomMargin = dp(4);
        attachRow.setLayoutParams(arLp);

        Button pickFileBtn = makeActionButton("📎 Attach .json / .txt / .log", "#2b4c65");
        LinearLayout.LayoutParams pfLp = new LinearLayout.LayoutParams(0, dp(36), 1f);
        pfLp.rightMargin = dp(6);
        pickFileBtn.setOnClickListener(v -> openFilePicker());
        attachRow.addView(pickFileBtn, pfLp);

        Button clearBtn = makeActionButton("✕", "#7f1d1d");
        clearBtn.setVisibility(View.GONE);
        clearBtn.setOnClickListener(v -> clearPendingAttachment());
        attachRow.addView(clearBtn, new LinearLayout.LayoutParams(dp(42), dp(36)));
        parent.addView(attachRow);

        TextView attachLabel = new TextView(activity);
        attachLabel.setText("No file attached (max 1.5 MB text/JSON)");
        attachLabel.setTextColor(Color.parseColor("#78909c"));
        attachLabel.setTextSize(11f);
        attachLabel.setPadding(dp(2), 0, 0, dp(8));
        parent.addView(attachLabel);

        activeAttachLabel = attachLabel;
        activeAttachClearBtn = clearBtn;
    }

    private void clearPendingAttachment() {
        pendingAttachName = "";
        pendingAttachText = null;
        refreshAttachmentUI();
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

        if (activeAttachLabel != null) {
            activeAttachLabel.setText("⏳ Reading attachment...");
            activeAttachLabel.setTextColor(Color.parseColor("#90caf9"));
        }

        executor.execute(() -> {
            try {
                String name = resolveDisplayName(uri);
                byte[] bytes = readUriBytesBounded(uri, MAX_ATTACHMENT_BYTES);
                if (bytes == null) throw new Exception("File is larger than 1.5 MB limit.");
                if (bytes.length == 0) throw new Exception("Selected file is empty.");
                for (int i = 0; i < Math.min(bytes.length, 4096); i++) {
                    if (bytes[i] == 0) throw new Exception("Only text/JSON/log files are supported.");
                }
                final String content = new String(bytes, StandardCharsets.UTF_8);
                final String finalName = name;
                runOnUiSafe(() -> {
                    pendingAttachName = finalName;
                    pendingAttachText = content;
                    refreshAttachmentUI();
                });
            } catch (Exception e) {
                final String msg = e.getMessage() != null ? e.getMessage() : "Could not read file";
                runOnUiSafe(() -> {
                    clearPendingAttachment();
                    Toast.makeText(activity, "⚠️ " + msg, Toast.LENGTH_LONG).show();
                });
            }
        });
    }

    private void refreshAttachmentUI() {
        if (activeAttachLabel == null) return;
        if (pendingAttachText != null && !pendingAttachText.isEmpty()) {
            double kb = pendingAttachText.getBytes(StandardCharsets.UTF_8).length / 1024.0;
            activeAttachLabel.setText(String.format(Locale.US, "📎 %s (%.1f KB)", pendingAttachName, kb));
            activeAttachLabel.setTextColor(Color.parseColor("#69f0ae"));
            if (activeAttachClearBtn != null) activeAttachClearBtn.setVisibility(View.VISIBLE);
        } else {
            activeAttachLabel.setText("No file attached (max 1.5 MB text/JSON)");
            activeAttachLabel.setTextColor(Color.parseColor("#78909c"));
            if (activeAttachClearBtn != null) activeAttachClearBtn.setVisibility(View.GONE);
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

    private void saveTextToDownloadsAsync(final String filename, final String content) {
        executor.execute(() -> {
            try {
                String saved = saveTextToDownloadsSync(filename, content);
                runOnUiSafe(() -> Toast.makeText(activity, "💾 Saved " + saved + " to Downloads", Toast.LENGTH_LONG).show());
            } catch (Exception e) {
                final String err = e.getMessage() != null ? e.getMessage() : "Could not save file";
                runOnUiSafe(() -> Toast.makeText(activity, "⚠️ " + err, Toast.LENGTH_LONG).show());
            }
        });
    }

    private void saveBatchToDownloadsAsync(final List<ExportItem> items) {
        if (items == null || items.isEmpty()) return;
        Toast.makeText(activity, "⏳ Saving " + items.size() + " file(s) to Downloads...", Toast.LENGTH_SHORT).show();
        executor.execute(() -> {
            int saved = 0;
            String lastErr = null;
            for (ExportItem it : items) {
                try {
                    saveTextToDownloadsSync(it.filename, it.content);
                    saved++;
                } catch (Exception e) {
                    lastErr = e.getMessage();
                }
            }
            final int finalSaved = saved;
            final String finalErr = lastErr;
            runOnUiSafe(() -> {
                if (finalSaved == items.size()) {
                    Toast.makeText(activity, "💾 Saved " + finalSaved + " attachment(s) to Downloads", Toast.LENGTH_LONG).show();
                } else {
                    Toast.makeText(activity,
                            "⚠️ Saved " + finalSaved + "/" + items.size() + (finalErr != null ? " (" + finalErr + ")" : ""),
                            Toast.LENGTH_LONG).show();
                }
            });
        });
    }

    private String saveTextToDownloadsSync(String rawName, String content) throws Exception {
        String safeName = sanitizeFilename(rawName);
        if (!safeName.contains(".")) safeName += ".txt";
        byte[] bytes = (content != null ? content : "").getBytes(StandardCharsets.UTF_8);
        String mime = safeName.toLowerCase(Locale.US).endsWith(".json") ? "application/json" : "text/plain";

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ContentValues cv = new ContentValues();
            cv.put(MediaStore.Downloads.DISPLAY_NAME, safeName);
            cv.put(MediaStore.Downloads.MIME_TYPE, mime);
            cv.put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS);
            Uri uri = activity.getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv);
            if (uri == null) throw new Exception("MediaStore rejected download entry.");
            try (OutputStream os = activity.getContentResolver().openOutputStream(uri)) {
                if (os == null) throw new Exception("Could not open download output stream.");
                os.write(bytes);
            }
            return safeName;
        } else {
            File dir = activity.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS);
            if (dir == null) dir = activity.getFilesDir();
            if (!dir.exists()) dir.mkdirs();
            File outFile = new File(dir, safeName);
            try (FileOutputStream fos = new FileOutputStream(outFile)) {
                fos.write(bytes);
            }
            return outFile.getName();
        }
    }

    private static String sanitizeFilename(String raw) {
        if (raw == null || raw.trim().isEmpty()) return "export.txt";
        String cleaned = raw.trim().replaceAll("[^A-Za-z0-9._-]", "_");
        if (cleaned.length() > 110) cleaned = cleaned.substring(0, 110);
        return cleaned.isEmpty() ? "export.txt" : cleaned;
    }

    private static String guessTextExtension(String text) {
        if (text != null) {
            String trimmed = text.trim();
            if (trimmed.startsWith("{") || trimmed.startsWith("[")) return "json";
        }
        return "txt";
    }

    // ==========================================================
    // HTTP TRANSPORT
    // ==========================================================
    private static HttpResult httpRequestStatic(String method, String path, String bearerToken, JSONObject body) {
        HttpURLConnection conn = null;
        try {
            URL url = new URL(API_BASE + path);
            conn = (HttpURLConnection) url.openConnection();
            conn.setRequestMethod(method);
            conn.setConnectTimeout(15000);
            conn.setReadTimeout(20000);
            conn.setRequestProperty("Accept", "application/json");
            if (bearerToken != null && !bearerToken.isEmpty()) {
                conn.setRequestProperty("Authorization", "Bearer " + bearerToken);
            }

            if (body != null) {
                byte[] bytes = body.toString().getBytes(StandardCharsets.UTF_8);
                if (bytes.length > 1950 * 1024) {
                    return new HttpResult(413, null, "Total upload exceeds 2 MB limit.");
                }
                conn.setDoOutput(true);
                conn.setRequestProperty("Content-Type", "application/json; charset=UTF-8");
                conn.setFixedLengthStreamingMode(bytes.length);
                try (OutputStream os = conn.getOutputStream()) {
                    os.write(bytes);
                }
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
            String raw = sb.toString().trim();
            JSONObject parsed = raw.startsWith("{") ? new JSONObject(raw) : new JSONObject();
            return new HttpResult(code, parsed, null);
        } catch (Exception e) {
            return new HttpResult(0, null, e.getMessage() != null ? e.getMessage() : "Network error");
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    // ==========================================================
    // DIALOGS & UI HELPERS
    // ==========================================================
    private void showTextViewerDialog(String title, final String suggestedFilename, final String fullText) {
        ScrollView scroll = new ScrollView(activity);
        TextView tv = new TextView(activity);
        String shown = fullText.length() > 30000
                ? fullText.substring(0, 30000) + "\n…(truncated — tap Save or Copy for full text)"
                : fullText;
        tv.setText(shown);
        tv.setTextColor(Color.parseColor("#e2e8f0"));
        tv.setTextSize(11f);
        tv.setTypeface(Typeface.MONOSPACE);
        tv.setTextIsSelectable(true);
        int pad = dp(14);
        tv.setPadding(pad, pad, pad, pad);
        tv.setBackgroundColor(Color.parseColor("#0a131c"));
        scroll.addView(tv);

        new AlertDialog.Builder(activity, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle(title)
                .setView(scroll)
                .setPositiveButton("📋 Copy", (d, w) -> copyToClipboard(title, fullText))
                .setNeutralButton("💾 Save", (d, w) -> saveTextToDownloadsAsync(suggestedFilename, fullText))
                .setNegativeButton("Close", null)
                .show();
    }

    private void copyToClipboard(String label, String text) {
        if (text != null && text.getBytes(StandardCharsets.UTF_8).length > MAX_CLIPBOARD_BYTES) {
            Toast.makeText(activity, "⚠️ Too large for clipboard (>450 KB) — use Save to Downloads instead.", Toast.LENGTH_LONG).show();
            return;
        }
        ClipboardManager cm = (ClipboardManager) activity.getSystemService(Context.CLIPBOARD_SERVICE);
        if (cm != null) {
            cm.setPrimaryClip(ClipData.newPlainText(label, text));
            Toast.makeText(activity, "📋 Copied to clipboard", Toast.LENGTH_SHORT).show();
        }
    }

    private void showLoadingPlaceholder(String msg) {
        bodyContainer.removeAllViews();
        TextView tv = new TextView(activity);
        tv.setText("⏳ " + msg);
        tv.setTextColor(Color.parseColor("#90caf9"));
        tv.setTextSize(14f);
        tv.setGravity(Gravity.CENTER);
        tv.setPadding(dp(20), dp(48), dp(20), dp(20));
        bodyContainer.addView(tv, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
    }

    private void showErrorPlaceholder(String err) {
        bodyContainer.removeAllViews();
        LinearLayout wrap = makePaddedColumn(dp(18));
        LinearLayout card = makeCard("#2b171b", "#ef5350");
        TextView tv = new TextView(activity);
        tv.setText("⚠️ " + err);
        tv.setTextColor(Color.parseColor("#ff8a80"));
        tv.setTextSize(13f);
        tv.setPadding(0, 0, 0, dp(10));
        card.addView(tv);
        Button retry = makeActionButton("🔄 Retry", "#5c7c8e");
        retry.setOnClickListener(v -> reloadActiveScreen());
        card.addView(retry, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(38)));
        wrap.addView(card);
        bodyContainer.addView(wrap);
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
        return 0;
    }

    private String getCachedPlayerName() {
        try {
            SharedPreferences timerPrefs = activity.getSharedPreferences(ApiTimerManager.PREFS_CACHE, Context.MODE_PRIVATE);
            String cachedName = timerPrefs.getString("cached_player_name", "");
            if (cachedName != null && !cachedName.trim().isEmpty()) {
                return cachedName.trim();
            }
        } catch (Exception ignored) {}
        return "";
    }

    private void runOnUiSafe(Runnable r) {
        mainHandler.post(() -> {
            if (activity.isFinishing() || activity.isDestroyed()) return;
            r.run();
        });
    }

    private static String urlEncode(String val) {
        try {
            return URLEncoder.encode(val != null ? val : "", "UTF-8");
        } catch (Exception e) {
            return val != null ? val : "";
        }
    }

    private static String categoryEmoji(String cat) {
        if ("bug".equals(cat)) return "🐛";
        if ("data".equals(cat)) return "📦";
        if ("message".equals(cat)) return "💬";
        return "💡";
    }

    private static String categoryLabel(String cat) {
        if ("bug".equals(cat)) return "Bug";
        if ("data".equals(cat)) return "Data";
        if ("message".equals(cat)) return "Message";
        return "Suggestion";
    }

    private TextView makeStatusBadge(String status) {
        String label;
        String bgHex;
        String fgHex;
        if ("in_progress".equals(status)) {
            label = "IN PROGRESS";
            bgHex = "#16354d";
            fgHex = "#64b5f6";
        } else if ("done".equals(status)) {
            label = "DONE";
            bgHex = "#153625";
            fgHex = "#69f0ae";
        } else if ("dismissed".equals(status)) {
            label = "DISMISSED";
            bgHex = "#263238";
            fgHex = "#b0bec5";
        } else {
            label = "PENDING";
            bgHex = "#3d2c12";
            fgHex = "#ffd54f";
        }
        TextView tv = new TextView(activity);
        tv.setText(label);
        tv.setTextColor(Color.parseColor(fgHex));
        tv.setTextSize(10f);
        tv.setTypeface(Typeface.DEFAULT_BOLD);
        tv.setPadding(dp(8), dp(3), dp(8), dp(3));
        tv.setBackground(makePillBg(bgHex, fgHex));
        return tv;
    }

    private TextView makeFilterChip(String label, boolean selected) {
        TextView tv = new TextView(activity);
        tv.setText(label);
        tv.setTextSize(11f);
        tv.setTypeface(selected ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT);
        tv.setTextColor(selected ? Color.WHITE : Color.parseColor("#90a4ae"));
        tv.setPadding(dp(10), dp(5), dp(10), dp(5));
        tv.setBackground(makePillBg(
                selected ? "#2b4c65" : "#132738",
                selected ? "#64b5f6" : "#234156"));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.rightMargin = dp(6);
        tv.setLayoutParams(lp);
        return tv;
    }

    private ScrollView makeBodyScroll() {
        ScrollView sv = new ScrollView(activity);
        sv.setFillViewport(true);
        return sv;
    }

    private LinearLayout makePaddedColumn(int padPx) {
        LinearLayout ll = new LinearLayout(activity);
        ll.setOrientation(LinearLayout.VERTICAL);
        ll.setPadding(padPx, padPx, padPx, padPx);
        return ll;
    }

    private LinearLayout makeCard(String bgHex, String borderHex) {
        LinearLayout card = new LinearLayout(activity);
        card.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(12);
        card.setPadding(pad, pad, pad, pad);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(Color.parseColor(bgHex));
        bg.setStroke(dp(1), Color.parseColor(borderHex));
        bg.setCornerRadius(dp(10));
        card.setBackground(bg);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = dp(10);
        card.setLayoutParams(lp);
        return card;
    }

    private TextView makeSectionHeading(String text) {
        TextView tv = new TextView(activity);
        tv.setText(text);
        tv.setTextColor(Color.parseColor("#f2851d"));
        tv.setTextSize(13f);
        tv.setTypeface(Typeface.DEFAULT_BOLD);
        tv.setPadding(0, 0, 0, dp(8));
        return tv;
    }

    private void addKeyValRow(LinearLayout parent, String left, String right, String rightHex) {
        LinearLayout row = new LinearLayout(activity);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setPadding(0, dp(3), 0, dp(3));

        TextView l = new TextView(activity);
        l.setText(left);
        l.setTextColor(Color.parseColor("#cfd8dc"));
        l.setTextSize(12f);
        row.addView(l, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView r = new TextView(activity);
        r.setText(right);
        r.setTextColor(Color.parseColor(rightHex));
        r.setTextSize(12f);
        r.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        row.addView(r);
        parent.addView(row);
    }

    private Spinner makeDarkSpinner(String[] labels, int initialIndex) {
        Spinner spinner = new Spinner(activity);
        ArrayAdapter<String> adapter = new ArrayAdapter<String>(activity, android.R.layout.simple_spinner_item, labels) {
            @Override
            public View getView(int position, View convertView, ViewGroup parent) {
                TextView tv = (TextView) super.getView(position, convertView, parent);
                tv.setTextColor(Color.WHITE);
                tv.setTextSize(13f);
                tv.setPadding(dp(10), dp(8), dp(10), dp(8));
                return tv;
            }

            @Override
            public View getDropDownView(int position, View convertView, ViewGroup parent) {
                TextView tv = (TextView) super.getDropDownView(position, convertView, parent);
                tv.setTextColor(Color.WHITE);
                tv.setBackgroundColor(Color.parseColor("#162634"));
                tv.setTextSize(13f);
                tv.setPadding(dp(12), dp(10), dp(12), dp(10));
                return tv;
            }
        };
        spinner.setAdapter(adapter);
        spinner.setBackground(makeInputBg());
        if (initialIndex >= 0 && initialIndex < labels.length) {
            spinner.setSelection(initialIndex);
        }
        return spinner;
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

    private GradientDrawable makePillBg(String bgHex, String strokeHex) {
        GradientDrawable gd = new GradientDrawable();
        gd.setColor(Color.parseColor(bgHex));
        gd.setStroke(dp(1), Color.parseColor(strokeHex));
        gd.setCornerRadius(dp(14));
        return gd;
    }

    private Button makeActionButton(String label, String colorHex) {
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

    private static String formatRelativeTime(long epochMs) {
        if (epochMs <= 0L) return "";
        long diffS = Math.max(0L, (System.currentTimeMillis() - epochMs) / 1000L);
        if (diffS < 60) return "just now";
        if (diffS < 3600) return (diffS / 60) + "m ago";
        if (diffS < 86400) return (diffS / 3600) + "h ago";
        return (diffS / 86400) + "d ago";
    }

    private static String formatAbsoluteTime(long epochMs) {
        if (epochMs <= 0L) return "";
        return new SimpleDateFormat("MMM dd, HH:mm", Locale.getDefault()).format(new Date(epochMs));
    }

    private int dp(int val) {
        return Math.round(val * activity.getResources().getDisplayMetrics().density);
    }
}
