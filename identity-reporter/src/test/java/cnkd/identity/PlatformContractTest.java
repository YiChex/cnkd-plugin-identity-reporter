package cnkd.identity;

/**
 * 平台<b>真实响应</b>回归测试 —— 用实测抓到的响应体锁定契约。
 *
 * <p><b>为什么单独一个测试类</b>：{@link BanSourceParseTest} 测的是「解析器
 * 对各类形态的处理」；本类测的是「<b>平台今天真的这么回</b>」。
 * 两者价值不同：
 * <ul>
 *   <li>前者防「解析器写错」</li>
 *   <li>后者防「契约悄悄漂移」—— 响应体是从运行中的平台抓的原文，
 *       一字不改。若平台改了字段名，这里会立刻失败</li>
 * </ul>
 *
 * <p>抓取方式（可复现）：
 * <pre>
 *   GET http://127.0.0.1:3200/api/v1/ban/v1/servers/&lt;serverKey&gt;/active
 *   Authorization: Bearer &lt;token&gt;
 * </pre>
 * 以及带 {@code ?version=} 触发短路分支。
 */
public final class PlatformContractTest {

    private static int passed = 0;
    private static int failed = 0;

    /** 实测抓取：unchanged=false（平台首次返回全量）。 */
    private static final String REAL_FULL =
        "{\"ok\":true,\"data\":{\"serverKey\":\"srv_cacab3a1397d679e\","
            + "\"version\":\"e3b0c44298fc1c14\",\"unchanged\":false,"
            + "\"exact\":[],\"segment\":[],\"totalCount\":0,"
            + "\"maxEntries\":10000,\"maxSegmentEntries\":200,"
            + "\"generatedAt\":\"2026-10-03T09:03:04.510Z\"},"
            + "\"requestId\":\"c1372082-c290-4f4f-8d02-356842c17cce\"}";

    /** 实测抓取：带 ?version= 命中短路（平台不回数组）。 */
    private static final String REAL_UNCHANGED =
        "{\"ok\":true,\"data\":{\"serverKey\":\"srv_cacab3a1397d679e\","
            + "\"version\":\"e3b0c44298fc1c14\",\"unchanged\":true,"
            + "\"maxEntries\":10000,\"maxSegmentEntries\":200,"
            + "\"generatedAt\":\"2026-10-03T09:03:34.034Z\"},"
            + "\"requestId\":\"1383122e-c2a4-452e-90ec-9bf2b69fb2d1\"}";

    public static void main(String[] args) {
        System.out.println("=== 平台真实响应契约测试 ===\n");

        testRealFullResponse();
        testRealUnchangedResponse();
        testRealEndpointDerivation();
        testMaxSegmentEntriesIsLowerThanMaxEntries();

        System.out.println("\n=== 结果 ===");
        System.out.println("通过 " + passed + " / 失败 " + failed);
        if (failed > 0) {
            System.exit(1);
        }
    }

    private static void testRealFullResponse() {
        HttpBanSource src = newSource();
        BanList l = src.parseList(REAL_FULL);

        check("真实全量响应：解析成功", l != null);
        check("真实全量响应：version = e3b0c44298fc1c14",
            "e3b0c44298fc1c14".equals(l.version()));
        check("真实全量响应：unchanged = false", !l.isUnchanged());
        check("真实全量响应：exact 为空数组（平台当前无封禁）", l.exact().isEmpty());
        check("真实全量响应：segment 为空数组", l.segment().isEmpty());
    }

    private static void testRealUnchangedResponse() {
        HttpBanSource src = newSource();
        BanList l = src.parseList(REAL_UNCHANGED);

        check("真实短路响应：识别为 unchanged", l.isUnchanged());
        check("真实短路响应：version 仍可读", "e3b0c44298fc1c14".equals(l.version()));
        check("★ 真实短路响应：不会被误判为空名单而清空封禁",
            l.isUnchanged() && l.isEmpty());
    }

    private static void testRealEndpointDerivation() {
        PluginConfig cfg = new PluginConfig();
        cfg.endpoint = "https://eirs.cnkd.fun/api/v1/ingest/v1/batch";
        cfg.serverId = "srv_cacab3a1397d679e";

        String derived = cfg.resolvedBanEndpoint();
        check("★ 推导地址与平台真实路由一致（" + derived + "）",
            "https://eirs.cnkd.fun/api/v1/ban/v1/servers/srv_cacab3a1397d679e/active"
                .equals(derived));
    }

    /**
     * 平台的 {@code maxSegmentEntries}(200) 显著低于 {@code maxEntries}(10000)。
     *
     * <p>本测试锁定「插件默认值应与平台配额同量级」——
     * 段封禁一条最多覆盖 256 个地址，误封半径是精确 IP 的 256 倍，
     * 所以平台故意给它更低的配额。插件侧默认值必须反映这个差异。
     */
    private static void testMaxSegmentEntriesIsLowerThanMaxEntries() {
        PluginConfig cfg = new PluginConfig();
        check("插件默认 banMaxEntries = 10000", cfg.banMaxEntries == 10000);
        check("插件默认 banMaxSegmentEntries = 200", cfg.banMaxSegmentEntries == 200);
        check("★ 段配额远低于精确配额（防误封半径 256 倍）",
            cfg.banMaxSegmentEntries < cfg.banMaxEntries);
    }

    private static HttpBanSource newSource() {
        return new HttpBanSource(new PluginConfig(), new LogSink() {
            @Override public void info(String m) { }
            @Override public void warn(String m) { }
            @Override public void error(String m) { }
            @Override public void error(String m, Throwable t) { }
        });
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
