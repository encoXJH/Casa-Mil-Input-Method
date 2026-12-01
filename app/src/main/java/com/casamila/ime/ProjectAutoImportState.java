package com.casamila.ime;

/**
 * 当前自动导入任务的状态，与键盘 View 的显隐、重建及采集会话的到期时间分开保存。
 * 仅在主线程访问；后台结果通过 token 回到主线程，取消后的迟到结果不能恢复旧界面。
 */
final class ProjectAutoImportState {
    private long token;
    private boolean busy;
    private String projectId = "";
    private String text = "";
    private long stamp;
    private String entryId = "";
    private String error = "";
    private boolean duplicate;

    /** 重复的窗口/剪贴板回调不能同时启动第二个任务。返回 0 表示已有任务在进行。 */
    long begin(String projectId, String text, long stamp) {
        if (busy) return 0;
        nextToken();
        this.projectId = safe(projectId);
        this.text = safe(text);
        this.stamp = stamp;
        entryId = "";
        error = "";
        duplicate = false;
        busy = true;
        return token;
    }

    /** 保存本次结果供再次打开键盘时显示；不会接纳旧任务或重复的完成回调。 */
    boolean complete(long completedToken, String entryId, String error, boolean duplicate) {
        if (!busy || completedToken != token) return false;
        this.entryId = safe(entryId);
        this.error = safe(error);
        this.duplicate = duplicate;
        busy = false;
        return true;
    }

    boolean busy() { return busy; }
    String projectId() { return projectId; }
    String text() { return text; }
    long stamp() { return stamp; }
    String entryId() { return entryId; }
    String error() { return error; }
    boolean duplicate() { return duplicate; }
    long token() { return token; }
    boolean hasRecord() { return !entryId.isEmpty(); }
    boolean hasContent() { return !projectId.isEmpty() && (busy || hasRecord() || !error.isEmpty()); }

    /** 只有主动结束、切换项目或离开允许场景才清除；暂时收起键盘不调用此方法。 */
    void clear() {
        nextToken();
        busy = false;
        projectId = "";
        text = "";
        stamp = 0;
        entryId = "";
        error = "";
        duplicate = false;
    }

    private void nextToken() { token = token == Long.MAX_VALUE ? 1 : token + 1; }
    private static String safe(String value) { return value == null ? "" : value; }
}
