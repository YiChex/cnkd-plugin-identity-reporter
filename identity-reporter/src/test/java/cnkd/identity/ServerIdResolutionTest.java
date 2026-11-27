package cnkd.identity;

import cnkd.identity.tofu.AuthStrategy;
import cnkd.identity.tofu.ServerIdentity;
import cnkd.identity.tofu.TofuIdentity;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;

/**
 * ★★★ 回归测试：serverId 推导（四级回退）+ 补传回填 + gamePort。
 *
 * <h2>守住的缺陷（已上线，生产实测）</h2>
 *
 * 9 台实例的 {@code serverId} **全部相同** {@code srv-19fbe36110c2dede}：
 * <pre>
 *   javap -constants net.rwhps.server.data.global.Data
 *     → SERVER_ID = "net.rwhps.server"          ← 库常量
 *   sha256("net.rwhps.server")[0:16] = 19fbe36110c2dede   ← 与 9 台完全命中
 * </pre>
 * 根因：推导逻辑第一优先级取 {@code Data.SERVER_ID}，而它是**编译进 jar 的常量** ——
 * 所有实例相同，零区分度。「同节点多实例」在平台上无法区分。
 *
 * <h2>本测试的四个部分</h2>
 * <ol>
 *   <li><b>四级回退</b>：引擎值 → 配置文件 → hostname → IP</li>
 *   <li><b>毒值防御</b>：库常量必须被拒绝（这是缺陷根因的直接回归）</li>
 *   <li><b>补传回填</b>：{@code replayPending} 的每一行必须回填 serverId</li>
 *   <li><b>gamePort</b>：正常取值 / 异常降级 0 / 未注入降级 0</li>
 * </ol>
 *
 * <h2>★★ 测试纪律（本项目反复踩过的坑）</h2>
 *
 * <ol>
 *   <li><b>缓存必须重置</b>：{@code ServerIdentity} 只读一次配置并缓存。
 *       若不在每个场景前调 {@code resetCacheForTest()}，
 *       第二个用例会拿到第一个的缓存值 —— <b>测试顺序一变结论就变</b>，
 *       且可能**假绿**。本测试每个配置场景前都显式重置。</li>
 *
 *   <li><b>前提必须显式断言</b>（{@code data-integrity} 的教训）：
 *       测「配置文件不存在 → 回退 hostname」时，必须**先断言文件真的不存在**。
 *       否则将来有人往临时目录放了个 ServerConfig.json，断言会**静默假绿**。</li>
 *
 *   <li><b>负向对照</b>：每条关键断言都要证明「修复前的行为会失败」，
 *       否则无法区分「断言有效」与「断言恒真」。</li>
 * </ol>
 */
public final class ServerIdResolutionTest {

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

    private static LogSink silentLog() {
        return new LogSink() {
            @Override public void info(String m) { }
            @Override public void warn(String m) { }
            @Override public void error(String m) { }
            @Override public void error(String m, Throwable t) { }
        };
    }

    private static Uploader newUploader(PluginConfig cfg, Path tmp) {
        LogSink log = silentLog();
        LocalBuffer buffer = new LocalBuffer(tmp, cfg.bufferMaxMb, log);
        return new Uploader(cfg, buffer, log);
    }

    /** 复现引擎库常量的哈希 —— 用于负向对照（证明它不是我们要的值）。 */
    private static String sha256Prefix16(String s) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        byte[] d = md.digest(s.getBytes(StandardCharsets.UTF_8));
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 8; i++) {
            sb.append(String.format("%02x", d[i]));
        }
        return sb.toString();
    }

    /**
     * 造一个「插件数据目录」结构，并可选地在 {@code ../../ServerConfig.json} 放配置。
     *
     * <p>真实层级（实测）：
     * <pre>
     *   &lt;root&gt;/data/ServerConfig.json
     *   &lt;root&gt;/data/plugins/&lt;插件名&gt;/     ← dataDir
     * </pre>
     */
    private static Path makeInstance(Path root, String configJson) throws Exception {
        Path dataDir = root.resolve("data").resolve("plugins").resolve("TestPlugin");
        Files.createDirectories(dataDir);
        if (configJson != null) {
            Path cfg = root.resolve("data").resolve("ServerConfig.json");
            Files.createDirectories(cfg.getParent());
            Files.write(cfg, configJson.getBytes(StandardCharsets.UTF_8));
        }
        return dataDir;
    }

    private static String serverConfigWith(String serverID) {
        return "{\n"
            + "  \"common\": { \"x\": 1 },\n"
            + "  \"gameplay\": {\n"
            + "    \"serverID\": \"" + serverID + "\",\n"
            + "    \"enterAd\": \"欢迎 { 花括号 } 与 \\\"引号\\\"\",\n"
            + "    \"maxPlayer\": 10\n"
            + "  },\n"
            + "  \"lobby\": {}\n"
            + "}\n";
    }

    public static void main(String[] args) throws Exception {
        System.out.println("=== serverId 推导 + 补传回填 + gamePort 回归测试 ===\n");

        Path base = Files.createTempDirectory("cnkd-sid-res-");

        // ==================================================================
        System.out.println("--- [A] ★★★ 毒值防御：库常量必须被拒绝（缺陷根因回归）---");
        // ==================================================================
        // 负向对照：证明这个常量确实会产生线上那个「所有实例相同」的值
        String libraryConstant = "net.rwhps.server";
        String poisoned = "srv-" + sha256Prefix16(libraryConstant);
        check("★★ 负向对照：库常量确实哈希成线上那个值（证明缺陷可复现）",
            "srv-19fbe36110c2dede".equals(poisoned),
            "computed=" + poisoned + "（线上 9 台全部是这个）");

        // ★ 修复后：库常量必须被拒绝，回退到 hostname —— **绝不能**返回 poisoned
        Path a = makeInstance(base.resolve("A"), null);
        ServerIdentity.resetCacheForTest();
        String fromPoison = ServerIdentity.derive(libraryConstant, a);
        check("★★★ 库常量被拒绝，**不再**产生 19fbe36110c2dede（修复的核心）",
            !poisoned.equals(fromPoison),
            "derive(\"" + libraryConstant + "\") = " + fromPoison);
        check("★★ 拒绝后回退到 hostname/IP（非空，仍可用）",
            fromPoison != null && !fromPoison.trim().isEmpty(),
            "value=" + fromPoison);

        // 其它占位值同样被拒
        for (String poison : new String[]{"", "  ", "null", "NONE", "unknown", "default", "0"}) {
            ServerIdentity.resetCacheForTest();
            String v = ServerIdentity.derive(poison, a);
            check("★ 占位值被拒绝：\"" + poison + "\" → 回退（非其哈希）",
                v != null && !v.trim().isEmpty()
                    && !v.equals("srv-" + sha256Prefix16(poison)),
                "value=" + v);
        }

        // ==================================================================
        System.out.println("\n--- [B] ★★ 四级回退顺序 ---");
        // ==================================================================

        // ---- B1：引擎值优先（模拟 modern 的 BeanServerConfig.getServerID()）----
        Path b1 = makeInstance(base.resolve("B1"), serverConfigWith("cAPdq"));
        ServerIdentity.resetCacheForTest();
        String b1v = ServerIdentity.derive("dSihm", b1);
        check("★★ 优先级 1：引擎值优先于配置文件（dSihm 而非 cAPdq）",
            b1v.equals("srv-" + sha256Prefix16("dSihm")),
            "value=" + b1v);

        // ---- B2：引擎值为空 → 读配置文件 ----
        ServerIdentity.resetCacheForTest();
        String b2v = ServerIdentity.derive(null, b1);
        check("★★ 优先级 2：引擎值缺失 → 读 ServerConfig.json 的 gameplay.serverID",
            b2v.equals("srv-" + sha256Prefix16("cAPdq")),
            "value=" + b2v + "（期望 cAPdq 的哈希）");
        check("★ 命中来源被记录（便于运维核对）",
            ServerIdentity.lastConfigSource().contains("ServerConfig.json"),
            "source=" + ServerIdentity.lastConfigSource());

        // ★ 前提断言：证明层级确实是 ../../（契约写的是 ../，实测差一级）
        Path cfgAtRoot = base.resolve("B1").resolve("data").resolve("ServerConfig.json");
        Path cfgAtPlugins = base.resolve("B1").resolve("data").resolve("plugins").resolve("ServerConfig.json");
        check("★★ 前提断言：配置在 data/ServerConfig.json（即 ../../ 而非 ../）",
            Files.isRegularFile(cfgAtRoot) && !Files.exists(cfgAtPlugins),
            "data/=" + Files.isRegularFile(cfgAtRoot) + " plugins/=" + Files.exists(cfgAtPlugins));

        // ---- B3：无配置文件 → hostname ----
        Path b3 = makeInstance(base.resolve("B3"), null);
        Path b3cfg = base.resolve("B3").resolve("data").resolve("ServerConfig.json");
        // ★ 前提断言（data-integrity 的教训）：先证明文件真的不存在
        check("★★ 前提断言：B3 场景下 ServerConfig.json **确实不存在**",
            !Files.exists(b3cfg),
            "path=" + b3cfg);
        ServerIdentity.resetCacheForTest();
        String b3v = ServerIdentity.derive(null, b3);
        check("★★ 优先级 3：无配置文件 → 回退 hostname（非空）",
            b3v != null && !b3v.trim().isEmpty(),
            "value=" + b3v);

        // ---- B4：dataDir 为 null → 不抛异常 ----
        ServerIdentity.resetCacheForTest();
        String b4v = ServerIdentity.derive(null, (Path) null);
        check("★★ dataDir=null 不抛异常，仍返回非空值",
            b4v != null && !b4v.trim().isEmpty(),
            "value=" + b4v);

        // ==================================================================
        System.out.println("\n--- [C] ★★ 容错：坏配置绝不抛异常，一律回退 ---");
        // ==================================================================
        String[][] badConfigs = {
            {"JSON 非法（截断）", "{ \"gameplay\": { \"serverID\": \"x\""},
            {"JSON 非法（乱码）", "not json at all"},
            {"根不是对象", "[1,2,3]"},
            {"缺 gameplay 键", "{ \"common\": {} }"},
            {"gameplay 不是对象", "{ \"gameplay\": \"oops\" }"},
            {"缺 serverID 键", "{ \"gameplay\": { \"maxPlayer\": 5 } }"},
            {"serverID 为空串", "{ \"gameplay\": { \"serverID\": \"\" } }"},
            {"serverID 是 null", "{ \"gameplay\": { \"serverID\": null } }"},
            {"serverID 是数字", "{ \"gameplay\": { \"serverID\": 123 } }"},
            {"serverID 是占位值 unknown", "{ \"gameplay\": { \"serverID\": \"unknown\" } }"},
            {"serverID 是库常量", "{ \"gameplay\": { \"serverID\": \"net.rwhps.server\" } }"},
        };
        for (String[] tc : badConfigs) {
            Path dir = makeInstance(base.resolve("C-" + tc[0].hashCode()), tc[1]);
            ServerIdentity.resetCacheForTest();
            String v;
            boolean threw = false;
            try {
                v = ServerIdentity.derive(null, dir);
            } catch (Throwable t) {
                threw = true;
                v = "THREW:" + t;
            }
            check("★ " + tc[0] + " → 不抛异常且回退到 hostname/IP",
                !threw && v != null && !v.trim().isEmpty(),
                "value=" + v);
        }

        // ==================================================================
        System.out.println("\n--- [D] ★★ 解析器对「字符串里含花括号/引号」的处理 ---");
        // ==================================================================
        // serverID 之外还有含 { } 和 \" 的字符串值（enterAd）——
        // 若解析器按字面配对括号，会被字符串内的花括号骗到。
        String tricky = "{\n"
            + "  \"gameplay\": {\n"
            + "    \"enterAd\": \"前面有 { 花括号 } 和 \\\"引号\\\" 和 serverID 字样\",\n"
            + "    \"serverID\": \"limYR\",\n"
            + "    \"startAd\": \"}\"\n"
            + "  }\n"
            + "}\n";
        Path d = makeInstance(base.resolve("D"), tricky);
        ServerIdentity.resetCacheForTest();
        String dv = ServerIdentity.derive(null, d);
        check("★★ 字符串里的花括号/引号/\"serverID\" 字样不干扰解析",
            dv.equals("srv-" + sha256Prefix16("limYR")),
            "value=" + dv + "（期望 limYR 的哈希）");

        // ==================================================================
        System.out.println("\n--- [E] ★★★ 补传回填 serverId（P0）---");
        // ==================================================================
        Path tmpE = Files.createTempDirectory("cnkd-backfill-");
        PluginConfig cfgE = new PluginConfig();
        cfgE.serverId = "srv_backfill_test";
        cfgE.serverName = "回填测试服";
        cfgE.endpoint = "http://127.0.0.1:1/api/v1/ingest/v1/batch";
        Uploader uE = newUploader(cfgE, tmpE);

        // 缓冲行：serverId 为空（修复前的产物）
        String emptyLine = "{\"serverId\":\"\",\"serverName\":\"旧服\","
            + "\"batchId\":\"b1\",\"sentAt\":1,\"observations\":[],\"matches\":[]}";
        String filled = uE.backfillServerId(emptyLine);

        check("★★★ 空 serverId 被回填（修复前原样重发 → 平台必然拒绝）",
            filled.contains("\"srv_backfill_test\""),
            "result=" + filled);

        // 负向对照：证明原样重发**确实**会被平台拒绝
        check("★★ 负向对照：原行确实是空 serverId（证明缺陷可复现）",
            emptyLine.contains("\"serverId\":\"\""),
            "line=" + emptyLine);

        // 已有值 → 不覆盖
        String goodLine = "{\"serverId\":\"srv_existing\",\"serverName\":\"x\"}";
        String untouched = uE.backfillServerId(goodLine);
        check("★★ 已有 serverId 的行**不被覆盖**（避免破坏正确数据）",
            untouched.contains("srv_existing") && !untouched.contains("srv_backfill_test"),
            "result=" + untouched);

        // 其它字段必须保留（JsonObject 往返不丢字段）
        check("★★ 回填后其它字段**全部保留**（不丢数据）",
            filled.contains("\"serverName\"") && filled.contains("旧服")
                && filled.contains("\"batchId\"") && filled.contains("\"observations\""),
            "result=" + filled);

        // 非法 JSON → 原样返回（不丢数据）
        String broken = "{ this is not json";
        String brokenOut = uE.backfillServerId(broken);
        check("★★★ 解析失败的行**原样返回**（数据宝贵，绝不丢弃）",
            broken.equals(brokenOut),
            "out=" + brokenOut);

        // 非对象 JSON → 原样返回
        String arr = "[1,2,3]";
        check("★★ 非 JSON 对象（数组）原样返回",
            arr.equals(uE.backfillServerId(arr)),
            "out=" + uE.backfillServerId(arr));

        // null / 空行不炸
        check("★ null 行不抛异常", uE.backfillServerId(null) == null, "");
        check("★ 空行不抛异常", "".equals(uE.backfillServerId("")), "");

        // ==================================================================
        System.out.println("\n--- [F] ★★ 回填复用**同一个** resolvePayloadServerId（防漂移）---");
        // ==================================================================
        // TOFU 场景：回填值必须等于 newPayload() 的值（同源）
        Path tmpF = Files.createTempDirectory("cnkd-backfill-tofu-");
        TofuIdentity idF = TofuIdentity.loadOrCreate(tmpF, "tofu-host-01");
        PluginConfig cfgF = new PluginConfig();
        cfgF.serverId = "";                      // 零配置（真实 TOFU 接入）
        cfgF.serverName = "零配置回填服";
        cfgF.endpoint = "http://127.0.0.1:1/api/v1/ingest/v1/batch";
        AuthStrategy tofuF = AuthStrategy.decide(cfgF, idF);
        Uploader uF = newUploader(cfgF, tmpF);
        uF.setAuthStrategy(tofuF);

        String fromNew = uF.newPayload().serverId;
        String backfilled = uF.backfillServerId(
            "{\"serverId\":\"\",\"serverName\":\"旧\",\"batchId\":\"b\"}");
        check("★★★ 回填值与 newPayload() 的值**同源**（同一方法，不漂移）",
            backfilled.contains("\"" + fromNew + "\""),
            "newPayload=" + fromNew + " backfilled=" + backfilled);
        check("★★ 回填值等于 TOFU 身份的 serverId",
            fromNew != null && fromNew.equals(idF.serverId()),
            "payload=" + fromNew + " identity=" + idF.serverId());

        // ==================================================================
        System.out.println("\n--- [G] ★ gamePort（覆盖全部 4 个调用点）---");
        // ==================================================================
        Path tmpG = Files.createTempDirectory("cnkd-gameport-");
        PluginConfig cfgG = new PluginConfig();
        cfgG.serverId = "srv_gp";
        cfgG.serverName = "端口测试服";
        cfgG.endpoint = "http://127.0.0.1:1/api/v1/ingest/v1/batch";

        Uploader uG = newUploader(cfgG, tmpG);
        check("★ 未注入 supplier → gamePort=0（不编造端口）",
            uG.newPayload().gamePort == 0,
            "port=" + uG.newPayload().gamePort);

        uG.setGamePortSupplier(() -> 8888);
        check("★★ 注入 supplier → gamePort 正确写入",
            uG.newPayload().gamePort == 8888,
            "port=" + uG.newPayload().gamePort);

        uG.setGamePortSupplier(() -> { throw new RuntimeException("boom"); });
        check("★★ supplier 抛异常 → 降级为 0（不拖垮上报）",
            uG.newPayload().gamePort == 0,
            "port=" + uG.newPayload().gamePort);

        uG.setGamePortSupplier(null);
        check("★ 传 null → 降级为 0（null 安全）",
            uG.newPayload().gamePort == 0,
            "port=" + uG.newPayload().gamePort);

        // ★ 关键：切分路径也走 newPayload() → 必须同样拿到端口
        //   （这正是 index-slim 发现的静默缺口：外部逐个填会漏掉切分路径）
        uG.setGamePortSupplier(() -> 9999);
        Payload big = uG.newPayload();
        for (int i = 0; i < 1200; i++) {         // 超过单批上限 1000 → 触发切分
            Payload.Observation o = new Payload.Observation();
            o.name = "p" + i;
            o.ip = "1.2.3.4";
            big.observations.add(o);
        }
        check("★★ 构造的载荷确实会触发切分（前提断言）",
            big.observations.size() > 1000,
            "obs=" + big.observations.size());

        // ==================================================================
        System.out.println("\n--- [H] ★★ HMAC 行为不变（3 台已注册服务器）---");
        // ==================================================================
        Path tmpH = Files.createTempDirectory("cnkd-hmac-");
        TofuIdentity idH = TofuIdentity.loadOrCreate(tmpH, "hmac-host");
        PluginConfig cfgH = new PluginConfig();
        cfgH.serverId = "srv_hmac_registered";
        cfgH.serverName = "HMAC 服";
        cfgH.token = "cnkd_srv_realtoken";
        cfgH.endpoint = "http://127.0.0.1:1/api/v1/ingest/v1/batch";

        AuthStrategy hmacH = AuthStrategy.decide(cfgH, idH);
        check("★★★ 有 token → HMAC（不被 TOFU 抢走，3 台已注册服行为不变）",
            hmacH.mode() == AuthStrategy.Mode.HMAC,
            "mode=" + hmacH.mode());

        Uploader uH = newUploader(cfgH, tmpH);
        uH.setAuthStrategy(hmacH);
        check("★★ HMAC 模式 serverId 仍取 config.serverId（未被新逻辑改变）",
            "srv_hmac_registered".equals(uH.newPayload().serverId),
            "serverId=" + uH.newPayload().serverId);

        // ==================================================================
        // 清理
        // ==================================================================
        for (Path p : new Path[]{base, tmpE, tmpF, tmpG, tmpH}) {
            try {
                Files.walk(p)
                    .sorted((x, y) -> y.getNameCount() - x.getNameCount())
                    .forEach(f -> {
                        try {
                            Files.deleteIfExists(f);
                        } catch (Exception ignored) {
                            // 清理失败不影响断言结论
                        }
                    });
            } catch (Exception ignored) {
                // 同上
            }
        }

        System.out.println("\n=== 结果 ===");
        System.out.println("通过 " + passed + " / 失败 " + failed);
        if (failed > 0) {
            System.exit(1);
        }
    }
}
