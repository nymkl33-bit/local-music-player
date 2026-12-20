package com.xuetong.localmusic;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.graphics.Bitmap;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.media.MediaMetadata;
import android.media.MediaPlayer;
import android.media.audiofx.BassBoost;
import android.media.audiofx.Equalizer;
import android.media.audiofx.LoudnessEnhancer;
import android.media.audiofx.Virtualizer;
import android.media.session.MediaSession;
import android.media.session.PlaybackState;
import android.os.Binder;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;

/**
 * Background local playback: MediaPlayer + foreground notification +
 * MediaSession (lock screen / headset). No streaming, ever.
 */
public class PlayerService extends Service {
    public static final int MODE_SEQUENCE = 0;
    public static final int MODE_SHUFFLE = 1;
    public static final int MODE_REPEAT_ONE = 2;

    public static final String ACTION_TOGGLE = "com.xuetong.localmusic.TOGGLE";
    public static final String ACTION_NEXT = "com.xuetong.localmusic.NEXT";
    public static final String ACTION_PREV = "com.xuetong.localmusic.PREV";
    public static final String ACTION_STOP = "com.xuetong.localmusic.STOP";

    private static final int NOTIF_ID = 1001;
    private static final String CHANNEL = "playback";

    public interface Listener {
        void onStateChanged();
        void onSongChanged(Song song);
        void onError(String message);
    }

    public class LocalBinder extends Binder {
        public PlayerService service() { return PlayerService.this; }
    }

    private final IBinder binder = new LocalBinder();
    private MediaPlayer player;
    private Virtualizer virtualizer;
    private Equalizer equalizer;
    private BassBoost bassBoost;
    private LoudnessEnhancer loudness;
    private MediaSession session;
    private AudioManager audioManager;
    private AudioFocusRequest focusRequest;
    private Prefs prefs;
    private Listener listener;

    private final List<Song> queue = new ArrayList<>();
    private int index = -1;
    private int mode = MODE_SEQUENCE;
    private boolean prepared = false;
    private boolean playing = false;
    private boolean resumeOnFocusGain = false;
    private boolean hasFocus = false;
    private Bitmap currentArt;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private Runnable sleepRunnable;
    private long sleepAtMs = 0;

    private final BroadcastReceiver noisyReceiver = new BroadcastReceiver() {
        @Override public void onReceive(Context c, Intent i) {
            if (AudioManager.ACTION_AUDIO_BECOMING_NOISY.equals(i.getAction()) && playing) pause();
        }
    };

    @Override public void onCreate() {
        super.onCreate();
        prefs = new Prefs(this);
        mode = prefs.playMode();
        audioManager = (AudioManager) getSystemService(AUDIO_SERVICE);
        player = new MediaPlayer();
        player.setWakeMode(getApplicationContext(), PowerManager.PARTIAL_WAKE_LOCK);
        player.setAudioAttributes(new AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
            .build());
        player.setOnCompletionListener(mp -> onCompletion());
        player.setOnErrorListener((mp, what, extra) -> {
            playing = false; prepared = false;
            Song s = current();
            if (listener != null) {
                listener.onError("播放失败：" + (s == null ? "" : s.displayTitle()));
            }
            notifyState();
            return true;
        });

        // One focus request for the life of the service. Creating a new
        // request on every play makes Android send AUDIOFOCUS_LOSS to the
        // previous listener, which paused the song we just switched to.
        AudioManager.OnAudioFocusChangeListener focusListener = change -> {
            if (change == AudioManager.AUDIOFOCUS_LOSS) {
                hasFocus = false;
                resumeOnFocusGain = false;
                if (playing) pause();
            } else if (change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT) {
                hasFocus = false;
                resumeOnFocusGain = playing;
                if (playing) pause();
            } else if (change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK) {
                try { player.setVolume(0.3f, 0.3f); } catch (Exception ignored) {}
            } else if (change == AudioManager.AUDIOFOCUS_GAIN) {
                hasFocus = true;
                try { player.setVolume(1f, 1f); } catch (Exception ignored) {}
                if (resumeOnFocusGain) { resumeOnFocusGain = false; resume(); }
            }
        };
        focusRequest = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(new AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
            .setOnAudioFocusChangeListener(focusListener)
            .build();

        initEffects();

        session = new MediaSession(this, "LocalMusic");
        session.setCallback(new MediaSession.Callback() {
            @Override public void onPlay() { resume(); }
            @Override public void onPause() { pause(); }
            @Override public void onSkipToNext() { next(true); }
            @Override public void onSkipToPrevious() { previous(); }
            @Override public void onSeekTo(long pos) { seekTo((int) pos); }
            @Override public void onStop() { pause(); }
        });
        session.setActive(true);

        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (nm != null && nm.getNotificationChannel(CHANNEL) == null) {
            NotificationChannel ch = new NotificationChannel(
                CHANNEL, "播放控制", NotificationManager.IMPORTANCE_LOW);
            ch.setShowBadge(false);
            nm.createNotificationChannel(ch);
        }
        registerReceiver(noisyReceiver, new IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY));
    }

    @Override public IBinder onBind(Intent intent) { return binder; }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && intent.getAction() != null) {
            switch (intent.getAction()) {
                case ACTION_TOGGLE: toggle(); break;
                case ACTION_NEXT: next(true); break;
                case ACTION_PREV: previous(); break;
                case ACTION_STOP:
                    pause();
                    stopForeground(true);
                    break;
            }
        }
        return START_STICKY;
    }

    @Override public void onDestroy() {
        saveState();
        try { unregisterReceiver(noisyReceiver); } catch (Exception ignored) {}
        if (session != null) { session.setActive(false); session.release(); }
        releaseEffects();
        if (player != null) { player.release(); player = null; }
        super.onDestroy();
    }

    public void setListener(Listener l) { listener = l; }

    // ---------- queue ----------
    public List<Song> queue() { return queue; }
    public int index() { return index; }
    public int mode() { return mode; }
    public boolean isPlaying() { return playing; }
    public Song current() {
        return (index >= 0 && index < queue.size()) ? queue.get(index) : null;
    }
    public int positionMs() {
        try { return prepared && player != null ? player.getCurrentPosition() : 0; }
        catch (Exception e) { return 0; }
    }
    public int durationMs() {
        Song s = current();
        try {
            if (prepared && player != null && player.getDuration() > 0) return player.getDuration();
        } catch (Exception ignored) {}
        return s != null ? (int) s.durationMs : 0;
    }

    /** Replace the queue and start at startIndex (paused if autoplay=false). */
    public void setQueue(List<Song> songs, int startIndex, boolean autoplay, int seekMs) {
        queue.clear();
        if (songs != null) queue.addAll(songs);
        index = queue.isEmpty() ? -1 : Math.max(0, Math.min(startIndex, queue.size() - 1));
        if (index >= 0) load(index, autoplay, seekMs);
        else { playing = false; prepared = false; notifyState(); }
        saveState();
    }

    public void playAt(int i) {
        if (i < 0 || i >= queue.size()) return;
        index = i;
        load(index, true, 0);
        saveState();
    }

    public void playNext(Song song) {
        if (song == null) return;
        int at = Math.min(index + 1, queue.size());
        queue.add(at, song);
        saveState();
        notifyState();
    }

    public void removeAt(int i) {
        if (i < 0 || i >= queue.size() || i == index) return;
        queue.remove(i);
        if (i < index) index--;
        saveState();
        notifyState();
    }

    private void load(int i, boolean autoplay, int seekMs) {
        Song song = queue.get(i);
        prepared = false;
        currentArt = null;
        try {
            player.reset();
            player.setDataSource(this, song.uri());
            player.prepare();
            prepared = true;
            if (seekMs > 0) player.seekTo(seekMs);
        } catch (Exception e) {
            playing = false;
            if (listener != null) {
                listener.onError("这首歌打不开：" + song.displayTitle());
                listener.onSongChanged(song);
            }
            notifyState();
            return;
        }
        prefs.addRecent(song.key());
        updateSessionMetadata(song);
        loadArtAsync(song);
        if (autoplay) startPlayback();
        else { playing = false; updateNotification(); }
        if (listener != null) listener.onSongChanged(song);
        notifyState();
    }

    private void loadArtAsync(Song song) {
        new Thread(() -> {
            Bitmap art = Library.loadArt(getApplicationContext(), song, 512);
            handler.post(() -> {
                if (current() == song) {
                    currentArt = art;
                    updateSessionMetadata(song);
                    updateNotification();
                    notifyState();
                }
            });
        }).start();
    }

    // ---------- transport ----------
    public void toggle() { if (playing) pause(); else resume(); }

    public void resume() {
        if (current() == null) return;
        if (!prepared) { load(index, true, 0); return; }
        startPlayback();
        notifyState();
    }

    private void startPlayback() {
        requestFocus(); // best effort; the user asked to play, so play anyway
        try { player.start(); playing = true; } catch (Exception e) {
            playing = false;
            Song s = current();
            if (listener != null) {
                listener.onError("播放失败：" + (s == null ? "" : s.displayTitle()));
            }
        }
        updateNotification();
        updateSessionState();
    }

    public void pause() {
        try { if (player != null && player.isPlaying()) player.pause(); } catch (Exception ignored) {}
        playing = false;
        saveState();
        updateNotification();
        updateSessionState();
        notifyState();
    }

    public void next(boolean manual) {
        if (queue.isEmpty()) return;
        if (mode == MODE_REPEAT_ONE && !manual) { playAt(index); return; }
        int next;
        if (mode == MODE_SHUFFLE && queue.size() > 1) {
            Random r = new Random();
            do { next = r.nextInt(queue.size()); } while (next == index);
        } else {
            next = index + 1;
            if (next >= queue.size()) {
                if (!manual && mode == MODE_SEQUENCE) {
                    // End of queue: stop on the last song.
                    pause();
                    try { player.seekTo(0); } catch (Exception ignored) {}
                    notifyState();
                    return;
                }
                next = 0;
            }
        }
        playAt(next);
    }

    public void previous() {
        if (queue.isEmpty()) return;
        if (positionMs() > 3000) { seekTo(0); return; }
        int prev = index - 1;
        if (prev < 0) prev = queue.size() - 1;
        playAt(prev);
    }

    public void seekTo(int ms) {
        if (!prepared) return;
        try { player.seekTo(Math.max(0, ms)); } catch (Exception ignored) {}
        updateSessionState();
        notifyState();
    }

    public int cycleMode() {
        mode = (mode + 1) % 3;
        saveState();
        notifyState();
        return mode;
    }
    public void setMode(int m) { mode = m; saveState(); notifyState(); }

    public void shuffleQueue() {
        if (queue.size() < 2) return;
        Song cur = current();
        Collections.shuffle(queue);
        if (cur != null) {
            queue.remove(cur);
            queue.add(0, cur);
            index = 0;
        }
        saveState();
        notifyState();
    }

    private void onCompletion() {
        playing = false;
        next(false);
    }

    // ---------- audio effects ----------
    // System DSP effects on the player's audio session. Virtualizer is
    // the 全景声 (virtual surround) effect: HRTF-style widening of plain
    // stereo, best on headphones. Everything is off by default.
    public static final String[] EQ_PRESET_NAMES =
        {"关闭", "流行", "摇滚", "人声", "低音", "古典"};
    // 5-band curves in millibels, low to high.
    private static final short[][] EQ_CURVES = {
        {0, 0, 0, 0, 0},
        {400, 200, -200, 200, 400},      // 流行
        {600, 300, -100, 300, 600},      // 摇滚
        {-300, 100, 500, 400, 0},        // 人声
        {800, 500, 0, -100, -200},       // 低音
        {400, 200, 0, 200, 400},         // 古典
    };

    private void initEffects() {
        int sessionId = player.getAudioSessionId();
        try { virtualizer = new Virtualizer(0, sessionId); } catch (Exception ignored) {}
        try { equalizer = new Equalizer(0, sessionId); } catch (Exception ignored) {}
        try { bassBoost = new BassBoost(0, sessionId); } catch (Exception ignored) {}
        try { loudness = new LoudnessEnhancer(sessionId); } catch (Exception ignored) {}
        applyEffects();
    }

    private void releaseEffects() {
        try { if (virtualizer != null) virtualizer.release(); } catch (Exception ignored) {}
        try { if (equalizer != null) equalizer.release(); } catch (Exception ignored) {}
        try { if (bassBoost != null) bassBoost.release(); } catch (Exception ignored) {}
        try { if (loudness != null) loudness.release(); } catch (Exception ignored) {}
        virtualizer = null; equalizer = null; bassBoost = null; loudness = null;
    }

    public boolean virtualizerAvailable() { return virtualizer != null; }

    public void applyEffects() {
        try {
            if (virtualizer != null) {
                int strength = prefs.fxVirtualizer();
                if (strength > 0 && virtualizer.getStrengthSupported()) {
                    virtualizer.setStrength((short) strength);
                }
                virtualizer.setEnabled(strength > 0);
            }
        } catch (Exception ignored) {}
        try {
            if (equalizer != null) {
                int preset = prefs.fxEqPreset();
                if (preset > 0 && preset < EQ_CURVES.length) {
                    short bands = equalizer.getNumberOfBands();
                    short[] range = equalizer.getBandLevelRange();
                    for (short b = 0; b < bands; b++) {
                        int idx = bands == 1 ? 2
                            : Math.round(b * (EQ_CURVES[preset].length - 1f) / (bands - 1f));
                        short level = EQ_CURVES[preset][idx];
                        level = (short) Math.max(range[0], Math.min(range[1], level));
                        equalizer.setBandLevel(b, level);
                    }
                }
                equalizer.setEnabled(preset > 0);
            }
        } catch (Exception ignored) {}
        try {
            if (bassBoost != null) {
                int strength = prefs.fxBass();
                if (strength > 0 && bassBoost.getStrengthSupported()) {
                    bassBoost.setStrength((short) strength);
                }
                bassBoost.setEnabled(strength > 0);
            }
        } catch (Exception ignored) {}
        try {
            if (loudness != null) {
                loudness.setTargetGain(300); // +3 dB
                loudness.setEnabled(prefs.fxLoudness());
            }
        } catch (Exception ignored) {}
    }

    public void setVirtualizerStrength(int strength) {
        prefs.setFxVirtualizer(strength);
        applyEffects();
        notifyState();
    }
    public void setEqPreset(int preset) {
        prefs.setFxEqPreset(preset);
        applyEffects();
        notifyState();
    }
    public void setBassStrength(int strength) {
        prefs.setFxBass(strength);
        applyEffects();
        notifyState();
    }
    public void setLoudnessOn(boolean on) {
        prefs.setFxLoudness(on);
        applyEffects();
        notifyState();
    }

    // ---------- sleep timer ----------
    public void setSleepTimerMinutes(int minutes) {
        if (sleepRunnable != null) handler.removeCallbacks(sleepRunnable);
        sleepAtMs = 0;
        if (minutes <= 0) { notifyState(); return; }
        sleepAtMs = System.currentTimeMillis() + minutes * 60_000L;
        sleepRunnable = () -> { pause(); sleepAtMs = 0; notifyState(); };
        handler.postDelayed(sleepRunnable, minutes * 60_000L);
        notifyState();
    }
    public long sleepRemainingMs() {
        return sleepAtMs == 0 ? 0 : Math.max(0, sleepAtMs - System.currentTimeMillis());
    }

    // ---------- audio focus ----------
    private boolean requestFocus() {
        if (audioManager == null || focusRequest == null) return true;
        if (hasFocus) return true;
        int result = audioManager.requestAudioFocus(focusRequest);
        hasFocus = result == AudioManager.AUDIOFOCUS_REQUEST_GRANTED;
        return hasFocus;
    }

    // ---------- session + notification ----------
    private void updateSessionMetadata(Song song) {
        if (session == null || song == null) return;
        MediaMetadata.Builder b = new MediaMetadata.Builder()
            .putString(MediaMetadata.METADATA_KEY_TITLE, song.displayTitle())
            .putString(MediaMetadata.METADATA_KEY_ARTIST, song.displayArtist())
            .putString(MediaMetadata.METADATA_KEY_ALBUM, song.displayAlbum())
            .putLong(MediaMetadata.METADATA_KEY_DURATION, durationMs());
        if (currentArt != null) b.putBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART, currentArt);
        session.setMetadata(b.build());
        updateSessionState();
    }

    private void updateSessionState() {
        if (session == null) return;
        long actions = PlaybackState.ACTION_PLAY | PlaybackState.ACTION_PAUSE
            | PlaybackState.ACTION_PLAY_PAUSE | PlaybackState.ACTION_SKIP_TO_NEXT
            | PlaybackState.ACTION_SKIP_TO_PREVIOUS | PlaybackState.ACTION_SEEK_TO;
        session.setPlaybackState(new PlaybackState.Builder()
            .setActions(actions)
            .setState(playing ? PlaybackState.STATE_PLAYING : PlaybackState.STATE_PAUSED,
                positionMs(), playing ? 1f : 0f)
            .build());
    }

    private PendingIntent actionIntent(String action, int code) {
        Intent i = new Intent(this, PlayerService.class).setAction(action);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE;
        return PendingIntent.getService(this, code, i, flags);
    }

    private void updateNotification() {
        Song song = current();
        if (song == null) return;
        Intent open = new Intent(this, MainActivity.class)
            .setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP);
        PendingIntent content = PendingIntent.getActivity(this, 0, open,
            PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        Notification.Builder b = new Notification.Builder(this, CHANNEL)
            .setContentTitle(song.displayTitle())
            .setContentText(song.displayArtist() + " · " + song.displayAlbum())
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentIntent(content)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setOngoing(playing)
            .addAction(android.R.drawable.ic_media_previous, "上一首", actionIntent(ACTION_PREV, 1))
            .addAction(playing ? android.R.drawable.ic_media_pause : android.R.drawable.ic_media_play,
                playing ? "暂停" : "播放", actionIntent(ACTION_TOGGLE, 2))
            .addAction(android.R.drawable.ic_media_next, "下一首", actionIntent(ACTION_NEXT, 3))
            .setStyle(new Notification.MediaStyle()
                .setMediaSession(session.getSessionToken())
                .setShowActionsInCompactView(0, 1, 2));
        if (currentArt != null) b.setLargeIcon(currentArt);
        Notification n = b.build();
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(NOTIF_ID, n,
                    android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK);
            } else {
                startForeground(NOTIF_ID, n);
            }
        } catch (Exception e) {
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (nm != null) nm.notify(NOTIF_ID, n);
        }
        updateSessionState();
    }

    private void saveState() {
        StringBuilder sb = new StringBuilder();
        for (Song s : queue) {
            if (sb.length() > 0) sb.append("\n");
            sb.append(s.key());
        }
        prefs.savePlayback(sb.toString(), index, positionMs(), mode);
    }

    private void notifyState() {
        if (listener != null) listener.onStateChanged();
    }
}
