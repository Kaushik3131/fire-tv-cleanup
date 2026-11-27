package com.gathin.tvhome;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.lang.ref.WeakReference;

/**
 * Full-screen message over whatever is playing, sent from the phone remote: a "not suitable" warning (the video is
 * paused first), or the 6-digit code while the phone pairs. OK or Back closes it (a warning only after a couple of
 * seconds, so it is read rather than dismissed by a held button); the phone can also close it.
 * Started from the accessibility service, which may open activities while another app is in front.
 */
public class WarningActivity extends Activity {

    static final String KIND_WARNING = "warning";
    static final String KIND_PAIR = "pair";
    private static final String EXTRA_KIND = "kind";
    private static final String EXTRA_TEXT = "text";
    private static final long WARNING_MIN_MS = 2500;

    private static WeakReference<WarningActivity> shown = new WeakReference<>(null);
    private long shownAt;
    private String kind;

    static void show(Context ctx, String kind, String text) {
        Intent i = new Intent(ctx, WarningActivity.class)
                .putExtra(EXTRA_KIND, kind)
                .putExtra(EXTRA_TEXT, text)
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP
                        | Intent.FLAG_ACTIVITY_NO_ANIMATION);
        NowPlayingService.launch(ctx, i);
    }

    static void close() {
        new Handler(Looper.getMainLooper()).post(() -> {
            WarningActivity a = shown.get();
            if (a != null && !a.isFinishing()) a.finish();
        });
    }

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        render(getIntent());
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        render(intent);
    }

    @Override
    protected void onResume() {
        super.onResume();
        shown = new WeakReference<>(this);
    }

    @Override
    protected void onDestroy() {
        if (shown.get() == this) shown = new WeakReference<>(null);
        super.onDestroy();
    }

    private void render(Intent intent) {
        kind = intent.getStringExtra(EXTRA_KIND);
        String text = intent.getStringExtra(EXTRA_TEXT);
        boolean pair = KIND_PAIR.equals(kind);
        shownAt = SystemClock.uptimeMillis();

        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setGravity(Gravity.CENTER);
        box.setBackgroundColor(Color.rgb(16, 16, 18));
        Typeface inter = getResources().getFont(R.font.inter);

        // Amber circle with "!" for a warning, blue with a phone glyph for pairing.
        TextView badge = new TextView(this);
        badge.setText(pair ? "☎" : "!");
        badge.setTextColor(Color.rgb(16, 16, 18));
        badge.setTypeface(inter, Typeface.BOLD);
        badge.setTextSize(TypedValue.COMPLEX_UNIT_SP, 44);
        badge.setGravity(Gravity.CENTER);
        GradientDrawable circle = new GradientDrawable();
        circle.setShape(GradientDrawable.OVAL);
        circle.setColor(pair ? Color.rgb(100, 170, 255) : Color.rgb(255, 190, 70));
        badge.setBackground(circle);
        int d = dp(96);
        box.addView(badge, new LinearLayout.LayoutParams(d, d));

        TextView title = label(inter, pair ? "Pair your phone" : "Paused", 22, Color.rgb(170, 170, 178), 500);
        box.addView(title, margins(dp(28), 0));

        TextView body = label(inter, text, pair ? 88 : 40, Color.WHITE, pair ? 600 : 560);
        body.setMaxWidth(dp(820));
        if (pair) body.setLetterSpacing(0.12f);
        box.addView(body, margins(dp(10), 0));

        TextView hint = label(inter, pair ? "Enter this code in the remote app on your phone."
                : "Press OK to close.", 18, Color.rgb(130, 130, 138), 400);
        box.addView(hint, margins(dp(36), 0));

        setContentView(box);
        box.setSystemUiVisibility(View.SYSTEM_UI_FLAG_FULLSCREEN | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY);
    }

    private TextView label(Typeface font, String text, int sp, int color, int weight) {
        TextView t = new TextView(this);
        t.setText(text);
        t.setTextColor(color);
        t.setTypeface(android.os.Build.VERSION.SDK_INT >= 28 ? Typeface.create(font, weight, false)
                : Typeface.create(font, weight >= 600 ? Typeface.BOLD : Typeface.NORMAL));
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        t.setGravity(Gravity.CENTER);
        return t;
    }

    private static LinearLayout.LayoutParams margins(int top, int bottom) {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        p.topMargin = top;
        p.bottomMargin = bottom;
        return p;
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        boolean closeKey = keyCode == KeyEvent.KEYCODE_BACK || keyCode == KeyEvent.KEYCODE_DPAD_CENTER
                || keyCode == KeyEvent.KEYCODE_ENTER;
        if (!closeKey) return true;   // other keys do nothing while the message is up
        boolean tooSoon = KIND_WARNING.equals(kind) && SystemClock.uptimeMillis() - shownAt < WARNING_MIN_MS;
        if (!tooSoon && event.getRepeatCount() == 0) finish();
        return true;
    }

    @Override
    public void onBackPressed() {
        // Handled in onKeyDown.
    }
}
