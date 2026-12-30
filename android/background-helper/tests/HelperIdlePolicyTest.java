package cn.pocket.assistant.helper;

public final class HelperIdlePolicyTest {
    private static void check(boolean condition, String description) {
        if (!condition) throw new AssertionError(description);
    }
    public static void main(String[] args) {
        HelperIdlePolicy idle = new HelperIdlePolicy();
        check(!idle.shouldStop(0, true), "Initial connection remains alive");
        check(!idle.shouldStop(86_400_000, true), "A connected app survives a day without requests");
        check(!idle.shouldStop(86_400_001, false), "Disconnection starts its own grace period");
        check(!idle.shouldStop(86_999_999, false), "A short interruption must not expire activation");
        check(!idle.shouldStop(87_000_000, true), "Reconnection clears the orphan deadline");
        check(!idle.shouldStop(100_000_000, false), "A later interruption gets a full grace period");
        check(!idle.shouldStop(100_599_999, false), "Do not expire early");
        check(idle.shouldStop(100_600_000, false), "A continuously orphaned helper is reclaimed");
        System.out.println("Helper idle lifecycle: 8 checks passed");
    }
}
