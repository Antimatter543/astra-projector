package local.astra.screen;

import android.app.Activity;
import android.content.Intent;
import android.content.pm.ResolveInfo;
import android.graphics.*;
import android.graphics.drawable.Drawable;
import android.os.Bundle;
import android.provider.Settings;
import android.text.format.DateFormat;
import android.view.*;
import android.widget.Toast;
import java.util.*;

/** A normal, escapable activity. Home always belongs to the stock projector. */
public final class Main extends Activity {
    private Deck deck;

    @Override public void onCreate(Bundle saved) {
        super.onCreate(saved);
        deck = new Deck();
        setContentView(deck);
        deck.requestFocus();
    }

    @Override public void onWindowFocusChanged(boolean focus) {
        super.onWindowFocusChanged(focus);
        if (focus) getWindow().getDecorView().setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_FULLSCREEN | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION |
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN |
                View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION | View.SYSTEM_UI_FLAG_LAYOUT_STABLE);
    }

    @Override public void onBackPressed() {
        if (deck.apps) deck.select(false, 3);
        else super.onBackPressed();
    }

    private void open(Intent intent) {
        try {
            startActivity(intent);
        } catch (android.content.ActivityNotFoundException | SecurityException e) {
            Toast.makeText(this, "Unavailable on this projector", Toast.LENGTH_SHORT).show();
        }
    }

    private static Intent component(String pkg, String suffix) {
        return new Intent(Intent.ACTION_MAIN).setClassName(pkg, pkg + suffix);
    }

    private final class Deck extends View {
        final String[] names = {"Library", "HDMI", "Files", "Apps", "Test patterns",
                "Projector", "Sound", "Bluetooth", "Astra Settings"};
        final String[] title = {"Your library", "Watch via HDMI", "Browse files", "Your apps",
                "Tune the picture", "Projector settings", "Sound settings", "Bluetooth", "Android settings"};
        final String[] detail = {"Browse movies and shows from the couch.",
                "Open the input selector for your connected player.",
                "Open a USB drive or the projector’s storage.", "Choose a player or another installed app.",
                "Check focus, alignment and contrast on the big screen.",
                "Adjust projection, picture mode and keystone.",
                "Open Android’s display and sound controls.", "Connect a speaker, headphones or remote.",
                "Open the Astra shortcut to Android system settings."};
        final Intent[] actions = {new Intent(Main.this, MediaLibrary.class),
                component("com.softwinner.awsource", ".MainActivity"),
                component("com.hisilicon.explorer", ".activity.MainExplorerActivity"), null,
                new Intent(Main.this, Patterns.class),
                component("com.htc.luminaos", ".activity.settings.MainSettingActivity"),
                new Intent(Settings.ACTION_SOUND_SETTINGS), new Intent(Settings.ACTION_BLUETOOTH_SETTINGS),
                component("local.astra.settings", ".Main")};
        final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        final Typeface regular = Typeface.create("sans-serif", Typeface.NORMAL);
        final Typeface medium = Typeface.create("sans-serif-medium", Typeface.NORMAL);
        final ArrayList<ResolveInfo> entries = new ArrayList<>();
        final RectF box = new RectF();
        final Runnable tick = new Runnable() {
            @Override public void run() {
                invalidate();
                postDelayed(this, 60000 - System.currentTimeMillis() % 60000);
            }
        };
        Bitmap backdrop;
        int focus;
        boolean apps;

        Deck() {
            super(Main.this);
            setFocusable(true);
            setFocusableInTouchMode(true);
            setClickable(true);
            select(false, 0);
        }

        @Override protected void onAttachedToWindow() { super.onAttachedToWindow(); tick.run(); }
        @Override protected void onDetachedFromWindow() { removeCallbacks(tick); super.onDetachedFromWindow(); }

        String label(int i) {
            if (!apps) return names[i];
            String name = entries.get(i).loadLabel(getPackageManager()).toString();
            return name.replaceAll("[\\p{Cntrl}]", " ").trim();
        }

        void select(boolean grid, int index) {
            apps = grid;
            focus = index;
            setContentDescription(label(focus));
            invalidate();
        }

        void showApps() {
            // Limit the grid to media and document tools. Factory and update menus stay out.
            Set<String> allowed = new HashSet<>(Arrays.asList("com.google.android.youtube.tv",
                    "com.android.music", "com.hisilicon.explorer", "com.mobisystems.office",
                    "org.videolan.vlc", "org.xbmc.kodi", "org.jellyfin.androidtv",
                    "com.plexapp.android", "org.mozilla.firefox", "org.schabi.newpipe",
                    "com.android.documentsui", "org.jellyfin.mobile", "com.brouken.player",
                    "local.astra.media"));
            entries.clear();
            for (String category : new String[]{Intent.CATEGORY_LEANBACK_LAUNCHER, Intent.CATEGORY_LAUNCHER}) {
                Intent intent = new Intent(Intent.ACTION_MAIN).addCategory(category);
                for (ResolveInfo entry : getPackageManager().queryIntentActivities(intent, 0)) {
                    if (entry.activityInfo.exported && allowed.remove(entry.activityInfo.packageName)) entries.add(entry);
                }
            }
            if (entries.isEmpty()) Toast.makeText(Main.this, "No supported apps found", Toast.LENGTH_SHORT).show();
            else select(true, 0);
        }

        @Override public boolean performClick() {
            super.performClick();
            if (apps) {
                ResolveInfo e = entries.get(focus);
                open(new Intent(Intent.ACTION_MAIN).setClassName(e.activityInfo.packageName, e.activityInfo.name));
            } else if (focus == 3) showApps();
            else if (focus == 0) open(library());
            else if (focus == 5) open(projector());
            else open(actions[focus]);
            return true;
        }

        /** Astra Media player when installed, falling back to the built-in offline library preview. */
        Intent library() {
            Intent media = component("local.astra.media", ".Main");
            return getPackageManager().resolveActivity(media, 0) != null ? media : actions[0];
        }

        /** LuminaOS first, then the MagCubic build of the same settings screen. */
        Intent projector() {
            Intent intent = actions[5];
            if (getPackageManager().resolveActivity(intent, 0) == null) {
                Intent other = component("com.htc.magcubicos", ".activity.settings.MainSettingActivity");
                if (getPackageManager().resolveActivity(other, 0) != null) intent = other;
            }
            return intent;
        }

        @Override public boolean onKeyDown(int key, KeyEvent event) {
            int count = apps ? entries.size() : names.length;
            int i = focus;
            // Home is four hero tiles over five pills. The app grid keeps four columns.
            switch (key) {
                case KeyEvent.KEYCODE_DPAD_UP: if (i >= 4) i = apps ? i-4 : Math.min(i-4, 3); break;
                case KeyEvent.KEYCODE_DPAD_DOWN:
                    if (!apps) { if (i < 4) i += 4; }
                    else if (i / 4 < (count-1)/4) i = Math.min(i+4, count-1);
                    break;
                case KeyEvent.KEYCODE_DPAD_LEFT: if (apps ? i%4 > 0 : i != 0 && i != 4) i--; break;
                case KeyEvent.KEYCODE_DPAD_RIGHT:
                    if (apps ? i%4 < 3 && i+1 < count : i != 3 && i != 8) i++;
                    break;
                case KeyEvent.KEYCODE_DPAD_CENTER:
                case KeyEvent.KEYCODE_ENTER:
                case KeyEvent.KEYCODE_BUTTON_A: if (event.getRepeatCount()==0) performClick(); return true;
                case KeyEvent.KEYCODE_BACK: if (event.getRepeatCount()==0) onBackPressed(); return true;
                default: return super.onKeyDown(key,event);
            }
            select(apps, i);
            return true;
        }

        void bounds(int i) {
            if (!apps && i >= 4) {
                float x = 68 + 232 * (i-4);
                box.set(x, 535, x+216, 609);
                return;
            }
            float x = 68 + 290 * (i%4);
            float y = apps ? 226 + 105 * (i/4) : 387;
            box.set(x, y, x+274, y + (apps ? 89 : 130));
        }

        @Override public boolean onTouchEvent(MotionEvent event) {
            if (event.getActionMasked() == MotionEvent.ACTION_UP) {
                for (int i=0; i<(apps ? entries.size() : names.length); i++) {
                    bounds(i);
                    if (box.contains(event.getX()*1280/getWidth(),event.getY()*720/getHeight())) {
                        select(apps,i);
                        performClick();
                        break;
                    }
                }
            }
            return true;
        }

        void text(Canvas c, String str, float x, float y, float size, int color, boolean bold) {
            p.setStyle(Paint.Style.FILL);
            p.setColor(color);
            p.setTypeface(bold ? medium : regular);
            p.setTextSize(size);
            c.drawText(str,x,y,p);
        }

        @Override protected void onDraw(Canvas c) {
            c.scale(getWidth()/1280f, getHeight()/720f);
            if (backdrop == null) {
                backdrop = Bitmap.createBitmap(1280,720,Bitmap.Config.ARGB_8888);
                landscape(new Canvas(backdrop));
            }
            c.drawBitmap(backdrop,0,0,null);
            if (apps) c.drawColor(0x7604141e);
            final int white = 0xfffff7e7, soft = 0xffc1d7d9, gold = 0xffffc574;
            p.setColor(gold);
            for (int i=0;i<4;i++) {
                c.save(); c.rotate(i*90,86,70);
                poly(c,gold,86,49,91,69,86,75,81,69); c.restore();
            }
            text(c,"A S T R A",119,79,25,white,true);
            p.setTextAlign(Paint.Align.RIGHT);
            text(c,DateFormat.getTimeFormat(Main.this).format(new Date()),1212,80,27,white,true);
            p.setTextAlign(Paint.Align.LEFT);
            if (apps) {
                text(c,"Media & files",68,184,56,white,true);
            } else {
                text(c,title[focus],65,256,64,white,true);
                text(c,detail[focus],69,303,24,soft,false);
            }
            for (int i=0; i<(apps?entries.size():names.length); i++) {
                bounds(i);
                boolean hot = i==focus;
                if (hot) box.inset(-3,-3);
                p.setStyle(Paint.Style.FILL);
                p.setColor(hot ? 0xffffd18e : i<4||apps ? 0xf21a3744 : 0xed122c38);
                c.drawRoundRect(box,18,18,p);
                p.setStyle(Paint.Style.STROKE);
                p.setStrokeWidth(hot?3:1);
                p.setColor(hot?white:0x336bafbb);
                c.drawRoundRect(box,18,18,p);
                int ink = hot ? 0xff112733 : white;
                float x=box.left+(hot?3:0), y=box.top+(hot?3:0);
                if (apps) {
                    Drawable icon=entries.get(i).loadIcon(getPackageManager());
                    if(icon!=null) {
                        icon.setBounds((int)x+17,(int)y+21,(int)x+63,(int)y+67);
                        icon.draw(c);
                    }
                    p.setTextSize(22); p.setTypeface(medium);
                    String name=label(i);
                    if(p.measureText(name)>182) name=name.substring(0,p.breakText(name,true,155,null))+"…";
                    text(c,name,x+76,y+52,22,ink,true);
                } else {
                    c.save();
                    c.translate(x+(i<4?44:31), y+(i<4?42:37));
                    if(i>=4)c.scale(.66f,.66f);
                    glyph(c,i,hot?ink:0xff94d9d0);
                    c.restore();
                    float size=i<4?27:20;
                    p.setTypeface(medium); p.setTextSize(size);
                    if(i>=4&&p.measureText(names[i])>148) size*=148/p.measureText(names[i]);
                    text(c,names[i],x+(i<4?23:56),y+(i<4?105:44),size,ink,true);
                }
            }
            text(c,apps?"Back   /   Home screen":"Arrows   /   Navigate         OK   /   Select",69,669,19,soft,false);
            p.setTextAlign(Paint.Align.RIGHT);
            text(c,apps?"Astra Home":"Back   /   Exit",1212,669,19,soft,false);
            p.setTextAlign(Paint.Align.LEFT);
        }

        void glyph(Canvas c, int i, int color) {
            p.setColor(color); p.setStyle(Paint.Style.STROKE);
            p.setStrokeWidth(3); p.setStrokeJoin(Paint.Join.ROUND); p.setStrokeCap(Paint.Cap.ROUND);
            switch (i) {
                case 0: c.drawRoundRect(-22,-15,22,15,4,4,p); c.drawLine(-13,-15,-13,15,p);
                    c.drawLine(13,-15,13,15,p); poly(c,color,-5,-7,6,0,-5,7);
                    for(int y=-8;y<=8;y+=8) { c.drawPoint(-17.5f,y,p); c.drawPoint(17.5f,y,p); } break;
                case 1: poly(c,color,-19,-10,19,-10,19,3,11,11,-11,11,-19,3); c.drawLine(-9,0,9,0,p); break;
                case 2: poly(c,color,-19,-14,-5,-14,0,-8,19,-8,19,14,-19,14); c.drawLine(-18,-2,18,-2,p); break;
                case 3: for(int a=-1;a<=1;a+=2)for(int b=-1;b<=1;b+=2)
                    c.drawRoundRect(a*10-6,b*10-6,a*10+6,b*10+6,2,2,p); break;
                case 4: c.drawRect(-20,-15,20,15,p); c.drawCircle(0,0,10,p);
                    c.drawLine(-20,0,20,0,p); c.drawLine(0,-15,0,15,p); break;
                case 5: c.drawRoundRect(-21,-13,21,13,5,5,p); c.drawCircle(8,0,7,p);
                    c.drawLine(-14,-2,-8,-2,p); c.drawLine(-14,4,-8,4,p); break;
                case 6: poly(c,color,-18,-6,-12,-6,0,-16,0,16,-12,6,-18,6);
                    c.drawArc(-11,-11,11,11,-45,90,false,p); c.drawArc(-20,-20,20,20,-45,90,false,p); break;
                case 7: c.drawLines(new float[]{-12,-11,11,10,11,10,-1,20,-1,20,-1,-20,
                    -1,-20,11,-10,11,-10,-12,11},p); break;
                case 8: for(int y=-12;y<=12;y+=12) {
                    int x=y==0?-7:7; c.drawCircle(x,y,4,p); c.drawLine(-18,y,x-4,y,p); c.drawLine(x+4,y,18,y,p);
                } break;
            }
        }

        void poly(Canvas c,int color,float... xy) {
            p.setColor(color);
            Path path=new Path();
            path.moveTo(xy[0],xy[1]);
            for(int i=2;i<xy.length;i+=2)path.lineTo(xy[i],xy[i+1]);
            path.close(); c.drawPath(path,p);
        }

        void landscape(Canvas c) {
            p.setStyle(Paint.Style.FILL);
            p.setShader(new LinearGradient(0,0,0,720,new int[]{0xff07192d,0xff286071,0xffef966c,
                0xff23465d,0xff081b27,0xff071620},new float[]{0,.30f,.48f,.49f,.74f,1},Shader.TileMode.CLAMP));
            c.drawPaint(p);
            p.setShader(new RadialGradient(964,240,296,0x99ffb56c,0x00f0b37f,Shader.TileMode.CLAMP));
            c.drawPaint(p); p.setShader(null);
            Random r=new Random(78);
            for(int i=0;i<140;i++){
                p.setColor(0x99ffedd6);
                c.drawCircle(r.nextInt(1280),r.nextInt(176),.4f+r.nextFloat()*1.1f,p);
            }
            p.setColor(0xffffd38c);c.drawCircle(964,231,79,p);
            for(int i=0;i<4;i++) {
                p.setColor(0x48ffb57b); c.drawRect(860,238+i*14,1070,240+i*15,p);
            }
            poly(c,0xff716574,360,344,684,190,719,206,781,155,919,280,966,303,1100,217,1280,270,1280,344);
            poly(c,0xffbc8371,781,155,919,280,885,265,818,221,827,240);
            poly(c,0xff394e60,375,345,590,256,648,269,720,202,883,311,1020,343);
            poly(c,0xff52616c,720,202,830,275,788,256,752,247);
            poly(c,0xff234055,819,350,1022,292,1118,182,1151,217,1220,151,1280,192,1280,354);
            poly(c,0xff466071,1118,182,1092,251,1069,250,1022,292);
            poly(c,0xff0e2b3a,1280,172,1159,281,1095,295,1060,325,973,355,1280,355);
            poly(c,0xff0d2c39,0,143,410,176,573,225,709,307,853,351,0,351);
            for(int i=0;i<240;i++){
                float y=351+r.nextInt(116),x=445+r.nextInt(855);
                p.setColor(Math.abs(x-953)<70&&y<407 ? 0x99ffbd83 : 0x3361cacc);
                c.drawLine(x,y,x+8+r.nextInt(51),y,p);
            }
            p.setAlpha(255);
            p.setShader(new LinearGradient(0,0,907,0,new int[]{0xff091c2a,0xf20b2431,0x0007212d},
                    new float[]{0,.48f,1},Shader.TileMode.CLAMP));
            c.drawPaint(p);p.setShader(null);
        }
    }
}
