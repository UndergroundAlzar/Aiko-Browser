package app.aikobrowser;

import android.app.Activity;
import android.app.Dialog;
import android.graphics.Typeface;
import android.text.Editable;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/**
 * Raycast/Arc-style universal fuzzy command palette for Aiko Browser v0.6.0.
 * Searches open tabs, bookmarks, history, browser actions, /commands, and !bangs in microseconds.
 */
public final class CommandPalette {
    public enum Kind {
        TAB("标签"),
        ACTION("工具"),
        SLASH("指令"),
        BOOKMARK("书签"),
        HISTORY("历史"),
        BANG("直达");

        public final String badge;
        Kind(String badge) { this.badge = badge; }
    }

    public static final class Item {
        public final Kind kind;
        public final String title;
        public final String subtitle;
        public final String payload;
        public final MenuConfig.ActionId actionId;
        public final BangCatalog.SlashCmd slashCmd;
        public final int tabIndex;
        final String lowerTitle;
        final String lowerSub;

        public Item(Kind kind, String title, String subtitle, String payload,
                    MenuConfig.ActionId actionId, BangCatalog.SlashCmd slashCmd, int tabIndex) {
            this.kind = kind;
            this.title = title == null ? "" : title;
            this.subtitle = subtitle == null ? "" : subtitle;
            this.payload = payload == null ? "" : payload;
            this.actionId = actionId;
            this.slashCmd = slashCmd;
            this.tabIndex = tabIndex;
            this.lowerTitle = this.title.toLowerCase(Locale.ROOT);
            this.lowerSub = this.subtitle.toLowerCase(Locale.ROOT);
        }
    }

    public interface Host {
        void onSelectItem(Item item);
    }

    private CommandPalette() {}

    /**
     * Pure-Java zero-regex subsequence fuzzy scorer (higher is better, &lt;0 means no match).
     * Rewards exact prefix, word-boundary hits, consecutive characters, and shorter targets.
     */
    public static int fuzzyScore(String queryLower, String targetLower) {
        if (queryLower == null || queryLower.isEmpty()) return 1;
        if (targetLower == null || targetLower.isEmpty()) return -1;
        int qLen = queryLower.length();
        int tLen = targetLower.length();
        if (qLen > tLen) return -1;

        int exactIdx = targetLower.indexOf(queryLower);
        if (exactIdx >= 0) {
            int score = 200 + qLen * 12;
            if (exactIdx == 0) score += 80;
            else if (isBoundary(targetLower.charAt(exactIdx - 1))) score += 40;
            return score - Math.min(60, tLen - qLen);
        }

        int score = 0;
        int qi = 0;
        int prevMatch = -2;
        int streak = 0;
        for (int ti = 0; ti < tLen && qi < qLen; ti++) {
            if (targetLower.charAt(ti) == queryLower.charAt(qi)) {
                score += 10;
                if (ti == 0) score += 28;
                else if (isBoundary(targetLower.charAt(ti - 1))) score += 20;
                if (ti == prevMatch + 1) {
                    streak++;
                    score += 12 + streak * 4;
                } else {
                    streak = 0;
                    if (prevMatch >= 0) score -= Math.min(8, ti - prevMatch - 1);
                }
                prevMatch = ti;
                qi++;
            }
        }
        if (qi < qLen) return -1;
        return Math.max(1, score - Math.min(40, (tLen - qLen) / 2));
    }

    private static boolean isBoundary(char c) {
        return c == ' ' || c == '/' || c == '.' || c == '-' || c == '_' || c == ':' || c == '?' || c == '·';
    }

    /** Ranks candidates by multi-term fuzzy score across title and subtitle. */
    public static List<Item> rank(List<Item> candidates, String rawQuery, int limit) {
        if (candidates == null || candidates.isEmpty() || limit <= 0) return Collections.emptyList();
        String trimmed = rawQuery == null ? "" : rawQuery.trim().toLowerCase(Locale.ROOT);
        if (trimmed.isEmpty()) {
            int n = Math.min(limit, candidates.size());
            return new ArrayList<>(candidates.subList(0, n));
        }
        ArrayList<String> terms = new ArrayList<>(4);
        int len = trimmed.length(), p = 0;
        while (p < len) {
            while (p < len && Character.isWhitespace(trimmed.charAt(p))) p++;
            if (p >= len) break;
            int e = p;
            while (e < len && !Character.isWhitespace(trimmed.charAt(e))) e++;
            terms.add(trimmed.substring(p, e));
            p = e;
        }
        if (terms.isEmpty()) {
            int n = Math.min(limit, candidates.size());
            return new ArrayList<>(candidates.subList(0, n));
        }

        final class Scored {
            final Item item;
            final int score;
            final int order;
            Scored(Item item, int score, int order) { this.item = item; this.score = score; this.order = order; }
        }
        ArrayList<Scored> matched = new ArrayList<>(Math.min(candidates.size(), 64));
        for (int i = 0; i < candidates.size(); i++) {
            Item it = candidates.get(i);
            int total = 0;
            boolean ok = true;
            for (int t = 0; t < terms.size(); t++) {
                String term = terms.get(t);
                int sTitle = fuzzyScore(term, it.lowerTitle);
                int sSub = fuzzyScore(term, it.lowerSub);
                int best = Math.max(sTitle >= 0 ? sTitle * 2 : -1, sSub);
                if (best < 0) { ok = false; break; }
                total += best;
            }
            if (ok) {
                // Slight priority boost for open tabs and direct tools
                if (it.kind == Kind.TAB) total += 24;
                else if (it.kind == Kind.ACTION || it.kind == Kind.SLASH) total += 16;
                matched.add(new Scored(it, total, i));
            }
        }
        matched.sort((a, b) -> {
            int cmp = Integer.compare(b.score, a.score);
            return cmp != 0 ? cmp : Integer.compare(a.order, b.order);
        });
        int count = Math.min(limit, matched.size());
        ArrayList<Item> out = new ArrayList<>(count);
        for (int i = 0; i < count; i++) out.add(matched.get(i).item);
        return out;
    }

    /** Opens the native Aiko Command Palette sheet. */
    public static void showSheet(Activity activity, float density, List<Item> allItems, Host host) {
        if (activity == null || activity.isFinishing() || activity.isDestroyed()) return;
        Dialog dialog = new Dialog(activity);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);

        LinearLayout root = new LinearLayout(activity);
        root.setOrientation(LinearLayout.VERTICAL);
        int pad = AikoTheme.dp(density, 16);
        root.setPadding(pad, AikoTheme.dp(density, 14), pad, pad);
        root.setBackground(AikoTheme.card(AikoTheme.SURFACE, AikoTheme.STROKE, density, AikoTheme.dp(density, 20)));

        TextView header = new TextView(activity);
        header.setText("⚡ Aiko 命令面板 · Hyperion 搜索");
        header.setTextColor(AikoTheme.TEXT);
        header.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        header.setTypeface(Typeface.DEFAULT_BOLD);
        root.addView(header);

        EditText input = new EditText(activity);
        input.setHint("模糊搜索标签、书签、历史、工具或 /指令…");
        input.setHintTextColor(AikoTheme.TEXT_DIM);
        input.setTextColor(AikoTheme.TEXT);
        input.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        input.setSingleLine(true);
        input.setBackground(AikoTheme.card(AikoTheme.CARD, AikoTheme.STROKE, density, AikoTheme.dp(density, 12)));
        int ip = AikoTheme.dp(density, 12);
        input.setPadding(ip, AikoTheme.dp(density, 10), ip, AikoTheme.dp(density, 10));
        LinearLayout.LayoutParams inpLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        inpLp.topMargin = AikoTheme.dp(density, 10);
        inpLp.bottomMargin = AikoTheme.dp(density, 10);
        root.addView(input, inpLp);

        ScrollView scroll = new ScrollView(activity);
        LinearLayout listBox = new LinearLayout(activity);
        listBox.setOrientation(LinearLayout.VERTICAL);
        scroll.addView(listBox, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        LinearLayout.LayoutParams scLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, AikoTheme.dp(density, 340));
        root.addView(scroll, scLp);

        Runnable[] render = new Runnable[1];
        render[0] = () -> {
            listBox.removeAllViews();
            List<Item> top = rank(allItems, input.getText().toString(), 24);
            if (top.isEmpty()) {
                TextView empty = new TextView(activity);
                empty.setText("未找到匹配项");
                empty.setTextColor(AikoTheme.TEXT_DIM);
                empty.setGravity(Gravity.CENTER);
                empty.setPadding(0, AikoTheme.dp(density, 28), 0, AikoTheme.dp(density, 28));
                listBox.addView(empty);
                return;
            }
            for (int i = 0; i < top.size(); i++) {
                final Item it = top.get(i);
                LinearLayout row = new LinearLayout(activity);
                row.setOrientation(LinearLayout.HORIZONTAL);
                row.setGravity(Gravity.CENTER_VERTICAL);
                row.setBackground(AikoTheme.rounded(AikoTheme.CARD, AikoTheme.dp(density, 11)));
                int rp = AikoTheme.dp(density, 10);
                row.setPadding(rp, AikoTheme.dp(density, 9), rp, AikoTheme.dp(density, 9));
                LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                rlp.bottomMargin = AikoTheme.dp(density, 6);

                TextView badge = new TextView(activity);
                badge.setText(it.kind.badge);
                badge.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f);
                badge.setTypeface(Typeface.DEFAULT_BOLD);
                int badgeBg = it.kind == Kind.TAB ? AikoTheme.ACCENT : (it.kind == Kind.ACTION ? AikoTheme.ACCENT_CYAN : AikoTheme.PILL);
                int badgeFg = (it.kind == Kind.TAB || it.kind == Kind.ACTION)
                        ? AikoTheme.Palette.onAccentInk(badgeBg) : AikoTheme.TEXT_MUTED;
                badge.setTextColor(badgeFg);
                badge.setBackground(AikoTheme.rounded(badgeBg, AikoTheme.dp(density, 7)));
                badge.setPadding(AikoTheme.dp(density, 7), AikoTheme.dp(density, 3),
                        AikoTheme.dp(density, 7), AikoTheme.dp(density, 3));
                row.addView(badge);

                LinearLayout texts = new LinearLayout(activity);
                texts.setOrientation(LinearLayout.VERTICAL);
                LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
                tlp.leftMargin = AikoTheme.dp(density, 10);

                TextView titleView = new TextView(activity);
                titleView.setText(it.title);
                titleView.setTextColor(AikoTheme.TEXT);
                titleView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f);
                titleView.setSingleLine(true);
                titleView.setEllipsize(TextUtils.TruncateAt.END);
                texts.addView(titleView);

                if (!it.subtitle.isEmpty()) {
                    TextView subView = new TextView(activity);
                    subView.setText(it.subtitle);
                    subView.setTextColor(AikoTheme.TEXT_DIM);
                    subView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
                    subView.setSingleLine(true);
                    subView.setEllipsize(TextUtils.TruncateAt.END);
                    texts.addView(subView);
                }
                row.addView(texts, tlp);
                row.setOnClickListener(v -> {
                    dialog.dismiss();
                    if (host != null) host.onSelectItem(it);
                });
                listBox.addView(row, rlp);
            }
        };

        input.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}
            @Override public void afterTextChanged(Editable s) { render[0].run(); }
        });
        render[0].run();

        dialog.setContentView(root);
        Window w = dialog.getWindow();
        if (w != null) {
            w.setBackgroundDrawableResource(android.R.color.transparent);
            w.setLayout((int) (activity.getResources().getDisplayMetrics().widthPixels * 0.94f),
                    ViewGroup.LayoutParams.WRAP_CONTENT);
            w.setGravity(Gravity.BOTTOM);
        }
        dialog.show();
    }
}
