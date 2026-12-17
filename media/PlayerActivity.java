package local.astra.media;

import android.app.Activity;
import android.content.Intent;
import android.graphics.*;
import android.media.AudioAttributes;
import android.media.MediaPlayer;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.*;
import android.widget.FrameLayout;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Plays one session item. It receives an item id, title, resume position and subtitle flag, plus
 * the id and title of the next episode when there is one: the token stays in SessionStore.
 * Choosing Next Episode hands that id back to Main, which starts it and works out the one after.
 */
public final class PlayerActivity extends Activity implements SurfaceHolder.Callback {
    private static final int LOADING = 0, READY = 1, DONE = 2, LOST = 3;
    private static final int STEP_MS = 10000, OSD_MS = 4000;
    /** Continue Watching is synced this often while playing, and on pause, completion and exit. */
    private static final int REPORT_MS = 10000;
    /** Below this a resume position is noise: start from the beginning instead. */
    private static final int MIN_RESUME_MS = 2000;
    private static final int BADGE_MS = 2500;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Runnable ticker = new Runnable() {
        @Override public void run() {
            track();
            long now = SystemClock.uptimeMillis();
            if (phase == READY && prepared && wantPlay && now - lastReport >= REPORT_MS) report(lastPositionMs);
            syncScreenOn();
            // Redraw only when something on the overlay is showing or has just changed.
            if (osd != null && (osdVisible() || now < badgeUntil || osd.stale(activeCue()))) osd.invalidate();
            // Subtitles need tighter timing than the scrub bar does.
            main.postDelayed(this, cues != null && subtitlesOn && wantPlay ? 100 : 250);
        }
    };
    private String itemId, title;
    private String nextId, nextTitle;   // Null unless Main found an episode to follow this one.
    private FrameLayout root;
    private SurfaceView surface;
    private OsdView osd;
    private MediaPlayer player;
    private HttpRangeMediaDataSource source;
    private int phase = LOADING;
    private boolean prepared, buffering, resumed, surfaceReady, keepOn;
    private boolean wantPlay = true;
    private int lastPositionMs, durationMs, seekTargetMs = -1;
    private int videoWidth, videoHeight, choice;
    private long osdUntil, badgeUntil, lastReport;
    private boolean hasSubtitle, subtitlesOn = true;
    private boolean started;    // Playback really began, so the position is worth reporting.
    private List<CatalogClient.SubtitleCue> cues;   // Null until loaded. Sorted by start time.
    private String badge = "";

    @Override public void onCreate(Bundle saved) {
        super.onCreate(saved);
        itemId = getIntent().getStringExtra("item_id");
        title = CatalogClient.cleanTitle(getIntent().getStringExtra("item_title"));
        if (!CatalogClient.validItem(itemId) || SessionStore.getToken() == null) {
            finish();
            return;
        }
        hasSubtitle = getIntent().getBooleanExtra("has_subtitle", false);
        String next = getIntent().getStringExtra("next_id");
        if (CatalogClient.validItem(next) && !next.equals(itemId)) {
            nextId = next;
            nextTitle = CatalogClient.cleanTitle(getIntent().getStringExtra("next_title"));
        }
        if (saved != null) {
            lastPositionMs = Math.max(0, saved.getInt("position", 0));
            wantPlay = saved.getBoolean("playing", true);
            subtitlesOn = saved.getBoolean("subtitles", true);
        } else {
            // First start only. onPrepared seeks to lastPositionMs; Replay always opens at 0.
            long resume = getIntent().getLongExtra("resume_ms", 0);
            if (resume > MIN_RESUME_MS) lastPositionMs = (int) Math.min(resume, Integer.MAX_VALUE);
        }
        if (hasSubtitle) loadSubtitles();
        root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);
        surface = new SurfaceView(this);
        surface.getHolder().addCallback(this);
        root.addView(surface, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT, Gravity.CENTER));
        osd = new OsdView();
        root.addView(osd, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT));
        root.addOnLayoutChangeListener(new View.OnLayoutChangeListener() {
            @Override public void onLayoutChange(View v, int l, int t, int r, int b, int ol, int ot, int or, int ob) {
                if (r - l != or - ol || b - t != ob - ot) fitVideo();
            }
        });
        setContentView(root);
        osd.requestFocus();
        showOsd();
    }

    @Override protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        out.putInt("position", phase == DONE ? 0 : lastPositionMs);
        out.putBoolean("playing", wantPlay);
        out.putBoolean("subtitles", subtitlesOn);
    }

    @Override public void onWindowFocusChanged(boolean focus) {
        super.onWindowFocusChanged(focus);
        if (focus) getWindow().getDecorView().setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_FULLSCREEN | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION |
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN |
                View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION | View.SYSTEM_UI_FLAG_LAYOUT_STABLE);
    }

    @Override protected void onResume() {
        super.onResume();
        if (osd == null) return;
        resumed = true;
        apply();
        showOsd();
        main.removeCallbacks(ticker);
        ticker.run();
    }

    @Override protected void onPause() {
        resumed = false;
        main.removeCallbacks(ticker);
        if (osd != null) {
            track();
            // Covers Back, Home and every other way out. Completion has already been reported.
            if (phase != DONE) report(lastPositionMs);
            apply();
            refresh();
        }
        super.onPause();
    }

    @Override protected void onDestroy() {
        main.removeCallbacksAndMessages(null);
        release();
        getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        super.onDestroy();
    }

    // ---- Surface ----

    @Override public void surfaceCreated(SurfaceHolder holder) {
        surfaceReady = true;
        if (phase == LOADING || phase == READY) open(lastPositionMs);
    }

    @Override public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {}

    @Override public void surfaceDestroyed(SurfaceHolder holder) {
        surfaceReady = false;
        track();
        release();
        if (phase == READY) phase = LOADING;
    }

    // ---- Player ----

    /** Start a fresh data source and player at the given position. Waits for the surface if needed. */
    private void open(int fromMs) {
        release();
        final String token = SessionStore.getToken();
        if (token == null) {
            finish();
            return;
        }
        phase = LOADING;
        lastPositionMs = Math.max(0, fromMs);
        seekTargetMs = -1;
        refresh();
        if (!surfaceReady) return;
        final HttpRangeMediaDataSource src;
        final MediaPlayer mp = new MediaPlayer();
        try {
            src = new HttpRangeMediaDataSource(token, itemId);
        } catch (IllegalArgumentException e) {
            mp.release();
            lost();
            return;
        }
        source = src;
        player = mp;
        src.setFailureListener(new Runnable() {
            @Override public void run() {
                main.post(new Runnable() {
                    @Override public void run() { if (source == src) lost(); }
                });
            }
        });
        mp.setOnPreparedListener(new MediaPlayer.OnPreparedListener() {
            @Override public void onPrepared(MediaPlayer m) {
                if (m != player) return;
                prepared = true;
                started = true;
                phase = READY;
                durationMs = Math.max(0, m.getDuration());
                fitVideo();
                try {
                    int resume = durationMs > 0 ? Math.min(lastPositionMs, Math.max(0, durationMs - 500))
                            : lastPositionMs;
                    if (resume > 0) {
                        seekTargetMs = lastPositionMs = resume;
                        m.seekTo(resume, MediaPlayer.SEEK_PREVIOUS_SYNC);
                    }
                } catch (IllegalStateException e) {
                    lost();
                    return;
                }
                apply();
                showOsd();
            }
        });
        mp.setOnVideoSizeChangedListener(new MediaPlayer.OnVideoSizeChangedListener() {
            @Override public void onVideoSizeChanged(MediaPlayer m, int width, int height) {
                if (m != player) return;
                videoWidth = width;
                videoHeight = height;
                fitVideo();
            }
        });
        mp.setOnSeekCompleteListener(new MediaPlayer.OnSeekCompleteListener() {
            @Override public void onSeekComplete(MediaPlayer m) {
                if (m != player) return;
                seekTargetMs = -1;
                refresh();
            }
        });
        mp.setOnInfoListener(new MediaPlayer.OnInfoListener() {
            @Override public boolean onInfo(MediaPlayer m, int what, int extra) {
                if (m != player) return true;
                if (what == MediaPlayer.MEDIA_INFO_BUFFERING_START) buffering = true;
                else if (what == MediaPlayer.MEDIA_INFO_BUFFERING_END
                        || what == MediaPlayer.MEDIA_INFO_VIDEO_RENDERING_START) buffering = false;
                refresh();
                return true;
            }
        });
        mp.setOnCompletionListener(new MediaPlayer.OnCompletionListener() {
            @Override public void onCompletion(MediaPlayer m) {
                if (m != player || phase != READY) return;
                // A dropped laptop can surface as an early end of stream instead of an error.
                boolean early = durationMs > 0 && seekTargetMs < 0 && lastPositionMs + 5000 < durationMs;
                if (src.hasFailed() || early) {
                    lost();
                    return;
                }
                phase = DONE;
                choice = 0;
                seekTargetMs = -1;
                lastPositionMs = durationMs;
                // The full duration tells the laptop this one is finished.
                report(durationMs);
                refresh();
            }
        });
        mp.setOnErrorListener(new MediaPlayer.OnErrorListener() {
            @Override public boolean onError(MediaPlayer m, int what, int extra) {
                if (m == player) lost();
                return true;
            }
        });
        try {
            mp.setAudioAttributes(new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE).build());
            mp.setDataSource(src);
            mp.setDisplay(surface.getHolder());
            mp.prepareAsync();
        } catch (RuntimeException e) {
            lost();
        }
    }

    /** Detach now, then stop and close on a worker so a stalled read never blocks the UI. */
    private void release() {
        final MediaPlayer mp = player;
        final HttpRangeMediaDataSource src = source;
        player = null;
        source = null;
        prepared = false;
        buffering = false;
        if (mp == null && src == null) return;
        if (src != null) src.setFailureListener(null);
        if (mp != null) {
            mp.setOnPreparedListener(null);
            mp.setOnVideoSizeChangedListener(null);
            mp.setOnSeekCompleteListener(null);
            mp.setOnInfoListener(null);
            mp.setOnCompletionListener(null);
            mp.setOnErrorListener(null);
            try {
                mp.setDisplay(null);
            } catch (RuntimeException e) {
                // The player is already in an error state.
            }
        }
        new Thread(new Runnable() {
            @Override public void run() {
                if (src != null) src.close();
                if (mp == null) return;
                try {
                    mp.stop();
                } catch (RuntimeException e) {
                    // Not started or already failed.
                }
                try {
                    mp.reset();
                } catch (RuntimeException e) {
                    // Release still runs.
                }
                mp.release();
            }
        }, "astra-media-cleanup").start();
    }

    /** Tear down the failed player and offer Retry from the last known position. */
    private void lost() {
        if (phase == LOST || isFinishing()) return;
        if (seekTargetMs >= 0) lastPositionMs = seekTargetMs;
        release();
        phase = LOST;
        choice = 0;
        seekTargetMs = -1;
        refresh();
    }

    /** Record the playback position while it is trustworthy. */
    private void track() {
        if (player == null || !prepared || phase != READY || seekTargetMs >= 0) return;
        if (source != null && source.hasFailed()) return;
        try {
            lastPositionMs = Math.max(0, player.getCurrentPosition());
        } catch (IllegalStateException e) {
            // Keep the previous position.
        }
    }

    /** Make the player match what the viewer asked for and what the lifecycle allows. */
    private void apply() {
        if (player == null || !prepared || phase != READY) return;
        try {
            if (wantPlay && resumed) {
                if (!player.isPlaying()) player.start();
            } else if (player.isPlaying()) {
                player.pause();
            }
        } catch (IllegalStateException e) {
            lost();
        }
    }

    private void syncScreenOn() {
        boolean on = resumed && (phase == LOADING || (phase == READY && wantPlay));
        if (on != keepOn) {
            keepOn = on;
            if (on) getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            else getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        }
    }

    private void refresh() {
        syncScreenOn();
        if (osd != null) osd.invalidate();
    }

    // ---- Continue Watching and subtitles ----

    /**
     * Queue a position update on the client's serial worker. Never blocks the UI, and nothing is
     * sent before playback has really started, so a failed load cannot reset saved progress.
     */
    private void report(long positionMs) {
        final String token = SessionStore.getToken();
        if (token == null || !started) return;
        lastReport = SystemClock.uptimeMillis();
        final long position = Math.max(0, positionMs), duration = durationMs;
        CatalogClient.background().execute(new Runnable() {
            @Override public void run() { CatalogClient.reportProgress(token, itemId, position, duration); }
        });
    }

    private void loadSubtitles() {
        final String token = SessionStore.getToken();
        new Thread(new Runnable() {
            @Override public void run() {
                final List<CatalogClient.SubtitleCue> found = CatalogClient.fetchSubtitles(token, itemId);
                main.post(new Runnable() {
                    @Override public void run() {
                        if (found.isEmpty()) return;
                        cues = found;
                        refresh();
                    }
                });
            }
        }, "astra-media-subtitles").start();
    }

    /** The cue covering the current position: the last one that has started, if it has not ended. */
    private CatalogClient.SubtitleCue activeCue() {
        List<CatalogClient.SubtitleCue> list = cues;
        if (list == null || !subtitlesOn || phase != READY) return null;
        int lo = 0, hi = list.size() - 1, hit = -1;
        while (lo <= hi) {
            int mid = (lo + hi) >>> 1;
            if (list.get(mid).startMs <= lastPositionMs) {
                hit = mid;
                lo = mid + 1;
            } else {
                hi = mid - 1;
            }
        }
        if (hit < 0) return null;
        CatalogClient.SubtitleCue cue = list.get(hit);
        return lastPositionMs < cue.endMs ? cue : null;
    }

    private void toggleSubtitles() {
        if (!hasSubtitle) return;
        subtitlesOn = !subtitlesOn;
        badge = subtitlesOn ? "Subtitles: ON" : "Subtitles: OFF";
        badgeUntil = SystemClock.uptimeMillis() + BADGE_MS;
        refresh();
    }

    private void fitVideo() {
        if (root == null || videoWidth <= 0 || videoHeight <= 0 || root.getWidth() <= 0) return;
        float scale = Math.min(root.getWidth() / (float) videoWidth, root.getHeight() / (float) videoHeight);
        FrameLayout.LayoutParams params = (FrameLayout.LayoutParams) surface.getLayoutParams();
        int width = Math.max(1, Math.round(videoWidth * scale)), height = Math.max(1, Math.round(videoHeight * scale));
        if (params.width == width && params.height == height) return;
        params.width = width;
        params.height = height;
        params.gravity = Gravity.CENTER;
        surface.setLayoutParams(params);
    }

    // ---- Controls ----

    private boolean osdVisible() {
        return phase != READY || !wantPlay || buffering || seekTargetMs >= 0
                || SystemClock.uptimeMillis() < osdUntil;
    }

    private void showOsd() {
        osdUntil = SystemClock.uptimeMillis() + OSD_MS;
        refresh();
    }

    private void toggle() {
        wantPlay = !wantPlay;
        if (!wantPlay) {
            track();
            report(lastPositionMs);
        }
        apply();
        showOsd();
    }

    private void seek(int delta) {
        showOsd();
        if (player == null || !prepared || phase != READY) return;
        try {
            int target = (seekTargetMs >= 0 ? seekTargetMs : player.getCurrentPosition()) + delta;
            if (durationMs > 0) target = Math.min(target, durationMs - 500);
            target = Math.max(0, target);
            seekTargetMs = lastPositionMs = target;
            player.seekTo(target, MediaPlayer.SEEK_PREVIOUS_SYNC);
        } catch (IllegalStateException e) {
            lost();
        }
        refresh();
    }

    /** Finished with an episode to follow: Next Episode, Replay, Back. Otherwise Replay or Retry, Back. */
    private int buttons() { return phase == DONE && nextId != null ? 3 : 2; }

    private void step(int delta) {
        choice = Math.max(0, Math.min(buttons() - 1, choice + delta));
        refresh();
    }

    /** The focused button on the completion or connection overlay. */
    private void choose() {
        int count = buttons();
        if (count == 3 && choice == 0) {
            // Main owns the catalog: it starts the next episode and finds the one after that.
            setResult(RESULT_OK, new Intent().putExtra("play_next_id", nextId));
            finish();
            return;
        }
        if (choice >= count - 1) {
            finish();
            return;
        }
        wantPlay = true;
        if (phase == LOST) {
            open(lastPositionMs);
        } else if (player != null && prepared) {
            try {
                seekTargetMs = -1;
                lastPositionMs = 0;
                player.seekTo(0, MediaPlayer.SEEK_PREVIOUS_SYNC);
                player.start();
                phase = READY;
            } catch (IllegalStateException e) {
                open(0);
            }
        } else {
            open(0);
        }
        showOsd();
    }

    private boolean key(int k, KeyEvent event) {
        boolean first = event.getRepeatCount() == 0;
        if (k == KeyEvent.KEYCODE_BACK) {
            if (first) finish();
            return true;
        }
        boolean modal = phase == DONE || phase == LOST;
        switch (k) {
            case KeyEvent.KEYCODE_DPAD_CENTER:
            case KeyEvent.KEYCODE_ENTER:
            case KeyEvent.KEYCODE_NUMPAD_ENTER:
            case KeyEvent.KEYCODE_BUTTON_A:
                if (first) { if (modal) choose(); else toggle(); }
                return true;
            case KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE:
            case KeyEvent.KEYCODE_SPACE:
                if (first && !modal) toggle();
                return true;
            case KeyEvent.KEYCODE_MEDIA_PLAY:
            case KeyEvent.KEYCODE_MEDIA_PAUSE:
                if (first && !modal && wantPlay != (k == KeyEvent.KEYCODE_MEDIA_PLAY)) toggle();
                return true;
            case KeyEvent.KEYCODE_DPAD_LEFT:
            case KeyEvent.KEYCODE_MEDIA_REWIND:
                if (modal) step(-1); else seek(-STEP_MS);
                return true;
            case KeyEvent.KEYCODE_DPAD_RIGHT:
            case KeyEvent.KEYCODE_MEDIA_FAST_FORWARD:
                if (modal) step(1); else seek(STEP_MS);
                return true;
            case KeyEvent.KEYCODE_CAPTIONS:
            case KeyEvent.KEYCODE_C:
                if (first && !modal) toggleSubtitles();
                return true;
            case KeyEvent.KEYCODE_DPAD_UP:
            case KeyEvent.KEYCODE_DPAD_DOWN:
                if (modal) step(k == KeyEvent.KEYCODE_DPAD_UP ? -1 : 1);
                else if (first) {
                    boolean visible = SystemClock.uptimeMillis() < osdUntil;
                    // With the OSD up, Down is the subtitle switch for remotes without a CC key.
                    if (visible && hasSubtitle && k == KeyEvent.KEYCODE_DPAD_DOWN) {
                        toggleSubtitles();
                        showOsd();
                    } else if (visible) { osdUntil = 0; refresh(); } else showOsd();
                }
                return true;
            default:
                return false;
        }
    }

    private static String clock(int ms, boolean hours) {
        int s = Math.max(0, ms) / 1000;
        return hours ? String.format(Locale.US, "%d:%02d:%02d", s / 3600, s / 60 % 60, s % 60)
                : String.format(Locale.US, "%02d:%02d", s / 60, s % 60);
    }

    /** Canvas overlay: title and state on top, scrub bar below, modal choices when needed. */
    private final class OsdView extends View {
        final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        final Typeface regular = Typeface.create("sans-serif", Typeface.NORMAL);
        final Typeface medium = Typeface.create("sans-serif-medium", Typeface.NORMAL);
        final RectF box = new RectF();
        final Shader topShade = new LinearGradient(0, 0, 0, 170, 0xe604141e, 0x0004141e, Shader.TileMode.CLAMP);
        final Shader bottomShade = new LinearGradient(0, 530, 0, 720, 0x0004141e, 0xf004141e, Shader.TileMode.CLAMP);
        final int white = 0xfffff7e7, soft = 0xffc1d7d9, gold = 0xffffc574, ink = 0xff112733;
        final List<String> cueLines = new ArrayList<>();
        CatalogClient.SubtitleCue laidOut, drawnCue;
        float cueWidth;
        boolean drawnOsd, drawnBadge;

        /** True when the overlay on screen no longer matches what should be shown. */
        boolean stale(CatalogClient.SubtitleCue cue) { return drawnOsd || drawnBadge || cue != drawnCue; }

        OsdView() {
            super(PlayerActivity.this);
            setFocusable(true);
            setFocusableInTouchMode(true);
        }

        @Override public boolean onKeyDown(int k, KeyEvent event) {
            return key(k, event) || super.onKeyDown(k, event);
        }

        void buttonBox(int i) {
            if (buttons() == 3) {
                float x = 270 + 252 * i;
                box.set(x, 404, x + 236, 462);
            } else {
                float x = 372 + 278 * i;
                box.set(x, 404, x + 258, 462);
            }
        }

        @Override public boolean onTouchEvent(MotionEvent event) {
            if (event.getActionMasked() != MotionEvent.ACTION_UP) return true;
            if (phase == DONE || phase == LOST) {
                float x = event.getX() * 1280 / getWidth(), y = event.getY() * 720 / getHeight();
                for (int i = 0; i < buttons(); i++) {
                    buttonBox(i);
                    if (box.contains(x, y)) { choice = i; choose(); break; }
                }
            } else if (SystemClock.uptimeMillis() < osdUntil || !wantPlay) {
                toggle();
            } else {
                showOsd();
            }
            return true;
        }

        void text(Canvas c, String str, float x, float y, float size, int color, boolean bold) {
            p.setStyle(Paint.Style.FILL);
            p.setColor(color);
            p.setTypeface(bold ? medium : regular);
            p.setTextSize(size);
            c.drawText(str, x, y, p);
        }

        String fit(String s, float width) {
            if (p.measureText(s) <= width) return s;
            int n = p.breakText(s, true, width - p.measureText("…"), null);
            if (n > 0 && Character.isHighSurrogate(s.charAt(n - 1))) n--;
            return s.substring(0, n).trim() + "…";
        }

        @Override protected void onDraw(Canvas c) {
            c.scale(getWidth() / 1280f, getHeight() / 720f);
            boolean modal = phase == DONE || phase == LOST;
            boolean visible = osdVisible();
            CatalogClient.SubtitleCue cue = modal ? null : activeCue();
            boolean flash = !modal && SystemClock.uptimeMillis() < badgeUntil;
            if (modal) c.drawColor(0xb804141e);
            if (visible) bars(c);
            if (cue != null) subtitle(c, cue, visible);
            if (flash) badge(c);
            if (modal) modal(c);
            drawnOsd = visible;
            drawnCue = cue;
            drawnBadge = flash;
            setContentDescription(modal ? (phase == DONE ? "Finished" : "Connection lost") : title);
        }

        void bars(Canvas c) {
            p.setStyle(Paint.Style.FILL);
            p.setShader(topShade);
            c.drawRect(0, 0, 1280, 170, p);
            p.setShader(bottomShade);
            c.drawRect(0, 530, 1280, 720, p);
            p.setShader(null);
            String state = phase == LOADING || buffering ? "BUFFERING"
                    : phase == DONE ? "FINISHED" : phase == LOST ? "OFFLINE" : wantPlay ? "PLAYING" : "PAUSED";
            int tint = state.equals("PLAYING") ? 0xff94d9d0 : state.equals("PAUSED") ? gold : soft;
            p.setTypeface(medium);
            p.setTextSize(18);
            float width = p.measureText(state) + 44;
            box.set(1212 - width, 48, 1212, 88);
            p.setColor(0xcc091c2a);
            c.drawRoundRect(box, 20, 20, p);
            p.setStyle(Paint.Style.STROKE);
            p.setStrokeWidth(2);
            p.setColor(tint);
            c.drawRoundRect(box, 20, 20, p);
            p.setTextAlign(Paint.Align.CENTER);
            text(c, state, box.centerX(), 74, 18, tint, true);
            p.setTextAlign(Paint.Align.LEFT);
            p.setTextSize(30);
            text(c, fit(title, 1100 - width), 68, 78, 30, white, true);

            int position = Math.max(0, lastPositionMs);
            if (durationMs > 0) position = Math.min(position, durationMs);
            float fraction = durationMs > 0 ? position / (float) durationMs : 0;
            p.setStyle(Paint.Style.FILL);
            p.setColor(0x55c1d7d9);
            c.drawRoundRect(68, 625, 1212, 631, 3, 3, p);
            p.setColor(gold);
            float x = 68 + 1144 * fraction;
            c.drawRoundRect(68, 625, x, 631, 3, 3, p);
            p.setColor(white);
            c.drawCircle(x, 628, 10, p);
            p.setColor(gold);
            c.drawCircle(x, 628, 7, p);
            boolean hours = durationMs >= 3600000 || position >= 3600000;
            String total = durationMs > 0 ? clock(durationMs, hours) : hours ? "-:--:--" : "--:--";
            text(c, clock(position, hours) + " / " + total, 68, 674, 22, white, true);
            p.setTextAlign(Paint.Align.RIGHT);
            text(c, "OK Play/Pause · Left/Right ±10s · " + (hasSubtitle ? "Down Subtitles · " : "")
                    + "Back Library", 1212, 674, 19, soft, false);
            p.setTextAlign(Paint.Align.LEFT);
        }

        /** Wrap the cue once, when it first appears, not on every frame. */
        void layout(CatalogClient.SubtitleCue cue) {
            laidOut = cue;
            cueLines.clear();
            cueWidth = 0;
            for (String raw : cue.text.split("\n")) {
                String rest = raw.trim();
                while (!rest.isEmpty() && cueLines.size() < 4) {
                    int n = rest.length();
                    if (p.measureText(rest) > 1000) {
                        n = Math.max(1, p.breakText(rest, true, 1000, null));
                        if (n < rest.length() && Character.isHighSurrogate(rest.charAt(n - 1))) n++;
                        int cut = rest.lastIndexOf(' ', n);
                        if (cut > 0) n = cut;
                    }
                    String line = rest.substring(0, n).trim();
                    rest = rest.substring(n).trim();
                    cueLines.add(line);
                    cueWidth = Math.max(cueWidth, p.measureText(line));
                }
            }
        }

        /** White text on a dark rounded scrim: above the scrub bar, or near the bottom edge without it. */
        void subtitle(Canvas c, CatalogClient.SubtitleCue cue, boolean aboveBar) {
            p.setTypeface(medium);
            p.setTextSize(30);
            if (cue != laidOut) layout(cue);
            if (cueLines.isEmpty()) return;
            float last = aboveBar ? 588 : 646, first = last - 40 * (cueLines.size() - 1);
            box.set(640 - cueWidth / 2 - 22, first - 36, 640 + cueWidth / 2 + 22, last + 14);
            p.setStyle(Paint.Style.FILL);
            p.setColor(0xb806141d);
            c.drawRoundRect(box, 14, 14, p);
            p.setTextAlign(Paint.Align.CENTER);
            float y = first;
            for (String line : cueLines) {
                text(c, line, 640, y, 30, 0xffffffff, true);
                y += 40;
            }
            p.setTextAlign(Paint.Align.LEFT);
        }

        void badge(Canvas c) {
            p.setTypeface(medium);
            p.setTextSize(20);
            float width = p.measureText(badge) + 48;
            box.set(640 - width / 2, 104, 640 + width / 2, 146);
            p.setStyle(Paint.Style.FILL);
            p.setColor(0xe6091c2a);
            c.drawRoundRect(box, 21, 21, p);
            p.setStyle(Paint.Style.STROKE);
            p.setStrokeWidth(2);
            p.setColor(gold);
            c.drawRoundRect(box, 21, 21, p);
            p.setTextAlign(Paint.Align.CENTER);
            text(c, badge, 640, 132, 20, gold, true);
            p.setTextAlign(Paint.Align.LEFT);
        }

        void modal(Canvas c) {
            int count = buttons();
            boolean upNext = count == 3;
            if (upNext) box.set(244, 232, 1036, 496);
            else box.set(330, 232, 950, 496);
            p.setStyle(Paint.Style.FILL);
            p.setColor(0xf21a3744);
            c.drawRoundRect(box, 26, 26, p);
            p.setStyle(Paint.Style.STROKE);
            p.setStrokeWidth(1);
            p.setColor(0x556bafbb);
            c.drawRoundRect(box, 26, 26, p);
            boolean done = phase == DONE;
            p.setTextAlign(Paint.Align.CENTER);
            p.setTypeface(medium);
            p.setTextSize(done ? 34 : 30);
            text(c, done ? "Finished" : "Connection lost · Laptop unavailable", 640, upNext ? 286 : 300,
                    done ? 34 : 30, white, true);
            p.setTypeface(regular);
            p.setTextSize(21);
            String detail = done ? fit(title, upNext ? 720 : 560)
                    : "Retry resumes from " + clock(lastPositionMs, lastPositionMs >= 3600000);
            text(c, detail, 640, upNext ? 324 : 346, 21, soft, false);
            if (upNext) {
                p.setTypeface(medium);
                p.setTextSize(23);
                text(c, fit("Up next  ·  " + nextTitle, 720), 640, 366, 23, gold, true);
            }
            for (int i = 0; i < count; i++) {
                buttonBox(i);
                boolean hot = i == choice;
                if (hot) box.inset(-3, -3);
                p.setStyle(Paint.Style.FILL);
                p.setColor(hot ? 0xffffd18e : 0xed122c38);
                c.drawRoundRect(box, 18, 18, p);
                p.setStyle(Paint.Style.STROKE);
                p.setStrokeWidth(hot ? 3 : 1);
                p.setColor(hot ? white : 0x336bafbb);
                c.drawRoundRect(box, 18, 18, p);
                String label = i == count - 1 ? "Back to Library" : upNext && i == 0 ? "Next Episode"
                        : done ? "Replay" : "Retry";
                text(c, label, box.centerX(), box.centerY() + 8, 23, hot ? ink : white, true);
            }
            p.setTextAlign(Paint.Align.LEFT);
        }
    }
}
