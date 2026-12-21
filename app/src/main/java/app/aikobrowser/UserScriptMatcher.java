package app.aikobrowser;

import java.net.URI;
import java.util.*;

/**
 * Hyperion X O(1) compiled UserScript URL routing engine (pure Java, zero android.* imports).
 * Replaces O(N * P) URI.create + linear rule scanning with:
 *  1. Zero-allocation RFC-2396 fast URL parser (with exact URI fallback for non-ASCII edge cases),
 *  2. Right-to-left single-pass reverse-hash host lookup (exact + wildcard subdomain + global),
 *  3. 3-bit single-word Bloom rejection + lock-free 256-slot hot URL result cache.
 *
 * Invariant: for every script list S and every URL u,
 *   UserScriptMatcher.compile(S).match(u) == linearScan(S, u) (exact order & elements).
 */
public final class UserScriptMatcher {
    public static final UserScriptMatcher EMPTY = new UserScriptMatcher(
            new UserScript[0], HostMap.EMPTY, HostMap.EMPTY, new int[0]);

    private static final int CACHE_MASK = 255;

    private static final class CacheSlot {
        final String url;
        final List<UserScript> matched;
        CacheSlot(String url, List<UserScript> matched) {
            this.url = url;
            this.matched = matched;
        }
    }

    private final UserScript[] scripts;
    private final HostMap exactHosts;
    private final HostMap subHosts;
    private final int[] wildcardScripts;
    private final CacheSlot[] cache;

    private UserScriptMatcher(UserScript[] scripts, HostMap exactHosts, HostMap subHosts, int[] wildcardScripts) {
        this.scripts = scripts;
        this.exactHosts = exactHosts;
        this.subHosts = subHosts;
        this.wildcardScripts = wildcardScripts;
        this.cache = scripts.length == 0 ? null : new CacheSlot[CACHE_MASK + 1];
    }

    public int scriptCount() { return scripts.length; }
    public int exactBucketCount() { return exactHosts.size; }
    public int subBucketCount() { return subHosts.size; }
    public int wildcardScriptCount() { return wildcardScripts.length; }

    public static UserScriptMatcher compile(List<UserScript> list) {
        if (list == null || list.isEmpty()) return EMPTY;
        UserScript[] arr = list.toArray(new UserScript[0]);
        Map<String, IntList> exact = new HashMap<>();
        Map<String, IntList> sub = new HashMap<>();
        IntList wild = new IntList();

        for (int i = 0; i < arr.length; i++) {
            UserScript s = arr[i];
            if (s == null) continue;
            boolean isWild = false;
            for (int j = 0; j < s.includes.size(); j++) {
                UserScript.UrlPattern p = s.includes.get(j);
                if (p.anyHost) {
                    isWild = true;
                    break;
                }
            }
            if (isWild) {
                wild.addUnique(i);
                continue;
            }
            for (int j = 0; j < s.includes.size(); j++) {
                UserScript.UrlPattern p = s.includes.get(j);
                Map<String, IntList> target = p.subdomains ? sub : exact;
                IntList bucket = target.get(p.host);
                if (bucket == null) {
                    bucket = new IntList();
                    target.put(p.host, bucket);
                }
                bucket.addUnique(i);
            }
        }
        return new UserScriptMatcher(
                arr,
                HostMap.build(exact),
                HostMap.build(sub),
                wild.toArray());
    }

    /** Hot cached lookup preserving exact script order; returns an unmodifiable list. */
    public List<UserScript> match(String url) {
        if (url == null || scripts.length == 0) return Collections.emptyList();
        CacheSlot[] c = cache;
        int slot = 0;
        if (c != null) {
            slot = mix32(url.hashCode()) & CACHE_MASK;
            CacheSlot hit = c[slot];
            if (hit != null && (hit.url == url || hit.url.equals(url))) return hit.matched;
        }
        List<UserScript> res = matchUncached(url);
        if (c != null && url.length() <= 1024) {
            c[slot] = new CacheSlot(url, res);
        }
        return res;
    }

    /** Uncached O(1) indexed lookup (zero URI allocation on standard ASCII HTTP(S) URLs). */
    public List<UserScript> matchUncached(String url) {
        if (url == null || scripts.length == 0 || url.length() > 8192) return Collections.emptyList();
        int len = url.length();
        if (len < 8) return Collections.emptyList();

        int schemeKind;
        int authStart;
        char c0 = url.charAt(0), c1 = url.charAt(1), c2 = url.charAt(2), c3 = url.charAt(3);
        if ((c0 != 'h' && c0 != 'H') || (c1 != 't' && c1 != 'T')
                || (c2 != 't' && c2 != 'T') || (c3 != 'p' && c3 != 'P')) {
            return Collections.emptyList();
        }
        char c4 = url.charAt(4);
        if (c4 == 's' || c4 == 'S') {
            if (len < 9 || url.charAt(5) != ':' || url.charAt(6) != '/' || url.charAt(7) != '/') {
                return Collections.emptyList();
            }
            schemeKind = 2;
            authStart = 8;
        } else if (c4 == ':' && url.charAt(5) == '/' && url.charAt(6) == '/') {
            schemeKind = 1;
            authStart = 7;
        } else {
            return Collections.emptyList();
        }

        // Parse authority boundaries
        int authEnd = len;
        for (int i = authStart; i < len; i++) {
            char c = url.charAt(i);
            if (c == '/' || c == '?' || c == '#') { authEnd = i; break; }
            if (c == '@' || c <= 0x20 || c >= 0x7F) {
                if (c == '@') return Collections.emptyList();
                return matchViaUriFallback(url);
            }
        }
        if (authEnd <= authStart || url.charAt(authStart) == '[') {
            return authEnd <= authStart ? Collections.emptyList() : matchViaUriFallback(url);
        }
        return matchAsciiHost(url, len, schemeKind, authStart, authEnd);
    }

    private List<UserScript> matchAsciiHost(String url, int len, int schemeKind, int authStart, int authEnd) {
        int hostEnd = authEnd;
        int port = (schemeKind == 2) ? 443 : 80;
        int colon = -1;
        boolean hasUpper = false;
        boolean prevDot = true;
        boolean prevDash = false;
        int lastDotInHost = -1;
        for (int i = authStart; i < authEnd; i++) {
            char c = url.charAt(i);
            if (c == ':') {
                if (colon >= 0) return Collections.emptyList();
                colon = i;
                hostEnd = i;
                break;
            }
            if ((c >= 'a' && c <= 'z') || (c >= '0' && c <= '9')) {
                prevDot = false;
                prevDash = false;
            } else if (c >= 'A' && c <= 'Z') {
                hasUpper = true;
                prevDot = false;
                prevDash = false;
            } else if (c == '.') {
                if (prevDot || prevDash) return matchViaUriFallback(url);
                prevDot = true;
                prevDash = false;
                lastDotInHost = i;
            } else if (c == '-') {
                if (prevDot) return matchViaUriFallback(url);
                prevDash = true;
                prevDot = false;
            } else {
                return matchViaUriFallback(url);
            }
        }
        if (hostEnd <= authStart || prevDash) return matchViaUriFallback(url);
        int effectiveHostEnd = (url.charAt(hostEnd - 1) == '.') ? hostEnd - 1 : hostEnd;
        if (effectiveHostEnd <= authStart) return matchViaUriFallback(url);
        int lastLabelStart = (lastDotInHost >= authStart && lastDotInHost < effectiveHostEnd)
                ? (lastDotInHost + 1) : authStart;
        char lastLabelFirst = url.charAt(lastLabelStart);
        if (lastLabelFirst >= '0' && lastLabelFirst <= '9') return matchViaUriFallback(url);

        if (colon >= 0) {
            int pStart = colon + 1;
            if (pStart < authEnd) {
                long parsedPort = 0;
                for (int i = pStart; i < authEnd; i++) {
                    char c = url.charAt(i);
                    if (c < '0' || c > '9') return Collections.emptyList();
                    parsedPort = parsedPort * 10 + (c - '0');
                    if (parsedPort > Integer.MAX_VALUE) return Collections.emptyList();
                }
                port = (int) parsedPort;
            }
        }

        // Fast zero-alloc candidate bitmask check before touching path/query
        long candidateMask = 0L;
        boolean precomputedMask = false;
        if (scripts.length <= 64 && !hasUpper) {
            candidateMask = lookupCandidates64(url, authStart, effectiveHostEnd);
            if (candidateMask == 0L) return Collections.emptyList();
            precomputedMask = true;
        }

        // Validate tail [authEnd, len) and find query/fragment bounds
        int pathStart = authEnd;
        int pathEnd = len;
        int queryStart = -1;
        int queryEnd = len;
        int fragStart = -1;
        for (int i = authEnd; i < len; i++) {
            char c = url.charAt(i);
            if (c <= 0x20 || c >= 0x7F || !isValidUriTailChar(c)) {
                return matchViaUriFallback(url);
            }
            if (c == '%') {
                if (i + 2 >= len || !isHex(url.charAt(i + 1)) || !isHex(url.charAt(i + 2))) {
                    return Collections.emptyList();
                }
                i += 2;
                continue;
            }
            if (c == '#' && fragStart < 0) {
                fragStart = i;
                if (queryStart < 0) pathEnd = i;
                else queryEnd = i;
            } else if (c == '?' && queryStart < 0 && fragStart < 0) {
                pathEnd = i;
                queryStart = i;
            }
        }
        if (queryStart >= 0 && fragStart < 0) queryEnd = len;

        String lowerHost;
        if (!hasUpper) {
            lowerHost = url.substring(authStart, effectiveHostEnd);
        } else {
            int hLen = effectiveHostEnd - authStart;
            char[] buf = new char[hLen];
            for (int i = 0; i < hLen; i++) {
                char ch = url.charAt(authStart + i);
                buf[i] = (ch >= 'A' && ch <= 'Z') ? (char) (ch | 32) : ch;
            }
            lowerHost = new String(buf);
        }

        if (precomputedMask) {
            return filterCandidates64(candidateMask, url, schemeKind, lowerHost, port, pathStart, pathEnd, queryStart, queryEnd);
        }
        return collectMatchesFast(url, schemeKind, lowerHost, port, pathStart, pathEnd, queryStart, queryEnd);
    }

    private long lookupCandidates64(String url, int start, int end) {
        long mask = 0L;
        for (int i = 0; i < wildcardScripts.length; i++) mask |= (1L << wildcardScripts[i]);
        if (!exactHosts.isEmpty() || !subHosts.isEmpty()) {
            int h = 0;
            boolean checkSub = !subHosts.isEmpty();
            for (int i = end - 1; i >= start; i--) {
                h = 31 * h + url.charAt(i);
                if (i == start) {
                    if (!exactHosts.isEmpty()) {
                        int[] ex = exactHosts.getRangeWithHash(url, start, end, h);
                        if (ex != null) for (int k = 0; k < ex.length; k++) mask |= (1L << ex[k]);
                    }
                    if (checkSub) {
                        int[] sb = subHosts.getRangeWithHash(url, start, end, h);
                        if (sb != null) for (int k = 0; k < sb.length; k++) mask |= (1L << sb[k]);
                    }
                } else if (checkSub && url.charAt(i - 1) == '.') {
                    int[] sb = subHosts.getRangeWithHash(url, i, end, h);
                    if (sb != null) for (int k = 0; k < sb.length; k++) mask |= (1L << sb[k]);
                }
            }
        }
        return mask;
    }

    private List<UserScript> filterCandidates64(long bits, String url, int schemeKind, String lowerHost, int port,
                                                int pathStart, int pathEnd, int queryStart, int queryEnd) {
        ArrayList<UserScript> out = null;
        while (bits != 0L) {
            int idx = Long.numberOfTrailingZeros(bits);
            bits &= bits - 1L;
            UserScript s = scripts[idx];
            if (s.matchesFast(url, schemeKind, lowerHost, port, pathStart, pathEnd, queryStart, queryEnd)) {
                if (out == null) out = new ArrayList<>(4);
                out.add(s);
            }
        }
        return out == null ? Collections.emptyList() : Collections.unmodifiableList(out);
    }

    private List<UserScript> collectMatchesFast(String url, int schemeKind, String lowerHost, int port,
                                                int pathStart, int pathEnd, int queryStart, int queryEnd) {
        int nScripts = scripts.length;
        // Fast bitmask path for <= 64 scripts (zero allocation when no candidate matches!)
        if (nScripts <= 64) {
            long candidateMask = 0L;
            for (int i = 0; i < wildcardScripts.length; i++) {
                candidateMask |= (1L << wildcardScripts[i]);
            }
            int hLen = lowerHost.length();
            if (!exactHosts.isEmpty() || !subHosts.isEmpty()) {
                int h = 0;
                boolean checkSub = !subHosts.isEmpty();
                for (int i = hLen - 1; i >= 0; i--) {
                    h = 31 * h + lowerHost.charAt(i);
                    if (i == 0) {
                        if (!exactHosts.isEmpty()) {
                            int[] ex = exactHosts.getWithHash(lowerHost, 0, h);
                            if (ex != null) {
                                for (int k = 0; k < ex.length; k++) candidateMask |= (1L << ex[k]);
                            }
                        }
                        if (checkSub) {
                            int[] sb = subHosts.getWithHash(lowerHost, 0, h);
                            if (sb != null) {
                                for (int k = 0; k < sb.length; k++) candidateMask |= (1L << sb[k]);
                            }
                        }
                    } else if (checkSub && lowerHost.charAt(i - 1) == '.') {
                        int[] sb = subHosts.getWithHash(lowerHost, i, h);
                        if (sb != null) {
                            for (int k = 0; k < sb.length; k++) candidateMask |= (1L << sb[k]);
                        }
                    }
                }
            }
            if (candidateMask == 0L) return Collections.emptyList();
            ArrayList<UserScript> out = null;
            long bits = candidateMask;
            while (bits != 0L) {
                int idx = Long.numberOfTrailingZeros(bits);
                bits &= bits - 1L;
                UserScript s = scripts[idx];
                if (s.matchesFast(url, schemeKind, lowerHost, port, pathStart, pathEnd, queryStart, queryEnd)) {
                    if (out == null) out = new ArrayList<>(4);
                    out.add(s);
                }
            }
            return out == null ? Collections.emptyList() : Collections.unmodifiableList(out);
        }

        // General path for > 64 scripts
        BitSet candidates = new BitSet(nScripts);
        for (int i = 0; i < wildcardScripts.length; i++) candidates.set(wildcardScripts[i]);
        int hLen = lowerHost.length();
        int h = 0;
        boolean checkSub = !subHosts.isEmpty();
        for (int i = hLen - 1; i >= 0; i--) {
            h = 31 * h + lowerHost.charAt(i);
            if (i == 0) {
                int[] ex = exactHosts.getWithHash(lowerHost, 0, h);
                if (ex != null) for (int k = 0; k < ex.length; k++) candidates.set(ex[k]);
                if (checkSub) {
                    int[] sb = subHosts.getWithHash(lowerHost, 0, h);
                    if (sb != null) for (int k = 0; k < sb.length; k++) candidates.set(sb[k]);
                }
            } else if (checkSub && lowerHost.charAt(i - 1) == '.') {
                int[] sb = subHosts.getWithHash(lowerHost, i, h);
                if (sb != null) for (int k = 0; k < sb.length; k++) candidates.set(sb[k]);
            }
        }
        if (candidates.isEmpty()) return Collections.emptyList();
        ArrayList<UserScript> out = null;
        for (int idx = candidates.nextSetBit(0); idx >= 0; idx = candidates.nextSetBit(idx + 1)) {
            UserScript s = scripts[idx];
            if (s.matchesFast(url, schemeKind, lowerHost, port, pathStart, pathEnd, queryStart, queryEnd)) {
                if (out == null) out = new ArrayList<>(4);
                out.add(s);
            }
        }
        return out == null ? Collections.emptyList() : Collections.unmodifiableList(out);
    }

    private List<UserScript> matchViaUriFallback(String url) {
        URI uri = UserScript.address(url);
        if (uri == null) return Collections.emptyList();
        ArrayList<UserScript> out = null;
        for (int i = 0; i < scripts.length; i++) {
            UserScript s = scripts[i];
            if (s.matches(uri)) {
                if (out == null) out = new ArrayList<>(4);
                out.add(s);
            }
        }
        return out == null ? Collections.emptyList() : Collections.unmodifiableList(out);
    }

    private static boolean isHex(char c) {
        return (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F');
    }

    private static boolean isValidUriTailChar(char c) {
        // Disallow characters rejected by java.net.URI: space, ", <, >, \, ^, `, {, |, }, [, ]
        if (c == '"' || c == '<' || c == '>' || c == '\\' || c == '^' || c == '`'
                || c == '{' || c == '|' || c == '}' || c == '[' || c == ']') {
            return false;
        }
        return true;
    }

    private static final class IntList {
        private int[] data = new int[4];
        private int size;

        void addUnique(int v) {
            if (size > 0 && data[size - 1] == v) return;
            if (size == data.length) data = Arrays.copyOf(data, data.length << 1);
            data[size++] = v;
        }

        int[] toArray() {
            return size == 0 ? new int[0] : Arrays.copyOf(data, size);
        }
    }

    private static final class HostMap {
        static final HostMap EMPTY = new HostMap();
        final String[] keys;
        final int[][] values;
        final int[] hashes;
        final long[] bloom;
        final int bloomWordMask;
        final int size;
        private final int mask;

        private HostMap() {
            keys = new String[0];
            values = new int[0][];
            hashes = new int[0];
            bloom = new long[0];
            bloomWordMask = 0;
            size = 0;
            mask = 0;
        }

        private HostMap(int count) {
            int cap = nextPow2(Math.max(16, count * 2));
            keys = new String[cap];
            values = new int[cap][];
            hashes = new int[cap];
            int bWords = Math.max(8, Math.min(2048, nextPow2(Math.max(8, count))));
            bloom = new long[bWords];
            bloomWordMask = bWords - 1;
            size = count;
            mask = cap - 1;
        }

        boolean isEmpty() { return size == 0; }

        static HostMap build(Map<String, IntList> src) {
            if (src.isEmpty()) return EMPTY;
            HostMap map = new HostMap(src.size());
            for (Map.Entry<String, IntList> e : src.entrySet()) {
                String key = e.getKey();
                int h = mix32(revHash(key));
                long check = (1L << (h >>> 15)) | (1L << (h >>> 21)) | (1L << (h >>> 26));
                map.bloom[h & map.bloomWordMask] |= check;
                int slot = h & map.mask;
                while (map.keys[slot] != null) slot = (slot + 1) & map.mask;
                map.keys[slot] = key;
                map.values[slot] = e.getValue().toArray();
                map.hashes[slot] = h;
            }
            return map;
        }

        int[] getWithHash(String host, int start, int rawRevHash) {
            return getRangeWithHash(host, start, host.length(), rawRevHash);
        }

        int[] getRangeWithHash(String host, int start, int end, int rawRevHash) {
            if (size == 0) return null;
            int h = mix32(rawRevHash);
            long check = (1L << (h >>> 15)) | (1L << (h >>> 21)) | (1L << (h >>> 26));
            if ((bloom[h & bloomWordMask] & check) != check) return null;
            int len = end - start;
            int slot = h & mask;
            for (;;) {
                String k = keys[slot];
                if (k == null) return null;
                if (hashes[slot] == h && k.length() == len && host.regionMatches(start, k, 0, len)) {
                    return values[slot];
                }
                slot = (slot + 1) & mask;
            }
        }
    }

    private static int revHash(String s) {
        int h = 0;
        for (int i = s.length() - 1; i >= 0; i--) h = 31 * h + s.charAt(i);
        return h;
    }

    private static int mix32(int h) {
        h ^= h >>> 16;
        h *= 0x85ebca6b;
        h ^= h >>> 13;
        return h;
    }

    private static int nextPow2(int n) {
        int p = 1;
        while (p < n) p <<= 1;
        return p;
    }
}
