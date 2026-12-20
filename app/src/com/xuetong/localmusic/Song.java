package com.xuetong.localmusic;

import android.net.Uri;

/** One local audio file. No online sources exist in this app. */
public class Song {
    public long id;            // MediaStore id, or negative hash for imported files
    public String uri;         // content:// uri string
    public String title;
    public String artist;
    public String album;
    public long albumId;
    public long durationMs;
    public String mime;
    public String folder;      // relative path / folder hint
    public long dateAdded;     // seconds
    public long sizeBytes;

    public Song() {}

    public Uri uri() { return Uri.parse(uri); }

    public String key() { return uri; }

    public String displayTitle() {
        return (title == null || title.trim().isEmpty()) ? "未知歌曲" : title;
    }

    public String displayArtist() {
        if (artist == null || artist.trim().isEmpty() || "<unknown>".equals(artist)) return "未知艺人";
        return artist;
    }

    public String displayAlbum() {
        if (album == null || album.trim().isEmpty() || "<unknown>".equals(album)) return "未知专辑";
        return album;
    }

    public String formatTag() {
        if (mime == null) return "本地";
        String m = mime.toLowerCase();
        if (m.contains("flac")) return "FLAC";
        if (m.contains("mpeg") || m.contains("mp3")) return "MP3";
        if (m.contains("mp4") || m.contains("m4a") || m.contains("aac")) return "AAC";
        if (m.contains("ogg") || m.contains("opus")) return "OGG";
        if (m.contains("wav")) return "WAV";
        if (m.contains("amr")) return "AMR";
        return "本地";
    }

    public static String fmtTime(long ms) {
        if (ms < 0) ms = 0;
        long s = ms / 1000;
        long m = s / 60;
        s = s % 60;
        if (m >= 60) {
            return (m / 60) + ":" + pad(m % 60) + ":" + pad(s);
        }
        return m + ":" + pad(s);
    }

    private static String pad(long v) { return v < 10 ? "0" + v : "" + v; }
}
