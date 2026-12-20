package com.xuetong.localmusic;

import android.content.Context;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.PushbackInputStream;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Embedded lyrics extraction, no third-party libraries:
 * FLAC Vorbis comments (LYRICS), MP3 ID3v2 USLT, M4A ©lyr atom.
 * Timed LRC text is parsed into lines; plain text shows untimed.
 */
public class Lyrics {
    public static class Line {
        public final long timeMs; // -1 = untimed
        public final String text;
        public Line(long timeMs, String text) { this.timeMs = timeMs; this.text = text; }
    }

    public static List<Line> load(Context ctx, Song song) {
        if (song == null) return Collections.emptyList();
        try (InputStream in = ctx.getContentResolver().openInputStream(song.uri())) {
            if (in == null) return Collections.emptyList();
            return parse(in);
        } catch (Exception e) {
            return Collections.emptyList();
        }
    }

    /** Sniff the container from the first bytes and extract lyrics. */
    public static List<Line> parse(InputStream rawIn) {
        try {
            PushbackInputStream in = new PushbackInputStream(rawIn, 12);
            byte[] head = readN(in, 12);
            if (head.length < 4) return Collections.emptyList();
            in.unread(head);
            String magic = new String(head, 0, 4, StandardCharsets.US_ASCII);
            String raw = null;
            if ("fLaC".equals(magic)) {
                raw = parseFlac(in);
            } else if (magic.startsWith("ID3")) {
                raw = parseId3(in);
            } else if (head.length >= 8
                    && "ftyp".equals(new String(head, 4, 4, StandardCharsets.US_ASCII))) {
                raw = parseMp4(in);
            }
            if (raw == null || raw.trim().isEmpty()) return Collections.emptyList();
            return parseLrc(raw);
        } catch (Exception e) {
            return Collections.emptyList();
        }
    }

    // ---------- FLAC ----------
    private static String parseFlac(InputStream in) throws Exception {
        readN(in, 4); // "fLaC"
        while (true) {
            byte[] header = readN(in, 4);
            if (header.length < 4) return null;
            boolean last = (header[0] & 0x80) != 0;
            int type = header[0] & 0x7F;
            int len = ((header[1] & 0xFF) << 16) | ((header[2] & 0xFF) << 8) | (header[3] & 0xFF);
            if (type == 4) { // Vorbis comment
                byte[] block = readN(in, len);
                return vorbisLyrics(block);
            }
            skipN(in, len);
            if (last) return null;
        }
    }

    private static String vorbisLyrics(byte[] b) {
        try {
            int[] pos = {0};
            int vendorLen = le32(b, pos);
            pos[0] += vendorLen;
            int count = le32(b, pos);
            for (int i = 0; i < count; i++) {
                int len = le32(b, pos);
                if (len < 0 || pos[0] + len > b.length) break;
                String entry = new String(b, pos[0], len, StandardCharsets.UTF_8);
                pos[0] += len;
                int eq = entry.indexOf('=');
                if (eq > 0) {
                    String key = entry.substring(0, eq).trim().toUpperCase();
                    if (key.equals("LYRICS") || key.equals("UNSYNCEDLYRICS")
                            || key.equals("SYNCEDLYRICS")) {
                        return entry.substring(eq + 1);
                    }
                }
            }
        } catch (Exception ignored) {}
        return null;
    }

    private static int le32(byte[] b, int[] pos) {
        int v = (b[pos[0]] & 0xFF) | ((b[pos[0] + 1] & 0xFF) << 8)
            | ((b[pos[0] + 2] & 0xFF) << 16) | ((b[pos[0] + 3] & 0xFF) << 24);
        pos[0] += 4;
        return v;
    }

    // ---------- MP3 ID3v2 ----------
    private static String parseId3(InputStream in) throws Exception {
        byte[] head = readN(in, 10);
        if (head.length < 10) return null;
        int major = head[3] & 0xFF;
        int tagSize = ((head[6] & 0x7F) << 21) | ((head[7] & 0x7F) << 14)
            | ((head[8] & 0x7F) << 7) | (head[9] & 0x7F);
        byte[] tag = readN(in, Math.min(tagSize, 4 * 1024 * 1024));

        int pos = 0;
        while (pos + 10 <= tag.length) {
            String id = new String(tag, pos, 4, StandardCharsets.US_ASCII);
            if (id.charAt(0) == 0) break;
            int size;
            if (major >= 4) {
                size = ((tag[pos + 4] & 0x7F) << 21) | ((tag[pos + 5] & 0x7F) << 14)
                    | ((tag[pos + 6] & 0x7F) << 7) | (tag[pos + 7] & 0x7F);
            } else {
                size = ((tag[pos + 4] & 0xFF) << 24) | ((tag[pos + 5] & 0xFF) << 16)
                    | ((tag[pos + 6] & 0xFF) << 8) | (tag[pos + 7] & 0xFF);
            }
            if (size < 0 || pos + 10 + size > tag.length) break;
            if (id.equals("USLT")) {
                return decodeId3Text(tag, pos + 10, size, true);
            }
            pos += 10 + size;
        }
        return null;
    }

    private static String decodeId3Text(byte[] b, int off, int len, boolean uslt) {
        if (len < 1) return null;
        int encoding = b[off] & 0xFF;
        int start = off + 1;
        int end = off + len;
        if (uslt) {
            start += 3; // language
            // skip descriptor, null-terminated in the frame encoding
            if (encoding == 1 || encoding == 2) {
                while (start + 1 < end && !(b[start] == 0 && b[start + 1] == 0)) start += 2;
                start += 2;
            } else {
                while (start < end && b[start] != 0) start++;
                start += 1;
            }
        }
        if (start >= end) return null;
        Charset cs;
        switch (encoding) {
            case 1: cs = StandardCharsets.UTF_16; break;
            case 2: cs = StandardCharsets.UTF_16BE; break;
            case 3: cs = StandardCharsets.UTF_8; break;
            default: cs = Charset.forName("ISO-8859-1"); break;
        }
        return new String(b, start, end - start, cs).replace("\0", "");
    }

    // ---------- M4A / MP4 ----------
    private static String parseMp4(InputStream in) throws Exception {
        // Walk top-level atoms looking for moov, then search its bytes
        // for the ©lyr atom.
        for (int i = 0; i < 64; i++) {
            byte[] header = readN(in, 8);
            if (header.length < 8) return null;
            long size = u32(header, 0);
            String type = new String(header, 4, 4, StandardCharsets.ISO_8859_1);
            long body = size - 8;
            if (size == 1) { // 64-bit size
                byte[] ext = readN(in, 8);
                body = u64(ext, 0) - 16;
            } else if (size == 0) {
                body = Long.MAX_VALUE;
            }
            if ("moov".equals(type)) {
                byte[] moov = readN(in, (int) Math.min(body, 8 * 1024 * 1024));
                return mp4Lyrics(moov);
            }
            if (body <= 0) return null;
            skipN(in, body);
        }
        return null;
    }

    private static String mp4Lyrics(byte[] moov) {
        // ©lyr in ISO-8859-1 bytes: 0xA9 'l' 'y' 'r', followed by a data atom
        for (int i = 0; i + 8 < moov.length; i++) {
            if ((moov[i] & 0xFF) == 0xA9 && moov[i + 1] == 'l'
                    && moov[i + 2] == 'y' && moov[i + 3] == 'r') {
                int pos = i + 4;
                // next atom should be "data": size(4) "data" type(4) locale(4) text
                if (pos + 16 <= moov.length
                        && "data".equals(new String(moov, pos + 4, 4, StandardCharsets.US_ASCII))) {
                    long dataSize = u32(moov, pos);
                    int textStart = pos + 16;
                    int textLen = (int) Math.min(dataSize - 16, moov.length - textStart);
                    if (textLen > 0) {
                        return new String(moov, textStart, textLen, StandardCharsets.UTF_8);
                    }
                }
            }
        }
        return null;
    }

    private static long u32(byte[] b, int off) {
        return ((long) (b[off] & 0xFF) << 24) | ((b[off + 1] & 0xFF) << 16)
            | ((b[off + 2] & 0xFF) << 8) | (b[off + 3] & 0xFF);
    }
    private static long u64(byte[] b, int off) {
        return (u32(b, off) << 32) | u32(b, off + 4);
    }

    // ---------- LRC ----------
    private static final Pattern TIME_TAG =
        Pattern.compile("\\[(\\d{1,3}):(\\d{1,2})(?:[.:](\\d{1,3}))?]");
    private static final Pattern OFFSET_TAG =
        Pattern.compile("\\[offset:\\s*([+-]?\\d+)]", Pattern.CASE_INSENSITIVE);

    public static List<Line> parseLrc(String raw) {
        List<Line> lines = new ArrayList<>();
        long offset = 0;
        Matcher om = OFFSET_TAG.matcher(raw);
        if (om.find()) {
            try { offset = Long.parseLong(om.group(1)); } catch (Exception ignored) {}
        }
        boolean anyTimed = false;
        for (String row : raw.split("\\r?\\n")) {
            Matcher m = TIME_TAG.matcher(row);
            List<Long> times = new ArrayList<>();
            int lastEnd = 0;
            while (m.find()) {
                long min = Long.parseLong(m.group(1));
                long sec = Long.parseLong(m.group(2));
                long frac = 0;
                if (m.group(3) != null) {
                    String f = m.group(3);
                    frac = Long.parseLong(f) * (f.length() == 1 ? 100 : f.length() == 2 ? 10 : 1);
                }
                times.add(min * 60000 + sec * 1000 + frac);
                lastEnd = m.end();
            }
            String text = row.substring(lastEnd).trim();
            if (times.isEmpty()) {
                // metadata tags like [ti:...] are not lyrics
                if (!text.isEmpty() && !row.trim().startsWith("[")) {
                    lines.add(new Line(-1, text));
                }
            } else {
                anyTimed = true;
                for (long t : times) lines.add(new Line(Math.max(0, t + offset), text));
            }
        }
        if (anyTimed) {
            lines.removeIf(l -> l.timeMs < 0);
            lines.sort((a, b) -> Long.compare(a.timeMs, b.timeMs));
        }
        return lines;
    }

    /** Index of the line active at positionMs, or -1. */
    public static int currentIndex(List<Line> lines, long positionMs) {
        int idx = -1;
        for (int i = 0; i < lines.size(); i++) {
            if (lines.get(i).timeMs >= 0 && lines.get(i).timeMs <= positionMs) idx = i;
            else if (lines.get(i).timeMs > positionMs) break;
        }
        return idx;
    }

    // ---------- IO helpers ----------
    private static byte[] readN(InputStream in, int n) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[Math.min(8192, Math.max(1, n))];
        int remaining = n;
        while (remaining > 0) {
            int read = in.read(buf, 0, Math.min(buf.length, remaining));
            if (read < 0) break;
            out.write(buf, 0, read);
            remaining -= read;
        }
        return out.toByteArray();
    }

    private static void skipN(InputStream in, long n) throws Exception {
        long remaining = n;
        byte[] buf = new byte[8192];
        while (remaining > 0) {
            long skipped = in.skip(remaining);
            if (skipped <= 0) {
                int read = in.read(buf, 0, (int) Math.min(buf.length, remaining));
                if (read < 0) return;
                skipped = read;
            }
            remaining -= skipped;
        }
    }
}
