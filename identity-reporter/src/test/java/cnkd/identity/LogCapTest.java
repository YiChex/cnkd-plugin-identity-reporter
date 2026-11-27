package cnkd.identity;

import java.util.ArrayList;
import java.util.List;

/**
 * ★★★ R17 自测：验证「主动报错日志 20 条/进程」上限。
 *
 * <h2>为什么需要这个测试</h2>
 *
 * ```
 * 用户需求：「限制插件侧主动报错日志上限为每次进程20次 避免长时间刷屏」
 *
 * ★ 若只写代码不验证 ⇒ 无法证明「真的只打 20 条」
 *   ⇒ 而这类「限额」最容易出现**差一错误**（19 或 21 条）
 *   ⇒ 且并发下可能打出更多（若用非原子的判定）
 * ```
 *
 * <h2>验证项</h2>
 *
 * ```
 * ① 连续 100 次 error ⇒ 恰好 20 条
 * ② 第 21 次起不再写（静默丢弃）
 * ③ 丢弃计数精确（80 条）
 * ④ 封顶提示**恰好 1 条**（不占额度）
 * ⑤ warn / info **不受限**（各 100 条都写出）
 * ⑥ ★ 并发 20 线程 × 10 次 ⇒ 仍恰好 20 条（无竞态）
 * ⑦ ★ 负向对照：不包 CappedLogSink ⇒ 100 条全写出（证明测试有区分力）
 * ```
 */
public final class LogCapTest {

    /** 记录所有写出的消息。 */
    private static final class RecordingSink implements LogSink {
        final List<String> infos = new ArrayList<>();
        final List<String> warns = new ArrayList<>();
        final List<String> errors = new ArrayList<>();
        final List<String> errorsWithThrowable = new ArrayList<>();

        @Override
        public synchronized void info(String message) {
            infos.add(message);
        }

        @Override
        public synchronized void warn(String message) {
            warns.add(message);
        }

        @Override
        public synchronized void error(String message) {
            errors.add(message);
        }

        @Override
        public synchronized void error(String message, Throwable error) {
            errorsWithThrowable.add(message);
        }

        synchronized int totalErrors() {
            return errors.size() + errorsWithThrowable.size();
        }

        /**
         * ★ 只统计**业务错误**（排除「已达上限」的封顶提示）。
         *
         * <p>为什么需要它：封顶提示本身也是一条 error，
         * 若不排除，断言会数成 21 条 —— 那是**测试的错**，不是实现的错。
         */
        synchronized int businessErrors() {
            int n = 0;
            for (String m : errors) {
                if (!m.contains("已达上限")) {
                    n++;
                }
            }
            for (String m : errorsWithThrowable) {
                if (!m.contains("已达上限")) {
                    n++;
                }
            }
            return n;
        }

        /** 封顶提示条数。 */
        synchronized int capNotices() {
            int n = 0;
            for (String m : errors) {
                if (m.contains("已达上限")) {
                    n++;
                }
            }
            for (String m : errorsWithThrowable) {
                if (m.contains("已达上限")) {
                    n++;
                }
            }
            return n;
        }
    }

    private static int passed = 0;
    private static int failed = 0;

    private static void check(String name, boolean ok, String detail) {
        if (ok) {
            passed++;
            System.out.println("  [PASS] " + name);
        } else {
            failed++;
            System.out.println("  [FAIL] " + name + "  → " + detail);
        }
    }

    public static void main(String[] args) throws Exception {
        System.out.println("=== R17 日志上限自测（进程级 20 条）===\n");

        // ---------------------------------------------------------------
        // ① 连续 100 次 error ⇒ 恰好 20 条
        // ---------------------------------------------------------------
        CappedLogSink.resetForTest();
        RecordingSink rec1 = new RecordingSink();
        LogSink capped1 = new CappedLogSink(rec1);

        for (int i = 1; i <= 100; i++) {
            capped1.error("错误 #" + i);
        }

        int written1 = rec1.businessErrors();
        check("① 连续 100 次 error ⇒ 恰好 20 条（业务）", written1 == 20, "实际 " + written1);

        // ---------------------------------------------------------------
        // ② 丢弃计数精确（100 - 20 = 80）
        // ---------------------------------------------------------------
        long dropped1 = CappedLogSink.droppedCount();
        check("② 丢弃计数 = 80", dropped1 == 80, "实际 " + dropped1);

        // ---------------------------------------------------------------
        // ③ isCapped 为 true
        // ---------------------------------------------------------------
        check("③ isCapped() = true", CappedLogSink.isCapped(), "实际 false");

        // ---------------------------------------------------------------
        // ④ 封顶提示恰好 1 条（★ 它不占额度，所以总写出 = 20 + 1）
        // ---------------------------------------------------------------
        int noticeCount = rec1.capNotices();
        check("④ 封顶提示恰好 1 条", noticeCount == 1, "实际 " + noticeCount);
        check("④b 总写出 = 20 业务 + 1 提示", rec1.totalErrors() == 21,
            "实际 " + rec1.totalErrors());

        // ---------------------------------------------------------------
        // ⑤ warn / info 不受限
        // ---------------------------------------------------------------
        CappedLogSink.resetForTest();
        RecordingSink rec2 = new RecordingSink();
        LogSink capped2 = new CappedLogSink(rec2);

        for (int i = 1; i <= 100; i++) {
            capped2.warn("警告 #" + i);
            capped2.info("信息 #" + i);
        }
        check("⑤ warn 不受限（100 条全写出）", rec2.warns.size() == 100, "实际 " + rec2.warns.size());
        check("⑤b info 不受限（100 条全写出）", rec2.infos.size() == 100, "实际 " + rec2.infos.size());
        check("⑤c warn/info 不消耗 error 额度", CappedLogSink.writtenCount() == 0,
            "实际 " + CappedLogSink.writtenCount());

        // ---------------------------------------------------------------
        // ⑥ ★ 并发：20 线程 × 10 次 ⇒ 仍恰好 20 条（无竞态）
        // ---------------------------------------------------------------
        CappedLogSink.resetForTest();
        RecordingSink rec3 = new RecordingSink();
        LogSink capped3 = new CappedLogSink(rec3);

        Thread[] threads = new Thread[20];
        for (int t = 0; t < 20; t++) {
            final int tid = t;
            threads[t] = new Thread(() -> {
                for (int i = 0; i < 10; i++) {
                    capped3.error("并发 线程" + tid + " 第" + i + "次");
                }
            });
        }
        for (Thread th : threads) {
            th.start();
        }
        for (Thread th : threads) {
            th.join();
        }

        int written3 = rec3.businessErrors();
        check("⑥ 并发 20×10 ⇒ 恰好 20 条业务错误（无竞态）", written3 == 20, "实际 " + written3);
        check("⑥b 并发丢弃计数 = 180", CappedLogSink.droppedCount() == 180,
            "实际 " + CappedLogSink.droppedCount());
        check("⑥c 并发下封顶提示恰好 1 条", rec3.capNotices() == 1,
            "实际 " + rec3.capNotices());

        // ---------------------------------------------------------------
        // ⑦ ★ 负向对照：不包 CappedLogSink ⇒ 100 条全写出
        //    （证明测试有区分力，不是「怎么都通过」）
        // ---------------------------------------------------------------
        RecordingSink rec4 = new RecordingSink();
        LogSink bare = rec4;   // ★ 不包装
        for (int i = 1; i <= 100; i++) {
            bare.error("未包装 #" + i);
        }
        check("⑦ 负向对照：未包装 ⇒ 100 条全写出", rec4.totalErrors() == 100,
            "实际 " + rec4.totalErrors());

        // ---------------------------------------------------------------
        // ⑧ 两种 error 重载**共用**同一份额度
        // ---------------------------------------------------------------
        CappedLogSink.resetForTest();
        RecordingSink rec5 = new RecordingSink();
        LogSink capped5 = new CappedLogSink(rec5);

        for (int i = 1; i <= 15; i++) {
            capped5.error("单参 #" + i);
        }
        for (int i = 1; i <= 15; i++) {
            capped5.error("双参 #" + i, new RuntimeException("test"));
        }
        // 15 + 15 = 30 次尝试 ⇒ 恰好 20 条业务 + 1 提示
        check("⑧ 两种重载共用额度 ⇒ 20 业务 + 1 提示", rec5.businessErrors() == 20,
            "实际 " + rec5.businessErrors());
        /*
         * ★ 精确分配（这是**可推导的**，不是猜）：
         * ```
         * ① 先 15 次单参 ⇒ 额度用掉 15（剩 5）⇒ errors 里 15 条
         * ② 再 15 次双参:
         *     · 前 5 次成功 ⇒ errorsWithThrowable 5 条（额度归零）
         *     · 第 6 次触发封顶 ⇒ 打**一条**提示
         *       ⚠️ 提示走的是 **delegate.error(message)** —— 即**单参**版本
         *          （CappedLogSink.acquire() 里 `delegate.error(...)` 只有 1 个参数）
         *       ⇒ 它进 `errors`（单参列表），不是 `errorsWithThrowable`
         *     · 剩余 9 次静默丢弃
         * ⇒ 最终: errors = 15 + 1(提示) = 16 · errorsWithThrowable = 5
         * ```
         */
        check("⑧b 单参 15 条 + 封顶提示 1 条 = 16", rec5.errors.size() == 16,
            "实际 " + rec5.errors.size());
        check("⑧c 双参 5 条（额度剩余部分）", rec5.errorsWithThrowable.size() == 5,
            "实际 " + rec5.errorsWithThrowable.size());

        // ---------------------------------------------------------------
        // 汇总
        // ---------------------------------------------------------------
        System.out.println("\n=== 结果：通过 " + passed + " / 失败 " + failed + " ===");
        if (failed > 0) {
            System.exit(1);
        }
    }
}
