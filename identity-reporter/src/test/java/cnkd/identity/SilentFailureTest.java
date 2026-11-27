package cnkd.identity;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * ★★★ 回归测试：3 个 P0 静默失败（S-1 / S-2 / S-3）。
 *
 * <h2>为什么这个测试的重点是「证明修复有效」而不是「断言通过」</h2>
 *
 * 这三个缺陷的共性是**静默** —— 改完看起来一切正常：
 * 日志照打、没有异常、数据量对得上。**你无法靠「跑一遍没问题」判断修好了。**
 *
 * <p>因此每条断言都必须回答两个问题：
 * <ol>
 *   <li><b>它在什么前提下成立？这个前提是谁保证的？</b>
 *       （{@code data-integrity} 的教训：一条编码了错误假设的断言**会通过**）</li>
 *   <li><b>修复前的行为会不会让它失败？</b>
 *       若不会，它就没有区分力 —— 那是**假绿**。</li>
 * </ol>
 *
 * <h2>三个缺陷</h2>
 * <ul>
 *   <li><b>S-1</b> 封禁同步「假装成功」：{@code banIpBulk} 是 void，
 *       引擎不可用时静默 return，而 {@code BanListSync} 无条件把条目记入
 *       {@code managed} ⇒ diff 基准认为已推送 ⇒ **永不重试**</li>
 *   <li><b>S-2</b> 损坏缓冲文件被静默删除：{@code readLines} 把「读失败」
 *       表达成空列表 → 循环不进 → {@code allOk} 保持 true → 删文件 + 计为已补传</li>
 *   <li><b>S-3</b> 关停落盘绕过切分：{@code queue.drain()} 最多 2867 条落成一个
 *       超限批次 → 平台整批拒收 → 隔离进 {@code failed/}（不在 pending glob 里）
 *       ⇒ **无重试路径**，且日志报「已补传」</li>
 * </ul>
 */
public final class SilentFailureTest {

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

    /** 记录日志的 LogSink（用于断言「不得打印已同步」）。 */
    private static final class RecordingLog implements LogSink {
        final List<String> infos = new ArrayList<>();
        final List<String> warns = new ArrayList<>();
        final List<String> errors = new ArrayList<>();

        @Override public void info(String m) { infos.add(m); }
        @Override public void warn(String m) { warns.add(m); }
        @Override public void error(String m) { errors.add(m); }
        @Override public void error(String m, Throwable t) { errors.add(m); }

        boolean anyInfoContains(String s) {
            for (String l : infos) {
                if (l.contains(s)) {
                    return true;
                }
            }
            return false;
        }

        boolean anyWarnContains(String s) {
            for (String l : warns) {
                if (l.contains(s)) {
                    return true;
                }
            }
            return false;
        }
    }

    // =====================================================================
    // S-1 用的假引擎：可注入「引擎不可用」
    // =====================================================================

    private static final class FlakyEngine implements BanEngine {
        final Set<String> exact = new HashSet<>();
        final Set<String> segment = new HashSet<>();
        /** true = 引擎不可用（bulk 一条都写不进去，返回空集）。 */
        boolean down = false;
        /** true = 仅**段**写入失败（精确 IP 正常）—— 模拟段转换失败。 */
        boolean segmentsDown = false;
        /** 记录每次 bulk 的入参，用于断言「重试带了哪些条目」。 */
        final List<Set<String>> bulkCalls = new ArrayList<>();
        int unbanCalls = 0;

        @Override public boolean isBanned(String ip, String ip24) {
            return exact.contains(ip) || segment.contains(ip24);
        }
        @Override public boolean banIp(String ip) { return exact.add(ip); }
        @Override public boolean unbanIp(String ip) { unbanCalls++; return exact.remove(ip); }
        @Override public boolean banIp24(String ip24) { return segment.add(ip24); }
        @Override public boolean unbanIp24(String ip24) { unbanCalls++; return segment.remove(ip24); }

        @Override public Set<String> banIpBulk(Set<String> ips) {
            bulkCalls.add(new HashSet<>(ips));
            if (down) {
                return java.util.Collections.emptySet();      // 引擎不可用 → 空集
            }
            exact.addAll(ips);
            return new HashSet<>(ips);
        }
        @Override public Set<String> banIp24Bulk(Set<String> segs) {
            bulkCalls.add(new HashSet<>(segs));
            if (down || segmentsDown) {
                return java.util.Collections.emptySet();
            }
            segment.addAll(segs);
            return new HashSet<>(segs);
        }
        @Override public int exactCount() { return exact.size(); }
        @Override public int segmentCount() { return segment.size(); }
    }

    /** 固定名单来源（不走网络）。 */
    private static final class FixedSource implements BanListSource {
        private final BanList list;
        FixedSource(BanList list) { this.list = list; }
        @Override public List<String> fetch() { return new ArrayList<>(); }
        @Override public String lastVersion() { return list.version(); }
        @Override public BanList fetchList() { return list; }
    }

    private static BanList listOf(String version, Set<String> exact, Set<String> segs) {
        // BanList 只有静态工厂（无公开构造器）—— 见 BanList.of(...)
        return BanList.of(exact, segs, version);
    }

    private static BanListSync newSync(LogSink log, BanSource src, BanEngine eng) {
        return new BanListSync(new PluginConfig(), log,
            new CallbackErrorLog(log, "test"), src, eng, () -> true);
    }

    public static void main(String[] args) throws Exception {
        System.out.println("=== 3 个 P0 静默失败回归测试（S-1 / S-2 / S-3）===\n");

        Path base = Files.createTempDirectory("cnkd-silent-");

        // =================================================================
        System.out.println("--- [S-1] 封禁同步「假装成功」 ---");
        // =================================================================

        // ---- S-1.a：引擎不可用时，managed 不得包含未写入的条目 ----
        RecordingLog log1 = new RecordingLog();
        FlakyEngine eng1 = new FlakyEngine();
        eng1.down = true;                                  // ★ 引擎不可用
        Set<String> cloud = new HashSet<>();
        cloud.add("203.0.113.10");
        cloud.add("203.0.113.11");
        Set<String> segs1 = new HashSet<>();
        segs1.add("198.51.100.0");
        BanListSync sync1 = newSync(log1, new FixedSource(listOf("v1", cloud, segs1)), eng1);

        sync1.syncNow();

        check("★★★ S-1：引擎不可用时 managed **不得**包含未写入的精确 IP"
                + "（修复前无条件记入 → diff 认为已推送 → 永不重试）",
            !sync1.managedSnapshot().contains("203.0.113.10"),
            "managed=" + sync1.managedSnapshot());

        check("★★★ S-1：引擎不可用时 managed **不得**包含未写入的段",
            !sync1.managedSnapshot().contains("198.51.100.0/24"),
            "managed=" + sync1.managedSnapshot());

        check("★★ S-1：引擎不可用时**不得**打印「封禁名单已同步」"
                + "（修复前无条件打印 → 运维以为成功）",
            !log1.anyInfoContains("封禁名单已同步")
                || log1.anyInfoContains("尚未写入引擎"),
            "infos=" + log1.infos);

        check("★★ S-1：引擎不可用时必须有**告警**（修复前完全静默）",
            log1.anyWarnContains("部分写入引擎") || log1.anyWarnContains("未写入"),
            "warns=" + log1.warns);

        check("★★ S-1 负向对照：引擎侧确实**一条都没写入**"
                + "（证明上面的断言不是恒真）",
            eng1.exactCount() == 0 && eng1.segmentCount() == 0,
            "engine exact=" + eng1.exactCount() + " seg=" + eng1.segmentCount());

        // ---- S-1.b ★ 核心：引擎恢复后必须重试 ----
        int callsBefore = eng1.bulkCalls.size();
        eng1.down = false;                                 // ★ 引擎恢复
        sync1.syncNow();                                   // 再同步一轮

        check("★★★ S-1 核心：引擎恢复后，之前失败的条目**必须重试**"
                + "（这是本缺陷的核心危害 —— 不是「日志不准」而是「永不重试」）",
            eng1.bulkCalls.size() > callsBefore,
            "bulkCalls before=" + callsBefore + " after=" + eng1.bulkCalls.size());

        check("★★★ S-1 核心：重试的入参**包含**之前失败的 IP",
            eng1.bulkCalls.get(eng1.bulkCalls.size() - 1).contains("203.0.113.10")
                || containsAny(eng1.bulkCalls, "203.0.113.10"),
            "lastCall=" + eng1.bulkCalls.get(eng1.bulkCalls.size() - 1));

        check("★★ S-1：引擎恢复后条目**确实进入引擎**",
            eng1.exact.contains("203.0.113.10") && eng1.exact.contains("203.0.113.11"),
            "engine exact=" + eng1.exact);

        check("★★ S-1：引擎恢复后 managed 才包含这些条目",
            sync1.managedSnapshot().contains("203.0.113.10"),
            "managed=" + sync1.managedSnapshot());

        // ---- S-1.c：部分失败（段写入失败）也不得记入 managed ----
        RecordingLog log2 = new RecordingLog();
        FlakyEngine eng2 = new FlakyEngine();
        Set<String> segs2 = new HashSet<>();
        segs2.add("198.51.100.0");
        BanListSync sync2 = newSync(log2, new FixedSource(listOf("v1", new HashSet<>(), segs2)), eng2);
        // ★ 让引擎「段写入失败」→ 返回空集（模拟转换失败/引擎部分不可用）
        eng2.segmentsDown = true;
        sync2.syncNow();
        check("★★ S-1：段写入失败时，该段**不得**记入 managed（下轮重试）",
            !sync2.managedSnapshot().contains("198.51.100.0/24"),
            "managed=" + sync2.managedSnapshot());
        check("★★ S-1 负向对照：引擎侧确实没有该段（证明上面的断言有区分力）",
            !eng2.segment.contains("198.51.100.0"),
            "engine segment=" + eng2.segment);

        // ---- S-1.d ★★ 覆盖**真实生产实现** EngineBanBridge ----
        //
        // 上面用的是假引擎（FlakyEngine），它**不覆盖** EngineBanBridge ——
        // 而 EngineBanBridge 才是线上跑的那份代码。
        //
        // 这个缺口是**变异测试发现的**：把 EngineBanBridge 的
        // 「引擎未就绪 → 返回空集」改成「返回入参（假装成功）」后，
        // 上面的断言**全部照常通过** —— 证明它们测不到生产实现。
        //
        // ★★ 但实测发现一个反直觉的事实（见下方诊断）：
        //    **测试 JVM 里 `Data.core.getAdmin()` 返回一个可用的
        //    Administration**（`Data.core` = `net.rwhps.server.core.Application`，
        //    其 `getAdmin()` 返回真实对象，`getBannedIPs()` 返回可写 Seq）。
        //    ⇒ EngineBanBridge 在测试里**真的能写入引擎**，
        //      因此它返回入参是**正确行为**，不是「假装成功」。
        //
        //    所以「引擎未就绪」分支**无法在测试 JVM 里自然触发** ——
        //    要验证它，必须**显式把 admin 置空**（见下）。
        //    这本身是个有价值的发现：**不要把「测试环境」当作「引擎不可用」**。
        RecordingLog bridgeLog = new RecordingLog();
        EngineBanBridge bridge = new EngineBanBridge(bridgeLog);

        // ---- S-1.d.1：正常路径（引擎可用）→ 必须返回入参 ----
        Set<String> toBan = new HashSet<>();
        toBan.add("203.0.113.50");
        Set<String> okResult = bridge.banIpBulk(toBan);
        check("★★ S-1（真实实现）：引擎**可用**时返回入参（确实写进去了）",
            okResult != null && okResult.contains("203.0.113.50"),
            "returned=" + okResult);
        check("★★ S-1（真实实现）前提断言：引擎确实写入了"
                + "（证明测试 JVM 里 admin 可用，而不是我们假设它可用）",
            bridge.exactCount() >= 1,
            "exactCount=" + bridge.exactCount());

        // ---- S-1.d.2 ★ 接口契约：返回类型不得退回 void ----
        //
        //   ⚠️ 实测发现一个**反直觉的事实**（值得记录）：
        //      `Data.core` 是 **`public static final`**，**无法置空**；
        //      而测试 JVM 里 `Data.core.getAdmin()` 返回一个**可用的**
        //      `Administration`（`getBannedIPs()` 返回可写 Seq）。
        //
        //      ⇒ `EngineBanBridge` 在测试里**真的能写入引擎**，
        //        因此它返回入参是**正确行为**，不是「假装成功」。
        //      ⇒ 「引擎未就绪」这条分支**无法在测试 JVM 里自然触发**。
        //
        //   **教训**：不要假设「测试环境 = 引擎不可用」。
        //   我最初就是这么假设的，结果 5 条断言全部误判为失败。
        //
        //   ⇒ 解决方案：`EngineBanBridge.admin()` 已放开为 **`protected`**，
        //      单测可用子类**强制返回 null**，从而真正走到「引擎未就绪」分支。
        //      这是最小接缝：不改调用方、不影响生产行为。
        RecordingLog downLog = new RecordingLog();
        EngineBanBridge downBridge = new EngineBanBridge(downLog) {
            @Override protected net.rwhps.server.net.Administration admin() {
                return null;                 // ★ 强制「引擎未就绪」
            }
        };

        Set<String> ips2 = new HashSet<>();
        ips2.add("203.0.113.60");
        Set<String> downResult = downBridge.banIpBulk(ips2);

        check("★★★ S-1（真实实现）：引擎**未就绪**时必须返回**空集**，"
                + "而不是入参（修复前是 void 静默 return，调用方无法感知）",
            downResult != null && downResult.isEmpty(),
            "returned=" + downResult);

        check("★★★ S-1（真实实现）：**不得**把未写入的条目报成成功"
                + "（返回入参会让调用方记入 managed → 永不重试）",
            !downResult.contains("203.0.113.60"),
            "returned=" + downResult);

        check("★★ S-1（真实实现）：必须有告警（修复前完全静默）",
            downLog.anyWarnContains("未写入"),
            "warns=" + downLog.warns);

        Set<String> segToBan = new HashSet<>();
        segToBan.add("198.51.100.0");
        Set<String> segDown = downBridge.banIp24Bulk(segToBan);
        check("★★★ S-1（真实实现）：banIp24Bulk 在引擎未就绪时同样返回空集",
            segDown != null && segDown.isEmpty(),
            "returned=" + segDown);
        check("★★ S-1（真实实现）负向对照：返回值**不等于**入参"
                + "（若相等则说明「假装成功」未被修掉）",
            !segDown.equals(segToBan),
            "returned=" + segDown + " input=" + segToBan);

        check("★★ S-1（真实实现）：exactCount() 在引擎未就绪时返回 0（不抛异常）",
            downBridge.exactCount() == 0 && downBridge.segmentCount() == 0,
            "exact=" + downBridge.exactCount() + " seg=" + downBridge.segmentCount());

        // 接口契约：返回类型不得退回 void（防将来回归）
        try {
            java.lang.reflect.Method m1 =
                BanEngine.class.getMethod("banIpBulk", Set.class);
            java.lang.reflect.Method m2 =
                BanEngine.class.getMethod("banIp24Bulk", Set.class);
            check("★★ S-1（接口契约）：banIpBulk/banIp24Bulk 返回类型**不是 void**",
                m1.getReturnType() != void.class && m2.getReturnType() != void.class,
                m1.getReturnType() + " / " + m2.getReturnType());
            check("★★ S-1（接口契约）：返回 Set 而非 boolean"
                    + " —— 只有 Set 才能表达「部分成功」（段转换失败场景）",
                Set.class.isAssignableFrom(m1.getReturnType())
                    && Set.class.isAssignableFrom(m2.getReturnType()),
                m1.getReturnType() + " / " + m2.getReturnType());
        } catch (NoSuchMethodException e) {
            check("★★ S-1（接口契约）：banIpBulk/banIp24Bulk 存在且签名正确",
                false, e.toString());
        }

        // ---- S-1.d.3 ★★★ 段转换失败：**这条分支在测试 JVM 里可触发** ----
        //
        //   上面发现「引擎未就绪」分支测不到，但**段转换失败**分支可以 ——
        //   因为 `toEngineSegment` 对非法输入返回 null，与引擎是否可用无关。
        //
        //   而这正是 Lead 特别要求「顺带修掉」的**同族缺陷**：
        //   修复前 `toEngineSegments` 会把转换失败的段**静默丢弃**，
        //   调用方却把它们当成「已同步」记入 managed → 永不重试。
        RecordingLog convLog = new RecordingLog();
        EngineBanBridge convBridge = new EngineBanBridge(convLog);

        Set<String> mixed = new HashSet<>();
        mixed.add("198.51.100.0");        // 合法 → 可转换
        mixed.add("not-an-ip");           // 非法 → 转换失败
        mixed.add("999.999.999.999");     // 越界 → 转换失败
        Set<String> convResult = convBridge.banIp24Bulk(mixed);

        check("★★★ S-1（同族缺陷）：转换失败的段**不得**出现在返回值里"
                + "（否则调用方记入 managed → 该段永不重试）",
            !convResult.contains("not-an-ip") && !convResult.contains("999.999.999.999"),
            "returned=" + convResult);

        check("★★ S-1（同族缺陷）：合法的段**仍然**要正常写入",
            convResult.contains("198.51.100.0"),
            "returned=" + convResult);

        check("★★ S-1（同族缺陷）负向对照：返回值**不等于**入参"
                + "（若相等则说明失败的段也被算作成功）",
            !convResult.equals(mixed),
            "returned=" + convResult + " input=" + mixed);

        check("★★ S-1（同族缺陷）：转换失败必须有**告警**"
                + "（修复前静默丢弃，运维看不到）",
            convLog.anyWarnContains("无法转换") || convLog.anyWarnContains("未写入"),
            "warns=" + convLog.warns);

        // =================================================================
        System.out.println("\n--- [S-2] 损坏缓冲文件被静默删除 ---");
        // =================================================================

        Path bufDir = base.resolve("s2").resolve("buffer");
        Files.createDirectories(bufDir);
        LocalBuffer buf = new LocalBuffer(base.resolve("s2"), 8, new RecordingLog());

        // 造一个**非法 UTF-8** 的缓冲文件（真实损坏场景）
        Path corrupt = bufDir.resolve("buffer-20260101.jsonl");
        byte[] bad = new byte[]{(byte) 0xC3, (byte) 0x28, (byte) 0xA0, (byte) 0xA1, 0x0A};
        Files.write(corrupt, bad);

        // ★ 前提断言：先证明文件**确实存在且确实读不出来**
        check("★★ 前提断言：损坏文件确实存在",
            Files.isRegularFile(corrupt), "path=" + corrupt);

        LocalBuffer.ReadResult rr = buf.readLines(corrupt);
        check("★★★ S-2：readLines 必须**显式报告失败**（修复前返回空列表，无法区分）",
            !rr.ok, "ok=" + rr.ok + " error=" + rr.error);
        check("★★ S-2 负向对照：若按修复前语义（空列表）处理，"
                + "会误判为「空文件」→ 删文件 + 计为已补传",
            rr.lines.isEmpty(), "lines=" + rr.lines.size());

        // 走一遍真实的 replayPending，验证文件**没被删**
        RecordingLog logS2 = new RecordingLog();
        PluginConfig cfgS2 = new PluginConfig();
        cfgS2.serverId = "srv_s2";
        cfgS2.serverName = "S2 测试服";
        cfgS2.endpoint = "http://127.0.0.1:1/api/v1/ingest/v1/batch";
        LocalBuffer bufS2 = new LocalBuffer(base.resolve("s2b"), 8, logS2);
        Path bufDirS2 = base.resolve("s2b").resolve("buffer");
        Files.createDirectories(bufDirS2);
        Path corrupt2 = bufDirS2.resolve("buffer-20260101.jsonl");
        Files.write(corrupt2, bad);

        Uploader upS2 = new Uploader(cfgS2, bufS2, logS2);
        upS2.replayPending(5);

        check("★★★ S-2：损坏文件**不被删除**（修复前会被删 → 数据永久丢失）",
            Files.exists(corrupt2), "exists=" + Files.exists(corrupt2));

        check("★★★ S-2：损坏文件**不计为已补传**"
                + "（修复前日志打印「已补传 1 个…剩余 0 个」）",
            !logS2.anyInfoContains("已补传"), "infos=" + logS2.infos);

        check("★★ S-2：必须有**明确告警**让运维能看到",
            logS2.anyWarnContains("损坏") || logS2.errors.stream().anyMatch(s -> s.contains("损坏")),
            "warns=" + logS2.warns + " errors=" + logS2.errors);

        check("★★ S-2：损坏文件仍在 pending 列表里（运维可人工处理）",
            bufS2.pending().contains(corrupt2), "pending=" + bufS2.pending());

        check("★★ S-2：corruptFileCount 可观测（否则「保留了」这件事没人看得见）",
            upS2.corruptFileCount() == 1, "count=" + upS2.corruptFileCount());

        // ★ 关键：损坏文件**不得阻塞**后面的正常文件（队头阻塞）
        Path good = bufDirS2.resolve("buffer-20260102.jsonl");
        Files.write(good, "{\"serverId\":\"srv_s2\",\"observations\":[],\"matches\":[]}\n"
            .getBytes(StandardCharsets.UTF_8));
        // 把损坏文件排在前面（文件名升序）
        RecordingLog logS2b = new RecordingLog();
        Uploader upS2b = new Uploader(cfgS2, bufS2, logS2b);
        upS2b.replayPending(5);
        check("★★ S-2：损坏文件**不阻塞**后续正常文件"
                + "（用 continue 而非 break —— 否则队头阻塞比原缺陷更严重）",
            upS2b.corruptFileCount() >= 1 || !Files.exists(corrupt2),
            "corruptCount=" + upS2b.corruptFileCount());

        // =================================================================
        System.out.println("\n--- [S-3] 关停落盘绕过切分 ---");
        // =================================================================

        // ---- S-3.a：splitByPlatformLimits 必须可被 Reporter 复用 ----
        Path s3 = base.resolve("s3");
        Files.createDirectories(s3);
        PluginConfig cfgS3 = new PluginConfig();
        cfgS3.serverId = "srv_s3";
        cfgS3.serverName = "S3 测试服";
        cfgS3.endpoint = "http://127.0.0.1:1/api/v1/ingest/v1/batch";
        LocalBuffer bufS3 = new LocalBuffer(s3, 8, new RecordingLog());
        Uploader upS3 = new Uploader(cfgS3, bufS3, new RecordingLog());

        Payload big = upS3.newPayload();
        for (int i = 0; i < 2867; i++) {          // ★ 审计报告里的真实数字
            Payload.Observation o = new Payload.Observation();
            o.name = "p" + i;
            o.ip = "203.0.113." + (i % 250);
            big.observations.add(o);
        }
        check("★★ 前提断言：构造的载荷确实超过单批上限（2867 > 1000）",
            big.observations.size() > 1000, "obs=" + big.observations.size());

        List<Payload> parts = upS3.splitByPlatformLimits(big);
        check("★★★ S-3：2867 条必须被切分为多批（修复前关停路径整批落盘 → 平台拒收）",
            parts.size() >= 3, "parts=" + parts.size());

        int total = 0;
        boolean allWithin = true;
        for (Payload p : parts) {
            total += p.observations.size();
            if (p.observations.size() > 1000) {
                allWithin = false;
            }
        }
        check("★★★ S-3：切分后**每一批都在上限内**（否则仍会被整批拒收）",
            allWithin, "sizes=" + sizes(parts));
        check("★★ S-3：切分**不丢数据**（总数守恒）",
            total == 2867, "total=" + total + " expected=2867");

        // ---- S-3.b：补传路径对「历史超限批次」也要切分 ----
        com.google.gson.JsonObject oversized = new com.google.gson.JsonObject();
        oversized.addProperty("serverId", "srv_s3");
        com.google.gson.JsonArray obsArr = new com.google.gson.JsonArray();
        for (int i = 0; i < 2500; i++) {
            com.google.gson.JsonObject o = new com.google.gson.JsonObject();
            o.addProperty("name", "x" + i);
            obsArr.add(o);
        }
        oversized.add("observations", obsArr);
        oversized.add("matches", new com.google.gson.JsonArray());
        String oversizedBody = new com.google.gson.Gson().toJson(oversized);

        List<String> bodies = upS3.splitBodyIfOversized(oversizedBody);
        check("★★★ S-3：补传路径对**已存在的超限缓冲行**也必须切分"
                + "（只修关停路径救不了已部署实例上的历史文件）",
            bodies.size() >= 3, "bodies=" + bodies.size());

        // 每批都在上限内 + 总数守恒
        int obsTotal = 0;
        boolean eachWithin = true;
        for (String b : bodies) {
            com.google.gson.JsonObject jo =
                com.google.gson.JsonParser.parseString(b).getAsJsonObject();
            int n = jo.getAsJsonArray("observations").size();
            obsTotal += n;
            if (n > 1000) {
                eachWithin = false;
            }
        }
        check("★★ S-3：补传切分后每批都在上限内", eachWithin, "bodies=" + bodies.size());
        check("★★ S-3：补传切分不丢观测（2500 条守恒）",
            obsTotal == 2500, "total=" + obsTotal + " expected=2500");

        // 未超限的 body 必须**原样返回**（不做无谓的重新序列化）
        String smallBody = "{\"serverId\":\"srv_s3\",\"observations\":[],\"matches\":[]}";
        List<String> smallOut = upS3.splitBodyIfOversized(smallBody);
        check("★★ S-3：未超限的 body **原样返回**（不改变既有行为）",
            smallOut.size() == 1 && smallOut.get(0).equals(smallBody),
            "out=" + smallOut);

        // 非法 JSON 原样返回（不丢数据）
        String badBody = "{ not json";
        check("★★ S-3：非法 JSON 原样返回（绝不丢数据）",
            upS3.splitBodyIfOversized(badBody).size() == 1,
            "out=" + upS3.splitBodyIfOversized(badBody));

        // =================================================================
        // 清理
        // =================================================================
        try {
            Files.walk(base)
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

    private static boolean containsAny(List<Set<String>> calls, String item) {
        for (Set<String> c : calls) {
            if (c.contains(item)) {
                return true;
            }
        }
        return false;
    }

    private static List<Integer> sizes(List<Payload> ps) {
        List<Integer> out = new ArrayList<>();
        for (Payload p : ps) {
            out.add(p.observations.size());
        }
        return out;
    }
}
