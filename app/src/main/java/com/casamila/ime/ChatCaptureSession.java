package com.casamila.ime;

/** Explicit-shot state. Starting a session, receiving frames, or showing a ball never requests a screenshot. */
final class ChatCaptureSession {
    private final int maximum;
    private int count;
    private int state; // 0=capturing, 1=saving explicit shot, 2=processing completed set, 3=stopped
    private long token;
    ChatCaptureSession(int maximum) { this.maximum=maximum; }
    long requestShot() {
        if(state!=0||count>=maximum) return 0;
        state=1; return ++token;
    }
    boolean accepts(long value) { return state==1&&token==value; }
    boolean saved(long value) { if(!accepts(value)) return false; count++; state=0; return true; }
    boolean failed(long value) { if(!accepts(value)) return false; state=0; return true; }
    boolean finish() { if(state!=0||count==0) return false; state=2; token++; return true; }
    void stop() { state=3; token++; }
    boolean capturing() { return state==0||state==1; }
    boolean saving() { return state==1; }
    boolean processing() { return state==2; }
    int count() { return count; }
}
