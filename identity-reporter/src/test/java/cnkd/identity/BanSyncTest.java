package cnkd.identity;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * 封禁同步测试：闲时判定 / O(1) 查询 / 解封同步 / 容量红线。
 *
 * <p>用假 {@link BanEngine} / {@link IdleGate} / {@link BanSource} 驱动，
 * 因此不需要服务端运行时 —— 这正是把引擎耦合收敛进
 * {@link EngineBanBridge} 的目的。
 *
 * <p>风格与现有测试一致：独立 main() 程序，不依赖 JUnit。
 */
public final class BanSyncTest {

    private static int passed = 0;
    private static int failed = 0;

    public static void main(String[] args) throws Exception {
        System.out.println("=== 封禁同步测试 ===\n");

        // A. 闲时判定（用户硬性要求）
        testNotIdleWhenInGame();
        testNotIdleWhenHumansPresent();
        testSyncsWhenIdle();
        testIdleGateThrowingIsTreatedAsBusy();
        testIntervalThrottles();

        // A2. 紧急封禁通道
        testUrgentSyncsImmediatelyWhenIdle();
        testUrgentNeverBypassesIdleGate();
        testUrgentPendingIsFulfilledOnNextIdleWindow();

        // B. O(1) 查询
        testLookupIsO1AndFindsBothKinds();
        testLookupOnEmptyList();
        testSnapshotReplaceIsAtomicForReaders();

        // C. 解封同步
        testUnbanRemovesFromEngineAndMirror();
        testManagedDoesNotTouchOperatorBans();
        testVersionUnchangedSkipsEverything();
        testReloadWhileCloudUnchanged();
        testStaleVersionWithChangedContentStillApplies();

        // D. 容量红线
        testOverLimitRejectsWholeBatch();
        testAtLimitIsAccepted();
        testRejectedLoadKeepsPreviousList();

        // E. 失败与规范化
        testFetchFailureKeepsExistingList();
        testNormalization();

        System.out.println("\n=== 结果 ===");
        System.out.println("通过 " + passed + " / 失败 " + failed);
        if (failed > 0) {
            System.exit(1);
        }
    }

    // ------------------------------------------------------------------
    // A. 闲时判定
    // ------------------------------------------------------------------

    /** ★ 用户要求：对局中绝不加载。 */
    private static void testNotIdleWhenInGame() {
        FakeEngine engine = new FakeEngine();
        FakeSource source = new FakeSource(ips("1.1.1.1"));
        // 对局中（但无真人 —— 极端情况，仍必须不加载）
        BanListSync sync = newSync(new FakeGate(false), source, engine);

        boolean didSync = sync.syncIfDue(now());

        check("对局中：不执行同步", !didSync);
        check("对局中：未拉取网络", source.fetchCount == 0);
        check("对局中：名单仍为空", sync.size() == 0);
        check("对局中：未写入引擎", engine.exact.isEmpty());
        check("对局中：计入 skippedNotIdle", sync.skippedNotIdle() == 1);
    }

    /** ★ 用户要求：有真人位于战役室时绝不加载。 */
    private static void testNotIdleWhenHumansPresent() {
        FakeEngine engine = new FakeEngine();
        FakeSource source = new FakeSource(ips("2.2.2.2"));
        BanListSync sync = newSync(new FakeGate(false), source, engine);

        boolean didSync = sync.syncIfDue(now());

        check("有真人在场：不执行同步", !didSync);
        check("有真人在场：未拉取网络", source.fetchCount == 0);
        check("有真人在场：名单仍为空", sync.size() == 0);
    }

    /** 空闲：应当拉取并加载。 */
    private static void testSyncsWhenIdle() {
        FakeEngine engine = new FakeEngine();
        FakeSource source = new FakeSource(ips("3.3.3.3", "4.4.4.4"));
        BanListSync sync = newSync(new FakeGate(true), source, engine);

        boolean didSync = sync.syncIfDue(now());

        check("空闲：执行了同步", didSync);
        check("空闲：拉取了 1 次", source.fetchCount == 1);
        check("空闲：名单已加载 2 条", sync.size() == 2);
        check("空闲：写入引擎 2 条", engine.exact.size() == 2);
        check("空闲：hasSynced 为真", sync.hasSynced());
        check("空闲：successCount 为 1", sync.successCount() == 1);
    }

    /** 闲时判定本身抛异常 → 保守当作「不闲」，绝不放行加载。 */
    private static void testIdleGateThrowingIsTreatedAsBusy() {
        FakeEngine engine = new FakeEngine();
        FakeSource source = new FakeSource(ips("5.5.5.5"));
        IdleGate boom = () -> { throw new IllegalStateException("引擎未就绪"); };
        BanListSync sync = newSync(boom, source, engine);

        boolean didSync = sync.syncIfDue(now());

        check("判定抛异常：不同步（保守）", !didSync);
        check("判定抛异常：未拉取网络", source.fetchCount == 0);
        check("判定抛异常：未写入引擎", engine.exact.isEmpty());
    }

    /** 间隔节流：未到间隔不重复拉取。 */
    private static void testIntervalThrottles() {
        FakeEngine engine = new FakeEngine();
        FakeSource source = new FakeSource(ips("6.6.6.6"));
        BanListSync sync = newSync(new FakeGate(true), source, engine);

        long t = now();
        sync.syncIfDue(t);
        boolean second = sync.syncIfDue(t + 1000);           // 间隔内
        boolean third = sync.syncIfDue(t + 300_000 + 1);     // 超过默认 300s

        check("间隔内不重复拉取", !second);
        check("超过间隔后再次拉取", third);
        check("总共拉取 2 次（实测 " + source.fetchCount + "）", source.fetchCount == 2);
    }

    // ------------------------------------------------------------------
    // A2. 紧急封禁通道（allowImmediate）
    // ------------------------------------------------------------------

    /** 空闲时：紧急请求立即执行（不受 5 分钟间隔限制）。 */
    private static void testUrgentSyncsImmediatelyWhenIdle() {
        FakeEngine engine = new FakeEngine();
        FakeSource source = new FakeSource(ips("1.1.1.1"));
        BanListSync sync = newSync(new FakeGate(true), source, engine);

        long t = now();
        sync.syncIfDue(t);                       // 正常同步，吃掉间隔
        source.data.clear();
        source.data.add("2.2.2.2");
        source.version = "v2";                   // 内容变了，版本也要变（真实平台行为）

        // 间隔未到，正常调用不会同步
        boolean normal = sync.syncIfDue(t + 1000);
        check("紧急前：间隔未到，正常调用不同步", !normal);

        // 紧急请求 → 立即同步
        boolean urgent = sync.requestUrgentSync();

        check("空闲时：紧急请求立即执行", urgent);
        check("空闲时：名单已更新为 2.2.2.2", sync.isBanned("2.2.2.2", null));
        check("空闲时：旧条目已被替换", !sync.isBanned("1.1.1.1", null));
        check("空闲时：无排队标志", !sync.hasPendingUrgent());
    }

    /**
     * ★ 最关键：紧急请求<b>绝不能</b>绕过闲时闸门。
     *
     * <p>用户的硬性要求是「不要在对局中或有真人时加载」。
     * 「紧急」只应缩短间隔，不应突破这条红线 ——
     * 一个已被拦住的 IP 早 3 分钟生效，收益远小于打断一局比赛。
     */
    private static void testUrgentNeverBypassesIdleGate() {
        FakeEngine engine = new FakeEngine();
        FakeSource source = new FakeSource(ips("3.3.3.3"));
        // 非闲时（对局中 / 有真人）
        BanListSync sync = newSync(new FakeGate(false), source, engine);

        boolean urgent = sync.requestUrgentSync();

        check("★ 非闲时：紧急请求不立即执行", !urgent);
        check("★ 非闲时：紧急请求未拉取网络（fetchCount=0）", source.fetchCount == 0);
        check("★ 非闲时：紧急请求未写入引擎", engine.exact.isEmpty());
        check("★ 非闲时：已排队等待闲时（hasPendingUrgent）", sync.hasPendingUrgent());

        // 即使反复调用 syncIfDue，非闲时也绝不执行
        for (int i = 0; i < 5; i++) {
            sync.syncIfDue(now() + i * 1_000_000L);
        }
        check("★ 非闲时：反复到点仍不执行（fetchCount 仍为 0）", source.fetchCount == 0);
        check("★ 非闲时：排队标志仍在（未被误清除）", sync.hasPendingUrgent());
    }

    /** 紧急请求排队后，下一个闲时窗口应自动兑现。 */
    private static void testUrgentPendingIsFulfilledOnNextIdleWindow() {
        FakeEngine engine = new FakeEngine();
        FakeSource source = new FakeSource(ips("4.4.4.4"));
        MutableGate gate = new MutableGate(false);
        BanListSync sync = new BanListSync(new PluginConfig(), quietLog(),
            new CallbackErrorLog(quietLog(), "测试"), source, engine, gate);

        sync.requestUrgentSync();
        check("排队中：未拉取", source.fetchCount == 0);

        // 转为空闲 → 下一个窗口应兑现
        gate.idle = true;
        boolean didSync = sync.syncIfDue(now());

        check("转空闲后：自动兑现紧急请求", didSync);
        check("转空闲后：名单已加载", sync.isBanned("4.4.4.4", null));
        check("转空闲后：排队标志已清除", !sync.hasPendingUrgent());
    }

    // ------------------------------------------------------------------
    // B. O(1) 查询
    // ------------------------------------------------------------------

    /** 精确 IP 与 /24 段都要能命中；不在名单的不命中。 */
    private static void testLookupIsO1AndFindsBothKinds() {
        FakeEngine engine = new FakeEngine();
        FakeSource source = new FakeSource(ips("203.0.113.7", "198.51.100.0/24"));
        BanListSync sync = newSync(new FakeGate(true), source, engine);
        sync.syncIfDue(now());

        check("精确 IP 命中", sync.isBanned("203.0.113.7", "203.0.113.0"));
        check("/24 段命中", sync.isBanned("198.51.100.55", "198.51.100.0"));
        check("未列入的不命中", !sync.isBanned("8.8.8.8", "8.8.8.0"));
        check("null 不炸且不命中", !sync.isBanned(null, null));
        check("空串不命中", !sync.isBanned("", ""));
    }

    private static void testLookupOnEmptyList() {
        BanListSync sync = newSync(new FakeGate(true), new FakeSource(ips()), new FakeEngine());
        check("空名单查询返回 false", !sync.isBanned("1.2.3.4", "1.2.3.0"));
    }

    /**
     * 名单替换对读者是原子的：读者只会看到「旧的完整名单」或「新的完整名单」，
     * <b>绝不会看到构造到一半的中间态</b>。
     *
     * <p><b>注意这里断言的到底是什么</b>（我第一版写错了，值得记录）：
     * 原子性保证的是「<b>单次</b> {@code isBanned} 调用内部的快照一致」，
     * <b>不是</b>「两次独立调用之间保持一致」。
     * 第一版测试连续调两次 {@code isBanned} 并要求结果互补，
     * 但两次调用之间写入者完全可能完成一次替换 —— 那<b>不是</b>中间态，
     * 而是两个各自合法的快照。那个断言要求了一个既不存在、
     * 也不该存在的保证（真实调用方也不会这样用）。
     *
     * <p>正确做法：直接检查 {@code snapshot()} 返回的集合引用，
     * 它必须<b>恰好等于</b>某一次的完整输入，而不是两者的混合。
     */
    private static void testSnapshotReplaceIsAtomicForReaders() throws Exception {
        FakeEngine engine = new FakeEngine();
        BanListSync sync = newSync(new FakeGate(true), new FakeSource(ips()), engine);

        Set<String> setA = new HashSet<>(ips("10.0.0.1", "10.0.0.2"));
        Set<String> setB = new HashSet<>(ips("10.0.0.3", "10.0.0.4"));
        sync.apply(new ArrayList<>(setA), "v1");

        final boolean[] sawPartial = {false};
        final int[] observed = {0};
        final boolean[] stop = {false};
        // ★ 捕获读者线程的异常：若它抛异常死掉，observed 会停住、
        // sawPartial 永远为 false，断言就变成「空断言」——通过了却什么都没验证。
        // 我在写这条测试的负向对照时踩过这个坑（读者抛 CME 静默死掉）。
        final Throwable[] readerError = {null};

        Thread reader = new Thread(() -> {
            try {
                while (!stop[0]) {
                    // 取当前生效快照（一次 volatile 读）
                    Set<String> snap = new HashSet<>(sync.snapshot());
                    observed[0]++;
                    // 合法状态只有「恰好 setA」或「恰好 setB」或「空（初始）」
                    boolean isA = snap.equals(setA);
                    boolean isB = snap.equals(setB);
                    boolean isEmpty = snap.isEmpty();
                    if (!isA && !isB && !isEmpty) {
                        sawPartial[0] = true;
                    }
                }
            } catch (Throwable t) {
                readerError[0] = t;
            }
        });
        reader.setDaemon(true);
        reader.start();

        for (int i = 0; i < 2000; i++) {
            sync.apply(new ArrayList<>(i % 2 == 0 ? setB : setA), "v" + (i + 2));
        }
        stop[0] = true;
        reader.join(3000);

        check("读者线程未异常退出（实测 " + (readerError[0] == null ? "正常" : readerError[0]) + "）",
            readerError[0] == null);
        check("读者观察到 " + observed[0] + " 次快照（>0 才说明断言非空）", observed[0] > 0);
        check("★ 名单替换对读者原子：从未出现构造到一半的中间态", !sawPartial[0]);

        // 补充：单次调用内部必须自洽 —— 同一快照里两个条目要么都在、要么都不在
        Set<String> finalSnap = sync.snapshot();
        boolean consistent = (finalSnap.contains("10.0.0.1") == finalSnap.contains("10.0.0.2"))
            && (finalSnap.contains("10.0.0.3") == finalSnap.contains("10.0.0.4"));
        check("同一快照内条目自洽（同组同进同出）", consistent);
    }

    // ------------------------------------------------------------------
    // C. 解封同步
    // ------------------------------------------------------------------

    /** ★ 解封必须同时从 HashSet 与引擎移除。 */
    private static void testUnbanRemovesFromEngineAndMirror() {
        FakeEngine engine = new FakeEngine();
        BanListSync sync = newSync(new FakeGate(true), new FakeSource(ips()), engine);

        sync.apply(ips("7.7.7.7", "8.8.8.8"), "v1");
        check("初次加载：引擎 2 条", engine.exact.size() == 2);
        check("初次加载：镜像命中", sync.isBanned("7.7.7.7", null));

        // 云端移除 7.7.7.7（解封）
        sync.apply(ips("8.8.8.8"), "v2");

        check("解封：镜像已移除", !sync.isBanned("7.7.7.7", null));
        check("解封：引擎已移除（关键！只在本地删不够）", !engine.exact.contains("7.7.7.7"));
        check("解封：其余条目保留在镜像", sync.isBanned("8.8.8.8", null));
        check("解封：其余条目保留在引擎", engine.exact.contains("8.8.8.8"));
        check("解封：引擎仅剩 1 条（实测 " + engine.exact.size() + "）", engine.exact.size() == 1);
    }

    /** ★ 运维手工加的封禁不能被插件误删。 */
    private static void testManagedDoesNotTouchOperatorBans() {
        FakeEngine engine = new FakeEngine();
        BanListSync sync = newSync(new FakeGate(true), new FakeSource(ips()), engine);

        // 运维手工封禁一个 IP（不在云端名单里）
        engine.banIp("9.9.9.9");

        sync.apply(ips("1.1.1.1"), "v1");
        sync.apply(ips("2.2.2.2"), "v2");   // 云端换了名单 → 1.1.1.1 被解封

        check("云端解封生效", !engine.exact.contains("1.1.1.1"));
        check("新名单生效", engine.exact.contains("2.2.2.2"));
        check("★ 运维手工封禁未被误删", engine.exact.contains("9.9.9.9"));
        check("引擎共 2 条（1 手工 + 1 云端）", engine.exact.size() == 2);
    }

    /** ★ version 未变 → 整次跳过（含引擎写入）。 */
    private static void testVersionUnchangedSkipsEverything() {
        FakeEngine engine = new FakeEngine();
        BanListSync sync = newSync(new FakeGate(true), new FakeSource(ips()), engine);

        sync.apply(ips("3.3.3.3"), "v42");
        int writesAfterFirst = engine.writeCount;
        Set<String> managedAfterFirst = new HashSet<>(sync.managedSnapshot());

        boolean second = sync.apply(ips("3.3.3.3"), "v42");

        check("version 未变：返回 true（视为已是最新）", second);
        check("version 未变：未产生任何引擎写入",
            engine.writeCount == writesAfterFirst);
        check("version 未变：计入 skippedSameVersion", sync.skippedSameVersion() == 1);
        check("★ version 未变：managed 未被改动（防 diff 基准漂移）",
            sync.managedSnapshot().equals(managedAfterFirst));
        check("version 未变：名单内容不变", sync.isBanned("3.3.3.3", null));
    }

    /**
     * ★ 平台侧复用了 version 但内容变了 —— 必须仍然应用，不能静默漏封。
     *
     * <p><b>为什么必须防这个</b>：version 短路的收益是「省一次引擎写入」，
     * 但代价是「若平台侧版本号与内容不同步（生成有 bug、或人工回滚了
     * version 字段），新封禁会被静默跳过」——该拦的没拦住，且没有任何报错。
     * 这是本插件最不能接受的失败模式。
     *
     * <p>所以短路条件是「version 相同 <b>且</b> 内容指纹相同」。
     * 本测试专门构造「version 相同、内容不同」来验证这道防线。
     */
    private static void testStaleVersionWithChangedContentStillApplies() {
        FakeEngine engine = new FakeEngine();
        BanListSync sync = newSync(new FakeGate(true), new FakeSource(ips()), engine);

        sync.apply(ips("5.5.5.5"), "vSame");
        check("前置：首条已应用", sync.isBanned("5.5.5.5", null));

        // 内容变了，但 version 故意不变（模拟平台侧 bug）
        sync.apply(ips("6.6.6.6"), "vSame");

        check("★ version 相同但内容变了：新封禁仍然生效",
            sync.isBanned("6.6.6.6", null));
        check("★ 旧条目被正确移除（按新内容全量替换）",
            !sync.isBanned("5.5.5.5", null));
        check("★ 引擎侧也同步更新", engine.exact.contains("6.6.6.6")
            && !engine.exact.contains("5.5.5.5"));

        // 对照：version 与内容都相同 → 才短路
        int writesBefore = engine.writeCount;
        sync.apply(ips("6.6.6.6"), "vSame");
        check("version 与内容都相同：短路，不产生引擎写入",
            engine.writeCount == writesBefore);
        check("短路计数增加", sync.skippedSameVersion() >= 1);
    }

    // ------------------------------------------------------------------
    // D. 容量红线
    // ------------------------------------------------------------------
    /** ★ 超限必须整批拒绝，绝不截断。 */
    private static void testOverLimitRejectsWholeBatch() {
        FakeEngine engine = new FakeEngine();
        PluginConfig cfg = new PluginConfig();
        cfg.banMaxEntries = 10;
        BanListSync sync = new BanListSync(cfg, quietLog(), new CallbackErrorLog(quietLog(), "t"),
            new FakeSource(ips()), engine, new FakeGate(true));

        List<String> tooMany = new ArrayList<>();
        for (int i = 0; i < 11; i++) {
            tooMany.add("10.0.0." + i);
        }
        boolean ok = sync.apply(tooMany, "v1");

        check("超限：apply 返回 false", !ok);
        check("超限：镜像为空（整批拒绝，未截断）", sync.size() == 0);
        check("超限：引擎为空（未写入部分名单）", engine.exact.isEmpty());
        check("超限：rejectedLoads 计数为 1", sync.rejectedLoads() == 1);
        check("超限：未产生引擎写入", engine.writeCount == 0);
    }

    /** 恰好等于上限 → 接受。 */
    private static void testAtLimitIsAccepted() {
        FakeEngine engine = new FakeEngine();
        PluginConfig cfg = new PluginConfig();
        cfg.banMaxEntries = 10;
        BanListSync sync = new BanListSync(cfg, quietLog(), new CallbackErrorLog(quietLog(), "t"),
            new FakeSource(ips()), engine, new FakeGate(true));

        List<String> exact = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            exact.add("10.0.1." + i);
        }
        boolean ok = sync.apply(exact, "v1");

        check("恰好等于上限：接受", ok);
        check("恰好等于上限：加载 10 条", sync.size() == 10);
        check("恰好等于上限：未计入拒绝", sync.rejectedLoads() == 0);
    }

    /** ★ 超限被拒后，原名单必须保持不变（不能变成空名单）。 */
    private static void testRejectedLoadKeepsPreviousList() {
        FakeEngine engine = new FakeEngine();
        PluginConfig cfg = new PluginConfig();
        cfg.banMaxEntries = 5;
        BanListSync sync = new BanListSync(cfg, quietLog(), new CallbackErrorLog(quietLog(), "t"),
            new FakeSource(ips()), engine, new FakeGate(true));

        sync.apply(ips("1.1.1.1", "2.2.2.2"), "v1");
        check("前置：已加载 2 条", sync.size() == 2);

        List<String> tooMany = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
            tooMany.add("10.0.2." + i);
        }
        sync.apply(tooMany, "v2");

        check("超限被拒：原名单保留 2 条", sync.size() == 2);
        check("超限被拒：原条目仍命中", sync.isBanned("1.1.1.1", null));
        check("超限被拒：引擎侧原名单保留", engine.exact.size() == 2);
        check("超限被拒：新名单未混入", !sync.isBanned("10.0.2.0", null));
    }

    // ------------------------------------------------------------------
    // E. 失败与规范化
    // ------------------------------------------------------------------

    /** ★ 拉取失败必须保留现有名单，绝不清空。 */
    private static void testFetchFailureKeepsExistingList() {
        FakeEngine engine = new FakeEngine();
        FakeSource source = new FakeSource(ips("4.4.4.4"));
        BanListSync sync = newSync(new FakeGate(true), source, engine);

        sync.syncIfDue(now());
        check("前置：已加载 1 条", sync.size() == 1);

        // 让下一次拉取失败
        source.failNext = true;
        sync.syncIfDue(now() + 400_000);

        check("拉取失败：原名单保留", sync.size() == 1);
        check("拉取失败：原条目仍命中", sync.isBanned("4.4.4.4", null));
        check("拉取失败：引擎侧未清空", engine.exact.size() == 1);
        check("拉取失败：failureCount 为 1", sync.failureCount() == 1);
    }

    /** 规范化：大小写、空白、注释、/24 标记。 */
    private static void testReloadWhileCloudUnchanged() {
        String a = "192.0.2.21", b = "198.51.100.0";
        FakeEngine engine = new FakeEngine();
        BanListSource source = new BanListSource() {
            public List<String> fetch() { throw new AssertionError(); }
            public BanList fetchList() { return BanList.unchanged("1"); }
        };
        BanListSync sync = newSync(new FakeGate(true), source, engine);
        check("未取得完整名单不能接受无变化", !sync.syncNow());
        BanList full = BanList.of(Set.of(a), Set.of(b), "1");
        check("初次写入", sync.applyList(full));
        engine.segment.clear();
        int writes = engine.writeCount;
        check("重载后同版本仅补回缺少的段", sync.syncNow() && engine.writeCount == writes + 1
            && engine.segment.contains(b) && engine.exact.contains(a));
        engine.exact.clear();
        engine.bulkFails = true;
        check("恢复引擎失败不能报同版成功", !sync.syncNow() && !sync.managedSnapshot().contains(a)
            && sync.snapshot().contains(a));
        engine.bulkFails = false;
        check("重试完整内容成功", sync.applyList(full) && engine.exact.contains(a));
        engine.exact.clear();
        check("完整响应也应修复", sync.applyList(full) && engine.exact.contains(a));
        engine.segment.clear();
        check("旧格式同版也应修复", sync.apply(ips(a,b+"/24"),"1") && engine.segment.contains(b));
        check("错版本不能清空", !sync.applyList(BanList.unchanged("2")) && sync.size() == 2);
        PluginConfig config = new PluginConfig();
        config.banApplyToEngine = false;
        BanListSync observer = new BanListSync(config,quietLog(),new CallbackErrorLog(quietLog(),"测试"),
            source,engine,new FakeGate(true));
        engine.exact.clear();
        check("仅观察模式不触碰引擎", observer.applyList(full) && observer.syncNow() && engine.exact.isEmpty());
    }

    private static void testNormalization() {
        check("大写转小写", "1.2.3.4".equals(BanListSync.normalizeEntry("1.2.3.4".toUpperCase())));
        check("去首尾空白", "1.2.3.4".equals(BanListSync.normalizeEntry("  1.2.3.4  ")));
        check("去注释", "1.2.3.4".equals(BanListSync.normalizeEntry("1.2.3.4 # 攻击者")));
        check("/24 保留标记", "1.2.3.0/24".equals(BanListSync.normalizeEntry("1.2.3.0/24")));
        check("空项返回 null", BanListSync.normalizeEntry("   ") == null);
        check("null 返回 null", BanListSync.normalizeEntry(null) == null);
        check("纯注释返回 null", BanListSync.normalizeEntry("# 只有注释") == null);
    }

    // ------------------------------------------------------------------
    // 测试替身
    // ------------------------------------------------------------------

    /** 假闲时闸门：直接返回构造时给的值。 */
    private static final class FakeGate implements IdleGate {
        private final boolean idle;
        FakeGate(boolean idle) { this.idle = idle; }
        @Override public boolean isIdle() { return idle; }
    }

    /** 可变的闲时闸门：用于模拟「先非闲时、后转空闲」。 */
    private static final class MutableGate implements IdleGate {
        volatile boolean idle;
        MutableGate(boolean idle) { this.idle = idle; }
        @Override public boolean isIdle() { return idle; }
    }

    /** 假名单来源。 */
    private static final class FakeSource implements BanSource {
        final List<String> data;
        int fetchCount = 0;
        boolean failNext = false;
        String version = "v-auto";

        FakeSource(List<String> data) { this.data = data; }

        @Override public List<String> fetch() throws Exception {
            fetchCount++;
            if (failNext) {
                failNext = false;
                throw new java.io.IOException("模拟网络失败");
            }
            return new ArrayList<>(data);
        }

        @Override public String lastVersion() { return version; }
    }

    /**
     * 假引擎：模拟 {@code Administration} 的两个 Seq。
     *
     * <p>刻意用 {@code Set} 而不是 {@code List} 承载 —— 这里验证的是
     * {@link BanListSync} 的<b>逻辑</b>（diff 正确性、解封同步、不误删），
     * 而不是引擎 Seq 的性能特性（那由 {@link BanScanBench} 与
     * {@link BanEngineBulkTest} 覆盖）。
     */
    private static final class FakeEngine implements BanEngine {
        final Set<String> exact = new HashSet<>();
        final Set<String> segment = new HashSet<>();
        int writeCount = 0;

        /**
         * ★ 故障注入：true = 模拟「引擎不可用」——bulk 写入**一条都不生效**，
         * 且返回**空集**（S-1 修复后的契约）。
         *
         * <p>用于验证核心断言：「引擎不可用时 managed 不得包含未写入的条目」，
         * 以及「引擎恢复后必须重试」。
         */
        boolean bulkFails = false;

        /** ★ 故障注入：只让这些条目写入失败（模拟「部分段转换失败」）。 */
        final Set<String> bulkFailsFor = new HashSet<>();

        /** 记录每次 bulk 调用的入参，便于断言「重试时带了哪些条目」。 */
        final java.util.List<Set<String>> bulkCalls = new java.util.ArrayList<>();

        @Override public Set<String> missingManaged(Set<String> expected) {
            return BanEngine.findMissing(expected,exact,segment,new HashSet<>(),new HashSet<>(),s -> s);
        }
        @Override public boolean isBanned(String ip, String ip24) {
            return exact.contains(ip) || segment.contains(ip24);
        }
        @Override public boolean banIp(String ip) {
            writeCount++;
            return exact.add(ip);
        }
        @Override public boolean unbanIp(String ip) {
            writeCount++;
            return exact.remove(ip);
        }
        @Override public boolean banIp24(String ip24) {
            writeCount++;
            return segment.add(ip24);
        }
        @Override public boolean unbanIp24(String ip24) {
            writeCount++;
            return segment.remove(ip24);
        }

        @Override public Set<String> banIpBulk(Set<String> ips) {
            writeCount++;
            bulkCalls.add(new HashSet<>(ips));
            if (bulkFails) {
                return java.util.Collections.emptySet();   // 引擎不可用 → 空集
            }
            Set<String> written = new HashSet<>();
            for (String ip : ips) {
                if (bulkFailsFor.contains(ip)) {
                    continue;                              // 该条目写入失败
                }
                exact.add(ip);
                written.add(ip);
            }
            return written;
        }

        @Override public Set<String> banIp24Bulk(Set<String> segments) {
            writeCount++;
            bulkCalls.add(new HashSet<>(segments));
            if (bulkFails) {
                return java.util.Collections.emptySet();
            }
            Set<String> written = new HashSet<>();
            for (String s : segments) {
                if (bulkFailsFor.contains(s)) {
                    continue;
                }
                segment.add(s);
                written.add(s);
            }
            return written;
        }

        @Override public int exactCount() { return exact.size(); }
        @Override public int segmentCount() { return segment.size(); }
    }

    // ------------------------------------------------------------------

    private static BanListSync newSync(IdleGate gate, BanSource source, BanEngine engine) {
        return new BanListSync(new PluginConfig(), quietLog(),
            new CallbackErrorLog(quietLog(), "测试"), source, engine, gate);
    }

    private static List<String> ips(String... items) {
        return new ArrayList<>(Arrays.asList(items));
    }

    private static long now() {
        return System.currentTimeMillis();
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
