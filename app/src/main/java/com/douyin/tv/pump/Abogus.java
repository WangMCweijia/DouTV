package com.douyin.tv.pump;

import java.nio.charset.Charset;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;

/**
 * Pure-Java implementation of douyin's web request signing.
 *
 * Two independent primitives:
 *  - {@link #abogus} : the `a_bogus` query parameter (a 98-slot telemetry block
 *    that is lightly mixed and RC4'd, then base64'd with a private alphabet).
 *  - {@link #signUrl}: appends `uifid`, `timestamp` and the secsdk
 *    `x-secsdk-web-signature` (an MD5 over a fixed salt plus the query).
 *
 * No JS engine, no WebView, no native library. The byte-for-byte behaviour is
 * pinned by test vectors generated from the reference implementation, so the
 * algorithm can run on any ABI a TV happens to use.
 */
public final class Abogus {

    private Abogus() {}

    // Slot indices inside the 88 byte telemetry block.
    private static final int S_MARKER = 24, S_INK = 22, S_TIME_BUCKET = 26,
            S_COUNTER_BUCKET = 27, S_ELAPSED = 28, S_NOW = 29, S_PROBE = 35,
            S_RANDOM_FLAGS = 38, S_RANDOM_VALUES = 40, S_TRACK = 44,
            S_PARAMS_HASH = 48, S_PARAMS_SCAN_START = 50, S_PARAMS_SCAN_RESULT = 51,
            S_BODY_HASH = 52, S_BODY_SCAN_START = 54, S_BODY_SCAN_RESULT = 55,
            S_PROBE_HASH = 56, S_PROBE_SCAN_START = 58, S_PROBE_SCAN_RESULT = 59,
            S_INK_BYTES = 60, S_TAMPERED = 66, S_PAGE_ID = 67, S_AID = 71,
            S_FP_LEN = 79, S_MARKER_LEN = 84;

    private static final int[] SLOT_ORDER = {
            34, 44, 56, 61, 73, 29, 70, 45, 35, 49, 38, 66, 51, 68, 28, 48, 64,
            47, 30, 71, 26, 55, 31, 69, 59, 40, 62, 63, 27, 72, 41, 74, 57, 52,
            42, 39, 33, 67, 53, 43, 65, 46, 36, 24, 60, 32, 79, 80, 84, 85
    };

    private static final int[] CHECKSUM_SLOTS = {
            24, 26, 27, 28, 29, 30, 31, 32, 33, 34, 35, 36, 38, 39, 40, 41, 42,
            43, 44, 45, 46, 47, 48, 49, 51, 52, 53, 55, 56, 57, 59, 60, 61, 62,
            63, 64, 65, 66, 67, 68, 69, 70, 71, 72, 73, 74, 79, 80, 84, 85
    };

    private static final String ALPHABET =
            "Dkdpgh2ZmsQB80/MfvV36XI1R45-WUAlEixNLwoqYTOPuzKFjJnry79HbGcaStCe";
    private static final String ALPHABET_WE =
            "ckdp1h4ZKsUB80/Mfvw36XIgR25+WQAlEi7NLboqYTOPuzmFjJnryx9HVGDaStCe";

    /** Fixed salt prepended to the secsdk MD5 payload. */
    private static final String SECSDK_SALT = "A96D855A08C0A9707F8BEF0D9A527E4E";
    /** Salt appended to query/body before hashing into the telemetry block. */
    private static final String PARAM_SALT = "dhzx";
    private static final String VERSION = "1.0.1.19-fix.01";
    private static final long TIME_BASE = 1721836800000L;

    /** Default environment. The UA is replaced per request. */
    private static final String PLATFORM = "MacIntel";
    private static final int AID = 6383;
    private static final int PAGE_ID = 6241;
    private static final int PROBE = 37;
    private static final int TRACK = 14;
    private static final int[] RANDOM = {0, 0, 0, 0, 1};
    private static final int SCREEN_W = 1440, SCREEN_H = 900;
    private static final int INNER_W = 800, INNER_H = 600, OUTER_W = 1200, OUTER_H = 856;

    /** Random source; production uses Math.random, tests inject an LCG. */
    public interface Rng {
        double next();
    }

    public static String abogus(String query, String body, String ua) {
        return abogus(query, body, ua, System.currentTimeMillis(), new Rng() {
            @Override
            public double next() {
                return Math.random();
            }
        });
    }

    public static String abogus(String query, String body, String ua, long now, Rng rng) {
        Built built = build(query, body, ua, now, now, 1, rng);

        // RNG order must match the reference exactly: version block (inside
        // build), then the 4 byte prefix, then the per-triple transform.
        byte[] prefix = randomBytes(new int[]{3, 82}, 1, rng);
        byte[] transformed = transform(built.plain, rng);
        byte[] joined = concat(built.version, transformed);
        byte[] encrypted = rc4(joined, new int[]{211});
        return base64(concat(prefix, encrypted), ALPHABET);
    }

    private static final class Built {
        final byte[] plain;
        final byte[] version;

        Built(byte[] plain, byte[] version) {
            this.plain = plain;
            this.version = version;
        }
    }

    /** The 88 byte slot block turned into the transmitted plaintext. */
    private static Built build(String query, String body, String ua, long now,
                               long initAt, int counter, Rng rng) {
        int[] slots = buildSlots(query, body, ua, now, initAt, counter, rng);
        byte[] fingerprint = ascii(veString());
        byte[] marker = ascii((int) ((now + 3) & 255) + ",");
        byte[] version = versionBlock(rng);

        int size = SLOT_ORDER.length + fingerprint.length + marker.length + 1;
        byte[] plain = new byte[size];
        int k = 0;
        for (int slot : SLOT_ORDER) plain[k++] = (byte) (slots[slot] & 255);
        System.arraycopy(fingerprint, 0, plain, k, fingerprint.length);
        k += fingerprint.length;
        System.arraycopy(marker, 0, plain, k, marker.length);
        k += marker.length;

        int checksum = 0;
        for (byte v : version) checksum ^= v & 255;
        for (int slot : CHECKSUM_SLOTS) checksum ^= slots[slot] & 255;
        plain[k] = (byte) (checksum & 255);

        return new Built(plain, version);
    }

    /** Adds uifid/timestamp/x-secsdk-web-signature to a URL. */
    public static String signUrl(String url, String uifid, long timestamp) {
        int hash = url.indexOf('#');
        String base = hash < 0 ? url : url.substring(0, hash);
        int qm = base.indexOf('?');
        String origin = qm < 0 ? base : base.substring(0, qm);
        String query = qm < 0 ? "" : base.substring(qm + 1);

        if (param(query, "x-secsdk-web-signature") != null) return url;

        String existing = param(query, "uifid");
        String uid = existing != null ? existing : uifid;
        List<String> extra = new ArrayList<>();
        if (existing == null) extra.add("uifid=" + uid);
        if (param(query, "timestamp") == null) extra.add("timestamp=" + timestamp);

        String signedQuery = query;
        if (!extra.isEmpty()) {
            signedQuery = query.isEmpty() ? join(extra) : query + "&" + join(extra);
        }
        String sig = md5Hex(uid + "_" + timestamp + "_" + SECSDK_SALT + "_" + signedQuery);

        extra.add("x-secsdk-web-signature=" + sig);
        return origin + (query.isEmpty() ? "" : "?" + query)
                + (query.isEmpty() ? "?" : "&") + join(extra);
    }

    // ------------------------------------------------------------------ blocks

    private static int[] buildSlots(String query, String body, String ua, long now,
                                    long initAt, int counter, Rng rng) {
        int[] slots = new int[88];

        Block block = hashes(query, body, ua);
        byte[] fingerprint = ascii(veString());
        byte[] marker = ascii((int) ((now + 3) & 255) + ",");

        slots[S_MARKER] = 41;
        slots[S_TIME_BUCKET] = (int) (((now - TIME_BASE) / 1e3 / 60 / 60 / 24 / 14)) & 255;
        long ink = initAt > 0 ? initAt - 1 : 1000;
        slots[S_INK] = (int) (ink & 255);
        slots[S_COUNTER_BUCKET] = counterBucket(counter);
        slots[S_ELAPSED] = initAt > 0 ? (int) ((now - initAt + 3) & 255) : 2;
        writeLe(slots, S_NOW, now, 6);
        writeLe(slots, S_PROBE, PROBE, 2);
        writeLe(slots, S_RANDOM_FLAGS, RANDOM[4], 2);
        slots[S_RANDOM_VALUES] = RANDOM[0];
        slots[S_RANDOM_VALUES + 1] = RANDOM[1];
        slots[S_RANDOM_VALUES + 2] = RANDOM[2];
        slots[S_RANDOM_VALUES + 3] = RANDOM[3];
        writeLe(slots, S_TRACK, TRACK, 4);
        slots[S_TAMPERED] = 3;
        slots[S_PARAMS_HASH] = block.params[9] & 255;
        slots[S_PARAMS_HASH + 1] = block.params[18] & 255;
        slots[S_PARAMS_SCAN_START] = 3;
        slots[S_PARAMS_SCAN_RESULT] = scan(block.params, 3, 11, 12, RANDOM[4], 2);
        slots[S_BODY_HASH] = block.body[10] & 255;
        slots[S_BODY_HASH + 1] = block.body[19] & 255;
        slots[S_BODY_SCAN_START] = 4;
        slots[S_BODY_SCAN_RESULT] = scan(block.body, 4, 8, 9, RANDOM[4], 4);
        slots[S_PROBE_HASH] = block.probe[11] & 255;
        slots[S_PROBE_HASH + 1] = block.probe[21] & 255;
        slots[S_PROBE_SCAN_START] = 5;
        slots[S_PROBE_SCAN_RESULT] = scan(block.probe, 5, 12, 13, RANDOM[4], 8);
        writeLe(slots, S_INK_BYTES, ink, 6);
        writeLe(slots, S_PAGE_ID, PAGE_ID, 4);
        writeLe(slots, S_AID, AID, 4);

        slots[S_FP_LEN] = fingerprint.length & 255;
        slots[S_FP_LEN + 1] = (fingerprint.length >> 8) & 255;
        slots[S_MARKER_LEN] = marker.length & 255;
        slots[S_MARKER_LEN + 1] = (marker.length >> 8) & 255;
        return slots;
    }

    private static final class Block {
        final byte[] params;
        final byte[] body;
        final byte[] probe;

        Block(byte[] params, byte[] body, byte[] probe) {
            this.params = params;
            this.body = body;
            this.probe = probe;
        }
    }

    private static Block hashes(String query, String body, String ua) {
        byte[] probeB64 = ascii(base64(rc4(ascii(ua.trim()),
                new int[]{PROBE >> 8, PROBE & 255, TRACK & 255}), ALPHABET_WE));
        return new Block(
                Sm3.digest(Sm3.digest(utf8(query + PARAM_SALT))),
                Sm3.digest(Sm3.digest(utf8(body + PARAM_SALT))),
                Sm3.digest(probeB64)
        );
    }

    private static String veString() {
        return INNER_W + "|" + INNER_H + "|" + OUTER_W + "|" + OUTER_H + "|"
                + SCREEN_W + "|" + SCREEN_H + "|" + SCREEN_W + "|" + SCREEN_H + "|" + PLATFORM;
    }

    private static int counterBucket(int counter) {
        return counter > 10745 ? 3 : counter > 1283 ? 4 : counter > 139 ? 5 : 6;
    }

    private static byte[] versionBlock(Rng rng) {
        return concat(
                randomBytes(new int[]{1, 0}, 0, rng),
                randomBytes(new int[]{1, 0}, 2, rng)
        );
    }

    private static byte[] randomBytes(int[] n, int mode, Rng rng) {
        int o = (int) (rng.next() * 65535);
        int a = o & 255;
        int i = (o >> 8) & 255;
        if (mode == 1) i = browserHighByte(rng);
        if (mode == 2) {
            a = randomLowByte(rng);
            i = permissionByte(rng);
        }
        return new byte[]{
                (byte) (a & 170 | n[0] & 85),
                (byte) (a & 85 | n[0] & 170),
                (byte) (i & 170 | n[1] & 85),
                (byte) (i & 85 | n[1] & 170)
        };
    }

    /** Chrome contributes 0 to the high byte. */
    private static int browserHighByte(Rng rng) {
        return (int) (rng.next() * 40) + 0;
    }

    private static int randomLowByte(Rng rng) {
        int t = (int) (rng.next() * 240);
        return t > 109 ? t + t % 2 + 1 : t;
    }

    private static int permissionByte(Rng rng) {
        int t = (int) (rng.next() * 255) & 77;
        // own=granted && sealed
        t |= 2;
        t |= 16;
        // proto=grnated && sealed
        t |= 32;
        t |= 128;
        return t;
    }

    private static byte[] transform(byte[] in, Rng rng) {
        byte[] out = new byte[(int) Math.ceil(in.length / 3.0) * 4];
        int r = 0;
        for (int o = 0; o < in.length; o += 3) {
            if (o + 2 < in.length) {
                int a = (int) (rng.next() * 1000) & 255;
                int i = in[o] & 255, s = in[o + 1] & 255, c = in[o + 2] & 255;
                out[r++] = (byte) (a & 145 | i & 110);
                out[r++] = (byte) (a & 66 | s & 189);
                out[r++] = (byte) (a & 44 | c & 211);
                out[r++] = (byte) (i & 145 | s & 66 | c & 44);
            } else {
                out[r++] = in[o];
                if (o + 1 < in.length) out[r++] = in[o + 1];
            }
        }
        byte[] trimmed = new byte[r];
        System.arraycopy(out, 0, trimmed, 0, r);
        return trimmed;
    }

    /** The variant of RC4 the web client uses (reverse S init). */
    private static byte[] rc4(byte[] data, int[] key) {
        int t = Math.min(key.length, 256);
        if (t == 0) throw new IllegalArgumentException("rc4 key must not be empty");
        int[] s = new int[256];
        for (int i = 0; i < 256; i++) s[i] = 255 - i;
        int o = 0;
        for (int i = 0; i < 256; i++) {
            int c = s[i];
            o = (o * (c + 1) + key[i % t]) & 255;
            int u = s[o];
            s[i] = u;
            s[o] = c;
        }
        byte[] out = new byte[data.length];
        int x = 0;
        o = 0;
        for (int i = 0; i < data.length; i++) {
            x = (x + 1) & 255;
            o = (o + s[x]) & 255;
            int c = s[x], u = s[o];
            s[x] = u;
            s[o] = c;
            out[i] = (byte) (data[i] ^ s[(c + u) & 255]);
        }
        return out;
    }

    private static int scan(byte[] arr, int start, int target, int fallback,
                            int rngFlag, int mask) {
        int i = start;
        if (i >= arr.length) return fallback;
        int v = arr[i] & 255;
        while (v == target) {
            i += 1;
            v = i < arr.length ? arr[i] & 255 : fallback;
        }
        return (rngFlag & mask) != 0 ? target : v;
    }

    private static void writeLe(int[] dst, int off, long value, int n) {
        for (int o = 0; o < n; o++) dst[off + o] = (int) ((value >> (8 * o)) & 255);
    }

    // ------------------------------------------------------------------ codec

    static String base64(byte[] data, String alphabet) {
        StringBuilder out = new StringBuilder((data.length + 2) / 3 * 4);
        int i = 0;
        while (i + 2 < data.length) {
            int n = (data[i] & 255) << 16 | (data[i + 1] & 255) << 8 | (data[i + 2] & 255);
            out.append(alphabet.charAt(n >> 18 & 63))
                    .append(alphabet.charAt(n >> 12 & 63))
                    .append(alphabet.charAt(n >> 6 & 63))
                    .append(alphabet.charAt(n & 63));
            i += 3;
        }
        int rest = data.length - i;
        if (rest == 1) {
            int n = (data[i] & 255) << 16;
            out.append(alphabet.charAt(n >> 18 & 63))
                    .append(alphabet.charAt(n >> 12 & 63))
                    .append("==");
        } else if (rest == 2) {
            int n = (data[i] & 255) << 16 | (data[i + 1] & 255) << 8;
            out.append(alphabet.charAt(n >> 18 & 63))
                    .append(alphabet.charAt(n >> 12 & 63))
                    .append(alphabet.charAt(n >> 6 & 63))
                    .append('=');
        }
        return out.toString();
    }

    private static final Charset UTF8 = Charset.forName("UTF-8");

    private static byte[] utf8(String s) {
        return s.getBytes(UTF8);
    }

    /** charCode & 255 (the reference uses latin1-ish bytes). */
    private static byte[] ascii(String s) {
        byte[] b = new byte[s.length()];
        for (int i = 0; i < s.length(); i++) b[i] = (byte) (s.charAt(i) & 255);
        return b;
    }

    private static byte[] toBytes(int[] slots) {
        byte[] b = new byte[slots.length];
        for (int i = 0; i < slots.length; i++) b[i] = (byte) (slots[i] & 255);
        return b;
    }

    private static byte[] concat(byte[] a, byte[] b) {
        byte[] r = new byte[a.length + b.length];
        System.arraycopy(a, 0, r, 0, a.length);
        System.arraycopy(b, 0, r, a.length, b.length);
        return r;
    }

    private static byte[] md5(byte[] data) {
        try {
            return MessageDigest.getInstance("MD5").digest(data);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    static String md5Hex(String text) {
        byte[] d = md5(utf8(text));
        StringBuilder sb = new StringBuilder(32);
        for (byte b : d) sb.append(String.format("%02x", b & 255));
        return sb.toString();
    }

    private static String param(String query, String name) {
        for (String part : query.split("&")) {
            int eq = part.indexOf('=');
            if (eq != -1 && part.substring(0, eq).equals(name)) return part.substring(eq + 1);
        }
        return null;
    }

    private static String join(List<String> parts) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < parts.size(); i++) {
            if (i > 0) sb.append('&');
            sb.append(parts.get(i));
        }
        return sb.toString();
    }
}
