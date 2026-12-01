package com.casamila.ime;

/** Explicit, short lived clipboard capture. No Android dependency, so routing can be tested on JVM. */
final class ProjectCaptureSession {
    static final long TTL_MS = 10 * 60 * 1000L;
    private String projectId = "";
    private String baseline = "";
    private boolean baselineKnown;
    private long baselineStamp;
    private long armedWall;
    private long armedElapsed;
    private long sessionToken;
    private long clipboardGeneration;
    private long armGeneration;
    private long baselineGeneration;
    private long lastChangeElapsed;
    private boolean consumedSinceArm;

    /** Token also protects an asynchronous provider baseline when the same project is selected again. */
    long arm(String id, String currentText, long stamp, long wall, long elapsed) {
        nextToken();
        projectId = id == null ? "" : id;
        baseline = currentText == null ? "" : currentText;
        baselineKnown = !baseline.trim().isEmpty();
        baselineStamp = stamp;
        armedWall = wall;
        armedElapsed = elapsed;
        armGeneration = clipboardGeneration;
        baselineGeneration = clipboardGeneration;
        consumedSinceArm = false;
        return sessionToken;
    }

    String active(long elapsed) {
        if (projectId.isEmpty()) return "";
        if (elapsed < armedElapsed || elapsed - armedElapsed >= TTL_MS) cancel();
        return projectId;
    }

    long token() { return sessionToken; }

    /** Record the real listener event before queueing provider reads; a delayed retry is not an event. */
    void clipboardChanged(long elapsed) {
        clipboardGeneration++;
        lastChangeElapsed = elapsed;
    }

    /** A stale snapshot must never replace a newer baseline, even after selecting the same project again. */
    boolean establishBaseline(long armToken, String text, long stamp) {
        if (projectId.isEmpty() || armToken != sessionToken || consumedSinceArm
                || clipboardGeneration != armGeneration || text == null || text.trim().isEmpty()) return false;
        baseline = text;
        baselineKnown = true;
        baselineStamp = stamp;
        baselineGeneration = clipboardGeneration;
        return true;
    }

    boolean offer(String pkg, String text, long stamp, boolean changed, long elapsed) {
        if (active(elapsed).isEmpty() || !"com.tencent.mm".equals(pkg)
                || text == null || text.trim().isEmpty()) return false;
        if (stamp > 0) {
            if (stamp > baselineStamp && stamp >= armedWall) return true;
            // Some clipboard providers retain an old timestamp. Fall back only after a real
            // post-baseline change event and only when a known original text actually changed.
            // Merely retrying the read or passing changed=true cannot authorize old content.
            return baselineKnown && clipboardGeneration > baselineGeneration
                    && lastChangeElapsed >= armedElapsed && lastChangeElapsed <= elapsed
                    && !text.equals(baseline);
        }
        // API 24/25 have no clipboard timestamp; retain the existing content/change-event path.
        return changed || !text.equals(baseline);
    }

    void consumed(String text, long stamp) {
        baseline = text == null ? "" : text;
        baselineKnown = !baseline.trim().isEmpty();
        baselineStamp = stamp;
        baselineGeneration = clipboardGeneration;
        consumedSinceArm = true;
    }

    void cancel() {
        nextToken();
        projectId = "";
        baseline = "";
        baselineKnown = false;
        baselineStamp = 0;
        armedWall = 0;
        armedElapsed = 0;
        armGeneration = clipboardGeneration;
        baselineGeneration = clipboardGeneration;
        consumedSinceArm = false;
    }

    private void nextToken() { sessionToken = sessionToken == Long.MAX_VALUE ? 1 : sessionToken + 1; }
}
