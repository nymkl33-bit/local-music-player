package com.xuetong.localmusic;

import android.content.Context;
import android.content.SharedPreferences;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/** All local state: favorites, recent, playback, update settings. */
public class Prefs {
    private static final String NAME = "local_music";
    private final SharedPreferences sp;

    public Prefs(Context c) { sp = c.getSharedPreferences(NAME, Context.MODE_PRIVATE); }

    // ---- favorites ----
    public Set<String> favorites() {
        return new LinkedHashSet<>(sp.getStringSet("favorites", new LinkedHashSet<>()));
    }
    public boolean isFavorite(String key) { return favorites().contains(key); }
    public boolean toggleFavorite(String key) {
        Set<String> s = favorites();
        boolean now;
        if (s.contains(key)) { s.remove(key); now = false; }
        else { s.add(key); now = true; }
        sp.edit().putStringSet("favorites", s).apply();
        return now;
    }
    public void clearFavorites() { sp.edit().remove("favorites").apply(); }

    // ---- recent (most recent first, uri keys) ----
    public List<String> recent() {
        String raw = sp.getString("recent", "");
        List<String> out = new ArrayList<>();
        if (raw != null && !raw.isEmpty()) {
            for (String k : raw.split("\n")) if (!k.isEmpty()) out.add(k);
        }
        return out;
    }
    public void addRecent(String key) {
        List<String> r = recent();
        r.remove(key);
        r.add(0, key);
        while (r.size() > 200) r.remove(r.size() - 1);
        sp.edit().putString("recent", String.join("\n", r)).apply();
    }
    public void clearRecent() { sp.edit().remove("recent").apply(); }

    // ---- playback restore ----
    public void savePlayback(String queueKeysJoined, int index, int positionMs, int mode) {
        sp.edit()
            .putString("queue", queueKeysJoined)
            .putInt("queue_index", index)
            .putInt("position_ms", positionMs)
            .putInt("play_mode", mode)
            .apply();
    }
    public String queueKeys() { return sp.getString("queue", ""); }
    public int queueIndex() { return sp.getInt("queue_index", 0); }
    public int positionMs() { return sp.getInt("position_ms", 0); }
    public int playMode() { return sp.getInt("play_mode", 0); }

    // ---- imported files (SAF): lines of uri \t title \t artist \t duration ----
    public String importedRaw() { return sp.getString("imported", ""); }
    public void saveImportedRaw(String raw) { sp.edit().putString("imported", raw).apply(); }

    // ---- update settings ----
    public String githubRepo() {
        String r = sp.getString("github_repo", "");
        if (r == null || r.trim().isEmpty()) r = BuildInfo.DEFAULT_GITHUB_REPO;
        return r == null ? "" : r.trim();
    }
    public void setGithubRepo(String repo) { sp.edit().putString("github_repo", repo).apply(); }
    public boolean autoUpdate() { return sp.getBoolean("auto_update", true); }
    public void setAutoUpdate(boolean v) { sp.edit().putBoolean("auto_update", v).apply(); }
    public long lastUpdateCheck() { return sp.getLong("last_update_check", 0); }
    public void setLastUpdateCheck(long t) { sp.edit().putLong("last_update_check", t).apply(); }
    public String ignoredVersion() { return sp.getString("ignored_version", ""); }
    public void setIgnoredVersion(String v) { sp.edit().putString("ignored_version", v).apply(); }

    // ---- audio effects (all off by default) ----
    public int fxVirtualizer() { return sp.getInt("fx_virtualizer", 0); } // 0..1000
    public void setFxVirtualizer(int v) { sp.edit().putInt("fx_virtualizer", v).apply(); }
    public int fxEqPreset() { return sp.getInt("fx_eq_preset", 0); } // 0 = off
    public void setFxEqPreset(int v) { sp.edit().putInt("fx_eq_preset", v).apply(); }
    public int fxBass() { return sp.getInt("fx_bass", 0); } // 0..1000
    public void setFxBass(int v) { sp.edit().putInt("fx_bass", v).apply(); }
    public boolean fxLoudness() { return sp.getBoolean("fx_loudness", false); }
    public void setFxLoudness(boolean v) { sp.edit().putBoolean("fx_loudness", v).apply(); }

    public int sortMode() { return sp.getInt("sort_mode", 0); }
    public void setSortMode(int v) { sp.edit().putInt("sort_mode", v).apply(); }
}
