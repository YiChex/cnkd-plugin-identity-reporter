package cnkd.identity;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 性能加固回归测试。
 *
 * <p>覆盖本轮三项 P0/P1 改动，每项都断言<b>可观测的行为</b>而非实现细节：
 * <ol>
 *   <li><b>currentRoster 并发</b> —— 容器必须是并发安全的，
 *       且多线程「进服 + 开局 + 结算」风暴下不抛异常、不死循环。</li>
 *   <li><b>linger 攒批</b> —— 批大小必须能 &gt; 1（而非恒为 1），
 *       同时「空闲超时」语义不能被 linger 破坏。</li>
 *   <li><b>自适应调频</b> —— 不同在线人数必须选到不同 idleTimeout。</li>
 *   <li><b>回调降频</b> —— 回调错误日志必须被钉在 1/100，计数仍精确。</li>
 * </ol>
 *
 * <p>风格与现有 4 个测试一致：独立 main() 程序，不依赖 JUnit。
 */
public final class PerfHardeningTest {

    private static int passed = 0;
    private static int failed = 0;

    public static void main(String[] args) throws Exception {
        System.out.println("=== 性能加固回归测试 ===\n");

        testRosterIsConcurrentContainer();
        testRosterConcurrentStorm();
        testLingerCollectsBatch();
        testLingerZeroKeepsRealtime();
        testIdleTimeoutNotExtendedByLinger();
        testEventInterruptFlushesEarly();
        testBacklogInterruptFlushesEarly();
        testMatchOnlyBatchIsDelivered();
        testMatchArrivalWakesIdleWait();
        testIdleWaitDoesNotBusySpin();
        testAdaptiveIdleTimeout();
        testCallbackErrorLogRateLimited();

        System.out.println("\n=== 结果 ===");
        System.out.println("通过 " + passed + " / 失败 " + failed);
        if (failed > 0) {
            System.exit(1);
        }
    }

    // ------------------------------------------------------------------
    // 1) currentRoster 并发
    // ------------------------------------------------------------------

    /**
     * 直接断言容器类型。
     *
     * <p>这是本项修复唯一<b>确定性</b>的断言：并发压力测试只能证明
     * 「这次没坏」，而类型断言证明「不会再坏」。
     * 用 {@link ConcurrentMap} 而非具体类判断，避免锁死实现。
     */
    private static void testRosterIsConcurrentContainer() throws Exception {
        MatchTracker t = new MatchTracker(silentLog());
        Field f = MatchTracker.class.getDeclaredField("currentRoster");
        f.setAccessible(true);
        Object roster = f.get(t);

        check("currentRoster 是并发安全容器（非 LinkedHashMap）",
            roster instanceof ConcurrentMap);
        check("currentRoster 不再是 LinkedHashMap",
            !(roster instanceof java.util.LinkedHashMap));
    }

    /**
     * 并发风暴：模拟真实的三类线程同时打这一张表。
     *
     * <ul>
     *   <li>若干「IO 协程」线程 → {@code onPlayerPresent}</li>
     *   <li>一个「事件/Quartz 线程」→ {@code onGameStart} + {@code finish}</li>
     * </ul>
     *
     * <p><b>为什么必须带看门狗</b>：无同步 HashMap 在并发扩容下会形成
     * 环状链表，表现为 <b>get/put 死循环</b>（不是抛异常）。
     * 若只断言「无异常」，死循环会让测试永久挂起而看不出是失败。
     * 所以把风暴放进独立线程，超时未结束即判定失败。
     */
    private static void testRosterConcurrentStorm() throws Exception {
        final MatchTracker t = new MatchTracker(silentLog());
        final int writers = 6;
        final int perWriter = 3000;
        final AtomicReference<Throwable> error = new AtomicReference<>();
        final CountDownLatch start = new CountDownLatch(1);
        final CountDownLatch done = new CountDownLatch(writers + 1);

        for (int w = 0; w < writers; w++) {
            final int id = w;
            Thread th = new Thread(() -> {
                try {
                    start.await();
                    for (int i = 0; i < perWriter; i++) {
                        // 一部分 ID 故意跨线程共用，制造同 key 竞争；
                        // 名字也故意重复，覆盖「同名不同 ID」的歧义路径
                        String hex = "ID_" + (i % 64);
                        t.onPlayerPresent("玩家" + (i % 7), hex, false, id % 2);
                    }
                } catch (Throwable e) {
                    error.compareAndSet(null, e);
                } finally {
                    done.countDown();
                }
            }, "roster-writer-" + w);
            th.setDaemon(true);
            th.start();
        }

        // 对局生命周期线程：与写入并发地 clear / 遍历
        Thread lifecycle = new Thread(() -> {
            try {
                start.await();
                for (int i = 0; i < 400; i++) {
                    t.onGameStart();
                    t.finish(null, new NameIndex());
                    Thread.yield();
                }
            } catch (Throwable e) {
                error.compareAndSet(null, e);
            } finally {
                done.countDown();
            }
        }, "roster-lifecycle");
        lifecycle.setDaemon(true);
        lifecycle.start();

        start.countDown();
        boolean finished = done.await(60, TimeUnit.SECONDS);

        check("并发风暴在 60 秒内完成（无死循环）", finished);
        check("并发风暴无异常抛出", error.get() == null);
        if (error.get() != null) {
            System.out.println("    异常：" + error.get());
        }

        // 收尾后容器仍然结构完好：所有条目字段可读且 name 非空
        boolean intact = true;
        for (Payload.MatchPlayer mp : rosterOf(t).values()) {
            if (mp == null || mp.name == null) {
                intact = false;
                break;
            }
        }
        check("风暴后容器结构完好（无 null 条目/无 null name）", intact);
    }

    @SuppressWarnings("unchecked")
    private static java.util.Map<String, Payload.MatchPlayer> rosterOf(MatchTracker t)
            throws Exception {
        Field f = MatchTracker.class.getDeclaredField("currentRoster");
        f.setAccessible(true);
        return (java.util.Map<String, Payload.MatchPlayer>) f.get(t);
    }

    // ------------------------------------------------------------------
    // 2) linger 攒批
    // ------------------------------------------------------------------

    /**
     * 核心断言：攒批后批大小 &gt; 1。
     *
     * <p>复现真实进服潮：第 1 条先到，其余 4 条在 linger 窗口内陆续到达。
     * 修复前 {@code poll()} 首条即返回，批大小恒为 1 → 每名玩家一次 POST。
     */
    private static void testLingerCollectsBatch() throws Exception {
        EventQueue q = new EventQueue(100);
        q.offer(obs("first"));

        Thread feeder = new Thread(() -> {
            try {
                for (int i = 0; i < 4; i++) {
                    Thread.sleep(100);
                    q.offer(obs("later-" + i));
                }
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
        });
        feeder.setDaemon(true);
        feeder.start();

        EventQueue.Batch b = q.poll(100, 5000, 1500);
        feeder.join(3000);

        check("linger 攒批：批大小 > 1（实测 " + b.size() + "）", b.size() > 1);
        check("linger 攒批：5 条全部收集（实测 " + b.size() + "）", b.size() == 5);
    }

    /** lingerMs=0 时退回「首条即返回」，作为排障开关仍然可用。 */
    private static void testLingerZeroKeepsRealtime() throws Exception {
        EventQueue q = new EventQueue(100);
        q.offer(obs("only"));

        long t0 = System.nanoTime();
        EventQueue.Batch b = q.poll(100, 5000, 0);
        long elapsedMs = (System.nanoTime() - t0) / 1_000_000L;

        check("linger=0：立刻返回且不等待", elapsedMs < 1000);
        check("linger=0：只拿到当前已有的 1 条", b.size() == 1);
    }

    /**
     * ★ 空闲语义必须保持不变。
     *
     * <p>调用方靠「空批次」判断「周期到了该补传」。如果 linger 把空闲等待
     * 也一并拉长，补传节奏就会被悄悄改掉。因此空队列必须仍只等 idleTimeoutMs。
     */
    private static void testIdleTimeoutNotExtendedByLinger() throws Exception {
        EventQueue q = new EventQueue(100);

        long t0 = System.nanoTime();
        EventQueue.Batch b = q.poll(100, 200, 3000);
        long elapsedMs = (System.nanoTime() - t0) / 1_000_000L;

        check("空闲时返回空批次", b.isEmpty());
        check("空闲时至少等满 idleTimeout（实测 " + elapsedMs + "ms）", elapsedMs >= 180);
        check("空闲等待未被 linger 延长（实测 " + elapsedMs + "ms，linger=3000）",
            elapsedMs < 2000);
    }

    // ------------------------------------------------------------------
    // 3) 事件打断
    // ------------------------------------------------------------------

    /** 结算等关键事件置位 flushNow 后，linger 必须立即结束。 */
    private static void testEventInterruptFlushesEarly() throws Exception {
        EventQueue q = new EventQueue(100);
        q.offer(obs("first"));

        Thread interrupter = new Thread(() -> {
            try {
                Thread.sleep(100);
                q.requestFlush();
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
        });
        interrupter.setDaemon(true);
        interrupter.start();

        long t0 = System.nanoTime();
        EventQueue.Batch b = q.poll(100, 5000, 3000);
        long elapsedMs = (System.nanoTime() - t0) / 1_000_000L;
        interrupter.join(2000);

        check("事件打断：批非空", !b.isEmpty());
        check("事件打断：未等满 linger（实测 " + elapsedMs + "ms，linger=3000）",
            elapsedMs < 1500);
    }

    /** 队列积压过半时不再攒批，立即交付（积压说明上报跟不上）。 */
    private static void testBacklogInterruptFlushesEarly() throws Exception {
        EventQueue q = new EventQueue(100);   // 观测容量 70
        for (int i = 0; i < 60; i++) {
            q.offer(obs("backlog-" + i));
        }

        long t0 = System.nanoTime();
        EventQueue.Batch b = q.poll(100, 5000, 3000);
        long elapsedMs = (System.nanoTime() - t0) / 1_000_000L;

        check("积压打断：未等满 linger（实测 " + elapsedMs + "ms，linger=3000）",
            elapsedMs < 1500);
        check("积压打断：批次被交付", !b.isEmpty());
    }

    /**
     * 只有对局（没有观测）时，也必须能被单独交付。
     *
     * <p>原实现的 {@code poll()} 以「观测队列」为唯一入口，
     * 只有对局数据时会一直等到 idleTimeout 才出队。而本轮改动把空闲
     * 等待上限提到了 300 秒（无人在线档），若不修，结算数据可能被
     * 压 5 分钟才出队——比修复前更糟。因此必须能等「两个队列」。
     *
     * <p>这里按真实调用路径走：{@code Reporter.observeMatch} 入队后会
     * 调 {@code requestFlush()}（结算数据是最高优先级）。
     */
    private static void testMatchOnlyBatchIsDelivered() throws Exception {
        EventQueue q = new EventQueue(100);
        Payload.Match m = new Payload.Match();
        m.matchId = "m_only";

        q.offer(m);
        q.requestFlush();   // 与 Reporter.observeMatch 的行为一致

        long t0 = System.nanoTime();
        EventQueue.Batch b = q.poll(100, 5000, 3000);
        long elapsedMs = (System.nanoTime() - t0) / 1_000_000L;

        check("仅对局数据也能被交付", b.matches.size() == 1);
        check("仅对局数据未丢失 matchId",
            b.matches.size() == 1 && "m_only".equals(b.matches.get(0).matchId));
        check("仅对局数据无需等满 linger（实测 " + elapsedMs + "ms）", elapsedMs < 1500);
    }

    /** 对局数据在 poll 阻塞期间到达，也必须能唤醒上传线程。 */
    private static void testMatchArrivalWakesIdleWait() throws Exception {
        EventQueue q = new EventQueue(100);

        Thread feeder = new Thread(() -> {
            try {
                Thread.sleep(150);
                Payload.Match m = new Payload.Match();
                m.matchId = "m_late";
                q.offer(m);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
        });
        feeder.setDaemon(true);
        feeder.start();

        long t0 = System.nanoTime();
        // timeout 给 30 秒：若唤醒失效，这里会一直等到超时
        EventQueue.Batch b = q.poll(100, 30_000, 500);
        long elapsedMs = (System.nanoTime() - t0) / 1_000_000L;
        feeder.join(2000);

        check("对局到达唤醒空闲等待（实测 " + elapsedMs + "ms，timeout=30000ms）",
            elapsedMs < 5000);
        check("被唤醒后拿到对局数据",
            b.matches.size() == 1 && "m_late".equals(b.matches.get(0).matchId));
    }

    /**
     * ★ 空闲期必须保持「低唤醒次数」。
     *
     * <p>这是插件轻量化的核心指标之一（设计文档：无人时 0.033 次唤醒/秒）。
     * 若 linger 或唤醒信号实现不当（例如忙等），空闲时每秒会空转成百上千次，
     * 白白消耗 CPU。
     */
    private static void testIdleWaitDoesNotBusySpin() throws Exception {
        EventQueue q = new EventQueue(100);

        long t0 = System.nanoTime();
        int emptyRounds = 0;
        // 3 秒内，每次 poll 最多等 1000ms；空闲时应当只返回 3 次左右
        while ((System.nanoTime() - t0) < 3_000_000_000L) {
            EventQueue.Batch b = q.poll(100, 1000, 2000);
            if (b.isEmpty()) {
                emptyRounds++;
            }
        }

        check("空闲期不忙等（3 秒内空轮次 " + emptyRounds + " ≤ 6）", emptyRounds <= 6);
        check("空闲期确实在阻塞等待（空轮次 ≥ 2）", emptyRounds >= 2);
    }

    // ------------------------------------------------------------------
    // 4) 自适应调频
    // ------------------------------------------------------------------

    /** 三个档位必须互不相同，且边界取值正确。 */
    private static void testAdaptiveIdleTimeout() {
        long empty = Reporter.idleTimeoutForOnline(0);
        long small = Reporter.idleTimeoutForOnline(20);
        long busy = Reporter.idleTimeoutForOnline(21);

        check("无人在线 → 300s（实测 " + (empty / 1000) + "s）", empty == 300_000L);
        check("20 人在线 → 60s（实测 " + (small / 1000) + "s）", small == 60_000L);
        check("21 人在线 → 10s（实测 " + (busy / 1000) + "s）", busy == 10_000L);
        check("三档互不相同（自适应确实在调频）",
            empty != small && small != busy && empty != busy);
        check("在线越多等待越短（单调性）", empty > small && small > busy);

        // 边界与异常输入
        check("1 人在线 → 60s（小服档）", Reporter.idleTimeoutForOnline(1) == 60_000L);
        check("负数按无人处理 → 300s", Reporter.idleTimeoutForOnline(-1) == 300_000L);
    }

    // ------------------------------------------------------------------
    // 5) 回调错误日志降频
    // ------------------------------------------------------------------

    /**
     * 回调错误日志必须被钉在**时间窗**（R13 P1-1 修复后）。
     *
     * <p>服务端 {@code Log.error(msg, throwable)} 持锁做
     * {@code FileOutputStream.write + flush}。回调里直接调用它，
     * 就会把「回调异常」变成「回调阻塞」。
     *
     * <h2>★★★ R13 变更：从「每 100 次」改为「每 60 秒」</h2>
     * <pre>
     * 修复前（按次数）: 250 次 ⇒ 3 条（n=1/100/200）
     *   ⇒ ★ 但「第 100 次」距「第 1 次」多久，取决于**故障频率**
     *      · 每秒 1 次  ⇒ 100 秒
     *      · 每 5 分钟 1 次 ⇒ 8.3 小时  ← 生产实际情况
     *   ⇒ 运维看到「8 小时一条」会**误判为偶发**
     *
     * 修复后（按时间窗，假时钟）: 250 次**全部在同一时刻**
     *   ⇒ 只有「首次」写 1 条（后续都在同一窗口内）
     *   ⇒ ★ 而 count() 仍是精确的 250
     * ```
     *
     * <p>本测试用**假时钟**（{@code LongSupplier}）驱动，无需真等 60 秒。
     */
    private static void testCallbackErrorLogRateLimited() {
        final AtomicInteger emitted = new AtomicInteger();
        LogSink counting = new LogSink() {
            @Override public void info(String m) { }
            @Override public void warn(String m) { }
            @Override public void error(String m) { emitted.incrementAndGet(); }
            @Override public void error(String m, Throwable t) { emitted.incrementAndGet(); }
        };

        // ★ 假时钟：可控时间推进（默认 60s 窗口）
        final long[] now = { 1_000_000L };
        CallbackErrorLog cel = new CallbackErrorLog(counting, "测试", 60_000L, () -> now[0]);
        RuntimeException boom = new RuntimeException("boom");

        // ---- 阶段 1：同一时刻 250 次 ⇒ 只应写「首次」1 条 ----
        for (int i = 0; i < 250; i++) {
            cel.error("回调失败", boom);
        }
        check("时间窗：同一时刻 250 次错误只写 1 条日志（实测 " + emitted.get() + "）",
            emitted.get() == 1);
        check("计数不降频：累计仍为 250（实测 " + cel.count() + "）", cel.count() == 250);

        // ---- 阶段 2：推进 60s ⇒ 下一条应被写出，且**带真实频率** ----
        now[0] += 60_000L;
        cel.error("回调失败", boom);
        check("跨窗口后再写 1 条（实测 " + emitted.get() + " 条）", emitted.get() == 2);
        check("累计计数正确（实测 " + cel.count() + "）", cel.count() == 251);

        // ---- 阶段 3：再推进 60s ⇒ 第 3 条 ----
        now[0] += 60_000L;
        cel.error("回调失败", boom);
        check("第二个窗口后再写 1 条（实测 " + emitted.get() + " 条）", emitted.get() == 3);

        check("状态片段包含错误计数", cel.statusFragment().contains("251")
            || cel.statusFragment().contains("252"));

        // 无错误时不污染状态行
        CallbackErrorLog clean = new CallbackErrorLog(counting, "干净");
        check("无错误时状态片段为空", clean.statusFragment().isEmpty());
    }

    // ------------------------------------------------------------------

    private static Payload.Observation obs(String id) {
        Payload.Observation o = new Payload.Observation();
        o.connectHexId = id;
        o.name = "n-" + id;
        o.at = System.currentTimeMillis();
        return o;
    }

    private static LogSink silentLog() {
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
