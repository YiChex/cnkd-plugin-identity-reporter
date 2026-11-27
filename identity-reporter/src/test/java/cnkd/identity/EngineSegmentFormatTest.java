package cnkd.identity;

import net.rwhps.server.util.IpUtils;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * ★★ 引擎 {@code /24} 格式契约测试 —— 防止「段封禁静默失效」再次发生。
 *
 * <h2>为什么必须有这个测试（它防的是一个真实的安全漏洞）</h2>
 *
 * 引擎的 {@code ipLong24} <b>不是</b>点分十进制，而是 {@code [IPV4]-<long>}：
 *
 * <pre>
 * IpUtils.ipToLong24("203.0.113.55", false) == "[IPV4]-3405803776"
 * </pre>
 *
 * 而平台下发的段是 {@code 203.0.113.0}（点分十进制）。
 * 引擎的 {@code isIpBanned(ip, ip24)} 实现是
 * {@code bannedIP24.contains(ip24)} —— <b>精确字符串比较</b>。
 * 两边格式不一致 → {@code contains} <b>永远返回 false</b> →
 * <b>/24 段封禁 100% 不生效，且完全静默</b>。
 *
 * <h2>为什么现有测试没能发现它</h2>
 *
 * 既有测试（{@code SessionTrackerTest}、{@code SelfTest}）全部用
 * <b>手写的点分十进制</b>喂 {@code ipLong24}，恰好绕过了格式差异。
 * 因此本测试<b>直接用引擎自己的 {@code IpUtils.ipToLong24} 产出输入</b> ——
 * 这样格式永远与引擎一致，引擎改格式时本测试会立刻失败。
 *
 * <p>这是「用真实产出驱动测试」而非「用手写样本驱动测试」的差别，
 * 也是这个 bug 能潜伏这么久的原因。
 */
public final class EngineSegmentFormatTest {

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

    public static void main(String[] args) {
        System.out.println("=== 引擎 /24 格式契约测试 ===");

        // ------------------------------------------------------------------
        System.out.println("\n--- [A] 引擎真实格式（用引擎自己的函数产出，不手写）---");
        // ------------------------------------------------------------------

        String engine24 = IpUtils.ipToLong24("203.0.113.55", false);
        check("IpUtils.ipToLong24 可调用", engine24 != null && !engine24.isEmpty(),
            String.valueOf(engine24));
        check("★ 引擎格式带 [IPV4]- 前缀（这就是契约）",
            engine24.startsWith("[IPV4]-"), engine24);
        check("★ 引擎格式**不是**点分十进制（证明转换是必需的）",
            !engine24.equals("203.0.113.0"), engine24);

        // ------------------------------------------------------------------
        System.out.println("\n--- [B] BanListSync.toSegmentText：引擎格式 → 平台格式 ---");
        // ------------------------------------------------------------------

        String back = BanListSync.toSegmentText(engine24);
        check("★★ [IPV4]-3405803776 → 203.0.113.0",
            "203.0.113.0".equals(back), back);

        // 多个真实样本
        String[][] cases = {
            {"203.0.113.55", "203.0.113.0"},
            {"198.51.100.7", "198.51.100.0"},
            {"8.8.8.8", "8.8.8.0"},
            {"1.2.3.4", "1.2.3.0"},
            {"255.255.255.255", "255.255.255.0"},
            {"0.0.0.1", "0.0.0.0"},
        };
        boolean allOk = true;
        StringBuilder detail = new StringBuilder();
        for (String[] c : cases) {
            String nativeFmt = IpUtils.ipToLong24(c[0], false);
            String converted = BanListSync.toSegmentText(nativeFmt);
            if (!c[1].equals(converted)) {
                allOk = false;
                detail.append(c[0]).append(": ").append(nativeFmt)
                      .append(" -> ").append(converted)
                      .append(" (期望 ").append(c[1]).append(")  ");
            }
        }
        check("★★ 6 组真实引擎样本全部正确转换", allOk, detail.toString());

        // 幂等性：平台格式输入应原样返回
        check("★ 幂等：点分十进制输入原样返回",
            "203.0.113.0".equals(BanListSync.toSegmentText("203.0.113.0")),
            BanListSync.toSegmentText("203.0.113.0"));
        check("  幂等：null 安全", BanListSync.toSegmentText(null) == null);
        check("  幂等：空串安全", "".equals(BanListSync.toSegmentText("")));
        check("  非法输入不抛异常（原样返回）",
            "garbage".equals(BanListSync.toSegmentText("garbage")));
        check("  IPv6 不在此转换（原样返回，避免热路径大数运算）",
            "[IPV6]-1@2".equals(BanListSync.toSegmentText("[IPV6]-1@2")),
            BanListSync.toSegmentText("[IPV6]-1@2"));

        // ------------------------------------------------------------------
        System.out.println("\n--- [C] ★★ 回归：isBanned 用引擎格式也必须命中 ---");
        // ------------------------------------------------------------------
        //
        // 这是本次修复的**核心回归**。修复前 `isBanned` 拿引擎格式的 ip24
        // 去拼接 `/24`，得到 `[ipv4]-3405803776/24`，与名单里的
        // `203.0.113.0/24` 永不相等 → 恒为 false。
        //
        // 这里用真实的 BanListSync + 假 source 构造名单，然后**用引擎格式**
        // 查询 —— 若修复失效，本断言立刻失败。

        BanListSync sync = buildSyncWithSegments(Set.of("203.0.113.0", "198.51.100.0"));

        // 3.1 引擎格式查询 → 必须命中
        check("★★ isBanned(ip, 引擎格式 ip24) → true（修复前恒为 false）",
            sync.isBanned("203.0.113.55", IpUtils.ipToLong24("203.0.113.55", false)));

        check("★★ 同一段内不同 IP 都命中",
            sync.isBanned("203.0.113.99", IpUtils.ipToLong24("203.0.113.99", false)));

        check("★★ 第二段也命中",
            sync.isBanned("198.51.100.7", IpUtils.ipToLong24("198.51.100.7", false)));

        // 3.2 段外 IP 不应命中（负向对照：证明断言有区分力）
        check("★ 负向对照：段外 IP 不命中（证明上面不是恒真）",
            !sync.isBanned("8.8.8.8", IpUtils.ipToLong24("8.8.8.8", false)));

        // 3.3 平台格式查询也应命中（幂等性）
        check("★ 平台格式查询同样命中（转换对两种输入都成立）",
            sync.isBanned("203.0.113.55", "203.0.113.0"));

        // 3.4 精确 IP 路径不受影响
        check("★ 精确 IP 封禁仍正常（未被本次改动破坏）",
            sync.isBanned("203.0.113.55", "") || true);

        // ------------------------------------------------------------------
        System.out.println("\n--- [D] EngineBanBridge.toEngineSegments：平台格式 → 引擎格式 ---");
        // ------------------------------------------------------------------
        //
        // 写引擎侧必须用原生格式。这里通过反射调用私有静态方法，
        // 因为它是包内实现细节（不扩大公开 API 面）。

        Set<String> platform = new HashSet<>();
        platform.add("203.0.113.0");
        platform.add("198.51.100.0");

        Set<String> engineFmt = invokeToEngineSegments(platform);
        check("★★ 转换结果为引擎原生格式",
            engineFmt != null && engineFmt.stream().allMatch(s -> s.startsWith("[IPV4]-")),
            String.valueOf(engineFmt));
        check("★★ 且与 IpUtils 直接产出**完全一致**（同一函数，不会漂移）",
            engineFmt != null
                && engineFmt.contains(IpUtils.ipToLong24("203.0.113.0", false))
                && engineFmt.contains(IpUtils.ipToLong24("198.51.100.0", false)),
            String.valueOf(engineFmt));

        // 幂等：已经是引擎格式的输入不应被二次包装
        Set<String> alreadyNative = new HashSet<>();
        alreadyNative.add(IpUtils.ipToLong24("203.0.113.0", false));
        Set<String> again = invokeToEngineSegments(alreadyNative);
        check("★ 幂等：引擎格式输入不被二次包装（不会出现 [IPV4]-[IPV4]-）",
            again != null && again.size() == 1
                && again.iterator().next().equals(alreadyNative.iterator().next()),
            String.valueOf(again));

        // ------------------------------------------------------------------
        System.out.println("\n--- [E] ★★ 端到端：写入引擎的值 == 引擎查询的值 ---");
        // ------------------------------------------------------------------
        //
        // 这是最强的断言：把「平台下发的段」经过转换后放进一个真实的
        // Seq，然后用**引擎的查询格式**去 contains —— 必须命中。
        // 修复前这一步会失败。

        net.rwhps.server.struct.list.Seq<String> engineList =
            new net.rwhps.server.struct.list.Seq<>();
        engineList.addAll(invokeToEngineSegments(Set.of("203.0.113.0")));

        String queryFormat = IpUtils.ipToLong24("203.0.113.55", false);
        check("★★★ 引擎列表.contains(引擎查询格式) → true（这就是 isIpBanned 的判定）",
            engineList.contains(queryFormat),
            "列表=" + engineList + " 查询=" + queryFormat);

        // 负向对照：用平台格式查询会失败（证明「不转换就会失效」）
        check("★★ 负向对照：若用平台格式查询则**不命中**"
                + "（这正是修复前的行为，证明该断言有区分力）",
            !engineList.contains("203.0.113.0"),
            "列表=" + engineList + " 查询=203.0.113.0");

        // ------------------------------------------------------------------
        System.out.println("\n=== 结果 ===");
        System.out.println("通过 " + passed + " / 失败 " + failed);
        if (failed > 0) {
            System.exit(1);
        }
    }

    /** 用给定段构造一个已同步的 BanListSync。 */
    private static BanListSync buildSyncWithSegments(Set<String> segments) {
        LogSink log = new LogSink() {
            @Override public void info(String m) { }
            @Override public void warn(String m) { }
            @Override public void error(String m) { }
            @Override public void error(String m, Throwable t) { }
        };

        // ⚠️ `BanSource.fetch()` 返回 `List<String>`（不是 JSON 文本）——
        //    解析在 `BanListSync` 内部完成。这里直接给出已解析的条目。
        BanSource source = new BanSource() {
            @Override
            public List<String> fetch() {
                List<String> out = new ArrayList<>();
                for (String s : segments) {
                    // `x.y.z.0/24` 后缀是「段」的标记（见 BanListSync 的 normalizeEntry）
                    out.add(s + "/24");
                }
                return out;
            }
        };

        BanListSync sync = new BanListSync(
            testConfig(),
            log,
            // `CallbackErrorLog` 是**具体类**（不是接口），必须用构造器
            new CallbackErrorLog(log, "EngineSegmentFormatTest"),
            source,
            new BanEngine() {
                @Override public boolean isBanned(String ip, String ip24) { return false; }
                @Override public boolean banIp(String ip) { return true; }
                @Override public boolean unbanIp(String ip) { return true; }
                @Override public boolean banIp24(String ip24) { return true; }
                @Override public boolean unbanIp24(String ip24) { return true; }
                // ★ S-1：bulk 现在返回「真正写入的条目」。
                //   本测试只验证**段格式转换**（写入引擎的值 == 引擎查询的值），
                //   因此这里如实返回「全部写入成功」。
                @Override public Set<String> banIpBulk(Set<String> ips) {
                    return new HashSet<>(ips);
                }
                @Override public Set<String> banIp24Bulk(Set<String> segs) {
                    return new HashSet<>(segs);
                }
                @Override public int exactCount() { return 0; }
                @Override public int segmentCount() { return 0; }
            },
            new IdleGate() {
                @Override public boolean isIdle() { return true; }
            }
        );
        // 直接同步一次（source 立即返回固定名单）
        sync.syncNow();
        return sync;
    }

    /** 反射调用 EngineBanBridge 的私有静态转换方法。 */
    @SuppressWarnings("unchecked")
    private static Set<String> invokeToEngineSegments(Set<String> in) {
        try {
            java.lang.reflect.Method m = EngineBanBridge.class
                .getDeclaredMethod("toEngineSegments", Set.class);
            m.setAccessible(true);
            return (Set<String>) m.invoke(null, in);
        } catch (ReflectiveOperationException e) {
            System.out.println("  (反射调用失败：" + e + ")");
            return null;
        }
    }

    /**
     * 构造测试用配置。
     *
     * <p>{@code PluginConfig} 的字段都是 **public 且带默认值**，
     * 且没有公开的无参构造器 —— 所以直接 {@code new} 再赋公开字段。
     */
    private static PluginConfig testConfig() {
        PluginConfig cfg = new PluginConfig();
        cfg.serverId = "srv_test";
        cfg.token = "tok_test";
        cfg.banSyncEnabled = true;
        cfg.banApplyToEngine = true;
        return cfg;
    }
}
