package local.astra.screen;

import android.app.Activity;
import android.content.Intent;
import android.graphics.*;
import android.os.Bundle;
import android.text.format.DateFormat;
import android.view.*;
import android.widget.Toast;
import java.util.*;

/**
 * M1 couch library. Every title is a bundled fictional fixture and every poster is drawn here.
 * Nothing is read from storage or the network, so Play always lands on the recovery overlay.
 */
public final class MediaLibrary extends Activity {
    private static final String[] TABS = {"All", "Continue", "Movies", "TV Shows", "Watchlist"};
    private static final String MEDIA = "local.astra.media", FORMAT = "720p · H.264";
    private static final int WHITE = 0xfffff7e7, SOFT = 0xffc1d7d9, TEAL = 0xff94d9d0,
            GOLD = 0xffffd18e, AMBER = 0xffffc574, INK = 0xff112733, PANEL = 0xf21a3744,
            LINE = 0x556bafbb, DEEP = 0xff091c2a;
    private static final int TAB = 0, CARD = 1, EMPTY = 2, DETAIL = 3, RECOVER = 4;

    private static final class Item {
        final String title, series, synopsis;
        final int season, episode, year, minutes, progress, motif;
        final int[] tint;

        Item(String title, String series, int season, int episode, int year, int minutes,
             int progress, int motif, int[] tint, String synopsis) {
            this.title = title; this.series = series; this.season = season; this.episode = episode;
            this.year = year; this.minutes = minutes; this.progress = progress; this.motif = motif;
            this.tint = tint; this.synopsis = synopsis;
        }

        String tag() {
            return series == null ? "MOVIE" : String.format(Locale.US, "S%02d · E%02d", season, episode);
        }
    }

    private static Item movie(String title, int year, int minutes, int progress, int motif,
                              int[] tint, String synopsis) {
        return new Item(title, null, 0, 0, year, minutes, progress, motif, tint, synopsis);
    }

    private static Item show(String series, String name, int season, int episode, int year,
                             int minutes, int progress, int motif, int[] tint, String synopsis) {
        return new Item(series + ": " + name, series, season, episode, year, minutes, progress,
                motif, tint, synopsis);
    }

    /** Tints are sky top, sky bottom, accent and foreground. Six motifs, two palettes each. */
    private static final Item[] ITEMS = {
        movie("The Lanternkeeper of Halloway Sound", 2021, 112, 34, 0,
                new int[]{0xff07192d, 0xffef966c, 0xffffd38c, 0xff0d2c39},
                "A retired ferry pilot takes the last keeper’s post on a fog-bound inlet and finds the "
                + "lamp has been answering a second light across the water for forty years. Finding "
                + "who tends it means rowing out past the charts."),
        show("Tidewater Station", "Low Water", 1, 1, 2022, 48, 0, 2,
                new int[]{0xff0b2431, 0xff286071, 0xffffc574, 0xff071620},
                "A new tide-gauge technician arrives at a research pier the sea is slowly taking "
                + "back. On her first night the instruments log a tide that never reached the shore."),
        movie("A Remarkably Long Night at the Observatory on Kestrel Ridge and What Came After",
                2019, 127, 0, 1, new int[]{0xff07192d, 0xff23465d, 0xff94d9d0, 0xfffff7e7},
                "Four strangers are snowed in at a mountain observatory on the night a comet is due. "
                + "By morning they have argued, cooked, repaired a telescope drive with a bicycle "
                + "chain and agreed on almost nothing except the sky."),
        show("Paper Meridians", "The Map That Would Not Stay Folded (Part One)", 2, 4, 2023, 52, 18, 4,
                new int[]{0xff1c2550, 0xffbc8371, 0xfffff7e7, 0xff2a2440},
                "The survey team opens a chart that shows a valley nobody has walked. Odile wants "
                + "to burn it, Marek wants to follow it, and the mule has already chosen a direction."),
        movie("Saltwind", 2023, 96, 0, 4,
                new int[]{0xff07192d, 0xff286071, 0xffffd38c, 0xff0e2b3a},
                "Two siblings inherit a land yacht and a debt, then race both across a dry lakebed "
                + "to a buyer who may not exist. A quiet road film with very loud sails."),
        show("Tidewater Station", "The Lamp Room", 1, 2, 2022, 46, 0, 2,
                new int[]{0xff0d2c39, 0xff5fa89e, 0xfffff7e7, 0xff07192d},
                "A storm cuts the pier off from the mainland. The crew pass the hours in the old "
                + "lamp room, where the station log has entries dated a week from now."),
        movie("Prism Season", 2018, 104, 0, 3,
                new int[]{0xff071620, 0xff1a3744, 0xfffff7e7, 0xff94d9d0},
                "A glassmaker’s apprentice is asked to copy a window nobody alive has seen in "
                + "colour. Each failed pane teaches her something the master would not say aloud."),
        show("Paper Meridians", "True North", 2, 5, 2023, 50, 0, 1,
                new int[]{0xff10102e, 0xff4a2f5e, 0xffffd18e, 0xfffff7e7},
                "With the compass spinning, the team navigates by a star list written in the "
                + "margin of the folded map. Someone has been correcting it in fresh ink."),
        movie("The Last Ferry to Morrow", 2022, 118, 0, 0,
                new int[]{0xff2a1b3d, 0xffd9727a, 0xffffe2b0, 0xff1a1230},
                "On the final crossing before the route closes, a deckhand, a cellist and a woman "
                + "carrying a sealed crate each decide what they are leaving on the far shore."),
        show("Ferrow Signal", "Static Bloom", 1, 3, 2020, 44, 0, 3,
                new int[]{0xff1a1024, 0xff3a2440, 0xffffd18e, 0xffef966c},
                "The night-shift operator at a hilltop relay hears a pattern in the interference. "
                + "It repeats every eleven minutes and it is slowly getting closer to a voice."),
        movie("Low Orbit Lullaby", 2020, 101, 62, 5,
                new int[]{0xff0a1430, 0xff394e60, 0xffffd18e, 0xff94d9d0},
                "A lone maintenance engineer on an ageing relay platform records bedtime stories "
                + "for a daughter one light-second away while the station drifts off its schedule."),
        show("Ferrow Signal", "The Quiet Channel", 3, 1, 2022, 47, 0, 5,
                new int[]{0xff23101c, 0xff71424a, 0xffffc574, 0xfffff7e7},
                "Two years on, the relay is automated and the hill is empty. Then the one channel "
                + "that was never assigned starts carrying the old operator’s call sign."),
    };

    private final boolean[] watch = new boolean[ITEMS.length];
    private int[] shown = new int[0];
    private int tab, focus, scroll, zone = 1, modal, item, btn, ubtn, ebtn;
    private String status;
    private boolean checking;
    private Shelf shelf;

    @Override protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        if (saved != null) {
            tab = saved.getInt("tab");
            focus = saved.getInt("focus");
            scroll = saved.getInt("scroll");
            zone = saved.getInt("zone", 1);
            modal = saved.getInt("modal");
            item = Math.max(0, Math.min(saved.getInt("item"), ITEMS.length - 1));
            btn = saved.getInt("btn");
            ubtn = saved.getInt("ubtn");
            ebtn = saved.getInt("ebtn");
            boolean[] kept = saved.getBooleanArray("watch");
            if (kept != null && kept.length == watch.length) System.arraycopy(kept, 0, watch, 0, kept.length);
        }
        refilter();
        shelf = new Shelf();
        setContentView(shelf);
        shelf.requestFocus();
    }

    @Override protected void onSaveInstanceState(Bundle state) {
        state.putInt("tab", tab);
        state.putInt("focus", focus);
        state.putInt("scroll", scroll);
        state.putInt("zone", zone);
        state.putInt("modal", modal);
        state.putInt("item", item);
        state.putInt("btn", btn);
        state.putInt("ubtn", ubtn);
        state.putInt("ebtn", ebtn);
        state.putBooleanArray("watch", watch);
        super.onSaveInstanceState(state);
    }

    @Override public void onWindowFocusChanged(boolean focused) {
        super.onWindowFocusChanged(focused);
        if (focused) getWindow().getDecorView().setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_FULLSCREEN | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION |
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN |
                View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION | View.SYSTEM_UI_FLAG_LAYOUT_STABLE);
    }

    @Override public void onBackPressed() {
        if (modal == 2) leaveRecovery();
        else if (modal == 1) closeDetail();
        else { finish(); return; }
        shelf.changed();
    }

    private void open(Intent intent) {
        try {
            startActivity(intent);
        } catch (android.content.ActivityNotFoundException | SecurityException e) {
            Toast.makeText(this, "Unavailable on this projector", Toast.LENGTH_SHORT).show();
        }
    }

    private void openFiles() {
        open(new Intent(Intent.ACTION_MAIN).setClassName("com.hisilicon.explorer",
                "com.hisilicon.explorer.activity.MainExplorerActivity"));
    }

    private void openHdmi() {
        open(new Intent(Intent.ACTION_MAIN).setClassName("com.softwinner.awsource",
                "com.softwinner.awsource.MainActivity"));
    }

    private void openMedia() {
        Intent intent = getPackageManager().getLaunchIntentForPackage(MEDIA);
        if (intent == null) intent = getPackageManager().getLeanbackLaunchIntentForPackage(MEDIA);
        if (intent == null) Toast.makeText(this, "Astra Media is not installed", Toast.LENGTH_SHORT).show();
        else open(intent);
    }

    private String clock() { return DateFormat.getTimeFormat(this).format(new Date()); }

    private static String runtime(int minutes) {
        return minutes < 60 ? minutes + "m" : String.format(Locale.US, "%dh %02dm", minutes / 60, minutes % 60);
    }

    private static String resume(Item it) {
        return it.progress + "% watched   ·   " + runtime(it.minutes * (100 - it.progress) / 100) + " left";
    }

    private static int clamp(int value, int low, int high) { return Math.max(low, Math.min(value, high)); }

    /** Rebuilds the visible list, then keeps the focused tile inside the two visible rows. */
    private void refilter() {
        int[] next = new int[ITEMS.length];
        int n = 0;
        for (int i = 0; i < ITEMS.length; i++) {
            Item it = ITEMS[i];
            if (tab == 0 || tab == 1 && it.progress > 0 || tab == 2 && it.series == null
                    || tab == 3 && it.series != null || tab == 4 && watch[i]) next[n++] = i;
        }
        shown = Arrays.copyOf(next, n);
        focus = clamp(focus, 0, Math.max(0, n - 1));
        reveal();
    }

    private void reveal() {
        int row = focus / 4, rows = (shown.length + 3) / 4;
        if (row < scroll) scroll = row;
        if (row > scroll + 1) scroll = row - 1;
        scroll = clamp(scroll, 0, Math.max(0, rows - 2));
    }

    private void setTab(int next) {
        tab = next;
        focus = scroll = ebtn = 0;
        refilter();
        if (shelf != null) shelf.pos = scroll;
    }

    private void openDetail() {
        item = shown[focus];
        modal = 1;
        btn = 0;
    }

    /** The list is rebuilt here, so a title removed from Watchlist leaves once the modal closes. */
    private void closeDetail() {
        modal = 0;
        refilter();
    }

    private void leaveRecovery() {
        shelf.removeCallbacks(shelf.recheck);
        status = null;
        checking = false;
        modal = 1;
    }

    private void detailAction(int i) {
        if (i == 0) {
            modal = 2;
            ubtn = 0;
            status = null;
        } else if (i == 1) watch[item] ^= true;
        else closeDetail();
    }

    private void recoverAction(int i) {
        switch (i) {
            case 0:
                // M1 holds no network permission, so there is nothing to probe yet.
                checking = true;
                status = "Checking for the laptop…";
                shelf.removeCallbacks(shelf.recheck);
                shelf.postDelayed(shelf.recheck, 900);
                break;
            case 1: openMedia(); break;
            case 2: openFiles(); break;
            case 3: openHdmi(); break;
            default: leaveRecovery();
        }
    }

    private void emptyAction(int i) {
        if (i == 0) { setTab(0); zone = 1; }
        else if (i == 1) openFiles();
        else openHdmi();
    }

    private final class Shelf extends View {
        final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        final Paint bp = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
        final Typeface regular = Typeface.create("sans-serif", Typeface.NORMAL);
        final Typeface medium = Typeface.create("sans-serif-medium", Typeface.NORMAL);
        final RectF box = new RectF(), tmp = new RectF();
        final Rect heroCrop = new Rect(0, 37, 548, 271);
        final Path path = new Path();
        final Bitmap[] posters = new Bitmap[ITEMS.length];
        final RectF[] hitBox = new RectF[32];
        final int[] hitCode = new int[32];
        final Shader scrim = new LinearGradient(0, 46, 0, 154, 0x00061019, 0xf0061019, Shader.TileMode.CLAMP);
        final Shader fade = new LinearGradient(772, 0, 1020, 0, DEEP, 0x00091c2a, Shader.TileMode.CLAMP);
        final Runnable tick = new Runnable() {
            @Override public void run() {
                invalidate();
                postDelayed(this, 60000 - System.currentTimeMillis() % 60000);
            }
        };
        final Runnable recheck = new Runnable() {
            @Override public void run() {
                checking = false;
                status = "Still not reachable   ·   checked " + clock();
                invalidate();
            }
        };
        Bitmap backdrop;
        int hits;
        float pos = scroll;

        Shelf() {
            super(MediaLibrary.this);
            for (int i = 0; i < hitBox.length; i++) hitBox[i] = new RectF();
            setFocusable(true);
            setFocusableInTouchMode(true);
            changed();
        }

        @Override protected void onAttachedToWindow() { super.onAttachedToWindow(); tick.run(); }

        @Override protected void onDetachedFromWindow() {
            removeCallbacks(tick);
            removeCallbacks(recheck);
            super.onDetachedFromWindow();
        }

        void changed() {
            String say;
            if (modal == 2) say = "Laptop unavailable";
            else if (modal == 1) say = ITEMS[item].title;
            else if (zone == 0) say = TABS[tab] + " tab";
            else if (shown.length == 0) say = "Watchlist is empty";
            else say = ITEMS[shown[focus]].title;
            setContentDescription(say);
            invalidate();
        }

        @Override public boolean onKeyDown(int key, KeyEvent event) {
            boolean first = event.getRepeatCount() == 0;
            if (key == KeyEvent.KEYCODE_BACK || key == KeyEvent.KEYCODE_ESCAPE) {
                if (first) onBackPressed();
                return true;
            }
            int dx = key == KeyEvent.KEYCODE_DPAD_LEFT ? -1 : key == KeyEvent.KEYCODE_DPAD_RIGHT ? 1 : 0;
            int dy = key == KeyEvent.KEYCODE_DPAD_UP ? -1 : key == KeyEvent.KEYCODE_DPAD_DOWN ? 1 : 0;
            boolean ok = key == KeyEvent.KEYCODE_DPAD_CENTER || key == KeyEvent.KEYCODE_ENTER
                    || key == KeyEvent.KEYCODE_NUMPAD_ENTER || key == KeyEvent.KEYCODE_BUTTON_A;
            if (!ok && dx == 0 && dy == 0) return super.onKeyDown(key, event);
            if (ok && !first) return true;
            if (modal == 2) {
                ubtn = clamp(ubtn + dx, 0, 4);
                if (ok) recoverAction(ubtn);
            } else if (modal == 1) {
                btn = clamp(btn + dx, 0, 2);
                if (ok) detailAction(btn);
            } else if (zone == 0) {
                int next = clamp(tab + dx, 0, TABS.length - 1);
                if (next != tab) setTab(next);
                if (dy > 0 || ok) zone = 1;
            } else if (shown.length == 0) {
                ebtn = clamp(ebtn + dx, 0, 2);
                if (dy < 0) zone = 0;
                if (ok) emptyAction(ebtn);
            } else {
                int n = shown.length, i = focus;
                if (dx < 0 && i % 4 > 0) i--;
                if (dx > 0 && i % 4 < 3 && i + 1 < n) i++;
                if (dy < 0) { if (i < 4) zone = 0; else i -= 4; }
                if (dy > 0) { if (i + 4 < n) i += 4; else if (i / 4 < (n - 1) / 4) i = n - 1; }
                focus = i;
                reveal();
                if (ok) openDetail();
            }
            changed();
            return true;
        }

        @Override public boolean onTouchEvent(MotionEvent event) {
            if (event.getActionMasked() != MotionEvent.ACTION_UP) return true;
            float x = event.getX() * 1280 / getWidth(), y = event.getY() * 720 / getHeight();
            for (int h = hits - 1; h >= 0; h--) {
                if (!hitBox[h].contains(x, y)) continue;
                int kind = hitCode[h] / 100, i = hitCode[h] % 100;
                if (kind == TAB) { zone = 0; if (i != tab) setTab(i); }
                else if (kind == CARD) { zone = 1; focus = i; reveal(); openDetail(); }
                else if (kind == EMPTY) { zone = 1; ebtn = i; emptyAction(i); }
                else if (kind == DETAIL) { btn = i; detailAction(i); }
                else { ubtn = i; recoverAction(i); }
                changed();
                break;
            }
            return true;
        }

        void hit(RectF r, int kind, int i) {
            if (hits == hitBox.length) return;
            hitBox[hits].set(r);
            hitCode[hits++] = kind * 100 + i;
        }

        void font(float size, boolean bold) {
            p.setTypeface(bold ? medium : regular);
            p.setTextSize(size);
        }

        void text(Canvas c, String str, float x, float y, float size, int color, boolean bold) {
            p.setStyle(Paint.Style.FILL);
            p.setColor(color);
            font(size, bold);
            c.drawText(str, x, y, p);
        }

        void centred(Canvas c, String str, float x, float y, float size, int color, boolean bold) {
            p.setTextAlign(Paint.Align.CENTER);
            text(c, str, x, y, size, color, bold);
            p.setTextAlign(Paint.Align.LEFT);
        }

        String clip(String str, float width) {
            if (p.measureText(str) <= width) return str;
            int n = p.breakText(str, true, width - p.measureText("…"), null);
            return str.substring(0, n).trim() + "…";
        }

        /** Word wrap at the given size. The last permitted line is ellipsized. */
        ArrayList<String> wrap(String str, float size, boolean bold, float width, int max) {
            font(size, bold);
            ArrayList<String> out = new ArrayList<>();
            String[] words = str.split(" ");
            String line = "";
            for (int w = 0; w < words.length; w++) {
                String next = line.isEmpty() ? words[w] : line + " " + words[w];
                if (p.measureText(next) <= width) { line = next; continue; }
                if (out.size() == max - 1) {
                    StringBuilder rest = new StringBuilder(next);
                    for (int r = w + 1; r < words.length; r++) rest.append(' ').append(words[r]);
                    out.add(clip(rest.toString(), width));
                    return out;
                }
                if (!line.isEmpty()) out.add(line);
                line = words[w];
            }
            if (!line.isEmpty()) out.add(clip(line, width));
            return out;
        }

        void fill(Canvas c, RectF r, float radius, int color) {
            p.setStyle(Paint.Style.FILL);
            p.setColor(color);
            c.drawRoundRect(r, radius, radius, p);
        }

        void stroke(Canvas c, RectF r, float radius, int color, float width) {
            p.setStyle(Paint.Style.STROKE);
            p.setStrokeWidth(width);
            p.setColor(color);
            c.drawRoundRect(r, radius, radius, p);
        }

        float pill(Canvas c, String str, float x, float top, boolean solid) {
            font(15, true);
            float w = p.measureText(str) + 22;
            tmp.set(x, top, x + w, top + 26);
            fill(c, tmp, 13, solid ? GOLD : 0x66091c2a);
            if (!solid) stroke(c, tmp, 13, 0x806bafbb, 1.2f);
            text(c, str, x + 11, top + 18.5f, 15, solid ? INK : SOFT, true);
            return x + w + 8;
        }

        void badges(Canvas c, Item it, float x, float top) {
            x = pill(c, it.tag(), x, top, true);
            x = pill(c, String.valueOf(it.year), x, top, false);
            x = pill(c, runtime(it.minutes), x, top, false);
            pill(c, FORMAT, x, top, false);
        }

        void bar(Canvas c, float l, float t, float r, float b, int progress) {
            tmp.set(l, t, r, b);
            fill(c, tmp, (b - t) / 2, 0x55fff7e7);
            tmp.right = l + (r - l) * progress / 100f;
            fill(c, tmp, (b - t) / 2, AMBER);
        }

        void button(Canvas c, String str, float l, float t, float w, float h, float size,
                    boolean hot, boolean live, int kind, int i) {
            tmp.set(l, t, l + w, t + h);
            if (live) hit(tmp, kind, i);
            if (hot) tmp.inset(-3, -3);
            fill(c, tmp, h / 2, hot ? GOLD : PANEL);
            stroke(c, tmp, h / 2, hot ? WHITE : LINE, hot ? 3 : 1);
            centred(c, str, tmp.centerX(), tmp.centerY() + size * .36f, size, hot ? INK : WHITE, true);
        }

        /** A centred row of buttons. hot is -1 when the row does not hold focus. */
        void row(Canvas c, String[] labels, int hot, float cx, float top, float h, float size,
                 boolean live, int kind) {
            font(size, true);
            float[] w = new float[labels.length];
            float total = 14 * (labels.length - 1);
            for (int i = 0; i < labels.length; i++) total += w[i] = p.measureText(labels[i]) + 44;
            float x = cx - total / 2;
            for (int i = 0; i < labels.length; i++) {
                button(c, labels[i], x, top, w[i], h, size, i == hot, live, kind, i);
                x += w[i] + 14;
            }
        }

        @Override protected void onDraw(Canvas c) {
            c.scale(getWidth() / 1280f, getHeight() / 720f);
            hits = 0;
            if (backdrop == null) {
                backdrop = Bitmap.createBitmap(1280, 720, Bitmap.Config.ARGB_8888);
                night(new Canvas(backdrop));
            }
            c.drawBitmap(backdrop, 0, 0, null);
            header(c);
            if (shown.length == 0) vacant(c);
            else {
                hero(c, shown[focus]);
                grid(c);
            }
            footer(c);
            if (modal > 0) detail(c);
            if (modal == 2) recovery(c);
        }

        void header(Canvas c) {
            p.setStyle(Paint.Style.FILL);
            for (int i = 0; i < 4; i++) {
                c.save(); c.rotate(i * 90, 86, 70);
                poly(c, AMBER, 86, 49, 91, 69, 86, 75, 81, 69); c.restore();
            }
            float x = 119;
            text(c, "A S T R A", x, 79, 25, WHITE, true);
            x += p.measureText("A S T R A") + 16;
            text(c, "/", x, 78, 22, 0x99c1d7d9, false);
            x += p.measureText("/") + 16;
            text(c, "LIBRARY", x, 78, 21, TEAL, true);
            x += p.measureText("LIBRARY") + 34;
            for (int i = 0; i < TABS.length; i++) {
                font(19, true);
                float w = p.measureText(TABS[i]) + 34;
                box.set(x, 51, x + w, 91);
                if (modal == 0) hit(box, TAB, i);
                boolean on = i == tab, hot = on && zone == 0;
                if (hot) box.inset(-2, -2);
                if (on) {
                    fill(c, box, 21, hot ? GOLD : PANEL);
                    stroke(c, box, 21, hot ? WHITE : AMBER, hot ? 3 : 1.6f);
                }
                centred(c, TABS[i], box.centerX(), 78, 19, hot ? INK : on ? WHITE : SOFT, true);
                x += w + 8;
            }
            p.setTextAlign(Paint.Align.RIGHT);
            text(c, clock(), 1212, 80, 27, WHITE, true);
            p.setTextAlign(Paint.Align.LEFT);
        }

        void hero(Canvas c, int id) {
            Item it = ITEMS[id];
            box.set(68, 112, 1212, 300);
            fill(c, box, 20, DEEP);
            path.reset();
            path.addRoundRect(box, 20, 20, Path.Direction.CW);
            c.save();
            c.clipPath(path);
            tmp.set(772, 112, 1212, 300);
            c.drawBitmap(poster(id), heroCrop, tmp, bp);
            p.setStyle(Paint.Style.FILL);
            p.setShader(fade);
            c.drawRect(tmp, p);
            p.setShader(null);
            c.restore();
            stroke(c, box, 20, 0x336bafbb, 1);
            float y = 154;
            ArrayList<String> lines = wrap(it.title, 34, true, 650, 2);
            for (String line : lines) { text(c, line, 96, y, 34, WHITE, true); y += 40; }
            badges(c, it, 96, y - 26);
            y += 26;
            for (String line : wrap(it.synopsis, 19, false, 644, lines.size() > 1 && it.progress > 0 ? 1 : 2)) {
                text(c, line, 96, y, 19, SOFT, false);
                y += 25;
            }
            if (it.progress > 0) {
                bar(c, 96, 277, 376, 283, it.progress);
                text(c, resume(it), 392, 286, 16, AMBER, true);
            }
        }

        void grid(Canvas c) {
            if (Math.abs(pos - scroll) > .004f) {
                pos += (scroll - pos) * .24f;
                postInvalidateOnAnimation();
            } else pos = scroll;
            int rows = (shown.length + 3) / 4;
            boolean lit = zone == 1;
            c.save();
            c.clipRect(40, 302, 1240, 653);
            for (int pass = 0; pass < 2; pass++) {
                // The focused card is drawn last so its frame sits over its neighbours.
                for (int i = 0; i < shown.length; i++) {
                    boolean hot = lit && i == focus;
                    if (hot != (pass == 1)) continue;
                    float x = 68 + 290 * (i % 4), y = 316 + 170 * (i / 4 - pos);
                    if (y > 660 || y < 140) continue;
                    tmp.set(x, y, x + 274, y + 154);
                    if (modal == 0 && tmp.intersect(40, 302, 1240, 653)) hit(tmp, CARD, i);
                    card(c, shown[i], x, y, hot);
                }
            }
            c.restore();
            if (rows > 2) {
                tmp.set(1226, 316, 1230, 640);
                fill(c, tmp, 2, 0x226bafbb);
                float h = 324f * 2 / rows, top = 316 + (324 - h) * pos / (rows - 2);
                tmp.set(1226, top, 1230, top + h);
                fill(c, tmp, 2, 0x99c1d7d9);
            }
        }

        void card(Canvas c, int id, float x, float y, boolean hot) {
            Item it = ITEMS[id];
            c.save();
            c.translate(x, y);
            if (hot) c.scale(1.045f, 1.045f, 137, 77);
            box.set(0, 0, 274, 154);
            path.reset();
            path.addRoundRect(box, 16, 16, Path.Direction.CW);
            c.save();
            c.clipPath(path);
            c.drawBitmap(poster(id), null, box, bp);
            p.setStyle(Paint.Style.FILL);
            p.setShader(scrim);
            c.drawRect(box, p);
            p.setShader(null);
            c.restore();
            font(13, true);
            String tag = it.tag();
            tmp.set(12, 12, 12 + p.measureText(tag) + 18, 34);
            fill(c, tmp, 11, 0xd9091c2a);
            text(c, tag, 21, 28, 13, it.series == null ? TEAL : GOLD, true);
            if (watch[id]) {
                p.setColor(GOLD);
                poly(c, GOLD, 246, 12, 262, 12, 262, 34, 254, 27, 246, 34);
            }
            ArrayList<String> lines = wrap(it.title, 17, true, 250, 2);
            float base = (it.progress > 0 ? 131 : 138) - 21 * (lines.size() - 1);
            for (String line : lines) { text(c, line, 12, base, 17, WHITE, true); base += 21; }
            if (it.progress > 0) bar(c, 12, 141, 262, 146, it.progress);
            if (hot) {
                box.set(-6, -6, 280, 160);
                stroke(c, box, 21, 0x59ffd18e, 9);
                box.set(-2, -2, 276, 156);
                stroke(c, box, 18, GOLD, 4);
                box.set(-6.5f, -6.5f, 280.5f, 160.5f);
                stroke(c, box, 22, WHITE, 2.5f);
            } else {
                stroke(c, box, 16, 0x336bafbb, 1);
            }
            c.restore();
        }

        void vacant(Canvas c) {
            box.set(290, 142, 990, 592);
            p.setStyle(Paint.Style.FILL);
            p.setShader(new LinearGradient(0, 142, 0, 592, 0xf21f4352, 0xf20d2533, Shader.TileMode.CLAMP));
            c.drawRoundRect(box, 26, 26, p);
            p.setShader(null);
            stroke(c, box, 26, LINE, 1.2f);
            p.setStrokeJoin(Paint.Join.ROUND);
            p.setStrokeWidth(3);
            poly(c, TEAL, 626, 186, 654, 186, 654, 234, 640, 222, 626, 234);
            p.setStyle(Paint.Style.FILL);
            for (int i = 0; i < 4; i++) {
                c.save(); c.rotate(i * 90, 676, 184);
                poly(c, AMBER, 676, 172, 679, 183, 676, 186, 673, 183); c.restore();
            }
            centred(c, "Your Watchlist is empty", 640, 298, 38, WHITE, true);
            centred(c, "Nothing is saved yet. Open any title and choose Add to Watchlist,", 640, 344, 20, SOFT, false);
            centred(c, "or pick another way to watch tonight.", 640, 372, 20, SOFT, false);
            row(c, new String[]{"Browse All", "Open Files", "Watch via HDMI"}, zone == 1 ? ebtn : -1,
                    640, 426, 54, 21, modal == 0, EMPTY);
            centred(c, "Left · Right   /   Choose         Up   /   Tabs", 640, 544, 17, 0x99c1d7d9, false);
        }

        void footer(Canvas c) {
            String keys = zone == 0 ? "Left · Right   /   Switch tab         Down   /   Browse"
                    : shown.length == 0 ? "OK   /   Select" : "Arrows   /   Navigate         OK   /   Details";
            text(c, keys + "         Back   /   Astra Home", 69, 687, 19, SOFT, false);
            if (shown.length == 0) return;
            p.setTextAlign(Paint.Align.RIGHT);
            text(c, "Row " + (focus / 4 + 1) + " / " + (shown.length + 3) / 4 + "     ·     "
                    + shown.length + (shown.length == 1 ? " title" : " titles"), 1212, 687, 19, SOFT, false);
            p.setTextAlign(Paint.Align.LEFT);
        }

        void detail(Canvas c) {
            Item it = ITEMS[item];
            c.drawColor(0xd904141e);
            box.set(120, 60, 1160, 660);
            fill(c, box, 24, 0xff0d2533);
            stroke(c, box, 24, LINE, 1.2f);
            box.set(152, 92, 492, 283);
            path.reset();
            path.addRoundRect(box, 16, 16, Path.Direction.CW);
            c.save();
            c.clipPath(path);
            c.drawBitmap(poster(item), null, box, bp);
            c.restore();
            stroke(c, box, 16, 0x336bafbb, 1);
            float y = 322;
            if (it.progress > 0) {
                text(c, "CONTINUE WATCHING", 152, y, 14, TEAL, true);
                bar(c, 152, y + 14, 492, y + 21, it.progress);
                text(c, resume(it), 152, y + 48, 17, AMBER, true);
                y += 86;
            }
            p.setStyle(Paint.Style.FILL);
            p.setColor(watch[item] ? GOLD : 0x66c1d7d9);
            c.drawCircle(158, y - 6, 5, p);
            text(c, watch[item] ? "On your Watchlist" : "Not on your Watchlist", 174, y, 17,
                    watch[item] ? GOLD : SOFT, false);
            text(c, "Sample title from the bundled M1 catalogue", 152, y + 30, 15, 0x99c1d7d9, false);
            y = 126;
            for (String line : wrap(it.title, 32, true, 604, Integer.MAX_VALUE)) {
                text(c, line, 524, y, 32, WHITE, true);
                y += 40;
            }
            badges(c, it, 524, y - 24);
            y += 36;
            for (String line : wrap(it.synopsis, 19, false, 604, Integer.MAX_VALUE)) {
                text(c, line, 524, y, 19, SOFT, false);
                y += 27;
            }
            row(c, new String[]{it.progress > 0 ? "Resume" : "Play",
                    watch[item] ? "Remove from Watchlist" : "Add to Watchlist", "Back"},
                    modal == 1 ? btn : -1, 640, 580, 52, 21, modal == 1, DETAIL);
        }

        void recovery(Canvas c) {
            Item it = ITEMS[item];
            c.drawColor(0xe804141e);
            box.set(170, 138, 1110, 582);
            fill(c, box, 26, 0xff10293a);
            stroke(c, box, 26, 0x99ffc574, 1.6f);
            p.setStyle(Paint.Style.STROKE);
            p.setStrokeWidth(3);
            p.setStrokeCap(Paint.Cap.ROUND);
            p.setColor(TEAL);
            c.drawRoundRect(616, 176, 664, 208, 4, 4, p);
            c.drawLine(604, 216, 676, 216, p);
            p.setColor(AMBER);
            c.drawLine(612, 224, 668, 168, p);
            centred(c, "Laptop unavailable", 640, 280, 40, WHITE, true);
            font(20, false);
            String name = clip(it.title, 330);
            float y = 322;
            for (String line : wrap("Astra could not reach the laptop media session, so “" + name
                    + "” cannot start yet. Wake the laptop and start a session, then retry, "
                    + "or choose another way to watch.", 20, false, 800, 3)) {
                centred(c, line, 640, y, 20, SOFT, false);
                y += 28;
            }
            centred(c, status == null ? "Status   ·   laptop not reachable" : status, 640, 436, 18,
                    checking ? TEAL : AMBER, true);
            row(c, new String[]{"Retry", "Open Astra Media", "Open Files", "Watch via HDMI", "Back"},
                    ubtn, 640, 476, 52, 19, true, RECOVER);
        }

        void poly(Canvas c, int color, float... xy) {
            p.setColor(color);
            Path shape = new Path();
            shape.moveTo(xy[0], xy[1]);
            for (int i = 2; i < xy.length; i += 2) shape.lineTo(xy[i], xy[i + 1]);
            shape.close();
            c.drawPath(shape, p);
        }

        void night(Canvas c) {
            p.setStyle(Paint.Style.FILL);
            p.setShader(new LinearGradient(0, 0, 0, 720, new int[]{0xff07192d, 0xff0f3040, 0xff091c2a, 0xff071620},
                    new float[]{0, .34f, .7f, 1}, Shader.TileMode.CLAMP));
            c.drawPaint(p);
            p.setShader(new RadialGradient(1080, -60, 560, 0x40ffb56c, 0x00f0b37f, Shader.TileMode.CLAMP));
            c.drawPaint(p);
            p.setShader(null);
            Random r = new Random(78);
            p.setColor(0x80ffedd6);
            for (int i = 0; i < 110; i++) c.drawCircle(r.nextInt(1280), r.nextInt(720), .4f + r.nextFloat(), p);
        }

        Bitmap poster(int id) {
            if (posters[id] == null) {
                posters[id] = Bitmap.createBitmap(548, 308, Bitmap.Config.ARGB_8888);
                Canvas c = new Canvas(posters[id]);
                c.scale(2, 2);
                paint(c, ITEMS[id], new Random(977 * id + 13));
            }
            return posters[id];
        }

        int mix(int a, int b, float t) {
            return Color.rgb(Math.round(Color.red(a) + (Color.red(b) - Color.red(a)) * t),
                    Math.round(Color.green(a) + (Color.green(b) - Color.green(a)) * t),
                    Math.round(Color.blue(a) + (Color.blue(b) - Color.blue(a)) * t));
        }

        void stars(Canvas c, Random r, int count, int floor) {
            p.setStyle(Paint.Style.FILL);
            p.setColor(0xa6fff7e7);
            for (int i = 0; i < count; i++) c.drawCircle(r.nextInt(274), r.nextInt(floor), .4f + r.nextFloat() * .9f, p);
        }

        void wave(Canvas c, int color, float base, float height, float period, float phase) {
            Path shape = new Path();
            shape.moveTo(0, 154);
            for (int x = 0; x <= 276; x += 6) shape.lineTo(x, base + height * (float) Math.sin(x / period + phase));
            shape.lineTo(276, 154);
            shape.close();
            p.setStyle(Paint.Style.FILL);
            p.setColor(color);
            c.drawPath(shape, p);
        }

        /** Poster art in a 274 by 154 frame. The seed moves each motif so no two posters match. */
        void paint(Canvas c, Item it, Random r) {
            int[] k = it.tint;
            int clear = k[2] & 0x00ffffff;
            p.setStyle(Paint.Style.FILL);
            p.setStrokeCap(Paint.Cap.ROUND);
            p.setStrokeJoin(Paint.Join.ROUND);
            p.setShader(new LinearGradient(0, 0, 0, 154, k[0], k[1], Shader.TileMode.CLAMP));
            c.drawRect(0, 0, 274, 154, p);
            p.setShader(null);
            switch (it.motif) {
                case 0: { // sun behind two ridges
                    float sx = 150 + r.nextInt(70);
                    stars(c, r, 26, 60);
                    p.setShader(new RadialGradient(sx, 84, 96, clear | 0x99000000, clear, Shader.TileMode.CLAMP));
                    c.drawRect(0, 0, 274, 154, p);
                    p.setShader(null);
                    p.setColor(k[2]);
                    c.drawCircle(sx, 82, 31, p);
                    p.setColor(mix(k[1], k[2], .25f));
                    for (int i = 0; i < 4; i++) c.drawRect(sx - 34, 86 + i * 8, sx + 34, 88 + i * 8.7f, p);
                    float d = r.nextInt(24) - 12;
                    poly(c, mix(k[3], k[1], .45f), 0, 118, 52 + d, 80, 88 + d, 100, 131 + d, 64, 180 + d, 104,
                            226 + d, 86, 274, 110, 274, 154, 0, 154);
                    poly(c, k[3], 0, 134, 60 - d, 110, 112 - d, 130, 170 - d, 106, 230 - d, 132, 274, 118,
                            274, 154, 0, 154);
                    break;
                }
                case 1: { // constellation over a dark rise
                    stars(c, r, 70, 150);
                    float[] xy = new float[12];
                    for (int i = 0; i < 6; i++) {
                        xy[2 * i] = 34 + i * 40 + r.nextInt(18);
                        xy[2 * i + 1] = 30 + r.nextInt(68);
                    }
                    p.setStyle(Paint.Style.STROKE);
                    p.setStrokeWidth(1.4f);
                    p.setColor(k[2]);
                    for (int i = 0; i < 5; i++) c.drawLine(xy[2 * i], xy[2 * i + 1], xy[2 * i + 2], xy[2 * i + 3], p);
                    c.drawLine(xy[4], xy[5], xy[4] + 22, xy[5] + 40, p);
                    p.setStyle(Paint.Style.FILL);
                    for (int i = 0; i < 6; i++) {
                        p.setColor(k[3]);
                        c.drawCircle(xy[2 * i], xy[2 * i + 1], i == 3 ? 4.6f : 3, p);
                    }
                    c.drawCircle(xy[4] + 22, xy[5] + 40, 2.6f, p);
                    for (int i = 0; i < 4; i++) {
                        c.save(); c.rotate(i * 90, xy[6], xy[7]);
                        poly(c, k[2], xy[6], xy[7] - 13, xy[6] + 2.6f, xy[7] - 2.6f, xy[6] - 2.6f, xy[7] - 2.6f);
                        c.restore();
                    }
                    wave(c, mix(k[0], 0xff000000, .35f), 138, 6, 58, r.nextFloat() * 6);
                    break;
                }
                case 2: { // rings rising from a ruled horizon
                    float cx = 96 + r.nextInt(84);
                    stars(c, r, 22, 70);
                    p.setStyle(Paint.Style.STROKE);
                    p.setStrokeWidth(2.2f);
                    for (int i = 5; i >= 1; i--) {
                        p.setColor(clear | (0xff - i * 36) << 24);
                        c.drawArc(cx - i * 19, 100 - i * 19, cx + i * 19, 100 + i * 19, 180, 180, false, p);
                    }
                    p.setStyle(Paint.Style.FILL);
                    p.setColor(k[2]);
                    c.drawArc(cx - 12, 88, cx + 12, 112, 180, 180, true, p);
                    p.setColor(k[3]);
                    c.drawRect(0, 100, 274, 154, p);
                    p.setStyle(Paint.Style.STROKE);
                    p.setStrokeWidth(1);
                    p.setColor(clear | 0x59000000);
                    for (int i = -3; i <= 9; i++) c.drawLine(cx, 100, cx + (i - 3) * 62, 154, p);
                    for (int i = 1; i < 6; i++) c.drawLine(0, 100 + i * i * 2.2f, 274, 100 + i * i * 2.2f, p);
                    break;
                }
                case 3: { // prism splitting a single beam
                    float cx = 112 + r.nextInt(40);
                    stars(c, r, 34, 150);
                    int[] rays = {0xffffc574, 0xffef966c, 0xfffff7e7, 0xff94d9d0, 0xff6bafbb};
                    p.setStyle(Paint.Style.STROKE);
                    p.setStrokeWidth(3);
                    for (int i = 0; i < rays.length; i++) {
                        p.setColor(rays[i]);
                        c.drawLine(cx + 16, 78, 274, 50 + i * 15, p);
                    }
                    p.setColor(k[2]);
                    p.setStrokeWidth(2);
                    c.drawLine(0, 104, cx - 18, 80, p);
                    p.setStyle(Paint.Style.FILL);
                    poly(c, mix(k[0], k[3], .22f), cx, 30, cx - 48, 116, cx + 48, 116);
                    p.setStyle(Paint.Style.STROKE);
                    p.setStrokeWidth(3);
                    poly(c, k[3], cx, 30, cx - 48, 116, cx + 48, 116);
                    break;
                }
                case 4: { // crescent over rolling dunes
                    float mx = 60 + r.nextInt(160);
                    stars(c, r, 40, 80);
                    p.setColor(k[2]);
                    c.drawCircle(mx, 44, 19, p);
                    p.setColor(mix(k[0], k[1], .22f));
                    c.drawCircle(mx + 9, 39, 17, p);
                    float ph = r.nextFloat() * 6;
                    wave(c, mix(k[3], k[1], .55f), 100, 9, 44, ph);
                    wave(c, mix(k[3], k[1], .28f), 116, 8, 36, ph + 2);
                    wave(c, k[3], 132, 7, 52, ph + 4);
                    break;
                }
                default: { // ringed world
                    float cx = 104 + r.nextInt(64);
                    stars(c, r, 60, 154);
                    c.save();
                    c.rotate(-16 - r.nextInt(10), cx, 80);
                    p.setStyle(Paint.Style.STROKE);
                    p.setStrokeWidth(2.4f);
                    p.setColor(k[3]);
                    c.drawArc(cx - 82, 64, cx + 82, 96, 180, 180, false, p);
                    p.setStyle(Paint.Style.FILL);
                    p.setShader(new RadialGradient(cx - 12, 68, 52, k[2], mix(k[2], k[0], .7f), Shader.TileMode.CLAMP));
                    c.drawCircle(cx, 80, 34, p);
                    p.setShader(null);
                    p.setStyle(Paint.Style.STROKE);
                    p.setColor(k[3]);
                    c.drawArc(cx - 82, 64, cx + 82, 96, 0, 180, false, p);
                    p.setStrokeWidth(1.2f);
                    p.setColor(k[3] & 0x00ffffff | 0x80000000);
                    c.drawOval(cx - 100, 58, cx + 100, 102, p);
                    p.setStyle(Paint.Style.FILL);
                    p.setColor(k[3]);
                    c.drawCircle(cx + 100, 80, 4, p);
                    c.restore();
                    break;
                }
            }
            p.setStyle(Paint.Style.FILL);
        }
    }
}
