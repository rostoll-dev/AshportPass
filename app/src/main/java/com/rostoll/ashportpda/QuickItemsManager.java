package com.rostoll.ashportpda;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

public class QuickItemsManager {
    private static final String PREFS_NAME = "AshportPDA_QuickItems";
    private static final String KEY_PINS = "pinned_items_json";
    private static final String KEY_CACHE = "inventory_cache_json";
    private static final String KEY_INSTANT_DRUGS = "instant_drugs";

    public interface UseItemExecutor {
        void executeUse(String itemId, int qty, boolean isDrug);
    }

    private static class InvItem {
        final String id;
        final String name;
        final String type; // medical, booster, drug
        int qty;

        InvItem(String id, String name, String type, int qty) {
            this.id = id;
            this.name = name;
            this.type = type;
            this.qty = qty;
        }
    }

    private static class PinnedItem {
        final String id;
        int tapQty; // 1, 5, 10, or 0 = Max (server-clamped)

        PinnedItem(String id, int tapQty) {
            this.id = id;
            this.tapQty = tapQty;
        }
    }

    private final Activity activity;
    private final SharedPreferences prefs;
    private final UseItemExecutor executor;
    private final Handler handler = new Handler(Looper.getMainLooper());

    private final Map<String, InvItem> inventoryMap = new HashMap<>();
    private final List<PinnedItem> pinnedItems = new ArrayList<>();
    private boolean instantDrugs = false;

    private FlowLayout barRoot;
    private TextView addBtn;

    private String lastUrl = "";
    private boolean tourPreview = false;
    private String pendingDrugId = null;
    private String busyItemId = null;
    private final Runnable clearPendingDrug = () -> {
        pendingDrugId = null;
        renderChips();
    };

    public QuickItemsManager(Activity activity, UseItemExecutor executor) {
        this.activity = activity;
        this.prefs = activity.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        this.executor = executor;
        loadState();
    }

    public void cleanup() {
        handler.removeCallbacks(clearPendingDrug);
    }

    private void loadState() {
        instantDrugs = prefs.getBoolean(KEY_INSTANT_DRUGS, false);

        inventoryMap.clear();
        try {
            JSONArray cache = new JSONArray(prefs.getString(KEY_CACHE, "[]"));
            for (int i = 0; i < cache.length(); i++) {
                JSONObject o = cache.optJSONObject(i);
                if (o == null) continue;
                String id = o.optString("id", "").trim();
                if (id.isEmpty()) continue;
                inventoryMap.put(id, new InvItem(
                        id,
                        o.optString("name", id),
                        o.optString("type", "booster"),
                        o.optInt("qty", 0)
                ));
            }
        } catch (Exception ignored) {}

        pinnedItems.clear();
        try {
            JSONArray pins = new JSONArray(prefs.getString(KEY_PINS, "[]"));
            for (int i = 0; i < pins.length(); i++) {
                JSONObject o = pins.optJSONObject(i);
                if (o == null) continue;
                String id = o.optString("id", "").trim();
                if (!id.isEmpty()) {
                    pinnedItems.add(new PinnedItem(id, o.optInt("qty", 1)));
                }
            }
        } catch (Exception ignored) {}
    }

    private void savePins() {
        JSONArray arr = new JSONArray();
        for (PinnedItem p : pinnedItems) {
            try {
                arr.put(new JSONObject().put("id", p.id).put("qty", p.tapQty));
            } catch (Exception ignored) {}
        }
        prefs.edit().putString(KEY_PINS, arr.toString()).apply();
    }

    public View buildBarView() {
        barRoot = new FlowLayout(activity, dp(6), dp(6));
        barRoot.setBackgroundColor(Color.parseColor("#14171a"));
        barRoot.setPadding(dp(8), dp(6), dp(8), dp(6));
        barRoot.setVisibility(View.GONE);

        addBtn = new TextView(activity);
        addBtn.setText("+");
        addBtn.setTextColor(Color.parseColor("#69f0ae"));
        addBtn.setTextSize(18f);
        addBtn.setTypeface(Typeface.DEFAULT_BOLD);
        addBtn.setGravity(Gravity.CENTER);
        GradientDrawable addBg = new GradientDrawable();
        addBg.setColor(Color.parseColor("#1b2b24"));
        addBg.setStroke(dp(1), Color.parseColor("#4caf50"));
        addBg.setCornerRadius(dp(16));
        addBtn.setBackground(addBg);
        addBtn.setLayoutParams(new ViewGroup.LayoutParams(dp(32), dp(32)));
        addBtn.setOnClickListener(v -> showManageDialog());

        renderChips();
        return barRoot;
    }

    public void setTourPreview(boolean preview) {
        this.tourPreview = preview;
        updateVisibilityForUrl(lastUrl);
    }

    public void updateVisibilityForUrl(String url) {
        this.lastUrl = url != null ? url : "";
        if (barRoot == null) return;
        boolean show = tourPreview || isInventoryUrl(this.lastUrl);
        barRoot.setVisibility(show ? View.VISIBLE : View.GONE);
        if (!show && pendingDrugId != null) {
            handler.removeCallbacks(clearPendingDrug);
            pendingDrugId = null;
            renderChips();
        }
    }

    private boolean isInventoryUrl(String url) {
        if (url == null || url.isEmpty()) return false;
        try {
            Uri uri = Uri.parse(url);
            String host = uri.getHost() != null ? uri.getHost().toLowerCase(Locale.US) : "";
            String path = uri.getPath() != null ? uri.getPath().toLowerCase(Locale.US) : "";
            return (host.equals("ashport.net") || host.endsWith(".ashport.net"))
                    && (path.equals("/inventory") || path.startsWith("/inventory/"));
        } catch (Exception e) {
            return false;
        }
    }

    public void onInventoryDataReceived(String itemsJson) {
        if (itemsJson == null || itemsJson.isEmpty()) return;
        try {
            JSONArray arr = new JSONArray(itemsJson);
            inventoryMap.clear();
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o == null) continue;
                String id = o.optString("id", "").trim();
                if (id.isEmpty()) continue;
                inventoryMap.put(id, new InvItem(
                        id,
                        o.optString("name", id),
                        o.optString("type", "booster"),
                        o.optInt("qty", 0)
                ));
            }
            prefs.edit().putString(KEY_CACHE, itemsJson).apply();
            renderChips();
        } catch (Exception ignored) {}
    }

    public void onQuickItemResult(String itemId, boolean ok, String message) {
        busyItemId = null;
        renderChips();
        if (message != null && !message.trim().isEmpty()) {
            Toast.makeText(activity, (ok ? "✅ " : "⚠️ ") + message, Toast.LENGTH_LONG).show();
        }
    }

    private void onChipTapped(PinnedItem pin) {
        if (busyItemId != null) return;
        InvItem item = inventoryMap.get(pin.id);
        int owned = item != null ? item.qty : 0;
        String name = item != null ? item.name : pin.id;
        boolean isDrug = item != null && "drug".equalsIgnoreCase(item.type);

        if (owned <= 0) {
            Toast.makeText(activity, "Out of " + name, Toast.LENGTH_SHORT).show();
            return;
        }

        if (isDrug && !instantDrugs) {
            if (!pin.id.equals(pendingDrugId)) {
                pendingDrugId = pin.id;
                handler.removeCallbacks(clearPendingDrug);
                handler.postDelayed(clearPendingDrug, 4000L);
                renderChips();
                return;
            }
            handler.removeCallbacks(clearPendingDrug);
            pendingDrugId = null;
        }

        int sendQty = isDrug ? 1 : (pin.tapQty <= 0 ? owned : Math.min(pin.tapQty, owned));
        busyItemId = pin.id;
        renderChips();
        executor.executeUse(pin.id, sendQty, isDrug);
    }

    private void renderChips() {
        if (barRoot == null) return;
        barRoot.removeAllViews();
        if (addBtn != null) {
            barRoot.addView(addBtn);
        }

        if (pinnedItems.isEmpty()) {
            TextView hint = new TextView(activity);
            hint.setText("Tap + to pin Quick Items (medical, boosters, drugs)");
            hint.setTextColor(Color.parseColor("#78909c"));
            hint.setTextSize(12f);
            hint.setPadding(dp(2), dp(6), dp(4), dp(6));
            barRoot.addView(hint);
            return;
        }

        for (int i = 0; i < pinnedItems.size(); i++) {
            final int index = i;
            final PinnedItem pin = pinnedItems.get(i);
            InvItem item = inventoryMap.get(pin.id);
            int qty = item != null ? item.qty : 0;
            String name = item != null ? item.name : pin.id.replace("_", " ");
            boolean isDrug = item != null && "drug".equalsIgnoreCase(item.type);
            boolean isConfirm = pin.id.equals(pendingDrugId);
            boolean isBusy = pin.id.equals(busyItemId);

            LinearLayout chip = new LinearLayout(activity);
            chip.setOrientation(LinearLayout.HORIZONTAL);
            chip.setGravity(Gravity.CENTER_VERTICAL);
            chip.setPadding(dp(4), dp(4), dp(10), dp(4));

            GradientDrawable chipBg = new GradientDrawable();
            if (isConfirm) {
                chipBg.setColor(Color.parseColor("#7c2d12"));
                chipBg.setStroke(dp(1), Color.parseColor("#f2851d"));
            } else {
                chipBg.setColor(Color.parseColor("#24292f"));
                chipBg.setStroke(dp(1), Color.parseColor(qty > 0 ? "#3c4652" : "#5a3232"));
            }
            chipBg.setCornerRadius(dp(16));
            chip.setBackground(chipBg);
            chip.setAlpha(isBusy ? 0.55f : (qty > 0 ? 1.0f : 0.65f));
            chip.setLayoutParams(new ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

            TextView qtyBadge = new TextView(activity);
            qtyBadge.setText(String.valueOf(qty));
            qtyBadge.setTextSize(11f);
            qtyBadge.setTypeface(Typeface.DEFAULT_BOLD);
            qtyBadge.setGravity(Gravity.CENTER);
            qtyBadge.setMinWidth(dp(24));
            qtyBadge.setPadding(dp(5), dp(2), dp(5), dp(2));
            qtyBadge.setTextColor(qty > 0 ? Color.parseColor("#69f0ae") : Color.parseColor("#ff8a80"));
            GradientDrawable badgeBg = new GradientDrawable();
            badgeBg.setColor(Color.parseColor("#11151a"));
            badgeBg.setCornerRadius(dp(12));
            qtyBadge.setBackground(badgeBg);
            LinearLayout.LayoutParams qLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, dp(22));
            qLp.rightMargin = dp(6);
            chip.addView(qtyBadge, qLp);

            TextView nameTv = new TextView(activity);
            nameTv.setText(isConfirm ? "TAKE " + name + "?" : name);
            nameTv.setTextColor(isConfirm ? Color.parseColor("#ffd54f") : Color.WHITE);
            nameTv.setTextSize(12f);
            nameTv.setTypeface(isConfirm ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT);
            chip.addView(nameTv);

            if (!isDrug && !isConfirm && pin.tapQty != 1) {
                TextView multTv = new TextView(activity);
                multTv.setText(pin.tapQty == 0 ? "MAX" : "×" + pin.tapQty);
                multTv.setTextColor(Color.parseColor("#ffb74d"));
                multTv.setTextSize(10f);
                multTv.setTypeface(Typeface.DEFAULT_BOLD);
                multTv.setPadding(dp(5), 0, 0, 0);
                chip.addView(multTv);
            }

            chip.setOnClickListener(v -> onChipTapped(pin));
            chip.setOnLongClickListener(v -> {
                showChipConfigDialog(index, pin, item);
                return true;
            });

            barRoot.addView(chip);
        }
    }

    private void showChipConfigDialog(int index, PinnedItem pin, InvItem item) {
        String name = item != null ? item.name : pin.id;
        boolean isDrug = item != null && "drug".equalsIgnoreCase(item.type);

        List<String> options = new ArrayList<>();
        if (!isDrug) {
            options.add("Use 1 per tap" + (pin.tapQty == 1 ? "  ✓" : ""));
            options.add("Use 5 per tap" + (pin.tapQty == 5 ? "  ✓" : ""));
            options.add("Use 10 per tap" + (pin.tapQty == 10 ? "  ✓" : ""));
            options.add("Use MAX (cooldown-clamped)" + (pin.tapQty == 0 ? "  ✓" : ""));
        }
        if (index > 0) options.add("⬅ Move Left");
        if (index < pinnedItems.size() - 1) options.add("➡ Move Right");
        options.add("🗑 Unpin from Quick Bar");

        new AlertDialog.Builder(activity, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle("⚡ " + name)
                .setItems(options.toArray(new String[0]), (d, which) -> {
                    String sel = options.get(which);
                    if (sel.startsWith("Use 1 ")) pin.tapQty = 1;
                    else if (sel.startsWith("Use 5 ")) pin.tapQty = 5;
                    else if (sel.startsWith("Use 10 ")) pin.tapQty = 10;
                    else if (sel.startsWith("Use MAX")) pin.tapQty = 0;
                    else if (sel.startsWith("⬅")) Collections.swap(pinnedItems, index, index - 1);
                    else if (sel.startsWith("➡")) Collections.swap(pinnedItems, index, index + 1);
                    else if (sel.startsWith("🗑")) pinnedItems.remove(index);
                    savePins();
                    renderChips();
                })
                .setNegativeButton("Close", null)
                .show();
    }

    public void showManageDialog() {
        ScrollView scroll = new ScrollView(activity);
        LinearLayout layout = new LinearLayout(activity);
        layout.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(16);
        layout.setPadding(pad, dp(12), pad, pad);
        layout.setBackgroundColor(Color.parseColor("#162634"));
        scroll.addView(layout);

        Switch instantSw = new Switch(activity);
        instantSw.setText("⚡ Drugs: Instant Use (skip 2-tap confirmation)");
        instantSw.setTextColor(Color.parseColor("#ffd54f"));
        instantSw.setTextSize(13f);
        instantSw.setChecked(instantDrugs);
        instantSw.setPadding(0, dp(4), 0, dp(12));
        instantSw.setOnCheckedChangeListener((b, checked) -> {
            instantDrugs = checked;
            pendingDrugId = null;
            prefs.edit().putBoolean(KEY_INSTANT_DRUGS, checked).apply();
            renderChips();
        });
        layout.addView(instantSw);

        TextView tip = new TextView(activity);
        tip.setText("Tap items below to pin/unpin. Long-press any pinned chip in the bar to set multi-use (1 / 5 / 10 / MAX) or reorder.");
        tip.setTextColor(Color.parseColor("#90a4ae"));
        tip.setTextSize(11.5f);
        tip.setPadding(0, 0, 0, dp(10));
        layout.addView(tip);

        if (inventoryMap.isEmpty()) {
            TextView empty = new TextView(activity);
            empty.setText("Inventory not synced yet. Reload the Inventory page once and reopen this menu.");
            empty.setTextColor(Color.parseColor("#ffb74d"));
            empty.setTextSize(13f);
            layout.addView(empty);
        } else {
            String[] types = {"medical", "booster", "drug"};
            String[] headers = {"🩹 MEDICAL", "🚀 BOOSTERS", "💊 DRUGS"};
            for (int t = 0; t < types.length; t++) {
                List<InvItem> group = new ArrayList<>();
                for (InvItem it : inventoryMap.values()) {
                    if (types[t].equalsIgnoreCase(it.type)) group.add(it);
                }
                if (group.isEmpty()) continue;
                Collections.sort(group, (a, b) -> a.name.compareToIgnoreCase(b.name));

                TextView h = new TextView(activity);
                h.setText(headers[t]);
                h.setTextColor(Color.parseColor("#f2851d"));
                h.setTextSize(11.5f);
                h.setTypeface(Typeface.DEFAULT_BOLD);
                h.setPadding(0, dp(8), 0, dp(6));
                layout.addView(h);

                for (InvItem it : group) {
                    Button rowBtn = new Button(activity);
                    rowBtn.setAllCaps(false);
                    rowBtn.setTextSize(13f);
                    rowBtn.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
                    rowBtn.setPadding(dp(12), dp(6), dp(12), dp(6));
                    updatePickerButtonStyle(rowBtn, it);

                    LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT, dp(40));
                    lp.bottomMargin = dp(6);
                    rowBtn.setLayoutParams(lp);

                    rowBtn.setOnClickListener(v -> {
                        togglePin(it.id);
                        updatePickerButtonStyle(rowBtn, it);
                        renderChips();
                    });
                    layout.addView(rowBtn);
                }
            }
        }

        new AlertDialog.Builder(activity, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle("⚡ Quick Items Setup")
                .setView(scroll)
                .setPositiveButton("Done", null)
                .show();
    }

    private boolean isPinned(String id) {
        for (PinnedItem p : pinnedItems) {
            if (p.id.equals(id)) return true;
        }
        return false;
    }

    private void togglePin(String id) {
        for (int i = 0; i < pinnedItems.size(); i++) {
            if (pinnedItems.get(i).id.equals(id)) {
                pinnedItems.remove(i);
                savePins();
                return;
            }
        }
        pinnedItems.add(new PinnedItem(id, 1));
        savePins();
    }

    private void updatePickerButtonStyle(Button btn, InvItem it) {
        boolean pinned = isPinned(it.id);
        btn.setText((pinned ? "✓  " : "+  ") + it.name + "  (x" + it.qty + ")");
        btn.setTextColor(Color.WHITE);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(Color.parseColor(pinned ? "#1d4ed8" : "#223344"));
        bg.setStroke(dp(1), Color.parseColor(pinned ? "#60a5fa" : "#354b60"));
        bg.setCornerRadius(dp(6));
        btn.setBackground(bg);
    }

    private int dp(int val) {
        return Math.round(val * activity.getResources().getDisplayMetrics().density);
    }

    private static class FlowLayout extends ViewGroup {
        private final int hGap;
        private final int vGap;

        FlowLayout(Context context, int hGap, int vGap) {
            super(context);
            this.hGap = hGap;
            this.vGap = vGap;
        }

        @Override
        protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
            int widthMode = MeasureSpec.getMode(widthMeasureSpec);
            int maxWidth = widthMode == MeasureSpec.UNSPECIFIED
                    ? Integer.MAX_VALUE
                    : MeasureSpec.getSize(widthMeasureSpec) - getPaddingLeft() - getPaddingRight();

            int lineW = 0;
            int lineH = 0;
            int totalH = 0;
            int maxLineW = 0;

            int count = getChildCount();
            for (int i = 0; i < count; i++) {
                View child = getChildAt(i);
                if (child.getVisibility() == GONE) continue;

                LayoutParams lp = child.getLayoutParams();
                int cwSpec = (lp != null && lp.width >= 0)
                        ? MeasureSpec.makeMeasureSpec(lp.width, MeasureSpec.EXACTLY)
                        : MeasureSpec.makeMeasureSpec(maxWidth, MeasureSpec.AT_MOST);
                int chSpec = (lp != null && lp.height >= 0)
                        ? MeasureSpec.makeMeasureSpec(lp.height, MeasureSpec.EXACTLY)
                        : MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED);
                child.measure(cwSpec, chSpec);

                int cw = child.getMeasuredWidth();
                int ch = child.getMeasuredHeight();

                if (lineW > 0 && lineW + hGap + cw > maxWidth) {
                    maxLineW = Math.max(maxLineW, lineW);
                    totalH += lineH + vGap;
                    lineW = cw;
                    lineH = ch;
                } else {
                    lineW = (lineW == 0) ? cw : (lineW + hGap + cw);
                    lineH = Math.max(lineH, ch);
                }
            }
            maxLineW = Math.max(maxLineW, lineW);
            totalH += lineH;

            int desiredW = maxLineW + getPaddingLeft() + getPaddingRight();
            int desiredH = totalH + getPaddingTop() + getPaddingBottom();
            setMeasuredDimension(
                    resolveSize(desiredW, widthMeasureSpec),
                    resolveSize(desiredH, heightMeasureSpec)
            );
        }

        @Override
        protected void onLayout(boolean changed, int l, int t, int r, int b) {
            int maxWidth = (r - l) - getPaddingLeft() - getPaddingRight();
            int count = getChildCount();

            List<List<View>> rows = new ArrayList<>();
            List<Integer> rowHeights = new ArrayList<>();
            List<View> currentRow = new ArrayList<>();
            int lineW = 0;
            int lineH = 0;

            for (int i = 0; i < count; i++) {
                View child = getChildAt(i);
                if (child.getVisibility() == GONE) continue;
                int cw = child.getMeasuredWidth();
                int ch = child.getMeasuredHeight();

                if (lineW > 0 && lineW + hGap + cw > maxWidth) {
                    rows.add(currentRow);
                    rowHeights.add(lineH);
                    currentRow = new ArrayList<>();
                    currentRow.add(child);
                    lineW = cw;
                    lineH = ch;
                } else {
                    currentRow.add(child);
                    lineW = (lineW == 0) ? cw : (lineW + hGap + cw);
                    lineH = Math.max(lineH, ch);
                }
            }
            if (!currentRow.isEmpty()) {
                rows.add(currentRow);
                rowHeights.add(lineH);
            }

            int y = getPaddingTop();
            for (int rIdx = 0; rIdx < rows.size(); rIdx++) {
                List<View> row = rows.get(rIdx);
                int rh = rowHeights.get(rIdx);
                int x = getPaddingLeft();
                for (View child : row) {
                    int cw = child.getMeasuredWidth();
                    int ch = child.getMeasuredHeight();
                    int cy = y + (rh - ch) / 2;
                    child.layout(x, cy, x + cw, cy + ch);
                    x += cw + hGap;
                }
                y += rh + vGap;
            }
        }
    }
}
