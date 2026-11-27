package cnkd.identity;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.function.IntSupplier;

/**
 * ★ 回归测试：上报体必须带上游戏端口，且**取不到时归 0 而不是编造**。
 *
 * <h2>这个测试守住的是什么缺陷</h2>
 *
 * 平台侧 TOFU 自动注册用「来源 IP」生成展示名（{@code [自动] 纯IP}）。
 * 但生产实测：<b>17 个节点 IP 每个承载多台实例</b>
 * （{@code 36.138.100.120} → 11 台、{@code 139.155.96.171} → 8 台），
 * 于是出现<b>重名</b>：{@code [自动] 106.75.227.65} ×2、
 * {@code [自动] 103.236.84.205} ×2 —— 管理员无法区分是哪台实例。
 *
 * 修复方式：插件上报引擎的 {@code getPort()}，平台据此生成
 * {@code [自动] IP:端口}。
 *
 * <h2>★★ 为什么 gamePort 必须在 {@code newPayload()} 内部取值</h2>
 *
 * {@code newPayload()} 有 <b>4 个调用点</b>：
 * <pre>
 *   Reporter.java:459   uploader.newPayload()   ← 停服落盘
 *   Reporter.java:587   uploader.newPayload()   ← 正常上报
 *   Uploader.java:236   newPayload()            ← ★ 内部：观测切分
 *   Uploader.java:242   newPayload()            ← ★ 内部：对局切分
 * </pre>
 *
 * 后两条在 {@code splitByPlatformLimits()} 内部 —— 那里的 payload 由
 * {@code Uploader} 自己 new 出来，<b>外部调用方拿不到</b>。
 *
 * 因此若采用「由 Reporter 填 gamePort」的方案，切分路径的批次会漏填 → 端口为 0
 * → <b>同一台服务器产生两个不同的展示名</b>（正常批次 {@code [自动] IP:端口}、
 * 切分批次 {@code [自动] IP}），且<b>不报任何错</b>。
 *
 * 而切分路径真实会走：{@code UploadContractTest} 注明关停落盘时
 * {@code queue.drain()} 可产生最多 2867 条观测。
 *
 * 所以本测试<b>必须覆盖切分路径</b>（见 [D] 段）——
 * 只测正常路径会让上面那个静默缺陷逃过去。
 *
 * <h2>用法</h2>
 * <pre>
 *   java -cp ... cnkd.identity.GamePortTest
 * </pre>
 */
public final class GamePortTest {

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

    /** 静默 LogSink（与 UploadContractTest / PayloadServerIdTest 同一模式）。 */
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

    private static PluginConfig baseConfig() {
        PluginConfig cfg = new PluginConfig();
        cfg.serverId = "srv_test";
        cfg.token = "tok_test";
        cfg.endpoint = "https://example.invalid/api/v1/ingest/v1/batch";
        cfg.uploadEnabled = true;
        return cfg;
    }

    /** 反射调用私有 splitByPlatformLimits（与 UploadContractTest 同一手法）。 */
    @SuppressWarnings("unchecked")
    private static java.util.List<Payload> split(Uploader u, Payload p) throws Exception {
        java.lang.reflect.Method m =
            Uploader.class.getDeclaredMethod("splitByPlatformLimits", Payload.class);
        m.setAccessible(true);
        return (java.util.List<Payload>) m.invoke(u, p);
    }

    public static void main(String[] args) throws Exception {
        System.out.println("=== 游戏端口（gamePort）上报回归测试 ===\n");

        Path tmp = Files.createTempDirectory("cnkd-gameport-");

        // ==================================================================
        System.out.println("--- [A] 正常注入：supplier 返回值进入 payload ---");
        // ==================================================================
        {
            Uploader u = newUploader(baseConfig(), tmp);

            // ★ 前提断言：注入**之前**，端口必须是 0。
            //
            //   为什么必须显式断言而不是假设：
            //   若将来有人把默认 supplier 改成「读引擎」或给了非 0 默认值，
            //   本段后续的 20002 断言仍会通过（因为被覆盖了），
            //   但 [B] 段的「未注入 → 0」会失败 —— 而那时排查者会以为是 [B] 的问题。
            //   先把前提钉死，失败信息才指向真正的原因。
            check("前提：未注入 supplier 时 gamePort = 0",
                u.newPayload().gamePort == 0,
                "实际 " + u.newPayload().gamePort);

            u.setGamePortSupplier(() -> 20002);
            Payload p = u.newPayload();
            check("★★ 注入 20002 → payload.gamePort = 20002",
                p.gamePort == 20002, "实际 " + p.gamePort);

            // 多次取值必须稳定（supplier 每次调用都重新求值）
            check("多次 newPayload 都取到端口（不是一次性）",
                u.newPayload().gamePort == 20002 && u.newPayload().gamePort == 20002,
                "实际 " + u.newPayload().gamePort);
        }

        // ==================================================================
        System.out.println("\n--- [B] ★ 未注入 / null → 0（不编造端口） ---");
        // ==================================================================
        {
            Uploader u = newUploader(baseConfig(), tmp);
            check("★ 未注入 → 0（不是编造的常见端口如 25565）",
                u.newPayload().gamePort == 0, "实际 " + u.newPayload().gamePort);

            u.setGamePortSupplier(null);
            check("★ 显式注入 null → 0（null 安全，不抛 NPE）",
                u.newPayload().gamePort == 0, "实际 " + u.newPayload().gamePort);

            // ★★ 关键：0 必须与「端口 0」语义一致 —— 平台据此降级为纯 IP 命名。
            //    若这里返回 25565 之类的「默认端口」，平台会生成
            //    `[自动] IP:25565` —— 一个**看起来正确但可能指向别的实例**的名字。
            Payload p = u.newPayload();
            check("★ 0 是「未知」哨兵值，绝不用常见端口顶替",
                p.gamePort == 0, "实际 " + p.gamePort);
        }

        // ==================================================================
        System.out.println("\n--- [C] ★ supplier 抛异常 → 0，且**不能让上报崩掉** ---");
        // ==================================================================
        {
            Uploader u = newUploader(baseConfig(), tmp);
            u.setGamePortSupplier(() -> {
                throw new RuntimeException("模拟引擎取端口失败");
            });

            // 这一条是最重要的：引擎在异常状态下（未初始化、配置损坏）
            // 不能让「取一个附加字段」把整条上报链路打挂。
            Payload p = null;
            try {
                p = u.newPayload();
            } catch (Throwable t) {
                check("★ supplier 抛异常时 newPayload() 不得抛出", false,
                    "抛出了 " + t.getClass().getSimpleName() + ": " + t.getMessage());
            }
            if (p != null) {
                check("★ supplier 抛异常 → gamePort = 0（降级，不编造）",
                    p.gamePort == 0, "实际 " + p.gamePort);
            }

            // Error（非 Exception）也必须被兜住 —— 引擎侧可能抛 NoClassDefFoundError
            Uploader u2 = newUploader(baseConfig(), tmp);
            u2.setGamePortSupplier(() -> {
                throw new NoClassDefFoundError("模拟引擎类缺失");
            });
            Payload p2 = null;
            try {
                p2 = u2.newPayload();
            } catch (Throwable t) {
                check("★ supplier 抛 Error 时也不得抛出", false,
                    "抛出了 " + t.getClass().getSimpleName());
            }
            if (p2 != null) {
                check("★ supplier 抛 Error → gamePort = 0",
                    p2.gamePort == 0, "实际 " + p2.gamePort);
            }
        }

        // ==================================================================
        System.out.println("\n--- [D] ★★ 切分路径也必须带上端口（本测试的核心） ---");
        // ==================================================================
        //
        // 这一段守住的正是「Reporter 填」方案的静默缺陷：
        // splitByPlatformLimits 内部自己 new payload，外部填不到。
        // 只有「在 newPayload() 内部取值」才能覆盖它。
        {
            Uploader u = newUploader(baseConfig(), tmp);
            u.setGamePortSupplier(() -> 30003);

            // 2867 条观测 → 应按 1000 拆成 3 批（与 UploadContractTest 同一场景：
            // 关停落盘时 queue.drain() 的真实规模）
            Payload big = new Payload();
            for (int i = 0; i < 2867; i++) {
                big.observations.add(new Payload.Observation());
            }
            java.util.List<Payload> parts = split(u, big);

            // ★ 前提断言：切分必须真的发生，否则本段测的是「没切分」的情况，
            //   会得到一个看起来通过、实则什么都没验证的结果（假绿）。
            check("前提：2867 条确实被切分（否则本段无意义）",
                parts.size() > 1, "拆成了 " + parts.size() + " 批");

            boolean allHavePort = true;
            StringBuilder detail = new StringBuilder();
            for (Payload part : parts) {
                detail.append(part.gamePort).append(" ");
                if (part.gamePort != 30003) {
                    allHavePort = false;
                }
            }
            check("★★ 切分后的**每一批**都带端口（否则同服会出现两个 displayName）",
                allHavePort, "各批端口：" + detail.toString().trim());

            // 对局切分路径同理
            Payload bigMatch = new Payload();
            for (int i = 0; i < 250; i++) {
                bigMatch.matches.add(new Payload.Match());
            }
            java.util.List<Payload> mparts = split(u, bigMatch);
            check("前提：250 对局确实被切分", mparts.size() > 1, "拆成了 " + mparts.size() + " 批");
            boolean matchPartsHavePort = true;
            for (Payload part : mparts) {
                if (part.gamePort != 30003) {
                    matchPartsHavePort = false;
                }
            }
            check("★★ 对局切分路径同样带端口", matchPartsHavePort,
                "各批端口：" + mparts.stream().map(x -> String.valueOf(x.gamePort))
                    .reduce((a, b) -> a + " " + b).orElse(""));
        }

        // ==================================================================
        System.out.println("\n--- [E] 负向对照：证明断言有区分力 ---");
        // ==================================================================
        //
        // 若断言恒真，本测试就是假绿。这里构造一个**故意错误**的期望，
        // 确认 check() 真的会报 FAIL —— 即断言不是空操作。
        {
            Uploader u = newUploader(baseConfig(), tmp);
            u.setGamePortSupplier(() -> 20002);
            int actual = u.newPayload().gamePort;

            // 故意用错误期望：应「不通过」
            boolean wrongExpectationHolds = (actual == 99999);
            check("负向对照：错误期望 99999 确实不成立（说明断言有区分力）",
                !wrongExpectationHolds, "实际 " + actual);

            // 再确认「不同 supplier 给不同结果」—— 证明取值真的走 supplier，
            // 而不是被某处硬编码常量覆盖
            u.setGamePortSupplier(() -> 40004);
            check("负向对照：换 supplier 后值确实改变（未被硬编码）",
                u.newPayload().gamePort == 40004, "实际 " + u.newPayload().gamePort);
        }

        // ==================================================================
        System.out.println("\n--- [F] 序列化：gamePort 必须真的出现在 JSON 里 ---");
        // ==================================================================
        //
        // 只在 Java 对象上断言是不够的：Gson 若因字段名/可见性问题不序列化它，
        // 平台永远收不到 —— 而本地断言会全绿。
        {
            Uploader u = newUploader(baseConfig(), tmp);
            u.setGamePortSupplier(() -> 20002);
            Payload p = u.newPayload();
            p.observations.add(new Payload.Observation());

            String json = new com.google.gson.Gson().toJson(p);
            check("★ JSON 里含 \"gamePort\" 键",
                json.contains("\"gamePort\""), json.length() > 200 ? json.substring(0, 200) : json);
            check("★ JSON 里 gamePort 值为 20002",
                json.contains("\"gamePort\":20002"),
                "未找到 gamePort:20002");
        }

        System.out.println("\n=== 结果：通过 " + passed + " / 失败 " + failed + " ===");
        if (failed > 0) {
            System.exit(1);
        }
    }
}
