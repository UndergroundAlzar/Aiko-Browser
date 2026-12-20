package app.aikobrowser;

/**
 * Pure-Java URL tracking parameter cleaner (zero android.* imports).
 * Strips unambiguous global and CN tracking query parameters while preserving
 * all functional parameters, raw percent-encoding, and URL fragments verbatim.
 */
public final class UrlCleaner {
    private static final String[] TRACKING_LIST = {
            // Global ad / analytics / newsletter click IDs
            "fbclid", "fb_action_ids", "fb_action_types", "fb_source", "fb_ref",
            "gclid", "gclsrc", "gbraid", "wbraid", "dclid",
            "msclkid", "yclid", "ymclid", "twclid", "ttclid", "li_fat_id",
            "mc_cid", "mc_eid",
            "_hsenc", "_hsmi", "hsctatracking",
            "igshid", "igsh",
            "si",
            "ref_src", "ref_url",
            "s_kwcid", "ef_id", "vero_id", "vero_conv",
            "oly_enc_id", "oly_anon_id", "_openstat",
            "wickedid", "mkt_tok", "rb_clickid", "epik", "scid",
            "_ga", "_gl", "_bhlid",
            "guccounter", "guce_referrer", "guce_referrer_sig",
            // Chinese ecosystem unambiguous share / telemetry tracking params
            "spm", "spm_id_from", "from_spmid",
            "vd_source", "bbid", "b_lsid",
            "share_source", "share_medium", "share_plat",
            "share_session_id", "share_tag", "share_times", "share_from",
            "ali_trackid", "bd_vid"
    };
    private static final int TABLE_MASK = 255;
    private static final String[] TRACKING_KEYS = new String[TABLE_MASK + 1];
    private static final int[] TRACKING_HASHES = new int[TABLE_MASK + 1];
    private static final int MAX_KEY_LEN;
    private static final int MIN_KEY_LEN = 2;

    static {
        int maxL = 4;
        for (String k : TRACKING_LIST) {
            if (k.length() > maxL) maxL = k.length();
            int h = hashAsciiLower(k, 0, k.length());
            int slot = h & TABLE_MASK;
            while (TRACKING_KEYS[slot] != null) slot = (slot + 1) & TABLE_MASK;
            TRACKING_KEYS[slot] = k;
            TRACKING_HASHES[slot] = h;
        }
        MAX_KEY_LEN = Math.max(48, maxL);
    }

    private UrlCleaner() {}

    /**
     * Removes well-known tracking query parameters from an HTTP(S) URL.
     * Non-HTTP(S) URLs, malformed inputs, and URLs without tracking parameters
     * are returned untouched (preserving exact reference when unchanged).
     */
    public static String clean(String url) {
        if (url == null || url.length() < 10) return url;
        int q = url.indexOf('?');
        if (q < 8) return url;
        int hash = url.indexOf('#');
        int end = hash >= 0 ? hash : url.length();
        if (q >= end || q + 1 >= end) return url;
        if (!HttpUrlUtil.isHttp(url)) return url;
        int queryStart = q + 1;

        StringBuilder kept = null;
        boolean removedAny = false;
        int segStart = queryStart;
        int keptCount = 0;

        while (segStart <= end) {
            int amp = url.indexOf('&', segStart);
            int segEnd = (amp < 0 || amp > end) ? end : amp;

            boolean drop = false;
            if (segEnd > segStart) {
                int eq = url.indexOf('=', segStart);
                int keyEnd = (eq < 0 || eq > segEnd) ? segEnd : eq;
                if (keyEnd > segStart && isTrackingKey(url, segStart, keyEnd)) {
                    drop = true;
                }
            }

            if (drop) {
                if (!removedAny) {
                    removedAny = true;
                    kept = new StringBuilder(url.length());
                    kept.append(url, 0, q);
                    // Replay previously accepted segments prior to segStart.
                    int prevStart = queryStart;
                    while (prevStart < segStart) {
                        int prevAmp = url.indexOf('&', prevStart);
                        int prevEnd = (prevAmp < 0 || prevAmp > segStart - 1) ? (segStart - 1) : prevAmp;
                        if (prevEnd > prevStart) {
                            kept.append(keptCount == 0 ? '?' : '&');
                            kept.append(url, prevStart, prevEnd);
                            keptCount++;
                        }
                        if (prevAmp < 0 || prevAmp >= segStart - 1) break;
                        prevStart = prevAmp + 1;
                    }
                }
            } else if (removedAny && segEnd > segStart) {
                kept.append(keptCount == 0 ? '?' : '&');
                kept.append(url, segStart, segEnd);
                keptCount++;
            }

            if (amp < 0 || amp >= end) break;
            segStart = amp + 1;
        }

        if (!removedAny) return url;
        if (hash >= 0) kept.append(url, hash, url.length());
        return kept.toString();
    }

    /** Returns true if cleaning changed the URL. */
    public static boolean wasCleaned(String raw, String cleaned) {
        return raw != null && cleaned != null && !raw.equals(cleaned);
    }

    private static boolean isTrackingKey(String url, int start, int end) {
        int len = end - start;
        if (len < MIN_KEY_LEN || len > MAX_KEY_LEN) return false;
        if (len >= 4) {
            char c0 = toLowerAscii(url.charAt(start));
            if (c0 == 'u'
                    && toLowerAscii(url.charAt(start + 1)) == 't'
                    && toLowerAscii(url.charAt(start + 2)) == 'm'
                    && url.charAt(start + 3) == '_') {
                return true;
            }
            if (c0 == 'h'
                    && toLowerAscii(url.charAt(start + 1)) == 's'
                    && toLowerAscii(url.charAt(start + 2)) == 'a'
                    && url.charAt(start + 3) == '_') {
                return true;
            }
        }
        int h = hashAsciiLower(url, start, end);
        int slot = h & TABLE_MASK;
        for (;;) {
            String k = TRACKING_KEYS[slot];
            if (k == null) return false;
            if (TRACKING_HASHES[slot] == h && k.length() == len && equalsAsciiLower(url, start, k)) {
                return true;
            }
            slot = (slot + 1) & TABLE_MASK;
        }
    }

    private static char toLowerAscii(char c) {
        return (c >= 'A' && c <= 'Z') ? (char) (c | 32) : c;
    }

    private static int hashAsciiLower(String s, int start, int end) {
        int h = 0x811c9dc5;
        for (int i = start; i < end; i++) {
            char c = s.charAt(i);
            if (c >= 'A' && c <= 'Z') c = (char) (c | 32);
            h ^= c;
            h *= 0x01000193;
        }
        h ^= h >>> 16;
        return h;
    }

    private static boolean equalsAsciiLower(String s, int start, String lowerKey) {
        int n = lowerKey.length();
        for (int i = 0; i < n; i++) {
            char c = s.charAt(start + i);
            if (c >= 'A' && c <= 'Z') c = (char) (c | 32);
            if (c != lowerKey.charAt(i)) return false;
        }
        return true;
    }
}
