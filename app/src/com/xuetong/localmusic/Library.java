package com.xuetong.localmusic;

import android.content.ContentUris;
import android.content.Context;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.media.MediaMetadataRetriever;
import android.net.Uri;
import android.os.Build;
import android.provider.MediaStore;
import android.util.Size;

import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;

/** Scans the device media library + user-imported files. Local only. */
public class Library {

    public static List<Song> scan(Context ctx) {
        List<Song> out = new ArrayList<>();
        Uri collection = MediaStore.Audio.Media.EXTERNAL_CONTENT_URI;
        String[] proj = new String[]{
            MediaStore.Audio.Media._ID,
            MediaStore.Audio.Media.TITLE,
            MediaStore.Audio.Media.ARTIST,
            MediaStore.Audio.Media.ALBUM,
            MediaStore.Audio.Media.ALBUM_ID,
            MediaStore.Audio.Media.DURATION,
            MediaStore.Audio.Media.MIME_TYPE,
            MediaStore.Audio.Media.DATE_ADDED,
            MediaStore.Audio.Media.SIZE,
            Build.VERSION.SDK_INT >= 29
                ? MediaStore.Audio.Media.RELATIVE_PATH
                : MediaStore.Audio.Media.DATA
        };
        String selection = MediaStore.Audio.Media.IS_MUSIC + " != 0";
        String sort = MediaStore.Audio.Media.TITLE + " COLLATE NOCASE ASC";
        try (Cursor c = ctx.getContentResolver().query(collection, proj, selection, null, sort)) {
            if (c != null) {
                while (c.moveToNext()) {
                    Song s = new Song();
                    s.id = c.getLong(0);
                    s.title = c.getString(1);
                    s.artist = c.getString(2);
                    s.album = c.getString(3);
                    s.albumId = c.getLong(4);
                    s.durationMs = c.getLong(5);
                    s.mime = c.getString(6);
                    s.dateAdded = c.getLong(7);
                    s.sizeBytes = c.getLong(8);
                    s.folder = c.getString(9);
                    s.uri = ContentUris.withAppendedId(collection, s.id).toString();
                    if (s.durationMs > 0) out.add(s);
                }
            }
        } catch (Exception ignored) {
            // No permission yet, or empty library: caller shows the empty state.
        }
        out.addAll(imported(ctx));
        return out;
    }

    /** Files the user picked manually (persisted SAF grants). */
    public static List<Song> imported(Context ctx) {
        List<Song> out = new ArrayList<>();
        Prefs prefs = new Prefs(ctx);
        String raw = prefs.importedRaw();
        if (raw == null || raw.isEmpty()) return out;
        for (String line : raw.split("\n")) {
            if (line.trim().isEmpty()) continue;
            String[] p = line.split("\t", -1);
            if (p.length < 2) continue;
            Song s = new Song();
            s.uri = p[0];
            s.id = -Math.abs((long) s.uri.hashCode()) - 1;
            s.title = p[1];
            s.artist = p.length > 2 ? p[2] : "";
            s.album = p.length > 3 ? p[3] : "";
            try { s.durationMs = p.length > 4 ? Long.parseLong(p[4]) : 0; } catch (Exception e) { s.durationMs = 0; }
            s.mime = p.length > 5 ? p[5] : "";
            s.folder = "导入文件";
            out.add(s);
        }
        return out;
    }

    public static void addImported(Context ctx, Uri uri, String displayName) {
        String title = displayName, artist = "", album = "", mime = "";
        long duration = 0;
        MediaMetadataRetriever mmr = new MediaMetadataRetriever();
        try {
            mmr.setDataSource(ctx, uri);
            String t = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_TITLE);
            if (t != null && !t.trim().isEmpty()) title = t;
            artist = nullToEmpty(mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ARTIST));
            album = nullToEmpty(mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ALBUM));
            String d = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION);
            if (d != null) duration = Long.parseLong(d);
        } catch (Exception ignored) {
        } finally {
            try { mmr.release(); } catch (Exception ignored) {}
        }
        try { mime = nullToEmpty(ctx.getContentResolver().getType(uri)); } catch (Exception ignored) {}
        if (title == null || title.isEmpty()) title = "导入歌曲";
        String line = uri.toString() + "\t" + clean(title) + "\t" + clean(artist) + "\t"
            + clean(album) + "\t" + duration + "\t" + clean(mime);
        Prefs prefs = new Prefs(ctx);
        String raw = prefs.importedRaw();
        if (raw != null && raw.contains(uri.toString())) return;
        prefs.saveImportedRaw((raw == null || raw.isEmpty()) ? line : raw + "\n" + line);
    }

    private static String clean(String s) {
        return s == null ? "" : s.replace("\t", " ").replace("\n", " ");
    }
    private static String nullToEmpty(String s) { return s == null ? "" : s; }

    /** Album art bitmap, or null. Safe to call off the UI thread. */
    public static Bitmap loadArt(Context ctx, Song song, int sizePx) {
        if (song == null) return null;
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                return ctx.getContentResolver().loadThumbnail(song.uri(), new Size(sizePx, sizePx), null);
            }
        } catch (Exception ignored) {}
        // Embedded picture fallback (also covers imported files).
        MediaMetadataRetriever mmr = new MediaMetadataRetriever();
        try {
            mmr.setDataSource(ctx, song.uri());
            byte[] pic = mmr.getEmbeddedPicture();
            if (pic != null) return BitmapFactory.decodeByteArray(pic, 0, pic.length);
        } catch (Exception ignored) {
        } finally {
            try { mmr.release(); } catch (Exception ignored) {}
        }
        // Legacy album-art uri fallback.
        if (song.albumId > 0) {
            try {
                Uri artUri = ContentUris.withAppendedId(
                    Uri.parse("content://media/external/audio/albumart"), song.albumId);
                try (InputStream in = ctx.getContentResolver().openInputStream(artUri)) {
                    if (in != null) return BitmapFactory.decodeStream(in);
                }
            } catch (Exception ignored) {}
        }
        return null;
    }
}
