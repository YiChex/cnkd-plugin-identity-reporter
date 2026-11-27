package cnkd.identity.tofu;

import cnkd.identity.PluginConfig;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;

/**
 * ★ TOFU 自动注册的单元测试。
 *
 * <h2>为什么这些断言是「必须」的</h2>
 *
 * TOFU 改动触及认证路径 —— 那是本插件最不能出错的地方：
 * <ul>
 *   <li>密钥**不稳定** → 每次重启都变成新服务器（身份漂移）</li>
 *   <li>HMAC 被意外改成 TOFU → 所有**已注册服务器**立即失去上报能力</li>
 *   <li>签名覆盖内容变了 → 平台校验失败，且失败原因极难排查</li>
 * </ul>
 *
 * <p>本测试用**独立进程可跑**的 main() 风格（与项目既有测试一致）。
 */
public final class TofuTest {

    private static int passed = 0;
    private static int failed = 0;
    private static Path tmpDir;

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

    public static void main(String[] args) throws Exception {
        tmpDir = Files.createTempDirectory("tofu-test-");
        System.out.println("=== TOFU 自动注册测试 ===");
        System.out.println("临时目录：" + tmpDir);

        try {
            testKeyGenerationAndPersistence();
            testConcurrentFirstLaunch();
            testServerIdentityStability();
            testAuthStrategySelection();
            testSignatureInterop();
            testConfigZeroConfig();
        } finally {
            cleanup(tmpDir);
        }

        System.out.println("\n=== 结果 ===");
        System.out.println("通过 " + passed + " / 失败 " + failed);
        if (failed > 0) {
            System.exit(1);
        }
    }

    // ------------------------------------------------------------------
    // [A] 密钥生成与持久化
    // ------------------------------------------------------------------

    private static void testKeyGenerationAndPersistence() throws Exception {
        System.out.println("\n--- [A] ★★ 密钥生成与持久化（身份稳定的前提）---");

        Path dir = Files.createDirectory(tmpDir.resolve("keys"));

        // 首次：应生成新身份
        TofuIdentity first = TofuIdentity.loadOrCreate(dir, "srv-test-001");
        check("★★ 首次调用生成身份（非 null）", first != null);
        if (first == null) {
            return;
        }
        check("★★ 标记为「新建」", first.isNewlyCreated());
        check("★ serverId 采用传入的推导值", "srv-test-001".equals(first.serverId()),
            first.serverId());

        String fp1 = first.fingerprint();
        String pub1 = first.publicKeyBase64();
        check("★ 公钥为 Base64（44 字节 SPKI）",
            Base64.getDecoder().decode(pub1).length == 44,
            String.valueOf(Base64.getDecoder().decode(pub1).length));

        // 密钥文件应已落盘
        Path keyFile = dir.resolve("tofu-identity.json");
        check("★★ 密钥文件已写入磁盘", Files.isRegularFile(keyFile));
        check("★ 文件内容含私钥字段",
            new String(Files.readAllBytes(keyFile), "UTF-8").contains("privateKeyPkcs8"));

        // ★★ 关键：再次调用必须复用同一身份
        TofuIdentity second = TofuIdentity.loadOrCreate(dir, "srv-DIFFERENT-ignored");
        check("★★★ 二次调用复用同一身份（不生成新密钥）", second != null);
        if (second != null) {
            check("★★★ 公钥指纹不变（这是「不漂移」的核心）",
                fp1.equals(second.fingerprint()),
                fp1 + " vs " + second.fingerprint());
            check("★★ 标记为「复用」而非新建", !second.isNewlyCreated());
            // 已有身份时，传入的新推导值**不应**覆盖已存 serverId ——
            // 否则改了 hostname 就会变成另一台服务器
            check("★★ 已存 serverId 不被新推导值覆盖",
                "srv-test-001".equals(second.serverId()), second.serverId());
        }

        // ---- 损坏的文件不应导致崩溃 ----
        Path dir2 = Files.createDirectory(tmpDir.resolve("broken"));
        Files.write(dir2.resolve("tofu-identity.json"), "{not valid json".getBytes("UTF-8"));
        TofuIdentity recovered = TofuIdentity.loadOrCreate(dir2, "srv-recovered");
        check("★★ 密钥文件损坏时不抛异常，重新生成",
            recovered != null && recovered.isNewlyCreated());

        // ---- 空目录路径也应可用 ----
        Path dir3 = Files.createDirectory(tmpDir.resolve("empty-id"));
        TofuIdentity noFallback = TofuIdentity.loadOrCreate(dir3, "");
        check("★ 无推导值时用公钥指纹兜底生成 serverId",
            noFallback != null && noFallback.serverId().startsWith("srv-"),
            noFallback == null ? "null" : noFallback.serverId());
    }

    // ------------------------------------------------------------------
    // [A2] ★★★ 并发首启（实测发现过的真实缺陷）
    // ------------------------------------------------------------------

    /**
     * 并发首次启动必须**收敛到同一套密钥**。
     *
     * <h2>这是一个实测发现的真实缺陷的回归测试</h2>
     *
     * 修复前：8 个线程同时首次调用 → **产生 8 套不同的密钥**，
     * 只有最后落盘的那套留在磁盘上。
     *
     * <p>后果：进程 A 用 keyA 上报、进程 B 用 keyB 上报 →
     * 平台把**同一台服务器注册成两台**（身份漂移）。
     * 而「不漂移」正是 TOFU 的核心价值。
     *
     * <p>真实触发条件罕见（单进程内不会并发），但包括：
     * 同目录双实例启动、插件 reload 时旧线程未退净、共享网络存储。
     *
     * <p>修复方式：用 {@code Files.createFile} 的原子性抢锁，
     * 抢不到的一方等待后重读对方写好的密钥。
     */
    private static void testConcurrentFirstLaunch() throws Exception {
        System.out.println("\n--- [A2] ★★★ 并发首启（必须收敛到同一套密钥）---");

        Path dir = Files.createDirectory(tmpDir.resolve("concurrent"));
        final int N = 8;

        java.util.concurrent.ExecutorService pool =
            java.util.concurrent.Executors.newFixedThreadPool(N);
        java.util.concurrent.CountDownLatch start =
            new java.util.concurrent.CountDownLatch(1);
        @SuppressWarnings("unchecked")
        java.util.concurrent.Future<String>[] futures =
            new java.util.concurrent.Future[N];

        for (int i = 0; i < N; i++) {
            final int idx = i;
            futures[i] = pool.submit(() -> {
                start.await();
                TofuIdentity id = TofuIdentity.loadOrCreate(dir, "srv-c-" + idx);
                return id == null ? "null" : id.publicKeyBase64();
            });
        }
        start.countDown();

        java.util.Set<String> keys = new java.util.HashSet<>();
        int nulls = 0;
        for (java.util.concurrent.Future<String> f : futures) {
            String k = f.get();
            if ("null".equals(k)) {
                nulls++;
            } else {
                keys.add(k);
            }
        }
        pool.shutdown();

        check("★★★ 并发首启不产生 null（全部成功）", nulls == 0, "nulls=" + nulls);
        check("★★★ " + N + " 个并发调用收敛到**同一套**密钥（修复前是 " + N + " 套）",
            keys.size() == 1, "distinct=" + keys.size());

        // 磁盘上的密钥必须是其中之一（不能是「谁都没用」的孤儿密钥）
        Path kf = dir.resolve("tofu-identity.json");
        check("★★ 密钥文件已落盘", Files.isRegularFile(kf));
        if (Files.isRegularFile(kf) && keys.size() == 1) {
            String content = new String(Files.readAllBytes(kf), "UTF-8");
            String diskKey = extractJsonField(content, "publicKeySpki");
            check("★★★ 磁盘密钥 == 各线程拿到的密钥（无孤儿）",
                keys.contains(diskKey),
                "磁盘密钥不在返回集合里 = 有进程用着平台永远见不到的身份");
        }

        // 锁文件必须已清理（否则下次启动会被误判为「有人在生成」）
        check("★★ 锁文件已释放", !Files.exists(dir.resolve("tofu-identity.json.lock")));

        // 收敛后再次调用仍复用同一身份
        TofuIdentity again = TofuIdentity.loadOrCreate(dir, "srv-different");
        check("★★ 并发后再次调用复用同一身份",
            again != null && keys.contains(again.publicKeyBase64()));

        // ---- ★★★ 残留锁场景（我自查时发现的第二个漏洞）----
        //
        // 「锁存在但密钥文件不存在」有三种成因：
        //   1. 上次崩溃留下的**陈旧**锁（mtime 是过去）
        //   2. 上次「刚创建锁就崩」留下的**新鲜**锁
        //   3. 密钥文件被人为删除但锁还在
        //
        // 第一版修复只处理了 (1)（按 mtime 判陈旧），但 (2)(3) 仍会
        // 让所有等待者超时后各自生成密钥（实测 4 并发 → 4 套）。
        //
        // 最终修复：**正确性不依赖锁** —— 用 CREATE_NEW 原子创建裁决，
        // 输的一方**轮询等待赢家写完**（而不是立刻自己写，
        // 那会覆盖赢家的密钥）。
        for (String label : new String[]{"陈旧锁", "新鲜残留锁"}) {
            Path d = Files.createDirectory(tmpDir.resolve("residual-" + label.hashCode()));
            Path lk = d.resolve("tofu-identity.json.lock");
            Files.createFile(lk);
            if ("陈旧锁".equals(label)) {
                // 把 mtime 拨到 60 秒前
                Files.setLastModifiedTime(lk,
                    java.nio.file.attribute.FileTime.fromMillis(
                        System.currentTimeMillis() - 60_000));
            }

            java.util.concurrent.ExecutorService p2 =
                java.util.concurrent.Executors.newFixedThreadPool(4);
            java.util.concurrent.CountDownLatch s2 =
                new java.util.concurrent.CountDownLatch(1);
            java.util.List<java.util.concurrent.Future<String>> futs =
                new java.util.ArrayList<>();
            for (int i = 0; i < 4; i++) {
                final int idx = i;
                futs.add(p2.submit(() -> {
                    s2.await();
                    TofuIdentity id = TofuIdentity.loadOrCreate(d, "srv-r-" + idx);
                    return id == null ? "null" : id.publicKeyBase64();
                }));
            }
            s2.countDown();
            java.util.Set<String> ks = new java.util.HashSet<>();
            for (java.util.concurrent.Future<String> f : futs) {
                ks.add(f.get());
            }
            p2.shutdown();

            check("★★★ 残留锁（" + label + "）下 4 并发仍收敛到 1 套密钥",
                ks.size() == 1, "distinct=" + ks.size());
            check("★★ 残留锁（" + label + "）下无 null",
                !ks.contains("null"), ks.toString());
        }
    }

    /** 从极简 JSON 取字段（测试用）。 */
    private static String extractJsonField(String json, String key) {
        int i = json.indexOf("\"" + key + "\"");
        if (i < 0) {
            return "";
        }
        int c = json.indexOf(':', i);
        int q1 = json.indexOf('"', c + 1);
        int q2 = json.indexOf('"', q1 + 1);
        return json.substring(q1 + 1, q2);
    }

    // ------------------------------------------------------------------
    // [B] 服务器标识稳定性
    // ------------------------------------------------------------------

    private static void testServerIdentityStability() {
        System.out.println("\n--- [B] ★★ 服务器标识推导（决定是否会被当成同一台）---");

        String a1 = ServerIdentity.derive("my-server-id");
        String a2 = ServerIdentity.derive("my-server-id");
        check("★★★ 同一输入 → 同一标识（确定性）", a1.equals(a2), a1 + " vs " + a2);

        String b = ServerIdentity.derive("another-id");
        check("★★ 不同输入 → 不同标识", !a1.equals(b), a1 + " vs " + b);

        // 占位值必须被跳过（否则所有未配置的服务器会共用同一标识！）
        String empty = ServerIdentity.derive("");
        // ⚠️ 必须显式转型为 (String)：
        //    ServerIdentity 现在有两个重载 ——
        //      derive(String engineServerId)                  ← 本测试要测的
        //      derive(String engineServerId, Path dataDir)
        //    裸 `null` 对两者都匹配 → javac 报「对 derive 的引用不明确」。
        //    转型既消除歧义，也明确表达「测的是 String 重载的 null 输入」。
        String nul = ServerIdentity.derive((String) null);
        String unknown = ServerIdentity.derive("unknown");
        check("★★ 空串不被当作有效标识", !empty.equals(ServerIdentity.derive("")) || empty.isEmpty()
            || !empty.equals("srv-" + "e3b0c44298fc1c14"));
        check("★★ \"unknown\" 占位值被跳过（与空串同路径）",
            unknown.equals(ServerIdentity.derive("")),
            unknown + " vs " + ServerIdentity.derive(""));
        check("★ null 不抛异常", nul != null);

        check("★★ 标识带 srv- 前缀（便于人工辨识）", a1.startsWith("srv-"), a1);
        check("★ 标识长度合理（srv- + 16 hex = 20）", a1.length() == 20, String.valueOf(a1.length()));
    }

    // ------------------------------------------------------------------
    // [C] ★★★ 认证策略选择（防止破坏已注册服务器）
    // ------------------------------------------------------------------

    private static void testAuthStrategySelection() throws Exception {
        System.out.println("\n--- [C] ★★★ 认证策略选择（已注册服务器必须不受影响）---");

        Path dir = Files.createDirectory(tmpDir.resolve("strategy"));
        TofuIdentity identity = TofuIdentity.loadOrCreate(dir, "srv-x");

        // ---- 情形 1：有 token → 必须 HMAC ----
        PluginConfig withToken = new PluginConfig();
        withToken.token = "cnkd_srv_EXISTING_TOKEN";
        withToken.serverId = "srv_existing";

        AuthStrategy s1 = AuthStrategy.decide(withToken, identity);
        check("★★★ 有 token → 选 HMAC（绝不因「能生成密钥」而改用 TOFU）",
            s1.mode() == AuthStrategy.Mode.HMAC, s1.mode().toString());
        check("★★ HMAC 的 Authorization 是 Bearer <token>",
            ("Bearer cnkd_srv_EXISTING_TOKEN").equals(s1.authorizationHeader()),
            s1.authorizationHeader());
        check("★★ HMAC 模式**不发送**公钥头（避免平台误判为 TOFU）",
            s1.publicKeyHeader() == null);
        check("★★ HMAC 模式不发送 TOFU 的 serverId 头",
            s1.tofuServerIdHeader() == null);

        // ---- 情形 2：无 token + autoRegister → TOFU ----
        PluginConfig noToken = new PluginConfig();
        noToken.token = "";
        noToken.autoRegister = true;

        AuthStrategy s2 = AuthStrategy.decide(noToken, identity);
        check("★★★ 无 token + autoRegister → 选 TOFU",
            s2.mode() == AuthStrategy.Mode.TOFU, s2.mode().toString());
        check("★★ TOFU 的 Authorization 用 CNKD-Ed25519 前缀",
            s2.authorizationHeader().startsWith("CNKD-Ed25519 "), s2.authorizationHeader());
        check("★★ TOFU 发送公钥头（平台据此自动注册）", s2.publicKeyHeader() != null);
        check("★★ TOFU 发送 serverId 头", s2.tofuServerIdHeader() != null);
        check("★★ 策略可用", s2.isUsable());

        // ---- 情形 3：无 token + 无身份 → 不可用（降级）----
        AuthStrategy s3 = AuthStrategy.decide(noToken, null);
        check("★★★ 无 token 且无身份 → 不可用（调用方降级为不上报）", !s3.isUsable());
        check("★ 给出不可用原因", !s3.unavailableReason().isEmpty(), s3.unavailableReason());
        check("★★ 不可用时签名为空串（绝不发无签名请求）",
            s3.signature(System.currentTimeMillis(), "{}").isEmpty());

        // ---- 空白 token 应视为「无 token」----
        PluginConfig blank = new PluginConfig();
        blank.token = "   ";
        AuthStrategy s4 = AuthStrategy.decide(blank, identity);
        check("★★ 纯空白 token 视为无 token（走 TOFU）",
            s4.mode() == AuthStrategy.Mode.TOFU, s4.mode().toString());
    }

    // ------------------------------------------------------------------
    // [D] 签名正确性与互操作
    // ------------------------------------------------------------------

    private static void testSignatureInterop() throws Exception {
        System.out.println("\n--- [D] ★★ 签名正确性（覆盖内容必须与现有方案一致）---");

        Path dir = Files.createDirectory(tmpDir.resolve("sig"));
        TofuIdentity id = TofuIdentity.loadOrCreate(dir, "srv-sig");

        long ts = 1791193812459L;
        String body = "{\"a\":1}";

        String sig = id.sign(ts, body);
        check("★★ 签名非空", sig != null && !sig.isEmpty());
        if (sig == null) {
            return;
        }
        check("★★ Ed25519 签名为 64 字节", Base64.getDecoder().decode(sig).length == 64,
            String.valueOf(Base64.getDecoder().decode(sig).length));

        // 确定性：Ed25519 是确定性的（同密钥同消息 → 同签名）
        String sig2 = id.sign(ts, body);
        check("★★★ 同一输入签名可复现（Ed25519 确定性）", sig.equals(sig2));

        // 不同时间戳 → 不同签名（证明 ts 参与了签名）
        String sigOther = id.sign(ts + 1, body);
        check("★★ 时间戳变化 → 签名变化（ts 确实被覆盖）", !sig.equals(sigOther));

        // 不同 body → 不同签名
        String sigBody = id.sign(ts, "{\"a\":2}");
        check("★★ 消息变化 → 签名变化（body 确实被覆盖）", !sig.equals(sigBody));

        // ★★★ 与 Node 互操作：Java 签名必须能被 Node crypto.verify 校验
        //     这里只做「格式正确」的静态检查；真正的跨语言验证在
        //     scripts/verify-tofu-interop.mjs 里跑（需要 Node 进程）。
        check("★★ 公钥可从 Base64 还原为 44 字节 SPKI",
            Base64.getDecoder().decode(id.publicKeyBase64()).length == 44);
    }

    // ------------------------------------------------------------------
    // [E] 零配置
    // ------------------------------------------------------------------

    private static void testConfigZeroConfig() throws Exception {
        System.out.println("\n--- [E] ★★ 零配置（首次启动必须能上报）---");

        // 内置默认地址必须非空且是 https
        check("★★★ 内置默认 endpoint 非空",
            PluginConfig.DEFAULT_ENDPOINT != null && !PluginConfig.DEFAULT_ENDPOINT.isEmpty());
        check("★★ 内置默认 endpoint 使用 https",
            PluginConfig.DEFAULT_ENDPOINT.startsWith("https://"),
            PluginConfig.DEFAULT_ENDPOINT);
        check("★★ 内置默认 endpoint 指向 ingest 接口",
            PluginConfig.DEFAULT_ENDPOINT.contains("/ingest/"),
            PluginConfig.DEFAULT_ENDPOINT);

        // ★★★ 关键：全新目录（无 config.json）→ 必须拿到默认 endpoint
        Path fresh = Files.createDirectory(tmpDir.resolve("fresh"));
        PluginConfig cfg = PluginConfig.load(fresh, new SilentLog());

        check("★★★ 无 config.json 时 endpoint 自动填充内置默认值",
            PluginConfig.DEFAULT_ENDPOINT.equals(cfg.endpoint), cfg.endpoint);
        check("★★★ 无 config.json 时 uploadEnabled 保持 true（零配置可上报）",
            cfg.uploadEnabled);
        check("★★ 自动生成了 config.json 文件",
            Files.isRegularFile(fresh.resolve("config.json")));
        check("★ 默认开启自动注册", cfg.autoRegister);

        // 显式配置的 endpoint 必须**覆盖**内置默认值
        Path custom = Files.createDirectory(tmpDir.resolve("custom"));
        Files.write(custom.resolve("config.json"),
            "{\"endpoint\":\"https://self-hosted.example/api\"}".getBytes("UTF-8"));
        PluginConfig c2 = PluginConfig.load(custom, new SilentLog());
        check("★★★ 显式 endpoint 覆盖内置默认值（私有部署可用）",
            "https://self-hosted.example/api".equals(c2.endpoint), c2.endpoint);

        // 关闭自动注册 + 无 token → 不上报
        Path off = Files.createDirectory(tmpDir.resolve("off"));
        Files.write(off.resolve("config.json"),
            "{\"autoRegister\":false}".getBytes("UTF-8"));
        PluginConfig c3 = PluginConfig.load(off, new SilentLog());
        check("★★ autoRegister=false 且无 token → 不上报",
            !c3.uploadEnabled, "uploadEnabled=" + c3.uploadEnabled);

        // 有 token → 上报（保持既有行为）
        Path tok = Files.createDirectory(tmpDir.resolve("tok"));
        Files.write(tok.resolve("config.json"),
            "{\"token\":\"cnkd_srv_X\"}".getBytes("UTF-8"));
        PluginConfig c4 = PluginConfig.load(tok, new SilentLog());
        check("★★★ 有 token 时 uploadEnabled=true（既有服务器行为不变）",
            c4.uploadEnabled);
    }

    // ------------------------------------------------------------------

    /** 静默日志（测试不需要输出）。 */
    private static final class SilentLog implements cnkd.identity.LogSink {
        @Override public void info(String message) { }
        @Override public void warn(String message) { }
        @Override public void error(String message) { }
        @Override public void error(String message, Throwable error) { }
    }

    private static void cleanup(Path dir) {
        try {
            Files.walk(dir)
                .sorted((a, b) -> b.getNameCount() - a.getNameCount())
                .forEach(p -> {
                    try {
                        Files.deleteIfExists(p);
                    } catch (Exception ignored) {
                        // 尽力而为
                    }
                });
        } catch (Exception ignored) {
            // 尽力而为
        }
    }
}
