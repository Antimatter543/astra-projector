package local.astra.media;

import android.app.Activity;
import android.content.Intent;
import android.graphics.*;
import android.os.Bundle;
import android.text.format.DateFormat;
import android.util.LruCache;
import android.view.*;
import java.io.IOException;
import java.util.*;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;

/** Pairing screen and session catalog. The token lives in SessionStore and nowhere else. */
public final class Main extends Activity {
    private static final int PAIR = 0, LOADING = 1, GRID = 2, EMPTY = 3, ERROR = 4;
    private static final int OK = 0, REJECTED = 1, UNREACHABLE = 2, NO_CATALOG = 3, PIN_MISMATCH = 4;
    private static final SessionStore.Mode[] MODES = {SessionStore.Mode.LOOPBACK_HTTP,
            SessionStore.Mode.PROJLAB_TLS, SessionStore.Mode.LOOPBACK_TLS};
    private static final String[] MODE_LABELS = {"Lab (ADB)", "Direct TLS", "TLS Test"};
    private static final String[] TABS = {"All", "Continue", "Movies", "TV Shows"};
    private static final int REQ_PLAY = 1;
    private static final int SEARCH_MAX = 32;
    /** Eight cards are visible at once, so 32 posters cover four screens of scrolling. */
    private static final int THUMB_CAP = 32;
    /** Posters by item id, touched on the UI thread only, so recycling on eviction is safe. */
    private final LinkedHashMap<String, Bitmap> thumbs = new LinkedHashMap<String, Bitmap>(48, .75f, true) {
        @Override protected boolean removeEldestEntry(Map.Entry<String, Bitmap> eldest) {
            if (size() <= THUMB_CAP) return false;
            eldest.getValue().recycle();
            return true;
        }
    };
    private final Set<String> thumbPending = new HashSet<>(), thumbMissing = new HashSet<>();
    private ExecutorService thumbPool;
    private Stage stage;
    private int epoch;      // Bumped to drop the result of a stale pair or catalog request.
    private int session;    // Bumped on disconnect to drop posters fetched for an old session.
    private boolean destroyed;

    @Override public void onCreate(Bundle saved) {
        super.onCreate(saved);
        thumbPool = Executors.newFixedThreadPool(2);
        stage = new Stage();
        setContentView(stage);
        stage.requestFocus();
        if (SessionStore.getToken() != null) {
            if (saved != null) {
                stage.restoreId = saved.getString("focus_id");
                stage.restoreTop = saved.getInt("top", -1);
                stage.tab = Math.max(0, Math.min(saved.getInt("tab", 0), TABS.length - 1));
            }
            load();
        }
    }

    @Override protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        if (stage.mode == GRID && !stage.items.isEmpty()) {
            out.putString("focus_id", stage.items.get(stage.focus).id);
            out.putInt("top", stage.top);
            out.putInt("tab", stage.tab);
        }
    }

    @Override protected void onResume() {
        super.onResume();
        if (stage.mode != PAIR && SessionStore.getToken() == null) disconnect("");
        // Also from the empty screen: returning from a cast must notice that it has ended.
        else if (stage.mode == GRID || stage.mode == EMPTY) refreshQuietly();
    }

    @Override public void onWindowFocusChanged(boolean focus) {
        super.onWindowFocusChanged(focus);
        if (focus) getWindow().getDecorView().setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_FULLSCREEN | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION |
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN |
                View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION | View.SYSTEM_UI_FLAG_LAYOUT_STABLE);
    }

    @Override public void onBackPressed() {
        if (stage.mode == PAIR) finish();
        else if (stage.mode == GRID && stage.search) stage.backFromSearch();
        else disconnect("Disconnected · Start a new laptop session for a new code");
    }

    @Override protected void onDestroy() {
        destroyed = true;
        epoch++;
        thumbPool.shutdownNow();
        dropThumbs();
        if (isFinishing()) {
            // Back reaches here from the pairing screen, with no token left. If the system finishes
            // us mid-session instead, the pin stays in memory so the revoke can still connect.
            if (SessionStore.getToken() != null) endSession();
            else SessionStore.clearAll();
        }
        super.onDestroy();
    }

    /** The player finished an episode and the viewer chose Next Episode. */
    @Override protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (request != REQ_PLAY || result != RESULT_OK || data == null) return;
        String next = data.getStringExtra("play_next_id");
        if (!CatalogClient.validItem(next) || SessionStore.getToken() == null) return;
        // A recreated activity is still loading its catalog: play as soon as it arrives.
        if (stage.catalog == null) stage.pendingPlay = next;
        else stage.playId(next);
    }

    /**
     * The episode that follows this one in its series, or null. In order: the next number in the
     * same season, the first episode of the next season, then the next entry of the series in
     * catalog order as long as it is not numbered earlier than this one.
     */
    private static CatalogClient.Item nextEpisode(CatalogClient.Catalog catalog, CatalogClient.Item item) {
        if (catalog == null || !item.kind.equals("episode") || item.series.isEmpty()) return null;
        CatalogClient.Item sameSeason = null, nextSeason = null, following = null;
        boolean numbered = item.season > 0 || item.episode > 0, passed = false;
        for (CatalogClient.Item other : catalog.items) {
            if (other.id.equals(item.id)) {
                passed = true;
                continue;
            }
            if (!other.kind.equals("episode") || !other.series.equals(item.series)) continue;
            if (numbered && other.season == item.season && other.episode == item.episode + 1) {
                if (sameSeason == null) sameSeason = other;
            } else if (numbered && other.season == item.season + 1) {
                if (nextSeason == null || other.episode < nextSeason.episode) nextSeason = other;
            }
            if (passed && following == null) {
                boolean otherNumbered = other.season > 0 || other.episode > 0;
                boolean earlier = other.season < item.season
                        || (other.season == item.season && other.episode <= item.episode);
                if (!numbered || !otherNumbered || !earlier) following = other;
            }
        }
        return sameSeason != null ? sameSeason : nextSeason != null ? nextSeason : following;
    }

    /** Forget the token here first, then ask the laptop to forget it too. */
    private void endSession() {
        final String token = SessionStore.getToken();
        SessionStore.clear();
        if (token == null) return;
        // Queued behind any progress report the player has just sent.
        CatalogClient.background().execute(new Runnable() {
            @Override public void run() { CatalogClient.revokeSession(token); }
        });
    }

    private void disconnect(String note) {
        epoch++;
        endSession();
        stage.toPairing(note, false);
    }

    private void dropThumbs() {
        session++;
        for (Bitmap bitmap : thumbs.values()) bitmap.recycle();
        thumbs.clear();
        thumbPending.clear();
        thumbMissing.clear();
    }

    /** Exchange the code, then fetch the catalog. Results from a stale attempt are dropped. */
    private void connect(final String code, SessionStore.Mode mode, String typedPin) {
        final int mine = ++epoch;
        SessionStore.setMode(mode);
        // Null selects the pin baked into this build, when there is one.
        SessionStore.setPinHex(typedPin);
        stage.busy = true;
        stage.note("Connecting…", false);
        new Thread(new Runnable() {
            @Override public void run() {
                String token = null;
                CatalogClient.Catalog catalog = null;
                int outcome;
                try {
                    token = CatalogClient.pair(code);
                    outcome = NO_CATALOG;
                } catch (CatalogClient.RejectedException e) {
                    outcome = REJECTED;
                } catch (IOException | RuntimeException e) {
                    outcome = CatalogClient.isPinMismatch(e) ? PIN_MISMATCH : UNREACHABLE;
                }
                if (token != null) {
                    try {
                        catalog = CatalogClient.fetchCatalog(token);
                        outcome = OK;
                    } catch (IOException | RuntimeException e) {
                        outcome = NO_CATALOG;
                    }
                }
                final String pairedToken = token;
                final CatalogClient.Catalog found = catalog;
                final int result = outcome;
                runOnUiThread(new Runnable() {
                    @Override public void run() {
                        if (mine != epoch || destroyed) return;
                        stage.busy = false;
                        if (result == REJECTED) {
                            stage.toPairing("Invalid or expired code", true);
                        } else if (result == PIN_MISMATCH) {
                            if (stage.manual()) {
                                stage.field = 0;
                                stage.note("TLS pin mismatch — check laptop pin", true);
                            } else {
                                stage.note("Not the laptop this build trusts · Try Custom Pin", true);
                            }
                        } else if (result == UNREACHABLE) {
                            stage.note("Laptop unavailable · Check session", true);
                        } else {
                            SessionStore.setToken(pairedToken);
                            stage.code.setLength(0);
                            if (result == OK) stage.show(found, false);
                            else stage.fail();
                        }
                    }
                });
            }
        }, "astra-media-pair").start();
    }

    private void load() {
        final String token = SessionStore.getToken();
        if (token == null) {
            disconnect("");
            return;
        }
        final int mine = ++epoch;
        stage.mode = LOADING;
        stage.invalidate();
        new Thread(new Runnable() {
            @Override public void run() {
                CatalogClient.Catalog catalog = null;
                try {
                    catalog = CatalogClient.fetchCatalog(token);
                } catch (IOException | RuntimeException e) {
                    // Shown as the error state.
                }
                final CatalogClient.Catalog found = catalog;
                runOnUiThread(new Runnable() {
                    @Override public void run() {
                        if (mine != epoch || destroyed) return;
                        if (found == null) stage.fail();
                        else stage.show(found, false);
                    }
                });
            }
        }, "astra-media-catalog").start();
    }

    /**
     * Refresh behind the visible grid when the library returns to the foreground, so new Continue
     * Watching progress shows without a loading screen. It runs on the client's serial worker,
     * behind the player's final progress report. A failure leaves the current grid alone.
     */
    private void refreshQuietly() {
        final String token = SessionStore.getToken();
        final int mine = epoch;
        if (token == null) return;
        CatalogClient.background().execute(new Runnable() {
            @Override public void run() {
                CatalogClient.Catalog catalog = null;
                try {
                    catalog = CatalogClient.fetchCatalog(token);
                } catch (IOException | RuntimeException e) {
                    // The grid stays as it is.
                }
                final CatalogClient.Catalog found = catalog;
                runOnUiThread(new Runnable() {
                    @Override public void run() {
                        if (found == null || mine != epoch || destroyed
                                || (stage.mode != GRID && stage.mode != EMPTY)) return;
                        stage.show(found, true);
                    }
                });
            }
        });
    }

    /** Fetch one poster on the two-thread pool. Called for visible cards only. */
    private void requestThumb(final String id) {
        final String token = SessionStore.getToken();
        if (token == null || thumbMissing.contains(id) || !thumbPending.add(id)) return;
        final int mine = session;
        try {
            thumbPool.execute(new Runnable() {
                @Override public void run() {
                    final Bitmap bitmap = decode(CatalogClient.fetchThumbnail(token, id));
                    runOnUiThread(new Runnable() {
                        @Override public void run() {
                            if (mine != session || destroyed) {
                                if (bitmap != null) bitmap.recycle();
                                return;
                            }
                            thumbPending.remove(id);
                            if (bitmap == null) {
                                thumbMissing.add(id);
                                return;
                            }
                            Bitmap old = thumbs.put(id, bitmap);
                            if (old != null && old != bitmap) old.recycle();
                            stage.invalidate();
                        }
                    });
                }
            });
        } catch (RejectedExecutionException e) {
            thumbPending.remove(id);
        }
    }

    /** Decode a JPEG no larger than a card needs. Anything odd becomes "no poster". */
    private static Bitmap decode(byte[] data) {
        if (data == null || data.length < 4 || (data[0] & 0xff) != 0xff || (data[1] & 0xff) != 0xd8) return null;
        try {
            BitmapFactory.Options options = new BitmapFactory.Options();
            options.inJustDecodeBounds = true;
            BitmapFactory.decodeByteArray(data, 0, data.length, options);
            if (options.outWidth <= 0 || options.outHeight <= 0 || options.outWidth > 4096
                    || options.outHeight > 4096) return null;
            int sample = 1;
            // A card is 274 units wide and is drawn at up to twice that on a 1080p panel.
            while (options.outWidth / (sample * 2) >= 548) sample *= 2;
            options = new BitmapFactory.Options();
            options.inSampleSize = sample;
            options.inPreferredConfig = Bitmap.Config.RGB_565;
            return BitmapFactory.decodeByteArray(data, 0, data.length, options);
        } catch (RuntimeException | OutOfMemoryError e) {
            return null;
        }
    }

    private static String clock(long ms) {
        long s = Math.max(0, ms) / 1000;
        return s >= 3600 ? String.format(Locale.US, "%d:%02d:%02d", s / 3600, s / 60 % 60, s % 60)
                : String.format(Locale.US, "%02d:%02d", s / 60, s % 60);
    }

    private static String length(long ms) {
        long minutes = Math.max(1, (ms + 30000) / 60000);
        return minutes >= 60 ? (minutes / 60) + "h " + (minutes % 60) + "m" : minutes + "m";
    }

    private final class Stage extends View {
        final String[] labKeys = {"1", "2", "3", "4", "5", "6", "7", "8", "9", "Del", "0", "Connect"};
        final String[] tlsKeys = {"1", "2", "3", "4", "5", "6", "7", "8", "9", "0", "A", "B",
                "C", "D", "E", "F", "Del", "Next"};
        final float[] pillLeft = new float[8], pillRight = new float[8];
        Shader castFill;    // Coral into gold across the Live Cast pill, rebuilt with the bar layout.
        /** A to Z, 0 to 9, then Space, Del, Clear and Done: four rows of ten. */
        final String[] searchKeys = new String[40];
        /** Full key hash baked in by tools/build.sh, or null on a generic build. */
        final String baked = SessionStore.bakedPin();
        final int[][] palettes = {{0xff0d2f42, 0xff286071, 0xffef966c}, {0xff07192d, 0xff1a3744, 0xff94d9d0},
                {0xff23213f, 0xff716574, 0xffffc574}, {0xff081b27, 0xff234055, 0xffffd18e},
                {0xff2a1f3a, 0xffbc8371, 0xffffd38c}, {0xff0e2b3a, 0xff466071, 0xffc1d7d9}};
        final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        final Paint bitmapPaint = new Paint(Paint.FILTER_BITMAP_FLAG);
        final Typeface regular = Typeface.create("sans-serif", Typeface.NORMAL);
        final Typeface medium = Typeface.create("sans-serif-medium", Typeface.NORMAL);
        final RectF box = new RectF();
        final Rect crop = new Rect();
        final Path clip = new Path();
        final LruCache<String, Bitmap> art = new LruCache<>(24);
        final StringBuilder code = new StringBuilder();
        final StringBuilder pin = new StringBuilder();   // Uppercase hex as typed, no dashes.
        final StringBuilder query = new StringBuilder(); // Lowercase search text.
        final Runnable tick = new Runnable() {
            @Override public void run() {
                invalidate();
                postDelayed(this, 60000 - System.currentTimeMillis() % 60000);
            }
        };
        final int white = 0xfffff7e7, soft = 0xffc1d7d9, gold = 0xffffc574, ink = 0xff112733;
        Bitmap backdrop;
        CatalogClient.Catalog catalog;
        List<CatalogClient.Item> items = new ArrayList<>();   // The cards of the selected tab.
        int mode = PAIR;
        int link;           // Selected transport: index into MODES.
        int field = 1;      // TLS pairing: 0 edits the pin, 1 edits the code.
        int key;            // Focused keypad key.
        boolean strip;      // Pairing focus is on the transport strip.
        boolean custom;     // Baked build: the viewer chose to type a 12-character pin instead.
        boolean onCustom;   // Strip focus is on the Custom Pin pill.
        boolean search;     // The on-screen search is open over the catalog.
        boolean results;    // Search focus is on the result cards, not the keyboard.
        boolean searchBar;  // Focus was on the top bar when search opened.
        int skey;           // Focused search key.
        int pillsLaid;      // Pill count the top-bar layout was measured for.
        float pillSize = 17, pillPad = 24;  // Top-bar text size and padding chosen by that layout.
        boolean cast;       // The laptop is casting a window: the Live Cast pill and hero are shown.
        String castTitle = "";
        String searchKeep;  // Item focused before search opened.
        String pendingPlay; // Next episode to start once the catalog has loaded.
        int focus, top;     // Focused tile and first visible row.
        int tab;            // Selected filter tab.
        int pill, button;   // Focused top-bar pill and state-screen button.
        boolean bar;        // Focus is on the top bar.
        boolean rich;       // The server sends v2 metadata, so the filter tabs are shown.
        boolean busy, noteError;
        String note = "";
        String restoreId;
        int restoreTop = -1;

        Stage() {
            super(Main.this);
            setFocusable(true);
            setFocusableInTouchMode(true);
            setClickable(true);
            // A recreated activity picks up the transport and pin still held in memory.
            for (int i = 0; i < MODES.length; i++) if (MODES[i] == SessionStore.getMode()) link = i;
            String held = SessionStore.getPinHex();
            if (held != null && held.length() == 12 && CatalogClient.validPin(held)) {
                pin.append(held.toUpperCase(Locale.US));
                custom = baked != null;
            }
            for (int i = 0; i < 26; i++) searchKeys[i] = String.valueOf((char) ('A' + i));
            for (int i = 0; i < 10; i++) searchKeys[26 + i] = String.valueOf((char) ('0' + i));
            searchKeys[36] = "Space";
            searchKeys[37] = "Del";
            searchKeys[38] = "Clear";
            searchKeys[39] = "Done";
            resetField();
            describe();
        }

        @Override protected void onAttachedToWindow() { super.onAttachedToWindow(); tick.run(); }
        @Override protected void onDetachedFromWindow() { removeCallbacks(tick); super.onDetachedFromWindow(); }

        // ---- State ----

        boolean tls() { return link != 0; }
        /** The 12-character pin is typed: always on a generic build, only on request on a baked one. */
        boolean manual() { return tls() && (baked == null || custom); }
        /** A baked build on a TLS transport shows the Custom Pin pill beside the strip. */
        boolean offersCustom() { return tls() && baked != null; }
        String[] keys() { return manual() ? tlsKeys : labKeys; }
        int columns() { return manual() ? 6 : 3; }
        int last() { return keys().length - 1; }
        boolean complete() { return code.length() == 6 && (!manual() || pin.length() == 12); }
        /** The hex keys do nothing while the digits-only code is being typed. */
        boolean inert(int k) { return manual() && field == 1 && k >= 10 && k <= 15; }
        void resetField() { field = manual() && pin.length() < 12 ? 0 : 1; }
        int tabs() { return rich ? TABS.length : 0; }
        int pills() { return tabs() + 3 + (cast ? 1 : 0); }
        /**
         * Negative for a filter tab, 0 Search, 1 Refresh, 2 Disconnect, 3 Live Cast. The cast pill
         * sits first among the actions, right after the tabs, so the tab indexes never move.
         */
        int pillAction(int i) {
            int first = tabs();
            if (i < first) return i - first;
            if (!cast) return i - first;
            return i == first ? 3 : i - first - 1;
        }
        /** The pill that carries an action, or the first action pill if it is not shown. */
        int pillFor(int action) {
            for (int i = 0; i < pills(); i++) if (pillAction(i) == action) return i;
            return tabs();
        }
        /** The empty screen has Watch Now ahead of Refresh and Disconnect while a cast is live. */
        int buttons() { return mode == EMPTY && cast ? 3 : 2; }
        int visible() { return search ? 4 : 8; }

        String keyLabel(int k) {
            return manual() && k == last() ? (field == 0 ? "Next" : "Connect") : keys()[k];
        }

        String pillLabel(int i) {
            int action = pillAction(i);
            return action < 0 ? TABS[i] : action == 0 ? "Search" : action == 1 ? "Refresh"
                    : action == 2 ? "Disconnect" : "▶ Live Cast";
        }

        /** First 12 characters of the baked pin as the laptop prints its short pin. */
        String bakedShort() {
            String up = baked.substring(0, 12).toUpperCase(Locale.US);
            return up.substring(0, 4) + "-" + up.substring(4, 8) + "-" + up.substring(8);
        }

        void note(String text, boolean error) {
            note = text;
            noteError = error;
            describe();
        }

        /** Back to the pairing screen. The pin is kept: it belongs to the laptop, not the session. */
        void toPairing(String text, boolean error) {
            mode = PAIR;
            busy = false;
            code.setLength(0);
            key = 0;
            strip = onCustom = false;
            search = results = false;
            query.setLength(0);
            searchKeep = pendingPlay = null;
            resetField();
            catalog = null;
            items = new ArrayList<>();
            art.evictAll();
            dropThumbs();
            focus = top = tab = pill = button = 0;
            bar = rich = cast = false;
            castTitle = "";
            note(text, error);
        }

        void fail() {
            mode = ERROR;
            button = 0;
            describe();
        }

        /** Show a catalog. A quiet refresh keeps the tab, the bar focus and the focused item. */
        void show(CatalogClient.Catalog found, boolean quiet) {
            String keep = restoreId, pending = pendingPlay;
            pendingPlay = null;
            if (keep == null && focus < items.size()) keep = items.get(focus).id;
            if (!quiet) {
                search = results = false;
                query.setLength(0);
            }
            if (restoreTop >= 0) top = restoreTop;
            restoreId = null;
            restoreTop = -1;
            // The cast pill shifts the action pills, so the focused action is found again by name.
            boolean barHeld = mode == GRID && bar;
            int held = barHeld ? pillAction(pill) : 0;
            boolean wasCast = cast;
            catalog = found;
            cast = found.castActive;
            castTitle = found.castTitle.isEmpty() ? "Laptop Window" : found.castTitle;
            rich = found.schema >= 2;
            for (CatalogClient.Item item : found.items) if (!item.kind.isEmpty()) rich = true;
            if (!rich) tab = 0;
            if (!quiet) thumbMissing.clear();
            // A quiet refresh keeps the focused button unless the row of buttons itself changed.
            if (!quiet || mode != EMPTY || cast != wasCast) button = 0;
            if (found.items.isEmpty()) {
                items = found.items;
                mode = EMPTY;
                bar = search = results = false;
                describe();
                return;
            }
            mode = GRID;
            filter(keep);
            if (!quiet) bar = false;
            if (barHeld && held >= 0) pill = pillFor(held == 3 && !cast ? 1 : held);
            // A cast that is live when the library opens gets the focus: one OK starts it.
            if (!quiet && cast && !wasCast && pending == null) {
                bar = true;
                pill = pillFor(3);
            }
            if (search) {
                results = results && !items.isEmpty();
            } else if (items.isEmpty()) {
                if (!bar) pill = tab;
                bar = true;
            }
            pill = Math.max(0, Math.min(pill, pills() - 1));
            describe();
            if (pending != null) playId(pending);
        }

        /** Rebuild the visible cards for the selected tab and keep the focus on the same item. */
        void filter(String keep) {
            List<CatalogClient.Item> out = new ArrayList<>();
            if (search) {
                String needle = query.toString().trim();
                for (CatalogClient.Item item : catalog.items) if (matches(item, needle)) out.add(item);
            } else if (tab == 1) {
                // Most recently watched first, in the order the laptop lists them.
                for (String id : catalog.continueWatchingIds) {
                    for (CatalogClient.Item item : catalog.items) {
                        if (item.id.equals(id) && item.positionMs > 0) out.add(item);
                    }
                }
            } else {
                for (CatalogClient.Item item : catalog.items) {
                    if (tab == 0 || item.kind.equals(tab == 2 ? "movie" : "episode")) out.add(item);
                }
            }
            items = out;
            focus = Math.max(0, Math.min(focus, items.size() - 1));
            for (int i = 0; i < items.size(); i++) if (items.get(i).id.equals(keep)) focus = i;
            scroll();
        }

        /** Case-insensitive substring match on the title, the series and a known year. */
        boolean matches(CatalogClient.Item item, String needle) {
            return needle.isEmpty() || item.title.toLowerCase(Locale.ROOT).contains(needle)
                    || item.series.toLowerCase(Locale.ROOT).contains(needle)
                    || (item.year > 0 && String.valueOf(item.year).contains(needle));
        }

        /** Two rows of cards are visible in the library, one under the search keyboard. */
        void scroll() {
            int shown = search ? 1 : 2, rows = (items.size() + 3) / 4, row = focus / 4;
            if (row < top) top = row;
            if (row > top + shown - 1) top = row - shown + 1;
            top = Math.max(0, Math.min(top, rows - shown));
        }

        // ---- Search ----

        void openSearch() {
            searchKeep = focus < items.size() ? items.get(focus).id : null;
            searchBar = bar;
            search = true;
            results = bar = false;
            skey = 0;
            query.setLength(0);
            requery();
        }

        /** Back to the full grid of the selected tab, on the item that was focused before. */
        void closeSearch() {
            search = results = false;
            query.setLength(0);
            focus = top = 0;
            filter(searchKeep);
            searchKeep = null;
            bar = searchBar;
            if (items.isEmpty()) {
                if (!bar) pill = tab;
                bar = true;
            }
            describe();
        }

        /** From the results: back to the keyboard, or out if nothing was typed. From the keyboard: out. */
        void backFromSearch() {
            if (results && query.length() > 0) {
                results = false;
                describe();
            } else closeSearch();
        }

        /** The results follow every change to the query. */
        void requery() {
            focus = top = 0;
            filter(null);
            describe();
        }

        /** A lowercase letter, digit or space from the on-screen keys or a keyboard. */
        void searchType(char ch) {
            results = false;
            boolean padding = ch == ' ' && (query.length() == 0 || query.charAt(query.length() - 1) == ' ');
            if (!padding && query.length() < SEARCH_MAX) query.append(ch);
            requery();
        }

        void searchDelete() {
            results = false;
            if (query.length() > 0) query.setLength(query.length() - 1);
            requery();
        }

        /** Move into the result cards so OK plays the match. */
        void searchDone() {
            if (!items.isEmpty()) {
                results = true;
                focus = Math.max(0, Math.min(focus, items.size() - 1));
                scroll();
            }
            describe();
        }

        void pressSearch(int k) {
            if (k < 26) searchType((char) ('a' + k));
            else if (k < 36) searchType((char) ('0' + k - 26));
            else if (k == 36) searchType(' ');
            else if (k == 37) searchDelete();
            else if (k == 38) {
                query.setLength(0);
                results = false;
                requery();
            } else searchDone();
        }

        void describe() {
            String text;
            if (mode == PAIR) {
                text = !note.isEmpty() ? note
                        : strip ? (onCustom ? "Custom Pin " + (custom ? "on" : "off") : MODE_LABELS[link])
                        : (manual() && field == 0 ? "Enter TLS pin. " : "Enter session code. ") + keyLabel(key);
            } else if (mode == GRID && search) {
                text = results && !items.isEmpty() ? items.get(focus).title : "Search. " + searchKeys[skey];
            } else if (mode == GRID) {
                text = bar ? pillLabel(pill) : items.isEmpty() ? "No videos here" : items.get(focus).title;
            } else if (mode == EMPTY && cast) {
                text = button == 0 ? "Watch Live Cast. " + castTitle : button == 1 ? "Refresh" : "Disconnect";
            } else if (mode == EMPTY) text = "No videos in this session";
            else if (mode == ERROR) text = "Laptop unavailable";
            else text = "Loading library";
            setContentDescription(text);
            invalidate();
        }

        void setLink(int next) {
            link = Math.max(0, Math.min(next, MODES.length - 1));
            key = 0;
            if (!offersCustom()) onCustom = false;
            resetField();
            note("", false);
        }

        /** Switch a baked build between its own pin and a typed 12-character one. */
        void toggleCustom() {
            custom = !custom;
            key = 0;
            resetField();
            note("", false);
        }

        /** A digit or hex letter from the keypad or a keyboard, routed to the active field. */
        void typed(char ch) {
            if (manual() && field == 0) {
                if (pin.length() < 12) pin.append(ch);
                if (pin.length() == 12) {
                    field = 1;
                    if (inert(key)) key = 9;
                }
            } else if (ch > '9') {
                note("The pairing code uses digits only", true);
                return;
            } else {
                if (code.length() >= 6) return;
                code.append(ch);
                if (code.length() == 6) key = last();
            }
            note("", false);
        }

        void delete() {
            if (manual() && field == 1 && code.length() == 0) field = 0;
            else {
                StringBuilder target = manual() && field == 0 ? pin : code;
                if (target.length() > 0) target.setLength(target.length() - 1);
            }
            note("", false);
        }

        void submit() {
            if (manual() && pin.length() < 12) {
                field = 0;
                note("Enter all 12 pin characters", true);
            } else if (code.length() < 6) {
                field = 1;
                note("Enter all 6 digits", true);
            } else {
                connect(code.toString(), MODES[link], manual() ? pin.toString().toLowerCase(Locale.US) : null);
            }
        }

        void press(int k) {
            String label = keys()[k];
            if (label.equals("Del")) delete();
            else if (k != last()) { if (!inert(k)) typed(label.charAt(0)); }
            else if (!manual() || field == 1) submit();
            else if (pin.length() < 12) note("Enter all 12 pin characters", true);
            else {
                field = 1;
                note("", false);
            }
        }

        void play() {
            if (items.isEmpty()) return;
            CatalogClient.Item item = items.get(focus);
            launch(item, item.positionMs);
        }

        /** Start the episode the player asked for, from its beginning, and move the focus to it. */
        void playId(String id) {
            if (catalog == null || mode != GRID) return;
            for (CatalogClient.Item item : catalog.items) {
                if (!item.id.equals(id)) continue;
                for (int i = 0; i < items.size(); i++) if (items.get(i).id.equals(id)) focus = i;
                scroll();
                describe();
                launch(item, 0);
                return;
            }
        }

        /** The player gets ids and titles only. An episode also carries the one that follows it. */
        void launch(CatalogClient.Item item, long resumeMs) {
            Intent intent = new Intent(Main.this, PlayerActivity.class)
                    .putExtra("item_id", item.id).putExtra("item_title", item.title)
                    .putExtra("resume_ms", resumeMs).putExtra("has_subtitle", item.hasSubtitle);
            CatalogClient.Item next = nextEpisode(catalog, item);
            if (next != null) intent.putExtra("next_id", next.id).putExtra("next_title", next.title);
            startActivityForResult(intent, REQ_PLAY);
        }

        /** The cast player gets a display title only. The token stays in SessionStore. */
        void watchCast() {
            startActivity(new Intent(Main.this, CastActivity.class).putExtra("cast_title", castTitle));
        }

        void activate() {
            if (mode == PAIR) {
                if (strip && onCustom) toggleCustom();
                else if (strip) { strip = false; describe(); }
                else press(key);
            } else if (mode == GRID && search) {
                if (results) play(); else pressSearch(skey);
            } else if (mode == GRID && !bar) play();
            else if (mode == GRID) {
                int action = pillAction(pill);
                if (action < 0) {
                    tab = pill;
                    filter(focus < items.size() ? items.get(focus).id : null);
                    describe();
                } else if (action == 0) openSearch();
                else if (action == 1) load();
                else if (action == 3) watchCast();
                else onBackPressed();
            } else {
                // Watch Now comes first when it is offered; Refresh or Retry and Disconnect follow.
                int choice = button - (buttons() - 2);
                if (choice < 0) watchCast();
                else if (choice == 0) load();
                else onBackPressed();
            }
        }

        // ---- Input ----

        @Override public boolean onKeyDown(int k, KeyEvent event) {
            if (k == KeyEvent.KEYCODE_BACK) {
                if (event.getRepeatCount() == 0) onBackPressed();
                return true;
            }
            if (mode == LOADING || busy) return true;
            boolean first = event.getRepeatCount() == 0;
            if (mode == PAIR) {
                if (k >= KeyEvent.KEYCODE_0 && k <= KeyEvent.KEYCODE_9) {
                    typed((char) ('0' + k - KeyEvent.KEYCODE_0));
                    return true;
                }
                if (k >= KeyEvent.KEYCODE_NUMPAD_0 && k <= KeyEvent.KEYCODE_NUMPAD_9) {
                    typed((char) ('0' + k - KeyEvent.KEYCODE_NUMPAD_0));
                    return true;
                }
                if (manual() && k >= KeyEvent.KEYCODE_A && k <= KeyEvent.KEYCODE_F) {
                    typed((char) ('A' + k - KeyEvent.KEYCODE_A));
                    return true;
                }
                if (k == KeyEvent.KEYCODE_DEL) { delete(); return true; }
                if (k == KeyEvent.KEYCODE_ENTER || k == KeyEvent.KEYCODE_NUMPAD_ENTER) {
                    if (first) { if (complete() && !(strip && onCustom)) submit(); else activate(); }
                    return true;
                }
            }
            if (mode == GRID) {
                if (k == KeyEvent.KEYCODE_SEARCH || k == KeyEvent.KEYCODE_SLASH) {
                    if (first) {
                        if (!search) openSearch();
                        else { results = false; describe(); }
                    }
                    return true;
                }
                if (search) {
                    char ch = 0;
                    if (k >= KeyEvent.KEYCODE_A && k <= KeyEvent.KEYCODE_Z) ch = (char) ('a' + k - KeyEvent.KEYCODE_A);
                    else if (k >= KeyEvent.KEYCODE_0 && k <= KeyEvent.KEYCODE_9) ch = (char) ('0' + k - KeyEvent.KEYCODE_0);
                    else if (k >= KeyEvent.KEYCODE_NUMPAD_0 && k <= KeyEvent.KEYCODE_NUMPAD_9) {
                        ch = (char) ('0' + k - KeyEvent.KEYCODE_NUMPAD_0);
                    } else if (k == KeyEvent.KEYCODE_SPACE) ch = ' ';
                    if (ch != 0) { searchType(ch); return true; }
                    if (k == KeyEvent.KEYCODE_DEL) { searchDelete(); return true; }
                    // A keyboard's Enter is Done. In the results it falls through and plays.
                    if (!results && (k == KeyEvent.KEYCODE_ENTER || k == KeyEvent.KEYCODE_NUMPAD_ENTER)) {
                        if (first) searchDone();
                        return true;
                    }
                }
            }
            switch (k) {
                case KeyEvent.KEYCODE_DPAD_CENTER:
                case KeyEvent.KEYCODE_ENTER:
                case KeyEvent.KEYCODE_NUMPAD_ENTER:
                case KeyEvent.KEYCODE_BUTTON_A:
                    if (first) activate();
                    return true;
                case KeyEvent.KEYCODE_DPAD_UP: move(0, -1); return true;
                case KeyEvent.KEYCODE_DPAD_DOWN: move(0, 1); return true;
                case KeyEvent.KEYCODE_DPAD_LEFT: move(-1, 0); return true;
                case KeyEvent.KEYCODE_DPAD_RIGHT: move(1, 0); return true;
                default: return super.onKeyDown(k, event);
            }
        }

        void move(int dx, int dy) {
            if (mode == PAIR) {
                int columns = columns(), rows = keys().length / columns;
                if (strip) {
                    // The strip works like tabs: moving along it switches the transport at once.
                    // On a baked build the Custom Pin pill sits past the last transport.
                    if (dx != 0) {
                        if (onCustom) { if (dx < 0) onCustom = false; }
                        else if (dx > 0 && link == MODES.length - 1 && offersCustom()) onCustom = true;
                        else setLink(link + dx);
                    }
                    if (dy > 0) strip = onCustom = false;
                } else if (dy < 0 && key < columns) {
                    strip = true;
                } else {
                    int col = Math.max(0, Math.min(columns - 1, key % columns + dx));
                    int row = Math.max(0, Math.min(rows - 1, key / columns + dy));
                    key = row * columns + col;
                }
            } else if (mode == EMPTY || mode == ERROR) {
                button = Math.max(0, Math.min(buttons() - 1, button + dx));
            } else if (search && !results) {
                int col = skey % 10, row = skey / 10;
                if (dy > 0 && row == 3) {
                    // Below the keyboard are the matches, under roughly the same column.
                    if (!items.isEmpty()) {
                        results = true;
                        top = 0;
                        focus = Math.min(col * 4 / 10, items.size() - 1);
                    }
                } else {
                    col = Math.max(0, Math.min(9, col + dx));
                    row = Math.max(0, Math.min(3, row + dy));
                    skey = row * 10 + col;
                }
            } else if (bar) {
                pill = Math.max(0, Math.min(pills() - 1, pill + dx));
                if (dy > 0 && !items.isEmpty()) bar = false;
            } else {
                int n = items.size();
                if (dx < 0 && focus % 4 > 0) focus--;
                if (dx > 0 && focus % 4 < 3 && focus + 1 < n) focus++;
                if (dy < 0) {
                    if (focus >= 4) focus -= 4;
                    else if (search) results = false;
                    else bar = true;
                }
                if (dy > 0 && focus / 4 < (n - 1) / 4) focus = Math.min(focus + 4, n - 1);
                scroll();
            }
            describe();
        }

        @Override public boolean onTouchEvent(MotionEvent event) {
            if (event.getActionMasked() != MotionEvent.ACTION_UP || mode == LOADING || busy) return true;
            float x = event.getX() * 1280 / getWidth(), y = event.getY() * 720 / getHeight();
            if (mode == PAIR) {
                for (int i = 0; i < MODES.length; i++) {
                    stripBox(i);
                    if (box.contains(x, y)) { strip = true; onCustom = false; setLink(i); return true; }
                }
                if (offersCustom()) {
                    customBox();
                    if (box.contains(x, y)) { strip = onCustom = true; toggleCustom(); return true; }
                }
                if (manual()) for (int i = 0; i < 18; i++) {
                    if (i < 12) pinBox(i); else codeBox(i - 12);
                    if (box.contains(x, y)) { strip = false; field = i < 12 ? 0 : 1; note("", false); return true; }
                }
                for (int i = 0; i < keys().length; i++) {
                    keyBox(i);
                    if (box.contains(x, y)) { strip = false; key = i; press(i); break; }
                }
            } else if (mode == GRID) {
                for (int i = 0; i < pills(); i++) {
                    pillBox(i);
                    if (!box.contains(x, y)) continue;
                    if (search) {
                        // Any pill leaves search first. The Search pill does nothing more.
                        closeSearch();
                        if (pillAction(i) == 0) return true;
                    }
                    bar = true;
                    pill = i;
                    describe();
                    activate();
                    return true;
                }
                if (search) for (int i = 0; i < searchKeys.length; i++) {
                    searchKeyBox(i);
                    if (box.contains(x, y)) { results = false; skey = i; pressSearch(i); return true; }
                }
                for (int i = top * 4; i < Math.min(items.size(), top * 4 + visible()); i++) {
                    tileBox(i);
                    if (box.contains(x, y)) { bar = false; results = search; focus = i; describe(); play(); break; }
                }
            } else {
                for (int i = 0; i < buttons(); i++) {
                    buttonBox(i);
                    if (box.contains(x, y)) { button = i; describe(); activate(); break; }
                }
            }
            return true;
        }

        // ---- Layout ----

        void stripBox(int i) {
            float x = 375 + 180 * i;
            box.set(x, 102, x + 170, 142);
        }

        /** The small Custom Pin pill to the right of the transport strip. */
        void customBox() { box.set(921, 105, 1039, 139); }

        void keyBox(int i) {
            if (manual()) {
                float x = 327 + 106 * (i % 6), y = 420 + 62 * (i / 6);
                box.set(x, y, x + 96, y + 52);
            } else {
                float x = 408 + 158 * (i % 3), y = 382 + 66 * (i / 3);
                box.set(x, y, x + 148, y + 56);
            }
        }

        /** Twelve pin cells in three groups of four, as the companion prints XXXX-XXXX-XXXX. */
        void pinBox(int i) {
            float x = 321 + 50 * i + 22 * (i / 4);
            box.set(x, 236, x + 44, 288);
        }

        void codeBox(int i) {
            if (manual()) {
                float x = 493 + 50 * i;
                box.set(x, 326, x + 44, 378);
            } else {
                float x = 412 + 78 * i;
                box.set(x, 258, x + 66, 334);
            }
        }

        /**
         * Pills are sized to their labels and end at 1068, clear of the clock. Tabs sit apart from
         * actions. Seven pills just fit between the wordmark (396) and there; the Live Cast pill
         * makes eight, so the row steps down to a tighter size until it fits instead of overflowing.
         */
        void pillBox(int i) {
            int n = pills(), first = tabs();
            if (pillsLaid != n) {
                final float[][] steps = {{17, 24, 6, 14}, {16, 18, 4, 10}, {15, 14, 3, 8}, {14, 10, 2, 6}};
                float gap = 6, apart = 14, total = 0;
                p.setTypeface(medium);
                for (float[] step : steps) {
                    pillSize = step[0];
                    pillPad = step[1];
                    gap = step[2];
                    apart = step[3];
                    p.setTextSize(pillSize);
                    total = 0;
                    for (int j = 0; j < n; j++) {
                        total += p.measureText(pillLabel(j)) + pillPad + (j == 0 ? 0 : j == first ? apart : gap);
                    }
                    if (total <= 1068 - 396) break;
                }
                float x = Math.max(396, 1068 - total);
                for (int j = 0; j < n; j++) {
                    if (j > 0) x += j == first ? apart : gap;
                    pillLeft[j] = x;
                    x += p.measureText(pillLabel(j)) + pillPad;
                    pillRight[j] = x;
                    if (pillAction(j) == 3) castFill = new LinearGradient(pillLeft[j], 0, x, 0, 0xffef966c,
                            0xffffc574, Shader.TileMode.CLAMP);
                }
                pillsLaid = n;
            }
            box.set(pillLeft[i], 50, pillRight[i], 92);
        }

        void tileBox(int i) {
            float x = 68 + 290 * (i % 4), y = search ? 462 : 306 + 174 * (i / 4 - top);
            box.set(x, y, x + 274, y + 160);
        }

        void searchKeyBox(int i) {
            float x = 104 + 108 * (i % 10), y = 174 + 62 * (i / 10);
            box.set(x, y, x + 100, y + 54);
        }

        void buttonBox(int i) {
            float x = (buttons() == 3 ? 320 : 430) + 220 * i;
            box.set(x, 410, x + 200, 466);
        }

        // ---- Drawing ----

        void text(Canvas c, String str, float x, float y, float size, int color, boolean bold) {
            p.setStyle(Paint.Style.FILL);
            p.setColor(color);
            p.setTypeface(bold ? medium : regular);
            p.setTextSize(size);
            c.drawText(str, x, y, p);
        }

        void centered(Canvas c, String str, float x, float y, float size, int color, boolean bold) {
            p.setTextAlign(Paint.Align.CENTER);
            text(c, str, x, y, size, color, bold);
            p.setTextAlign(Paint.Align.LEFT);
        }

        String fit(String s, float width) {
            if (p.measureText(s) <= width) return s;
            int n = p.breakText(s, true, width - p.measureText("…"), null);
            if (n > 0 && Character.isHighSurrogate(s.charAt(n - 1))) n--;
            return s.substring(0, n).trim() + "…";
        }

        /** Wrap with the paint's current font. The last allowed line is ellipsized. */
        List<String> wrap(String s, float width, int lines) {
            List<String> out = new ArrayList<>();
            String rest = s.trim();
            while (!rest.isEmpty()) {
                if (out.size() == lines - 1 || p.measureText(rest) <= width) {
                    out.add(fit(rest, width));
                    break;
                }
                int n = Math.max(1, p.breakText(rest, true, width, null));
                if (n < rest.length() && Character.isHighSurrogate(rest.charAt(n - 1))) n++;
                int cut = rest.lastIndexOf(' ', n);
                if (cut <= 0) cut = n;
                out.add(rest.substring(0, cut).trim());
                rest = rest.substring(cut).trim();
            }
            return out;
        }

        /** A pill or button. Focus is warm gold with an ivory frame, as in Astra Home. */
        void control(Canvas c, String label, boolean hot, float radius, float size) {
            if (hot) box.inset(-3, -3);
            p.setStyle(Paint.Style.FILL);
            p.setColor(hot ? 0xffffd18e : 0xf21a3744);
            c.drawRoundRect(box, radius, radius, p);
            p.setStyle(Paint.Style.STROKE);
            p.setStrokeWidth(hot ? 3 : 1);
            p.setColor(hot ? white : 0x336bafbb);
            c.drawRoundRect(box, radius, radius, p);
            centered(c, label, box.centerX(), box.centerY() + size * .36f, size, hot ? ink : white, true);
        }

        void poly(Canvas c, int color, float... xy) {
            p.setStyle(Paint.Style.FILL);
            p.setColor(color);
            Path path = new Path();
            path.moveTo(xy[0], xy[1]);
            for (int i = 2; i < xy.length; i += 2) path.lineTo(xy[i], xy[i + 1]);
            path.close();
            c.drawPath(path, p);
        }

        /**
         * The Live Cast pill at rest: a soft halo and a coral-to-gold body, so it reads as the one
         * live thing in the bar. Focused, it takes the usual gold fill and ivory frame like any pill.
         */
        void livePill(Canvas c, String label) {
            p.setStyle(Paint.Style.FILL);
            p.setColor(0x33ffc574);
            c.drawRoundRect(box.left - 4, box.top - 4, box.right + 4, box.bottom + 4, 25, 25, p);
            p.setShader(castFill);
            c.drawRoundRect(box, 21, 21, p);
            p.setShader(null);
            centered(c, label, box.centerX(), box.centerY() + pillSize * .36f, pillSize, ink, true);
        }

        /** A control that is selected or unavailable rather than focused. */
        void quiet(Canvas c, String label, float radius, float size, boolean selected) {
            p.setStyle(Paint.Style.FILL);
            p.setColor(selected ? 0xf21a3744 : 0x99122c38);
            c.drawRoundRect(box, radius, radius, p);
            p.setStyle(Paint.Style.STROKE);
            p.setStrokeWidth(selected ? 2 : 1);
            p.setColor(selected ? gold : 0x226bafbb);
            c.drawRoundRect(box, radius, radius, p);
            centered(c, label, box.centerX(), box.centerY() + size * .36f, size, selected ? gold : 0x66fff7e7, true);
        }

        /** One entry cell of the pin or the code. The next empty cell of the active field glows. */
        void cell(Canvas c, StringBuilder value, int i, boolean active, float size) {
            boolean next = active && i == value.length() && !busy && !strip;
            p.setStyle(Paint.Style.FILL);
            p.setColor(i < value.length() ? 0xf21a3744 : 0xed122c38);
            c.drawRoundRect(box, 12, 12, p);
            p.setStyle(Paint.Style.STROKE);
            p.setStrokeWidth(next ? 3 : 1);
            p.setColor(next ? gold : active ? 0x886bafbb : 0x446bafbb);
            c.drawRoundRect(box, 12, 12, p);
            if (i < value.length()) {
                centered(c, value.substring(i, i + 1), box.centerX(), box.centerY() + size * .36f, size, white, true);
            }
        }

        /** A small badge in the hero row. Returns the x where the next one starts. */
        float chip(Canvas c, String label, float x, float base, boolean filled) {
            p.setTypeface(medium);
            p.setTextSize(16);
            float width = p.measureText(label) + 24;
            box.set(x, base - 21, x + width, base + 8);
            p.setStyle(filled ? Paint.Style.FILL : Paint.Style.STROKE);
            p.setStrokeWidth(1.5f);
            p.setColor(filled ? gold : 0xaac1d7d9);
            c.drawRoundRect(box, 14, 14, p);
            centered(c, label, box.centerX(), base, 16, filled ? ink : white, true);
            return x + width + 10;
        }

        @Override protected void onDraw(Canvas c) {
            c.scale(getWidth() / 1280f, getHeight() / 720f);
            if (backdrop == null) {
                backdrop = Bitmap.createBitmap(1280, 720, Bitmap.Config.ARGB_8888);
                twilight(new Canvas(backdrop));
            }
            c.drawBitmap(backdrop, 0, 0, null);
            for (int i = 0; i < 4; i++) {
                c.save();
                c.rotate(i * 90, 86, 70);
                poly(c, gold, 86, 49, 91, 69, 86, 75, 81, 69);
                c.restore();
            }
            text(c, "A S T R A  /  M E D I A", 119, 79, 25, white, true);
            p.setTextAlign(Paint.Align.RIGHT);
            text(c, DateFormat.getTimeFormat(Main.this).format(new Date()), 1212, 80, 27, white, true);
            p.setTextAlign(Paint.Align.LEFT);
            String left = "Arrows   /   Navigate         OK   /   Select", right = "Back   /   Disconnect";
            if (mode == PAIR) {
                pairing(c);
                right = "Back   /   Exit";
            } else if (mode == GRID && search) {
                catalog(c);
                left = results ? "Arrows   /   Navigate         OK   /   Play"
                        : "Arrows   /   Navigate         OK   /   Type         Down   /   Results";
                right = results && query.length() > 0 ? "Back   /   Keyboard" : "Back   /   Close search";
            } else if (mode == GRID) {
                catalog(c);
                left = "Arrows   /   Navigate         OK   /   Play";
            } else if (mode == LOADING) {
                centered(c, "Loading library…", 640, 350, 34, white, true);
                left = "";
            } else if (mode == EMPTY && cast) {
                castHero(c);
            } else {
                boolean empty = mode == EMPTY;
                centered(c, empty ? "No videos in this session" : "Laptop unavailable", 640, 318, 44, white, true);
                centered(c, empty ? "Choose MP4 files in the laptop session, then refresh."
                        : "Check that the laptop session is still running.", 640, 364, 23, soft, false);
                for (int i = 0; i < 2; i++) {
                    buttonBox(i);
                    control(c, i == 1 ? "Disconnect" : empty ? "Refresh" : "Retry", i == button, 18, 23);
                }
            }
            text(c, left, 69, 690, 19, soft, false);
            p.setTextAlign(Paint.Align.RIGHT);
            text(c, right, 1212, 690, 19, soft, false);
            p.setTextAlign(Paint.Align.LEFT);
        }

        /** No library items, but the laptop is casting: the cast is the whole screen's offer. */
        void castHero(Canvas c) {
            box.set(240, 206, 1040, 506);
            p.setStyle(Paint.Style.FILL);
            p.setColor(0xe6091c2a);
            c.drawRoundRect(box, 28, 28, p);
            p.setStyle(Paint.Style.STROKE);
            p.setStrokeWidth(1.5f);
            p.setColor(0x88ffd18e);
            c.drawRoundRect(box, 28, 28, p);
            p.setTypeface(medium);
            p.setTextSize(16);
            // chip() pads its label by 24, so this centres it on the card.
            chip(c, "LIVE CAST", 640 - (p.measureText("LIVE CAST") + 24) / 2, 262, true);
            p.setTypeface(medium);
            p.setTextSize(36);
            centered(c, fit("Watch Live Cast · " + castTitle, 730), 640, 326, 36, white, true);
            centered(c, "Streaming a window from your laptop. No downloaded videos needed.", 640, 368, 21,
                    soft, false);
            for (int i = 0; i < 3; i++) {
                buttonBox(i);
                control(c, i == 0 ? "Watch Now" : i == 1 ? "Refresh" : "Disconnect", i == button, 18, 23);
            }
        }

        void pairing(Canvas c) {
            for (int i = 0; i < MODES.length; i++) {
                stripBox(i);
                if (strip && !onCustom && i == link && !busy) control(c, MODE_LABELS[i], true, 20, 18);
                else quiet(c, MODE_LABELS[i], 20, 18, i == link);
            }
            if (offersCustom()) {
                customBox();
                if (strip && onCustom && !busy) control(c, "Custom Pin", true, 17, 15);
                else quiet(c, "Custom Pin", 17, 15, custom);
            }
            // The wide layout has the pin cells and hex keys. A baked pin keeps the simple one.
            boolean tls = manual();
            if (tls) box.set(250, 152, 1030, 620);
            else box.set(340, 152, 940, 662);
            p.setStyle(Paint.Style.FILL);
            p.setColor(0xe6091c2a);
            c.drawRoundRect(box, 28, 28, p);
            p.setStyle(Paint.Style.STROKE);
            p.setStrokeWidth(1);
            p.setColor(0x556bafbb);
            c.drawRoundRect(box, 28, 28, p);
            float noteY;
            if (tls) {
                centered(c, link == 1 ? "Astra Media · ProjectorLab" : "Astra Media · TLS test", 640, 194, 30, white, true);
                centered(c, "TLS Pin  ·  shown on the laptop as TLS SPKI Pin", 640, 224, 17,
                        field == 0 ? gold : soft, false);
                for (int i = 0; i < 12; i++) {
                    pinBox(i);
                    cell(c, pin, i, field == 0, 30);
                }
                p.setStyle(Paint.Style.FILL);
                p.setColor(0x886bafbb);
                c.drawRect(524, 261, 534, 263, p);
                c.drawRect(746, 261, 756, 263, p);
                centered(c, "Pairing Code  ·  6 digits", 640, 314, 17, field == 1 ? gold : soft, false);
                for (int i = 0; i < 6; i++) {
                    codeBox(i);
                    cell(c, code, i, field == 1, 30);
                }
                noteY = 406;
            } else {
                if (tls()) {
                    // The build already carries this laptop's key hash: only the code is typed.
                    int teal = 0xff94d9d0;
                    String label = "Laptop verified · Pin baked in (" + bakedShort() + ")";
                    centered(c, link == 1 ? "Astra Media · ProjectorLab" : "Astra Media · TLS test",
                            640, 200, 34, white, true);
                    p.setTypeface(medium);
                    p.setTextSize(17);
                    float half = p.measureText(label) / 2 + 18;
                    box.set(640 - half, 216, 640 + half, 248);
                    p.setStyle(Paint.Style.FILL);
                    p.setColor(0x2694d9d0);
                    c.drawRoundRect(box, 16, 16, p);
                    p.setStyle(Paint.Style.STROKE);
                    p.setStrokeWidth(1.5f);
                    p.setColor(teal);
                    c.drawRoundRect(box, 16, 16, p);
                    centered(c, label, 640, 238, 17, teal, true);
                } else {
                    centered(c, "Astra Media", 640, 206, 42, white, true);
                    centered(c, "Enter the 6-digit session code shown on your laptop", 640, 239, 21, soft, false);
                }
                for (int i = 0; i < 6; i++) {
                    codeBox(i);
                    cell(c, code, i, true, 46);
                }
                noteY = 366;
            }
            if (!note.isEmpty()) centered(c, note, 640, noteY, 20, noteError ? 0xffef966c : gold, true);
            for (int i = 0; i < keys().length; i++) {
                String label = keyLabel(i);
                float size = label.length() > 1 ? (tls ? 19 : 22) : 27;
                keyBox(i);
                if (inert(i) && !(i == key && !strip && !busy)) quiet(c, label, 16, size, false);
                else control(c, label, i == key && !strip && !busy, 16, size);
            }
        }

        void catalog(Canvas c) {
            for (int i = 0; i < pills(); i++) {
                pillBox(i);
                boolean hot = bar && pill == i;
                if (!hot && pillAction(i) == 3) livePill(c, pillLabel(i));
                else if (!hot && (search ? pillAction(i) == 0 : rich && i == tab)) quiet(c, pillLabel(i), 21, pillSize, true);
                else control(c, pillLabel(i), hot, 21, pillSize);
            }
            if (search) {
                searchPanel(c);
                return;
            }
            if (items.isEmpty()) {
                centered(c, tab == 1 ? "Nothing to continue yet" : "No " + TABS[tab].toLowerCase(Locale.US) + " here",
                        640, 360, 40, white, true);
                centered(c, tab == 1 ? "Start a video and it will wait for you here."
                        : "Pick another tab to see the rest of the library.", 640, 402, 22, soft, false);
                return;
            }
            CatalogClient.Item hero = items.get(focus);
            p.setTypeface(medium);
            p.setTextSize(50);
            List<String> lines = wrap(hero.title, 1040, 2);
            float y = 178;
            for (String line : lines) {
                text(c, line, 66, y, 50, white, true);
                y += 58;
            }
            float base = y - 16, x = 68;
            if (hero.positionMs > 0) x = chip(c, "Resume · " + clock(hero.positionMs), x, base, true);
            if (hero.kind.equals("movie")) x = chip(c, "MOVIE", x, base, false);
            else if (hero.kind.equals("episode") && (hero.season > 0 || hero.episode > 0)) {
                x = chip(c, String.format(Locale.US, "S%02d · E%02d", hero.season, hero.episode), x, base, false);
            } else if (hero.kind.equals("episode")) x = chip(c, "TV", x, base, false);
            if (hero.hasSubtitle) x = chip(c, "CC", x, base, false);
            StringBuilder meta = new StringBuilder();
            if (!hero.series.isEmpty() && !hero.series.equals(hero.title)) meta.append(hero.series).append("  ·  ");
            if (hero.year > 0) meta.append(hero.year).append("  ·  ");
            if (hero.durationMs > 0) meta.append(length(hero.durationMs)).append("  ·  ");
            meta.append("Item ").append(focus + 1).append(" of ").append(items.size());
            p.setTypeface(regular);
            p.setTextSize(22);
            text(c, fit(meta.toString(), 1200 - x), x == 68 ? 69 : x + 4, base, 22, soft, false);
            for (int i = top * 4; i < Math.min(items.size(), top * 4 + 8); i++) tile(c, i);
            int rows = (items.size() + 3) / 4;
            if (rows > 2) {
                p.setStyle(Paint.Style.FILL);
                p.setColor(0x336bafbb);
                c.drawRoundRect(1228, 306, 1232, 640, 2, 2, p);
                float span = 334f / rows;
                p.setColor(gold);
                c.drawRoundRect(1228, 306 + span * top, 1232, 306 + span * (top + 2), 2, 2, p);
            }
        }

        /** Query bar, on-screen keyboard and one row of live results. */
        void searchPanel(Canvas c) {
            int n = items.size();
            box.set(104, 104, 1176, 160);
            p.setStyle(Paint.Style.FILL);
            p.setColor(0xe6091c2a);
            c.drawRoundRect(box, 22, 22, p);
            p.setStyle(Paint.Style.STROKE);
            p.setStrokeWidth(results ? 1 : 2);
            p.setColor(results ? 0x556bafbb : gold);
            c.drawRoundRect(box, 22, 22, p);
            p.setStrokeWidth(3);
            p.setColor(soft);
            c.drawCircle(136, 130, 9, p);
            c.drawLine(143, 137, 151, 145, p);
            String count = query.length() == 0 ? n + (n == 1 ? " title" : " titles")
                    : n == 0 ? "No matches" : n + (n == 1 ? " match" : " matches");
            p.setTextAlign(Paint.Align.RIGHT);
            text(c, count, 1152, 140, 21, gold, true);
            p.setTextAlign(Paint.Align.LEFT);
            float caret = 166;
            if (query.length() == 0) {
                text(c, "Search titles, shows, year…", 176, 141, 25, 0x99c1d7d9, false);
            } else {
                String shown = query.toString();
                text(c, shown, 166, 141, 27, white, true);
                caret += p.measureText(shown) + 3;
            }
            if (!results) {
                p.setStyle(Paint.Style.FILL);
                p.setColor(gold);
                c.drawRect(caret, 117, caret + 3, 147, p);
            }
            for (int i = 0; i < searchKeys.length; i++) {
                String label = searchKeys[i];
                searchKeyBox(i);
                control(c, label, !results && i == skey, 14, label.length() > 1 ? 20 : 27);
            }
            if (n == 0) {
                centered(c, "No matches for “" + query.toString().trim() + "”", 640, 536, 30, white, true);
                centered(c, "Try fewer letters, a show name or a year.", 640, 574, 21, soft, false);
                return;
            }
            for (int i = top * 4; i < Math.min(n, top * 4 + 4); i++) tile(c, i);
            int rows = (n + 3) / 4;
            if (rows > 1) {
                p.setStyle(Paint.Style.FILL);
                p.setColor(0x336bafbb);
                c.drawRoundRect(1228, 462, 1232, 622, 2, 2, p);
                float span = 160f / rows;
                p.setColor(gold);
                c.drawRoundRect(1228, 462 + span * top, 1232, 462 + span * (top + 1), 2, 2, p);
            }
        }

        void tile(Canvas c, int i) {
            CatalogClient.Item item = items.get(i);
            boolean hot = i == focus && !bar && (!search || results);
            tileBox(i);
            if (hot) box.inset(-4, -4);
            p.setStyle(Paint.Style.FILL);
            p.setColor(hot ? 0xffffd18e : 0xf21a3744);
            c.drawRoundRect(box, 18, 18, p);
            // The laptop's poster when it has arrived, the procedural card until then or without one.
            Bitmap poster = null;
            if (item.hasThumb) {
                poster = thumbs.get(item.id);
                if (poster == null) requestThumb(item.id);
            }
            Bitmap picture = poster;
            if (picture == null) {
                picture = art.get(item.id);
                if (picture == null) {
                    picture = cover(item.id);
                    art.put(item.id, picture);
                }
            }
            float shown = hot ? 106 : 98;
            c.save();
            clip.rewind();
            clip.addRoundRect(box, 18, 18, Path.Direction.CW);
            c.clipPath(clip);
            c.clipRect(box.left, box.top, box.right, box.top + shown);
            float x0 = box.left, y0 = box.top, x1 = box.right, y1 = box.bottom;
            box.bottom = y0 + box.width() * 106 / 274;
            if (poster != null) {
                // Centre-crop to the card's shape instead of stretching a 16:9 frame.
                int bw = poster.getWidth(), bh = poster.getHeight();
                int sw = bw, sh = Math.round(bw * box.height() / box.width());
                if (sh > bh) {
                    sh = bh;
                    sw = Math.min(bw, Math.round(bh * box.width() / box.height()));
                }
                crop.set((bw - sw) / 2, (bh - sh) / 2, (bw - sw) / 2 + sw, (bh - sh) / 2 + sh);
                c.drawBitmap(poster, crop, box, bitmapPaint);
            } else {
                c.drawBitmap(picture, null, box, bitmapPaint);
            }
            box.set(x0, y0, x1, y1);
            if (item.positionMs > 0 && item.durationMs > 0) {
                float from = x0 + 14, to = x1 - 14, barY = y0 + shown - 11;
                p.setStyle(Paint.Style.FILL);
                p.setColor(0xcc091c2a);
                c.drawRoundRect(from, barY, to, barY + 5, 2.5f, 2.5f, p);
                p.setColor(gold);
                float done = Math.max(.03f, Math.min(1f, item.positionMs / (float) item.durationMs));
                c.drawRoundRect(from, barY, from + (to - from) * done, barY + 5, 2.5f, 2.5f, p);
            }
            c.restore();
            p.setStyle(Paint.Style.STROKE);
            p.setStrokeWidth(hot ? 4 : 1);
            p.setColor(hot ? white : 0x336bafbb);
            c.drawRoundRect(box, 18, 18, p);
            p.setTypeface(medium);
            p.setTextSize(19);
            float x = box.left + (hot ? 20 : 16), y = box.top + (hot ? 132 : 124);
            for (String line : wrap(item.title, 242, 2)) {
                text(c, line, x, y, 19, hot ? ink : white, true);
                y += 24;
            }
        }

        /** Procedural cinema card: a dusk gradient, a sun, ridgelines and a projector beam. */
        Bitmap cover(String id) {
            Random r = new Random(Long.parseUnsignedLong(id.substring(0, 16), 16));
            Bitmap bitmap = Bitmap.createBitmap(548, 212, Bitmap.Config.RGB_565);
            Canvas c = new Canvas(bitmap);
            c.scale(2, 2);
            int[] tone = palettes[r.nextInt(palettes.length)];
            float w = 274, h = 106;
            Paint q = new Paint(Paint.ANTI_ALIAS_FLAG);
            q.setShader(new LinearGradient(0, 0, r.nextBoolean() ? 0 : w * .5f, h,
                    new int[]{tone[0], tone[1], tone[0]}, new float[]{0, .55f + r.nextFloat() * .25f, 1},
                    Shader.TileMode.CLAMP));
            c.drawRect(0, 0, w, h, q);
            q.setShader(null);
            for (int i = 0; i < 14; i++) {
                q.setColor(0x88ffedd6);
                c.drawCircle(r.nextInt(274), r.nextInt(46), .5f + r.nextFloat(), q);
            }
            float sunX = 50 + r.nextInt(174), sunY = 34 + r.nextInt(30), radius = 16 + r.nextInt(16);
            q.setShader(new RadialGradient(sunX, sunY, radius * 2.6f, tone[2] & 0x66ffffff, tone[2] & 0x00ffffff,
                    Shader.TileMode.CLAMP));
            c.drawRect(0, 0, w, h, q);
            q.setShader(null);
            q.setColor(tone[2]);
            c.drawCircle(sunX, sunY, radius, q);
            q.setColor(tone[1] & 0x88ffffff);
            for (int i = 0; i < 3; i++) c.drawRect(sunX - radius, sunY + 4 + i * 7, sunX + radius, sunY + 6 + i * 7, q);
            Path beam = new Path();
            boolean fromLeft = r.nextBoolean();
            float origin = fromLeft ? -6 : w + 6, far = fromLeft ? w : 0;
            beam.moveTo(origin, h - 8 - r.nextInt(30));
            beam.lineTo(far, r.nextInt(30));
            beam.lineTo(far, 44 + r.nextInt(40));
            beam.close();
            q.setColor(0x1effedd6);
            c.drawPath(beam, q);
            for (int layer = 0; layer < 2; layer++) {
                Path ridge = new Path();
                float base = 70 + layer * 16;
                ridge.moveTo(0, h);
                ridge.lineTo(0, base + r.nextInt(14));
                for (float x = 20 + r.nextInt(30); x < w; x += 28 + r.nextInt(52))
                    ridge.lineTo(x, base - 18 + r.nextInt(30));
                ridge.lineTo(w, base + r.nextInt(14));
                ridge.lineTo(w, h);
                ridge.close();
                q.setColor(layer == 0 ? blend(tone[0], tone[1], .45f) : blend(tone[0], 0xff04141e, .45f));
                c.drawPath(ridge, q);
            }
            return bitmap;
        }

        int blend(int a, int b, float t) {
            return Color.rgb((int) (Color.red(a) + (Color.red(b) - Color.red(a)) * t),
                    (int) (Color.green(a) + (Color.green(b) - Color.green(a)) * t),
                    (int) (Color.blue(a) + (Color.blue(b) - Color.blue(a)) * t));
        }

        void twilight(Canvas c) {
            p.setStyle(Paint.Style.FILL);
            p.setShader(new LinearGradient(0, 0, 0, 720, new int[]{0xff07192d, 0xff123a4d, 0xff1a3744,
                    0xff091c2a, 0xff071620}, new float[]{0, .30f, .46f, .74f, 1}, Shader.TileMode.CLAMP));
            c.drawPaint(p);
            p.setShader(new RadialGradient(1010, 250, 420, 0x55ffb56c, 0x00f0b37f, Shader.TileMode.CLAMP));
            c.drawPaint(p);
            p.setShader(null);
            Random r = new Random(35);
            for (int i = 0; i < 150; i++) {
                p.setColor(0x88ffedd6);
                c.drawCircle(r.nextInt(1280), r.nextInt(250), .4f + r.nextFloat() * 1.1f, p);
            }
            poly(c, 0x66234055, 0, 330, 180, 262, 330, 300, 520, 214, 700, 296, 860, 250, 1040, 310, 1280, 236,
                    1280, 720, 0, 720);
            poly(c, 0xaa0d2c39, 0, 372, 240, 322, 470, 356, 690, 304, 930, 362, 1130, 318, 1280, 350, 1280, 720,
                    0, 720);
            p.setShader(new LinearGradient(0, 300, 0, 720, 0x00071620, 0xe6071620, Shader.TileMode.CLAMP));
            c.drawRect(0, 300, 1280, 720, p);
            p.setShader(null);
        }
    }
}
