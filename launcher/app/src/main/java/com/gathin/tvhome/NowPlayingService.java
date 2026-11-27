package com.gathin.tvhome;

import android.content.ComponentName;
import android.content.Intent;
import android.graphics.Bitmap;
import android.media.MediaMetadata;
import android.media.session.MediaController;
import android.media.session.MediaSessionManager;
import android.media.session.PlaybackState;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.service.notification.NotificationListenerService;
import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.List;

/**
 * Now Playing for the phone remote: what YouTube (or any player) on the TV is playing, read from its media session,
 * plus pause / play for the phone.
 *
 * Media sessions of other apps are only readable by a notification listener, so this is one; it never reads
 * notifications. Access is granted once over adb:
 *   cmd notification allow_listener com.gathin.tvhome/com.gathin.tvhome.NowPlayingService
 * The system keeps it bound from then on (also after a restart), so it also hosts {@link CompanionServer}, the
 * phone's way in over Tailscale.
 *
 * Measured on this TV (2026-11-23): YouTube (com.amazon.firetv.youtube, Cobalt) has one session, "starboard",
 * with the title as METADATA_KEY_TITLE / description title and the channel as the subtitle (artist). The
 * "play" media key toggles there (it paused a playing video), so play is only sent while paused.
 */
public class NowPlayingService extends NotificationListenerService {

    private static final String TAG = "NowPlaying";
    static final String YOUTUBE = "com.amazon.firetv.youtube";
    private static final int ART_MAX_PX = 480;

    private static volatile NowPlayingService instance;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private MediaSessionManager sessions;
    private MediaController current;
    private CompanionServer server;

    // ---- what the phone sees: one snapshot, replaced as a whole -----------------------------------

    /** What is playing, as sent to the phone. Immutable; {@link #version} goes up on every change. */
    static final class Snapshot {
        final long version;
        final String app, title, channel, state, mediaId;
        final long positionMs, positionAt, durationMs, updatedAt;
        final int artVersion;
        final String keys;

        Snapshot(long version, String app, String title, String channel, String state, String mediaId,
                 long positionMs, long positionAt, long durationMs, long updatedAt, int artVersion, String keys) {
            this.version = version;
            this.app = app;
            this.title = title;
            this.channel = channel;
            this.state = state;
            this.mediaId = mediaId;
            this.positionMs = positionMs;
            this.positionAt = positionAt;
            this.durationMs = durationMs;
            this.updatedAt = updatedAt;
            this.artVersion = artVersion;
            this.keys = keys;
        }
    }

    private static final Object lock = new Object();
    private static Snapshot snapshot = new Snapshot(1, null, null, null, "none", null, 0, 0, 0,
            System.currentTimeMillis(), 0, "");
    private static byte[] art;           // JPEG of the current artwork, or null
    private static int artVersion;
    private static Bitmap artSource;     // to notice a new picture without re-encoding every update

    static Snapshot snapshot() {
        synchronized (lock) {
            return snapshot;
        }
    }

    /** Waits up to {@code maxMs} for a snapshot newer than {@code since}, then returns the latest one. */
    static Snapshot awaitChange(long since, long maxMs) throws InterruptedException {
        long until = SystemClock.uptimeMillis() + maxMs;
        synchronized (lock) {
            while (snapshot.version <= since) {
                long left = until - SystemClock.uptimeMillis();
                if (left <= 0) break;
                lock.wait(left);
            }
            return snapshot;
        }
    }

    static byte[] art() {
        synchronized (lock) {
            return art;
        }
    }

    static boolean isRunning() {
        return instance != null;
    }

    // ---- service lifecycle -----------------------------------------------------------------------

    private final MediaSessionManager.OnActiveSessionsChangedListener sessionsChanged = list -> pick(list);

    private final MediaController.Callback callback = new MediaController.Callback() {
        @Override
        public void onPlaybackStateChanged(PlaybackState state) {
            publish();
        }

        @Override
        public void onMetadataChanged(MediaMetadata metadata) {
            publish();
        }

        @Override
        public void onSessionDestroyed() {
            refresh();
        }
    };

    @Override
    public void onListenerConnected() {
        instance = this;
        sessions = getSystemService(MediaSessionManager.class);
        ComponentName me = new ComponentName(this, NowPlayingService.class);
        try {
            sessions.addOnActiveSessionsChangedListener(sessionsChanged, me, handler);
        } catch (SecurityException e) {
            Log.w(TAG, "no access to media sessions", e);
        }
        refresh();
        if (server == null) {
            server = new CompanionServer(getApplicationContext());
            server.start();
        }
        Log.i(TAG, "listener connected");
    }

    @Override
    public void onListenerDisconnected() {
        stopAll();
        // Fire OS may unbind a listener under memory pressure; ask to be bound again.
        requestRebind(new ComponentName(this, NowPlayingService.class));
    }

    @Override
    public void onDestroy() {
        stopAll();
        super.onDestroy();
    }

    private void stopAll() {
        if (sessions != null) sessions.removeOnActiveSessionsChangedListener(sessionsChanged);
        if (current != null) current.unregisterCallback(callback);
        current = null;
        if (server != null) server.stop();
        server = null;
        if (instance == this) instance = null;
    }

    private void refresh() {
        if (sessions == null) return;
        try {
            pick(sessions.getActiveSessions(new ComponentName(this, NowPlayingService.class)));
        } catch (SecurityException e) {
            Log.w(TAG, "no access to media sessions", e);
        }
    }

    /** Follows YouTube's session when there is one, else the first session that is playing, else the first one. */
    private void pick(List<MediaController> list) {
        MediaController best = null;
        if (list != null) {
            for (MediaController c : list) if (YOUTUBE.equals(c.getPackageName())) best = c;
            if (best == null) for (MediaController c : list) if (isPlaying(c.getPlaybackState())) best = c;
            if (best == null && !list.isEmpty()) best = list.get(0);
        }
        if (current != null && best != null && current.getSessionToken().equals(best.getSessionToken())) {
            publish();
            return;
        }
        if (current != null) current.unregisterCallback(callback);
        current = best;
        if (current != null) current.registerCallback(callback, handler);
        publish();
    }

    private static boolean isPlaying(PlaybackState s) {
        return s != null && s.getState() == PlaybackState.STATE_PLAYING;
    }

    // ---- turning the session into a snapshot -------------------------------------------------------

    private String lastLoggedKeys = "";

    private void publish() {
        MediaController c = current;
        String app = null, title = null, channel = null, mediaId = null, state = "none", keys = "";
        long pos = 0, posAt = 0, dur = 0;
        Bitmap bmp = null;
        if (c != null) {
            app = c.getPackageName();
            MediaMetadata m = c.getMetadata();
            if (m != null) {
                title = text(m, MediaMetadata.METADATA_KEY_TITLE, MediaMetadata.METADATA_KEY_DISPLAY_TITLE);
                channel = text(m, MediaMetadata.METADATA_KEY_ARTIST, MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE,
                        MediaMetadata.METADATA_KEY_ALBUM_ARTIST);
                if (title == null && m.getDescription() != null && m.getDescription().getTitle() != null)
                    title = m.getDescription().getTitle().toString();
                if (channel == null && m.getDescription() != null && m.getDescription().getSubtitle() != null)
                    channel = m.getDescription().getSubtitle().toString();
                mediaId = text(m, MediaMetadata.METADATA_KEY_MEDIA_ID, MediaMetadata.METADATA_KEY_MEDIA_URI);
                dur = m.getLong(MediaMetadata.METADATA_KEY_DURATION);
                bmp = m.getBitmap(MediaMetadata.METADATA_KEY_ART);
                if (bmp == null) bmp = m.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART);
                if (bmp == null) bmp = m.getBitmap(MediaMetadata.METADATA_KEY_DISPLAY_ICON);
                keys = describe(m);
            }
            PlaybackState s = c.getPlaybackState();
            if (s != null) {
                state = stateName(s.getState());
                pos = Math.max(0, s.getPosition());
                // Position is measured at elapsedRealtime; the phone wants wall-clock time.
                posAt = System.currentTimeMillis() - (SystemClock.elapsedRealtime() - s.getLastPositionUpdateTime());
            }
        }
        if (!keys.equals(lastLoggedKeys)) {
            lastLoggedKeys = keys;
            Log.i(TAG, "metadata from " + app + ": " + keys);
        }
        synchronized (lock) {
            if (bmp != artSource) {
                artSource = bmp;
                art = bmp == null ? null : jpeg(bmp);
                artVersion++;
            }
            Snapshot old = snapshot;
            boolean same = eq(app, old.app) && eq(title, old.title) && eq(channel, old.channel)
                    && eq(state, old.state) && eq(mediaId, old.mediaId) && pos == old.positionMs
                    && dur == old.durationMs && (art == null ? 0 : artVersion) == old.artVersion;
            if (same) return;
            snapshot = new Snapshot(old.version + 1, app, title, channel, state, mediaId, pos, posAt, dur,
                    System.currentTimeMillis(), art == null ? 0 : artVersion, keys);
            lock.notifyAll();
        }
    }

    private static String text(MediaMetadata m, String... keys) {
        for (String k : keys) {
            CharSequence v = m.getText(k);
            if (v != null && v.length() > 0) return v.toString();
        }
        return null;
    }

    /** Key names and value types (strings in full), for the log and the phone's diagnostics line. */
    private static String describe(MediaMetadata m) {
        List<String> parts = new ArrayList<>();
        for (String k : m.keySet()) {
            String name = k.replace("android.media.metadata.", "");
            CharSequence t = m.getText(k);
            if (t != null) parts.add(name + "=" + t);
            else if (m.getBitmap(k) != null) parts.add(name + "=<picture " + m.getBitmap(k).getWidth() + "x"
                    + m.getBitmap(k).getHeight() + ">");
            else parts.add(name + "=" + m.getLong(k));
        }
        return String.join("; ", parts);
    }

    private static byte[] jpeg(Bitmap src) {
        try {
            Bitmap b = src;
            int w = src.getWidth(), h = src.getHeight();
            if (w > ART_MAX_PX) b = Bitmap.createScaledBitmap(src, ART_MAX_PX, Math.max(1, h * ART_MAX_PX / w), true);
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            b.compress(Bitmap.CompressFormat.JPEG, 80, out);
            return out.toByteArray();
        } catch (RuntimeException e) {
            Log.w(TAG, "can't encode artwork", e);
            return null;
        }
    }

    private static String stateName(int s) {
        switch (s) {
            case PlaybackState.STATE_PLAYING: return "playing";
            case PlaybackState.STATE_PAUSED: return "paused";
            case PlaybackState.STATE_BUFFERING:
            case PlaybackState.STATE_CONNECTING: return "buffering";
            case PlaybackState.STATE_STOPPED: return "stopped";
            case PlaybackState.STATE_ERROR: return "error";
            default: return "none";
        }
    }

    private static boolean eq(Object a, Object b) {
        return a == null ? b == null : a.equals(b);
    }

    // ---- controls for the phone ------------------------------------------------------------------

    /** Pauses what is playing. False when nothing can be paused. */
    static boolean pause() {
        return onMain(c -> {
            if (!isPlaying(c.getPlaybackState())) return true;   // already paused: nothing to do
            c.getTransportControls().pause();
            return true;
        });
    }

    /** Resumes, only when paused (YouTube's play toggles, so it is never sent while playing). */
    static boolean play() {
        return onMain(c -> {
            PlaybackState s = c.getPlaybackState();
            if (s != null && s.getState() == PlaybackState.STATE_PAUSED) c.getTransportControls().play();
            return true;
        });
    }

    private interface Action {
        boolean run(MediaController c);
    }

    private static boolean onMain(Action a) {
        NowPlayingService s = instance;
        if (s == null || s.current == null) return false;
        MediaController c = s.current;
        s.handler.post(() -> {
            try {
                a.run(c);
            } catch (RuntimeException e) {
                Log.w(TAG, "control failed", e);
            }
        });
        return true;
    }

    /** Starts an activity from the always-bound accessibility service when it is running (allowed to start
     *  activities while another app is in front), else from this listener. */
    static void launch(android.content.Context fallback, Intent i) {
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        android.content.Context ctx = HomeRedirectService.context();
        (ctx != null ? ctx : fallback).startActivity(i);
    }
}
