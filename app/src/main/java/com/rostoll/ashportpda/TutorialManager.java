package com.rostoll.ashportpda;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffXfermode;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.List;

public class TutorialManager {
    // Bump TOUR_VERSION in future releases when new major features are added
    private static final int TOUR_VERSION = 3;
    private static final String PREFS_NAME = "AshportPDA_AppPrefs";
    private static final String KEY_SEEN_VERSION = "tutorial_seen_version";

    public interface ScreenNavigator {
        void showBrowserScreen();
        void showHubScreen();
        void scrollHubToView(View target);
        default void onStepRendered(TourStep step) {}
        default void onTourDismissed() {}
    }

    public static class TourStep {
        final boolean onHub;
        final View targetView;
        final String title;
        final String body;
        final int sinceVersion;

        public TourStep(boolean onHub, View targetView, String title, String body) {
            this(onHub, targetView, title, body, 1);
        }

        public TourStep(boolean onHub, View targetView, String title, String body, int sinceVersion) {
            this.onHub = onHub;
            this.targetView = targetView;
            this.title = title;
            this.body = body;
            this.sinceVersion = Math.max(1, sinceVersion);
        }
    }

    private final Activity activity;
    private final FrameLayout rootContainer;
    private final ScreenNavigator navigator;
    private final List<TourStep> steps = new ArrayList<>();
    private final List<TourStep> activeSteps = new ArrayList<>();

    private FrameLayout overlayRoot;
    private SpotlightView spotlightView;
    private LinearLayout tooltipCard;
    private TextView stepBadgeTv;
    private TextView titleTv;
    private TextView bodyTv;
    private Button backBtn;
    private Button nextBtn;
    private int currentIndex = 0;
    private boolean showing = false;
    private boolean isUpdateTour = false;

    public TutorialManager(Activity activity, FrameLayout rootContainer, ScreenNavigator navigator) {
        this.activity = activity;
        this.rootContainer = rootContainer;
        this.navigator = navigator;
    }

    public void setSteps(List<TourStep> newSteps) {
        steps.clear();
        if (newSteps != null) {
            steps.addAll(newSteps);
        }
    }

    public boolean isShowing() {
        return showing;
    }

    public void startIfFirstTime() {
        SharedPreferences prefs = activity.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        int seen = prefs.getInt(KEY_SEEN_VERSION, 0);
        if (seen >= TOUR_VERSION || steps.isEmpty()) return;

        if (seen == 0) {
            startSteps(steps, false);
            return;
        }

        List<TourStep> delta = new ArrayList<>();
        for (TourStep s : steps) {
            if (s.sinceVersion > seen) {
                delta.add(s);
            }
        }
        if (delta.isEmpty()) {
            markTourSeen();
            return;
        }
        startSteps(delta, true);
    }

    private void markTourSeen() {
        activity.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putInt(KEY_SEEN_VERSION, TOUR_VERSION)
                .apply();
    }

    public void showGuideMenu() {
        String[] options = {
                "🎯  Start Interactive Spotlight Tour",
                "📋  Open Quick Cheat Sheet"
        };
        new AlertDialog.Builder(activity, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle("❓ Ashport Pass Guide")
                .setItems(options, (d, which) -> {
                    if (which == 0) {
                        startTour();
                    } else {
                        showCheatSheetDialog();
                    }
                })
                .setNegativeButton("Close", null)
                .show();
    }

    public void startTour() {
        startSteps(steps, false);
    }

    private void startSteps(List<TourStep> toPlay, boolean updateOnly) {
        if (toPlay == null || toPlay.isEmpty() || activity.isFinishing() || activity.isDestroyed()) return;
        dismissTour(false);
        activeSteps.clear();
        activeSteps.addAll(toPlay);
        isUpdateTour = updateOnly;
        buildOverlay();
        showing = true;
        currentIndex = 0;
        renderStep(0);
    }

    public void dismissTour(boolean markSeen) {
        if (markSeen) markTourSeen();
        showing = false;
        isUpdateTour = false;
        activeSteps.clear();
        if (navigator != null) navigator.onTourDismissed();
        if (overlayRoot != null) {
            rootContainer.removeView(overlayRoot);
            overlayRoot = null;
            spotlightView = null;
            tooltipCard = null;
        }
    }

    private void buildOverlay() {
        overlayRoot = new FrameLayout(activity);
        overlayRoot.setClickable(true);
        overlayRoot.setFocusable(true);

        spotlightView = new SpotlightView(activity);
        overlayRoot.addView(spotlightView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        tooltipCard = new LinearLayout(activity);
        tooltipCard.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(16);
        tooltipCard.setPadding(pad, dp(14), pad, dp(14));

        GradientDrawable cardBg = new GradientDrawable();
        cardBg.setColor(Color.parseColor("#132738"));
        cardBg.setStroke(dp(2), Color.parseColor("#f2851d"));
        cardBg.setCornerRadius(dp(12));
        tooltipCard.setBackground(cardBg);
        tooltipCard.setElevation(dp(8));

        LinearLayout headerRow = new LinearLayout(activity);
        headerRow.setOrientation(LinearLayout.HORIZONTAL);
        headerRow.setGravity(Gravity.CENTER_VERTICAL);

        stepBadgeTv = new TextView(activity);
        stepBadgeTv.setTextColor(Color.parseColor("#f2851d"));
        stepBadgeTv.setTextSize(11f);
        stepBadgeTv.setTypeface(Typeface.DEFAULT_BOLD);
        headerRow.addView(stepBadgeTv, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView skipTv = new TextView(activity);
        skipTv.setText("Skip ✕");
        skipTv.setTextColor(Color.parseColor("#90a4ae"));
        skipTv.setTextSize(12f);
        skipTv.setPadding(dp(8), dp(2), dp(2), dp(2));
        skipTv.setOnClickListener(v -> dismissTour(true));
        headerRow.addView(skipTv);
        tooltipCard.addView(headerRow);

        titleTv = new TextView(activity);
        titleTv.setTextColor(Color.WHITE);
        titleTv.setTextSize(16f);
        titleTv.setTypeface(Typeface.DEFAULT_BOLD);
        titleTv.setPadding(0, dp(4), 0, dp(6));
        tooltipCard.addView(titleTv);

        bodyTv = new TextView(activity);
        bodyTv.setTextColor(Color.parseColor("#cfd8dc"));
        bodyTv.setTextSize(13f);
        bodyTv.setLineSpacing(dp(2), 1.0f);
        bodyTv.setPadding(0, 0, 0, dp(14));
        tooltipCard.addView(bodyTv);

        LinearLayout navRow = new LinearLayout(activity);
        navRow.setOrientation(LinearLayout.HORIZONTAL);
        navRow.setGravity(Gravity.CENTER_VERTICAL);

        Button cheatBtn = makeSmallBtn("📋 Cheat Sheet", "#263c4f");
        cheatBtn.setOnClickListener(v -> {
            dismissTour(true);
            showCheatSheetDialog();
        });
        LinearLayout.LayoutParams cheatLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, dp(36));
        cheatLp.rightMargin = dp(8);
        navRow.addView(cheatBtn, cheatLp);

        View spacer = new View(activity);
        navRow.addView(spacer, new LinearLayout.LayoutParams(0, 1, 1f));

        backBtn = makeSmallBtn("◀ Back", "#3a556a");
        LinearLayout.LayoutParams backLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, dp(36));
        backLp.rightMargin = dp(8);
        backBtn.setOnClickListener(v -> {
            if (currentIndex > 0) {
                currentIndex--;
                renderStep(currentIndex);
            }
        });
        navRow.addView(backBtn, backLp);

        nextBtn = makeSmallBtn("Next ▶", "#f2851d");
        nextBtn.setOnClickListener(v -> {
            if (currentIndex < activeSteps.size() - 1) {
                currentIndex++;
                renderStep(currentIndex);
            } else {
                dismissTour(true);
            }
        });
        navRow.addView(nextBtn, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, dp(36)));

        tooltipCard.addView(navRow);

        FrameLayout.LayoutParams cardLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        int margin = dp(16);
        cardLp.leftMargin = margin;
        cardLp.rightMargin = margin;
        overlayRoot.addView(tooltipCard, cardLp);

        rootContainer.addView(overlayRoot, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
    }

    private void renderStep(final int index) {
        if (!showing || index < 0 || index >= activeSteps.size()) return;
        final TourStep step = activeSteps.get(index);

        if (step.onHub) {
            navigator.showHubScreen();
        } else {
            navigator.showBrowserScreen();
        }
        navigator.onStepRendered(step);

        String prefix = isUpdateTour ? "WHAT'S NEW • " : "STEP ";
        stepBadgeTv.setText(prefix + (index + 1) + " OF " + activeSteps.size());
        titleTv.setText(step.title);
        bodyTv.setText(step.body);
        backBtn.setVisibility(index == 0 ? View.GONE : View.VISIBLE);
        nextBtn.setText(index == activeSteps.size() - 1 ? "Done ✓" : "Next ▶");

        if (step.onHub && step.targetView != null) {
            navigator.scrollHubToView(step.targetView);
        }

        overlayRoot.postDelayed(() -> {
            if (!showing || overlayRoot == null || spotlightView == null || tooltipCard == null) return;
            positionSpotlightAndCard(step.targetView);
        }, step.onHub ? 220L : 60L);
    }

    private void positionSpotlightAndCard(View target) {
        int[] rootLoc = new int[2];
        rootContainer.getLocationOnScreen(rootLoc);
        int rootH = rootContainer.getHeight();

        RectF hole = null;
        if (target != null && target.getVisibility() == View.VISIBLE && target.getWidth() > 0 && target.getHeight() > 0) {
            int[] tLoc = new int[2];
            target.getLocationOnScreen(tLoc);
            float pad = dp(6);
            float left = Math.max(dp(4), (tLoc[0] - rootLoc[0]) - pad);
            float top = Math.max(dp(4), (tLoc[1] - rootLoc[1]) - pad);
            float right = Math.min(rootContainer.getWidth() - dp(4), (tLoc[0] - rootLoc[0]) + target.getWidth() + pad);
            float bottom = Math.min(rootH - dp(4), (tLoc[1] - rootLoc[1]) + target.getHeight() + pad);
            if (right > left && bottom > top) {
                hole = new RectF(left, top, right, bottom);
            }
        }

        spotlightView.setHighlightRect(hole);

        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) tooltipCard.getLayoutParams();
        int margin = dp(16);
        lp.leftMargin = margin;
        lp.rightMargin = margin;

        if (hole == null) {
            lp.gravity = Gravity.CENTER;
            lp.topMargin = 0;
            lp.bottomMargin = 0;
        } else {
            float spaceBelow = rootH - hole.bottom;
            float spaceAbove = hole.top;
            if (spaceBelow >= dp(210) || spaceBelow >= spaceAbove) {
                lp.gravity = Gravity.TOP;
                lp.topMargin = Math.min(rootH - dp(210), Math.round(hole.bottom + dp(12)));
                lp.bottomMargin = 0;
            } else {
                lp.gravity = Gravity.BOTTOM;
                lp.topMargin = 0;
                lp.bottomMargin = Math.min(rootH - dp(210), Math.round((rootH - hole.top) + dp(12)));
            }
        }
        tooltipCard.setLayoutParams(lp);
    }

    public void showCheatSheetDialog() {
        ScrollView scroll = new ScrollView(activity);
        LinearLayout content = new LinearLayout(activity);
        content.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(16);
        content.setPadding(pad, dp(12), pad, pad);
        content.setBackgroundColor(Color.parseColor("#162634"));
        scroll.addView(content);

        addCheatSection(content, "🌐 BROWSER, QUICK ITEMS & GESTURES", new String[]{
                "• ✕ (Top-left): Switch between the Browser and Utilities Hub.",
                "• Dashed Title Bar: Opens Options (Go to URL, Copy URL, Find in Page, Zoom —/↻/＋, User Scripts, Message Center).",
                "• ☆ / ★ Quick Bookmarks: Tap to jump; long-press either slot to save the current page with a custom emoji.",
                "• ⚡ Quick Items Bar (Inventory): Appears automatically on /inventory. Tap + to pin medical, boosters, or drugs across all tabs; long-press any chip to set multi-use (1 / 5 / 10 / MAX) or reorder; toggle Instant Drugs in + Setup.",
                "• Bottom Tab Strip: Tap to switch tabs; long-press any tab to close it.",
                "• ••• & ⊕: Duplicate/close tabs or open a fresh Ashport tab."
        });

        addCheatSection(content, "⏱ LIVE TIMERS & BACKGROUND ALARMS", new String[]{
                "• 🔑 API Key: Encrypted locally with Android Keystore (AES-256-GCM). Needs the 'profile' scope.",
                "• 🔔 Alerts: Toggle ⏱ Live (ongoing progress/ETA notification) and 🔔 Alert (completion ping) per timer.",
                "• 🎯 Faction Heist: Tracks Not Enrolled, Recruiting, and Planning countdowns (+ optional 12h Not Enrolled reminder).",
                "• Background Engine: Syncs every 5 min and survives device reboots."
        });

        addCheatSection(content, "📜 USERSCRIPTS & SHORTCUTS", new String[]{
                "• User Scripts Manager: Paste, edit, or install .user.js scripts via URL with confirmation-gated update checks.",
                "• Saved Shortcuts: Tap a shortcut to open in the current tab, or long-press to open in a new tab."
        });

        addCheatSection(content, "📬 MESSAGE CENTER", new String[]{
                "• 1-Tap Verification: Verify your Ashport ID once using your saved 'profile' API key (checked in memory via /v1/me and immediately discarded — never stored or logged).",
                "• Tickets & Threaded Chat: Open suggestions, bug reports, or data captures with pasted JSON or .json/.txt/.log files (up to 1.5 MB), chat on threads, reopen closed tickets by replying, and get background reply alerts."
        });

        addCheatSection(content, "🔗 LINKS & APP UPDATES", new String[]{
                "• Catch Ashport Links: Enable 'Open by default' for ashport.net in Android settings so Discord links open directly in Ashport Pass.",
                "• App Updates: Checks GitHub Releases for newer signed APKs."
        });

        new AlertDialog.Builder(activity, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle("📋 Ashport Pass Cheat Sheet")
                .setView(scroll)
                .setPositiveButton("🎯 Replay Tour", (d, w) -> startTour())
                .setNegativeButton("Close", null)
                .show();
    }

    private void addCheatSection(LinearLayout parent, String heading, String[] bullets) {
        TextView h = new TextView(activity);
        h.setText(heading);
        h.setTextColor(Color.parseColor("#f2851d"));
        h.setTextSize(12f);
        h.setTypeface(Typeface.DEFAULT_BOLD);
        h.setPadding(0, dp(8), 0, dp(4));
        parent.addView(h);

        for (String line : bullets) {
            TextView tv = new TextView(activity);
            tv.setText(line);
            tv.setTextColor(Color.parseColor("#cfd8dc"));
            tv.setTextSize(12.5f);
            tv.setPadding(0, dp(2), 0, dp(3));
            parent.addView(tv);
        }
    }

    private Button makeSmallBtn(String text, String colorHex) {
        Button b = new Button(activity);
        b.setText(text);
        b.setTextColor(Color.WHITE);
        b.setAllCaps(false);
        b.setTextSize(12f);
        b.setPadding(dp(12), 0, dp(12), 0);
        b.setMinWidth(0);
        b.setMinimumWidth(0);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(Color.parseColor(colorHex));
        bg.setCornerRadius(dp(6));
        b.setBackground(bg);
        return b;
    }

    private int dp(int val) {
        return Math.round(val * activity.getResources().getDisplayMetrics().density);
    }

    private static class SpotlightView extends View {
        private final Paint scrimPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint clearPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint borderPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private RectF highlightRect = null;
        private final float cornerRadius;

        SpotlightView(Context context) {
            super(context);
            setLayerType(LAYER_TYPE_SOFTWARE, null);
            float density = context.getResources().getDisplayMetrics().density;
            cornerRadius = 10f * density;

            scrimPaint.setColor(Color.parseColor("#CC071018"));
            scrimPaint.setStyle(Paint.Style.FILL);

            clearPaint.setXfermode(new PorterDuffXfermode(PorterDuff.Mode.CLEAR));

            borderPaint.setColor(Color.parseColor("#f2851d"));
            borderPaint.setStyle(Paint.Style.STROKE);
            borderPaint.setStrokeWidth(2.5f * density);
        }

        void setHighlightRect(RectF rect) {
            this.highlightRect = rect;
            invalidate();
        }

        @Override
        protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            canvas.drawRect(0, 0, getWidth(), getHeight(), scrimPaint);
            if (highlightRect != null) {
                canvas.drawRoundRect(highlightRect, cornerRadius, cornerRadius, clearPaint);
                canvas.drawRoundRect(highlightRect, cornerRadius, cornerRadius, borderPaint);
            }
        }
    }
}
