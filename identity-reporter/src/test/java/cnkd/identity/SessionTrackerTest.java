package cnkd.identity;

/**
 * 会话配对测试 —— 代打判定的核心证据链。
 *
 * <p>验证「进服 / 离服」能正确配对，并且离服记录带有可用的
 * {@code sessionId} / {@code durationMs} / {@code previousSessionId}。
 */
public final class SessionTrackerTest {

    private static int passed = 0;
    private static int failed = 0;

    public static void main(String[] args) {
        System.out.println("=== 会话配对测试 ===\n");

        testBasicJoinLeavePairing();
        testLeaveUsesJoinTimeIp();
        testReconnectLinksPreviousSession();
        testLeaveWithoutJoinStillReported();
        testInvalidIdNotTracked();
        testDuplicateJoinKeepsOriginalSession();
        testUnmatchedLeaveCounted();

        System.out.println("\n=== 结果 ===");
        System.out.println("通过 " + passed + " / 失败 " + failed);
        if (failed > 0) {
            System.exit(1);
        }
    }

    // ------------------------------------------------------------------

    /** 基本配对：进服拿到 sessionId，离服带回同一 sessionId。 */
    private static void testBasicJoinLeavePairing() {
        SessionTracker t = new SessionTracker(silentLog());

        String sid = t.onJoin("AABBCC", "玩家甲", "1.2.3.4", "1.2.3.0", "中国", 1, 0, 1000L);
        check("进服分配 sessionId", sid != null && !sid.isEmpty());
        check("会话处于活跃状态", t.isActive("AABBCC"));

        Payload.Observation leave = t.onLeave("AABBCC", "玩家甲", 5000L);
        check("离服产出记录", leave != null);
        check("sessionId 与进服一致", sid.equals(leave.sessionId));
        check("eventType=leave", "leave".equals(leave.eventType));
        check("durationMs 正确", leave.durationMs == 4000L);
        check("离服后会话不再活跃", !t.isActive("AABBCC"));
    }

    /**
     * ★ 关键：离服记录必须用「进服时缓存」的 IP。
     *
     * <p>离服时 {@code player.con} 可能已断开，若此时去读 IP 会拿到 null
     * 或错误值。这会让代打判定丢失「离开时用的是哪个 IP」这一关键证据。
     */
    private static void testLeaveUsesJoinTimeIp() {
        SessionTracker t = new SessionTracker(silentLog());
        t.onJoin("AABBCC", "玩家甲", "203.0.113.9", "203.0.113.0", "中国", 1, 0, 1000L);

        // 离服时调用方只传 ID 与名字（拿不到连接对象）
        Payload.Observation leave = t.onLeave("AABBCC", "玩家甲", 9000L);
        check("离服记录保留进服时的 IP", "203.0.113.9".equals(leave.ip));
        check("离服记录保留 /24 段", "203.0.113.0".equals(leave.ipLong24));
        check("离服记录保留国家", "中国".equals(leave.ipCountry));
        check("离服记录保留槽位/队伍", leave.position == 1 && leave.team == 0);
    }

    /** 重连：第二次进服的 previousSessionId 指向第一次。 */
    private static void testReconnectLinksPreviousSession() {
        SessionTracker t = new SessionTracker(silentLog());

        String sid1 = t.onJoin("AABBCC", "玩家甲", "1.2.3.4", "1.2.3.0", "中国", 1, 0, 1000L);
        t.onLeave("AABBCC", "玩家甲", 5000L);
        String sid2 = t.onJoin("AABBCC", "玩家甲", "5.6.7.8", "5.6.7.0", "中国", 1, 0, 6000L);

        check("重连分配新 sessionId", sid2 != null && !sid2.equals(sid1));
        Payload.Observation leave2 = t.onLeave("AABBCC", "玩家甲", 9000L);
        check("新会话可串联到上一会话", sid1.equals(leave2.previousSessionId));
    }

    /** 没有对应进服的离服：SessionTracker 返回 null，调用方需自行产出记录。 */
    private static void testLeaveWithoutJoinStillReported() {
        SessionTracker t = new SessionTracker(silentLog());
        Payload.Observation leave = t.onLeave("NOTSEEN", "陌生人", 1000L);
        check("无配对会话时返回 null（由调用方兜底上报）", leave == null);
    }

    /** 无效 ID 不追踪。 */
    private static void testInvalidIdNotTracked() {
        SessionTracker t = new SessionTracker(silentLog());
        check("空 ID 不分配会话", t.onJoin("", "玩家", "1.2.3.4", null, null, 1, 0, 1000L) == null);
        check("N/A 不分配会话", t.onJoin("N/A", "玩家", "1.2.3.4", null, null, 1, 0, 1000L) == null);
        check("无效 ID 不进入活跃表", t.activeCount() == 0);
    }

    /** 同一 ID 重复进服（未离服）：保留原会话，不覆盖。 */
    private static void testDuplicateJoinKeepsOriginalSession() {
        SessionTracker t = new SessionTracker(silentLog());
        String sid1 = t.onJoin("AABBCC", "玩家甲", "1.2.3.4", null, null, 1, 0, 1000L);
        String sid2 = t.onJoin("AABBCC", "玩家甲", "1.2.3.4", null, null, 1, 0, 2000L);
        check("重复进服保留原会话", sid1.equals(sid2));
        check("活跃会话数仍为 1", t.activeCount() == 1);
    }

    /** 无配对离服会被计数，便于诊断插件中途加载的情况。 */
    private static void testUnmatchedLeaveCounted() {
        SessionTracker t = new SessionTracker(silentLog());
        t.onLeave("GHOST1", "X", 1000L);
        t.onLeave("GHOST2", "Y", 2000L);
        check("无配对离服被计数", t.unmatchedLeaveCount() == 2);
    }

    // ------------------------------------------------------------------

    private static LogSink silentLog() {
        return new LogSink() {
            @Override public void info(String m) { }
            @Override public void warn(String m) { }
            @Override public void error(String m) { }
            @Override public void error(String m, Throwable t) { }
        };
    }

    private static void check(String label, boolean ok) {
        if (ok) {
            passed++;
            System.out.println("  [PASS] " + label);
        } else {
            failed++;
            System.out.println("  [FAIL] " + label);
        }
    }
}
