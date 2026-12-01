package com.casamila.ime;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.Intent;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/** 项目管理界面。项目资料保存在本机，分析时只向已配置的 AI 接口发送本项目上下文。 */
final class ProjectUi {
    private static final int REQ_MANUAL = 1017;
    private final Activity activity;
    private final Context app;
    private final List<AlertDialog> dialogs = new ArrayList<>();
    private String pendingProjectId;
    private String currentProjectId;
    private AlertDialog browser;
    private TextView browserTitle;
    private LinearLayout browserBody;
    private boolean destroyed;
    private int shownChats = 20;
    private ChatCaptureResultUi captureResults;

    ProjectUi(Activity activity) {
        this.activity = activity;
        this.app = activity.getApplicationContext();
    }

    View entryRow() {
        LinearLayout row = vertical();
        row.setPadding(dp(10), dp(8), dp(10), dp(8));
        row.setBackground(background(MiraTheme.PAGE_CHIP));
        LinearLayout head = horizontal();
        TextView title = text("多人", 15, MiraTheme.PAGE_TITLE);
        title.setTypeface(null, Typeface.BOLD);
        head.addView(title, new LinearLayout.LayoutParams(0, -2, 1));
        Button manage = button("工程文件 ›");
        manage.setOnClickListener(v -> openProjects());
        head.addView(manage);
        row.addView(head);
        row.addView(text("项目 · 产品手册 · 微信聊天与沟通缺口分析", 12, MiraTheme.PAGE_SUB));
        return row;
    }

    void restore(Bundle state) {
        if (state == null) return;
        if (captureResults == null) captureResults = new ChatCaptureResultUi(activity, this::openProjects);
        captureResults.restore(state);
        pendingProjectId = state.getString("project_manual_target");
        if (state.getBoolean("project_browser_open", false)) {
            currentProjectId = state.getString("project_browser_id");
            activity.getWindow().getDecorView().post(() -> {
                if (!alive()) return;
                if (currentProjectId == null) openProjects();
                else openProject(currentProjectId);
            });
        }
        if (state.getBoolean("project_capture_results_open", false)) {
            final String projectId = state.getString("project_capture_results_filter");
            activity.getWindow().getDecorView().post(() -> { if (alive()) openCaptureResults(projectId); });
        }
    }

    void save(Bundle state) {
        state.putString("project_manual_target", pendingProjectId);
        state.putBoolean("project_browser_open", browser != null && browser.isShowing());
        state.putString("project_browser_id", currentProjectId);
        if (captureResults != null) {
            captureResults.save(state);
            state.putBoolean("project_capture_results_open", captureResults.isShowing());
            state.putString("project_capture_results_filter", captureResults.projectFilter());
        }
    }

    void close() {
        destroyed = true;
        if (captureResults != null) captureResults.close();
        for (AlertDialog d : new ArrayList<>(dialogs)) d.dismiss();
        dialogs.clear();
    }

    void resume() {
        if (browser != null && browser.isShowing()) refreshBrowser();
        if (captureResults != null) captureResults.resume();
    }

    /** The keyboard's downward space swipe opens the current project's capture result page. */
    void openCaptureResults(String projectId) {
        if (!alive()) return;
        if (captureResults == null) captureResults = new ChatCaptureResultUi(activity, this::openProjects);
        captureResults.open(projectId);
    }

    void openProjects() {
        if (!alive()) return;
        currentProjectId = null;
        ensureBrowser();
        refreshBrowser();
    }

    private void openProject(String projectId) {
        if (!alive()) return;
        currentProjectId = projectId;
        shownChats = 20;
        ensureBrowser();
        refreshBrowser();
    }

    private void ensureBrowser() {
        if (browser != null && browser.isShowing()) return;
        browserBody = vertical();
        browserTitle = text("多人 · 工程文件", 18, MiraTheme.PAGE_TITLE);
        browser = showDialog(browserTitle, browserBody, "关闭", null);
    }

    private void refreshBrowser() {
        if (!alive() || browserBody == null || browser == null || !browser.isShowing()) return;
        browserBody.removeAllViews();
        try {
            if (currentProjectId == null) {
                browserTitle.setText("多人 · 工程文件");
                addHint(browserBody, "先为客户或任务新建项目。微信里右滑空格可选工程，左滑空格启动悬浮截图球。点击悬浮球，用「截图」连续截取聊天，完成后点「截图完成」自动识别并分析。下滑空格查看结果，处理中会在同一页面更新。\n首次使用按系统提示授权悬浮显示和屏幕捕获。图片在本机识别，仅识别文字与本项目资料发送到已配置的 AI 接口；任务完成不会自动弹出结果。「测」保持原有功能。");
                addButton(browserBody, "＋ 新建项目", v -> editProject(null));
                List<ProjectStore.Project> projects = ProjectStore.list(app);
                if (projects.isEmpty()) addHint(browserBody, "还没有项目。可按客户、产品或交付任务分别建立工程文件。");
                for (ProjectStore.Project p : projects) {
                    LinearLayout card = card();
                    List<ProjectStore.Entry> entries = ProjectStore.listEntries(app, p.id);
                    int manuals = 0, chats = 0;
                    for (ProjectStore.Entry e : entries) {
                        if ("manual".equals(e.kind)) manuals++; else if ("chat".equals(e.kind)) chats++;
                    }
                    addButton(card, p.name + "  ›", v -> openProject(p.id));
                    addHint(card, manuals + " 份产品手册 · " + chats + " 条聊天记录");
                    browserBody.addView(card, margin());
                }
                return;
            }
            ProjectStore.Project p = ProjectStore.get(app, currentProjectId);
            if (p == null) {
                currentProjectId = null;
                refreshBrowser();
                return;
            }
            final String projectId = p.id;
            browserTitle.setText(p.name);
            LinearLayout ops = horizontal();
            addWeightedButton(ops, "‹ 项目", v -> openProjects());
            addWeightedButton(ops, "改名", v -> editProject(p));
            addWeightedButton(ops, "删除", v -> confirmDeleteProject(p));
            browserBody.addView(ops);
            addHint(browserBody, "工程文件内的资料独立保存。新增手册或聊天后，可重新分析已有消息，结合最新上下文核对沟通缺口。");
            addHeading(browserBody, "产品手册");
            addButton(browserBody, "＋ 上传手册文件（TXT / MD / DOCX / PDF）", v -> pickManual(projectId));
            addButton(browserBody, "＋ 粘贴产品手册", v -> pasteManual(projectId));
            List<ProjectStore.Entry> entries = ProjectStore.listEntries(app, projectId);
            int manuals = 0;
            for (ProjectStore.Entry e : entries) {
                if (!"manual".equals(e.kind)) continue;
                manuals++;
                addEntryCard(browserBody, e);
            }
            if (manuals == 0) addHint(browserBody, "尚未添加产品手册。分析会说明缺少资料的限制，不会推测产品能力。");
            addHeading(browserBody, "聊天记录与分析");
            addButton(browserBody, "查看截图分析（本工程）", v -> openCaptureResults(projectId));
            addHint(browserBody, "右滑空格选工程，左滑启动悬浮截图球；每次点「截图」截取当前聊天画面，移动聊天后可继续截，最后点「截图完成」自动识别并分析。下滑空格或点上方按钮查看此工程的任务状态和结果。截图识别文字未经人工校对，请留意昵称、时间、顺序及裁剪误差。「测」保持原有输入内容检测功能。");
            int totalChats = 0;
            // Store order is not relied on: show newest messages first.
            List<ProjectStore.Entry> chats = new ArrayList<>();
            for (ProjectStore.Entry e : entries) if ("chat".equals(e.kind)) chats.add(e);
            chats.sort((a, b) -> Long.compare(b.createdAt, a.createdAt));
            for (ProjectStore.Entry e : chats) {
                if (totalChats++ < shownChats) addEntryCard(browserBody, e);
            }
            if (chats.isEmpty()) addHint(browserBody, "此项目还没有导入聊天记录。");
            if (chats.size() > shownChats) addButton(browserBody, "再显示 20 条（共 " + chats.size() + " 条）", v -> {
                shownChats += 20;
                refreshBrowser();
            });
        } catch (RuntimeException e) {
            addHint(browserBody, message(e));
        }
    }

    private void addEntryCard(LinearLayout parent, ProjectStore.Entry e) {
        LinearLayout card = card();
        boolean manual = "manual".equals(e.kind);
        String date = new SimpleDateFormat("MM-dd HH:mm", Locale.CHINA).format(new Date(e.createdAt));
        card.addView(text((manual ? "📄 " : "聊天 · ") + (manual ? e.name : date), 14, MiraTheme.PAGE_INK));
        addHint(card, (manual ? date + " · " : "") + e.text.length() + " 字" + (manual ? "" : " · " + status(e)));
        addHint(card, preview(e.text, 90));
        addButton(card, manual ? "查看手册" : "查看原文与分析", v -> showEntry(e.projectId, e.id));
        parent.addView(card, margin());
    }

    private String status(ProjectStore.Entry e) {
        if ("stale".equals(e.status)) return "资料或聊天有更新，建议重新分析";
        if (e.analysis != null && !e.analysis.trim().isEmpty()) return "已有分析";
        if ("running".equals(e.status) || "analyzing".equals(e.status)) return "分析中";
        if (e.error != null && !e.error.isEmpty()) return "分析未完成，可重试";
        return "待分析";
    }

    private void showEntry(String projectId, String entryId) {
        ProjectStore.Entry entry = ProjectStore.getEntry(app, projectId, entryId);
        if (entry == null) { toast("这条记录已删除"); refreshBrowser(); return; }
        LinearLayout content = vertical();
        boolean manual = "manual".equals(entry.kind);
        addHeading(content, manual ? entry.name : "导入的聊天原文");
        final boolean collapseSource = !manual && entry.text.length() > 500;
        TextView source = text(collapseSource ? entry.text.substring(0, 500) + "…" : entry.text, 14, MiraTheme.PAGE_INK);
        source.setTextIsSelectable(true);
        content.addView(source, margin());
        if (collapseSource) {
            Button toggleSource = button("展开完整原文（" + entry.text.length() + " 字）");
            final boolean[] expanded = {false};
            toggleSource.setOnClickListener(v -> {
                expanded[0] = !expanded[0];
                source.setText(expanded[0] ? entry.text : entry.text.substring(0, 500) + "…");
                toggleSource.setText(expanded[0] ? "收起原文" : "展开完整原文（" + entry.text.length() + " 字）");
            });
            content.addView(toggleSource, margin());
        }
        final TextView report = text("", 14, MiraTheme.PAGE_INK);
        final Button analyze = button(entry.analysis == null || entry.analysis.isEmpty() ? "分析沟通缺口" : "结合最新资料重新分析");
        AlertDialog detail = show(manual ? "产品手册" : "聊天与沟通分析", content, "关闭", null);
        if (!manual) {
            addHeading(content, "沟通分析");
            report.setTextIsSelectable(true);
            content.addView(report, margin());
            renderReport(report, entry);
            addHint(content, "分析会向当前配置的 AI 接口发送此项目的产品手册和聊天上下文。结果仅基于已导入内容，请核对是否在其他沟通中已确认。");
            content.addView(analyze, margin());
            analyze.setOnClickListener(v -> {
                if (!DeepSeekClient.isEnabled(app)) { toast("请先在 DeepSeek 设置中启用 AI 并保存接口和 Key"); return; }
                analyze.setEnabled(false);
                report.setText("正在结合本项目的产品手册与聊天分析…");
                new Thread(() -> {
                    String failure = "";
                    try { ProjectAnalyzer.analyze(app, projectId, entryId); }
                    catch (RuntimeException e) { failure = message(e); }
                    final String error = failure;
                    activity.runOnUiThread(() -> {
                        if (!alive()) return;
                        refreshBrowser();
                        if (!detail.isShowing()) return;
                        analyze.setEnabled(true);
                        ProjectStore.Entry latest = ProjectStore.getEntry(app, projectId, entryId);
                        if (latest == null) { detail.dismiss(); toast("项目或记录已删除，分析结果未保存"); }
                        else if (!error.isEmpty()) report.setText(error + "\n可稍后重试，原文已保存。");
                        else renderReport(report, latest);
                    });
                }, "casamila-project-analysis").start();
            });
        }
        addButton(content, "删除这份" + (manual ? "手册" : "聊天记录"), v -> confirm("删除记录", "将删除这份" + (manual ? "产品手册。" : "聊天及其分析结果。"), () -> {
            try {
                ProjectStore.deleteEntry(app, projectId, entryId);
                detail.dismiss();
                refreshBrowser();
            } catch (RuntimeException e) { toast(message(e)); }
        }));
    }

    private void renderReport(TextView report, ProjectStore.Entry e) {
        String analysis = e.analysis == null ? "" : e.analysis;
        String error = e.error == null ? "" : e.error;
        if (!analysis.isEmpty()) report.setText(("stale".equals(e.status) ? "项目资料或聊天已更新，以下是之前的分析，建议重新分析。\n\n" : "")
                + analysis + (!error.isEmpty() ? "\n\n最近一次分析未完成：" + error : ""));
        else if (!error.isEmpty()) report.setText("分析未完成：" + error + "\n原文已保存，可重试。");
        else report.setText("尚无分析结果。点击下方按钮分析本项目的沟通缺口。");
    }

    private void editProject(ProjectStore.Project project) {
        LinearLayout content = vertical();
        EditText name = input("例如：客户 A · 小程序交付", false);
        name.setText(project == null ? "" : project.name);
        content.addView(name);
        addHint(content, "项目用于隔离不同客户或任务的手册、聊天和分析。");
        AlertDialog dialog = show(project == null ? "新建项目" : "项目改名", content, "取消", null);
        addButton(content, "保存", v -> {
            try {
                if (project == null) {
                    ProjectStore.Project created = ProjectStore.create(app, name.getText().toString());
                    dialog.dismiss();
                    openProject(created.id);
                } else {
                    ProjectStore.rename(app, project.id, name.getText().toString());
                    dialog.dismiss();
                    refreshBrowser();
                }
            } catch (RuntimeException e) { name.setError(message(e)); }
        });
    }

    private void confirmDeleteProject(ProjectStore.Project p) {
        confirm("删除项目", "删除「" + p.name + "」及其中全部产品手册、聊天、分析和本地截图任务？此操作无法撤销。", () -> {
            try {
                ChatCaptureService.cancelProject(app, p.id);
                ChatCaptureStore.removeProject(app, p.id);
                ProjectStore.remove(app, p.id);
                openProjects();
            } catch (RuntimeException e) { toast(message(e)); }
        });
    }

    private void pasteManual(String projectId) {
        LinearLayout content = vertical();
        EditText name = input("产品手册名称", false);
        EditText body = input("长按粘贴产品手册正文", true);
        body.setMinLines(6);
        content.addView(name);
        content.addView(body, margin());
        addHint(content, "单份最多 " + ProjectStore.MAX_TEXT_CHARS + " 字。资料仅保存到当前项目；后续分析时会作为产品依据。");
        AlertDialog dialog = show("粘贴产品手册", content, "取消", null);
        addButton(content, "保存到此项目", v -> {
            try {
                ProjectStore.addManual(app, projectId, name.getText().toString(), body.getText().toString());
                dialog.dismiss();
                refreshBrowser();
                toast("产品手册已保存");
            } catch (RuntimeException e) { toast(message(e)); }
        });
    }

    private void pickManual(String projectId) {
        pendingProjectId = projectId;
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("*/*");
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        intent.putExtra(Intent.EXTRA_MIME_TYPES, new String[]{"text/plain", "text/markdown", "application/pdf",
                "application/vnd.openxmlformats-officedocument.wordprocessingml.document", "application/octet-stream"});
        try { activity.startActivityForResult(intent, REQ_MANUAL); }
        catch (RuntimeException e) { pendingProjectId = null; toast("无法打开文件选择器：" + message(e)); }
    }

    boolean onActivityResult(int requestCode, int resultCode, Intent data) {
        if (captureResults != null && captureResults.onActivityResult(requestCode, resultCode, data)) return true;
        if (requestCode != REQ_MANUAL) return false;
        final String projectId = pendingProjectId;
        pendingProjectId = null;
        if (resultCode != Activity.RESULT_OK || data == null || data.getData() == null) return true;
        if (projectId == null) { toast("导入目标已失效，请重新选择工程文件后上传"); return true; }
        final Uri uri = data.getData();
        toast("正在读取产品手册…");
        new Thread(() -> {
            String outcome;
            try {
                String name = DocParser.nameOf(app, uri);
                String lower = name.toLowerCase(Locale.ROOT);
                if (!(lower.endsWith(".txt") || lower.endsWith(".md") || lower.endsWith(".docx") || lower.endsWith(".pdf")))
                    throw new IllegalArgumentException("请选择 TXT、MD、DOCX 或 PDF 文件");
                DocParser.Result parsed = DocParser.parse(app, uri);
                if (parsed.text == null || parsed.text.trim().isEmpty())
                    throw new IllegalArgumentException(parsed.note.isEmpty() ? "未能读取文件文字" : parsed.note);
                ProjectStore.addManual(app, projectId, name, parsed.text);
                outcome = "产品手册已保存到所选项目 · " + parsed.text.length() + " 字";
                if (parsed.note != null && !parsed.note.isEmpty()) outcome += "\n" + parsed.note;
            } catch (RuntimeException e) { outcome = "手册导入失败：" + message(e); }
            final String result = outcome;
            activity.runOnUiThread(() -> {
                if (!alive()) return;
                toast(result);
                if (browser != null && browser.isShowing()) refreshBrowser();
                else openProject(projectId);
            });
        }, "casamila-project-manual").start();
        return true;
    }

    private void confirm(String title, String message, Runnable action) {
        LinearLayout content = vertical();
        content.addView(text(message, 14, MiraTheme.PAGE_INK));
        AlertDialog dialog = show(title, content, "取消", null);
        addButton(content, "确认删除", v -> { dialog.dismiss(); action.run(); });
    }

    private AlertDialog show(String title, LinearLayout content, String closeText, Runnable closed) {
        TextView heading = text(title, 18, MiraTheme.PAGE_TITLE);
        return showDialog(heading, content, closeText, closed);
    }

    private AlertDialog showDialog(TextView heading, LinearLayout content, String closeText, Runnable closed) {
        heading.setTypeface(null, Typeface.BOLD);
        heading.setPadding(dp(20), dp(18), dp(20), dp(10));
        ScrollView scroll = new ScrollView(activity);
        scroll.setFillViewport(false);
        content.setPadding(dp(18), dp(4), dp(18), dp(12));
        scroll.addView(content);
        AlertDialog dialog = new AlertDialog.Builder(activity).setCustomTitle(heading).setView(scroll)
                .setNegativeButton(closeText, (d, w) -> { if (closed != null) closed.run(); }).create();
        dialogs.add(dialog);
        dialog.setOnDismissListener(d -> dialogs.remove(dialog));
        dialog.show();
        if (dialog.getWindow() != null) dialog.getWindow().setBackgroundDrawable(background(MiraTheme.PAGE_SURFACE));
        dialog.getButton(AlertDialog.BUTTON_NEGATIVE).setTextColor(MiraTheme.PAGE_TITLE);
        return dialog;
    }

    private LinearLayout vertical() {
        LinearLayout view = new LinearLayout(activity);
        view.setOrientation(LinearLayout.VERTICAL);
        return view;
    }
    private LinearLayout horizontal() {
        LinearLayout view = new LinearLayout(activity);
        view.setOrientation(LinearLayout.HORIZONTAL);
        view.setGravity(Gravity.CENTER_VERTICAL);
        return view;
    }
    private LinearLayout card() {
        LinearLayout view = vertical();
        view.setPadding(dp(10), dp(10), dp(10), dp(10));
        view.setBackground(background(MiraTheme.PAGE_BG));
        return view;
    }
    private GradientDrawable background(int color) {
        GradientDrawable drawable = new GradientDrawable();
        drawable.setColor(color);
        drawable.setCornerRadius(dp(12));
        drawable.setStroke(dp(1), MiraTheme.PAGE_LINE);
        return drawable;
    }
    private TextView text(String value, int size, int color) {
        TextView view = new TextView(activity);
        view.setText(value);
        view.setTextSize(size);
        view.setTextColor(color);
        return view;
    }
    private Button button(String label) {
        Button button = new Button(activity);
        button.setAllCaps(false);
        button.setText(label);
        button.setTextSize(13);
        button.setTextColor(MiraTheme.PAGE_TITLE);
        button.setBackground(background(MiraTheme.PAGE_SURFACE));
        button.setPadding(dp(10), dp(8), dp(10), dp(8));
        return button;
    }
    private EditText input(String hint, boolean multiline) {
        EditText input = new EditText(activity);
        input.setTextColor(MiraTheme.PAGE_INK);
        input.setHintTextColor(MiraTheme.PAGE_SUB);
        input.setHint(hint);
        input.setTextSize(14);
        input.setGravity(Gravity.TOP);
        input.setInputType(InputType.TYPE_CLASS_TEXT | (multiline ? InputType.TYPE_TEXT_FLAG_MULTI_LINE : 0));
        input.setSingleLine(!multiline);
        input.setBackground(background(MiraTheme.PAGE_BG));
        input.setPadding(dp(10), dp(8), dp(10), dp(8));
        return input;
    }
    private void addButton(LinearLayout parent, String label, View.OnClickListener listener) {
        Button button = button(label);
        button.setOnClickListener(listener);
        parent.addView(button, margin());
    }
    private void addWeightedButton(LinearLayout parent, String label, View.OnClickListener listener) {
        Button button = button(label);
        button.setOnClickListener(listener);
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(0, -2, 1);
        params.setMargins(dp(2), 0, dp(2), 0);
        parent.addView(button, params);
    }
    private void addHeading(LinearLayout parent, String value) {
        TextView heading = text(value, 16, MiraTheme.PAGE_TITLE);
        heading.setTypeface(null, Typeface.BOLD);
        parent.addView(heading, margin());
    }
    private void addHint(LinearLayout parent, String value) {
        parent.addView(text(value, 12, MiraTheme.PAGE_SUB), margin());
    }
    private LinearLayout.LayoutParams margin() {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        params.topMargin = dp(8);
        return params;
    }
    private String preview(String text, int length) {
        String clean = text.replace('\n', ' ');
        return clean.length() > length ? clean.substring(0, length) + "…" : clean;
    }
    private boolean alive() { return !destroyed && !activity.isFinishing() && !activity.isDestroyed(); }
    private int dp(int value) { return (int) (value * activity.getResources().getDisplayMetrics().density + .5f); }
    private void toast(String value) { if (alive()) Toast.makeText(activity, value, Toast.LENGTH_LONG).show(); }
    private String message(RuntimeException e) { return e.getMessage() == null ? "操作失败，请重试" : e.getMessage(); }
}
