package local.astra.screen;

import android.app.Activity;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.os.Bundle;
import android.view.KeyEvent;
import android.view.View;
import android.view.WindowManager;

/** Static reference images. No projector properties or picture settings are changed. */
public class Patterns extends Activity {
    private static final String[] NAMES = {"Focus & alignment", "Grayscale", "Color bars"};
    private static final int[] COLORS = {
        Color.WHITE, Color.YELLOW, Color.CYAN, Color.GREEN, Color.MAGENTA, Color.RED, Color.BLUE
    };
    private static final int MINT = 0xff88efd7;
    private int page;
    private boolean labels = true;
    private Chart chart;

    @Override protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        if (saved != null) {
            page = saved.getInt("page");
            labels = saved.getBoolean("labels", true);
        }
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN);
        chart = new Chart();
        setContentView(chart);
    }

    @Override protected void onSaveInstanceState(Bundle state) {
        state.putInt("page", page);
        state.putBoolean("labels", labels);
        super.onSaveInstanceState(state);
    }

    @Override public void onWindowFocusChanged(boolean focused) {
        super.onWindowFocusChanged(focused);
        if (focused) {
            getWindow().getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                    | View.SYSTEM_UI_FLAG_FULLSCREEN | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION);
        }
    }

    @Override public boolean onKeyDown(int code, KeyEvent event) {
        switch (code) {
            case KeyEvent.KEYCODE_DPAD_LEFT:
            case KeyEvent.KEYCODE_DPAD_RIGHT:
                if (event.getRepeatCount() == 0) {
                    int delta = code == KeyEvent.KEYCODE_DPAD_LEFT ? -1 : 1;
                    page = (page + delta + NAMES.length) % NAMES.length;
                }
                break;
            case KeyEvent.KEYCODE_DPAD_CENTER:
            case KeyEvent.KEYCODE_ENTER:
            case KeyEvent.KEYCODE_NUMPAD_ENTER:
                if (event.getRepeatCount() == 0) labels = !labels;
                break;
            default:
                return super.onKeyDown(code, event);
        }
        chart.invalidate();
        return true;
    }

    private final class Chart extends View {
        private final Paint ink = new Paint();
        private final Paint text = new Paint(Paint.ANTI_ALIAS_FLAG);

        Chart() {
            super(Patterns.this);
            text.setTextAlign(Paint.Align.CENTER);
            text.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        }

        @Override protected void onDraw(Canvas c) {
            c.drawColor(Color.BLACK);
            c.save();
            c.scale(getWidth() / 1280f, getHeight() / 720f);
            if (page == 0) geometry(c);
            else bars(c);
            if (labels) caption(c);
            c.restore();
        }

        private void geometry(Canvas c) {
            ink.setColor(0xff909090);
            for (int x = 80; x < 1280; x += 80) c.drawRect(x, 0, x + 1, 720, ink);
            for (int y = 80; y < 720; y += 80) c.drawRect(0, y, 1280, y + 1, ink);
            ink.setColor(Color.WHITE);
            ink.setStyle(Paint.Style.STROKE);
            ink.setStrokeWidth(2);
            c.drawRect(1, 1, 1279, 719, ink);
            c.drawRect(32, 18, 1248, 702, ink);
            ink.setAntiAlias(true);
            c.drawCircle(640, 360, 320, ink);
            c.drawCircle(640, 360, 240, ink);
            c.drawCircle(640, 360, 160, ink);
            ink.setAntiAlias(false);
            ink.setStyle(Paint.Style.FILL);
            c.drawRect(0, 359, 1280, 361, ink);
            c.drawRect(639, 0, 641, 720, ink);
            for (int x = 0; x < 1280; x += 40) {
                int length = x % 80 == 0 ? 14 : 7;
                c.drawRect(x - 1, 0, x + 1, length, ink);
                c.drawRect(x - 1, 720 - length, x + 1, 720, ink);
            }
            target(c, 112, 112);
            target(c, 1168, 112);
            target(c, 112, 608);
            target(c, 1168, 608);
            target(c, 640, 360);
        }

        private void target(Canvas c, int x, int y) {
            c.save();
            c.translate(x, y);
            ink.setColor(Color.BLACK);
            c.drawRect(-62, -62, 62, 62, ink);
            ink.setColor(Color.WHITE);
            // Opposed gratings at one, two and three pixels on the native 720p panel.
            for (int side = 0; side < 4; side++) {
                int width = side % 3 + 1;
                for (int i = 4; i < 52; i += 2 * width) c.drawRect(i, 4, i + width, 52, ink);
                c.rotate(90);
            }
            ink.setStyle(Paint.Style.STROKE);
            ink.setStrokeWidth(2);
            c.drawRect(-60, -60, 60, 60, ink);
            ink.setStyle(Paint.Style.FILL);
            c.restore();
        }

        private void bars(Canvas c) {
            int count = page == 1 ? 11 : COLORS.length;
            for (int i = 0; i < count; i++) {
                int value = Math.round(i * 255f / (count - 1));
                ink.setColor(page == 1 ? Color.rgb(value, value, value) : COLORS[i]);
                int left = 1280 * i / count;
                int right = 1280 * (i + 1) / count;
                c.drawRect(left, 0, right, 720, ink);
                if (labels && page == 1) {
                    text.setTextSize(22);
                    text.setColor(value < 140 ? Color.WHITE : Color.BLACK);
                    c.drawText((10 * i) + "%", (left + right) / 2f, 90, text);
                }
            }
        }

        private void caption(Canvas c) {
            ink.setColor(0xff0a1820);
            c.drawRoundRect(281, 588, 999, 676, 15, 15, ink);
            text.setTextSize(24);
            text.setColor(MINT);
            c.drawText((page + 1) + " / 3     " + NAMES[page], 640, 623, text);
            text.setTextSize(20);
            text.setColor(Color.WHITE);
            c.drawText("Left / Right   Change pattern       OK   Hide labels       Back   Exit", 640, 655, text);
        }
    }
}
