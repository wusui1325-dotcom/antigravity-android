package com.agy.ui.splash;

import android.app.Activity;
import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;

import com.agy.theme.ThemeManager;

/**
 * Lightweight native splash overlay: displays {@link NativeSplashDotsView}
 * during startup without allocating a second Chromium WebView, provides a
 * full-screen centered-logo update progress view when a Google Antigravity
 * core update is in progress, and lazily builds a native status/error card
 * when a transient restart or fatal failure occurs.
 */
public final class SplashController {

    public static final int MODE_LOADING = 0;
    public static final int MODE_TRANSIENT = 1;
    public static final int MODE_ERROR = 2;
    public static final int MODE_UPDATING = 3;

    private final Context context;
    private final FrameLayout container;
    private final NativeSplashDotsView dotsView;
    private final ThemeManager theme;
    private final FrameLayout root;

    private LinearLayout overlayPanel;
    private TextView titleView;
    private TextView messageView;
    private Button retryButton;
    private Button copyLogsButton;
    private Button saveLogsButton;

    private LinearLayout updatePanel;
    private ImageView updateLogoView;
    private ProgressBar updateProgressBar;
    private TextView updateStatusView;

    private SplashRetryListener retryListener;
    private boolean dismissed = false;
    private boolean fatalShown = false;
    private int mode = MODE_LOADING;

    public SplashController(Context context, ThemeManager theme, FrameLayout root) {
        this.context = context;
        this.theme = theme;
        this.root = root;

        this.container = new FrameLayout(context);
        this.container.setClickable(true);
        this.container.setFocusable(true);

        this.dotsView = new NativeSplashDotsView(context);
        FrameLayout.LayoutParams dotsParams = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER);
        this.container.addView(dotsView, dotsParams);

        applyThemeColors();
    }

    public View view() {
        return container;
    }

    public int mode() {
        return mode;
    }

    public boolean isFatalShown() {
        return fatalShown;
    }

    public boolean isUpdating() {
        return mode == MODE_UPDATING;
    }

    public void setRetryListener(SplashRetryListener listener) {
        this.retryListener = listener;
        if (retryButton != null) {
            retryButton.setVisibility(listener != null && mode == MODE_ERROR ? View.VISIBLE : View.GONE);
        }
    }

    /** First render of the loading splash (before any show* call). */
    public void loadInitial() {
        mode = MODE_LOADING;
        showLoadingVisuals();
    }

    /** Show the animated loading splash again (startup or post-restart ready). */
    public void showLoading() {
        setVisible();
        if (mode != MODE_LOADING) {
            mode = MODE_LOADING;
            showLoadingVisuals();
        }
    }

    /**
     * Full-screen core update UI: centered app logo with a horizontal progress
     * bar and real-time status text underneath.
     */
    public void showUpdateProgress(String statusText, int percent, boolean indeterminate) {
        fatalShown = false;
        setVisible();
        ensureUpdatePanel();
        mode = MODE_UPDATING;

        dotsView.stopAnimation();
        dotsView.setVisibility(View.GONE);
        if (overlayPanel != null) {
            overlayPanel.setVisibility(View.GONE);
        }
        updatePanel.setVisibility(View.VISIBLE);

        int clamped = Math.max(0, Math.min(100, percent));
        if (updateProgressBar.isIndeterminate() != indeterminate) {
            updateProgressBar.setIndeterminate(indeterminate);
        }
        if (!indeterminate) {
            updateProgressBar.setProgress(clamped);
        }
        updateStatusView.setText(statusText != null ? statusText : "");
        applyThemeColors();
    }

    /** Non-fatal status (auto-restart running): overlay without a Retry button. */
    public void showTransient(String message) {
        if (fatalShown || mode == MODE_UPDATING) {
            return;
        }
        setVisible();
        mode = MODE_TRANSIENT;
        showStatusPanel("正在重新啟動 Antigravity", message, false);
    }

    /** Fail-closed startup failure: readable message with a Retry action. */
    public void showFatalError(String message) {
        if (fatalShown || mode == MODE_UPDATING) {
            return;
        }
        fatalShown = true;
        mode = MODE_ERROR;
        setVisible();
        showStatusPanel("Antigravity 啟動失敗", message, retryListener != null);
    }

    /** Called when a fresh ready generation begins; errors can be shown again. */
    public void clearFatal() {
        fatalShown = false;
    }

    public void setVisible() {
        dismissed = false;
        container.animate().cancel();
        container.setAlpha(1f);
        if (container.getVisibility() != View.VISIBLE) {
            container.setVisibility(View.VISIBLE);
        }
        if (root != null) {
            root.bringChildToFront(container);
        }
    }

    /** Idempotent; called by AndroidBridge.onUiReady() on the main thread. */
    public void dismiss() {
        if (dismissed || mode == MODE_UPDATING) {
            return;
        }
        dismissed = true;
        container.animate()
                .alpha(0f)
                .setDuration(240)
                .withEndAction(new Runnable() {
                    @Override
                    public void run() {
                        container.setVisibility(View.GONE);
                        dotsView.stopAnimation();
                    }
                })
                .start();
    }

    /** Stop animations and release references when the Activity is destroyed. */
    public void destroy() {
        container.animate().cancel();
        dotsView.stopAnimation();
    }

    /** Re-render the splash after a theme/configuration change. */
    public void refresh() {
        applyThemeColors();
    }

    /** API31+: cross-fade the system splash into this overlay. */
    public void installExitAnimation(Activity activity) {
        SplashExitInstaller.install(activity, container);
    }

    private void showLoadingVisuals() {
        if (overlayPanel != null) {
            overlayPanel.setVisibility(View.GONE);
        }
        if (updatePanel != null) {
            updatePanel.setVisibility(View.GONE);
        }
        dotsView.setVisibility(View.VISIBLE);
        dotsView.startAnimation();
    }

    private void showStatusPanel(String title, String message, boolean showRetry) {
        ensureOverlayPanel();
        dotsView.stopAnimation();
        dotsView.setVisibility(View.GONE);
        if (updatePanel != null) {
            updatePanel.setVisibility(View.GONE);
        }
        titleView.setText(title);
        messageView.setText(message != null ? message : "");
        retryButton.setVisibility(showRetry ? View.VISIBLE : View.GONE);
        overlayPanel.setVisibility(View.VISIBLE);
        applyThemeColors();
    }

    private void ensureUpdatePanel() {
        if (updatePanel != null) {
            return;
        }
        float d = context.getResources().getDisplayMetrics().density;
        int screenWidth = context.getResources().getDisplayMetrics().widthPixels;
        int barWidth = Math.min(Math.round(260 * d), Math.round(screenWidth * 0.72f));

        updatePanel = new LinearLayout(context);
        updatePanel.setOrientation(LinearLayout.VERTICAL);
        updatePanel.setGravity(Gravity.CENTER);
        int hPad = Math.round(28 * d);
        updatePanel.setPadding(hPad, hPad, hPad, hPad);

        updateLogoView = new ImageView(context);
        updateLogoView.setScaleType(ImageView.ScaleType.FIT_CENTER);
        int logoRes = context.getResources().getIdentifier(
                "splash_logo", "drawable", context.getPackageName());
        if (logoRes == 0) {
            logoRes = context.getResources().getIdentifier(
                    "ic_launcher_logo", "drawable", context.getPackageName());
        }
        if (logoRes != 0) {
            updateLogoView.setImageResource(logoRes);
        }
        int logoSize = Math.round(96 * d);
        LinearLayout.LayoutParams logoLp = new LinearLayout.LayoutParams(logoSize, logoSize);
        logoLp.gravity = Gravity.CENTER_HORIZONTAL;
        updatePanel.addView(updateLogoView, logoLp);

        updateProgressBar = new ProgressBar(
                context, null, android.R.attr.progressBarStyleHorizontal);
        updateProgressBar.setMax(100);
        updateProgressBar.setIndeterminate(true);
        LinearLayout.LayoutParams barLp = new LinearLayout.LayoutParams(
                barWidth, Math.round(8 * d));
        barLp.gravity = Gravity.CENTER_HORIZONTAL;
        barLp.topMargin = Math.round(28 * d);
        updatePanel.addView(updateProgressBar, barLp);

        updateStatusView = new TextView(context);
        updateStatusView.setTextSize(14f);
        updateStatusView.setGravity(Gravity.CENTER_HORIZONTAL);
        updateStatusView.setMinLines(2);
        updateStatusView.setLineSpacing(0f, 1.25f);
        LinearLayout.LayoutParams statusLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        statusLp.topMargin = Math.round(14 * d);
        updatePanel.addView(updateStatusView, statusLp);

        container.addView(updatePanel, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT));
    }

    private void ensureOverlayPanel() {
        if (overlayPanel != null) {
            return;
        }
        float d = context.getResources().getDisplayMetrics().density;
        int pad = Math.round(24 * d);

        overlayPanel = new LinearLayout(context);
        overlayPanel.setOrientation(LinearLayout.VERTICAL);
        overlayPanel.setGravity(Gravity.CENTER_HORIZONTAL);
        overlayPanel.setPadding(pad, Math.round(48 * d), pad, pad);

        titleView = new TextView(context);
        titleView.setTextSize(20f);
        titleView.setTypeface(Typeface.DEFAULT_BOLD);
        titleView.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams titleLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        titleLp.bottomMargin = Math.round(14 * d);
        overlayPanel.addView(titleView, titleLp);

        ScrollView scroll = new ScrollView(context);
        messageView = new TextView(context);
        messageView.setTextSize(13f);
        messageView.setTypeface(Typeface.MONOSPACE);
        messageView.setTextIsSelectable(true);
        messageView.setPadding(Math.round(12 * d), Math.round(12 * d), Math.round(12 * d), Math.round(12 * d));
        scroll.addView(messageView, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT));

        LinearLayout.LayoutParams scrollLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f);
        scrollLp.bottomMargin = Math.round(16 * d);
        overlayPanel.addView(scroll, scrollLp);

        LinearLayout btnRow = new LinearLayout(context);
        btnRow.setOrientation(LinearLayout.HORIZONTAL);
        btnRow.setGravity(Gravity.CENTER);

        retryButton = createButton("重試", d);
        retryButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (retryListener != null) {
                    retryListener.onRetry();
                }
            }
        });
        copyLogsButton = createButton("複製日誌", d);
        copyLogsButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                LogExporter.copyToClipboard(context);
            }
        });
        saveLogsButton = createButton("儲存日誌", d);
        saveLogsButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                LogExporter.saveAndShare(context);
            }
        });

        LinearLayout.LayoutParams btnLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        int margin = Math.round(6 * d);
        btnLp.setMargins(margin, 0, margin, 0);
        btnRow.addView(retryButton, btnLp);
        btnRow.addView(copyLogsButton, btnLp);
        btnRow.addView(saveLogsButton, btnLp);

        overlayPanel.addView(btnRow, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT));

        container.addView(overlayPanel, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT));
    }

    private Button createButton(String label, float density) {
        Button btn = new Button(context);
        btn.setText(label);
        btn.setAllCaps(false);
        btn.setTextSize(14f);
        int hPad = Math.round(16 * density);
        int vPad = Math.round(8 * density);
        btn.setPadding(hPad, vPad, hPad, vPad);
        return btn;
    }

    private void applyThemeColors() {
        boolean dark = theme == null || theme.isDark();
        int bg = theme != null ? theme.getBackgroundColor() : (dark ? 0xFF0B0E17 : Color.WHITE);
        int fg = dark ? 0xFFF1F5F9 : 0xFF0F172A;
        int subFg = dark ? 0xFFCBD5E1 : 0xFF334155;
        int accent = dark ? 0xFF38BDF8 : 0xFF0284C7;
        int track = dark ? 0xFF1E293B : 0xFFE2E8F0;
        int cardBg = dark ? 0xFF151B2B : 0xFFF1F5F9;
        int btnBg = dark ? 0xFF1E293B : 0xFFE2E8F0;

        container.setBackgroundColor(bg);
        dotsView.setDark(dark);

        if (updatePanel != null) {
            updateStatusView.setTextColor(subFg);
            updateProgressBar.setProgressTintList(ColorStateList.valueOf(accent));
            updateProgressBar.setIndeterminateTintList(ColorStateList.valueOf(accent));
            updateProgressBar.setProgressBackgroundTintList(ColorStateList.valueOf(track));
        }

        if (overlayPanel != null) {
            titleView.setTextColor(fg);
            messageView.setTextColor(fg);
            GradientDrawable cardShape = new GradientDrawable();
            cardShape.setColor(cardBg);
            cardShape.setCornerRadius(12f * context.getResources().getDisplayMetrics().density);
            messageView.setBackground(cardShape);

            styleButton(retryButton, 0xFF0284C7, Color.WHITE);
            styleButton(copyLogsButton, btnBg, fg);
            styleButton(saveLogsButton, btnBg, fg);
        }
    }

    private void styleButton(Button btn, int bgColor, int textColor) {
        if (btn == null) {
            return;
        }
        GradientDrawable shape = new GradientDrawable();
        shape.setColor(bgColor);
        shape.setCornerRadius(10f * context.getResources().getDisplayMetrics().density);
        btn.setBackground(shape);
        btn.setTextColor(textColor);
    }
}
