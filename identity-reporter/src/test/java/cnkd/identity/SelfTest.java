package cnkd.identity;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.concurrent.TimeUnit;

/**
 * 上报链路自测工具 —— 不依赖游戏客户端，直接驱动插件核心链路。
 *
 * <p>验证：配置加载 → 名字映射 → 有界队列 → 批量上报 → HMAC 签名 → 幂等。
 * 运行方式见 scripts/test-upload.ps1。
 *
 * <p>用法：{@code java -cp <jar> cnkd.identity.SelfTest <dataDir> <endpoint> <token>}
 */
public final class SelfTest {

    public static void main(String[] args) throws Exception {
        String dataDir = args.length > 0 ? args[0] : "build/selftest";
        String endpoint = args.length > 1 ? args[1] : "http://127.0.0.1:8787/api/ingest/v1/batch";
        String token = args.length > 2 ? args[2] : "test-token-abc123";

        Path dir = Path.of(dataDir);
        Files.createDirectories(dir);

        LogSink log = new LogSink() {
            @Override public void info(String m) { System.out.println("[INFO] " + m); }
            @Override public void warn(String m) { System.out.println("[WARN] " + m); }
            @Override public void error(String m) { System.out.println("[ERROR] " + m); }
            @Override public void error(String m, Throwable t) {
                System.out.println("[ERROR] " + m + " :: " + t);
                t.printStackTrace(System.out);
            }
        };

        PluginConfig cfg = new PluginConfig();
        cfg.endpoint = endpoint;
        cfg.serverId = "srv_selftest";
        cfg.token = token;
        cfg.serverName = "自测服";
        cfg.batchSize = 50;
        cfg.flushIntervalSeconds = 5;
        cfg.logLevel = "verbose";

        Reporter reporter = new Reporter(cfg, dir, log);
        reporter.start();

        System.out.println("=== 1) 模拟玩家进服（含真实格式的 IP 数据）===");
        // ★ 第 9 轮：末位多传一个 `clientVersionSource` —— 适配器声明的来源标注。
        //   自检里显式传 "engine-server-build"（与真实适配器一致）。
        reporter.observeIdentity("A1B2C3D4E5F6", "玩家甲", "203.0.113.45", "203.0.113.0",
            "中国", "中国 北京 电信", 1, 0, false, false, "TCP-NIO", "1.15",
            "engine-server-build");
        reporter.observeIdentity("998877665544", "玩家乙", "198.51.100.7", "198.51.100.0",
            "美国", "美国 加州", 2, 1, false, true, "TCP-NIO", "1.15",
            "engine-server-build");
        // AI：验证 AI 标记（客户端版本为 null，模拟引擎不提供时的降级路径）
        // ⇒ 来源传 null，验证 Reporter 的**默认回落**（应为 engine-server-build）
        reporter.observeIdentity("AI-x7Kp2mQ9", "AI-简单", null, null, null, null,
            3, 1, true, false, null, null, null);

        System.out.println("=== 2) 模拟一局对局（含名字→ID 映射）===");
        Payload.Match match = new Payload.Match();
        match.matchId = "m_test_001";
        match.mapName = "Small_Island (2p)";
        match.replayName = "test.replay";
        match.startedAt = System.currentTimeMillis() - 300_000L;
        match.endedAt = System.currentTimeMillis();
        match.durationSeconds = 300;
        match.hasVerdict = true;
        match.verdictSource = "event";
        match.winners.addAll(Arrays.asList("玩家乙"));

        Payload.MatchPlayer p1 = new Payload.MatchPlayer();
        p1.name = "玩家甲";
        p1.connectHexId = "A1B2C3D4E5F6";   // 模拟已从映射翻译
        p1.mapped = true;
        p1.team = 0;
        p1.unitsKilled = 14;
        p1.unitsLost = 12;

        Payload.MatchPlayer p2 = new Payload.MatchPlayer();
        p2.name = "玩家乙";
        p2.connectHexId = "998877665544";
        p2.mapped = true;
        p2.team = 1;
        p2.winner = true;
        p2.unitsKilled = 12;
        p2.unitsLost = 14;

        // AI 参与者：验证 AI 被保留且标记
        Payload.MatchPlayer p3 = new Payload.MatchPlayer();
        p3.name = "AI-简单";
        p3.ai = true;
        p3.mapped = false;
        p3.team = 1;

        match.players.addAll(Arrays.asList(p1, p2, p3));
        reporter.observeMatch(match);

        System.out.println("=== 3) 测试名字映射（NameIndex）===");
        NameIndex idx = new NameIndex();
        idx.remember("玩家甲", "A1B2C3D4E5F6");
        idx.remember("玩家乙", "998877665544");
        System.out.println("  lookup(玩家甲) = "
            + (idx.lookup("玩家甲") == null ? "null" : idx.lookup("玩家甲").connectHexId));
        System.out.println("  lookup(不存在) = " + idx.lookup("不存在的人"));
        System.out.println("  isAiName(AI-简单) = " + NameIndex.isAiName("AI-简单"));
        System.out.println("  isAiId(AI-x7Kp2mQ9) = " + NameIndex.isAiId("AI-x7Kp2mQ9"));
        System.out.println("  翻译 [玩家甲, AI-简单, 陌生人]:");
        for (Payload.MatchPlayer mp : idx.translate(Arrays.asList("玩家甲", "AI-简单", "陌生人"))) {
            System.out.println("    " + mp.name + " -> id=" + mp.connectHexId
                + " mapped=" + mp.mapped + " ai=" + mp.ai);
        }

        System.out.println("=== 4) 测试 HMAC 签名实现 ===");
        long ts = 1700000000000L;
        String body = "{\"test\":1}";
        String sig = Uploader.signForTest(token, ts, body);
        System.out.println("  算法: " + Uploader.signatureAlgorithm());
        System.out.println("  sign(" + ts + ", " + body + ") = " + sig);
        System.out.println("  (应等于 mock 服务端算出的值，否则会被 401 拒绝)");

        System.out.println("=== 5) 等待上报线程发送 ===");
        for (int i = 0; i < 12; i++) {
            TimeUnit.SECONDS.sleep(1);
            System.out.println("  [" + (i + 1) + "s] " + reporter.statusLine());
        }

        System.out.println("=== 6) 停服（应把剩余数据落盘）===");
        reporter.close();

        System.out.println("=== 7) 检查本地缓冲 ===");
        Path bufDir = dir.resolve("buffer");
        if (Files.isDirectory(bufDir)) {
            try (var ds = Files.newDirectoryStream(bufDir)) {
                int n = 0;
                for (Path p : ds) {
                    System.out.println("  待补传: " + p.getFileName()
                        + " (" + Files.size(p) + " bytes)");
                    n++;
                }
                if (n == 0) {
                    System.out.println("  (无待补传文件 —— 上报链路正常)");
                }
            }
        }

        System.out.println("=== 自测完成 ===");
    }
}
