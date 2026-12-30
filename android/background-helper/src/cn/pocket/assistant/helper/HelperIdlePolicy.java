package cn.pocket.assistant.helper;

/** A live app connection keeps activation; only ten continuous minutes disconnected expire it. */
final class HelperIdlePolicy {
    private static final long ORPHAN_TIMEOUT_MS = 10 * 60_000L;
    private long disconnectedSince = -1;

    boolean shouldStop(long now, boolean connected) {
        if (connected) { disconnectedSince = -1; return false; }
        if (disconnectedSince < 0) disconnectedSince = now;
        return now - disconnectedSince >= ORPHAN_TIMEOUT_MS;
    }
}
