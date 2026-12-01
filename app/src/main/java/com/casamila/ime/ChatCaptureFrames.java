package com.casamila.ime;

/** Frame-thread-only gate. Retains a post-request frame so a static chat need not change again after UI settling. */
final class ChatCaptureFrames<T> {
    interface Release<T> { void release(T frame); }
    private final Release<T> release;
    private long token;
    private boolean settled;
    private T latest;
    ChatCaptureFrames(Release<T> release) { this.release=release; }
    void begin(long next) { clear();token=next; }
    T offer(long request,T frame) {
        if(request==0||request!=token) { release.release(frame);return null; }
        if(settled) { token=0;return frame; }
        if(latest!=null)release.release(latest);
        latest=frame;return null;
    }
    T settle(long request) {
        if(request==0||request!=token)return null;
        settled=true;
        if(latest==null)return null;
        T frame=latest;latest=null;token=0;return frame;
    }
    void clear() { if(latest!=null)release.release(latest);latest=null;token=0;settled=false; }
}
