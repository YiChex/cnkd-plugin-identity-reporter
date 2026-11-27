package cnkd.identity;

/**
 * 身份可信度与去重测试。
 *
 * <p>覆盖 docs/IDENTITY-TRUST-RISK-ANALYSIS-CN.md 的 R3（ID 缺失）与 R4（重连重复）。
 */
public final class IdentityQualityTest {

    private static int passed = 0;
    private static int failed = 0;

    public static void main(String[] args) {
        System.out.println("=== 身份可信度与去重测试 ===\n");

        testInvalidIds();
        testFirstSeenIsWeak();
        testSecondSeenIsStrong();
        testReconnectDedup();
        testIpChangeClassification();
        testDifferentIpNotDeduped();

        System.out.println("\n=== 结果 ===");
        System.out.println("通过 " + passed + " / 失败 " + failed);
        if (failed > 0) {
            System.exit(1);
        }
    }

    // ------------------------------------------------------------------

    /** R3：空 / N/A / 空白 必须判 invalid，且不进状态表。 */
    private static void testInvalidIds() {
        IdentityQualityTracker t = new IdentityQualityTracker();

        for (String bad : new String[]{null, "", "   ", "N/A", "n/a", "N/a"}) {
            Payload.Observation o = obs(bad, "玩家", "1.2.3.4", 1000L);
            Payload.Observation out = t.process(o);
            boolean ok = out != null && "invalid".equals(out.identityQuality);
            check("无效 ID [" + bad + "] → invalid", ok);
        }
        check("无效 ID 不进入状态表", t.trackedCount() == 0);
    }

    /** 首次见到某 ID → weak。 */
    private static void testFirstSeenIsWeak() {
        IdentityQualityTracker t = new IdentityQualityTracker();
        Payload.Observation out = t.process(obs("AABBCC", "玩家", "1.2.3.4", 1000L));
        check("首次见到 → weak",
            out != null && "weak".equals(out.identityQuality));
        check("来源标注为 client-declared",
            out != null && "client-declared".equals(out.identitySource));
    }

    /** 再次见到（不同 IP）→ strong。 */
    private static void testSecondSeenIsStrong() {
        IdentityQualityTracker t = new IdentityQualityTracker();
        t.process(obs("AABBCC", "玩家", "1.2.3.4", 1000L));
        Payload.Observation out = t.process(obs("AABBCC", "玩家", "5.6.7.8", 1000L + 10 * 60 * 1000L));
        check("再次见到（异 IP）→ strong",
            out != null && "strong".equals(out.identityQuality));
    }

    /** R4：同 ID + 同 IP 在窗口内 → 去重，不重复上报。 */
    private static void testReconnectDedup() {
        IdentityQualityTracker t = new IdentityQualityTracker();

        Payload.Observation out1 = t.process(obs("AABBCC", "玩家", "1.2.3.4", 1000L));
        check("首次观测上报", out1 != null && "weak".equals(out1.identityQuality));

        // 1 分钟后重连（同 ID 同 IP，在 5 分钟窗口内）
        Payload.Observation out2 = t.process(obs("AABBCC", "玩家", "1.2.3.4", 1000L + 60_000L));
        check("窗口内重连被去重（不重复上报）", out2 == null);

        // 又 1 分钟
        Payload.Observation out3 = t.process(obs("AABBCC", "玩家", "1.2.3.4", 1000L + 120_000L));
        check("继续去重", out3 == null);

        check("去重计数累加", t.foldedCount() == 2);

        // 超过窗口（距上次上报 6 分钟）→ 应重新上报
        Payload.Observation out4 = t.process(obs("AABBCC", "玩家", "1.2.3.4", 1000L + 6 * 60_000L));
        check("超过去重窗口后重新上报", out4 != null && out4.seenCount == 1);

        // ★ 持续重连：每 4 分钟一次（窗口 5 分钟）。
        // 期望：既压掉噪声，又保证「最近出现」持续更新 —— 即每 5 分钟产出 1 条。
        IdentityQualityTracker t2 = new IdentityQualityTracker();
        int emitted = 0;
        t2.process(obs("DDEEFF", "玩家", "1.2.3.4", 0L));   // 首次必发
        emitted++;
        for (int i = 1; i <= 15; i++) {
            // 每 4 分钟重连一次，累计 60 分钟
            if (t2.process(obs("DDEEFF", "玩家", "1.2.3.4", i * 4 * 60_000L)) != null) {
                emitted++;
            }
        }
        // 60 分钟内、窗口 5 分钟 → 最多约 12 条；关键是【不能只发 1 条】
        check("持续重连仍会周期性产出观测（不会永久静默）", emitted >= 8 && emitted <= 16);
    }

    /** IP 变化分类。 */
    private static void testIpChangeClassification() {
        IdentityQualityTracker t = new IdentityQualityTracker();
        t.process(obs("AABBCC", "玩家", "1.2.3.4", 1000L, "1.2.3.0"));

        // 同 IP
        Payload.Observation same = obs("AABBCC", "玩家", "1.2.3.4", 1000L + 10 * 60_000L, "1.2.3.0");
        t.process(same);
        check("同 IP → stable", "stable".equals(same.ipStability));

        // 换 IP 但同 /24 段
        Payload.Observation seg = obs("AABBCC", "玩家", "1.2.3.99", 1000L + 20 * 60_000L, "1.2.3.0");
        t.process(seg);
        check("换 IP 同段 → changed", "changed".equals(seg.ipStability));

        // 换 /24 段
        Payload.Observation seg2 = obs("AABBCC", "玩家", "9.9.9.9", 1000L + 30 * 60_000L, "9.9.9.0");
        t.process(seg2);
        check("换 /24 段 → changed-segment", "changed-segment".equals(seg2.ipStability));
    }

    /** 同 ID 但不同 IP → 不应被去重（是真实变化，要上报）。 */
    private static void testDifferentIpNotDeduped() {
        IdentityQualityTracker t = new IdentityQualityTracker();
        t.process(obs("AABBCC", "玩家", "1.2.3.4", 1000L));
        Payload.Observation out = t.process(obs("AABBCC", "玩家", "5.6.7.8", 1000L + 60_000L));
        check("同 ID 不同 IP 不被去重", out != null);
    }

    // ------------------------------------------------------------------

    private static Payload.Observation obs(String id, String name, String ip, long at) {
        return obs(id, name, ip, at, null);
    }

    private static Payload.Observation obs(String id, String name, String ip, long at, String ipLong24) {
        Payload.Observation o = new Payload.Observation();
        o.connectHexId = id;
        o.name = name;
        o.ip = ip;
        o.ipLong24 = ipLong24;
        o.at = at;
        return o;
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
