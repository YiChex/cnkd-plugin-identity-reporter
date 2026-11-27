package cnkd.identity.legacy;

/**
 * ★ 旧版段格式转换测试 —— 锁定**旧版引擎的真实契约**。
 *
 * <h2>★★ 这个测试曾经锁定了一个错误契约（重要教训）</h2>
 *
 * 本测试的第一版断言 {@code toEngineSegment("203.0.113.0")} 应返回
 * {@code "[IPV4]-3405803776"}，12/12 全绿。
 *
 * <p><b>但那个期望值是错的。</b> 它来自**新版**引擎
 * {@code IpUtils.ipToLong24} 的输出，而旧版用的是
 * {@code IpUtil.ipToLong24}（**单数**，格式不同）：
 *
 * <pre>
 *   输入 203.0.113.55
 *   新版 IpUtils → "[IPV4]-3405803776"   （带前缀）
 *   旧版 IpUtil  → "3405803776"          （裸十进制）
 * </pre>
 *
 * <p>而旧版引擎建连时是这样判定的（javap -c 反汇编实证）：
 * <pre>
 *   ConnectionAgreement.&lt;init&gt;:  ipLong24 = IpUtil.ipToLong24(ip, false)
 *   NewServerHandler:           bannedIP24.contains(agreement.getIpLong24())
 * </pre>
 * 即：引擎拿**裸十进制**去 {@code contains}。把带前缀的值写进名单，
 * <b>永远匹配不上</b> → 段封禁 100% 静默失效。
 *
 * <h2>★ 一个「有区分力但锚定在错误基准上」的测试，比没有测试更危险</h2>
 *
 * 第一版测试是**能区分对错**的（有负向对照），但它的基准错了，
 * 于是它把 bug **锁死成了期望行为** —— 后人若修正实现，测试反而会报错，
 * 从而把人推回错误的方向。
 *
 * <p>本版的做法：期望值**不再手写**，而是直接向旧版引擎
 * {@code IpUtil.ipToLong24} 询问，再与 {@code toEngineSegment} 的输出比对。
 * 这样契约永远锚定在**引擎自身**，不会因为我理解错而漂移。
 *
 * <h2>本测试能证明什么</h2>
 *
 * <b>能证明</b>：{@code toEngineSegment} 的输出与**旧版引擎自己**的
 * {@code IpUtil.ipToLong24} 完全一致 —— 这正是「段封禁能否生效」的决定性条件。
 *
 * <p>（第一版做不到这一点，因为它没有把引擎拉进来做对照。）
 */
public final class LegacySegmentFormatTest {

    private static int passed = 0;
    private static int failed = 0;

    private static void check(String label, boolean ok, String detail) {
        if (ok) {
            passed++;
            System.out.println("  [PASS] " + label);
        } else {
            failed++;
            System.out.println("  [FAIL] " + label + (detail.isEmpty() ? "" : "  -> " + detail));
        }
    }

    private static void check(String label, boolean ok) {
        check(label, ok, "");
    }

    /** 直接问旧版引擎：这个 IP 的 /24 表示是什么。 */
    private static String engineSays(String ip) {
        try {
            return net.rwhps.server.util.IpUtil.ipToLong24(ip, false);
        } catch (Throwable t) {
            return "<engine-error:" + t + ">";
        }
    }

    public static void main(String[] args) {
        System.out.println("=== 旧版段格式转换测试（契约锚定在引擎自身）===");

        String[] ips = {
            "203.0.113.55", "8.8.8.8", "198.51.100.7", "127.0.0.1",
            "0.0.0.0", "255.255.255.255", "192.168.1.1",
        };

        // ------------------------------------------------------------------
        System.out.println("\n--- [A] ★★ 转换结果必须与旧版引擎 IpUtil 完全一致 ---");
        // ------------------------------------------------------------------
        //
        // 这是本测试的**核心断言**。它不问「应该是什么格式」，
        // 而是问「引擎说是什么格式」—— 这样就不会锚定错基准。

        StringBuilder mismatch = new StringBuilder();
        int agree = 0;
        for (String ip : ips) {
            String fromEngine = engineSays(ip);
            String fromMine = LegacyBanEngine.toEngineSegment(ip);
            if (fromEngine != null && fromEngine.equals(fromMine)) {
                agree++;
            } else {
                mismatch.append(ip).append(": 引擎=").append(fromEngine)
                       .append(" 我的=").append(fromMine).append("  ");
            }
        }
        check("★★ " + ips.length + " 个 IP：toEngineSegment 与 IpUtil 输出**逐一相同**",
            agree == ips.length, mismatch.toString());

        // ------------------------------------------------------------------
        System.out.println("\n--- [B] ★★ 格式必须是**裸十进制**（不能带 [IPV4]- 前缀）---");
        // ------------------------------------------------------------------
        //
        // 这一条是 P1 缺陷的**直接回归断言**。
        // 第一版实现返回 "[IPV4]-..."，会在这里失败。

        String v = LegacyBanEngine.toEngineSegment("203.0.113.55");
        check("★★ 不含 '[IPV4]-' 前缀（带前缀 = 旧版段封禁 100% 失效）",
            v != null && !v.startsWith("[IPV4]-"), String.valueOf(v));
        check("★★ 不含任何 '[' 字符（纯数字）",
            v != null && v.indexOf('[') < 0, String.valueOf(v));
        check("★★ 全字符都是数字",
            v != null && v.matches("\\d+"), String.valueOf(v));
        check("★ 203.0.113.55 → 3405803776（旧版裸十进制，实测）",
            "3405803776".equals(v), String.valueOf(v));
        check("★ 8.8.8.8 → 134744064（旧版裸十进制，实测）",
            "134744064".equals(LegacyBanEngine.toEngineSegment("8.8.8.8")),
            String.valueOf(LegacyBanEngine.toEngineSegment("8.8.8.8")));

        // ------------------------------------------------------------------
        System.out.println("\n--- [C] ★★ 端到端：引擎的 contains 必须能命中 ---");
        // ------------------------------------------------------------------
        //
        // 用真实的旧版 Seq 模拟引擎建连时的判定：
        //   bannedIP24.contains(agreement.getIpLong24())
        //
        // 这是**最能说明问题**的断言 —— 它直接回答「封禁到底有没有用」。

        net.rwhps.server.struct.Seq<String> banned = new net.rwhps.server.struct.Seq<>();
        int hits = 0;
        StringBuilder detail = new StringBuilder();
        for (String ip : ips) {
            banned.clear();
            // 插件写入（模拟 banIp24Bulk 的行为）
            String written = LegacyBanEngine.toEngineSegment(ip);
            if (written != null) {
                banned.add(written);
            }
            // 引擎判定（模拟 NewServerHandler：用 IpUtil 的原生输出查询）
            String engineValue = engineSays(ip);
            boolean hit = banned.contains(engineValue);
            if (hit) {
                hits++;
            } else {
                detail.append(ip).append("(写=").append(written)
                      .append(" 查=").append(engineValue).append(") ");
            }
        }
        check("★★★ " + ips.length + " 个 IP：引擎 contains 全部命中（段封禁真的生效）",
            hits == ips.length, detail.toString());

        // ------------------------------------------------------------------
        System.out.println("\n--- [D] ★★ 负向对照：证明上面的断言有区分力 ---");
        // ------------------------------------------------------------------
        //
        // 把「第一版的错误写法」重现一遍，必须**命中失败**。
        // 若这里也命中了，说明 [C] 的断言是恒真的、没有区分力。

        net.rwhps.server.struct.Seq<String> banned2 = new net.rwhps.server.struct.Seq<>();
        String engineValue = engineSays("203.0.113.55");
        // 第一版的错误格式：带 [IPV4]- 前缀（新版格式，旧版引擎不认）
        banned2.add("[IPV4]-" + LegacyBanEngine.toEngineSegment("203.0.113.55"));
        check("★★ 负向对照：带 [IPV4]- 前缀的写法**命中失败**（证明 [C] 有区分力）",
            !banned2.contains(engineValue),
            "若命中说明断言无效");

        // ------------------------------------------------------------------
        System.out.println("\n--- [E] 幂等与容错 ---");
        // ------------------------------------------------------------------

        check("★ 非法输入返回 null（绝不写入可疑值）",
            LegacyBanEngine.toEngineSegment("garbage") == null
                && LegacyBanEngine.toEngineSegment("1.2.3") == null
                && LegacyBanEngine.toEngineSegment("256.1.1.1") == null
                && LegacyBanEngine.toEngineSegment("") == null
                && LegacyBanEngine.toEngineSegment(null) == null);

        check("★ 末段被置 0：203.0.113.55 与 203.0.113.0 结果相同",
            String.valueOf(LegacyBanEngine.toEngineSegment("203.0.113.55"))
                .equals(String.valueOf(LegacyBanEngine.toEngineSegment("203.0.113.0"))),
            LegacyBanEngine.toEngineSegment("203.0.113.55") + " vs "
                + LegacyBanEngine.toEngineSegment("203.0.113.0"));

        System.out.println("\n=== 结果 ===");
        System.out.println("通过 " + passed + " / 失败 " + failed);
        if (failed > 0) {
            System.exit(1);
        }
    }
}
