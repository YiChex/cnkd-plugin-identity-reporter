package cnkd.identity;

/**
 * 封禁名单响应解析测试 —— 平台契约的唯一入口。
 *
 * <p><b>为什么必须测这个</b>：{@link HttpBanSource#parseList} 是插件与平台之间的
 * <b>唯一契约边界</b>。它一旦误判，后果不是「少一条封禁」，而是两种灾难：
 * <ol>
 *   <li><b>把契约错误当成「空名单」</b> → 插件认为云端解封了所有人
 *       → <b>整份封禁被清空</b>。这是最危险的失败模式，
 *       因此解析失败必须<b>抛异常</b>（由 {@link BanListSync} 捕获并保留现有名单），
 *       绝不能返回空列表。</li>
 *   <li><b>把正常响应当成错误</b> → 封禁永远同步不上，且只在日志里可见。</li>
 * </ol>
 *
 * <p>契约以平台<b>实测</b>响应为准（不是文档推断）：
 * <pre>
 * {"ok":true,
 *  "data":{"serverKey":"srv_x","version":"e3b0c44298fc1c14","unchanged":false,
 *          "exact":["203.0.113.7"],"segment":["198.51.100.0"],
 *          "totalCount":2,"maxEntries":10000,"maxSegmentEntries":200,
 *          "generatedAt":"..."},
 *  "requestId":"..."}
 * </pre>
 *
 * <p>风格与现有测试一致：独立 main() 程序。
 */
public final class BanSourceParseTest {

    private static int passed = 0;
    private static int failed = 0;

    public static void main(String[] args) {
        System.out.println("=== 封禁名单响应解析测试 ===\n");

        // A. 平台正式契约（实测形态）
        testPlatformEnvelopeFull();
        testPlatformEnvelopeUnchanged();
        testExactSegmentKeptSeparate();
        testSegmentNormalizedWithoutSuffix();

        // B. 兼容形态
        testLegacyIpsField();
        testBareArray();
        testUnknownFieldsAreIgnored();

        // C. 必须拒绝的形态（关键：绝不能当成空名单）
        testMissingArraysThrows();
        testEmptyBodyThrows();
        testNonObjectNonArrayThrows();
        testMalformedJsonThrows();
        testOkFalseThrows();

        // D. 边界
        testEmptyArraysAreLegitimateUnban();
        testIncompleteSnapshotRejected();
        testDerivedEndpoint();

        System.out.println("\n=== 结果 ===");
        System.out.println("通过 " + passed + " / 失败 " + failed);
        if (failed > 0) {
            System.exit(1);
        }
    }

    // ------------------------------------------------------------------
    // A. 平台正式契约
    // ------------------------------------------------------------------

    /** 平台完整信封响应（unchanged=false）。 */
    private static void testPlatformEnvelopeFull() {
        HttpBanSource src = newSource();
        BanList l = src.parseList(platformBody(
            "\"exact\":[\"203.0.113.7\"],\"segment\":[\"198.51.100.0\"],\"totalCount\":2,", false));

        check("信封形态：exact 解析出 1 条", l.exact().size() == 1);
        check("信封形态：segment 解析出 1 条", l.segment().size() == 1);
        check("信封形态：exact 内容正确", l.exact().contains("203.0.113.7"));
        check("信封形态：segment 内容正确", l.segment().contains("198.51.100.0"));
        check("信封形态：version 被读出", "e3b0c44298fc1c14".equals(l.version()));
        check("信封形态：unchanged=false", !l.isUnchanged());
        check("信封形态：总数为 2（实测 " + l.size() + "）", l.size() == 2);
    }

    /**
     * ★ 平台 {@code unchanged=true} 分支：<b>不回数组</b>。
     *
     * <p>这是最容易被误判为「空名单」的形态 —— 若当成空名单，会把全部封禁删掉。
     */
    private static void testPlatformEnvelopeUnchanged() {
        HttpBanSource src = newSource();
        BanList l = src.parseList(platformBody("", true));

        check("unchanged=true：被识别为「未变」而非「空名单」", l.isUnchanged());
        check("unchanged=true：version 仍被读出", "e3b0c44298fc1c14".equals(l.version()));
        check("unchanged=true：不抛异常", true);
    }

    /**
     * ★ exact 与 segment 必须<b>保持分离</b>，不能拍平。
     *
     * <p>两者要进引擎的不同列表（{@code bannedIPs} vs {@code bannedIP24}）。
     * 拍平后只能靠后缀反推，而平台的 segment 值不带后缀 → 必然错位，
     * 把精确 IP 塞进 /24 列表会误封 256 倍范围。
     */
    private static void testExactSegmentKeptSeparate() {
        HttpBanSource src = newSource();
        // 构造「同一个网络地址同时出现在两个数组」的极端情况
        BanList l = src.parseList(
            "{\"ok\":true,\"data\":{\"version\":\"v1\",\"unchanged\":false,"
                + "\"exact\":[\"198.51.100.0\"],\"segment\":[\"198.51.100.0\"]},\"requestId\":\"r\"}");

        check("exact 与 segment 分离保存（exact 有 1 条）", l.exact().contains("198.51.100.0"));
        check("exact 与 segment 分离保存（segment 有 1 条）", l.segment().contains("198.51.100.0"));
        check("两者不会被合并成一条", l.exact().size() == 1 && l.segment().size() == 1);
    }

    /** 平台 segment 值是归一化的 {@code x.y.z.0}（不带 /24 后缀），必须原样接受。 */
    private static void testSegmentNormalizedWithoutSuffix() {
        HttpBanSource src = newSource();
        BanList l = src.parseList(
            "{\"ok\":true,\"data\":{\"version\":\"v1\",\"unchanged\":false,"
                + "\"exact\":[],\"segment\":[\"198.51.100.0\"]},\"requestId\":\"r\"}");

        check("无后缀的 segment 被正确归类为段",
            l.segment().contains("198.51.100.0") && l.exact().isEmpty());
    }

    // ------------------------------------------------------------------
    // B. 兼容形态
    // ------------------------------------------------------------------

    /** 早期简化契约 {version, ips:[...]} 仍接受。 */
    private static void testLegacyIpsField() {
        HttpBanSource src = newSource();
        BanList l = src.parseList("{\"version\":\"7\",\"ips\":[\"1.1.1.1\",\"2.2.2.0/24\"]}");

        check("兼容 ips 字段：精确 IP 归类正确", l.exact().contains("1.1.1.1"));
        check("兼容 ips 字段：/24 后缀归类为段", l.segment().contains("2.2.2.0"));
        check("兼容 ips 字段：version 读出", "7".equals(l.version()));
    }

    private static void testBareArray() {
        HttpBanSource src = newSource();
        BanList l = src.parseList("[\"1.1.1.1\",\"2.2.2.2\"]");

        check("裸数组：解析出 2 条", l.size() == 2);
        check("裸数组：version 为 null", l.version() == null);
    }

    /** 平台新增字段不应导致解析失败（前向兼容）。 */
    private static void testUnknownFieldsAreIgnored() {
        HttpBanSource src = newSource();
        BanList l = src.parseList(
            "{\"ok\":true,\"data\":{\"version\":\"9\",\"unchanged\":false,"
                + "\"exact\":[\"3.3.3.3\"],\"segment\":[],"
                + "\"futureField\":{\"nested\":true},\"another\":[1,2,3]},\"requestId\":\"r\"}");

        check("未知字段：不导致解析失败", l.exact().size() == 1);
        check("未知字段：已知字段仍正确", l.exact().contains("3.3.3.3"));
    }

    // ------------------------------------------------------------------
    // C. 必须拒绝（关键安全属性）
    // ------------------------------------------------------------------

    /**
     * ★ 既无 exact/segment 也无兼容 ips → 必须抛异常。
     *
     * <p>若返回空名单，插件会认为「云端解封了所有人」→ 清空全部封禁。
     */
    private static void testMissingArraysThrows() {
        check("缺少 exact/segment/ips：抛异常（不返回空名单）",
            throwsOn("{\"ok\":true,\"data\":{\"version\":\"1\"},\"requestId\":\"r\"}"));
        check("exact 不是数组：抛异常",
            throwsOn("{\"ok\":true,\"data\":{\"exact\":\"203.0.113.7\"},\"requestId\":\"r\"}"));
        check("ips 不是数组：抛异常",
            throwsOn("{\"ips\":\"203.0.113.7\"}"));
    }

    private static void testEmptyBodyThrows() {
        check("空响应体：抛异常", throwsOn(""));
        check("纯空白响应体：抛异常", throwsOn("   \n  "));
    }

    private static void testNonObjectNonArrayThrows() {
        check("响应是字符串：抛异常", throwsOn("\"just a string\""));
        check("响应是数字：抛异常", throwsOn("123"));
        check("响应是 true：抛异常", throwsOn("true"));
    }

    private static void testMalformedJsonThrows() {
        check("JSON 语法错误：抛异常", throwsOn("{\"ips\":["));
        check("JSON 截断：抛异常", throwsOn("{\"ok\":true,\"data\":{\"exact\":[\"1.1.1.1\""));
    }

    /** 信封 ok=false 但 HTTP 2xx：契约异常，必须抛而不是当空名单。 */
    private static void testOkFalseThrows() {
        check("ok=false：抛异常（不当成空名单）",
            throwsOn("{\"ok\":false,\"error\":{\"code\":\"X\",\"message\":\"boom\"},\"requestId\":\"r\"}"));
    }

    // ------------------------------------------------------------------
    // D. 边界
    // ------------------------------------------------------------------

    /**
     * {@code exact: [], segment: []} 是<b>合法</b>响应，语义是「云端已无封禁」。
     *
     * <p>必须与「契约错误」区分开：前者应当真的解封全部，
     * 后者必须抛异常保留现有名单。这条测试锁定这个区分。
     */
    private static void testEmptyArraysAreLegitimateUnban() {
        HttpBanSource src = newSource();
        BanList l = src.parseList(platformBody(
            "\"exact\":[],\"segment\":[],\"totalCount\":0,", false));

        check("空数组：返回空名单（合法解封，非错误）", l.isEmpty());
        check("空数组：不是 unchanged 信号", !l.isUnchanged());
    }

    private static void testIncompleteSnapshotRejected() {
        check("空条目拒绝整批", throwsOn(platformBody("\"exact\":[null],\"segment\":[],",false)));
        check("精确目标不可扩成网段", throwsOn(platformBody("\"exact\":[\"192.0.2.0/24\"],\"segment\":[],",false)));
        check("网段必须从零开始", throwsOn(platformBody("\"exact\":[],\"segment\":[\"192.0.2.43\"],",false)));
        check("无效地址", throwsOn("{\"ips\":[\"192.0.2.999\"]}"));
        check("错误信封", throwsOn("{\"ok\":\"false\",\"data\":{\"ips\":[]}}"));
        check("版本和内容矛盾", throwsOn("{\"version\":\"7\",\"unchanged\":true,\"ips\":[]}"));
        check("IPv6 精确地址", newSource().parseList("{\"ips\":[\"2001:db8::1\"]}").size()==1);
        check("缺少网段列表", throwsOn(platformBody("\"exact\":[],",false)));
        check("缺少精确列表", throwsOn(platformBody("\"segment\":[],",false)));
        check("截断的列表", throwsOn(platformBody("\"exact\":[],\"segment\":[],\"totalCount\":1,",false)));
    }

    /** banEndpoint 推导：必须匹配平台真实路由，且「不猜」。 */
    private static void testDerivedEndpoint() {
        PluginConfig c1 = new PluginConfig();
        c1.endpoint = "https://eirs.cnkd.fun/api/v1/ingest/v1/batch";
        c1.serverId = "srv_abc123";
        check("★ 推导出平台真实路由",
            "https://eirs.cnkd.fun/api/v1/ban/v1/servers/srv_abc123/active"
                .equals(c1.resolvedBanEndpoint()));

        PluginConfig c2 = new PluginConfig();
        c2.endpoint = "https://site.example/custom/path";
        c2.serverId = "srv_abc123";
        check("★ 形态不符时不猜地址（返回空串）", c2.resolvedBanEndpoint().isEmpty());

        PluginConfig c3 = new PluginConfig();
        c3.endpoint = "https://site.example/api/v1/ingest/v1/batch";
        c3.banEndpoint = "https://other.example/ban/v1/sync";
        check("显式配置优先于推导",
            "https://other.example/ban/v1/sync".equals(c3.resolvedBanEndpoint()));

        PluginConfig c4 = new PluginConfig();
        check("endpoint 为空时返回空串", c4.resolvedBanEndpoint().isEmpty());

        PluginConfig c5 = new PluginConfig();
        c5.endpoint = "https://site.example/api/v1/ingest/v1/batch";
        check("缺 serverId 时不猜地址（返回空串）", c5.resolvedBanEndpoint().isEmpty());
    }

    // ------------------------------------------------------------------

    /** 构造平台形态的响应体。 */
    private static String platformBody(String arraysFragment, boolean unchanged) {
        String data = "{\"serverKey\":\"srv_x\",\"version\":\"e3b0c44298fc1c14\","
            + "\"unchanged\":" + unchanged + ","
            + (unchanged ? "" : arraysFragment)
            + "\"maxEntries\":10000,\"maxSegmentEntries\":200,"
            + "\"generatedAt\":\"2026-10-03T09:03:04.510Z\"}";
        return "{\"ok\":true,\"data\":" + data + ",\"requestId\":\"req-1\"}";
    }

    private static HttpBanSource newSource() {
        return new HttpBanSource(new PluginConfig(), quietLog());
    }

    /** body 是否导致解析抛异常。 */
    private static boolean throwsOn(String body) {
        try {
            newSource().parseList(body);
            return false;
        } catch (Throwable t) {
            return true;
        }
    }

    private static LogSink quietLog() {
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
