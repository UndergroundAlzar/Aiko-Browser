package app.aikobrowser;

import android.app.Activity;
import android.app.Dialog;
import android.graphics.Typeface;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.ViewGroup;
import android.view.Window;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/**
 * Smart Page Intelligence for Aiko Browser v0.6.0:
 * - Clean Markdown article extractor (great for AI notes & archiving)
 * - Interactive Heading TOC (h1..h4) extractor + smooth jump
 * - Zero-regex CJK + Latin reading time estimator
 * - Zen Focus CSS distractor suppressor
 */
public final class PageDigest {
    public static final class ReadingStats {
        public final int cjkChars;
        public final int latinWords;
        public final int estimatedMinutes;

        public ReadingStats(int cjkChars, int latinWords, int estimatedMinutes) {
            this.cjkChars = cjkChars;
            this.latinWords = latinWords;
            this.estimatedMinutes = estimatedMinutes;
        }

        public String formatLabel() {
            int totalUnits = cjkChars + latinWords;
            if (totalUnits == 0) return "约 0 字";
            return String.format(Locale.ROOT, "约 %,d 词字 · 预计阅读 %d 分钟",
                    totalUnits, Math.max(1, estimatedMinutes));
        }
    }

    public static final class Heading {
        public final int level;
        public final int index;
        public final String text;
        public Heading(int level, int index, String text) {
            this.level = Math.max(1, Math.min(6, level));
            this.index = Math.max(0, index);
            this.text = text == null ? "" : text.trim();
        }
    }

    private PageDigest() {}

    /** O(N) zero-regex CJK + Latin reading-time estimator (450 CJK/min, 240 Latin words/min). */
    public static ReadingStats estimateReadingStats(String text) {
        if (text == null || text.isEmpty()) return new ReadingStats(0, 0, 0);
        int cjk = 0;
        int words = 0;
        boolean inWord = false;
        int len = text.length();
        for (int i = 0; i < len; i++) {
            char c = text.charAt(i);
            if (isCjk(c)) {
                cjk++;
                inWord = false;
            } else if ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') || c == '\'') {
                if (!inWord) {
                    words++;
                    inWord = true;
                }
            } else {
                inWord = false;
            }
        }
        double mins = (cjk / 450.0) + (words / 240.0);
        int rounded = (cjk + words == 0) ? 0 : Math.max(1, (int) Math.ceil(mins));
        return new ReadingStats(cjk, words, rounded);
    }

    private static boolean isCjk(char c) {
        return (c >= 0x4E00 && c <= 0x9FFF)
                || (c >= 0x3400 && c <= 0x4DBF)
                || (c >= 0x3040 && c <= 0x30FF)
                || (c >= 0xAC00 && c <= 0xD7AF);
    }

    /** Parses JSON heading list returned by extractTocScript(). */
    public static List<Heading> parseHeadingsJson(String rawJson) {
        if (rawJson == null || rawJson.trim().isEmpty()) return Collections.emptyList();
        String trimmed = rawJson.trim();
        // WebView evaluateJavascript wraps returned strings in JSON quotes
        try {
            if (trimmed.startsWith("\"") && trimmed.endsWith("\"")) {
                trimmed = new JSONArray("[" + trimmed + "]").getString(0);
            }
            JSONArray arr = new JSONArray(trimmed);
            ArrayList<Heading> out = new ArrayList<>(Math.min(arr.length(), 120));
            for (int i = 0; i < arr.length() && out.size() < 120; i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o == null) continue;
                String txt = o.optString("t", "").trim();
                if (!txt.isEmpty()) {
                    out.add(new Heading(o.optInt("l", 2), o.optInt("i", i), txt));
                }
            }
            return out;
        } catch (JSONException ignored) {
            return Collections.emptyList();
        }
    }

    /** Unwraps a JSON-quoted string returned from WebView.evaluateJavascript. */
    public static String unwrapJsString(String raw) {
        if (raw == null) return "";
        String t = raw.trim();
        if (t.isEmpty() || "null".equals(t) || "undefined".equals(t)) return "";
        try {
            if (t.startsWith("\"") && t.endsWith("\"")) {
                return new JSONArray("[" + t + "]").getString(0);
            }
        } catch (JSONException ignored) {}
        return t;
    }

    /** CSP-safe DOM-to-Markdown article extractor script. */
    public static String extractMarkdownScript() {
        return "(function(){try{"
                + "var root=document.querySelector('article,main,[role=\"main\"]')||document.body;"
                + "if(!root)return '';"
                + "var lines=[];"
                + "if(document.title)lines.push('# '+document.title.trim());"
                + "if(location.href)lines.push('> Source: '+location.href+'\\n');"
                + "var skip={SCRIPT:1,STYLE:1,NOSCRIPT:1,SVG:1,NAV:1,FOOTER:1,ASIDE:1,IFRAME:1};"
                + "function walk(el){"
                + "if(!el||el.nodeType!==1||skip[el.tagName])return;"
                + "var tag=el.tagName;"
                + "if(/^H[1-6]$/.test(tag)){"
                + "var t=(el.innerText||'').trim();if(t)lines.push('\\n'+'#'.repeat(Number(tag[1]))+' '+t+'\\n');return;"
                + "}"
                + "if(tag==='PRE'){"
                + "var c=(el.innerText||'').replace(/\\n+$/,'');if(c)lines.push('\\n```\\n'+c+'\\n```\\n');return;"
                + "}"
                + "if(tag==='BLOCKQUOTE'){"
                + "var q=(el.innerText||'').trim();if(q)lines.push('\\n> '+q.replace(/\\n/g,'\\n> ')+'\\n');return;"
                + "}"
                + "if(tag==='LI'){"
                + "var li=(el.innerText||'').trim();if(li)lines.push('- '+li.replace(/\\s+/g,' '));return;"
                + "}"
                + "if(tag==='P'){"
                + "var p=(el.innerText||'').trim();if(p)lines.push('\\n'+p+'\\n');return;"
                + "}"
                + "if(tag==='IMG'&&el.src&&/^https?:/i.test(el.src)){"
                + "lines.push('!['+(el.alt||'image').replace(/[\\[\\]]/g,'')+']('+el.src+')');return;"
                + "}"
                + "var ch=el.children;for(var i=0;i<ch.length;i++)walk(ch[i]);"
                + "}"
                + "walk(root);"
                + "var out=lines.join('\\n').replace(/\\n{3,}/g,'\\n\\n').trim();"
                + "return out.length>120000?out.slice(0,120000)+'\\n\\n...(truncated)':out;"
                + "}catch(e){return '';}})();";
    }

    /** Extracts visible h1..h4 headings and marks each with data-aiko-toc-idx for instant jump. */
    public static String extractTocScript() {
        return "(function(){try{"
                + "var nodes=document.querySelectorAll('h1,h2,h3,h4');"
                + "var out=[];var idx=0;"
                + "for(var i=0;i<nodes.length&&out.length<120;i++){"
                + "var el=nodes[i];if(el.hidden)continue;"
                + "var t=(el.innerText||'').replace(/\\s+/g,' ').trim();"
                + "if(t.length<2||t.length>180)continue;"
                + "el.setAttribute('data-aiko-toc-idx',String(idx));"
                + "out.push({l:Number(el.tagName[1]),i:idx,t:t});idx++;"
                + "}"
                + "return JSON.stringify(out);"
                + "}catch(e){return '[]';}})();";
    }

    public static String scrollToHeadingScript(int idx) {
        int safeIdx = Math.max(0, idx);
        return "(function(){var el=document.querySelector('[data-aiko-toc-idx=\"" + safeIdx + "\"]');"
                + "if(el)el.scrollIntoView({behavior:'smooth',block:'start'});})();";
    }

    /** Toggles Zen Focus Mode CSS overlay suppressing sticky banners, sidebars, and comment clutter. */
    public static String zenFocusCssScript(boolean enable) {
        if (!enable) {
            return "(function(){var s=document.getElementById('aiko-zen-focus-style');if(s)s.remove();})();";
        }
        String css = "aside,[role='complementary'],[class*='sidebar'],[id*='sidebar'],"
                + "[class*='recommend'],[class*='related-post'],[class*='floating'],"
                + "[class*='cookie-banner'],[class*='newsletter'],[class*='paywall-banner']"
                + "{display:none!important}";
        return "(function(){var id='aiko-zen-focus-style';var s=document.getElementById(id);"
                + "if(!s){s=document.createElement('style');s.id=id;(document.head||document.documentElement).appendChild(s);}"
                + "s.textContent=" + JSONObject.quote(css) + ";})();";
    }

    public static void showTocSheet(Activity activity, float density, List<Heading> headings,
                                    ReadingStats stats, java.util.function.IntConsumer onJump,
                                    Runnable onCopyMarkdown) {
        if (activity == null || activity.isFinishing() || activity.isDestroyed()) return;
        Dialog dialog = new Dialog(activity);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);

        LinearLayout root = new LinearLayout(activity);
        root.setOrientation(LinearLayout.VERTICAL);
        int pad = AikoTheme.dp(density, 16);
        root.setPadding(pad, AikoTheme.dp(density, 14), pad, pad);
        root.setBackground(AikoTheme.card(AikoTheme.SURFACE, AikoTheme.STROKE, density, AikoTheme.dp(density, 20)));

        TextView title = new TextView(activity);
        title.setText("📑 页面章节目录 · " + (stats != null ? stats.formatLabel() : ""));
        title.setTextColor(AikoTheme.TEXT);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        root.addView(title);

        ScrollView scroll = new ScrollView(activity);
        LinearLayout box = new LinearLayout(activity);
        box.setOrientation(LinearLayout.VERTICAL);
        scroll.addView(box, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, AikoTheme.dp(density, 320));
        slp.topMargin = AikoTheme.dp(density, 10);
        root.addView(scroll, slp);

        if (headings == null || headings.isEmpty()) {
            TextView empty = new TextView(activity);
            empty.setText("当前页面未检测到 H1–H4 章节标题，仍可一键导出整页 Markdown");
            empty.setTextColor(AikoTheme.TEXT_DIM);
            empty.setGravity(Gravity.CENTER);
            empty.setPadding(0, AikoTheme.dp(density, 32), 0, AikoTheme.dp(density, 32));
            box.addView(empty);
        } else {
            for (Heading h : headings) {
                TextView item = new TextView(activity);
                item.setText("H" + h.level + "  " + h.text);
                item.setTextColor(h.level <= 2 ? AikoTheme.TEXT : AikoTheme.TEXT_MUTED);
                item.setTextSize(TypedValue.COMPLEX_UNIT_SP, h.level == 1 ? 14.5f : 13.5f);
                if (h.level == 1) item.setTypeface(Typeface.DEFAULT_BOLD);
                item.setSingleLine(true);
                item.setEllipsize(TextUtils.TruncateAt.END);
                item.setBackground(AikoTheme.rounded(AikoTheme.CARD, AikoTheme.dp(density, 10)));
                int indent = AikoTheme.dp(density, 10 + (h.level - 1) * 14);
                item.setPadding(indent, AikoTheme.dp(density, 9), AikoTheme.dp(density, 10), AikoTheme.dp(density, 9));
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                lp.bottomMargin = AikoTheme.dp(density, 6);
                item.setOnClickListener(v -> {
                    dialog.dismiss();
                    if (onJump != null) onJump.accept(h.index);
                });
                box.addView(item, lp);
            }
        }

        if (onCopyMarkdown != null) {
            TextView mdBtn = new TextView(activity);
            mdBtn.setText("📋 一键提取整页 Markdown 到剪贴板");
            mdBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f);
            mdBtn.setTypeface(Typeface.DEFAULT_BOLD);
            mdBtn.setGravity(Gravity.CENTER);
            mdBtn.setTextColor(AikoTheme.Palette.onAccentInk(AikoTheme.ACCENT));
            mdBtn.setBackground(AikoTheme.rounded(AikoTheme.ACCENT, AikoTheme.dp(density, 12)));
            mdBtn.setPadding(pad, AikoTheme.dp(density, 11), pad, AikoTheme.dp(density, 11));
            LinearLayout.LayoutParams mlp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            mlp.topMargin = AikoTheme.dp(density, 10);
            mdBtn.setOnClickListener(v -> {
                dialog.dismiss();
                onCopyMarkdown.run();
            });
            root.addView(mdBtn, mlp);
        }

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
