package com.casamila.ime;

import android.content.Context;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.BooleanSupplier;

/**
 * A manually opened, read-only report inside the IME window. It owns only its supplied host:
 * opening, refreshing and closing this view never launch an activity or alter the editor.
 */
final class ChatCaptureImePanel {
    private static final long POLL_MS = 700;
    // A keyboard view can be rebuilt while an explicitly requested retry is still running.
    private static final Set<String> RETRIES = ConcurrentHashMap.newKeySet();

    private final Context context, app;
    private final FrameLayout host;
    private final BooleanSupplier canShow;
    private final int surfaceColor, textColor, accentColor, subColor, errorColor;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService reader = Executors.newSingleThreadExecutor(r -> {
        Thread thread = new Thread(r, "casamila-capture-panel-read");
        thread.setDaemon(true);
        return thread;
    });
    private TextView title, status, counts, error, report, original, toggleOriginal, retry;
    private ChatCaptureResultState shownState;
    private String filterProjectId = "", batchId = "", originalText = "";
    private String retryError = "", retryErrorKey = "";
    private boolean showing, closed, expanded;
    private long generation;

    private final Runnable poll = () -> {
        if (!showing || closed) return;
        if (!allowed()) { hide(); return; }
        readState();
    };

    ChatCaptureImePanel(Context context, FrameLayout host, BooleanSupplier canShow,
                        int surfaceColor, int textColor, int accentColor, int subColor, int errorColor) {
        this.context = context;
        this.app = context.getApplicationContext();
        this.host = host;
        this.canShow = canShow;
        this.surfaceColor = surfaceColor;
        this.textColor = textColor;
        this.accentColor = accentColor;
        this.subColor = subColor;
        this.errorColor = errorColor;
    }

    /** Only the user's down-swipe calls open; data changes can refresh an already open view only. */
    void open(String projectId) {
        hide();
        if (closed || !allowed()) return;
        filterProjectId = safe(projectId);
        batchId = "";
        originalText = "";
        expanded = false;
        retryError = "";
        retryErrorKey = "";
        showing = true;

        LinearLayout page = column();
        page.setBackgroundColor(surfaceColor);
        page.setPadding(dp(10), dp(4), dp(10), dp(6));
        LinearLayout header = new LinearLayout(context);
        header.setGravity(Gravity.CENTER_VERTICAL);
        title = text("截图分析", 14, accentColor);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setSingleLine(true);
        title.setEllipsize(TextUtils.TruncateAt.END);
        header.addView(title, new LinearLayout.LayoutParams(0, dp(36), 1));
        TextView back = button("返回键盘");
        back.setOnClickListener(v -> hide());
        header.addView(back);
        page.addView(header);

        ScrollView scroll = new ScrollView(context);
        scroll.setFillViewport(true);
        LinearLayout body = column();
        status = text("正在读取截图分析…", 13, accentColor);
        status.setTypeface(Typeface.DEFAULT_BOLD);
        body.addView(status, row(3));
        counts = text("", 11, subColor);
        body.addView(counts, row(1));
        error = text("", 12, errorColor);
        error.setVisibility(View.GONE);
        body.addView(error, row(4));
        TextView reportHeading = text("沟通分析", 13, accentColor);
        reportHeading.setTypeface(Typeface.DEFAULT_BOLD);
        body.addView(reportHeading, row(7));
        report = text("正在读取已保存的分析。识别或分析仍在进行时，本面板会自动更新。", 13, textColor);
        report.setLineSpacing(dp(2), 1f);
        body.addView(report, row(3));

        retry = button("重新分析");
        retry.setVisibility(View.GONE);
        retry.setOnClickListener(v -> retryAnalysis());
        body.addView(retry, row(6));

        toggleOriginal = button("暂无识别原文");
        toggleOriginal.setEnabled(false);
        toggleOriginal.setOnClickListener(v -> {
            expanded = !expanded;
            renderOriginal();
        });
        body.addView(toggleOriginal, row(8));
        original = text("", 12, subColor);
        original.setLineSpacing(dp(1), 1f);
        original.setVisibility(View.GONE);
        body.addView(original, row(4));
        scroll.addView(body);
        page.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1));
        host.addView(page, new FrameLayout.LayoutParams(-1, -1));
        host.setVisibility(View.VISIBLE);
        host.bringToFront();
        poll.run();
    }

    void hide() {
        generation++;
        showing = false;
        main.removeCallbacks(poll);
        host.setVisibility(View.GONE);
        host.removeAllViews();
        shownState = null;
        title = status = counts = error = report = original = toggleOriginal = retry = null;
    }

    boolean isShowing() { return showing && !closed && host.getVisibility() == View.VISIBLE; }

    void close() {
        hide();
        closed = true;
        reader.shutdownNow();
        // An explicit AI retry uses its own worker and may finish after the panel closes.
    }

    private void readState() {
        final long token = generation;
        final String projectId = filterProjectId;
        try {
            reader.execute(() -> {
                ChatCaptureResultState state = null;
                String failure = "";
                try { state = ChatCaptureResultState.read(app, projectId); }
                catch (RuntimeException e) { failure = readable(e, "分析状态读取失败，请稍后重试"); }
                final ChatCaptureResultState result = state;
                final String problem = failure;
                main.post(() -> {
                    if (closed || !showing || token != generation) return;
                    if (!allowed()) { hide(); return; }
                    if (result != null) render(result);
                    else {
                        setText(status, "分析状态读取失败");
                        setText(error, problem);
                        error.setVisibility(View.VISIBLE);
                    }
                    // Updating existing TextViews preserves the user's current scroll position.
                    main.removeCallbacks(poll);
                    main.postDelayed(poll, POLL_MS);
                });
            });
        } catch (RejectedExecutionException ignored) {
            // A queued poll can race with the IME view being destroyed. Never reopen it.
        }
    }

    private void render(ChatCaptureResultState state) {
        shownState = state;
        if (!safe(state.batchId).equals(batchId)) {
            batchId = safe(state.batchId);
            expanded = false;
        }
        String key = retryKey(state.projectId, state.entryId);
        boolean busy = RETRIES.contains(key);
        setText(title, safe(state.title));
        setText(status, busy ? "正在重新分析，结果会在此更新" : safe(state.status));
        setText(counts, safe(state.counts));
        String problem = safe(state.error);
        if (key.equals(retryErrorKey) && !retryError.isEmpty()) problem = join(problem, retryError);
        setText(error, problem);
        error.setVisibility(problem.isEmpty() ? View.GONE : View.VISIBLE);
        setText(report, safe(state.analysis));
        retry.setVisibility(state.canRetry || busy ? View.VISIBLE : View.GONE);
        retry.setEnabled(state.canRetry && !busy);
        retry.setAlpha(busy ? .55f : 1f);
        setText(retry, busy ? "正在分析…" : "重新分析");
        if (!originalText.equals(safe(state.text))) originalText = safe(state.text);
        renderOriginal();
    }

    private void renderOriginal() {
        if (original == null || toggleOriginal == null) return;
        boolean available = !originalText.isEmpty();
        toggleOriginal.setEnabled(available);
        toggleOriginal.setAlpha(available ? 1f : .55f);
        setText(toggleOriginal, !available ? "暂无识别原文" : expanded
                ? "收起识别原文" : "展开识别原文（" + originalText.length() + " 字）");
        setText(original, originalText);
        original.setVisibility(available && expanded ? View.VISIBLE : View.GONE);
    }

    private void retryAnalysis() {
        ChatCaptureResultState state = shownState;
        if (!isShowing() || !allowed() || state == null || !state.canRetry) return;
        final String projectId = safe(state.projectId), entryId = safe(state.entryId);
        if (projectId.isEmpty() || entryId.isEmpty()) return;
        final String key = retryKey(projectId, entryId);
        if (!RETRIES.add(key)) return;
        retryError = "";
        retryErrorKey = key;
        render(state);
        try {
            new Thread(() -> {
                String failure = "";
                try { ProjectAnalyzer.analyze(app, projectId, entryId); }
                catch (RuntimeException e) { failure = readable(e, "重试未完成，请稍后再试"); }
                finally { RETRIES.remove(key); }
                final String problem = failure;
                main.post(() -> {
                    // Closing or switching the panel must not be undone by a late AI callback.
                    if (!isShowing() || !allowed()) return;
                    if (shownState != null && key.equals(retryKey(shownState.projectId, shownState.entryId))) {
                        retryErrorKey = key;
                        retryError = problem;
                    }
                    // The next read uses persistent state, never a returned report for an old entry.
                    main.removeCallbacks(poll);
                    poll.run();
                });
            }, "casamila-capture-panel-retry").start();
        } catch (RuntimeException e) {
            RETRIES.remove(key);
            retryError = readable(e, "无法启动分析，请稍后再试");
            render(state);
        }
    }

    private boolean allowed() {
        try { return canShow.getAsBoolean(); }
        catch (RuntimeException ignored) { return false; }
    }

    private LinearLayout column() {
        LinearLayout view = new LinearLayout(context);
        view.setOrientation(LinearLayout.VERTICAL);
        return view;
    }

    private TextView text(String value, int size, int color) {
        TextView view = new TextView(context);
        view.setText(value);
        view.setTextSize(size);
        view.setTextColor(color);
        view.setPadding(dp(2), dp(2), dp(2), dp(3));
        return view;
    }

    private TextView button(String value) {
        TextView view = text(value, 13, accentColor);
        view.setGravity(Gravity.CENTER);
        view.setPadding(dp(10), dp(8), dp(10), dp(8));
        view.setMinHeight(dp(36));
        GradientDrawable background = new GradientDrawable();
        background.setColor(MiraTheme.KEY);
        background.setCornerRadius(dp(8));
        view.setBackground(background);
        view.setClickable(true);
        view.setFocusable(false);
        return view;
    }

    private LinearLayout.LayoutParams row(int top) {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-1, -2);
        params.topMargin = dp(top);
        return params;
    }

    private int dp(int value) { return (int) (value * context.getResources().getDisplayMetrics().density + .5f); }
    private static String safe(String value) { return value == null ? "" : value; }
    private static String retryKey(String projectId, String entryId) { return safe(projectId) + "/" + safe(entryId); }
    private static String join(String first, String second) { return first.isEmpty() ? second : first + "\n" + second; }
    private static String readable(RuntimeException error, String fallback) {
        return error.getMessage() == null || error.getMessage().isEmpty() ? fallback : fallback + "：" + error.getMessage();
    }
    private static void setText(TextView view, String value) {
        if (!view.getText().toString().equals(value)) view.setText(value);
    }
}
