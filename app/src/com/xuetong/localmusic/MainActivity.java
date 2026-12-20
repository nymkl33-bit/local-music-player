package com.xuetong.localmusic;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Outline;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.provider.OpenableColumns;
import android.provider.Settings;
import android.text.Editable;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.VelocityTracker;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewOutlineProvider;
import android.widget.AbsListView;
import android.widget.BaseAdapter;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Local-only music player. Layout follows the reference video
 * (big cover, title/tags/artist, heart row, progress, bottom bar with a
 * round play button, mode drawer, queue drawer) with every online /
 * social element removed: no feed, no comments, no share, no VIP.
 */
public class MainActivity extends Activity implements PlayerService.Listener {
    private static final int REQ_AUDIO = 10;
    private static final int REQ_NOTIF = 11;
    private static final int REQ_IMPORT = 12;

    private Prefs prefs;
    private PlayerService service;
    private boolean bound = false;
    private List<Song> library = new ArrayList<>();
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final ExecutorService artPool = Executors.newFixedThreadPool(3);
    private final Map<String, Bitmap> artCache = Collections.synchronizedMap(new HashMap<>());

    // player views
    private FrameLayout root;
    private FrameLayout overlay;
    private LinearLayout playerPage;
    private ImageView coverView;
    private TextView coverPlaceholder;
    private TextView albumLine, formatLine, nextLyricLine, titleView, artistView;
    private TextView tagLocal, tagFormat, favButton, modeButton;
    private SeekBar seekBar;
    private TextView posLabel, durLabel, playButton, queueHint;
    private boolean seeking = false;
    private String shownSongKey = "";
    private List<Lyrics.Line> currentLyrics = new ArrayList<>();
    private String lyricsSongKey = "";
    private final Map<String, List<Lyrics.Line>> lyricsCache =
        Collections.synchronizedMap(new HashMap<>());
    private ListView lyricsListView;
    private LyricsAdapter lyricsAdapter;
    private int lastLyricIndex = -2;

    private static final int[][] PALETTES = {
        {0xFF5B6B82, 0xFF39445A}, // slate blue (video first song)
        {0xFF6B6257, 0xFF3E382F}, // warm grey-brown
        {0xFF2B2B30, 0xFF17171B}, // near black (旧账)
        {0xFF7A6A55, 0xFF4A3F30}, // tan (雪)
        {0xFF46605A, 0xFF2A3B37}, // deep teal
        {0xFF5E4A63, 0xFF382C3E}, // plum
        {0xFF63513F, 0xFF3B2F24}, // coffee
        {0xFF3F5468, 0xFF263645}, // steel
    };

    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        prefs = new Prefs(this);
        buildPlayerUi();
        setContentView(root);
        bindService(new Intent(this, PlayerService.class), connection, Context.BIND_AUTO_CREATE);
        ensurePermissionsThenScan();
        handleViewIntent(getIntent());

        // Automatic update check on launch (throttled to once an hour).
        handler.postDelayed(() -> {
            if (prefs.autoUpdate()
                    && System.currentTimeMillis() - prefs.lastUpdateCheck() > 600_000L) {
                UpdateManager.check(this, false);
            }
        }, 1500);
        handler.post(progressTick);
    }

    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleViewIntent(intent);
    }

    @Override protected void onDestroy() {
        handler.removeCallbacks(progressTick);
        if (service != null) service.setListener(null);
        if (bound) { unbindService(connection); bound = false; }
        artPool.shutdownNow();
        super.onDestroy();
    }

    @Override public void onBackPressed() {
        if (overlay.getChildCount() > 0) { closeOverlay(); return; }
        super.onBackPressed();
    }

    private final ServiceConnection connection = new ServiceConnection() {
        @Override public void onServiceConnected(ComponentName name, IBinder binder) {
            service = ((PlayerService.LocalBinder) binder).service();
            bound = true;
            service.setListener(MainActivity.this);
            restorePlaybackIfNeeded();
            refreshPlayer();
        }
        @Override public void onServiceDisconnected(ComponentName name) {
            bound = false;
            service = null;
        }
    };

    private void handleViewIntent(Intent intent) {
        if (intent == null || !Intent.ACTION_VIEW.equals(intent.getAction())) return;
        Uri uri = intent.getData();
        if (uri == null) return;
        try {
            getContentResolver().takePersistableUriPermission(uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION);
        } catch (Exception ignored) {}
        new Thread(() -> {
            Library.addImported(this, uri, displayName(uri));
            List<Song> all = Library.scan(this);
            runOnUiThread(() -> {
                library = all;
                for (Song s : all) {
                    if (s.uri.equals(uri.toString()) && service != null) {
                        service.setQueue(all, all.indexOf(s), true, 0);
                        break;
                    }
                }
                refreshPlayer();
            });
        }).start();
    }

    private String displayName(Uri uri) {
        try (Cursor c = getContentResolver().query(uri, null, null, null, null)) {
            if (c != null && c.moveToFirst()) {
                int i = c.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                if (i >= 0) return c.getString(i);
            }
        } catch (Exception ignored) {}
        String seg = uri.getLastPathSegment();
        return seg == null ? "导入歌曲" : seg;
    }

    // ---------------- permissions + scan ----------------
    private void ensurePermissionsThenScan() {
        String perm = Build.VERSION.SDK_INT >= 33
            ? Manifest.permission.READ_MEDIA_AUDIO
            : Manifest.permission.READ_EXTERNAL_STORAGE;
        if (checkSelfPermission(perm) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{perm}, REQ_AUDIO);
        } else {
            scanLibrary();
        }
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                    != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, REQ_NOTIF);
        }
    }

    @Override public void onRequestPermissionsResult(int code, String[] perms, int[] results) {
        super.onRequestPermissionsResult(code, perms, results);
        if (code == REQ_AUDIO) scanLibrary();
    }

    private void scanLibrary() {
        new Thread(() -> {
            List<Song> songs = Library.scan(this);
            sortLibrary(songs);
            runOnUiThread(() -> {
                library = songs;
                restorePlaybackIfNeeded();
                refreshPlayer();
            });
        }).start();
    }

    private void sortLibrary(List<Song> songs) {
        int sort = prefs.sortMode();
        Comparator<Song> cmp;
        switch (sort) {
            case 1: cmp = Comparator.comparing((Song s) -> s.displayArtist().toLowerCase())
                        .thenComparing(s -> s.displayTitle().toLowerCase()); break;
            case 2: cmp = Comparator.comparingLong((Song s) -> s.dateAdded).reversed(); break;
            case 3: cmp = Comparator.comparingLong((Song s) -> s.durationMs).reversed(); break;
            default: cmp = Comparator.comparing((Song s) -> s.displayTitle().toLowerCase()); break;
        }
        songs.sort(cmp);
    }

    private String[] sortNames() {
        return new String[]{"按歌名", "按艺人", "按添加时间", "按时长"};
    }

    /** After a fresh start, put the last queue back (paused, at position). */
    private boolean restored = false;
    private void restorePlaybackIfNeeded() {
        if (restored || service == null || library.isEmpty()) return;
        if (!service.queue().isEmpty()) { restored = true; return; }
        restored = true;
        Map<String, Song> byKey = new HashMap<>();
        for (Song s : library) byKey.put(s.key(), s);
        List<Song> queue = new ArrayList<>();
        String raw = prefs.queueKeys();
        if (raw != null && !raw.isEmpty()) {
            for (String k : raw.split("\n")) {
                Song s = byKey.get(k);
                if (s != null) queue.add(s);
            }
        }
        if (queue.isEmpty()) queue.addAll(library);
        int idx = Math.min(prefs.queueIndex(), queue.size() - 1);
        service.setQueue(queue, Math.max(0, idx), false, prefs.positionMs());
    }

    // ---------------- player UI ----------------
    private int dp(int v) { return Math.round(v * getResources().getDisplayMetrics().density); }

    private TextView text(String s, float sp, int color, boolean bold) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(sp);
        t.setTextColor(color);
        if (bold) t.setTypeface(Typeface.DEFAULT_BOLD);
        return t;
    }

    private GradientDrawable rounded(int color, float radiusDp) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(color);
        g.setCornerRadius(dp((int) radiusDp));
        return g;
    }

    private void buildPlayerUi() {
        root = new FrameLayout(this);
        playerPage = new LinearLayout(this);
        playerPage.setOrientation(LinearLayout.VERTICAL);
        playerPage.setPadding(dp(22), dp(14), dp(22), dp(10));
        root.addView(playerPage, new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        overlay = new FrameLayout(this);
        overlay.setVisibility(View.GONE);
        root.addView(overlay, new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // Top bar: ☰ 模式选择 ........ 🔍(search glyph)
        LinearLayout top = new LinearLayout(this);
        top.setGravity(Gravity.CENTER_VERTICAL);
        TextView modeEntry = text("☰  模式选择", 17, Color.WHITE, false);
        modeEntry.setPadding(0, dp(8), dp(16), dp(8));
        modeEntry.setOnClickListener(v -> showModeDrawer());
        top.addView(modeEntry);
        top.addView(new View(this), new LinearLayout.LayoutParams(0, 1, 1));
        TextView search = text("⌕", 26, Color.WHITE, false);
        search.setPadding(dp(14), dp(4), 0, dp(4));
        search.setOnClickListener(v -> showLibraryPage(false, true));
        top.addView(search);
        playerPage.addView(top);

        // Cover (swipe up/down = next/prev, tap = play/pause, double-tap = favorite)
        FrameLayout coverWrap = new FrameLayout(this);
        LinearLayout.LayoutParams coverLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1);
        coverLp.topMargin = dp(10);
        coverLp.bottomMargin = dp(14);
        coverView = new ImageView(this);
        coverView.setScaleType(ImageView.ScaleType.CENTER_CROP);
        coverView.setBackground(rounded(0x33FFFFFF, 18));
        coverView.setClipToOutline(true);
        coverView.setOutlineProvider(new ViewOutlineProvider() {
            @Override public void getOutline(View view, Outline outline) {
                outline.setRoundRect(0, 0, view.getWidth(), view.getHeight(), dp(18));
            }
        });
        int coverSize = (int) Math.min(
            getResources().getDisplayMetrics().widthPixels * 0.76,
            getResources().getDisplayMetrics().heightPixels * 0.42);
        FrameLayout.LayoutParams coverViewLp =
            new FrameLayout.LayoutParams(coverSize, coverSize);
        coverViewLp.gravity = Gravity.CENTER;
        coverWrap.addView(coverView, coverViewLp);
        coverPlaceholder = text("♪", 72, 0xAAFFFFFF, false);
        coverPlaceholder.setGravity(Gravity.CENTER);
        FrameLayout.LayoutParams placeholderLp =
            new FrameLayout.LayoutParams(coverSize, coverSize);
        placeholderLp.gravity = Gravity.CENTER;
        coverWrap.addView(coverPlaceholder, placeholderLp);
        coverWrap.setOnTouchListener(new SwipeListener());
        playerPage.addView(coverWrap, coverLp);

        // Meta lines where the video shows 作词/作曲
        albumLine = text("专辑：—", 14, 0xCCFFFFFF, false);
        formatLine = text("本地音乐 · 上滑下一首，下滑上一首", 14, 0x99FFFFFF, false);
        formatLine.setSingleLine(true);
        formatLine.setEllipsize(TextUtils.TruncateAt.END);
        formatLine.setPadding(0, dp(2), 0, dp(2));
        formatLine.setOnClickListener(v -> showLyricsPage());
        nextLyricLine = text("", 13, 0x77FFFFFF, false);
        nextLyricLine.setSingleLine(true);
        nextLyricLine.setEllipsize(TextUtils.TruncateAt.END);
        nextLyricLine.setMinHeight(dp(20));
        nextLyricLine.setOnClickListener(v -> showLyricsPage());
        playerPage.addView(albumLine);
        playerPage.addView(formatLine);
        playerPage.addView(nextLyricLine);

        // Title + tags
        LinearLayout titleRow = new LinearLayout(this);
        titleRow.setGravity(Gravity.CENTER_VERTICAL);
        titleRow.setPadding(0, dp(10), 0, 0);
        titleView = text("还没有歌曲", 25, Color.WHITE, true);
        titleView.setSingleLine(true);
        titleView.setEllipsize(TextUtils.TruncateAt.END);
        titleRow.addView(titleView, new LinearLayout.LayoutParams(0,
            ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        tagLocal = tag("本地");
        tagFormat = tag("—");
        titleRow.addView(tagLocal);
        titleRow.addView(tagFormat);
        playerPage.addView(titleRow);

        artistView = text("授权后自动扫描手机里的音乐，或在歌曲库导入文件", 15, 0xDDFFFFFF, false);
        artistView.setSingleLine(true);
        artistView.setEllipsize(TextUtils.TruncateAt.END);
        artistView.setPadding(0, dp(4), 0, 0);
        playerPage.addView(artistView);

        // Action row: ♥ 收藏 · 播放模式 · 定时 · ⋯
        LinearLayout actions = new LinearLayout(this);
        actions.setGravity(Gravity.CENTER_VERTICAL);
        actions.setPadding(0, dp(14), 0, dp(2));
        favButton = actionButton("♡ 收藏");
        favButton.setOnClickListener(v -> toggleFavoriteCurrent());
        actions.addView(favButton);
        modeButton = actionButton("顺序播放");
        modeButton.setOnClickListener(v -> cycleMode());
        actions.addView(modeButton);
        TextView fxBtn = actionButton("全景声");
        fxBtn.setOnClickListener(v -> showEffectsPage());
        actions.addView(fxBtn);
        TextView lyricsBtn = actionButton("歌词");
        lyricsBtn.setOnClickListener(v -> showLyricsPage());
        actions.addView(lyricsBtn);
        actions.addView(new View(this), new LinearLayout.LayoutParams(0, 1, 1));
        TextView moreBtn = actionButton("⋯");
        moreBtn.setTextSize(22);
        moreBtn.setOnClickListener(v -> showSongMenu(currentSong()));
        actions.addView(moreBtn);
        playerPage.addView(actions);

        // Progress
        LinearLayout progressRow = new LinearLayout(this);
        progressRow.setGravity(Gravity.CENTER_VERTICAL);
        posLabel = text("0:00", 12, 0xAAFFFFFF, false);
        durLabel = text("0:00", 12, 0xAAFFFFFF, false);
        seekBar = new SeekBar(this);
        seekBar.setMax(1000);
        seekBar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar sb, int p, boolean fromUser) {
                if (fromUser && service != null) {
                    posLabel.setText(Song.fmtTime((long) service.durationMs() * p / 1000));
                }
            }
            @Override public void onStartTrackingTouch(SeekBar sb) { seeking = true; }
            @Override public void onStopTrackingTouch(SeekBar sb) {
                seeking = false;
                if (service != null) {
                    service.seekTo((int) ((long) service.durationMs() * sb.getProgress() / 1000));
                }
            }
        });
        progressRow.addView(posLabel);
        progressRow.addView(seekBar, new LinearLayout.LayoutParams(0,
            ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        progressRow.addView(durLabel);
        playerPage.addView(progressRow);

        // Bottom bar: 歌曲库 | 收藏 | (▶) | 队列 | 我的
        LinearLayout bottom = new LinearLayout(this);
        bottom.setGravity(Gravity.CENTER_VERTICAL);
        bottom.setPadding(0, dp(6), 0, dp(4));
        bottom.addView(bottomTab("歌曲库", v -> showLibraryPage(false, false)),
            new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        bottom.addView(bottomTab("收藏", v -> showLibraryPage(true, false)),
            new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        playButton = text("▶", 24, Color.WHITE, false);
        playButton.setGravity(Gravity.CENTER);
        GradientDrawable circle = new GradientDrawable();
        circle.setShape(GradientDrawable.OVAL);
        circle.setStroke(dp(2), Color.WHITE);
        circle.setColor(0x22FFFFFF);
        playButton.setBackground(circle);
        playButton.setOnClickListener(v -> { if (service != null) service.toggle(); });
        bottom.addView(playButton, new LinearLayout.LayoutParams(dp(62), dp(62)));
        queueHint = bottomTab("队列", v -> showQueueDrawer());
        bottom.addView(queueHint,
            new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        bottom.addView(bottomTab("我的", v -> showSettingsPage()),
            new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        playerPage.addView(bottom);

        applyPalette(0);
    }

    private TextView circleButton(String s, float sp) {
        TextView t = text(s, sp, Color.WHITE, false);
        t.setGravity(Gravity.CENTER);
        GradientDrawable g = new GradientDrawable();
        g.setShape(GradientDrawable.OVAL);
        g.setColor(0x55000000);
        t.setBackground(g);
        return t;
    }

    private TextView tag(String s) {
        TextView t = text(s, 11, 0xDDFFFFFF, false);
        t.setPadding(dp(7), dp(2), dp(7), dp(2));
        t.setBackground(rounded(0x33FFFFFF, 6));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.leftMargin = dp(6);
        t.setLayoutParams(lp);
        return t;
    }

    private TextView actionButton(String s) {
        TextView t = text(s, 15, Color.WHITE, false);
        t.setPadding(dp(6), dp(8), dp(14), dp(8));
        return t;
    }

    private TextView bottomTab(String s, View.OnClickListener click) {
        TextView t = text(s, 15, 0xDDFFFFFF, false);
        t.setGravity(Gravity.CENTER);
        t.setPadding(0, dp(12), 0, dp(12));
        t.setOnClickListener(click);
        return t;
    }

    private void applyPalette(int seed) {
        int[] p = PALETTES[Math.abs(seed) % PALETTES.length];
        GradientDrawable g = new GradientDrawable(
            GradientDrawable.Orientation.TOP_BOTTOM, p);
        root.setBackground(g);
    }

    // ---- full-screen swipe up/down to switch songs (like the video feed) ----
    private float swipeDownX, swipeDownY;
    private boolean swipeTracking = false;
    private boolean swipeIntercepted = false;
    private VelocityTracker swipeVelocity;

    @Override public boolean dispatchTouchEvent(MotionEvent e) {
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                swipeDownX = e.getX();
                swipeDownY = e.getY();
                swipeIntercepted = false;
                // Only on the player page, and not starting on the
                // progress bar / bottom bar area.
                swipeTracking = overlay.getChildCount() == 0
                    && root.getHeight() > 0
                    && swipeDownY < root.getHeight() - dp(160);
                if (swipeVelocity != null) swipeVelocity.recycle();
                swipeVelocity = VelocityTracker.obtain();
                swipeVelocity.addMovement(e);
                break;
            case MotionEvent.ACTION_MOVE:
                if (swipeVelocity != null) swipeVelocity.addMovement(e);
                if (swipeTracking) {
                    float dx = e.getX() - swipeDownX;
                    float dy = e.getY() - swipeDownY;
                    if (!swipeIntercepted
                            && Math.abs(dy) > dp(28) && Math.abs(dy) > Math.abs(dx)) {
                        swipeIntercepted = true;
                        MotionEvent cancel = MotionEvent.obtain(e);
                        cancel.setAction(MotionEvent.ACTION_CANCEL);
                        super.dispatchTouchEvent(cancel);
                        cancel.recycle();
                    }
                    if (swipeIntercepted) {
                        playerPage.setTranslationY(dy * 0.55f);
                        return true;
                    }
                }
                break;
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
                if (swipeIntercepted) {
                    float dy = e.getY() - swipeDownY;
                    float vy = 0;
                    if (swipeVelocity != null) {
                        swipeVelocity.computeCurrentVelocity(1000);
                        vy = swipeVelocity.getYVelocity();
                    }
                    boolean toNext = dy < -dp(80) || vy < -900;
                    boolean toPrev = dy > dp(80) || vy > 900;
                    if (e.getActionMasked() == MotionEvent.ACTION_UP
                            && (toNext || toPrev)
                            && service != null && !service.queue().isEmpty()) {
                        animateSwitch(toNext);
                    } else {
                        playerPage.animate().translationY(0).alpha(1f)
                            .setDuration(180).start();
                    }
                    swipeIntercepted = false;
                    swipeTracking = false;
                    if (swipeVelocity != null) {
                        swipeVelocity.recycle();
                        swipeVelocity = null;
                    }
                    return true;
                }
                swipeTracking = false;
                if (swipeVelocity != null) {
                    swipeVelocity.recycle();
                    swipeVelocity = null;
                }
                break;
        }
        return super.dispatchTouchEvent(e);
    }

    private void animateSwitch(boolean toNext) {
        float out = (toNext ? -1 : 1) * root.getHeight() * 0.28f;
        playerPage.animate()
            .translationY(out)
            .alpha(0f)
            .setDuration(150)
            .withEndAction(() -> {
                if (service != null) {
                    if (toNext) service.next(true); else service.previous();
                }
                playerPage.setTranslationY(toNext ? dp(70) : -dp(70));
                playerPage.animate().translationY(0).alpha(1f)
                    .setDuration(220).start();
            })
            .start();
    }

    /** Tap cover = play/pause, double-tap = favorite. Swipes are handled
     *  full-screen in dispatchTouchEvent. */
    private class SwipeListener implements View.OnTouchListener {
        private float startY, startX;
        private long lastTap = 0;
        @Override public boolean onTouch(View v, MotionEvent e) {
            switch (e.getAction()) {
                case MotionEvent.ACTION_DOWN:
                    startY = e.getY(); startX = e.getX();
                    return true;
                case MotionEvent.ACTION_UP:
                    float dy = e.getY() - startY;
                    float dx = e.getX() - startX;
                    if (Math.abs(dx) < dp(24) && Math.abs(dy) < dp(24)) {
                        long now = System.currentTimeMillis();
                        if (now - lastTap < 320) {
                            toggleFavoriteCurrent();
                            lastTap = 0;
                        } else {
                            lastTap = now;
                            handler.postDelayed(() -> {
                                if (lastTap != 0 && System.currentTimeMillis() - lastTap >= 320) {
                                    if (service != null) service.toggle();
                                }
                            }, 330);
                        }
                    }
                    return true;
            }
            return false;
        }
    }

    // ---------------- player state ----------------
    private Song currentSong() { return service == null ? null : service.current(); }

    @Override public void onStateChanged() { runOnUiThread(this::refreshPlayer); }
    @Override public void onSongChanged(Song song) { runOnUiThread(this::refreshPlayer); }
    @Override public void onError(String message) {
        runOnUiThread(() -> { toast(message); refreshPlayer(); });
    }

    private final Runnable progressTick = new Runnable() {
        @Override public void run() {
            if (service != null && service.isPlaying() && !seeking) {
                int dur = service.durationMs();
                int pos = service.positionMs();
                if (dur > 0) seekBar.setProgress((int) (pos * 1000L / dur));
                posLabel.setText(Song.fmtTime(pos));
            }
            updateLyricLine();
            handler.postDelayed(this, 500);
        }
    };

    private void refreshPlayer() {
        Song song = currentSong();
        playButton.setText(service != null && service.isPlaying() ? "❚❚" : "▶");
        if (service != null) {
            modeButton.setText(modeName(service.mode()));
            int q = service.queue().size();
            queueHint.setText(q > 0 ? "队列 " + (service.index() + 1) + "/" + q : "队列");
        }
        if (song == null) {
            if (library.isEmpty()) {
                titleView.setText("还没有歌曲");
                artistView.setText("授权后自动扫描手机里的音乐，或在歌曲库导入文件");
            }
            return;
        }
        titleView.setText(song.displayTitle());
        artistView.setText(song.displayArtist());
        albumLine.setText("专辑：" + song.displayAlbum());
        tagFormat.setText(song.formatTag());
        boolean fav = prefs.isFavorite(song.key());
        favButton.setText(fav ? "♥ 已收藏" : "♡ 收藏");
        favButton.setTextColor(fav ? 0xFFFF6B81 : Color.WHITE);
        int dur = service.durationMs();
        durLabel.setText(Song.fmtTime(dur));
        if (!seeking) {
            posLabel.setText(Song.fmtTime(service.positionMs()));
            if (dur > 0) seekBar.setProgress((int) (service.positionMs() * 1000L / dur));
        }
        if (!song.key().equals(shownSongKey)) {
            shownSongKey = song.key();
            applyPalette(song.key().hashCode());
            loadCover(song);
            loadLyrics(song);
        }
        lastLyricIndex = -2;
        updateLyricLine();
    }

    // ---------- lyrics ----------
    private void loadLyrics(final Song song) {
        lyricsSongKey = song.key();
        lastLyricIndex = -2;
        List<Lyrics.Line> cached = lyricsCache.get(song.key());
        if (cached != null) {
            currentLyrics = cached;
            updateLyricLine();
            return;
        }
        currentLyrics = new ArrayList<>();
        new Thread(() -> {
            List<Lyrics.Line> lines = Lyrics.load(this, song);
            lyricsCache.put(song.key(), lines);
            runOnUiThread(() -> {
                if (song.key().equals(lyricsSongKey)) {
                    currentLyrics = lines;
                    lastLyricIndex = -2;
                    updateLyricLine();
                    if (lyricsAdapter != null) lyricsAdapter.notifyDataSetChanged();
                }
            });
        }).start();
    }

    private void updateLyricLine() {
        if (formatLine == null) return;
        int idx = currentLyrics.isEmpty() || service == null ? -1
            : Lyrics.currentIndex(currentLyrics, service.positionMs());
        if (idx == lastLyricIndex) return;
        lastLyricIndex = idx;
        String nextText = "";
        for (int i = idx + 1; i < currentLyrics.size(); i++) {
            if (!currentLyrics.get(i).text.isEmpty()) {
                nextText = currentLyrics.get(i).text;
                break;
            }
        }
        if (idx >= 0) {
            String cur = currentLyrics.get(idx).text;
            formatLine.setText(cur.isEmpty() ? "♪" : cur);
            formatLine.setTextColor(0xFF7EE787);
        } else if (service != null && service.current() != null) {
            Song song = service.current();
            String folder = song.folder == null || song.folder.isEmpty()
                ? "本地文件" : song.folder;
            formatLine.setText(folder + " · " + song.formatTag()
                + (currentLyrics.isEmpty() ? "" : " · 点这里看歌词"));
            formatLine.setTextColor(0x99FFFFFF);
        }
        if (nextLyricLine != null) nextLyricLine.setText(nextText);
        if (lyricsAdapter != null && lyricsListView != null) {
            lyricsAdapter.setCurrent(idx);
            if (idx >= 0) {
                int h = lyricsListView.getHeight();
                lyricsListView.smoothScrollToPositionFromTop(idx, h > 0 ? h / 2 - dp(30) : 0);
            }
        }
    }

    private void showLyricsPage() {
        Song song = service == null ? null : service.current();
        if (song != null && !song.key().equals(lyricsSongKey)) loadLyrics(song);
        LinearLayout page = new LinearLayout(this);
        page.setOrientation(LinearLayout.VERTICAL);
        page.setBackgroundColor(0xF71E2129);
        page.setPadding(dp(18), dp(16), dp(18), dp(10));

        LinearLayout head = new LinearLayout(this);
        head.setGravity(Gravity.CENTER_VERTICAL);
        TextView back = text("‹ 返回", 16, Color.WHITE, false);
        back.setPadding(0, dp(8), dp(16), dp(8));
        back.setOnClickListener(v -> closeOverlay());
        head.addView(back);
        head.addView(text("歌词", 20, Color.WHITE, true),
            new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        page.addView(head);

        TextView title = text(song == null ? "还没有在播的歌" : song.title, 20, Color.WHITE, true);
        title.setGravity(Gravity.CENTER);
        title.setPadding(0, dp(8), 0, 0);
        page.addView(title);
        TextView artist = text(song == null ? "" : song.artist, 14, 0xAAFFFFFF, false);
        artist.setGravity(Gravity.CENTER);
        artist.setPadding(0, dp(2), 0, dp(10));
        page.addView(artist);

        if (currentLyrics.isEmpty()) {
            TextView empty = text("这首歌没有内嵌歌词。\n\nFLAC、MP3、M4A 文件里如果嵌了歌词"
                + "（带时间轴的 LRC 格式最好），这里会自动显示并跟着唱滚动。",
                15, 0xAAFFFFFF, false);
            empty.setGravity(Gravity.CENTER);
            empty.setPadding(dp(24), dp(60), dp(24), 0);
            empty.setLineSpacing(dp(4), 1f);
            page.addView(empty);
        } else {
            lyricsAdapter = new LyricsAdapter(currentLyrics);
            lyricsListView = new ListView(this);
            lyricsListView.setDivider(null);
            lyricsListView.setVerticalScrollBarEnabled(false);
            lyricsListView.setAdapter(lyricsAdapter);
            lyricsListView.setOnItemClickListener((parent, view, pos, id) -> {
                Lyrics.Line line = currentLyrics.get(pos);
                if (line.timeMs >= 0 && service != null) service.seekTo((int) line.timeMs);
            });
            page.addView(lyricsListView, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
            lastLyricIndex = -2;
            lyricsListView.post(this::updateLyricLine);
        }
        showOverlay(page);
    }

    private class LyricsAdapter extends BaseAdapter {
        private final List<Lyrics.Line> lines;
        private int current = -1;
        LyricsAdapter(List<Lyrics.Line> lines) { this.lines = lines; }
        void setCurrent(int idx) {
            if (idx != current) { current = idx; notifyDataSetChanged(); }
        }
        @Override public int getCount() { return lines.size(); }
        @Override public Object getItem(int pos) { return lines.get(pos); }
        @Override public long getItemId(int pos) { return pos; }
        @Override public View getView(int pos, View convertView, ViewGroup parent) {
            TextView tv;
            if (convertView instanceof TextView) {
                tv = (TextView) convertView;
            } else {
                tv = new TextView(MainActivity.this);
                tv.setGravity(Gravity.CENTER);
                tv.setPadding(dp(28), dp(9), dp(28), dp(9));
                tv.setLineSpacing(dp(2), 1f);
            }
            String text = lines.get(pos).text;
            tv.setText(text.isEmpty() ? "♪" : text);
            if (pos == current) {
                tv.setTextColor(0xFF7EE787);
                tv.setTextSize(19);
                tv.setTypeface(Typeface.DEFAULT_BOLD);
            } else {
                tv.setTextColor(0x99FFFFFF);
                tv.setTextSize(16);
                tv.setTypeface(Typeface.DEFAULT);
            }
            return tv;
        }
    }

    private void loadCover(Song song) {
        Bitmap cached = artCache.get(song.key());
        if (cached != null) {
            coverView.setImageBitmap(cached);
            coverPlaceholder.setVisibility(View.GONE);
            return;
        }
        coverView.setImageBitmap(null);
        coverPlaceholder.setVisibility(View.VISIBLE);
        artPool.execute(() -> {
            Bitmap art = Library.loadArt(this, song, 900);
            if (art != null) artCache.put(song.key(), art);
            runOnUiThread(() -> {
                if (song.key().equals(shownSongKey) && art != null) {
                    coverView.setImageBitmap(art);
                    coverPlaceholder.setVisibility(View.GONE);
                }
            });
        });
    }

    private String modeName(int mode) {
        switch (mode) {
            case PlayerService.MODE_SHUFFLE: return "随机播放";
            case PlayerService.MODE_REPEAT_ONE: return "单曲循环";
            default: return "顺序播放";
        }
    }

    private void cycleMode() {
        if (service == null) return;
        int m = service.cycleMode();
        toast(modeName(m));
        refreshPlayer();
    }

    private void toggleFavoriteCurrent() {
        Song song = currentSong();
        if (song == null) { toast("先选一首歌"); return; }
        boolean now = prefs.toggleFavorite(song.key());
        toast(now ? "已收藏 ♥" : "已取消收藏");
        refreshPlayer();
    }

    private void showSleepDialog() {
        long remain = service == null ? 0 : service.sleepRemainingMs();
        String[] items = remain > 0
            ? new String[]{"关闭定时（还剩 " + (remain / 60000 + 1) + " 分钟）",
                "15 分钟后", "30 分钟后", "45 分钟后", "60 分钟后", "90 分钟后"}
            : new String[]{"15 分钟后", "30 分钟后", "45 分钟后", "60 分钟后", "90 分钟后"};
        int[] minutes = remain > 0
            ? new int[]{0, 15, 30, 45, 60, 90}
            : new int[]{15, 30, 45, 60, 90};
        new AlertDialog.Builder(this)
            .setTitle("定时关闭")
            .setItems(items, (d, which) -> {
                if (service != null) service.setSleepTimerMinutes(minutes[which]);
                toast(minutes[which] == 0 ? "定时已关闭" : minutes[which] + " 分钟后停止播放");
            })
            .show();
    }

    private void showSongMenu(Song song) {
        if (song == null) { toast("先选一首歌"); return; }
        boolean fav = prefs.isFavorite(song.key());
        String[] items = {
            fav ? "取消收藏" : "收藏",
            "下一首播放",
            "歌曲详情",
        };
        new AlertDialog.Builder(this)
            .setTitle(song.displayTitle())
            .setItems(items, (d, which) -> {
                if (which == 0) {
                    prefs.toggleFavorite(song.key());
                    refreshPlayer();
                } else if (which == 1) {
                    if (service != null) { service.playNext(song); toast("已加入队列，下一首播放"); }
                } else {
                    showSongDetail(song);
                }
            })
            .show();
    }

    private void showSongDetail(Song song) {
        String size = song.sizeBytes > 0
            ? String.format("%.1f MB", song.sizeBytes / 1024.0 / 1024.0) : "—";
        String msg = "歌名：" + song.displayTitle()
            + "\n艺人：" + song.displayArtist()
            + "\n专辑：" + song.displayAlbum()
            + "\n时长：" + Song.fmtTime(song.durationMs)
            + "\n格式：" + song.formatTag() + (song.mime == null ? "" : "（" + song.mime + "）")
            + "\n大小：" + size
            + "\n位置：" + (song.folder == null || song.folder.isEmpty() ? "本地" : song.folder);
        new AlertDialog.Builder(this)
            .setTitle("歌曲详情")
            .setMessage(msg)
            .setPositiveButton("知道了", null)
            .show();
    }

    private void toast(String s) { Toast.makeText(this, s, Toast.LENGTH_SHORT).show(); }

    // ---------------- overlays ----------------
    private void showOverlay(View view) {
        overlay.removeAllViews();
        overlay.addView(view, new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        overlay.setVisibility(View.VISIBLE);
    }

    private void closeOverlay() {
        lyricsListView = null;
        lyricsAdapter = null;
        overlay.removeAllViews();
        overlay.setVisibility(View.GONE);
        refreshPlayer();
    }

    /** Left drawer like the video's 听歌模式 panel, but all-local modes. */
    private void showModeDrawer() {
        FrameLayout dim = new FrameLayout(this);
        dim.setBackgroundColor(0x66000000);
        dim.setOnClickListener(v -> closeOverlay());

        LinearLayout panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setBackgroundColor(0xF22A2F3A);
        panel.setPadding(dp(20), dp(18), dp(20), dp(18));
        panel.setOnClickListener(v -> { /* swallow */ });
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
            (int) (getResources().getDisplayMetrics().widthPixels * 0.8),
            ViewGroup.LayoutParams.MATCH_PARENT);
        lp.gravity = Gravity.START;
        dim.addView(panel, lp);

        panel.addView(text("听歌模式", 20, Color.WHITE, true));
        TextView sub = text("全部来自你手机里的本地音乐", 13, 0xAAFFFFFF, false);
        sub.setPadding(0, dp(4), 0, dp(16));
        panel.addView(sub);

        panel.addView(modeBigButton("默认模式 · 全部歌曲", () -> {
            startQueue(library, PlayerService.MODE_SEQUENCE, "默认模式");
        }));
        panel.addView(modeBigButton("熟悉模式 · 收藏+最近", () -> {
            List<Song> songs = familiarSongs();
            if (songs.isEmpty()) { toast("还没有收藏或最近播放"); return; }
            startQueue(songs, PlayerService.MODE_SEQUENCE, "熟悉模式");
        }));
        panel.addView(modeBigButton("新鲜模式 · 很久没听的", () -> {
            List<Song> songs = freshSongs();
            if (songs.isEmpty()) { toast("歌曲库是空的"); return; }
            startQueue(songs, PlayerService.MODE_SHUFFLE, "新鲜模式");
        }));

        String[][] grid = {
            {"顺序播放", "seq"}, {"随机播放", "shuffle"}, {"单曲循环", "one"},
            {"我喜欢", "fav"}, {"最近播放", "recent"}, {"全部歌曲", "all"},
            {"助眠 · 30分钟", "sleep30"}, {"定时关闭", "sleep"}, {"歌曲库", "library"},
        };
        for (int r = 0; r < grid.length; r += 3) {
            LinearLayout row = new LinearLayout(this);
            row.setPadding(0, dp(14), 0, 0);
            for (int c = r; c < Math.min(r + 3, grid.length); c++) {
                final String action = grid[c][1];
                TextView cell = text(grid[c][0], 14, Color.WHITE, false);
                cell.setGravity(Gravity.CENTER);
                cell.setPadding(dp(4), dp(16), dp(4), dp(16));
                cell.setBackground(rounded(0x22FFFFFF, 12));
                LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(0,
                    ViewGroup.LayoutParams.WRAP_CONTENT, 1);
                clp.leftMargin = c == r ? 0 : dp(10);
                cell.setOnClickListener(v -> modeGridAction(action));
                row.addView(cell, clp);
            }
            panel.addView(row);
        }
        showOverlay(dim);
    }

    private TextView modeBigButton(String s, Runnable action) {
        TextView t = text(s, 16, Color.WHITE, false);
        t.setGravity(Gravity.CENTER);
        t.setPadding(0, dp(15), 0, dp(15));
        t.setBackground(rounded(0x33FFFFFF, 14));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = dp(10);
        t.setLayoutParams(lp);
        t.setOnClickListener(v -> action.run());
        return t;
    }

    private void modeGridAction(String action) {
        switch (action) {
            case "seq":
                if (service != null) service.setMode(PlayerService.MODE_SEQUENCE);
                toast("顺序播放"); closeOverlay(); break;
            case "shuffle":
                if (service != null) {
                    service.setMode(PlayerService.MODE_SHUFFLE);
                    service.shuffleQueue();
                }
                toast("随机播放"); closeOverlay(); break;
            case "one":
                if (service != null) service.setMode(PlayerService.MODE_REPEAT_ONE);
                toast("单曲循环"); closeOverlay(); break;
            case "fav": {
                List<Song> songs = favoriteSongs();
                if (songs.isEmpty()) { toast("还没有收藏的歌"); return; }
                startQueue(songs, PlayerService.MODE_SEQUENCE, "我喜欢");
                break;
            }
            case "recent": {
                List<Song> songs = recentSongs();
                if (songs.isEmpty()) { toast("还没有播放记录"); return; }
                startQueue(songs, PlayerService.MODE_SEQUENCE, "最近播放");
                break;
            }
            case "all":
                startQueue(library, PlayerService.MODE_SEQUENCE, "全部歌曲");
                break;
            case "sleep30":
                if (service != null) service.setSleepTimerMinutes(30);
                toast("30 分钟后停止播放"); closeOverlay(); break;
            case "sleep":
                closeOverlay(); showSleepDialog(); break;
            case "library":
                showLibraryPage(false, false); break;
        }
    }

    private void startQueue(List<Song> songs, int mode, String label) {
        if (songs == null || songs.isEmpty()) { toast("歌曲库是空的，先导入或授权扫描"); return; }
        if (service == null) { toast("播放器还没准备好"); return; }
        service.setMode(mode);
        service.setQueue(new ArrayList<>(songs), 0, true, 0);
        toast(label);
        closeOverlay();
    }

    private List<Song> favoriteSongs() {
        Set<String> favs = prefs.favorites();
        List<Song> out = new ArrayList<>();
        for (Song s : library) if (favs.contains(s.key())) out.add(s);
        return out;
    }

    private List<Song> recentSongs() {
        Map<String, Song> byKey = new HashMap<>();
        for (Song s : library) byKey.put(s.key(), s);
        List<Song> out = new ArrayList<>();
        for (String k : prefs.recent()) {
            Song s = byKey.get(k);
            if (s != null) out.add(s);
        }
        return out;
    }

    private List<Song> familiarSongs() {
        List<Song> out = favoriteSongs();
        Set<String> seen = new java.util.HashSet<>();
        for (Song s : out) seen.add(s.key());
        for (Song s : recentSongs()) if (seen.add(s.key())) out.add(s);
        return out;
    }

    private List<Song> freshSongs() {
        Set<String> recent = new java.util.HashSet<>(prefs.recent());
        List<Song> out = new ArrayList<>();
        for (Song s : library) if (!recent.contains(s.key())) out.add(s);
        if (out.isEmpty()) out.addAll(library);
        Collections.shuffle(out);
        return out;
    }

    /** Bottom queue drawer like the video's playlist sheet. */
    private void showQueueDrawer() {
        FrameLayout dim = new FrameLayout(this);
        dim.setBackgroundColor(0x66000000);
        dim.setOnClickListener(v -> closeOverlay());

        LinearLayout panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setBackgroundColor(0xF71E2129);
        panel.setPadding(dp(18), dp(14), dp(18), dp(10));
        panel.setOnClickListener(v -> { });
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            (int) (getResources().getDisplayMetrics().heightPixels * 0.72));
        lp.gravity = Gravity.BOTTOM;
        dim.addView(panel, lp);

        // Top action row (video: 加歌单/伴唱/顺序播放/定时关闭/下载 -> local actions)
        LinearLayout actions = new LinearLayout(this);
        String[][] acts = {{"收藏当前", "fav"}, {"播放模式", "mode"},
            {"定时关闭", "sleep"}, {"歌曲详情", "detail"}};
        for (String[] a : acts) {
            TextView t = text(a[0], 13, Color.WHITE, false);
            t.setGravity(Gravity.CENTER);
            t.setPadding(dp(4), dp(12), dp(4), dp(12));
            t.setBackground(rounded(0x22FFFFFF, 12));
            LinearLayout.LayoutParams alp = new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1);
            alp.leftMargin = dp(4); alp.rightMargin = dp(4);
            final String act = a[1];
            t.setOnClickListener(v -> {
                if ("fav".equals(act)) toggleFavoriteCurrent();
                else if ("mode".equals(act)) { cycleMode(); showQueueDrawer(); }
                else if ("sleep".equals(act)) { closeOverlay(); showSleepDialog(); }
                else { Song s = currentSong(); if (s != null) showSongDetail(s); }
            });
            actions.addView(t, alp);
        }
        panel.addView(actions);

        LinearLayout head = new LinearLayout(this);
        head.setGravity(Gravity.CENTER_VERTICAL);
        head.setPadding(0, dp(14), 0, dp(6));
        int count = service == null ? 0 : service.queue().size();
        head.addView(text("播放列表（" + count + "）", 17, Color.WHITE, true),
            new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        TextView modeLabel = text(service == null ? "" : modeName(service.mode()) + " ⇄",
            13, 0xAAFFFFFF, false);
        modeLabel.setPadding(dp(10), dp(6), dp(2), dp(6));
        modeLabel.setOnClickListener(v -> { cycleMode(); showQueueDrawer(); });
        head.addView(modeLabel);
        panel.addView(head);

        ListView list = new ListView(this);
        list.setDivider(null);
        List<Song> queue = service == null ? new ArrayList<>() : new ArrayList<>(service.queue());
        SongAdapter adapter = new SongAdapter(queue, true);
        list.setAdapter(adapter);
        list.setOnItemClickListener((parent, view, pos, id) -> {
            if (service != null) service.playAt(pos);
            closeOverlay();
        });
        list.setOnItemLongClickListener((parent, view, pos, id) -> {
            if (service != null && pos != service.index()) {
                new AlertDialog.Builder(this)
                    .setTitle(queue.get(pos).displayTitle())
                    .setItems(new String[]{"从队列移除"}, (d, w) -> {
                        service.removeAt(pos);
                        showQueueDrawer();
                    }).show();
            }
            return true;
        });
        panel.addView(list, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));
        if (service != null && service.index() >= 0) {
            list.setSelection(Math.max(0, service.index() - 2));
        }
        showOverlay(dim);
    }

    // ---------------- library / favorites page ----------------
    private void showLibraryPage(boolean favoritesOnly, boolean focusSearch) {
        LinearLayout page = new LinearLayout(this);
        page.setOrientation(LinearLayout.VERTICAL);
        page.setBackgroundColor(0xF71E2129);
        page.setPadding(dp(18), dp(16), dp(18), dp(10));

        LinearLayout head = new LinearLayout(this);
        head.setGravity(Gravity.CENTER_VERTICAL);
        TextView back = text("‹ 返回", 16, Color.WHITE, false);
        back.setPadding(0, dp(8), dp(16), dp(8));
        back.setOnClickListener(v -> closeOverlay());
        head.addView(back);
        head.addView(text(favoritesOnly ? "我喜欢" : "歌曲库", 20, Color.WHITE, true),
            new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        TextView importBtn = text("导入文件", 14, 0xFF7EE787, false);
        importBtn.setPadding(dp(12), dp(8), 0, dp(8));
        importBtn.setOnClickListener(v -> pickFiles());
        head.addView(importBtn);
        page.addView(head);

        EditText search = new EditText(this);
        search.setHint("搜索歌名 / 艺人 / 专辑");
        search.setHintTextColor(0x88FFFFFF);
        search.setTextColor(Color.WHITE);
        search.setTextSize(15);
        search.setSingleLine(true);
        search.setPadding(dp(14), dp(10), dp(14), dp(10));
        search.setBackground(rounded(0x22FFFFFF, 12));
        LinearLayout.LayoutParams searchLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        searchLp.topMargin = dp(10);
        search.setLayoutParams(searchLp);
        page.addView(search);

        LinearLayout tools = new LinearLayout(this);
        tools.setGravity(Gravity.CENTER_VERTICAL);
        tools.setPadding(0, dp(10), 0, dp(4));
        TextView countLabel = text("", 13, 0xAAFFFFFF, false);
        tools.addView(countLabel,
            new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        TextView playAll = text("▶ 播放全部", 14, Color.WHITE, false);
        playAll.setPadding(dp(12), dp(6), dp(12), dp(6));
        tools.addView(playAll);
        TextView sortBtn = text(sortNames()[prefs.sortMode()] + " ⇄", 14, 0xAAFFFFFF, false);
        sortBtn.setPadding(dp(12), dp(6), 0, dp(6));
        tools.addView(sortBtn);
        page.addView(tools);

        List<Song> base = favoritesOnly ? favoriteSongs() : new ArrayList<>(library);
        List<Song> shown = new ArrayList<>(base);
        ListView list = new ListView(this);
        list.setDivider(null);
        SongAdapter adapter = new SongAdapter(shown, false);
        list.setAdapter(adapter);
        page.addView(list, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));

        TextView empty = text(favoritesOnly
                ? "还没有收藏的歌\n播放时点 ♡ 就会出现在这里"
                : "没有找到本地音乐\n请确认已授权读取音乐，或点右上角「导入文件」",
            15, 0xAAFFFFFF, false);
        empty.setGravity(Gravity.CENTER);
        empty.setPadding(0, dp(40), 0, 0);
        page.addView(empty);

        Runnable refresh = () -> {
            String q = search.getText().toString().trim().toLowerCase();
            shown.clear();
            for (Song s : base) {
                if (q.isEmpty()
                        || s.displayTitle().toLowerCase().contains(q)
                        || s.displayArtist().toLowerCase().contains(q)
                        || s.displayAlbum().toLowerCase().contains(q)) {
                    shown.add(s);
                }
            }
            countLabel.setText(shown.size() + " 首");
            empty.setVisibility(shown.isEmpty() ? View.VISIBLE : View.GONE);
            list.setVisibility(shown.isEmpty() ? View.GONE : View.VISIBLE);
            adapter.notifyDataSetChanged();
        };
        search.addTextChangedListener(new TextWatcher() {
            @Override public void afterTextChanged(Editable e) { refresh.run(); }
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) {}
        });
        playAll.setOnClickListener(v -> startQueue(shown, PlayerService.MODE_SEQUENCE,
            favoritesOnly ? "我喜欢" : "全部歌曲"));
        sortBtn.setOnClickListener(v -> {
            int next = (prefs.sortMode() + 1) % sortNames().length;
            prefs.setSortMode(next);
            sortLibrary(library);
            showLibraryPage(favoritesOnly, false);
        });
        list.setOnItemClickListener((parent, view, pos, id) -> {
            if (service == null) return;
            service.setQueue(new ArrayList<>(shown), pos, true, 0);
            closeOverlay();
        });
        list.setOnItemLongClickListener((parent, view, pos, id) -> {
            showSongMenu(shown.get(pos));
            return true;
        });
        refresh.run();
        showOverlay(page);
        if (focusSearch) search.requestFocus();
    }

    private void pickFiles() {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("audio/*");
        i.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
        i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
            | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
        try {
            startActivityForResult(i, REQ_IMPORT);
        } catch (Exception e) {
            toast("无法打开文件选择器");
        }
    }

    @Override protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != REQ_IMPORT || resultCode != RESULT_OK || data == null) return;
        List<Uri> uris = new ArrayList<>();
        if (data.getClipData() != null) {
            for (int i = 0; i < data.getClipData().getItemCount(); i++) {
                uris.add(data.getClipData().getItemAt(i).getUri());
            }
        } else if (data.getData() != null) {
            uris.add(data.getData());
        }
        if (uris.isEmpty()) return;
        toast("正在导入 " + uris.size() + " 个文件…");
        new Thread(() -> {
            for (Uri uri : uris) {
                try {
                    getContentResolver().takePersistableUriPermission(uri,
                        Intent.FLAG_GRANT_READ_URI_PERMISSION);
                } catch (Exception ignored) {}
                Library.addImported(this, uri, displayName(uri));
            }
            List<Song> all = Library.scan(this);
            sortLibrary(all);
            runOnUiThread(() -> {
                library = all;
                toast("导入完成，歌曲库共 " + all.size() + " 首");
                showLibraryPage(false, false);
            });
        }).start();
    }

    // ---------------- effects page ----------------
    private void showEffectsPage() {
        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(0xF71E2129);
        LinearLayout page = new LinearLayout(this);
        page.setOrientation(LinearLayout.VERTICAL);
        page.setPadding(dp(20), dp(16), dp(20), dp(28));
        scroll.addView(page);

        LinearLayout head = new LinearLayout(this);
        head.setGravity(Gravity.CENTER_VERTICAL);
        TextView back = text("‹ 返回", 16, Color.WHITE, false);
        back.setPadding(0, dp(8), dp(16), dp(8));
        back.setOnClickListener(v -> closeOverlay());
        head.addView(back);
        head.addView(text("音效", 20, Color.WHITE, true));
        page.addView(head);

        TextView hint = text("戴耳机效果最明显。全部默认关闭，改动实时生效。",
            13, 0x99FFFFFF, false);
        hint.setPadding(0, dp(6), 0, 0);
        page.addView(hint);

        // 全景声 (virtual surround)
        page.addView(sectionTitle("全景声"));
        if (service != null && !service.virtualizerAvailable()) {
            page.addView(text("这台设备不支持系统虚拟环绕音效", 14, 0xFFFFB86B, false));
        }
        TextView virtLabel = text("", 15, Color.WHITE, false);
        page.addView(virtLabel);
        SeekBar virtBar = new SeekBar(this);
        virtBar.setMax(1000);
        virtBar.setProgress(prefs.fxVirtualizer());
        page.addView(virtBar);
        Runnable virtText = () -> {
            int v = prefs.fxVirtualizer();
            virtLabel.setText(v == 0 ? "关闭" : "强度 " + (v / 10) + "%"
                + (v <= 350 ? "（轻）" : v <= 700 ? "（中）" : "（强）"));
        };
        virtText.run();
        virtBar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar sb, int p, boolean fromUser) {
                if (fromUser && service != null) {
                    service.setVirtualizerStrength(p);
                    virtText.run();
                }
            }
            @Override public void onStartTrackingTouch(SeekBar sb) {}
            @Override public void onStopTrackingTouch(SeekBar sb) {}
        });
        LinearLayout virtPresets = new LinearLayout(this);
        String[][] vp = {{"关闭", "0"}, {"轻", "300"}, {"中", "600"}, {"强", "1000"}};
        for (String[] item : vp) {
            TextView chip = text(item[0], 14, Color.WHITE, false);
            chip.setGravity(Gravity.CENTER);
            chip.setPadding(dp(4), dp(10), dp(4), dp(10));
            chip.setBackground(rounded(0x22FFFFFF, 12));
            LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1);
            clp.leftMargin = dp(4); clp.rightMargin = dp(4);
            final int value = Integer.parseInt(item[1]);
            chip.setOnClickListener(v -> {
                if (service != null) service.setVirtualizerStrength(value);
                virtBar.setProgress(value);
                virtText.run();
            });
            virtPresets.addView(chip, clp);
        }
        page.addView(virtPresets);

        // Equalizer presets
        page.addView(sectionTitle("均衡器"));
        LinearLayout eqRow1 = new LinearLayout(this);
        LinearLayout eqRow2 = new LinearLayout(this);
        for (int i = 0; i < PlayerService.EQ_PRESET_NAMES.length; i++) {
            final int preset = i;
            TextView chip = text(PlayerService.EQ_PRESET_NAMES[i], 14,
                prefs.fxEqPreset() == i ? 0xFF7EE787 : Color.WHITE,
                prefs.fxEqPreset() == i);
            chip.setGravity(Gravity.CENTER);
            chip.setPadding(dp(4), dp(12), dp(4), dp(12));
            chip.setBackground(rounded(
                prefs.fxEqPreset() == i ? 0xFF2E7D5B : 0x22FFFFFF, 12));
            LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1);
            clp.leftMargin = dp(4); clp.rightMargin = dp(4);
            clp.bottomMargin = dp(8);
            chip.setOnClickListener(v -> {
                if (service != null) service.setEqPreset(preset);
                showEffectsPage();
            });
            (i < 3 ? eqRow1 : eqRow2).addView(chip, clp);
        }
        page.addView(eqRow1);
        page.addView(eqRow2);

        // Bass boost
        page.addView(sectionTitle("低音增强"));
        TextView bassLabel = text("", 15, Color.WHITE, false);
        page.addView(bassLabel);
        SeekBar bassBar = new SeekBar(this);
        bassBar.setMax(1000);
        bassBar.setProgress(prefs.fxBass());
        page.addView(bassBar);
        Runnable bassText = () -> {
            int v = prefs.fxBass();
            bassLabel.setText(v == 0 ? "关闭" : "强度 " + (v / 10) + "%");
        };
        bassText.run();
        bassBar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar sb, int p, boolean fromUser) {
                if (fromUser && service != null) {
                    service.setBassStrength(p);
                    bassText.run();
                }
            }
            @Override public void onStartTrackingTouch(SeekBar sb) {}
            @Override public void onStopTrackingTouch(SeekBar sb) {}
        });

        // Loudness
        page.addView(sectionTitle("响度"));
        LinearLayout loudRow = new LinearLayout(this);
        loudRow.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout loudTexts = new LinearLayout(this);
        loudTexts.setOrientation(LinearLayout.VERTICAL);
        loudTexts.addView(text("响度增强", 16, Color.WHITE, false));
        loudTexts.addView(text("整体 +3dB，小声录制的歌更清楚", 13, 0x99FFFFFF, false));
        loudRow.addView(loudTexts, new LinearLayout.LayoutParams(0,
            ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        Switch loudSwitch = new Switch(this);
        loudSwitch.setChecked(prefs.fxLoudness());
        loudSwitch.setOnCheckedChangeListener((b, checked) -> {
            if (service != null) service.setLoudnessOn(checked);
        });
        loudRow.addView(loudSwitch);
        page.addView(loudRow);

        showOverlay(scroll);
    }

    // ---------------- settings / 我的 ----------------
    private void showSettingsPage() {
        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(0xF71E2129);
        LinearLayout page = new LinearLayout(this);
        page.setOrientation(LinearLayout.VERTICAL);
        page.setPadding(dp(20), dp(16), dp(20), dp(28));
        scroll.addView(page);

        LinearLayout head = new LinearLayout(this);
        head.setGravity(Gravity.CENTER_VERTICAL);
        TextView back = text("‹ 返回", 16, Color.WHITE, false);
        back.setPadding(0, dp(8), dp(16), dp(8));
        back.setOnClickListener(v -> closeOverlay());
        head.addView(back);
        head.addView(text("我的", 20, Color.WHITE, true));
        page.addView(head);

        page.addView(sectionTitle("本地音乐"));
        page.addView(settingRow("歌曲库", library.size() + " 首本地歌曲", () -> showLibraryPage(false, false)));
        page.addView(settingRow("我喜欢", favoriteSongs().size() + " 首", () -> showLibraryPage(true, false)));
        page.addView(settingRow("最近播放", recentSongs().size() + " 首", () -> {
            List<Song> r = recentSongs();
            if (r.isEmpty()) toast("还没有播放记录");
            else startQueue(r, PlayerService.MODE_SEQUENCE, "最近播放");
        }));
        page.addView(settingRow("导入音频文件", "从文件管理器添加", this::pickFiles));
        page.addView(settingRow("重新扫描", "刷新手机里的音乐", () -> { scanLibrary(); toast("正在扫描…"); }));
        page.addView(settingRow("读取音乐权限", "去系统设置", () -> {
            Intent i = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.parse("package:" + getPackageName()));
            startActivity(i);
        }));

        page.addView(sectionTitle("在线更新（GitHub）"));
        TextView repoLabel = text("GitHub 仓库（用户名/仓库名）", 14, 0xCCFFFFFF, false);
        repoLabel.setPadding(0, dp(6), 0, dp(6));
        page.addView(repoLabel);
        EditText repoInput = new EditText(this);
        repoInput.setHint("例如 xuetong/local-music-player");
        repoInput.setHintTextColor(0x88FFFFFF);
        repoInput.setTextColor(Color.WHITE);
        repoInput.setTextSize(15);
        repoInput.setSingleLine(true);
        repoInput.setText(prefs.githubRepo());
        repoInput.setPadding(dp(14), dp(11), dp(14), dp(11));
        repoInput.setBackground(rounded(0x22FFFFFF, 12));
        page.addView(repoInput);

        LinearLayout autoRow = new LinearLayout(this);
        autoRow.setGravity(Gravity.CENTER_VERTICAL);
        autoRow.setPadding(0, dp(14), 0, dp(4));
        LinearLayout autoTexts = new LinearLayout(this);
        autoTexts.setOrientation(LinearLayout.VERTICAL);
        autoTexts.addView(text("自动检查更新", 16, Color.WHITE, false));
        autoTexts.addView(text("打开 App 时检查 GitHub Releases，有新版自动弹窗", 13, 0x99FFFFFF, false));
        autoRow.addView(autoTexts, new LinearLayout.LayoutParams(0,
            ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        Switch autoSwitch = new Switch(this);
        autoSwitch.setChecked(prefs.autoUpdate());
        autoSwitch.setOnCheckedChangeListener((b, checked) -> prefs.setAutoUpdate(checked));
        autoRow.addView(autoSwitch);
        page.addView(autoRow);

        TextView saveRepo = bigButton("保存仓库并检查更新");
        saveRepo.setOnClickListener(v -> {
            String normalized = UpdateManager.normalizeRepo(repoInput.getText().toString());
            if (normalized.isEmpty()) {
                toast("仓库格式不对，应为 用户名/仓库名");
                return;
            }
            prefs.setGithubRepo(normalized);
            repoInput.setText(normalized);
            prefs.setLastUpdateCheck(0);
            UpdateManager.check(this, true);
        });
        page.addView(saveRepo);

        TextView checkNow = bigButton("检查更新");
        checkNow.setOnClickListener(v -> UpdateManager.check(this, true));
        page.addView(checkNow);

        String last = prefs.lastUpdateCheck() == 0 ? "从未检查"
            : new java.text.SimpleDateFormat("MM-dd HH:mm", java.util.Locale.CHINA)
                .format(new java.util.Date(prefs.lastUpdateCheck()));
        TextView updateInfo = text("当前版本 v" + UpdateManager.currentVersion(this)
            + " · 上次检查：" + last
            + "\n发布新版到 GitHub Releases 后，App 会自动提示下载安装。", 13, 0x99FFFFFF, false);
        updateInfo.setPadding(0, dp(10), 0, 0);
        page.addView(updateInfo);

        page.addView(sectionTitle("其他"));
        page.addView(settingRow("音效（全景声/均衡器）",
            prefs.fxVirtualizer() > 0 ? "全景声 " + (prefs.fxVirtualizer() / 10) + "%" : "已关闭",
            this::showEffectsPage));
        page.addView(settingRow("定时关闭", service != null && service.sleepRemainingMs() > 0
            ? "还剩 " + (service.sleepRemainingMs() / 60000 + 1) + " 分钟" : "未开启",
            this::showSleepDialog));
        page.addView(settingRow("清空收藏与最近播放", "", () -> {
            new AlertDialog.Builder(this)
                .setTitle("清空？")
                .setMessage("收藏和最近播放记录会被清除，歌曲文件不受影响。")
                .setPositiveButton("清空", (d, w) -> {
                    prefs.clearFavorites();
                    prefs.clearRecent();
                    toast("已清空");
                    showSettingsPage();
                })
                .setNegativeButton("取消", null)
                .show();
        }));

        TextView about = text("本地听 v" + UpdateManager.currentVersion(this)
            + "\n只播放手机里的本地音乐：没有在线曲库、没有社交、没有广告。"
            + "\n唯一的联网用途是检查 GitHub 上的新版本。", 13, 0x88FFFFFF, false);
        about.setPadding(0, dp(26), 0, 0);
        page.addView(about);

        showOverlay(scroll);
    }

    private TextView sectionTitle(String s) {
        TextView t = text(s, 14, 0xFF7EE787, true);
        t.setPadding(0, dp(24), 0, dp(6));
        return t;
    }

    private View settingRow(String title, String subtitle, Runnable action) {
        LinearLayout row = new LinearLayout(this);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(0, dp(13), 0, dp(13));
        LinearLayout texts = new LinearLayout(this);
        texts.setOrientation(LinearLayout.VERTICAL);
        texts.addView(text(title, 16, Color.WHITE, false));
        if (subtitle != null && !subtitle.isEmpty()) {
            texts.addView(text(subtitle, 13, 0x99FFFFFF, false));
        }
        row.addView(texts, new LinearLayout.LayoutParams(0,
            ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        row.addView(text("›", 20, 0x88FFFFFF, false));
        row.setOnClickListener(v -> action.run());
        return row;
    }

    private TextView bigButton(String s) {
        TextView t = text(s, 16, Color.WHITE, true);
        t.setGravity(Gravity.CENTER);
        t.setPadding(0, dp(14), 0, dp(14));
        t.setBackground(rounded(0xFF2E7D5B, 14));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(12);
        t.setLayoutParams(lp);
        return t;
    }

    // ---------------- song list adapter ----------------
    private class SongAdapter extends BaseAdapter {
        private final List<Song> songs;
        private final boolean queueMode;

        SongAdapter(List<Song> songs, boolean queueMode) {
            this.songs = songs;
            this.queueMode = queueMode;
        }

        @Override public int getCount() { return songs.size(); }
        @Override public Object getItem(int pos) { return songs.get(pos); }
        @Override public long getItemId(int pos) { return pos; }

        @Override public View getView(int pos, View convert, ViewGroup parent) {
            LinearLayout row;
            ImageView thumb;
            TextView title, sub, right;
            if (convert instanceof LinearLayout && convert.getTag() instanceof Object[]) {
                row = (LinearLayout) convert;
                Object[] holder = (Object[]) convert.getTag();
                thumb = (ImageView) holder[0];
                title = (TextView) holder[1];
                sub = (TextView) holder[2];
                right = (TextView) holder[3];
            } else {
                row = new LinearLayout(MainActivity.this);
                row.setGravity(Gravity.CENTER_VERTICAL);
                row.setPadding(dp(4), dp(9), dp(4), dp(9));
                row.setLayoutParams(new AbsListView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
                thumb = new ImageView(MainActivity.this);
                thumb.setScaleType(ImageView.ScaleType.CENTER_CROP);
                thumb.setBackground(rounded(0x33FFFFFF, 8));
                thumb.setClipToOutline(true);
                thumb.setOutlineProvider(new ViewOutlineProvider() {
                    @Override public void getOutline(View v, Outline o) {
                        o.setRoundRect(0, 0, v.getWidth(), v.getHeight(), dp(8));
                    }
                });
                row.addView(thumb, new LinearLayout.LayoutParams(dp(48), dp(48)));
                LinearLayout texts = new LinearLayout(MainActivity.this);
                texts.setOrientation(LinearLayout.VERTICAL);
                texts.setPadding(dp(12), 0, dp(8), 0);
                title = text("", 16, Color.WHITE, false);
                title.setSingleLine(true);
                title.setEllipsize(TextUtils.TruncateAt.END);
                sub = text("", 13, 0x99FFFFFF, false);
                sub.setSingleLine(true);
                sub.setEllipsize(TextUtils.TruncateAt.END);
                texts.addView(title);
                texts.addView(sub);
                row.addView(texts, new LinearLayout.LayoutParams(0,
                    ViewGroup.LayoutParams.WRAP_CONTENT, 1));
                right = text("", 13, 0x88FFFFFF, false);
                row.addView(right);
                row.setTag(new Object[]{thumb, title, sub, right});
            }

            Song song = songs.get(pos);
            boolean isCurrent = currentSong() != null
                && song.key().equals(currentSong().key())
                && (!queueMode || (service != null && pos == service.index()));
            title.setText(song.displayTitle());
            title.setTextColor(isCurrent ? 0xFF7EE787 : Color.WHITE);
            title.setTypeface(isCurrent ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT);
            sub.setText(song.displayArtist() + " · " + song.displayAlbum());
            boolean fav = prefs.isFavorite(song.key());
            right.setText((isCurrent ? "♪ " : "") + (fav ? "♥ " : "")
                + Song.fmtTime(song.durationMs));
            right.setTextColor(fav ? 0xFFFF6B81 : 0x88FFFFFF);

            thumb.setTag(song.key());
            Bitmap cached = artCache.get(song.key());
            if (cached != null) {
                thumb.setImageBitmap(cached);
            } else {
                thumb.setImageBitmap(null);
                artPool.execute(() -> {
                    Bitmap art = Library.loadArt(MainActivity.this, song, 144);
                    if (art != null) {
                        artCache.put(song.key(), art);
                        runOnUiThread(() -> {
                            if (song.key().equals(thumb.getTag())) thumb.setImageBitmap(art);
                        });
                    }
                });
            }
            return row;
        }
    }
}
