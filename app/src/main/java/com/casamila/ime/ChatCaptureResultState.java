package com.casamila.ime;

import android.content.Context;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/** A read-only snapshot shared by result surfaces. Reading never starts capture, import or AI. */
public final class ChatCaptureResultState {
    private static final long STARTUP_GRACE_MS = 20000L;
    public final String projectId, title, batchId, status, rawStatus, counts;
    public final String text, analysis, error, entryId;
    public final boolean canRetry;

    private ChatCaptureResultState(String projectId, String title, String batchId, String rawStatus,
                                   String status, String counts, String text, String analysis,
                                   String error, String entryId, boolean canRetry) {
        this.projectId = safe(projectId); this.title = safe(title); this.batchId = safe(batchId);
        this.rawStatus = safe(rawStatus); this.status = safe(status); this.counts = safe(counts);
        this.text = safe(text); this.analysis = safe(analysis); this.error = safe(error);
        this.entryId = safe(entryId); this.canRetry = canRetry;
    }

    public static ChatCaptureResultState read(Context context, String projectId) {
        return read(context, projectId, System.currentTimeMillis());
    }

    static ChatCaptureResultState read(Context context, String requestedProjectId, long now) {
        String selected = safe(requestedProjectId);
        try {
            ChatCaptureStore.Batch batch = selected.isEmpty()
                    ? ChatCaptureStore.latest(context) : ChatCaptureStore.latest(context, selected);
            String target = selected.isEmpty() && batch != null ? batch.projectId : selected;
            ProjectStore.Project project = target.isEmpty() ? null : ProjectStore.get(context, target);
            String title = project == null ? "截图分析" : "截图分析 · " + project.name;
            String id = batch == null ? "" : batch.id;
            String counts = batch == null ? "" : batchCounts(batch);
            String source = batch == null ? "" : safe(batch.text);
            String cached = batch == null ? "" : safe(batch.analysis);
            if (project == null) {
                if (target.isEmpty()) return result(target, title, id, "none", "尚无截图分析", counts,
                        source, "先选择工程，再回到微信左滑空格开始截图；截图完成后，下滑空格查看分析。", "", "", false);
                return result(target, title, id, "missing_project", "原工程已不存在", counts, source,
                        cached.isEmpty() ? "请重新选择有效工程。已有任务中的识别文字仍可在下方核对。" : "【已删除工程的历史分析】\n" + cached,
                        "本轮所属工程已不存在，无法继续分析或重试。", "", false);
            }
            ProjectStore.Entry entry = null;
            boolean historical = batch == null;
            if (batch != null && !safe(batch.entryId).isEmpty())
                entry = ProjectStore.getEntry(context, target, batch.entryId);
            else if (historical) {
                for (ProjectStore.Entry candidate : ProjectStore.listEntries(context, target)) {
                    if (ProjectStore.CHAT.equals(candidate.kind)) { entry = candidate; break; }
                }
            }
            if (historical && entry == null) return result(target, title, "", "none", "尚无截图分析", "",
                    "", "回到微信左滑空格连续截图，点击「截图完成」后，本页会显示识别进度与沟通分析。", "", "", false);
            if (historical) counts = "工程历史聊天 · " + time(entry.createdAt) + "（非本轮截图）";
            boolean serviceRunning = batch != null && ChatCaptureService.isRunning(batch.id);
            boolean batchPending = batch != null && !ChatCaptureStore.terminal(batch.status);
            boolean captureBusy = batchPending && (serviceRunning || now - batch.createdAt < STARTUP_GRACE_MS);
            if (entry == null) {
                if (batch != null && !safe(batch.entryId).isEmpty()) return result(target, title, id,
                        "missing_entry", "对应聊天已删除", counts, source,
                        cached.isEmpty() ? "对应工程聊天已删除，当前没有可继续分析的记录。" : "【已删除聊天的历史分析】\n" + cached,
                        "以下仅为截图任务的历史记录，不代表该聊天仍保存在工程中。", "", false);
                String phase = batch == null ? "none" : safe(batch.status);
                String problem = batch == null ? "" : safe(batch.error);
                if (batchPending && !captureBusy && knownPhase(phase)) {
                    phase = "interrupted";
                    problem = join("截图或分析服务已停止。已有截图与识别文字会保留，请重新开始截图。", problem);
                }
                if ("done".equals(phase) && cached.trim().isEmpty()) {
                    phase = "error";
                    problem = join("任务显示完成，但没有找到分析正文或对应工程聊天，请重新截图后分析。", problem);
                }
                if (!knownPhase(phase)) {
                    phase = "error";
                    problem = join("截图任务状态无法识别，请重新开始截图。", problem);
                }
                return result(target, title, id, phase, label(phase, false), counts, source,
                        cached.isEmpty() ? placeholder(phase) : cached, problem, "", false);
            }
            String entryId = entry.id;
            // The entry is authoritative after a user retries from any surface. Old batch failures must not hide a new report.
            boolean analyzing = ProjectAnalyzer.isRunning(target, entryId);
            if ("analyzing".equals(entry.status) && !analyzing && !captureBusy) {
                // The network worker may have completed between the DAO read and the running check.
                ProjectStore.Entry fresh = ProjectStore.getEntry(context, target, entryId);
                if (fresh == null) return result(target, title, id, "missing_entry", "对应聊天已删除", counts,
                        source, cached.isEmpty() ? "对应工程聊天已删除，当前没有可继续分析的记录。" : "【已删除聊天的历史分析】\n" + cached,
                        "对应聊天刚刚被删除，无法继续分析或重试。", "", false);
                entry = fresh;
            }
            source = safe(entry.text).isEmpty() ? source : entry.text;
            String report = safe(entry.analysis), problem = safe(entry.error), phase = safe(entry.status);
            boolean hasReport = !report.trim().isEmpty();
            if (analyzing || ("analyzing".equals(phase) && captureBusy)
                    || ("pending".equals(phase) && captureBusy)) {
                phase = "analyzing";
                problem = hasReport ? "正在重新分析；下方暂时显示上次保存的分析，完成后会自动更新。" : "";
            } else if ("analyzing".equals(phase)) {
                phase = "interrupted";
                problem = join("上次分析已中断，聊天文字已保存，可点击「重新分析」继续。", problem);
            } else if ("done".equals(phase) && !hasReport) {
                phase = "error";
                problem = join("分析状态为完成，但没有读取到正文，可点击「重新分析」重试。", problem);
            } else if ("stale".equals(phase)) {
                problem = join("工程资料或聊天已更新，以下已有分析可能过时，请重新分析。", problem);
            } else if ("error".equals(phase)) {
                // A valid failure state may already explain the exact API or response problem.
                // Keep it intact instead of falling through to the unknown-status warning.
                if (problem.isEmpty()) problem = "分析未完成，聊天文字已保存，可点击「重新分析」重试。";
            } else if (!"done".equals(phase) && !"pending".equals(phase)) {
                phase = "error";
                problem = join("没有读取到有效分析状态，聊天文字已保存，可重新分析。", problem);
            }
            boolean canRetry = !captureBusy && !analyzing && !"analyzing".equals(phase)
                    && (!hasReport || "error".equals(phase) || "stale".equals(phase) || "interrupted".equals(phase));
            if (hasReport && !"done".equals(phase))
                report = "【" + ("stale".equals(phase) ? "已有分析可能过时" : "上次保存的分析") + "】\n" + report;
            return result(target, title, id, phase, label(phase, historical), counts, source,
                    hasReport ? report : placeholder(phase), problem, entryId, canRetry);
        } catch (RuntimeException e) {
            String detail = safe(e.getMessage());
            return result(selected, "截图分析", "", "read_error", "分析状态读取失败", "", "",
                    "当前未能读取分析结果，请稍后重新打开；本页不会自动重新提交聊天或调用AI。",
                    detail.isEmpty() ? "请稍后重试读取结果。" : detail, "", false);
        }
    }

    private static ChatCaptureResultState result(String projectId, String title, String batchId, String rawStatus,
                                                 String status, String counts, String text, String analysis,
                                                 String error, String entryId, boolean canRetry) {
        return new ChatCaptureResultState(projectId, title, batchId, rawStatus, status, counts, text,
                analysis, error, entryId, canRetry);
    }

    private static String batchCounts(ChatCaptureStore.Batch batch) {
        int captured = Math.max(0, batch.count), total = batch.total > 0 ? batch.total : captured;
        return "本轮 " + time(batch.createdAt) + " · 已截 " + captured + " 张 · 已处理 "
                + Math.max(0, batch.processed) + " / " + Math.max(0, total) + " 张";
    }
    private static String time(long value) { return new SimpleDateFormat("MM-dd HH:mm", Locale.CHINA).format(new Date(value)); }
    private static boolean knownPhase(String value) {
        return "capturing".equals(value) || "recognizing".equals(value) || "analyzing".equals(value)
                || "done".equals(value) || "error".equals(value) || "cancelled".equals(value) || "interrupted".equals(value);
    }
    private static String label(String phase, boolean historical) {
        String prefix = historical ? "工程历史聊天 · " : "";
        switch (safe(phase)) {
            case "capturing": return "正在连续截图";
            case "recognizing": return "正在识别截图文字";
            case "analyzing": return prefix + "正在分析沟通问题";
            case "done": return prefix + "分析已完成";
            case "stale": return prefix + "已有分析需要更新";
            case "pending": return prefix + "文字已保存，等待分析";
            case "error": return prefix + "分析未完成";
            case "cancelled": return "本轮截图已取消";
            case "interrupted": return prefix + "本轮处理已中断";
            default: return "尚无截图分析";
        }
    }
    private static String placeholder(String phase) {
        switch (safe(phase)) {
            case "capturing": return "点击悬浮球连续截图，结束后选择「截图完成」，才会开始识别和分析。";
            case "recognizing": return "正在按截图顺序提取文字，完成后会自动分析；本页会自动更新。";
            case "analyzing": return "正在结合工程手册和聊天分析沟通问题，结果将在本页自动显示。";
            case "pending": return "聊天文字已保存在工程中，可以点击「重新分析」生成沟通分析。";
            case "error": return "本次尚未得到分析正文，请查看上方具体原因。已识别文字仍保留在下方。";
            case "cancelled": return "本轮已取消，尚无分析结果；已有截图与识别文字仍会保留。";
            case "interrupted": return "本轮尚未完成。聊天已入库时可重新分析；未入库时请重新截图。";
            case "stale": return "工程资料或聊天已更新，请重新分析。";
            default: return "当前尚无分析正文，请查看任务状态和提示。";
        }
    }
    private static String safe(String value) { return value == null ? "" : value; }
    private static String join(String first, String second) {
        return first.isEmpty() ? second : second.isEmpty() || first.equals(second) ? first : first + "\n" + second;
    }
}
