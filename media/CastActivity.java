package local.astra.media;

import android.app.Activity;
import android.graphics.*;
import android.media.AudioAttributes;
import android.media.MediaPlayer;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.*;
import android.widget.FrameLayout;
import java.io.IOException;

/**
 * Plays the laptop's live window cast. It receives only a display title; the token stays in
 * SessionStore. MediaPlayer reads HLS from a CastRelay on 127.0.0.1, which fetches every byte
 * over the same pinned transport as the library, so nothing here weakens the TLS pin.
 *
 * The stream is live, so the remote does not drive this player: each key is sent to the laptop as
 * one of six allowlisted actions for the cast window, and the result arrives in the picture.
 */
public final class CastActivity extends Activity implements SurfaceHolder.Callback {
    private static final int CONNECTING = 0, LIVE = 1, ENDED = 2;
    private static final int OSD_MS = 4000, TOAST_MS = 2500;
    /** The laptop accepts five controls a second. A held key repeats faster, so repeats are thinned. */
    private static final int CONTROL_GAP_MS = 250;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Runnable ticker = new Runnable() {
        @Override public void run() {
            // Redraw only while the overlay is showing or has just been hidden.
            if (osd != null && (osdVisible() || osd.drawnVisible)) osd.invalidate();
            main.postDelayed(this, 250);
        }
    };
    private String title;
    private FrameLayout root;
    private SurfaceView surface;
    private LiveOsdView osd;
    private MediaPlayer player;
    private CastRelay relay;
    private int phase = CONNECTING;
    private int generation;     // Bumped on every open and release to drop a stale relay or callback.
    private boolean surfaceReady, resumed, buffering, keepOn;
    private int videoWidth, videoHeight, choice;
    private long osdUntil, toastUntil, lastControl;
    private String toast = "";

    @Override public void onCreate(Bundle saved) {
        super.onCreate(saved);
        if (SessionStore.getToken() == null) {
            finish();
            return;
        }
        String raw = CatalogClient.cleanTitle(getIntent().getStringExtra("cast_title"));
        title = raw.equals("Untitled") ? "Laptop Window" : raw;
        root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);
        surface = new SurfaceView(this);
        surface.getHolder().addCallback(this);
        root.addView(surface, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT, Gravity.CENTER));
        osd = new LiveOsdView();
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
        // A live stream has no position to resume: coming back always reconnects at the live edge.
        if (phase != ENDED && player == null) open();
        showOsd();
        main.removeCallbacks(ticker);
        ticker.run();
    }

    @Override protected void onPause() {
        resumed = false;
        main.removeCallbacks(ticker);
        if (osd != null) {
            // Never keep pulling the stream or playing its audio behind another screen.
            release();
            if (phase == LIVE) phase = CONNECTING;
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
        if (phase != ENDED) open();
    }

    @Override public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {}

    @Override public void surfaceDestroyed(SurfaceHolder holder) {
        surfaceReady = false;
        release();
        if (phase == LIVE) phase = CONNECTING;
    }

    // ---- Player ----

    /** Start a fresh relay and player. Waits for the surface and the foreground if needed. */
    private void open() {
        release();
        final String token = SessionStore.getToken();
        if (token == null) {
            finish();
            return;
        }
        phase = CONNECTING;
        refresh();
        if (!surfaceReady || !resumed) return;
        final int mine = generation;
        // The relay opens a socket, so it is created off the UI thread and handed back.
        new Thread(new Runnable() {
            @Override public void run() {
                CastRelay made = null;
                try {
                    made = new CastRelay(token, new Runnable() {
                        @Override public void run() {
                            main.post(new Runnable() {
                                @Override public void run() { if (mine == generation) ended(); }
                            });
                        }
                    });
                } catch (IOException | RuntimeException e) {
                    // Shown as the ended overlay.
                }
                final CastRelay ready = made;
                main.post(new Runnable() {
                    @Override public void run() {
                        if (mine != generation || !surfaceReady || !resumed || isFinishing()) {
                            if (ready != null) ready.close();
                        } else if (ready == null) {
                            ended();
                        } else {
                            relay = ready;
                            bind(ready.playlistUrl());
                        }
                    }
                });
            }
        }, "astra-cast-open").start();
    }

    private void bind(String url) {
        final MediaPlayer mp = new MediaPlayer();
        player = mp;
        mp.setOnPreparedListener(new MediaPlayer.OnPreparedListener() {
            @Override public void onPrepared(MediaPlayer m) {
                if (m != player) return;
                try {
                    m.start();
                } catch (IllegalStateException e) {
                    ended();
                    return;
                }
                phase = LIVE;
                fitVideo();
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
        // FFmpeg closes the playlist when the laptop stops casting, which arrives as a completion.
        mp.setOnCompletionListener(new MediaPlayer.OnCompletionListener() {
            @Override public void onCompletion(MediaPlayer m) { if (m == player) ended(); }
        });
        mp.setOnErrorListener(new MediaPlayer.OnErrorListener() {
            @Override public boolean onError(MediaPlayer m, int what, int extra) {
                if (m == player) ended();
                return true;
            }
        });
        try {
            mp.setAudioAttributes(new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE).build());
            mp.setDataSource(url);
            mp.setDisplay(surface.getHolder());
            mp.prepareAsync();
        } catch (IOException | RuntimeException e) {
            ended();
        }
    }

    /** Detach now, then stop and close on a worker so a stalled fetch never blocks the UI. */
    private void release() {
        generation++;
        final MediaPlayer mp = player;
        final CastRelay bridge = relay;
        player = null;
        relay = null;
        buffering = false;
        if (mp == null && bridge == null) return;
        if (mp != null) {
            mp.setOnPreparedListener(null);
            mp.setOnVideoSizeChangedListener(null);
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
                // The relay goes first: closing its sockets unblocks a player stuck in a read.
                if (bridge != null) bridge.close();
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
        }, "astra-cast-cleanup").start();
    }

    /** The cast stopped or the laptop went away: tear down and offer Retry. */
    private void ended() {
        if (phase == ENDED || isFinishing()) return;
        release();
        phase = ENDED;
        choice = 0;
        refresh();
    }

    private void syncScreenOn() {
        boolean on = resumed && phase != ENDED;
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
        return phase != LIVE || buffering || SystemClock.uptimeMillis() < osdUntil;
    }

    private void showOsd() {
        osdUntil = SystemClock.uptimeMillis() + OSD_MS;
        refresh();
    }

    /**
     * Queue one allowlisted action for the laptop window and say so on screen. The labels name the
     * key, not an amount: how far Left and Right seek is up to the app in the cast window.
     */
    private void control(final String action, String label, boolean first) {
        long now = SystemClock.uptimeMillis();
        if (!first && now - lastControl < CONTROL_GAP_MS) return;
        lastControl = now;
        final String token = SessionStore.getToken();
        if (token != null && phase != ENDED) {
            CatalogClient.background().execute(new Runnable() {
                @Override public void run() { CatalogClient.sendCastControl(token, action); }
            });
        }
        toast = label;
        toastUntil = now + TOAST_MS;
        showOsd();
    }

    private void step(int delta) {
        choice = Math.max(0, Math.min(1, choice + delta));
        refresh();
    }

    /** The focused button on the ended overlay: Retry or Back to Library. */
    private void choose() {
        if (choice == 1) {
            leave();
            return;
        }
        open();
        showOsd();
    }

    private void leave() {
        release();
        finish();
    }

    private boolean key(int k, KeyEvent event) {
        boolean first = event.getRepeatCount() == 0;
        if (k == KeyEvent.KEYCODE_BACK) {
            if (first) leave();
            return true;
        }
        boolean modal = phase == ENDED;
        switch (k) {
            case KeyEvent.KEYCODE_DPAD_CENTER:
            case KeyEvent.KEYCODE_ENTER:
            case KeyEvent.KEYCODE_NUMPAD_ENTER:
            case KeyEvent.KEYCODE_BUTTON_A:
                if (first) { if (modal) choose(); else control("play_pause", "Play / Pause", true); }
                return true;
            case KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE:
            case KeyEvent.KEYCODE_SPACE:
                if (first && !modal) control("play_pause", "Play / Pause", true);
                return true;
            case KeyEvent.KEYCODE_DPAD_LEFT:
            case KeyEvent.KEYCODE_MEDIA_REWIND:
                if (modal) step(-1); else control("seek_back", "Seek back", first);
                return true;
            case KeyEvent.KEYCODE_DPAD_RIGHT:
            case KeyEvent.KEYCODE_MEDIA_FAST_FORWARD:
                if (modal) step(1); else control("seek_forward", "Seek forward", first);
                return true;
            case KeyEvent.KEYCODE_DPAD_UP:
                if (modal) step(-1); else control("vol_up", "Volume +", first);
                return true;
            case KeyEvent.KEYCODE_DPAD_DOWN:
                if (modal) step(1); else control("vol_down", "Volume −", first);
                return true;
            case KeyEvent.KEYCODE_F:
                if (first && !modal) control("fullscreen", "Fullscreen", true);
                return true;
            default:
                return false;
        }
    }

    /** Canvas overlay: live pill, window title and last action on top, key legend below. */
    private final class LiveOsdView extends View {
        final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        final Typeface regular = Typeface.create("sans-serif", Typeface.NORMAL);
        final Typeface medium = Typeface.create("sans-serif-medium", Typeface.NORMAL);
        final RectF box = new RectF();
        final Shader topShade = new LinearGradient(0, 0, 0, 170, 0xe604141e, 0x0004141e, Shader.TileMode.CLAMP);
        final Shader bottomShade = new LinearGradient(0, 560, 0, 720, 0x0004141e, 0xf004141e, Shader.TileMode.CLAMP);
        final Shader liveFill = new LinearGradient(68, 0, 216, 0, 0xffef966c, 0xffffc574, Shader.TileMode.CLAMP);
        final int white = 0xfffff7e7, soft = 0xffc1d7d9, gold = 0xffffc574, ink = 0xff112733;
        boolean drawnVisible;

        LiveOsdView() {
            super(CastActivity.this);
            setFocusable(true);
            setFocusableInTouchMode(true);
        }

        @Override public boolean onKeyDown(int k, KeyEvent event) {
            return key(k, event) || super.onKeyDown(k, event);
        }

        void buttonBox(int i) {
            float x = 372 + 278 * i;
            box.set(x, 404, x + 258, 462);
        }

        @Override public boolean onTouchEvent(MotionEvent event) {
            if (event.getActionMasked() != MotionEvent.ACTION_UP) return true;
            if (phase == ENDED) {
                float x = event.getX() * 1280 / getWidth(), y = event.getY() * 720 / getHeight();
                for (int i = 0; i < 2; i++) {
                    buttonBox(i);
                    if (box.contains(x, y)) { choice = i; choose(); break; }
                }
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
            boolean modal = phase == ENDED, visible = osdVisible();
            if (modal) c.drawColor(0xb804141e);
            if (visible) bars(c);
            if (!modal && SystemClock.uptimeMillis() < toastUntil) toast(c);
            if (modal) modal(c);
            drawnVisible = visible;
            setContentDescription(modal ? "Laptop cast ended" : "Live cast. " + title);
        }

        void bars(Canvas c) {
            p.setStyle(Paint.Style.FILL);
            p.setShader(topShade);
            c.drawRect(0, 0, 1280, 170, p);
            p.setShader(bottomShade);
            c.drawRect(0, 560, 1280, 720, p);
            p.setShader(null);

            // LIVE CAST pill: two soft halos stand in for a glow, then a coral-to-gold body.
            p.setColor(0x26ffc574);
            c.drawRoundRect(60, 40, 224, 96, 28, 28, p);
            p.setColor(0x40ef966c);
            c.drawRoundRect(64, 44, 220, 92, 24, 24, p);
            box.set(68, 48, 216, 88);
            p.setShader(liveFill);
            c.drawRoundRect(box, 20, 20, p);
            p.setShader(null);
            p.setColor(ink);
            c.drawCircle(92, 68, 6, p);
            text(c, "LIVE CAST", 106, 74, 18, ink, true);

            String state = phase == ENDED ? "ENDED" : phase == CONNECTING ? "CONNECTING" : buffering ? "BUFFERING" : "";
            float width = 0;
            if (!state.isEmpty()) {
                p.setTypeface(medium);
                p.setTextSize(18);
                width = p.measureText(state) + 44;
                box.set(1212 - width, 48, 1212, 88);
                p.setStyle(Paint.Style.FILL);
                p.setColor(0xcc091c2a);
                c.drawRoundRect(box, 20, 20, p);
                p.setStyle(Paint.Style.STROKE);
                p.setStrokeWidth(2);
                p.setColor(soft);
                c.drawRoundRect(box, 20, 20, p);
                p.setTextAlign(Paint.Align.CENTER);
                text(c, state, box.centerX(), 74, 18, soft, true);
                p.setTextAlign(Paint.Align.LEFT);
            }
            p.setTypeface(medium);
            p.setTextSize(30);
            text(c, fit(title, 950 - width), 240, 78, 30, white, true);

            p.setTextAlign(Paint.Align.CENTER);
            text(c, "OK Play/Pause · Left/Right Seek · Up/Down Vol · Back Library", 640, 674, 20, soft, false);
            p.setTextAlign(Paint.Align.LEFT);
        }

        /** The last remote action, under the title bar. */
        void toast(Canvas c) {
            p.setTypeface(medium);
            p.setTextSize(20);
            float width = p.measureText(toast) + 48;
            box.set(640 - width / 2, 104, 640 + width / 2, 146);
            p.setStyle(Paint.Style.FILL);
            p.setColor(0xe6091c2a);
            c.drawRoundRect(box, 21, 21, p);
            p.setStyle(Paint.Style.STROKE);
            p.setStrokeWidth(2);
            p.setColor(gold);
            c.drawRoundRect(box, 21, 21, p);
            p.setTextAlign(Paint.Align.CENTER);
            text(c, toast, 640, 132, 20, gold, true);
            p.setTextAlign(Paint.Align.LEFT);
        }

        void modal(Canvas c) {
            box.set(330, 232, 950, 496);
            p.setStyle(Paint.Style.FILL);
            p.setColor(0xf21a3744);
            c.drawRoundRect(box, 26, 26, p);
            p.setStyle(Paint.Style.STROKE);
            p.setStrokeWidth(1);
            p.setColor(0x556bafbb);
            c.drawRoundRect(box, 26, 26, p);
            p.setTextAlign(Paint.Align.CENTER);
            text(c, "Laptop cast ended", 640, 300, 34, white, true);
            text(c, "Start the cast again on the laptop, then retry.", 640, 346, 21, soft, false);
            for (int i = 0; i < 2; i++) {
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
                text(c, i == 0 ? "Retry" : "Back to Library", box.centerX(), box.centerY() + 8, 23,
                        hot ? ink : white, true);
            }
            p.setTextAlign(Paint.Align.LEFT);
        }
    }
}
