package app.mowj.player;

import android.content.ComponentCallbacks2;
import android.content.pm.ActivityInfo;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.os.Build;
import android.os.Bundle;
import android.view.View;
import android.view.Window;
import android.view.WindowManager;
import android.webkit.WebView;
import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.core.view.WindowInsetsControllerCompat;
import com.getcapacitor.BridgeActivity;

public class MainActivity extends BridgeActivity {
  public static volatile int insTop = 0, insBottom = 0, insKb = 0;

  @Override
  public void onCreate(Bundle savedInstanceState) {
    registerPlugin(MediaLibraryPlugin.class);
    super.onCreate(savedInstanceState);

    if (getResources().getConfiguration().smallestScreenWidthDp < 600) {
      setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_PORTRAIT);
    }

    final Window w = getWindow();
    WindowCompat.setDecorFitsSystemWindows(w, false);
    w.setStatusBarColor(Color.TRANSPARENT);
    w.setNavigationBarColor(Color.TRANSPARENT);
    w.setBackgroundDrawable(new ColorDrawable(Color.BLACK));
    if (Build.VERSION.SDK_INT >= 29) w.setNavigationBarContrastEnforced(false);
    if (Build.VERSION.SDK_INT >= 28) {
      WindowManager.LayoutParams lp = w.getAttributes();
      lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
      w.setAttributes(lp);
    }
    WindowInsetsControllerCompat c = WindowCompat.getInsetsController(w, w.getDecorView());
    c.setAppearanceLightStatusBars(false);
    c.setAppearanceLightNavigationBars(false);

    final WebView wv = getBridge().getWebView();
    wv.setBackgroundColor(Color.BLACK);
    wv.setOverScrollMode(View.OVER_SCROLL_NEVER);
    wv.setHapticFeedbackEnabled(false);
    wv.setLongClickable(false);
    wv.setOnLongClickListener(v -> true);
    wv.getSettings().setTextZoom(100);

    ViewCompat.setOnApplyWindowInsetsListener(w.getDecorView(), (v, insets) -> {
      Insets bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() | WindowInsetsCompat.Type.displayCutout());
      Insets ime = insets.getInsets(WindowInsetsCompat.Type.ime());
      float d = getResources().getDisplayMetrics().density;
      insTop = Math.round(bars.top / d);
      insBottom = Math.round(bars.bottom / d);
      insKb = ime.bottom > bars.bottom ? Math.round((ime.bottom - bars.bottom) / d) : 0;
      final String js = "window.__ins&&window.__ins(" + insTop + "," + insBottom + "," + insKb + ")";
      wv.post(() -> wv.evaluateJavascript(js, null));
      return insets;
    });
    ViewCompat.requestApplyInsets(w.getDecorView());
  }

  /* The UI is idle while music plays in the background: stop WebView timers to save CPU and battery. */
  @Override
  public void onPause() {
    super.onPause();
    try { getBridge().getWebView().pauseTimers(); } catch (Exception e) { /* ignore */ }
  }

  @Override
  public void onResume() {
    super.onResume();
    try { getBridge().getWebView().resumeTimers(); } catch (Exception e) { /* ignore */ }
  }

  @Override
  public void onTrimMemory(int level) {
    super.onTrimMemory(level);
    if (level >= ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN) {
      try {
        final WebView wv = getBridge().getWebView();
        wv.post(() -> wv.evaluateJavascript("window.__trim&&window.__trim()", null));
      } catch (Exception e) { /* ignore */ }
    }
  }
}
