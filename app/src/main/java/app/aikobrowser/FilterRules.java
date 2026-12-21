package app.aikobrowser;

import java.io.BufferedReader;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.util.*;

/** A read-only index for the ABP rules that Android WebView can apply. */
final class FilterRules {
    static final FilterRules EMPTY = new FilterRules();
    private static final int BINARY_MAGIC = 0x41494B46; // "AIKF"
    private static final int BINARY_END = 0x464B4941;   // "FKIA"
    private static final int BINARY_VERSION = 3;
    private static final int MAX_BINARY_ITEMS = 600_000;
    private static final int MAX_EVIDENCE_BYTES = 24 * 1024 * 1024;
    private static final int MAX_BINARY_BLOB_BYTES = 64 * 1024 * 1024;
    private static final int MAX_RULE_LINE_CHARS = 32_768;
    private static final int MAX_UNIQUE_LINES = 450_000;
    private static final int FRAGMENT_SCAN_LIMIT = 4096;

    private static final int FLAG_ALLOW = 1 << 16;
    private static final int FLAG_COSMETIC_ONLY = 1 << 17;
    private static final int FLAG_ANCHORED = 1 << 18;
    private static final int FLAG_PARTY_3P = 1 << 19;
    private static final int FLAG_PARTY_1P = 1 << 20;
    private static final int FLAG_PORT_ANCHORED = 1 << 31;
    private static final int PARTY_MASK = FLAG_PARTY_3P | FLAG_PARTY_1P;
    private static final int CHECK_MASK = 0xFFFF | PARTY_MASK;
    private static final int KEY_END_SHIFT = 21;

    private static final long[] BOILERPLATE_5GRAMS = {
            gram5("http:"), gram5("ttps:"), gram5("tps:/"), gram5("ps://"), gram5("s://w"),
            gram5("://ww"), gram5("//www"), gram5("/www."), gram5(".com/"), gram5(".net/"),
            gram5(".org/"), gram5("in.js"), gram5("er.js"), gram5(".gif?"), gram5(".php?"),
            gram5("cs.js"), gram5("ng.js"), gram5("https"), gram5("://m."), gram5(".html"),
            gram5(".aspx"), gram5("ts.js"), gram5("ck.js"), gram5("ad.js"), gram5("/ads/"),
            gram5("s.php"), gram5("ag.js"), gram5("nt.js"), gram5("at.js"), gram5(".cgi?")
    };
    private static final long[] BOILERPLATE_SET = buildBoilerplateSet();
    private static final int BOILERPLATE_MASK = BOILERPLATE_SET.length - 1;
    private static final int SITE_KEY_CACHE_MASK = 1023;
    private static final int CSS_CACHE_MASK = 255;
    private static final int PAGE_CSS_CACHE_MASK = 255;
    private static final int DECISION_SET_MASK = 1023;

    private static final class SiteKeyEntry {
        final String host, key;
        SiteKeyEntry(String host, String key) { this.host = host; this.key = key; }
    }

    private static final class CssSlot {
        final String host, css;
        CssSlot(String host, String css) { this.host = host; this.css = css; }
    }

    private static final class PageCssSlot {
        final String host, url, css;
        PageCssSlot(String host, String url, String css) { this.host = host; this.url = url; this.css = css; }
    }

    private static final class DecisionSlot {
        final String topHost, topKey, host, url, fetchSite;
        final int type;
        final Rule result;
        DecisionSlot(String topHost, String topKey, String host, String url, int type, String fetchSite, Rule result) {
            this.topHost = topHost;
            this.topKey = topKey;
            this.host = host;
            this.url = url;
            this.type = type;
            this.fetchSite = fetchSite;
            this.result = result;
        }
    }

    private final HostTable hosts, pageExceptions, cosmetics;
    private final FragmentIndex blockFragments, allowFragments;
    private final StringSet exactSuffixes, wildcardSuffixes, exceptionSuffixes;
    private final byte[] evidence;
    final int networkCount, cosmeticCount, skipped;
    private final SiteKeyEntry[] siteKeyCache;
    private final CssSlot[] cssCache;
    private final PageCssSlot[] pageCssCache;
    private final DecisionSlot[] decisionCache;

    private FilterRules() {
        hosts = HostTable.EMPTY;
        pageExceptions = HostTable.EMPTY;
        cosmetics = HostTable.EMPTY;
        blockFragments = FragmentIndex.EMPTY;
        allowFragments = FragmentIndex.EMPTY;
        exactSuffixes = StringSet.EMPTY;
        wildcardSuffixes = StringSet.EMPTY;
        exceptionSuffixes = StringSet.EMPTY;
        evidence = new byte[0];
        networkCount = 0;
        cosmeticCount = 0;
        skipped = 0;
        siteKeyCache = null;
        cssCache = null;
        pageCssCache = null;
        decisionCache = null;
    }

    private FilterRules(HostTable hosts, HostTable pageExceptions, HostTable cosmetics,
                        FragmentIndex blockFragments, FragmentIndex allowFragments,
                        StringSet exactSuffixes, StringSet wildcardSuffixes, StringSet exceptionSuffixes,
                        byte[] evidence, int networkCount, int cosmeticCount, int skipped) {
        this.hosts = hosts;
        this.pageExceptions = pageExceptions;
        this.cosmetics = cosmetics;
        this.blockFragments = blockFragments;
        this.allowFragments = allowFragments;
        this.exactSuffixes = exactSuffixes;
        this.wildcardSuffixes = wildcardSuffixes;
        this.exceptionSuffixes = exceptionSuffixes;
        this.evidence = evidence;
        this.networkCount = networkCount;
        this.cosmeticCount = cosmeticCount;
        this.skipped = skipped;
        this.siteKeyCache = new SiteKeyEntry[SITE_KEY_CACHE_MASK + 1];
        this.cssCache = cosmetics.isEmpty() ? null : new CssSlot[CSS_CACHE_MASK + 1];
        this.pageCssCache = cosmetics.isEmpty() ? null : new PageCssSlot[PAGE_CSS_CACHE_MASK + 1];
        this.decisionCache = (hosts.isEmpty() && blockFragments.isEmpty()) ? null : new DecisionSlot[(DECISION_SET_MASK + 1) << 1];
    }

    String siteKey(String host) {
        if (host == null) return null;
        SiteKeyEntry[] cache = siteKeyCache;
        int slot = 0;
        if (cache != null) {
            slot = mix32(host.hashCode()) & SITE_KEY_CACHE_MASK;
            SiteKeyEntry hit = cache[slot];
            if (hit != null && (hit.host == host || hit.host.equals(host))) {
                return hit.key;
            }
        }
        String computed = computeSiteKeyUncached(host);
        if (cache != null && computed != null) {
            cache[slot] = new SiteKeyEntry(host, computed);
        }
        return computed;
    }

    String computeSiteKeyUncached(String host) {
        if (host == null || host.indexOf(':') >= 0 || numericHost(host)) return host;
        int current = 0, previous = 0, registrable = 0;
        boolean found = false;
        boolean hasExc = !exceptionSuffixes.isEmpty();
        boolean hasWild = !wildcardSuffixes.isEmpty();
        for (int dot = host.indexOf('.'); dot >= 0; dot = host.indexOf('.', current)) {
            if (hasExc && exceptionSuffixes.contains(host, current)) {
                return current == 0 ? host : host.substring(current);
            }
            int next = dot + 1;
            if (!found && (exactSuffixes.contains(host, current)
                    || (hasWild && wildcardSuffixes.contains(host, next)))) {
                registrable = previous;
                found = true;
                if (!hasExc) break;
            }
            previous = current;
            current = next;
        }
        int resultStart = (!found && registrable == 0) ? previous : registrable;
        return resultStart == 0 ? host : host.substring(resultStart);
    }

    static int requestType(String destination, String path) {
        if (destination != null) {
            switch (destination) {
                case "script": case "worker": case "sharedworker": return 1;
                case "image": return 2;
                case "style": return 4;
                case "font": return 8;
                case "audio": case "video": case "track": return 16;
                case "iframe": case "frame": return 32;
                case "object": case "embed": return 128;
                default: break;
            }
        }
        // With a missing destination, use only unambiguous static asset suffixes.
        if (path == null) return 0;
        int len = path.length();
        int dot = path.lastIndexOf('.');
        if (dot < 0) return 0;
        int extLen = len - dot;
        if (extLen < 3 || extLen > 6) return 0;
        switch (extLen) {
            case 3:
                if (equalsAsciiLower(path, dot, ".js")) return 1;
                return 0;
            case 4:
                if (equalsAsciiLower(path, dot, ".mjs")) return 1;
                if (equalsAsciiLower(path, dot, ".png") || equalsAsciiLower(path, dot, ".jpg")
                        || equalsAsciiLower(path, dot, ".gif") || equalsAsciiLower(path, dot, ".svg")) return 2;
                if (equalsAsciiLower(path, dot, ".css")) return 4;
                if (equalsAsciiLower(path, dot, ".ttf") || equalsAsciiLower(path, dot, ".otf")) return 8;
                if (equalsAsciiLower(path, dot, ".mp4") || equalsAsciiLower(path, dot, ".mp3")) return 16;
                return 0;
            case 5:
                if (equalsAsciiLower(path, dot, ".webp") || equalsAsciiLower(path, dot, ".jpeg")
                        || equalsAsciiLower(path, dot, ".avif")) return 2;
                if (equalsAsciiLower(path, dot, ".woff")) return 8;
                if (equalsAsciiLower(path, dot, ".webm")) return 16;
                return 0;
            case 6:
                if (equalsAsciiLower(path, dot, ".woff2")) return 8;
                return 0;
            default:
                return 0;
        }
    }

    boolean hasPageExceptions() {
        return !pageExceptions.isEmpty();
    }

    boolean exceptsPage(String host, String url, boolean cosmetic) {
        return exceptsPage(host, url, cosmetic, false);
    }

    // Referrer policy may remove the client path. Honor a matching host's document
    // exceptions conservatively when a worker request has only the origin to go on.
    boolean exceptsPage(String host, String url, boolean cosmetic, boolean unknownPath) {
        if (host == null || url == null || pageExceptions.isEmpty()) return false;
        int lastDot = host.lastIndexOf('.');
        if (lastDot < 0) return false;
        int pathStart = -1;
        int urlLen = url.length();
        int h = 0;
        for (int i = host.length() - 1; i > lastDot; i--) h = 31 * h + host.charAt(i);
        for (int i = lastDot; i >= 0; i--) {
            h = 31 * h + host.charAt(i);
            if (i == 0 || host.charAt(i - 1) == '.') {
                Object bucket = pageExceptions.getWithHash(host, i, h);
                if (bucket != null) {
                    if (bucket instanceof Rule) {
                        Rule rule = (Rule) bucket;
                        if (!rule.isCosmeticOnly() || cosmetic) {
                            if (unknownPath && rule.scope.applies(host)) return true;
                            if (rule.pattern != null && pathStart < 0) pathStart = anchoredOffset(url);
                            if (rule.matchesPage(host, url, pathStart, urlLen)) return true;
                        }
                    } else {
                        Rule[] list = (Rule[]) bucket;
                        for (int j = 0; j < list.length; j++) {
                            Rule rule = list[j];
                            if (rule.isCosmeticOnly() && !cosmetic) continue;
                            if (unknownPath && rule.scope.applies(host)) return true;
                            if (rule.pattern != null && pathStart < 0) pathStart = anchoredOffset(url);
                            if (rule.matchesPage(host, url, pathStart, urlLen)) return true;
                        }
                    }
                }
            }
        }
        return false;
    }

    boolean blocks(String topHost, String topKey, String host, String url, int type, String fetchSite) {
        return blockingRule(topHost, topKey, host, url, type, fetchSite) != null;
    }

    boolean blocksUrlFast(String host, String url) {
        if (host == null || url == null || exceptsPage(host, url, false)) return false;
        return blockingRule(host, host, host, url, 0, "same-origin") != null;
    }

    Rule blockingRule(String topHost, String topKey, String host, String url, int type, String fetchSite) {
        if (topHost == null || host == null || url == null) return null;

        DecisionSlot[] cache = decisionCache;
        int base = 0;
        if (cache != null) {
            int h = url.hashCode() ^ (topHost.hashCode() * 31) ^ (type << 16);
            base = ((h ^ (h >>> 11)) & DECISION_SET_MASK) << 1;
            DecisionSlot s0 = cache[base];
            if (s0 != null && s0.type == type
                    && ((s0.url == url && s0.host == host && s0.topHost == topHost && s0.fetchSite == fetchSite && s0.topKey == topKey)
                    || (s0.url.equals(url) && s0.host.equals(host) && s0.topHost.equals(topHost)
                        && Objects.equals(s0.fetchSite, fetchSite) && Objects.equals(s0.topKey, topKey)))) {
                return s0.result;
            }
            DecisionSlot s1 = cache[base + 1];
            if (s1 != null && s1.type == type
                    && ((s1.url == url && s1.host == host && s1.topHost == topHost && s1.fetchSite == fetchSite && s1.topKey == topKey)
                    || (s1.url.equals(url) && s1.host.equals(host) && s1.topHost.equals(topHost)
                        && Objects.equals(s1.fetchSite, fetchSite) && Objects.equals(s1.topKey, topKey)))) {
                return s1.result;
            }
        }
        int thirdState;
        if (fetchSite != null) {
            if ("cross-site".equals(fetchSite)) thirdState = 1;
            else if ("same-site".equals(fetchSite) || "same-origin".equals(fetchSite)) thirdState = 0;
            else thirdState = host.equals(topHost) ? 0 : -1;
        } else {
            thirdState = host.equals(topHost) ? 0 : -1;
        }
        Rule result = blockingRuleUncachedInternal(topHost, topKey, host, url, type, thirdState);
        if (cache != null && url.length() <= 1024) {
            DecisionSlot entry = new DecisionSlot(topHost, topKey, host, url, type, fetchSite, result);
            if (cache[base] == null) cache[base] = entry;
            else if (cache[base + 1] == null) cache[base + 1] = entry;
            else {
                cache[base + 1] = cache[base];
                cache[base] = entry;
            }
        }
        return result;
    }

    Rule blockingRuleUncached(String topHost, String topKey, String host, String url, int type, String fetchSite) {
        if (topHost == null || host == null || url == null) return null;
        int thirdState;
        if (fetchSite != null) {
            if ("cross-site".equals(fetchSite)) thirdState = 1;
            else if ("same-site".equals(fetchSite) || "same-origin".equals(fetchSite)) thirdState = 0;
            else thirdState = host.equals(topHost) ? 0 : -1;
        } else {
            thirdState = host.equals(topHost) ? 0 : -1;
        }
        return blockingRuleUncachedInternal(topHost, topKey, host, url, type, thirdState);
    }

    private Rule blockingRuleUncachedInternal(String topHost, String topKey, String host, String url,
                                              int type, int thirdState) {
        int urlLen = url.length();
        int pathStart = -1;
        int portStart = -1;
        Rule blocked = null;

        // 1. Host-anchored rules (single-pass right-to-left hash gather -> left-to-right RuleBucket + Scope-Bloom eval)
        if (!hosts.isEmpty()) {
            int lastDot = host.lastIndexOf('.');
            if (lastDot >= 0) {
                Object hit0 = null, hit1 = null, hit2 = null;
                ArrayList<Object> extraHits = null;
                int h = 0;
                for (int i = host.length() - 1; i > lastDot; i--) h = 31 * h + host.charAt(i);
                for (int i = lastDot; i >= 0; i--) {
                    h = 31 * h + host.charAt(i);
                    if (i == 0 || host.charAt(i - 1) == '.') {
                        Object bucket = hosts.getWithHash(host, i, h);
                        if (bucket != null) {
                            if (hit0 == null) hit0 = bucket;
                            else if (hit1 == null) hit1 = bucket;
                            else if (hit2 == null) hit2 = bucket;
                            else {
                                if (extraHits == null) extraHits = new ArrayList<>(4);
                                extraHits.add(bucket);
                            }
                        }
                    }
                }
                if (hit0 != null) {
                    long topScopeMask = 0L;
                    int hitCount = (extraHits != null) ? (3 + extraHits.size())
                            : (hit2 != null ? 3 : (hit1 != null ? 2 : 1));
                    for (int hi = hitCount - 1; hi >= 0; hi--) {
                        Object bucket = hi == 0 ? hit0 : (hi == 1 ? hit1 : (hi == 2 ? hit2 : extraHits.get(hi - 3)));
                        if (bucket instanceof Rule) {
                            Rule rule = (Rule) bucket;
                            boolean allow = rule.isAllow();
                            if (blocked != null && !allow) continue;
                            if (rule.needsParty() && thirdState < 0) {
                                thirdState = Objects.equals(topKey, siteKey(host)) ? 0 : 1;
                            }
                            int anchorPos = -1;
                            if (rule.pattern != null) {
                                if (rule.isPortAnchored()) {
                                    if (portStart < 0) portStart = anchoredPortOffset(url);
                                    anchorPos = portStart;
                                } else {
                                    if (pathStart < 0) pathStart = anchoredOffset(url);
                                    anchorPos = pathStart;
                                }
                            }
                            if (rule.appliesHost(topHost, url, anchorPos, urlLen, thirdState == 1, type)) {
                                if (allow) return null;
                                blocked = rule;
                            }
                        } else {
                            RuleBucket rb = (RuleBucket) bucket;
                            if (rb.globalAllows.length > 0
                                    && firstMatchHostRules(rb.globalAllows, topHost, topKey, host, url, urlLen, type, thirdState) != null) {
                                return null;
                            }
                            if (rb.scopedAllowMask != 0L) {
                                if (rb.scopedAllowIndex != null) {
                                    if (matchIndexedScopedRules(rb.scopedAllowIndex, topHost, topKey, host, url, urlLen, type, thirdState) != null) {
                                        return null;
                                    }
                                } else {
                                    if (topScopeMask == 0L) topScopeMask = hostSuffixBloomMask(topHost);
                                    if ((rb.scopedAllowMask & topScopeMask) != 0L
                                            && firstMatchHostRules(rb.scopedAllows, topHost, topKey, host, url, urlLen, type, thirdState) != null) {
                                        return null;
                                    }
                                }
                            }
                            if (blocked == null) {
                                if (rb.globalBlocks.length > 0) {
                                    blocked = firstMatchHostRules(rb.globalBlocks, topHost, topKey, host, url, urlLen, type, thirdState);
                                }
                                if (blocked == null && rb.scopedBlockMask != 0L) {
                                    if (rb.scopedBlockIndex != null) {
                                        blocked = matchIndexedScopedRules(rb.scopedBlockIndex, topHost, topKey, host, url, urlLen, type, thirdState);
                                    } else {
                                        if (topScopeMask == 0L) topScopeMask = hostSuffixBloomMask(topHost);
                                        if ((rb.scopedBlockMask & topScopeMask) != 0L) {
                                            blocked = firstMatchHostRules(rb.scopedBlocks, topHost, topKey, host, url, urlLen, type, thirdState);
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        int scanLen = Math.min(urlLen, FRAGMENT_SCAN_LIMIT);
        // 2. Fragment block rules (Wu-Manber sublinear skip-scan; bounded for DoS safety)
        if (blocked == null && !blockFragments.isEmpty() && scanLen >= 5) {
            blocked = scanFragmentIndex(blockFragments, topHost, topKey, host, url, scanLen, type, thirdState);
        }

        // 3. Fragment allow rules (Wu-Manber 2-gram skip-scan up to 4 chars/step; only when blocked!)
        if (blocked != null && !allowFragments.isEmpty() && scanLen >= 5) {
            if (scanFragmentIndex(allowFragments, topHost, topKey, host, url, scanLen, type, thirdState) != null) {
                return null;
            }
        }

        return blocked;
    }

    private Rule scanFragmentIndex(FragmentIndex idx, String topHost, String topKey, String host,
                                   String url, int scanLen, int type, int thirdState) {
        byte[] shift = idx.shift;
        long[] bloom = idx.bloom;
        int bMask = idx.bloomWordMask;
        if (idx.twoGramShift) {
            // Wu-Manber 2-gram branchless case-folded shift table (1 KB L1-resident; skips up to 4 chars/step)
            int i = 4;
            while (i < scanLen) {
                int jump = shift[((url.charAt(i - 1) & 31) << 5) | (url.charAt(i) & 31)];
                if (jump > 0) {
                    i += jump;
                    continue;
                }
                long code = packGram5(url, i);
                long fib = (code ^ (code >>> 17)) * 0x9E3779B97F4A7C15L;
                long check = (1L << (int) (fib >>> 58)) | (1L << (int) (fib >>> 52));
                if ((bloom[(int) (fib >>> 40) & bMask] & check) == check) {
                    Object bucket = idx.getAfterBloom(code, fib);
                    if (bucket != null) {
                        Rule matched = matchFragmentBucket(bucket, topHost, topKey, host, url, scanLen, i, type, thirdState);
                        if (matched != null) return matched;
                    }
                }
                i++;
            }
            return null;
        }
        // Wu-Manber 3-gram branchless 15-bit case-folded shift table (32 KB; skips up to 3 chars/step)
        int i = 4;
        while (i < scanLen) {
            int jump = shift[((url.charAt(i - 2) & 31) << 10) | ((url.charAt(i - 1) & 31) << 5) | (url.charAt(i) & 31)];
            if (jump > 0) {
                i += jump;
                continue;
            }
            long code = packGram5(url, i);
            long fib = (code ^ (code >>> 17)) * 0x9E3779B97F4A7C15L;
            long check = (1L << (int) (fib >>> 58)) | (1L << (int) (fib >>> 52));
            if ((bloom[(int) (fib >>> 40) & bMask] & check) == check) {
                Object bucket = idx.getAfterBloom(code, fib);
                if (bucket != null) {
                    Rule matched = matchFragmentBucket(bucket, topHost, topKey, host, url, scanLen, i, type, thirdState);
                    if (matched != null) return matched;
                }
            }
            i++;
        }
        return null;
    }

    private static long packGram5(String url, int endIdx) {
        int c0 = url.charAt(endIdx - 4); if (c0 >= 'A' && c0 <= 'Z') c0 |= 32;
        int c1 = url.charAt(endIdx - 3); if (c1 >= 'A' && c1 <= 'Z') c1 |= 32;
        int c2 = url.charAt(endIdx - 2); if (c2 >= 'A' && c2 <= 'Z') c2 |= 32;
        int c3 = url.charAt(endIdx - 1); if (c3 >= 'A' && c3 <= 'Z') c3 |= 32;
        int c4 = url.charAt(endIdx);     if (c4 >= 'A' && c4 <= 'Z') c4 |= 32;
        return (((long) (c0 & 255)) << 32)
                | (((long) (c1 & 255)) << 24)
                | (((long) (c2 & 255)) << 16)
                | (((long) (c3 & 255)) << 8)
                | (long) (c4 & 255);
    }

    private Rule matchFragmentBucket(Object bucket, String topHost, String topKey, String host,
                                     String url, int scanLen, int gramEndIdx, int type, int thirdState) {
        if (bucket instanceof Rule) {
            Rule rule = (Rule) bucket;
            if (rule.needsParty() && thirdState < 0) {
                thirdState = Objects.equals(topKey, siteKey(host)) ? 0 : 1;
            }
            return rule.appliesFragment(topHost, url, scanLen, gramEndIdx, thirdState == 1, type) ? rule : null;
        }
        Rule[] list = (Rule[]) bucket;
        for (int j = 0; j < list.length; j++) {
            Rule rule = list[j];
            if (rule.needsParty() && thirdState < 0) {
                thirdState = Objects.equals(topKey, siteKey(host)) ? 0 : 1;
            }
            if (rule.appliesFragment(topHost, url, scanLen, gramEndIdx, thirdState == 1, type)) {
                return rule;
            }
        }
        return null;
    }

    private Rule firstMatchHostRules(Rule[] list, String topHost, String topKey, String host,
                                     String url, int urlLen, int type, int thirdState) {
        int pathStart = -1;
        int portStart = -1;
        for (int j = 0; j < list.length; j++) {
            Rule rule = list[j];
            if (rule.needsParty() && thirdState < 0) {
                thirdState = Objects.equals(topKey, siteKey(host)) ? 0 : 1;
            }
            int anchorPos = -1;
            if (rule.pattern != null) {
                if (rule.isPortAnchored()) {
                    if (portStart < 0) portStart = anchoredPortOffset(url);
                    anchorPos = portStart;
                } else {
                    if (pathStart < 0) pathStart = anchoredOffset(url);
                    anchorPos = pathStart;
                }
            }
            if (rule.appliesHost(topHost, url, anchorPos, urlLen, thirdState == 1, type)) {
                return rule;
            }
        }
        return null;
    }

    private Rule matchIndexedScopedRules(HostTable index, String topHost, String topKey, String host,
                                         String url, int urlLen, int type, int thirdState) {
        if (topHost == null || topHost.isEmpty()) return null;
        int len = topHost.length();
        int h = 0;
        for (int i = len - 1; i >= 0; i--) {
            char c = topHost.charAt(i);
            if (c >= 'A' && c <= 'Z') c = (char) (c | 32);
            h = 31 * h + c;
            if (i == 0 || topHost.charAt(i - 1) == '.') {
                Object bucket = index.getIgnoreCaseWithHash(topHost, i, h);
                if (bucket == null) continue;
                if (bucket instanceof Rule) {
                    Rule rule = (Rule) bucket;
                    if (rule.needsParty() && thirdState < 0) {
                        thirdState = Objects.equals(topKey, siteKey(host)) ? 0 : 1;
                    }
                    int anchorPos = -1;
                    if (rule.pattern != null) {
                        anchorPos = rule.isPortAnchored() ? anchoredPortOffset(url) : anchoredOffset(url);
                    }
                    if (rule.appliesHost(topHost, url, anchorPos, urlLen, thirdState == 1, type)) {
                        return rule;
                    }
                } else {
                    Rule matched = firstMatchHostRules((Rule[]) bucket, topHost, topKey, host, url, urlLen, type, thirdState);
                    if (matched != null) return matched;
                }
            }
        }
        return null;
    }

    String description(Rule rule) {
        int len = rule.evidenceEnd - rule.evidenceStart;
        return len <= 0 ? "" : new String(evidence, rule.evidenceStart, len, StandardCharsets.UTF_8);
    }

    String css(String host, String url) {
        if (host == null || cosmetics.isEmpty()) return "";
        PageCssSlot[] cache = pageCssCache;
        int slot = 0;
        if (cache != null && url != null) {
            int h = host.hashCode() * 31 + url.hashCode();
            slot = mix32(h) & PAGE_CSS_CACHE_MASK;
            PageCssSlot hit = cache[slot];
            if (hit != null
                    && (hit.host == host || hit.host.equals(host))
                    && (hit.url == url || hit.url.equals(url))) {
                return hit.css;
            }
        }
        String result = exceptsPage(host, url, true) ? "" : cssForSiteOnly(host);
        if (cache != null && url != null && url.length() <= 1024) {
            cache[slot] = new PageCssSlot(host, url, result);
        }
        return result;
    }

    String cssForSiteOnly(String host) {
        if (host == null || cosmetics.isEmpty()) return "";
        CssSlot[] cache = cssCache;
        int cacheSlot = 0;
        if (cache != null) {
            cacheSlot = mix32(host.hashCode()) & CSS_CACHE_MASK;
            CssSlot hit = cache[cacheSlot];
            if (hit != null && (hit.host == host || hit.host.equals(host))) return hit.css;
        }
        String computed = computeCssForSiteUncached(host);
        if (cache != null) cache[cacheSlot] = new CssSlot(host, computed);
        return computed;
    }

    String computeCssForSiteUncached(String host) {
        if (host == null || cosmetics.isEmpty()) return "";
        int len = host.length();
        if (len == 0) return "";
        Object hit0 = null, hit1 = null;
        ArrayList<Object> extraHits = null;
        int h = 0;
        for (int i = len - 1; i >= 0; i--) {
            h = 31 * h + host.charAt(i);
            if (i == 0 || host.charAt(i - 1) == '.') {
                Object bucket = cosmetics.getWithHash(host, i, h);
                if (bucket != null) {
                    if (hit0 == null) hit0 = bucket;
                    else if (hit1 == null) hit1 = bucket;
                    else {
                        if (extraHits == null) extraHits = new ArrayList<>(4);
                        extraHits.add(bucket);
                    }
                }
            }
        }
        if (hit0 == null) return "";
        if (hit1 == null && hit0 instanceof Cosmetic) {
            Cosmetic rule = (Cosmetic) hit0;
            if (rule.allow || !rule.scope.applies(host)) return "";
            return rule.selector + "{display:none!important}\n";
        }
        Set<String> hide = null;
        Set<String> allow = null;
        if (extraHits != null) {
            for (int k = extraHits.size() - 1; k >= 0; k--) {
                Object bucket = extraHits.get(k);
                if (bucket instanceof Cosmetic) {
                    Cosmetic rule = (Cosmetic) bucket;
                    if (rule.scope.applies(host)) {
                        if (rule.allow) { if (allow == null) allow = new HashSet<>(8); allow.add(rule.selector); }
                        else { if (hide == null) hide = new LinkedHashSet<>(16); hide.add(rule.selector); }
                    }
                } else {
                    Cosmetic[] list = (Cosmetic[]) bucket;
                    for (int i = 0; i < list.length; i++) {
                        Cosmetic rule = list[i];
                        if (rule.scope.applies(host)) {
                            if (rule.allow) { if (allow == null) allow = new HashSet<>(8); allow.add(rule.selector); }
                            else { if (hide == null) hide = new LinkedHashSet<>(16); hide.add(rule.selector); }
                        }
                    }
                }
            }
        }
        for (int pass = 0; pass < 2; pass++) {
            Object bucket = (pass == 0) ? hit1 : hit0;
            if (bucket == null) continue;
            if (bucket instanceof Cosmetic) {
                Cosmetic rule = (Cosmetic) bucket;
                if (rule.scope.applies(host)) {
                    if (rule.allow) { if (allow == null) allow = new HashSet<>(8); allow.add(rule.selector); }
                    else { if (hide == null) hide = new LinkedHashSet<>(16); hide.add(rule.selector); }
                }
            } else {
                Cosmetic[] list = (Cosmetic[]) bucket;
                for (int i = 0; i < list.length; i++) {
                    Cosmetic rule = list[i];
                    if (rule.scope.applies(host)) {
                        if (rule.allow) { if (allow == null) allow = new HashSet<>(8); allow.add(rule.selector); }
                        else { if (hide == null) hide = new LinkedHashSet<>(16); hide.add(rule.selector); }
                    }
                }
            }
        }
        if (hide == null || hide.isEmpty()) return "";
        if (allow != null) hide.removeAll(allow);
        if (hide.isEmpty()) return "";
        StringBuilder rules = new StringBuilder(Math.min(96000, hide.size() * 40));
        for (String selector : hide) {
            if (rules.length() + selector.length() > 96000) break;
            rules.append(selector).append("{display:none!important}\n");
        }
        return rules.toString();
    }

    // --- Hyperion X v3 Flat Binary Cache (sectioned parallel-decodable layout, compact pure-host encoding, fused ASCII+revHash) ---

    void writeBinary(DataOutputStream out) throws IOException {
        int est = Math.max(4096, (networkCount + cosmeticCount) * 16);
        BinWriter meta = new BinWriter(Math.max(4096, exactSuffixes.size * 12 + 4096));
        BinWriter hostsA = new BinWriter(Math.max(2048, est / 3));
        BinWriter hostsB = new BinWriter(Math.max(2048, est / 3));
        BinWriter auxBuf = new BinWriter(Math.max(2048, est / 2));

        ArrayList<String> sourceList = new ArrayList<>(8);
        Map<String, Integer> sourceIds = new HashMap<>(16);
        ArrayList<Scope> scopeList = new ArrayList<>(256);
        Map<Scope, Integer> scopeIds = new HashMap<>(512);
        scopeList.add(Scope.ANY);
        scopeIds.put(Scope.ANY, 0);

        collectRulePools(hosts, sourceList, sourceIds, scopeList, scopeIds);
        collectRulePools(pageExceptions, sourceList, sourceIds, scopeList, scopeIds);
        collectRulePools(blockFragments, sourceList, sourceIds, scopeList, scopeIds);
        collectRulePools(allowFragments, sourceList, sourceIds, scopeList, scopeIds);
        collectCosmeticScopes(cosmetics, scopeList, scopeIds);

        meta.writeVarInt(sourceList.size());
        for (int i = 0; i < sourceList.size(); i++) meta.writeStr(sourceList.get(i));

        meta.writeVarInt(scopeList.size());
        for (int i = 1; i < scopeList.size(); i++) {
            Scope s = scopeList.get(i);
            meta.writeVarInt(s.include.length);
            for (int j = 0; j < s.include.length; j++) meta.writeStr(s.include[j]);
            meta.writeVarInt(s.exclude.length);
            for (int j = 0; j < s.exclude.length; j++) meta.writeStr(s.exclude[j]);
        }

        writeStringSetV2(meta, exactSuffixes);
        writeStringSetV2(meta, wildcardSuffixes);
        writeStringSetV2(meta, exceptionSuffixes);
        writeRuleHostTableV3(meta, pageExceptions, sourceIds, scopeIds);

        writeRuleHostTableSplitV3(hostsA, hostsB, hosts, sourceIds, scopeIds);

        writeFragmentIndexV3(auxBuf, blockFragments, sourceIds, scopeIds);
        writeFragmentIndexV3(auxBuf, allowFragments, sourceIds, scopeIds);
        writeCosmeticHostTableV3(auxBuf, cosmetics, scopeIds);

        out.writeInt(BINARY_MAGIC);
        out.writeInt(BINARY_VERSION);
        out.writeInt(networkCount);
        out.writeInt(cosmeticCount);
        out.writeInt(skipped);
        out.writeInt(evidence.length);
        out.write(evidence);
        out.writeInt(meta.len);
        out.write(meta.buf, 0, meta.len);
        out.writeInt(hosts.size);
        out.writeInt(hostsA.len);
        out.write(hostsA.buf, 0, hostsA.len);
        out.writeInt(hostsB.len);
        out.write(hostsB.buf, 0, hostsB.len);
        out.writeInt(auxBuf.len);
        out.write(auxBuf.buf, 0, auxBuf.len);
        out.writeInt(BINARY_END);
    }

    static FilterRules readBinary(DataInputStream in) throws IOException {
        if (in.readInt() != BINARY_MAGIC || in.readInt() != BINARY_VERSION) {
            throw new IOException("Incompatible filter cache");
        }
        int networkCount = in.readInt();
        int cosmeticCount = in.readInt();
        int skipped = in.readInt();
        int evLen = in.readInt();
        if (evLen < 0 || evLen > MAX_EVIDENCE_BYTES) throw new IOException("Invalid evidence size");
        byte[] evidence = new byte[evLen];
        in.readFully(evidence);
        int metaLen = in.readInt();
        if (metaLen < 2 || metaLen > MAX_BINARY_BLOB_BYTES) throw new IOException("Invalid meta section");
        byte[] metaBlob = new byte[metaLen];
        in.readFully(metaBlob);
        int totalHosts = in.readInt();
        if (totalHosts < 0 || totalHosts > MAX_BINARY_ITEMS) throw new IOException("Invalid hosts count");
        int hostsALen = in.readInt();
        if (hostsALen < 1 || hostsALen > MAX_BINARY_BLOB_BYTES) throw new IOException("Invalid hostsA section");
        byte[] hostsABlob = new byte[hostsALen];
        in.readFully(hostsABlob);
        int hostsBLen = in.readInt();
        if (hostsBLen < 1 || hostsBLen > MAX_BINARY_BLOB_BYTES) throw new IOException("Invalid hostsB section");
        byte[] hostsBBlob = new byte[hostsBLen];
        in.readFully(hostsBBlob);
        int auxLen = in.readInt();
        if (auxLen < 3 || auxLen > MAX_BINARY_BLOB_BYTES) throw new IOException("Invalid aux section");
        byte[] auxBlob = new byte[auxLen];
        in.readFully(auxBlob);
        if ((long) metaLen + hostsALen + hostsBLen + auxLen > MAX_BINARY_BLOB_BYTES) throw new IOException("Filter cache too large");
        if (in.readInt() != BINARY_END) throw new IOException("Truncated filter cache");

        BinReader mr = new BinReader(metaBlob);

        int srcCount = mr.readVarInt();
        if (srcCount < 0 || srcCount > 1024) throw new IOException("Invalid source pool");
        String[] sources = new String[srcCount];
        for (int i = 0; i < srcCount; i++) sources[i] = mr.readStr();

        int scopeCount = mr.readVarInt();
        if (scopeCount < 1 || scopeCount > MAX_BINARY_ITEMS) throw new IOException("Invalid scope pool");
        Scope[] scopes = new Scope[scopeCount];
        scopes[0] = Scope.ANY;
        for (int i = 1; i < scopeCount; i++) {
            int incLen = mr.readVarInt();
            if (incLen < 0 || incLen > 4096) throw new IOException("Invalid scope include");
            String[] inc = incLen == 0 ? Scope.EMPTY : new String[incLen];
            for (int j = 0; j < incLen; j++) {
                inc[j] = mr.readStr();
                if (inc[j] == null) throw new IOException("Null scope include");
            }
            int excLen = mr.readVarInt();
            if (excLen < 0 || excLen > 4096) throw new IOException("Invalid scope exclude");
            String[] exc = excLen == 0 ? Scope.EMPTY : new String[excLen];
            for (int j = 0; j < excLen; j++) {
                exc[j] = mr.readStr();
                if (exc[j] == null) throw new IOException("Null scope exclude");
            }
            scopes[i] = new Scope(inc, exc);
        }

        StringSet exact = readStringSetV2(mr);
        StringSet wild = readStringSetV2(mr);
        StringSet exc = readStringSetV2(mr);
        HostTable pageExceptions = readRuleHostTableV3(mr, sources, scopes, evLen, false);
        if (mr.pos != metaLen) throw new IOException("Corrupt meta section tail");

        HostTable hosts;
        FragmentIndex blockFragments;
        FragmentIndex allowFragments;
        HostTable cosmetics;

        if (totalHosts > 8192 && Runtime.getRuntime().availableProcessors() >= 3) {
            final DecodedChunk[] chunkA = new DecodedChunk[1];
            final Object[] auxResult = new Object[3];
            final IOException[] errs = new IOException[2];
            Thread workerA = new Thread(() -> {
                try {
                    BinReader ar = new BinReader(hostsABlob);
                    chunkA[0] = readRuleChunkV3(ar, sources, scopes, evLen, true);
                    if (ar.pos != hostsALen) throw new IOException("Corrupt hostsA section tail");
                } catch (IOException e) {
                    errs[0] = e;
                }
            }, "aiko-filter-hostsA");
            Thread workerAux = new Thread(() -> {
                try {
                    BinReader ar = new BinReader(auxBlob);
                    auxResult[0] = readFragmentIndexV3(ar, sources, scopes, evLen);
                    auxResult[1] = readFragmentIndexV3(ar, sources, scopes, evLen);
                    auxResult[2] = readCosmeticHostTableV3(ar, scopes);
                    if (ar.pos != auxLen) throw new IOException("Corrupt aux section tail");
                } catch (IOException e) {
                    errs[1] = e;
                }
            }, "aiko-filter-aux");
            workerA.start();
            workerAux.start();
            DecodedChunk chunkB;
            try {
                BinReader br = new BinReader(hostsBBlob);
                chunkB = readRuleChunkV3(br, sources, scopes, evLen, true);
                if (br.pos != hostsBLen) throw new IOException("Corrupt hostsB section tail");
            } finally {
                try { workerA.join(); } catch (InterruptedException ignored) { Thread.currentThread().interrupt(); }
                try { workerAux.join(); } catch (InterruptedException ignored) { Thread.currentThread().interrupt(); }
            }
            if (errs[0] != null) throw errs[0];
            if (errs[1] != null) throw errs[1];
            DecodedChunk ca = chunkA[0];
            if (ca.count + chunkB.count != totalHosts) throw new IOException("Hosts split count mismatch");
            hosts = new HostTable(totalHosts);
            for (int i = 0; i < ca.count; i++) hosts.putDirectWithRawHash(ca.keys[i], ca.rawHashes[i], ca.vals[i]);
            for (int i = 0; i < chunkB.count; i++) hosts.putDirectWithRawHash(chunkB.keys[i], chunkB.rawHashes[i], chunkB.vals[i]);
            blockFragments = (FragmentIndex) auxResult[0];
            allowFragments = (FragmentIndex) auxResult[1];
            cosmetics = (HostTable) auxResult[2];
        } else {
            BinReader ra = new BinReader(hostsABlob);
            DecodedChunk ca = readRuleChunkV3(ra, sources, scopes, evLen, true);
            if (ra.pos != hostsALen) throw new IOException("Corrupt hostsA section tail");
            BinReader rb = new BinReader(hostsBBlob);
            DecodedChunk cb = readRuleChunkV3(rb, sources, scopes, evLen, true);
            if (rb.pos != hostsBLen) throw new IOException("Corrupt hostsB section tail");
            if (ca.count + cb.count != totalHosts) throw new IOException("Hosts split count mismatch");
            hosts = totalHosts == 0 ? HostTable.EMPTY : new HostTable(totalHosts);
            for (int i = 0; i < ca.count; i++) hosts.putDirectWithRawHash(ca.keys[i], ca.rawHashes[i], ca.vals[i]);
            for (int i = 0; i < cb.count; i++) hosts.putDirectWithRawHash(cb.keys[i], cb.rawHashes[i], cb.vals[i]);
            BinReader ar = new BinReader(auxBlob);
            blockFragments = readFragmentIndexV3(ar, sources, scopes, evLen);
            allowFragments = readFragmentIndexV3(ar, sources, scopes, evLen);
            cosmetics = readCosmeticHostTableV3(ar, scopes);
            if (ar.pos != auxLen) throw new IOException("Corrupt aux section tail");
        }
        return new FilterRules(hosts, pageExceptions, cosmetics, blockFragments, allowFragments,
                exact, wild, exc, evidence, networkCount, cosmeticCount, skipped);
    }

    private static void collectRulePools(HostTable table, List<String> srcList, Map<String, Integer> srcIds,
                                         List<Scope> scopeList, Map<Scope, Integer> scopeIds) {
        Object[] vals = table.values;
        for (int i = 0; i < vals.length; i++) {
            Object v = vals[i];
            if (v == null) continue;
            if (v instanceof Rule) {
                Rule rule = (Rule) v;
                registerSource(rule.source, srcList, srcIds);
                registerScope(rule.scope, scopeList, scopeIds);
            } else if (v instanceof RuleBucket) {
                RuleBucket rb = (RuleBucket) v;
                collectRuleArray(rb.globalAllows, srcList, srcIds, scopeList, scopeIds);
                collectRuleArray(rb.scopedAllows, srcList, srcIds, scopeList, scopeIds);
                collectRuleArray(rb.globalBlocks, srcList, srcIds, scopeList, scopeIds);
                collectRuleArray(rb.scopedBlocks, srcList, srcIds, scopeList, scopeIds);
            } else {
                Rule[] arr = (Rule[]) v;
                collectRuleArray(arr, srcList, srcIds, scopeList, scopeIds);
            }
        }
    }

    private static void collectRuleArray(Rule[] arr, List<String> srcList, Map<String, Integer> srcIds,
                                         List<Scope> scopeList, Map<Scope, Integer> scopeIds) {
        for (int j = 0; j < arr.length; j++) {
            registerSource(arr[j].source, srcList, srcIds);
            registerScope(arr[j].scope, scopeList, scopeIds);
        }
    }

    private static void collectRulePools(FragmentIndex index, List<String> srcList, Map<String, Integer> srcIds,
                                         List<Scope> scopeList, Map<Scope, Integer> scopeIds) {
        Object[] vals = index.values;
        for (int i = 0; i < vals.length; i++) {
            Object v = vals[i];
            if (v == null) continue;
            if (v instanceof Rule) {
                Rule rule = (Rule) v;
                registerSource(rule.source, srcList, srcIds);
                registerScope(rule.scope, scopeList, scopeIds);
            } else {
                Rule[] arr = (Rule[]) v;
                for (int j = 0; j < arr.length; j++) {
                    registerSource(arr[j].source, srcList, srcIds);
                    registerScope(arr[j].scope, scopeList, scopeIds);
                }
            }
        }
    }

    private static void collectCosmeticScopes(HostTable table, List<Scope> scopeList, Map<Scope, Integer> scopeIds) {
        Object[] vals = table.values;
        for (int i = 0; i < vals.length; i++) {
            Object v = vals[i];
            if (v == null) continue;
            if (v instanceof Cosmetic) {
                registerScope(((Cosmetic) v).scope, scopeList, scopeIds);
            } else {
                Cosmetic[] arr = (Cosmetic[]) v;
                for (int j = 0; j < arr.length; j++) registerScope(arr[j].scope, scopeList, scopeIds);
            }
        }
    }

    private static void registerSource(String source, List<String> list, Map<String, Integer> ids) {
        if (source != null && !ids.containsKey(source) && list.size() < 255) {
            ids.put(source, list.size());
            list.add(source);
        }
    }

    private static void registerScope(Scope scope, List<Scope> list, Map<Scope, Integer> ids) {
        if (scope != null && scope != Scope.ANY && !ids.containsKey(scope)) {
            ids.put(scope, list.size());
            list.add(scope);
        }
    }

    private static final class BinWriter {
        byte[] buf;
        int len;

        BinWriter(int initialCap) {
            buf = new byte[Math.max(256, initialCap)];
        }

        private void ensure(int extra) {
            int need = len + extra;
            if (need <= buf.length) return;
            int next = buf.length;
            while (next < need) next = next < (1 << 21) ? next << 1 : next + (next >>> 1);
            buf = Arrays.copyOf(buf, next);
        }

        void writeByte(int v) {
            ensure(1);
            buf[len++] = (byte) v;
        }

        void writeInt(int v) {
            ensure(4);
            int p = len;
            buf[p] = (byte) (v >>> 24);
            buf[p + 1] = (byte) (v >>> 16);
            buf[p + 2] = (byte) (v >>> 8);
            buf[p + 3] = (byte) v;
            len = p + 4;
        }

        void writeLong(long v) {
            ensure(8);
            int p = len;
            buf[p] = (byte) (v >>> 56);
            buf[p + 1] = (byte) (v >>> 48);
            buf[p + 2] = (byte) (v >>> 40);
            buf[p + 3] = (byte) (v >>> 32);
            buf[p + 4] = (byte) (v >>> 24);
            buf[p + 5] = (byte) (v >>> 16);
            buf[p + 6] = (byte) (v >>> 8);
            buf[p + 7] = (byte) v;
            len = p + 8;
        }

        void writeBytes(byte[] src, int off, int count) {
            if (count <= 0) return;
            ensure(count);
            System.arraycopy(src, off, buf, len, count);
            len += count;
        }

        void writeVarInt(int v) {
            ensure(5);
            int p = len;
            while ((v & ~0x7F) != 0) {
                buf[p++] = (byte) ((v & 0x7F) | 0x80);
                v >>>= 7;
            }
            buf[p++] = (byte) v;
            len = p;
        }

        // Encoding: 0 = null, (len<<1)|0 = ASCII (len bytes, >=1), (len<<1)|1 = UTF-8 (len bytes)
        // Empty string encoded as 2 ((0<<1)|0 -> wait: 0=null, 1="", else ((byteLen+1)<<1) | utf8Flag)
        void writeStr(String s) {
            if (s == null) {
                writeVarInt(0);
                return;
            }
            int n = s.length();
            if (n == 0) {
                writeVarInt(1);
                return;
            }
            boolean ascii = true;
            for (int i = 0; i < n; i++) {
                if (s.charAt(i) >= 0x80) { ascii = false; break; }
            }
            if (ascii) {
                writeVarInt((n + 1) << 1);
                ensure(n);
                int p = len;
                byte[] b = buf;
                for (int i = 0; i < n; i++) b[p++] = (byte) s.charAt(i);
                len = p;
            } else {
                byte[] bytes = s.getBytes(StandardCharsets.UTF_8);
                writeVarInt(((bytes.length + 1) << 1) | 1);
                writeBytes(bytes, 0, bytes.length);
            }
        }
    }

    private static final class BinReader {
        final byte[] buf;
        int pos;
        int lastRevHash;

        BinReader(byte[] buf) { this.buf = buf; }

        private void check(int n) throws IOException {
            if (n < 0 || pos + n > buf.length) throw new IOException("Truncated filter cache");
        }

        int readUnsignedByte() throws IOException {
            check(1);
            return buf[pos++] & 0xFF;
        }

        int readInt() throws IOException {
            check(4);
            int p = pos;
            byte[] b = buf;
            pos = p + 4;
            return ((b[p] & 0xFF) << 24)
                    | ((b[p + 1] & 0xFF) << 16)
                    | ((b[p + 2] & 0xFF) << 8)
                    | (b[p + 3] & 0xFF);
        }

        long readLong() throws IOException {
            check(8);
            int p = pos;
            byte[] b = buf;
            pos = p + 8;
            return (((long) (b[p] & 0xFF)) << 56)
                    | (((long) (b[p + 1] & 0xFF)) << 48)
                    | (((long) (b[p + 2] & 0xFF)) << 40)
                    | (((long) (b[p + 3] & 0xFF)) << 32)
                    | (((long) (b[p + 4] & 0xFF)) << 24)
                    | (((long) (b[p + 5] & 0xFF)) << 16)
                    | (((long) (b[p + 6] & 0xFF)) << 8)
                    | ((long) (b[p + 7] & 0xFF));
        }

        byte[] readBytes(int n) throws IOException {
            check(n);
            if (n == 0) return new byte[0];
            byte[] out = Arrays.copyOfRange(buf, pos, pos + n);
            pos += n;
            return out;
        }

        int readVarInt() throws IOException {
            int p = pos;
            byte[] b = buf;
            int lim = b.length;
            if (p < lim) {
                int v = b[p++];
                if (v >= 0) { pos = p; return v; }
                int result = v & 0x7F;
                if (p < lim) {
                    v = b[p++];
                    if (v >= 0) { pos = p; return result | (v << 7); }
                    result |= (v & 0x7F) << 7;
                    int shift = 14;
                    for (int i = 2; i < 5; i++) {
                        if (p >= lim) throw new IOException("Truncated varint");
                        v = b[p++];
                        result |= (v & 0x7F) << shift;
                        if (v >= 0) { pos = p; return result; }
                        shift += 7;
                    }
                    throw new IOException("Corrupt varint");
                }
            }
            throw new IOException("Truncated varint");
        }

        String readStr() throws IOException {
            int tag = readVarInt();
            if (tag == 0) return null;
            if (tag == 1) return "";
            boolean utf8 = (tag & 1) != 0;
            int len = (tag >>> 1) - 1;
            if (len < 0 || len > 262_144) throw new IOException("String too large");
            check(len);
            int p = pos;
            pos = p + len;
            return new String(buf, p, len, utf8 ? StandardCharsets.UTF_8 : StandardCharsets.ISO_8859_1);
        }

        String readHostStrWithRevHash() throws IOException {
            int tag = readVarInt();
            if (tag == 0) return null;
            if (tag == 1) {
                lastRevHash = 0;
                return "";
            }
            boolean utf8 = (tag & 1) != 0;
            int len = (tag >>> 1) - 1;
            if (len < 0 || len > 262_144) throw new IOException("String too large");
            check(len);
            int p = pos;
            pos = p + len;
            if (!utf8) {
                int h = 0;
                byte[] b = buf;
                for (int i = p + len - 1; i >= p; i--) h = 31 * h + (b[i] & 0xFF);
                lastRevHash = h;
                return new String(b, p, len, StandardCharsets.ISO_8859_1);
            }
            String s = new String(buf, p, len, StandardCharsets.UTF_8);
            lastRevHash = revHashRange(s, 0, s.length());
            return s;
        }
    }

    private static void writeStringSetV2(BinWriter w, StringSet set) {
        w.writeVarInt(set.size);
        for (int i = 0; i < set.keys.length; i++) {
            String k = set.keys[i];
            if (k != null) w.writeStr(k);
        }
    }

    private static StringSet readStringSetV2(BinReader r) throws IOException {
        int count = r.readVarInt();
        if (count < 0 || count > MAX_BINARY_ITEMS) throw new IOException("Invalid set size");
        if (count == 0) return StringSet.EMPTY;
        StringSet.Builder b = new StringSet.Builder(count);
        for (int i = 0; i < count; i++) {
            String k = r.readStr();
            if (k == null) throw new IOException("Null suffix key");
            b.add(k);
        }
        return b.build();
    }

    private static void writeRuleV3(BinWriter w, Rule r, Map<String, Integer> sourceIds, Map<Scope, Integer> scopeIds) {
        w.writeInt(r.mask);
        w.writeVarInt(r.evidenceStart);
        w.writeVarInt(r.evidenceEnd - r.evidenceStart);
        Integer srcId = r.source == null ? null : sourceIds.get(r.source);
        w.writeByte(srcId == null || srcId >= 255 ? 0xFF : srcId);
        if (r.pattern == null) {
            w.writeByte(0);
        } else if (r.pattern instanceof String) {
            w.writeByte(1);
            w.writeStr((String) r.pattern);
        } else {
            GlobPattern gp = (GlobPattern) r.pattern;
            w.writeByte(2);
            w.writeByte((gp.anchorStart ? 1 : 0) | (gp.anchorEnd ? 2 : 0) | (gp.parts.length << 2));
            for (int i = 0; i < gp.parts.length; i++) w.writeStr(gp.parts[i]);
        }
        Integer scId = r.scope == Scope.ANY ? Integer.valueOf(0) : scopeIds.get(r.scope);
        w.writeVarInt(scId == null ? 0 : scId);
    }

    private static Rule readRuleV3(BinReader r, String[] sources, Scope[] scopes, int evidenceLen) throws IOException {
        int mask = r.readInt();
        int evStart = r.readVarInt();
        int evLen = r.readVarInt();
        if (evStart < 0 || evLen < 0 || (long) evStart + evLen > evidenceLen) {
            throw new IOException("Invalid evidence span");
        }
        int evEnd = evStart + evLen;
        int srcIdx = r.readUnsignedByte();
        if (srcIdx != 0xFF && srcIdx >= sources.length) throw new IOException("Invalid source index");
        String source = srcIdx == 0xFF ? null : sources[srcIdx];
        int patType = r.readUnsignedByte();
        Object pattern;
        if (patType == 0) {
            pattern = null;
        } else if (patType == 1) {
            pattern = r.readStr();
            if (pattern == null) throw new IOException("Missing literal pattern");
        } else if (patType == 2) {
            int hdr = r.readUnsignedByte();
            boolean aStart = (hdr & 1) != 0;
            boolean aEnd = (hdr & 2) != 0;
            int count = hdr >>> 2;
            if (count < 1 || count > 3) throw new IOException("Invalid glob parts");
            String[] parts = new String[count];
            for (int i = 0; i < count; i++) {
                String p = r.readStr();
                if (p == null) throw new IOException("Missing glob part");
                parts[i] = p;
            }
            pattern = new GlobPattern(parts, aStart, aEnd);
        } else {
            throw new IOException("Invalid pattern type");
        }
        int scIdx = r.readVarInt();
        if (scIdx < 0 || scIdx >= scopes.length) throw new IOException("Invalid scope index");
        Scope scope = scopes[scIdx];
        return new Rule(pattern, scope, mask, source, evStart, evEnd);
    }

    private static void writeRuleHostTableV3(BinWriter w, HostTable table, Map<String, Integer> sourceIds,
                                             Map<Scope, Integer> scopeIds) {
        w.writeVarInt(table.size);
        for (int i = 0; i < table.keys.length; i++) {
            String k = table.keys[i];
            if (k == null) continue;
            writeRuleHostEntryV3(w, k, table.values[i], sourceIds, scopeIds);
        }
    }

    private static void writeRuleHostTableSplitV3(BinWriter wA, BinWriter wB, HostTable table,
                                                  Map<String, Integer> sourceIds, Map<Scope, Integer> scopeIds) {
        int half = table.size >>> 1;
        int rest = table.size - half;
        wA.writeVarInt(half);
        wB.writeVarInt(rest);
        int written = 0;
        for (int i = 0; i < table.keys.length; i++) {
            String k = table.keys[i];
            if (k == null) continue;
            BinWriter target = (written < half) ? wA : wB;
            writeRuleHostEntryV3(target, k, table.values[i], sourceIds, scopeIds);
            written++;
        }
    }

    private static void writeRuleHostEntryV3(BinWriter w, String k, Object v,
                                             Map<String, Integer> sourceIds, Map<Scope, Integer> scopeIds) {
        w.writeStr(k);
        if (v instanceof Rule) {
            Rule rule = (Rule) v;
            if (rule.pattern == null && rule.scope == Scope.ANY) {
                w.writeVarInt(0);
                w.writeInt(rule.mask);
                w.writeVarInt(rule.evidenceStart);
                w.writeVarInt(rule.evidenceEnd - rule.evidenceStart);
                Integer srcId = rule.source == null ? null : sourceIds.get(rule.source);
                w.writeByte(srcId == null || srcId >= 255 ? 0xFF : srcId);
            } else {
                w.writeVarInt(1);
                writeRuleV3(w, rule, sourceIds, scopeIds);
            }
        } else if (v instanceof RuleBucket) {
            RuleBucket rb = (RuleBucket) v;
            int total = rb.globalAllows.length + rb.scopedAllows.length + rb.globalBlocks.length + rb.scopedBlocks.length;
            w.writeVarInt(total);
            for (int j = 0; j < rb.globalAllows.length; j++) writeRuleV3(w, rb.globalAllows[j], sourceIds, scopeIds);
            for (int j = 0; j < rb.scopedAllows.length; j++) writeRuleV3(w, rb.scopedAllows[j], sourceIds, scopeIds);
            for (int j = 0; j < rb.globalBlocks.length; j++) writeRuleV3(w, rb.globalBlocks[j], sourceIds, scopeIds);
            for (int j = 0; j < rb.scopedBlocks.length; j++) writeRuleV3(w, rb.scopedBlocks[j], sourceIds, scopeIds);
        } else {
            Rule[] arr = (Rule[]) v;
            w.writeVarInt(arr.length);
            for (int j = 0; j < arr.length; j++) writeRuleV3(w, arr[j], sourceIds, scopeIds);
        }
    }

    private static final class DecodedChunk {
        final String[] keys;
        final int[] rawHashes;
        final Object[] vals;
        final int count;
        DecodedChunk(String[] keys, int[] rawHashes, Object[] vals, int count) {
            this.keys = keys;
            this.rawHashes = rawHashes;
            this.vals = vals;
            this.count = count;
        }
    }

    private static DecodedChunk readRuleChunkV3(BinReader r, String[] sources, Scope[] scopes,
                                                int evidenceLen, boolean bucketize) throws IOException {
        int count = r.readVarInt();
        if (count < 0 || count > MAX_BINARY_ITEMS) throw new IOException("Invalid host chunk");
        String[] keys = new String[count];
        int[] rawHashes = new int[count];
        Object[] vals = new Object[count];
        for (int i = 0; i < count; i++) {
            String key = r.readHostStrWithRevHash();
            if (key == null) throw new IOException("Missing host key");
            keys[i] = key;
            rawHashes[i] = r.lastRevHash;
            int n = r.readVarInt();
            if (n < 0 || n > 65536) throw new IOException("Invalid bucket length");
            if (n == 0) {
                int mask = r.readInt();
                int evStart = r.readVarInt();
                int evLen = r.readVarInt();
                if (evStart < 0 || evLen < 0 || (long) evStart + evLen > evidenceLen) {
                    throw new IOException("Invalid evidence span");
                }
                int srcIdx = r.readUnsignedByte();
                if (srcIdx != 0xFF && srcIdx >= sources.length) throw new IOException("Invalid source index");
                vals[i] = new Rule(null, Scope.ANY, mask, srcIdx == 0xFF ? null : sources[srcIdx], evStart, evStart + evLen);
            } else if (n == 1) {
                vals[i] = readRuleV3(r, sources, scopes, evidenceLen);
            } else {
                Rule[] arr = new Rule[n];
                for (int j = 0; j < n; j++) arr[j] = readRuleV3(r, sources, scopes, evidenceLen);
                vals[i] = bucketize ? RuleBucket.from(arr) : arr;
            }
        }
        return new DecodedChunk(keys, rawHashes, vals, count);
    }

    private static HostTable readRuleHostTableV3(BinReader r, String[] sources, Scope[] scopes, int evidenceLen,
                                                 boolean bucketize) throws IOException {
        DecodedChunk chunk = readRuleChunkV3(r, sources, scopes, evidenceLen, bucketize);
        if (chunk.count == 0) return HostTable.EMPTY;
        HostTable table = new HostTable(chunk.count);
        for (int i = 0; i < chunk.count; i++) {
            table.putDirectWithRawHash(chunk.keys[i], chunk.rawHashes[i], chunk.vals[i]);
        }
        return table;
    }

    private static void writeFragmentIndexV3(BinWriter w, FragmentIndex idx, Map<String, Integer> sourceIds,
                                             Map<Scope, Integer> scopeIds) {
        w.writeVarInt(idx.size);
        for (int i = 0; i < idx.values.length; i++) {
            Object v = idx.values[i];
            if (v == null) continue;
            w.writeLong(idx.keys[i]);
            if (v instanceof Rule) {
                w.writeVarInt(1);
                writeRuleV3(w, (Rule) v, sourceIds, scopeIds);
            } else {
                Rule[] arr = (Rule[]) v;
                w.writeVarInt(arr.length);
                for (int j = 0; j < arr.length; j++) writeRuleV3(w, arr[j], sourceIds, scopeIds);
            }
        }
    }

    private static FragmentIndex readFragmentIndexV3(BinReader r, String[] sources, Scope[] scopes, int evidenceLen)
            throws IOException {
        int count = r.readVarInt();
        if (count < 0 || count > MAX_BINARY_ITEMS) throw new IOException("Invalid fragment index");
        if (count == 0) return FragmentIndex.EMPTY;
        FragmentIndex index = new FragmentIndex(count);
        for (int i = 0; i < count; i++) {
            long key = r.readLong();
            int n = r.readVarInt();
            if (n < 1 || n > 65536) throw new IOException("Invalid fragment bucket");
            Object val;
            if (n == 1) {
                val = readRuleV3(r, sources, scopes, evidenceLen);
            } else {
                Rule[] arr = new Rule[n];
                for (int j = 0; j < n; j++) arr[j] = readRuleV3(r, sources, scopes, evidenceLen);
                val = arr;
            }
            index.putDirect(key, val);
        }
        return index;
    }

    private static void writeCosmeticHostTableV3(BinWriter w, HostTable table, Map<Scope, Integer> scopeIds) {
        w.writeVarInt(table.size);
        for (int i = 0; i < table.keys.length; i++) {
            String k = table.keys[i];
            if (k == null) continue;
            w.writeStr(k);
            Object v = table.values[i];
            if (v instanceof Cosmetic) {
                w.writeVarInt(1);
                writeCosmeticV3(w, (Cosmetic) v, scopeIds);
            } else {
                Cosmetic[] arr = (Cosmetic[]) v;
                w.writeVarInt(arr.length);
                for (int j = 0; j < arr.length; j++) writeCosmeticV3(w, arr[j], scopeIds);
            }
        }
    }

    private static void writeCosmeticV3(BinWriter w, Cosmetic c, Map<Scope, Integer> scopeIds) {
        w.writeByte(c.allow ? 1 : 0);
        w.writeStr(c.selector);
        Integer scId = c.scope == Scope.ANY ? Integer.valueOf(0) : scopeIds.get(c.scope);
        w.writeVarInt(scId == null ? 0 : scId);
    }

    private static HostTable readCosmeticHostTableV3(BinReader r, Scope[] scopes) throws IOException {
        int count = r.readVarInt();
        if (count < 0 || count > MAX_BINARY_ITEMS) throw new IOException("Invalid cosmetic table");
        if (count == 0) return HostTable.EMPTY;
        HostTable table = new HostTable(count);
        for (int i = 0; i < count; i++) {
            String key = r.readHostStrWithRevHash();
            if (key == null) throw new IOException("Missing cosmetic host key");
            int rawRevHash = r.lastRevHash;
            int n = r.readVarInt();
            if (n < 1 || n > 65536) throw new IOException("Invalid cosmetic bucket");
            Object val;
            if (n == 1) {
                val = readCosmeticV3(r, scopes);
            } else {
                Cosmetic[] arr = new Cosmetic[n];
                for (int j = 0; j < n; j++) arr[j] = readCosmeticV3(r, scopes);
                val = arr;
            }
            table.putDirectWithRawHash(key, rawRevHash, val);
        }
        return table;
    }

    private static Cosmetic readCosmeticV3(BinReader r, Scope[] scopes) throws IOException {
        boolean allow = r.readUnsignedByte() != 0;
        String selector = r.readStr();
        if (selector == null) throw new IOException("Missing cosmetic selector");
        int scIdx = r.readVarInt();
        if (scIdx < 0 || scIdx >= scopes.length) throw new IOException("Invalid cosmetic scope index");
        Scope scope = scopes[scIdx];
        return new Cosmetic(scope, selector, allow);
    }

    // --- Compact Data Structures ---

    private static final class StringSet {
        static final StringSet EMPTY = new StringSet(new String[0], 0);
        final String[] keys;
        final int size;
        private final int mask;

        StringSet(String[] keys, int size) {
            this.keys = keys;
            this.size = size;
            this.mask = keys.length - 1;
        }

        boolean isEmpty() { return size == 0; }

        boolean contains(String s, int start) {
            if (size == 0) return false;
            int len = s.length() - start;
            int slot = mix32(hashRange(s, start, s.length())) & mask;
            for (;;) {
                String k = keys[slot];
                if (k == null) return false;
                if (k.length() == len && s.regionMatches(start, k, 0, len)) return true;
                slot = (slot + 1) & mask;
            }
        }

        static final class Builder {
            private String[] keys;
            private int size;

            Builder(int expected) {
                int cap = expected <= 0 ? 16 : nextPow2(Math.max(16, expected * 2));
                keys = new String[cap];
            }

            void add(String s) {
                if ((size + 1) * 2 >= keys.length) grow();
                int mask = keys.length - 1;
                int slot = mix32(hashRange(s, 0, s.length())) & mask;
                for (;;) {
                    String k = keys[slot];
                    if (k == null) {
                        keys[slot] = s;
                        size++;
                        return;
                    }
                    if (k.equals(s)) return;
                    slot = (slot + 1) & mask;
                }
            }

            private void grow() {
                String[] old = keys;
                keys = new String[old.length << 1];
                int mask = keys.length - 1;
                for (int i = 0; i < old.length; i++) {
                    String k = old[i];
                    if (k == null) continue;
                    int slot = mix32(hashRange(k, 0, k.length())) & mask;
                    while (keys[slot] != null) slot = (slot + 1) & mask;
                    keys[slot] = k;
                }
            }

            StringSet build() {
                return size == 0 ? EMPTY : new StringSet(keys, size);
            }
        }
    }

    private static final class HostTable {
        static final HostTable EMPTY = new HostTable();
        final String[] keys;
        final Object[] values;
        final int[] hashes;
        final long[] bloom;
        final int bloomWordMask;
        final int size;
        private final int mask;

        private HostTable() {
            keys = new String[0];
            values = new Object[0];
            hashes = new int[0];
            bloom = new long[0];
            bloomWordMask = 0;
            size = 0;
            mask = 0;
        }

        HostTable(int expectedSize) {
            int cap = nextPow2(Math.max(16, expectedSize * 2));
            keys = new String[cap];
            values = new Object[cap];
            hashes = new int[cap];
            int bWords = Math.max(8, Math.min(8192, nextPow2(Math.max(8, expectedSize >>> 2))));
            bloom = new long[bWords];
            bloomWordMask = bWords - 1;
            size = expectedSize;
            mask = cap - 1;
        }

        private HostTable(String[] keys, Object[] values, int size) {
            this.keys = keys;
            this.values = values;
            this.hashes = new int[keys.length];
            int bWords = Math.max(8, Math.min(8192, nextPow2(Math.max(8, size >>> 2))));
            this.bloom = new long[bWords];
            this.bloomWordMask = bWords - 1;
            this.size = size;
            this.mask = keys.length - 1;
            for (int i = 0; i < keys.length; i++) {
                String k = keys[i];
                if (k == null) continue;
                int h = mix32(revHashRange(k, 0, k.length()));
                this.hashes[i] = h;
                long check = (1L << (h >>> 13)) | (1L << (h >>> 19));
                this.bloom[h & this.bloomWordMask] |= check;
            }
        }

        boolean isEmpty() { return size == 0; }

        void putDirect(String key, Object val) {
            putDirectWithRawHash(key, revHashRange(key, 0, key.length()), val);
        }

        void putDirectWithRawHash(String key, int rawRevHash, Object val) {
            int h = mix32(rawRevHash);
            long check = (1L << (h >>> 13)) | (1L << (h >>> 19));
            bloom[h & bloomWordMask] |= check;
            int slot = h & mask;
            while (keys[slot] != null) slot = (slot + 1) & mask;
            keys[slot] = key;
            values[slot] = val;
            hashes[slot] = h;
        }

        Object get(String host, int start) {
            if (size == 0) return null;
            return getWithHash(host, start, revHashRange(host, start, host.length()));
        }

        Object getWithHash(String host, int start, int rawRevHash) {
            if (size == 0) return null;
            int len = host.length() - start;
            int h = mix32(rawRevHash);
            long check = (1L << (h >>> 13)) | (1L << (h >>> 19));
            if ((bloom[h & bloomWordMask] & check) != check) return null;
            int slot = h & mask;
            for (;;) {
                String k = keys[slot];
                if (k == null) return null;
                if (hashes[slot] == h && k.length() == len && host.regionMatches(start, k, 0, len)) return values[slot];
                slot = (slot + 1) & mask;
            }
        }

        Object getIgnoreCaseWithHash(String host, int start, int rawLowerRevHash) {
            if (size == 0) return null;
            int len = host.length() - start;
            int h = mix32(rawLowerRevHash);
            long check = (1L << (h >>> 13)) | (1L << (h >>> 19));
            if ((bloom[h & bloomWordMask] & check) != check) return null;
            int slot = h & mask;
            for (;;) {
                String k = keys[slot];
                if (k == null) return null;
                if (hashes[slot] == h && k.length() == len && equalsAsciiLower(host, start, k)) return values[slot];
                slot = (slot + 1) & mask;
            }
        }

        static final class Builder {
            private String[] keys;
            private Object[] values;
            private int size;

            Builder(int initialCap) {
                int cap = nextPow2(Math.max(16, initialCap));
                keys = new String[cap];
                values = new Object[cap];
            }

            void add(String key, Object value) {
                if ((size + 1) * 2 >= keys.length) grow();
                int mask = keys.length - 1;
                int slot = mix32(revHashRange(key, 0, key.length())) & mask;
                for (;;) {
                    String k = keys[slot];
                    if (k == null) {
                        keys[slot] = key;
                        values[slot] = value;
                        size++;
                        return;
                    }
                    if (k.equals(key)) {
                        Object existing = values[slot];
                        if (existing instanceof ArrayList) {
                            @SuppressWarnings("unchecked")
                            ArrayList<Object> list = (ArrayList<Object>) existing;
                            list.add(value);
                        } else {
                            ArrayList<Object> list = new ArrayList<>(4);
                            list.add(existing);
                            list.add(value);
                            values[slot] = list;
                        }
                        return;
                    }
                    slot = (slot + 1) & mask;
                }
            }

            int findSlot(String key) {
                int mask = keys.length - 1;
                int slot = mix32(revHashRange(key, 0, key.length())) & mask;
                for (;;) {
                    String k = keys[slot];
                    if (k == null) return -1;
                    if (k.equals(key)) return slot;
                    slot = (slot + 1) & mask;
                }
            }

            Object valueAt(int slot) { return values[slot]; }
            void setValueAt(int slot, Object val) { values[slot] = val; }

            void removeSlot(int slot) {
                int mask = keys.length - 1;
                size--;
                int next = (slot + 1) & mask;
                while (keys[next] != null) {
                    int ideal = mix32(revHashRange(keys[next], 0, keys[next].length())) & mask;
                    if (((next - ideal) & mask) >= ((next - slot) & mask)) {
                        keys[slot] = keys[next];
                        values[slot] = values[next];
                        slot = next;
                    }
                    next = (next + 1) & mask;
                }
                keys[slot] = null;
                values[slot] = null;
            }

            private void grow() {
                String[] oldK = keys;
                Object[] oldV = values;
                keys = new String[oldK.length << 1];
                values = new Object[oldV.length << 1];
                int mask = keys.length - 1;
                for (int i = 0; i < oldK.length; i++) {
                    String k = oldK[i];
                    if (k == null) continue;
                    int slot = mix32(revHashRange(k, 0, k.length())) & mask;
                    while (keys[slot] != null) slot = (slot + 1) & mask;
                    keys[slot] = k;
                    values[slot] = oldV[i];
                }
            }

            HostTable buildRules() {
                return buildRules(false);
            }

            HostTable buildHostRules() {
                return buildRules(true);
            }

            private HostTable buildRules(boolean bucketize) {
                if (size == 0) return EMPTY;
                for (int i = 0; i < values.length; i++) {
                    Object v = values[i];
                    if (v instanceof ArrayList) {
                        @SuppressWarnings("unchecked")
                        ArrayList<Rule> list = (ArrayList<Rule>) v;
                        if (list.size() == 1) {
                            values[i] = list.get(0);
                        } else {
                            Rule[] arr = list.toArray(new Rule[0]);
                            values[i] = bucketize ? RuleBucket.from(arr) : arr;
                        }
                    }
                }
                return new HostTable(keys, values, size);
            }

            HostTable buildCosmetics() {
                if (size == 0) return EMPTY;
                for (int i = 0; i < values.length; i++) {
                    Object v = values[i];
                    if (v instanceof ArrayList) {
                        @SuppressWarnings("unchecked")
                        ArrayList<Cosmetic> list = (ArrayList<Cosmetic>) v;
                        values[i] = list.size() == 1 ? list.get(0) : list.toArray(new Cosmetic[0]);
                    }
                }
                return new HostTable(keys, values, size);
            }
        }
    }

    private static final class FragmentIndex {
        static final FragmentIndex EMPTY = new FragmentIndex();
        final long[] bloom;
        final byte[] shift;
        final boolean twoGramShift;
        final long[] keys;
        final Object[] values;
        final int size;
        final int bloomWordMask;
        private final int tableMask;

        private FragmentIndex() {
            bloom = new long[0];
            shift = new byte[0];
            twoGramShift = true;
            keys = new long[0];
            values = new Object[0];
            size = 0;
            bloomWordMask = 0;
            tableMask = 0;
        }

        FragmentIndex(int expectedSize) {
            int cap = nextPow2(Math.max(16, expectedSize * 2));
            // Keep fragment bloom tightly L1D-resident (<= 16 KB = 2048 longs) with ~8% fill (<0.6% FP)
            int bloomWords = Math.max(16, Math.min(2048, nextPow2(Math.max(16, expectedSize >>> 1))));
            bloom = new long[bloomWords];
            bloomWordMask = bloomWords - 1;
            twoGramShift = expectedSize <= 512;
            if (twoGramShift) {
                shift = new byte[1024];
                Arrays.fill(shift, (byte) 4);
            } else {
                shift = new byte[32768];
                Arrays.fill(shift, (byte) 3);
            }
            keys = new long[cap];
            values = new Object[cap];
            size = expectedSize;
            tableMask = cap - 1;
        }

        boolean isEmpty() { return size == 0; }

        void putDirect(long code, Object value) {
            long fib = (code ^ (code >>> 17)) * 0x9E3779B97F4A7C15L;
            long check = (1L << (int) (fib >>> 58)) | (1L << (int) (fib >>> 52));
            bloom[(int) (fib >>> 40) & bloomWordMask] |= check;
            int b0 = (int) ((code >>> 32) & 255);
            int b1 = (int) ((code >>> 24) & 255);
            int b2 = (int) ((code >>> 16) & 255);
            int b3 = (int) ((code >>> 8) & 255);
            int b4 = (int) (code & 255);
            if (twoGramShift) {
                updateMin(shift, ((b0 & 31) << 5) | (b1 & 31), 3);
                updateMin(shift, ((b1 & 31) << 5) | (b2 & 31), 2);
                updateMin(shift, ((b2 & 31) << 5) | (b3 & 31), 1);
                shift[((b3 & 31) << 5) | (b4 & 31)] = 0;
            } else {
                updateMin(shift, ((b0 & 31) << 10) | ((b1 & 31) << 5) | (b2 & 31), 2);
                updateMin(shift, ((b1 & 31) << 10) | ((b2 & 31) << 5) | (b3 & 31), 1);
                shift[((b2 & 31) << 10) | ((b3 & 31) << 5) | (b4 & 31)] = 0;
            }
            int slot = (int) (fib >>> 24) & tableMask;
            while (values[slot] != null) slot = (slot + 1) & tableMask;
            keys[slot] = code;
            values[slot] = value;
        }

        private static void updateMin(byte[] table, int idx, int val) {
            if (table[idx] > val) table[idx] = (byte) val;
        }

        Object getAfterBloom(long code, long fib) {
            int slot = (int) (fib >>> 24) & tableMask;
            for (;;) {
                Object v = values[slot];
                if (v == null) return null;
                if (keys[slot] == code) return v;
                slot = (slot + 1) & tableMask;
            }
        }
    }

    // --- Primitive Helper Maps/Sets for Builder (zero boxing) ---

    private static final class LongHashSet {
        private long[] keys;
        private boolean hasZero;
        private int size;

        LongHashSet(int initialCap) {
            keys = new long[nextPow2(Math.max(16, initialCap))];
        }

        boolean add(long key) {
            if (key == 0L) {
                if (hasZero) return false;
                hasZero = true;
                size++;
                return true;
            }
            if ((size + 1) * 2 >= keys.length) grow();
            int mask = keys.length - 1;
            int slot = (int) mix64(key) & mask;
            for (;;) {
                long k = keys[slot];
                if (k == 0L) {
                    keys[slot] = key;
                    size++;
                    return true;
                }
                if (k == key) return false;
                slot = (slot + 1) & mask;
            }
        }

        private void grow() {
            long[] old = keys;
            keys = new long[old.length << 1];
            int mask = keys.length - 1;
            for (int i = 0; i < old.length; i++) {
                long k = old[i];
                if (k == 0L) continue;
                int slot = (int) mix64(k) & mask;
                while (keys[slot] != 0L) slot = (slot + 1) & mask;
                keys[slot] = k;
            }
        }
    }

    private static final class LongIntMap {
        private long[] keys;
        private int[] values;
        private int size;

        LongIntMap(int initialCap) {
            int cap = nextPow2(Math.max(16, initialCap));
            keys = new long[cap];
            values = new int[cap];
        }

        void increment(long key) {
            long stored = key == 0L ? Long.MIN_VALUE : key;
            if ((size + 1) * 2 >= keys.length) grow();
            int mask = keys.length - 1;
            int slot = (int) mix64(stored) & mask;
            for (;;) {
                long k = keys[slot];
                if (k == 0L) {
                    keys[slot] = stored;
                    values[slot] = 1;
                    size++;
                    return;
                }
                if (k == stored) {
                    values[slot]++;
                    return;
                }
                slot = (slot + 1) & mask;
            }
        }

        int get(long key) {
            long stored = key == 0L ? Long.MIN_VALUE : key;
            int mask = keys.length - 1;
            int slot = (int) mix64(stored) & mask;
            for (;;) {
                long k = keys[slot];
                if (k == 0L) return 0;
                if (k == stored) return values[slot];
                slot = (slot + 1) & mask;
            }
        }

        private void grow() {
            long[] oldK = keys;
            int[] oldV = values;
            keys = new long[oldK.length << 1];
            values = new int[oldK.length << 1];
            int mask = keys.length - 1;
            for (int i = 0; i < oldK.length; i++) {
                long k = oldK[i];
                if (k == 0L) continue;
                int slot = (int) mix64(k) & mask;
                while (keys[slot] != 0L) slot = (slot + 1) & mask;
                keys[slot] = k;
                values[slot] = oldV[i];
            }
        }
    }

    private static final class ByteBuf {
        byte[] data = new byte[256];
        int length;

        void appendUtf8(String s) {
            int n = s.length();
            ensure(length + n);
            int p = length;
            for (int i = 0; i < n; i++) {
                char c = s.charAt(i);
                if (c < 0x80) {
                    data[p++] = (byte) c;
                } else {
                    length = p;
                    byte[] tail = s.substring(i).getBytes(StandardCharsets.UTF_8);
                    ensure(length + tail.length);
                    System.arraycopy(tail, 0, data, length, tail.length);
                    length += tail.length;
                    return;
                }
            }
            length = p;
        }

        boolean equalsUtf8(int start, int end, String s) {
            int len = end - start;
            if (len < s.length()) return false;
            // Fast path for ASCII
            if (len == s.length()) {
                for (int i = 0; i < len; i++) {
                    char c = s.charAt(i);
                    if (c >= 0x80) return new String(data, start, len, StandardCharsets.UTF_8).equals(s);
                    if ((data[start + i] & 0xFF) != c) return false;
                }
                return true;
            }
            return new String(data, start, len, StandardCharsets.UTF_8).equals(s);
        }

        byte[] toByteArray() {
            return length == 0 ? new byte[0] : Arrays.copyOf(data, length);
        }

        private void ensure(int needed) {
            if (needed <= data.length) return;
            int next = data.length;
            while (next < needed) next = next < (1 << 20) ? next << 1 : next + (next >>> 1);
            data = Arrays.copyOf(data, next);
        }
    }

    private static final class PendingFragment {
        Rule rule;
        final String value;
        final boolean simpleLiteral;

        PendingFragment(Rule rule, String value, boolean simpleLiteral) {
            this.rule = rule;
            this.value = value;
            this.simpleLiteral = simpleLiteral;
        }
    }

    // --- Builder ---

    static final class Builder {
        private final HostTable.Builder hosts;
        private final HostTable.Builder pageExceptions = new HostTable.Builder(16);
        private final HostTable.Builder cosmetics = new HostTable.Builder(64);
        private final ArrayList<PendingFragment> blockFrags = new ArrayList<>();
        private final ArrayList<PendingFragment> allowFrags = new ArrayList<>();
        private final StringSet.Builder exactSuffixes = new StringSet.Builder(16);
        private final StringSet.Builder wildcardSuffixes = new StringSet.Builder(16);
        private final StringSet.Builder exceptionSuffixes = new StringSet.Builder(8);
        private final Set<String> disabled = new HashSet<>(16);
        private final IdentityHashMap<Rule, String> allowTexts = new IdentityHashMap<>();
        private final ByteBuf evidence = new ByteBuf();
        private LongHashSet seenLines;
        private int uniqueLines;
        int networkCount, cosmeticCount, skipped;

        Builder() {
            this(0);
        }

        Builder(long expectedRules) {
            int capacity = expectedRules < 32768 ? 0 : (int) Math.min(expectedRules, 262144);
            hosts = new HostTable.Builder(Math.max(64, capacity));
            if (capacity > 0) seenLines = new LongHashSet(capacity * 2);
        }

        void suffixes(Reader input) throws IOException {
            try (BufferedReader reader = new BufferedReader(input, 32768)) {
                for (String line; (line = reader.readLine()) != null; ) {
                    int len = line.length();
                    if (len == 0 || (len >= 2 && line.charAt(0) == '/' && line.charAt(1) == '/')) continue;
                    int offset = 0;
                    int kind = 0; // 0 = exact, 1 = wildcard (*.), 2 = exception (!)
                    char first = line.charAt(0);
                    if (first == '*' && len >= 2 && line.charAt(1) == '.') {
                        offset = 2;
                        kind = 1;
                    } else if (first == '!') {
                        offset = 1;
                        kind = 2;
                    }
                    String body = offset == 0 ? line : line.substring(offset);
                    String normalized = normalizeSuffixAsciiOrIdn(body);
                    if (normalized == null) continue;
                    if (kind == 0) exactSuffixes.add(normalized);
                    else if (kind == 1) wildcardSuffixes.add(normalized);
                    else exceptionSuffixes.add(normalized);
                }
            }
        }

        private static String normalizeSuffixAsciiOrIdn(String body) {
            boolean ascii = true;
            boolean hasUpper = false;
            int len = body.length();
            for (int i = 0; i < len; i++) {
                char c = body.charAt(i);
                if (c > 127) { ascii = false; break; }
                if (c >= 'A' && c <= 'Z') hasUpper = true;
            }
            if (ascii) {
                return hasUpper ? toLowerAsciiString(body) : body;
            }
            try {
                return java.net.IDN.toASCII(body).toLowerCase(Locale.ROOT);
            } catch (IllegalArgumentException ignored) {
                return null;
            }
        }

        void read(Reader input) throws IOException {
            read(input, "过滤规则");
        }

        void read(Reader input, String source) throws IOException {
            if (seenLines == null) seenLines = new LongHashSet(1024);
            try (BufferedReader reader = new BufferedReader(input, 32768)) {
                for (String line; (line = reader.readLine()) != null; ) {
                    line = trimFast(line);
                    int len = line.length();
                    if (len == 0) continue;
                    char first = line.charAt(0);
                    if (first == '!' || first == '[') continue;
                    if (len > MAX_RULE_LINE_CHARS || uniqueLines >= MAX_UNIQUE_LINES) { skipped++; continue; }
                    String target = disabledRule(line);
                    if (target != null) {
                        disabled.add(target);
                        continue;
                    }
                    if (!seenLines.add(hash64(line))) continue;
                    uniqueLines++;
                    if (!disabled.isEmpty() && disabled.contains(line)) continue;
                    if (!addRule(line, source)) skipped++;
                }
            }
        }

        FilterRules build() {
            if (!disabled.isEmpty()) applyBadfilters();
            FragmentIndex blockIndex = buildFragmentIndex(blockFrags);
            FragmentIndex allowIndex = buildFragmentIndex(allowFrags);
            return new FilterRules(
                    hosts.buildHostRules(),
                    pageExceptions.buildRules(),
                    cosmetics.buildCosmetics(),
                    blockIndex,
                    allowIndex,
                    exactSuffixes.build(),
                    wildcardSuffixes.build(),
                    exceptionSuffixes.build(),
                    evidence.toByteArray(),
                    networkCount,
                    cosmeticCount,
                    skipped);
        }

        private void applyBadfilters() {
            for (String target : disabled) {
                if (removeMatchingRule(hosts, target)) continue;
                if (removeMatchingRule(pageExceptions, target)) continue;
                if (removeMatchingFragment(blockFrags, target)) continue;
                removeMatchingFragment(allowFrags, target);
            }
        }

        private boolean ruleMatchesText(Rule rule, String text) {
            if (rule.isAllow()) {
                String saved = allowTexts.get(rule);
                return text.equals(saved);
            }
            return rule.evidenceEnd > rule.evidenceStart
                    && evidence.equalsUtf8(rule.evidenceStart, rule.evidenceEnd, text);
        }

        private boolean removeMatchingRule(HostTable.Builder table, String target) {
            boolean allow = target.startsWith("@@");
            String body = allow ? target.substring(2) : target;
            if (!body.startsWith("||")) return false;
            int end = 2;
            while (end < body.length()) {
                char c = body.charAt(end);
                if (Character.isLetterOrDigit(c) || c == '.' || c == '-') end++;
                else break;
            }
            String host = toLowerAsciiString(body.substring(2, end));
            int slot = table.findSlot(host);
            if (slot < 0) return false;
            Object bucket = table.valueAt(slot);
            if (bucket instanceof Rule) {
                if (ruleMatchesText((Rule) bucket, target)) {
                    table.removeSlot(slot);
                    networkCount--;
                    return true;
                }
                return false;
            }
            @SuppressWarnings("unchecked")
            ArrayList<Rule> list = (ArrayList<Rule>) bucket;
            for (int i = 0; i < list.size(); i++) {
                if (ruleMatchesText(list.get(i), target)) {
                    list.remove(i);
                    if (list.isEmpty()) table.removeSlot(slot);
                    else if (list.size() == 1) table.setValueAt(slot, list.get(0));
                    networkCount--;
                    return true;
                }
            }
            return false;
        }

        private boolean removeMatchingFragment(ArrayList<PendingFragment> list, String target) {
            for (int i = 0; i < list.size(); i++) {
                if (ruleMatchesText(list.get(i).rule, target)) {
                    list.remove(i);
                    networkCount--;
                    return true;
                }
            }
            return false;
        }

        private static FragmentIndex buildFragmentIndex(ArrayList<PendingFragment> items) {
            int n = items.size();
            if (n == 0) return FragmentIndex.EMPTY;

            // Pass 1: count 5-gram frequencies across all fragment rules
            LongIntMap freq = new LongIntMap(Math.max(32, n * 4));
            long[] seenInRule = new long[350];
            for (int idx = 0; idx < n; idx++) {
                String value = items.get(idx).value;
                int seenCount = 0;
                int vLen = value.length();
                int runLen = 0;
                long code = 0;
                for (int i = 0; i < vLen; i++) {
                    char c = value.charAt(i);
                    if (c == '*' || c == '^' || c == '|') {
                        runLen = 0;
                        code = 0;
                        continue;
                    }
                    code = step(code, c);
                    if (++runLen >= 5) {
                        boolean dup = false;
                        for (int k = 0; k < seenCount; k++) {
                            if (seenInRule[k] == code) { dup = true; break; }
                        }
                        if (!dup) {
                            seenInRule[seenCount++] = code;
                            freq.increment(code);
                        }
                    }
                }
            }

            // Pass 2: assign each rule to its rarest non-boilerplate 5-gram
            long[] chosenKeys = new long[n];
            int uniqueCount = 0;
            // Use open-addressed map from 5-gram -> Object (Rule or ArrayList<Rule>)
            int mapCap = nextPow2(Math.max(32, n * 2));
            long[] mapKeys = new long[mapCap];
            Object[] mapVals = new Object[mapCap];
            int mapMask = mapCap - 1;

            for (int idx = 0; idx < n; idx++) {
                PendingFragment pf = items.get(idx);
                String value = pf.value;
                int vLen = value.length();
                int runLen = 0;
                long code = 0;
                long bestCode = 0;
                int bestEnd = -1;
                int bestScore = Integer.MAX_VALUE;
                for (int i = 0; i < vLen; i++) {
                    char c = value.charAt(i);
                    if (c == '*' || c == '^' || c == '|') {
                        runLen = 0;
                        code = 0;
                        continue;
                    }
                    code = step(code, c);
                    if (++runLen >= 5) {
                        int score = freq.get(code) + (isBoilerplate5Gram(code) ? 10000 : 0);
                        if (score < bestScore) {
                            bestScore = score;
                            bestCode = code;
                            bestEnd = i;
                        }
                    }
                }
                if (bestEnd < 0) continue;
                Rule rule = pf.rule;
                if (pf.simpleLiteral) {
                    rule = rule.withKeyEnd(bestEnd);
                }
                chosenKeys[idx] = bestCode;
                long storedKey = bestCode == 0L ? Long.MIN_VALUE : bestCode;
                int slot = (int) mix64(storedKey) & mapMask;
                for (;;) {
                    Object existing = mapVals[slot];
                    if (existing == null) {
                        mapKeys[slot] = storedKey;
                        mapVals[slot] = rule;
                        uniqueCount++;
                        break;
                    }
                    if (mapKeys[slot] == storedKey) {
                        if (existing instanceof Rule) {
                            ArrayList<Rule> bucket = new ArrayList<>(4);
                            bucket.add((Rule) existing);
                            bucket.add(rule);
                            mapVals[slot] = bucket;
                        } else {
                            @SuppressWarnings("unchecked")
                            ArrayList<Rule> bucket = (ArrayList<Rule>) existing;
                            bucket.add(rule);
                        }
                        break;
                    }
                    slot = (slot + 1) & mapMask;
                }
            }

            if (uniqueCount == 0) return FragmentIndex.EMPTY;
            FragmentIndex index = new FragmentIndex(uniqueCount);
            for (int i = 0; i < mapCap; i++) {
                Object v = mapVals[i];
                if (v == null) continue;
                long key = mapKeys[i] == Long.MIN_VALUE ? 0L : mapKeys[i];
                if (v instanceof Rule) {
                    index.putDirect(key, v);
                } else {
                    @SuppressWarnings("unchecked")
                    ArrayList<Rule> bucket = (ArrayList<Rule>) v;
                    index.putDirect(key, bucket.toArray(new Rule[0]));
                }
            }
            return index;
        }

        static String disabledRule(String line) {
            int first = line.indexOf('$');
            if (first <= 0 || line.indexOf("badfilter", first + 1) < 0) return null;
            int len = line.length();
            int start = first + 1;
            if (start >= len) return null;
            // Match exact regex (?:[^,]+,)*badfilter(?:,[^,]+)* and drop first "badfilter"
            int badStart = -1, badEnd = -1;
            int pos = start;
            while (pos <= len) {
                int comma = line.indexOf(',', pos);
                int end = comma < 0 ? len : comma;
                if (end == pos) return null; // empty option token
                if (badStart < 0 && end - pos == 9 && line.regionMatches(pos, "badfilter", 0, 9)) {
                    badStart = pos;
                    badEnd = end;
                }
                if (comma < 0) break;
                pos = comma + 1;
                if (pos == len) return null; // trailing comma
            }
            if (badStart < 0) return null;
            if (badStart == start && badEnd == len) {
                return line.substring(0, first);
            }
            StringBuilder out = new StringBuilder(len - 9);
            out.append(line, 0, first + 1);
            if (badStart == start) {
                out.append(line, badEnd + 1, len);
            } else {
                out.append(line, start, badStart - 1);
                if (badEnd < len) out.append(line, badEnd, len);
            }
            return out.toString();
        }

        boolean addRule(String text) {
            return addRule(text, null);
        }

        private boolean addRule(String text, String source) {
            int hash = text.indexOf('#');
            if (hash >= 0) {
                int marker = text.indexOf("#@#", hash);
                boolean cosmeticAllow = marker >= 0;
                if (!cosmeticAllow) marker = text.indexOf("##", hash);
                if (marker >= 0) return cosmetic(text, marker, cosmeticAllow);
            }
            return network(text, source);
        }

        private boolean cosmetic(String text, int index, boolean allow) {
            int selStart = index + (allow ? 3 : 2);
            int selLen = text.length() - selStart;
            if (index == 0 || selLen <= 0 || selLen > 500) return false;
            if (text.regionMatches(selStart, "+js", 0, 3)) return false;
            for (int i = 0; i < index; i++) {
                if (text.charAt(i) == '#') return false;
            }
            if (isUnsafeSelector(text, selStart, text.length())) return false;
            Scope scope = Scope.parse(text, 0, index, ',');
            if (scope == null || scope.include.length == 0) return false;
            String selector = text.substring(selStart);
            // Indexed exclusively under each domain in scope.include; lookup already guarantees include matches.
            Scope matchScope = scope.exclude.length == 0 ? Scope.ANY : new Scope(Scope.EMPTY, scope.exclude);
            Cosmetic rule = new Cosmetic(matchScope, selector, allow);
            for (int i = 0; i < scope.include.length; i++) cosmetics.add(scope.include[i], rule);
            cosmeticCount++;
            return true;
        }

        private boolean network(String text, String source) {
            boolean allow = text.startsWith("@@");
            int bodyStart = allow ? 2 : 0;
            int len = text.length();
            int dollar = text.indexOf('$', bodyStart);
            int valEnd = dollar < 0 ? len : dollar;
            int valLen = valEnd - bodyStart;
            if (valLen == 0 || valLen > 350) return false;
            if (valLen > 2 && text.charAt(bodyStart) == '/' && text.charAt(valEnd - 1) == '/') return false;
            for (int i = bodyStart; i < valEnd; i++) {
                if (text.charAt(i) == '#') return false;
            }

            Scope scope = Scope.ANY;
            int party = 0, types = 0, exceptTypes = 0;
            boolean page = false, cosmeticOnly = false;
            if (dollar >= 0 && dollar + 1 < len) {
                int pos = dollar + 1;
                while (pos < len) {
                    int comma = text.indexOf(',', pos);
                    int end = comma < 0 ? len : comma;
                    int mLen = end - pos;
                    if (mLen > 0) {
                        if ((mLen == 11 && text.regionMatches(pos, "third-party", 0, 11))
                                || (mLen == 2 && text.regionMatches(pos, "3p", 0, 2))) {
                            party = 1;
                        } else if ((mLen == 12 && text.regionMatches(pos, "~third-party", 0, 12))
                                || (mLen == 2 && text.regionMatches(pos, "1p", 0, 2))) {
                            party = -1;
                        } else if (mLen >= 7 && text.regionMatches(pos, "domain=", 0, 7)) {
                            if (scope != Scope.ANY) return false;
                            scope = Scope.parse(text, pos + 7, end, '|');
                            if (scope == null) return false;
                        } else if (allow && mLen == 8 && text.regionMatches(pos, "document", 0, 8)) {
                            page = true;
                        } else if (allow && mLen == 8 && text.regionMatches(pos, "elemhide", 0, 8)) {
                            page = true;
                            cosmeticOnly = true;
                        } else {
                            boolean neg = text.charAt(pos) == '~';
                            int bit = parseTypeBit(text, neg ? pos + 1 : pos, end);
                            if (bit == 0) return false;
                            if (neg) exceptTypes |= bit;
                            else types |= bit;
                        }
                    }
                    if (comma < 0) break;
                    pos = comma + 1;
                }
            }

            if (valLen >= 2 && text.charAt(bodyStart) == '|' && text.charAt(bodyStart + 1) == '|') {
                int end = bodyStart + 2;
                boolean hasDot = false;
                while (end < valEnd) {
                    char c = text.charAt(end);
                    if (Character.isLetterOrDigit(c) || c == '.' || c == '-') {
                        if (c == '.') hasDot = true;
                        end++;
                    } else {
                        break;
                    }
                }
                if (!hasDot) return false;
                String host = toLowerAsciiString(text.substring(bodyStart + 2, end));
                if (!validHost(host)) return false;
                int tailLen = valEnd - end;
                if (tailLen > 0) {
                    char firstTail = text.charAt(end);
                    if (firstTail != '^' && firstTail != '/' && firstTail != ':' && firstTail != '?' && firstTail != '|') {
                        return false;
                    }
                }
                if (page && (party != 0 || types != 0 || exceptTypes != 0)) return false;
                Object pattern = null;
                boolean portAnchored = false;
                if (tailLen > 0 && !(tailLen == 1 && text.charAt(end) == '^')) {
                    portAnchored = text.charAt(end) == ':';
                    pattern = compileMatcher(text, end, valEnd, true);
                    if (pattern == null) return false;
                }
                Rule r = makeRule(text, source, pattern, scope, allow, party, types, exceptTypes, cosmeticOnly, true, portAnchored);
                (page ? pageExceptions : hosts).add(host, r);
            } else {
                if (page) return false;
                // Check max literal run length >= 5 without regex split
                int maxRun = 0, run = 0;
                for (int i = bodyStart; i < valEnd; i++) {
                    char c = text.charAt(i);
                    if (c == '*' || c == '^' || c == '|') {
                        if (run > maxRun) maxRun = run;
                        run = 0;
                    } else {
                        run++;
                    }
                }
                if (run > maxRun) maxRun = run;
                if (maxRun < 5) return false;

                Object pattern = compileMatcher(text, bodyStart, valEnd, false);
                if (pattern == null) return false;
                String value = text.substring(bodyStart, valEnd);
                boolean simpleLiteral = pattern instanceof String;
                Rule r = makeRule(text, source, pattern, scope, allow, party, types, exceptTypes, false, false, false);
                PendingFragment pf = new PendingFragment(r, value, simpleLiteral);
                if (allow) allowFrags.add(pf);
                else blockFrags.add(pf);
            }
            networkCount++;
            return true;
        }

        private Rule makeRule(String text, String source, Object pattern, Scope scope, boolean allow,
                              int party, int types, int exceptTypes, boolean cosmeticOnly, boolean anchored,
                              boolean portAnchored) {
            int start = evidence.length;
            if (!allow) evidence.appendUtf8(text);
            int mask = (types & 0xFF)
                    | ((exceptTypes & 0xFF) << 8)
                    | (allow ? FLAG_ALLOW : 0)
                    | (cosmeticOnly ? FLAG_COSMETIC_ONLY : 0)
                    | (anchored ? FLAG_ANCHORED : 0)
                    | (portAnchored ? FLAG_PORT_ANCHORED : 0)
                    | (party > 0 ? FLAG_PARTY_3P : party < 0 ? FLAG_PARTY_1P : 0);
            Rule r = new Rule(pattern, scope, mask, source, start, evidence.length);
            if (allow) allowTexts.put(r, text);
            return r;
        }
    }

    private static final class Scope {
        static final String[] EMPTY = new String[0];
        static final Scope ANY = new Scope(EMPTY, EMPTY);
        final String[] include, exclude;
        private final StringSet includeSet;
        private final StringSet excludeSet;

        Scope(String[] include, String[] exclude) {
            this.include = include;
            this.exclude = exclude;
            this.includeSet = include.length >= 6 ? buildDomainSet(include) : null;
            this.excludeSet = exclude.length >= 6 ? buildDomainSet(exclude) : null;
        }

        private static StringSet buildDomainSet(String[] domains) {
            StringSet.Builder b = new StringSet.Builder(domains.length);
            for (int i = 0; i < domains.length; i++) b.add(domains[i]);
            return b.build();
        }

        static Scope parse(String value, int start, int end, char delimiter) {
            ArrayList<String> allow = null;
            ArrayList<String> deny = null;
            boolean sawPositive = false;
            int pos = start;
            // Exact match for String.split(delimiter): trailing empty tokens are ignored,
            // leading/middle empty tokens produce "" which fails validHost("").
            int effectiveEnd = end;
            while (effectiveEnd > start && value.charAt(effectiveEnd - 1) == delimiter) effectiveEnd--;
            if (effectiveEnd == start) {
                // Value was empty or all delimiters -> split returns [""] -> validHost("") is false!
                return null;
            }
            while (pos <= effectiveEnd) {
                int next = value.indexOf(delimiter, pos);
                int partEnd = (next < 0 || next > effectiveEnd) ? effectiveEnd : next;
                boolean neg = partEnd > pos && value.charAt(pos) == '~';
                int hStart = neg ? pos + 1 : pos;
                String host = toLowerAsciiString(value.substring(hStart, partEnd));
                if (neg) {
                    if (!validHost(host)) return null;
                    if (deny == null) deny = new ArrayList<>(2);
                    deny.add(host);
                } else {
                    sawPositive = true;
                    if (validHost(host)) {
                        if (allow == null) allow = new ArrayList<>(2);
                        allow.add(host);
                    } else if (!isWildcardTldHost(host)) {
                        // Reject malformed tokens, while skipping only unsupported wildcard-TLD siblings (e.g. tripadvisor.*)
                        return null;
                    }
                }
                if (next < 0 || next >= effectiveEnd) break;
                pos = next + 1;
            }
            // Never turn a positive-scoped rule (e.g. $domain=google.*) into global Scope.ANY when all positives were skipped
            if (sawPositive && allow == null) return null;
            return new Scope(
                    allow == null ? EMPTY : allow.toArray(new String[0]),
                    deny == null ? EMPTY : deny.toArray(new String[0]));
        }

        private static boolean isWildcardTldHost(String host) {
            int len = host.length();
            return len >= 3 && host.charAt(len - 2) == '.' && host.charAt(len - 1) == '*'
                    && validHost(host.substring(0, len - 2));
        }

        boolean applies(String host) {
            if (excludeSet != null) {
                if (containsAnySuffixIgnoreCase(excludeSet, host)) return false;
            } else {
                for (int i = 0; i < exclude.length; i++) if (onDomain(host, exclude[i])) return false;
            }
            if (include.length == 0) return true;
            if (includeSet != null) {
                return containsAnySuffixIgnoreCase(includeSet, host);
            }
            for (int i = 0; i < include.length; i++) if (onDomain(host, include[i])) return true;
            return false;
        }

        private static boolean containsAnySuffixIgnoreCase(StringSet set, String host) {
            if (host == null || host.isEmpty()) return false;
            int len = host.length();
            for (int start = 0; ; ) {
                int segLen = len - start;
                int h = 0;
                for (int i = start; i < len; i++) {
                    char c = host.charAt(i);
                    if (c >= 'A' && c <= 'Z') c = (char) (c | 32);
                    h = 31 * h + c;
                }
                int slot = mix32(h) & (set.keys.length - 1);
                for (;;) {
                    String k = set.keys[slot];
                    if (k == null) break;
                    if (k.length() == segLen && equalsAsciiLower(host, start, k)) return true;
                    slot = (slot + 1) & (set.keys.length - 1);
                }
                int dot = host.indexOf('.', start);
                if (dot < 0) break;
                start = dot + 1;
            }
            return false;
        }

        @Override public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof Scope)) return false;
            Scope other = (Scope) o;
            return Arrays.equals(include, other.include) && Arrays.equals(exclude, other.exclude);
        }

        @Override public int hashCode() {
            return 31 * Arrays.hashCode(include) + Arrays.hashCode(exclude);
        }
    }

    private static final class GlobPattern {
        final String[] parts;
        final boolean anchorStart, anchorEnd;

        GlobPattern(String[] parts, boolean anchorStart, boolean anchorEnd) {
            this.parts = parts;
            this.anchorStart = anchorStart;
            this.anchorEnd = anchorEnd;
        }

        boolean matches(String url, int start, int len) {
            int count = parts.length;
            if (count == 1) {
                String p0 = parts[0];
                if (anchorStart && anchorEnd) return matchPartAt(url, start, len, p0) == len;
                if (anchorStart) return matchPartAt(url, start, len, p0) >= 0;
                if (anchorEnd) return matchPartAtEnd(url, start, len, p0);
                return findPart(url, start, len, p0) >= 0;
            }
            int pos = anchorStart ? matchPartAt(url, start, len, parts[0]) : findPart(url, start, len, parts[0]);
            if (pos < 0) return false;
            if (count == 2) {
                return anchorEnd ? matchPartAtEnd(url, pos, len, parts[1]) : findPart(url, pos, len, parts[1]) >= 0;
            }
            pos = findPart(url, pos, len, parts[1]);
            if (pos < 0) return false;
            return anchorEnd ? matchPartAtEnd(url, pos, len, parts[2]) : findPart(url, pos, len, parts[2]) >= 0;
        }

        private static int matchPartAt(String url, int pos, int len, String part) {
            int pLen = part.length();
            for (int j = 0; j < pLen; j++) {
                char pc = part.charAt(j);
                if (pc == '^') {
                    if (pos < len) {
                        if (isWordChar(url.charAt(pos))) return -1;
                        pos++;
                    }
                } else {
                    if (pos >= len || toLowerAscii(url.charAt(pos)) != pc) return -1;
                    pos++;
                }
            }
            return pos;
        }

        private static int findPart(String url, int from, int len, String part) {
            int pLen = part.length();
            if (pLen == 0) return from;
            char first = part.charAt(0);
            if (first != '^') {
                // Fast check: scan for first char (note: part may contain '^' later, which can match $ at len)
                int nonSep = 0;
                for (int i = 0; i < pLen; i++) if (part.charAt(i) != '^') nonSep++;
                int maxStart = len - nonSep;
                for (int s = from; s <= maxStart; s++) {
                    if (toLowerAscii(url.charAt(s)) == first) {
                        int end = matchPartAt(url, s, len, part);
                        if (end >= 0) return end;
                    }
                }
                return -1;
            }
            int nonSep = 0;
            for (int i = 0; i < pLen; i++) if (part.charAt(i) != '^') nonSep++;
            int maxStart = len - nonSep;
            for (int s = from; s <= maxStart; s++) {
                int end = matchPartAt(url, s, len, part);
                if (end >= 0) return end;
            }
            return -1;
        }

        private static boolean matchPartAtEnd(String url, int minStart, int len, String part) {
            int pLen = part.length();
            if (pLen == 0) return minStart <= len;
            int sepCount = 0;
            for (int i = 0; i < pLen; i++) if (part.charAt(i) == '^') sepCount++;
            if (sepCount == 0) {
                int s = len - pLen;
                return s >= minStart && equalsAsciiLower(url, s, part);
            }
            int lo = Math.max(minStart, len - pLen);
            int hi = len - (pLen - sepCount);
            for (int s = lo; s <= hi; s++) {
                if (matchPartAt(url, s, len, part) == len) return true;
            }
            return false;
        }
    }

    static final class Rule {
        final Object pattern; // null, String (lowercase prefix/literal), or GlobPattern
        final Scope scope;
        final int mask; // bits 0..7=types, 8..15=exceptTypes, 16=allow, 17=cosmeticOnly, 18=anchored, 19=3p, 20=1p, 21..30=keyEnd
        final String source;
        final int evidenceStart, evidenceEnd;

        Rule(Object pattern, Scope scope, int mask, String source, int evidenceStart, int evidenceEnd) {
            this.pattern = pattern;
            this.scope = scope;
            this.mask = mask;
            this.source = source;
            this.evidenceStart = evidenceStart;
            this.evidenceEnd = evidenceEnd;
        }

        Rule withKeyEnd(int keyEnd) {
            int cleared = mask & ~(0x3FF << KEY_END_SHIFT);
            return new Rule(pattern, scope, cleared | ((keyEnd & 0x3FF) << KEY_END_SHIFT), source, evidenceStart, evidenceEnd);
        }

        boolean isAllow() { return (mask & FLAG_ALLOW) != 0; }
        boolean isCosmeticOnly() { return (mask & FLAG_COSMETIC_ONLY) != 0; }
        boolean needsParty() { return (mask & PARTY_MASK) != 0; }
        boolean isPortAnchored() { return (mask & FLAG_PORT_ANCHORED) != 0; }

        boolean matchesPage(String top, String url, int pathStart, int urlLen) {
            if (scope != Scope.ANY && !scope.applies(top)) return false;
            return matchesAnchoredPattern(url, pathStart, urlLen);
        }

        boolean appliesHost(String top, String url, int pathStart, int urlLen, boolean third, int type) {
            int m = mask;
            if ((m & CHECK_MASK) != 0) {
                int p = m & PARTY_MASK;
                if (p != 0 && ((p == FLAG_PARTY_3P) != third)) return false;
                int t = m & 0xFF;
                if (t != 0 && (t & type) == 0) return false;
                int et = (m >>> 8) & 0xFF;
                if (et != 0 && (type == 0 || (et & type) != 0)) return false;
            }
            if (scope != Scope.ANY && !scope.applies(top)) return false;
            return matchesAnchoredPattern(url, pathStart, urlLen);
        }

        private boolean matchesAnchoredPattern(String url, int pathStart, int urlLen) {
            Object pat = pattern;
            if (pat == null) return true;
            if (pat instanceof String) {
                String prefix = (String) pat;
                return pathStart + prefix.length() <= urlLen && equalsAsciiLower(url, pathStart, prefix);
            }
            return ((GlobPattern) pat).matches(url, pathStart, urlLen);
        }

        boolean appliesFragment(String top, String url, int urlLen, int gramEndIdx, boolean third, int type) {
            int m = mask;
            if ((m & CHECK_MASK) != 0) {
                int p = m & PARTY_MASK;
                if (p != 0 && ((p == FLAG_PARTY_3P) != third)) return false;
                int t = m & 0xFF;
                if (t != 0 && (t & type) == 0) return false;
                int et = (m >>> 8) & 0xFF;
                if (et != 0 && (type == 0 || (et & type) != 0)) return false;
            }
            if (scope != Scope.ANY && !scope.applies(top)) return false;
            Object pat = pattern;
            if (pat instanceof String) {
                String lit = (String) pat;
                int start = gramEndIdx - ((m >>> KEY_END_SHIFT) & 0x3FF);
                return start >= 0 && start + lit.length() <= urlLen && equalsAsciiLower(url, start, lit);
            }
            return ((GlobPattern) pat).matches(url, 0, urlLen);
        }
    }

    private static final class Cosmetic {
        final Scope scope;
        final String selector;
        final boolean allow;

        Cosmetic(Scope scope, String selector, boolean allow) {
            this.scope = scope;
            this.selector = selector;
            this.allow = allow;
        }
    }

    private static final class RuleBucket {
        static final Rule[] EMPTY_RULES = new Rule[0];
        final Rule[] globalAllows;
        final Rule[] scopedAllows;
        final Rule[] globalBlocks;
        final Rule[] scopedBlocks;
        final long scopedAllowMask;
        final long scopedBlockMask;
        final HostTable scopedAllowIndex;
        final HostTable scopedBlockIndex;

        private RuleBucket(Rule[] globalAllows, Rule[] scopedAllows, Rule[] globalBlocks, Rule[] scopedBlocks,
                           long scopedAllowMask, long scopedBlockMask,
                           HostTable scopedAllowIndex, HostTable scopedBlockIndex) {
            this.globalAllows = globalAllows;
            this.scopedAllows = scopedAllows;
            this.globalBlocks = globalBlocks;
            this.scopedBlocks = scopedBlocks;
            this.scopedAllowMask = scopedAllowMask;
            this.scopedBlockMask = scopedBlockMask;
            this.scopedAllowIndex = scopedAllowIndex;
            this.scopedBlockIndex = scopedBlockIndex;
        }

        static RuleBucket from(Rule[] rules) {
            int ga = 0, sa = 0, gb = 0, sb = 0;
            for (int i = 0; i < rules.length; i++) {
                Rule r = rules[i];
                boolean scoped = r.scope.include.length > 0;
                if (r.isAllow()) { if (scoped) sa++; else ga++; }
                else { if (scoped) sb++; else gb++; }
            }
            Rule[] globalAllows = ga == 0 ? EMPTY_RULES : new Rule[ga];
            Rule[] scopedAllows = sa == 0 ? EMPTY_RULES : new Rule[sa];
            Rule[] globalBlocks = gb == 0 ? EMPTY_RULES : new Rule[gb];
            Rule[] scopedBlocks = sb == 0 ? EMPTY_RULES : new Rule[sb];
            long allowMask = 0L;
            long blockMask = 0L;
            int allowIncDomains = 0;
            int blockIncDomains = 0;
            int igA = 0, isA = 0, igB = 0, isB = 0;
            for (int pass = 0; pass < 2; pass++) {
                for (int i = 0; i < rules.length; i++) {
                    Rule r = rules[i];
                    if (r.isAllow()) {
                        if (pass != 0) continue;
                        if (r.scope.include.length > 0) {
                            scopedAllows[isA++] = r;
                            allowIncDomains += r.scope.include.length;
                            for (int k = 0; k < r.scope.include.length; k++) {
                                allowMask |= scopeBit(r.scope.include[k]);
                            }
                        } else {
                            globalAllows[igA++] = r;
                        }
                    } else {
                        boolean pure = (r.pattern == null);
                        if ((pass == 0) != pure) continue;
                        if (r.scope.include.length > 0) {
                            scopedBlocks[isB++] = r;
                            blockIncDomains += r.scope.include.length;
                            for (int k = 0; k < r.scope.include.length; k++) {
                                blockMask |= scopeBit(r.scope.include[k]);
                            }
                        } else {
                            globalBlocks[igB++] = r;
                        }
                    }
                }
            }
            HostTable allowIdx = allowIncDomains >= 8 ? buildScopedIndex(scopedAllows, allowIncDomains) : null;
            HostTable blockIdx = blockIncDomains >= 8 ? buildScopedIndex(scopedBlocks, blockIncDomains) : null;
            return new RuleBucket(globalAllows, scopedAllows, globalBlocks, scopedBlocks,
                    allowMask, blockMask, allowIdx, blockIdx);
        }

        private static HostTable buildScopedIndex(Rule[] rules, int totalDomains) {
            HostTable.Builder b = new HostTable.Builder(Math.max(16, totalDomains * 2));
            for (int i = 0; i < rules.length; i++) {
                Rule r = rules[i];
                String[] inc = r.scope.include;
                for (int k = 0; k < inc.length; k++) {
                    b.add(inc[k], r);
                }
            }
            return b.buildRules();
        }
    }

    private static long scopeBit(String domain) {
        int h = mix32(revHashRange(domain, 0, domain.length()));
        return 1L << (h & 63);
    }

    /** Zero-false-negative 64-bit Bloom bitmask of all dot-separated suffixes of a host (case-insensitive). */
    private static long hostSuffixBloomMask(String host) {
        if (host == null || host.isEmpty()) return ~0L;
        long mask = 0L;
        int h = 0;
        for (int i = host.length() - 1; i >= 0; i--) {
            char c = host.charAt(i);
            if (c >= 'A' && c <= 'Z') c = (char) (c | 32);
            h = 31 * h + c;
            if (i == 0 || host.charAt(i - 1) == '.') {
                mask |= (1L << (mix32(h) & 63));
            }
        }
        return mask == 0L ? 1L : mask;
    }

    // --- Pattern Compiler (zero java.util.regex.Pattern) ---

    private static Object compileMatcher(String text, int start, int end, boolean anchored) {
        int len = end - start;
        int wildcards = 0;
        boolean hasSep = false;
        boolean anchorStart = anchored;
        boolean anchorEnd = false;
        int bodyStart = start;
        int bodyEnd = end;

        for (int i = 0; i < len; i++) {
            char c = text.charAt(start + i);
            if (c == '*') {
                if (++wildcards > 2) return null;
            } else if (c == '^') {
                hasSep = true;
            } else if (c == '|') {
                if (i == 0 && !anchored) {
                    anchorStart = true;
                    bodyStart = start + 1;
                } else if (i == len - 1) {
                    anchorEnd = true;
                    bodyEnd = end - 1;
                } else {
                    return null;
                }
            }
        }

        // Fast pure prefix (anchored) or pure literal (!anchored)
        if (wildcards == 0 && !hasSep && !anchorEnd && (anchored || !anchorStart)) {
            return toLowerAsciiString(text.substring(bodyStart, bodyEnd));
        }

        String[] parts = new String[wildcards + 1];
        int pIdx = 0;
        int segStart = bodyStart;
        for (int i = bodyStart; i < bodyEnd; i++) {
            if (text.charAt(i) == '*') {
                parts[pIdx++] = toLowerAsciiString(text.substring(segStart, i));
                segStart = i + 1;
            }
        }
        parts[pIdx] = toLowerAsciiString(text.substring(segStart, bodyEnd));
        return new GlobPattern(parts, anchorStart, anchorEnd);
    }

    // --- Pure Helper Routines (zero regex, zero hot-path alloc) ---

    private static int anchoredOffset(String url) {
        int start = url.indexOf("://");
        int len = url.length();
        for (int i = start < 0 ? 0 : start + 3; i < len; i++) {
            char c = url.charAt(i);
            if (c == '/' || c == '?' || c == '#') return i;
        }
        return len;
    }

    private static int anchoredPortOffset(String url) {
        int start = url.indexOf("://");
        int len = url.length();
        boolean inBracket = false;
        for (int i = start < 0 ? 0 : start + 3; i < len; i++) {
            char c = url.charAt(i);
            if (c == '[') inBracket = true;
            else if (c == ']') inBracket = false;
            else if (c == '/' || c == '?' || c == '#' || (c == ':' && !inBracket)) return i;
        }
        return len;
    }

    private static long step(long code, char c) {
        if (c >= 'A' && c <= 'Z') c = (char) (c | 32);
        return ((code << 8) | (c & 255)) & 0xffffffffffL;
    }

    private static long gram5(String s) {
        long code = 0;
        for (int i = 0; i < 5; i++) code = step(code, s.charAt(i));
        return code;
    }

    private static long[] buildBoilerplateSet() {
        long[] table = new long[64];
        int mask = table.length - 1;
        for (int i = 0; i < BOILERPLATE_5GRAMS.length; i++) {
            long g = BOILERPLATE_5GRAMS[i];
            int slot = (int) mix64(g) & mask;
            while (table[slot] != 0L) slot = (slot + 1) & mask;
            table[slot] = g;
        }
        return table;
    }

    private static boolean isBoilerplate5Gram(long code) {
        int slot = (int) mix64(code) & BOILERPLATE_MASK;
        for (;;) {
            long k = BOILERPLATE_SET[slot];
            if (k == 0L) return false;
            if (k == code) return true;
            slot = (slot + 1) & BOILERPLATE_MASK;
        }
    }

    private static boolean isWordChar(char c) {
        return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9')
                || c == '_' || c == '.' || c == '%' || c == '-';
    }

    private static char toLowerAscii(char c) {
        return (c >= 'A' && c <= 'Z') ? (char) (c | 32) : c;
    }

    private static String toLowerAsciiString(String s) {
        int len = s.length();
        for (int i = 0; i < len; i++) {
            char c = s.charAt(i);
            if (c >= 'A' && c <= 'Z') {
                char[] chars = s.toCharArray();
                chars[i] = (char) (c | 32);
                for (int j = i + 1; j < len; j++) {
                    char cj = chars[j];
                    if (cj >= 'A' && cj <= 'Z') chars[j] = (char) (cj | 32);
                }
                return new String(chars);
            }
        }
        return s;
    }

    private static boolean equalsAsciiLower(String haystack, int offset, String lowerNeedle) {
        int n = lowerNeedle.length();
        for (int i = 0; i < n; i++) {
            char hc = haystack.charAt(offset + i);
            if (hc >= 'A' && hc <= 'Z') hc = (char) (hc | 32);
            if (hc != lowerNeedle.charAt(i)) return false;
        }
        return true;
    }

    private static boolean validHost(String host) {
        int len = host.length();
        if (len == 0 || len > 253) return false;
        char first = host.charAt(0);
        if (!isHostAlnum(first)) return false;
        if (len == 1) return true;
        char last = host.charAt(len - 1);
        if (!isHostAlnum(last)) return false;
        char prev = first;
        for (int i = 1; i < len - 1; i++) {
            char c = host.charAt(i);
            if (!isHostAlnum(c) && c != '.' && c != '-') return false;
            if (c == '.' && prev == '.') return false;
            prev = c;
        }
        return true;
    }

    private static boolean isHostAlnum(char c) {
        return (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9');
    }

    private static boolean isUnsafeSelector(String text, int start, int end) {
        for (int i = start; i < end; i++) {
            char c = text.charAt(i);
            if (c == '{' || c == '}' || c == ';' || c == '@' || c == '\\' || c == '<') return true;
            if (c == ':') {
                int rem = end - (i + 1);
                if (rem >= 6) {
                    char next = text.charAt(i + 1);
                    if (next == 'h' && rem >= 9 && text.regionMatches(i + 1, "has-text(", 0, 9)) return true;
                    if (next == 'c' && rem >= 9 && text.regionMatches(i + 1, "contains(", 0, 9)) return true;
                    if (next == 'm' && rem >= 12 && text.regionMatches(i + 1, "matches-css(", 0, 12)) return true;
                    if (next == 'x' && rem >= 6 && text.regionMatches(i + 1, "xpath(", 0, 6)) return true;
                    if (next == 's' && rem >= 6 && text.regionMatches(i + 1, "style(", 0, 6)) return true;
                    if (next == 'r' && rem >= 7 && text.regionMatches(i + 1, "remove(", 0, 7)) return true;
                    if (next == 'u' && rem >= 7 && text.regionMatches(i + 1, "upward(", 0, 7)) return true;
                }
            }
        }
        return false;
    }

    private static int parseTypeBit(String text, int start, int end) {
        int len = end - start;
        switch (len) {
            case 4:
                if (text.regionMatches(start, "font", 0, 4)) return 8;
                return 0;
            case 5:
                if (text.regionMatches(start, "image", 0, 5)) return 2;
                if (text.regionMatches(start, "media", 0, 5)) return 16;
                return 0;
            case 6:
                if (text.regionMatches(start, "script", 0, 6)) return 1;
                if (text.regionMatches(start, "object", 0, 6)) return 128;
                return 0;
            case 10:
                if (text.regionMatches(start, "stylesheet", 0, 10)) return 4;
                return 0;
            case 11:
                if (text.regionMatches(start, "subdocument", 0, 11)) return 32;
                return 0;
            case 14:
                if (text.regionMatches(start, "xmlhttprequest", 0, 14)) return 64;
                return 0;
            default:
                return 0;
        }
    }

    private static String trimFast(String s) {
        int end = s.length();
        int start = 0;
        while (start < end && s.charAt(start) <= ' ') start++;
        while (end > start && s.charAt(end - 1) <= ' ') end--;
        return (start == 0 && end == s.length()) ? s : s.substring(start, end);
    }

    private static boolean numericHost(String host) {
        for (int i = 0; i < host.length(); i++) {
            char c = host.charAt(i);
            if ((c < '0' || c > '9') && c != '.') return false;
        }
        return true;
    }

    private static boolean onDomain(String host, String domain) {
        int start = host.length() - domain.length();
        return start >= 0 && host.regionMatches(true, start, domain, 0, domain.length())
                && (start == 0 || host.charAt(start - 1) == '.');
    }

    private static int hashRange(String s, int start, int end) {
        int h = 0;
        for (int i = start; i < end; i++) h = 31 * h + s.charAt(i);
        return h;
    }

    private static int revHashRange(String s, int start, int end) {
        int h = 0;
        for (int i = end - 1; i >= start; i--) h = 31 * h + s.charAt(i);
        return h;
    }

    private static int mix32(int h) {
        h ^= h >>> 16;
        h *= 0x85ebca6b;
        h ^= h >>> 13;
        return h;
    }

    private static long mix64(long x) {
        x ^= x >>> 30;
        x *= 0xbf58476d1ce4e5b9L;
        x ^= x >>> 27;
        x *= 0x94d049bb133111ebL;
        return x ^ (x >>> 31);
    }

    private static long hash64(String s) {
        long h = 0xcbf29ce484222325L ^ ((long) s.length() << 48);
        int len = s.length();
        for (int i = 0; i < len; i++) {
            h ^= s.charAt(i);
            h *= 0x100000001b3L;
        }
        return mix64(h);
    }

    private static int nextPow2(int n) {
        int p = 1;
        while (p < n) p <<= 1;
        return p;
    }
}
