package com.casamila.ime;

/** Handshake for a user-visible launch page. A service accepting an intent never means the ball is ready. */
final class CaptureLaunchGate {
    static final long TIMEOUT_MS=9000;
    enum Decision { WAIT, READY, FAILED }
    private long began;
    private boolean started;
    private Decision decision=Decision.WAIT;

    void begin(long elapsed) {
        began=elapsed;
        started=true;
        decision=Decision.WAIT;
    }

    Decision check(long elapsed,boolean overlayReady,boolean processing,boolean terminal) {
        if(decision!=Decision.WAIT)return decision;
        if(!started||terminal||elapsed<began||elapsed-began>=TIMEOUT_MS)decision=Decision.FAILED;
        else if(overlayReady||processing)decision=Decision.READY;
        return decision;
    }
}
