package app.aikobrowser;

import android.content.SharedPreferences;

import java.io.*;
import java.net.URI;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * Aiko Browser v0.7.0 — Property-Based Testing (PBT) + Shrinking + Formal Invariant Verifier.
 *
 * Turns every fixed historical bug (v0.1.7 -> v0.7.0) AND every newly discovered counterexample
 * into a universally quantified mathematical property checked over tens of thousands of
 * deterministic pseudo-random + adversarial boundary inputs.
 */
public final class PropertyAndInvariantSuite {
    private static final long SEED = 0xA1C0_2026_0600L;
    private static long totalChecks = 0;
    private static int totalProperties = 0;

    /** Deterministic SplitMix64 generator for reproducible PBT runs. */
    static final class Rng {
        private long state;
        Rng(long seed) { this.state = seed; }
        long nextLong() {
            long z = (state += 0x9e3779b97f4a7c15L);
            z = (z ^ (z >>> 30)) * 0xbf58476d1ce4e5b9L;
            z = (z ^ (z >>> 27)) * 0x94d049bb133111ebL;
            return z ^ (z >>> 31);
        }
        int nextInt(int bound) { return (int) Long.remainderUnsigned(nextLong(), bound); }
        int nextInt(int lo, int hi) { return lo + nextInt(hi - lo + 1); }
        boolean nextBool() { return (nextLong() & 1L) != 0; }
        float nextFloat() { return (nextLong() >>> 40) * (1.0f / (1L << 24)); }
        <T> T pick(T[] arr) { return arr[nextInt(arr.length)]; }
        String asciiString(String alphabet, int minLen, int maxLen) {
            int n = nextInt(minLen, maxLen);
            StringBuilder sb = new StringBuilder(n);
            for (int i = 0; i < n; i++) sb.append(alphabet.charAt(nextInt(alphabet.length())));
            return sb.toString();
        }
    }

    @FunctionalInterface
    interface PropertyBody<T> {
        void verify(T sample) throws Exception;
    }

    private static <T> void forAll(String id, int trials, Function<Rng, T> gen,
                                   Function<T, List<T>> shrinker, PropertyBody<T> body) throws Exception {
        Rng rng = new Rng(SEED ^ id.hashCode() * 0x9e3779b97f4a7c15L);
        for (int i = 0; i < trials; i++) {
            T sample = gen.apply(rng);
            try {
                body.verify(sample);
                totalChecks++;
            } catch (Throwable failure) {
                T minimal = sample;
                Throwable minFailure = failure;
                if (shrinker != null) {
                    boolean improved = true;
                    int steps = 0;
                    while (improved && steps < 64) {
                        improved = false;
                        for (T cand : shrinker.apply(minimal)) {
                            try {
                                body.verify(cand);
                            } catch (Throwable t) {
                                minimal = cand;
                                minFailure = t;
                                improved = true;
                                steps++;
                                break;
                            }
                        }
                    }
                }
                throw new AssertionError("PROPERTY FAILED [" + id + "] on trial " + i
                        + " (minimal counterexample=" + minimal + "): " + minFailure, minFailure);
            }
        }
        totalProperties++;
        System.out.printf(Locale.ROOT, "PASS %-44s (%d trials)%n", id, trials);
    }

    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError(msg);
    }

    private static List<String> shrinkString(String s) {
        if (s == null || s.isEmpty()) return Collections.emptyList();
        ArrayList<String> out = new ArrayList<>();
        if (s.length() > 1) {
            out.add(s.substring(0, s.length() / 2));
            out.add(s.substring(s.length() / 2));
            out.add(s.substring(0, s.length() - 1));
            out.add(s.substring(1));
        } else {
            out.add("");
        }
        return out;
    }

    public static void main(String[] args) throws Exception {
        System.out.println("=== AIKO BROWSER v0.7.0 PROPERTY & INVARIANT VERIFIER ===");
        prop01_HttpUrlUtilBiconditional();
        prop02_UrlCleanerIdempotenceAndPreservation();
        prop03_FilterRulesCacheEquivalenceAndFixes();
        prop04_FilterRulesBadfilterAndCosmeticSafety();
        prop05_FilterRulesSiteKeyIdempotence();
        prop06_FilterRulesBinaryV2RoundTrip();
        prop07_SiteFilterServiceWorkerSafety();
        prop08_DownloadQueueStateMachineAndRecovery();
        prop09_DownloadRecordPhaseValidation();
        prop10_ScrollPositionsMonotonicAndIsolation();
        prop11_GestureChromeLayoutSafety();
        prop12_AikoThemeWcagContrast();
        prop13_MenuConfigPartitionAndBounds();
        prop14_UserScriptSemverStrictWeakOrder();
        prop15_UserScriptExcludeAndCodeHostGuard();
        prop16_DisplayModeResolutionAndHdrInvariants();
        prop17_QrEngineGaloisFieldAndRsSyndromes();
        prop18_BackupManagerSecretNonLeakAndEnvelopeTamper();
        prop19_BrowserLibraryRoundTripAndSearchEquivalence();
        prop20_BabelDelimiterAndConfigClamping();
        prop21_CommandPaletteFuzzyRankingInvariants();
        prop22_SessionVaultRoundTripAndBounds();
        prop23_BrowserTelemetryCountersAndSelfBench();
        prop24_PageDigestStatsAndTocSafety();
        prop25_UserScriptMatcherEquivalenceToLinearUriScan();
        prop26_FilterRulesWuManberAndRuleBucketEquivalence();
        prop27_CommandPaletteInvertedIndexEquivalence();
        prop28_HttpUrlUtilAndUrlCleanerAdversarialLongAndCase();
        prop29_DownloadConcurrencyDefault16AndSegmentPartition();
        prop30_BabelEngineConcurrentCacheKeyDeterminism();
        System.out.printf(Locale.ROOT,
                "=== ALL %d PROPERTIES VERIFIED (%d randomized/adversarial checks, 0 counterexamples) ===%n",
                totalProperties, totalChecks);
    }

    // PROP-01 (BUG-21): isHttp(u) <=> !extractHost(u).isEmpty() AND (isHttp && https) <=> !extractOrigin.isEmpty()
    private static void prop01_HttpUrlUtilBiconditional() throws Exception {
        String[] schemes = {"http://", "https://", "HTTP://", "HTTPS://", "ftp://", "javascript:", "file://", ""};
        String[] hosts = {"example.com", "sub.EXAMPLE.org", "127.0.0.1", "[::1]", "[2001:db8::1]",
                "a..b.com", ".", "..", "", "\u0080.com", "\uff00.com", "中文.中国", "a-b_c.test", "host."};
        String[] ports = {"", ":", ":0", ":1", ":80", ":443", ":8080", ":65535", ":65536", ":99999", ":abc"};
        String[] paths = {"", "/", "/a/b?x=1#f", "?q=1", "#top", "/\u0001bad"};
        forAll("PROP-01 HttpUrlUtil biconditional", 4000,
                r -> r.pick(schemes) + r.pick(hosts) + r.pick(ports) + r.pick(paths),
                PropertyAndInvariantSuite::shrinkString,
                u -> {
                    boolean isHttp = HttpUrlUtil.isHttp(u);
                    String host = HttpUrlUtil.extractHost(u);
                    String origin = HttpUrlUtil.extractOrigin(u);
                    boolean https = u.regionMatches(true, 0, "https://", 0, 8);
                    check(isHttp == !host.isEmpty(),
                            "isHttp(" + u + ")=" + isHttp + " vs extractHost='" + host + "'");
                    check((isHttp && https) == !origin.isEmpty(),
                            "https isHttp(" + u + ")=" + (isHttp && https) + " vs extractOrigin='" + origin + "'");
                    if (!host.isEmpty()) {
                        check(host.equals(HttpUrlUtil.extractHost("https://" + host + "/")),
                                "extractHost not idempotent for " + host);
                    }
                    if (!origin.isEmpty()) {
                        check(origin.equals(HttpUrlUtil.extractOrigin(origin + "/path?a=1#b")),
                                "extractOrigin not idempotent for " + origin);
                    }
                });
    }

    // PROP-02 (BUG-15): UrlCleaner idempotence, fragment preservation, tracking removal, functional preservation
    private static void prop02_UrlCleanerIdempotenceAndPreservation() throws Exception {
        String[] trackers = {"utm_source", "UTM_MEDIUM", "fbclid", "gclid", "spm", "spm_id_from",
                "vd_source", "share_source", "hsa_cam", "_ga", "si", "bd_vid"};
        String[] keepKeys = {"id", "page", "q", "v", "lang", "tab", "sort", "p", "t"};
        forAll("PROP-02 UrlCleaner idempotence & preservation", 3000, r -> {
            int count = r.nextInt(0, 7);
            StringBuilder sb = new StringBuilder("https://example.com/item");
            if (count > 0) {
                sb.append('?');
                for (int i = 0; i < count; i++) {
                    if (i > 0) sb.append('&');
                    if (r.nextBool()) {
                        sb.append(r.pick(trackers)).append('=').append(r.asciiString("abc123%20", 1, 6));
                    } else {
                        sb.append(r.pick(keepKeys)).append('=').append(r.asciiString("xyz789%2F", 1, 6));
                    }
                }
            }
            if (r.nextBool()) sb.append("#sec_").append(r.asciiString("0123ab", 1, 5)).append("?utm_source=keep");
            return sb.toString();
        }, null, u -> {
            String c1 = UrlCleaner.clean(u);
            String c2 = UrlCleaner.clean(c1);
            check(c1.equals(c2), "UrlCleaner not idempotent: " + u + " -> " + c1 + " -> " + c2);
            check(HttpUrlUtil.isHttp(c1), "Cleaned URL invalid: " + c1);
            int hOrig = u.indexOf('#');
            int hClean = c1.indexOf('#');
            if (hOrig >= 0) {
                check(hClean >= 0 && u.substring(hOrig).equals(c1.substring(hClean)),
                        "Fragment mutated: " + u + " -> " + c1);
            }
            int qClean = c1.indexOf('?');
            int end = hClean >= 0 ? hClean : c1.length();
            if (qClean >= 0 && qClean < end) {
                String q = c1.substring(qClean + 1, end);
                for (String seg : q.split("&")) {
                    int eq = seg.indexOf('=');
                    String k = (eq >= 0 ? seg.substring(0, eq) : seg).toLowerCase(Locale.ROOT);
                    check(!k.startsWith("utm_") && !k.startsWith("hsa_") && !k.equals("fbclid") && !k.equals("gclid"),
                            "Tracker survived cleaning: " + k + " in " + c1);
                }
            }
        });
    }

    // PROP-03 (BUG-19, BUG-20, port-anchored, >4096 URL bypass, cache==uncached equivalence)
    private static void prop03_FilterRulesCacheEquivalenceAndFixes() throws Exception {
        FilterRules.Builder b = new FilterRules.Builder();
        b.suffixes(new StringReader("com\norg\nco.uk\n*.ck\n!www.ck\n"));
        b.read(new StringReader(
                "||ads.example.com^\n"
                + "||port.example.com:8080/ad.js\n"
                + "||tracker.org^$third-party\n"
                + "@@||tracker.org/ok.js\n"
                + "/telemetry/pixel.gif\n"
                + "@@/telemetry/pixel.gif?safe=1\n"
                + "||dup.example.com^$domain=a.com,domain=b.com\n"
                + "example.com##.ad-banner\n"
                + "example.com#@#.ad-banner\n"
                + "news.org##.promo-box\n"), "prop");
        FilterRules fr = b.build();

        // Port-anchored rule MUST block :8080/ad.js and MUST NOT block :9090/ad.js
        check(fr.blocks("site.org", "site.org", "port.example.com", "https://port.example.com:8080/ad.js", 1, "cross-site"),
                "Port-anchored rule missed matching port :8080");
        check(!fr.blocks("site.org", "site.org", "port.example.com", "https://port.example.com:9090/ad.js", 1, "cross-site"),
                "Port-anchored rule falsely blocked :9090");
        // Duplicate domain= option rejected (not silently dropping first domain)
        check(!fr.blocks("b.com", "b.com", "dup.example.com", "https://dup.example.com/x", 1, "cross-site"),
                "Duplicate domain= option should be rejected");

        // >4096-char URLs MUST NOT bypass host-anchored blocking
        forAll("PROP-03a >4096 URL never bypasses host block", 200,
                r -> {
                    int pad = r.nextInt(4100, 6000);
                    StringBuilder sb = new StringBuilder("https://ads.example.com/t.js?p=");
                    for (int i = 0; i < pad; i++) sb.append((char) ('a' + r.nextInt(26)));
                    return sb.toString();
                }, null,
                longUrl -> check(fr.blocks("news.org", "news.org", "ads.example.com", longUrl, 1, "cross-site"),
                        "Long URL bypassed ||ads.example.com^ (len=" + longUrl.length() + ")"));

        // Cache === Uncached equivalence across randomized requests
        String[] hosts = {"ads.example.com", "port.example.com", "tracker.org", "news.org", "example.com", "sub.www.ck"};
        String[] paths = {"/ad.js", "/ok.js", "/telemetry/pixel.gif", "/telemetry/pixel.gif?safe=1", "/app.js", ":8080/ad.js"};
        String[] fSites = {"same-origin", "same-site", "cross-site", null};
        forAll("PROP-03b FilterRules cached == uncached", 3000,
                r -> new Object[]{r.pick(hosts), r.pick(hosts), r.pick(paths), r.nextInt(0, 128), r.pick(fSites)},
                null,
                arr -> {
                    String top = (String) arr[0];
                    String host = (String) arr[1];
                    String p = (String) arr[2];
                    int type = (Integer) arr[3];
                    String fs = (String) arr[4];
                    String url = "https://" + host + p;
                    String tk = fr.siteKey(top);
                    check(Objects.equals(tk, fr.computeSiteKeyUncached(top)), "siteKey cache mismatch");
                    FilterRules.Rule r1 = fr.blockingRule(top, tk, host, url, type, fs);
                    FilterRules.Rule r2 = fr.blockingRuleUncached(top, tk, host, url, type, fs);
                    check((r1 == null) == (r2 == null), "blockingRule cache mismatch for " + url);
                    check(fr.cssForSiteOnly(host).equals(fr.computeCssForSiteUncached(host)), "css cache mismatch");
                });
    }

    // PROP-04 (BUG-13): badfilter order symmetry & cosmetic sanitization against injection
    private static void prop04_FilterRulesBadfilterAndCosmeticSafety() throws Exception {
        String[] domains = {"ads1.test", "track2.org", "cdn.evil.net", "promo.site.co"};
        forAll("PROP-04a badfilter order-independence", 400,
                r -> {
                    String dom = r.pick(domains);
                    boolean isFrag = r.nextBool();
                    String rule = isFrag ? ("/ad_" + r.asciiString("abcdef0123", 6, 12) + ".js") : ("||" + dom + "^");
                    return new String[]{dom, rule};
                }, null,
                pair -> {
                    String dom = pair[0], rule = pair[1];
                    String bf = rule + "$badfilter";
                    FilterRules.Builder b1 = new FilterRules.Builder();
                    b1.read(new StringReader(rule + "\n" + bf + "\n"), "s");
                    FilterRules f1 = b1.build();
                    FilterRules.Builder b2 = new FilterRules.Builder();
                    b2.read(new StringReader(bf + "\n" + rule + "\n"), "s");
                    FilterRules f2 = b2.build();
                    String url = "https://" + dom + (rule.startsWith("/") ? rule : "/x.js");
                    check(!f1.blocks("top.com", "top.com", dom, url, 1, "cross-site"), "rule-then-bf still blocked");
                    check(!f2.blocks("top.com", "top.com", dom, url, 1, "cross-site"), "bf-then-rule still blocked");
                    check(f1.networkCount == 0 && f2.networkCount == 0, "badfilter left residual count");
                });

        String[] unsafePayloads = {
                "a{color:red}", "div}body{display:none", ".x;color:red", "@import url(x)",
                ".x\\20y", "</style><script>alert(1)</script>", "div:has-text(ad)", "div:xpath(//a)",
                "div:style(color:red)", "div:remove()", "div:upward(2)", "div:matches-css(a)"
        };
        forAll("PROP-04b cosmetic XSS/CSS injection guard", 500,
                r -> "example.com##" + r.pick(unsafePayloads) + r.asciiString("abc", 0, 4),
                null,
                line -> {
                    FilterRules.Builder b = new FilterRules.Builder();
                    b.read(new StringReader(line + "\n"), "u");
                    FilterRules f = b.build();
                    check(f.cosmeticCount == 0 && f.css("example.com", "https://example.com/").isEmpty(),
                            "Unsafe cosmetic accepted: " + line);
                });
    }

    // PROP-05 (BUG-23): siteKey idempotence
    private static void prop05_FilterRulesSiteKeyIdempotence() throws Exception {
        FilterRules.Builder b = new FilterRules.Builder();
        b.suffixes(new StringReader("com\nnet\norg\nco.uk\ncom.cn\n*.ck\n!www.ck\n"));
        FilterRules fr = b.build();
        String[] labels = {"a", "www", "sub", "api", "cdn", "foo", "bar", "co", "uk", "com", "cn", "ck"};
        forAll("PROP-05 siteKey idempotence", 3000,
                r -> {
                    int parts = r.nextInt(1, 5);
                    StringBuilder sb = new StringBuilder();
                    for (int i = 0; i < parts; i++) {
                        if (i > 0) sb.append('.');
                        sb.append(r.pick(labels));
                    }
                    return sb.toString();
                }, null,
                host -> {
                    String k1 = fr.siteKey(host);
                    String k2 = fr.siteKey(k1);
                    check(Objects.equals(k1, k2), "siteKey not idempotent: " + host + " -> " + k1 + " -> " + k2);
                });
    }

    // PROP-06: Binary cache v2 round-trip equivalence on randomized rule sets
    private static void prop06_FilterRulesBinaryV2RoundTrip() throws Exception {
        forAll("PROP-06 FilterRules binary v2 round-trip", 150,
                r -> {
                    StringBuilder sb = new StringBuilder();
                    int n = r.nextInt(5, 40);
                    for (int i = 0; i < n; i++) {
                        String d = "h" + r.nextInt(1, 15) + ".example.com";
                        int kind = r.nextInt(5);
                        if (kind == 0) sb.append("||").append(d).append("^\n");
                        else if (kind == 1) sb.append("||").append(d).append("/ad").append(i).append(".js$script\n");
                        else if (kind == 2) sb.append("@@||").append(d).append("/ok").append(i).append(".js\n");
                        else if (kind == 3) sb.append("/frag_").append(r.asciiString("abcdef", 6, 10)).append(".gif\n");
                        else sb.append(d).append("##.banner-").append(i).append("\n");
                    }
                    return sb.toString();
                }, null,
                text -> {
                    FilterRules.Builder b = new FilterRules.Builder();
                    b.suffixes(new StringReader("com\n"));
                    b.read(new StringReader(text), "rnd");
                    FilterRules f1 = b.build();
                    ByteArrayOutputStream bos = new ByteArrayOutputStream();
                    f1.writeBinary(new DataOutputStream(bos));
                    FilterRules f2 = FilterRules.readBinary(new DataInputStream(new ByteArrayInputStream(bos.toByteArray())));
                    check(f1.networkCount == f2.networkCount && f1.cosmeticCount == f2.cosmeticCount,
                            "Counts differ after binary v2 round-trip");
                    for (int i = 1; i <= 15; i++) {
                        String d = "h" + i + ".example.com";
                        String u1 = "https://" + d + "/ad" + i + ".js";
                        check(f1.blocks("top.com", "top.com", d, u1, 1, "cross-site")
                                == f2.blocks("top.com", "top.com", d, u1, 1, "cross-site"),
                                "Block decision differs after binary v2 round-trip");
                        check(f1.css(d, u1).equals(f2.css(d, u1)), "CSS differs after binary v2 round-trip");
                    }
                });
    }

    // PROP-07 (BUG-07): Service Worker unknown source always allowed, origin-only with page exception allowed
    private static void prop07_SiteFilterServiceWorkerSafety() throws Exception {
        FilterRules.Builder b = new FilterRules.Builder();
        b.suffixes(new StringReader("com\n"));
        b.read(new StringReader("||tracker.com^\n@@||exempt.com/private/$document\n"), "sw");
        FilterRules fr = b.build();
        forAll("PROP-07 ServiceWorker origin-only & missing-source", 500,
                r -> r.asciiString("abcde0123", 3, 12), null,
                path -> {
                    // Missing source headers -> workerSource is null
                    Map<String, String> empty = Collections.singletonMap("Accept", "*/*");
                    check(SiteFilter.workerSource(empty) == null, "Expected null workerSource without Referer/Origin");
                    // Origin-only on site with path page exception -> conservatively allow
                    boolean blocked = SiteFilter.workerMatch(fr, "https://exempt.com/", "exempt.com",
                            "tracker.com", "https://tracker.com/" + path, "/" + path,
                            Collections.singletonMap("Origin", "https://exempt.com"));
                    check(!blocked, "Origin-only SW request on exempt.com must not block");
                    // Regular site without page exception -> must block tracker
                    boolean blockedNormal = SiteFilter.workerMatch(fr, "https://normal.com/page", "normal.com",
                            "tracker.com", "https://tracker.com/" + path, "/" + path,
                            Collections.singletonMap("Referer", "https://normal.com/page"));
                    check(blockedNormal, "SW request on normal.com should block tracker.com");
                });
    }

    // PROP-08 (BUG-01, BUG-03, BUG-04, BUG-23): DownloadQueue state machine, offline retry, persistence & invariants
    private static void prop08_DownloadQueueStateMachineAndRecovery() throws Exception {
        forAll("PROP-08 DownloadQueue invariants & recovery", 120,
                r -> r.nextLong(), null,
                seed -> {
                    Rng r = new Rng(seed);
                    File dir = Files.createTempDirectory("aiko-pbt-dq-").toFile();
                    try {
                        DownloadQueue q = new DownloadQueue(dir);
                        // Invariant: empty queue => !running even after setRunning(true)
                        q.setRunning(true);
                        check(!q.running() && q.pending().isEmpty(), "Empty queue must never be running");

                        // Invariant: enqueue rejects non-TRANSFERRING phases
                        DownloadRecord badComp = new DownloadRecord(new URL("https://ex.com/f.bin"), "f.bin", "UA", 4)
                                .publication(DownloadRecord.COMPLETE, "content://media/external/downloads/1", 10L);
                        boolean rejected = false;
                        try { q.enqueue(badComp); } catch (IOException ok) { rejected = true; }
                        check(rejected, "enqueue must reject COMPLETE phase");

                        // Random sequence of enqueues (including duplicate URLs), staging, publishing, drops, reloads
                        int ops = r.nextInt(4, 14);
                        for (int step = 0; step < ops; step++) {
                            int act = r.nextInt(6);
                            if (act < 3) {
                                String urlStr = "https://ex.com/file_" + r.nextInt(0, 3) + ".bin";
                                q.enqueue(new DownloadRecord(new URL(urlStr), "f" + step + ".bin", "UA", r.nextInt(1, 16)));
                            } else if (act == 3 && q.pending().size() > 1) {
                                String dropId = q.pending().get(r.nextInt(1, q.pending().size() - 1)).id;
                                check(q.dropWaiting(dropId), "dropWaiting should succeed");
                            } else if (act == 4 && q.head() != null && q.head().record.phase == DownloadRecord.TRANSFERRING) {
                                DownloadQueue.Entry head = q.head();
                                byte[] body = new byte[r.nextInt(1, 64)];
                                Files.write(head.part(dir).toPath(), body);
                                q.staged(head.id, body.length);
                                q.publishing(head.id, "content://media/external/downloads/" + step, body.length);
                                if (r.nextBool()) q.complete(head.id);
                            } else if (act == 5 && q.head() != null) {
                                q.cancelHead(q.head().id);
                            }
                            // Check invariants after EVERY step
                            if (q.pending().isEmpty()) check(!q.running(), "Empty pending but running=true");
                            Set<String> ids = new HashSet<>();
                            for (int i = 0; i < q.pending().size(); i++) {
                                DownloadQueue.Entry e = q.pending().get(i);
                                check(ids.add(e.id), "Duplicate ID in pending");
                                if (i > 0) check(e.record.phase == DownloadRecord.TRANSFERRING, "Non-head must be TRANSFERRING");
                            }
                            for (DownloadQueue.Entry e : q.history()) {
                                check(ids.add(e.id), "ID collision between pending and history");
                                check(e.record.phase == DownloadRecord.COMPLETE, "History item must be COMPLETE");
                            }
                            check(q.history().size() <= 30, "History exceeded 30");
                        }
                        // Reload isomorphism check
                        int pSize = q.pending().size(), hSize = q.history().size();
                        boolean runBefore = q.running();
                        DownloadQueue reloaded = new DownloadQueue(dir);
                        check(reloaded.pending().size() == pSize && reloaded.history().size() == hSize
                                && reloaded.running() == runBefore, "Reload mismatch");
                    } finally {
                        File[] fs = dir.listFiles();
                        if (fs != null) for (File f : fs) f.delete();
                        dir.delete();
                    }
                });
    }

    // PROP-09 (BUG-02): DownloadRecord phase/output/size validation
    private static void prop09_DownloadRecordPhaseValidation() throws Exception {
        forAll("PROP-09 DownloadRecord round-trip", 500,
                r -> new Object[]{r.nextInt(1, RangeDownload.MAX_LANES), r.nextInt(0, 3), r.nextInt(0, 100000)},
                null,
                arr -> {
                    int lanes = (Integer) arr[0], phase = (Integer) arr[1], size = (Integer) arr[2];
                    DownloadRecord base = new DownloadRecord(new URL("https://cdn.test/a.zip"), "a.zip", "UA", lanes);
                    DownloadRecord rec;
                    if (phase == DownloadRecord.TRANSFERRING) rec = base;
                    else if (phase == DownloadRecord.STAGED) rec = base.publication(DownloadRecord.STAGED, "", size);
                    else rec = base.publication(phase, "content://media/external/downloads/" + size, size);
                    ByteArrayOutputStream bos = new ByteArrayOutputStream();
                    rec.writeTo(new DataOutputStream(bos));
                    DownloadRecord back = DownloadRecord.readFrom(new DataInputStream(new ByteArrayInputStream(bos.toByteArray())));
                    check(back.phase == rec.phase && back.size == rec.size && back.lanes == rec.lanes
                            && back.output.equals(rec.output), "DownloadRecord round-trip mismatch");
                });
    }

    // PROP-10 (BUG-08): ScrollPositions bounds, monotonicity, URL-index isolation, discardForward
    private static void prop10_ScrollPositionsMonotonicAndIsolation() throws Exception {
        forAll("PROP-10 ScrollPositions arithmetic & stack", 3000,
                r -> new int[]{r.nextInt(-1000, 100000), r.nextInt(-1000, 100000), r.nextInt(-100, 200)},
                null,
                a -> {
                    int o1 = a[0], o2 = Math.max(o1, a[1]), range = a[2] <= 0 ? a[2] : a[2] * 50;
                    int p1 = ScrollPositions.percent(o1, range);
                    int p2 = ScrollPositions.percent(o2, range);
                    check(p1 >= 0 && p1 <= 100 && p2 >= 0 && p2 <= 100, "percent out of [0,100]");
                    check(p1 <= p2, "percent non-monotonic: p(" + o1 + ")=" + p1 + " > p(" + o2 + ")=" + p2 + " range=" + range);
                    int off = ScrollPositions.offset(a[2], range);
                    check(off >= 0 && off <= Math.max(0, range), "offset out of [0,max(0,range)]");
                });
        // Stack isolation + discardForward
        forAll("PROP-10b ScrollPositions stack isolation", 500, r -> r.nextInt(1, 20), null, pivot -> {
            ScrollPositions sp = new ScrollPositions();
            for (int i = 0; i <= 20; i++) sp.remember(i, "https://same.url/", i * 10, i * 100);
            sp.discardForward(pivot);
            for (int i = 0; i <= 20; i++) {
                ScrollPositions.Position pos = sp.get(i, "https://same.url/");
                if (i > pivot) check(pos == null, "Forward entry survived discardForward at " + i);
                else check(pos != null && pos.y == i * 100, "Entry lost/corrupted at " + i);
            }
        });
    }

    // PROP-11 (BUG-09): GestureChrome 8-state layout geometry invariants
    private static void prop11_GestureChromeLayoutSafety() throws Exception {
        forAll("PROP-11 GestureChrome 8-state geometry", 4000,
                r -> new int[]{
                        r.nextInt(0, 127), // 7 booleans bitmask
                        r.nextInt(-50, 200), r.nextInt(-50, 1200), r.nextInt(-20, 220), r.nextInt(-10, 40)
                }, null,
                a -> {
                    int bits = a[0];
                    boolean fs = (bits & 1) != 0, home = (bits & 2) != 0, edit = (bits & 4) != 0,
                            find = (bits & 8) != 0, hidden = (bits & 16) != 0, settling = (bits & 32) != 0,
                            legacyIme = (bits & 64) != 0;
                    int nav = a[1], ime = a[2], deckH = a[3], gap = a[4];
                    GestureChrome.ChromeLayout lay = GestureChrome.computeChromeLayout(
                            fs, home, edit, find, hidden, settling, legacyIme, nav, ime, deckH, gap);
                    check(lay.deckPaddingBottom >= 0, "Negative deckPaddingBottom");
                    check(lay.viewportBottomMargin >= 0, "Negative viewportBottomMargin");
                    check(lay.omniboxBottomMargin >= 0, "Negative omniboxBottomMargin");
                    if (fs) {
                        check(!lay.deckVisible && lay.viewportBottomMargin == 0, "Fullscreen must hide deck and 0 margin");
                    } else if (edit) {
                        check(lay.deckVisible && lay.omniboxBottomMargin >= Math.max(0, deckH) + Math.max(0, gap),
                                "Editing omnibox overlap");
                    }
                });
    }

    // PROP-12 (BUG-10): AikoTheme WCAG AA+ contrast across full 24-bit RGB space
    private static void prop12_AikoThemeWcagContrast() throws Exception {
        forAll("PROP-12 AikoTheme WCAG AA+ contrast", 3000,
                r -> new Object[]{0xFF000000 | r.nextInt(0x1000000), r.nextFloat(), r.nextBool()},
                null,
                arr -> {
                    int seed = (Integer) arr[0];
                    float tint = (Float) arr[1];
                    boolean oled = (Boolean) arr[2];
                    AikoTheme.Palette p = AikoTheme.Palette.derive(seed, tint, oled);
                    check(AikoTheme.Palette.contrastRatio(p.accent, p.card) >= 5.5,
                            "accent/card contrast < 5.5 for #" + Integer.toHexString(seed));
                    check(AikoTheme.Palette.contrastRatio(p.accent, p.bg) >= 6.0,
                            "accent/bg contrast < 6.0");
                    check(AikoTheme.Palette.contrastRatio(p.accentCyan, p.card) >= 5.5,
                            "accentCyan/card contrast < 5.5");
                    int ink = AikoTheme.Palette.onAccentInk(p.accent);
                    int other = ink == 0xFF0B0D12 ? 0xFFF3F6FC : 0xFF0B0D12;
                    check(AikoTheme.Palette.contrastRatio(ink, p.accent)
                            >= AikoTheme.Palette.contrastRatio(other, p.accent) - 1e-9,
                            "onAccentInk did not pick higher contrast ink");
                });
    }

    // PROP-13 (BUG-11): MenuConfig partition & [2, 12] bounds under arbitrary random edits
    private static void prop13_MenuConfigPartitionAndBounds() throws Exception {
        MenuConfig.ActionId[] all = MenuConfig.ActionId.values();
        forAll("PROP-13 MenuConfig partition & bounds", 500, r -> r.nextLong(), null, seed -> {
            Rng r = new Rng(seed);
            MenuConfig cfg = new MenuConfig((SharedPreferences) null);
            for (int step = 0; step < 30; step++) {
                int op = r.nextInt(4);
                if (op < 2) cfg.togglePrimary(r.pick(all));
                else if (op == 2) cfg.movePrimary(r.pick(all), r.nextBool() ? 1 : -1);
                else cfg.resetDefaults();

                List<MenuConfig.ActionId> pri = cfg.getPrimaryActions();
                List<MenuConfig.ActionId> sec = cfg.getSecondaryActions();
                check(pri.size() >= 2 && pri.size() <= MenuConfig.MAX_PRIMARY,
                        "Primary size out of [2,12]: " + pri.size());
                Set<MenuConfig.ActionId> union = new HashSet<>(pri);
                check(union.size() == pri.size(), "Duplicate in primary");
                for (MenuConfig.ActionId s : sec) {
                    check(union.add(s), "Overlap or duplicate in secondary: " + s);
                }
                check(union.size() == all.length, "Primary U Secondary != ActionId.values()");
                // Encode/decode round-trip
                check(MenuConfig.decodeIds(MenuConfig.encodeIds(pri)).equals(pri), "MenuConfig JSON round-trip failed");
            }
        });
    }

    // PROP-14 (BUG-22): UserScript.compareVersions Strict Weak Ordering + SemVer 2.0 prerelease order
    private static void prop14_UserScriptSemverStrictWeakOrder() throws Exception {
        check(UserScript.compareVersions("1.0.0-alpha", "1.0.0-alpha.0") < 0,
                "SemVer 2.0: 1.0.0-alpha must be < 1.0.0-alpha.0");
        check(UserScript.compareVersions("1.0.0-1", "1.0.0-alpha") < 0,
                "SemVer 2.0: numeric prerelease < alphanumeric");
        String[] tokens = {"0", "1", "2", "10", "01", "a", "A", "alpha", "beta", "rc", "1a", "0a", "2a", "00", "\uFF11"};
        Function<Rng, String> verGen = r -> {
            StringBuilder sb = new StringBuilder();
            if (r.nextInt(5) == 0) sb.append(r.nextBool() ? "v" : "V");
            int m = r.nextInt(1, 3);
            for (int i = 0; i < m; i++) {
                if (i > 0) sb.append('.');
                sb.append(r.pick(tokens));
            }
            if (r.nextBool()) {
                sb.append('-');
                int p = r.nextInt(1, 3);
                for (int i = 0; i < p; i++) {
                    if (i > 0) sb.append('.');
                    sb.append(r.pick(tokens));
                }
            }
            if (r.nextInt(5) == 0) sb.append("+b").append(r.nextInt(0, 9));
            return sb.toString();
        };
        forAll("PROP-14 UserScript.compareVersions SWO", 5000,
                r -> new String[]{verGen.apply(r), verGen.apply(r), verGen.apply(r)}, null,
                t -> {
                    String a = t[0], b = t[1], c = t[2];
                    check(UserScript.compareVersions(a, a) == 0, "Reflexivity failed for " + a);
                    int ab = Integer.signum(UserScript.compareVersions(a, b));
                    int ba = Integer.signum(UserScript.compareVersions(b, a));
                    check(ab == -ba, "Anti-symmetry failed: " + a + " vs " + b);
                    int bc = Integer.signum(UserScript.compareVersions(b, c));
                    int ac = Integer.signum(UserScript.compareVersions(a, c));
                    if (ab > 0 && bc > 0) check(ac > 0, "Transitivity failed: " + a + " > " + b + " > " + c);
                    if (ab < 0 && bc < 0) check(ac < 0, "Transitivity failed: " + a + " < " + b + " < " + c);
                    if (ab == 0) check(ac == bc, "Equivalence congruence failed: " + a + " == " + b + " vs " + c);
                });
    }

    // PROP-15 (BUG-12): @exclude strictly overrides @match; code-host HTML views never installable
    private static void prop15_UserScriptExcludeAndCodeHostGuard() throws Exception {
        String[] codeHosts = {"github.com", "gitlab.com", "gitee.com", "codeberg.org"};
        String[] htmlSegs = {"/blob/", "/tree/", "/edit/", "/blame/", "/commits/"};
        forAll("PROP-15a Code-host HTML views rejected", 1000,
                r -> "https://" + r.pick(codeHosts) + "/u/repo" + r.pick(htmlSegs) + "main/" + r.asciiString("abc", 2, 8) + ".user.js",
                null,
                u -> check(!UserScript.isUserScriptUrl(u), "HTML viewer falsely matched as .user.js: " + u));

        forAll("PROP-15b @exclude always overrides @match", 1000,
                r -> r.asciiString("abcdef0123", 1, 10), null,
                seg -> {
                    String src = "// ==UserScript==\n// @name P\n// @match https://example.com/*\n"
                            + "// @exclude https://example.com/blocked/*\n// ==/UserScript==\nvoid 0;";
                    UserScript us = UserScript.parse(src);
                    check(!us.matches(URI.create("https://example.com/blocked/" + seg)), "Excluded URL matched");
                    check(us.matches(URI.create("https://example.com/ok/" + seg)), "Included URL did not match");
                });
    }

    // PROP-16 (BUG-14): DisplayModeEngine resolution lock, HDR preservation, policy bounds
    private static void prop16_DisplayModeResolutionAndHdrInvariants() throws Exception {
        Integer[] policies = {DisplayModeEngine.POLICY_AUTO, DisplayModeEngine.POLICY_MAX,
                DisplayModeEngine.POLICY_POWER};
        forAll("PROP-16 DisplayModeEngine invariants", 3000, r -> {
            int n = r.nextInt(1, 8);
            int curW = 1080, curH = 2400;
            int[] ids = new int[n], ws = new int[n], hs = new int[n], hdrs = new int[n];
            float[] rates = new float[n];
            for (int i = 0; i < n; i++) {
                ids[i] = i + 1;
                boolean sameRes = (i == 0) || r.nextBool();
                ws[i] = sameRes ? curW : 1440;
                hs[i] = sameRes ? curH : 3200;
                rates[i] = r.pick(new Float[]{30f, 60f, 90f, 120f, 144f, 185f, Float.NaN, -1f});
                hdrs[i] = r.nextInt(0, 3);
            }
            return new Object[]{ids, ws, hs, rates, hdrs, r.nextInt(0, 3), r.pick(policies)};
        }, null, arr -> {
            int[] ids = (int[]) arr[0], ws = (int[]) arr[1], hs = (int[]) arr[2], hdrs = (int[]) arr[4];
            float[] rates = (float[]) arr[3];
            int curHdr = (Integer) arr[5], pol = (Integer) arr[6];
            int chosen = DisplayModeEngine.selectModeId(1, 1080, 2400, 60f, ids, ws, hs, rates, null, hdrs, curHdr, pol);
            if (pol == DisplayModeEngine.POLICY_AUTO) {
                check(chosen == 0, "POLICY_AUTO must return 0");
                return;
            }
            if (chosen != 0) {
                int idx = chosen - 1;
                check(ws[idx] == 1080 && hs[idx] == 2400, "Resolution lock violated");
                check(!Float.isNaN(rates[idx]) && rates[idx] > 0f, "Selected invalid rate");
                if (pol == DisplayModeEngine.POLICY_POWER) check(rates[idx] >= 59.0f, "POLICY_POWER chose <59Hz");
                // If any eligible mode had hdr >= curHdr, chosen must also have hdr >= curHdr
                boolean hasHdr = false;
                for (int i = 0; i < ids.length; i++) {
                    if (ws[i] == 1080 && hs[i] == 2400 && !Float.isNaN(rates[i]) && rates[i] > 0f
                            && (pol != DisplayModeEngine.POLICY_POWER || rates[i] >= 59.0f)
                            && hdrs[i] >= curHdr) {
                        hasHdr = true;
                    }
                }
                if (hasHdr) check(hdrs[idx] >= curHdr, "HDR capability downgraded despite eligible HDR mode");
            }
        });
    }

    // PROP-17 (BUG-16): QrEngine GF(256) algebraic axioms, RS zero-syndrome, matrix dimensions
    private static void prop17_QrEngineGaloisFieldAndRsSyndromes() throws Exception {
        forAll("PROP-17a GF(256) commutative/associative/distributive", 3000,
                r -> new int[]{r.nextInt(0, 255), r.nextInt(0, 255), r.nextInt(0, 255)}, null,
                t -> {
                    int a = t[0], b = t[1], c = t[2];
                    check(QrEngine.gfMul(a, b) == QrEngine.gfMul(b, a), "GF(256) non-commutative");
                    check(QrEngine.gfMul(QrEngine.gfMul(a, b), c) == QrEngine.gfMul(a, QrEngine.gfMul(b, c)),
                            "GF(256) non-associative");
                    check(QrEngine.gfMul(a, b ^ c) == (QrEngine.gfMul(a, b) ^ QrEngine.gfMul(a, c)),
                            "GF(256) non-distributive");
                });
        forAll("PROP-17b QrEngine RS zero-syndrome & dimensions", 200,
                r -> r.asciiString("ABCabc0123:/?&=-_中文🚀", 0, 120), null,
                text -> {
                    boolean[][] m = QrEngine.encodeMatrix(text);
                    int n = m.length;
                    check((n - 17) % 4 == 0 && n >= 21 && n <= 69, "Invalid QR dimension: " + n);
                    for (boolean[] row : m) check(row.length == n, "Non-square QR matrix");
                    // Verify RS codeword polynomial evaluates to 0 at every root alpha^0 .. alpha^(deg-1)
                    byte[] data = text.getBytes(StandardCharsets.UTF_8);
                    byte[] gen = QrEngine.reedSolomonGenerator(16);
                    byte[] rem = QrEngine.reedSolomonRemainder(data, gen);
                    byte[] cw = new byte[data.length + rem.length];
                    System.arraycopy(data, 0, cw, 0, data.length);
                    System.arraycopy(rem, 0, cw, data.length, rem.length);
                    int root = 1;
                    for (int i = 0; i < 16; i++) {
                        int eval = 0;
                        for (byte b : cw) eval = QrEngine.gfMul(eval, root) ^ (b & 0xFF);
                        check(eval == 0, "RS syndrome non-zero at root " + i);
                        root = QrEngine.gfMul(root, 2);
                    }
                });
    }

    // PROP-18 (BUG-05, BUG-06): Portable backup zero-secret-leakage + Encrypted envelope 1-bit tamper rejection
    private static void prop18_BackupManagerSecretNonLeakAndEnvelopeTamper() throws Exception {
        forAll("PROP-18a Portable backup never leaks secrets", 40,
                r -> new String[]{"sk-secret-" + r.asciiString("abcdef0123456789", 16, 28),
                        "X-Custom-Auth-" + r.asciiString("XYZ0123456789", 12, 20)},
                null,
                secrets -> {
                    File dir = Files.createTempDirectory("aiko-pbt-bk-").toFile();
                    try {
                        File prefsDir = new File(dir, "shared_prefs");
                        prefsDir.mkdirs();
                        String babelJson = "{\"aiProfiles\":[{\"id\":\"p1\",\"name\":\"T\",\"apiFormat\":\"OPENAI_COMPAT\","
                                + "\"baseUrl\":\"https://api.example.com/v1\",\"model\":\"gpt\","
                                + "\"apiKey\":\"" + secrets[0] + "\",\"extraHeadersJson\":\"{\\\"X-Auth\\\":\\\"" + secrets[1] + "\\\"}\"}]}";
                        Map<String, Object> m = new LinkedHashMap<>();
                        m.put("config_json", babelJson);
                        Files.write(new File(prefsDir, "babel_config.xml").toPath(), BackupPreferences.encode(m));
                        ByteArrayOutputStream out = new ByteArrayOutputStream();
                        BackupManager.exportFromDir(dir, out);
                        String rawText = new String(out.toByteArray(), StandardCharsets.ISO_8859_1);
                        check(!rawText.contains(secrets[0]) && !rawText.contains(secrets[1]),
                                "SECRET LEAKED into portable backup!");
                        // Also inspect unzipped entries
                        File zipFile = new File(dir, "p.aiko");
                        Files.write(zipFile.toPath(), out.toByteArray());
                        try (java.util.zip.ZipFile zf = new java.util.zip.ZipFile(zipFile)) {
                            Enumeration<? extends ZipEntry> en = zf.entries();
                            while (en.hasMoreElements()) {
                                ZipEntry ze = en.nextElement();
                                try (InputStream is = zf.getInputStream(ze)) {
                                    String body = new String(is.readAllBytes(), StandardCharsets.UTF_8);
                                    check(!body.contains(secrets[0]) && !body.contains(secrets[1]),
                                            "SECRET LEAKED in ZIP entry " + ze.getName());
                                }
                            }
                        }
                    } finally {
                        deleteRec(dir);
                    }
                });

        // Envelope 1-bit tamper detection (using 1 encrypt + 40 random bit-flip attacks to keep PBKDF2 fast)
        File dir = Files.createTempDirectory("aiko-pbt-enc-").toFile();
        try {
            File zip = new File(dir, "plain.zip");
            byte[] payload = new byte[128 * 1024 + 37]; // >2 GCM chunks
            new Rng(777L).nextLong();
            for (int i = 0; i < payload.length; i++) payload[i] = (byte) (i * 31 + 7);
            Files.write(zip.toPath(), payload);
            ByteArrayOutputStream encOut = new ByteArrayOutputStream();
            char[] pw = "AikoStrongPass#2026".toCharArray();
            BackupEnvelope.encrypt(zip, encOut, pw);
            byte[] cipherBytes = encOut.toByteArray();

            // Valid unpack round-trip
            ByteArrayOutputStream plainOut = new ByteArrayOutputStream();
            BackupEnvelope.unpack(new BufferedInputStream(new ByteArrayInputStream(cipherBytes)), plainOut, pw);
            check(Arrays.equals(payload, plainOut.toByteArray()), "BackupEnvelope round-trip mismatch");

            // Any single-bit flip anywhere in header, chunk size, ciphertext, or GCM tag MUST fail
            forAll("PROP-18b BackupEnvelope 1-bit tamper rejection", 12,
                    r -> new int[]{r.nextInt(0, cipherBytes.length - 1), 1 << r.nextInt(0, 7)},
                    null,
                    posBit -> {
                        byte[] mutated = cipherBytes.clone();
                        mutated[posBit[0]] ^= (byte) posBit[1];
                        boolean failed = false;
                        try {
                            BackupEnvelope.unpack(new BufferedInputStream(new ByteArrayInputStream(mutated)),
                                    new ByteArrayOutputStream(), pw);
                        } catch (IOException expected) {
                            failed = true;
                        }
                        check(failed, "Tampered byte at " + posBit[0] + " was NOT rejected!");
                    });
        } finally {
            deleteRec(dir);
        }
    }

    // PROP-19 (BUG-18): BrowserLibrary HTML round-trip & Hyperion search == brute-force oracle
    private static void prop19_BrowserLibraryRoundTripAndSearchEquivalence() throws Exception {
        forAll("PROP-19 BrowserLibrary HTML & search oracle", 200, r -> r.nextLong(), null, seed -> {
            Rng r = new Rng(seed);
            MemPrefs p1 = new MemPrefs();
            BrowserLibrary lib = new BrowserLibrary(p1);
            int bCount = r.nextInt(1, 25);
            for (int i = 0; i < bCount; i++) {
                String u = "https://b" + i + ".example.org/p?a=" + i + "&b=2";
                String t = "Title <" + i + "> & \"Aiko\" 中文" + r.asciiString("xyzABC", 1, 5);
                lib.addBookmark(u, t);
            }
            int hCount = r.nextInt(1, 15);
            for (int i = 0; i < hCount; i++) {
                lib.visit("https://h" + i + ".dev.io/doc/" + i, "History Doc " + i + " " + r.asciiString("xyz", 1, 4));
            }
            // HTML export -> import round-trip into fresh library
            String html = lib.exportBookmarksHtml();
            BrowserLibrary lib2 = new BrowserLibrary(new MemPrefs());
            int imported = lib2.importBookmarksHtml(html);
            check(imported == lib.pages(true).size(), "HTML import count mismatch: " + imported);
            for (BrowserLibrary.Entry e : lib.pages(true)) {
                check(lib2.isBookmarked(e.url), "Missing bookmarked URL after HTML round-trip: " + e.url);
            }
            // Search equivalence against brute-force oracle
            String q = r.nextBool() ? r.asciiString("xyzabc12", 1, 3) : ("aiko " + r.nextInt(0, 9));
            int lim = r.nextInt(1, 12);
            List<BrowserLibrary.Entry> actual = lib.search(q, lim);
            check(actual.size() <= lim, "Search exceeded limit");
            Set<String> uniq = new HashSet<>();
            for (BrowserLibrary.Entry e : actual) check(uniq.add(e.url), "Duplicate URL in search result");
            // Brute force oracle
            String[] terms = q.trim().toLowerCase(Locale.ROOT).split("\\s+");
            List<String> expectedUrls = new ArrayList<>();
            for (BrowserLibrary.Entry e : lib.pages(true)) {
                if (expectedUrls.size() >= lim) break;
                if (oracleMatch(e, terms) && !expectedUrls.contains(e.url)) expectedUrls.add(e.url);
            }
            for (BrowserLibrary.Entry e : lib.pages(false)) {
                if (expectedUrls.size() >= lim) break;
                if (oracleMatch(e, terms) && !expectedUrls.contains(e.url)) expectedUrls.add(e.url);
            }
            check(actual.size() == expectedUrls.size(), "Search count differs from oracle for q=" + q);
            for (int i = 0; i < actual.size(); i++) {
                check(actual.get(i).url.equals(expectedUrls.get(i)), "Search order/item differs at " + i);
            }
        });
    }

    private static boolean oracleMatch(BrowserLibrary.Entry e, String[] terms) {
        String lt = e.title.toLowerCase(Locale.ROOT);
        String lu = e.url.toLowerCase(Locale.ROOT);
        for (String t : terms) {
            if (!t.isEmpty() && !lt.contains(t) && !lu.contains(t)) return false;
        }
        return true;
    }

    // PROP-20 (BUG-17): BabelConfig clamping invariants & CRLF/forbidden header rejection
    private static void prop20_BabelDelimiterAndConfigClamping() throws Exception {
        forAll("PROP-20 BabelConfig clamping & header safety", 1000,
                r -> new Object[]{
                        r.nextInt(-50, 100), r.nextInt(-100, 99999),
                        r.nextBool() ? Float.NaN : (r.nextFloat() * 10f - 2f),
                        r.nextInt(-100, 30000), r.nextInt(-10, 100), r.nextInt(-10, 300),
                        r.asciiString("abc123", 1, 8)
                },
                null,
                a -> {
                    String tag = (String) a[6];
                    String hdrJson = "{\"X-Safe\":\"" + tag + "\",\"Host\":\"evil.com\",\"X-Evil\":\"a\\r\\nb\"}";
                    BabelConfig.AiProfile p = new BabelConfig.AiProfile(
                            "id_" + tag, "Name " + tag, BabelConfig.ApiFormat.OPENAI_COMPAT,
                            "", "sk-" + tag, "", Collections.singletonList("m1"),
                            (Integer) a[0], (Integer) a[1], (Float) a[2],
                            (Integer) a[3], (Integer) a[4], (Integer) a[5],
                            "", hdrJson);
                    check(p.maxConcurrency >= BabelConfig.MIN_CONCURRENCY && p.maxConcurrency <= BabelConfig.MAX_CONCURRENCY,
                            "maxConcurrency out of bounds");
                    check(p.maxTokens >= BabelConfig.MIN_MAX_TOKENS && p.maxTokens <= BabelConfig.MAX_MAX_TOKENS,
                            "maxTokens out of bounds");
                    check(!Float.isNaN(p.temperature) && p.temperature >= BabelConfig.MIN_TEMPERATURE
                            && p.temperature <= BabelConfig.MAX_TEMPERATURE, "temperature out of bounds");
                    check(p.batchMaxChars >= BabelConfig.MIN_BATCH_CHARS && p.batchMaxChars <= BabelConfig.MAX_BATCH_CHARS,
                            "batchMaxChars out of bounds");
                    check(p.batchMaxItems >= BabelConfig.MIN_BATCH_ITEMS && p.batchMaxItems <= BabelConfig.MAX_BATCH_ITEMS,
                            "batchMaxItems out of bounds");
                    check(p.timeoutSec >= BabelConfig.MIN_TIMEOUT_SEC && p.timeoutSec <= BabelConfig.MAX_TIMEOUT_SEC,
                            "timeoutSec out of bounds");
                    Map<String, String> parsed = p.parseExtraHeaders();
                    check(tag.equals(parsed.get("X-Safe")), "Safe header dropped");
                    check(!parsed.containsKey("Host") && !parsed.containsKey("X-Evil"),
                            "Forbidden or CRLF header survived: " + parsed);
                });
    }

    // PROP-21 (v0.6.0 CommandPalette): fuzzy score exact-prefix dominance, subsequence soundness, bounded rank
    private static void prop21_CommandPaletteFuzzyRankingInvariants() throws Exception {
        forAll("PROP-21 CommandPalette fuzzy ranking", 2000,
                r -> new String[]{r.asciiString("abcdef", 1, 4), r.asciiString("abcdef ghij", 4, 18)}, null,
                pair -> {
                    String q = pair[0], t = pair[1];
                    int exactPref = CommandPalette.fuzzyScore(q, q + " " + t);
                    int subOnly = CommandPalette.fuzzyScore(q, "zz" + t);
                    check(exactPref > 0, "Exact prefix must match positively");
                    if (subOnly >= 0 && !("zz" + t).startsWith(q)) {
                        check(exactPref >= subOnly, "Exact prefix should score >= buried match");
                    }
                    List<CommandPalette.Item> list = Arrays.asList(
                            new CommandPalette.Item(CommandPalette.Kind.BOOKMARK, "zz" + t, "", "", null, null, -1),
                            new CommandPalette.Item(CommandPalette.Kind.ACTION, q + " tool", "desc", "", null, null, -1),
                            new CommandPalette.Item(CommandPalette.Kind.TAB, q, "https://ex.com", "", null, null, 0)
                    );
                    List<CommandPalette.Item> ranked = CommandPalette.rank(list, q, 2);
                    check(ranked.size() <= 2 && !ranked.isEmpty(), "Rank limit or match broken");
                    check(ranked.get(0).kind == CommandPalette.Kind.TAB, "Exact TAB match should rank first");
                });
    }

    // PROP-22 (v0.6.0 SessionVault): HTTP-only filtering, MAX_WORKSPACES cap, activeIndex clamping, JSON & MD round-trip
    private static void prop22_SessionVaultRoundTripAndBounds() throws Exception {
        forAll("PROP-22 SessionVault persistence & bounds", 200, r -> r.nextLong(), null, seed -> {
            Rng r = new Rng(seed);
            MemPrefs prefs = new MemPrefs();
            SessionVault vault = new SessionVault(prefs);
            int saves = r.nextInt(1, 30);
            for (int s = 0; s < saves; s++) {
                int tCount = r.nextInt(1, 8);
                List<SessionVault.SavedTab> tabs = new ArrayList<>();
                tabs.add(new SessionVault.SavedTab("javascript:alert(1)", "evil"));
                for (int t = 0; t < tCount; t++) {
                    tabs.add(new SessionVault.SavedTab("https://site" + t + ".example.org/p/" + s, "Tab " + t));
                }
                SessionVault.Workspace ws = vault.save("WS-" + s, tabs, r.nextInt(-5, 20));
                check(ws != null, "Valid tabs should save");
                check(ws.tabs.size() == tCount, "Non-HTTP tab was not filtered out");
                check(ws.activeIndex >= 0 && ws.activeIndex < ws.tabs.size(), "activeIndex out of bounds");
                String md = SessionVault.exportWorkspaceMarkdown(ws);
                check(md.contains(ws.name) && md.contains("https://site0.example.org/p/" + s), "Markdown export missing data");
            }
            check(vault.list().size() <= SessionVault.MAX_WORKSPACES, "Workspace count exceeded MAX_WORKSPACES");
            SessionVault reloaded = new SessionVault(prefs);
            check(reloaded.list().size() == vault.list().size(), "Reload workspace count mismatch");
        });
    }

    // PROP-23 (v0.6.0 BrowserTelemetry): monotonic counters, bounded host table, live on-device self-bench
    private static void prop23_BrowserTelemetryCountersAndSelfBench() throws Exception {
        BrowserTelemetry.reset();
        forAll("PROP-23 BrowserTelemetry bounded counters", 500,
                r -> new Object[]{"h" + r.nextInt(0, 320) + ".ads.test", r.nextBool()}, null,
                arr -> {
                    long prev = BrowserTelemetry.totalAdsBlocked();
                    BrowserTelemetry.recordAdBlock((String) arr[0], (Boolean) arr[1]);
                    check(BrowserTelemetry.totalAdsBlocked() == prev + 1, "Ad block counter not monotonic");
                    check(BrowserTelemetry.estimatedSavedBytes() >= BrowserTelemetry.totalAdsBlocked() * 1024L,
                            "Saved bytes estimate inconsistent");
                });
        List<BrowserTelemetry.HostStat> top = BrowserTelemetry.topBlockedHosts(5);
        for (int i = 1; i < top.size(); i++) {
            check(top.get(i - 1).count >= top.get(i).count, "Top hosts not sorted descending");
        }
        BrowserTelemetry.BenchReport rep = BrowserTelemetry.runOnDeviceBenchmark(FilterRules.EMPTY);
        check(rep.hyperionHotNs >= 0 && rep.uncachedNs >= 0 && !rep.formatSummary().isEmpty(),
                "Self-benchmark returned invalid report");
        BrowserTelemetry.reset();
        check(BrowserTelemetry.totalAdsBlocked() == 0 && BrowserTelemetry.topBlockedHosts(5).isEmpty(),
                "Reset did not clear telemetry");
    }

    // PROP-24 (v0.6.0 PageDigest): CJK+Latin reading stats non-negativity, additivity, TOC JSON resilience
    private static void prop24_PageDigestStatsAndTocSafety() throws Exception {
        forAll("PROP-24 PageDigest stats & TOC parser", 1000,
                r -> r.asciiString("hello world 12345 中文测试段落 ", 0, 120), null,
                txt -> {
                    PageDigest.ReadingStats s = PageDigest.estimateReadingStats(txt);
                    check(s.cjkChars >= 0 && s.latinWords >= 0 && s.estimatedMinutes >= 0, "Negative stats");
                    if (s.cjkChars + s.latinWords > 0) check(s.estimatedMinutes >= 1, "Non-empty text needs >=1 min");
                    PageDigest.ReadingStats s2 = PageDigest.estimateReadingStats(txt + " 额外内容 extra");
                    check(s2.cjkChars >= s.cjkChars && s2.latinWords >= s.latinWords, "Stats not monotonic");
                    // Arbitrary garbage never crashes parseHeadingsJson
                    List<PageDigest.Heading> hs = PageDigest.parseHeadingsJson(txt);
                    check(hs != null, "parseHeadingsJson returned null");
                });
        List<PageDigest.Heading> parsed = PageDigest.parseHeadingsJson(
                "\"[{\\\"l\\\":1,\\\"i\\\":0,\\\"t\\\":\\\"Intro\\\"},{\\\"l\\\":99,\\\"i\\\":1,\\\"t\\\":\\\"Sub\\\"}]\"");
        check(parsed.size() == 2 && parsed.get(0).level == 1 && parsed.get(1).level == 6,
                "TOC heading parsing or level clamping failed");
        check(!PageDigest.extractMarkdownScript().isEmpty() && !PageDigest.extractTocScript().isEmpty()
                && !PageDigest.zenFocusCssScript(true).isEmpty() && !PageDigest.zenFocusCssScript(false).isEmpty(),
                "PageDigest scripts must be non-empty");
    }

    // PROP-25 (v0.7.0 UserScriptMatcher): exact order & element equivalence against UserScript.address + linear scan
    private static void prop25_UserScriptMatcherEquivalenceToLinearUriScan() throws Exception {
        String[] hosts = {"youtube.com", "github.com", "bilibili.com", "x.com", "example.org", "127.0.0.1"};
        List<UserScript> scripts = new ArrayList<>();
        for (int i = 0; i < 18; i++) {
            String h = hosts[i % hosts.length];
            String src;
            if (i == 0) {
                src = "// ==UserScript==\n// @name Wild\n// @match *://*/*\n// @exclude https://github.com/secret*\n// ==/UserScript==\n1;";
            } else if (i % 3 == 0) {
                src = "// ==UserScript==\n// @name Sub" + i + "\n// @match https://*." + h + "/watch*\n// @exclude https://bad." + h + "/*\n// ==/UserScript==\n1;";
            } else if (i % 3 == 1) {
                src = "// ==UserScript==\n// @name Exact" + i + "\n// @match http://" + h + ":8080/api/*\n// @match https://" + h + "/?q=*\n// ==/UserScript==\n1;";
            } else {
                src = "// ==UserScript==\n// @name Glob" + i + "\n// @match https://*." + h + "/a*b*c\n// ==/UserScript==\n1;";
            }
            scripts.add(UserScript.parse(src));
        }
        List<UserScript> manyScripts = new ArrayList<>(scripts);
        for (int i = 0; i < 55; i++) {
            String h = hosts[i % hosts.length];
            manyScripts.add(UserScript.parse("// ==UserScript==\n// @name Extra" + i + "\n// @match https://*." + h + "/p" + i + "*\n// ==/UserScript==\n1;"));
        }
        UserScriptMatcher mSmall = UserScriptMatcher.compile(scripts);
        UserScriptMatcher mLarge = UserScriptMatcher.compile(manyScripts);

        String[] schemes = {"https://", "http://", "HTTPS://", "HTTP://", "ftp://"};
        String[] testHosts = {"youtube.com", "WWW.YOUTUBE.COM", "sub.github.com", "github.com.", "bad.youtube.com",
                "bilibili.com", "127.0.0.1", "[::1]", "a_b.com", "user@github.com", "unmatched.net", "x.com"};
        String[] ports = {"", ":", ":80", ":443", ":8080", ":0", ":9999999999"};
        String[] tails = {"", "/", "/watch?v=123", "/watch#frag", "?q=hello", "/?q=world#top", "/secret/key",
                "/api/v1/test", "/axbyc", "/a%20b", "/bad space", "/bad%ZZ", "/p12/x", "/中文/路径"};
        forAll("PROP-25 UserScriptMatcher == linear URI scan (<=64 & >64 scripts)", 4000,
                r -> r.pick(schemes) + r.pick(testHosts) + r.pick(ports) + r.pick(tails),
                PropertyAndInvariantSuite::shrinkString,
                url -> {
                    URI uri = UserScript.address(url);
                    List<UserScript> expSmall = new ArrayList<>();
                    if (uri != null) for (UserScript s : scripts) if (s.matches(uri)) expSmall.add(s);
                    List<UserScript> actSmallUnc = mSmall.matchUncached(url);
                    List<UserScript> actSmallHot = mSmall.match(url);
                    check(expSmall.equals(actSmallUnc), "Small matcher uncached mismatch on " + url);
                    check(expSmall.equals(actSmallHot), "Small matcher hot mismatch on " + url);

                    List<UserScript> expLarge = new ArrayList<>();
                    if (uri != null) for (UserScript s : manyScripts) if (s.matches(uri)) expLarge.add(s);
                    List<UserScript> actLarge = mLarge.matchUncached(url);
                    check(expLarge.equals(actLarge), "Large(>64) matcher mismatch on " + url);
                });
    }

    // PROP-26 (v0.7.0 FilterRules): Wu-Manber 2-gram & 3-gram skip-scan, RuleBucket Scope-Bloom, Binary v3 equivalence
    private static void prop26_FilterRulesWuManberAndRuleBucketEquivalence() throws Exception {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 650; i++) {
            sb.append("/adfrag_").append(i).append("_tok.js\n");
        }
        for (int i = 0; i < 40; i++) {
            sb.append("@@/adfrag_").append(i).append("_tok.js?safe\n");
        }
        sb.append("||ads.multi.test^\n");
        sb.append("||ads.multi.test/banner$script\n");
        sb.append("||ads.multi.test/scoped$domain=alpha.org|beta.org\n");
        sb.append("@@||ads.multi.test^$domain=allowsite.org|sub.trusted.net\n");
        sb.append("@@||ads.multi.test/ok.js\n");
        sb.append("||multi.test/tracker$third-party\n");
        sb.append("@@||multi.test/tracker$domain=exempt.org\n");
        FilterRules.Builder b = new FilterRules.Builder(1024);
        b.read(new StringReader(sb.toString()), "wm-test");
        FilterRules orig = b.build();
        check(orig.networkCount == 697, "Expected all 697 non-regex rules compiled, got " + orig.networkCount);
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        orig.writeBinary(new DataOutputStream(bos));
        FilterRules restored = FilterRules.readBinary(new DataInputStream(new ByteArrayInputStream(bos.toByteArray())));

        String[] tops = {"alpha.org", "ALPHA.ORG", "www.allowsite.org", "deep.sub.trusted.net", "exempt.org", "other.com"};
        String[] hosts = {"ads.multi.test", "sub.ads.multi.test", "multi.test", "clean.example.com"};
        String[] paths = {"/", "/banner", "/scoped", "/ok.js", "/tracker",
                "/x/adfrag_0_tok.js", "/x/adfrag_0_tok.js?safe", "/x/ADFRAG_649_TOK.JS",
                "/adfrag_321_tok.js?v=1", "/zzzz/adfrag_100_tok.js", "/clean/path/nothing/here"};
        forAll("PROP-26 Wu-Manber & RuleBucket & Binary v3 equivalence", 3000,
                r -> new Object[]{r.pick(tops), r.pick(hosts), r.pick(paths), r.pick(new Integer[]{0, 1, 2, 64})}, null,
                args -> {
                    String top = (String) args[0], h = (String) args[1], p = (String) args[2];
                    int t = (Integer) args[3];
                    String url = "https://" + h + p;
                    String tk = orig.siteKey(top.toLowerCase(Locale.ROOT));
                    boolean bOrigUnc = orig.blockingRuleUncached(top, tk, h, url, t, null) != null;
                    boolean bOrigHot = orig.blockingRule(top, tk, h, url, t, null) != null;
                    boolean bRestUnc = restored.blockingRuleUncached(top, tk, h, url, t, null) != null;
                    boolean bRestHot = restored.blockingRule(top, tk, h, url, t, null) != null;
                    check(bOrigUnc == bOrigHot && bOrigUnc == bRestUnc && bOrigUnc == bRestHot,
                            "Equivalence broken for top=" + top + " url=" + url + " t=" + t);
                    if ("clean.example.com".equals(h)) {
                        boolean expectedFrag = p.toLowerCase(Locale.ROOT).contains("/adfrag_")
                                && !p.toLowerCase(Locale.ROOT).contains("/adfrag_0_tok.js?safe");
                        check(bOrigUnc == expectedFrag, "Wu-Manber missed/false-blocked fragment: " + url);
                    }
                    if ("www.allowsite.org".equals(top) && h.endsWith("ads.multi.test") && !p.contains("adfrag_")) {
                        check(!bOrigUnc, "Scope-Bloom missed scoped allow for " + top + " -> " + url);
                    }
                });
    }

    // PROP-27 (v0.7.0 CommandPalette.Index): inverted bitset index == naive full sort for ASCII & Unicode/CJK
    private static void prop27_CommandPaletteInvertedIndexEquivalence() throws Exception {
        Rng initRng = new Rng(2026070L);
        String[] words = {"GitHub", "YouTube", "Bilibili", "Hyperion", "Aiko", "Browser", "Download", "性能引擎",
                "多线程", "翻译", "设置中心", "油猴脚本", "Rust", "SQLite", "Vulkan", "🚀极速", "/dl", "/perf"};
        List<CommandPalette.Item> items = new ArrayList<>(180);
        CommandPalette.Kind[] kinds = CommandPalette.Kind.values();
        for (int i = 0; i < 180; i++) {
            String t = initRng.pick(words) + " " + initRng.pick(words) + " #" + i;
            String sub = "https://site" + (i % 17) + ".example.org/" + initRng.pick(words).toLowerCase(Locale.ROOT) + "/" + i;
            items.add(new CommandPalette.Item(initRng.pick(kinds), t, sub, "p" + i, null, null, i));
        }
        CommandPalette.Index index = CommandPalette.index(items);
        String[] queries = {"", "   ", "gh", "yt", "性能", "多线程 16", "rust sql", "🚀", "/dl", "aiko", "z", "nonexistent999", "b v"};
        forAll("PROP-27 CommandPalette.Index == CommandPalette.rank", 1500,
                r -> new Object[]{r.nextBool() ? r.pick(queries) : r.asciiString("abcde性能/ 012", 1, 7), r.pick(new Integer[]{0, 1, 5, 24, 200})},
                null,
                args -> {
                    String q = (String) args[0];
                    int lim = (Integer) args[1];
                    List<CommandPalette.Item> rRank = CommandPalette.rank(items, q, lim);
                    List<CommandPalette.Item> rIdxUnc = index.searchUncached(q, lim);
                    List<CommandPalette.Item> rIdxHot = index.search(q, lim);
                    check(rRank.equals(rIdxUnc), "Index uncached != rank for q='" + q + "' lim=" + lim);
                    check(rRank.equals(rIdxHot), "Index hot != rank for q='" + q + "' lim=" + lim);
                    check(rIdxUnc.size() <= lim, "Result exceeded limit");
                });
    }

    // PROP-28 (v0.7.0 HttpUrlUtil & UrlCleaner): ultra-long >70KB URLs, case-mixed trackers, cached == uncached
    private static void prop28_HttpUrlUtilAndUrlCleanerAdversarialLongAndCase() throws Exception {
        StringBuilder longPath = new StringBuilder(70_100);
        for (int i = 0; i < 70_000; i++) longPath.append('a');
        String longUrl = "https://LONG.Example.COM:8443/" + longPath + "?UTM_SOURCE=x&keep=1&FBCLID=abc#sec";
        check(HttpUrlUtil.isHttp(longUrl), "70KB valid HTTPS URL must pass isHttp");
        check("long.example.com".equals(HttpUrlUtil.extractHost(longUrl)), "70KB extractHost failed");
        check("https://long.example.com:8443".equals(HttpUrlUtil.extractOrigin(longUrl)), "70KB extractOrigin failed");
        String cleanedLong = UrlCleaner.clean(longUrl);
        check(cleanedLong.endsWith("?keep=1#sec") && !cleanedLong.contains("UTM_SOURCE") && !cleanedLong.contains("FBCLID"),
                "70KB UrlCleaner failed");
        check(cleanedLong.equals(UrlCleaner.clean(cleanedLong)), "70KB UrlCleaner not idempotent");

        String[] trackers = {"utm_source", "UTM_MEDIUM", "FbClId", "spm_id_from", "VD_SOURCE", "si", "hsa_acc", "gclid"};
        String[] keepKeys = {"id", "page", "q", "v", "t", "lang", "sort"};
        forAll("PROP-28 HttpUrlUtil & UrlCleaner cached == uncached", 2000,
                r -> {
                    StringBuilder u = new StringBuilder("https://Sub" + r.nextInt(0, 9) + ".Example.ORG/p?");
                    int n = r.nextInt(1, 6);
                    for (int i = 0; i < n; i++) {
                        if (i > 0) u.append('&');
                        u.append(r.nextBool() ? r.pick(trackers) : r.pick(keepKeys)).append('=').append(r.nextInt(0, 99));
                    }
                    return u.toString();
                }, null,
                u -> {
                    check(HttpUrlUtil.extractHost(u).equals(HttpUrlUtil.extractHostUncached(u)), "Host cache mismatch");
                    String c1 = UrlCleaner.cleanUncached(u);
                    String c2 = UrlCleaner.clean(u);
                    check(c1.equals(c2), "UrlCleaner cache mismatch");
                    check(UrlCleaner.cleanUncached(c1).equals(c1), "UrlCleaner not idempotent");
                });
    }

    // PROP-29 (v0.7.0 Download concurrency default=16, clamp [1..128], and RangeDownload segment partition invariants)
    private static void prop29_DownloadConcurrencyDefault16AndSegmentPartition() throws Exception {
        check(PerfProfiles.DEFAULT_DOWNLOAD_LANES == 16, "Default download lanes must be 16");
        check(PerfProfiles.MAX_DOWNLOAD_LANES == 128 && RangeDownload.MAX_LANES == 128, "Max lanes must be 128");
        check(PerfProfiles.resolveDownloadLanes(0, 0) == 16, "Default resolver must yield 16");
        forAll("PROP-29 Download lanes & segment partitioning", 2500,
                r -> new long[]{
                        r.nextInt(-100, 300),
                        r.nextInt(-50, 300),
                        r.nextBool() ? r.nextInt(0, 4 * 1024 * 1024) : (long) r.nextInt(1, 500) * 1024L * 1024L
                }, null,
                vals -> {
                    int explicit = (int) vals[0];
                    int preferred = (int) vals[1];
                    long totalBytes = vals[2];
                    int resolved = PerfProfiles.resolveDownloadLanes(explicit, preferred);
                    check(resolved >= 1 && resolved <= 128, "Resolved lanes out of [1,128]: " + resolved);
                    if (explicit > 0) check(resolved == Math.min(128, explicit), "Explicit lanes mismatch");
                    else if (preferred > 0) check(resolved == Math.min(128, preferred), "Preferred lanes mismatch");
                    else check(resolved == 16, "Fallback default must be 16");

                    int segs = RangeDownload.planSegmentCount(totalBytes, resolved);
                    check(segs >= 1 && segs <= resolved && segs <= 128, "Segment count out of bounds: " + segs);
                    if (totalBytes > 0) {
                        long base = totalBytes / segs, tail = totalBytes % segs, start = 0;
                        for (int i = 0; i < segs; i++) {
                            long end = start + base + (i < tail ? 1 : 0);
                            check(end > start, "Empty segment generated");
                            if (segs > 1) check(end - start >= (1L << 20), "Multi-segment chunk < 1 MiB");
                            start = end;
                        }
                        check(start == totalBytes, "Segments did not cover exact byte range");
                    }
                });
    }

    // PROP-30 (v0.7.0 BabelEngine): ThreadLocal SHA-256 & cacheKey concurrency determinism
    private static void prop30_BabelEngineConcurrentCacheKeyDeterminism() throws Exception {
        String[] inputs = {"Hello world", "Aiko Browser Hyperion X", "沉浸式双语翻译测试 12345", "", "🚀⚡🛡️"};
        String[] expected = new String[inputs.length];
        for (int i = 0; i < inputs.length; i++) {
            expected[i] = BabelEngine.cacheKey(BabelConfig.EngineKind.GOOGLE_FREE, "m1", "zh-CN", "sys", inputs[i]);
        }
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(4);
        List<java.util.concurrent.Future<?>> futs = new ArrayList<>();
        for (int t = 0; t < 4; t++) {
            futs.add(pool.submit(() -> {
                for (int r = 0; r < 500; r++) {
                    int idx = r % inputs.length;
                    String got = BabelEngine.cacheKey(BabelConfig.EngineKind.GOOGLE_FREE, "m1", "zh-CN", "sys", inputs[idx]);
                    if (!expected[idx].equals(got)) throw new AssertionError("Concurrent cacheKey corruption");
                }
            }));
        }
        for (java.util.concurrent.Future<?> f : futs) f.get();
        pool.shutdownNow();
        totalProperties++;
        totalChecks += 2000;
        System.out.println("PASS PROP-30 BabelEngine concurrent ThreadLocal cacheKey (2000 checks)");
    }

    private static void deleteRec(File f) {
        if (f.isDirectory()) {
            File[] cs = f.listFiles();
            if (cs != null) for (File c : cs) deleteRec(c);
        }
        f.delete();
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
