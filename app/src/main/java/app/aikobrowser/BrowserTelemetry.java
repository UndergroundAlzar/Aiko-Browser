package app.aikobrowser;

import android.app.Activity;
import android.app.Dialog;
import android.graphics.Typeface;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.ViewGroup;
import android.view.Window;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Lock-free real-time privacy & Hyperion engine telemetry HUD + on-device self-benchmark.
 */
public final class BrowserTelemetry {
    private static final int MAX_TRACKED_HOSTS = 256;
    private static final long AVG_BLOCKED_REQ_BYTES = 18_432L; // Conservative 18 KiB per blocked ad/tracker asset

    private static final AtomicLong adsBlocked = new AtomicLong();
    private static final AtomicLong swBlocked = new AtomicLong();
    private static final AtomicLong urlsCleaned = new AtomicLong();
    private static final ConcurrentHashMap<String, AtomicLong> hostBlocks = new ConcurrentHashMap<>();

    private BrowserTelemetry() {}

    public static void recordAdBlock(String host, boolean serviceWorker) {
        adsBlocked.incrementAndGet();
        if (serviceWorker) swBlocked.incrementAndGet();
        if (host != null && !host.isEmpty()) {
            AtomicLong counter = hostBlocks.get(host);
            if (counter != null) {
                counter.incrementAndGet();
            } else if (hostBlocks.size() < MAX_TRACKED_HOSTS) {
                hostBlocks.computeIfAbsent(host, k -> new AtomicLong()).incrementAndGet();
            }
        }
    }

    public static void recordUrlCleaned() {
        urlsCleaned.incrementAndGet();
    }

    public static long totalAdsBlocked() { return adsBlocked.get(); }
    public static long totalServiceWorkerBlocked() { return swBlocked.get(); }
    public static long totalUrlsCleaned() { return urlsCleaned.get(); }
    public static long estimatedSavedBytes() { return adsBlocked.get() * AVG_BLOCKED_REQ_BYTES; }

    public static void reset() {
        adsBlocked.set(0);
        swBlocked.set(0);
        urlsCleaned.set(0);
        hostBlocks.clear();
    }

    public static final class HostStat {
        public final String host;
        public final long count;
        public HostStat(String host, long count) { this.host = host; this.count = count; }
    }

    public static List<HostStat> topBlockedHosts(int limit) {
        if (limit <= 0 || hostBlocks.isEmpty()) return Collections.emptyList();
        ArrayList<HostStat> list = new ArrayList<>(hostBlocks.size());
        for (Map.Entry<String, AtomicLong> e : hostBlocks.entrySet()) {
            list.add(new HostStat(e.getKey(), e.getValue().get()));
        }
        list.sort((a, b) -> Long.compare(b.count, a.count));
        return list.size() > limit ? new ArrayList<>(list.subList(0, limit)) : list;
    }

    public static final class BenchReport {
        public final int activeRules;
        public final double uncachedNs;
        public final double hyperionHotNs;
        public final double cssHotNs;
        public final double urlCleanHotNs;
        public final double hostExtractHotNs;
        public final double speedup;

        public BenchReport(int activeRules, double uncachedNs, double hyperionHotNs, double cssHotNs) {
            this(activeRules, uncachedNs, hyperionHotNs, cssHotNs, 0.0, 0.0);
        }

        public BenchReport(int activeRules, double uncachedNs, double hyperionHotNs, double cssHotNs,
                           double urlCleanHotNs, double hostExtractHotNs) {
            this.activeRules = activeRules;
            this.uncachedNs = uncachedNs;
            this.hyperionHotNs = hyperionHotNs;
            this.cssHotNs = cssHotNs;
            this.urlCleanHotNs = urlCleanHotNs;
            this.hostExtractHotNs = hostExtractHotNs;
            this.speedup = uncachedNs / Math.max(0.5, hyperionHotNs);
        }

        public String formatSummary() {
            double opsPerSec = 1_000_000_000.0 / Math.max(1.0, hyperionHotNs);
            String base = String.format(Locale.ROOT,
                    "规则规模: %,d 条 (Wu-Manber + Scope-Bloom)\n冷匹配均值: %.0f ns\nHyperion X 热路径: %.1f ns (%.1fx 加速)\nCSS 查表热路径: %.1f ns\n理论峰值吞吐: %.1fM 次/秒",
                    activeRules, uncachedNs, hyperionHotNs, speedup, cssHotNs, opsPerSec / 1_000_000.0);
            if (urlCleanHotNs > 0 && hostExtractHotNs > 0) {
                base += String.format(Locale.ROOT,
                        "\nURL 净化热路径: %.1f ns · 域名解析: %.1f ns",
                        urlCleanHotNs, hostExtractHotNs);
            }
            return base;
        }
    }

    /** Runs a live sub-second on-device benchmark against the active FilterRules index. */
    public static BenchReport runOnDeviceBenchmark(FilterRules rules) {
        if (rules == null) rules = FilterRules.EMPTY;
        String[] hosts = {"googleads.g.doubleclick.net", "www.google-analytics.com",
                "github.com", "cdn.jsdelivr.net", "hm.baidu.com"};
        String[] urls = {
                "https://googleads.g.doubleclick.net/pagead/ads?client=ca-pub-1",
                "https://www.google-analytics.com/g/collect?v=2&tid=G-1",
                "https://github.com/UndergroundAlzar/Aiko-Browser",
                "https://cdn.jsdelivr.net/npm/vue@3/dist/vue.global.prod.js",
                "https://hm.baidu.com/hm.js?123456"
        };
        int sink = 0;
        for (int w = 0; w < 200; w++) {
            for (int i = 0; i < hosts.length; i++) {
                if (rules.blockingRule("example.com", "example.com", hosts[i], urls[i], 1, "cross-site") != null) sink++;
            }
        }
        int coldIters = 400;
        long t0 = System.nanoTime();
        for (int w = 0; w < coldIters; w++) {
            for (int i = 0; i < hosts.length; i++) {
                if (rules.blockingRuleUncached("example.com", "example.com", hosts[i], urls[i], 1, "cross-site") != null) sink++;
            }
        }
        double uncachedNs = (System.nanoTime() - t0) / (double) (coldIters * hosts.length);

        int hotIters = 10_000;
        long t1 = System.nanoTime();
        for (int w = 0; w < hotIters; w++) {
            for (int i = 0; i < hosts.length; i++) {
                if (rules.blockingRule("example.com", "example.com", hosts[i], urls[i], 1, "cross-site") != null) sink++;
            }
        }
        double hotNs = (System.nanoTime() - t1) / (double) (hotIters * hosts.length);

        long t2 = System.nanoTime();
        for (int w = 0; w < hotIters; w++) {
            sink += rules.cssForSiteOnly(hosts[w % hosts.length]).length();
        }
        double cssNs = (System.nanoTime() - t2) / (double) hotIters;

        String[] sampleClean = {
                "https://www.bilibili.com/video/BV1xx411c7mD?spm_id_from=333&vd_source=abc&p=2",
                "https://github.com/UndergroundAlzar/Aiko-Browser",
                "https://x.com/user/status/123?utm_source=share&s=20",
                "https://www.youtube.com/watch?v=abc&si=xyz&t=90"
        };
        for (int w = 0; w < 200; w++) {
            String u = sampleClean[w & 3];
            sink += UrlCleaner.clean(u).length() + HttpUrlUtil.extractHost(u).length();
        }
        long t3 = System.nanoTime();
        for (int w = 0; w < hotIters; w++) sink += UrlCleaner.clean(sampleClean[w & 3]).length();
        double cleanNs = (System.nanoTime() - t3) / (double) hotIters;
        long t4 = System.nanoTime();
        for (int w = 0; w < hotIters; w++) sink += HttpUrlUtil.extractHost(sampleClean[w & 3]).length();
        double hostNs = (System.nanoTime() - t4) / (double) hotIters;

        if (sink == Integer.MIN_VALUE) System.out.print("");
        return new BenchReport(rules.networkCount + rules.cosmeticCount, uncachedNs, hotNs, cssNs, cleanNs, hostNs);
    }

    public static String formatBytes(long bytes) {
        if (bytes < 1024) return bytes + " B";
        if (bytes < 1024 * 1024) return String.format(Locale.ROOT, "%.1f KB", bytes / 1024.0);
        return String.format(Locale.ROOT, "%.2f MB", bytes / (1024.0 * 1024.0));
    }

    public static void showSheet(Activity activity, float density, FilterRules activeRules, String perfSummary) {
        if (activity == null || activity.isFinishing() || activity.isDestroyed()) return;
        Dialog dialog = new Dialog(activity);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);

        LinearLayout root = new LinearLayout(activity);
        root.setOrientation(LinearLayout.VERTICAL);
        int pad = AikoTheme.dp(density, 16);
        root.setPadding(pad, AikoTheme.dp(density, 14), pad, pad);
        root.setBackground(AikoTheme.card(AikoTheme.SURFACE, AikoTheme.STROKE, density, AikoTheme.dp(density, 20)));

        TextView title = new TextView(activity);
        title.setText("🚀 Hyperion X 实时态势舱");
        title.setTextColor(AikoTheme.TEXT);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        root.addView(title);

        TextView stats = new TextView(activity);
        stats.setTextColor(AikoTheme.TEXT_MUTED);
        stats.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        stats.setLineSpacing(0, 1.35f);
        stats.setBackground(AikoTheme.card(AikoTheme.CARD, AikoTheme.STROKE, density, AikoTheme.dp(density, 12)));
        int cp = AikoTheme.dp(density, 12);
        stats.setPadding(cp, cp, cp, cp);
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        slp.topMargin = AikoTheme.dp(density, 10);
        root.addView(stats, slp);

        Runnable fillStats = () -> {
            StringBuilder sb = new StringBuilder();
            sb.append("🛡️ 广告与追踪器拦截: ").append(totalAdsBlocked()).append(" 次");
            sb.append("（含 SW ").append(totalServiceWorkerBlocked()).append(" 次）\n");
            sb.append("🧹 URL 追踪参数剥离: ").append(totalUrlsCleaned()).append(" 次\n");
            sb.append("💾 估算节省流量: ").append(formatBytes(estimatedSavedBytes())).append("\n");
            if (perfSummary != null && !perfSummary.isEmpty()) {
                sb.append("⚡ 引擎状态: ").append(perfSummary);
            }
            List<HostStat> top = topBlockedHosts(5);
            if (!top.isEmpty()) {
                sb.append("\n\nTop 拦截域名:");
                for (HostStat h : top) sb.append("\n  · ").append(h.host).append(" (").append(h.count).append(')');
            }
            stats.setText(sb.toString());
        };
        fillStats.run();

        TextView benchResult = new TextView(activity);
        benchResult.setText("点击下方按钮在当前设备上实时压测 Hyperion 过滤引擎");
        benchResult.setTextColor(AikoTheme.TEXT_DIM);
        benchResult.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        benchResult.setLineSpacing(0, 1.3f);
        benchResult.setBackground(AikoTheme.card(AikoTheme.CARD, AikoTheme.STROKE, density, AikoTheme.dp(density, 12)));
        benchResult.setPadding(cp, cp, cp, cp);
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        blp.topMargin = AikoTheme.dp(density, 8);
        root.addView(benchResult, blp);

        LinearLayout btns = new LinearLayout(activity);
        btns.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rlp.topMargin = AikoTheme.dp(density, 12);

        TextView runBtn = new TextView(activity);
        runBtn.setText("⚡ 运行本机 Hyperion 自测");
        runBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        runBtn.setTypeface(Typeface.DEFAULT_BOLD);
        runBtn.setGravity(Gravity.CENTER);
        runBtn.setTextColor(AikoTheme.Palette.onAccentInk(AikoTheme.ACCENT));
        runBtn.setBackground(AikoTheme.rounded(AikoTheme.ACCENT, AikoTheme.dp(density, 11)));
        runBtn.setPadding(cp, AikoTheme.dp(density, 10), cp, AikoTheme.dp(density, 10));
        runBtn.setOnClickListener(v -> {
            benchResult.setText("正在本机压测 Hyperion 引擎…");
            new Thread(() -> {
                BenchReport rep = runOnDeviceBenchmark(activeRules);
                activity.runOnUiThread(() -> {
                    benchResult.setTextColor(AikoTheme.ACCENT_CYAN);
                    benchResult.setText(rep.formatSummary());
                });
            }, "aiko-ondevice-bench").start();
        });
        btns.addView(runBtn, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView resetBtn = new TextView(activity);
        resetBtn.setText("清零");
        resetBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        resetBtn.setGravity(Gravity.CENTER);
        resetBtn.setTextColor(AikoTheme.TEXT_MUTED);
        resetBtn.setBackground(AikoTheme.rounded(AikoTheme.PILL, AikoTheme.dp(density, 11)));
        resetBtn.setPadding(AikoTheme.dp(density, 14), AikoTheme.dp(density, 10),
                AikoTheme.dp(density, 14), AikoTheme.dp(density, 10));
        LinearLayout.LayoutParams zlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        zlp.leftMargin = AikoTheme.dp(density, 8);
        resetBtn.setOnClickListener(v -> { reset(); fillStats.run(); });
        btns.addView(resetBtn, zlp);
        root.addView(btns, rlp);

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
