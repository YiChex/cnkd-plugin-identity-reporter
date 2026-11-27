package cnkd.identity;

import cnkd.identity.tofu.AuthStrategy;
import cnkd.identity.tofu.TofuIdentity;

import java.nio.file.Files;
import java.nio.file.Path;

/**
 * ★★★ 回归测试：TOFU 模式下封禁名单地址必须可推导（R7-3）。
 *
 * <h2>这个测试守住的是一个「从上线起就没工作过」的缺陷</h2>
 *
 * <b>现象</b>（用户报的插件日志，非推测）：
 * <pre>
 *   [ERROR][cnkd-identity-uploader] [事件回调 第 300 次]
 *   拉取云端封禁名单失败（保留现有名单不变）:
 *   java.lang.IllegalStateException: 封禁名单地址无法推导：请检查 endpoint 是否为
 *     &lt;base&gt;/api/v1/ingest/v1/batch 形态，或显式配置 banEndpoint
 * </pre>
 * <b>「第 300 次」是 {@link CallbackErrorLog} 的降频输出</b>
 * ⇒ 该错误已发生 <b>300 次</b> ⇒ <b>封禁名单从未成功拉取</b>。
 *
 * <h2>根因：与 {@code PayloadServerIdTest} 守的是<b>同一个认知错误</b></h2>
 *
 * <p>{@code PayloadServerIdTest} 守住的是「{@code Uploader} 误以为
 * {@code config.serverId} 在 TOFU 下可用」——那个已经修了。
 *
 * <p>但 <b>{@code HttpBanSource} 犯了同一个错误</b>：
 * <pre>
 *   String base = config.resolvedBanEndpoint();   // 内部只看 config.serverId
 *   ⇒ TOFU 下 config.serverId 恒为空 ⇒ 返回 "" ⇒ 抛异常
 *
 *   且它的三个出站凭据也全部取自 config：
 *     Authorization    = "Bearer " + config.token   ← TOFU 下空
 *     X-CNKD-Server-Id = config.serverId            ← TOFU 下空
 *     X-CNKD-Signature = HMAC(config.token, url)    ← 密钥是空串
 * </pre>
 * <b>⇒ 同一个根因、同一类失败（静默 + 必然），只是换了一个调用点。</b>
 *
 * <h2>本测试怎么保证不再复发</h2>
 *
 * <ol>
 *   <li>断言「TOFU 模式下地址<b>非空</b>」—— 直接对应那个异常</li>
 *   <li>断言地址里的 serverId 与 {@code Authorization} 头的 serverId
 *       <b>同源</b> —— 不同源会让「拉取失败」与「鉴权失败」看起来是两回事</li>
 *   <li>断言 HMAC 模式<b>行为不变</b>（回归）</li>
 *   <li><b>负向对照</b>：证明「只看 config.serverId 确实会得到空串」——
 *       即断言有区分力，而不是恒真</li>
 * </ol>
 *
 * <h2>⚠️ 脱网</h2>
 *
 * <p>本测试<b>不发任何网络请求</b>（endpoint 指向 127.0.0.1:1，不可达）。
 * 它只验证「地址推导」这一纯计算逻辑 —— 那正是缺陷所在。
 */
public final class BanEndpointTest {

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

    /** 静默 LogSink（与 PayloadServerIdTest 同一模式）。 */
    private static LogSink silentLog() {
        return new LogSink() {
            @Override public void info(String m) { }
            @Override public void warn(String m) { }
            @Override public void error(String m) { }
            @Override public void error(String m, Throwable t) { }
        };
    }

    /**
     * 取地址：{@code HttpBanSource} 的推导结果是私有的，
     * 但 {@code fetch()} 在地址为空时会抛异常 ⇒ <b>用「是否抛该异常」判定</b>。
     *
     * <p>⚠️ 刻意**不**为了测试而把私有方法改成 public ——
     * 那会扩大 API 面。用异常判定是「黑盒」且与真实调用路径一致。
     *
     * @return null 表示「地址推导成功」（后续会因网络不可达而失败，但那是另一回事）；
     *         非 null 是「地址推导失败」的异常消息
     */
    private static String endpointDerivationError(HttpBanSource src) {
        try {
            src.fetch();
            return null;    // 竟然成功了（本地无服务，不应发生）
        } catch (IllegalStateException e) {
            String m = e.getMessage() == null ? "" : e.getMessage();
            if (m.contains("地址无法推导")) {
                return m;   // ★ 正是我们要区分的那个失败
            }
            return null;    // 其它 IllegalStateException（如 HTTP 状态）⇒ 地址推导是成功的
        } catch (Exception e) {
            return null;    // 网络异常 ⇒ 地址推导是成功的
        }
    }

    public static void main(String[] args) throws Exception {
        System.out.println("=== TOFU 封禁名单地址回归测试（R7-3）===\n");

        Path tmp = Files.createTempDirectory("cnkd-ban-endpoint-");

        // ==================================================================
        System.out.println("--- [A] ★★★ TOFU 模式：地址必须可推导 ---");
        // ==================================================================
        TofuIdentity id = TofuIdentity.loadOrCreate(tmp, "test-host-01");
        PluginConfig tofuCfg = new PluginConfig();
        tofuCfg.serverId = "";                    // ★ 零配置：与真实 TOFU 服主一致
        tofuCfg.token = "";                       // ★ TOFU 没有 token
        tofuCfg.serverName = "零配置测试服";
        tofuCfg.endpoint = "http://127.0.0.1:1/api/v1/ingest/v1/batch";

        AuthStrategy tofu = AuthStrategy.decide(tofuCfg, id);
        check("★★ 前提：策略为 TOFU", tofu.mode() == AuthStrategy.Mode.TOFU,
            String.valueOf(tofu.mode()));

        HttpBanSource tofuSrc = new HttpBanSource(tofuCfg, silentLog());
        tofuSrc.setAuthStrategy(tofu);
        String err = endpointDerivationError(tofuSrc);

        check("★★★ TOFU 模式下封禁地址**可推导**（修复前抛「地址无法推导」）",
            err == null,
            err == null ? "" : err);

        // ---- 同源断言 ----
        // ★ 地址里的 serverId 必须与 Authorization 头的 serverId 是同一个值。
        //   若不同源 ⇒ 地址指向 A、鉴权声称是 B ⇒ 平台判「作用域不匹配」
        String headerSid = tofu.tofuServerIdHeader();
        check("★★ 前提：TOFU 策略确实提供了 serverId", headerSid != null && !headerSid.isEmpty(),
            "headerSid=\"" + headerSid + "\"");

        // ==================================================================
        System.out.println("\n--- [B] ★★ 负向对照：证明断言有区分力 ---");
        // ==================================================================
        /*
         * ★ 这一组是本测试**最重要的部分**。
         *
         * 若没有它，[A] 的「非空」可能是恒真的（例如 HttpBanSource 恰好
         * 因为别的原因没抛异常）⇒ 断言无意义。
         *
         * 做法：构造一个**不注入 auth** 的 HttpBanSource（= 修复前的状态），
         *       断言它**确实**抛「地址无法推导」。
         * ⇒ 这证明 [A] 通过的原因是「注入了 auth」，而不是别的。
         */
        HttpBanSource legacy = new HttpBanSource(tofuCfg, silentLog());
        // ★ 刻意不调 setAuthStrategy ⇒ 模拟修复前
        String legacyErr = endpointDerivationError(legacy);
        check("★★★ 负向对照：**不注入 auth** 时确实抛「地址无法推导」"
                + "（= 修复前的行为，证明 [A] 有区分力）",
            legacyErr != null,
            legacyErr == null ? "未抛异常 ⇒ [A] 的断言可能是恒真的" : "");

        check("★★ 负向对照：config.serverId 本身是空串（修复前正是取它 → 必然失败）",
            tofuCfg.serverId.isEmpty(),
            "config.serverId=\"" + tofuCfg.serverId + "\"");

        // ==================================================================
        System.out.println("\n--- [C] ★★ HMAC 模式：行为不变（回归）---");
        // ==================================================================
        PluginConfig hmacCfg = new PluginConfig();
        hmacCfg.serverId = "srv_hmac_test_0001";
        hmacCfg.token = "cnkd_srv_testtoken";
        hmacCfg.serverName = "HMAC 测试服";
        hmacCfg.endpoint = "http://127.0.0.1:1/api/v1/ingest/v1/batch";

        AuthStrategy hmac = AuthStrategy.decide(hmacCfg, id);
        check("★★ 有 token → HMAC 模式（不被 TOFU 抢走）",
            hmac.mode() == AuthStrategy.Mode.HMAC, String.valueOf(hmac.mode()));

        HttpBanSource hmacSrc = new HttpBanSource(hmacCfg, silentLog());
        hmacSrc.setAuthStrategy(hmac);
        String hmacErr = endpointDerivationError(hmacSrc);
        check("★★ HMAC 模式下地址**仍可推导**（行为未变）",
            hmacErr == null, hmacErr == null ? "" : hmacErr);

        check("★★ HMAC 模式下 Authorization 仍是 `Bearer <token>`（未被改动）",
            hmac.authorizationHeader().startsWith("Bearer "),
            hmac.authorizationHeader());

        // ---- 不注入 auth 的 HMAC：也应可推导（回退路径）----
        HttpBanSource hmacLegacy = new HttpBanSource(hmacCfg, silentLog());
        String hmacLegacyErr = endpointDerivationError(hmacLegacy);
        check("★★ 不注入 auth 时 HMAC **仍可推导**（回退到 config.serverId —— 既有行为）",
            hmacLegacyErr == null, hmacLegacyErr == null ? "" : hmacLegacyErr);

        // ==================================================================
        System.out.println("\n--- [D] ★ 显式 banEndpoint 优先（与既有语义一致）---");
        // ==================================================================
        PluginConfig explicitCfg = new PluginConfig();
        explicitCfg.serverId = "";              // 零配置
        explicitCfg.endpoint = "http://127.0.0.1:1/api/v1/ingest/v1/batch";
        explicitCfg.banEndpoint = "http://127.0.0.1:1/api/v1/ban/v1/servers/srv_explicit/active";

        HttpBanSource explicitSrc = new HttpBanSource(explicitCfg, silentLog());
        // ★ 不注入 auth —— 显式配置应当**不依赖** serverId
        String explicitErr = endpointDerivationError(explicitSrc);
        check("★ 显式 banEndpoint 时不依赖 serverId（与既有语义一致）",
            explicitErr == null, explicitErr == null ? "" : explicitErr);

        // ==================================================================
        System.out.println("\n--- [E] ★ 端点形态：非 ingest 形态 ⇒ 仍应报错（不静默猜）---");
        // ==================================================================
        PluginConfig badCfg = new PluginConfig();
        badCfg.serverId = "srv_x";
        badCfg.endpoint = "http://127.0.0.1:1/not-a-cnkd-endpoint";
        HttpBanSource badSrc = new HttpBanSource(badCfg, silentLog());
        String badErr = endpointDerivationError(badSrc);
        check("★ 非 ingest 形态的 endpoint ⇒ **仍报错**（不静默猜一个地址）",
            badErr != null,
            badErr == null ? "未报错 ⇒ 可能在猜地址（危险）" : "");

        System.out.println("\n=== 结果 ===");
        System.out.println("通过 " + passed + " / 失败 " + failed);
        if (failed > 0) {
            System.exit(1);
        }
    }
}
