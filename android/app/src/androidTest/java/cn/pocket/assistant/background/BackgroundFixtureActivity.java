package cn.pocket.assistant.background;

import android.app.Activity;
import android.graphics.Color;
import android.os.Bundle;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.KeyEvent;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

/** Framework-only fixture in the test APK's own process, with no accounts or real device settings. */
public final class BackgroundFixtureActivity extends Activity {
    private static BackgroundFixtureActivity current;
    private boolean enterAnimationComplete;
    private TextView result;
    private LinearLayout layout;
    @Override public void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        current = this; enterAnimationComplete = false; BackgroundFixtureProvider.inputReady = 0;
        BackgroundFixtureProvider.displayId = getDisplay() == null ? -1 : getDisplay().getDisplayId();
        layout = new LinearLayout(this); layout.setOrientation(LinearLayout.VERTICAL);
        layout.setPadding(24, 32, 24, 24); layout.setBackgroundColor(Color.WHITE);
        result = new TextView(this); result.setText("胖嘟独立屏测试 · 未点击"); result.setTextSize(20); result.setTextColor(Color.BLACK);
        layout.addView(result);
        Button button = new Button(this); button.setText("测试按钮 · 增加一次");
        button.setOnClickListener(v -> {
            BackgroundFixtureProvider.clicks++;
            result.setText("已点中 " + BackgroundFixtureProvider.clicks + " 次");
            layout.setBackgroundColor(Color.rgb(235, 220, 255));
        });
        layout.addView(button, new LinearLayout.LayoutParams(-1, 100));
        button.getViewTreeObserver().addOnGlobalLayoutListener(() -> {
            int[] xy = new int[2]; button.getLocationOnScreen(xy);
            BackgroundFixtureProvider.buttonX = xy[0] + button.getWidth() / 2;
            BackgroundFixtureProvider.buttonY = xy[1] + button.getHeight() / 2;
        });
        EditText input = new EditText(this); input.setHint("测试输入框"); input.setSingleLine(true);
        input.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) { }
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) { BackgroundFixtureProvider.typed = s == null ? "" : s.toString(); }
            @Override public void afterTextChanged(Editable s) { }
        });
        layout.addView(input);
        ScrollView scroll = new ScrollView(this);
        LinearLayout rows = new LinearLayout(this); rows.setOrientation(LinearLayout.VERTICAL);
        for (int row = 1; row <= 20; row++) {
            TextView text = new TextView(this); text.setText("测试内容 " + row); text.setTextColor(Color.DKGRAY); text.setPadding(0, 24, 0, 24);
            // Pixel-only padding made all 20 rows fit on a 2400px high task display;
            // a genuinely scrollable fixture must remain taller than the viewport in dp.
            text.setMinHeight((int) (64 * getResources().getDisplayMetrics().density + 0.5f));
            rows.addView(text);
        }
        scroll.addView(rows); layout.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1));
        scroll.getViewTreeObserver().addOnGlobalLayoutListener(() -> {
            BackgroundFixtureProvider.scrollHeight = scroll.getHeight();
            BackgroundFixtureProvider.scrollContentHeight = rows.getHeight();
            BackgroundFixtureProvider.scrollY = scroll.getScrollY();
        });
        scroll.getViewTreeObserver().addOnScrollChangedListener(() -> BackgroundFixtureProvider.scrollY = scroll.getScrollY());
        setContentView(layout);
    }
    @Override public void onEnterAnimationComplete() {
        super.onEnterAnimationComplete(); enterAnimationComplete = true; publishInputReady();
    }
    @Override public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus); publishInputReady();
    }
    private void publishInputReady() {
        if (current == this) {
            BackgroundFixtureProvider.windowFocused = hasWindowFocus() ? 1 : 0;
            BackgroundFixtureProvider.animationComplete = enterAnimationComplete ? 1 : 0;
            BackgroundFixtureProvider.inputReady = enterAnimationComplete && hasWindowFocus() ? 1 : 0;
        }
    }
    @Override protected void onPause() {
        if (current == this) BackgroundFixtureProvider.inputReady = 0;
        super.onPause();
    }
    @Override protected void onDestroy() {
        if (current == this) { current = null; BackgroundFixtureProvider.inputReady = 0; }
        super.onDestroy();
    }
    @Override public boolean dispatchKeyEvent(KeyEvent event) {
        if (event.getKeyCode() != KeyEvent.KEYCODE_BACK) return super.dispatchKeyEvent(event);
        if (event.getAction() == KeyEvent.ACTION_UP) {
            BackgroundFixtureProvider.backs++;
            result.setText("独立屏已返回 " + BackgroundFixtureProvider.backs + " 次");
        }
        return true;
    }
}
