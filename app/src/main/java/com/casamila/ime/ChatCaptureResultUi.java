package com.casamila.ime;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.text.SimpleDateFormat;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Date;
import java.util.Locale;

/** Read-only, manually opened view. Capture/OCR/AI are driven by the capture service, never by polling. */
final class ChatCaptureResultUi {
    private static final int REQ_EXPORT_SCREENSHOT = 2420;
    private static final long MAX_PREVIEW_PIXELS = 1500000L;
    private final Activity activity;
    private final Runnable chooseProject;
    private final Handler main = new Handler(Looper.getMainLooper());
    private AlertDialog dialog;
    private TextView heading, status, counts, error, report, original;
    private Button toggleOriginal, start, preview, testOcr;
    private String filterProjectId, batchId = "", originalText = "", targetProjectId;
    private boolean expanded, closed;
    private final ArrayList<AlertDialog> extraDialogs = new ArrayList<>();
    private long viewGeneration, previewGeneration;
    private String pendingExportBatchId = "";
    private int pendingExportIndex = -1;
    private boolean selfTesting;
    private final Runnable poll = new Runnable() {
        @Override public void run() {
            if (!alive() || dialog == null || !dialog.isShowing()) return;
            refresh();
            main.postDelayed(this, 700);
        }
    };

    ChatCaptureResultUi(Activity activity, Runnable chooseProject) {
        this.activity = activity;
        this.chooseProject = chooseProject;
    }

    void open(String projectId) {
        if (!alive()) return;
        dismiss();
        filterProjectId = projectId == null || projectId.isEmpty() ? null : projectId;
        targetProjectId = filterProjectId;
        batchId = ""; originalText = ""; expanded = false;

        heading = text("截图分析", 18, MiraTheme.PAGE_TITLE);
        heading.setTypeface(null, Typeface.BOLD);
        heading.setPadding(dp(18), dp(18), dp(18), dp(10));
        LinearLayout content = column();
        content.setPadding(dp(18), dp(6), dp(18), dp(14));
        status = text("正在读取任务状态…", 15, MiraTheme.PAGE_INK);
        status.setTypeface(null, Typeface.BOLD);
        content.addView(status, margin());
        counts = text("", 12, MiraTheme.PAGE_SUB);
        content.addView(counts, margin());
        error = text("", 13, MiraTheme.PAGE_ERR);
        content.addView(error, margin());
        preview = button("查看本轮实际截图");
        preview.setEnabled(false);
        preview.setOnClickListener(v -> chooseScreenshot());
        content.addView(preview, margin());
        testOcr = button("测试本机文字识别");
        testOcr.setEnabled(!selfTesting);
        testOcr.setOnClickListener(v -> runOcrSelfTest());
        content.addView(testOcr, margin());
        addHeading(content, "沟通分析");
        report = text("", 14, MiraTheme.PAGE_INK);
        report.setTextIsSelectable(true);
        content.addView(report, margin());
        content.addView(text("截图文字未经人工校对，昵称、时间、左右发言顺序及去边结果可能有误，请结合原截图核对。任务完成不会自动打开此页面。", 12, MiraTheme.PAGE_SUB), margin());
        addHeading(content, "本轮实际识别的文字");
        original = text("", 13, MiraTheme.PAGE_INK);
        original.setTextIsSelectable(true);
        content.addView(original, margin());
        toggleOriginal = button("展开完整识别文字");
        toggleOriginal.setOnClickListener(v -> { expanded = !expanded; renderOriginal(); });
        content.addView(toggleOriginal, margin());
        renderOriginal();
        start = button("开始新一轮截图");
        start.setOnClickListener(v -> startCapture());
        content.addView(start, margin());
        Button projects = button("选择 / 管理工程项目");
        projects.setOnClickListener(v -> { dismiss(); if (chooseProject != null) chooseProject.run(); });
        content.addView(projects, margin());
        ScrollView scroll = new ScrollView(activity);
        scroll.addView(content);
        dialog = new AlertDialog.Builder(activity).setCustomTitle(heading).setView(scroll)
                .setNegativeButton("关闭", (d, w) -> {}).create();
        dialog.setOnDismissListener(d -> { main.removeCallbacks(poll); dismissExtras(); });
        dialog.show();
        if (dialog.getWindow() != null) dialog.getWindow().setBackgroundDrawable(background(MiraTheme.PAGE_SURFACE));
        dialog.getButton(AlertDialog.BUTTON_NEGATIVE).setTextColor(MiraTheme.PAGE_TITLE);
        poll.run();
    }

    void resume() {
        if (dialog == null || !dialog.isShowing() || !alive()) return;
        main.removeCallbacks(poll);
        poll.run();
    }

    boolean isShowing() { return dialog != null && dialog.isShowing(); }
    String projectFilter() { return filterProjectId; }

    void save(Bundle state) {
        state.putString("capture_export_batch", pendingExportBatchId);
        state.putInt("capture_export_index", pendingExportIndex);
    }

    void restore(Bundle state) {
        if (state == null) return;
        pendingExportBatchId = safe(state.getString("capture_export_batch"));
        pendingExportIndex = state.getInt("capture_export_index", -1);
    }

    boolean onActivityResult(int requestCode, int resultCode, Intent data) {
        if (requestCode != REQ_EXPORT_SCREENSHOT) return false;
        final String selectedBatch = pendingExportBatchId;
        final int selectedIndex = pendingExportIndex;
        pendingExportBatchId = ""; pendingExportIndex = -1;
        if (resultCode != Activity.RESULT_OK || data == null || data.getData() == null) return true;
        final Uri destination = data.getData();
        if (!"content".equals(destination.getScheme()) || selectedBatch.isEmpty() || selectedIndex < 0) {
            toast("导出目标或原截图已失效，请重新选择截图后导出");
            return true;
        }
        new Thread(() -> {
            String problem = "";
            try {
                File source = screenshotFile(selectedBatch, selectedIndex);
                try (InputStream in = new FileInputStream(source);
                     OutputStream out = activity.getApplicationContext().getContentResolver().openOutputStream(destination, "wt")) {
                    if (out == null) throw new IOException("无法写入所选文件");
                    byte[] buffer = new byte[65536]; int size;
                    while ((size = in.read(buffer)) != -1) out.write(buffer, 0, size);
                    out.flush();
                }
            } catch (Exception e) { problem = readable(e, "原图导出失败，请重新选择保存位置"); }
            final String failure = problem;
            main.post(() -> { if (alive()) toast(failure.isEmpty() ? "原始PNG截图已保存到所选位置" : failure); });
        }, "casamila-export-capture").start();
        return true;
    }

    void close() { closed = true; dismiss(); }

    private void dismiss() {
        viewGeneration++;
        main.removeCallbacks(poll);
        dismissExtras();
        if (dialog != null) dialog.dismiss();
        dialog = null;
    }

    private void dismissExtras() {
        previewGeneration++;
        for (AlertDialog extra : new ArrayList<>(extraDialogs)) extra.dismiss();
        extraDialogs.clear();
    }

    private void chooseScreenshot() {
        if (!alive() || dialog == null || !dialog.isShowing() || batchId.isEmpty()) return;
        final ChatCaptureStore.Batch selected = ChatCaptureStore.get(activity, batchId);
        if (selected == null || selected.images.isEmpty()) { toast("本轮没有保存的截图"); return; }
        dismissExtras();
        TextView title = text("查看原始截图 · 共 " + selected.images.size() + " 张", 17, MiraTheme.PAGE_TITLE);
        title.setPadding(dp(18), dp(16), dp(18), dp(8));
        LinearLayout choices = column(); choices.setPadding(dp(14), 0, dp(14), dp(10));
        for (int i = 0; i < selected.images.size(); i++) {
            final int position = i;
            Button item = button("第 " + (i + 1) + " 张实际截图");
            item.setOnClickListener(v -> showScreenshot(selected.id, position));
            choices.addView(item, margin());
        }
        ScrollView list = new ScrollView(activity); list.addView(choices);
        AlertDialog choice = new AlertDialog.Builder(activity).setCustomTitle(title)
                .setView(list)
                .setNegativeButton("取消", (d, w) -> {}).create();
        extraDialogs.add(choice);
        choice.setOnDismissListener(d -> extraDialogs.remove(choice));
        choice.show();
        styleDialog(choice);
    }

    private void showScreenshot(String selectedBatch, int selectedIndex) {
        if (!alive() || dialog == null || !dialog.isShowing()) return;
        dismissExtras();
        final long generation = previewGeneration;
        final long owner = viewGeneration;
        LinearLayout content = column(); content.setPadding(dp(16), dp(8), dp(16), dp(14));
        TextView note = text("这是浮球保存的原始画面，尚未去边。请核对是否确实截到了微信聊天。", 13, MiraTheme.PAGE_SUB);
        content.addView(note, margin());
        TextView diagnostics = text("正在读取第 " + (selectedIndex + 1) + " 张原图…", 13, MiraTheme.PAGE_INK);
        diagnostics.setTextIsSelectable(true); content.addView(diagnostics, margin());
        ImageView picture = new ImageView(activity);
        picture.setAdjustViewBounds(true); picture.setScaleType(ImageView.ScaleType.FIT_CENTER);
        picture.setBackgroundColor(Color.WHITE); picture.setContentDescription("第 " + (selectedIndex + 1) + " 张原始截图");
        content.addView(picture, margin());
        Button export = button("导出这张原图用于排查"); export.setEnabled(false);
        export.setOnClickListener(v -> requestExport(selectedBatch, selectedIndex));
        content.addView(export, margin());
        ScrollView scroll = new ScrollView(activity); scroll.addView(content);
        TextView title = text("原始截图 · 第 " + (selectedIndex + 1) + " 张", 17, MiraTheme.PAGE_TITLE);
        title.setPadding(dp(18), dp(16), dp(18), dp(8));
        AlertDialog previewDialog = new AlertDialog.Builder(activity).setCustomTitle(title).setView(scroll)
                .setNegativeButton("关闭", (d, w) -> {}).create();
        final Bitmap[] displayed = {null};
        extraDialogs.add(previewDialog);
        previewDialog.setOnDismissListener(d -> {
            extraDialogs.remove(previewDialog);
            if (generation == previewGeneration) previewGeneration++;
            picture.setImageDrawable(null);
            recycle(displayed[0]); displayed[0] = null;
        });
        previewDialog.show(); styleDialog(previewDialog);
        new Thread(() -> {
            Preview image = null; String problem = ""; boolean hasOriginal = false;
            try {
                File source = screenshotFile(selectedBatch, selectedIndex);
                hasOriginal = true;
                image = decodeScreenshot(source);
            }
            catch (Exception | OutOfMemoryError e) { problem = readable(e, "原图读取失败，请尝试导出原图排查"); }
            final Preview decoded = image; final String failure = problem; final boolean available = hasOriginal;
            main.post(() -> {
                if (!alive() || owner != viewGeneration || generation != previewGeneration || !previewDialog.isShowing()) {
                    if (decoded != null) recycle(decoded.bitmap);
                    return;
                }
                export.setEnabled(available);
                if (decoded == null) { diagnostics.setText(failure); return; }
                displayed[0] = decoded.bitmap;
                diagnostics.setText(decoded.details);
                picture.setImageBitmap(decoded.bitmap);
                export.setEnabled(true);
            });
        }, "casamila-preview-capture").start();
    }

    private void requestExport(String selectedBatch, int selectedIndex) {
        if (!alive()) return;
        if (!pendingExportBatchId.isEmpty()) { toast("已有原图正在选择保存位置，请先完成或取消"); return; }
        try {
            screenshotFile(selectedBatch, selectedIndex);
            Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("image/png");
            intent.putExtra(Intent.EXTRA_TITLE, "chat-capture-" + (selectedIndex + 1) + ".png");
            pendingExportBatchId = selectedBatch; pendingExportIndex = selectedIndex;
            activity.startActivityForResult(intent, REQ_EXPORT_SCREENSHOT);
        } catch (Exception e) {
            pendingExportBatchId = ""; pendingExportIndex = -1;
            toast(readable(e, "无法选择原图保存位置"));
        }
    }

    private File screenshotFile(String selectedBatch, int selectedIndex) throws IOException {
        ChatCaptureStore.Batch batch = ChatCaptureStore.get(activity.getApplicationContext(), selectedBatch);
        if (batch == null || selectedIndex < 0 || selectedIndex >= batch.images.size())
            throw new IOException("这张截图已不在本轮记录中，可能已被清理或删除");
        File directory = ChatCaptureStore.directory(activity.getApplicationContext(), batch.id).getCanonicalFile();
        File image = new File(batch.images.get(selectedIndex)).getCanonicalFile();
        if (!image.getPath().startsWith(directory.getPath() + File.separator)
                || !image.getName().toLowerCase(Locale.ROOT).endsWith(".png") || !image.isFile())
            throw new IOException("原始截图不存在或路径不属于本轮记录");
        return image;
    }

    private static final class Preview {
        final Bitmap bitmap; final String details;
        Preview(Bitmap bitmap, String details) { this.bitmap = bitmap; this.details = details; }
    }

    private Preview decodeScreenshot(File source) throws IOException {
        BitmapFactory.Options bounds = new BitmapFactory.Options(); bounds.inJustDecodeBounds = true;
        BitmapFactory.decodeFile(source.getPath(), bounds);
        if (bounds.outWidth < 1 || bounds.outHeight < 1 || bounds.outWidth > 100000 || bounds.outHeight > 100000)
            throw new IOException("原图尺寸无法读取，请导出原图排查");
        int sample = 1;
        while (((bounds.outWidth + (long) sample - 1) / sample) * ((bounds.outHeight + (long) sample - 1) / sample) > MAX_PREVIEW_PIXELS)
            sample *= 2;
        BitmapFactory.Options options = new BitmapFactory.Options();
        options.inSampleSize = sample; options.inScaled = false; options.inPreferredConfig = Bitmap.Config.ARGB_8888;
        Bitmap bitmap = BitmapFactory.decodeFile(source.getPath(), options);
        if (bitmap == null) throw new IOException("原始PNG图片无法解码");
        try {
            int min = 255, max = 0, minAlpha = 255, maxAlpha = 0;
            int nearBlack = 0, nearWhite = 0, transparent = 0, samples = 0;
            int[] row = new int[bitmap.getWidth()];
            int stepX = Math.max(1, bitmap.getWidth() / 64), stepY = Math.max(1, bitmap.getHeight() / 64);
            for (int y = 0; y < bitmap.getHeight(); y += stepY) {
                bitmap.getPixels(row, 0, bitmap.getWidth(), 0, y, bitmap.getWidth(), 1);
                for (int x = 0; x < bitmap.getWidth(); x += stepX) {
                    int pixel = row[x], alpha = Color.alpha(pixel);
                    int light = (77 * Color.red(pixel) + 150 * Color.green(pixel) + 29 * Color.blue(pixel)) >> 8;
                    min = Math.min(min, light); max = Math.max(max, light);
                    minAlpha = Math.min(minAlpha, alpha); maxAlpha = Math.max(maxAlpha, alpha);
                    if (light <= 8) nearBlack++; if (light >= 247) nearWhite++; if (alpha <= 8) transparent++; samples++;
                }
            }
            String details = "原始尺寸 " + bounds.outWidth + " × " + bounds.outHeight + " 像素 · " + Math.max(1, source.length() / 1024) + " KB"
                    + "\n预览尺寸 " + bitmap.getWidth() + " × " + bitmap.getHeight() + "（仅预览缩小，导出仍为原图）"
                    + "\n像素抽样：亮度 " + min + "–" + max + "，透明度 " + minAlpha + "–" + maxAlpha
                    + "\n近黑 " + percentage(nearBlack, samples) + "% · 近白 " + percentage(nearWhite, samples) + "% · 近透明 " + percentage(transparent, samples) + "%";
            if (transparent * 100L > samples * 95L) details += "\n画面大部分透明，请核对下方是否能看到实际聊天。";
            else if ((nearBlack * 100L > samples * 98L) || (nearWhite * 100L > samples * 98L))
                details += "\n抽样画面接近单色，请核对是否截到了空白或黑屏。";
            return new Preview(bitmap, details);
        } catch (RuntimeException | OutOfMemoryError e) { recycle(bitmap); throw e; }
    }

    private void runOcrSelfTest() {
        if (!alive() || selfTesting || dialog == null || !dialog.isShowing()) return;
        selfTesting = true; testOcr.setEnabled(false);
        final long owner = viewGeneration;
        LinearLayout content = column(); content.setPadding(dp(18), dp(8), dp(18), dp(16));
        TextView result = text("正在用本机生成的测试文字检查识别组件…\n本测试不读取聊天截图，也不调用AI接口。", 14, MiraTheme.PAGE_INK);
        result.setTextIsSelectable(true); content.addView(result);
        TextView title = text("本机文字识别测试", 17, MiraTheme.PAGE_TITLE);
        title.setPadding(dp(18), dp(16), dp(18), dp(8));
        AlertDialog test = new AlertDialog.Builder(activity).setCustomTitle(title).setView(content)
                .setNegativeButton("关闭", (d, w) -> {}).create();
        extraDialogs.add(test); test.setOnDismissListener(d -> extraDialogs.remove(test));
        test.show(); styleDialog(test);
        new Thread(() -> {
            String answer;
            try { answer = ChatScreenshotOcr.selfTest(); }
            catch (Exception | OutOfMemoryError e) { answer = readable(e, "本机识别测试未能完成"); }
            final String outcome = answer;
            main.post(() -> {
                selfTesting = false;
                if (!alive()) return;
                if (testOcr != null) testOcr.setEnabled(true);
                if (owner != viewGeneration) return;
                if (test.isShowing()) result.setText(outcome);
            });
        }, "casamila-ocr-self-test").start();
    }

    private void styleDialog(AlertDialog target) {
        if (target.getWindow() != null) target.getWindow().setBackgroundDrawable(background(MiraTheme.PAGE_SURFACE));
        Button negative = target.getButton(AlertDialog.BUTTON_NEGATIVE);
        if (negative != null) negative.setTextColor(MiraTheme.PAGE_TITLE);
    }

    private static int percentage(int numerator, int denominator) { return denominator == 0 ? 0 : (int) ((numerator * 100L + denominator / 2) / denominator); }
    private static void recycle(Bitmap bitmap) { if (bitmap != null && !bitmap.isRecycled()) bitmap.recycle(); }
    private static String readable(Throwable e, String fallback) { String message = e.getMessage(); return message == null || message.isEmpty() ? fallback : fallback + "：" + message; }
    private void toast(String value) { if (alive()) Toast.makeText(activity, value, Toast.LENGTH_LONG).show(); }

    private void refresh() {
        try {
            ChatCaptureStore.Batch batch = filterProjectId == null
                    ? ChatCaptureStore.latest(activity) : ChatCaptureStore.latest(activity, filterProjectId);
            targetProjectId = filterProjectId != null ? filterProjectId : batch == null ? null : batch.projectId;
            ProjectStore.Project project = targetProjectId == null ? null : ProjectStore.get(activity, targetProjectId);
            heading.setText(project == null ? "截图分析" : "截图分析 · " + project.name);
            start.setEnabled(project != null);
            if (batch == null) {
                preview.setEnabled(false);
                status.setText("当前未找到截图任务");
                counts.setText("");
                error.setVisibility(View.GONE);
                if (targetProjectId != null && project == null) {
                    report.setText("所选工程已不存在，请重新选择工程后开始截图。");
                } else {
                    report.setText("先回到微信，左滑空格启动悬浮截图球。连续截图后点「截图完成」，系统会自动识别和分析；下滑空格可查看进度与结果。此前已保存的分析仍可在工程聊天记录中查看。");
                }
                setOriginal("");
                return;
            }
            if (!batch.id.equals(batchId)) { batchId = batch.id; expanded = false; }
            preview.setEnabled(!batch.images.isEmpty());
            int captured = Math.max(0, batch.count);
            int total = batch.total > 0 ? batch.total : captured;
            String time = new SimpleDateFormat("MM-dd HH:mm", Locale.CHINA).format(new Date(batch.createdAt));
            counts.setText("本轮 " + time + " · 已截 " + captured + " 张 · 已处理 " + Math.max(0, batch.processed) + " / " + Math.max(0, total) + " 张");
            status.setText(statusText(batch.status));
            String analysis = safe(batch.analysis), problem = safe(batch.error);
            if (!safe(batch.entryId).isEmpty() && !safe(batch.projectId).isEmpty()) {
                ProjectStore.Entry entry = ProjectStore.getEntry(activity, batch.projectId, batch.entryId);
                if (entry != null) {
                    // The archive can be re-analyzed later. A saved task snapshot must not mask its live report.
                    analysis = safe(entry.analysis);
                    if ("stale".equals(entry.status)) problem = join("工程资料或聊天已更新，以下分析可能过时，请在工程内重新分析。", problem);
                    if (!safe(entry.error).isEmpty() && !problem.contains(entry.error)) problem = join(problem, entry.error);
                    if ("analyzing".equals(entry.status)) problem = join("这条工程聊天正在重新分析，当前显示的是已保存内容。", problem);
                } else problem = join("对应的工程聊天已删除；以下仅是本轮截图任务的历史快照，不代表该聊天仍在工程中。", problem);
            }
            if (project == null) problem = "本轮所属工程已不存在。已有任务记录仍可查看，请选择有效工程后开始新一轮。"
                    + (problem.isEmpty() ? "" : "\n" + problem);
            if (!ChatCaptureStore.terminal(batch.status) && System.currentTimeMillis() - batch.createdAt > 20000
                    && !ChatCaptureService.isRunning(batch.id)) {
                problem = join("截图服务当前未运行，本轮可能已中断或仍在等待系统授权。请完成授权，或开始新一轮；本页不会自行重新启动截图或AI。", problem);
            }
            error.setVisibility(problem.isEmpty() ? View.GONE : View.VISIBLE);
            setTextIfChanged(error, problem);
            if (!analysis.isEmpty()) setTextIfChanged(report, analysis);
            else setTextIfChanged(report, pendingText(batch.status));
            setOriginal(safe(batch.text));
        } catch (RuntimeException e) {
            status.setText("截图任务状态读取失败");
            error.setVisibility(View.VISIBLE);
            setTextIfChanged(error, e.getMessage() == null ? "请稍后重试或重新打开结果页" : e.getMessage());
            if (report.getText().length() == 0) report.setText("当前尚未读取到分析结果，页面会继续尝试更新。");
        }
    }

    private String statusText(String value) {
        switch (safe(value)) {
            case "capturing": return "正在连续截图";
            case "recognizing": return "正在本机识别截图文字";
            case "analyzing": return "正在结合工程资料分析";
            case "done": return "本轮截图分析已完成";
            case "error": return "本轮处理未完成，请查看原因";
            case "cancelled": return "本轮截图已取消";
            default: return "正在读取截图任务状态";
        }
    }

    private String pendingText(String value) {
        switch (safe(value)) {
            case "capturing": return "回到微信，点击悬浮球，用「截图」连续截取需要的聊天画面。截取完后点「截图完成」，才会开始识别和分析。";
            case "recognizing": return "正在按截图顺序提取文字，完成后会自动开始分析，本页会更新。原图片不会自动发送到AI。";
            case "analyzing": return "正在分析已识别的聊天文字，结果将在本页更新；可关闭页面稍后再查看。";
            case "error": return "本轮尚未得到分析结果，请查看上方失败原因。已有识别文字会保留在下方；已保存的聊天也可在工程内查看。";
            case "cancelled": return "截图任务已取消，尚无本轮分析结果。可重新开始截图。";
            case "done": return "本轮处理已结束，但尚未读取到分析正文，请查看上方提示。";
            default: return "任务正在准备，状态会在本页自动更新。";
        }
    }

    private void setOriginal(String value) {
        if (originalText.equals(value)) return;
        originalText = value;
        renderOriginal();
    }

    private void renderOriginal() {
        if (originalText.isEmpty()) original.setText("当前尚无识别文字；完成截图并识别后，这里显示实际送入分析的原文。");
        else original.setText(expanded || originalText.length() <= 800 ? originalText : originalText.substring(0, 800) + "…");
        toggleOriginal.setVisibility(originalText.length() > 800 ? View.VISIBLE : View.GONE);
        toggleOriginal.setText(expanded ? "收起识别文字" : "展开完整识别文字（" + originalText.length() + " 字）");
    }

    private void startCapture() {
        try {
            if (targetProjectId == null || ProjectStore.get(activity, targetProjectId) == null) {
                Toast.makeText(activity, "请先选择一个有效工程项目", Toast.LENGTH_LONG).show();
                return;
            }
            Intent intent = new Intent(activity, ChatCaptureActivity.class);
            intent.putExtra("project_id", targetProjectId);
            dismiss();
            activity.startActivity(intent);
        } catch (RuntimeException e) {
            Toast.makeText(activity, "无法开始截图，请稍后重试", Toast.LENGTH_LONG).show();
        }
    }

    private void addHeading(LinearLayout parent, String value) {
        TextView title = text(value, 15, MiraTheme.PAGE_TITLE); title.setTypeface(null, Typeface.BOLD);
        parent.addView(title, margin());
    }
    private LinearLayout column() { LinearLayout view = new LinearLayout(activity); view.setOrientation(LinearLayout.VERTICAL); return view; }
    private TextView text(String value, int size, int color) { TextView view = new TextView(activity); view.setText(value); view.setTextSize(size); view.setTextColor(color); return view; }
    private Button button(String value) {
        Button view = new Button(activity); view.setAllCaps(false); view.setText(value); view.setTextSize(13);
        view.setTextColor(MiraTheme.PAGE_TITLE); view.setBackground(background(MiraTheme.PAGE_BG)); view.setPadding(dp(10), dp(8), dp(10), dp(8)); return view;
    }
    private GradientDrawable background(int color) { GradientDrawable view = new GradientDrawable(); view.setColor(color); view.setCornerRadius(dp(12)); view.setStroke(dp(1), MiraTheme.PAGE_LINE); return view; }
    private LinearLayout.LayoutParams margin() { LinearLayout.LayoutParams value = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT); value.topMargin = dp(8); return value; }
    private void setTextIfChanged(TextView view, String value) { if (!view.getText().toString().equals(value)) view.setText(value); }
    private boolean alive() { return !closed && !activity.isFinishing() && !activity.isDestroyed(); }
    private int dp(int value) { return (int) (value * activity.getResources().getDisplayMetrics().density + .5f); }
    private static String safe(String value) { return value == null ? "" : value; }
    private static String join(String first, String second) { return first.isEmpty() ? second : second.isEmpty() ? first : first + "\n" + second; }
}
