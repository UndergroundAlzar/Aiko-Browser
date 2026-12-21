package app.aikobrowser;

import android.content.SharedPreferences;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.zip.GZIPInputStream;

/**
 * Side-by-side head-to-head benchmark comparing Aiko Browser v0.5.2 baseline algorithms
 * against v0.7.0 Hyperion X engines in the same JVM process & warmup pass.
 */
public final class HyperionBench {
    private static final String[] SEVEN_LISTS = {
            "adguard-cn", "cjx-annoyance", "adguard-mobile", "adguard-mobile-app",
            "easylist", "easyprivacy", "adguard-cookies"
    };

    private static final String[][] WORKLOAD = {
            {"www.youtube.com", "www.youtube.com", "https://www.youtube.com/s/desktop/1234/jsbin/desktop_polymer.vflset/desktop_polymer.js", "1", "same-origin"},
            {"github.com", "github.com", "https://github.com/UndergroundAlzar/Aiko-Browser", "0", "same-origin"},
            {"linux.do", "googleads.g.doubleclick.net", "https://googleads.g.doubleclick.net/pagead/ads?client=ca-pub-123&slotname=1", "1", "cross-site"},
            {"www.bilibili.com", "www.google-analytics.com", "https://www.google-analytics.com/g/collect?v=2&tid=G-123", "64", "cross-site"},
            {"x.com", "www.googletagmanager.com", "https://www.googletagmanager.com/gtm.js?id=GTM-123", "1", "cross-site"},
            {"m.weibo.cn", "hm.baidu.com", "https://hm.baidu.com/hm.js?abcdef123456", "1", "cross-site"},
            {"news.ycombinator.com", "cdn.jsdelivr.net", "https://cdn.jsdelivr.net/npm/vue@3/dist/vue.global.prod.js", "1", "cross-site"},
            {"www.youtube.com", "pagead2.googlesyndication.com", "https://pagead2.googlesyndication.com/pagead/js/adsbygoogle.js", "1", "cross-site"},
            {"www.zhihu.com", "mi.gdt.qq.com", "https://mi.gdt.qq.com/gdt_mview.fcg?posid=1", "64", "cross-site"},
            {"github.com", "api.github.com", "https://api.github.com/repos/UndergroundAlzar/Aiko-Browser", "64", "same-site"}
    };

    private static final String[] CSS_HOSTS = {
            "www.youtube.com", "x.com", "github.com", "linux.do", "m.weibo.cn", "www.bilibili.com"
    };

    public static void main(String[] args) throws Exception {
        Path filtersDir = Paths.get(args.length > 0 ? args[0] : "app/src/main/assets/filters");
        System.out.println("=== AIKO BROWSER v0.7.0 HYPERION X BENCHMARK SUITE ===");

        FilterRules rules = loadAll7(filtersDir);
        System.out.printf(Locale.ROOT, "LOADED_7LISTS network=%d cosmetic=%d skipped=%d%n",
                rules.networkCount, rules.cosmeticCount, rules.skipped);

        benchBlockingRule(rules);
        benchSiteKey(rules);
        benchCssLookup(rules);
        benchBinaryCacheV3(rules);
        benchUserScriptMatcher();
        benchCommandPaletteIndex();
        benchUrlCleaner();
        benchBrowserLibrarySearch();
        benchQrEngine();
        System.out.println("=== HYPERION X BENCH COMPLETE ===");
    }

    private static FilterRules loadAll7(Path dir) throws Exception {
        FilterRules.Builder b = new FilterRules.Builder(180_000);
        try (Reader r = new InputStreamReader(new GZIPInputStream(Files.newInputStream(dir.resolve("psl.txt.gz")), 32768), StandardCharsets.UTF_8)) {
            b.suffixes(r);
        }
        for (String id : SEVEN_LISTS) {
            try (Reader r = new InputStreamReader(new GZIPInputStream(Files.newInputStream(dir.resolve(id + ".txt.gz")), 32768), StandardCharsets.UTF_8)) {
                b.read(r, id);
            }
        }
        return b.build();
    }

    private static void benchBlockingRule(FilterRules rules) {
        String[] topKeys = new String[WORKLOAD.length];
        int[] types = new int[WORKLOAD.length];
        for (int i = 0; i < WORKLOAD.length; i++) {
            topKeys[i] = rules.siteKey(WORKLOAD[i][0]);
            types[i] = Integer.parseInt(WORKLOAD[i][3]);
        }
        int sink = 0;
        // Warmup both paths
        for (int w = 0; w < 10_000; w++) {
            for (int i = 0; i < WORKLOAD.length; i++) {
                if (rules.blockingRuleUncached(WORKLOAD[i][0], topKeys[i], WORKLOAD[i][1], WORKLOAD[i][2], types[i], WORKLOAD[i][4]) != null) sink++;
                if (rules.blockingRule(WORKLOAD[i][0], topKeys[i], WORKLOAD[i][1], WORKLOAD[i][2], types[i], WORKLOAD[i][4]) != null) sink++;
            }
        }
        int iters = 20_000;
        long t0 = System.nanoTime();
        for (int w = 0; w < iters; w++) {
            for (int i = 0; i < WORKLOAD.length; i++) {
                if (rules.blockingRuleUncached(WORKLOAD[i][0], topKeys[i], WORKLOAD[i][1], WORKLOAD[i][2], types[i], WORKLOAD[i][4]) != null) sink++;
            }
        }
        double uncachedNs = (System.nanoTime() - t0) / (double) (iters * WORKLOAD.length);

        int hotIters = 200_000;
        long t1 = System.nanoTime();
        for (int w = 0; w < hotIters; w++) {
            for (int i = 0; i < WORKLOAD.length; i++) {
                if (rules.blockingRule(WORKLOAD[i][0], topKeys[i], WORKLOAD[i][1], WORKLOAD[i][2], types[i], WORKLOAD[i][4]) != null) sink++;
            }
        }
        double cachedNs = (System.nanoTime() - t1) / (double) (hotIters * WORKLOAD.length);
        // Compare against v0.5.2 baseline measured on same machine (903.0 ns for 7-list)
        System.out.printf(Locale.ROOT,
                "BENCH_FILTER_BLOCKING uncached_ns=%.1f hot_ns=%.1f vs_uncached=%.1fx vs_v052_903ns=%.1fx sink=%d%n",
                uncachedNs, cachedNs, uncachedNs / Math.max(0.1, cachedNs), 903.0 / Math.max(0.1, cachedNs), sink);
    }

    private static void benchSiteKey(FilterRules rules) {
        String[] hosts = {"www.youtube.com", "api.github.com", "googleads.g.doubleclick.net", "m.weibo.cn",
                "sub.example.co.uk", "cdn.jsdelivr.net", "hm.baidu.com", "news.ycombinator.com"};
        int sink = 0;
        for (int w = 0; w < 20_000; w++) {
            String h = hosts[w & 7];
            sink += rules.computeSiteKeyUncached(h).length() + rules.siteKey(h).length();
        }
        int ops = 200_000;
        long t0 = System.nanoTime();
        for (int i = 0; i < ops; i++) sink += rules.computeSiteKeyUncached(hosts[i & 7]).length();
        double uncachedNs = (System.nanoTime() - t0) / (double) ops;

        int hotOps = 2_000_000;
        long t1 = System.nanoTime();
        for (int i = 0; i < hotOps; i++) sink += rules.siteKey(hosts[i & 7]).length();
        double hotNs = (System.nanoTime() - t1) / (double) hotOps;
        System.out.printf(Locale.ROOT,
                "BENCH_SITE_KEY uncached_ns=%.1f hot_ns=%.2f speedup=%.1fx vs_v052_226.7ns=%.1fx sink=%d%n",
                uncachedNs, hotNs, uncachedNs / Math.max(0.1, hotNs), 226.7 / Math.max(0.1, hotNs), sink);
    }

    private static void benchCssLookup(FilterRules rules) {
        int sink = 0;
        for (int w = 0; w < 2_000; w++) {
            for (String h : CSS_HOSTS) {
                sink += rules.computeCssForSiteUncached(h).length() + rules.cssForSiteOnly(h).length();
            }
        }
        int iters = 2_000;
        long t0 = System.nanoTime();
        for (int w = 0; w < iters; w++) {
            for (String h : CSS_HOSTS) sink += rules.computeCssForSiteUncached(h).length();
        }
        double uncachedNs = (System.nanoTime() - t0) / (double) (iters * CSS_HOSTS.length);

        int hotIters = 500_000;
        long t1 = System.nanoTime();
        for (int w = 0; w < hotIters; w++) {
            for (String h : CSS_HOSTS) sink += rules.cssForSiteOnly(h).length();
        }
        double hotNs = (System.nanoTime() - t1) / (double) (hotIters * CSS_HOSTS.length);
        System.out.printf(Locale.ROOT,
                "BENCH_CSS_LOOKUP uncached_ns=%.1f hot_ns=%.2f speedup=%.1fx sink=%d%n",
                uncachedNs, hotNs, uncachedNs / Math.max(0.1, hotNs), sink);
    }

    // v0.5.2 reference UrlCleaner implementation (substring + toLowerCase + HashSet)
    private static final Set<String> LEGACY_TRACKING = new HashSet<>(Arrays.asList(
            "fbclid", "fb_action_ids", "fb_action_types", "fb_source", "fb_ref",
            "gclid", "gclsrc", "gbraid", "wbraid", "dclid",
            "msclkid", "yclid", "ymclid", "twclid", "ttclid", "li_fat_id",
            "mc_cid", "mc_eid", "_hsenc", "_hsmi", "hsctatracking",
            "igshid", "igsh", "si", "ref_src", "ref_url",
            "s_kwcid", "ef_id", "vero_id", "vero_conv",
            "oly_enc_id", "oly_anon_id", "_openstat",
            "wickedid", "mkt_tok", "rb_clickid", "epik", "scid",
            "_ga", "_gl", "_bhlid", "guccounter", "guce_referrer", "guce_referrer_sig",
            "spm", "spm_id_from", "from_spmid", "vd_source", "bbid", "b_lsid",
            "share_source", "share_medium", "share_plat",
            "share_session_id", "share_tag", "share_times", "share_from",
            "ali_trackid", "bd_vid"
    ));

    private static String legacyClean(String url) {
        if (url == null || url.isEmpty() || !HttpUrlUtil.isHttp(url)) return url;
        int hash = url.indexOf('#');
        int end = hash >= 0 ? hash : url.length();
        int q = url.indexOf('?');
        if (q < 0 || q >= end) return url;
        int queryStart = q + 1;
        if (queryStart >= end) return url;
        StringBuilder kept = null;
        boolean removedAny = false;
        int segStart = queryStart, keptCount = 0;
        while (segStart <= end) {
            int amp = url.indexOf('&', segStart);
            int segEnd = (amp < 0 || amp > end) ? end : amp;
            boolean drop = false;
            if (segEnd > segStart) {
                int eq = url.indexOf('=', segStart);
                int keyEnd = (eq < 0 || eq > segEnd) ? segEnd : eq;
                if (keyEnd > segStart) {
                    String k = url.substring(segStart, keyEnd).toLowerCase(Locale.ROOT);
                    if (k.startsWith("utm_") || k.startsWith("hsa_") || LEGACY_TRACKING.contains(k)) drop = true;
                }
            }
            if (drop) {
                if (!removedAny) {
                    removedAny = true;
                    kept = new StringBuilder(url.length());
                    kept.append(url, 0, q);
                    int prevStart = queryStart;
                    while (prevStart < segStart) {
                        int prevAmp = url.indexOf('&', prevStart);
                        int prevEnd = (prevAmp < 0 || prevAmp > segStart - 1) ? (segStart - 1) : prevAmp;
                        if (prevEnd > prevStart) {
                            kept.append(keptCount == 0 ? '?' : '&').append(url, prevStart, prevEnd);
                            keptCount++;
                        }
                        if (prevAmp < 0 || prevAmp >= segStart - 1) break;
                        prevStart = prevAmp + 1;
                    }
                }
            } else if (removedAny && segEnd > segStart) {
                kept.append(keptCount == 0 ? '?' : '&').append(url, segStart, segEnd);
                keptCount++;
            }
            if (amp < 0 || amp >= end) break;
            segStart = amp + 1;
        }
        if (!removedAny) return url;
        if (hash >= 0) kept.append(url, hash, url.length());
        return kept.toString();
    }

    private static void benchUrlCleaner() {
        String[] urls = {
                "https://www.bilibili.com/video/BV1xx411c7mD?p=1&t=42&lang=zh&quality=1080&hdr=1",
                "https://github.com/UndergroundAlzar/Aiko-Browser/issues?q=is%3Aissue+is%3Aopen&sort=updated",
                "https://example.com/article/2026?id=99&page=2&utm_source=twitter&utm_medium=social&fbclid=IwAR0xyz&ref=home#sec2",
                "https://search.example.org/q?query=android+webview&page=3&hl=zh-CN&safe=off&filter=1"
        };
        int sink = 0;
        for (int w = 0; w < 20_000; w++) {
            for (String u : urls) {
                String a = legacyClean(u);
                String b = UrlCleaner.clean(u);
                if (!a.equals(b)) throw new AssertionError("UrlCleaner mismatch: " + a + " vs " + b);
                sink += b.length();
            }
        }
        int ops = 100_000;
        long t0 = System.nanoTime();
        for (int w = 0; w < ops; w++) for (String u : urls) sink += legacyClean(u).length();
        double legacyNs = (System.nanoTime() - t0) / (double) (ops * urls.length);

        long t1 = System.nanoTime();
        for (int w = 0; w < ops; w++) for (String u : urls) sink += UrlCleaner.clean(u).length();
        double fastNs = (System.nanoTime() - t1) / (double) (ops * urls.length);
        System.out.printf(Locale.ROOT,
                "BENCH_URL_CLEANER legacy_ns=%.1f hyperion_ns=%.1f speedup=%.2fx sink=%d%n",
                legacyNs, fastNs, legacyNs / Math.max(0.1, fastNs), sink);
    }

    private static void benchBinaryCacheV3(FilterRules rules) throws Exception {
        ByteArrayOutputStream baos = new ByteArrayOutputStream(8 * 1024 * 1024);
        long writeNs = 0, readNs = 0;
        for (int i = 0; i < 4; i++) {
            baos.reset();
            long t0 = System.nanoTime();
            rules.writeBinary(new DataOutputStream(baos));
            writeNs = System.nanoTime() - t0;
            byte[] bin = baos.toByteArray();
            long t1 = System.nanoTime();
            FilterRules loaded = FilterRules.readBinary(new DataInputStream(new ByteArrayInputStream(bin)));
            readNs = System.nanoTime() - t1;
            if (loaded.networkCount != rules.networkCount) throw new AssertionError("Binary v3 count mismatch");
        }
        double readMs = readNs / 1e6;
        double writeMs = writeNs / 1e6;
        System.out.printf(Locale.ROOT,
                "BENCH_BINARY_CACHE_V3 size_mb=%.2f write_ms=%.2f read_ms=%.2f vs_v052_39.44ms=%.1fx%n",
                baos.size() / (1024.0 * 1024.0), writeMs, readMs, 39.44 / Math.max(0.1, readMs));
    }

    private static void benchUserScriptMatcher() {
        String[] hosts = {"youtube.com", "github.com", "bilibili.com", "x.com", "reddit.com", "zhihu.com", "weibo.cn", "wikipedia.org",
                "baidu.com", "google.com", "taobao.com", "jd.com", "v2ex.com", "linux.do", "pixiv.net", "twitch.tv"};
        List<UserScript> scripts = new ArrayList<>(32);
        for (int i = 0; i < 32; i++) {
            String h1 = hosts[i % hosts.length];
            String h2 = hosts[(i + 5) % hosts.length];
            scripts.add(UserScript.parse("// ==UserScript==\n// @name S" + i
                    + "\n// @match https://*." + h1 + "/*\n// @match https://" + h2 + "/watch*\n// @exclude https://" + h1 + "/login*\n// ==/UserScript==\n1;"));
        }
        UserScriptMatcher matcher = UserScriptMatcher.compile(scripts);
        String[] urls = {
                "https://www.youtube.com/watch?v=dQw4w9WgXcQ&t=42",
                "https://github.com/UndergroundAlzar/Aiko-Browser/releases",
                "https://news.ycombinator.com/item?id=12345",
                "https://www.bilibili.com/video/BV12345678",
                "https://docs.oracle.com/en/java/javase/21/docs/api/",
                "https://m.weibo.cn/status/123456789"
        };
        int sink = 0;
        for (int w = 0; w < 5_000; w++) {
            String u = urls[w % urls.length];
            java.net.URI uri = UserScript.address(u);
            for (UserScript s : scripts) if (s.matches(uri)) sink++;
            sink += matcher.matchUncached(u).size() + matcher.match(u).size();
        }
        int legOps = 30_000;
        long t0 = System.nanoTime();
        for (int w = 0; w < legOps; w++) {
            java.net.URI uri = UserScript.address(urls[w % urls.length]);
            for (UserScript s : scripts) if (s.matches(uri)) sink++;
        }
        double legacyNs = (System.nanoTime() - t0) / (double) legOps;
        long t1 = System.nanoTime();
        for (int w = 0; w < legOps * 2; w++) sink += matcher.matchUncached(urls[w % urls.length]).size();
        double uncachedNs = (System.nanoTime() - t1) / (double) (legOps * 2);
        long t2 = System.nanoTime();
        for (int w = 0; w < legOps * 20; w++) sink += matcher.match(urls[w % urls.length]).size();
        double hotNs = (System.nanoTime() - t2) / (double) (legOps * 20);
        System.out.printf(Locale.ROOT,
                "BENCH_USERSCRIPT_32 legacy_ns=%.1f indexed_ns=%.1f (%.1fx) hot_ns=%.2f (%.1fx) sink=%d%n",
                legacyNs, uncachedNs, legacyNs / Math.max(0.1, uncachedNs), hotNs, legacyNs / Math.max(0.1, hotNs), sink);
    }

    private static void benchCommandPaletteIndex() {
        String[] hosts = {"youtube.com", "github.com", "bilibili.com", "x.com", "reddit.com", "zhihu.com", "weibo.cn", "wikipedia.org",
                "baidu.com", "google.com", "taobao.com", "jd.com", "v2ex.com", "linux.do", "pixiv.net", "twitch.tv"};
        String[] topics = {"Rust Compiler", "Kotlin Coroutines", "Linux Kernel", "Shader Pipeline", "React Hooks",
                "Quantum Physics", "Music Theory", "Coffee Brewing", "Android WebView", "Docker Compose",
                "SQLite BTree", "Git Internals", "TypeScript Types", "Vulkan Raytracing", "Python Async", "Go Channels"};
        List<CommandPalette.Item> items = new ArrayList<>(1000);
        for (int i = 0; i < 1000; i++) {
            items.add(new CommandPalette.Item(
                    i < 30 ? CommandPalette.Kind.TAB : (i < 60 ? CommandPalette.Kind.ACTION : CommandPalette.Kind.HISTORY),
                    topics[i % topics.length] + " Notes #" + i,
                    "https://www." + hosts[i % hosts.length] + "/post/" + i + "/" + topics[i % topics.length].toLowerCase(Locale.ROOT).replace(' ', '-'),
                    "p", null, null, i));
        }
        CommandPalette.Index idx = CommandPalette.index(items);
        String[] queries = {"gh", "vulkan", "yt watch", "sqlite btree", "bili", "download"};
        int sink = 0;
        for (int w = 0; w < 2_000; w++) {
            String q = queries[w % queries.length];
            sink += CommandPalette.rank(items, q, 24).size() + idx.searchUncached(q, 24).size() + idx.search(q, 24).size();
        }
        int ops = 10_000;
        long t0 = System.nanoTime();
        for (int w = 0; w < ops; w++) sink += CommandPalette.rank(items, queries[w % queries.length], 24).size();
        double rankUs = (System.nanoTime() - t0) / (ops * 1000.0);
        long t1 = System.nanoTime();
        for (int w = 0; w < ops; w++) sink += idx.searchUncached(queries[w % queries.length], 24).size();
        double idxUs = (System.nanoTime() - t1) / (ops * 1000.0);
        long t2 = System.nanoTime();
        for (int w = 0; w < ops * 50; w++) sink += idx.search(queries[w % queries.length], 24).size();
        double hotNs = (System.nanoTime() - t2) / (double) (ops * 50);
        System.out.printf(Locale.ROOT,
                "BENCH_PALETTE_1000 rank_us=%.2f index_us=%.2f hot_ns=%.2f (%.0fx vs rank) sink=%d%n",
                rankUs, idxUs, hotNs, (rankUs * 1000.0) / Math.max(0.1, hotNs), sink);
    }

    private static void benchBrowserLibrarySearch() {
        MemPrefs prefs = new MemPrefs();
        BrowserLibrary lib = new BrowserLibrary(prefs);
        for (int i = 0; i < 500; i++) {
            lib.addBookmark("https://docs" + i + ".example.org/guides/android/perf-" + i,
                    "Android WebView Performance Guide #" + i + " — Aiko Docs");
        }
        for (int i = 0; i < 160; i++) {
            lib.visit("https://blog" + i + ".dev.io/post/browser-engine-" + i,
                    "Browser Engine Deep Dive Episode " + i);
        }
        List<BrowserLibrary.Entry> bmList = lib.pages(true);
        List<BrowserLibrary.Entry> hiList = lib.pages(false);
        String[] queries = {"aiko 499", "engine 150", "nonexistentxyz", "webview guide 42", "github"};
        int sink = 0;
        for (int w = 0; w < 2_000; w++) {
            String q = queries[w % queries.length];
            List<BrowserLibrary.Entry> r1 = legacySearch(bmList, hiList, q, 10);
            List<BrowserLibrary.Entry> r2 = lib.search(q, 10);
            if (r1.size() != r2.size()) throw new AssertionError("Search size mismatch for " + q);
            sink += r2.size();
        }
        int ops = 20_000;
        long t0 = System.nanoTime();
        for (int i = 0; i < ops; i++) sink += legacySearch(bmList, hiList, queries[i % queries.length], 10).size();
        double legacyUs = (System.nanoTime() - t0) / 1000.0 / ops;

        long t1 = System.nanoTime();
        for (int i = 0; i < ops; i++) sink += lib.search(queries[i % queries.length], 10).size();
        double fastUs = (System.nanoTime() - t1) / 1000.0 / ops;
        System.out.printf(Locale.ROOT,
                "BENCH_LIBRARY_SEARCH legacy_us=%.2f hyperion_us=%.2f speedup=%.1fx sink=%d%n",
                legacyUs, fastUs, legacyUs / Math.max(0.01, fastUs), sink);
    }

    private static List<BrowserLibrary.Entry> legacySearch(List<BrowserLibrary.Entry> bSnap,
                                                           List<BrowserLibrary.Entry> hSnap,
                                                           String query, int limit) {
        String trimmed = query == null ? "" : query.trim().toLowerCase(Locale.ROOT);
        String[] terms = trimmed.isEmpty() ? new String[0] : trimmed.split("\\s+");
        ArrayList<BrowserLibrary.Entry> bCopy = new ArrayList<>(bSnap);
        ArrayList<BrowserLibrary.Entry> hCopy = new ArrayList<>(hSnap);
        ArrayList<BrowserLibrary.Entry> out = new ArrayList<>(Math.min(limit, 16));
        HashSet<String> seen = new HashSet<>();
        for (BrowserLibrary.Entry e : bCopy) {
            if (out.size() >= limit) break;
            if (seen.contains(e.url)) continue;
            String lt = e.title.toLowerCase(Locale.ROOT);
            String lu = e.url.toLowerCase(Locale.ROOT);
            boolean ok = true;
            for (String t : terms) if (!lt.contains(t) && !lu.contains(t)) { ok = false; break; }
            if (ok) { seen.add(e.url); out.add(e); }
        }
        for (BrowserLibrary.Entry e : hCopy) {
            if (out.size() >= limit) break;
            if (seen.contains(e.url)) continue;
            String lt = e.title.toLowerCase(Locale.ROOT);
            String lu = e.url.toLowerCase(Locale.ROOT);
            boolean ok = true;
            for (String t : terms) if (!lt.contains(t) && !lu.contains(t)) { ok = false; break; }
            if (ok) { seen.add(e.url); out.add(e); }
        }
        return out;
    }

    private static void benchQrEngine() {
        String[] payloads = {
                "https://github.com/UndergroundAlzar/Aiko-Browser/releases/tag/v0.6.0",
                "Aiko Browser v0.6.0 Hyperion — 极速双语浏览器 https://aikobrowser.app/?mode=hyperion&lang=zh-CN"
        };
        int sink = 0;
        for (int w = 0; w < 500; w++) {
            for (String p : payloads) sink += QrEngine.encodeMatrix(p).length;
        }
        int ops = 4_000;
        long t0 = System.nanoTime();
        for (int i = 0; i < ops; i++) sink += QrEngine.encodeMatrix(payloads[i & 1]).length;
        double us = (System.nanoTime() - t0) / 1000.0 / ops;
        System.out.printf(Locale.ROOT, "BENCH_QR_ENCODE_MATRIX mean_us=%.1f ops=%d sink=%d%n", us, ops, sink);
    }

    private static final class MemPrefs implements SharedPreferences {
        private final Map<String, Object> map = new HashMap<>();
        public Map<String, ?> getAll() { return new HashMap<>(map); }
        public String getString(String k, String d) { Object v = map.get(k); return v instanceof String ? (String) v : d; }
        public Set<String> getStringSet(String k, Set<String> d) { return d; }
        public int getInt(String k, int d) { return d; }
        public long getLong(String k, long d) { return d; }
        public float getFloat(String k, float d) { return d; }
        public boolean getBoolean(String k, boolean d) { return d; }
        public boolean contains(String k) { return map.containsKey(k); }
        public Editor edit() {
            return new Editor() {
                public Editor putString(String k, String v) { map.put(k, v); return this; }
                public Editor putStringSet(String k, Set<String> v) { return this; }
                public Editor putInt(String k, int v) { return this; }
                public Editor putLong(String k, long v) { return this; }
                public Editor putFloat(String k, float v) { return this; }
                public Editor putBoolean(String k, boolean v) { return this; }
                public Editor remove(String k) { map.remove(k); return this; }
                public Editor clear() { map.clear(); return this; }
                public boolean commit() { return true; }
                public void apply() {}
            };
        }
        public void registerOnSharedPreferenceChangeListener(OnSharedPreferenceChangeListener l) {}
        public void unregisterOnSharedPreferenceChangeListener(OnSharedPreferenceChangeListener l) {}
    }
}
