package com.rostoll.ashportpda;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.content.pm.verify.domain.DomainVerificationManager;
import android.content.pm.verify.domain.DomainVerificationUserState;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.PowerManager;
import android.provider.Settings;
import android.text.Editable;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.webkit.CookieManager;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;
import android.window.OnBackInvokedDispatcher;

import androidx.webkit.ScriptHandler;
import androidx.webkit.WebViewCompat;
import androidx.webkit.WebViewFeature;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

public class MainActivity extends Activity {
    private static final String DEFAULT_URL = "https://ashport.net";
    private static final int REQ_POST_NOTIFICATIONS = 2001;
    private static final int REQ_FILE_CHOOSER = 2002;
    private static final int REQ_MAILBOX_FILE = 2003;

    private static class BrowserTab {
        WebView webView;
        GmBridge gmBridge;
        String title = "Ashport";
        String url = DEFAULT_URL;
        int zoom = 100;
        List<ScriptHandler> scriptHandlers = new ArrayList<>();
    }

    private final List<BrowserTab> tabs = new ArrayList<>();
    private int activeTabIndex = -1;

    private FrameLayout rootContainer;
    private LinearLayout hubView;
    private ScrollView hubScroll;
    private LinearLayout browserView;
    private View mailboxOverlayView;

    private TextView closeToHubBtn;
    private TextView topTitleBox;
    private TextView quickBookmark1;
    private TextView quickBookmark2;
    private LinearLayout findBar;
    private EditText findInput;
    private FrameLayout webViewStack;
    private LinearLayout bottomBar;
    private LinearLayout tabStrip;
    private TextView hubStatusSubtitle;
    private TextView linkCardTitle;
    private TextView linkCardSub;
    private LinearLayout linkCardContainer;

    private View quickItemsBarView;
    private View timerDashboardView;
    private View scriptsHubCard;
    private View shortcutsHubCard;
    private LinearLayout mailboxHubCard;
    private TextView mailboxUnreadBadge;
    private View updatesHubCard;
    private View guideHubCard;
    private LinearLayout guideAndUpdatesGroup;

    private ScriptManager scriptManager;
    private ShortcutManager shortcutManager;
    private ApiTimerManager apiTimerManager;
    private AutoUpdater autoUpdater;
    private MailboxManager mailboxManager;
    private TutorialManager tutorialManager;
    private QuickItemsManager quickItemsManager;
    private String cachedPolyfill = "";
    private ValueCallback<Uri[]> filePathCallback;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        boolean isDebuggable = (getApplicationInfo().flags & ApplicationInfo.FLAG_DEBUGGABLE) != 0;
        WebView.setWebContentsDebuggingEnabled(isDebuggable);
        cachedPolyfill = readAssetFile("gm_polyfill.js");

        shortcutManager = new ShortcutManager(this);
        scriptManager = new ScriptManager(this, this::rebindScriptsAcrossAllTabs);
        apiTimerManager = new ApiTimerManager(this);
        autoUpdater = new AutoUpdater(this);
        mailboxManager = new MailboxManager(this, REQ_MAILBOX_FILE);
        mailboxManager.setHostCallbacks(new MailboxManager.HostCallbacks() {
            @Override
            public void onOpenApiKeySetup() {
                showHub();
                if (apiTimerManager != null) {
                    apiTimerManager.showApiKeyModal();
                }
            }

            @Override
            public void onUnreadCountChanged(int unreadCount) {
                updateMailboxHubCardBadge(unreadCount);
            }

            @Override
            public void onVisibilityChanged(boolean visible) {
                if (apiTimerManager == null) return;
                if (visible) {
                    apiTimerManager.stopTicker();
                } else if (hubView != null && hubView.getVisibility() == View.VISIBLE) {
                    apiTimerManager.startTicker();
                }
            }
        });
        apiTimerManager.setOnKeyChangedListener(() -> {
            if (mailboxManager != null && mailboxManager.isShowing()) {
                mailboxManager.hide();
            }
            updateMailboxHubCardBadge(0);
        });

        quickItemsManager = new QuickItemsManager(this, (itemId, qty, isDrug) -> {
            BrowserTab active = getActiveTab();
            if (active != null && active.webView != null) {
                String js = "if (window.__ashportUseQuickItem) window.__ashportUseQuickItem("
                        + JSONObject.quote(itemId) + ", " + qty + ", " + isDrug + ");";
                active.webView.evaluateJavascript(js, null);
            }
        });

        rootContainer = new FrameLayout(this);
        rootContainer.setBackgroundColor(Color.parseColor("#0b1926"));

        hubView = buildHubScreen();
        browserView = buildBrowserScreen();
        mailboxOverlayView = mailboxManager.buildOverlayView();

        rootContainer.addView(hubView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        rootContainer.addView(browserView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        rootContainer.addView(mailboxOverlayView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        setContentView(rootContainer);

        setupTutorialManager();

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            getOnBackInvokedDispatcher().registerOnBackInvokedCallback(
                    OnBackInvokedDispatcher.PRIORITY_DEFAULT,
                    this::handleBackNavigation
            );
        }

        String initialUrl = normalizeAshportUrl(extractUrlFromIntent(getIntent()));
        createNewTab(initialUrl != null ? initialUrl : DEFAULT_URL, true);
        showBrowser();

        final boolean openedMailboxFromIntent = handleMailboxIntent(getIntent(), true);

        startOnboardingFlow();
        if (!openedMailboxFromIntent) {
            rootContainer.postDelayed(() -> {
                if (tutorialManager != null && (mailboxManager == null || !mailboxManager.isShowing())) {
                    tutorialManager.startIfFirstTime();
                }
            }, 650L);
        }
    }

    private boolean handleMailboxIntent(Intent intent, boolean postToRoot) {
        if (intent == null || !intent.getBooleanExtra(TimerAlarmReceiver.EXTRA_OPEN_MAILBOX, false)) {
            return false;
        }
        final int ticketId = intent.getIntExtra(TimerAlarmReceiver.EXTRA_OPEN_TICKET_ID, 0);
        final boolean openDiscoveries = intent.getBooleanExtra(TimerAlarmReceiver.EXTRA_OPEN_DISCOVERIES, false);
        intent.removeExtra(TimerAlarmReceiver.EXTRA_OPEN_MAILBOX);
        intent.removeExtra(TimerAlarmReceiver.EXTRA_OPEN_TICKET_ID);
        intent.removeExtra(TimerAlarmReceiver.EXTRA_OPEN_DISCOVERIES);

        Runnable openAction = () -> {
            if (mailboxManager != null) {
                mailboxManager.openMessageCenter(
                        getCurrentActiveUrl(),
                        autoUpdater != null ? autoUpdater.getCurrentVersionName() : "1.7.0",
                        ticketId,
                        openDiscoveries
                );
            }
        };
        if (postToRoot && rootContainer != null) {
            rootContainer.post(openAction);
        } else {
            openAction.run();
        }
        return true;
    }

    private void setupTutorialManager() {
        tutorialManager = new TutorialManager(this, rootContainer, new TutorialManager.ScreenNavigator() {
            @Override
            public void showBrowserScreen() {
                showBrowser();
            }

            @Override
            public void showHubScreen() {
                showHub();
            }

            @Override
            public void scrollHubToView(View target) {
                if (hubScroll != null && target != null) {
                    hubScroll.post(() -> {
                        int y = Math.max(0, target.getTop() - dp(24));
                        hubScroll.smoothScrollTo(0, y);
                    });
                }
            }

            @Override
            public void onStepRendered(TutorialManager.TourStep step) {
                if (quickItemsManager != null) {
                    quickItemsManager.setTourPreview(step != null && step.targetView == quickItemsBarView);
                }
                if (mailboxManager != null) {
                    View previewTarget = mailboxManager.getTourPreviewContainer();
                    mailboxManager.setTourPreview(step != null && previewTarget != null && step.targetView == previewTarget);
                }
            }

            @Override
            public void onTourDismissed() {
                if (quickItemsManager != null) {
                    quickItemsManager.setTourPreview(false);
                }
                if (mailboxManager != null) {
                    mailboxManager.setTourPreview(false);
                }
            }
        });

        List<TutorialManager.TourStep> tourSteps = new ArrayList<>();
        tourSteps.add(new TutorialManager.TourStep(
                false, closeToHubBtn,
                "Switch to Utilities Hub",
                "Tap ✕ anytime to open the Ashport Pass Hub for Live Timers, Userscripts, Shortcuts, Message Center, and App Updates."
        ));
        tourSteps.add(new TutorialManager.TourStep(
                false, topTitleBox,
                "Browser Options & Tools",
                "Tap the dashed title bar to navigate to any ashport.net URL, copy the link, Find in Page, adjust Zoom, or open User Scripts and Message Center."
        ));
        tourSteps.add(new TutorialManager.TourStep(
                false, quickBookmark1,
                "Quick Bookmarks (☆)",
                "Tap ☆ to jump to a saved page. Long-press either bookmark slot to save the current page with your own custom emoji."
        ));
        tourSteps.add(new TutorialManager.TourStep(
                false, quickItemsBarView,
                "⚡ Quick Items Bar (Inventory)",
                "Open Inventory to see your Quick Items bar above the page. Tap + to pin medical, boosters, or drugs with live counts across all tabs, long-press any chip to set multi-use (1 / 5 / 10 / MAX) or reorder, and toggle Instant Drugs in + Setup.",
                2
        ));
        tourSteps.add(new TutorialManager.TourStep(
                false, bottomBar,
                "Tabs & Gestures",
                "Tap ⊕ to open a new tab, ••• to duplicate or close tabs, and long-press any tab in the strip to close it instantly."
        ));
        tourSteps.add(new TutorialManager.TourStep(
                true, timerDashboardView,
                "Live Timers, API Key & Alerts",
                "Tap 🔑 API Key to store your 'profile' key (AES-256 encrypted) for live bars, cooldowns, 3-state Heist timers, and Android live/completion notifications."
        ));
        tourSteps.add(new TutorialManager.TourStep(
                true, scriptsHubCard,
                "User Scripts Manager",
                "Paste, edit, or install .user.js scripts from a URL, toggle them on/off, and get confirmation-gated script update checks."
        ));
        tourSteps.add(new TutorialManager.TourStep(
                true, shortcutsHubCard,
                "Saved Shortcuts",
                "Keep your favorite Ashport pages one tap away. Tap a shortcut to open it here, or long-press to open it in a new tab."
        ));
        tourSteps.add(new TutorialManager.TourStep(
                true, mailboxHubCard,
                "Message Center",
                "Tap here anytime to open Message Center. An orange badge shows unread replies or ticket updates.",
                3
        ));
        tourSteps.add(new TutorialManager.TourStep(
                true, mailboxManager.getTourPreviewContainer(),
                "Tickets & Threaded Chat",
                "Verify once with your saved 'profile' API key (discarded immediately in memory) to browse My Tickets, open New Tickets with .json/.txt logs, reply on threads, and reopen closed tickets.",
                3
        ));
        tourSteps.add(new TutorialManager.TourStep(
                true, guideAndUpdatesGroup,
                "Updates, Links & Cheat Sheet",
                "Check GitHub Releases for new APKs, enable Android 'Open by default' for ashport.net links, and reopen this tour or the Cheat Sheet anytime here."
        ));
        tutorialManager.setSteps(tourSteps);
    }

    private String getCurrentActiveUrl() {
        BrowserTab active = getActiveTab();
        if (active == null) return DEFAULT_URL;
        String wvUrl = active.webView != null ? active.webView.getUrl() : null;
        if (wvUrl != null && !wvUrl.trim().isEmpty()) return wvUrl;
        return active.url != null ? active.url : DEFAULT_URL;
    }

    private String normalizeAshportUrl(String raw) {
        if (raw == null) return null;
        String trimmed = raw.trim();
        if (trimmed.isEmpty()) return null;
        if (!trimmed.startsWith("http://") && !trimmed.startsWith("https://")) {
            trimmed = "https://" + trimmed;
        }
        try {
            Uri uri = Uri.parse(trimmed);
            String host = uri.getHost() != null ? uri.getHost().toLowerCase(Locale.US) : "";
            if (host.equals("ashport.net") || host.endsWith(".ashport.net")) {
                if ("http".equalsIgnoreCase(uri.getScheme())) {
                    return uri.buildUpon().scheme("https").build().toString();
                }
                return uri.toString();
            }
        } catch (Exception ignored) {}
        return null;
    }

    private void openUrlSafely(BrowserTab targetTab, String rawUrl, boolean newTab) {
        if (rawUrl == null || rawUrl.trim().isEmpty()) return;
        String ashportUrl = normalizeAshportUrl(rawUrl);
        if (ashportUrl != null) {
            if (newTab || targetTab == null) {
                createNewTab(ashportUrl, true);
            } else {
                if (targetTab.gmBridge != null) targetTab.gmBridge.setCurrentUrl(ashportUrl);
                targetTab.webView.loadUrl(ashportUrl);
            }
        } else {
            String ext = rawUrl.trim();
            if (!ext.startsWith("http://") && !ext.startsWith("https://")) {
                ext = "https://" + ext;
            }
            try {
                startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(ext)));
            } catch (Exception e) {
                Toast.makeText(this, "Could not open external URL", Toast.LENGTH_SHORT).show();
            }
        }
    }

    private void startOnboardingFlow() {
        updateLinkStatusCardUI(isAshportLinkHandlingEnabled());

        if (Build.VERSION.SDK_INT >= 33) {
            SharedPreferences prefs = getSharedPreferences("AshportPDA_AppPrefs", Context.MODE_PRIVATE);
            boolean askedNotif = prefs.getBoolean("prompted_notifications_v1", false);
            if (!askedNotif && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                prefs.edit().putBoolean("prompted_notifications_v1", true).apply();
                requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, REQ_POST_NOTIFICATIONS);
                return;
            }
        }

        checkAndPromptLinkHandling(false);
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_POST_NOTIFICATIONS) {
            checkAndPromptLinkHandling(false);
        }
    }

    @Override
    @SuppressWarnings("deprecation")
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_MAILBOX_FILE) {
            if (mailboxManager != null) {
                mailboxManager.handleFilePickerResult(resultCode, data);
            }
            return;
        }
        if (requestCode == REQ_FILE_CHOOSER) {
            if (filePathCallback == null) return;
            Uri[] results = null;
            if (resultCode == Activity.RESULT_OK && data != null) {
                ClipData clipData = data.getClipData();
                if (clipData != null && clipData.getItemCount() > 0) {
                    results = new Uri[clipData.getItemCount()];
                    for (int i = 0; i < clipData.getItemCount(); i++) {
                        results[i] = clipData.getItemAt(i).getUri();
                    }
                } else {
                    results = WebChromeClient.FileChooserParams.parseResult(resultCode, data);
                    if (results == null && data.getData() != null) {
                        results = new Uri[]{ data.getData() };
                    }
                }
            }
            filePathCallback.onReceiveValue(results);
            filePathCallback = null;
        }
    }

    private Intent buildFilePickerIntent(WebChromeClient.FileChooserParams params) {
        Intent intent = new Intent(Intent.ACTION_GET_CONTENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);

        List<String> validMimes = new ArrayList<>();
        boolean allImages = true;
        if (params != null && params.getAcceptTypes() != null) {
            for (String raw : params.getAcceptTypes()) {
                if (raw == null) continue;
                for (String part : raw.split(",")) {
                    String t = part.trim().toLowerCase(Locale.US);
                    if (t.isEmpty()) continue;
                    if (t.startsWith(".")) {
                        if (t.equals(".jpg") || t.equals(".jpeg")) t = "image/jpeg";
                        else if (t.equals(".png")) t = "image/png";
                        else if (t.equals(".webp")) t = "image/webp";
                        else if (t.equals(".gif")) t = "image/gif";
                        else continue;
                    }
                    if (t.contains("/")) {
                        if (!validMimes.contains(t)) validMimes.add(t);
                        if (!t.startsWith("image/")) allImages = false;
                    }
                }
            }
        }

        if (validMimes.isEmpty()) {
            intent.setType("*/*");
        } else if (validMimes.size() == 1) {
            intent.setType(validMimes.get(0));
        } else {
            intent.setType(allImages ? "image/*" : "*/*");
            intent.putExtra(Intent.EXTRA_MIME_TYPES, validMimes.toArray(new String[0]));
        }

        if (params != null && params.getMode() == WebChromeClient.FileChooserParams.MODE_OPEN_MULTIPLE) {
            intent.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
        }
        return intent;
    }

    private boolean isAshportLinkHandlingEnabled() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            try {
                DomainVerificationManager dvm = getSystemService(DomainVerificationManager.class);
                if (dvm != null) {
                    DomainVerificationUserState state = dvm.getDomainVerificationUserState(getPackageName());
                    if (state != null && state.isLinkHandlingAllowed()) {
                        Map<String, Integer> hostMap = state.getHostToStateMap();
                        Integer hostState = hostMap.get("ashport.net");
                        return hostState != null &&
                                (hostState == DomainVerificationUserState.DOMAIN_STATE_SELECTED ||
                                 hostState == DomainVerificationUserState.DOMAIN_STATE_VERIFIED);
                    }
                }
            } catch (Exception ignored) {}
        }
        return false;
    }

    private void checkAndPromptLinkHandling(boolean forceDialog) {
        boolean enabled = isAshportLinkHandlingEnabled();
        updateLinkStatusCardUI(enabled);

        if (enabled) {
            promptBatteryOptimizationExemption();
            return;
        }

        SharedPreferences prefs = getSharedPreferences("AshportPDA_AppPrefs", Context.MODE_PRIVATE);
        boolean alreadyPrompted = prefs.getBoolean("prompted_link_handling", false);
        if (!forceDialog && alreadyPrompted) return;

        prefs.edit().putBoolean("prompted_link_handling", true).apply();

        new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle("🔗 Catch Ashport Links")
                .setMessage("To make Ashport Pass automatically open ashport.net links from Discord and other apps:\n\n1. Tap 'Open Link Settings' below.\n2. Tap '+ Add link' (or Supported web addresses).\n3. Check both ashport.net and www.ashport.net.")
                .setPositiveButton("Open Link Settings", (d, w) -> openSystemLinkSettings())
                .setNegativeButton("Later", null)
                .show();
    }

    @SuppressLint("BatteryLife")
    private void promptBatteryOptimizationExemption() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            try {
                PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
                SharedPreferences prefs = getSharedPreferences("AshportPDA_AppPrefs", Context.MODE_PRIVATE);
                if (pm != null && !pm.isIgnoringBatteryOptimizations(getPackageName()) && !prefs.getBoolean("prompted_battery_opt", false)) {
                    prefs.edit().putBoolean("prompted_battery_opt", true).apply();
                    Intent intent = new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:" + getPackageName()));
                    startActivity(intent);
                }
            } catch (Exception ignored) {}
        }
    }

    private void openSystemLinkSettings() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                Intent intent = new Intent(Settings.ACTION_APP_OPEN_BY_DEFAULT_SETTINGS,
                        Uri.parse("package:" + getPackageName()));
                startActivity(intent);
                return;
            }
        } catch (Exception ignored) {}

        try {
            Intent fallback = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.parse("package:" + getPackageName()));
            startActivity(fallback);
        } catch (Exception e) {
            Toast.makeText(this, "Could not open app link settings", Toast.LENGTH_SHORT).show();
        }
    }

    private void updateLinkStatusCardUI(boolean enabled) {
        if (linkCardContainer == null || linkCardTitle == null || linkCardSub == null) return;

        if (enabled) {
            linkCardContainer.setVisibility(View.GONE);
            return;
        }

        linkCardContainer.setVisibility(View.VISIBLE);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(Color.parseColor("#132738"));
        bg.setCornerRadius(dp(10));
        bg.setStroke(dp(2), Color.parseColor("#ffb74d"));
        linkCardTitle.setText("⚠️  Enable Ashport Link Catching");
        linkCardSub.setText("Tap here to open Android's 'Open by default' screen and check ashport.net");
        linkCardContainer.setBackground(bg);
    }

    private void updateMailboxHubCardBadge(int unreadCount) {
        if (mailboxHubCard == null || mailboxUnreadBadge == null) return;
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(Color.parseColor("#132738"));
        bg.setCornerRadius(dp(10));
        if (unreadCount > 0) {
            bg.setStroke(dp(2), Color.parseColor("#f2851d"));
            mailboxUnreadBadge.setText(unreadCount + " NEW");
            mailboxUnreadBadge.setVisibility(View.VISIBLE);
        } else {
            bg.setStroke(dp(2), Color.parseColor("#234156"));
            mailboxUnreadBadge.setVisibility(View.GONE);
        }
        mailboxHubCard.setBackground(bg);
    }

    private LinearLayout buildMailboxHubCard() {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(14);
        card.setPadding(pad, pad, pad, pad);

        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = dp(12);
        card.setLayoutParams(lp);

        LinearLayout topRow = new LinearLayout(this);
        topRow.setOrientation(LinearLayout.HORIZONTAL);
        topRow.setGravity(Gravity.CENTER_VERTICAL);

        TextView h = new TextView(this);
        h.setText("📬  Message Center");
        h.setTextColor(Color.WHITE);
        h.setTextSize(15f);
        h.setTypeface(Typeface.DEFAULT_BOLD);
        topRow.addView(h, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        mailboxUnreadBadge = new TextView(this);
        mailboxUnreadBadge.setTextColor(Color.WHITE);
        mailboxUnreadBadge.setTextSize(10f);
        mailboxUnreadBadge.setTypeface(Typeface.DEFAULT_BOLD);
        mailboxUnreadBadge.setPadding(dp(8), dp(3), dp(8), dp(3));
        GradientDrawable pillBg = new GradientDrawable();
        pillBg.setColor(Color.parseColor("#f2851d"));
        pillBg.setCornerRadius(dp(12));
        mailboxUnreadBadge.setBackground(pillBg);
        mailboxUnreadBadge.setVisibility(View.GONE);
        topRow.addView(mailboxUnreadBadge);
        card.addView(topRow);

        TextView s = new TextView(this);
        s.setText("View your tickets, chat on threads, or send suggestions, bugs & data");
        s.setTextColor(Color.parseColor("#90a4ae"));
        s.setTextSize(12f);
        s.setPadding(0, dp(3), 0, 0);
        card.addView(s);

        card.setOnClickListener(v -> mailboxManager.openMessageCenter(
                getCurrentActiveUrl(),
                autoUpdater != null ? autoUpdater.getCurrentVersionName() : "1.7.0"
        ));

        mailboxHubCard = card;
        updateMailboxHubCardBadge(mailboxManager != null ? mailboxManager.getCachedUnreadCount() : 0);
        return card;
    }

    private LinearLayout buildHubScreen() {
        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        layout.setBackgroundColor(Color.parseColor("#0b1926"));

        hubScroll = new ScrollView(this);
        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(18);
        content.setPadding(pad, dp(24), pad, pad);

        TextView badge = new TextView(this);
        badge.setText("⚓ ASHPORT COMPANION");
        badge.setTextColor(Color.parseColor("#f2851d"));
        badge.setTextSize(12f);
        badge.setTypeface(Typeface.DEFAULT_BOLD);
        content.addView(badge);

        TextView title = new TextView(this);
        title.setText("ASHPORT PASS");
        title.setTextColor(Color.WHITE);
        title.setTextSize(28f);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setPadding(0, dp(2), 0, dp(2));
        content.addView(title);

        hubStatusSubtitle = new TextView(this);
        hubStatusSubtitle.setText("Syndicate Browser, Userscript Engine & Live Timers");
        hubStatusSubtitle.setTextColor(Color.parseColor("#90a4ae"));
        hubStatusSubtitle.setTextSize(13f);
        hubStatusSubtitle.setPadding(0, 0, 0, dp(16));
        content.addView(hubStatusSubtitle);

        content.addView(makeHubCard(
                "🌐  Open Ashport Browser",
                "Return to your active game tabs and live session",
                "#f2851d",
                v -> showBrowser()
        ));

        linkCardContainer = new LinearLayout(this);
        linkCardContainer.setOrientation(LinearLayout.VERTICAL);
        int cPad = dp(14);
        linkCardContainer.setPadding(cPad, cPad, cPad, cPad);
        LinearLayout.LayoutParams linkLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        linkLp.bottomMargin = dp(12);
        linkCardContainer.setLayoutParams(linkLp);

        linkCardTitle = new TextView(this);
        linkCardTitle.setTextColor(Color.WHITE);
        linkCardTitle.setTextSize(15f);
        linkCardTitle.setTypeface(Typeface.DEFAULT_BOLD);
        linkCardContainer.addView(linkCardTitle);

        linkCardSub = new TextView(this);
        linkCardSub.setTextColor(Color.parseColor("#90a4ae"));
        linkCardSub.setTextSize(12f);
        linkCardSub.setPadding(0, dp(3), 0, 0);
        linkCardContainer.addView(linkCardSub);

        linkCardContainer.setOnClickListener(v -> openSystemLinkSettings());
        updateLinkStatusCardUI(isAshportLinkHandlingEnabled());
        content.addView(linkCardContainer);

        timerDashboardView = apiTimerManager.buildDashboardView();
        content.addView(timerDashboardView);

        scriptsHubCard = makeHubCard(
                "📜  User Scripts Manager",
                "Toggle, edit, paste, or install .user.js scripts from URL",
                "#234156",
                v -> scriptManager.showScriptManagerDialog()
        );
        content.addView(scriptsHubCard);

        shortcutsHubCard = makeHubCard(
                "♡  Saved Shortcuts",
                "Quick-jump to your favorite Ashport city pages",
                "#234156",
                v -> shortcutManager.showBrowseShortcutsDialog((url, newTab) -> {
                    showBrowser();
                    openUrlSafely(getActiveTab(), url, newTab);
                })
        );
        content.addView(shortcutsHubCard);

        content.addView(buildMailboxHubCard());

        guideAndUpdatesGroup = new LinearLayout(this);
        guideAndUpdatesGroup.setOrientation(LinearLayout.VERTICAL);

        guideHubCard = makeHubCard(
                "❓  App Guide & Cheat Sheet",
                "Replay the interactive spotlight tour or view tips & gestures",
                "#234156",
                v -> {
                    if (tutorialManager != null) tutorialManager.showGuideMenu();
                }
        );
        guideAndUpdatesGroup.addView(guideHubCard);

        updatesHubCard = makeHubCard(
                "⬇  App Updates (v" + (autoUpdater != null ? autoUpdater.getCurrentVersionName() : "1.7.0") + ")",
                "Tap to check GitHub Releases for a newer Ashport Pass APK",
                "#234156",
                v -> autoUpdater.checkForUpdates(true)
        );
        guideAndUpdatesGroup.addView(updatesHubCard);
        content.addView(guideAndUpdatesGroup);

        hubScroll.addView(content);
        layout.addView(hubScroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        return layout;
    }

    private View makeHubCard(String heading, String subtext, String borderHex, View.OnClickListener onClick) {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(14);
        card.setPadding(pad, pad, pad, pad);

        GradientDrawable bg = new GradientDrawable();
        bg.setColor(Color.parseColor("#132738"));
        bg.setStroke(dp(2), Color.parseColor(borderHex));
        bg.setCornerRadius(dp(10));
        card.setBackground(bg);

        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = dp(12);
        card.setLayoutParams(lp);

        TextView h = new TextView(this);
        h.setText(heading);
        h.setTextColor(Color.WHITE);
        h.setTextSize(15f);
        h.setTypeface(Typeface.DEFAULT_BOLD);
        card.addView(h);

        TextView s = new TextView(this);
        s.setText(subtext);
        s.setTextColor(Color.parseColor("#90a4ae"));
        s.setTextSize(12f);
        s.setPadding(0, dp(3), 0, 0);
        card.addView(s);

        card.setOnClickListener(onClick);
        return card;
    }

    private LinearLayout buildBrowserScreen() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.parseColor("#121212"));

        LinearLayout topBar = new LinearLayout(this);
        topBar.setOrientation(LinearLayout.HORIZONTAL);
        topBar.setGravity(Gravity.CENTER_VERTICAL);
        topBar.setBackgroundColor(Color.parseColor("#1a1c1e"));
        topBar.setPadding(dp(6), dp(6), dp(6), dp(6));

        closeToHubBtn = new TextView(this);
        closeToHubBtn.setText("✕");
        closeToHubBtn.setTextColor(Color.parseColor("#d0d0d0"));
        closeToHubBtn.setTextSize(20f);
        closeToHubBtn.setGravity(Gravity.CENTER);
        closeToHubBtn.setLayoutParams(new LinearLayout.LayoutParams(dp(42), dp(38)));
        closeToHubBtn.setOnClickListener(v -> showHub());
        topBar.addView(closeToHubBtn);

        topTitleBox = new TextView(this);
        topTitleBox.setText("Ashport");
        topTitleBox.setTextColor(Color.parseColor("#e0e0e0"));
        topTitleBox.setTextSize(16f);
        topTitleBox.setSingleLine(true);
        topTitleBox.setEllipsize(TextUtils.TruncateAt.END);
        topTitleBox.setPadding(dp(12), dp(6), dp(12), dp(6));
        GradientDrawable dashedBox = new GradientDrawable();
        dashedBox.setColor(Color.parseColor("#141618"));
        dashedBox.setCornerRadius(dp(4));
        dashedBox.setStroke(dp(1), Color.parseColor("#555555"), dp(4), dp(3));
        topTitleBox.setBackground(dashedBox);
        LinearLayout.LayoutParams titleLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        titleLp.leftMargin = dp(6);
        titleLp.rightMargin = dp(6);
        topTitleBox.setLayoutParams(titleLp);
        topTitleBox.setOnClickListener(v -> showOptionsModal());
        topBar.addView(topTitleBox);

        TextView reloadBtn = new TextView(this);
        reloadBtn.setText("↻");
        reloadBtn.setTextColor(Color.parseColor("#d0d0d0"));
        reloadBtn.setTextSize(22f);
        reloadBtn.setGravity(Gravity.CENTER);
        reloadBtn.setLayoutParams(new LinearLayout.LayoutParams(dp(42), dp(38)));
        reloadBtn.setOnClickListener(v -> {
            BrowserTab active = getActiveTab();
            if (active != null) active.webView.reload();
        });
        quickBookmark1 = makeQuickBookmarkButton(1);
        quickBookmark2 = makeQuickBookmarkButton(2);
        topBar.addView(quickBookmark1);
        topBar.addView(quickBookmark2);
        topBar.addView(reloadBtn);
        refreshQuickBookmarksUI();
        root.addView(topBar);

        findBar = new LinearLayout(this);
        findBar.setOrientation(LinearLayout.HORIZONTAL);
        findBar.setGravity(Gravity.CENTER_VERTICAL);
        findBar.setBackgroundColor(Color.parseColor("#25282b"));
        findBar.setPadding(dp(8), dp(4), dp(8), dp(4));
        findBar.setVisibility(View.GONE);

        findInput = new EditText(this);
        findInput.setHint("Find in page...");
        findInput.setTextColor(Color.WHITE);
        findInput.setHintTextColor(Color.GRAY);
        findInput.setSingleLine(true);
        findInput.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        findInput.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {
                BrowserTab active = getActiveTab();
                if (active != null) active.webView.findAllAsync(s.toString());
            }
            @Override public void afterTextChanged(Editable s) {}
        });
        findBar.addView(findInput);

        Button findPrev = makeSmallBarButton("▲");
        findPrev.setOnClickListener(v -> {
            BrowserTab active = getActiveTab();
            if (active != null) active.webView.findNext(false);
        });
        findBar.addView(findPrev);

        Button findNext = makeSmallBarButton("▼");
        findNext.setOnClickListener(v -> {
            BrowserTab active = getActiveTab();
            if (active != null) active.webView.findNext(true);
        });
        findBar.addView(findNext);

        Button findClose = makeSmallBarButton("✕");
        findClose.setOnClickListener(v -> {
            findBar.setVisibility(View.GONE);
            findInput.setText("");
            BrowserTab active = getActiveTab();
            if (active != null) active.webView.clearMatches();
        });
        findBar.addView(findClose);
        root.addView(findBar);

        // Native Quick Items Bar (visible only on /inventory*)
        quickItemsBarView = quickItemsManager.buildBarView();
        root.addView(quickItemsBarView, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        webViewStack = new FrameLayout(this);
        root.addView(webViewStack, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        bottomBar = new LinearLayout(this);
        bottomBar.setOrientation(LinearLayout.HORIZONTAL);
        bottomBar.setGravity(Gravity.CENTER_VERTICAL);
        bottomBar.setBackgroundColor(Color.parseColor("#1e2022"));

        HorizontalScrollView tabScroll = new HorizontalScrollView(this);
        tabScroll.setHorizontalScrollBarEnabled(false);
        tabStrip = new LinearLayout(this);
        tabStrip.setOrientation(LinearLayout.HORIZONTAL);
        tabScroll.addView(tabStrip);
        bottomBar.addView(tabScroll, new LinearLayout.LayoutParams(0, dp(44), 1f));

        TextView tabMenuBtn = new TextView(this);
        tabMenuBtn.setText("•••");
        tabMenuBtn.setTextColor(Color.parseColor("#90a4ae"));
        tabMenuBtn.setTextSize(16f);
        tabMenuBtn.setGravity(Gravity.CENTER);
        tabMenuBtn.setBackground(makeBorderedCell("#26292c", "#3e4347"));
        tabMenuBtn.setLayoutParams(new LinearLayout.LayoutParams(dp(48), dp(44)));
        tabMenuBtn.setOnClickListener(v -> showTabActionsMenu());
        bottomBar.addView(tabMenuBtn);

        TextView newTabBtn = new TextView(this);
        newTabBtn.setText("⊕");
        newTabBtn.setTextColor(Color.parseColor("#b0bec5"));
        newTabBtn.setTextSize(22f);
        newTabBtn.setGravity(Gravity.CENTER);
        newTabBtn.setBackground(makeBorderedCell("#26292c", "#3e4347"));
        newTabBtn.setLayoutParams(new LinearLayout.LayoutParams(dp(48), dp(44)));
        newTabBtn.setOnClickListener(v -> createNewTab(DEFAULT_URL, true));
        bottomBar.addView(newTabBtn);

        root.addView(bottomBar);
        return root;
    }

    private void showOptionsModal() {
        BrowserTab active = getActiveTab();
        final String currentUrl = getCurrentActiveUrl();
        final String currentTitle = active != null ? active.title : "Ashport";

        AlertDialog.Builder builder = new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog);
        ScrollView scroll = new ScrollView(this);

        LinearLayout panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setGravity(Gravity.CENTER_HORIZONTAL);
        int pad = dp(18);
        panel.setPadding(pad, dp(16), pad, pad);

        GradientDrawable panelBg = new GradientDrawable();
        panelBg.setColor(Color.parseColor("#3a3c3f"));
        panelBg.setCornerRadius(dp(14));
        panel.setBackground(panelBg);

        TextView phoneIcon = new TextView(this);
        phoneIcon.setText("📱");
        phoneIcon.setTextSize(26f);
        phoneIcon.setGravity(Gravity.CENTER);
        panel.addView(phoneIcon);

        TextView optionsHeader = new TextView(this);
        optionsHeader.setText("OPTIONS");
        optionsHeader.setTextColor(Color.parseColor("#e0e0e0"));
        optionsHeader.setTextSize(13f);
        optionsHeader.setPadding(0, dp(4), 0, dp(14));
        panel.addView(optionsHeader);

        AlertDialog dialog = builder.setView(scroll).create();
        if (dialog.getWindow() != null) {
            dialog.getWindow().setBackgroundDrawableResource(android.R.color.transparent);
        }

        LinearLayout urlRow = new LinearLayout(this);
        urlRow.setOrientation(LinearLayout.HORIZONTAL);
        urlRow.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams urlRowLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        urlRowLp.bottomMargin = dp(14);
        urlRow.setLayoutParams(urlRowLp);

        EditText urlInput = new EditText(this);
        urlInput.setHint("Browse URL (ashport.net)");
        urlInput.setTextColor(Color.WHITE);
        urlInput.setHintTextColor(Color.parseColor("#aaaaaa"));
        urlInput.setSingleLine(true);
        urlInput.setTextSize(14f);
        urlInput.setPadding(dp(12), dp(10), dp(12), dp(10));
        GradientDrawable inputBg = new GradientDrawable();
        inputBg.setColor(Color.parseColor("#323437"));
        inputBg.setStroke(dp(1), Color.parseColor("#888888"));
        inputBg.setCornerRadius(dp(6));
        urlInput.setBackground(inputBg);
        urlRow.addView(urlInput, new LinearLayout.LayoutParams(0, dp(44), 1f));

        TextView goBtn = new TextView(this);
        goBtn.setText("»");
        goBtn.setTextColor(Color.WHITE);
        goBtn.setTextSize(26f);
        goBtn.setTypeface(Typeface.DEFAULT_BOLD);
        goBtn.setGravity(Gravity.CENTER);
        goBtn.setLayoutParams(new LinearLayout.LayoutParams(dp(48), dp(44)));
        goBtn.setOnClickListener(v -> {
            String raw = urlInput.getText().toString().trim();
            if (!raw.isEmpty()) {
                dialog.dismiss();
                openUrlSafely(active, raw, false);
            }
        });
        urlRow.addView(goBtn);
        panel.addView(urlRow);

        panel.addView(makeModalActionButton("🏠   Ashport Home", v -> {
            dialog.dismiss();
            openUrlSafely(active, DEFAULT_URL, false);
        }));

        panel.addView(makeModalActionButton("📋   Copy URL", v -> {
            ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm != null) {
                cm.setPrimaryClip(ClipData.newPlainText("Ashport URL", currentUrl));
                Toast.makeText(this, "URL copied to clipboard", Toast.LENGTH_SHORT).show();
            }
            dialog.dismiss();
        }));

        panel.addView(makeModalActionButton("♡   Browse shortcuts", v -> {
            dialog.dismiss();
            shortcutManager.showBrowseShortcutsDialog((targetUrl, newTab) ->
                    openUrlSafely(active, targetUrl, newTab));
        }));

        panel.addView(makeModalActionButton("♡+  Save as shortcut", v -> {
            dialog.dismiss();
            shortcutManager.showSaveShortcutDialog(currentTitle, currentUrl);
        }));

        panel.addView(makeModalActionButton("🔍   Find in page", v -> {
            dialog.dismiss();
            findBar.setVisibility(View.VISIBLE);
            findInput.requestFocus();
        }));

        panel.addView(makeModalActionButton("↗   External browser", v -> {
            dialog.dismiss();
            try {
                startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(currentUrl)));
            } catch (Exception ignored) {}
        }));

        View div1 = new View(this);
        div1.setBackgroundColor(Color.parseColor("#525558"));
        LinearLayout.LayoutParams divLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1));
        divLp.topMargin = dp(6);
        divLp.bottomMargin = dp(8);
        panel.addView(div1, divLp);

        TextView zoomLabel = new TextView(this);
        zoomLabel.setText("ZOOM");
        zoomLabel.setTextColor(Color.parseColor("#cfcfcf"));
        zoomLabel.setTextSize(11f);
        zoomLabel.setPadding(0, 0, 0, dp(8));
        panel.addView(zoomLabel);

        LinearLayout zoomRow = new LinearLayout(this);
        zoomRow.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams zoomRowLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        zoomRowLp.bottomMargin = dp(12);
        zoomRow.setLayoutParams(zoomRowLp);

        Button zoomOutBtn = makeZoomButton("—");
        zoomOutBtn.setOnClickListener(v -> adjustZoom(active, -10));

        Button zoomResetBtn = makeZoomButton("↻");
        zoomResetBtn.setOnClickListener(v -> adjustZoom(active, 0));

        Button zoomInBtn = makeZoomButton("＋");
        zoomInBtn.setOnClickListener(v -> adjustZoom(active, +10));

        LinearLayout.LayoutParams zLp1 = new LinearLayout.LayoutParams(0, dp(42), 1f);
        zLp1.rightMargin = dp(8);
        LinearLayout.LayoutParams zLp2 = new LinearLayout.LayoutParams(0, dp(42), 1f);
        zLp2.rightMargin = dp(8);
        LinearLayout.LayoutParams zLp3 = new LinearLayout.LayoutParams(0, dp(42), 1f);

        zoomRow.addView(zoomOutBtn, zLp1);
        zoomRow.addView(zoomResetBtn, zLp2);
        zoomRow.addView(zoomInBtn, zLp3);
        panel.addView(zoomRow);

        panel.addView(makeModalActionButton("📜   User Scripts", v -> {
            dialog.dismiss();
            scriptManager.showScriptManagerDialog();
        }));

        panel.addView(makeModalActionButton("📬   Message Center", v -> {
            dialog.dismiss();
            mailboxManager.openMessageCenter(
                    currentUrl,
                    autoUpdater != null ? autoUpdater.getCurrentVersionName() : "1.7.0"
            );
        }));

        scroll.addView(panel);
        dialog.show();
    }

    private Button makeModalActionButton(String label, View.OnClickListener onClick) {
        Button btn = new Button(this);
        btn.setText(label);
        btn.setTextColor(Color.WHITE);
        btn.setAllCaps(false);
        btn.setTextSize(14f);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(Color.parseColor("#5c7c8e"));
        bg.setCornerRadius(dp(6));
        btn.setBackground(bg);

        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(44));
        lp.bottomMargin = dp(10);
        btn.setLayoutParams(lp);
        btn.setOnClickListener(onClick);
        return btn;
    }

    private Button makeZoomButton(String symbol) {
        Button btn = new Button(this);
        btn.setText(symbol);
        btn.setTextColor(Color.WHITE);
        btn.setTextSize(18f);
        btn.setAllCaps(false);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(Color.parseColor("#5c7c8e"));
        bg.setCornerRadius(dp(6));
        btn.setBackground(bg);
        return btn;
    }

    private void adjustZoom(BrowserTab tab, int delta) {
        if (tab == null) return;
        if (delta == 0) {
            tab.zoom = 100;
        } else {
            tab.zoom = Math.max(50, Math.min(200, tab.zoom + delta));
        }
        tab.webView.getSettings().setTextZoom(tab.zoom);
        Toast.makeText(this, "Zoom: " + tab.zoom + "%", Toast.LENGTH_SHORT).show();
    }

    @SuppressLint("SetJavaScriptEnabled")
    @SuppressWarnings("deprecation")
    private void createNewTab(String url, boolean switchToIt) {
        String safeUrl = normalizeAshportUrl(url);
        if (safeUrl == null) safeUrl = DEFAULT_URL;

        final BrowserTab tab = new BrowserTab();
        tab.url = safeUrl;
        WebView wv = new WebView(this);
        tab.webView = wv;

        CookieManager cm = CookieManager.getInstance();
        cm.setAcceptCookie(true);
        cm.setAcceptThirdPartyCookies(wv, true);

        WebSettings s = wv.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setDatabaseEnabled(true);
        s.setLoadWithOverviewMode(true);
        s.setUseWideViewPort(true);
        s.setBuiltInZoomControls(true);
        s.setDisplayZoomControls(false);
        s.setAllowContentAccess(true);
        s.setAllowFileAccess(false);
        s.setAllowFileAccessFromFileURLs(false);
        s.setAllowUniversalAccessFromFileURLs(false);
        s.setGeolocationEnabled(false);
        s.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);

        String defaultUa = s.getUserAgentString();
        if (defaultUa != null) {
            String cleanUa = defaultUa.replace("; wv)", ")").replace("Version/4.0 ", "");
            s.setUserAgentString(cleanUa);
        }

        GmBridge gmBridge = new GmBridge(this, wv);
        gmBridge.setCurrentUrl(safeUrl);
        gmBridge.setQuickItemsListener(new GmBridge.QuickItemsBridgeListener() {
            @Override
            public void onRouteChanged(String routeUrl) {
                tab.url = routeUrl;
                if (getActiveTab() == tab && quickItemsManager != null) {
                    quickItemsManager.updateVisibilityForUrl(routeUrl);
                }
            }

            @Override
            public void onInventoryData(String itemsJson) {
                if (quickItemsManager != null) {
                    quickItemsManager.onInventoryDataReceived(itemsJson);
                }
            }

            @Override
            public void onQuickItemResult(String itemId, boolean ok, String message) {
                if (quickItemsManager != null) {
                    quickItemsManager.onQuickItemResult(itemId, ok, message);
                }
            }
        });
        tab.gmBridge = gmBridge;
        wv.addJavascriptInterface(gmBridge, "AndroidGMBridge");
        wv.addJavascriptInterface(gmBridge, "AshportPass");
        attachScriptsToTab(tab);

        wv.setWebChromeClient(new WebChromeClient() {
            @Override
            public void onReceivedTitle(WebView view, String title) {
                super.onReceivedTitle(view, title);
                if (title != null && !title.trim().isEmpty()) {
                    String clean = title.replace(" - Ashport", "").replace(" | Ashport", "").trim();
                    tab.title = clean.isEmpty() ? title : clean;
                    updateBarsUI();
                }
            }

            @Override
            @SuppressWarnings("deprecation")
            public boolean onShowFileChooser(WebView webView, ValueCallback<Uri[]> callback,
                                             WebChromeClient.FileChooserParams fileChooserParams) {
                if (filePathCallback != null) {
                    filePathCallback.onReceiveValue(null);
                    filePathCallback = null;
                }

                if (normalizeAshportUrl(webView.getUrl()) == null) {
                    return false;
                }

                Intent pickerIntent = buildFilePickerIntent(fileChooserParams);
                filePathCallback = callback;
                try {
                    startActivityForResult(Intent.createChooser(pickerIntent, "Select file"), REQ_FILE_CHOOSER);
                    return true;
                } catch (Exception e) {
                    filePathCallback = null;
                    Toast.makeText(MainActivity.this, "Could not open file picker", Toast.LENGTH_SHORT).show();
                    return false;
                }
            }
        });

        wv.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                Uri uri = request.getUrl();
                String host = uri.getHost() != null ? uri.getHost().toLowerCase(Locale.US) : "";
                if (host.equals("ashport.net") || host.endsWith(".ashport.net")) {
                    if ("http".equalsIgnoreCase(uri.getScheme())) {
                        String upgraded = uri.buildUpon().scheme("https").build().toString();
                        gmBridge.setCurrentUrl(upgraded);
                        view.loadUrl(upgraded);
                        return true;
                    }
                    return false;
                } else {
                    try {
                        startActivity(new Intent(Intent.ACTION_VIEW, uri));
                    } catch (Exception ignored) {}
                    return true;
                }
            }

            @Override
            public void onPageStarted(WebView view, String startedUrl, Bitmap favicon) {
                super.onPageStarted(view, startedUrl, favicon);
                tab.url = startedUrl;
                gmBridge.setCurrentUrl(startedUrl);
                if (getActiveTab() == tab && quickItemsManager != null) {
                    quickItemsManager.updateVisibilityForUrl(startedUrl);
                }
            }

            @Override
            public void doUpdateVisitedHistory(WebView view, String visitedUrl, boolean isReload) {
                super.doUpdateVisitedHistory(view, visitedUrl, isReload);
                tab.url = visitedUrl;
                gmBridge.setCurrentUrl(visitedUrl);
                if (getActiveTab() == tab && quickItemsManager != null) {
                    quickItemsManager.updateVisibilityForUrl(visitedUrl);
                }
            }

            @Override
            public void onPageFinished(WebView view, String loadedUrl) {
                super.onPageFinished(view, loadedUrl);
                tab.url = loadedUrl;
                gmBridge.setCurrentUrl(loadedUrl);
                if (getActiveTab() == tab && quickItemsManager != null) {
                    quickItemsManager.updateVisibilityForUrl(loadedUrl);
                }
                if (apiTimerManager != null) apiTimerManager.syncIfNeededOnActivity(45000L);
                updateBarsUI();
            }
        });

        wv.setVisibility(View.GONE);
        webViewStack.addView(wv, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        tabs.add(tab);

        wv.loadUrl(safeUrl);

        if (switchToIt || activeTabIndex == -1) {
            switchToTab(tabs.size() - 1);
        } else {
            updateBarsUI();
        }
    }

    private void switchToTab(int index) {
        if (index < 0 || index >= tabs.size()) return;
        activeTabIndex = index;
        for (int i = 0; i < tabs.size(); i++) {
            tabs.get(i).webView.setVisibility(i == index ? View.VISIBLE : View.GONE);
        }
        if (quickItemsManager != null) {
            quickItemsManager.updateVisibilityForUrl(getCurrentActiveUrl());
        }
        updateBarsUI();
    }

    private void closeTab(int index) {
        if (index < 0 || index >= tabs.size()) return;
        if (tabs.size() == 1) {
            openUrlSafely(tabs.get(0), DEFAULT_URL, false);
            return;
        }
        BrowserTab removed = tabs.remove(index);
        webViewStack.removeView(removed.webView);
        removed.webView.destroy();

        if (activeTabIndex >= tabs.size()) {
            activeTabIndex = tabs.size() - 1;
        }
        switchToTab(activeTabIndex);
    }

    private void showTabActionsMenu() {
        BrowserTab active = getActiveTab();
        if (active == null) return;
        String[] options = {
                "➕ Duplicate Current Tab",
                "✕ Close Current Tab",
                "🧹 Close All Other Tabs"
        };
        new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle("Tab Management (" + tabs.size() + " open)")
                .setItems(options, (d, which) -> {
                    if (which == 0) {
                        createNewTab(active.webView.getUrl() != null ? active.webView.getUrl() : DEFAULT_URL, true);
                    } else if (which == 1) {
                        closeTab(activeTabIndex);
                    } else if (which == 2) {
                        BrowserTab keep = getActiveTab();
                        for (int i = tabs.size() - 1; i >= 0; i--) {
                            if (tabs.get(i) != keep) {
                                BrowserTab rem = tabs.remove(i);
                                webViewStack.removeView(rem.webView);
                                rem.webView.destroy();
                            }
                        }
                        activeTabIndex = 0;
                        switchToTab(0);
                    }
                })
                .show();
    }

    private void updateBarsUI() {
        BrowserTab active = getActiveTab();
        if (active != null && topTitleBox != null) {
            topTitleBox.setText(active.title);
        }

        if (hubStatusSubtitle != null) {
            int enabledCount = scriptManager.getEnabledScripts().size();
            hubStatusSubtitle.setText(tabs.size() + " Active Tab(s)  •  " + enabledCount + " Userscript(s) Enabled");
        }

        if (tabStrip == null) return;
        tabStrip.removeAllViews();

        for (int i = 0; i < tabs.size(); i++) {
            final int tabIdx = i;
            BrowserTab t = tabs.get(i);
            boolean isCurrent = (i == activeTabIndex);

            TextView tabBtn = new TextView(this);
            tabBtn.setText(t.title);
            tabBtn.setSingleLine(true);
            tabBtn.setEllipsize(TextUtils.TruncateAt.END);
            tabBtn.setMaxWidth(dp(140));
            tabBtn.setMinWidth(dp(72));
            tabBtn.setGravity(Gravity.CENTER);
            tabBtn.setPadding(dp(14), 0, dp(14), 0);
            tabBtn.setTextSize(13f);
            tabBtn.setTextColor(isCurrent ? Color.parseColor("#90caf9") : Color.parseColor("#b0bec5"));
            tabBtn.setTypeface(isCurrent ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT);
            tabBtn.setBackground(makeBorderedCell(
                    isCurrent ? "#2b3640" : "#1e2022",
                    isCurrent ? "#64b5f6" : "#373b3e"
            ));

            tabBtn.setOnClickListener(v -> switchToTab(tabIdx));
            tabBtn.setOnLongClickListener(v -> {
                closeTab(tabIdx);
                return true;
            });

            tabStrip.addView(tabBtn, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, dp(44)));
        }
    }

    private String globToJsRegex(String glob) {
        if (glob == null || glob.trim().isEmpty() || "*".equals(glob.trim())) return ".*";
        StringBuilder sb = new StringBuilder("^");
        for (int i = 0; i < glob.length(); i++) {
            char c = glob.charAt(i);
            if (c == '*') sb.append(".*");
            else if (c == '?') sb.append(".");
            else if ("\\.[]{}()+-^$|".indexOf(c) != -1) sb.append("\\").append(c);
            else sb.append(c);
        }
        sb.append("$");
        return sb.toString();
    }

    private void attachScriptsToTab(BrowserTab tab) {
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) return;

        for (ScriptHandler h : tab.scriptHandlers) {
            try { h.remove(); } catch (Exception ignored) {}
        }
        tab.scriptHandlers.clear();

        Set<String> allowedOrigins = new HashSet<>(Arrays.asList(
                "https://ashport.net",
                "https://*.ashport.net"
        ));

        if (!cachedPolyfill.isEmpty()) {
            tab.scriptHandlers.add(WebViewCompat.addDocumentStartJavaScript(tab.webView, cachedPolyfill, allowedOrigins));
        }

        for (ScriptManager.UserScript script : scriptManager.getEnabledScripts()) {
            boolean isDocStart = "document-start".equalsIgnoreCase(script.runAt) ||
                    (script.code.contains("@run-at") && script.code.contains("document-start"));

            JSONArray regexArray = new JSONArray();
            if (script.matchPatterns != null && !script.matchPatterns.isEmpty()) {
                for (String pat : script.matchPatterns) {
                    regexArray.put(globToJsRegex(pat));
                }
            } else {
                regexArray.put(globToJsRegex(script.matchPattern));
            }
            String matchGuard = "if (!(" + regexArray.toString() +
                    ".some(function(p){ return new RegExp(p, 'i').test(window.location.href); }))) return;\n";

            String safeName = JSONObject.quote(script.name != null ? script.name : "Userscript");
            String catchBlock = "catch (e) { console.error('[AshportPass Script Error]', " + safeName + ", e); " +
                    "try { if (window.AndroidGMBridge && window.AndroidGMBridge.showToast) { " +
                    "window.AndroidGMBridge.showToast('⚠️ ' + " + safeName + " + ' failed: ' + (e && e.message ? e.message : e)); " +
                    "} } catch (_) {} }";

            String wrapped;
            if (isDocStart) {
                wrapped = "(function() {\n" + matchGuard + "try {\n" + script.code + "\n} " + catchBlock + "\n})();";
            } else {
                wrapped = "(function() {\n" + matchGuard +
                        "  function __run() { try {\n" + script.code + "\n  } " + catchBlock + " }\n" +
                        "  if (document.readyState === 'loading') {\n" +
                        "    document.addEventListener('DOMContentLoaded', __run, { once: true });\n" +
                        "  } else {\n" +
                        "    __run();\n" +
                        "  }\n" +
                        "})();";
            }
            tab.scriptHandlers.add(WebViewCompat.addDocumentStartJavaScript(tab.webView, wrapped, allowedOrigins));
        }
    }

    private void rebindScriptsAcrossAllTabs() {
        for (BrowserTab tab : tabs) {
            attachScriptsToTab(tab);
        }
        updateBarsUI();
    }

    private void showHub() {
        updateBarsUI();
        updateLinkStatusCardUI(isAshportLinkHandlingEnabled());
        browserView.setVisibility(View.GONE);
        hubView.setVisibility(View.VISIBLE);
        apiTimerManager.startTicker();
        if (mailboxManager != null) {
            updateMailboxHubCardBadge(mailboxManager.getCachedUnreadCount());
            mailboxManager.refreshUnreadBadgeAsync(false);
        }
    }

    private void showBrowser() {
        apiTimerManager.stopTicker();
        apiTimerManager.syncIfNeededOnActivity(10000L);
        hubView.setVisibility(View.GONE);
        browserView.setVisibility(View.VISIBLE);
        if (quickItemsManager != null) {
            quickItemsManager.updateVisibilityForUrl(getCurrentActiveUrl());
        }
        updateBarsUI();
    }

    private BrowserTab getActiveTab() {
        if (activeTabIndex >= 0 && activeTabIndex < tabs.size()) {
            return tabs.get(activeTabIndex);
        }
        return null;
    }

    private void handleBackNavigation() {
        if (tutorialManager != null && tutorialManager.isShowing()) {
            tutorialManager.dismissTour(true);
            return;
        }
        if (mailboxManager != null && mailboxManager.isShowing()) {
            mailboxManager.handleBackPressed();
            return;
        }
        if (browserView.getVisibility() == View.VISIBLE) {
            BrowserTab active = getActiveTab();
            if (active != null && active.webView.canGoBack()) {
                active.webView.goBack();
            } else {
                showHub();
            }
        } else {
            finish();
        }
    }

    @Override
    @SuppressWarnings("deprecation")
    public void onBackPressed() {
        handleBackNavigation();
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        if (handleMailboxIntent(intent, false)) {
            return;
        }
        String targetUrl = extractUrlFromIntent(intent);
        if (targetUrl != null) {
            if (mailboxManager != null && mailboxManager.isShowing()) {
                mailboxManager.hide();
            }
            showBrowser();
            openUrlSafely(getActiveTab(), targetUrl, false);
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        updateLinkStatusCardUI(isAshportLinkHandlingEnabled());
        if (autoUpdater != null) autoUpdater.checkForUpdatesIfDue();
        if (scriptManager != null) scriptManager.checkForScriptUpdatesIfDue();
        if (mailboxManager != null) {
            updateMailboxHubCardBadge(mailboxManager.getCachedUnreadCount());
            mailboxManager.refreshUnreadBadgeAsync(false);
        }
        if (hubView != null && hubView.getVisibility() == View.VISIBLE
                && (mailboxManager == null || !mailboxManager.isShowing())) {
            apiTimerManager.startTicker();
        }
    }

    @Override
    protected void onPause() {
        super.onPause();
        apiTimerManager.stopTicker();
        apiTimerManager.syncIfNeededOnActivity(10000L);
        CookieManager.getInstance().flush();
    }

    @Override
    protected void onDestroy() {
        if (filePathCallback != null) {
            filePathCallback.onReceiveValue(null);
            filePathCallback = null;
        }
        if (mailboxManager != null) {
            mailboxManager.shutdown();
        }
        if (tutorialManager != null) {
            tutorialManager.dismissTour(false);
        }
        if (quickItemsManager != null) {
            quickItemsManager.cleanup();
        }
        super.onDestroy();
    }

    private String extractUrlFromIntent(Intent intent) {
        if (intent != null && Intent.ACTION_VIEW.equals(intent.getAction())) {
            Uri data = intent.getData();
            if (data != null) return data.toString();
        }
        return null;
    }

    private GradientDrawable makeBorderedCell(String bgHex, String strokeHex) {
        GradientDrawable gd = new GradientDrawable();
        gd.setColor(Color.parseColor(bgHex));
        gd.setStroke(dp(1), Color.parseColor(strokeHex));
        return gd;
    }

    private Button makeSmallBarButton(String text) {
        Button b = new Button(this);
        b.setText(text);
        b.setTextColor(Color.WHITE);
        b.setBackgroundColor(Color.TRANSPARENT);
        b.setLayoutParams(new LinearLayout.LayoutParams(dp(40), dp(36)));
        return b;
    }

    private String readAssetFile(String path) {
        StringBuilder sb = new StringBuilder();
        try (InputStream is = getAssets().open(path);
             BufferedReader reader = new BufferedReader(new InputStreamReader(is, StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                sb.append(line).append("\n");
            }
        } catch (Exception ignored) {}
        return sb.toString();
    }

    private TextView makeQuickBookmarkButton(final int slot) {
        TextView btn = new TextView(this);
        btn.setTextSize(17f);
        btn.setGravity(Gravity.CENTER);
        btn.setLayoutParams(new LinearLayout.LayoutParams(dp(36), dp(38)));
        btn.setOnClickListener(v -> {
            SharedPreferences prefs = getSharedPreferences("AshportPDA_AppPrefs", Context.MODE_PRIVATE);
            String savedUrl = prefs.getString("qb_" + slot + "_url", "");
            if (savedUrl.isEmpty()) {
                Toast.makeText(this, "Long-press to save current page to Bookmark " + slot, Toast.LENGTH_SHORT).show();
            } else {
                openUrlSafely(getActiveTab(), savedUrl, false);
            }
        });
        btn.setOnLongClickListener(v -> {
            showQuickBookmarkDialog(slot);
            return true;
        });
        return btn;
    }

    private void refreshQuickBookmarksUI() {
        SharedPreferences prefs = getSharedPreferences("AshportPDA_AppPrefs", Context.MODE_PRIVATE);
        TextView[] btns = {quickBookmark1, quickBookmark2};
        for (int i = 0; i < btns.length; i++) {
            if (btns[i] == null) continue;
            int slot = i + 1;
            String url = prefs.getString("qb_" + slot + "_url", "");
            String icon = prefs.getString("qb_" + slot + "_icon", "");
            if (url.isEmpty()) {
                btns[i].setText("☆");
                btns[i].setTextColor(Color.parseColor("#607d8b"));
            } else {
                btns[i].setText(icon.isEmpty() ? "★" : icon);
                btns[i].setTextColor(Color.parseColor("#f2851d"));
            }
        }
    }

    private void showQuickBookmarkDialog(final int slot) {
        BrowserTab active = getActiveTab();
        final String currentUrl = getCurrentActiveUrl();
        final String currentTitle = active != null ? active.title : "Ashport";

        SharedPreferences prefs = getSharedPreferences("AshportPDA_AppPrefs", Context.MODE_PRIVATE);
        String existingIcon = prefs.getString("qb_" + slot + "_icon", "");
        String existingUrl = prefs.getString("qb_" + slot + "_url", "");

        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(18);
        layout.setPadding(pad, pad, pad, pad);

        TextView info = new TextView(this);
        info.setText("Save current page to Slot " + slot + ":\n" + currentTitle + "\n" + currentUrl);
        info.setTextColor(Color.parseColor("#b0bec5"));
        info.setTextSize(12f);
        info.setPadding(0, 0, 0, dp(10));
        layout.addView(info);

        EditText iconInput = new EditText(this);
        iconInput.setHint("Icon or emoji (e.g. ✈️, 🏋️, 🏦)");
        iconInput.setText(existingIcon.isEmpty() ? "★" : existingIcon);
        iconInput.setTextColor(Color.WHITE);
        iconInput.setHintTextColor(Color.GRAY);
        iconInput.setSingleLine(true);
        layout.addView(iconInput);

        AlertDialog.Builder builder = new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle("Quick Bookmark " + slot)
                .setView(layout)
                .setPositiveButton("Save Page", (d, w) -> {
                    String icon = iconInput.getText().toString().trim();
                    if (icon.isEmpty()) icon = "★";
                    prefs.edit()
                            .putString("qb_" + slot + "_url", currentUrl)
                            .putString("qb_" + slot + "_icon", icon)
                            .apply();
                    refreshQuickBookmarksUI();
                    Toast.makeText(this, "Saved to Bookmark " + slot, Toast.LENGTH_SHORT).show();
                })
                .setNegativeButton("Cancel", null);

        if (!existingUrl.isEmpty()) {
            builder.setNeutralButton("Clear Slot", (d, w) -> {
                prefs.edit()
                        .remove("qb_" + slot + "_url")
                        .remove("qb_" + slot + "_icon")
                        .apply();
                refreshQuickBookmarksUI();
                Toast.makeText(this, "Bookmark " + slot + " cleared", Toast.LENGTH_SHORT).show();
            });
        }
        builder.show();
    }

    private int dp(int val) {
        return Math.round(val * getResources().getDisplayMetrics().density);
    }
}
