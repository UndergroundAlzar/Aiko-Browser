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
 * Raycast/Arc-style universal fuzzy command palette for Aiko Browser v0.7.0 (Hyperion X).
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
        final long titleMask;
        final long subMask;
        final long eitherMask;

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
            this.titleMask = charMask(this.lowerTitle);
            this.subMask = charMask(this.lowerSub);
            this.eitherMask = this.titleMask | this.subMask;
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

        char q0 = queryLower.charAt(0);
        int firstPos = targetLower.indexOf(q0);
        if (firstPos < 0 || firstPos + qLen > tLen) return -1;
        if (qLen == 1) {
            int score = 212;
            if (firstPos == 0) score += 80;
            else if (isBoundary(targetLower.charAt(firstPos - 1))) score += 40;
            return score - Math.min(60, tLen - 1);
        }

        int exactIdx = targetLower.indexOf(queryLower, firstPos);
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
        for (int ti = firstPos; ti < tLen && qi < qLen; ti++) {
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

    /** Zero-false-negative 64-bit character presence fingerprint for subsequence pruning. */
    static long charMask(String lower) {
        if (lower == null) return 0L;
        long m = 0L;
        int len = lower.length();
        for (int i = 0; i < len; i++) {
            m |= charBit(lower.charAt(i));
        }
        return m;
    }

    private static long charBit(char c) {
        if (c >= 'a' && c <= 'z') return 1L << (c - 'a');
        if (c >= '0' && c <= '9') return 1L << (26 + (c - '0'));
        switch (c) {
            case ' ': return 1L << 36;
            case '/': return 1L << 37;
            case '.': return 1L << 38;
            case '-': return 1L << 39;
            case '_': return 1L << 40;
            case ':': return 1L << 41;
            case '?': return 1L << 42;
            case '!': return 1L << 43;
            default:
                int h = (c ^ (c >>> 5) ^ (c >>> 10)) & 15;
                return 1L << (44 + h);
        }
    }

    /** True iff entry A ranks strictly worse than entry B (higher score wins; tie breaks by smaller order). */
    private static boolean isWorse(int scoreA, int orderA, int scoreB, int orderB) {
        return scoreA < scoreB || (scoreA == scoreB && orderA > orderB);
    }

    /**
     * Compiled Hyperion X Inverted Bitset Index for interactive Command Palette search.
     * Stores 64 character-presence bitsets (8 KB for 1,000 items, L1-resident) plus a 64-slot
     * result cache so repeated keystrokes/backspaces complete in nanoseconds.
     */
    public static final class Index {
        private static final int CACHE_MASK = 63;

        private static final class ResultSlot {
            final String query;
            final int limit;
            final List<Item> result;
            ResultSlot(String query, int limit, List<Item> result) {
                this.query = query;
                this.limit = limit;
                this.result = result;
            }
        }

        private final Item[] items;
        private final int wordCount;
        private final long[][] charBitsets;
        private final ResultSlot[] cache;

        private Index(Item[] items) {
            this.items = items;
            this.wordCount = (items.length + 63) >>> 6;
            this.charBitsets = new long[64][wordCount];
            for (int i = 0; i < items.length; i++) {
                long mask = items[i].eitherMask;
                int word = i >>> 6;
                long bit = 1L << (i & 63);
                while (mask != 0L) {
                    int b = Long.numberOfTrailingZeros(mask);
                    mask &= mask - 1L;
                    charBitsets[b][word] |= bit;
                }
            }
            this.cache = new ResultSlot[CACHE_MASK + 1];
        }

        public int size() { return items.length; }

        public List<Item> search(String rawQuery, int limit) {
            if (items.length == 0 || limit <= 0) return Collections.emptyList();
            String key = rawQuery == null ? "" : rawQuery;
            int slot = ((key.hashCode() * 31) ^ limit) & CACHE_MASK;
            ResultSlot hit = cache[slot];
            if (hit != null && hit.limit == limit && (hit.query == key || hit.query.equals(key))) {
                return hit.result;
            }
            List<Item> res = searchUncached(key, limit);
            if (key.length() <= 128) cache[slot] = new ResultSlot(key, limit, res);
            return res;
        }

        public List<Item> searchUncached(String rawQuery, int limit) {
            if (items.length == 0 || limit <= 0) return Collections.emptyList();
            String trimmed = rawQuery == null ? "" : rawQuery.trim().toLowerCase(Locale.ROOT);
            if (trimmed.isEmpty()) {
                int n = Math.min(limit, items.length);
                ArrayList<Item> out = new ArrayList<>(n);
                for (int i = 0; i < n; i++) out.add(items[i]);
                return Collections.unmodifiableList(out);
            }
            int len = trimmed.length();
            boolean hasWs = false;
            for (int i = 0; i < len; i++) {
                if (Character.isWhitespace(trimmed.charAt(i))) { hasWs = true; break; }
            }

            int cap = Math.min(limit, items.length);
            Item[] heapItems = new Item[cap];
            int[] heapScores = new int[cap];
            int[] heapOrders = new int[cap];
            int heapSize = 0;

            if (!hasWs) {
                long qMask = charMask(trimmed);
                int[] reqBits = extractBits(qMask);
                for (int w = 0; w < wordCount; w++) {
                    long alive = ~0L;
                    for (int bi = 0; bi < reqBits.length; bi++) {
                        alive &= charBitsets[reqBits[bi]][w];
                        if (alive == 0L) break;
                    }
                    int base = w << 6;
                    while (alive != 0L) {
                        int idx = base + Long.numberOfTrailingZeros(alive);
                        alive &= alive - 1L;
                        Item it = items[idx];
                        int sTitle = ((it.titleMask & qMask) == qMask) ? fuzzyScore(trimmed, it.lowerTitle) : -1;
                        int sSub = ((it.subMask & qMask) == qMask) ? fuzzyScore(trimmed, it.lowerSub) : -1;
                        int best = Math.max(sTitle >= 0 ? sTitle * 2 : -1, sSub);
                        if (best < 0) continue;
                        if (it.kind == Kind.TAB) best += 24;
                        else if (it.kind == Kind.ACTION || it.kind == Kind.SLASH) best += 16;
                        heapSize = pushTopK(heapItems, heapScores, heapOrders, heapSize, cap, it, best, idx);
                    }
                }
            } else {
                ArrayList<String> terms = new ArrayList<>(4);
                int p = 0;
                while (p < len) {
                    while (p < len && Character.isWhitespace(trimmed.charAt(p))) p++;
                    if (p >= len) break;
                    int e = p;
                    while (e < len && !Character.isWhitespace(trimmed.charAt(e))) e++;
                    terms.add(trimmed.substring(p, e));
                    p = e;
                }
                int tCount = terms.size();
                if (tCount == 0) {
                    int n = Math.min(limit, items.length);
                    ArrayList<Item> out = new ArrayList<>(n);
                    for (int i = 0; i < n; i++) out.add(items[i]);
                    return Collections.unmodifiableList(out);
                }
                long[] termMasks = new long[tCount];
                long allMask = 0L;
                for (int t = 0; t < tCount; t++) {
                    long tm = charMask(terms.get(t));
                    termMasks[t] = tm;
                    allMask |= tm;
                }
                int[] reqBits = extractBits(allMask);
                for (int w = 0; w < wordCount; w++) {
                    long alive = ~0L;
                    for (int bi = 0; bi < reqBits.length; bi++) {
                        alive &= charBitsets[reqBits[bi]][w];
                        if (alive == 0L) break;
                    }
                    int base = w << 6;
                    while (alive != 0L) {
                        int idx = base + Long.numberOfTrailingZeros(alive);
                        alive &= alive - 1L;
                        Item it = items[idx];
                        int total = 0;
                        boolean ok = true;
                        for (int t = 0; t < tCount; t++) {
                            long tm = termMasks[t];
                            String term = terms.get(t);
                            int sTitle = ((it.titleMask & tm) == tm) ? fuzzyScore(term, it.lowerTitle) : -1;
                            int sSub = ((it.subMask & tm) == tm) ? fuzzyScore(term, it.lowerSub) : -1;
                            int best = Math.max(sTitle >= 0 ? sTitle * 2 : -1, sSub);
                            if (best < 0) { ok = false; break; }
                            total += best;
                        }
                        if (ok) {
                            if (it.kind == Kind.TAB) total += 24;
                            else if (it.kind == Kind.ACTION || it.kind == Kind.SLASH) total += 16;
                            heapSize = pushTopK(heapItems, heapScores, heapOrders, heapSize, cap, it, total, idx);
                        }
                    }
                }
            }
            if (heapSize == 0) return Collections.emptyList();
            Item[] sorted = new Item[heapSize];
            int rem = heapSize;
            for (int pos = heapSize - 1; pos >= 0; pos--) {
                sorted[pos] = heapItems[0];
                rem--;
                if (rem > 0) {
                    heapItems[0] = heapItems[rem];
                    heapScores[0] = heapScores[rem];
                    heapOrders[0] = heapOrders[rem];
                    siftDown(heapItems, heapScores, heapOrders, 0, rem);
                }
            }
            return Collections.unmodifiableList(java.util.Arrays.asList(sorted));
        }

        private static int[] extractBits(long mask) {
            int[] out = new int[Long.bitCount(mask)];
            int idx = 0;
            while (mask != 0L) {
                out[idx++] = Long.numberOfTrailingZeros(mask);
                mask &= mask - 1L;
            }
            return out;
        }
    }

    /** Compiles a candidate list into a reusable L1-resident inverted bitset index. */
    public static Index index(List<Item> candidates) {
        if (candidates == null || candidates.isEmpty()) return new Index(new Item[0]);
        return new Index(candidates.toArray(new Item[0]));
    }
    /** Ranks candidates by multi-term fuzzy score across title and subtitle. */
    public static List<Item> rank(List<Item> candidates, String rawQuery, int limit) {
        if (candidates == null || candidates.isEmpty() || limit <= 0) return Collections.emptyList();
        String trimmed = rawQuery == null ? "" : rawQuery.trim().toLowerCase(Locale.ROOT);
        if (trimmed.isEmpty()) {
            int n = Math.min(limit, candidates.size());
            return new ArrayList<>(candidates.subList(0, n));
        }

        // Detect single-term vs multi-term without allocating ArrayList on common single-word queries.
        int len = trimmed.length();
        boolean hasWs = false;
        for (int i = 0; i < len; i++) {
            if (Character.isWhitespace(trimmed.charAt(i))) { hasWs = true; break; }
        }

        int cap = Math.min(limit, candidates.size());
        Item[] heapItems = new Item[cap];
        int[] heapScores = new int[cap];
        int[] heapOrders = new int[cap];
        int heapSize = 0;

        if (!hasWs) {
            long qMask = charMask(trimmed);
            int nCand = candidates.size();
            for (int i = 0; i < nCand; i++) {
                Item it = candidates.get(i);
                if ((it.eitherMask & qMask) != qMask) continue;
                int sTitle = ((it.titleMask & qMask) == qMask) ? fuzzyScore(trimmed, it.lowerTitle) : -1;
                int sSub = ((it.subMask & qMask) == qMask) ? fuzzyScore(trimmed, it.lowerSub) : -1;
                int best = Math.max(sTitle >= 0 ? sTitle * 2 : -1, sSub);
                if (best < 0) continue;
                if (it.kind == Kind.TAB) best += 24;
                else if (it.kind == Kind.ACTION || it.kind == Kind.SLASH) best += 16;
                heapSize = pushTopK(heapItems, heapScores, heapOrders, heapSize, cap, it, best, i);
            }
        } else {
            ArrayList<String> terms = new ArrayList<>(4);
            int p = 0;
            while (p < len) {
                while (p < len && Character.isWhitespace(trimmed.charAt(p))) p++;
                if (p >= len) break;
                int e = p;
                while (e < len && !Character.isWhitespace(trimmed.charAt(e))) e++;
                terms.add(trimmed.substring(p, e));
                p = e;
            }
            int tCount = terms.size();
            if (tCount == 0) {
                int n = Math.min(limit, candidates.size());
                return new ArrayList<>(candidates.subList(0, n));
            }
            long[] termMasks = new long[tCount];
            long allMask = 0L;
            for (int t = 0; t < tCount; t++) {
                long tm = charMask(terms.get(t));
                termMasks[t] = tm;
                allMask |= tm;
            }
            int nCand = candidates.size();
            for (int i = 0; i < nCand; i++) {
                Item it = candidates.get(i);
                if ((it.eitherMask & allMask) != allMask) continue;
                int total = 0;
                boolean ok = true;
                for (int t = 0; t < tCount; t++) {
                    long tm = termMasks[t];
                    String term = terms.get(t);
                    int sTitle = ((it.titleMask & tm) == tm) ? fuzzyScore(term, it.lowerTitle) : -1;
                    int sSub = ((it.subMask & tm) == tm) ? fuzzyScore(term, it.lowerSub) : -1;
                    int best = Math.max(sTitle >= 0 ? sTitle * 2 : -1, sSub);
                    if (best < 0) { ok = false; break; }
                    total += best;
                }
                if (ok) {
                    if (it.kind == Kind.TAB) total += 24;
                    else if (it.kind == Kind.ACTION || it.kind == Kind.SLASH) total += 16;
                    heapSize = pushTopK(heapItems, heapScores, heapOrders, heapSize, cap, it, total, i);
                }
            }
        }

        if (heapSize == 0) return Collections.emptyList();
        // Extract from min-heap (worst at root) into descending order
        Item[] sorted = new Item[heapSize];
        int rem = heapSize;
        for (int pos = heapSize - 1; pos >= 0; pos--) {
            sorted[pos] = heapItems[0];
            rem--;
            if (rem > 0) {
                heapItems[0] = heapItems[rem];
                heapScores[0] = heapScores[rem];
                heapOrders[0] = heapOrders[rem];
                siftDown(heapItems, heapScores, heapOrders, 0, rem);
            }
        }
        ArrayList<Item> out = new ArrayList<>(heapSize);
        for (int i = 0; i < heapSize; i++) out.add(sorted[i]);
        return out;
    }

    private static int pushTopK(Item[] items, int[] scores, int[] orders, int size, int cap,
                                Item item, int score, int order) {
        if (size < cap) {
            items[size] = item;
            scores[size] = score;
            orders[size] = order;
            int idx = size++;
            while (idx > 0) {
                int parent = (idx - 1) >>> 1;
                if (isWorse(scores[idx], orders[idx], scores[parent], orders[parent])) {
                    Item ti = items[idx]; items[idx] = items[parent]; items[parent] = ti;
                    int ts = scores[idx]; scores[idx] = scores[parent]; scores[parent] = ts;
                    int to = orders[idx]; orders[idx] = orders[parent]; orders[parent] = to;
                    idx = parent;
                } else {
                    break;
                }
            }
            return size;
        }
        // Heap is full: replace worst root only if incoming candidate is strictly better
        if (isWorse(scores[0], orders[0], score, order)) {
            items[0] = item;
            scores[0] = score;
            orders[0] = order;
            siftDown(items, scores, orders, 0, size);
        }
        return size;
    }

    private static void siftDown(Item[] items, int[] scores, int[] orders, int idx, int size) {
        int half = size >>> 1;
        while (idx < half) {
            int left = (idx << 1) + 1;
            int right = left + 1;
            int worst = left;
            if (right < size && isWorse(scores[right], orders[right], scores[left], orders[left])) {
                worst = right;
            }
            if (isWorse(scores[worst], orders[worst], scores[idx], orders[idx])) {
                Item ti = items[idx]; items[idx] = items[worst]; items[worst] = ti;
                int ts = scores[idx]; scores[idx] = scores[worst]; scores[worst] = ts;
                int to = orders[idx]; orders[idx] = orders[worst]; orders[worst] = to;
                idx = worst;
            } else {
                break;
            }
        }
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

        final Index compiledIndex = index(allItems);
        Runnable[] render = new Runnable[1];
        render[0] = () -> {
            listBox.removeAllViews();
            List<Item> top = compiledIndex.search(input.getText().toString(), 24);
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
