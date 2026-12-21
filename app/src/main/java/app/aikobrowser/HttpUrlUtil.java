package app.aikobrowser;

import java.net.IDN;
import java.util.Locale;

/** Zero-allocation HTTP(S) URL validation and fast host/origin extraction (pure Java). */
public final class HttpUrlUtil {
    private static final int HOST_CACHE_MASK = 255;

    private static final class HostSlot {
        final String url;
        final String host;
        HostSlot(String url, String host) { this.url = url; this.host = host; }
    }

    private static final HostSlot[] HOST_CACHE = new HostSlot[HOST_CACHE_MASK + 1];

    private HttpUrlUtil() {}

    /**
     * Fast HTTP/HTTPS URL validator matching RangeDownload.requireHttp(new URL(url)) semantics
     * without allocating URL objects or throwing exceptions on invalid input.
     */
    public static boolean isHttp(String url) {
        return extractHostRangeEncoded(url, false) != 0L;
    }

    /** Returns normalized lowercase ASCII/punycode host, or "" if not a valid HTTP(S) URL. */
    public static String extractHost(String url) {
        if (url == null) return "";
        int len = url.length();
        if (len < 8) return "";
        int slot = mix32(url.hashCode()) & HOST_CACHE_MASK;
        HostSlot hit = HOST_CACHE[slot];
        if (hit != null && (hit.url == url || hit.url.equals(url))) return hit.host;
        String host = extractHostUncached(url);
        if (len <= 512) HOST_CACHE[slot] = new HostSlot(url, host);
        return host;
    }

    /** Single-pass uncached host extraction (pure Java, host-benchmarkable). */
    public static String extractHostUncached(String url) {
        if (url == null) return "";
        long packed = extractHostRangeEncoded(url, false);
        if (packed == 0L) return "";
        int start = (int) (packed & 0xFFFFL);
        int end = (int) ((packed >>> 16) & 0xFFFFL);
        int flags = (int) (packed >>> 32);
        while (end > start && url.charAt(end - 1) == '.') end--;
        if (end <= start) return "";
        if ((flags & 3) == 0) return url.substring(start, end);
        if ((flags & 2) == 0) return toLowerAsciiRange(url, start, end);
        return normalizeIdnRange(url, start, end);
    }

    /**
     * Returns canonical HTTPS origin ("https://host" or "https://host:port" omitting :443),
     * or "" if not a valid HTTPS URL suitable for preconnect.
     */
    public static String extractOrigin(String url) {
        if (url == null) return "";
        long packed = extractHostRangeEncoded(url, true);
        if (packed == 0L) return "";
        int start = (int) (packed & 0xFFFFL);
        int hostEnd = (int) ((packed >>> 16) & 0xFFFFL);
        int flags = (int) ((packed >>> 32) & 0xFFFFL);
        int port = (int) ((packed >>> 48) & 0xFFFFL);
        int trimEnd = hostEnd;
        while (trimEnd > start && url.charAt(trimEnd - 1) == '.') trimEnd--;
        if (trimEnd <= start) return "";
        String host;
        if ((flags & 3) == 0) host = url.substring(start, trimEnd);
        else if ((flags & 2) == 0) host = toLowerAsciiRange(url, start, trimEnd);
        else host = normalizeIdnRange(url, start, trimEnd);
        if (host.isEmpty()) return "";
        if (port == 0 || port == 443) return "https://" + host;
        return "https://" + host + ":" + port;
    }

    /**
     * Single-pass fused validator & authority parser.
     * Returns 0L if invalid, otherwise packs:
     *   bits 0..15  = hostStart (7 or 8)
     *   bits 16..31 = hostEnd (<= 65535; falls back cleanly for >65535 via reject)
     *   bits 32..47 = flags (bit0=hasUpper, bit1=hasNonAscii)
     *   bits 48..63 = port (0 if omitted, 1..65535 if explicit)
     */
    private static long extractHostRangeEncoded(String url, boolean httpsOnly) {
        if (url == null) return 0L;
        int len = url.length();
        if (len < 8) return 0L;
        int authStart = schemePrefixLength(url, httpsOnly);
        if (authStart < 0 || authStart >= len) return 0L;

        char first = url.charAt(authStart);
        int hostEnd;
        int authEnd = len;
        int port = 0;
        int flags = 0;

        if (first == '[') {
            int close = -1;
            int i = authStart + 1;
            for (; i < len; i++) {
                char c = url.charAt(i);
                if (c <= 0x1F || c == 0x7F) return 0L;
                if (c == ']') { close = i; break; }
                if (c >= 'A' && c <= 'F') flags |= 1;
                else if (!isIpv6CharLower(c)) return 0L;
            }
            if (close <= authStart + 1) return 0L;
            hostEnd = close + 1;
            int cur = hostEnd;
            if (cur < len) {
                char next = url.charAt(cur);
                if (next == ':') {
                    cur++;
                    int pStart = cur;
                    int pVal = 0;
                    while (cur < len) {
                        char c = url.charAt(cur);
                        if (c == '/' || c == '?' || c == '#') break;
                        if (c < '0' || c > '9') return 0L;
                        pVal = pVal * 10 + (c - '0');
                        if (pVal > 65535) return 0L;
                        cur++;
                    }
                    if (cur > pStart) {
                        if (pVal <= 0 || cur - pStart > 5) return 0L;
                        port = pVal;
                    }
                    authEnd = cur;
                } else if (next == '/' || next == '?' || next == '#') {
                    authEnd = cur;
                } else {
                    return 0L;
                }
            }
        } else {
            int colon = -1;
            boolean hasNonDot = false;
            int pVal = 0;
            int pDigits = 0;
            int i = authStart;
            for (; i < len; i++) {
                char c = url.charAt(i);
                if (c == '/' || c == '?' || c == '#') {
                    authEnd = i;
                    break;
                }
                if (c <= 0x1F || c == 0x7F) return 0L;
                if (c == ':') {
                    if (colon >= 0) return 0L;
                    colon = i;
                    continue;
                }
                if (colon < 0) {
                    if (c >= 'a' && c <= 'z') {
                        hasNonDot = true;
                    } else if (c == '.') {
                        // valid dot
                    } else if (c >= '0' && c <= '9' || c == '-' || c == '_') {
                        hasNonDot = true;
                    } else if (c >= 'A' && c <= 'Z') {
                        hasNonDot = true;
                        flags |= 1;
                    } else if (c > 0x7F) {
                        if (Character.isWhitespace(c) || Character.isISOControl(c)) return 0L;
                        hasNonDot = true;
                        flags |= 2;
                    } else {
                        return 0L;
                    }
                } else {
                    if (c < '0' || c > '9') return 0L;
                    pDigits++;
                    if (pDigits > 5) return 0L;
                    pVal = pVal * 10 + (c - '0');
                }
            }
            hostEnd = colon >= 0 ? colon : authEnd;
            if (hostEnd <= authStart || !hasNonDot) return 0L;
            if (colon >= 0 && pDigits > 0) {
                if (pVal <= 0 || pVal > 65535) return 0L;
                port = pVal;
            }
            if ((flags & 2) != 0) {
                int tEnd = hostEnd;
                while (tEnd > authStart && url.charAt(tEnd - 1) == '.') tEnd--;
                if (tEnd <= authStart || normalizeIdnRange(url, authStart, tEnd).isEmpty()) return 0L;
            }
        }

        // Validate tail has no control chars
        if (hostEnd > 65535) return 0L;
        for (int i = authEnd; i < len; i++) {
            char c = url.charAt(i);
            if (c <= 0x1F || c == 0x7F) return 0L;
        }
        return (long) authStart
                | (((long) hostEnd) << 16)
                | (((long) flags) << 32)
                | (((long) port) << 48);
    }

    private static int schemePrefixLength(String url, boolean httpsOnly) {
        int len = url.length();
        if (len < 8) return -1;
        char c0 = url.charAt(0);
        char c1 = url.charAt(1);
        char c2 = url.charAt(2);
        char c3 = url.charAt(3);
        if ((c0 != 'h' && c0 != 'H') || (c1 != 't' && c1 != 'T')
                || (c2 != 't' && c2 != 'T') || (c3 != 'p' && c3 != 'P')) {
            return -1;
        }
        char c4 = url.charAt(4);
        if (c4 == 's' || c4 == 'S') {
            if (len < 9) return -1;
            return (url.charAt(5) == ':' && url.charAt(6) == '/' && url.charAt(7) == '/') ? 8 : -1;
        }
        if (httpsOnly) return -1;
        return (c4 == ':' && url.charAt(5) == '/' && url.charAt(6) == '/') ? 7 : -1;
    }

    private static boolean isIpv6CharLower(char c) {
        return (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || c == ':' || c == '.';
    }

    private static String toLowerAsciiRange(String url, int start, int end) {
        int len = end - start;
        char[] out = new char[len];
        for (int i = 0; i < len; i++) {
            char c = url.charAt(start + i);
            out[i] = (c >= 'A' && c <= 'Z') ? (char) (c | 32) : c;
        }
        return new String(out);
    }

    private static String normalizeIdnRange(String url, int start, int end) {
        try {
            String ascii = IDN.toASCII(url.substring(start, end));
            return ascii.toLowerCase(Locale.ROOT);
        } catch (IllegalArgumentException ignored) {
            return "";
        }
    }

    private static int mix32(int h) {
        h ^= h >>> 16;
        h *= 0x85ebca6b;
        h ^= h >>> 13;
        return h;
    }
}
