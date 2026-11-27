package cnkd.identity;

import cnkd.identity.tofu.AuthStrategy;
import cnkd.identity.tofu.TofuIdentity;

import java.nio.file.Files;
import java.nio.file.Path;

/**
 * ★★★ 回归测试：TOFU 模式下 payload.serverId 必须非空。
 *
 * <h2>这个测试守住的是一个已上线的 P0 缺陷</h2>
 *
 * <b>现象</b>（生产实测，不是推测）：9 台 TOFU 自动注册的服务器
 * <b>total_batches 全为 0、rejected_batches 8~29</b>，API 日志：
 * <pre>
 *   批次结构非法：serverId: String must contain at least 1 character(s)
 * </pre>
 *
 * <b>根因</b>：{@code Uploader.newPayload()} 原本写
 * {@code p.serverId = config.serverId}，而 TOFU 是「零配置」接入 ——
 * {@code config.serverId} 恒为空串。于是：
 * <pre>
 *   Authorization 头  = "CNKD-Ed25519 srv-xxxx"   ← 有值
 *   body.serverId     = ""                        ← 空串 → 平台 schema 拒绝
 * </pre>
 *
 * <b>为什么本地 E2E 没发现</b>：验证脚本写的 config 里带了 serverId，
 * 恰好绕过了这个组合。**只有真实服主零配置接入时才会暴露。**
 *
 * <h2>本测试怎么保证不再复发</h2>
 *
 * 直接断言「TOFU 模式下 {@code newPayload().serverId} 非空」，
 * 且**等于 Authorization 头里用的那个 serverId**（同源）。
 * 后者更重要 —— 两者不同源会让日志与排障对不上。
 */
public final class PayloadServerIdTest {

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

    /** 静默 LogSink（与 UploadContractTest 同一模式）。 */
    private static LogSink silentLog() {
        return new LogSink() {
            @Override public void info(String m) { }
            @Override public void warn(String m) { }
            @Override public void error(String m) { }
            @Override public void error(String m, Throwable t) { }
        };
    }

    /** 构造 Uploader（照抄 UploadContractTest 的构造模式）。 */
    private static Uploader newUploader(PluginConfig cfg, Path tmp) {
        LogSink log = silentLog();
        LocalBuffer buffer = new LocalBuffer(tmp, cfg.bufferMaxMb, log);
        return new Uploader(cfg, buffer, log);
    }

    public static void main(String[] args) throws Exception {
        System.out.println("=== TOFU payload.serverId 回归测试 ===\n");

        Path tmp = Files.createTempDirectory("cnkd-payload-sid-");

        // ------------------------------------------------------------------
        System.out.println("--- [A] ★★★ TOFU 模式：serverId 必须非空 ---");
        // ------------------------------------------------------------------
        TofuIdentity id = TofuIdentity.loadOrCreate(tmp, "test-host-01");
        PluginConfig cfg = new PluginConfig();
        cfg.serverId = "";                       // ★ 零配置：与真实服主一致
        cfg.serverName = "零配置测试服";
        cfg.endpoint = "http://127.0.0.1:1/api/v1/ingest/v1/batch";

        AuthStrategy tofu = AuthStrategy.decide(cfg, id);
        check("★★ 策略为 TOFU", tofu.mode() == AuthStrategy.Mode.TOFU, String.valueOf(tofu.mode()));

        Uploader u = newUploader(cfg, tmp);
        u.setAuthStrategy(tofu);
        Payload p = u.newPayload();

        check("★★★ TOFU 模式下 payload.serverId **非空**（修复前为空串 → 平台必然拒绝）",
            p.serverId != null && !p.serverId.trim().isEmpty(),
            "serverId=\"" + p.serverId + "\"");

        String headerSid = tofu.tofuServerIdHeader();
        check("★★★ payload.serverId 与 Authorization 头的 serverId **同源**"
                + "（不同源会让日志与排障对不上）",
            p.serverId != null && p.serverId.equals(headerSid),
            "payload=\"" + p.serverId + "\" header=\"" + headerSid + "\"");

        check("★★ 长度满足平台 schema（min 1, max 64）",
            p.serverId != null && p.serverId.length() >= 1 && p.serverId.length() <= 64,
            "len=" + (p.serverId == null ? -1 : p.serverId.length()));

        // ------------------------------------------------------------------
        System.out.println("\n--- [B] ★★ 负向对照：证明断言有区分力 ---");
        // ------------------------------------------------------------------
        // 若把 config.serverId 直接当结果（即修复前的行为），应当为空 ——
        // 这证明 [A] 的断言确实能抓到那个缺陷，而不是恒真。
        check("★★ 负向对照：config.serverId 本身是空串（修复前正是取它 → 必然失败）",
            cfg.serverId.isEmpty(),
            "config.serverId=\"" + cfg.serverId + "\"");

        // ------------------------------------------------------------------
        System.out.println("\n--- [C] ★ HMAC 模式：保持原行为（用 config.serverId）---");
        // ------------------------------------------------------------------
        PluginConfig hmacCfg = new PluginConfig();
        hmacCfg.serverId = "srv_hmac_test_0001";
        hmacCfg.serverName = "HMAC 测试服";
        hmacCfg.token = "cnkd_srv_testtoken";
        hmacCfg.endpoint = "http://127.0.0.1:1/api/v1/ingest/v1/batch";

        AuthStrategy hmac = AuthStrategy.decide(hmacCfg, id);
        check("★★ 有 token → HMAC 模式（不被 TOFU 抢走）",
            hmac.mode() == AuthStrategy.Mode.HMAC, String.valueOf(hmac.mode()));

        Uploader u2 = newUploader(hmacCfg, tmp);
        u2.setAuthStrategy(hmac);
        Payload p2 = u2.newPayload();
        check("★★ HMAC 模式下 serverId 仍取 config.serverId（行为未变）",
            "srv_hmac_test_0001".equals(p2.serverId),
            "serverId=\"" + p2.serverId + "\"");

        // ------------------------------------------------------------------
        System.out.println("\n--- [D] ★ 兜底：identity 不可用时也不能给出空串 ---");
        // ------------------------------------------------------------------
        // ⚠️ `AuthStrategy` 的构造是 **private**（只能经 `decide()` 获得），
        //    因此这里无法手工构造「TOFU 模式 + identity=null」。
        //    改用可达的等价场景：**无 token + 无可用身份** —— 此时
        //    `decide()` 返回的 TOFU 策略 `isUsable()` 为 false（调用方应降级为
        //    「仅落盘」），但 `newPayload()` 若被调用，仍不应产生空 serverId。
        //
        //    这正好覆盖了「Ed25519 不可用」（JDK 太老 / 密钥生成失败）的真实场景。
        PluginConfig noIdCfg = new PluginConfig();
        noIdCfg.serverId = "";                  // 零配置
        noIdCfg.serverName = "无身份兜底服";
        noIdCfg.endpoint = "http://127.0.0.1:1/api/v1/ingest/v1/batch";

        AuthStrategy noIdentity = AuthStrategy.decide(noIdCfg, null);
        check("★★ identity=null 时策略不可用（调用方应降级为仅落盘）",
            !noIdentity.isUsable(), "isUsable=" + noIdentity.isUsable());

        Uploader u3 = newUploader(noIdCfg, tmp);
        u3.setAuthStrategy(noIdentity);
        Payload p3 = u3.newPayload();
        check("★★ 身份不可用时回退到 serverName（非空总比空串好，平台能记录来源）",
            p3.serverId != null && !p3.serverId.trim().isEmpty(),
            "serverId=\"" + p3.serverId + "\"");

        // 清理
        try {
            Files.walk(tmp)
                .sorted((a, b) -> b.getNameCount() - a.getNameCount())
                .forEach(x -> {
                    try {
                        Files.deleteIfExists(x);
                    } catch (Exception ignored) {
                        // 清理失败不影响断言结论
                    }
                });
        } catch (Exception ignored) {
            // 同上
        }

        System.out.println("\n=== 结果 ===");
        System.out.println("通过 " + passed + " / 失败 " + failed);
        if (failed > 0) {
            System.exit(1);
        }
    }
}
